//! Pure helpers for the HLS downloader, ported from
//! `MediaDownloader.kt` (`pickVariant`, `parseSegments`, `segmentExt`,
//! `ivFromHex`, `ivFromSequence`, `writeLocalPlaylist`, `resolveUrl`).
//!
//! Network I/O, filesystem access, progress reporting and coroutines stay in
//! Kotlin. Everything here is deterministic and total: malformed playlists
//! yield empty/default values instead of panics or exceptions.
//!
//! HLS quirks preserved from the Kotlin implementation:
//! * master playlists may put comments or blank lines between
//!   `#EXT-X-STREAM-INF` and its URI;
//! * `EXT-X-KEY:METHOD=NONE` clears the current key, while an unsupported
//!   method or a malformed `AES-128` tag leaves the previous key in place;
//! * the IV defaults to the media sequence number of the segment, not to zero;
//! * `EXT-X-BYTERANGE` without `@offset` continues after the previous segment
//!   sub-range only within the same playlist, and a segment without a range
//!   resets that running offset;
//! * `EXT-X-MAP`/map-key state is applied from the end of the playlist to all
//!   segments (see [`parse_segments`]).
//!
//! The AES implementation is included locally so the crate needs no new
//! dependency for segment decryption. It is a straightforward FIPS-197
//! AES-128 inverse cipher followed by PKCS#5/PKCS#7 unpadding.

use serde_json::{json, Value};
use url::Url;

/// Quality ladder shared with the rest of the app. Best first.
#[allow(dead_code)]
pub const QUALITY_PREFERENCE_DESC: [&str; 7] =
    ["2160p", "1440p", "1080p", "720p", "480p", "360p", "240p"];

const QUALITY_PREFERENCE_HEIGHTS: [u32; 7] = [2160, 1440, 1080, 720, 480, 360, 240];

/// Reference to an AES-128 key declared by `EXT-X-KEY`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct KeyRef {
    /// Absolute (when resolvable) key URI.
    pub uri: String,
    /// IV exactly as written in the playlist, usually `0x` plus 32 hex digits.
    pub iv_hex: Option<String>,
}

/// One media segment (or init section) to download.
#[derive(Clone, Debug, PartialEq)]
pub struct Segment {
    pub url: String,
    pub ext: String,
    pub duration_sec: f64,
    /// HTTP `Range` header value, already converted from `EXT-X-BYTERANGE`.
    pub range_header: Option<String>,
    pub key: Option<KeyRef>,
    /// Parsed segment IV. The Kotlin downloader always fills this field: an
    /// invalid/missing key IV falls back to the media sequence number.
    pub iv: Option<[u8; 16]>,
    pub map_url: Option<String>,
    pub map_range: Option<String>,
    pub map_key: Option<KeyRef>,
    pub map_iv: Option<[u8; 16]>,
}

/// One rendition advertised by a master playlist.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Variant {
    pub url: String,
    pub height: u32,
    pub bandwidth: u64,
}

/// Picks a variant URL using the same rules as the Kotlin downloader.
///
/// With `preferred_quality` (for example `"1080p"`) the selection is exact
/// height first, then the best variant at or below the cap, then the lowest
/// variant above the cap. Without a cap it walks [`QUALITY_PREFERENCE_DESC`]
/// and finally takes the maximum `(height, bandwidth)`. Returns `None` for a
/// master playlist without usable variants.
pub fn pick_variant(
    master_body: &str,
    base_url: &str,
    preferred_quality: Option<&str>,
) -> Option<String> {
    let variants = parse_variants(master_body, base_url);
    if variants.is_empty() {
        return None;
    }

    // Kotlin: substringBefore("p").toIntOrNull() ?: 0, then only a positive
    // cap is applied.
    let cap_height = preferred_quality.and_then(quality_cap_height).unwrap_or(0);
    if cap_height > 0 {
        let cap = cap_height as u32;
        if let Some(variant) = variants.iter().find(|variant| variant.height == cap) {
            return Some(variant.url.clone());
        }
        if let Some(variant) = max_variant(
            variants
                .iter()
                .filter(|variant| variant.height >= 1 && variant.height <= cap),
        ) {
            return Some(variant.url.clone());
        }
        if let Some(variant) = min_variant(variants.iter().filter(|variant| variant.height > 0)) {
            return Some(variant.url.clone());
        }
    }

    for height in QUALITY_PREFERENCE_HEIGHTS {
        if let Some(variant) = variants.iter().find(|variant| variant.height == height) {
            return Some(variant.url.clone());
        }
    }

    max_variant(variants.iter())
        .or_else(|| variants.first())
        .map(|variant| variant.url.clone())
}

/// Parses every `#EXT-X-STREAM-INF` rendition from a master playlist.
///
/// The URI is the first following non-empty, non-comment line. Missing
/// `RESOLUTION`/`BANDWIDTH` attributes default to zero, matching Kotlin.
pub fn parse_variants(master_body: &str, base_url: &str) -> Vec<Variant> {
    let lines: Vec<&str> = master_body.lines().collect();
    let mut variants = Vec::new();
    let mut index = 0;

    while index < lines.len() {
        let line = lines[index].trim();
        if line.starts_with("#EXT-X-STREAM-INF") {
            // Kotlin uses substringAfter(':'); if there is no colon the whole
            // line is searched, which simply finds no attributes.
            let attributes = line.split_once(':').map(|(_, attrs)| attrs).unwrap_or(line);
            let height = find_resolution_height(attributes).unwrap_or(0);
            let bandwidth = find_bandwidth(attributes).unwrap_or(0);

            let mut uri = None;
            let mut next_index = index + 1;
            while next_index < lines.len() {
                let next = lines[next_index].trim();
                if !next.is_empty() && !next.starts_with('#') {
                    uri = Some(next);
                    // The Kotlin loop jumps to the URI line and then advances,
                    // so it is not re-examined.
                    index = next_index;
                    break;
                }
                if next.starts_with("#EXT-X-STREAM-INF") {
                    // Another rendition starts here. Leave it for the outer
                    // loop so its own URI can be read.
                    break;
                }
                next_index += 1;
            }

            if let Some(uri) = uri {
                variants.push(Variant {
                    url: resolve_url(base_url, uri),
                    height,
                    bandwidth,
                });
            }
        }
        index += 1;
    }

    variants
}

/// Parses a media playlist into download segments.
///
/// State transitions mirror `parseSegments` in Kotlin:
/// * `EXT-X-MEDIA-SEQUENCE` is searched anywhere in the body (first match);
/// * `EXT-X-KEY` understands `NONE` and `AES-128` only;
/// * `EXT-X-MAP` replaces the current init-section URL/range;
/// * `EXTINF` and `EXT-X-BYTERANGE` apply to the next URI line;
/// * a missing range offset continues after the previous sub-range.
///
/// Deviation from Kotlin: the Kotlin helper class has an unused shared mutable
/// `byterangeRunningOffset`, while `parseSegments` itself already uses a local.
/// This port keeps the offset strictly per call and per playlist, so two
/// concurrent parses can never affect each other.
///
/// Compatibility quirk: the Kotlin code assigns `mapUrl`/`mapRange`/`mapKey`/
/// `mapIv` after parsing the whole playlist, so every returned segment gets the
/// final map and final key state. A normal playlist has one init map, so this is
/// equivalent in practice. A per-segment snapshot would differ only for
/// playlists that change `EXT-X-MAP`/`EXT-X-KEY` mid-stream.
pub fn parse_segments(playlist_body: &str, base_url: &str) -> Vec<Segment> {
    let media_sequence = find_media_sequence(playlist_body).unwrap_or(0);
    let mut current_key: Option<KeyRef> = None;
    let mut current_map_url: Option<String> = None;
    let mut current_map_range: Option<String> = None;
    let mut pending_duration = 0.0_f64;
    let mut pending_range: Option<String> = None;
    let mut running_offset: i64 = 0;
    let mut segment_index: i64 = 0;
    let mut segments: Vec<Segment> = Vec::new();

    for raw_line in playlist_body.lines() {
        let line = raw_line.trim();

        if let Some(rest) = line.strip_prefix("#EXT-X-KEY:") {
            let method = attr(rest, "METHOD");
            if method == Some("NONE") {
                current_key = None;
            } else if method == Some("AES-128") {
                // A missing URI leaves the previous key untouched, exactly as
                // in Kotlin (the assignment only happens when a URI exists).
                if let Some(uri) = attr(rest, "URI") {
                    current_key = Some(KeyRef {
                        uri: resolve_url(base_url, uri),
                        iv_hex: attr(rest, "IV").map(str::to_string),
                    });
                }
            }
            // Unsupported methods (for example SAMPLE-AES) are ignored and
            // keep the previous key, matching the Kotlin port.
            continue;
        }

        if let Some(rest) = line.strip_prefix("#EXT-X-MAP:") {
            current_map_url = attr(rest, "URI").map(|uri| resolve_url(base_url, uri));
            current_map_range = attr(rest, "BYTERANGE").and_then(map_range_header);
            continue;
        }

        if let Some(rest) = line.strip_prefix("#EXTINF:") {
            let value = rest.split(',').next().unwrap_or("").trim();
            pending_duration = value.parse::<f64>().unwrap_or(0.0);
            continue;
        }

        if let Some(rest) = line.strip_prefix("#EXT-X-BYTERANGE:") {
            pending_range = Some(rest.trim().to_string());
            continue;
        }

        if line.is_empty() || line.starts_with('#') {
            continue;
        }

        let resolved = resolve_url(base_url, line);
        let mut range_header = None;
        if let Some(raw_range) = pending_range.take() {
            let (raw_length, raw_start) = raw_range
                .split_once('@')
                .map_or((raw_range.as_str(), ""), |(length, start)| (length, start));
            if let Some(length) = raw_length.parse::<i64>().ok().filter(|length| *length > 0) {
                // Kotlin falls back to the running offset both when '@' is
                // absent and when its value is not a number.
                let start = raw_start.parse::<i64>().ok().unwrap_or(running_offset);
                range_header = Some(format_range_header(start, length));
                running_offset = start.saturating_add(length);
            } else {
                running_offset = 0;
            }
        } else {
            // A plain segment breaks an implicit byterange continuation.
            running_offset = 0;
        }

        let sequence = media_sequence.wrapping_add(segment_index);
        let iv = current_key
            .as_ref()
            .and_then(|key| key.iv_hex.as_deref())
            .and_then(iv_from_hex)
            .unwrap_or_else(|| iv_from_sequence(sequence as u64));

        segments.push(Segment {
            ext: segment_ext(&resolved),
            url: resolved,
            duration_sec: pending_duration,
            range_header,
            key: current_key.clone(),
            iv: Some(iv),
            // Filled with the final map/key state after the loop, mirroring
            // the Kotlin post-processing pass.
            map_url: None,
            map_range: None,
            map_key: None,
            map_iv: None,
        });

        segment_index = segment_index.wrapping_add(1);
        pending_duration = 0.0;
        pending_range = None;
    }

    let map_iv = current_key
        .as_ref()
        .and_then(|key| key.iv_hex.as_deref())
        .and_then(iv_from_hex)
        .unwrap_or_else(|| iv_from_sequence(0));
    for segment in &mut segments {
        segment.map_url = current_map_url.clone();
        segment.map_range = current_map_range.clone();
        segment.map_key = current_key.clone();
        segment.map_iv = Some(map_iv);
    }

    segments
}

/// Resolves an HLS URI against a playlist URL.
///
/// Absolute `http://`/`https://` references are returned verbatim so signed
/// URLs are never rewritten. Everything else follows `java.net.URI.resolve`
/// for the forms seen in HLS: root-relative, relative, query-only,
/// protocol-relative and `..` segments. If the base is not a valid URL the
/// reference is returned unchanged.
pub fn resolve_url(base: &str, reference: &str) -> String {
    if reference.starts_with("http://") || reference.starts_with("https://") {
        return reference.to_string();
    }
    // java.net.URI.resolve("") returns the base URI.
    if reference.is_empty() {
        return base.to_string();
    }
    let Ok(base_url) = Url::parse(base) else {
        return reference.to_string();
    };
    base_url
        .join(reference)
        .map(|url| url.to_string())
        .unwrap_or_else(|_| reference.to_string())
}

/// File extension used for a downloaded segment.
///
/// The query string is ignored, matching Kotlin. `.m4s`, `.mp4` and `.cmf`
/// share the fMP4 extension `.m4s`; audio uses `.aac`; everything else `.ts`.
pub fn segment_ext(url: &str) -> String {
    let path = url.split('?').next().unwrap_or("");
    if path.ends_with(".ts") {
        ".ts".to_string()
    } else if path.ends_with(".m4s") || path.ends_with(".mp4") || path.ends_with(".cmf") {
        ".m4s".to_string()
    } else if path.ends_with(".aac") || path.ends_with(".mp3") {
        ".aac".to_string()
    } else {
        ".ts".to_string()
    }
}

/// Parses `EXT-X-KEY` IV hex.
///
/// AES-128 needs exactly 16 bytes, so only an optional `0x`/`0X` prefix
/// followed by exactly 32 hex digits is accepted. Kotlin builds an array of
/// any even length and lets the cipher reject it later; returning `None` here
/// is the typed equivalent and avoids retaining unusable IVs.
pub fn iv_from_hex(hex: &str) -> Option<[u8; 16]> {
    let clean = hex
        .strip_prefix("0x")
        .or_else(|| hex.strip_prefix("0X"))
        .unwrap_or(hex);
    if clean.len() != 32 || !clean.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return None;
    }

    let mut iv = [0_u8; 16];
    for (index, byte) in iv.iter_mut().enumerate() {
        let high = hex_nibble(clean.as_bytes()[index * 2])?;
        let low = hex_nibble(clean.as_bytes()[index * 2 + 1])?;
        *byte = (high << 4) | low;
    }
    Some(iv)
}

/// Builds the default IV for a segment: the sequence number big-endian in the
/// last eight bytes, independent of host byte order.
pub fn iv_from_sequence(sequence: u64) -> [u8; 16] {
    let mut iv = [0_u8; 16];
    iv[8..].copy_from_slice(&sequence.to_be_bytes());
    iv
}

/// Writes the local VOD playlist used after downloading all segments.
///
/// Target duration is the largest `EXTINF` (10 seconds when empty or below
/// one), truncated to whole seconds and incremented by one. Durations use
/// exactly three decimal places, like Kotlin's `"%.3f".format`.
pub fn build_local_playlist(init_name: Option<&str>, written: &[(String, f64)]) -> String {
    let max_duration = if written.is_empty() {
        10.0
    } else {
        let mut maximum = f64::NEG_INFINITY;
        for (_, duration) in written {
            if duration.is_nan() {
                maximum = f64::NAN;
                break;
            }
            if *duration > maximum {
                maximum = *duration;
            }
        }
        maximum
    };
    let target = if max_duration < 1.0 {
        10.0
    } else {
        max_duration
    };
    let target_duration = (target as i32).saturating_add(1);

    let mut playlist = String::new();
    playlist.push_str("#EXTM3U\n");
    playlist.push_str("#EXT-X-VERSION:3\n");
    playlist.push_str(&format!("#EXT-X-TARGETDURATION:{target_duration}\n"));
    playlist.push_str("#EXT-X-MEDIA-SEQUENCE:0\n");
    playlist.push_str("#EXT-X-PLAYLIST-TYPE:VOD\n");
    if let Some(init_name) = init_name {
        playlist.push_str(&format!("#EXT-X-MAP:URI=\"{init_name}\"\n"));
    }
    for (name, duration) in written {
        playlist.push_str(&format!("#EXTINF:{duration:.3}\n"));
        playlist.push_str(name);
        playlist.push('\n');
    }
    playlist.push_str("#EXT-X-ENDLIST\n");
    playlist
}

/// Decrypts AES-128-CBC data and removes PKCS#5/PKCS#7 padding.
///
/// Returns `None` for empty/non-block-aligned ciphertext or invalid padding.
/// This is the pure equivalent of the `AES/CBC/PKCS5Padding` call in Kotlin.
pub fn aes_128_cbc_decrypt(ciphertext: &[u8], key: &[u8; 16], iv: &[u8; 16]) -> Option<Vec<u8>> {
    let mut plaintext = aes_128_cbc_decrypt_raw(ciphertext, key, iv)?;
    let padding = *plaintext.last()? as usize;
    if padding == 0 || padding > 16 || padding > plaintext.len() {
        return None;
    }
    let unpadded_len = plaintext.len() - padding;
    if plaintext[unpadded_len..]
        .iter()
        .any(|byte| *byte as usize != padding)
    {
        return None;
    }
    plaintext.truncate(unpadded_len);
    Some(plaintext)
}

/// Serializes parsed segments as camelCase JSON.
///
/// Every `Segment` field is present. `key`/`mapKey` become
/// `{"uri": ..., "ivHex": ...}` objects or `null`; IV arrays become lowercase
/// hex strings or `null`.
pub fn segments_json(body: &str, base_url: &str) -> String {
    let values: Vec<Value> = parse_segments(body, base_url)
        .iter()
        .map(segment_json)
        .collect();
    serde_json::to_string(&values).unwrap_or_else(|_| "[]".to_string())
}

/// Serializes master-playlist variants as camelCase JSON.
pub fn variants_json(master_body: &str, base_url: &str) -> String {
    let values: Vec<Value> = parse_variants(master_body, base_url)
        .iter()
        .map(|variant| {
            json!({
                "url": &variant.url,
                "height": variant.height,
                "bandwidth": variant.bandwidth,
            })
        })
        .collect();
    serde_json::to_string(&values).unwrap_or_else(|_| "[]".to_string())
}

fn segment_json(segment: &Segment) -> Value {
    json!({
        "url": &segment.url,
        "ext": &segment.ext,
        // Non-finite EXTINF values cannot be represented in JSON; use zero so
        // hostile playlists cannot make serialization fail.
        "durationSec": if segment.duration_sec.is_finite() { segment.duration_sec } else { 0.0 },
        "rangeHeader": &segment.range_header,
        "key": key_json(segment.key.as_ref()),
        "iv": iv_json(segment.iv.as_ref()),
        "mapUrl": &segment.map_url,
        "mapRange": &segment.map_range,
        "mapKey": key_json(segment.map_key.as_ref()),
        "mapIv": iv_json(segment.map_iv.as_ref()),
    })
}

fn key_json(key: Option<&KeyRef>) -> Value {
    match key {
        Some(key) => json!({
            "uri": &key.uri,
            "ivHex": &key.iv_hex,
        }),
        None => Value::Null,
    }
}

fn iv_json(iv: Option<&[u8; 16]>) -> Value {
    match iv {
        Some(iv) => Value::String(hex_16(iv)),
        None => Value::Null,
    }
}

fn hex_16(bytes: &[u8; 16]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut output = String::with_capacity(32);
    for byte in bytes {
        output.push(HEX[(byte >> 4) as usize] as char);
        output.push(HEX[(byte & 0x0f) as usize] as char);
    }
    output
}

fn quality_cap_height(value: &str) -> Option<i32> {
    let number = value
        .split_once('p')
        .map(|(number, _)| number)
        .unwrap_or(value);
    number.parse::<i32>().ok()
}

fn max_variant<'a, I>(variants: I) -> Option<&'a Variant>
where
    I: IntoIterator<Item = &'a Variant>,
{
    let mut best: Option<&'a Variant> = None;
    for variant in variants {
        match best {
            None => best = Some(variant),
            // Kotlin's maxWithOrNull keeps the first element on a tie.
            Some(current)
                if (variant.height, variant.bandwidth) > (current.height, current.bandwidth) =>
            {
                best = Some(variant);
            }
            Some(_) => {}
        }
    }
    best
}

fn min_variant<'a, I>(variants: I) -> Option<&'a Variant>
where
    I: IntoIterator<Item = &'a Variant>,
{
    let mut best: Option<&'a Variant> = None;
    for variant in variants {
        match best {
            None => best = Some(variant),
            Some(current)
                if (variant.height, variant.bandwidth) < (current.height, current.bandwidth) =>
            {
                best = Some(variant);
            }
            Some(_) => {}
        }
    }
    best
}

fn find_resolution_height(attributes: &str) -> Option<u32> {
    const NEEDLE: &str = "RESOLUTION=";
    let mut offset = 0;
    while let Some(relative) = attributes[offset..].find(NEEDLE) {
        let start = offset + relative + NEEDLE.len();
        let rest = &attributes[start..];
        let width_len = rest.bytes().take_while(u8::is_ascii_digit).count();
        if width_len > 0 && rest.as_bytes().get(width_len) == Some(&b'x') {
            let height_part = &rest[width_len + 1..];
            let height_len = height_part.bytes().take_while(u8::is_ascii_digit).count();
            if height_len > 0 {
                // Kotlin parses group 2 with toIntOrNull; overflow becomes 0 and
                // does not keep looking for another RESOLUTION attribute.
                return height_part[..height_len]
                    .parse::<i32>()
                    .ok()
                    .map(|height| height.max(0) as u32);
            }
        }
        offset = start;
    }
    None
}

fn find_bandwidth(attributes: &str) -> Option<u64> {
    const NEEDLE: &str = "BANDWIDTH=";
    let mut offset = 0;
    while let Some(relative) = attributes[offset..].find(NEEDLE) {
        let start = offset + relative + NEEDLE.len();
        let rest = &attributes[start..];
        let length = rest.bytes().take_while(u8::is_ascii_digit).count();
        if length > 0 {
            // Kotlin uses toLongOrNull; overflow becomes 0.
            return rest[..length]
                .parse::<i64>()
                .ok()
                .map(|bandwidth| bandwidth.max(0) as u64);
        }
        offset = start;
    }
    None
}

/// Mirrors Kotlin's `attr`: find `NAME=` anywhere, then either the quoted value
/// (up to the next quote) or the unquoted value up to the next comma.
fn attr<'a>(line: &'a str, name: &str) -> Option<&'a str> {
    let needle = format!("{name}=");
    let (_, rest) = line.split_once(&needle)?;
    if let Some(after_quote) = rest.strip_prefix('"') {
        if let Some(end) = after_quote.find('"') {
            return Some(&after_quote[..end]);
        }
    }
    Some(rest.split(',').next().unwrap_or(rest))
}

fn find_media_sequence(body: &str) -> Option<i64> {
    const NEEDLE: &str = "#EXT-X-MEDIA-SEQUENCE:";
    let mut offset = 0;
    while let Some(relative) = body[offset..].find(NEEDLE) {
        let start = offset + relative + NEEDLE.len();
        let rest = &body[start..];
        let length = rest.bytes().take_while(u8::is_ascii_digit).count();
        if length > 0 {
            return rest[..length].parse::<i64>().ok();
        }
        offset = start;
    }
    None
}

/// `EXT-X-MAP:BYTERANGE` uses a zero offset when `@offset` is absent or bad.
fn map_range_header(raw_range: &str) -> Option<String> {
    let (raw_length, raw_start) = raw_range
        .split_once('@')
        .map_or((raw_range, ""), |(length, start)| (length, start));
    let length = raw_length.parse::<i64>().ok()?;
    if length <= 0 {
        return None;
    }
    let start = raw_start.parse::<i64>().ok().unwrap_or(0);
    Some(format_range_header(start, length))
}

fn format_range_header(start: i64, length: i64) -> String {
    format!(
        "bytes={}-{}",
        start,
        start.saturating_add(length).saturating_sub(1)
    )
}

fn hex_nibble(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => Some(byte - b'0'),
        b'a'..=b'f' => Some(byte - b'a' + 10),
        b'A'..=b'F' => Some(byte - b'A' + 10),
        _ => None,
    }
}

// --------------------------------------------------------------------------
// AES-128 (FIPS-197) + CBC + PKCS#7
// --------------------------------------------------------------------------

const SBOX: [u8; 256] = [
    0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab, 0x76,
    0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4, 0x72, 0xc0,
    0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71, 0xd8, 0x31, 0x15,
    0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2, 0xeb, 0x27, 0xb2, 0x75,
    0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6, 0xb3, 0x29, 0xe3, 0x2f, 0x84,
    0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb, 0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf,
    0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45, 0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8,
    0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5, 0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2,
    0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44, 0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
    0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a, 0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb,
    0xe0, 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79,
    0xe7, 0xc8, 0x37, 0x6d, 0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08,
    0xba, 0x78, 0x25, 0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a,
    0x70, 0x3e, 0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e,
    0xe1, 0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
    0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb, 0x16,
];

const INV_SBOX: [u8; 256] = [
    0x52, 0x09, 0x6a, 0xd5, 0x30, 0x36, 0xa5, 0x38, 0xbf, 0x40, 0xa3, 0x9e, 0x81, 0xf3, 0xd7, 0xfb,
    0x7c, 0xe3, 0x39, 0x82, 0x9b, 0x2f, 0xff, 0x87, 0x34, 0x8e, 0x43, 0x44, 0xc4, 0xde, 0xe9, 0xcb,
    0x54, 0x7b, 0x94, 0x32, 0xa6, 0xc2, 0x23, 0x3d, 0xee, 0x4c, 0x95, 0x0b, 0x42, 0xfa, 0xc3, 0x4e,
    0x08, 0x2e, 0xa1, 0x66, 0x28, 0xd9, 0x24, 0xb2, 0x76, 0x5b, 0xa2, 0x49, 0x6d, 0x8b, 0xd1, 0x25,
    0x72, 0xf8, 0xf6, 0x64, 0x86, 0x68, 0x98, 0x16, 0xd4, 0xa4, 0x5c, 0xcc, 0x5d, 0x65, 0xb6, 0x92,
    0x6c, 0x70, 0x48, 0x50, 0xfd, 0xed, 0xb9, 0xda, 0x5e, 0x15, 0x46, 0x57, 0xa7, 0x8d, 0x9d, 0x84,
    0x90, 0xd8, 0xab, 0x00, 0x8c, 0xbc, 0xd3, 0x0a, 0xf7, 0xe4, 0x58, 0x05, 0xb8, 0xb3, 0x45, 0x06,
    0xd0, 0x2c, 0x1e, 0x8f, 0xca, 0x3f, 0x0f, 0x02, 0xc1, 0xaf, 0xbd, 0x03, 0x01, 0x13, 0x8a, 0x6b,
    0x3a, 0x91, 0x11, 0x41, 0x4f, 0x67, 0xdc, 0xea, 0x97, 0xf2, 0xcf, 0xce, 0xf0, 0xb4, 0xe6, 0x73,
    0x96, 0xac, 0x74, 0x22, 0xe7, 0xad, 0x35, 0x85, 0xe2, 0xf9, 0x37, 0xe8, 0x1c, 0x75, 0xdf, 0x6e,
    0x47, 0xf1, 0x1a, 0x71, 0x1d, 0x29, 0xc5, 0x89, 0x6f, 0xb7, 0x62, 0x0e, 0xaa, 0x18, 0xbe, 0x1b,
    0xfc, 0x56, 0x3e, 0x4b, 0xc6, 0xd2, 0x79, 0x20, 0x9a, 0xdb, 0xc0, 0xfe, 0x78, 0xcd, 0x5a, 0xf4,
    0x1f, 0xdd, 0xa8, 0x33, 0x88, 0x07, 0xc7, 0x31, 0xb1, 0x12, 0x10, 0x59, 0x27, 0x80, 0xec, 0x5f,
    0x60, 0x51, 0x7f, 0xa9, 0x19, 0xb5, 0x4a, 0x0d, 0x2d, 0xe5, 0x7a, 0x9f, 0x93, 0xc9, 0x9c, 0xef,
    0xa0, 0xe0, 0x3b, 0x4d, 0xae, 0x2a, 0xf5, 0xb0, 0xc8, 0xeb, 0xbb, 0x3c, 0x83, 0x53, 0x99, 0x61,
    0x17, 0x2b, 0x04, 0x7e, 0xba, 0x77, 0xd6, 0x26, 0xe1, 0x69, 0x14, 0x63, 0x55, 0x21, 0x0c, 0x7d,
];

fn xtime(value: u8) -> u8 {
    (value << 1) ^ if value & 0x80 != 0 { 0x1b } else { 0 }
}

fn gf_mul(mut left: u8, mut right: u8) -> u8 {
    let mut product = 0_u8;
    for _ in 0..8 {
        if right & 1 != 0 {
            product ^= left;
        }
        let high_bit = left & 0x80;
        left <<= 1;
        if high_bit != 0 {
            left ^= 0x1b;
        }
        right >>= 1;
    }
    product
}

fn expand_key(key: &[u8; 16]) -> [[u8; 4]; 44] {
    let mut words = [[0_u8; 4]; 44];
    for (index, chunk) in key.chunks(4).enumerate() {
        words[index].copy_from_slice(chunk);
    }

    let mut round_constant = 1_u8;
    for index in 4..44 {
        let mut temp = words[index - 1];
        if index % 4 == 0 {
            temp = [
                SBOX[temp[1] as usize],
                SBOX[temp[2] as usize],
                SBOX[temp[3] as usize],
                SBOX[temp[0] as usize],
            ];
            temp[0] ^= round_constant;
            round_constant = xtime(round_constant);
        }
        for byte in 0..4 {
            words[index][byte] = words[index - 4][byte] ^ temp[byte];
        }
    }
    words
}

fn add_round_key(state: &mut [u8; 16], round_keys: &[[u8; 4]; 44], round: usize) {
    for column in 0..4 {
        for row in 0..4 {
            state[row + 4 * column] ^= round_keys[round * 4 + column][row];
        }
    }
}

fn inv_shift_rows(state: &mut [u8; 16]) {
    let input = *state;
    for row in 0..4 {
        for column in 0..4 {
            state[row + 4 * column] = input[row + 4 * ((column + 4 - row) % 4)];
        }
    }
}

fn inv_sub_bytes(state: &mut [u8; 16]) {
    for byte in state {
        *byte = INV_SBOX[*byte as usize];
    }
}

fn inv_mix_columns(state: &mut [u8; 16]) {
    for column in 0..4 {
        let base = column * 4;
        let a0 = state[base];
        let a1 = state[base + 1];
        let a2 = state[base + 2];
        let a3 = state[base + 3];
        state[base] = gf_mul(a0, 14) ^ gf_mul(a1, 11) ^ gf_mul(a2, 13) ^ gf_mul(a3, 9);
        state[base + 1] = gf_mul(a0, 9) ^ gf_mul(a1, 14) ^ gf_mul(a2, 11) ^ gf_mul(a3, 13);
        state[base + 2] = gf_mul(a0, 13) ^ gf_mul(a1, 9) ^ gf_mul(a2, 14) ^ gf_mul(a3, 11);
        state[base + 3] = gf_mul(a0, 11) ^ gf_mul(a1, 13) ^ gf_mul(a2, 9) ^ gf_mul(a3, 14);
    }
}

fn aes_128_decrypt_block(block: &[u8; 16], round_keys: &[[u8; 4]; 44]) -> [u8; 16] {
    let mut state = *block;
    add_round_key(&mut state, round_keys, 10);
    for round in (1..10).rev() {
        inv_shift_rows(&mut state);
        inv_sub_bytes(&mut state);
        add_round_key(&mut state, round_keys, round);
        inv_mix_columns(&mut state);
    }
    inv_shift_rows(&mut state);
    inv_sub_bytes(&mut state);
    add_round_key(&mut state, round_keys, 0);
    state
}

fn aes_128_cbc_decrypt_raw(ciphertext: &[u8], key: &[u8; 16], iv: &[u8; 16]) -> Option<Vec<u8>> {
    if ciphertext.is_empty() || !ciphertext.len().is_multiple_of(16) {
        return None;
    }

    let round_keys = expand_key(key);
    let mut previous = *iv;
    let mut plaintext = Vec::with_capacity(ciphertext.len());
    for chunk in ciphertext.chunks(16) {
        let mut block = [0_u8; 16];
        block.copy_from_slice(chunk);
        let decrypted = aes_128_decrypt_block(&block, &round_keys);
        for index in 0..16 {
            plaintext.push(decrypted[index] ^ previous[index]);
        }
        previous = block;
    }
    Some(plaintext)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    const MASTER_BASE: &str = "https://cdn.example/hls/master.m3u8";

    fn variant_master() -> String {
        [
            "#EXTM3U",
            "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360",
            "360/index.m3u8",
            "",
            "# a comment between a tag and its URI",
            "#EXT-X-STREAM-INF:RESOLUTION=1280x720,BANDWIDTH=2500000",
            "720/index.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080",
            "1080/index.m3u8",
        ]
        .join("\n")
    }

    fn bytes_from_hex(input: &str) -> Vec<u8> {
        let clean = input.strip_prefix("0x").unwrap_or(input);
        assert_eq!(clean.len() % 2, 0, "hex test vector must have full bytes");
        (0..clean.len() / 2)
            .map(|index| {
                u8::from_str_radix(&clean[index * 2..index * 2 + 2], 16)
                    .expect("valid hex test vector")
            })
            .collect()
    }

    fn array16(input: &str) -> [u8; 16] {
        let bytes = bytes_from_hex(input);
        assert_eq!(bytes.len(), 16);
        let mut array = [0_u8; 16];
        array.copy_from_slice(&bytes);
        array
    }

    fn json_array(output: &str) -> Vec<Value> {
        let value: Value = serde_json::from_str(output).expect("valid JSON");
        value.as_array().expect("JSON array").clone()
    }

    // ------------------------------------------------------------------
    // Variant selection
    // ------------------------------------------------------------------

    #[test]
    fn pick_variant_exact_preferred_height() {
        assert_eq!(
            pick_variant(&variant_master(), MASTER_BASE, Some("720p")).as_deref(),
            Some("https://cdn.example/hls/720/index.m3u8")
        );
        assert_eq!(
            pick_variant(&variant_master(), MASTER_BASE, Some("1080p")).as_deref(),
            Some("https://cdn.example/hls/1080/index.m3u8")
        );
    }

    #[test]
    fn pick_variant_cap_below_chooses_best_not_above() {
        // 900p has no exact match, so the best rung at or below 900 wins.
        assert_eq!(
            pick_variant(&variant_master(), MASTER_BASE, Some("900p")).as_deref(),
            Some("https://cdn.example/hls/720/index.m3u8")
        );
    }

    #[test]
    fn pick_variant_cap_above_chooses_lowest_above() {
        assert_eq!(
            pick_variant(&variant_master(), MASTER_BASE, Some("240p")).as_deref(),
            Some("https://cdn.example/hls/360/index.m3u8")
        );
    }

    #[test]
    fn pick_variant_cap_ignores_unknown_heights_for_below() {
        let master = [
            "#EXTM3U",
            "#EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=0x0",
            "unknown.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=854x480",
            "480.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080",
            "1080.m3u8",
        ]
        .join("\n");
        assert_eq!(
            pick_variant(&master, MASTER_BASE, Some("720p")).as_deref(),
            Some("https://cdn.example/hls/480.m3u8")
        );
    }

    #[test]
    fn pick_variant_without_cap_uses_quality_ladder() {
        // 1080p is the highest ladder rung present, even though 1440/2160 are
        // absent and max-by-height would also pick 1080.
        let master = [
            "#EXTM3U",
            "#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=854x480",
            "480.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080",
            "1080.m3u8",
        ]
        .join("\n");
        assert_eq!(
            pick_variant(&master, MASTER_BASE, None).as_deref(),
            Some("https://cdn.example/hls/1080.m3u8")
        );
    }

    #[test]
    fn pick_variant_without_cap_falls_back_to_max_height() {
        // Neither 1080p nor any other ladder rung matches.
        let master = [
            "#EXTM3U",
            "#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=960x540",
            "540.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1600x900",
            "900.m3u8",
        ]
        .join("\n");
        assert_eq!(
            pick_variant(&master, MASTER_BASE, None).as_deref(),
            Some("https://cdn.example/hls/900.m3u8")
        );
    }

    #[test]
    fn pick_variant_bandwidth_breaks_same_height_tie() {
        let master = [
            "#EXTM3U",
            "#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1280x720",
            "low.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720",
            "high.m3u8",
        ]
        .join("\n");
        // An exact cap match keeps the first 720p variant, exactly like
        // Kotlin's firstOrNull, so use a cap between rungs to reach the
        // max-by-(height, bandwidth) rule.
        assert_eq!(
            pick_variant(&master, MASTER_BASE, Some("900p")).as_deref(),
            Some("https://cdn.example/hls/high.m3u8")
        );
        assert_eq!(
            pick_variant(&master, MASTER_BASE, Some("720p")).as_deref(),
            Some("https://cdn.example/hls/low.m3u8")
        );
    }

    #[test]
    fn pick_variant_bandwidth_tie_keeps_first() {
        let master = [
            "#EXTM3U",
            "#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1280x720",
            "first.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1280x720",
            "second.m3u8",
        ]
        .join("\n");
        assert_eq!(
            pick_variant(&master, MASTER_BASE, Some("720p")).as_deref(),
            Some("https://cdn.example/hls/first.m3u8")
        );
        // Also check maxWithOrNull tie semantics without a cap.
        assert_eq!(
            pick_variant(&master, MASTER_BASE, None).as_deref(),
            Some("https://cdn.example/hls/first.m3u8")
        );
    }

    #[test]
    fn pick_variant_higher_height_wins_before_bandwidth() {
        let master = [
            "#EXTM3U",
            "#EXT-X-STREAM-INF:BANDWIDTH=100000,RESOLUTION=1280x720",
            "720.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=99000000,RESOLUTION=854x480",
            "480.m3u8",
        ]
        .join("\n");
        assert_eq!(
            pick_variant(&master, MASTER_BASE, Some("900p")).as_deref(),
            Some("https://cdn.example/hls/720.m3u8")
        );
    }

    #[test]
    fn pick_variant_no_variants_is_none() {
        assert!(pick_variant("#EXTM3U\n#EXT-X-ENDLIST\n", MASTER_BASE, None).is_none());
        assert!(pick_variant("", MASTER_BASE, Some("1080p")).is_none());
    }

    #[test]
    fn pick_variant_skips_comments_and_blank_lines() {
        assert_eq!(
            pick_variant(&variant_master(), MASTER_BASE, Some("720p")).as_deref(),
            Some("https://cdn.example/hls/720/index.m3u8")
        );
    }

    #[test]
    fn pick_variant_resolves_relative_and_absolute_urls() {
        let master = [
            "#EXTM3U",
            "#EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720",
            "/root/720.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=2000,RESOLUTION=1920x1080",
            "https://other.example/1080.m3u8?token=a%20b",
        ]
        .join("\n");
        assert_eq!(
            pick_variant(&master, MASTER_BASE, Some("720p")).as_deref(),
            Some("https://cdn.example/root/720.m3u8")
        );
        assert_eq!(
            pick_variant(&master, MASTER_BASE, Some("1080p")).as_deref(),
            Some("https://other.example/1080.m3u8?token=a%20b")
        );
    }

    #[test]
    fn pick_variant_handles_missing_attributes() {
        let master = [
            "#EXTM3U",
            "#EXT-X-STREAM-INF:CODECS=\"avc1.4d401f\"",
            "unknown.m3u8",
        ]
        .join("\n");
        assert_eq!(
            pick_variant(&master, MASTER_BASE, None).as_deref(),
            Some("https://cdn.example/hls/unknown.m3u8")
        );
    }

    #[test]
    fn parse_variants_reads_resolution_and_bandwidth() {
        let variants = parse_variants(&variant_master(), MASTER_BASE);
        assert_eq!(variants.len(), 3);
        assert_eq!(variants[0].height, 360);
        assert_eq!(variants[0].bandwidth, 800_000);
        assert_eq!(variants[1].height, 720);
        assert_eq!(variants[1].bandwidth, 2_500_000);
        assert_eq!(variants[2].url, "https://cdn.example/hls/1080/index.m3u8");
    }

    #[test]
    fn parse_variants_ignores_stream_inf_without_uri() {
        let master = [
            "#EXTM3U",
            "#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1x240",
            "#EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=1x360",
            "360.m3u8",
        ]
        .join("\n");
        let variants = parse_variants(&master, MASTER_BASE);
        assert_eq!(variants.len(), 1);
        assert_eq!(variants[0].height, 360);
    }

    // ------------------------------------------------------------------
    // Media playlist parsing
    // ------------------------------------------------------------------

    #[test]
    fn parse_segments_basic_relative_urls_and_durations() {
        let body = [
            "#EXTM3U",
            "#EXT-X-TARGETDURATION:8",
            "#EXTINF:4.5,",
            "seg0.ts",
            "#EXTINF:8.0,title",
            "sub/seg1.ts",
        ]
        .join("\n");
        let segments = parse_segments(&body, "https://cdn.example/a/b/index.m3u8");
        assert_eq!(segments.len(), 2);
        assert_eq!(segments[0].url, "https://cdn.example/a/b/seg0.ts");
        assert_eq!(segments[0].duration_sec, 4.5);
        assert_eq!(segments[0].ext, ".ts");
        assert_eq!(segments[1].url, "https://cdn.example/a/b/sub/seg1.ts");
        assert_eq!(segments[1].duration_sec, 8.0);
        assert!(segments[0].range_header.is_none());
    }

    #[test]
    fn parse_segments_absolute_and_root_relative_urls() {
        let body = [
            "#EXTM3U",
            "https://other.example/a.ts?token=1",
            "/root/b.ts",
            "../c.ts",
        ]
        .join("\n");
        let segments = parse_segments(&body, "https://cdn.example/dir/sub/index.m3u8");
        assert_eq!(segments[0].url, "https://other.example/a.ts?token=1");
        assert_eq!(segments[1].url, "https://cdn.example/root/b.ts");
        assert_eq!(segments[2].url, "https://cdn.example/dir/c.ts");
    }

    #[test]
    fn parse_segments_missing_extinf_uses_zero_duration() {
        let body = ["#EXTM3U", "a.ts", "#EXTINF:not-a-number,", "b.ts"].join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert_eq!(segments[0].duration_sec, 0.0);
        assert_eq!(segments[1].duration_sec, 0.0);
    }

    #[test]
    fn parse_segments_key_aes_and_iv() {
        let body = [
            "#EXTM3U",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/k1.key\",IV=0x000102030405060708090A0B0C0D0E0F",
            "#EXTINF:4,",
            "seg.ts",
        ]
        .join("\n");
        let segments = parse_segments(&body, "https://cdn.example/a/index.m3u8");
        let key = segments[0].key.as_ref().expect("key");
        assert_eq!(key.uri, "https://cdn.example/a/keys/k1.key");
        assert_eq!(
            key.iv_hex.as_deref(),
            Some("0x000102030405060708090A0B0C0D0E0F")
        );
        let expected: [u8; 16] = [
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d,
            0x0e, 0x0f,
        ];
        assert_eq!(segments[0].iv, Some(expected));
        // The map key is the final active key, matching Kotlin post-processing.
        assert_eq!(segments[0].map_key, segments[0].key);
    }

    #[test]
    fn parse_segments_key_none_clears_previous_key() {
        let body = [
            "#EXTM3U",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\",IV=0x0102030405060708090a0b0c0d0e0f10",
            "a.ts",
            "#EXT-X-KEY:METHOD=NONE",
            "b.ts",
        ]
        .join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert!(segments[0].key.is_some());
        assert!(segments[1].key.is_none());
        // Without a key the IV still follows the media sequence, as in Kotlin.
        assert_eq!(segments[1].iv, Some(iv_from_sequence(1)));
    }

    #[test]
    fn parse_segments_unsupported_key_method_keeps_current_key() {
        let body = [
            "#EXTM3U",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\"",
            "a.ts",
            "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"other.key\"",
            "b.ts",
        ]
        .join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert_eq!(
            segments[1].key.as_ref().map(|key| key.uri.as_str()),
            Some("https://cdn.example/hls/k.key")
        );
    }

    #[test]
    fn parse_segments_key_without_iv_uses_media_sequence() {
        let body = [
            "#EXTM3U",
            "#EXT-X-MEDIA-SEQUENCE:7",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\"",
            "#EXTINF:4,",
            "a.ts",
            "#EXTINF:4,",
            "b.ts",
        ]
        .join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert_eq!(segments[0].iv, Some(iv_from_sequence(7)));
        assert_eq!(segments[1].iv, Some(iv_from_sequence(8)));
    }

    #[test]
    fn parse_segments_media_sequence_advances_by_segment_index() {
        let body = [
            "#EXTM3U",
            "#EXT-X-MEDIA-SEQUENCE:10",
            "a.ts",
            "b.ts",
            "c.ts",
        ]
        .join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert_eq!(segments[0].iv, Some(iv_from_sequence(10)));
        assert_eq!(segments[1].iv, Some(iv_from_sequence(11)));
        assert_eq!(segments[2].iv, Some(iv_from_sequence(12)));
    }

    #[test]
    fn parse_segments_invalid_key_iv_falls_back_to_sequence() {
        let body = [
            "#EXTM3U",
            "#EXT-X-MEDIA-SEQUENCE:3",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\",IV=not-hex",
            "a.ts",
        ]
        .join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert!(segments[0].key.is_some());
        assert_eq!(segments[0].iv, Some(iv_from_sequence(3)));
    }

    #[test]
    fn parse_segments_map_and_byterange() {
        let body = [
            "#EXTM3U",
            "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"720@0\"",
            "#EXTINF:4,",
            "seg0.m4s",
            "#EXTINF:4,",
            "seg1.m4s",
        ]
        .join("\n");
        let segments = parse_segments(&body, "https://cdn.example/a/index.m3u8");
        assert_eq!(segments.len(), 2);
        assert_eq!(
            segments[0].map_url.as_deref(),
            Some("https://cdn.example/a/init.mp4")
        );
        assert_eq!(segments[0].map_range.as_deref(), Some("bytes=0-719"));
        // Kotlin applies the final map state to every segment.
        assert_eq!(segments[1].map_url, segments[0].map_url);
        assert_eq!(segments[1].map_range, segments[0].map_range);
        assert_eq!(segments[0].ext, ".m4s");
        assert_eq!(segments[0].map_iv, Some(iv_from_sequence(0)));
    }

    #[test]
    fn parse_segments_map_byterange_defaults_to_zero_offset() {
        let body = [
            "#EXTM3U",
            "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"100\"",
            "seg.m4s",
        ]
        .join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert_eq!(segments[0].map_range.as_deref(), Some("bytes=0-99"));
    }

    #[test]
    fn parse_segments_map_ignores_invalid_byterange() {
        let body = [
            "#EXTM3U",
            "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"abc@0\"",
            "seg.m4s",
        ]
        .join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert_eq!(
            segments[0].map_url.as_deref(),
            Some("https://cdn.example/hls/init.mp4")
        );
        assert!(segments[0].map_range.is_none());
    }

    #[test]
    fn parse_segments_implicit_byterange_offsets() {
        let body = [
            "#EXTM3U",
            "#EXTINF:4,",
            "#EXT-X-BYTERANGE:1000@0",
            "seg.ts",
            "#EXTINF:4,",
            "#EXT-X-BYTERANGE:500",
            "seg.ts",
            "#EXTINF:4,",
            "plain.ts",
            "#EXTINF:4,",
            "#EXT-X-BYTERANGE:200",
            "again.ts",
        ]
        .join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert_eq!(segments[0].range_header.as_deref(), Some("bytes=0-999"));
        assert_eq!(segments[1].range_header.as_deref(), Some("bytes=1000-1499"));
        // A plain segment resets the running offset.
        assert!(segments[2].range_header.is_none());
        assert_eq!(segments[3].range_header.as_deref(), Some("bytes=0-199"));
    }

    #[test]
    fn parse_segments_explicit_byterange_offsets() {
        let body = [
            "#EXTM3U",
            "#EXTINF:4,",
            "#EXT-X-BYTERANGE:100@500",
            "seg.ts",
            "#EXTINF:4,",
            "#EXT-X-BYTERANGE:50@9000",
            "seg.ts",
        ]
        .join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert_eq!(segments[0].range_header.as_deref(), Some("bytes=500-599"));
        assert_eq!(segments[1].range_header.as_deref(), Some("bytes=9000-9049"));
    }

    #[test]
    fn parse_segments_invalid_byterange_is_ignored() {
        let body = [
            "#EXTM3U",
            "#EXTINF:4,",
            "#EXT-X-BYTERANGE:0@10",
            "a.ts",
            "#EXTINF:4,",
            "#EXT-X-BYTERANGE:not-a-number",
            "b.ts",
        ]
        .join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert!(segments[0].range_header.is_none());
        assert!(segments[1].range_header.is_none());
    }

    #[test]
    fn parse_segments_state_survives_comments_and_blank_lines() {
        let body = [
            "#EXTM3U",
            "#EXTINF:6.5,",
            "",
            "# comment",
            "#EXT-X-BYTERANGE:10@20",
            "seg.ts",
        ]
        .join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert_eq!(segments[0].duration_sec, 6.5);
        assert_eq!(segments[0].range_header.as_deref(), Some("bytes=20-29"));
    }

    #[test]
    fn parse_segments_crlf_input() {
        let body = "#EXTM3U\r\n#EXT-X-MEDIA-SEQUENCE:2\r\n#EXTINF:3.5,\r\nseg.ts\r\n";
        let segments = parse_segments(body, MASTER_BASE);
        assert_eq!(segments.len(), 1);
        assert_eq!(segments[0].duration_sec, 3.5);
        assert_eq!(segments[0].iv, Some(iv_from_sequence(2)));
    }

    #[test]
    fn parse_segments_empty_or_comments_only() {
        assert!(parse_segments("", MASTER_BASE).is_empty());
        assert!(parse_segments("#EXTM3U\n#EXT-X-ENDLIST\n", MASTER_BASE).is_empty());
    }

    #[test]
    fn segment_ext_classifies_known_types() {
        assert_eq!(segment_ext("a.ts"), ".ts");
        assert_eq!(segment_ext("a.ts?token=1"), ".ts");
        assert_eq!(segment_ext("a.m4s"), ".m4s");
        assert_eq!(segment_ext("a.mp4"), ".m4s");
        assert_eq!(segment_ext("a.cmf"), ".m4s");
        assert_eq!(segment_ext("a.aac"), ".aac");
        assert_eq!(segment_ext("a.mp3"), ".aac");
        assert_eq!(segment_ext("a.TS"), ".ts");
        assert_eq!(segment_ext("a.m4s?x=.ts"), ".m4s");
        assert_eq!(segment_ext("extensionless"), ".ts");
    }

    #[test]
    fn parse_segments_applies_ext_classification() {
        let body = ["#EXTM3U", "a.mp4?token=1", "b.aac", "c.bin"].join("\n");
        let segments = parse_segments(&body, MASTER_BASE);
        assert_eq!(segments[0].ext, ".m4s");
        assert_eq!(segments[1].ext, ".aac");
        assert_eq!(segments[2].ext, ".ts");
    }

    // ------------------------------------------------------------------
    // URL resolution
    // ------------------------------------------------------------------

    #[test]
    fn resolve_url_absolute_is_unchanged() {
        assert_eq!(
            resolve_url(MASTER_BASE, "https://other.example/a.ts?token=a%20b"),
            "https://other.example/a.ts?token=a%20b"
        );
        assert_eq!(
            resolve_url(MASTER_BASE, "http://other.example/a.ts"),
            "http://other.example/a.ts"
        );
    }

    #[test]
    fn resolve_url_relative_and_dot_forms() {
        let base = "https://cdn.example/dir/sub/index.m3u8";
        assert_eq!(
            resolve_url(base, "seg.ts"),
            "https://cdn.example/dir/sub/seg.ts"
        );
        assert_eq!(
            resolve_url(base, "./seg.ts"),
            "https://cdn.example/dir/sub/seg.ts"
        );
        assert_eq!(
            resolve_url(base, "../seg.ts"),
            "https://cdn.example/dir/seg.ts"
        );
        assert_eq!(
            resolve_url(base, "../../seg.ts"),
            "https://cdn.example/seg.ts"
        );
    }

    #[test]
    fn resolve_url_root_relative_and_protocol_relative() {
        assert_eq!(
            resolve_url(MASTER_BASE, "/root/seg.ts"),
            "https://cdn.example/root/seg.ts"
        );
        assert_eq!(
            resolve_url(MASTER_BASE, "//cdn2.example/seg.ts"),
            "https://cdn2.example/seg.ts"
        );
    }

    #[test]
    fn resolve_url_query_only_replaces_query() {
        assert_eq!(
            resolve_url("https://cdn.example/dir/index.m3u8?old=1", "?token=2"),
            "https://cdn.example/dir/index.m3u8?token=2"
        );
    }

    #[test]
    fn resolve_url_invalid_base_returns_reference() {
        assert_eq!(resolve_url("not a url", "seg.ts"), "seg.ts");
        assert_eq!(resolve_url("", "https://x/y.ts"), "https://x/y.ts");
    }

    #[test]
    fn resolve_url_empty_reference_returns_base() {
        assert_eq!(resolve_url(MASTER_BASE, ""), MASTER_BASE);
    }

    // ------------------------------------------------------------------
    // IV helpers
    // ------------------------------------------------------------------

    #[test]
    fn iv_from_hex_accepts_prefix_and_case() {
        let expected: [u8; 16] = [
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d,
            0x0e, 0x0f,
        ];
        assert_eq!(
            iv_from_hex("0x000102030405060708090A0B0C0D0E0F"),
            Some(expected)
        );
        assert_eq!(
            iv_from_hex("0X000102030405060708090a0b0c0d0e0f"),
            Some(expected)
        );
        assert_eq!(
            iv_from_hex("000102030405060708090a0b0c0d0e0f"),
            Some(expected)
        );
    }

    #[test]
    fn iv_from_hex_rejects_wrong_length_and_non_hex() {
        assert!(iv_from_hex("000102030405060708090a0b0c0d0e").is_none()); // 31
        assert!(iv_from_hex("000102030405060708090a0b0c0d0e0f00").is_none()); // 34
        assert!(iv_from_hex("0x000102030405060708090a0b0c0d0e0").is_none()); // 31 after prefix
        assert!(iv_from_hex("000102030405060708090a0b0c0d0e0g").is_none());
        assert!(iv_from_hex("").is_none());
        assert!(iv_from_hex("0x").is_none());
    }

    #[test]
    fn iv_from_sequence_is_big_endian_in_last_eight_bytes() {
        assert_eq!(iv_from_sequence(0), [0_u8; 16]);
        assert_eq!(
            iv_from_sequence(0x0102030405060708),
            [0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8]
        );
        assert_eq!(
            iv_from_sequence(u64::MAX),
            [0, 0, 0, 0, 0, 0, 0, 0, 255, 255, 255, 255, 255, 255, 255, 255]
        );
    }

    // ------------------------------------------------------------------
    // Local playlist
    // ------------------------------------------------------------------

    #[test]
    fn build_local_playlist_formats_duration_and_target() {
        let written = vec![
            ("seg_0000.ts".to_string(), 4.5),
            ("seg_0001.ts".to_string(), 6.25),
        ];
        assert_eq!(
            build_local_playlist(None, &written),
            "#EXTM3U\n\
             #EXT-X-VERSION:3\n\
             #EXT-X-TARGETDURATION:7\n\
             #EXT-X-MEDIA-SEQUENCE:0\n\
             #EXT-X-PLAYLIST-TYPE:VOD\n\
             #EXTINF:4.500\n\
             seg_0000.ts\n\
             #EXTINF:6.250\n\
             seg_0001.ts\n\
             #EXT-X-ENDLIST\n"
        );
    }

    #[test]
    fn build_local_playlist_includes_init_map() {
        let written = vec![("seg_0000.m4s".to_string(), 2.0)];
        let playlist = build_local_playlist(Some("init.m4s"), &written);
        assert!(playlist.contains("#EXT-X-MAP:URI=\"init.m4s\"\n"));
        assert!(playlist.contains("#EXT-X-TARGETDURATION:3\n"));
        assert!(playlist.contains("#EXTINF:2.000\n"));
    }

    #[test]
    fn build_local_playlist_empty_uses_ten_seconds() {
        assert_eq!(
            build_local_playlist(None, &[]),
            "#EXTM3U\n\
             #EXT-X-VERSION:3\n\
             #EXT-X-TARGETDURATION:11\n\
             #EXT-X-MEDIA-SEQUENCE:0\n\
             #EXT-X-PLAYLIST-TYPE:VOD\n\
             #EXT-X-ENDLIST\n"
        );
    }

    #[test]
    fn build_local_playlist_below_one_second_uses_ten() {
        let written = vec![("a.ts".to_string(), 0.25)];
        assert!(build_local_playlist(None, &written).contains("#EXT-X-TARGETDURATION:11\n"));
        let written = vec![("a.ts".to_string(), 10.99)];
        assert!(build_local_playlist(None, &written).contains("#EXT-X-TARGETDURATION:11\n"));
        let written = vec![("a.ts".to_string(), 11.0)];
        assert!(build_local_playlist(None, &written).contains("#EXT-X-TARGETDURATION:12\n"));
    }

    // ------------------------------------------------------------------
    // JSON
    // ------------------------------------------------------------------

    #[test]
    fn variants_json_serializes_all_fields() {
        let output = variants_json(&variant_master(), MASTER_BASE);
        let values = json_array(&output);
        assert_eq!(values.len(), 3);
        assert_eq!(values[0]["url"], "https://cdn.example/hls/360/index.m3u8");
        assert_eq!(values[0]["height"], 360);
        assert_eq!(values[0]["bandwidth"], 800_000);
        assert_eq!(values[2]["height"], 1080);
        assert_eq!(values[2]["bandwidth"], 5_000_000);
    }

    #[test]
    fn segments_json_serializes_keys_ivs_and_nulls() {
        let body = [
            "#EXTM3U",
            "#EXT-X-MEDIA-SEQUENCE:5",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\",IV=0x000102030405060708090a0b0c0d0e0f",
            "#EXT-X-MAP:URI=\"init.mp4\",BYTERANGE=\"720@0\"",
            "#EXTINF:4.25,",
            "seg.m4s",
        ]
        .join("\n");
        let output = segments_json(&body, "https://cdn.example/a/index.m3u8");
        let values = json_array(&output);
        assert_eq!(values.len(), 1);
        let segment = &values[0];
        assert_eq!(segment["url"], "https://cdn.example/a/seg.m4s");
        assert_eq!(segment["ext"], ".m4s");
        assert_eq!(segment["durationSec"], 4.25);
        assert_eq!(Value::Null, segment["rangeHeader"]);
        assert_eq!(segment["key"]["uri"], "https://cdn.example/a/k.key");
        assert_eq!(
            segment["key"]["ivHex"],
            "0x000102030405060708090a0b0c0d0e0f"
        );
        assert_eq!(segment["iv"], "000102030405060708090a0b0c0d0e0f");
        assert_eq!(segment["mapUrl"], "https://cdn.example/a/init.mp4");
        assert_eq!(segment["mapRange"], "bytes=0-719");
        assert_eq!(segment["mapKey"]["uri"], "https://cdn.example/a/k.key");
        assert_eq!(segment["mapIv"], "000102030405060708090a0b0c0d0e0f");
    }

    #[test]
    fn segments_json_preserves_null_map_and_key() {
        let body = ["#EXTM3U", "#EXTINF:1,", "seg.ts"].join("\n");
        let output = segments_json(&body, MASTER_BASE);
        let values = json_array(&output);
        let segment = &values[0];
        assert_eq!(Value::Null, segment["key"]);
        assert_eq!(Value::Null, segment["mapUrl"]);
        assert_eq!(Value::Null, segment["mapRange"]);
        assert_eq!(Value::Null, segment["mapKey"]);
        // Kotlin fills mapIv with ivFromSequence(0) even without a map.
        assert_eq!(segment["mapIv"], "00000000000000000000000000000000");
        assert_eq!(segment["iv"], "00000000000000000000000000000000");
    }

    #[test]
    fn json_helpers_return_empty_arrays() {
        assert_eq!(variants_json("", MASTER_BASE), "[]");
        assert_eq!(segments_json("", MASTER_BASE), "[]");
    }

    // ------------------------------------------------------------------
    // AES-128
    // ------------------------------------------------------------------

    #[test]
    fn aes_fips_197_decrypts_known_block() {
        // FIPS-197 Appendix C.1 AES-128 vector.
        let key = array16("000102030405060708090a0b0c0d0e0f");
        let plaintext = array16("00112233445566778899aabbccddeeff");
        let ciphertext = array16("69c4e0d86a7b0430d8cdb78070b4c55a");
        let round_keys = expand_key(&key);
        assert_eq!(aes_128_decrypt_block(&ciphertext, &round_keys), plaintext);
    }

    #[test]
    fn aes_sp800_38a_cbc_decrypts_official_vector() {
        // NIST SP 800-38A, F.2.2 CBC-AES128.Decrypt.
        let key = array16("2b7e151628aed2a6abf7158809cf4f3c");
        let iv = array16("000102030405060708090a0b0c0d0e0f");
        let ciphertext = bytes_from_hex(
            "7649abac8119b246cee98e9b12e9197d\
             5086cb9b507219ee95db113a917678b2\
             73bed6b8e3c1743b7116e69e22229516\
             3ff1caa1681fac09120eca307586e1a7",
        );
        let expected = bytes_from_hex(
            "6bc1bee22e409f96e93d7e117393172a\
             ae2d8a571e03ac9c9eb76fac45af8e51\
             30c81c46a35ce411e5fbc1191a0a52ef\
             f69f2445df4f9b17ad2b417be66c3710",
        );
        assert_eq!(
            aes_128_cbc_decrypt_raw(&ciphertext, &key, &iv),
            Some(expected)
        );
    }

    #[test]
    fn aes_cbc_pkcs7_decrypts_external_vectors() {
        // Generated with .NET AES-CBC/PKCS7, plaintext lengths 28 and 18.
        let key = array16("2b7e151628aed2a6abf7158809cf4f3c");
        let iv = array16("000102030405060708090a0b0c0d0e0f");
        let ciphertext = bytes_from_hex(
            "3a44f8be91f8c30fe8132a8b32787408\
             7b9b6a46273714a710e0d1ad0de3ed74",
        );
        assert_eq!(
            aes_128_cbc_decrypt(&ciphertext, &key, &iv),
            Some(b"Kinoshka AES-128 HLS segment".to_vec())
        );

        let key = array16("000102030405060708090a0b0c0d0e0f");
        let iv = [0_u8; 16];
        let ciphertext = bytes_from_hex(
            "ebe5324e3a8e37b5b35a7d38091d5fd6\
             f35f712d2f633303713ed51e07f69324",
        );
        assert_eq!(
            aes_128_cbc_decrypt(&ciphertext, &key, &iv),
            Some(b"PKCS7 padding test".to_vec())
        );
    }

    #[test]
    fn aes_cbc_pkcs7_strips_full_block_padding() {
        // Generated with .NET AES-CBC/PKCS7, exactly 16 plaintext bytes.
        let key = array16("000102030405060708090a0b0c0d0e0f");
        let iv = array16("0f0e0d0c0b0a09080706050403020100");
        let ciphertext = bytes_from_hex(
            "ff14dbe405cc0ee24d0de41289f0fc98\
             8680054fc9016bbf4f4067cd27826cdb",
        );
        assert_eq!(
            aes_128_cbc_decrypt(&ciphertext, &key, &iv),
            Some(b"0123456789abcdef".to_vec())
        );
    }

    #[test]
    fn aes_cbc_rejects_bad_ciphertext_length() {
        let key = [0_u8; 16];
        let iv = [0_u8; 16];
        assert!(aes_128_cbc_decrypt(&[], &key, &iv).is_none());
        assert!(aes_128_cbc_decrypt(&[0_u8; 15], &key, &iv).is_none());
        assert!(aes_128_cbc_decrypt(&[0_u8; 17], &key, &iv).is_none());
        assert!(aes_128_cbc_decrypt(&[0_u8; 31], &key, &iv).is_none());
    }

    #[test]
    fn aes_cbc_rejects_invalid_padding() {
        // FIPS plaintext ends in 0xff, so PKCS#7 padding is invalid.
        let key = array16("000102030405060708090a0b0c0d0e0f");
        let ciphertext = bytes_from_hex("69c4e0d86a7b0430d8cdb78070b4c55a");
        assert!(aes_128_cbc_decrypt(&ciphertext, &key, &[0_u8; 16]).is_none());
    }

    #[test]
    fn aes_cbc_official_vector_is_not_valid_pkcs7() {
        // The NIST CBC plaintext ends in 0x10 but the preceding bytes are not
        // all 0x10, so unpadding must reject it even though raw CBC is correct.
        let key = array16("2b7e151628aed2a6abf7158809cf4f3c");
        let iv = array16("000102030405060708090a0b0c0d0e0f");
        let ciphertext = bytes_from_hex(
            "7649abac8119b246cee98e9b12e9197d\
             5086cb9b507219ee95db113a917678b2\
             73bed6b8e3c1743b7116e69e22229516\
             3ff1caa1681fac09120eca307586e1a7",
        );
        assert!(aes_128_cbc_decrypt(&ciphertext, &key, &iv).is_none());
    }
}

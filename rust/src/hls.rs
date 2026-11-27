//! HLS playlist parsing shared by the proxy, source resolvers and downloads.
//!
//! Kept dependency-light: `url` for relative URI resolution, plain parsing for
//! master/media playlists. This module is intentionally independent from the
//! proxy server so it can be tested and reused on desktop and Android.
//!
//! Supported master tags: `EXT-X-STREAM-INF` with `BANDWIDTH`,
//! `AVERAGE-BANDWIDTH`, `RESOLUTION` and `CODECS`.
//!
//! Supported media tags: `EXTINF`, `EXT-X-TARGETDURATION`,
//! `EXT-X-MEDIA-SEQUENCE`, `EXT-X-ENDLIST`, `EXT-X-KEY` (single key,
//! `METHOD=NONE` clears it), `EXT-X-BYTERANGE`, `EXT-X-DISCONTINUITY`.
//!
//! Deliberately ignored for now: `EXT-X-MAP` (fMP4 init segments), LL-HLS
//! (`EXT-X-PART`, `EXT-X-PRELOAD-HINT`, ...), `EXT-X-PROGRAM-DATE-TIME`,
//! multiple key formats and `EXT-X-I-FRAME-STREAM-INF`. Parsing is total:
//! garbage yields empty results instead of panicking.

#![allow(dead_code)]

use std::collections::HashMap;
use url::Url;

/// One concrete rendition advertised by a master playlist.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct HlsVariant {
    pub bandwidth: u64,
    pub average_bandwidth: Option<u64>,
    pub width: Option<u32>,
    pub height: Option<u32>,
    /// Raw `CODECS` attribute (comma-separated RFC 6381 values).
    pub codecs: Option<String>,
    /// Absolute URI resolved against the playlist URL when possible.
    pub uri: String,
}

/// Encryption parameters declared by `EXT-X-KEY`. The URI is kept as written
/// by the playlist; resolve it against the media playlist URL with
/// [`resolve_uri`].
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct HlsKey {
    pub method: String,
    pub uri: Option<String>,
    /// IV verbatim, usually `0x` followed by 32 hex digits.
    pub iv: Option<String>,
}

/// A media segment sub-range. `offset` is resolved while parsing: an omitted
/// `@offset` continues after the previous sub-range of the same URI.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct ByteRange {
    pub length: u64,
    pub offset: u64,
}

/// One media segment. `uri` is kept as written by the playlist; resolve it
/// against the media playlist URL with [`resolve_uri`].
#[derive(Clone, Debug, Default, PartialEq)]
pub struct HlsSegment {
    pub duration: f64,
    pub uri: String,
    pub byte_range: Option<ByteRange>,
    pub key: Option<HlsKey>,
    /// True when `EXT-X-DISCONTINUITY` preceded this segment.
    pub discontinuity: bool,
}

/// Parsed media playlist. `target_duration` and `media_sequence` stay zero
/// when the corresponding tag is absent.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct HlsMediaPlaylist {
    pub target_duration: u64,
    pub media_sequence: u64,
    pub segments: Vec<HlsSegment>,
    /// True when `EXT-X-ENDLIST` was present.
    pub end_list: bool,
}

impl HlsMediaPlaylist {
    /// Playlists without `EXT-X-ENDLIST` may still grow (live or event).
    pub fn is_live(&self) -> bool {
        !self.end_list
    }
}

/// Parses every `EXT-X-STREAM-INF` entry from a master playlist.
///
/// URIs are resolved against `base_url`; malformed variants are kept with
/// whatever attributes could be parsed (missing bandwidth becomes zero).
/// Returns an empty vector for non-master input.
pub fn parse_master(text: &str, base_url: &str) -> Vec<HlsVariant> {
    let mut variants = Vec::new();
    let mut pending: Option<Vec<(&str, &str)>> = None;

    for raw_line in text.strip_prefix('\u{feff}').unwrap_or(text).lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if let Some(value) = tag_value(line, "#EXT-X-STREAM-INF:") {
            pending = Some(parse_attributes(value));
            continue;
        }
        if line.starts_with('#') {
            continue;
        }
        // Per the spec the URI follows its STREAM-INF tag; comments and blank
        // lines in between are tolerated.
        if let Some(attributes) = pending.take() {
            let uri = resolve_uri(base_url, unquote(line));
            if !uri.is_empty() {
                variants.push(build_variant(&attributes, uri));
            }
        }
    }

    variants
}

/// Parses a media playlist. Never fails: malformed tags and URI lines are
/// skipped, so garbage produces an empty playlist.
pub fn parse_media(text: &str) -> HlsMediaPlaylist {
    let mut playlist = HlsMediaPlaylist::default();
    let mut pending_duration: Option<f64> = None;
    let mut pending_byte_range: Option<(u64, Option<u64>)> = None;
    let mut pending_discontinuity = false;
    let mut current_key: Option<HlsKey> = None;
    let mut range_ends: HashMap<String, u64> = HashMap::new();

    for raw_line in text.strip_prefix('\u{feff}').unwrap_or(text).lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }

        if let Some(value) = tag_value(line, "#EXTINF:") {
            pending_duration = parse_duration(value);
            continue;
        }
        if let Some(value) = tag_value(line, "#EXT-X-TARGETDURATION:") {
            if let Some(value) = parse_u64(value) {
                playlist.target_duration = value;
            }
            continue;
        }
        if let Some(value) = tag_value(line, "#EXT-X-MEDIA-SEQUENCE:") {
            if let Some(value) = parse_u64(value) {
                playlist.media_sequence = value;
            }
            continue;
        }
        if let Some(value) = tag_value(line, "#EXT-X-BYTERANGE:") {
            pending_byte_range = parse_byte_range(value);
            continue;
        }
        if let Some(value) = tag_value(line, "#EXT-X-KEY:") {
            update_key(&mut current_key, value);
            continue;
        }
        if is_tag(line, "#EXT-X-DISCONTINUITY") {
            // Applies to the next media segment; keep it across comments.
            pending_discontinuity = true;
            continue;
        }
        if is_tag(line, "#EXT-X-ENDLIST") {
            playlist.end_list = true;
            continue;
        }
        if line.starts_with('#') {
            continue;
        }

        // A URI only belongs to a segment when EXTINF precedes it. This also
        // keeps plain text garbage from turning into segments.
        let Some(duration) = pending_duration.take() else {
            continue;
        };
        let uri = unquote(line);
        if uri.is_empty() {
            continue;
        }

        let byte_range = match pending_byte_range.take() {
            Some((length, offset)) => {
                let offset = offset.or_else(|| range_ends.get(uri).copied()).unwrap_or(0);
                range_ends.insert(uri.to_string(), offset.saturating_add(length));
                Some(ByteRange { length, offset })
            }
            None => {
                range_ends.remove(uri);
                None
            }
        };

        playlist.segments.push(HlsSegment {
            duration,
            uri: uri.to_string(),
            byte_range,
            key: current_key.clone(),
            discontinuity: std::mem::take(&mut pending_discontinuity),
        });
    }

    playlist
}

/// Picks the best variant that fits `max_height`.
///
/// Without a cap the highest resolution wins, then the highest bandwidth.
/// With a cap only variants whose declared height is at or below it are
/// considered; variants without `RESOLUTION` remain eligible because their
/// height is unknown. If every declared height is above the cap, returns
/// `None` — callers can retry without a cap.
pub fn pick_variant(variants: &[HlsVariant], max_height: Option<u32>) -> Option<&HlsVariant> {
    variants
        .iter()
        .filter(|variant| match max_height {
            Some(max_height) => variant.height.is_none_or(|height| height <= max_height),
            None => true,
        })
        .max_by_key(|variant| {
            (
                variant.height.unwrap_or(0),
                variant.bandwidth,
                variant.average_bandwidth.unwrap_or(0),
            )
        })
}

/// Resolves `uri` against `base_url` using the `url` crate.
///
/// Handles absolute, protocol-relative, absolute-path and relative URIs.
/// Absolute URIs are returned verbatim to avoid rewriting signed queries.
/// When the base cannot be parsed the URI is returned unchanged.
pub fn resolve_uri(base_url: &str, uri: &str) -> String {
    let uri = unquote(uri);
    if uri.is_empty() {
        return String::new();
    }
    if Url::parse(uri).is_ok() {
        return uri.to_string();
    }
    let Ok(base) = Url::parse(base_url) else {
        return uri.to_string();
    };
    base.join(uri)
        .map(|resolved| resolved.to_string())
        .unwrap_or_else(|_| uri.to_string())
}

fn build_variant(attributes: &[(&str, &str)], uri: String) -> HlsVariant {
    let (width, height) = find_attribute(attributes, "RESOLUTION")
        .map(parse_resolution)
        .unwrap_or((None, None));
    HlsVariant {
        bandwidth: find_attribute(attributes, "BANDWIDTH")
            .and_then(parse_u64)
            .unwrap_or(0),
        average_bandwidth: find_attribute(attributes, "AVERAGE-BANDWIDTH").and_then(parse_u64),
        width,
        height,
        codecs: find_attribute(attributes, "CODECS").map(str::to_string),
        uri,
    }
}

fn update_key(current: &mut Option<HlsKey>, value: &str) {
    let attributes = parse_attributes(value);
    let Some(method) = find_attribute(&attributes, "METHOD") else {
        return;
    };
    if method.eq_ignore_ascii_case("NONE") {
        *current = None;
        return;
    }
    *current = Some(HlsKey {
        method: method.to_string(),
        uri: find_attribute(&attributes, "URI").map(str::to_string),
        iv: find_attribute(&attributes, "IV").map(str::to_string),
    });
}

/// Splits `KEY=value,KEY="value,with,commas"` while respecting quotes.
fn parse_attributes(input: &str) -> Vec<(&str, &str)> {
    let mut attributes = Vec::new();
    let mut quoted = false;
    let mut start = 0;
    for (index, byte) in input.bytes().enumerate() {
        match byte {
            b'"' => quoted = !quoted,
            b',' if !quoted => {
                push_attribute(&input[start..index], &mut attributes);
                start = index + 1;
            }
            _ => {}
        }
    }
    push_attribute(&input[start..], &mut attributes);
    attributes
}

fn push_attribute<'a>(raw: &'a str, out: &mut Vec<(&'a str, &'a str)>) {
    let Some((name, value)) = raw.split_once('=') else {
        return;
    };
    let name = name.trim();
    let value = unquote(value);
    if name.is_empty() || value.is_empty() {
        return;
    }
    out.push((name, value));
}

fn find_attribute<'a>(attributes: &'a [(&'a str, &'a str)], name: &str) -> Option<&'a str> {
    attributes
        .iter()
        .find(|(key, _)| key.eq_ignore_ascii_case(name))
        .map(|(_, value)| *value)
}

/// Case-insensitive tag lookup that returns the text after `tag`.
fn tag_value<'a>(line: &'a str, tag: &str) -> Option<&'a str> {
    let head = line.get(..tag.len())?;
    if head.eq_ignore_ascii_case(tag) {
        Some(&line[tag.len()..])
    } else {
        None
    }
}

fn is_tag(line: &str, tag: &str) -> bool {
    line.len() == tag.len() && line.eq_ignore_ascii_case(tag)
}

fn unquote(value: &str) -> &str {
    let value = value.trim();
    if let Some(inner) = value
        .strip_prefix('"')
        .and_then(|rest| rest.strip_suffix('"'))
    {
        inner
    } else {
        value
    }
}

fn parse_u64(value: &str) -> Option<u64> {
    value.trim().parse().ok()
}

fn parse_resolution(value: &str) -> (Option<u32>, Option<u32>) {
    let Some((width, height)) = value.split_once('x').or_else(|| value.split_once('X')) else {
        return (None, None);
    };
    (width.trim().parse().ok(), height.trim().parse().ok())
}

fn parse_duration(value: &str) -> Option<f64> {
    let raw = value.split(',').next()?.trim();
    let duration = raw.parse::<f64>().ok()?;
    (duration.is_finite() && duration >= 0.0).then_some(duration)
}

/// Returns `(length, optional offset)`; the offset may be omitted by the
/// playlist and is resolved later against the previous segment.
fn parse_byte_range(value: &str) -> Option<(u64, Option<u64>)> {
    match value.split_once('@') {
        Some((length, offset)) => Some((parse_u64(length)?, Some(parse_u64(offset)?))),
        None => Some((parse_u64(value)?, None)),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const MASTER: &str = r#"#EXTM3U
#EXT-X-VERSION:3

#EXT-X-STREAM-INF:BANDWIDTH=800000,AVERAGE-BANDWIDTH=750000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
720p/index.m3u8

#EXT-X-STREAM-INF:BANDWIDTH=3500000,AVERAGE-BANDWIDTH=3200000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2"
//cdn2.example/vod/1080p/index.m3u8

# comment between entries is ignored
#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=854x480
../480p/index.m3u8?token=abc
"#;

    const MEDIA: &str = r#"#EXTM3U
#EXT-X-VERSION:6
#EXT-X-TARGETDURATION:6
#EXT-X-MEDIA-SEQUENCE:42
#EXT-X-KEY:METHOD=AES-128,URI="keys/k1.bin",IV=0x0123456789abcdef0123456789abcdef
#EXTINF:6.006,
seg0.ts
#EXT-X-BYTERANGE:1000@0
#EXTINF:6.006,
seg1.ts
#EXT-X-BYTERANGE:500
#EXTINF:6.006,
seg1.ts
#EXT-X-DISCONTINUITY
#EXTINF:4.004,
seg2.ts
#EXT-X-ENDLIST
"#;

    #[test]
    fn parses_master_variants_and_resolves_uris() {
        let variants = parse_master(MASTER, "https://cdn.example/live/master.m3u8");
        assert_eq!(variants.len(), 3);

        let first = &variants[0];
        assert_eq!(first.bandwidth, 800_000);
        assert_eq!(first.average_bandwidth, Some(750_000));
        assert_eq!((first.width, first.height), (Some(1280), Some(720)));
        assert_eq!(first.codecs.as_deref(), Some("avc1.4d401f,mp4a.40.2"));
        assert_eq!(first.uri, "https://cdn.example/live/720p/index.m3u8");

        let second = &variants[1];
        assert_eq!(second.height, Some(1080));
        assert_eq!(second.uri, "https://cdn2.example/vod/1080p/index.m3u8");

        let third = &variants[2];
        assert_eq!(third.average_bandwidth, None);
        assert_eq!((third.width, third.height), (Some(854), Some(480)));
        assert_eq!(third.uri, "https://cdn.example/480p/index.m3u8?token=abc");
    }

    #[test]
    fn parses_media_key_byterange_and_discontinuity() {
        let playlist = parse_media(MEDIA);
        assert_eq!(playlist.target_duration, 6);
        assert_eq!(playlist.media_sequence, 42);
        assert!(playlist.end_list);
        assert!(!playlist.is_live());
        assert_eq!(playlist.segments.len(), 4);

        let first = &playlist.segments[0];
        assert!((first.duration - 6.006).abs() < f64::EPSILON);
        assert_eq!(first.uri, "seg0.ts");
        assert_eq!(first.byte_range, None);
        assert!(!first.discontinuity);
        let key = first.key.as_ref().expect("key inherited by segment");
        assert_eq!(key.method, "AES-128");
        assert_eq!(key.uri.as_deref(), Some("keys/k1.bin"));
        assert_eq!(
            key.iv.as_deref(),
            Some("0x0123456789abcdef0123456789abcdef")
        );

        assert_eq!(
            playlist.segments[1].byte_range,
            Some(ByteRange {
                length: 1000,
                offset: 0
            })
        );
        assert_eq!(
            playlist.segments[2].byte_range,
            Some(ByteRange {
                length: 500,
                offset: 1000
            })
        );
        assert!(playlist.segments[2].key.is_some());
        assert!(!playlist.segments[2].discontinuity);

        let last = &playlist.segments[3];
        assert_eq!(last.uri, "seg2.ts");
        assert_eq!(last.byte_range, None);
        assert!(last.discontinuity);
        assert!((last.duration - 4.004).abs() < f64::EPSILON);
        assert!(last.key.is_some());
    }

    #[test]
    fn method_none_clears_the_key() {
        let playlist = parse_media(
            "#EXTM3U\n\
             #EXT-X-KEY:METHOD=AES-128,URI=\"k.bin\"\n\
             #EXTINF:1,\n\
             a.ts\n\
             #EXT-X-KEY:METHOD=NONE\n\
             #EXTINF:1,\n\
             b.ts\n",
        );
        assert_eq!(playlist.segments.len(), 2);
        assert!(playlist.segments[0].key.is_some());
        assert!(playlist.segments[1].key.is_none());
    }

    #[test]
    fn live_playlist_without_endlist_is_live() {
        let playlist = parse_media(
            "#EXTM3U\r\n\
             #EXT-X-TARGETDURATION:10\r\n\
             #EXT-X-MEDIA-SEQUENCE:7\r\n\
             #EXTINF:9.5,\r\n\
             live1.ts\r\n\
             #EXTINF:9.5,\r\n\
             live2.ts\r\n",
        );
        assert!(playlist.is_live());
        assert!(!playlist.end_list);
        assert_eq!(playlist.target_duration, 10);
        assert_eq!(playlist.media_sequence, 7);
        assert_eq!(playlist.segments.len(), 2);
        assert_eq!(playlist.segments[0].uri, "live1.ts");
        assert_eq!(playlist.segments[1].uri, "live2.ts");
    }

    #[test]
    fn garbage_yields_empty_results_without_panicking() {
        let garbage =
            "this is not a playlist\n<html><body>404</body></html>\n#EXT-X-UNKNOWN:1\n???";
        assert!(parse_master(garbage, "not a url").is_empty());
        let playlist = parse_media(garbage);
        assert!(playlist.segments.is_empty());
        assert_eq!(playlist.target_duration, 0);
        assert_eq!(playlist.media_sequence, 0);
        assert!(!playlist.end_list);
        assert!(pick_variant(&[], Some(720)).is_none());
    }

    #[test]
    fn malformed_tags_are_skipped() {
        let malformed = "#EXTM3U\n\
             #EXT-X-STREAM-INF:BANDWIDTH=abc,RESOLUTION=bad\n\
             \n\
             #EXTINF:not-a-number,\n\
             bad.ts\n\
             #EXT-X-BYTERANGE:x@y\n\
             #EXT-X-KEY:METHOD=\n\
             #EXT-X-ENDLIST\n";
        let variants = parse_master(malformed, "https://cdn.example/master.m3u8");
        assert_eq!(variants.len(), 1);
        assert_eq!(variants[0].bandwidth, 0);
        assert_eq!((variants[0].width, variants[0].height), (None, None));
        assert_eq!(variants[0].uri, "https://cdn.example/bad.ts");

        let playlist = parse_media(malformed);
        assert!(playlist.segments.is_empty());
        assert!(playlist.end_list);
    }

    #[test]
    fn pick_variant_respects_height_cap() {
        let variants = parse_master(MASTER, "https://cdn.example/live/master.m3u8");
        assert_eq!(
            pick_variant(&variants, None).and_then(|variant| variant.height),
            Some(1080)
        );
        assert_eq!(
            pick_variant(&variants, Some(720)).and_then(|variant| variant.height),
            Some(720)
        );
        assert_eq!(
            pick_variant(&variants, Some(500)).and_then(|variant| variant.height),
            Some(480)
        );
        assert!(pick_variant(&variants, Some(100)).is_none());
        assert!(pick_variant(&[], None).is_none());
    }

    #[test]
    fn picks_highest_bandwidth_within_same_height() {
        let variants = vec![
            HlsVariant {
                bandwidth: 1_000_000,
                height: Some(720),
                uri: "low.m3u8".to_string(),
                ..HlsVariant::default()
            },
            HlsVariant {
                bandwidth: 2_500_000,
                height: Some(720),
                uri: "high.m3u8".to_string(),
                ..HlsVariant::default()
            },
            HlsVariant {
                bandwidth: 900_000,
                height: None,
                uri: "unknown.m3u8".to_string(),
                ..HlsVariant::default()
            },
        ];
        assert_eq!(
            pick_variant(&variants, Some(720)).map(|variant| variant.uri.as_str()),
            Some("high.m3u8")
        );
        // A variant without RESOLUTION cannot be proven too tall, so it is
        // eligible when every declared height exceeds the cap.
        assert_eq!(
            pick_variant(&variants, Some(100)).map(|variant| variant.uri.as_str()),
            Some("unknown.m3u8")
        );
    }

    #[test]
    fn resolves_absolute_relative_and_protocol_relative_uris() {
        let base = "https://cdn.example/live/master.m3u8";
        assert_eq!(
            resolve_uri(base, "https://other.example/a.m3u8?x=1"),
            "https://other.example/a.m3u8?x=1"
        );
        assert_eq!(
            resolve_uri(base, "720p/index.m3u8"),
            "https://cdn.example/live/720p/index.m3u8"
        );
        assert_eq!(
            resolve_uri(base, "../480p/index.m3u8"),
            "https://cdn.example/480p/index.m3u8"
        );
        assert_eq!(
            resolve_uri(base, "//cdn2.example/a.m3u8"),
            "https://cdn2.example/a.m3u8"
        );
        assert_eq!(resolve_uri("not a url", "relative.m3u8"), "relative.m3u8");
        assert_eq!(resolve_uri(base, ""), "");
    }
}

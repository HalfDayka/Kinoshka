#![allow(dead_code)]

//! Pure parsers for the Shikimori "Смотреть онлайн" player (cdnvideohub).
//!
//! Mirrors the network-free half of `ShikimoriVideoApi`: the cdnvideohub
//! playlist (`titleName` + `items`), voice-row keys/titles/ids and the
//! master-HLS variant ladder. HTTP, OkHttp caches, coroutines and the
//! `resolveVideo` request stay in Kotlin; this module only consumes already
//! fetched bodies, so Android and desktop share one implementation.
//!
//! Parsing is total: blank bodies, malformed JSON, foreign HLS manifests and
//! garbage input produce empty results instead of panicking.

use once_cell::sync::Lazy;
use regex::Regex;
use serde::Serialize;
use serde_json::Value;

/// `RESOLUTION=\d+x(\d+)` from `#EXT-X-STREAM-INF`. Java/Kotlin `\d` is
/// ASCII-only, so `[0-9]` keeps the accepted set identical.
static RESOLUTION_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"RESOLUTION=[0-9]+x([0-9]+)").expect("valid shikimori resolution regex")
});

// --- public typed API -------------------------------------------------------

/// One playlist item, mirroring `ShikimoriVideoApi.CvhItem`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Item {
    pub vk_id: String,
    pub voice_studio: String,
    pub voice_type: String,
    pub season: i32,
    pub episode: i32,
}

/// Parsed cdnvideohub playlist. `title` is `None` when the API omitted it,
/// returned only whitespace, or the body could not be parsed at all.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Playlist {
    pub title: Option<String>,
    pub items: Vec<Item>,
}

fn is_blank(value: &str) -> bool {
    value.trim().is_empty()
}

/// `JSONObject.optString`: missing/NULL -> "", strings verbatim, numbers and
/// booleans via `toString`, nested objects/arrays as their compact JSON text.
fn opt_string(value: Option<&Value>) -> String {
    match value {
        None | Some(Value::Null) => String::new(),
        Some(Value::String(text)) => text.clone(),
        Some(Value::Bool(flag)) => flag.to_string(),
        Some(Value::Number(number)) => number.to_string(),
        Some(value @ (Value::Object(_) | Value::Array(_))) => {
            serde_json::to_string(value).unwrap_or_default()
        }
    }
}

/// `JSONObject.optInt(key, default)`: numbers are truncated to `int`, strings
/// go through `Integer.parseInt` (then a numeric fallback, like `org.json`'s
/// `stringToNumber`), everything else yields the default.
fn opt_int(value: Option<&Value>, default: i32) -> i32 {
    match value {
        None | Some(Value::Null) => default,
        Some(Value::Number(number)) => {
            if let Some(value) = number.as_i64() {
                value as i32
            } else if let Some(value) = number.as_u64() {
                value as i32
            } else if let Some(value) = number.as_f64() {
                if value.is_finite() {
                    value as i32
                } else {
                    default
                }
            } else {
                default
            }
        }
        Some(Value::String(text)) => text
            .parse::<i32>()
            .ok()
            .or_else(|| {
                text.parse::<f64>()
                    .ok()
                    .filter(|value| value.is_finite())
                    .map(|value| value as i32)
            })
            .unwrap_or(default),
        Some(Value::Bool(_)) | Some(Value::Object(_)) | Some(Value::Array(_)) => default,
    }
}

/// Exact port of `ShikimoriVideoApi.parsePlaylist`.
///
/// `None`/blank → empty playlist; malformed JSON → `None` title and no items;
/// a missing/non-array `items` keeps the title; items without a non-blank
/// `vkId` are skipped. `season` defaults to 1; `episode` defaults to 0 and any
/// non-positive value (movies report 0) becomes 1.
pub fn parse_playlist(body: Option<&str>) -> Playlist {
    let Some(body) = body else {
        return Playlist {
            title: None,
            items: Vec::new(),
        };
    };
    if is_blank(body) {
        return Playlist {
            title: None,
            items: Vec::new(),
        };
    }
    let Ok(root) = serde_json::from_str::<Value>(body) else {
        return Playlist {
            title: None,
            items: Vec::new(),
        };
    };
    let Some(root) = root.as_object() else {
        return Playlist {
            title: None,
            items: Vec::new(),
        };
    };

    let title = {
        let value = opt_string(root.get("titleName"));
        (!is_blank(&value)).then_some(value)
    };

    let Some(items) = root.get("items").and_then(Value::as_array) else {
        return Playlist {
            title,
            items: Vec::new(),
        };
    };

    let mut parsed = Vec::with_capacity(items.len());
    for item in items {
        let Some(item) = item.as_object() else {
            continue;
        };
        let vk_id = opt_string(item.get("vkId"));
        if is_blank(&vk_id) {
            continue;
        }
        let episode = opt_int(item.get("episode"), 0);
        parsed.push(Item {
            vk_id,
            voice_studio: opt_string(item.get("voiceStudio")),
            voice_type: opt_string(item.get("voiceType")),
            season: opt_int(item.get("season"), 1),
            episode: if episode > 0 { episode } else { 1 },
        });
    }

    Playlist {
        title,
        items: parsed,
    }
}

/// Exact port of `ShikimoriVideoApi.rowKey`: trimmed lowercased studio plus
/// the translation category, or `|` + trimmed lowercased `voiceType` when the
/// studio is blank. All voice variants of one studio share a row; subtitles
/// get their own.
pub fn row_key(item: &Item) -> String {
    let studio = item.voice_studio.trim().to_lowercase();
    if !is_blank(&studio) {
        let category = if is_subtitle_type(&item.voice_type) {
            "sub"
        } else {
            "voice"
        };
        format!("{studio}|{category}")
    } else {
        format!("|{}", item.voice_type.trim().to_lowercase())
    }
}

/// Kotlin `equals`/`contains` with `ignoreCase = true` for the four subtitle
/// spellings the player recognises.
pub fn is_subtitle_type(value: &str) -> bool {
    let lower = value.to_lowercase();
    lower == "субтитры" || lower.contains("субтитр") || lower == "sub" || lower == "subtitles"
}

/// Java `String.hashCode()`: `h = 31 * h + utf16_code_unit`, wrapping `i32`.
/// `encode_utf16` reproduces Java's surrogate pairs for characters outside the
/// BMP, which is required for persisted translation ids.
fn java_string_hash_code(value: &str) -> i32 {
    let mut hash: i32 = 0;
    for unit in value.encode_utf16() {
        hash = hash.wrapping_mul(31).wrapping_add(i32::from(unit));
    }
    hash
}

/// Stable row id, exactly `"cvh" + (rowKey.hashCode() and 0x7fffffff)`.
pub fn translation_id_of(row_key: &str) -> String {
    let masked = java_string_hash_code(row_key) & 0x7fff_ffff;
    format!("cvh{masked}")
}

/// Row title: the studio verbatim when non-blank, otherwise a fixed label for
/// the two known voice types (`ifBlank` fallback in Kotlin).
pub fn row_title(item: &Item) -> String {
    if !is_blank(&item.voice_studio) {
        return item.voice_studio.clone();
    }
    match item.voice_type.as_str() {
        "Субтитры" => "Субтитры".to_string(),
        "Оригинал" => "Оригинал".to_string(),
        _ => "Неизвестная озвучка".to_string(),
    }
}

/// `"sub"` for subtitle tracks (the picker draws a CC icon), otherwise
/// `"voice"`.
pub fn row_type(item: &Item) -> String {
    if is_subtitle_type(&item.voice_type) {
        "sub".to_string()
    } else {
        "voice".to_string()
    }
}

// --- master playlist variants ----------------------------------------------

/// Minimal absolute-URI parts needed to resolve variant lines, mirroring
/// `java.net.URI(masterUrl).resolve(line)`.
#[derive(Debug, Clone)]
struct BaseUri {
    scheme: String,
    authority: String,
    path: String,
    query: Option<String>,
}

fn has_forbidden_uri_chars(value: &str) -> bool {
    if value
        .chars()
        .any(|character| character.is_ascii_whitespace() || character.is_ascii_control())
    {
        return true;
    }
    // Java's strict URI parser also rejects malformed percent escapes.
    let bytes = value.as_bytes();
    let mut index = 0;
    while index < bytes.len() {
        if bytes[index] == b'%' {
            if index + 2 >= bytes.len()
                || !bytes[index + 1].is_ascii_hexdigit()
                || !bytes[index + 2].is_ascii_hexdigit()
            {
                return true;
            }
            index += 3;
        } else {
            index += 1;
        }
    }
    false
}

/// `scheme ":" rest`, with the RFC 3986 scheme grammar (`ALPHA *( ALPHA /
/// DIGIT / "+" / "-" / "." )`). A colon later in a relative path (e.g.
/// `seg:1.m3u8`) is still a scheme for URI, matching Java.
fn split_scheme(raw: &str) -> Option<(&str, &str)> {
    let colon = raw.find(':')?;
    let scheme = &raw[..colon];
    let mut chars = scheme.chars();
    let first = chars.next()?;
    if !first.is_ascii_alphabetic() {
        return None;
    }
    if !chars
        .all(|character| character.is_ascii_alphanumeric() || matches!(character, '+' | '-' | '.'))
    {
        return None;
    }
    Some((scheme, &raw[colon + 1..]))
}

fn parse_base_uri(raw: &str) -> Option<BaseUri> {
    if has_forbidden_uri_chars(raw) {
        return None;
    }
    let (scheme, rest) = split_scheme(raw)?;
    let rest = rest.strip_prefix("//")?;
    let authority_end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let authority = &rest[..authority_end];
    if authority.is_empty() {
        return None;
    }
    let tail = &rest[authority_end..];
    let tail = tail.split('#').next().unwrap_or("");
    let (path, query) = match tail.split_once('?') {
        Some((path, query)) => (path, Some(query.to_string())),
        None => (tail, None),
    };
    Some(BaseUri {
        scheme: scheme.to_string(),
        authority: authority.to_string(),
        path: path.to_string(),
        query,
    })
}

/// `java.net.URI.normalize` as used by `URI.resolve` for merged paths:
/// dot segments and empty segments are removed, a leading `..` that cannot be
/// popped from the root is kept (unlike RFC 3986), and a directory-looking
/// path keeps its trailing slash.
fn normalize_merged_path(path: &str) -> String {
    let absolute = path.starts_with('/');
    let mut segments: Vec<&str> = Vec::new();
    for segment in path.split('/') {
        match segment {
            "" | "." => {}
            ".." => match segments.last() {
                Some(last) if *last != ".." => {
                    segments.pop();
                }
                _ => segments.push(".."),
            },
            value => segments.push(value),
        }
    }

    let mut normalized = String::new();
    if absolute {
        normalized.push('/');
    }
    normalized.push_str(&segments.join("/"));
    let directory = path.is_empty()
        || path.ends_with('/')
        || path.ends_with("/.")
        || path.ends_with("/..")
        || path == "."
        || path == "..";
    if directory && !normalized.ends_with('/') {
        normalized.push('/');
    }
    normalized
}

fn merge_paths(base: &BaseUri, reference: &str) -> String {
    if !base.authority.is_empty() && base.path.is_empty() {
        return format!("/{reference}");
    }
    match base.path.rfind('/') {
        Some(index) => format!("{}{reference}", &base.path[..=index]),
        None => reference.to_string(),
    }
}

fn compose_uri(base: &BaseUri, path: &str, query: Option<&str>, fragment: Option<&str>) -> String {
    let mut resolved =
        String::with_capacity(base.scheme.len() + 3 + base.authority.len() + path.len() + 16);
    resolved.push_str(&base.scheme);
    resolved.push_str("://");
    resolved.push_str(&base.authority);
    resolved.push_str(path);
    if let Some(query) = query {
        resolved.push('?');
        resolved.push_str(query);
    }
    if let Some(fragment) = fragment {
        resolved.push('#');
        resolved.push_str(fragment);
    }
    resolved
}

/// `java.net.URI(masterUrl).resolve(reference)` for the reference forms HLS
/// manifests use. The JDK implementation is RFC 2396-flavoured: absolute-path
/// references are returned verbatim, while merged relative paths are
/// normalized (including collapsing `//`).
fn resolve_reference(base: &BaseUri, reference: &str) -> Option<String> {
    // `URI("#f")` has a null path and query, so the base is kept as is.
    if let Some(fragment) = reference.strip_prefix('#') {
        return Some(compose_uri(
            base,
            &base.path,
            base.query.as_deref(),
            Some(fragment),
        ));
    }

    let (reference, fragment) = match reference.split_once('#') {
        Some((reference, fragment)) => (reference, Some(fragment)),
        None => (reference, None),
    };
    let (reference_path, reference_query) = match reference.split_once('?') {
        Some((path, query)) => (path, Some(query)),
        None => (reference, None),
    };

    let path = if reference_path.is_empty() {
        // Java merges the base directory even for an empty path, so `?token`
        // resolves to `<dir>/?token`, not to the master file itself.
        normalize_merged_path(&merge_paths(base, ""))
    } else if reference_path.starts_with('/') {
        // Absolute-path references are not normalized by `URI.resolve`.
        reference_path.to_string()
    } else {
        normalize_merged_path(&merge_paths(base, reference_path))
    };

    Some(compose_uri(base, &path, reference_query, fragment))
}

/// Resolves one variant URI. Absolute URIs are returned verbatim (signed
/// queries must not be rewritten); protocol-relative ones inherit the master
/// scheme (or `https` when no master URL is known); relative ones are joined
/// to the master URL.
fn resolve_variant(base: Option<&BaseUri>, reference: &str) -> Option<String> {
    if has_forbidden_uri_chars(reference) {
        return None;
    }
    if split_scheme(reference).is_some() {
        return Some(reference.to_string());
    }
    if reference.starts_with("//") {
        let scheme = base.map(|base| base.scheme.as_str()).unwrap_or("https");
        return Some(format!("{scheme}:{reference}"));
    }
    match base {
        Some(base) => resolve_reference(base, reference),
        // No master URL supplied: keep the reference as written, which is what
        // `URI("").resolve(line)` produces for a relative base.
        None => Some(reference.to_string()),
    }
}

fn parse_master_variants_impl(
    master_body: &str,
    master_url: Option<&str>,
) -> Vec<(String, String)> {
    let base = master_url.and_then(parse_base_uri);
    // Kotlin wraps every `URI(masterUrl).resolve(...)` in `runCatching`, so an
    // unparsable master URL skips every variant.
    if master_url.is_some() && base.is_none() {
        return Vec::new();
    }

    let mut variants: Vec<(String, String)> = Vec::new();
    let mut pending_height: i32 = 0;

    for raw in master_body.split(['\n', '\r']) {
        let line = raw.trim();
        if line.starts_with("#EXT-X-STREAM-INF") {
            pending_height = RESOLUTION_RE
                .captures(line)
                .and_then(|captures| captures.get(1))
                .and_then(|height| height.as_str().parse::<i32>().ok())
                .unwrap_or(0);
        } else if !line.is_empty() && !line.starts_with('#') {
            let height = pending_height;
            pending_height = 0;
            if height <= 0 {
                continue;
            }
            let Some(absolute) = resolve_variant(base.as_ref(), line) else {
                continue;
            };
            let quality = format!("{height}p");
            // `LinkedHashMap.putIfAbsent`: the first URI wins for a height.
            if !variants.iter().any(|(existing, _)| existing == &quality) {
                variants.push((quality, absolute));
            }
        }
    }

    variants
}

/// Parses already-fetched master-HLS text into `("720p", url)` pairs.
///
/// Resolution labels come from the first `RESOLUTION=WxH` attribute after
/// `#EXT-X-STREAM-INF`; a variant line without a preceding usable tag is
/// skipped, duplicate heights keep the first URI, and insertion order is
/// preserved. Absolute/protocol-relative URIs are made absolute; relative
/// URIs stay as written because this function has no master URL — use
/// [`parse_master_variants_with_base`] when the playlist URL is known.
pub fn parse_master_variants(master_body: &str) -> Vec<(String, String)> {
    parse_master_variants_impl(master_body, None)
}

/// [`parse_master_variants`] with the master playlist URL, reproducing
/// `java.net.URI(masterUrl).resolve(line)` for relative variant URIs.
/// An unparsable master URL yields no variants, exactly like the Kotlin
/// `runCatching` around `URI(masterUrl)`.
pub fn parse_master_variants_with_base(
    master_body: &str,
    master_url: &str,
) -> Vec<(String, String)> {
    parse_master_variants_impl(master_body, Some(master_url))
}

// --- JSON contracts ---------------------------------------------------------

/// Serializes the parsed playlist for the native bridge:
/// `{"title":null|String,"items":[{"vkId",...}]}`.
pub fn playlist_json(body: Option<&str>) -> String {
    serde_json::to_string(&parse_playlist(body))
        .unwrap_or_else(|_| r#"{"title":null,"items":[]}"#.to_string())
}

/// Serializes the variant ladder as `[[quality,url],...]`, preserving order.
pub fn master_variants_json(master_body: &str) -> String {
    serde_json::to_string(&parse_master_variants(master_body)).unwrap_or_else(|_| "[]".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn item(vk_id: &str, studio: &str, voice: &str, season: i32, episode: i32) -> Item {
        Item {
            vk_id: vk_id.to_string(),
            voice_studio: studio.to_string(),
            voice_type: voice.to_string(),
            season,
            episode,
        }
    }

    fn empty_playlist() -> Playlist {
        Playlist {
            title: None,
            items: Vec::new(),
        }
    }

    #[test]
    fn playlist_null_blank_and_whitespace_are_empty() {
        for body in [None, Some(""), Some("   "), Some("\n\t\r\n")] {
            assert_eq!(parse_playlist(body), empty_playlist());
        }
    }

    #[test]
    fn playlist_malformed_json_yields_null_title_and_no_items() {
        for body in [
            "{",
            "not json",
            "[]",
            "null",
            r#""text""#,
            r#"{"items":[1,2,}"#,
        ] {
            assert_eq!(parse_playlist(Some(body)), empty_playlist(), "body={body}");
        }
    }

    #[test]
    fn playlist_missing_or_non_array_items_keeps_title() {
        for body in [
            r#"{"titleName":"Наруто"}"#,
            r#"{"titleName":"Наруто","items":null}"#,
            r#"{"titleName":"Наруто","items":{"vkId":"x"}}"#,
        ] {
            let parsed = parse_playlist(Some(body));
            assert_eq!(parsed.title.as_deref(), Some("Наруто"), "body={body}");
            assert!(parsed.items.is_empty(), "body={body}");
        }
    }

    #[test]
    fn playlist_blank_or_null_title_is_none() {
        assert_eq!(
            parse_playlist(Some(r#"{"titleName":"   ","items":[]}"#)).title,
            None
        );
        assert_eq!(
            parse_playlist(Some(r#"{"titleName":null,"items":[]}"#)).title,
            None
        );
        assert_eq!(
            parse_playlist(Some(r#"{"titleName":"  Тайтл  "}"#))
                .title
                .as_deref(),
            Some("  Тайтл  ")
        );
        assert_eq!(
            parse_playlist(Some(r#"{"titleName":42}"#)).title.as_deref(),
            Some("42")
        );
    }

    #[test]
    fn playlist_skips_items_without_non_blank_vk_id() {
        let body = concat!(
            r#"{"items":[null,"x",[],{"vkId":""},{"vkId":"   "},"#,
            r#"{"voiceStudio":"Без id"},{"vkId":"keep","voiceStudio":"S","voiceType":"T"}]}"#
        );
        let parsed = parse_playlist(Some(body));
        assert_eq!(parsed.title, None);
        assert_eq!(parsed.items, vec![item("keep", "S", "T", 1, 1)]);
    }

    #[test]
    fn playlist_defaults_season_and_episode() {
        let body = r#"{"items":[{"vkId":"a","season":3},{"vkId":"b","season":"2","episode":"4"}]}"#;
        let parsed = parse_playlist(Some(body));
        assert_eq!(
            parsed.items,
            vec![item("a", "", "", 3, 1), item("b", "", "", 2, 4),]
        );
    }

    #[test]
    fn playlist_zero_or_negative_episode_becomes_one() {
        let body = concat!(
            r#"{"items":[{"vkId":"zero","season":0,"episode":0},"#,
            r#"{"vkId":"neg","season":-2,"episode":-5},"#,
            r#"{"vkId":"str","episode":"0"},"#,
            r#"{"vkId":"float","episode":3.9}]}"#
        );
        let parsed = parse_playlist(Some(body));
        assert_eq!(
            parsed.items,
            vec![
                item("zero", "", "", 0, 1),
                item("neg", "", "", -2, 1),
                item("str", "", "", 1, 1),
                item("float", "", "", 1, 3),
            ]
        );
    }

    #[test]
    fn playlist_org_json_opt_string_accepts_non_strings() {
        let body = r#"{"items":[{"vkId":123,"voiceStudio":7,"voiceType":true}]}"#;
        let parsed = parse_playlist(Some(body));
        assert_eq!(parsed.items, vec![item("123", "7", "true", 1, 1)]);
    }

    #[test]
    fn playlist_json_has_camel_case_contract() {
        let body = concat!(
            r#"{"titleName":"Тайтл","items":[{"vkId":"v1","voiceStudio":"Студия","#,
            r#""voiceType":"Субтитры","season":2,"episode":5}]}"#
        );
        assert_eq!(
            playlist_json(Some(body)),
            concat!(
                r#"{"title":"Тайтл","items":[{"vkId":"v1","voiceStudio":"Студия","#,
                r#""voiceType":"Субтитры","season":2,"episode":5}]}"#
            )
        );
        assert_eq!(playlist_json(None), r#"{"title":null,"items":[]}"#);
        assert_eq!(playlist_json(Some("{")), r#"{"title":null,"items":[]}"#);
    }

    #[test]
    fn row_key_merges_voice_types_but_keeps_subtitles_separate() {
        let voice = item("vk1", "AnimeVost", "Одноголосый", 4, 1);
        let dubbed = item("vk1", "AnimeVost", "Многоголосый", 4, 14);
        let subtitles = item("vk1", "AnimeVost", "Субтитры", 4, 1);

        assert_eq!(row_key(&voice), "animevost|voice");
        assert_eq!(row_key(&voice), row_key(&dubbed));
        assert_eq!(row_key(&subtitles), "animevost|sub");
        assert_ne!(row_key(&voice), row_key(&subtitles));
    }

    #[test]
    fn subtitle_type_matches_all_kotlin_spellings() {
        for voice in [
            "Субтитры",
            "субтитры",
            "СУБТИТРЫ",
            "Субтитры (внешние)",
            "мягкие субтитры",
            "sub",
            "SUB",
            "Subtitles",
        ] {
            assert!(is_subtitle_type(voice), "voice={voice}");
            let track = item("v", "Студия", voice, 1, 1);
            assert_eq!(row_key(&track), "студия|sub", "voice={voice}");
            assert_eq!(row_type(&track), "sub", "voice={voice}");
        }
        for voice in ["", "Озвучка", "Оригинал", "subs", "суб", "voiceover"] {
            assert!(!is_subtitle_type(voice), "voice={voice}");
        }
    }

    #[test]
    fn row_key_trims_and_lowercases_the_fallback_voice_type() {
        assert_eq!(
            row_key(&item("v", "   ", "  Оригинал  ", 1, 1)),
            "|оригинал"
        );
        assert_eq!(row_key(&item("v", "", "Субтитры", 1, 1)), "|субтитры");
        assert_eq!(
            row_key(&item("v", "  AnimeVost  ", "Одноголосый", 1, 1)),
            "animevost|voice"
        );
    }

    #[test]
    fn row_key_folds_unicode_case() {
        assert_eq!(
            row_key(&item("v", "ЁЖ-СТУДИЯ", "Многоголосый", 1, 1)),
            "ёж-студия|voice"
        );
        assert_eq!(
            row_key(&item("v", "Œuvre", "Оригинал", 1, 1)),
            "œuvre|voice"
        );
        assert_eq!(row_key(&item("v", "", "  ОРИГИНАЛ  ", 1, 1)), "|оригинал");
    }

    #[test]
    fn translation_id_matches_java_hash_vectors() {
        assert_eq!(translation_id_of(""), "cvh0");
        assert_eq!(translation_id_of("a"), "cvh97");
        assert_eq!(translation_id_of("abc"), "cvh96354");
        assert_eq!(translation_id_of("hello"), "cvh99162322");
        assert_eq!(translation_id_of("Aa"), "cvh2112");
        assert_eq!(translation_id_of("Aa"), translation_id_of("BB"));
        // hash == Int.MIN_VALUE, so masking the sign bit yields 0.
        assert_eq!(translation_id_of("polygenelubricants"), "cvh0");
    }

    #[test]
    fn translation_id_hashes_utf16_cyrillic_and_surrogates() {
        assert_eq!(translation_id_of("Привет"), "cvh1177014952");
        assert_eq!(translation_id_of("Субтитры"), "cvh1055147272");
        assert_eq!(translation_id_of("animevost|voice"), "cvh1381471492");
        assert_eq!(translation_id_of("студия|sub"), "cvh1946246797");
        // U+1F600 is a UTF-16 surrogate pair: 0xD83D, 0xDE00.
        assert_eq!(translation_id_of("😀"), "cvh1772899");
        assert_eq!(translation_id_of("😀😀"), "cvh1705528838");
    }

    #[test]
    fn row_title_prefers_studio_then_exact_voice_labels() {
        assert_eq!(
            row_title(&item("v", "AnimeVost", "Субтитры", 1, 1)),
            "AnimeVost"
        );
        assert_eq!(
            row_title(&item("v", " AnimeVost ", "Субтитры", 1, 1)),
            " AnimeVost "
        );
        assert_eq!(row_title(&item("v", "   ", "Субтитры", 1, 1)), "Субтитры");
        assert_eq!(row_title(&item("v", "", "Оригинал", 1, 1)), "Оригинал");
        assert_eq!(
            row_title(&item("v", "", "субтитры", 1, 1)),
            "Неизвестная озвучка"
        );
        assert_eq!(row_title(&item("v", "", "", 1, 1)), "Неизвестная озвучка");
    }

    #[test]
    fn row_type_is_voice_for_non_subtitles() {
        assert_eq!(row_type(&item("v", "S", "Оригинал", 1, 1)), "voice");
        assert_eq!(row_type(&item("v", "S", "Многоголосый", 1, 1)), "voice");
        assert_eq!(row_type(&item("v", "S", "Субтитры", 1, 1)), "sub");
    }

    #[test]
    fn master_variants_parse_absolute_urls_in_order() {
        let master = concat!(
            "#EXTM3U\r\n",
            "#EXT-X-VERSION:3\r\n",
            "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720\r\n",
            "https://cdn.example/720/index.m3u8?sig=a\r\n",
            "#EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1920x1080,",
            "CODECS=\"avc1.640028,mp4a.40.2\"\r\n",
            "https://cdn.example/1080/index.m3u8?sig=b\r\n",
        );
        assert_eq!(
            parse_master_variants(master),
            vec![
                (
                    "720p".to_string(),
                    "https://cdn.example/720/index.m3u8?sig=a".to_string()
                ),
                (
                    "1080p".to_string(),
                    "https://cdn.example/1080/index.m3u8?sig=b".to_string()
                ),
            ]
        );
    }

    #[test]
    fn master_variants_resolve_relative_uris_against_the_master_url() {
        let master = concat!(
            "#EXTM3U\n",
            "#EXT-X-STREAM-INF:RESOLUTION=1280x720\n",
            "720/index.m3u8\n",
            "#EXT-X-STREAM-INF:RESOLUTION=1920x1080\n",
            "/vod/1080/index.m3u8\n",
            "#EXT-X-STREAM-INF:RESOLUTION=640x360\n",
            "../360/index.m3u8\n",
            "#EXT-X-STREAM-INF:RESOLUTION=854x480\n",
            "//other.example/480.m3u8?x=1\n",
        );
        assert_eq!(
            parse_master_variants_with_base(
                master,
                "https://cdn.example/live/master.m3u8?sig=base"
            ),
            vec![
                (
                    "720p".to_string(),
                    "https://cdn.example/live/720/index.m3u8".to_string()
                ),
                (
                    "1080p".to_string(),
                    "https://cdn.example/vod/1080/index.m3u8".to_string()
                ),
                (
                    "360p".to_string(),
                    "https://cdn.example/360/index.m3u8".to_string()
                ),
                (
                    "480p".to_string(),
                    "https://other.example/480.m3u8?x=1".to_string()
                ),
            ]
        );
    }

    #[test]
    fn master_variants_resolve_query_only_and_absolute_references() {
        let master = concat!(
            "#EXT-X-STREAM-INF:RESOLUTION=480x270\n",
            "?token=child\n",
            "#EXT-X-STREAM-INF:RESOLUTION=640x360\n",
            "https://other.example/360.m3u8?sig=abs\n",
        );
        assert_eq!(
            parse_master_variants_with_base(
                master,
                "https://cdn.example/live/master.m3u8?sig=base"
            ),
            vec![
                (
                    "270p".to_string(),
                    "https://cdn.example/live/?token=child".to_string()
                ),
                (
                    "360p".to_string(),
                    "https://other.example/360.m3u8?sig=abs".to_string()
                ),
            ]
        );
    }

    #[test]
    fn master_variants_match_java_uri_resolution_quirks() {
        // Absolute-path references are not normalized by `URI.resolve`, while
        // merged relative paths are (including duplicate slashes).
        let master = concat!(
            "#EXT-X-STREAM-INF:RESOLUTION=1280x720\n",
            "/a/../720.m3u8\n",
            "#EXT-X-STREAM-INF:RESOLUTION=1920x1080\n",
            "a/./../1080//index.m3u8\n",
            "#EXT-X-STREAM-INF:RESOLUTION=640x360\n",
            "../../../360.m3u8\n",
        );
        assert_eq!(
            parse_master_variants_with_base(master, "https://cdn.example/live/master.m3u8"),
            vec![
                (
                    "720p".to_string(),
                    "https://cdn.example/a/../720.m3u8".to_string()
                ),
                (
                    "1080p".to_string(),
                    "https://cdn.example/live/1080/index.m3u8".to_string()
                ),
                (
                    "360p".to_string(),
                    "https://cdn.example/../../360.m3u8".to_string()
                ),
            ]
        );
    }

    #[test]
    fn master_variants_duplicate_heights_keep_the_first() {
        let master = concat!(
            "#EXT-X-STREAM-INF:RESOLUTION=1280x720\n",
            "https://cdn.example/first.m3u8\n",
            "#EXT-X-STREAM-INF:RESOLUTION=1920x1080\n",
            "https://cdn.example/1080.m3u8\n",
            "#EXT-X-STREAM-INF:RESOLUTION=1280x720\n",
            "https://cdn.example/second.m3u8\n",
        );
        assert_eq!(
            parse_master_variants(master),
            vec![
                (
                    "720p".to_string(),
                    "https://cdn.example/first.m3u8".to_string()
                ),
                (
                    "1080p".to_string(),
                    "https://cdn.example/1080.m3u8".to_string()
                ),
            ]
        );
    }

    #[test]
    fn master_variants_skip_orphan_and_odd_lines() {
        let master = concat!(
            "#EXTM3U\n",
            "https://cdn.example/orphan.m3u8\n",
            "#EXT-X-STREAM-INF:BANDWIDTH=5000\n",
            "https://cdn.example/no-resolution.m3u8\n",
            "#EXT-X-STREAM-INF:RESOLUTION=1920x\n",
            "https://cdn.example/no-height.m3u8\n",
            "#EXT-X-STREAM-INF:resolution=640x360\n",
            "https://cdn.example/lowercase.m3u8\n",
            "#EXT-X-STREAM-INF:RESOLUTION=1280x720\n",
            "#EXT-X-STREAM-INF:RESOLUTION=640x360\n",
            "# comment\n",
            "\n",
            "https://cdn.example/360.m3u8\n",
        );
        assert_eq!(
            parse_master_variants(master),
            vec![(
                "360p".to_string(),
                "https://cdn.example/360.m3u8".to_string()
            )]
        );
    }

    #[test]
    fn master_variants_malformed_input_is_empty() {
        assert!(parse_master_variants("").is_empty());
        assert!(parse_master_variants("garbage\nnot a playlist").is_empty());
        assert!(parse_master_variants("#EXTM3U\n#EXT-X-STREAM-INF:RESOLUTION=1280x720").is_empty());
        assert!(parse_master_variants(
            "#EXT-X-STREAM-INF:RESOLUTION=not-a-number\nhttps://cdn.example/x.m3u8"
        )
        .is_empty());
        assert!(parse_master_variants(
            "#EXT-X-STREAM-INF:RESOLUTION=1280x720\nhttps://cdn.example/%zz"
        )
        .is_empty());
        // Kotlin's `URI(masterUrl)` throws for a bad base, skipping all lines.
        assert!(parse_master_variants_with_base(
            "#EXT-X-STREAM-INF:RESOLUTION=1280x720\nhttps://cdn.example/x.m3u8",
            "not a url"
        )
        .is_empty());
    }

    #[test]
    fn master_variants_json_preserves_order() {
        let master = concat!(
            "#EXT-X-STREAM-INF:RESOLUTION=1920x1080\n",
            "https://cdn.example/1080.m3u8\n",
            "#EXT-X-STREAM-INF:RESOLUTION=1280x720\n",
            "https://cdn.example/720.m3u8\n",
        );
        assert_eq!(
            master_variants_json(master),
            concat!(
                r#"[["1080p","https://cdn.example/1080.m3u8"],"#,
                r#"["720p","https://cdn.example/720.m3u8"]]"#
            )
        );
        assert_eq!(master_variants_json("garbage"), "[]");
    }
}

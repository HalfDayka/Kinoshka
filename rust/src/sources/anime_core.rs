#![allow(dead_code)]

//! Pure AniLiberty + Kodik parsing for the anime resolver.
//!
//! Mirrors the deterministic, network-free half of
//! `AnimeStreamResolver.parseAniLibertyEpisodes` / `cacheAnilibSkips` /
//! `qualityFromLink` / `decodeKodikToken` / `parseKodikTokens` /
//! `extractKodikEpisodes` / `extractM3u8Links` / `parseKodikLinks` /
//! `decodeKodikUrl` / `absoluteKodikUrl` / `normalizeQuality` / `inferQuality`.
//!
//! HTTP, token discovery, negative caches, the ROT fast path and coroutine
//! scheduling stay in Kotlin; only the string/JSON parsing lives here so
//! Android and desktop share one implementation. Every entry point accepts
//! untrusted input and never panics: malformed JSON/HTML degrades to the same
//! empty/null result the Kotlin `runCatching` paths produce.

use base64::alphabet;
use base64::engine::general_purpose::{GeneralPurpose, GeneralPurposeConfig};
use base64::engine::{DecodePaddingMode, Engine as _};
use once_cell::sync::Lazy;
use regex::Regex;
use serde::Serialize;
use serde_json::{Map, Value};
use std::collections::HashSet;

// --- static patterns --------------------------------------------------------

/// A standalone quality path segment, e.g. `720p` in
/// `/seria/123/abc/720p`. `p` is optional in the input, always present in the
/// output.
static QUALITY_LINK_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"(?i)^(2160|1440|1080|720|480|360|240)p?$").expect("valid kodik link quality regex")
});

/// Kotlin's `extractM3u8Links` pattern, verbatim. The optional prefix captures
/// both `"720p": "https:\/\/…m3u8"` and a bare quoted URL.
static M3U8_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(
        r#"(?i)(?:["']?(2160|1080|720|480|360|240)p?["']?\s*[:=]\s*)?["'](https?:\\/\\/[^"']+?\.m3u8[^"']*)["']"#,
    )
    .expect("valid kodik m3u8 regex")
});

/// Java's `Base64.getDecoder()` accepts omitted padding and ignores non-zero
/// trailing bits; Rust's default strict engine does not. Kodik ROT candidates
/// rely on the former, so keep both compat switches on.
static KODIK_B64: Lazy<GeneralPurpose> = Lazy::new(|| {
    GeneralPurpose::new(
        &alphabet::STANDARD,
        GeneralPurposeConfig::new()
            .with_decode_padding_mode(DecodePaddingMode::Indifferent)
            .with_decode_allow_trailing_bits(true),
    )
});

// --- org.json-compatible helpers -------------------------------------------

fn parse_root(text: &str) -> Option<Value> {
    serde_json::from_str::<Value>(text).ok()
}

fn object(value: Option<&Value>) -> Option<&Map<String, Value>> {
    value.and_then(Value::as_object)
}

fn array(value: Option<&Value>) -> Option<&Vec<Value>> {
    value.and_then(Value::as_array)
}

/// `JSONObject.optString`: absent/JSON-null -> `""`, scalars stringified,
/// objects/arrays -> their compact JSON text (org.json does the same through
/// `String.valueOf`, which only matters for the episode-value fallback).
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

/// `JSONObject.optCleanString`: blank strings and the literal `"null"` are
/// absent. Whitespace is preserved otherwise, exactly like Kotlin.
fn opt_clean_string(object: &Map<String, Value>, key: &str) -> String {
    let value = opt_string(object.get(key));
    if value.trim().is_empty() || value.eq_ignore_ascii_case("null") {
        String::new()
    } else {
        value
    }
}

/// `JSONObject.optInt`: numbers truncate like `Number.intValue()`, numeric
/// strings go through `Integer.parseInt`, everything else uses `default`.
fn opt_int(value: Option<&Value>, default: i32) -> i32 {
    match value {
        None | Some(Value::Null) => default,
        Some(Value::Number(number)) => number
            .as_i64()
            .map(|value| value as i32)
            .or_else(|| number.as_u64().map(|value| value as i32))
            .or_else(|| number.as_f64().map(|value| value as i32))
            .unwrap_or(default),
        Some(Value::String(text)) => text.parse::<i32>().unwrap_or(default),
        Some(Value::Bool(_)) | Some(Value::Object(_)) | Some(Value::Array(_)) => default,
    }
}

/// Kotlin `String.toIntOrNull()` for JSON object keys.
fn key_to_int(key: &str) -> Option<i32> {
    key.parse::<i32>().ok()
}

/// `LinkedHashMap` semantics: update in place on a duplicate key, preserving
/// the first insertion position.
fn upsert(pairs: &mut Vec<(String, String)>, key: String, value: String) {
    if let Some(entry) = pairs.iter_mut().find(|(existing, _)| *existing == key) {
        entry.1 = value;
    } else {
        pairs.push((key, value));
    }
}

// --- AniLiberty -------------------------------------------------------------

/// One anime episode. Mirrors `hd.kinoshka.app.data.model.AnimeEpisode`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AnimeEpisode {
    pub number: i32,
    pub title: Option<String>,
    pub link: Option<String>,
    pub id: Option<i32>,
    pub season: Option<i32>,
    pub max_quality: Option<String>,
}

/// One skip range in seconds. Mirrors `hd.kinoshka.app.data.model.SkipRange`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SkipRange {
    pub start_sec: i32,
    pub end_sec: i32,
}

/// Per-episode skip timings. Mirrors `EpisodeSkips`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct EpisodeSkips {
    pub opening: Option<SkipRange>,
    pub ending: Option<SkipRange>,
    pub source_duration_sec: Option<i32>,
}

fn positive(value: i32) -> Option<i32> {
    (value > 0).then_some(value)
}

/// Port of `parseAniLibertyEpisodes`: ordinal -> sort_order -> id fallback,
/// name -> name_english -> `Серия N`, `hls_1080` -> `hls_720` quality hint,
/// first record per number wins, ascending by number.
pub fn parse_aniliberty_episodes(release_json: &str) -> Vec<AnimeEpisode> {
    let root = match parse_root(release_json) {
        Some(root) => root,
        None => return Vec::new(),
    };
    let Some(items) = object(Some(&root)).and_then(|root| array(root.get("episodes"))) else {
        return Vec::new();
    };

    let mut episodes = Vec::new();
    let mut seen = HashSet::new();
    for item in items {
        let Some(episode) = item.as_object() else {
            continue;
        };
        // org.json truncates fractional ordinals (7.5 -> 7); duplicates are
        // expected and this list feeds a keyed LazyColumn, so first wins.
        let number = positive(opt_int(episode.get("ordinal"), 0))
            .or_else(|| positive(opt_int(episode.get("sort_order"), 0)))
            .or_else(|| positive(opt_int(episode.get("id"), 0)));
        let Some(number) = number else {
            continue;
        };
        if !seen.insert(number) {
            continue;
        }

        let mut title = opt_clean_string(episode, "name");
        if title.is_empty() {
            title = opt_clean_string(episode, "name_english");
        }
        if title.is_empty() {
            title = format!("Серия {number}");
        }

        let max_quality = if opt_clean_string(episode, "hls_1080").is_empty() {
            if opt_clean_string(episode, "hls_720").is_empty() {
                None
            } else {
                Some("720p".to_string())
            }
        } else {
            Some("1080p".to_string())
        };

        episodes.push(AnimeEpisode {
            number,
            title: Some(title),
            link: None,
            id: positive(opt_int(episode.get("id"), 0)),
            season: None,
            max_quality,
        });
    }
    episodes.sort_by_key(|episode| episode.number);
    episodes
}

fn parse_skip_range(episode: &Map<String, Value>, key: &str) -> Option<SkipRange> {
    let range = object(episode.get(key))?;
    // Missing keys and explicit JSON null both land on the -1 default, which
    // the validity check rejects, matching parseSkipRange's isNull fast path.
    let start = opt_int(range.get("start"), -1);
    let stop = opt_int(range.get("stop"), -1);
    if start < 0 || stop <= start {
        return None;
    }
    Some(SkipRange {
        start_sec: start,
        end_sec: stop,
    })
}

/// Port of `cacheAnilibSkips`: only ordinal/sort_order number records (no id
/// fallback), drops episodes with no usable opening/ending, keeps positive
/// durations. Duplicate numbers overwrite the value at their first position.
pub fn parse_aniliberty_skips(release_json: &str) -> Vec<(i32, EpisodeSkips)> {
    let root = match parse_root(release_json) {
        Some(root) => root,
        None => return Vec::new(),
    };
    let Some(items) = object(Some(&root)).and_then(|root| array(root.get("episodes"))) else {
        return Vec::new();
    };

    let mut skips: Vec<(i32, EpisodeSkips)> = Vec::new();
    for item in items {
        let Some(episode) = item.as_object() else {
            continue;
        };
        let number = positive(opt_int(episode.get("ordinal"), 0))
            .or_else(|| positive(opt_int(episode.get("sort_order"), 0)));
        let Some(number) = number else {
            continue;
        };
        let opening = parse_skip_range(episode, "opening");
        let ending = parse_skip_range(episode, "ending");
        if opening.is_none() && ending.is_none() {
            continue;
        }
        let entry = EpisodeSkips {
            opening,
            ending,
            source_duration_sec: positive(opt_int(episode.get("duration"), 0)),
        };
        if let Some(slot) = skips.iter_mut().find(|(existing, _)| *existing == number) {
            slot.1 = entry;
        } else {
            skips.push((number, entry));
        }
    }
    skips
}

// --- Kodik tokens -----------------------------------------------------------

/// Port of `decodeKodikToken`: split at the UTF-16 midpoint, reverse each
/// half, base64-decode each independently and concatenate. Any decode failure
/// yields `""`; invalid UTF-8 is replaced like Kotlin's `Charsets.UTF_8`.
pub fn decode_kodik_token(value: &str) -> String {
    let decoded = || -> Option<String> {
        let units: Vec<u16> = value.encode_utf16().collect();
        let half = units.len() / 2;
        let mut first: Vec<u16> = units.get(..half)?.to_vec();
        let mut second: Vec<u16> = units.get(half..)?.to_vec();
        first.reverse();
        second.reverse();
        let first = String::from_utf16_lossy(&first);
        let second = String::from_utf16_lossy(&second);
        let first = KODIK_B64.decode(first.as_bytes()).ok()?;
        let second = KODIK_B64.decode(second.as_bytes()).ok()?;
        Some(String::from_utf8_lossy(&first).into_owned() + &String::from_utf8_lossy(&second))
    };
    decoded().unwrap_or_default()
}

/// Port of `parseKodikTokens`: `stable` then `unstable`, non-blank `tokn`
/// fields, decoded and de-duplicated in first-seen order. Malformed JSON
/// (which Kotlin's caller catches) yields no tokens.
pub fn parse_kodik_tokens(body: &str) -> Vec<String> {
    let Some(root) = parse_root(body) else {
        return Vec::new();
    };
    let Some(root) = root.as_object() else {
        return Vec::new();
    };

    let mut tokens = Vec::new();
    for group in ["stable", "unstable"] {
        let Some(items) = array(root.get(group)) else {
            continue;
        };
        for item in items {
            let Some(item) = item.as_object() else {
                continue;
            };
            let token = opt_string(item.get("tokn"));
            if !token.trim().is_empty() {
                tokens.push(decode_kodik_token(&token));
            }
        }
    }

    let mut seen = HashSet::new();
    tokens.retain(|token| seen.insert(token.clone()));
    tokens
}

// --- Kodik URL decoding -----------------------------------------------------

fn rot_shift(character: char, rot: i32) -> char {
    match character {
        'A'..='Z' => (((character as u8 - b'A') as i32 + rot).rem_euclid(26) as u8 + b'A') as char,
        'a'..='z' => (((character as u8 - b'a') as i32 + rot).rem_euclid(26) as u8 + b'a') as char,
        _ => character,
    }
}

fn try_rot_decode(encoded: &str, rot: i32) -> Option<String> {
    let shifted: String = encoded
        .chars()
        .map(|character| rot_shift(character, rot))
        .collect();
    let padding = (4 - shifted.len() % 4) % 4;
    let mut padded = shifted;
    padded.extend(std::iter::repeat_n('=', padding));
    let bytes = KODIK_B64.decode(padded.as_bytes()).ok()?;
    let decoded = String::from_utf8_lossy(&bytes).into_owned();

    if decoded.starts_with("http") {
        Some(decoded)
    } else if decoded.starts_with("//") {
        Some(format!("https:{decoded}"))
    } else if decoded.contains("mp4") || decoded.contains(".m3u8") {
        Some(decoded)
    } else {
        None
    }
}

/// Port of `decodeKodikUrl`: `\/` unescaped first, an already-`.m3u8` value
/// passes through (protocol-relative becomes https), otherwise ROT 0..25 with
/// base64 and the Kotlin acceptance test. Total failure returns the cleaned
/// raw input. Deliberately uncached.
pub fn decode_kodik_url(value: &str) -> String {
    let clean = value.replace("\\/", "/");
    if clean.ends_with(".m3u8") {
        return if clean.starts_with("http") {
            clean
        } else if clean.starts_with("//") {
            format!("https:{clean}")
        } else {
            clean
        };
    }

    for rot in 0..26 {
        if let Some(decoded) = try_rot_decode(&clean, rot) {
            return decoded;
        }
    }
    clean
}

/// Port of `absoluteKodikUrl`.
pub fn absolute_kodik_url(value: &str) -> String {
    if value.starts_with("http") {
        value.to_string()
    } else if value.starts_with("//") {
        format!("https:{value}")
    } else if value.starts_with('/') {
        format!("https://w.kdkonl.com{value}")
    } else {
        format!("https://w.kdkonl.com/{value}")
    }
}

// --- quality ----------------------------------------------------------------

/// Port of `normalizeQuality`; the order of the checks is significant.
pub fn normalize_quality(raw: &str) -> Option<String> {
    let lower = raw.to_lowercase();
    let quality = if lower.contains("2160") || lower.contains("4k") || lower.contains("uhd") {
        "2160p"
    } else if lower.contains("1080") || lower.contains("full") || lower.contains("fhd") {
        "1080p"
    } else if lower.contains("720") || lower == "hd" {
        "720p"
    } else if lower.contains("480") || lower == "sd" {
        "480p"
    } else if lower.contains("360") || lower.contains("low") {
        "360p"
    } else if lower.contains("240") {
        "240p"
    } else {
        return None;
    };
    Some(quality.to_string())
}

/// Port of `inferQuality`: probe the URL itself, fall back to `"Auto"`.
pub fn infer_quality(url: &str) -> String {
    normalize_quality(url).unwrap_or_else(|| "Auto".to_string())
}

/// Port of `qualityFromLink`: strip query then fragment, split on `/`, take
/// the last segment that is exactly a quality tag, normalize it, else fall
/// back. A tag may omit the trailing `p`.
pub fn quality_from_link(link: Option<&str>, fallback: Option<&str>) -> Option<String> {
    let found = link
        .map(|value| value.split('?').next().unwrap_or(""))
        .map(|value| value.split('#').next().unwrap_or(""))
        .and_then(|path| {
            path.split('/')
                .rev()
                .find(|segment| QUALITY_LINK_RE.is_match(segment))
        })
        .map(|segment| {
            let lower = segment.to_lowercase();
            format!("{}p", lower.strip_suffix('p').unwrap_or(&lower))
        });
    found.or_else(|| fallback.map(str::to_string))
}

// --- link extraction --------------------------------------------------------

/// Port of `extractM3u8Links`: quality prefixes win, otherwise the URL is
/// probed, escaped slashes are unescaped, and duplicate qualities keep the
/// last URL at the first insertion position.
pub fn extract_m3u8_links(text: &str) -> Vec<(String, String)> {
    let mut links: Vec<(String, String)> = Vec::new();
    for captures in M3U8_RE.captures_iter(text) {
        let url = captures
            .get(2)
            .map(|matched| matched.as_str().replace("\\/", "/"))
            .unwrap_or_default();
        let quality = captures
            .get(1)
            .map(|matched| matched.as_str())
            .filter(|quality| !quality.trim().is_empty())
            .map(|quality| format!("{quality}p"))
            .unwrap_or_else(|| infer_quality(&url));
        upsert(&mut links, quality, url);
    }
    links
}

/// The link carried by a Kodik episode entry: `{"link": "…"}` wins, otherwise
/// the scalar value is used. Blank object links fall through to org.json's
/// string form of the object, exactly like Kotlin.
fn episode_link(value: &Value) -> String {
    match value {
        Value::Object(episode) => {
            let link = opt_string(episode.get("link"));
            if link.trim().is_empty() {
                opt_string(Some(value))
            } else {
                link
            }
        }
        _ => opt_string(Some(value)),
    }
}

/// One decoded Kodik link value: arrays use element 0's `src` (or the scalar
/// element), objects use `src` then `link`, strings pass through.
fn link_value(value: &Value) -> String {
    match value {
        Value::Array(items) => match items.first() {
            Some(Value::Object(item)) => opt_string(item.get("src")),
            other => opt_string(other),
        },
        Value::Object(item) => {
            let src = opt_string(item.get("src"));
            if src.trim().is_empty() {
                opt_string(item.get("link"))
            } else {
                src
            }
        }
        Value::String(text) => text.clone(),
        _ => String::new(),
    }
}

/// Port of `parseKodikLinks`: direct m3u8 links first; otherwise
/// `links` / `result.links`, all value shapes, skipping blank and literal
/// `"null"`, decoding each URL and keeping only playable results. Keys are
/// normalized when possible and insertion order is preserved.
pub fn extract_kodik_links(body: &str) -> Vec<(String, String)> {
    let direct = extract_m3u8_links(body);
    if !direct.is_empty() {
        return direct;
    }

    let Some(root) = parse_root(body) else {
        return Vec::new();
    };
    let Some(root) = root.as_object() else {
        return Vec::new();
    };
    let links = root.get("links").and_then(Value::as_object).or_else(|| {
        root.get("result")
            .and_then(Value::as_object)
            .and_then(|result| result.get("links"))
            .and_then(Value::as_object)
    });
    let Some(links) = links else {
        return Vec::new();
    };

    let mut decoded_links: Vec<(String, String)> = Vec::new();
    for (key, value) in links {
        let url = link_value(value);
        // JSON-null stringifies to the literal "null"; both it and blanks are
        // unusable without a pointless ROT scan.
        if url.trim().is_empty() || url == "null" {
            continue;
        }
        let decoded = decode_kodik_url(&url);
        if decoded.starts_with("http") || decoded.contains(".m3u8") || decoded.contains("mp4") {
            upsert(
                &mut decoded_links,
                normalize_quality(key).unwrap_or_else(|| key.clone()),
                decoded,
            );
        }
    }
    decoded_links
}

// --- Kodik episodes ---------------------------------------------------------

fn kodik_episode(number: i32, title: String, value: &Value) -> AnimeEpisode {
    let link = episode_link(value);
    AnimeEpisode {
        number,
        title: Some(title),
        max_quality: quality_from_link(Some(&link), Some("720p")),
        link: Some(link),
        id: None,
        season: None,
    }
}

/// Port of `extractKodikEpisodes`: seasons (with a `Сезон N, ` prefix for N>1),
/// direct episodes, then specials numbered `N + 10000`; first record per
/// number wins and the result is sorted ascending.
pub fn extract_kodik_episodes(item_json: &str) -> Vec<AnimeEpisode> {
    let Some(root) = parse_root(item_json) else {
        return Vec::new();
    };
    let Some(item) = root.as_object() else {
        return Vec::new();
    };

    let mut episodes = Vec::new();
    if let Some(seasons) = item.get("seasons").and_then(Value::as_object) {
        for (season_key, season_value) in seasons {
            let Some(season) = season_value.as_object() else {
                continue;
            };
            let season_number = key_to_int(season_key);
            let Some(items) = season.get("episodes").and_then(Value::as_object) else {
                continue;
            };
            for (episode_key, value) in items {
                let Some(number) = key_to_int(episode_key) else {
                    continue;
                };
                let prefix = match season_number {
                    Some(season) if season > 1 => format!("Сезон {season}, "),
                    _ => String::new(),
                };
                episodes.push(kodik_episode(
                    number,
                    format!("{prefix}Серия {number}"),
                    value,
                ));
            }
        }
    }

    if let Some(items) = item.get("episodes").and_then(Value::as_object) {
        for (episode_key, value) in items {
            let Some(number) = key_to_int(episode_key) else {
                continue;
            };
            episodes.push(kodik_episode(number, format!("Серия {number}"), value));
        }
    }

    if let Some(specials) = item.get("specials").and_then(Value::as_object) {
        for (special_key, value) in specials {
            let Some(number) = key_to_int(special_key) else {
                continue;
            };
            // Kotlin's Int addition wraps; wrapping_add keeps the same values
            // for absurd keys without a debug-build panic.
            episodes.push(kodik_episode(
                number.wrapping_add(10_000),
                format!("Special {number}"),
                value,
            ));
        }
    }

    let mut seen = HashSet::new();
    episodes.retain(|episode| seen.insert(episode.number));
    episodes.sort_by_key(|episode| episode.number);
    episodes
}

// --- JSON contracts ---------------------------------------------------------

/// JSON array of `{number,title,link,id,season,maxQuality}`.
pub fn episodes_json(release_json: &str) -> String {
    serde_json::to_string(&parse_aniliberty_episodes(release_json))
        .unwrap_or_else(|_| "[]".to_string())
}

/// JSON object keyed by episode number:
/// `{"1":{"opening":{"startSec","endSec"}|null,"ending":…,"sourceDurationSec":null|Int}}`.
pub fn skips_json(release_json: &str) -> String {
    let mut root = Map::new();
    for (number, entry) in parse_aniliberty_skips(release_json) {
        root.insert(
            number.to_string(),
            serde_json::to_value(entry).unwrap_or(Value::Null),
        );
    }
    serde_json::to_string(&Value::Object(root)).unwrap_or_else(|_| "{}".to_string())
}

/// JSON array of `[quality, url]` pairs.
pub fn kodik_links_json(body: &str) -> String {
    serde_json::to_string(&extract_kodik_links(body)).unwrap_or_else(|_| "[]".to_string())
}

/// JSON array in the same shape as [`episodes_json`].
pub fn kodik_episodes_json(item_json: &str) -> String {
    serde_json::to_string(&extract_kodik_episodes(item_json)).unwrap_or_else(|_| "[]".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::engine::general_purpose::STANDARD;
    use serde_json::json;

    fn base64(value: &str) -> String {
        STANDARD.encode(value.as_bytes())
    }

    /// Builds a valid `decodeKodikToken` input from two equal-base64-length
    /// plaintext halves (each half is independently encoded and reversed).
    fn kodik_token(first: &str, second: &str) -> String {
        let first: String = base64(first).chars().rev().collect();
        let second: String = base64(second).chars().rev().collect();
        format!("{first}{second}")
    }

    fn rot_encode(value: &str, rot: i32) -> String {
        STANDARD
            .encode(value.as_bytes())
            .chars()
            .map(|character| rot_shift(character, -rot))
            .collect()
    }

    // --- AniLiberty episodes ------------------------------------------------

    #[test]
    fn aniliberty_episodes_fall_back_ordinal_sort_order_id_and_sort() {
        let release = r#"{"episodes":[
            {"ordinal":3,"name":"Третий","id":30,"hls_720":"x"},
            {"ordinal":1,"name":"Первый","id":10,"hls_1080":"y","hls_720":"z"},
            {"ordinal":7.5,"name":"Дробный","id":7},
            {"sort_order":2,"name_english":"Second","id":20},
            {"ordinal":0,"sort_order":0,"id":5},
            {"id":4}
        ]}"#;
        let episodes = parse_aniliberty_episodes(release);

        assert_eq!(
            episodes
                .iter()
                .map(|episode| episode.number)
                .collect::<Vec<_>>(),
            vec![1, 2, 3, 4, 5, 7]
        );
        assert_eq!(episodes[0].title.as_deref(), Some("Первый"));
        assert_eq!(episodes[0].id, Some(10));
        assert_eq!(episodes[0].max_quality.as_deref(), Some("1080p"));
        assert_eq!(episodes[1].title.as_deref(), Some("Second"));
        assert_eq!(episodes[1].max_quality, None);
        assert_eq!(episodes[2].max_quality.as_deref(), Some("720p"));
        assert_eq!(episodes[3].title.as_deref(), Some("Серия 4"));
        assert_eq!(episodes[4].title.as_deref(), Some("Серия 5"));
        // 7.5 -> Number.intValue() -> 7.
        assert_eq!(episodes[5].title.as_deref(), Some("Дробный"));
        assert!(episodes
            .iter()
            .all(|episode| episode.link.is_none() && episode.season.is_none()));
    }

    #[test]
    fn aniliberty_episodes_distinct_by_number_keeps_first_and_sorts() {
        let release = r#"{"episodes":[
            {"ordinal":2,"name":"Первый вариант","id":22},
            {"ordinal":1,"name":"Первая","id":11},
            {"ordinal":2,"name":"Второй вариант","id":23}
        ]}"#;
        let episodes = parse_aniliberty_episodes(release);
        assert_eq!(episodes.len(), 2);
        assert_eq!(episodes[0].number, 1);
        assert_eq!(episodes[1].number, 2);
        assert_eq!(episodes[1].title.as_deref(), Some("Первый вариант"));
        assert_eq!(episodes[1].id, Some(22));
    }

    #[test]
    fn aniliberty_episodes_clean_titles_and_hls_hints() {
        let release = r#"{"episodes":[
            {"ordinal":1,"name":"  ","name_english":"English","hls_1080":" "},
            {"ordinal":2,"name":"null","name_english":"null","hls_1080":"x"},
            {"ordinal":3,"name":"Имя","hls_720":"x"}
        ]}"#;
        let episodes = parse_aniliberty_episodes(release);
        assert_eq!(episodes[0].title.as_deref(), Some("English"));
        assert_eq!(episodes[0].max_quality, None);
        assert_eq!(episodes[1].title.as_deref(), Some("Серия 2"));
        assert_eq!(episodes[1].max_quality.as_deref(), Some("1080p"));
        assert_eq!(episodes[2].title.as_deref(), Some("Имя"));
        assert_eq!(episodes[2].max_quality.as_deref(), Some("720p"));
    }

    #[test]
    fn aniliberty_episodes_reject_malformed_or_non_object_items() {
        assert!(parse_aniliberty_episodes("not json").is_empty());
        assert!(parse_aniliberty_episodes(r#"{"episodes":{}}"#).is_empty());
        assert!(parse_aniliberty_episodes("[]").is_empty());
        assert!(parse_aniliberty_episodes(
            r#"{"episodes":[1,"x",null,{"ordinal":0},{"ordinal":-3}]}"#
        )
        .is_empty());
    }

    #[test]
    fn aniliberty_episodes_json_has_all_fields() {
        let json = episodes_json(r#"{"episodes":[{"ordinal":1,"name":"Первая","id":9}]}"#);
        let value: Value = serde_json::from_str(&json).expect("valid json");
        assert_eq!(
            value,
            json!([{
                "number": 1,
                "title": "Первая",
                "link": null,
                "id": 9,
                "season": null,
                "maxQuality": null
            }])
        );
        assert_eq!(episodes_json("bad"), "[]");
    }

    // --- AniLiberty skips ---------------------------------------------------

    #[test]
    fn aniliberty_skips_parse_ranges_and_duration() {
        let release = r#"{"episodes":[
            {"ordinal":1,"opening":{"start":90,"stop":180},"ending":{"start":1300,"stop":1400},"duration":1440},
            {"ordinal":2,"opening":{"start":0,"stop":90}},
            {"sort_order":5,"opening":{"start":5,"stop":15},"duration":0},
            {"ordinal":8,"opening":{"start":"10","stop":"20"},"duration":"1440"}
        ]}"#;
        let skips = parse_aniliberty_skips(release);

        assert_eq!(skips.len(), 4);
        assert_eq!(skips[0].0, 1);
        assert_eq!(
            skips[0].1.opening,
            Some(SkipRange {
                start_sec: 90,
                end_sec: 180
            })
        );
        assert_eq!(
            skips[0].1.ending,
            Some(SkipRange {
                start_sec: 1300,
                end_sec: 1400
            })
        );
        assert_eq!(skips[0].1.source_duration_sec, Some(1440));
        assert_eq!(
            skips[1].1.opening.as_ref().map(|range| range.start_sec),
            Some(0)
        );
        assert_eq!(skips[1].1.ending, None);
        assert_eq!(skips[1].1.source_duration_sec, None);
        assert_eq!(skips[2].0, 5);
        assert_eq!(skips[2].1.source_duration_sec, None);
        assert_eq!(skips[3].0, 8);
        assert_eq!(
            skips[3].1.opening.as_ref().map(|range| range.end_sec),
            Some(20)
        );
        assert_eq!(skips[3].1.source_duration_sec, Some(1440));
    }

    #[test]
    fn aniliberty_skips_reject_invalid_ranges_and_require_one_side() {
        let release = r#"{"episodes":[
            {"ordinal":1,"opening":{"start":-1,"stop":50}},
            {"ordinal":2,"opening":{"start":100,"stop":100}},
            {"ordinal":3,"opening":{"start":100,"stop":99}},
            {"ordinal":4,"opening":null,"ending":null},
            {"ordinal":5,"opening":[]},
            {"ordinal":6,"ending":{"start":60,"stop":90}},
            {"id":7,"opening":{"start":1,"stop":2}},
            {"ordinal":8,"opening":{"start":10,"stop":20},"ending":{"start":30,"stop":40}}
        ]}"#;
        let skips = parse_aniliberty_skips(release);
        assert_eq!(
            skips.iter().map(|(number, _)| *number).collect::<Vec<_>>(),
            vec![6, 8]
        );
        assert_eq!(skips[0].1.opening, None);
        assert_eq!(
            skips[0].1.ending.as_ref().map(|range| range.start_sec),
            Some(60)
        );
    }

    #[test]
    fn aniliberty_skips_duplicate_number_last_wins_and_json_contract() {
        let release = r#"{"episodes":[
            {"ordinal":1,"opening":{"start":10,"stop":20},"duration":100},
            {"ordinal":1,"opening":{"start":30,"stop":40},"duration":200}
        ]}"#;
        let skips = parse_aniliberty_skips(release);
        assert_eq!(skips.len(), 1);
        assert_eq!(
            skips[0].1.opening.as_ref().map(|range| range.start_sec),
            Some(30)
        );
        assert_eq!(skips[0].1.source_duration_sec, Some(200));

        let json = skips_json(release);
        let value: Value = serde_json::from_str(&json).expect("valid skips json");
        assert_eq!(
            value,
            json!({"1":{"opening":{"startSec":30,"endSec":40},"ending":null,"sourceDurationSec":200}})
        );
        assert_eq!(skips_json("bad"), "{}");
    }

    #[test]
    fn aniliberty_skips_malformed_returns_empty() {
        assert!(parse_aniliberty_skips("not json").is_empty());
        assert!(parse_aniliberty_skips(r#"{"episodes":"x"}"#).is_empty());
        assert!(parse_aniliberty_skips(r#"{"episodes":[]}"#).is_empty());
    }

    // --- Kodik token decoding -----------------------------------------------

    #[test]
    fn kodik_token_decodes_reversed_halves() {
        let token = kodik_token("abc", "def");
        assert_eq!(decode_kodik_token(&token), "abcdef");
        let token = kodik_token("тест", "сери");
        assert_eq!(decode_kodik_token(&token), "тестсери");
    }

    #[test]
    fn kodik_token_rejects_garbage_and_empty() {
        assert_eq!(decode_kodik_token(""), "");
        assert_eq!(decode_kodik_token("!!!!"), "");
        // Odd length leaves a one-character second half: invalid base64.
        assert_eq!(decode_kodik_token("a"), "");
    }

    #[test]
    fn kodik_tokens_read_stable_then_unstable_without_duplicates() {
        let first = kodik_token("abc", "def");
        let second = kodik_token("ghi", "jkl");
        let body = format!(
            r#"{{"stable":[{{"tokn":"{first}"}},{{"tokn":"  "}},{{"tokn":"{second}"}},3],
                "unstable":[{{"tokn":"{first}"}},{{"tokn":"{second}"}}]}}"#
        );
        assert_eq!(
            parse_kodik_tokens(&body),
            vec!["abcdef".to_string(), "ghijkl".to_string()]
        );
    }

    #[test]
    fn kodik_tokens_malformed_or_missing_groups_return_empty() {
        assert!(parse_kodik_tokens("not json").is_empty());
        assert!(parse_kodik_tokens("[]").is_empty());
        assert!(parse_kodik_tokens(r#"{"stable":"x","unstable":{}}"#).is_empty());
    }

    // --- Kodik URL decoding -------------------------------------------------

    #[test]
    fn kodik_url_passes_through_already_m3u8_values() {
        assert_eq!(
            decode_kodik_url("https://cdn.example.com/master.m3u8?token=1"),
            "https://cdn.example.com/master.m3u8?token=1"
        );
        assert_eq!(
            decode_kodik_url("//cdn.example.com/master.m3u8"),
            "https://cdn.example.com/master.m3u8"
        );
        assert_eq!(
            decode_kodik_url("relative/master.m3u8"),
            "relative/master.m3u8"
        );
        assert_eq!(
            decode_kodik_url(r"https:\/\/cdn.example.com\/master.m3u8"),
            "https://cdn.example.com/master.m3u8"
        );
    }

    #[test]
    fn kodik_url_decodes_every_rot_step() {
        let url = "http://example.com/video/index.m3u8?token=abc";
        for rot in 0..26 {
            let encoded = rot_encode(url, rot);
            assert_eq!(
                decode_kodik_url(&encoded),
                url,
                "rot {rot} should decode back to the URL"
            );
        }
    }

    #[test]
    fn kodik_url_accepts_protocol_relative_and_mp4_without_http() {
        let relative = "//cdn.example.com/live/index.m3u8";
        assert_eq!(
            decode_kodik_url(&rot_encode(relative, 4)),
            "https://cdn.example.com/live/index.m3u8"
        );
        let mp4 = "cdn.example.com/video/movie.mp4";
        assert_eq!(decode_kodik_url(&rot_encode(mp4, 7)), mp4);
    }

    #[test]
    fn kodik_url_failure_returns_cleaned_raw_input() {
        assert_eq!(decode_kodik_url("!!!!"), "!!!!");
        assert_eq!(decode_kodik_url(r"a\/b"), "a/b");
        assert_eq!(decode_kodik_url("not-base64"), "not-base64");
    }

    #[test]
    fn absolute_kodik_url_covers_all_prefixes() {
        assert_eq!(absolute_kodik_url("https://x/y"), "https://x/y");
        assert_eq!(absolute_kodik_url("httpx"), "httpx");
        assert_eq!(absolute_kodik_url("//cdn/x"), "https://cdn/x");
        assert_eq!(
            absolute_kodik_url("/seria/1"),
            "https://w.kdkonl.com/seria/1"
        );
        assert_eq!(
            absolute_kodik_url("seria/1"),
            "https://w.kdkonl.com/seria/1"
        );
    }

    // --- m3u8 extraction ----------------------------------------------------

    #[test]
    fn m3u8_links_extract_quality_prefix_and_infer_the_rest() {
        let text = concat!(
            r#"{"720p":"https:\/\/cdn.example.com\/720\/index.m3u8?token=1","#,
            r#""https:\/\/cdn.example.com\/1080\/index.m3u8","#,
            r#""'https:\/\/cdn.example.com\/live\/master.m3u8'"}"#
        );
        let links = extract_m3u8_links(text);
        assert_eq!(
            links,
            vec![
                (
                    "720p".to_string(),
                    "https://cdn.example.com/720/index.m3u8?token=1".to_string()
                ),
                (
                    "1080p".to_string(),
                    "https://cdn.example.com/1080/index.m3u8".to_string()
                ),
                (
                    "Auto".to_string(),
                    "https://cdn.example.com/live/master.m3u8".to_string()
                ),
            ]
        );
    }

    #[test]
    fn m3u8_links_keep_first_position_and_last_url_for_duplicates() {
        let text = concat!(
            r#""720p":"https:\/\/a\/1.m3u8","1080p":"https:\/\/a\/2.m3u8","#,
            r#""720p":"https:\/\/b\/3.m3u8""#
        );
        assert_eq!(
            extract_m3u8_links(text),
            vec![
                ("720p".to_string(), "https://b/3.m3u8".to_string()),
                ("1080p".to_string(), "https://a/2.m3u8".to_string()),
            ]
        );
    }

    #[test]
    fn m3u8_links_ignore_unquoted_or_non_http_values() {
        assert!(extract_m3u8_links("https://cdn/x.m3u8").is_empty());
        assert!(extract_m3u8_links(r#""ftp:\/\/cdn\/x.m3u8""#).is_empty());
        assert!(extract_m3u8_links(r#""https:\/\/cdn\/x.mp4""#).is_empty());
        assert!(extract_m3u8_links("").is_empty());
    }

    // --- Kodik JSON links ---------------------------------------------------

    #[test]
    fn kodik_links_support_array_object_and_string_shapes() {
        let encoded_m3u8 = rot_encode("https://cdn.example.com/1080.m3u8", 3);
        let body = format!(
            r#"{{"links":{{
                "1080p":[{{"src":"{encoded_m3u8}"}}],
                "720p":["https://cdn.example.com/720.mp4"],
                "480p":{{"src":"https://cdn.example.com/480.mp4"}},
                "360p":{{"link":"https://cdn.example.com/360.mp4"}},
                "240p":"https://cdn.example.com/240.mp4"
            }}}}"#
        );
        let links = extract_kodik_links(&body);
        assert_eq!(
            links,
            vec![
                (
                    "1080p".to_string(),
                    "https://cdn.example.com/1080.m3u8".to_string()
                ),
                (
                    "720p".to_string(),
                    "https://cdn.example.com/720.mp4".to_string()
                ),
                (
                    "480p".to_string(),
                    "https://cdn.example.com/480.mp4".to_string()
                ),
                (
                    "360p".to_string(),
                    "https://cdn.example.com/360.mp4".to_string()
                ),
                (
                    "240p".to_string(),
                    "https://cdn.example.com/240.mp4".to_string()
                ),
            ]
        );
    }

    #[test]
    fn kodik_links_use_result_links_and_skip_blank_or_null() {
        let body = r#"{"result":{"links":{
            "720p":[{"src":"https://cdn.example.com/720.mp4"}],
            "1080p":"",
            "480p":"null",
            "360p":null,
            "240p":123
        }}}"#;
        assert_eq!(
            extract_kodik_links(body),
            vec![(
                "720p".to_string(),
                "https://cdn.example.com/720.mp4".to_string()
            )]
        );
    }

    #[test]
    fn kodik_links_decode_rot_and_normalize_duplicate_quality_keys() {
        let encoded = rot_encode("https://cdn.example.com/video/1080.mp4", 6);
        let body = format!(
            r#"{{"links":{{"1080":"{encoded}","FHD":"https://cdn.example.com/alt/1080.mp4","Auto":"https://cdn.example.com/auto.mp4"}}}}"#
        );
        let links = extract_kodik_links(&body);
        assert_eq!(
            links,
            vec![
                (
                    "1080p".to_string(),
                    "https://cdn.example.com/alt/1080.mp4".to_string()
                ),
                (
                    "Auto".to_string(),
                    "https://cdn.example.com/auto.mp4".to_string()
                ),
            ]
        );
    }

    #[test]
    fn kodik_links_prefer_direct_m3u8_and_reject_malformed_json() {
        let body = concat!(
            r#"{"720p":"https:\/\/cdn.example.com\/720.m3u8","#,
            r#""links":{"1080p":"https://cdn.example.com/1080.m3u8"}}"#
        );
        assert_eq!(
            extract_kodik_links(body),
            vec![(
                "720p".to_string(),
                "https://cdn.example.com/720.m3u8".to_string()
            )]
        );
        assert!(extract_kodik_links("not json").is_empty());
        assert!(extract_kodik_links(r#"{"links":[]}"#).is_empty());
        assert!(extract_kodik_links("[]").is_empty());
    }

    #[test]
    fn kodik_links_json_emits_pairs() {
        let json =
            kodik_links_json(r#"{"links":{"720p":[{"src":"https://cdn.example.com/720.mp4"}]}}"#);
        assert_eq!(json, r#"[["720p","https://cdn.example.com/720.mp4"]]"#);
        assert_eq!(kodik_links_json("bad"), "[]");
    }

    // --- Kodik episodes -----------------------------------------------------

    const KODIK_EPISODES: &str = r#"{
        "seasons":{
            "1":{"episodes":{
                "1":{"link":"//kodik.info/seria/1/a/720p"},
                "2":"//kodik.info/seria/1/b/1080p"
            }},
            "2":{"episodes":{
                "1":{"link":"//kodik.info/seria/2/a/480p"},
                "3":{"link":"//kodik.info/seria/2/b/720p"}
            }},
            "x":{"episodes":{"4":"//kodik.info/seria/x/4/360p"}}
        },
        "episodes":{
            "5":"//kodik.info/seria/direct/5/720p",
            "1":"//kodik.info/seria/direct/1/1080p",
            "x":"//kodik.info/seria/direct/x/720p"
        },
        "specials":{"1":{"link":"//kodik.info/seria/sp/1/360p"}}
    }"#;

    #[test]
    fn kodik_episodes_traverse_seasons_with_titles_and_quality() {
        let episodes = extract_kodik_episodes(KODIK_EPISODES);

        // Season 2 episode 1 and direct episode 1 lose to season 1 episode 1
        // (first traversal record wins). Non-numeric season keys still parse
        // their episodes, just without a title prefix.
        assert_eq!(
            episodes
                .iter()
                .map(|episode| episode.number)
                .collect::<Vec<_>>(),
            vec![1, 2, 3, 4, 5, 10_001]
        );
        assert_eq!(episodes[0].title.as_deref(), Some("Серия 1"));
        assert_eq!(episodes[1].title.as_deref(), Some("Серия 2"));
        assert_eq!(episodes[2].title.as_deref(), Some("Сезон 2, Серия 3"));
        assert_eq!(episodes[3].title.as_deref(), Some("Серия 4"));
        assert_eq!(episodes[4].title.as_deref(), Some("Серия 5"));
        assert_eq!(episodes[5].title.as_deref(), Some("Special 1"));

        assert_eq!(
            episodes[0].link.as_deref(),
            Some("//kodik.info/seria/1/a/720p")
        );
        assert_eq!(episodes[1].max_quality.as_deref(), Some("1080p"));
        assert_eq!(episodes[2].max_quality.as_deref(), Some("720p"));
        assert_eq!(episodes[3].max_quality.as_deref(), Some("360p"));
        assert_eq!(episodes[5].max_quality.as_deref(), Some("360p"));
        assert!(episodes
            .iter()
            .all(|episode| episode.id.is_none() && episode.season.is_none()));
    }

    #[test]
    fn kodik_episodes_json_duplicate_keys_last_value_wins() {
        // org.json's put() and serde_json's map both replace a duplicate key,
        // so the second record is the one traversal sees.
        let body = r#"{"episodes":{
            "1":{"link":"//kodik.info/seria/1/a/1080p"},
            "1":{"link":"//kodik.info/seria/1/b/360p"}
        }}"#;
        let episodes = extract_kodik_episodes(body);
        assert_eq!(episodes.len(), 1);
        assert_eq!(
            episodes[0].link.as_deref(),
            Some("//kodik.info/seria/1/b/360p")
        );
        assert_eq!(episodes[0].max_quality.as_deref(), Some("360p"));
    }

    #[test]
    fn kodik_episodes_use_720p_fallback_and_wrap_special_numbers() {
        let body = r#"{"episodes":{
            "1":{"link":"//kodik.info/seria/1/a"},
            "2":"//kodik.info/seria/1/b/2160p"
        }}"#;
        let episodes = extract_kodik_episodes(body);
        assert_eq!(episodes[0].max_quality.as_deref(), Some("720p"));
        assert_eq!(episodes[1].max_quality.as_deref(), Some("2160p"));

        let specials = extract_kodik_episodes(r#"{"specials":{"2147483647":"//kodik.info/sp"}}"#);
        // Int.MAX_VALUE + 10000 wraps in Kotlin; no panic here either.
        assert_eq!(specials.len(), 1);
        assert_eq!(specials[0].number, 2_147_483_647_i32.wrapping_add(10_000));
        assert_eq!(specials[0].title.as_deref(), Some("Special 2147483647"));
    }

    #[test]
    fn kodik_episodes_reject_malformed_and_empty_payloads() {
        assert!(extract_kodik_episodes("not json").is_empty());
        assert!(extract_kodik_episodes("[]").is_empty());
        assert!(extract_kodik_episodes(r#"{"seasons":[],"episodes":[],"specials":[]}"#).is_empty());
        assert!(extract_kodik_episodes(r#"{"seasons":{"1":{"episodes":{"x":"y"}}}}"#).is_empty());
    }

    #[test]
    fn kodik_episodes_json_has_the_anime_episode_contract() {
        let json =
            kodik_episodes_json(r#"{"episodes":{"7":{"link":"//kodik.info/seria/7/a/480p"}}}"#);
        let value: Value = serde_json::from_str(&json).expect("valid episodes json");
        assert_eq!(
            value,
            json!([{
                "number": 7,
                "title": "Серия 7",
                "link": "//kodik.info/seria/7/a/480p",
                "id": null,
                "season": null,
                "maxQuality": "480p"
            }])
        );
        assert_eq!(kodik_episodes_json("bad"), "[]");
    }

    // --- quality ------------------------------------------------------------

    #[test]
    fn quality_normalization_matches_every_branch() {
        assert_eq!(normalize_quality("2160p"), Some("2160p".to_string()));
        assert_eq!(normalize_quality("4K"), Some("2160p".to_string()));
        assert_eq!(normalize_quality("UHD"), Some("2160p".to_string()));
        assert_eq!(normalize_quality("1080"), Some("1080p".to_string()));
        assert_eq!(normalize_quality("Full HD"), Some("1080p".to_string()));
        assert_eq!(normalize_quality("FHD"), Some("1080p".to_string()));
        assert_eq!(normalize_quality("720p"), Some("720p".to_string()));
        assert_eq!(normalize_quality("HD"), Some("720p".to_string()));
        assert_eq!(normalize_quality("480p"), Some("480p".to_string()));
        assert_eq!(normalize_quality("SD"), Some("480p".to_string()));
        assert_eq!(normalize_quality("360p"), Some("360p".to_string()));
        assert_eq!(normalize_quality("low"), Some("360p".to_string()));
        assert_eq!(normalize_quality("240p"), Some("240p".to_string()));
        assert_eq!(normalize_quality("Auto"), None);
        assert_eq!(normalize_quality(""), None);
    }

    #[test]
    fn quality_inference_probes_the_url() {
        assert_eq!(infer_quality("https://cdn/1080/index.m3u8"), "1080p");
        assert_eq!(infer_quality("https://cdn/720p/index.m3u8"), "720p");
        assert_eq!(infer_quality("https://cdn/master.m3u8"), "Auto");
    }

    #[test]
    fn quality_from_link_takes_last_tag_and_ignores_query_fragment() {
        assert_eq!(
            quality_from_link(Some("//kodik.info/seria/1/a/720p"), None).as_deref(),
            Some("720p")
        );
        assert_eq!(
            quality_from_link(Some("https://x/1080/720p?token=1"), None).as_deref(),
            Some("720p")
        );
        assert_eq!(
            quality_from_link(Some("https://x/1080p#frag/360p"), None).as_deref(),
            Some("1080p")
        );
        assert_eq!(
            quality_from_link(Some("https://x/seria/2160"), None).as_deref(),
            Some("2160p")
        );
        assert_eq!(
            quality_from_link(Some("https://x/seria/480P"), None).as_deref(),
            Some("480p")
        );
    }

    #[test]
    fn quality_from_link_uses_fallback_or_none() {
        assert_eq!(
            quality_from_link(Some("https://x/seria/1/a"), Some("720p")).as_deref(),
            Some("720p")
        );
        assert_eq!(quality_from_link(Some("https://x/seria/1/a"), None), None);
        assert_eq!(
            quality_from_link(None, Some("1080p")).as_deref(),
            Some("1080p")
        );
        assert_eq!(quality_from_link(None, None), None);
        assert_eq!(
            quality_from_link(Some("https://x/seria/1440p"), None).as_deref(),
            Some("1440p")
        );
    }
}

#![allow(dead_code)]

//! Anixart pure parsing helpers.
//!
//! Mirrors the deterministic half of `AnixartVideoResolver.kt`: translation ids,
//! dead-source detection, the release → dubbers → sources → episodes listing
//! shapes, host ordering and episode unioning. HTTP, mirror rotation, tokens,
//! caches and coroutines stay in Kotlin; every function here is panic-free on
//! untrusted input and never splits UTF-8 on a non-boundary.
//!
//! Kotlin orchestration that is intentionally *not* ported:
//! * `fetchSources` falling back to `episode/updates` pages 0..5 when the
//!   official list is empty (one page is exposed via
//!   [`parse_sources_from_updates`]);
//! * `fetchFlatTranslations` / `resolveStream` network fan-out and the
//!   `resolveEpisodeUrl` sniffing pipeline.

use once_cell::sync::Lazy;
use regex::Regex;
use serde_json::{Map, Value};
use std::collections::HashSet;

/// `AnixartVideoResolver.Dubber`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Dubber {
    pub id: i32,
    pub name: String,
    pub is_sub: bool,
    pub view_count: i32,
    pub pinned: bool,
}

/// `AnixartVideoResolver.VideoSource` (Kodik, Sibnet, Libria, ...).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VideoSource {
    pub id: i32,
    pub name: String,
}

/// `AnixartVideoResolver.Episode`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Episode {
    pub position: i32,
    pub name: String,
    pub url: String,
    pub iframe: bool,
}

/// Decoded `translationId`: `releaseId:dubberId` or the legacy
/// `releaseId:dubberId:sourceId` form.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TranslationRef {
    pub release_id: i32,
    pub dubber_id: i32,
    /// `None` means all dubber hosts with auto-fallback (v2); `Some` pins one.
    pub source_id: Option<i32>,
}

/// `AnixartVideoResolver.UnitedEpisodes`: episodes from the richest host plus
/// the best quality hint seen for each position across all hosts.
///
/// `best_quality` keeps first-insertion order, matching Kotlin's `mutableMapOf`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UnitedEpisodes {
    pub episodes: Vec<Episode>,
    pub best_quality: Vec<(i32, String)>,
}

// --- helpers ----------------------------------------------------------------

/// `JSONObject.optInt(key, fallback)`: numbers truncate to int, numeric strings
/// parse without trimming, everything else falls back.
fn opt_int(value: Option<&Value>, fallback: i32) -> i32 {
    match value {
        Some(Value::Number(number)) => number
            .as_i64()
            .map(|value| value as i32)
            .or_else(|| number.as_f64().map(|value| value as i32))
            .unwrap_or(fallback),
        Some(Value::String(text)) => text.parse::<i32>().unwrap_or(fallback),
        _ => fallback,
    }
}

/// `JSONObject.optBoolean(key, fallback)`: booleans and `"true"`/`"false"`
/// strings (case-insensitive) are recognized.
fn opt_bool(value: Option<&Value>, fallback: bool) -> bool {
    match value {
        Some(Value::Bool(flag)) => *flag,
        Some(Value::String(text)) => {
            if text.eq_ignore_ascii_case("true") {
                true
            } else if text.eq_ignore_ascii_case("false") {
                false
            } else {
                fallback
            }
        }
        _ => fallback,
    }
}

/// Lenient `JSONObject.optString(key)`: missing/null/containers become `""`,
/// scalars stringify.
fn opt_string(value: Option<&Value>) -> String {
    match value {
        None | Some(Value::Null) => String::new(),
        Some(Value::String(text)) => text.clone(),
        Some(Value::Bool(flag)) => flag.to_string(),
        Some(Value::Number(number)) => number.to_string(),
        Some(Value::Object(_)) | Some(Value::Array(_)) => String::new(),
    }
}

/// Kotlin `String.isBlank()`.
fn is_blank(value: &str) -> bool {
    value.trim().is_empty()
}

/// Parses the common `code == 0` gate. Missing/mistyped codes fail like
/// Kotlin's `optInt("code", -1) != 0`.
fn parse_success_object(response_json: &str) -> Option<Value> {
    let root: Value = serde_json::from_str(response_json).ok()?;
    if opt_int(root.get("code"), -1) != 0 {
        return None;
    }
    Some(root)
}

static UNUSABLE_SOURCE_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)не\s*работает").expect("valid anixart unusable regex"));

static QUALITY_TAG_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"(?i)^(2160|1440|1080|720|480|360|240)p?$").expect("valid anixart quality regex")
});

/// Kotlin `AnimeStreamResolver.qualityFromLink`: the last path segment that
/// looks like a quality tag (`720`, `720p`, `1080P`), normalized to `NNNNp`.
/// Query and fragment are dropped before splitting.
fn quality_from_link(link: &str) -> Option<String> {
    let without_query = link.split_once('?').map_or(link, |(head, _)| head);
    let path = without_query
        .split_once('#')
        .map_or(without_query, |(head, _)| head);
    path.split('/')
        .rev()
        .find(|segment| QUALITY_TAG_RE.is_match(segment))
        .map(|segment| {
            let lower = segment.to_lowercase();
            let stem = lower.strip_suffix('p').unwrap_or(&lower);
            format!("{stem}p")
        })
}

/// Kotlin `qualityRank`: `"NNNNp"` (or bare `"NNNN"`) ranks by its numeric
/// prefix when that prefix is at most four chars; unknown labels rank 0.
fn quality_rank(quality: &str) -> i32 {
    let head = quality.split_once('p').map_or(quality, |(head, _)| head);
    if head.chars().count() <= 4 {
        head.parse::<i32>().unwrap_or(0)
    } else {
        0
    }
}

/// Parses one episode object in the listing/union shape: non-blank url and a
/// non-negative position are required.
fn episode_from_value(value: &Value) -> Option<Episode> {
    let object = value.as_object()?;
    let url = opt_string(object.get("url"));
    if is_blank(&url) {
        return None;
    }
    let position = opt_int(object.get("position"), -1);
    if position < 0 {
        return None;
    }
    let name = opt_string(object.get("name"));
    Some(Episode {
        position,
        name: if is_blank(&name) {
            "Серия".to_string()
        } else {
            name
        },
        url,
        iframe: opt_bool(object.get("iframe"), false),
    })
}

/// Parses a per-source union payload: either an array of episode arrays or an
/// array of `{"episodes": [...]}` objects. Anything else is an empty source.
fn parse_per_source_episodes(per_source_json: &str) -> Vec<Vec<Episode>> {
    let Ok(root) = serde_json::from_str::<Value>(per_source_json) else {
        return Vec::new();
    };
    let Some(sources) = root.as_array() else {
        return Vec::new();
    };
    sources
        .iter()
        .map(|source| {
            let rows = match source {
                Value::Array(rows) => rows.as_slice(),
                Value::Object(object) => object
                    .get("episodes")
                    .and_then(Value::as_array)
                    .map(Vec::as_slice)
                    .unwrap_or(&[]),
                _ => &[],
            };
            rows.iter().filter_map(episode_from_value).collect()
        })
        .collect()
}

fn episode_json(episode: &Episode) -> Value {
    let mut object = Map::new();
    object.insert("position".to_string(), Value::from(episode.position));
    object.insert("name".to_string(), Value::String(episode.name.clone()));
    object.insert("url".to_string(), Value::String(episode.url.clone()));
    object.insert("iframe".to_string(), Value::Bool(episode.iframe));
    Value::Object(object)
}

fn dubber_json(dubber: &Dubber) -> Value {
    let mut object = Map::new();
    object.insert("id".to_string(), Value::from(dubber.id));
    object.insert("name".to_string(), Value::String(dubber.name.clone()));
    object.insert("isSub".to_string(), Value::Bool(dubber.is_sub));
    object.insert("viewCount".to_string(), Value::from(dubber.view_count));
    object.insert("pinned".to_string(), Value::Bool(dubber.pinned));
    Value::Object(object)
}

fn source_json(source: &VideoSource) -> Value {
    let mut object = Map::new();
    object.insert("id".to_string(), Value::from(source.id));
    object.insert("name".to_string(), Value::String(source.name.clone()));
    Value::Object(object)
}

fn array_json(values: Vec<Value>) -> String {
    serde_json::to_string(&values).unwrap_or_else(|_| "[]".to_string())
}

// --- translation ids / labels ----------------------------------------------

/// `AnixartVideoResolver.encodeTranslationId`: `"releaseId:dubberId"`.
pub fn encode_translation_id(release_id: i32, dubber_id: i32) -> String {
    format!("{release_id}:{dubber_id}")
}

/// `AnixartVideoResolver.decodeTranslationId`.
///
/// Accepts exactly two or three colon-separated positive integers; zero,
/// negative, non-numeric, empty or extra parts return `None`.
pub fn decode_translation_id(value: &str) -> Option<TranslationRef> {
    let parts: Vec<i32> = value
        .split(':')
        .map(|part| part.parse::<i32>().ok())
        .collect::<Option<Vec<_>>>()?;
    if !parts.iter().all(|part| *part > 0) {
        return None;
    }
    match parts.as_slice() {
        [release_id, dubber_id] => Some(TranslationRef {
            release_id: *release_id,
            dubber_id: *dubber_id,
            source_id: None,
        }),
        [release_id, dubber_id, source_id] => Some(TranslationRef {
            release_id: *release_id,
            dubber_id: *dubber_id,
            source_id: Some(*source_id),
        }),
        _ => None,
    }
}

/// Anixart marks dead hosts in the display name ("Источник 3 (не работает)").
pub fn is_unusable_source_name(name: Option<&str>) -> bool {
    name.map(|name| UNUSABLE_SOURCE_RE.is_match(name))
        .unwrap_or(false)
}

/// `AnixartVideoResolver.dubberType`.
pub fn dubber_type(is_sub: bool) -> String {
    if is_sub { "sub" } else { "voice" }.to_string()
}

// --- listing parsers ---------------------------------------------------------

/// Parses `GET episode/{releaseId}` → `types[]`.
///
/// Rows with a non-positive id are skipped; blank names become
/// `"Озвучка {id}"`; flags/views default to `false`/`0`. Any non-zero/missing
/// `code`, malformed JSON or a non-object root yields an empty list. The
/// result is stably sorted pinned first, then by descending view count.
pub fn parse_dubbers(response_json: &str) -> Vec<Dubber> {
    let Some(root) = parse_success_object(response_json) else {
        return Vec::new();
    };
    let Some(types) = root.get("types").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut dubbers = Vec::new();
    for value in types {
        let Some(object) = value.as_object() else {
            continue;
        };
        let id = opt_int(object.get("id"), 0);
        if id <= 0 {
            continue;
        }
        let name = opt_string(object.get("name"));
        dubbers.push(Dubber {
            id,
            name: if is_blank(&name) {
                format!("Озвучка {id}")
            } else {
                name
            },
            is_sub: opt_bool(object.get("is_sub"), false),
            view_count: opt_int(object.get("view_count"), 0),
            pinned: opt_bool(object.get("pinned"), false),
        });
    }
    dubbers.sort_by(|left, right| {
        right
            .pinned
            .cmp(&left.pinned)
            .then_with(|| right.view_count.cmp(&left.view_count))
    });
    dubbers
}

/// Parses the official `GET episode/{releaseId}/{dubberId}` → `sources[]`.
///
/// Keeps only positive ids and names not marked dead; blank names become
/// `"Источник {id}"`. Order is API order. A missing/non-zero `code`, malformed
/// JSON or a non-object root yields an empty list. The Kotlin fallback to
/// `episode/updates` is orchestration: use [`parse_sources_from_updates`].
pub fn parse_sources(response_json: &str) -> Vec<VideoSource> {
    let Some(root) = parse_success_object(response_json) else {
        return Vec::new();
    };
    let Some(sources) = root.get("sources").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut parsed = Vec::new();
    for value in sources {
        let Some(object) = value.as_object() else {
            continue;
        };
        let id = opt_int(object.get("id"), 0);
        if id <= 0 {
            continue;
        }
        let name = opt_string(object.get("name"));
        if is_unusable_source_name(Some(&name)) {
            continue;
        }
        parsed.push(VideoSource {
            id,
            name: if is_blank(&name) {
                format!("Источник {id}")
            } else {
                name
            },
        });
    }
    parsed
}

/// Parses one page of `GET episode/updates/{releaseId}/{page}` → `content[]`.
///
/// Only rows whose `last_episode_type_update_id` equals `dubber_id` count.
/// Ids must be positive, duplicate ids keep the first name, dead names are
/// skipped, and the result preserves first-insertion order (Kotlin
/// `linkedMapOf`). Malformed JSON / non-zero `code` / missing `content` yield
/// an empty list.
pub fn parse_sources_from_updates(response_json: &str, dubber_id: i32) -> Vec<VideoSource> {
    let Some(root) = parse_success_object(response_json) else {
        return Vec::new();
    };
    let Some(rows) = root.get("content").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut found = Vec::new();
    let mut seen = HashSet::new();
    for value in rows {
        let Some(row) = value.as_object() else {
            continue;
        };
        if opt_int(row.get("last_episode_type_update_id"), 0) != dubber_id {
            continue;
        }
        let id = opt_int(row.get("last_episode_source_update_id"), 0);
        if id <= 0 || seen.contains(&id) {
            continue;
        }
        let name = opt_string(row.get("last_episode_source_update_name"));
        if is_unusable_source_name(Some(&name)) {
            continue;
        }
        seen.insert(id);
        found.push(VideoSource {
            id,
            name: if is_blank(&name) {
                format!("Источник {id}")
            } else {
                name
            },
        });
    }
    found
}

/// Parses `GET episode/{releaseId}/{dubberId}/{sourceId}?sort=1` → `episodes[]`.
///
/// Requires a positive-or-zero `position` and a non-blank `url`; blank names
/// become `"Серия"`, `iframe` defaults to `false`. The first row per position
/// wins (`distinctBy`), then rows are stably sorted by ascending position.
pub fn parse_episodes(response_json: &str) -> Vec<Episode> {
    let Some(root) = parse_success_object(response_json) else {
        return Vec::new();
    };
    let Some(rows) = root.get("episodes").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut parsed = Vec::new();
    for value in rows {
        let Some(episode) = episode_from_value(value) else {
            continue;
        };
        parsed.push(episode);
    }
    let mut seen = HashSet::new();
    parsed.retain(|episode| seen.insert(episode.position));
    parsed.sort_by_key(|episode| episode.position);
    parsed
}

/// Parses `GET episode/target/{releaseId}/{sourceId}/{position}` → `episode`.
///
/// Returns `None` on a non-zero/missing `code`, malformed JSON, a missing
/// `episode`, or a blank url. The response position overrides
/// `fallback_position` only when present and numeric; names default to
/// `"Серия"` and `iframe` to `false`.
pub fn parse_target_episode(response_json: &str, fallback_position: i32) -> Option<Episode> {
    let root = parse_success_object(response_json)?;
    let episode = root.get("episode")?;
    let object = episode.as_object()?;
    let url = opt_string(object.get("url"));
    if is_blank(&url) {
        return None;
    }
    let name = opt_string(object.get("name"));
    Some(Episode {
        position: opt_int(object.get("position"), fallback_position),
        name: if is_blank(&name) {
            "Серия".to_string()
        } else {
            name
        },
        url,
        iframe: opt_bool(object.get("iframe"), false),
    })
}

/// `AnixartVideoResolver.orderSourcesForResolve`: stable partition, non-Kodik
/// names first and anything containing `kodik` (case-insensitive) last. This
/// is ordering only, never a filter.
pub fn order_sources_for_resolve(sources_json: &str) -> Vec<VideoSource> {
    let Ok(root) = serde_json::from_str::<Value>(sources_json) else {
        return Vec::new();
    };
    let Some(rows) = root.as_array() else {
        return Vec::new();
    };
    let mut sources: Vec<VideoSource> = rows
        .iter()
        .filter_map(|value| {
            let object = value.as_object()?;
            Some(VideoSource {
                id: opt_int(object.get("id"), 0),
                name: opt_string(object.get("name")),
            })
        })
        .collect();
    sources.sort_by_key(|source| source.name.to_lowercase().contains("kodik"));
    sources
}

/// `AnixartVideoResolver.unionEpisodes`.
///
/// `per_source_json` is an array of already-listed episode arrays (see
/// [`parse_episodes`]), optionally wrapped as `{"episodes": [...]}` objects.
///
/// * `best_quality`: highest-ranked [`quality_from_link`] tag per position
///   across every source; ties keep the first seen.
/// * names: the first non-blank non-`"Серия"` name per position, copied onto
///   whichever list wins.
/// * episodes: the largest list (first on a tie), de-duplicated by position and
///   sorted ascending, with the collected names copied over.
pub fn union_episodes(per_source_json: &str) -> UnitedEpisodes {
    let per_source = parse_per_source_episodes(per_source_json);
    let mut best_quality: Vec<(i32, String)> = Vec::new();
    let mut names: Vec<(i32, String)> = Vec::new();

    for episodes in &per_source {
        for episode in episodes {
            if let Some(quality) = quality_from_link(&episode.url) {
                match best_quality
                    .iter_mut()
                    .find(|(position, _)| *position == episode.position)
                {
                    Some((_, current)) => {
                        if quality_rank(&quality) > quality_rank(current) {
                            *current = quality;
                        }
                    }
                    None => best_quality.push((episode.position, quality)),
                }
            }
            if !names
                .iter()
                .any(|(position, _)| *position == episode.position)
                && !is_blank(&episode.name)
                && episode.name != "Серия"
            {
                names.push((episode.position, episode.name.clone()));
            }
        }
    }

    // Kotlin `maxByOrNull` keeps the first maximum; Rust's `max_by_key` does
    // not, so compare explicitly.
    let mut richest: Option<&Vec<Episode>> = None;
    for episodes in &per_source {
        if richest.is_none_or(|best| episodes.len() > best.len()) {
            richest = Some(episodes);
        }
    }
    let Some(richest) = richest else {
        return UnitedEpisodes {
            episodes: Vec::new(),
            best_quality: Vec::new(),
        };
    };

    let mut seen = HashSet::new();
    let mut episodes: Vec<Episode> = richest
        .iter()
        .filter(|episode| seen.insert(episode.position))
        .cloned()
        .collect();
    episodes.sort_by_key(|episode| episode.position);
    for episode in &mut episodes {
        if let Some((_, name)) = names
            .iter()
            .find(|(position, _)| *position == episode.position)
        {
            episode.name = name.clone();
        }
    }

    UnitedEpisodes {
        episodes,
        best_quality,
    }
}

/// `AnixartVideoResolver.isHtmlEmbedPage`: Libria's `iframe.php` player and
/// any URL whose host is/libria.fun subdomain (case-insensitive path check).
/// Invalid URLs have no host and only the path fallback can match.
pub fn is_html_embed_page(url: &str) -> bool {
    let host = url::Url::parse(url)
        .ok()
        .and_then(|parsed| parsed.host_str().map(str::to_lowercase))
        .unwrap_or_default();
    host.contains("libria.fun") || url.to_lowercase().contains("/iframe.php")
}

// --- JSON contracts ----------------------------------------------------------

/// `[{id,name,isSub,viewCount,pinned}]`; `"[]"` for malformed/error payloads.
pub fn dubbers_json(response_json: &str) -> String {
    array_json(
        parse_dubbers(response_json)
            .iter()
            .map(dubber_json)
            .collect(),
    )
}

/// `[{id,name}]`; `"[]"` for malformed/error payloads.
pub fn sources_json(response_json: &str) -> String {
    array_json(
        parse_sources(response_json)
            .iter()
            .map(source_json)
            .collect(),
    )
}

/// `[{id,name}]` for one updates page.
pub fn sources_updates_json(response_json: &str, dubber_id: i32) -> String {
    array_json(
        parse_sources_from_updates(response_json, dubber_id)
            .iter()
            .map(source_json)
            .collect(),
    )
}

/// `[{position,name,url,iframe}]`.
pub fn episodes_json(response_json: &str) -> String {
    array_json(
        parse_episodes(response_json)
            .iter()
            .map(episode_json)
            .collect(),
    )
}

/// `{position,name,url,iframe}` or `null`.
pub fn target_episode_json(response_json: &str, fallback_position: i32) -> String {
    match parse_target_episode(response_json, fallback_position) {
        Some(episode) => {
            serde_json::to_string(&episode_json(&episode)).unwrap_or_else(|_| "null".to_string())
        }
        None => "null".to_string(),
    }
}

/// `{episodes:[...],bestQuality:{"<position>":"<quality>"}}`.
pub fn union_episodes_json(per_source_json: &str) -> String {
    let united = union_episodes(per_source_json);
    let mut object = Map::new();
    object.insert(
        "episodes".to_string(),
        Value::Array(united.episodes.iter().map(episode_json).collect()),
    );
    let mut best_quality = Map::new();
    for (position, quality) in united.best_quality {
        best_quality.insert(position.to_string(), Value::String(quality));
    }
    object.insert("bestQuality".to_string(), Value::Object(best_quality));
    serde_json::to_string(&Value::Object(object)).unwrap_or_else(|_| "{}".to_string())
}

/// Re-serializes a `[{id,name}]` list after the stable Kodik-last ordering.
pub fn order_sources_json(sources_json: &str) -> String {
    array_json(
        order_sources_for_resolve(sources_json)
            .iter()
            .map(source_json)
            .collect(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn parsed(value: String) -> Value {
        serde_json::from_str(&value).expect("valid JSON contract")
    }

    #[test]
    fn translation_id_roundtrips() {
        let encoded = encode_translation_id(19081, 2);
        assert_eq!(encoded, "19081:2");
        let reference = decode_translation_id(&encoded).expect("valid id");
        assert_eq!(reference.release_id, 19081);
        assert_eq!(reference.dubber_id, 2);
        assert_eq!(reference.source_id, None);
    }

    #[test]
    fn translation_id_reads_legacy_host_pinned_format() {
        let reference = decode_translation_id("19081:2:7").expect("valid legacy id");
        assert_eq!(reference.release_id, 19081);
        assert_eq!(reference.dubber_id, 2);
        assert_eq!(reference.source_id, Some(7));
    }

    #[test]
    fn translation_id_rejects_garbage() {
        for value in [
            "",
            "2",
            "a:b",
            "0:2",
            "2:0",
            "-1:2",
            "1:2:3:4",
            "1:2:",
            "1::2",
            "1:2:0",
            "1.5:2",
            " 1:2",
            "1:2 ",
            "2147483648:1",
        ] {
            assert_eq!(decode_translation_id(value), None, "{value:?}");
        }
    }

    #[test]
    fn translation_id_accepts_sign_and_leading_zeroes_like_kotlin() {
        let reference = decode_translation_id("+1:007").expect("Kotlin toIntOrNull accepts both");
        assert_eq!(reference.release_id, 1);
        assert_eq!(reference.dubber_id, 7);
    }

    #[test]
    fn dead_source_names_are_detected_case_insensitively() {
        assert!(is_unusable_source_name(Some("Источник 3 (не работает)")));
        assert!(is_unusable_source_name(Some("НЕ РАБОТАЕТ")));
        assert!(is_unusable_source_name(Some("Kodik — Не Работает")));
        assert!(!is_unusable_source_name(Some("Kodik")));
        assert!(!is_unusable_source_name(Some("Sibnet")));
        assert!(!is_unusable_source_name(None));
        assert!(!is_unusable_source_name(Some("")));
    }

    #[test]
    fn dead_source_names_allow_any_or_no_spacing() {
        assert!(is_unusable_source_name(Some("неработает")));
        assert!(is_unusable_source_name(Some("не   работает")));
        assert!(is_unusable_source_name(Some("не\tработает")));
        assert!(is_unusable_source_name(Some("не\nработает")));
    }

    #[test]
    fn dubber_type_maps_sub_flag() {
        assert_eq!(dubber_type(true), "sub");
        assert_eq!(dubber_type(false), "voice");
    }

    #[test]
    fn dubbers_sort_pinned_then_views_and_default_fields() {
        let body = json!({
            "code": 0,
            "types": [
                {"id": 5, "name": "Sibnet", "view_count": 900},
                {"id": 2, "name": "", "is_sub": true, "view_count": 10, "pinned": true},
                {"id": 7, "view_count": 900, "pinned": true},
                {"id": 9, "view_count": 2000}
            ]
        })
        .to_string();
        let dubbers = parse_dubbers(&body);
        assert_eq!(
            dubbers.iter().map(|d| d.id).collect::<Vec<_>>(),
            [7, 2, 9, 5]
        );
        assert!(dubbers[0].pinned);
        assert_eq!(dubbers[0].name, "Озвучка 7");
        assert!(dubbers[1].is_sub);
        assert_eq!(dubbers[1].name, "Озвучка 2");
        assert!(!dubbers[2].is_sub);
        assert!(!dubbers[2].pinned);
        assert_eq!(dubbers[2].id, 9);
        assert_eq!(dubbers[2].view_count, 2000);
        assert_eq!(dubbers[3].id, 5);
        assert_eq!(dubbers[3].view_count, 900);
    }

    #[test]
    fn dubbers_skip_non_positive_ids_and_non_objects() {
        let body = json!({
            "code": 0,
            "types": [
                {"id": 0, "name": "zero"},
                {"id": -3, "name": "negative"},
                "junk",
                null,
                {"id": 4, "name": "Kodik"}
            ]
        })
        .to_string();
        let dubbers = parse_dubbers(&body);
        assert_eq!(dubbers.len(), 1);
        assert_eq!(dubbers[0].id, 4);
    }

    #[test]
    fn dubbers_error_code_and_malformed_json_are_empty() {
        assert!(parse_dubbers(r#"{"code":1,"types":[{"id":1}]}"#).is_empty());
        assert!(parse_dubbers(r#"{"types":[{"id":1}]}"#).is_empty());
        assert!(parse_dubbers("not json").is_empty());
        assert!(parse_dubbers("[]").is_empty());
        assert!(parse_dubbers(r#"{"code":0,"types":{}}"#).is_empty());
    }

    #[test]
    fn sources_filter_dead_and_invalid_rows() {
        let body = json!({
            "code": 0,
            "sources": [
                {"id": 7, "name": "Kodik"},
                {"id": 9, "name": "Источник 9 (не работает)"},
                {"id": 0, "name": "Zero"},
                {"id": 218, "name": ""},
                {"id": 3, "name": "Sibnet"},
                "junk"
            ]
        })
        .to_string();
        let sources = parse_sources(&body);
        assert_eq!(
            sources,
            vec![
                VideoSource {
                    id: 7,
                    name: "Kodik".to_string()
                },
                VideoSource {
                    id: 218,
                    name: "Источник 218".to_string()
                },
                VideoSource {
                    id: 3,
                    name: "Sibnet".to_string()
                },
            ]
        );
    }

    #[test]
    fn sources_error_and_malformed_are_empty() {
        assert!(parse_sources(r#"{"code":2,"sources":[{"id":1,"name":"Kodik"}]}"#).is_empty());
        assert!(parse_sources("null").is_empty());
        assert!(parse_sources(r#"{"code":0,"sources":null}"#).is_empty());
        assert!(parse_sources("").is_empty());
    }

    #[test]
    fn updates_filter_by_dubber_and_keep_insertion_order() {
        let body = json!({
            "code": 0,
            "content": [
                {"last_episode_type_update_id": 2, "last_episode_source_update_id": 20,
                 "last_episode_source_update_name": "Libria"},
                {"last_episode_type_update_id": 3, "last_episode_source_update_id": 99,
                 "last_episode_source_update_name": "Wrong dubber"},
                {"last_episode_type_update_id": 2, "last_episode_source_update_id": 20,
                 "last_episode_source_update_name": "Libria duplicate"},
                {"last_episode_type_update_id": 2, "last_episode_source_update_id": 0,
                 "last_episode_source_update_name": "Zero"},
                {"last_episode_type_update_id": 2, "last_episode_source_update_id": 5,
                 "last_episode_source_update_name": "Sibnet (не работает)"},
                {"last_episode_type_update_id": 2, "last_episode_source_update_id": 8},
                {"last_episode_type_update_id": 2, "last_episode_source_update_id": 7,
                 "last_episode_source_update_name": "Kodik"}
            ]
        })
        .to_string();
        let sources = parse_sources_from_updates(&body, 2);
        assert_eq!(
            sources,
            vec![
                VideoSource {
                    id: 20,
                    name: "Libria".to_string()
                },
                VideoSource {
                    id: 8,
                    name: "Источник 8".to_string()
                },
                VideoSource {
                    id: 7,
                    name: "Kodik".to_string()
                },
            ]
        );
    }

    #[test]
    fn updates_error_and_empty_content_are_empty() {
        assert!(parse_sources_from_updates(r#"{"code":4,"content":[{"last_episode_type_update_id":2,"last_episode_source_update_id":1}]}"#, 2).is_empty());
        assert!(parse_sources_from_updates(r#"{"code":0,"content":[]}"#, 2).is_empty());
        assert!(parse_sources_from_updates(r#"{"code":0}"#, 2).is_empty());
        assert!(parse_sources_from_updates("junk", 2).is_empty());
    }

    #[test]
    fn episodes_apply_url_position_iframe_and_default_rules() {
        let body = json!({
            "code": 0,
            "episodes": [
                {"position": 2, "name": "Финал", "url": "https://kodikplayer.com/seria/2/abc/1080p", "iframe": true},
                {"position": 0, "url": "https://cdn.example/0.mp4"},
                {"position": -1, "url": "https://cdn.example/neg.mp4"},
                {"position": 3, "name": "   ", "url": "  "},
                {"position": 4, "name": "   ", "url": "https://cdn.example/4.mp4", "iframe": "false"},
                {"url": "https://cdn.example/missing-position.mp4"},
                "junk"
            ]
        })
        .to_string();
        let episodes = parse_episodes(&body);
        assert_eq!(
            episodes,
            vec![
                Episode {
                    position: 0,
                    name: "Серия".to_string(),
                    url: "https://cdn.example/0.mp4".to_string(),
                    iframe: false
                },
                Episode {
                    position: 2,
                    name: "Финал".to_string(),
                    url: "https://kodikplayer.com/seria/2/abc/1080p".to_string(),
                    iframe: true
                },
                Episode {
                    position: 4,
                    name: "Серия".to_string(),
                    url: "https://cdn.example/4.mp4".to_string(),
                    iframe: false
                },
            ]
        );
    }

    #[test]
    fn episodes_dedupe_keep_first_then_sort() {
        let body = json!({
            "code": 0,
            "episodes": [
                {"position": 3, "name": "third", "url": "https://cdn.example/3.mp4"},
                {"position": 1, "name": "first", "url": "https://cdn.example/1.mp4"},
                {"position": 3, "name": "duplicate", "url": "https://cdn.example/3-dup.mp4"},
                {"position": 2, "name": "second", "url": "https://cdn.example/2.mp4"}
            ]
        })
        .to_string();
        let episodes = parse_episodes(&body);
        assert_eq!(
            episodes.iter().map(|e| e.position).collect::<Vec<_>>(),
            [1, 2, 3]
        );
        assert_eq!(episodes[2].name, "third");
        assert_eq!(episodes[2].url, "https://cdn.example/3.mp4");
    }

    #[test]
    fn episodes_error_and_malformed_are_empty() {
        assert!(parse_episodes(r#"{"code":-1,"episodes":[{"position":1,"url":"u"}]}"#).is_empty());
        assert!(parse_episodes("").is_empty());
        assert!(parse_episodes(r#"{"code":0,"episodes":"nope"}"#).is_empty());
    }

    #[test]
    fn target_uses_response_position_or_fallback() {
        let body = json!({
            "code": 0,
            "episode": {"position": 12, "name": "Серия", "url": "https://cdn.example/12.mp4?sig=x", "iframe": true}
        })
        .to_string();
        let episode = parse_target_episode(&body, 5).expect("target");
        assert_eq!(episode.position, 12);
        assert!(episode.iframe);

        let fallback = json!({
            "code": 0,
            "episode": {"name": "", "url": "https://cdn.example/5.mp4"}
        })
        .to_string();
        let episode = parse_target_episode(&fallback, 5).expect("fallback target");
        assert_eq!(episode.position, 5);
        assert_eq!(episode.name, "Серия");
        assert!(!episode.iframe);
    }

    #[test]
    fn target_rejects_errors_and_blank_urls() {
        assert!(parse_target_episode(r#"{"code":1,"episode":{"url":"https://x"}}"#, 1).is_none());
        assert!(parse_target_episode(r#"{"code":0}"#, 1).is_none());
        assert!(parse_target_episode(r#"{"code":0,"episode":{"url":"  "}}"#, 1).is_none());
        assert!(parse_target_episode("not json", 1).is_none());
    }

    #[test]
    fn sources_order_puts_kodik_last_stably() {
        let body = json!([
            {"id": 7, "name": "Kodik"},
            {"id": 1, "name": "Sibnet"},
            {"id": 218, "name": "Libria"},
            {"id": 8, "name": "KODIK mirror"},
            {"id": 9, "name": "AniLibria Kodik"}
        ])
        .to_string();
        let ordered = order_sources_for_resolve(&body);
        assert_eq!(
            ordered.iter().map(|s| s.id).collect::<Vec<_>>(),
            [1, 218, 7, 8, 9]
        );
    }

    #[test]
    fn sources_order_handles_empty_and_malformed() {
        assert!(order_sources_for_resolve("").is_empty());
        assert!(order_sources_for_resolve(r#"{"id":1}"#).is_empty());
        assert!(
            order_sources_for_resolve("[null, 3, {\"id\":1,\"name\":\"Kodik\"}]")
                .iter()
                .all(|source| source.name.contains("Kodik"))
        );
    }

    #[test]
    fn union_takes_richest_and_best_quality_per_position() {
        let kodik = json!([
            {"position": 1, "name": "Серия", "url": "https://kodikplayer.com/seria/1/abc/720p", "iframe": true},
            {"position": 2, "name": "Серия", "url": "https://kodikplayer.com/seria/2/def/720p", "iframe": true}
        ]);
        let sibnet = json!([
            {"position": 1, "name": "1 серия", "url": "https://video.sibnet.ru/shell.php?videoid=1", "iframe": false}
        ]);
        let body = json!([kodik, sibnet]).to_string();
        let united = union_episodes(&body);
        assert_eq!(
            united
                .episodes
                .iter()
                .map(|e| e.position)
                .collect::<Vec<_>>(),
            [1, 2]
        );
        assert_eq!(united.episodes[0].name, "1 серия");
        assert_eq!(united.episodes[1].name, "Серия");
        assert_eq!(
            united.best_quality,
            vec![(1, "720p".to_string()), (2, "720p".to_string())]
        );
    }

    #[test]
    fn union_of_nothing_is_empty() {
        assert!(union_episodes("[]").episodes.is_empty());
        assert!(union_episodes("[]").best_quality.is_empty());
        assert!(union_episodes("junk").episodes.is_empty());
        assert!(union_episodes(r#"{"episodes":[]}"#).episodes.is_empty());
    }

    #[test]
    fn union_richness_ties_keep_the_first_list() {
        let first = json!([
            {"position": 1, "name": "Первый", "url": "https://a.example/1/480p", "iframe": false}
        ]);
        let second = json!([
            {"position": 1, "name": "Второй", "url": "https://b.example/1/1080p", "iframe": false}
        ]);
        let united = union_episodes(&json!([first, second]).to_string());
        assert_eq!(united.episodes.len(), 1);
        // Richest list is the first one; the name was already collected there.
        assert_eq!(united.episodes[0].name, "Первый");
        // Quality is best across all lists regardless of the richest choice.
        assert_eq!(united.best_quality, vec![(1, "1080p".to_string())]);
    }

    #[test]
    fn union_quality_higher_rank_wins_across_sources() {
        let low = json!([
            {"position": 1, "name": "a", "url": "https://a.example/1/720p", "iframe": false}
        ]);
        let high = json!([
            {"position": 1, "name": "b", "url": "https://b.example/1/1080p", "iframe": false}
        ]);
        // Both lists are equally rich, so the first list supplies the episode
        // row (and its name), while 1080p still wins the quality hint.
        let united = union_episodes(&json!([low, high]).to_string());
        assert_eq!(united.episodes.len(), 1);
        assert_eq!(united.episodes[0].name, "a");
        assert_eq!(united.best_quality, vec![(1, "1080p".to_string())]);
    }

    #[test]
    fn union_quality_accepts_bare_numbers_and_strips_query() {
        let first = json!([
            {"position": 1, "name": "a", "url": "https://cdn.example/seria/720?token=x", "iframe": false},
            {"position": 2, "name": "b", "url": "https://cdn.example/seria/480p#t=1", "iframe": false},
            {"position": 3, "name": "c", "url": "https://cdn.example/seria/1080p/oops", "iframe": false}
        ]);
        let united = union_episodes(&json!([first]).to_string());
        assert_eq!(
            united.best_quality,
            vec![
                (1, "720p".to_string()),
                (2, "480p".to_string()),
                (3, "1080p".to_string())
            ]
        );
    }

    #[test]
    fn union_ignores_blank_and_placeholder_names() {
        let first = json!([
            {"position": 1, "name": "Серия", "url": "https://a.example/1/720p", "iframe": false},
            {"position": 1, "name": "   ", "url": "https://a.example/1b/720p", "iframe": false}
        ]);
        let second = json!([
            {"position": 1, "name": "Настоящее имя", "url": "https://b.example/1", "iframe": false}
        ]);
        let united = union_episodes(&json!([first, second]).to_string());
        assert_eq!(united.episodes[0].name, "Настоящее имя");
    }

    #[test]
    fn html_embed_detection_matches_kotlin() {
        assert!(is_html_embed_page(
            "https://anixart.libria.fun/public/iframe.php?id=9161&ep=1&d=2026110112&s=x&ip=1.2.3.4"
        ));
        assert!(is_html_embed_page("https://example.org/iframe.php?id=1"));
        assert!(is_html_embed_page("https://example.org/IFRAME.PHP?id=1"));
        assert!(is_html_embed_page(
            "https://anixart.libria.fun/public/player?id=1"
        ));
        assert!(!is_html_embed_page(
            "https://cdn.example.org/video/master.m3u8"
        ));
        assert!(!is_html_embed_page(
            "https://kodikplayer.com/seria/1/abc/720p"
        ));
        assert!(!is_html_embed_page("not a url"));
    }

    #[test]
    fn json_contracts_are_camel_case() {
        let dubbers = parsed(dubbers_json(
            &json!({"code":0,"types":[{"id":2,"name":"AniDUB","is_sub":true,"view_count":5,"pinned":true}]})
                .to_string(),
        ));
        assert_eq!(
            dubbers,
            json!([{"id":2,"name":"AniDUB","isSub":true,"viewCount":5,"pinned":true}])
        );

        let sources = parsed(sources_json(
            &json!({"code":0,"sources":[{"id":7,"name":"Kodik"}]}).to_string(),
        ));
        assert_eq!(sources, json!([{"id":7,"name":"Kodik"}]));

        let updates = parsed(sources_updates_json(
            &json!({"code":0,"content":[{"last_episode_type_update_id":2,
                "last_episode_source_update_id":7,
                "last_episode_source_update_name":"Kodik"}]})
            .to_string(),
            2,
        ));
        assert_eq!(updates, json!([{"id":7,"name":"Kodik"}]));

        let episodes = parsed(episodes_json(
            &json!({"code":0,"episodes":[{"position":1,"name":"Серия","url":"https://x/1","iframe":true}]})
                .to_string(),
        ));
        assert_eq!(
            episodes,
            json!([{"position":1,"name":"Серия","url":"https://x/1","iframe":true}])
        );
    }

    #[test]
    fn json_contracts_degrade_to_empty_on_bad_input() {
        for value in [
            dubbers_json("junk"),
            sources_json("junk"),
            sources_updates_json("junk", 1),
            episodes_json("junk"),
            order_sources_json("junk"),
        ] {
            assert_eq!(value, "[]");
        }
        assert_eq!(target_episode_json("junk", 1), "null");
        let united = parsed(union_episodes_json("junk"));
        assert_eq!(united, json!({"episodes": [], "bestQuality": {}}));
    }

    #[test]
    fn target_episode_json_contract_and_null() {
        let body =
            json!({"code":0,"episode":{"position":3,"name":"","url":"https://x/3","iframe":false}})
                .to_string();
        assert_eq!(
            parsed(target_episode_json(&body, 9)),
            json!({"position":3,"name":"Серия","url":"https://x/3","iframe":false})
        );
        assert_eq!(
            target_episode_json(r#"{"code":0,"episode":{"url":""}}"#, 9),
            "null"
        );
    }

    #[test]
    fn union_episodes_json_contract() {
        let body = json!([
            [
                {"position": 1, "name": "Серия", "url": "https://kodikplayer.com/seria/1/abc/720p", "iframe": true},
                {"position": 2, "name": "Серия", "url": "https://kodikplayer.com/seria/2/def/720p", "iframe": true}
            ],
            [
                {"position": 1, "name": "1 серия", "url": "https://video.sibnet.ru/shell.php?videoid=1", "iframe": false}
            ]
        ])
        .to_string();
        let united = parsed(union_episodes_json(&body));
        assert_eq!(
            united["episodes"],
            json!([
                {"position":1,"name":"1 серия","url":"https://kodikplayer.com/seria/1/abc/720p","iframe":true},
                {"position":2,"name":"Серия","url":"https://kodikplayer.com/seria/2/def/720p","iframe":true}
            ])
        );
        assert_eq!(united["bestQuality"], json!({"1":"720p","2":"720p"}));
    }

    #[test]
    fn union_accepts_wrapped_episode_objects() {
        let body = json!([
            {"episodes": [{"position": 2, "name": "b", "url": "https://a/2/480p", "iframe": false}]},
            {"episodes": [{"position": 1, "name": "a", "url": "https://a/1/1080p", "iframe": false}]}
        ])
        .to_string();
        let united = union_episodes(&body);
        assert_eq!(
            united
                .episodes
                .iter()
                .map(|e| e.position)
                .collect::<Vec<_>>(),
            [2]
        );
        // First wrapped list is the richest (both size 1); quality still spans all.
        assert_eq!(
            united.best_quality,
            vec![(2, "480p".to_string()), (1, "1080p".to_string())]
        );
    }

    #[test]
    fn order_sources_json_preserves_contract_and_order() {
        let body = json!([
            {"id": 7, "name": "Kodik"},
            {"id": 1, "name": "Sibnet"}
        ])
        .to_string();
        assert_eq!(
            parsed(order_sources_json(&body)),
            json!([{"id":1,"name":"Sibnet"},{"id":7,"name":"Kodik"}])
        );
    }
}

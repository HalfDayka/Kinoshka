#![allow(dead_code)]

//! Stremio addon protocol parser.
//!
//! Mirrors the pure half of `StremioAddonResolver`: manifest capability
//! detection, `meta` episode grids, stream-list filtering and the proxy request
//! headers an addon asks the player to send. Fetching, caching, coroutine
//! fan-out and OkHttp stay in Kotlin; every function here only looks at text
//! that was already downloaded, so it is safe on desktop, Android and in unit
//! tests.
//!
//! The addon protocol is deliberately loose: `resources` may be plain strings
//! or objects with per-resource `types`/`idPrefixes`, and both fields may be
//! missing. The parser below is as tolerant as the Kotlin `runCatching` /
//! `opt*` implementation and never panics on malformed JSON.

use serde::ser::SerializeMap;
use serde::Serialize;
use serde_json::Value;
use std::collections::HashSet;

/// Parsed `manifest.json` metadata plus the capability flags Kotlin derives
/// from the tolerant `resources` scan.
///
/// Kotlin's `StremioManifest` only keeps `id`, `version`, `name` and the three
/// `has*` flags, while the JNI bridge also needs the declared addon metadata.
/// The flags therefore live behind [`Manifest::has_movie_stream`] and friends,
/// backed by private per-resource data that the flat JSON contract cannot
/// represent.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Manifest {
    pub id: String,
    pub name: String,
    pub version: String,
    pub description: Option<String>,
    pub types: Vec<String>,
    pub resources: Vec<String>,
    pub id_prefixes: Vec<String>,
    #[serde(skip)]
    caps: ManifestCaps,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
struct ManifestCaps {
    movie_stream: bool,
    series_stream: bool,
    series_meta: bool,
}

impl ManifestCaps {
    fn merge(&mut self, other: ManifestCaps) {
        self.movie_stream |= other.movie_stream;
        self.series_stream |= other.series_stream;
        self.series_meta |= other.series_meta;
    }
}

impl Manifest {
    /// Kotlin `StremioManifest.hasMovieStream`.
    pub fn has_movie_stream(&self) -> bool {
        self.caps.movie_stream
    }

    /// Kotlin `StremioManifest.hasSeriesStream`.
    pub fn has_series_stream(&self) -> bool {
        self.caps.series_stream
    }

    /// Kotlin `StremioManifest.hasSeriesMeta`.
    pub fn has_series_meta(&self) -> bool {
        self.caps.series_meta
    }
}

/// One numbered episode from a `meta/series/...` response.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MetaEpisode {
    pub season: i32,
    pub episode: i32,
    pub title: Option<String>,
}

/// One playable direct stream.
///
/// `label` / `url` / `headers` mirror Kotlin's `StremioStream`. The remaining
/// fields are the raw protocol attributes the resolver inspects while filtering
/// (torrent-only, YouTube and external-link streams are skipped before they
/// reach this struct, but a mixed stream may still carry them, and they are
/// useful to JNI callers that want to explain a skip).
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Stream {
    pub label: String,
    pub url: String,
    #[serde(serialize_with = "serialize_headers")]
    pub headers: Vec<(String, String)>,
    pub title: Option<String>,
    pub name: Option<String>,
    pub description: Option<String>,
    pub yt_id: Option<String>,
    pub info_hash: Option<String>,
    pub file_idx: Option<i32>,
    pub external_url: Option<String>,
}

/// `{base}/manifest.json`; only trailing slashes are normalized, exactly like
/// Kotlin's `trimEnd('/')` (the base itself is not whitespace-trimmed).
pub fn manifest_url(base: &str) -> String {
    format!("{}/manifest.json", base.trim_end_matches('/'))
}

/// `{base}/stream/movie/{imdb}.json`.
pub fn movie_stream_url(base: &str, imdb_id: &str) -> String {
    format!(
        "{}/stream/movie/{}.json",
        base.trim_end_matches('/'),
        imdb_id.trim()
    )
}

/// `{base}/meta/series/{imdb}.json` — the episode grid.
pub fn series_meta_url(base: &str, imdb_id: &str) -> String {
    format!(
        "{}/meta/series/{}.json",
        base.trim_end_matches('/'),
        imdb_id.trim()
    )
}

/// `{base}/stream/series/{imdb}:{season}:{episode}.json`.
pub fn series_stream_url(base: &str, imdb_id: &str, season: i32, episode: i32) -> String {
    format!(
        "{}/stream/series/{}:{season}:{episode}.json",
        base.trim_end_matches('/'),
        imdb_id.trim()
    )
}

/// Parses `{meta: {videos: [...]}}`.
///
/// Keeps only numbered episodes of seasons >= 1 (season 0 specials are outside
/// the picker grid), de-duplicates by `(season, episode)` keeping the first
/// occurrence, and sorts by season then episode. Any malformed shape yields an
/// empty list, matching Kotlin's `runCatching(...).getOrNull() ?: emptyList()`.
pub fn parse_meta_videos(raw: &str) -> Vec<MetaEpisode> {
    let Ok(root) = serde_json::from_str::<Value>(raw) else {
        return Vec::new();
    };
    let Some(videos) = root
        .get("meta")
        .and_then(Value::as_object)
        .and_then(|meta| meta.get("videos"))
        .and_then(Value::as_array)
    else {
        return Vec::new();
    };

    let mut episodes = Vec::new();
    let mut seen = HashSet::new();
    for item in videos {
        if !item.is_object() {
            continue;
        }
        let season = opt_i32(item, "season", -1);
        let episode = opt_i32(item, "episode", -1);
        if season < 1 || episode < 1 {
            continue;
        }
        let title = non_empty(opt_string(item, "title").trim());
        if seen.insert((season, episode)) {
            episodes.push(MetaEpisode {
                season,
                episode,
                title,
            });
        }
    }
    episodes.sort_by_key(|episode| (episode.season, episode.episode));
    episodes
}

/// Kotlin `QUALITY_ORDER`; lower rank wins when a series ladder is built.
const QUALITY_ORDER: [&str; 7] = ["2160p", "1440p", "1080p", "720p", "480p", "360p", "240p"];

/// Best quality label from the stream name and title.
///
/// Joins `"{name} {label}"`, finds every `(\d{3,4})p` match case-insensitively
/// and returns the maximum as a canonical `"{height}p"` string. The manual scan
/// matches Kotlin's leftmost-longest regex on long digit runs (`10800p` ->
/// `800p`, `12345p` -> `2345p`) without needing the regex crate.
pub fn quality_of(label: &str, name: &str) -> Option<String> {
    let text = format!("{name} {label}");
    let bytes = text.as_bytes();
    let mut best: Option<u32> = None;

    for (index, byte) in bytes.iter().enumerate() {
        if *byte != b'p' && *byte != b'P' {
            continue;
        }
        let mut start = index;
        let mut digits = 0;
        while start > 0 && digits < 4 && bytes[start - 1].is_ascii_digit() {
            start -= 1;
            digits += 1;
        }
        if digits < 3 {
            continue;
        }
        // `start` and `index` sit on ASCII boundaries, so slicing is UTF-8 safe.
        if let Ok(height) = text[start..index].parse::<u32>() {
            if best.map(|current| height > current).unwrap_or(true) {
                best = Some(height);
            }
        }
    }

    best.map(|height| format!("{height}p"))
}

/// Extracts the first `tt\d{7,8}` from a raw catalog field.
///
/// Kotlin tolerates junk around the id (prefixes, years, whitespace); `None`
/// means there is no usable IMDb id. Matching is case-sensitive, as in Kotlin.
pub fn clean_imdb_id(raw: Option<&str>) -> Option<String> {
    let raw = raw?;
    if raw.trim().is_empty() {
        return None;
    }

    let bytes = raw.as_bytes();
    let mut index = 0;
    while index + 1 < bytes.len() {
        if bytes[index] == b't' && bytes[index + 1] == b't' {
            let digits_start = index + 2;
            let mut end = digits_start;
            while end < bytes.len() && end - digits_start < 8 && bytes[end].is_ascii_digit() {
                end += 1;
            }
            if end - digits_start >= 7 {
                return raw.get(index..end).map(str::to_string);
            }
        }
        index += 1;
    }
    None
}

/// Tolerant `manifest.json` parser.
///
/// `resources` entries may be strings or `{name, types, idPrefixes}` objects.
/// Missing per-resource arrays inherit the top-level values; empty `types`
/// matches every type and empty `idPrefixes` matches every id. A non-empty
/// prefix list must contain `tt` somewhere (case-insensitive), otherwise the
/// resource is ignored for Kinoshka's IMDb-only flow. Returns `None` only for
/// invalid JSON or a missing/blank `id`.
pub fn parse_manifest(raw: &str) -> Option<Manifest> {
    let root: Value = serde_json::from_str(raw).ok()?;
    if !root.is_object() {
        return None;
    }
    let id = opt_string(&root, "id").trim().to_string();
    if id.is_empty() {
        return None;
    }
    let version = opt_string(&root, "version").trim().to_string();
    let name = {
        let name = opt_string(&root, "name").trim().to_string();
        if name.is_empty() {
            id.clone()
        } else {
            name
        }
    };
    let description = non_empty(opt_string(&root, "description").trim());
    let types = string_list(&root, "types");
    let id_prefixes = string_list(&root, "idPrefixes");

    let mut resources = Vec::new();
    let mut caps = ManifestCaps::default();
    if let Some(entries) = root.get("resources").and_then(Value::as_array) {
        for entry in entries {
            let (name, entry_types, entry_prefixes) = match entry {
                Value::String(name) => (name.clone(), types.clone(), id_prefixes.clone()),
                Value::Object(object) => {
                    let name = object.get("name").map(json_to_string).unwrap_or_default();
                    let entry_types = object
                        .get("types")
                        .and_then(Value::as_array)
                        .map(|values| string_list_values(values))
                        .unwrap_or_else(|| types.clone());
                    let entry_prefixes = object
                        .get("idPrefixes")
                        .and_then(Value::as_array)
                        .map(|values| string_list_values(values))
                        .unwrap_or_else(|| id_prefixes.clone());
                    (name, entry_types, entry_prefixes)
                }
                _ => continue,
            };

            caps.merge(manifest_entry_caps(&name, &entry_types, &entry_prefixes));
            let name = name.trim();
            if !name.is_empty() {
                resources.push(name.to_string());
            }
        }
    }

    Some(Manifest {
        id,
        name,
        version,
        description,
        types,
        resources,
        id_prefixes,
        caps,
    })
}

fn manifest_entry_caps(resource: &str, types: &[String], prefixes: &[String]) -> ManifestCaps {
    // Empty prefix list means "any id"; a non-empty list must cover IMDb.
    if !prefixes.is_empty()
        && !prefixes
            .iter()
            .any(|prefix| prefix.to_lowercase().contains("tt"))
    {
        return ManifestCaps::default();
    }

    let mut caps = ManifestCaps::default();
    if resource.eq_ignore_ascii_case("stream") {
        caps.movie_stream =
            types.is_empty() || types.iter().any(|kind| kind.eq_ignore_ascii_case("movie"));
        caps.series_stream =
            types.is_empty() || types.iter().any(|kind| kind.eq_ignore_ascii_case("series"));
    } else if resource.eq_ignore_ascii_case("meta") {
        caps.series_meta =
            types.is_empty() || types.iter().any(|kind| kind.eq_ignore_ascii_case("series"));
    }
    caps
}

/// Kotlin `rankOf`: known ladder qualities use their position (best = 0);
/// unknown labels fall back to `10000 - height`, so `144p` ranks below `240p`
/// and unparseable labels (`Auto`) rank last.
pub fn rank_of(quality: &str) -> i32 {
    match QUALITY_ORDER.iter().position(|known| *known == quality) {
        Some(index) => index as i32,
        None => {
            let height = quality
                .strip_suffix('p')
                .unwrap_or(quality)
                .parse::<i32>()
                .unwrap_or(0);
            // Kotlin Int arithmetic wraps; keep the same contract for absurd input.
            10_000i32.wrapping_sub(height)
        }
    }
}

/// Parses a streams response.
///
/// Only direct `http://` / `https://` URLs are returned (prefix check is
/// case-sensitive, like Kotlin `startsWith`). Torrents (`infoHash`), YouTube
/// (`ytId`), archive rows and `externalUrl` rows are skipped. The second tuple
/// value is Kotlin's `skipped` counter: non-object entries plus entries whose
/// URL is missing/non-direct. Malformed JSON or a missing `streams` array yields
/// `(empty, 0)`, not a skip count.
pub fn parse_streams(raw: &str) -> (Vec<Stream>, i32) {
    let Ok(root) = serde_json::from_str::<Value>(raw) else {
        return (Vec::new(), 0);
    };
    let Some(items) = root.get("streams").and_then(Value::as_array) else {
        return (Vec::new(), 0);
    };

    let mut streams = Vec::new();
    let mut skipped: i32 = 0;
    for item in items {
        if !item.is_object() {
            skipped = skipped.saturating_add(1);
            continue;
        }
        let url = opt_string(item, "url").trim().to_string();
        if !url.starts_with("http://") && !url.starts_with("https://") {
            skipped = skipped.saturating_add(1);
            continue;
        }

        let raw_title = opt_string(item, "title").trim().to_string();
        let description = opt_string(item, "description").trim().to_string();
        let title = if description.is_empty() {
            raw_title.clone()
        } else {
            description.clone()
        };
        let name = opt_string(item, "name").trim().to_string();
        let label = if !title.is_empty() && !name.is_empty() {
            format!("{name} • {title}")
        } else if !title.is_empty() {
            title
        } else if !name.is_empty() {
            name.clone()
        } else {
            format!("Поток {}", streams.len() + 1)
        };

        streams.push(Stream {
            label,
            url,
            headers: proxy_headers_from_value(item),
            title: non_empty(&raw_title),
            name: non_empty(&name),
            description: non_empty(&description),
            yt_id: opt_trimmed(item, "ytId"),
            info_hash: opt_trimmed(item, "infoHash"),
            file_idx: opt_optional_i32(item, "fileIdx"),
            external_url: opt_trimmed(item, "externalUrl"),
        });
    }

    (streams, skipped)
}

/// Headers from `behaviorHints.proxyHeaders.request`.
///
/// Iteration preserves the JSON object order; blank keys and blank values are
/// dropped. Non-string scalar values are converted to their textual form, like
/// Kotlin `optString`. A top-level `headers` field is intentionally ignored:
/// only the Stremio proxy-header location is read by Kotlin.
pub fn proxy_request_headers(stream_json: &str) -> Vec<(String, String)> {
    match serde_json::from_str::<Value>(stream_json) {
        Ok(stream) => proxy_headers_from_value(&stream),
        Err(_) => Vec::new(),
    }
}

fn proxy_headers_from_value(stream: &Value) -> Vec<(String, String)> {
    let Some(request) = stream
        .get("behaviorHints")
        .and_then(Value::as_object)
        .and_then(|hints| hints.get("proxyHeaders"))
        .and_then(Value::as_object)
        .and_then(|proxy| proxy.get("request"))
        .and_then(Value::as_object)
    else {
        return Vec::new();
    };

    let mut headers = Vec::with_capacity(request.len());
    for (key, value) in request {
        if key.trim().is_empty() {
            continue;
        }
        let value = json_to_string(value);
        if value.trim().is_empty() {
            continue;
        }
        headers.push((key.clone(), value));
    }
    headers
}

/// C ABI JSON for [`Manifest`]: exactly the metadata fields the bridge decodes.
/// `None` mirrors `parseManifest` returning `null`.
pub fn manifest_json(raw: &str) -> Option<String> {
    let manifest = parse_manifest(raw)?;
    serde_json::to_string(&manifest).ok()
}

/// C ABI JSON for [`parse_meta_videos`]; always a valid array.
pub fn meta_videos_json(raw: &str) -> String {
    serde_json::to_string(&parse_meta_videos(raw)).unwrap_or_else(|_| "[]".to_string())
}

/// C ABI JSON envelope for [`parse_streams`].
///
/// `total` carries Kotlin's returned `Int`, which is the skipped-stream counter
/// (the Kotlin function returns `(streams, skipped)`, not the raw array size).
pub fn streams_json(raw: &str) -> String {
    #[derive(Serialize)]
    struct Envelope<'a> {
        streams: &'a [Stream],
        total: i32,
    }

    let (streams, total) = parse_streams(raw);
    serde_json::to_string(&Envelope {
        streams: &streams,
        total,
    })
    .unwrap_or_else(|_| r#"{"streams":[],"total":0}"#.to_string())
}

/// C ABI JSON for [`proxy_request_headers`]: an object in insertion order.
pub fn proxy_headers_json(stream_json: &str) -> String {
    struct HeaderMap<'a>(&'a [(String, String)]);

    impl Serialize for HeaderMap<'_> {
        fn serialize<S>(&self, serializer: S) -> Result<S::Ok, S::Error>
        where
            S: serde::Serializer,
        {
            let mut map = serializer.serialize_map(Some(self.0.len()))?;
            for (key, value) in self.0 {
                map.serialize_entry(key, value)?;
            }
            map.end()
        }
    }

    serde_json::to_string(&HeaderMap(&proxy_request_headers(stream_json)))
        .unwrap_or_else(|_| "{}".to_string())
}

fn serialize_headers<S>(headers: &[(String, String)], serializer: S) -> Result<S::Ok, S::Error>
where
    S: serde::Serializer,
{
    let mut map = serializer.serialize_map(Some(headers.len()))?;
    for (key, value) in headers {
        map.serialize_entry(key, value)?;
    }
    map.end()
}

/// `JSONObject.optString`: strings keep their value, null/missing become empty,
/// and other JSON values use their textual representation.
fn opt_string(value: &Value, key: &str) -> String {
    value.get(key).map(json_to_string).unwrap_or_default()
}

fn json_to_string(value: &Value) -> String {
    match value {
        Value::Null => String::new(),
        Value::String(text) => text.clone(),
        Value::Bool(flag) => flag.to_string(),
        Value::Number(number) => number.to_string(),
        other => serde_json::to_string(other).unwrap_or_default(),
    }
}

fn opt_trimmed(value: &Value, key: &str) -> Option<String> {
    non_empty(opt_string(value, key).trim())
}

fn non_empty(text: &str) -> Option<String> {
    if text.is_empty() {
        None
    } else {
        Some(text.to_string())
    }
}

/// `JSONObject.optInt`: numbers truncate/saturate like Java `intValue`, numeric
/// strings parse without whitespace trimming, everything else uses `default`.
fn opt_i32(value: &Value, key: &str, default: i32) -> i32 {
    match value.get(key) {
        Some(Value::Number(number)) => number
            .as_i64()
            .map(|number| number as i32)
            .or_else(|| number.as_f64().map(|number| number as i32))
            .unwrap_or(default),
        Some(Value::String(text)) => text.parse::<i32>().unwrap_or(default),
        _ => default,
    }
}

fn opt_optional_i32(value: &Value, key: &str) -> Option<i32> {
    match value.get(key) {
        Some(Value::Number(number)) => number
            .as_i64()
            .map(|number| number as i32)
            .or_else(|| number.as_f64().map(|number| number as i32)),
        Some(Value::String(text)) => text.parse::<i32>().ok(),
        _ => None,
    }
}

fn string_list(value: &Value, key: &str) -> Vec<String> {
    value
        .get(key)
        .and_then(Value::as_array)
        .map(|values| string_list_values(values))
        .unwrap_or_default()
}

/// Kotlin `JSONArray.stringList()`: coerce every entry like `optString`, trim,
/// and drop empty values. Missing/non-array top-level fields are handled by the
/// callers and mean "no filter".
fn string_list_values(values: &[Value]) -> Vec<String> {
    values
        .iter()
        .map(json_to_string)
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty())
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    const MANIFEST_STRINGS: &str = r#"{
        "id":"com.example.streams","version":"1.0.0","name":"Example Streams",
        "resources":["stream"],"types":["movie"],"idPrefixes":["tt"]
    }"#;

    const MANIFEST_OBJECTS: &str = r#"{
        "id":"com.example.series","version":"2.1.0","name":"Series Only",
        "resources":[{"name":"stream","types":["series"],"idPrefixes":["tt"]}],
        "types":["movie","series"]
    }"#;

    const MANIFEST_CATALOG_ONLY: &str = r#"{
        "id":"org.cinemeta","version":"1.0.0","name":"Cinemeta",
        "resources":["catalog","meta"],"types":["movie","series"],"idPrefixes":["tt"]
    }"#;

    const STREAMS_MIXED: &str = r#"{"streams":[
        {"url":"https://cdn.example.com/matrix_1080p.mp4","name":"Example",
         "title":"1080p • Дубляж",
         "behaviorHints":{"notWebReady":true,"proxyHeaders":{"request":{"Referer":"https://example.com/","X-Empty":""}}}},
        {"url":"https://cdn.example.com/matrix_720p.mp4","name":"Example"},
        {"infoHash":"abcdef0123456789","name":"Torrent"},
        {"ytId":"dQw4w9WgXcQ","title":"YouTube"},
        {"externalUrl":"https://example.com/watch","title":"External"},
        {"name":"Broken"},
        {"url":"https://cdn.example.com/matrix_1080p.mp4","title":"дубль ссылки"}
    ]}"#;

    #[test]
    fn manifest_url_trims_only_trailing_slashes() {
        assert_eq!(
            manifest_url("https://h.com/addon/"),
            "https://h.com/addon/manifest.json"
        );
        assert_eq!(
            manifest_url("https://h.com/addon///"),
            "https://h.com/addon/manifest.json"
        );
        assert_eq!(
            manifest_url("https://h.com/addon"),
            "https://h.com/addon/manifest.json"
        );
        assert_eq!(manifest_url(""), "/manifest.json");
        assert_eq!(
            manifest_url(" https://h.com/addon "),
            " https://h.com/addon /manifest.json"
        );
    }

    #[test]
    fn movie_stream_url_trims_base_slashes_and_id_whitespace() {
        assert_eq!(
            movie_stream_url("https://h.com/addon", "tt0133093"),
            "https://h.com/addon/stream/movie/tt0133093.json"
        );
        assert_eq!(
            movie_stream_url("https://h.com/addon///", "  tt0133093\n"),
            "https://h.com/addon/stream/movie/tt0133093.json"
        );
    }

    #[test]
    fn series_meta_and_stream_urls_use_kotlin_shape() {
        assert_eq!(
            series_meta_url("https://h.com/a/", " tt0903747 "),
            "https://h.com/a/meta/series/tt0903747.json"
        );
        assert_eq!(
            series_stream_url("https://h.com/a", " tt0903747 ", 1, 2),
            "https://h.com/a/stream/series/tt0903747:1:2.json"
        );
        assert_eq!(
            series_stream_url("", "tt1", 0, -1),
            "/stream/series/tt1:0:-1.json"
        );
    }

    #[test]
    fn meta_videos_filters_specials_dedupes_and_sorts() {
        let raw = r#"{"meta":{"videos":[
            {"season":1,"episode":2,"title":"Вторая"},
            {"season":0,"episode":1,"title":"Спешл"},
            {"season":1,"episode":1,"title":"Первая"},
            {"season":1,"episode":1,"title":"Дубль"},
            {"season":1,"episode":0},
            {"title":"Без номеров"}
        ]}}"#;
        assert_eq!(
            parse_meta_videos(raw),
            vec![
                MetaEpisode {
                    season: 1,
                    episode: 1,
                    title: Some("Первая".to_string())
                },
                MetaEpisode {
                    season: 1,
                    episode: 2,
                    title: Some("Вторая".to_string())
                },
            ]
        );
    }

    #[test]
    fn meta_videos_accepts_numeric_strings_and_coerces_titles() {
        let raw = r#"{"meta":{"videos":[
            {"season":"2","episode":"3","title":5},
            {"season":2.9,"episode":4.7,"title":"  "},
            {"season":-1,"episode":1},
            {"season":1,"episode":"x"}
        ]}}"#;
        assert_eq!(
            parse_meta_videos(raw),
            vec![
                MetaEpisode {
                    season: 2,
                    episode: 3,
                    title: Some("5".to_string())
                },
                MetaEpisode {
                    season: 2,
                    episode: 4,
                    title: None
                },
            ]
        );
    }

    #[test]
    fn meta_videos_tolerates_malformed_shapes() {
        assert!(parse_meta_videos("junk").is_empty());
        assert!(parse_meta_videos("[]").is_empty());
        assert!(parse_meta_videos(r#"{"meta":{}}"#).is_empty());
        assert!(parse_meta_videos(r#"{"meta":[]}"#).is_empty());
        assert!(parse_meta_videos(r#"{"meta":{"videos":{}}}"#).is_empty());
        assert!(parse_meta_videos(r#"{"meta":{"videos":[null,1,"x",{}]}}"#).is_empty());
    }

    #[test]
    fn meta_videos_json_has_camel_case_contract() {
        let raw = r#"{"meta":{"videos":[
            {"season":1,"episode":2},
            {"season":1,"episode":1,"title":"Пилот"}
        ]}}"#;
        assert_eq!(
            meta_videos_json(raw),
            r#"[{"season":1,"episode":1,"title":"Пилот"},{"season":1,"episode":2,"title":null}]"#
        );
        assert_eq!(meta_videos_json("junk"), "[]");
    }

    #[test]
    fn quality_of_picks_max_rendition() {
        assert_eq!(
            quality_of("Дубляж", "Addon • 720p • 1080p").as_deref(),
            Some("1080p")
        );
        assert_eq!(
            quality_of("1080p • Дубляж", "Addon").as_deref(),
            Some("1080p")
        );
        assert_eq!(quality_of("Серия 1", "NoQuality"), None);
        assert_eq!(quality_of("", ""), None);
    }

    #[test]
    fn quality_of_is_case_insensitive_and_canonicalizes() {
        assert_eq!(quality_of("", "1080P").as_deref(), Some("1080p"));
        assert_eq!(quality_of("720P", "1080P").as_deref(), Some("1080p"));
        assert_eq!(quality_of("", "2160p, 1440p").as_deref(), Some("2160p"));
    }

    #[test]
    fn quality_of_matches_kotlin_regex_on_long_digit_runs() {
        assert_eq!(quality_of("", "10800p").as_deref(), Some("800p"));
        assert_eq!(quality_of("", "12345p").as_deref(), Some("2345p"));
        assert_eq!(quality_of("", "999p").as_deref(), Some("999p"));
        assert_eq!(quality_of("", "99p"), None);
        assert_eq!(quality_of("", "1080 p"), None);
        assert_eq!(quality_of("", "1080pp").as_deref(), Some("1080p"));
    }

    #[test]
    fn clean_imdb_id_extracts_from_noise() {
        assert_eq!(
            clean_imdb_id(Some("tt0133093")).as_deref(),
            Some("tt0133093")
        );
        assert_eq!(
            clean_imdb_id(Some("  tt0133093\n")).as_deref(),
            Some("tt0133093")
        );
        assert_eq!(
            clean_imdb_id(Some("imdb:tt0133093 (1999)")).as_deref(),
            Some("tt0133093")
        );
        assert_eq!(
            clean_imdb_id(Some("prefix tt1234567 suffix")).as_deref(),
            Some("tt1234567")
        );
    }

    #[test]
    fn clean_imdb_id_rejects_missing_blank_and_non_imdb() {
        assert_eq!(clean_imdb_id(None), None);
        assert_eq!(clean_imdb_id(Some("  ")), None);
        assert_eq!(clean_imdb_id(Some("\u{2003}\t")), None);
        assert_eq!(clean_imdb_id(Some("kp301")), None);
        assert_eq!(clean_imdb_id(Some("tt123456")), None);
        assert_eq!(clean_imdb_id(Some("TT1234567")), None);
    }

    #[test]
    fn clean_imdb_id_takes_first_match_and_eight_digit_greed() {
        assert_eq!(
            clean_imdb_id(Some("tt123456789")).as_deref(),
            Some("tt12345678")
        );
        assert_eq!(
            clean_imdb_id(Some("noise tt1234567 and tt7654321")).as_deref(),
            Some("tt1234567")
        );
        assert_eq!(
            clean_imdb_id(Some("tttt1234567")).as_deref(),
            Some("tt1234567")
        );
    }

    #[test]
    fn string_resource_manifest_matches_kotlin() {
        let manifest = parse_manifest(MANIFEST_STRINGS).expect("manifest");
        assert_eq!(manifest.id, "com.example.streams");
        assert_eq!(manifest.name, "Example Streams");
        assert_eq!(manifest.version, "1.0.0");
        assert_eq!(manifest.description, None);
        assert_eq!(manifest.types, vec!["movie"]);
        assert_eq!(manifest.resources, vec!["stream"]);
        assert_eq!(manifest.id_prefixes, vec!["tt"]);
        assert!(manifest.has_movie_stream());
        assert!(!manifest.has_series_stream());
        assert!(!manifest.has_series_meta());
    }

    #[test]
    fn object_resource_filters_by_type() {
        let manifest = parse_manifest(MANIFEST_OBJECTS).expect("manifest");
        assert_eq!(manifest.name, "Series Only");
        assert_eq!(manifest.types, vec!["movie", "series"]);
        assert_eq!(manifest.resources, vec!["stream"]);
        assert!(!manifest.has_movie_stream());
        assert!(manifest.has_series_stream());
        assert!(!manifest.has_series_meta());
    }

    #[test]
    fn catalog_only_manifest_has_no_stream_capabilities() {
        let manifest = parse_manifest(MANIFEST_CATALOG_ONLY).expect("manifest");
        assert_eq!(manifest.resources, vec!["catalog", "meta"]);
        assert!(!manifest.has_movie_stream());
        assert!(!manifest.has_series_stream());
        assert!(manifest.has_series_meta());
    }

    #[test]
    fn manifest_without_id_or_json_is_rejected() {
        assert_eq!(
            parse_manifest(r#"{"name":"NoId","resources":["stream"]}"#),
            None
        );
        assert_eq!(
            parse_manifest(r#"{"id":"   ","resources":["stream"]}"#),
            None
        );
        assert_eq!(parse_manifest("not json"), None);
        assert_eq!(parse_manifest("[]"), None);
        assert_eq!(parse_manifest("null"), None);
    }

    #[test]
    fn manifest_exposes_series_stream_and_meta_flags() {
        let raw = r#"{"id":"com.ex.both","version":"1","name":"Both",
            "resources":[{"name":"stream","types":["movie","series"],"idPrefixes":["tt"]},
                         {"name":"meta","types":["series"],"idPrefixes":["tt"]}]}"#;
        let manifest = parse_manifest(raw).expect("manifest");
        assert!(manifest.has_movie_stream());
        assert!(manifest.has_series_stream());
        assert!(manifest.has_series_meta());

        let movie_only = parse_manifest(MANIFEST_STRINGS).expect("manifest");
        assert!(movie_only.has_movie_stream());
        assert!(!movie_only.has_series_stream());
        assert!(!movie_only.has_series_meta());
    }

    #[test]
    fn manifest_missing_resources_keeps_metadata_but_no_capabilities() {
        let raw = r#"{"id":"com.ex.none","version":"3","types":["movie"],
            "idPrefixes":["tt"],"description":"  Description  "}"#;
        let manifest = parse_manifest(raw).expect("manifest");
        assert_eq!(manifest.name, "com.ex.none");
        assert_eq!(manifest.description.as_deref(), Some("Description"));
        assert_eq!(manifest.types, vec!["movie"]);
        assert_eq!(manifest.id_prefixes, vec!["tt"]);
        assert!(manifest.resources.is_empty());
        assert!(!manifest.has_movie_stream());
        assert!(!manifest.has_series_stream());
        assert!(!manifest.has_series_meta());

        let non_array = r#"{"id":"x","resources":"stream"}"#;
        let manifest = parse_manifest(non_array).expect("manifest");
        assert!(!manifest.has_movie_stream());
    }

    #[test]
    fn manifest_enforces_imdb_prefix_and_inherits_top_level_filters() {
        let skipped = r#"{"id":"x","resources":[
            {"name":"stream","types":["movie"],"idPrefixes":["kp"]}
        ]}"#;
        let manifest = parse_manifest(skipped).expect("manifest");
        assert!(!manifest.has_movie_stream());

        let inherited = r#"{"id":"x","types":["movie"],"idPrefixes":["tt"],
            "resources":[{"name":"stream"}]}"#;
        let manifest = parse_manifest(inherited).expect("manifest");
        assert!(manifest.has_movie_stream());
        assert!(!manifest.has_series_stream());

        let substring = r#"{"id":"x","resources":[
            {"name":"stream","idPrefixes":["xTTx"]}
        ]}"#;
        let manifest = parse_manifest(substring).expect("manifest");
        assert!(manifest.has_movie_stream());
        assert!(manifest.has_series_stream());
    }

    #[test]
    fn manifest_empty_types_mean_all_types_and_names_are_case_insensitive() {
        let raw = r#"{"id":"x","resources":[
            {"name":"STREAM","types":[]},
            {"name":"Meta","types":["SERIES"]}
        ]}"#;
        let manifest = parse_manifest(raw).expect("manifest");
        assert!(manifest.has_movie_stream());
        assert!(manifest.has_series_stream());
        assert!(manifest.has_series_meta());
    }

    #[test]
    fn manifest_skips_malformed_resource_entries_and_trims_names() {
        let raw = r#"{"id":"x","resources":[
            " stream ","",null,42,{"name":"   "},{"name":" meta "},
            {"types":["series"]},"stream",{"name":"meta"}
        ]}"#;
        let manifest = parse_manifest(raw).expect("manifest");
        assert_eq!(manifest.resources, vec!["stream", "meta", "stream", "meta"]);
        // Names are compared untrimmed, exactly like Kotlin's resource scan:
        // only the plain "stream"/"meta" entries actually match.
        assert!(manifest.has_movie_stream());
        assert!(manifest.has_series_stream());
        assert!(manifest.has_series_meta());
    }

    #[test]
    fn manifest_json_has_exact_camel_case_shape() {
        assert_eq!(
            manifest_json(MANIFEST_STRINGS).as_deref(),
            Some(
                r#"{"id":"com.example.streams","name":"Example Streams","version":"1.0.0","description":null,"types":["movie"],"resources":["stream"],"idPrefixes":["tt"]}"#
            )
        );
        assert_eq!(manifest_json("not json"), None);
        assert_eq!(manifest_json(r#"{"name":"NoId"}"#), None);
    }

    #[test]
    fn streams_map_labels_and_skip_non_direct_entries() {
        let (streams, skipped) = parse_streams(STREAMS_MIXED);
        assert_eq!(streams.len(), 3);
        assert_eq!(skipped, 4);
        assert_eq!(streams[0].label, "Example • 1080p • Дубляж");
        assert_eq!(
            streams[0].headers,
            vec![("Referer".to_string(), "https://example.com/".to_string())]
        );
        assert_eq!(streams[0].url, "https://cdn.example.com/matrix_1080p.mp4");
        assert_eq!(streams[1].label, "Example");
        assert!(streams[1].headers.is_empty());
        assert_eq!(streams[2].label, "дубль ссылки");
    }

    #[test]
    fn streams_keep_duplicate_urls_without_deduping() {
        let (streams, _) = parse_streams(STREAMS_MIXED);
        assert_eq!(
            streams
                .iter()
                .filter(|stream| stream.url == "https://cdn.example.com/matrix_1080p.mp4")
                .count(),
            2
        );
    }

    #[test]
    fn streams_empty_and_broken_payloads() {
        assert_eq!(parse_streams(r#"{"streams":[]}"#), (Vec::new(), 0));
        assert_eq!(parse_streams(r#"{"nope":[]}"#), (Vec::new(), 0));
        assert_eq!(parse_streams("junk"), (Vec::new(), 0));
        assert_eq!(parse_streams("[]"), (Vec::new(), 0));
        assert_eq!(parse_streams(r#"{"streams":{}}"#), (Vec::new(), 0));
    }

    #[test]
    fn streams_count_non_object_entries_and_require_lowercase_http() {
        let raw = r#"{"streams":[
            null, 5, "x",
            {"url":"HTTPS://cdn/x.mp4"},
            {"url":"ftp://cdn/x.mp4"},
            {"url":"  https://cdn/ok.mp4  ","name":"A"},
            {"url":"http://cdn/ok2.mp4","name":"B"}
        ]}"#;
        let (streams, skipped) = parse_streams(raw);
        assert_eq!(streams.len(), 2);
        assert_eq!(skipped, 5);
        assert_eq!(streams[0].url, "https://cdn/ok.mp4");
        assert_eq!(streams[1].url, "http://cdn/ok2.mp4");
    }

    #[test]
    fn streams_label_prefers_description_and_falls_back() {
        let raw = r#"{"streams":[
            {"url":"https://c/1","title":"Title","description":"Description","name":"Name"},
            {"url":"https://c/2","title":"  Title  ","description":"  ","name":" Name "},
            {"url":"https://c/3","title":"  ","name":" Name "},
            {"url":"https://c/4"}
        ]}"#;
        let (streams, skipped) = parse_streams(raw);
        assert_eq!(skipped, 0);
        assert_eq!(streams[0].label, "Name • Description");
        assert_eq!(streams[0].description.as_deref(), Some("Description"));
        assert_eq!(streams[0].title.as_deref(), Some("Title"));
        assert_eq!(streams[1].label, "Name • Title");
        assert_eq!(streams[2].label, "Name");
        assert_eq!(streams[3].label, "Поток 4");
    }

    #[test]
    fn streams_preserve_raw_protocol_attributes() {
        let raw = r#"{"streams":[{
            "url":"https://cdn/x.mp4",
            "name":"A",
            "ytId":" dQw4w9WgXcQ ",
            "infoHash":" abcdef ",
            "fileIdx":"3",
            "externalUrl":" https://example.com/watch "
        }]}"#;
        let (streams, _) = parse_streams(raw);
        assert_eq!(streams.len(), 1);
        assert_eq!(streams[0].yt_id.as_deref(), Some("dQw4w9WgXcQ"));
        assert_eq!(streams[0].info_hash.as_deref(), Some("abcdef"));
        assert_eq!(streams[0].file_idx, Some(3));
        assert_eq!(
            streams[0].external_url.as_deref(),
            Some("https://example.com/watch")
        );
    }

    #[test]
    fn proxy_headers_read_only_proxy_request_and_skip_blanks() {
        let stream = r#"{"behaviorHints":{
            "headers":{"Ignored":"yes"},
            "proxyHeaders":{
                "request":{"Referer":"https://example.com/","X-Empty":"","  ":"blank-key"},
                "response":{"X-Response":"ignored"}
            }
        }}"#;
        assert_eq!(
            proxy_request_headers(stream),
            vec![("Referer".to_string(), "https://example.com/".to_string())]
        );
    }

    #[test]
    fn proxy_headers_convert_scalars_and_keep_order() {
        let stream = r#"{"behaviorHints":{"proxyHeaders":{"request":{
            "Z-First":"1","A-Second":2,"M-Bool":true,"Null":null,"Spaced":" x "
        }}}}"#;
        assert_eq!(
            proxy_request_headers(stream),
            vec![
                ("Z-First".to_string(), "1".to_string()),
                ("A-Second".to_string(), "2".to_string()),
                ("M-Bool".to_string(), "true".to_string()),
                ("Spaced".to_string(), " x ".to_string()),
            ]
        );
    }

    #[test]
    fn proxy_headers_tolerate_missing_and_malformed_shapes() {
        assert!(proxy_request_headers("junk").is_empty());
        assert!(proxy_request_headers("[]").is_empty());
        assert!(proxy_request_headers(r#"{}"#).is_empty());
        assert!(proxy_request_headers(r#"{"behaviorHints":[]}"#).is_empty());
        assert!(proxy_request_headers(r#"{"behaviorHints":{"proxyHeaders":[]}}"#).is_empty());
        assert!(
            proxy_request_headers(r#"{"behaviorHints":{"proxyHeaders":{"request":[]}}}"#)
                .is_empty()
        );
    }

    #[test]
    fn proxy_headers_json_is_an_ordered_object() {
        let stream = r#"{"behaviorHints":{"proxyHeaders":{"request":{
            "Z-First":"1","A-Second":"2"
        }}}}"#;
        assert_eq!(
            proxy_headers_json(stream),
            r#"{"Z-First":"1","A-Second":"2"}"#
        );
        assert_eq!(proxy_headers_json("junk"), "{}");
    }

    #[test]
    fn streams_json_envelope_uses_total_as_kotlin_skipped_counter() {
        let value: Value = serde_json::from_str(&streams_json(STREAMS_MIXED)).expect("json");
        assert_eq!(value["streams"].as_array().expect("streams").len(), 3);
        assert_eq!(value["total"], json!(4));
        assert_eq!(
            value["streams"][0]["label"],
            json!("Example • 1080p • Дубляж")
        );
        assert_eq!(
            value["streams"][0]["headers"]["Referer"],
            json!("https://example.com/")
        );
        assert!(value["streams"][0]["headers"].is_object());
        assert_eq!(value["streams"][1]["description"], Value::Null);

        let empty: Value = serde_json::from_str(&streams_json("junk")).expect("json");
        assert_eq!(empty, json!({"streams": [], "total": 0}));
    }

    #[test]
    fn rank_of_matches_quality_order_and_numeric_fallback() {
        assert_eq!(rank_of("2160p"), 0);
        assert_eq!(rank_of("1080p"), 2);
        assert_eq!(rank_of("240p"), 6);
        assert_eq!(rank_of("144p"), 9856);
        assert_eq!(rank_of("720"), 9280);
        assert_eq!(rank_of("Auto"), 10000);
        assert_eq!(rank_of("1080P"), 10000);
        assert_eq!(rank_of(""), 10000);
    }
}

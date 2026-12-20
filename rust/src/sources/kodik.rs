#![allow(dead_code)]

//! Kodik catalog candidate parser and matcher.
//!
//! Mirrors the pure half of `hd.kinoshka.app.data.source.KodikMovieParser`:
//! parsing `results[]` rows into `KodikMovieCandidate`, identity filtering
//! (`matchesIdentity`) and ranking (`rank`/`playabilityScore`). Network calls
//! and `MatchOrigin`-specific provenance stay in Kotlin; the JNI-friendly JSON
//! entry points here accept only already-fetched payloads.
//!
//! JSON candidate output is the Kotlin wire shape consumed by `KodikNative.kt`:
//! camelCase keys, `MOVIE`/`SERIES`/`UNKNOWN` kind names and episode rows with
//! `seasonNumber`/`episodeNumber`/`title`/`playerUrl`.
//!
//! Deviations from the Kotlin implementation (all deliberate and documented in
//! the function docs):
//!  - `seasons` is a derived convenience field: distinct positive season
//!    numbers from the parsed episodes, ascending. Kotlin derives the same list
//!    in the playback UI (`episodes.map { season }.distinct().sorted()`).
//!  - URL validation is a dependency-free approximation of `java.net.URI`
//!    (ASCII host + `http(s)` scheme), keeping the parser reusable outside the
//!    JVM.
//!  - `normalize_imdb` accepts ASCII digits; IMDb ids are ASCII, while Kotlin's
//!    `Char.isDigit` would also accept other Unicode decimal scripts.

use serde_json::{json, Map, Value};
use std::collections::{BTreeSet, HashSet};

pub const KIND_MOVIE: &str = "movie";
pub const KIND_SERIES: &str = "series";
pub const KIND_UNKNOWN: &str = "unknown";

/// Kotlin `KodikMovieParser.MatchOrigin`, carried by the JNI bridge.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum MatchOrigin {
    KinopoiskId,
    ImdbId,
    Title,
}

fn parse_origin(value: &str) -> MatchOrigin {
    match value.trim().to_ascii_uppercase().as_str() {
        "KINOPOISK_ID" | "KINOPOISK" => MatchOrigin::KinopoiskId,
        "IMDB_ID" | "IMDB" => MatchOrigin::ImdbId,
        _ => MatchOrigin::Title,
    }
}

/// One playable episode reference (`MovieEpisodeRef` without its display title).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EpisodeRef {
    pub season: i32,
    pub number: i32,
    pub url: Option<String>,
}

/// One Kodik catalog row (`KodikMovieCandidate` plus the derived `seasons`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Candidate {
    /// Original array index; Kotlin's `sourceIndex` and the final rank tie-break.
    pub index: usize,
    pub title: Option<String>,
    pub original_title: Option<String>,
    pub year: Option<i32>,
    pub imdb_id: Option<String>,
    /// `"movie"`, `"series"` or `"unknown"` (Kotlin `MovieContentKind`).
    pub kind: String,
    pub translation_id: Option<String>,
    pub translation_name: Option<String>,
    /// Normalized top-level player URL (`//` promoted to `https://`).
    pub url: Option<String>,
    /// Distinct positive season numbers, ascending.
    pub seasons: Vec<u32>,
    pub episodes: Vec<EpisodeRef>,
    /// Kotlin candidate identity, used by `matchesIdentity`/`rank`.
    pub kinopoisk_id: Option<i32>,
}

#[derive(Debug, Default)]
struct PlaybackRequest {
    kinopoisk_id: Option<i32>,
    imdb_id: Option<String>,
    titles: Vec<String>,
    year: Option<i32>,
    kind: String,
}

/// `KodikMovieParser.parseCandidates(source)`: parses the `results` array of a
/// Kodik search response. Malformed JSON or a missing/non-array `results`
/// yields an empty list, never a panic.
pub fn parse_candidates(source: &str) -> Vec<Candidate> {
    let Ok(root) = serde_json::from_str::<Value>(source) else {
        return Vec::new();
    };
    let Some(items) = root.get("results").and_then(Value::as_array) else {
        return Vec::new();
    };
    parse_items(items)
}

/// JSON-array form of [`parse_candidates`].
pub fn parse_candidates_json(source: &str) -> String {
    candidates_to_json(&parse_candidates(source))
}

/// Mirrors both Kotlin overloads: a top-level array is treated like
/// `parseCandidates(items: List<JSONObject>)` (indexes are array positions),
/// while an object wrapper uses its `results` array.
pub fn parse_candidates_from_items_json(items_json: &str) -> String {
    let candidates = match serde_json::from_str::<Value>(items_json) {
        Ok(Value::Array(items)) => parse_items(&items),
        Ok(Value::Object(root)) => root
            .get("results")
            .and_then(Value::as_array)
            .map(|items| parse_items(items))
            .unwrap_or_default(),
        _ => Vec::new(),
    };
    candidates_to_json(&candidates)
}

/// Identity filter followed by [`rank_typed`], returning JSON candidate objects.
///
/// `request_json` accepts the `MoviePlaybackRequest` fields:
/// `kinopoisk_id`, `imdb_id`/`imdbId`, `titles`, `title`, `original_title`,
/// `year`, `kind`. `title`/`original_title` are appended to `titles` because
/// Kotlin matches only against `request.titles`.
pub fn accepted_candidates(request_json: &str, candidates_json: &str) -> String {
    candidates_to_json(&accepted_candidates_typed(request_json, candidates_json))
}

/// Typed form of [`accepted_candidates`] using the default `TITLE` origin.
pub fn accepted_candidates_typed(request_json: &str, candidates_json: &str) -> Vec<Candidate> {
    accepted_candidates_with_origin_typed(request_json, candidates_json, "TITLE")
}

/// JNI entry point: identity filter with the Kotlin `MatchOrigin` name
/// (`KINOPOISK_ID`, `IMDB_ID`, `TITLE`; unknown values fall back to `TITLE`).
pub fn accepted_candidates_json(request_json: &str, candidates_json: &str, origin: &str) -> String {
    candidates_to_json(&accepted_candidates_with_origin_typed(
        request_json,
        candidates_json,
        origin,
    ))
}

/// Typed form of [`accepted_candidates_json`].
pub fn accepted_candidates_with_origin_typed(
    request_json: &str,
    candidates_json: &str,
    origin: &str,
) -> Vec<Candidate> {
    let request = parse_request(request_json);
    let origin = parse_origin(origin);
    let accepted = candidates_from_input(candidates_json)
        .into_iter()
        .filter(|candidate| matches_identity(&request, candidate, origin));
    rank_candidates(&request, accepted)
}

/// `KodikMovieParser.rank`: deduplicates by [`candidate_key`] (first occurrence
/// wins) and orders by Kinopoisk match, IMDb match, playability score, then
/// original index. Returns JSON candidate objects.
pub fn rank(request_json: &str, candidates_json: &str) -> String {
    candidates_to_json(&rank_typed(request_json, candidates_json))
}

/// JNI alias for [`rank`].
pub fn rank_json(request_json: &str, candidates_json: &str) -> String {
    rank(request_json, candidates_json)
}

/// Typed form of [`rank`].
pub fn rank_typed(request_json: &str, candidates_json: &str) -> Vec<Candidate> {
    let request = parse_request(request_json);
    let candidates = candidates_from_input(candidates_json);
    rank_candidates(&request, candidates)
}

/// `KodikMovieParser.normalizeTitle`: Unicode lowercase (Rust `to_lowercase`
/// matches Kotlin/JVM `lowercase()`, including final sigma), `ё` -> `е`, every
/// run of punctuation/non-letter/non-number collapsed to one space, trimmed.
pub fn normalize_title(value: &str) -> String {
    let lowered = value.to_lowercase();
    let mut normalized = String::with_capacity(lowered.len());
    let mut pending_space = false;
    for ch in lowered.chars() {
        let ch = if ch == 'ё' { 'е' } else { ch };
        if ch.is_alphabetic() || ch.is_numeric() {
            if pending_space && !normalized.is_empty() {
                normalized.push(' ');
            }
            pending_space = false;
            normalized.push(ch);
        } else {
            pending_space = true;
        }
    }
    normalized
}

/// `KodikMovieParser.normalizeImdb`: trim, lowercase, remove one leading `tt`,
/// require all digits, then re-prefix `tt`. Empty/non-numeric values -> `None`.
pub fn normalize_imdb(value: Option<&str>) -> Option<String> {
    let lowered = value?.trim().to_lowercase();
    let cleaned = lowered.strip_prefix("tt").unwrap_or(lowered.as_str());
    if cleaned.is_empty() || !cleaned.chars().all(|ch| ch.is_ascii_digit()) {
        return None;
    }
    Some(format!("tt{cleaned}"))
}

/// `KodikMovieParser.candidateKey`; excludes `sourceIndex`, which is what makes
/// `rank`'s `distinctBy` collapse duplicate provider rows.
pub fn candidate_key(candidate: &Candidate) -> String {
    let episodes = candidate
        .episodes
        .iter()
        .map(|episode| {
            format!(
                "{}:{}:{}",
                episode.season,
                episode.number,
                episode.url.as_deref().unwrap_or("null")
            )
        })
        .collect::<Vec<_>>()
        .join(", ");
    [
        option_to_key(candidate.kinopoisk_id),
        candidate
            .imdb_id
            .clone()
            .unwrap_or_else(|| "null".to_string()),
        normalize_title(candidate.title.as_deref().unwrap_or("")),
        normalize_title(candidate.original_title.as_deref().unwrap_or("")),
        option_to_key(candidate.year),
        kind_to_wire(&candidate.kind).to_string(),
        candidate
            .translation_id
            .clone()
            .unwrap_or_else(|| "null".to_string()),
        candidate.url.clone().unwrap_or_else(|| "null".to_string()),
        episodes,
    ]
    .join("|")
}

/// JSON array of [`candidate_key`] values for a serialized candidate list.
pub fn candidates_key(candidates_json: &str) -> String {
    let keys = candidates_from_input(candidates_json)
        .iter()
        .map(candidate_key)
        .collect::<Vec<_>>();
    Value::Array(keys.into_iter().map(Value::String).collect()).to_string()
}

fn option_to_key<T: std::fmt::Display>(value: Option<T>) -> String {
    value
        .map(|value| value.to_string())
        .unwrap_or_else(|| "null".to_string())
}

fn candidates_to_json(candidates: &[Candidate]) -> String {
    Value::Array(candidates.iter().map(candidate_to_json).collect()).to_string()
}

fn candidate_to_json(candidate: &Candidate) -> Value {
    let episodes = candidate
        .episodes
        .iter()
        .map(|episode| {
            json!({
                "seasonNumber": episode.season,
                "episodeNumber": episode.number,
                "title": format!("Серия {}", episode.number),
                "playerUrl": &episode.url,
            })
        })
        .collect::<Vec<_>>();
    json!({
        "sourceIndex": candidate.index,
        "kinopoiskId": candidate.kinopoisk_id,
        "imdbId": &candidate.imdb_id,
        "title": &candidate.title,
        "originalTitle": &candidate.original_title,
        "year": candidate.year,
        "kind": kind_to_wire(&candidate.kind),
        "translationId": &candidate.translation_id,
        "translationTitle": &candidate.translation_name,
        "topLevelPlayerUrl": &candidate.url,
        "seasons": &candidate.seasons,
        "episodes": episodes,
    })
}

fn kind_to_wire(kind: &str) -> &'static str {
    match normalize_kind(kind).as_str() {
        KIND_MOVIE => "MOVIE",
        KIND_SERIES => "SERIES",
        _ => "UNKNOWN",
    }
}

fn parse_items(items: &[Value]) -> Vec<Candidate> {
    items
        .iter()
        .enumerate()
        .filter_map(|(index, item)| {
            item.as_object()
                .and_then(|item| parse_candidate(index, item))
        })
        .collect()
}

fn parse_candidate(index: usize, item: &Map<String, Value>) -> Option<Candidate> {
    let material = item.get("material_data").and_then(Value::as_object);
    let translation = item.get("translation").and_then(Value::as_object);

    // Kotlin: sequenceOf("link", "player_url", "iframe_url").map { string(it) }
    //   .mapNotNull(::normalizeUrl).firstOrNull() -- skips invalid URLs.
    let top_level_url = ["link", "player_url", "iframe_url"].iter().find_map(|key| {
        item.get(*key)
            .and_then(raw_string)
            .and_then(|raw| normalize_url(Some(&raw)))
    });

    let episodes = parse_episodes(item);
    if top_level_url.is_none() && episodes.is_empty() {
        return None;
    }

    let seasons = episodes
        .iter()
        .filter(|episode| episode.season > 0)
        .map(|episode| episode.season as u32)
        .collect::<BTreeSet<_>>()
        .into_iter()
        .collect();

    Some(Candidate {
        index,
        title: first_string(item, material, &["title", "title_ru", "name", "name_ru"]),
        original_title: first_string(
            item,
            material,
            &[
                "title_orig",
                "title_original",
                "title_en",
                "original_title",
                "name_original",
                "name_orig",
            ],
        ),
        year: first_int(item, material, &["year", "release_year"]),
        imdb_id: normalize_imdb(
            first_string(item, material, &["imdb_id", "imdbId", "imdb"]).as_deref(),
        ),
        kind: parse_kind(item, material),
        translation_id: translation
            .and_then(|translation| translation.get("id"))
            .and_then(raw_string),
        translation_name: translation
            .and_then(|translation| translation.get("title"))
            .and_then(raw_string),
        url: top_level_url,
        seasons,
        episodes,
        kinopoisk_id: first_int(
            item,
            material,
            &["kinopoisk_id", "kinopoiskId", "kinopoisk", "kp_id", "kpId"],
        ),
    })
}

fn parse_episodes(item: &Map<String, Value>) -> Vec<EpisodeRef> {
    let mut result = Vec::new();

    if let Some(seasons) = item.get("seasons").and_then(Value::as_object) {
        for (season_key, season_value) in seasons {
            let Ok(season_number) = season_key.parse::<i32>() else {
                continue;
            };
            let episodes = season_value
                .as_object()
                .and_then(|season| season.get("episodes"))
                .and_then(Value::as_object);
            append_episodes(episodes, season_number, &mut result);
        }
    }
    append_episodes(
        item.get("episodes").and_then(Value::as_object),
        1,
        &mut result,
    );

    // Kotlin `distinctBy { Triple(season, episode, playerUrl) }`, then stable
    // sort by season/episode.
    let mut seen = HashSet::new();
    result.retain(|episode| seen.insert((episode.season, episode.number, episode.url.clone())));
    result.sort_by_key(|episode| (episode.season, episode.number));
    result
}

fn append_episodes(
    episodes: Option<&Map<String, Value>>,
    season_number: i32,
    target: &mut Vec<EpisodeRef>,
) {
    let Some(episodes) = episodes else {
        return;
    };
    for (episode_key, value) in episodes {
        let Ok(episode_number) = episode_key.parse::<i32>() else {
            continue;
        };
        // Kotlin takes the FIRST non-blank string field, even if that field's
        // URL is invalid; only afterwards does normalizeUrl get a say.
        let raw_url = if let Some(episode) = value.as_object() {
            ["link", "player_url", "iframe_url", "url"]
                .iter()
                .find_map(|key| episode.get(*key).and_then(raw_string))
        } else {
            primitive_content(value)
        };
        let Some(raw_url) = raw_url else {
            continue;
        };
        if let Some(url) = normalize_url(Some(&raw_url)) {
            target.push(EpisodeRef {
                season: season_number,
                number: episode_number,
                url: Some(url),
            });
        }
    }
}

fn parse_kind(item: &Map<String, Value>, material: Option<&Map<String, Value>>) -> String {
    let content_type = first_string(item, material, &["type", "content_type", "type_name"])
        .unwrap_or_default()
        .to_lowercase()
        .replace(['-', ' '], "_");
    let serial_flag = first_string(item, material, &["serial"])
        .map(|value| value.to_lowercase())
        .map(|value| matches!(value.as_str(), "true" | "1" | "yes"))
        .unwrap_or(false);
    // Structure outranks Kodik's own label.
    let has_episodes = item.get("seasons").map(Value::is_object).unwrap_or(false)
        || item.get("episodes").map(Value::is_object).unwrap_or(false);

    if serial_flag
        || has_episodes
        || content_type.contains("serial")
        || content_type.contains("series")
    {
        KIND_SERIES.to_string()
    } else if content_type.contains("movie")
        || content_type.contains("film")
        || content_type.contains("cartoon")
        || content_type == "video"
        || content_type == "anime"
        || content_type == "documentary"
    {
        KIND_MOVIE.to_string()
    } else {
        KIND_UNKNOWN.to_string()
    }
}

fn normalize_url(raw: Option<&str>) -> Option<String> {
    let value = raw?.trim();
    if value.is_empty() {
        return None;
    }
    // Kotlin checks startsWith case-sensitively: "HTTPS://" is not accepted.
    let normalized = if value.starts_with("//") {
        format!("https:{value}")
    } else {
        value.to_string()
    };
    if !normalized.starts_with("http://") && !normalized.starts_with("https://") {
        return None;
    }
    if !uri_has_host(&normalized) {
        return None;
    }
    Some(normalized)
}

/// Dependency-free stand-in for `java.net.URI(...)` + `host != null`.
///
/// Java's URI host is server-based and ASCII; this rejects whitespace,
/// control/illegal characters, empty authorities, non-ASCII hosts and
/// non-numeric ports, which covers every shape Kodik emits while keeping the
/// module free of the `url` crate.
fn uri_has_host(url: &str) -> bool {
    if url.chars().any(|ch| ch.is_control() || ch.is_whitespace()) {
        return false;
    }
    if url
        .chars()
        .any(|ch| matches!(ch, '"' | '<' | '>' | '\\' | '^' | '`' | '{' | '|' | '}'))
    {
        return false;
    }

    let after_scheme = if let Some(rest) = url.strip_prefix("https://") {
        rest
    } else if let Some(rest) = url.strip_prefix("http://") {
        rest
    } else {
        return false;
    };

    let authority_end = after_scheme
        .find(['/', '?', '#'])
        .unwrap_or(after_scheme.len());
    let authority = &after_scheme[..authority_end];
    if authority.is_empty() {
        return false;
    }

    let host_port = match authority.rfind('@') {
        Some(index) => &authority[index + 1..],
        None => authority,
    };
    if host_port.is_empty() {
        return false;
    }

    if let Some(rest) = host_port.strip_prefix('[') {
        let Some(close) = rest.find(']') else {
            return false;
        };
        let inside = &rest[..close];
        if inside.is_empty()
            || !inside
                .chars()
                .all(|ch| ch.is_ascii_hexdigit() || ch == ':' || ch == '.')
        {
            return false;
        }
        let after = &rest[close + 1..];
        if after.is_empty() {
            return true;
        }
        let Some(port) = after.strip_prefix(':') else {
            return false;
        };
        return port.chars().all(|ch| ch.is_ascii_digit());
    }

    let (host, port) = match host_port.rfind(':') {
        Some(index) => {
            let port = &host_port[index + 1..];
            if !port.chars().all(|ch| ch.is_ascii_digit()) {
                return false;
            }
            (&host_port[..index], Some(port))
        }
        None => (host_port, None),
    };
    let _ = port;

    if host.is_empty() {
        return false;
    }
    host.chars()
        .all(|ch| ch.is_ascii_alphanumeric() || ch == '-' || ch == '.')
}

fn primitive_content(value: &Value) -> Option<String> {
    match value {
        Value::String(value) => Some(value.clone()),
        Value::Number(value) => Some(value.to_string()),
        Value::Bool(value) => Some(value.to_string()),
        _ => None,
    }
}

/// Kotlin `JsonObject.string(key)`: primitive content, trimmed, non-blank.
fn raw_string(value: &Value) -> Option<String> {
    primitive_content(value)
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty())
}

/// Kotlin `JsonObject.int(key)`: primitive `intOrNull`, then the text before
/// the first `-` (release ranges like "2020-2021"), positive values only.
fn raw_int(value: &Value) -> Option<i32> {
    let direct = match value {
        Value::Number(number) => number
            .as_i64()
            .and_then(|number| i32::try_from(number).ok()),
        Value::String(string) => string.parse::<i32>().ok(),
        _ => None,
    };
    let parsed = match direct {
        Some(value) => Some(value),
        None => primitive_content(value)
            .and_then(|content| content.split('-').next().map(str::to_string))
            .and_then(|content| content.parse::<i32>().ok()),
    };
    parsed.filter(|value| *value > 0)
}

fn first_string(
    item: &Map<String, Value>,
    material: Option<&Map<String, Value>>,
    keys: &[&str],
) -> Option<String> {
    keys.iter()
        .find_map(|key| item.get(*key).and_then(raw_string))
        .or_else(|| {
            keys.iter().find_map(|key| {
                material
                    .and_then(|material| material.get(*key))
                    .and_then(raw_string)
            })
        })
}

fn first_int(
    item: &Map<String, Value>,
    material: Option<&Map<String, Value>>,
    keys: &[&str],
) -> Option<i32> {
    keys.iter()
        .find_map(|key| item.get(*key).and_then(raw_int))
        .or_else(|| {
            keys.iter().find_map(|key| {
                material
                    .and_then(|material| material.get(*key))
                    .and_then(raw_int)
            })
        })
}

fn normalize_kind(value: &str) -> String {
    match value.trim().to_lowercase().as_str() {
        KIND_MOVIE => KIND_MOVIE.to_string(),
        KIND_SERIES | "serial" => KIND_SERIES.to_string(),
        _ => KIND_UNKNOWN.to_string(),
    }
}

fn parse_request(source: &str) -> PlaybackRequest {
    let mut request = PlaybackRequest {
        kind: KIND_UNKNOWN.to_string(),
        ..PlaybackRequest::default()
    };
    let Ok(root) = serde_json::from_str::<Value>(source) else {
        return request;
    };
    let Some(object) = root.as_object() else {
        return request;
    };

    request.kinopoisk_id = ["kinopoisk_id", "kinopoiskId", "kp_id", "kpId"]
        .iter()
        .find_map(|key| object.get(*key).and_then(value_to_i32));
    request.imdb_id = ["imdb_id", "imdbId", "imdb"]
        .iter()
        .find_map(|key| object.get(*key).and_then(raw_string));
    request.year = object.get("year").and_then(value_to_i32);
    if let Some(kind) = object.get("kind").and_then(raw_string) {
        request.kind = normalize_kind(&kind);
    }

    if let Some(titles) = object.get("titles").and_then(Value::as_array) {
        for title in titles {
            if let Some(title) = raw_string(title) {
                request.titles.push(title);
            }
        }
    }
    // JNI callers may pass only local/original titles instead of `titles`.
    for key in ["title", "original_title", "originalTitle", "title_orig"] {
        if let Some(title) = object.get(key).and_then(raw_string) {
            request.titles.push(title);
        }
    }

    request
}

fn matches_identity(request: &PlaybackRequest, candidate: &Candidate, origin: MatchOrigin) -> bool {
    let request_imdb = normalize_imdb(request.imdb_id.as_deref());
    let candidate_imdb = normalize_imdb(candidate.imdb_id.as_deref());

    // IMDb is canonical and checked FIRST: a Kinopoisk duplicate card must not
    // outrank an IMDb agreement.
    if request_imdb.is_some() && request_imdb == candidate_imdb {
        return true;
    }
    // A disagreeing IMDb id disproves identity outright.
    if request_imdb.is_some() && candidate_imdb.is_some() && request_imdb != candidate_imdb {
        return false;
    }

    // Exact Kinopoisk id is authoritative, before the soft kind/year gates.
    if request.kinopoisk_id.is_some() && request.kinopoisk_id == candidate.kinopoisk_id {
        return true;
    }

    // A search performed BY an external id returns rows the provider already
    // joined to that id; trust them even when the row omits the id.
    if origin != MatchOrigin::Title {
        return true;
    }

    // Title search fallback: soft kind/year heuristics apply only here.
    if request.kind != KIND_UNKNOWN
        && candidate.kind != KIND_UNKNOWN
        && request.kind != candidate.kind
    {
        return false;
    }
    if let (Some(request_year), Some(candidate_year)) = (request.year, candidate.year) {
        if (i64::from(request_year) - i64::from(candidate_year)).abs() > 1 {
            return false;
        }
    }

    let expected_titles = request
        .titles
        .iter()
        .map(|title| normalize_title(title))
        .filter(|title| !title.is_empty())
        .collect::<HashSet<_>>();
    let candidate_titles = [
        candidate.title.as_deref(),
        candidate.original_title.as_deref(),
    ]
    .into_iter()
    .flatten()
    .map(normalize_title)
    .filter(|title| !title.is_empty())
    .collect::<HashSet<_>>();
    if expected_titles.is_empty() || expected_titles.is_disjoint(&candidate_titles) {
        return false;
    }

    // One corroborating signal is enough: kind OR year.
    let kind_corroborates = request.kind != KIND_UNKNOWN && candidate.kind == request.kind;
    let year_corroborates = match (request.year, candidate.year) {
        (Some(request_year), Some(candidate_year)) => {
            (i64::from(request_year) - i64::from(candidate_year)).abs() <= 1
        }
        _ => false,
    };

    // Differing Kinopoisk ids are a weak counter-signal (duplicate cards), not
    // proof: demand kind corroboration, plus year when both sides carry one.
    if request.kinopoisk_id.is_some()
        && candidate.kinopoisk_id.is_some()
        && request.kinopoisk_id != candidate.kinopoisk_id
    {
        return kind_corroborates
            && (request.year.is_none() || candidate.year.is_none() || year_corroborates);
    }

    kind_corroborates || year_corroborates
}

fn playability_score(kind: &str, candidate: &Candidate) -> i32 {
    match normalize_kind(kind).as_str() {
        KIND_MOVIE => {
            if candidate.url.is_some() {
                2
            } else {
                0
            }
        }
        KIND_SERIES => {
            if !candidate.episodes.is_empty() {
                2
            } else {
                0
            }
        }
        _ => {
            if candidate.url.is_some() || !candidate.episodes.is_empty() {
                1
            } else {
                0
            }
        }
    }
}

fn rank_candidates(
    request: &PlaybackRequest,
    candidates: impl IntoIterator<Item = Candidate>,
) -> Vec<Candidate> {
    let mut seen = HashSet::new();
    let mut unique = candidates
        .into_iter()
        .filter(|candidate| seen.insert(candidate_key(candidate)))
        .collect::<Vec<_>>();

    let request_imdb = normalize_imdb(request.imdb_id.as_deref());
    unique.sort_by(|left, right| {
        let left_kp =
            (request.kinopoisk_id.is_some() && request.kinopoisk_id == left.kinopoisk_id) as u8;
        let right_kp =
            (request.kinopoisk_id.is_some() && request.kinopoisk_id == right.kinopoisk_id) as u8;
        let left_imdb = (request_imdb.is_some()
            && request_imdb == normalize_imdb(left.imdb_id.as_deref()))
            as u8;
        let right_imdb = (request_imdb.is_some()
            && request_imdb == normalize_imdb(right.imdb_id.as_deref()))
            as u8;

        right_kp
            .cmp(&left_kp)
            .then_with(|| right_imdb.cmp(&left_imdb))
            .then_with(|| {
                playability_score(&request.kind, right).cmp(&playability_score(&request.kind, left))
            })
            .then_with(|| left.index.cmp(&right.index))
    });
    unique
}

/// Accepts either the JSON array produced by [`parse_candidates_json`] or a raw
/// Kotlin-style `{ "results": [...] }` payload. Array elements may also be raw
/// Kodik rows; they are detected and parsed through [`parse_candidate`].
fn candidates_from_input(source: &str) -> Vec<Candidate> {
    let Ok(root) = serde_json::from_str::<Value>(source) else {
        return Vec::new();
    };
    match root {
        Value::Object(object) => {
            if let Some(items) = object.get("results").and_then(Value::as_array) {
                return parse_items(items);
            }
            if looks_like_serialized_candidate(&object) {
                return candidate_from_json(0, &object).into_iter().collect();
            }
            Vec::new()
        }
        Value::Array(items) => items
            .iter()
            .enumerate()
            .filter_map(|(index, value)| {
                let object = value.as_object()?;
                if looks_like_raw_item(object) {
                    parse_candidate(index, object)
                } else {
                    candidate_from_json(index, object)
                }
            })
            .collect(),
        _ => Vec::new(),
    }
}

fn looks_like_raw_item(object: &Map<String, Value>) -> bool {
    object.contains_key("material_data")
        || object.contains_key("link")
        || object.contains_key("player_url")
        || object.contains_key("iframe_url")
        || object.contains_key("type")
        || object.contains_key("content_type")
        || object.contains_key("type_name")
        || object.contains_key("translation")
        || object
            .get("episodes")
            .map(Value::is_object)
            .unwrap_or(false)
        || object.get("seasons").map(Value::is_object).unwrap_or(false)
}

fn looks_like_serialized_candidate(object: &Map<String, Value>) -> bool {
    [
        "index",
        "sourceIndex",
        "kind",
        "url",
        "top_level_player_url",
        "topLevelPlayerUrl",
        "translation_id",
        "translationId",
        "imdb_id",
        "imdbId",
    ]
    .iter()
    .any(|key| object.contains_key(*key))
}

fn candidate_from_json(fallback_index: usize, object: &Map<String, Value>) -> Option<Candidate> {
    if !looks_like_serialized_candidate(object) {
        return None;
    }
    let index = object
        .get("index")
        .or_else(|| object.get("sourceIndex"))
        .and_then(value_to_usize)
        .unwrap_or(fallback_index);
    let episodes = episodes_from_json(object.get("episodes"));
    let seasons = seasons_from_json(object.get("seasons"), &episodes);

    Some(Candidate {
        index,
        title: optional_string(object, &["title"]),
        original_title: optional_string(object, &["original_title", "originalTitle"]),
        year: object.get("year").and_then(value_to_i32),
        imdb_id: optional_string(object, &["imdb_id", "imdbId"])
            .as_deref()
            .and_then(|value| normalize_imdb(Some(value))),
        kind: optional_string(object, &["kind"])
            .map(|kind| normalize_kind(&kind))
            .unwrap_or_else(|| KIND_UNKNOWN.to_string()),
        translation_id: optional_string(object, &["translation_id", "translationId"]),
        translation_name: optional_string(
            object,
            &[
                "translation_name",
                "translationName",
                "translation_title",
                "translationTitle",
            ],
        ),
        url: optional_string(
            object,
            &["url", "top_level_player_url", "topLevelPlayerUrl"],
        )
        .as_deref()
        .and_then(|value| normalize_url(Some(value))),
        seasons,
        episodes,
        kinopoisk_id: object
            .get("kinopoisk_id")
            .or_else(|| object.get("kinopoiskId"))
            .and_then(value_to_i32)
            .filter(|value| *value > 0),
    })
}

fn episodes_from_json(value: Option<&Value>) -> Vec<EpisodeRef> {
    let Some(items) = value.and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut episodes = Vec::new();
    for item in items {
        let Some(object) = item.as_object() else {
            continue;
        };
        let season = object
            .get("season")
            .or_else(|| object.get("season_number"))
            .or_else(|| object.get("seasonNumber"))
            .and_then(value_to_i32);
        let number = object
            .get("number")
            .or_else(|| object.get("episode"))
            .or_else(|| object.get("episode_number"))
            .or_else(|| object.get("episodeNumber"))
            .and_then(value_to_i32);
        let (Some(season), Some(number)) = (season, number) else {
            continue;
        };
        let url = optional_string(object, &["url", "player_url", "playerUrl"])
            .as_deref()
            .and_then(|value| normalize_url(Some(value)));
        episodes.push(EpisodeRef {
            season,
            number,
            url,
        });
    }

    let mut seen = HashSet::new();
    episodes.retain(|episode| seen.insert((episode.season, episode.number, episode.url.clone())));
    episodes.sort_by_key(|episode| (episode.season, episode.number));
    episodes
}

fn seasons_from_json(value: Option<&Value>, episodes: &[EpisodeRef]) -> Vec<u32> {
    let mut seasons = BTreeSet::new();
    if let Some(items) = value.and_then(Value::as_array) {
        for item in items {
            if let Some(season) = value_to_u32(item) {
                if season > 0 {
                    seasons.insert(season);
                }
            }
        }
    }
    if seasons.is_empty() {
        for episode in episodes {
            if let Ok(season) = u32::try_from(episode.season) {
                if season > 0 {
                    seasons.insert(season);
                }
            }
        }
    }
    seasons.into_iter().collect()
}

fn optional_string(object: &Map<String, Value>, keys: &[&str]) -> Option<String> {
    keys.iter()
        .find_map(|key| object.get(*key).and_then(raw_string))
}

fn value_to_i32(value: &Value) -> Option<i32> {
    match value {
        Value::Number(number) => number
            .as_i64()
            .and_then(|number| i32::try_from(number).ok()),
        Value::String(string) => string.trim().parse::<i32>().ok(),
        _ => None,
    }
}

fn value_to_u32(value: &Value) -> Option<u32> {
    match value {
        Value::Number(number) => number
            .as_u64()
            .and_then(|number| u32::try_from(number).ok()),
        Value::String(string) => string.trim().parse::<u32>().ok(),
        _ => None,
    }
}

fn value_to_usize(value: &Value) -> Option<usize> {
    match value {
        Value::Number(number) => number
            .as_u64()
            .and_then(|number| usize::try_from(number).ok()),
        Value::String(string) => string.trim().parse::<usize>().ok(),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn parse_one(source: &str) -> Candidate {
        parse_candidates(source)
            .into_iter()
            .next()
            .expect("one candidate")
    }

    fn candidates_json_value(candidates_json: &str) -> Vec<Value> {
        serde_json::from_str::<Value>(candidates_json)
            .expect("candidate json")
            .as_array()
            .expect("candidate array")
            .clone()
    }

    #[test]
    fn parses_top_level_link_shapes_and_normalizes_protocol_relative_urls() {
        let candidates = parse_candidates(
            r#"{"results":[
                {"link":"//player.example/movie","type":"movie"},
                {"player_url":"http://player.example/second","type":"movie"},
                {"iframe_url":" https://player.example/third ","type":"movie"}
            ]}"#,
        );
        assert_eq!(candidates.len(), 3);
        assert_eq!(
            candidates[0].url.as_deref(),
            Some("https://player.example/movie")
        );
        assert_eq!(
            candidates[1].url.as_deref(),
            Some("http://player.example/second")
        );
        assert_eq!(
            candidates[2].url.as_deref(),
            Some("https://player.example/third")
        );
        assert_eq!(candidates[1].index, 1);
    }

    #[test]
    fn top_level_url_falls_through_invalid_link_to_valid_player_url() {
        let candidate = parse_one(
            r#"{"results":[{"link":"javascript:alert(1)","player_url":"//player.example/ok"}]}"#,
        );
        assert_eq!(candidate.url.as_deref(), Some("https://player.example/ok"));
    }

    #[test]
    fn rejects_malformed_blank_and_non_http_links() {
        let candidates = parse_candidates(
            r#"{"results":[
                {"link":""},
                {"link":"javascript:alert(1)"},
                {"link":"ftp://player.example/x"},
                {"link":"HTTPS://player.example/upper"},
                {"link":"https:///no-host"},
                {"link":"https://player.example/valid"}
            ]}"#,
        );
        assert_eq!(candidates.len(), 1);
        assert_eq!(candidates[0].index, 5);
        assert_eq!(
            candidates[0].url.as_deref(),
            Some("https://player.example/valid")
        );
    }

    #[test]
    fn parses_wrapper_and_array_shapes_through_from_items_json() {
        let raw = r#"[
            {"link":"https://player.example/one","title":"One"},
            {"title":"no playable url"},
            {"link":"https://player.example/three","title":"Three"}
        ]"#;
        let parsed = candidates_json_value(&parse_candidates_from_items_json(raw));
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0]["sourceIndex"], json!(0));
        assert_eq!(parsed[0]["title"], json!("One"));
        assert_eq!(parsed[1]["sourceIndex"], json!(2));
        assert_eq!(parsed[1]["title"], json!("Three"));

        let wrapped = candidates_json_value(&parse_candidates_from_items_json(
            r#"{"results":[{"link":"https://player.example/wrapped"}]}"#,
        ));
        assert_eq!(wrapped.len(), 1);
        assert_eq!(wrapped[0]["sourceIndex"], json!(0));
    }

    #[test]
    fn malformed_json_and_missing_results_are_empty_not_panics() {
        assert!(parse_candidates("not json").is_empty());
        assert!(parse_candidates(r#"{"results":null}"#).is_empty());
        assert!(parse_candidates(r#"{"results":{}}"#).is_empty());
        assert!(parse_candidates(r#"[]"#).is_empty());
        assert_eq!(parse_candidates_json("not json"), "[]");
        assert_eq!(parse_candidates_from_items_json(r#"{"items":[]}"#), "[]");
    }

    #[test]
    fn reads_identity_from_material_data_and_top_level_wins() {
        let candidate = parse_one(
            r#"{"results":[{
                "link":"https://player.example/movie",
                "kinopoisk_id":1,
                "imdb_id":"tt1111111",
                "type":"movie",
                "material_data":{
                    "kinopoisk_id":"5437614",
                    "imdb_id":"TT14513804",
                    "title":"Project Hail Mary",
                    "year":"2026"
                }
            }]}"#,
        );
        assert_eq!(candidate.kinopoisk_id, Some(1));
        assert_eq!(candidate.imdb_id.as_deref(), Some("tt1111111"));
        assert_eq!(candidate.title.as_deref(), Some("Project Hail Mary"));
        assert_eq!(candidate.year, Some(2026));
    }

    #[test]
    fn material_title_aliases_and_first_non_blank_win() {
        let candidate = parse_one(
            r#"{"results":[{
                "link":"https://player.example/movie",
                "title":"   ",
                "title_ru":"Локализованное",
                "title_orig":"Original",
                "material_data":{"title":"Ignored","year":"2020-2024"}
            }]}"#,
        );
        assert_eq!(candidate.title.as_deref(), Some("Локализованное"));
        assert_eq!(candidate.original_title.as_deref(), Some("Original"));
        assert_eq!(candidate.year, Some(2020));
    }

    #[test]
    fn year_accepts_strings_and_rejects_zero_negative_float_and_garbage() {
        let with = |value: Value| {
            parse_one(&format!(
                r#"{{"results":[{{"link":"https://player.example/x","year":{value}}}]}}"#
            ))
        };
        assert_eq!(with(json!("2026")).year, Some(2026));
        assert_eq!(with(json!(2024)).year, Some(2024));
        assert_eq!(with(json!("2020-2021")).year, Some(2020));
        assert_eq!(with(json!(0)).year, None);
        assert_eq!(with(json!(-5)).year, None);
        assert_eq!(with(json!(2024.0)).year, None);
        assert_eq!(with(json!("abc")).year, None);
        assert_eq!(with(json!(true)).year, None);
    }

    #[test]
    fn imdb_normalization_matches_kotlin() {
        assert_eq!(
            normalize_imdb(Some(" TT0133093 ")).as_deref(),
            Some("tt0133093")
        );
        assert_eq!(
            normalize_imdb(Some("0133093")).as_deref(),
            Some("tt0133093")
        );
        assert_eq!(
            normalize_imdb(Some("tt0133093")).as_deref(),
            Some("tt0133093")
        );
        assert_eq!(normalize_imdb(Some("tt")), None);
        assert_eq!(normalize_imdb(Some("")), None);
        assert_eq!(normalize_imdb(Some("tt0133093x")), None);
        assert_eq!(normalize_imdb(Some("TT 0133093")), None);
        assert_eq!(normalize_imdb(Some("tttt123")), None);
        assert_eq!(normalize_imdb(Some("tt-123")), None);
        assert_eq!(normalize_imdb(None), None);
    }

    #[test]
    fn title_normalization_lowercases_yo_and_collapses_punctuation() {
        assert_eq!(normalize_title("  Ёлки,   Палки!  "), "елки палки");
        assert_eq!(normalize_title("Project  Hail—Mary"), "project hail mary");
        assert_eq!(
            normalize_title("Spider-Man: No Way Home"),
            "spider man no way home"
        );
        assert_eq!(normalize_title("Матрица"), "матрица");
        assert_eq!(normalize_title("123"), "123");
        assert_eq!(normalize_title("???"), "");
    }

    #[test]
    fn parses_kind_from_type_flags_and_structure() {
        let kind = |payload: &str| parse_one(payload).kind;
        assert_eq!(
            kind(r#"{"results":[{"link":"https://p.example/x","type":"foreign-movie"}]}"#),
            KIND_MOVIE
        );
        assert_eq!(
            kind(r#"{"results":[{"link":"https://p.example/x","type":"cartoon-serial"}]}"#),
            KIND_SERIES
        );
        assert_eq!(
            kind(r#"{"results":[{"link":"https://p.example/x","type":"anime"}]}"#),
            KIND_MOVIE
        );
        assert_eq!(
            kind(r#"{"results":[{"link":"https://p.example/x","type":"documentary"}]}"#),
            KIND_MOVIE
        );
        assert_eq!(
            kind(r#"{"results":[{"link":"https://p.example/x","type":"video"}]}"#),
            KIND_MOVIE
        );
        assert_eq!(
            kind(r#"{"results":[{"link":"https://p.example/x","type":"show"}]}"#),
            KIND_UNKNOWN
        );
        assert_eq!(
            kind(r#"{"results":[{"link":"https://p.example/x","serial":"True"}]}"#),
            KIND_SERIES
        );
        assert_eq!(
            kind(r#"{"results":[{"link":"https://p.example/x","material_data":{"serial":"1"}}]}"#),
            KIND_SERIES
        );
        assert_eq!(
            kind(r#"{"results":[{"link":"https://p.example/x","serial":"no"}]}"#),
            KIND_UNKNOWN
        );
    }

    #[test]
    fn structure_outranks_type_label_and_top_level_type_wins() {
        assert_eq!(
            parse_one(
                r#"{"results":[{"link":"https://p.example/x","type":"movie",
                    "seasons":{"1":{"episodes":{"1":"https://p.example/s1e1"}}}}]}"#
            )
            .kind,
            KIND_SERIES
        );
        assert_eq!(
            parse_one(
                r#"{"results":[{"link":"https://p.example/x","type":"movie",
                    "material_data":{"type":"serial"}}]}"#
            )
            .kind,
            KIND_MOVIE
        );
    }

    #[test]
    fn parses_seasons_episodes_and_all_episode_url_shapes() {
        let candidate = parse_one(
            r#"{"results":[{
                "type":"serial",
                "seasons":{
                    "1":{"episodes":{
                        "1":{"link":"//p.example/s1e1"},
                        "2":"https://p.example/s1e2",
                        "3":{"player_url":"https://p.example/s1e3"},
                        "4":{"iframe_url":"https://p.example/s1e4"}
                    }},
                    "2":{"episodes":{"1":{"url":"https://p.example/s2e1"}}}
                }
            }]}"#,
        );
        assert_eq!(
            candidate
                .episodes
                .iter()
                .map(|episode| (episode.season, episode.number))
                .collect::<Vec<_>>(),
            vec![(1, 1), (1, 2), (1, 3), (1, 4), (2, 1)]
        );
        assert_eq!(candidate.seasons, vec![1, 2]);
        assert!(candidate.episodes.iter().all(|episode| episode
            .url
            .as_deref()
            .map(|url| url.starts_with("https://p.example/"))
            .unwrap_or(false)));
        assert!(candidate.url.is_none());
    }

    #[test]
    fn top_level_episodes_default_to_season_one_and_merge_with_seasons() {
        let candidate = parse_one(
            r#"{"results":[{
                "type":"serial",
                "episodes":{"1":"https://p.example/top1","10":"https://p.example/top10"},
                "seasons":{"2":{"episodes":{"1":"https://p.example/s2e1"}}}
            }]}"#,
        );
        assert_eq!(
            candidate
                .episodes
                .iter()
                .map(|episode| (episode.season, episode.number))
                .collect::<Vec<_>>(),
            vec![(1, 1), (1, 10), (2, 1)]
        );
        assert_eq!(candidate.seasons, vec![1, 2]);
    }

    #[test]
    fn episode_dedupes_exact_triples_and_keeps_same_number_in_different_seasons() {
        let candidate = parse_one(
            r#"{"results":[{
                "type":"serial",
                "seasons":{
                    "1":{"episodes":{"1":"https://p.example/s1e1"}},
                    "2":{"episodes":{"1":"https://p.example/s2e1"}}
                },
                "episodes":{"1":"https://p.example/s1e1"}
            }]}"#,
        );
        assert_eq!(
            candidate
                .episodes
                .iter()
                .map(|episode| (episode.season, episode.number))
                .collect::<Vec<_>>(),
            vec![(1, 1), (2, 1)]
        );
        assert_eq!(candidate.episodes.len(), 2);
    }

    #[test]
    fn episode_object_takes_first_non_blank_field_even_when_invalid() {
        // Kotlin picks "link" (non-blank) and only then validates it, so the
        // valid player_url is ignored and the episode disappears.
        let candidates = parse_candidates(
            r#"{"results":[{
                "link":"https://p.example/top",
                "episodes":{"1":{"link":"javascript:alert(1)","player_url":"https://p.example/ok"}}
            }]}"#,
        );
        assert_eq!(candidates.len(), 1);
        assert!(candidates[0].episodes.is_empty());

        let candidate = parse_one(
            r#"{"results":[{
                "link":"https://p.example/top",
                "episodes":{"1":{"player_url":"https://p.example/ok"}}
            }]}"#,
        );
        assert_eq!(
            candidate.episodes[0].url.as_deref(),
            Some("https://p.example/ok")
        );
    }

    #[test]
    fn skips_non_numeric_season_and_episode_keys_and_non_object_containers() {
        let candidate = parse_one(
            r#"{"results":[{
                "type":"serial",
                "seasons":{
                    "first":{"episodes":{"1":"https://p.example/a"}},
                    "1":"https://p.example/not-an-object",
                    "2":{"episodes":{"pilot":"https://p.example/b","2":"https://p.example/s2e2"}}
                },
                "episodes":{"3":"https://p.example/s1e3"}
            }]}"#,
        );
        assert_eq!(
            candidate
                .episodes
                .iter()
                .map(|episode| (episode.season, episode.number))
                .collect::<Vec<_>>(),
            vec![(1, 3), (2, 2)]
        );
    }

    #[test]
    fn candidate_requires_a_playable_top_level_url_or_episode() {
        let items = parse_candidates_from_items_json(
            r#"[
                {"title":"Only metadata","year":2020},
                {"title":"Empty structure","seasons":{},"type":"serial"},
                {"title":"Episode only","episodes":{"1":"https://p.example/e1"}}
            ]"#,
        );
        let parsed = candidates_json_value(&items);
        assert_eq!(parsed.len(), 1);
        assert_eq!(parsed[0]["sourceIndex"], json!(2));
        assert_eq!(parsed[0]["kind"], json!("SERIES"));
    }

    #[test]
    fn reads_translation_id_and_title_with_primitive_coercion() {
        let candidate = parse_one(
            r#"{"results":[{
                "link":"https://p.example/x",
                "translation":{"id":5,"title":"  AniDUB  "}
            }]}"#,
        );
        assert_eq!(candidate.translation_id.as_deref(), Some("5"));
        assert_eq!(candidate.translation_name.as_deref(), Some("AniDUB"));
    }

    #[test]
    fn accepting_imdb_id_outranks_conflicting_kinopoisk_id() {
        let request = r#"{"kinopoisk_id":123,"imdb_id":"tt100","titles":["Movie"],"year":2024,"kind":"movie"}"#;
        let candidates = parse_candidates_json(
            r#"{"results":[
                {"link":"https://p.example/dup-kp","kinopoisk_id":999,"imdb_id":"tt100","title":"Movie","year":2024,"type":"movie"}
            ]}"#,
        );
        let accepted = accepted_candidates(request, &candidates);
        let parsed = candidates_json_value(&accepted);
        assert_eq!(parsed.len(), 1);
        assert_eq!(
            parsed[0]["topLevelPlayerUrl"],
            json!("https://p.example/dup-kp")
        );
    }

    #[test]
    fn conflicting_imdb_id_is_rejected_even_with_matching_kinopoisk_id() {
        let request = r#"{"kinopoisk_id":123,"imdb_id":"tt100","titles":["Movie"],"year":2024,"kind":"movie"}"#;
        let candidates = parse_candidates_json(
            r#"{"results":[
                {"link":"https://p.example/wrong-imdb","kinopoisk_id":123,"imdb_id":"tt999","title":"Movie","year":2024,"type":"movie"}
            ]}"#,
        );
        assert!(accepted_candidates_typed(request, &candidates).is_empty());
    }

    #[test]
    fn exact_kinopoisk_id_is_authoritative_over_year_and_kind_mismatch() {
        let request = r#"{"kinopoisk_id":5437614,"titles":["Проект «Аве Мария»"],"year":2026,"kind":"movie"}"#;
        let candidates = parse_candidates_json(
            r#"{"results":[
                {"link":"//kodik.info/video/1/a/720p","type":"foreign-serial",
                 "title":"Проект «Аве Мария»","year":2024,"kinopoisk_id":"5437614",
                 "seasons":{"1":{"episodes":{"1":{"link":"//kodik.info/seria/1/a/720p"}}}}}
            ]}"#,
        );
        assert_eq!(accepted_candidates_typed(request, &candidates).len(), 1);
    }

    #[test]
    fn title_and_year_accept_one_year_of_tolerance() {
        let request = r#"{"titles":["Movie"],"year":2025,"kind":"movie"}"#;
        let candidates = parse_candidates_json(
            r#"{"results":[
                {"link":"https://p.example/too-early","title":"Movie","year":2023,"type":"foreign-movie"},
                {"link":"https://p.example/one-off","title":"Movie","year":2024,"type":"foreign-movie"},
                {"link":"https://p.example/exact","title":"Movie","year":2025,"type":"foreign-movie"}
            ]}"#,
        );
        let accepted = accepted_candidates_typed(request, &candidates);
        assert_eq!(accepted.len(), 2);
        assert!(accepted
            .iter()
            .all(|candidate| candidate.year != Some(2023)));
    }

    #[test]
    fn title_only_without_year_or_kind_corroboration_is_rejected() {
        let request = r#"{"titles":["Michael"],"year":2025,"kind":"movie"}"#;
        let candidates = parse_candidates_json(
            r#"{"results":[{"link":"https://p.example/unknown","title":"Michael"}]}"#,
        );
        assert!(accepted_candidates_typed(request, &candidates).is_empty());
    }

    #[test]
    fn kind_or_year_corroboration_is_required_when_kodik_omits_year() {
        let raw = r#"{"results":[
            {"link":"https://p.example/no-year","type":"foreign-movie","title":"Проект «Аве Мария»","title_orig":"Project Hail Mary"}
        ]}"#;
        let candidates = parse_candidates_json(raw);
        assert_eq!(
            accepted_candidates_typed(
                r#"{"titles":["Проект «Аве Мария»"],"year":2026,"kind":"movie"}"#,
                &candidates
            )
            .len(),
            1
        );
        assert_eq!(
            accepted_candidates_typed(
                r#"{"titles":["Project Hail Mary"],"kind":"movie"}"#,
                &candidates
            )
            .len(),
            1
        );
        // No request kind and no candidate year: nothing corroborates identity.
        assert!(accepted_candidates_typed(
            r#"{"titles":["project hail mary"],"year":2026}"#,
            &candidates
        )
        .is_empty());
    }

    #[test]
    fn known_kind_mismatch_is_rejected_before_title_matching() {
        let candidates = parse_candidates_json(
            r#"{"results":[
                {"link":"https://p.example/show","type":"serial","title":"Show","year":2024}
            ]}"#,
        );
        assert!(accepted_candidates_typed(
            r#"{"titles":["Show"],"year":2024,"kind":"movie"}"#,
            &candidates
        )
        .is_empty());
        assert_eq!(
            accepted_candidates_typed(
                r#"{"titles":["Show"],"year":2024,"kind":"series"}"#,
                &candidates
            )
            .len(),
            1
        );
    }

    #[test]
    fn duplicate_kinopoisk_card_is_accepted_only_with_strong_corroboration() {
        let request = r#"{"titles":["Проект «Аве Мария»"],"year":2026,"kind":"movie"}"#;
        let accepted = accepted_candidates_typed(
            request,
            &parse_candidates_json(
                r#"{"results":[
                    {"link":"https://p.example/dup","type":"foreign-movie","title":"Проект «Аве Мария»","year":2026,"kinopoisk_id":"999999"}
                ]}"#,
            ),
        );
        assert_eq!(accepted.len(), 1);

        let distant_year = accepted_candidates_typed(
            request,
            &parse_candidates_json(
                r#"{"results":[
                    {"link":"https://p.example/distant","type":"foreign-movie","title":"Проект «Аве Мария»","year":2011,"kinopoisk_id":"999999"}
                ]}"#,
            ),
        );
        assert!(distant_year.is_empty());

        let wrong_kind = accepted_candidates_typed(
            request,
            &parse_candidates_json(
                r#"{"results":[
                    {"link":"https://p.example/wrong","type":"foreign-serial","title":"Проект «Аве Мария»","kinopoisk_id":"999999",
                     "seasons":{"1":{"episodes":{"1":"https://p.example/e1"}}}}
                ]}"#,
            ),
        );
        assert!(wrong_kind.is_empty());
    }

    #[test]
    fn unrelated_titles_and_disjoint_original_titles_are_rejected() {
        let request = r#"{"titles":["Project Hail Mary"],"year":2026,"kind":"movie"}"#;
        let candidates = parse_candidates_json(
            r#"{"results":[
                {"link":"https://p.example/other","type":"foreign-movie","title":"Совершенно другой фильм","year":2026}
            ]}"#,
        );
        assert!(accepted_candidates_typed(request, &candidates).is_empty());
    }

    #[test]
    fn request_title_aliases_are_merged_into_titles() {
        let candidates = parse_candidates_json(
            r#"{"results":[
                {"link":"https://p.example/movie","type":"foreign-movie","title":"Оригинал","title_orig":"Original Title","year":2020}
            ]}"#,
        );
        assert_eq!(
            accepted_candidates_typed(
                r#"{"title":"Оригинал","year":2020,"kind":"movie"}"#,
                &candidates
            )
            .len(),
            1
        );
        assert_eq!(
            accepted_candidates_typed(
                r#"{"original_title":"Original Title","year":2020,"kind":"movie"}"#,
                &candidates
            )
            .len(),
            1
        );
    }

    #[test]
    fn rank_orders_by_kinopoisk_then_imdb_then_playability_then_index() {
        let request = r#"{"kinopoisk_id":7,"imdb_id":"tt100","kind":"movie"}"#;
        let candidates = json!([
            {"index":3,"kind":"movie","url":null,"episodes":[]},
            {"index":2,"kind":"movie","imdb_id":"tt200","url":"https://p.example/2","episodes":[]},
            {"index":0,"kind":"movie","kinopoisk_id":7,"imdb_id":"tt100","url":"https://p.example/0","episodes":[]},
            {"index":1,"kind":"movie","imdb_id":"tt100","url":"https://p.example/1","episodes":[]}
        ])
        .to_string();
        let ordered = candidates_json_value(&rank(request, &candidates));
        assert_eq!(
            ordered
                .iter()
                .map(|candidate| candidate["sourceIndex"].as_u64().unwrap())
                .collect::<Vec<_>>(),
            vec![0, 1, 2, 3]
        );
    }

    #[test]
    fn rank_playability_uses_request_kind_requirements() {
        let movie_request = r#"{"kind":"movie"}"#;
        let candidates = json!([
            {"index":0,"kind":"movie","episodes":[
                {"season":1,"number":1,"url":"https://p.example/e1"}
            ]},
            {"index":1,"kind":"movie","url":"https://p.example/movie"}
        ])
        .to_string();
        let ordered = candidates_json_value(&rank(movie_request, &candidates));
        assert_eq!(ordered[0]["sourceIndex"], json!(1));

        let series_request = r#"{"kind":"series"}"#;
        let ordered = candidates_json_value(&rank(series_request, &candidates));
        assert_eq!(ordered[0]["sourceIndex"], json!(0));

        let unknown_request = r#"{"kind":"unknown"}"#;
        let ordered = candidates_json_value(&rank(unknown_request, &candidates));
        assert_eq!(
            ordered
                .iter()
                .map(|candidate| candidate["sourceIndex"].as_u64().unwrap())
                .collect::<Vec<_>>(),
            vec![0, 1]
        );
    }

    #[test]
    fn rank_deduplicates_by_candidate_key_keeping_first_source_index() {
        let candidates = json!([
            {"index":0,"kind":"movie","title":"Movie","year":2020,"imdb_id":"tt100","url":"https://p.example/x"},
            {"index":1,"kind":"movie","title":"Movie","year":2020,"imdb_id":"tt100","url":"https://p.example/x"},
            {"index":2,"kind":"movie","title":"Movie","year":2020,"imdb_id":"tt100","url":"https://p.example/y"}
        ])
        .to_string();
        let ordered = rank_typed(r#"{"kind":"movie"}"#, &candidates);
        assert_eq!(
            ordered
                .iter()
                .map(|candidate| candidate.index)
                .collect::<Vec<_>>(),
            vec![0, 2]
        );

        let keys = serde_json::from_str::<Value>(&candidates_key(&candidates)).expect("keys json");
        assert_eq!(keys.as_array().map(Vec::len), Some(3));
        assert_eq!(keys[0], keys[1]);
        assert_ne!(keys[0], keys[2]);
    }

    #[test]
    fn accepted_candidates_ranks_and_deduplicates_identity_matches() {
        let request = r#"{"titles":["Movie"],"year":2024,"kind":"movie"}"#;
        let candidates = parse_candidates_json(
            r#"{"results":[
                {"link":"https://p.example/dup","type":"movie","title":"Movie","year":2024},
                {"link":"https://p.example/dup","type":"movie","title":"Movie","year":2024},
                {"link":"https://p.example/other","type":"movie","title":"Movie","year":2010}
            ]}"#,
        );
        let accepted = accepted_candidates_typed(request, &candidates);
        assert_eq!(accepted.len(), 1);
        assert_eq!(accepted[0].index, 0);
    }

    #[test]
    fn serialized_candidate_json_round_trips_typed_fields() {
        let candidate = parse_one(
            r#"{"results":[{
                "link":"//p.example/movie",
                "type":"serial",
                "title":" Show ",
                "title_orig":"Original Show",
                "year":"2024",
                "imdb_id":"TT123",
                "kinopoisk_id":42,
                "translation":{"id":"10","title":"Дубляж"},
                "seasons":{"1":{"episodes":{"2":"https://p.example/s1e2","1":"https://p.example/s1e1"}}}
            }]}"#,
        );
        let encoded = candidates_to_json(std::slice::from_ref(&candidate));
        let decoded = rank_typed(r#"{"kind":"unknown"}"#, &encoded);
        assert_eq!(decoded.len(), 1);
        assert_eq!(decoded[0], candidate);
        assert_eq!(decoded[0].seasons, vec![1]);
        assert_eq!(decoded[0].kind, KIND_SERIES);
        assert_eq!(decoded[0].imdb_id.as_deref(), Some("tt123"));
    }

    #[test]
    fn jni_candidate_json_uses_kotlin_camel_case_wire_shape() {
        let parsed = candidates_json_value(&parse_candidates_json(
            r#"{"results":[{
                "link":"//p.example/movie",
                "type":"serial",
                "title":"Show",
                "title_orig":"Original Show",
                "year":"2024",
                "imdb_id":"TT100",
                "kinopoisk_id":42,
                "translation":{"id":"10","title":"Дубляж"},
                "seasons":{"2":{"episodes":{"3":"https://p.example/s2e3"}}}
            }]}"#,
        ));
        let candidate = &parsed[0];
        assert_eq!(candidate["sourceIndex"], json!(0));
        assert_eq!(candidate["kinopoiskId"], json!(42));
        assert_eq!(candidate["imdbId"], json!("tt100"));
        assert_eq!(candidate["title"], json!("Show"));
        assert_eq!(candidate["originalTitle"], json!("Original Show"));
        assert_eq!(candidate["year"], json!(2024));
        assert_eq!(candidate["kind"], json!("SERIES"));
        assert_eq!(candidate["translationId"], json!("10"));
        assert_eq!(candidate["translationTitle"], json!("Дубляж"));
        assert_eq!(
            candidate["topLevelPlayerUrl"],
            json!("https://p.example/movie")
        );
        assert_eq!(candidate["seasons"], json!([2]));
        assert_eq!(candidate["episodes"][0]["seasonNumber"], json!(2));
        assert_eq!(candidate["episodes"][0]["episodeNumber"], json!(3));
        assert_eq!(candidate["episodes"][0]["title"], json!("Серия 3"));
        assert_eq!(
            candidate["episodes"][0]["playerUrl"],
            json!("https://p.example/s2e3")
        );
    }

    #[test]
    fn origin_id_searches_trust_provider_rows_that_omit_ids() {
        let request = r#"{"kinopoisk_id":42,"titles":["Show"],"year":2024,"kind":"movie"}"#;
        let candidates = parse_candidates_json(
            r#"{"results":[{
                "link":"https://p.example/movie",
                "type":"serial",
                "title":"Совершенно другое название",
                "year":1999
            }]}"#,
        );
        assert_eq!(accepted_candidates(request, &candidates), "[]");
        let accepted = candidates_json_value(&accepted_candidates_json(
            request,
            &candidates,
            "KINOPOISK_ID",
        ));
        assert_eq!(accepted.len(), 1);
        assert_eq!(accepted[0]["sourceIndex"], json!(0));

        let no_ids = parse_candidates_json(
            r#"{"results":[{
                "link":"https://p.example/movie",
                "title":"Совершенно другое название",
                "year":1999
            }]}"#,
        );
        let accepted = candidates_json_value(&accepted_candidates_json(
            r#"{"imdb_id":"tt100","titles":["Show"],"year":2024,"kind":"series"}"#,
            &no_ids,
            "IMDB_ID",
        ));
        assert_eq!(accepted.len(), 1);
        assert_eq!(rank_json("{}", "[]"), "[]");
    }

    #[test]
    fn kotlin_bridge_candidate_json_is_understood() {
        let request =
            r#"{"kinopoiskId":123,"imdbId":"tt100","titles":["Movie"],"year":2024,"kind":"MOVIE"}"#;
        let candidates = r#"[
            {"sourceIndex":0,"kinopoiskId":123,"imdbId":"tt100","title":"Movie","originalTitle":null,
             "year":2024,"kind":"MOVIE","translationId":null,"translationTitle":null,
             "topLevelPlayerUrl":"https://player.example/movie","episodes":[]},
            {"sourceIndex":1,"kinopoiskId":999,"imdbId":"tt100","title":"Movie","originalTitle":null,
             "year":2024,"kind":"MOVIE","translationId":null,"translationTitle":null,
             "topLevelPlayerUrl":"https://player.example/dup-kp","episodes":[]},
            {"sourceIndex":2,"kinopoiskId":null,"imdbId":null,"title":"Movie","originalTitle":null,
             "year":2011,"kind":"MOVIE","translationId":null,"translationTitle":null,
             "topLevelPlayerUrl":"https://player.example/wrong-year","episodes":[]},
            {"sourceIndex":3,"kinopoiskId":123,"imdbId":null,"title":"Show","originalTitle":null,
             "year":2024,"kind":"SERIES","translationId":null,"translationTitle":null,
             "topLevelPlayerUrl":null,"episodes":[
                {"seasonNumber":1,"episodeNumber":1,"title":"Серия 1","playerUrl":"https://player.example/s1e1"}
             ]}
        ]"#;
        let accepted = accepted_candidates_typed(request, candidates);
        assert_eq!(
            accepted
                .iter()
                .map(|candidate| candidate.index)
                .collect::<Vec<_>>(),
            vec![0, 3, 1]
        );
        assert_eq!(accepted[1].kind, KIND_SERIES);
        assert_eq!(accepted[1].episodes.len(), 1);
        assert_eq!(
            accepted[1].episodes[0].url.as_deref(),
            Some("https://player.example/s1e1")
        );
    }

    #[test]
    fn accepted_candidates_accepts_raw_results_wrapper_and_array() {
        let request = r#"{"titles":["Movie"],"year":2020,"kind":"movie"}"#;
        let wrapper = r#"{"results":[{"link":"https://p.example/x","title":"Movie","year":2020,"type":"movie"}]}"#;
        assert_eq!(accepted_candidates_typed(request, wrapper).len(), 1);
        let array =
            r#"[{"link":"https://p.example/x","title":"Movie","year":2020,"type":"movie"}]"#;
        assert_eq!(accepted_candidates_typed(request, array).len(), 1);
    }

    #[test]
    fn malformed_request_and_candidates_json_are_safe() {
        assert!(accepted_candidates_typed("not json", "not json").is_empty());
        assert!(rank_typed("", "").is_empty());
        assert_eq!(accepted_candidates("{}", "[]"), "[]");
        assert_eq!(rank("{}", "[]"), "[]");
    }
}

#[cfg(test)]
mod fixture_tests {
    use super::*;
    use serde_json::Value;
    use std::collections::HashMap;
    use std::path::PathBuf;

    fn fixtures_root() -> PathBuf {
        std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("..")
            .join("test-fixtures")
    }

    fn read_fixture(relative: &str) -> String {
        let path = fixtures_root().join(relative);
        std::fs::read_to_string(&path).unwrap_or_else(|error| {
            panic!(
                "Не удалось прочитать фикстуру '{}' ({}): {}",
                relative,
                path.display(),
                error
            )
        })
    }

    fn load_expected() -> Value {
        serde_json::from_str(&read_fixture("parity/kodik/expected.json"))
            .expect("parity/kodik/expected.json должен быть валидным JSON")
    }

    #[test]
    fn parse_candidates_fixtures_match_shared_golden() {
        let expected = load_expected();
        let fixtures = expected["parseCandidates"]
            .as_object()
            .expect("parseCandidates должен быть объектом");
        assert_eq!(fixtures.len(), 3, "ожидались 3 Kodik-фикстуры поиска");

        for (name, want) in fixtures {
            let body = read_fixture(&format!("sources/kodik/{name}"));
            let parsed: Value =
                serde_json::from_str(&parse_candidates_json(&body)).expect("валидный JSON");
            assert_eq!(&parsed, want, "{name}: parse_candidates_json");

            let typed = parse_candidates(&body);
            assert_eq!(
                typed.len(),
                want.as_array().expect("массив кандидатов").len(),
                "{name}: количество кандидатов"
            );

            let results = serde_json::from_str::<Value>(&body)
                .expect("валидный JSON фикстуры")["results"]
                .clone();
            let from_items: Value =
                serde_json::from_str(&parse_candidates_from_items_json(&results.to_string()))
                    .expect("валидный JSON");
            assert_eq!(&from_items, want, "{name}: parse_candidates_from_items_json");
        }
    }

    #[test]
    fn normalize_helpers_match_shared_golden() {
        let expected = load_expected();
        let titles = expected["normalizeTitle"]
            .as_array()
            .expect("normalizeTitle должен быть массивом");
        assert!(!titles.is_empty());
        for case in titles {
            let raw = case["raw"].as_str().expect("raw");
            let want = case["expected"].as_str().expect("expected");
            assert_eq!(normalize_title(raw), want, "normalize_title({raw:?})");
        }

        let imdbs = expected["normalizeImdb"]
            .as_array()
            .expect("normalizeImdb должен быть массивом");
        assert!(!imdbs.is_empty());
        for case in imdbs {
            let raw = case["raw"].as_str();
            let want = case["expected"].as_str();
            assert_eq!(
                normalize_imdb(raw).as_deref(),
                want,
                "normalize_imdb({raw:?})"
            );
        }
    }

    #[test]
    fn rank_and_accepted_fixtures_match_shared_golden() {
        let expected = load_expected();
        let requests: Value =
            serde_json::from_str(&read_fixture("parity/kodik/rank_requests.json"))
                .expect("rank_requests.json должен быть валидным JSON");
        let cases = requests["cases"].as_array().expect("cases массив");
        assert!(!cases.is_empty());

        let parse_golden = expected["parseCandidates"]
            .as_object()
            .expect("parseCandidates объект");
        let rank_golden = expected["rankCases"]
            .as_object()
            .expect("rankCases объект");
        assert_eq!(cases.len(), rank_golden.len(), "количество rank-кейсов");

        for case in cases {
            let id = case["id"].as_str().expect("id");
            let fixture = case["fixture"].as_str().expect("fixture");
            let body = read_fixture(fixture);
            let fixture_name = fixture.rsplit('/').next().expect("имя фикстуры");
            let parsed_golden = parse_golden
                .get(fixture_name)
                .unwrap_or_else(|| panic!("{id}: нет parseCandidates для {fixture_name}"));
            let by_index: HashMap<u64, Value> = parsed_golden
                .as_array()
                .expect("массив кандидатов")
                .iter()
                .map(|candidate| {
                    (
                        candidate["sourceIndex"].as_u64().expect("sourceIndex"),
                        candidate.clone(),
                    )
                })
                .collect();

            let candidates_json = parse_candidates_json(&body);
            let request_json = case["request"].to_string();
            let want = rank_golden
                .get(id)
                .unwrap_or_else(|| panic!("rankCases не содержит {id}"));

            let expected_from_indexes = |key: &str| -> Value {
                let indexes = want[key]
                    .as_array()
                    .unwrap_or_else(|| panic!("{id}: {key} должен быть массивом"));
                Value::Array(
                    indexes
                        .iter()
                        .map(|index| {
                            let source_index = index.as_u64().expect("sourceIndex");
                            by_index
                                .get(&source_index)
                                .unwrap_or_else(|| {
                                    panic!("{id}: неизвестный sourceIndex {source_index}")
                                })
                                .clone()
                        })
                        .collect(),
                )
            };

            let accepted_json = match case.get("origin").and_then(Value::as_str) {
                Some(origin) => {
                    accepted_candidates_json(&request_json, &candidates_json, origin)
                }
                None => accepted_candidates(&request_json, &candidates_json),
            };
            let accepted: Value =
                serde_json::from_str(&accepted_json).expect("accepted candidates JSON");
            assert_eq!(
                accepted,
                expected_from_indexes("acceptedSourceIndexes"),
                "{id}: accepted"
            );

            let ranked_json = rank(&request_json, &candidates_json);
            let ranked: Value =
                serde_json::from_str(&ranked_json).expect("ranked candidates JSON");
            assert_eq!(ranked, expected_from_indexes("rankSourceIndexes"), "{id}: rank");
            assert_eq!(
                rank_json(&request_json, &candidates_json),
                ranked_json,
                "{id}: rank_json alias"
            );
        }
    }

    #[test]
    fn broken_and_empty_inputs_are_safe() {
        let expected = load_expected();
        let edge = &expected["edgeCases"];

        let expired = read_fixture(
            edge["expiredResponse"]["fixture"]
                .as_str()
                .expect("expired fixture"),
        );
        assert!(parse_candidates(&expired).is_empty());
        assert_eq!(parse_candidates_json(&expired), "[]");

        for key in ["malformedJson", "emptyString", "resultsNull"] {
            let input = edge[key]["input"].as_str().expect("input");
            assert!(parse_candidates(input).is_empty(), "{key}");
            assert_eq!(parse_candidates_json(input), "[]", "{key}");
            assert_eq!(parse_candidates_from_items_json(input), "[]", "{key}");
        }

        assert!(parse_candidates(r#"{"results":{}}"#).is_empty());
        assert!(parse_candidates("[]").is_empty());
        assert!(accepted_candidates_typed("not json", "not json").is_empty());
        assert!(rank_typed("", "").is_empty());
        assert_eq!(rank("{}", "[]"), "[]");
        assert_eq!(normalize_title("???"), "");
        assert_eq!(normalize_imdb(None), None);
        assert_eq!(normalize_imdb(Some("not-numeric")), None);
    }
}

#![allow(dead_code)]

//! Pure parsing/merging helpers for direct playback sources.
//!
//! Mirrors the pure parts of `DdbbStreamResolver.kt` plus `DdbbEpisodeTrack`:
//! cross-source catalog merging, translation attribution, HLS master-playlist
//! ladders and turbo config ladders. Network access, turbo native decoders and
//! all session caches stay in Kotlin; every function here accepts already
//! fetched text and never panics on untrusted input.
//!
//! JSON surfaces use the exact Kotlin camelCase shape:
//!
//! ```json
//! {
//!   "sourceName": "Turbo",
//!   "url": "https://cdn/...",
//!   "headers": {"Referer": "https://..."},
//!   "qualities": {"1080p": "https://..."},
//!   "voiceRows": [["Дубляж", "https://..."]],
//!   "tracks": [{
//!     "dubId": "turbo|dublyazh",
//!     "dubTitle": "Дубляж",
//!     "seasonNumber": 1,
//!     "episodeNumber": 1,
//!     "title": null,
//!     "playerUrl": "https://...",
//!     "audioTrackIndex": null
//!   }],
//!   "ladders": {"https://...": {"1080p": "https://..."}},
//!   "headersByUrl": {"https://...": {"Referer": "https://..."}}
//! }
//! ```

use indexmap::IndexMap;
use once_cell::sync::Lazy;
use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashSet;

/// One playable entry of a turbo/collaps serial config.
///
/// Field order and nullability mirror `DdbbEpisodeTrack` in
/// `MoviePlaybackModels.kt`: `title` and `audioTrackIndex` are optional and are
/// serialized as `null` when absent.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EpisodeTrack {
    pub dub_id: String,
    pub dub_title: String,
    pub season_number: i32,
    pub episode_number: i32,
    pub title: Option<String>,
    pub player_url: String,
    #[serde(default)]
    pub audio_track_index: Option<i32>,
}

/// One direct source's parse result, before the cross-source merge.
///
/// Maps are insertion-ordered because the Kotlin merge uses `LinkedHashMap`
/// (`putIfAbsent`) and both the picker and the quality menu depend on that
/// order. `voice_rows` serializes as an array of `[title, url]` pairs.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceParse {
    pub source_name: String,
    pub url: String,
    #[serde(default)]
    pub headers: IndexMap<String, String>,
    #[serde(default)]
    pub qualities: IndexMap<String, String>,
    #[serde(default)]
    pub voice_rows: Vec<(String, String)>,
    #[serde(default)]
    pub tracks: Vec<EpisodeTrack>,
    #[serde(default)]
    pub ladders: IndexMap<String, IndexMap<String, String>>,
    #[serde(default)]
    pub headers_by_url: IndexMap<String, IndexMap<String, String>>,
}

impl SourceParse {
    /// `SourceParse("none", "", emptyMap(), emptyMap())` from Kotlin.
    fn none() -> Self {
        Self {
            source_name: "none".to_string(),
            url: String::new(),
            headers: IndexMap::new(),
            qualities: IndexMap::new(),
            voice_rows: Vec::new(),
            tracks: Vec::new(),
            ladders: IndexMap::new(),
            headers_by_url: IndexMap::new(),
        }
    }
}

/// Best-first rung order used by `bestOfLadder` (`directLadderPreference`).
const LADDER_PREFERENCE: [&str; 6] = ["2160p", "1080p", "720p", "480p", "360p", "240p"];

static TURBO_FILE_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"\[([^\[\],]+)\]((?:https?:)(?:\\/|[^,"])+)"#).expect("valid turbo file regex")
});
static TURBO_LABEL_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)^(Auto|[0-9]{3,4}[pi])$").expect("valid turbo label regex"));
static HLS_RESOLUTION_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)RESOLUTION=[0-9]+x([0-9]+)").expect("valid HLS resolution regex"));
static HLS_BANDWIDTH_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)BANDWIDTH=([0-9]+)").expect("valid HLS bandwidth regex"));
static EPISODE_S_E_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)^S([0-9]{1,2})E([0-9]{1,3})").expect("valid S/E regex"));
static EPISODE_X_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)^([0-9]{1,2})x([0-9]{1,3})").expect("valid 1x02 regex"));
static DUB_LANG_PREFIX_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"^[\[(]\s*[A-Za-z]{2,3}\s*[\])]\s*").expect("valid dub prefix regex"));

/// Playback priority across direct sources: turbo's multi-dub catalog first,
/// then the webmaster API trio, then ddbb's single-stream embeds.
pub fn source_rank(source_name: &str) -> i32 {
    if source_name.eq_ignore_ascii_case("turbo") {
        0
    } else if source_name.eq_ignore_ascii_case("hdrezka") {
        1
    } else if source_name.eq_ignore_ascii_case("videocdn") {
        2
    } else if source_name.eq_ignore_ascii_case("collaps") {
        3
    } else if source_name.eq_ignore_ascii_case("voidboost") {
        4
    } else {
        5
    }
}

fn parses_from_json(parses_json: &str) -> Vec<SourceParse> {
    serde_json::from_str(parses_json).unwrap_or_default()
}

fn to_json<T: Serialize>(value: &T, fallback: &str) -> String {
    serde_json::to_string(value).unwrap_or_else(|_| fallback.to_string())
}

/// Appends `url` to `urls` unless an equal url was already seen. Kotlin
/// `buildSet` preserves first-insertion order, so a `HashSet` is used only for
/// membership while the `Vec` carries the order.
fn push_unique_url<'a>(urls: &mut Vec<&'a str>, seen: &mut HashSet<&'a str>, url: &'a str) {
    if seen.insert(url) {
        urls.push(url);
    }
}

/// Unions a JSON array of camelCase `SourceParse` values into one catalog.
///
/// Lexicographic mirror of `mergeSourceParses`:
/// - no entries → `SourceParse("none", "", {}, {})`;
/// - one entry → that entry unchanged;
/// - otherwise the FIRST entry (the priority winner) keeps its
///   `sourceName`/`url`/`headers`/`qualities`;
/// - tracks are de-duplicated by `(dubId, seasonNumber, episodeNumber)`,
///   ladders by url, voice rows by title, all first-wins;
/// - `headersByUrl` indexes every url a parse can serve, first headers win.
///
/// Insertion order is preserved everywhere. Invalid JSON yields the `none`
/// source rather than a panic.
pub fn merge_source_parses(parses_json: &str) -> String {
    let parses = parses_from_json(parses_json);
    let Some(winner) = parses.first() else {
        return to_json(&SourceParse::none(), "{}");
    };
    if parses.len() == 1 {
        return to_json(winner, "{}");
    }

    let mut tracks: IndexMap<(String, i32, i32), EpisodeTrack> = IndexMap::new();
    let mut ladders: IndexMap<String, IndexMap<String, String>> = IndexMap::new();
    let mut voice_rows: IndexMap<String, String> = IndexMap::new();
    let mut headers_by_url: IndexMap<String, IndexMap<String, String>> = IndexMap::new();

    for parse in &parses {
        for track in &parse.tracks {
            let key = (
                track.dub_id.clone(),
                track.season_number,
                track.episode_number,
            );
            tracks.entry(key).or_insert_with(|| track.clone());
        }
        for (url, ladder) in &parse.ladders {
            ladders
                .entry(url.clone())
                .or_insert_with(|| ladder.clone());
        }
        for (title, url) in &parse.voice_rows {
            voice_rows
                .entry(title.clone())
                .or_insert_with(|| url.clone());
        }

        // Same traversal order as Kotlin's `buildSet`: source url, quality
        // values, voice-row urls, track urls, ladder keys, then ladder values.
        let mut seen: HashSet<&str> = HashSet::new();
        let mut urls: Vec<&str> = Vec::new();
        push_unique_url(&mut urls, &mut seen, parse.url.as_str());
        for url in parse.qualities.values() {
            push_unique_url(&mut urls, &mut seen, url.as_str());
        }
        for (_, url) in &parse.voice_rows {
            push_unique_url(&mut urls, &mut seen, url.as_str());
        }
        for track in &parse.tracks {
            push_unique_url(&mut urls, &mut seen, track.player_url.as_str());
        }
        for url in parse.ladders.keys() {
            push_unique_url(&mut urls, &mut seen, url.as_str());
        }
        for ladder in parse.ladders.values() {
            for url in ladder.values() {
                push_unique_url(&mut urls, &mut seen, url.as_str());
            }
        }
        for url in urls {
            // Kotlin `isNotBlank`: whitespace-only urls are not indexed, but the
            // original (untrimmed) url is kept as the key.
            if !url.trim().is_empty() {
                headers_by_url
                    .entry(url.to_string())
                    .or_insert_with(|| parse.headers.clone());
            }
        }
    }

    let merged = SourceParse {
        source_name: winner.source_name.clone(),
        url: winner.url.clone(),
        headers: winner.headers.clone(),
        qualities: winner.qualities.clone(),
        voice_rows: voice_rows.into_iter().collect(),
        tracks: tracks.into_iter().map(|(_, track)| track).collect(),
        ladders,
        headers_by_url,
    };
    to_json(&merged, "{}")
}

/// Alias for [`merge_source_parses`] used by JSON-oriented callers.
pub fn merged_json(parses_json: &str) -> String {
    merge_source_parses(parses_json)
}

/// Maps each voice-row title to the first parse that contributed it.
///
/// Mirrors `translationSources`: the returned JSON object preserves row order
/// and lets the picker label every dub with its actual provider.
pub fn translation_sources(parses_json: &str) -> String {
    let mut sources: IndexMap<String, String> = IndexMap::new();
    for parse in parses_from_json(parses_json) {
        for (title, _) in &parse.voice_rows {
            sources
                .entry(title.clone())
                .or_insert_with(|| parse.source_name.clone());
        }
    }
    to_json(&sources, "{}")
}

/// Alias for [`translation_sources`] used by JSON-oriented callers.
pub fn translation_sources_json(parses_json: &str) -> String {
    translation_sources(parses_json)
}

fn starts_with_ignore_ascii_case(value: &str, prefix: &str) -> bool {
    value
        .get(..prefix.len())
        .map(|head| head.eq_ignore_ascii_case(prefix))
        .unwrap_or(false)
}

fn quality_height(quality: &str) -> i32 {
    quality
        .strip_suffix('p')
        .unwrap_or(quality)
        .parse::<i32>()
        .unwrap_or(0)
}

/// Parses an HLS master playlist into concrete `(<height>p, url)` rungs.
///
/// Mirrors `parseHlsVariantLadder`:
/// - `#EXT-X-STREAM-INF` is matched case-insensitively, `RESOLUTION` height
///   below 144 is skipped and `BANDWIDTH` defaults to 0;
/// - the uri is the first following non-blank, non-`#` line;
/// - `http…` uris are returned verbatim, everything else is resolved against
///   `master_url` like `java.net.URI(masterUrl).resolve(uri)`;
/// - one rung per height, the highest bandwidth wins (`>=` replaces equal);
/// - the result is sorted by numeric height descending.
pub fn parse_hls_variant_ladder(body: &str, master_url: &str) -> Vec<(String, String)> {
    let lines: Vec<&str> = body.split(['\n', '\r']).map(str::trim).collect();
    let mut best: IndexMap<String, (String, i64)> = IndexMap::new();

    for (index, line) in lines.iter().enumerate() {
        if !starts_with_ignore_ascii_case(line, "#EXT-X-STREAM-INF") {
            continue;
        }
        let Some(height) = HLS_RESOLUTION_RE
            .captures(line)
            .and_then(|caps| caps.get(1))
            .and_then(|height| height.as_str().parse::<i32>().ok())
        else {
            continue;
        };
        if height < 144 {
            continue;
        }
        let bandwidth = HLS_BANDWIDTH_RE
            .captures(line)
            .and_then(|caps| caps.get(1))
            .and_then(|bandwidth| bandwidth.as_str().parse::<i64>().ok())
            .unwrap_or(0);
        let Some(uri) = lines[index + 1..]
            .iter()
            .find(|line| !line.is_empty() && !line.starts_with('#'))
        else {
            continue;
        };
        let absolute = resolve_hls_uri(master_url, uri);
        let quality = format!("{height}p");
        match best.get(&quality) {
            Some((_, previous)) if bandwidth < *previous => {}
            _ => {
                // IndexMap::insert keeps the original slot on replacement,
                // matching LinkedHashMap, though the final list is sorted.
                best.insert(quality, (absolute, bandwidth));
            }
        }
    }

    let mut ladder: Vec<(String, String)> = best
        .into_iter()
        .map(|(quality, (url, _))| (quality, url))
        .collect();
    ladder.sort_by_key(|(quality, _)| std::cmp::Reverse(quality_height(quality)));
    ladder
}

/// JSON form of [`parse_hls_variant_ladder`]: `[[quality, url], ...]`.
pub fn hls_ladder_json(body: &str, master_url: &str) -> String {
    to_json(&parse_hls_variant_ladder(body, master_url), "[]")
}

/// Parses turbo's `file` field into `(quality, url)` pairs.
///
/// Mirrors `parseLadder`: labels must match `Auto`/`NNNp`/`NNNi`, urls must
/// start with lowercase `http`, be at least 20 chars and pass the strict URI
/// check; the first occurrence of a label wins. Callers must unescape `\/`
/// before calling (the Kotlin call sites do the same).
pub fn parse_ladder(file_field: &str) -> Vec<(String, String)> {
    let mut out: IndexMap<String, String> = IndexMap::new();
    for caps in TURBO_FILE_RE.captures_iter(file_field) {
        let label = caps.get(1).map(|value| value.as_str()).unwrap_or("").trim();
        if !TURBO_LABEL_RE.is_match(label) {
            continue;
        }
        let url = caps.get(2).map(|value| value.as_str()).unwrap_or("").trim();
        if !url.starts_with("http") || url.chars().count() < 20 {
            continue;
        }
        if !is_valid_stream_url(url) {
            continue;
        }
        out.entry(label.to_string()).or_insert_with(|| url.to_string());
    }
    out.into_iter().collect()
}

/// JSON form of [`parse_ladder`]: `[[quality, url], ...]`.
pub fn ladder_json(file_field: &str) -> String {
    to_json(&parse_ladder(file_field), "[]")
}

/// Kotlin `isValidStreamUrl`: no replacement characters, printable ASCII only,
/// and a parseable URI. `java.net.URI` rejects spaces, backslashes and other
/// punctuation that a permissive URL parser may percent-encode, so those are
/// checked explicitly.
fn is_valid_stream_url(url: &str) -> bool {
    if url.contains('\u{FFFD}') {
        return false;
    }
    if url.chars().any(|character| !(32..=126).contains(&(character as u32))) {
        return false;
    }
    if has_forbidden_uri_chars(url)
        || url
            .chars()
            .any(|character| matches!(character, '"' | '<' | '>' | '\\' | '^' | '`' | '{' | '|' | '}'))
        || has_brackets_outside_authority(url)
        || url.matches('#').count() > 1
        || !has_balanced_brackets(url)
    {
        return false;
    }
    // `parseLadder` only lets `http…` strings through, so the scheme and a
    // non-empty scheme-specific part are the remaining structural checks.
    match split_scheme(url) {
        Some((_, rest)) => !rest.is_empty(),
        None => false,
    }
}

/// `[`/`]` are legal only inside the authority (IPv6 literals), as in
/// `java.net.URI`.
fn has_brackets_outside_authority(url: &str) -> bool {
    let Some(colon) = url.find(':') else {
        return url.contains('[') || url.contains(']');
    };
    let rest = &url[colon + 1..];
    let Some(after_slashes) = rest.strip_prefix("//") else {
        return rest.contains('[') || rest.contains(']');
    };
    let authority_end = after_slashes
        .find(['/', '?', '#'])
        .unwrap_or(after_slashes.len());
    let tail = &after_slashes[authority_end..];
    tail.contains('[') || tail.contains(']')
}

/// One well-formed `[...]` pair at most, matching Java's IPv6-literal rule.
fn has_balanced_brackets(value: &str) -> bool {
    let mut open = false;
    let mut closed = false;
    for character in value.chars() {
        match character {
            '[' if !open && !closed => open = true,
            ']' if open => closed = true,
            '[' | ']' => return false,
            _ => {}
        }
    }
    open == closed
}

/// `(quality, url)` of a ladder's best rung per [`LADDER_PREFERENCE`].
///
/// Accepts either a JSON object (`{"1080p": "https://..."}`) or the
/// `[[quality, url], ...]` array emitted by [`ladder_json`]. Unknown qualities
/// rank last but keep insertion order, matching Kotlin `minByOrNull`. Returns
/// `"quality|url"` or `None` for empty/invalid input.
pub fn best_of_ladder(ladder_json: &str) -> Option<String> {
    let value: Value = serde_json::from_str(ladder_json).ok()?;
    let entries: Vec<(&str, &str)> = if let Some(object) = value.as_object() {
        object
            .iter()
            .filter_map(|(quality, url)| url.as_str().map(|url| (quality.as_str(), url)))
            .collect()
    } else {
        let array = value.as_array()?;
        array
            .iter()
            .filter_map(|pair| {
                let pair = pair.as_array()?;
                if pair.len() != 2 {
                    return None;
                }
                Some((pair[0].as_str()?, pair[1].as_str()?))
            })
            .collect()
    };

    let mut best: Option<(&str, &str, usize)> = None;
    for (quality, url) in entries {
        let rank = LADDER_PREFERENCE
            .iter()
            .position(|preferred| *preferred == quality)
            .unwrap_or(usize::MAX);
        if best.is_none_or(|(_, _, best_rank)| rank < best_rank) {
            best = Some((quality, url, rank));
        }
    }
    best.map(|(quality, url, _)| format!("{quality}|{url}"))
}

/// `S05E07` / `5x07` prefix of a label → `(season, episode)`; `None` otherwise.
pub fn parse_episode_numbers(label: Option<&str>) -> Option<(i32, i32)> {
    let text = label?.trim();
    if text.is_empty() {
        return None;
    }
    if let Some(caps) = EPISODE_S_E_RE.captures(text) {
        let season = caps.get(1)?.as_str().parse::<i32>().ok()?;
        let episode = caps.get(2)?.as_str().parse::<i32>().ok()?;
        return Some((season, episode));
    }
    if let Some(caps) = EPISODE_X_RE.captures(text) {
        let season = caps.get(1)?.as_str().parse::<i32>().ok()?;
        let episode = caps.get(2)?.as_str().parse::<i32>().ok()?;
        return Some((season, episode));
    }
    None
}

/// `"S05E07 - Blood and Bone"` → `"Blood and Bone"`.
///
/// Uses the first `-` anywhere in the label; a missing or empty suffix is
/// `None`.
pub fn episode_name_from_label(label: &str) -> Option<String> {
    let index = label.find('-')?;
    let name = label[index + 1..].trim();
    if name.is_empty() {
        None
    } else {
        Some(name.to_string())
    }
}

// --- Dub label cleanup ------------------------------------------------------

/// `kindKey -> display label` from `DUB_KIND_LABELS`.
fn canonical_kind_key(upper: &str) -> Option<&'static str> {
    match upper {
        "MVO" => Some("MVO"),
        "VO" => Some("VO"),
        "DUB" => Some("DUB"),
        "DVO" => Some("DVO"),
        "SUB" => Some("SUB"),
        "SUBTITLES" => Some("SUBTITLES"),
        _ => None,
    }
}

fn kind_label(key: &str) -> &'static str {
    match key {
        "MVO" => "озвучка",
        "VO" => "закадровая",
        "DUB" => "дубляж",
        "DVO" => "двухголосая",
        "SUB" | "SUBTITLES" => "субтитры",
        _ => "",
    }
}

/// Kind suffix appended in parentheses, `None` for MVO.
fn kind_suffix(key: &str) -> Option<&'static str> {
    match key {
        "VO" => Some("закадровая"),
        "DUB" => Some("дубляж"),
        "DVO" => Some("двухголосая"),
        "SUB" | "SUBTITLES" => Some("субтитры"),
        _ => None,
    }
}

fn uppercase_first(value: &str) -> String {
    let mut chars = value.chars();
    match chars.next() {
        Some(first) => first.to_uppercase().chain(chars).collect(),
        None => String::new(),
    }
}

/// `"(RU) DVO | Кубик в Кубе | Kubik³"` → `"Кубик в Кубе (двухголосая)"`.
///
/// Strips quote padding, one `(RU)`/`[EN]`-style language tag and provider
/// jargon; unknown formats pass through trimmed.
pub fn clean_ddbb_dub_title(raw: &str) -> String {
    let text = raw
        .trim()
        .trim_matches(|character| character == '"' || character == '\'')
        .trim();
    if text.is_empty() {
        return String::new();
    }
    let stripped = DUB_LANG_PREFIX_RE.replace(text, "");
    let text = stripped.as_ref();

    let parts: Vec<&str> = text
        .split(['|', '/', '•'])
        .map(str::trim)
        .filter(|part| !part.is_empty())
        .collect();

    let mut kind_key: Option<&'static str> = None;
    let mut studio: Option<&str> = None;
    for part in &parts {
        let upper = part.to_uppercase();
        if kind_key.is_none() {
            if let Some(key) = canonical_kind_key(&upper) {
                kind_key = Some(key);
                continue;
            }
        }
        if studio.is_none() && canonical_kind_key(&upper).is_none() {
            studio = Some(part);
            break;
        }
    }

    match (studio, kind_key) {
        (Some(studio), Some(key)) => match kind_suffix(key) {
            Some(suffix) => format!("{studio} ({suffix})"),
            None => studio.to_string(),
        },
        (Some(studio), None) => studio.to_string(),
        (None, Some(key)) => uppercase_first(kind_label(key)),
        (None, None) => parts
            .first()
            .map(|part| (*part).to_string())
            .unwrap_or_else(|| text.to_string()),
    }
}

// --- java.net.URI.resolve port ---------------------------------------------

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

/// `scheme ":" rest`, with the RFC 3986 scheme grammar.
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

/// `java.net.URI.normalize` for merged paths: dot and empty segments are
/// removed, a leading `..` that cannot be popped is kept, and a
/// directory-looking path keeps its trailing slash.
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
/// manifests use. Absolute-path references are kept verbatim; merged paths are
/// normalized like the JDK.
fn resolve_reference(base: &BaseUri, reference: &str) -> Option<String> {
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
        normalize_merged_path(&merge_paths(base, ""))
    } else if reference_path.starts_with('/') {
        reference_path.to_string()
    } else {
        normalize_merged_path(&merge_paths(base, reference_path))
    };

    Some(compose_uri(base, &path, reference_query, fragment))
}

/// Resolves one HLS variant uri. `http…` uris are returned verbatim (signed
/// queries must not be rewritten); other absolute uris are also untouched,
/// protocol-relative uris inherit the master scheme, and relative uris are
/// joined to the master URL. An unparsable master URL leaves the uri as-is.
fn resolve_hls_uri(master_url: &str, uri: &str) -> String {
    if starts_with_ignore_ascii_case(uri, "http") || split_scheme(uri).is_some() {
        return uri.to_string();
    }
    let Some(base) = parse_base_uri(master_url) else {
        return uri.to_string();
    };
    if uri.starts_with("//") {
        return format!("{}:{}", base.scheme, uri);
    }
    resolve_reference(&base, uri).unwrap_or_else(|| uri.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn merge_value(parses: Value) -> Value {
        serde_json::from_str(&merge_source_parses(&parses.to_string())).expect("merged json")
    }

    fn track(
        dub_id: &str,
        dub_title: &str,
        season: i32,
        episode: i32,
        title: Option<&str>,
        player_url: &str,
        audio_track_index: Option<i32>,
    ) -> Value {
        json!({
            "dubId": dub_id,
            "dubTitle": dub_title,
            "seasonNumber": season,
            "episodeNumber": episode,
            "title": title,
            "playerUrl": player_url,
            "audioTrackIndex": audio_track_index
        })
    }

    #[allow(clippy::too_many_arguments)]
    fn parse(
        name: &str,
        url: &str,
        headers: Value,
        qualities: Value,
        voice_rows: Value,
        tracks: Value,
        ladders: Value,
        headers_by_url: Value,
    ) -> Value {
        json!({
            "sourceName": name,
            "url": url,
            "headers": headers,
            "qualities": qualities,
            "voiceRows": voice_rows,
            "tracks": tracks,
            "ladders": ladders,
            "headersByUrl": headers_by_url
        })
    }

    #[test]
    fn source_rank_orders_turbo_then_webmaster_trio_then_rest() {
        let mut names = ["Veoveo", "Voidboost", "Collaps", "Alloha", "VideoCDN", "Turbo"];
        names.sort_by_key(|name| source_rank(name));
        assert_eq!(
            names,
            ["Turbo", "VideoCDN", "Collaps", "Voidboost", "Veoveo", "Alloha"]
        );
        assert_eq!(source_rank("HDRezka"), 1);
        assert_eq!(source_rank("unknown"), 5);
    }

    #[test]
    fn source_rank_is_case_insensitive() {
        assert_eq!(source_rank("TURBO"), 0);
        assert_eq!(source_rank("HdRezka"), 1);
        assert_eq!(source_rank("VIDEOCDN"), 2);
        assert_eq!(source_rank("Collaps"), 3);
        assert_eq!(source_rank("VoidBoost"), 4);
        assert_eq!(source_rank(""), 5);
    }

    #[test]
    fn merge_empty_returns_none_source() {
        assert_eq!(
            merge_value(json!([])),
            json!({
                "sourceName": "none",
                "url": "",
                "headers": {},
                "qualities": {},
                "voiceRows": [],
                "tracks": [],
                "ladders": {},
                "headersByUrl": {}
            })
        );
    }

    #[test]
    fn merge_invalid_json_returns_none_source_without_panicking() {
        for input in ["", "not json", "{}", "null", "[{\"url\":1}]"] {
            let merged: Value =
                serde_json::from_str(&merge_source_parses(input)).expect("always valid json");
            assert_eq!(merged["sourceName"], "none");
            assert_eq!(merged["url"], "");
        }
    }

    #[test]
    fn merge_single_returns_it_verbatim_and_defaults_missing_optionals() {
        let input = json!([{
            "sourceName": "Turbo",
            "url": "https://t/a.mp4",
            "headers": {"Referer": "https://t/"},
            "qualities": {"1080p": "https://t/a.mp4"}
        }]);
        let merged = merge_value(input);
        assert_eq!(merged["sourceName"], "Turbo");
        assert_eq!(merged["voiceRows"], json!([]));
        assert_eq!(merged["tracks"], json!([]));
        assert_eq!(merged["ladders"], json!({}));
        assert_eq!(merged["headersByUrl"], json!({}));
    }

    #[test]
    fn merge_keeps_winner_stream_and_unions_dub_rows_winner_first() {
        let turbo = parse(
            "Turbo",
            "https://t/a1080.mp4",
            json!({"Referer": "https://t/"}),
            json!({"1080p": "https://t/a1080.mp4"}),
            json!([["Дубляж", "https://t/a1080.mp4"], ["МVO", "https://t/b.mp4"]]),
            json!([]),
            json!({}),
            json!({}),
        );
        let videocdn = parse(
            "VideoCDN",
            "https://v/x1080.mp4",
            json!({"User-Agent": "UA"}),
            json!({"1080p": "https://v/x1080.mp4"}),
            json!([["Дубляж", "https://v/x1080.mp4"], ["Original", "https://v/o.mp4"]]),
            json!([]),
            json!({}),
            json!({}),
        );

        let merged = merge_value(json!([turbo, videocdn]));
        assert_eq!(merged["url"], "https://t/a1080.mp4");
        assert_eq!(merged["sourceName"], "Turbo");
        assert_eq!(merged["headers"], json!({"Referer": "https://t/"}));
        assert_eq!(merged["qualities"], json!({"1080p": "https://t/a1080.mp4"}));
        assert_eq!(
            merged["voiceRows"],
            json!([
                ["Дубляж", "https://t/a1080.mp4"],
                ["МVO", "https://t/b.mp4"],
                ["Original", "https://v/o.mp4"]
            ])
        );
    }

    #[test]
    fn merge_unions_episode_tracks_and_dedupes_by_dub_season_episode() {
        let turbo = parse(
            "Turbo",
            "https://t/s1e1.mp4",
            json!({"Referer": "https://t/"}),
            json!({"Auto": "https://t/s1e1.mp4"}),
            json!([]),
            json!([
                track("turbo|dub", "Дубляж", 1, 1, None, "https://t/s1e1.mp4", None),
                track("turbo|dub", "Дубляж", 1, 2, Some("Вторая"), "https://t/s1e2.mp4", None)
            ]),
            json!({"https://t/s1e1.mp4": {"1080p": "https://t/s1e1.mp4"}}),
            json!({}),
        );
        let videocdn = parse(
            "VideoCDN",
            "https://v/s1e1.mp4",
            json!({"User-Agent": "UA"}),
            json!({"Auto": "https://v/s1e1.mp4"}),
            json!([]),
            json!([
                track("videocdn|615", "Netflix", 1, 1, None, "https://v/s1e1.mp4", Some(2)),
                // Same dub+episode as turbo's first row: first (winner) parse wins.
                track("turbo|dub", "Дубляж", 1, 1, None, "https://other/s1e1.mp4", None)
            ]),
            json!({"https://v/s1e1.mp4": {"1080p": "https://v/s1e1.mp4"}}),
            json!({}),
        );

        let merged = merge_value(json!([turbo, videocdn]));
        let tracks = merged["tracks"].as_array().expect("tracks array");
        assert_eq!(tracks.len(), 3);
        assert_eq!(tracks[0]["playerUrl"], "https://t/s1e1.mp4");
        assert_eq!(tracks[1]["playerUrl"], "https://t/s1e2.mp4");
        assert_eq!(tracks[2]["playerUrl"], "https://v/s1e1.mp4");
        assert_eq!(tracks[2]["audioTrackIndex"], 2);
    }

    #[test]
    fn merge_unions_ladders_first_wins_per_url() {
        let turbo = parse(
            "Turbo",
            "https://t/a.mp4",
            json!({}),
            json!({"Auto": "https://t/a.mp4"}),
            json!([]),
            json!([]),
            json!({
                "https://t/a.mp4": {"1080p": "https://t/a1080.mp4"},
                "https://t/b.mp4": {"720p": "https://t/b720.mp4"}
            }),
            json!({}),
        );
        let videocdn = parse(
            "VideoCDN",
            "https://v/x.mp4",
            json!({}),
            json!({"Auto": "https://v/x.mp4"}),
            json!([]),
            json!([]),
            json!({
                // Same key as turbo's ladder: the winner parse keeps its rungs.
                "https://t/a.mp4": {"480p": "https://v/a480.mp4"},
                "https://v/x.mp4": {"1080p": "https://v/x1080.mp4"}
            }),
            json!({}),
        );

        let merged = merge_value(json!([turbo, videocdn]));
        let ladders = merged["ladders"].as_object().expect("ladders object");
        assert_eq!(ladders.len(), 3);
        assert_eq!(
            merged["ladders"]["https://t/a.mp4"],
            json!({"1080p": "https://t/a1080.mp4"})
        );
        assert_eq!(
            merged["ladders"]["https://v/x.mp4"],
            json!({"1080p": "https://v/x1080.mp4"})
        );
    }

    #[test]
    fn merge_indexes_per_source_headers_by_url() {
        let turbo = parse(
            "Turbo",
            "https://t/a.mp4",
            json!({"Referer": "https://t/"}),
            json!({"Auto": "https://t/a.mp4"}),
            json!([]),
            json!([]),
            json!({"https://t/a.mp4": {"1080p": "https://t/a1080.mp4"}}),
            json!({}),
        );
        let videocdn = parse(
            "VideoCDN",
            "https://v/x.mp4",
            json!({"User-Agent": "UA"}),
            json!({"Auto": "https://v/x.mp4"}),
            json!([]),
            json!([]),
            json!({"https://v/x.mp4": {"1080p": "https://v/x1080.mp4"}}),
            json!({}),
        );

        let merged = merge_value(json!([turbo, videocdn]));
        assert_eq!(
            merged["headersByUrl"]["https://t/a.mp4"],
            json!({"Referer": "https://t/"})
        );
        assert_eq!(
            merged["headersByUrl"]["https://v/x.mp4"],
            json!({"User-Agent": "UA"})
        );
        assert_eq!(
            merged["headersByUrl"]["https://t/a1080.mp4"],
            json!({"Referer": "https://t/"})
        );
    }

    #[test]
    fn merge_indexes_headers_for_every_url_kind_in_kotlin_order() {
        let first = parse(
            "Turbo",
            "https://t/default.mp4",
            json!({"X-Source": "first"}),
            json!({"720p": "https://t/quality.mp4"}),
            json!([["Дубляж", "https://t/voice.mp4"]]),
            json!([track("turbo|dub", "Дубляж", 1, 1, None, "https://t/track.mp4", None)]),
            json!({"https://t/ladder-key.mp4": {"1080p": "https://t/ladder-value.mp4"}}),
            json!({}),
        );
        let second = parse(
            "VideoCDN",
            "https://v/default.mp4",
            json!({"X-Source": "second"}),
            json!({"720p": "https://t/quality.mp4"}),
            json!([]),
            json!([]),
            json!({}),
            json!({}),
        );

        let merged = merge_value(json!([first, second]));
        let headers = merged["headersByUrl"].as_object().expect("object");
        let keys: Vec<&str> = headers.keys().map(String::as_str).collect();
        assert_eq!(
            keys,
            [
                "https://t/default.mp4",
                "https://t/quality.mp4",
                "https://t/voice.mp4",
                "https://t/track.mp4",
                "https://t/ladder-key.mp4",
                "https://t/ladder-value.mp4",
                "https://v/default.mp4",
            ]
        );
        // First parse indexed the shared quality url, so its headers win.
        assert_eq!(headers["https://t/quality.mp4"], json!({"X-Source": "first"}));
        assert_eq!(headers["https://v/default.mp4"], json!({"X-Source": "second"}));
    }

    #[test]
    fn merge_skips_blank_urls_in_headers_by_url() {
        let parse = parse(
            "Turbo",
            "   ",
            json!({"Referer": "https://t/"}),
            json!({"Auto": "", "720p": "  "}),
            json!([["Дубляж", "\t"]]),
            json!([track("turbo|dub", "Дубляж", 1, 1, None, "", None)]),
            json!({"": {"1080p": " "}, " https://t/kept.mp4 ": {"1080p": " https://t/kept-value.mp4 "}}),
            json!({}),
        );

        let merged = merge_value(json!([parse, {
            "sourceName": "VideoCDN",
            "url": "https://v/x.mp4",
            "headers": {},
            "qualities": {},
            "voiceRows": [],
            "tracks": [],
            "ladders": {},
            "headersByUrl": {}
        }]));
        let keys: Vec<&str> = merged["headersByUrl"]
            .as_object()
            .expect("object")
            .keys()
            .map(String::as_str)
            .collect();
        // Whitespace-around-a-real-url is not blank and stays untrimmed.
        assert_eq!(
            keys,
            [
                " https://t/kept.mp4 ",
                " https://t/kept-value.mp4 ",
                "https://v/x.mp4"
            ]
        );
    }

    #[test]
    fn merge_preserves_header_insertion_order_in_json() {
        let parse = parse(
            "Turbo",
            "https://t/a.mp4",
            json!({"Referer": "https://t/", "User-Agent": "UA", "Origin": "https://t"}),
            json!({"1080p": "https://t/a1080.mp4", "720p": "https://t/a720.mp4"}),
            json!([]),
            json!([]),
            json!({}),
            json!({}),
        );
        let merged = merge_value(json!([parse, {
            "sourceName": "VideoCDN",
            "url": "https://v/x.mp4",
            "headers": {},
            "qualities": {},
            "voiceRows": [],
            "tracks": [],
            "ladders": {},
            "headersByUrl": {}
        }]));
        let header_keys: Vec<&str> = merged["headers"]
            .as_object()
            .expect("headers object")
            .keys()
            .map(String::as_str)
            .collect();
        assert_eq!(header_keys, ["Referer", "User-Agent", "Origin"]);
        let quality_keys: Vec<&str> = merged["qualities"]
            .as_object()
            .expect("qualities object")
            .keys()
            .map(String::as_str)
            .collect();
        assert_eq!(quality_keys, ["1080p", "720p"]);
    }

    #[test]
    fn merge_output_uses_exact_camel_case_source_parse_keys() {
        let merged = merge_value(json!([parse(
            "Turbo",
            "https://t/a.mp4",
            json!({}),
            json!({"Auto": "https://t/a.mp4"}),
            json!([["Дубляж", "https://t/a.mp4"]]),
            json!([track("turbo|dub", "Дубляж", 1, 1, None, "https://t/a.mp4", None)]),
            json!({}),
            json!({})
        )]));
        let keys: Vec<&str> = merged.as_object().expect("object").keys().map(String::as_str).collect();
        assert_eq!(
            keys,
            [
                "sourceName",
                "url",
                "headers",
                "qualities",
                "voiceRows",
                "tracks",
                "ladders",
                "headersByUrl"
            ]
        );
        let track_keys: Vec<&str> = merged["tracks"][0]
            .as_object()
            .expect("track object")
            .keys()
            .map(String::as_str)
            .collect();
        assert_eq!(
            track_keys,
            [
                "dubId",
                "dubTitle",
                "seasonNumber",
                "episodeNumber",
                "title",
                "playerUrl",
                "audioTrackIndex"
            ]
        );
    }

    #[test]
    fn translation_sources_attributes_each_dub_row_to_its_winning_parse() {
        let turbo = parse(
            "Turbo",
            "https://t/a1080.mp4",
            json!({"Referer": "https://t/"}),
            json!({"Auto": "https://t/a1080.mp4"}),
            json!([["Дубляж", "https://t/a1080.mp4"], ["МVO", "https://t/b.mp4"]]),
            json!([]),
            json!({}),
            json!({}),
        );
        let collaps = parse(
            "Collaps",
            "https://c/m.m3u8",
            json!({"Referer": "https://c/"}),
            json!({"Auto": "https://c/m.m3u8"}),
            json!([["Дубляж", "https://c/m.m3u8"], ["Кубик", "https://c/k.m3u8"]]),
            json!([]),
            json!({}),
            json!({}),
        );

        let sources: Value = serde_json::from_str(&translation_sources(&json!([turbo, collaps]).to_string()))
            .expect("translation sources");
        assert_eq!(sources["Дубляж"], "Turbo");
        assert_eq!(sources["МVO"], "Turbo");
        assert_eq!(sources["Кубик"], "Collaps");
        let keys: Vec<&str> = sources.as_object().expect("object").keys().map(String::as_str).collect();
        assert_eq!(keys, ["Дубляж", "МVO", "Кубик"]);
    }

    #[test]
    fn translation_sources_json_handles_empty_and_invalid_input() {
        assert_eq!(translation_sources_json("[]"), "{}");
        assert_eq!(translation_sources_json("bad json"), "{}");
        assert_eq!(
            translation_sources_json(&json!([{
                "sourceName": "Turbo",
                "url": "u",
                "headers": {},
                "qualities": {},
                "voiceRows": [["Дубляж", "u"], ["Дубляж", "other"]]
            }]).to_string()),
            r#"{"Дубляж":"Turbo"}"#
        );
    }

    #[test]
    fn merge_and_translation_json_aliases_match_canonical_functions() {
        let input = json!([{
            "sourceName": "Turbo",
            "url": "u",
            "headers": {},
            "qualities": {},
            "voiceRows": [["Дубляж", "u"]],
            "tracks": [],
            "ladders": {},
            "headersByUrl": {}
        }])
        .to_string();
        assert_eq!(merged_json(&input), merge_source_parses(&input));
        assert_eq!(
            translation_sources_json(&input),
            translation_sources(&input)
        );
    }

    #[test]
    fn hls_ladder_sorts_by_height_and_resolves_relative_urls() {
        let body = r#"
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=854x480
            480/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1920x1080
            https://cdn.example/1080/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720
            720/index.m3u8
        "#;
        let ladder = parse_hls_variant_ladder(body, "https://cdn.example/path/master.m3u8");
        assert_eq!(
            ladder,
            vec![
                (
                    "1080p".to_string(),
                    "https://cdn.example/1080/index.m3u8".to_string()
                ),
                (
                    "720p".to_string(),
                    "https://cdn.example/path/720/index.m3u8".to_string()
                ),
                (
                    "480p".to_string(),
                    "https://cdn.example/path/480/index.m3u8".to_string()
                ),
            ]
        );
    }

    #[test]
    fn hls_ladder_keeps_best_bandwidth_per_height() {
        let body = "\
            #EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720\n\
            low/720.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=3000,RESOLUTION=1280x720\n\
            high/720.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=2000,RESOLUTION=1280x720\n\
            middle/720.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=3000,RESOLUTION=1280x720\n\
            equal/720.m3u8\n";
        let ladder = parse_hls_variant_ladder(body, "https://cdn.example/master.m3u8");
        // `>=` replaces on equal bandwidth, so the last equal rung wins.
        assert_eq!(
            ladder,
            vec![(
                "720p".to_string(),
                "https://cdn.example/equal/720.m3u8".to_string()
            )]
        );
    }

    #[test]
    fn hls_ladder_skips_low_heights_missing_resolution_and_missing_uri() {
        let body = "\
            #EXT-X-STREAM-INF:BANDWIDTH=100,RESOLUTION=128x100\n\
            tiny.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=200\n\
            no-resolution.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=300,RESOLUTION=426x240\n\
            # comment\n\
            \n\
            240.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=400,RESOLUTION=1920x1080\n";
        let ladder = parse_hls_variant_ladder(body, "https://cdn.example/master.m3u8");
        assert_eq!(
            ladder,
            vec![(
                "240p".to_string(),
                "https://cdn.example/240.m3u8".to_string()
            )]
        );
    }

    #[test]
    fn hls_ladder_handles_absolute_root_and_protocol_relative_uris() {
        let body = "\
            #EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=640x360\n\
            HTTPS://OTHER.EXAMPLE/360.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720\n\
            /root/720.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1920x1080\n\
            //cdn2.example/1080.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=3840x2160\n\
            ../2160.m3u8\n";
        let ladder = parse_hls_variant_ladder(body, "https://cdn.example/path/master.m3u8");
        assert_eq!(
            ladder,
            vec![
                (
                    "2160p".to_string(),
                    "https://cdn.example/2160.m3u8".to_string()
                ),
                (
                    "1080p".to_string(),
                    "https://cdn2.example/1080.m3u8".to_string()
                ),
                (
                    "720p".to_string(),
                    "https://cdn.example/root/720.m3u8".to_string()
                ),
                (
                    "360p".to_string(),
                    "HTTPS://OTHER.EXAMPLE/360.m3u8".to_string()
                ),
            ]
        );
    }

    #[test]
    fn hls_ladder_attributes_are_case_insensitive_and_bandwidth_defaults_to_zero() {
        let body = "\
            #ext-x-stream-inf:resolution=1280x720\n\
            no-bandwidth.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=500,resolution=1920x1080\n\
            ten-eighty.m3u8\n";
        let ladder = parse_hls_variant_ladder(body, "https://cdn.example/master.m3u8");
        assert_eq!(
            ladder,
            vec![
                (
                    "1080p".to_string(),
                    "https://cdn.example/ten-eighty.m3u8".to_string()
                ),
                (
                    "720p".to_string(),
                    "https://cdn.example/no-bandwidth.m3u8".to_string()
                ),
            ]
        );
    }

    #[test]
    fn hls_ladder_empty_and_uri_search_stops_at_first_non_comment_line() {
        assert!(parse_hls_variant_ladder("", "https://cdn.example/m.m3u8").is_empty());
        let body = "\
            #EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720\n\
            720.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=1920x1080\n\
            #EXT-X-STREAM-INF:BANDWIDTH=3,RESOLUTION=640x360\n\
            360.m3u8\n";
        // Kotlin searches ALL following lines: the 1080p entry without its own
        // uri consumes the next entry's uri line.
        let ladder = parse_hls_variant_ladder(body, "https://cdn.example/path/master.m3u8");
        assert_eq!(
            ladder,
            vec![
                (
                    "1080p".to_string(),
                    "https://cdn.example/path/360.m3u8".to_string()
                ),
                (
                    "720p".to_string(),
                    "https://cdn.example/path/720.m3u8".to_string()
                ),
                (
                    "360p".to_string(),
                    "https://cdn.example/path/360.m3u8".to_string()
                ),
            ]
        );
    }

    #[test]
    fn hls_ladder_json_returns_pair_arrays() {
        let body = "\
            #EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720\n\
            720.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1920x1080\n\
            https://cdn.example/1080.m3u8\n";
        let value: Value = serde_json::from_str(&hls_ladder_json(
            body,
            "https://cdn.example/path/master.m3u8",
        ))
        .expect("hls json");
        assert_eq!(
            value,
            json!([
                ["1080p", "https://cdn.example/1080.m3u8"],
                ["720p", "https://cdn.example/path/720.m3u8"]
            ])
        );
    }

    #[test]
    fn parse_ladder_returns_ordered_qualities_and_first_label_wins() {
        let file_field = "[240p]https://cdn.example/stream/a240.mp4,\
            [720p]https://cdn.example/stream/a720.mp4,\
            [Auto]https://cdn.example/stream/a/index.m3u8,\
            [720p]https://cdn.example/stream/other720.mp4";
        assert_eq!(
            parse_ladder(file_field),
            vec![
                (
                    "240p".to_string(),
                    "https://cdn.example/stream/a240.mp4".to_string()
                ),
                (
                    "720p".to_string(),
                    "https://cdn.example/stream/a720.mp4".to_string()
                ),
                (
                    "Auto".to_string(),
                    "https://cdn.example/stream/a/index.m3u8".to_string()
                ),
            ]
        );
    }

    #[test]
    fn parse_ladder_accepts_case_insensitive_labels_and_1080i() {
        let file_field = "[AUTO]https://cdn.example/stream/auto/index.m3u8,\
            [1080i]https://cdn.example/stream/interlaced.mp4,\
            [ 720P ]https://cdn.example/stream/caps.mp4";
        assert_eq!(
            parse_ladder(file_field),
            vec![
                (
                    "AUTO".to_string(),
                    "https://cdn.example/stream/auto/index.m3u8".to_string()
                ),
                (
                    "1080i".to_string(),
                    "https://cdn.example/stream/interlaced.mp4".to_string()
                ),
                (
                    "720P".to_string(),
                    "https://cdn.example/stream/caps.mp4".to_string()
                ),
            ]
        );
    }

    #[test]
    fn parse_ladder_rejects_invalid_labels() {
        let file_field = "[Russian]https://cdn.example/sub/ru.srt,\
            [72p]https://cdn.example/stream/low.mp4,\
            [10800p]https://cdn.example/stream/huge.mp4,\
            [144]https://cdn.example/stream/no-suffix.mp4,\
            [poster]https://cdn.example/poster.jpg";
        assert!(parse_ladder(file_field).is_empty());
    }

    #[test]
    fn parse_ladder_rejects_short_non_http_and_uppercase_scheme_urls() {
        let file_field = "[720p]https://x/a,\
            [480p]ftp://cdn.example/stream/file.mp4,\
            [360p]HTTP://cdn.example/stream/upper.mp4";
        assert!(parse_ladder(file_field).is_empty());
    }

    #[test]
    fn parse_ladder_rejects_illegal_url_charset() {
        let file_field = "[720p]https://cdn.example/a b.mp4,\
            [480p]https://cdn.example/кино.mp4,\
            [360p]https://cdn.example/bad\u{FFFD}.mp4,\
            [240p]https://cdn.example/control\u{1}.mp4";
        assert!(parse_ladder(file_field).is_empty());
    }

    #[test]
    fn parse_ladder_does_not_unescape_escaped_slashes() {
        // Kotlin callers unescape `\/` before parseLadder; the function itself
        // does not, so raw escaped JSON is rejected by the URI check.
        let file_field = r"[720p]https:\/\/cdn.example\/stream\/a.mp4";
        assert!(parse_ladder(file_field).is_empty());
    }

    #[test]
    fn parse_ladder_json_returns_pair_arrays() {
        let value: Value = serde_json::from_str(&ladder_json(
            "[240p]https://cdn.example/a240.mp4,[720p]https://cdn.example/a720.mp4",
        ))
        .expect("ladder json");
        assert_eq!(
            value,
            json!([
                ["240p", "https://cdn.example/a240.mp4"],
                ["720p", "https://cdn.example/a720.mp4"]
            ])
        );
    }

    #[test]
    fn best_of_ladder_prefers_direct_ladder_order() {
        assert_eq!(
            best_of_ladder(r#"{"240p":"https://cdn/240.mp4","1080p":"https://cdn/1080.mp4","Auto":"https://cdn/auto.mp4"}"#),
            Some("1080p|https://cdn/1080.mp4".to_string())
        );
        assert_eq!(
            best_of_ladder(r#"{"720p":"https://cdn/720.mp4","1080p":"https://cdn/1080.mp4"}"#),
            Some("1080p|https://cdn/1080.mp4".to_string())
        );
        assert_eq!(
            best_of_ladder(r#"{"240p":"https://cdn/240.mp4","360p":"https://cdn/360.mp4"}"#),
            Some("360p|https://cdn/360.mp4".to_string())
        );
    }

    #[test]
    fn best_of_ladder_keeps_first_unknown_quality_and_handles_bad_input() {
        assert_eq!(
            best_of_ladder(r#"{"Auto":"https://cdn/auto.mp4","Source":"https://cdn/source.mp4"}"#),
            Some("Auto|https://cdn/auto.mp4".to_string())
        );
        assert_eq!(
            best_of_ladder(r#"{"1440p":"https://cdn/1440.mp4"}"#),
            Some("1440p|https://cdn/1440.mp4".to_string())
        );
        assert_eq!(
            best_of_ladder(r#"{"720p":123,"480p":"https://cdn/480.mp4"}"#),
            Some("480p|https://cdn/480.mp4".to_string())
        );
        assert_eq!(best_of_ladder("{}"), None);
        assert_eq!(best_of_ladder("[]"), None);
        assert_eq!(best_of_ladder("not json"), None);
    }

    #[test]
    fn best_of_ladder_accepts_ladder_json_pair_arrays() {
        assert_eq!(
            best_of_ladder(r#"[["240p","https://cdn/240.mp4"],["1080p","https://cdn/1080.mp4"],["Auto","https://cdn/auto.mp4"]]"#),
            Some("1080p|https://cdn/1080.mp4".to_string())
        );
        assert_eq!(
            best_of_ladder(r#"[["Auto","https://cdn/auto.mp4"],["Source","https://cdn/source.mp4"]]"#),
            Some("Auto|https://cdn/auto.mp4".to_string())
        );
        assert_eq!(best_of_ladder(r#"[["720p"]]"#), None);
        assert_eq!(best_of_ladder("[]"), None);
    }

    #[test]
    fn clean_dub_title_strips_language_and_kind_jargon() {
        assert_eq!(
            clean_ddbb_dub_title("(RU) DVO | Кубик в Кубе | Kubik³"),
            "Кубик в Кубе (двухголосая)"
        );
        assert_eq!(clean_ddbb_dub_title("(RU) MVO | GoShows"), "GoShows");
        assert_eq!(clean_ddbb_dub_title("(RU) DUB"), "Дубляж");
        assert_eq!(
            clean_ddbb_dub_title("(RU) VO | LostFilm"),
            "LostFilm (закадровая)"
        );
        assert_eq!(
            clean_ddbb_dub_title("[EN] SUB | Some Studio"),
            "Some Studio (субтитры)"
        );
    }

    #[test]
    fn clean_dub_title_handles_quotes_empty_and_aliases() {
        assert_eq!(clean_ddbb_dub_title("  \"(EN) VO | LostFilm\"  "), "LostFilm (закадровая)");
        assert_eq!(clean_ddbb_dub_title("'Дубляж'"), "Дубляж");
        assert_eq!(clean_ddbb_dub_title("(RU) subtitles"), "Субтитры");
        assert_eq!(clean_ddbb_dub_title("(RU) MVO"), "Озвучка");
        assert_eq!(clean_ddbb_dub_title(""), "");
        assert_eq!(clean_ddbb_dub_title("   "), "");
        assert_eq!(clean_ddbb_dub_title("|"), "|");
    }

    #[test]
    fn clean_dub_title_keeps_unknown_forms_and_only_first_studio() {
        assert_eq!(
            clean_ddbb_dub_title("(RU) Неизвестная студия"),
            "Неизвестная студия"
        );
        assert_eq!(
            clean_ddbb_dub_title("(RU) DVO | Кубик в Кубе | Kubik³ | Extra"),
            "Кубик в Кубе (двухголосая)"
        );
        assert_eq!(
            clean_ddbb_dub_title("(РУ) DUB"),
            "(РУ) DUB",
            "only ASCII 2-3 letter language tags are stripped"
        );
    }

    #[test]
    fn parse_episode_numbers_handles_s_e_and_1x02_labels() {
        assert_eq!(parse_episode_numbers(Some("S01E02 - Name")), Some((1, 2)));
        assert_eq!(parse_episode_numbers(Some("s5e007")), Some((5, 7)));
        assert_eq!(parse_episode_numbers(Some(" S01E02 ")), Some((1, 2)));
        assert_eq!(parse_episode_numbers(Some("5x07")), Some((5, 7)));
        assert_eq!(parse_episode_numbers(Some("1x2 - foo")), Some((1, 2)));
        assert_eq!(parse_episode_numbers(Some("S1E2")), Some((1, 2)));
    }

    #[test]
    fn parse_episode_numbers_rejects_missing_and_malformed_labels() {
        assert_eq!(parse_episode_numbers(None), None);
        assert_eq!(parse_episode_numbers(Some("")), None);
        assert_eq!(parse_episode_numbers(Some("   ")), None);
        assert_eq!(parse_episode_numbers(Some("Episode 1")), None);
        assert_eq!(parse_episode_numbers(Some("E02S01")), None);
        assert_eq!(parse_episode_numbers(Some("S123E1")), None);
        assert_eq!(parse_episode_numbers(Some("100x1")), None);
        // Kotlin has no end anchor: the 1-3 digit prefix still matches.
        assert_eq!(parse_episode_numbers(Some("S01E1234")), Some((1, 123)));
    }

    #[test]
    fn episode_name_from_label_takes_first_dash_suffix() {
        assert_eq!(
            episode_name_from_label("S05E07 - Blood and Bone"),
            Some("Blood and Bone".to_string())
        );
        assert_eq!(
            episode_name_from_label("S05E07 - A - B"),
            Some("A - B".to_string())
        );
        assert_eq!(
            episode_name_from_label("-Name"),
            Some("Name".to_string())
        );
    }

    #[test]
    fn episode_name_from_label_returns_none_without_a_name() {
        assert_eq!(episode_name_from_label("S05E07"), None);
        assert_eq!(episode_name_from_label("S05E07 - "), None);
        assert_eq!(episode_name_from_label("S05E07 -   "), None);
        assert_eq!(episode_name_from_label("S01E01 – en dash"), None);
    }
}

#[cfg(test)]
mod fixture_tests {
    use super::*;
    use serde_json::Value;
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
        serde_json::from_str(&read_fixture("parity/source_parse/expected.json"))
            .expect("parity/source_parse/expected.json должен быть валидным JSON")
    }

    fn object_keys(value: &Value) -> Vec<&str> {
        value
            .as_object()
            .map(|map| map.keys().map(String::as_str).collect())
            .unwrap_or_default()
    }

    #[test]
    fn merge_fixture_matches_shared_golden() {
        let expected = load_expected();
        let case = &expected["mergePriority"];
        let input = read_fixture(case["input"].as_str().expect("input path"));

        let merged: Value =
            serde_json::from_str(&merge_source_parses(&input)).expect("merged JSON валиден");
        assert_eq!(merged, case["merged"]);
        assert_eq!(
            merged["voiceRows"], case["merged"]["voiceRows"],
            "порядок voiceRows"
        );
        assert_eq!(merged["tracks"], case["merged"]["tracks"], "порядок tracks");
        assert_eq!(
            object_keys(&merged["headers"]),
            object_keys(&case["merged"]["headers"]),
            "порядок headers"
        );
        assert_eq!(
            object_keys(&merged["qualities"]),
            object_keys(&case["merged"]["qualities"]),
            "порядок qualities"
        );
        assert_eq!(
            object_keys(&merged["ladders"]),
            object_keys(&case["merged"]["ladders"]),
            "порядок ladders"
        );
        assert_eq!(
            object_keys(&merged["headersByUrl"]),
            object_keys(&case["merged"]["headersByUrl"]),
            "порядок headersByUrl"
        );

        let sources: Value = serde_json::from_str(&translation_sources(&input))
            .expect("translation sources JSON валиден");
        assert_eq!(sources, case["translationSources"]);
        assert_eq!(
            object_keys(&sources),
            object_keys(&case["translationSources"]),
            "порядок translationSources"
        );
    }

    #[test]
    fn translation_sources_fixture_matches_shared_golden() {
        let expected = load_expected();
        let case = &expected["translationSources"];
        let input = read_fixture(case["input"].as_str().expect("input path"));
        let sources: Value = serde_json::from_str(&translation_sources_json(&input))
            .expect("translation sources JSON валиден");
        assert_eq!(sources, case["expected"]);
        assert_eq!(
            object_keys(&sources),
            object_keys(&case["expected"]),
            "порядок translationSources"
        );
    }

    #[test]
    fn hls_ladder_fixtures_match_shared_golden() {
        let expected = load_expected();
        let cases = expected["hlsLadders"].as_array().expect("hlsLadders массив");
        assert_eq!(cases.len(), 5);
        for case in cases {
            let fixture = case["fixture"].as_str().expect("fixture path");
            let body = read_fixture(fixture);
            let master_url = case["masterUrl"].as_str().expect("masterUrl");

            let ladder_json = hls_ladder_json(&body, master_url);
            let ladder: Value =
                serde_json::from_str(&ladder_json).expect("ladder JSON валиден");
            assert_eq!(ladder, case["ladder"], "{fixture}: hls_ladder_json");

            let pairs = parse_hls_variant_ladder(&body, master_url);
            assert_eq!(
                serde_json::to_value(&pairs).expect("ladder сериализуется"),
                case["ladder"],
                "{fixture}: parse_hls_variant_ladder"
            );

            let best = best_of_ladder(&ladder_json)
                .map(Value::String)
                .unwrap_or(Value::Null);
            assert_eq!(best, case["bestRung"], "{fixture}: best_of_ladder");
        }
    }

    #[test]
    fn turbo_ladder_fixture_matches_shared_golden() {
        let expected = load_expected();
        let case = &expected["turboLadder"];
        let input = read_fixture(case["fixture"].as_str().expect("fixture path"));
        let file_field = input.trim();

        let parsed = parse_ladder(file_field);
        assert_eq!(
            serde_json::to_value(&parsed).expect("ladder сериализуется"),
            case["ladder"]
        );
        let ladder_json = ladder_json(file_field);
        let value: Value = serde_json::from_str(&ladder_json).expect("ladder JSON валиден");
        assert_eq!(value, case["ladder"]);
        let best = best_of_ladder(&ladder_json)
            .map(Value::String)
            .unwrap_or(Value::Null);
        assert_eq!(best, case["bestRung"]);
    }

    #[test]
    fn broken_and_empty_inputs_are_safe_and_match_golden() {
        let expected = load_expected();
        let case = &expected["broken"];
        let broken = read_fixture(case["fixture"].as_str().expect("fixture path"));

        let merged: Value =
            serde_json::from_str(&merge_source_parses(&broken)).expect("merged JSON валиден");
        assert_eq!(merged, case["noneSource"]);
        let merged_empty: Value =
            serde_json::from_str(&merge_source_parses("")).expect("merged JSON валиден");
        assert_eq!(merged_empty, case["noneSource"]);
        let merged_empty_array: Value =
            serde_json::from_str(&merge_source_parses("[]")).expect("merged JSON валиден");
        assert_eq!(merged_empty_array, case["noneSource"]);

        let sources: Value = serde_json::from_str(&translation_sources(&broken))
            .expect("translation sources JSON валиден");
        assert_eq!(sources, case["translationSources"]);
        assert_eq!(translation_sources_json(""), "{}");

        assert!(parse_ladder("").is_empty());
        assert!(parse_ladder(&broken).is_empty());
        let master = "https://cdn.fixture.invalid/hls/master.m3u8";
        assert!(parse_hls_variant_ladder("", master).is_empty());
        assert!(parse_hls_variant_ladder(&broken, master).is_empty());
        assert_eq!(best_of_ladder(""), None);
        assert_eq!(best_of_ladder("[]"), None);
    }
}

//! Pure parsing of arbitrary video-source embed pages.
//!
//! Behavioural port of the turbo/Collaps branches of `DdbbStreamResolver.kt`:
//! [`turbo_blob`] / [`extract_from_embed`] mirror `turboBlob` and
//! `extractFromEmbed`, while [`collaps_embed_parse`] and
//! [`parse_generic_embed`] mirror `collapsEmbedParse` and `parseGenericEmbed`.
//!
//! Network fetches, the turbo decode cache and the cross-source catalog merge
//! stay in Kotlin. Every function here accepts already fetched text, returns
//! `None`/empty collections on malformed input and never panics.
//!
//! The JSON returned by [`collaps_embed_parse`] and [`parse_generic_embed`] is
//! the exact camelCase `SourceParse` shape consumed by `SourceParseNative.kt`:
//!
//! ```json
//! {
//!   "sourceName": "Turbo",
//!   "url": "https://cdn/...",
//!   "headers": {"Referer": "https://...", "User-Agent": "..."},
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
//!   "headersByUrl": {}
//! }
//! ```

use crate::sources::source_parse::{
    clean_ddbb_dub_title, episode_name_from_label, parse_episode_numbers, EpisodeTrack, SourceParse,
};
use crate::sources::webmaster::collaps_parse_json;
use crate::turbo::{extract_turbo_entries, extract_turbo_qualities, TurboEntry};
use indexmap::IndexMap;
use once_cell::sync::Lazy;
use regex::Regex;
use serde::Deserialize;
use std::collections::{HashMap, HashSet};
use url::Url;

/// Browser identity sent alongside every extracted stream URL.
///
/// This is the Chrome/124 string `CustomSourceResolver` (the caller of
/// `parseGenericEmbed`) and `WebmasterStreamSources` use for embed fetches.
pub const USER_AGENT: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

/// Embed-level quality preference used by `collapsEmbedParse` / `parseGenericEmbed`.
///
/// Kotlin's private `qualityPreference` in `DdbbStreamResolver.kt` (not the
/// model's `QUALITY_PREFERENCE_DESC`, which has `1440p` but no `Auto`).
pub const QUALITY_PREFERENCE: &[&str] = &["2160p", "1080p", "720p", "480p", "360p", "240p", "Auto"];

/// Best-first rung order used to pick one URL per dub (`directLadderPreference`).
pub const DIRECT_LADDER_PREFERENCE: &[&str] = &["2160p", "1080p", "720p", "480p", "360p", "240p"];

static TURBO_BLOB_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"new\s+Player\s*\(\s*"([A-Za-z0-9+/=\s]+)"\s*\)"#).expect("valid turbo blob regex")
});
static COLLAPS_HLS_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"(?:hls\s*:\s*|"hls"\s*:\s*)"([^"]+\.m3u8[^"]*)""#)
        .expect("valid collaps hls regex")
});
static DUB_ID_SLUG_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"[^a-zа-я0-9]+").expect("valid dub id slug regex"));

/// Raw turbo config blob of an embed page, `None` when the page carries no
/// turbo player. Mirrors `DdbbStreamResolver.turboBlob`.
pub fn turbo_blob(html: &str) -> Option<String> {
    TURBO_BLOB_RE
        .captures(html)
        .and_then(|captures| captures.get(1))
        .map(|matched| matched.as_str().to_string())
}

/// Returns `(headers, qualities)` for the first recognized embed format.
///
/// Collaps/Venom HLS wins when the page carries one; otherwise the turbo blob
/// is decoded and its `[quality]url` list exposed. Headers are
/// `Referer` (embed origin) plus [`USER_AGENT`]. Kotlin falls back to
/// `https://ddbb.lol/` for an unparsable Collaps embed URL and to `https:///`
/// for an unparsable turbo embed URL; both cases are mirrored here.
#[allow(clippy::type_complexity)]
pub fn extract_from_embed(
    html: &str,
    embed_url: &str,
) -> Option<(Vec<(String, String)>, Vec<(String, String)>)> {
    if let Some(captures) = COLLAPS_HLS_RE.captures(html) {
        let hls = captures.get(1)?.as_str().trim();
        if hls.starts_with("http") {
            let headers = vec![
                ("Referer".to_string(), collaps_origin(embed_url)),
                ("User-Agent".to_string(), USER_AGENT.to_string()),
            ];
            let qualities = vec![("Auto".to_string(), hls.to_string())];
            return Some((headers, qualities));
        }
        // A non-http `hls:` literal is not playable; Kotlin falls through to
        // the turbo probe instead of returning an empty result.
    }

    if let Some(captures) = TURBO_BLOB_RE.captures(html) {
        let blob = captures.get(1)?.as_str();
        let qualities = extract_turbo_qualities(blob);
        if !qualities.is_empty() {
            let headers = vec![
                ("Referer".to_string(), turbo_origin(embed_url)),
                ("User-Agent".to_string(), USER_AGENT.to_string()),
            ];
            return Some((headers, qualities));
        }
    }
    None
}

/// One non-turbo ddbb embed (Collaps/Venom HLS) as `SourceParse` JSON.
///
/// Mirrors `collapsEmbedParse`: series carry one track per audio name in the
/// `makePlayer` config, movies a single voice row with the first audio name
/// (or the capitalized source name). When the player config is missing but a
/// direct HLS was extracted, one raw-HLS row is exposed instead of hiding a
/// playable source. `None` when `qualities_json` is empty/unparsable.
///
/// `headers_json` and `qualities_json` are JSON objects of strings, preserving
/// their insertion order. Malformed header JSON yields an empty header map so
/// the stream can still be surfaced.
pub fn collaps_embed_parse(
    type_name: &str,
    headers_json: &str,
    qualities_json: &str,
    html: &str,
) -> Option<String> {
    let headers = parse_string_map(headers_json);
    let qualities = parse_string_map(qualities_json);
    let parse = collaps_embed_parse_internal(type_name, headers, qualities, html)?;
    serde_json::to_string(&parse).ok()
}

/// Full parse of an arbitrary embed page: turbo blob first, Collaps/Venom HLS
/// second, `None` when neither is playable.
///
/// Unlike the ddbb path there is no voiceover cache fallback, and every track's
/// `dubId` is namespaced with `dub_id_prefix` so custom-source dubs can never
/// merge into a built-in provider's dubs. Mirrors `parseGenericEmbed`.
pub fn parse_generic_embed(
    source_name: &str,
    dub_id_prefix: &str,
    embed_url: &str,
    html: &str,
    headers_json: &str,
) -> Option<String> {
    let (_headers, quality_pairs) = extract_from_embed(html, embed_url)?;
    if quality_pairs.is_empty() {
        return None;
    }
    let qualities: IndexMap<String, String> = quality_pairs.into_iter().collect();
    let headers = parse_string_map(headers_json);

    if let Some(blob) = turbo_blob(html) {
        let entries = extract_turbo_entries(&blob);
        let translations = turbo_voice_rows(&entries);
        let (tracks, _serial_ladders) = build_serial_parse(&entries);
        let per_dub_ladders = turbo_ladders(&entries);
        if tracks.is_empty() && translations.is_empty() {
            // The blob decoded but produced no playable rows; Kotlin returns
            // null here instead of falling through to the Collaps branch.
            return None;
        }
        let default_dub_url = translations.first().map(|(_, url)| url.clone());
        let default_url = match &default_dub_url {
            Some(url) => url.clone(),
            None => quality_default_url(&qualities)?,
        };
        let output_qualities = default_dub_url
            .as_ref()
            .and_then(|url| per_dub_ladders.get(url))
            .cloned()
            .unwrap_or_else(|| qualities.clone());
        let tracks = tracks
            .into_iter()
            .map(|mut track| {
                track.dub_id = format!("{dub_id_prefix}{}", track.dub_id);
                track
            })
            .collect();
        let parse = SourceParse {
            source_name: source_name.to_string(),
            url: default_url,
            headers,
            qualities: output_qualities,
            voice_rows: translations,
            tracks,
            ladders: per_dub_ladders,
            headers_by_url: IndexMap::new(),
        };
        return serde_json::to_string(&parse).ok();
    }

    // Non-turbo path: `collapsEmbedParse(sourceName, ...)` capitalizes the
    // source name and the generic wrapper only prefixes track dub ids.
    let mut parse = collaps_embed_parse_internal(source_name, headers, qualities, html)?;
    for track in &mut parse.tracks {
        track.dub_id = format!("{dub_id_prefix}{}", track.dub_id);
    }
    serde_json::to_string(&parse).ok()
}

/// Flat movie dropdown rows: cleaned dub title → best-quality URL.
///
/// Mirrors `voiceoverRowsFromEntries`: rows keep entry order, the same stream
/// under two labels is one voiceover, duplicate titles keep the first URL, and
/// blank titles become `Озвучка N`.
pub fn turbo_voice_rows(entries: &[TurboEntry]) -> Vec<(String, String)> {
    let mut rows: IndexMap<String, String> = IndexMap::new();
    let mut seen_urls: HashSet<String> = HashSet::new();
    let mut generic_index = 0;
    for entry in entries {
        let Some((_, best_url)) = best_of_ladder(&entry.ladder) else {
            continue;
        };
        // Same stream under two labels = one voiceover, not two.
        if !seen_urls.insert(stream_key(best_url).to_string()) {
            continue;
        }
        let mut cleaned = clean_ddbb_dub_title(&entry.raw_title);
        if cleaned.trim().is_empty() {
            generic_index += 1;
            cleaned = format!("Озвучка {generic_index}");
        }
        rows.entry(cleaned).or_insert_with(|| best_url.to_string());
    }
    rows.into_iter().collect()
}

/// Structured serial tracks decoded from turbo entries.
///
/// Entries whose `t1` label carries no `S/E` (or `NxM`) prefix are ignored.
/// `dubId` is `turbo|` plus a slug of the cleaned title; rows are ordered by
/// entry order and de-duplicated per `(dubId, season, episode)` and per
/// `(season, episode, stream URL)` exactly like `buildSerialParse`.
pub fn turbo_serial_tracks(entries: &[TurboEntry]) -> Vec<EpisodeTrack> {
    build_serial_parse(entries).0
}

/// Per-dub quality ladders keyed by each entry's best-quality URL.
///
/// Mirrors `buildLadders`: first entry wins when several dubs resolve to the
/// same best URL.
pub fn turbo_ladders(entries: &[TurboEntry]) -> IndexMap<String, IndexMap<String, String>> {
    let mut ladders: IndexMap<String, IndexMap<String, String>> = IndexMap::new();
    for entry in entries {
        let Some((_, best_url)) = best_of_ladder(&entry.ladder) else {
            continue;
        };
        ladders
            .entry(best_url.to_string())
            .or_insert_with(|| ladder_map(&entry.ladder));
    }
    ladders
}

/// JSON form of [`turbo_voice_rows`] from a serialized `TurboEntry` array.
pub fn turbo_voice_rows_json(entries_json: &str) -> String {
    let entries: Vec<TurboEntry> = serde_json::from_str(entries_json).unwrap_or_default();
    serde_json::to_string(&turbo_voice_rows(&entries)).unwrap_or_else(|_| "[]".to_string())
}

/// JSON form of [`turbo_serial_tracks`] from a serialized `TurboEntry` array.
pub fn turbo_serial_tracks_json(entries_json: &str) -> String {
    let entries: Vec<TurboEntry> = serde_json::from_str(entries_json).unwrap_or_default();
    serde_json::to_string(&turbo_serial_tracks(&entries)).unwrap_or_else(|_| "[]".to_string())
}

// --- Internals --------------------------------------------------------------

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CollapsJson {
    #[serde(default)]
    seasons: Vec<CollapsSeasonJson>,
    #[serde(default)]
    movie_hls: Option<String>,
    #[serde(default)]
    movie_audio: Vec<String>,
    #[serde(default)]
    movie_mp4: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CollapsSeasonJson {
    #[serde(default)]
    number: i64,
    #[serde(default)]
    episodes: Vec<CollapsEpisodeJson>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CollapsEpisodeJson {
    #[serde(default)]
    number: i64,
    #[serde(default)]
    hls: String,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    audio_names: Vec<String>,
}

fn collaps_embed_parse_internal(
    type_name: &str,
    headers: IndexMap<String, String>,
    qualities: IndexMap<String, String>,
    html: &str,
) -> Option<SourceParse> {
    if qualities.is_empty() {
        return None;
    }
    let source_name = uppercase_first(type_name);
    let collaps: Option<CollapsJson> =
        collaps_parse_json(html).and_then(|json| serde_json::from_str(&json).ok());

    let mut tracks: Vec<EpisodeTrack> = Vec::new();
    if let Some(collaps) = &collaps {
        for season in &collaps.seasons {
            for episode in &season.episodes {
                // The HLS master is the streaming URL. The `download` proxy is
                // a capped progressive MP4 and must not be used for playback.
                let playable = episode.hls.clone();
                let has_audio_names = !episode.audio_names.is_empty();
                let names: Vec<String> = if has_audio_names {
                    episode.audio_names.clone()
                } else {
                    vec![source_name.clone()]
                };
                for (index, name) in names.into_iter().enumerate() {
                    tracks.push(EpisodeTrack {
                        dub_id: format!("collaps:{index}"),
                        dub_title: name,
                        season_number: to_i32(season.number),
                        episode_number: to_i32(episode.number),
                        title: episode.title.clone(),
                        player_url: playable.clone(),
                        audio_track_index: if has_audio_names {
                            i32::try_from(index).ok()
                        } else {
                            None
                        },
                    });
                }
            }
        }
    }

    let mut ladders: IndexMap<String, IndexMap<String, String>> = IndexMap::new();
    for track in &tracks {
        ladders
            .entry(track.player_url.clone())
            .or_insert_with(|| auto_ladder(&track.player_url));
    }

    let movie_url = collaps
        .as_ref()
        .and_then(|collaps| collaps.movie_hls.clone())
        .or_else(|| {
            collaps
                .as_ref()
                .and_then(|collaps| collaps.movie_mp4.clone())
        });
    // Kotlin checks only `movieAudio.firstOrNull()`, not the first non-empty
    // entry; the parser already drops blank names, but keep the same rule.
    let movie_title = collaps
        .as_ref()
        .and_then(|collaps| collaps.movie_audio.first())
        .filter(|name| !name.is_empty())
        .cloned()
        .unwrap_or_else(|| source_name.clone());
    let voice_rows: Vec<(String, String)> = match (&movie_url, tracks.is_empty()) {
        (Some(url), true) => vec![(movie_title, url.clone())],
        _ => Vec::new(),
    };
    for (_, url) in &voice_rows {
        ladders
            .entry(url.clone())
            .or_insert_with(|| auto_ladder(url));
    }

    if tracks.is_empty() && voice_rows.is_empty() {
        // The makePlayer shape changed or is unparsed, but a direct HLS was
        // extracted: expose it as one row rather than hiding a playable source.
        let best_url = quality_default_url(&qualities)?;
        let mut ladders = IndexMap::new();
        ladders.insert(best_url.clone(), qualities.clone());
        return Some(SourceParse {
            source_name: source_name.clone(),
            url: best_url.clone(),
            headers,
            qualities,
            voice_rows: vec![(source_name, best_url)],
            tracks: Vec::new(),
            ladders,
            headers_by_url: IndexMap::new(),
        });
    }

    let default_url = voice_rows
        .first()
        .map(|(_, url)| url.clone())
        .or_else(|| tracks.first().map(|track| track.player_url.clone()))?;
    let output_qualities = ladders
        .get(&default_url)
        .cloned()
        .unwrap_or_else(|| auto_ladder(&default_url));

    Some(SourceParse {
        source_name,
        url: default_url,
        headers,
        qualities: output_qualities,
        voice_rows,
        tracks,
        ladders,
        headers_by_url: IndexMap::new(),
    })
}

/// `(tracks, ladders)` of [`buildSerialParse`](self).
fn build_serial_parse(
    entries: &[TurboEntry],
) -> (
    Vec<EpisodeTrack>,
    IndexMap<String, IndexMap<String, String>>,
) {
    let labeled: Vec<&TurboEntry> = entries
        .iter()
        .filter(|entry| parse_episode_numbers(entry.label.as_deref()).is_some())
        .collect();
    if labeled.is_empty() {
        return (Vec::new(), IndexMap::new());
    }

    let any_proper_dub = labeled
        .iter()
        .any(|entry| !clean_ddbb_dub_title(&entry.raw_title).trim().is_empty());
    let mut tracks: IndexMap<(String, i32, i32), EpisodeTrack> = IndexMap::new();
    let mut ladders: IndexMap<String, IndexMap<String, String>> = IndexMap::new();
    // (season, episode) -> stream URLs already registered under some dub.
    // Different dubs always have different stream paths, so a collision means
    // a duplicate label or a corrupted decode stitching one title to another
    // dub's file.
    let mut seen_stream_urls: HashMap<(i32, i32), HashSet<String>> = HashMap::new();
    let mut generic_index = 0;

    for entry in labeled {
        let Some((season, episode)) = parse_episode_numbers(entry.label.as_deref()) else {
            continue;
        };
        let mut cleaned = clean_ddbb_dub_title(&entry.raw_title);
        if cleaned.trim().is_empty() {
            // Orphan episode rows without an attributable dub: drop them when
            // real dubs exist, otherwise surface them under a generic name so
            // nothing becomes unplayable.
            if any_proper_dub {
                continue;
            }
            generic_index += 1;
            cleaned = format!("Озвучка {generic_index}");
        }
        let Some((_, best_url)) = best_of_ladder(&entry.ladder) else {
            continue;
        };
        let season_urls = seen_stream_urls.entry((season, episode)).or_default();
        if !season_urls.insert(stream_key(best_url).to_string()) {
            continue;
        }
        let dub_id = format!("turbo|{}", dub_id_slug(&cleaned));
        let key = (dub_id.clone(), season, episode);
        if tracks.contains_key(&key) {
            continue;
        }
        tracks.insert(
            key,
            EpisodeTrack {
                dub_id,
                dub_title: cleaned,
                season_number: season,
                episode_number: episode,
                title: entry.label.as_deref().and_then(episode_name_from_label),
                player_url: best_url.to_string(),
                audio_track_index: None,
            },
        );
        ladders.insert(best_url.to_string(), ladder_map(&entry.ladder));
    }

    (tracks.into_values().collect(), ladders)
}

/// `(quality, url)` of a ladder's best rung per [`DIRECT_LADDER_PREFERENCE`].
///
/// Unknown qualities rank last but keep insertion order, matching Kotlin
/// `minByOrNull`. `None` for an empty ladder.
fn best_of_ladder(ladder: &[(String, String)]) -> Option<(&str, &str)> {
    let mut best: Option<(&str, &str, usize)> = None;
    for (quality, url) in ladder {
        let rank = DIRECT_LADDER_PREFERENCE
            .iter()
            .position(|preferred| *preferred == quality)
            .unwrap_or(usize::MAX);
        if best.is_none_or(|(_, _, best_rank)| rank < best_rank) {
            best = Some((quality, url, rank));
        }
    }
    best.map(|(quality, url, _)| (quality, url))
}

/// First quality of preference order present in `qualities`, else the first key.
fn quality_default_url(qualities: &IndexMap<String, String>) -> Option<String> {
    QUALITY_PREFERENCE
        .iter()
        .find_map(|quality| qualities.get(*quality).cloned())
        .or_else(|| qualities.values().next().cloned())
}

/// URL without fragment/query, used for duplicate-stream detection.
fn stream_key(url: &str) -> &str {
    url.split(['#', '?']).next().unwrap_or(url)
}

/// Kotlin `"turbo|" + cleaned.lowercase().replace("[^a-zа-я0-9]+", "-").trim('-')`.
fn dub_id_slug(cleaned: &str) -> String {
    let lowered = cleaned.to_lowercase();
    DUB_ID_SLUG_RE
        .replace_all(&lowered, "-")
        .trim_matches('-')
        .to_string()
}

/// Kotlin `Map<String, String>` equivalent: ordered, duplicate labels keep the
/// first URL.
fn ladder_map(ladder: &[(String, String)]) -> IndexMap<String, String> {
    let mut map: IndexMap<String, String> = IndexMap::new();
    for (quality, url) in ladder {
        map.entry(quality.clone()).or_insert_with(|| url.clone());
    }
    map
}

fn auto_ladder(url: &str) -> IndexMap<String, String> {
    let mut ladder = IndexMap::new();
    ladder.insert("Auto".to_string(), url.to_string());
    ladder
}

/// JSON object of strings; malformed input (or non-string values) is empty.
fn parse_string_map(json: &str) -> IndexMap<String, String> {
    serde_json::from_str::<IndexMap<String, String>>(json).unwrap_or_default()
}

/// `java.net.URI(embedUrl)` → `"scheme://host/"`, without the port, like Kotlin.
fn referer_origin(embed_url: &str) -> Option<String> {
    let parsed = Url::parse(embed_url).ok()?;
    let host = parsed.host_str()?;
    if host.is_empty() {
        return None;
    }
    Some(format!("{}://{}/", parsed.scheme(), host))
}

/// Collaps fallback in Kotlin is the ddbb origin.
fn collaps_origin(embed_url: &str) -> String {
    referer_origin(embed_url).unwrap_or_else(|| "https://ddbb.lol/".to_string())
}

/// Turbo fallback in Kotlin is `https://<host>/`; an unparsable URL yields
/// `https:///`.
fn turbo_origin(embed_url: &str) -> String {
    referer_origin(embed_url).unwrap_or_else(|| "https:///".to_string())
}

fn uppercase_first(value: &str) -> String {
    let mut chars = value.chars();
    match chars.next() {
        Some(first) => first.to_uppercase().chain(chars).collect(),
        None => String::new(),
    }
}

fn to_i32(value: i64) -> i32 {
    i32::try_from(value).unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::{engine::general_purpose::STANDARD, Engine as _};
    use serde_json::{json, Value};

    const OBFUSCATION_PREFIX: &str =
        "TU7OIX3m1TZWcJbYJa2VBWKETvEJCLzkwvf6qPVMqnvvwzRcUhGajjnQPbCYWIBNlKeKWX1w";

    /// Same junk-salted base64 shape as `turbo.rs`'s test fixture.
    fn obfuscate(json: &str) -> String {
        let payload = STANDARD.encode(json.as_bytes());
        let mut with_junk = String::new();
        with_junk.push_str(&payload[..40]);
        with_junk.push_str("//dS91L3U=F");
        with_junk.push_str(&payload[40..]);
        format!("{OBFUSCATION_PREFIX}{with_junk}")
    }

    fn embed_with_blob(blob: &str) -> String {
        format!(
            "<html><body><script>window.player = new Player(\"{blob}\");</script></body></html>"
        )
    }

    fn turbo_embed_plain(config: &str) -> String {
        embed_with_blob(&STANDARD.encode(config.as_bytes()))
    }

    fn turbo_embed_obfuscated(config: &str) -> String {
        embed_with_blob(&obfuscate(config))
    }

    fn entry(raw_title: &str, label: Option<&str>, ladder: &[(&str, &str)]) -> TurboEntry {
        TurboEntry {
            raw_title: raw_title.to_string(),
            label: label.map(str::to_string),
            ladder: ladder
                .iter()
                .map(|(quality, url)| (quality.to_string(), url.to_string()))
                .collect(),
        }
    }

    fn parse_json(json: &str) -> Value {
        serde_json::from_str(json).expect("valid source parse JSON")
    }

    fn track_keys(value: &Value) -> Vec<&str> {
        value
            .as_object()
            .expect("track object")
            .keys()
            .map(String::as_str)
            .collect()
    }

    fn fixture_serial_config() -> &'static str {
        r#"{"file":[
            {"title":"(RU) DUB","t1":"S01E01 - Начало","file":"[720p]https://cdn.example/e1-720.mp4,[1080p]https://cdn.example/e1-1080.mp4"},
            {"title":"(RU) MVO | GoShows","t1":"S01E01 - Начало","file":"[720p]https://cdn.example/e1b-720.mp4"},
            {"title":"(RU) DUB","t1":"S01E02 - Продолжение","file":"[720p]https://cdn.example/e2-720.mp4"}
        ]}"#
    }

    fn fixture_movie_config() -> &'static str {
        r#"{"file":[
            {"title":"(RU) DUB","t1":"","file":"[240p]https://cdn.example/a240.mp4,[1080p]https://cdn.example/a1080.mp4"},
            {"title":"(RU) MVO | GoShows","t1":"","file":"[720p]https://cdn.example/b720.mp4"}
        ]}"#
    }

    fn serial_html() -> &'static str {
        r#"<script>makePlayer({playlist:{seasons:[{season:1,episodes:[
            {episode:1,hls:"https://collaps.example/e1.m3u8",title:"Серия 1",audio:{names:["Дубляж","Original"]}},
            {episode:2,hls:"https://collaps.example/e2.m3u8",title:"Серия 2"}
        ]}]}});</script>"#
    }

    fn movie_html() -> &'static str {
        r#"<script>makePlayer({source:{hls:"https://collaps.example/movie/master.m3u8",
            audio:{names:["Рус. Дублированный","Eng.Original"]}}});</script>"#
    }

    #[test]
    fn turbo_blob_extracts_new_player_payload_with_whitespace() {
        let config = fixture_movie_config();
        let blob = obfuscate(config);
        let html = format!("<script>var p = new\n  Player(\n  \"{blob}\"\n  );</script>");
        assert_eq!(turbo_blob(&html), Some(blob));
    }

    #[test]
    fn turbo_blob_returns_none_without_player() {
        assert_eq!(turbo_blob("<html>no player</html>"), None);
        assert_eq!(turbo_blob(""), None);
    }

    #[test]
    fn extract_from_embed_collaps_hls_uses_embed_origin() {
        let html = r#"<script>setup({hls: "https://cdn.example/master.m3u8?token=abc"});</script>"#;
        let (headers, qualities) =
            extract_from_embed(html, "https://sub.example.com:8443/player/1?x=1")
                .expect("collaps extraction");
        assert_eq!(
            headers,
            vec![
                (
                    "Referer".to_string(),
                    "https://sub.example.com/".to_string()
                ),
                ("User-Agent".to_string(), USER_AGENT.to_string()),
            ]
        );
        assert_eq!(
            qualities,
            vec![(
                "Auto".to_string(),
                "https://cdn.example/master.m3u8?token=abc".to_string()
            )]
        );
    }

    #[test]
    fn extract_from_embed_accepts_json_hls_and_prefers_collaps() {
        let html = r#"<script>var a = {"hls":"https://cdn.example/a.m3u8"};
            window.p = new Player("aGVsbG8=");</script>"#;
        let (_, qualities) = extract_from_embed(html, "https://embed.example/p").expect("json hls");
        assert_eq!(
            qualities,
            vec![("Auto".to_string(), "https://cdn.example/a.m3u8".to_string())]
        );
    }

    #[test]
    fn extract_from_embed_collaps_falls_back_to_ddbb_referer() {
        let html = r#"hls: "https://cdn.example/m.m3u8""#;
        let (headers, _) = extract_from_embed(html, "not a url").expect("collaps extraction");
        assert_eq!(headers[0].0, "Referer");
        assert_eq!(headers[0].1, "https://ddbb.lol/");
    }

    #[test]
    fn extract_from_embed_turbo_qualities_and_origin() {
        let html = turbo_embed_plain(fixture_movie_config());
        let (headers, qualities) =
            extract_from_embed(&html, "https://embed.example/watch/1").expect("turbo extraction");
        assert_eq!(
            headers,
            vec![
                ("Referer".to_string(), "https://embed.example/".to_string()),
                ("User-Agent".to_string(), USER_AGENT.to_string()),
            ]
        );
        assert_eq!(
            qualities,
            vec![
                (
                    "240p".to_string(),
                    "https://cdn.example/a240.mp4".to_string()
                ),
                (
                    "1080p".to_string(),
                    "https://cdn.example/a1080.mp4".to_string()
                ),
                (
                    "720p".to_string(),
                    "https://cdn.example/b720.mp4".to_string()
                ),
            ]
        );
    }

    #[test]
    fn extract_from_embed_returns_none_for_unrecognized_html() {
        assert!(extract_from_embed("<html>nothing</html>", "https://x/").is_none());
        assert!(extract_from_embed("", "").is_none());
        assert!(extract_from_embed(r#"hls: "ftp://x/y.m3u8""#, "https://x/").is_none());
    }

    #[test]
    fn extract_from_embed_ignores_non_http_collaps_and_uses_turbo() {
        let html = format!(
            r#"<script>hls: "//cdn.example/relative.m3u8";{}</script>"#,
            turbo_embed_obfuscated(fixture_movie_config())
        );
        let (_, qualities) =
            extract_from_embed(&html, "https://embed.example/").expect("turbo fallback");
        assert!(qualities.iter().any(|(quality, _)| quality == "240p"));
    }

    #[test]
    fn user_agent_is_the_chrome_124_string() {
        assert_eq!(
            USER_AGENT,
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        );
    }

    #[test]
    fn best_rung_prefers_known_quality_and_falls_back_to_first_unknown() {
        let entries = vec![
            entry(
                "(RU) DUB",
                None,
                &[
                    ("480p", "https://cdn.example/a480.mp4"),
                    ("2160p", "https://cdn.example/a2160.mp4"),
                    ("1080p", "https://cdn.example/a1080.mp4"),
                ],
            ),
            entry(
                "(RU) MVO",
                None,
                &[
                    ("Super", "https://cdn.example/u1.mp4"),
                    ("Ultra", "https://cdn.example/u2.mp4"),
                ],
            ),
        ];
        assert_eq!(
            turbo_voice_rows(&entries),
            vec![
                (
                    "Дубляж".to_string(),
                    "https://cdn.example/a2160.mp4".to_string()
                ),
                (
                    "Озвучка".to_string(),
                    "https://cdn.example/u1.mp4".to_string()
                ),
            ]
        );
    }

    #[test]
    fn voice_rows_clean_titles_and_use_best_rung() {
        let entries = vec![entry(
            "(RU) MVO | GoShows",
            None,
            &[
                ("240p", "https://cdn.example/g240.mp4"),
                ("1080p", "https://cdn.example/g1080.mp4"),
            ],
        )];
        assert_eq!(
            turbo_voice_rows(&entries),
            vec![(
                "GoShows".to_string(),
                "https://cdn.example/g1080.mp4".to_string()
            )]
        );
    }

    #[test]
    fn voice_rows_dedupe_same_stream_across_labels() {
        let entries = vec![
            entry(
                "(RU) DUB",
                None,
                &[("1080p", "https://cdn.example/same.mp4?token=1")],
            ),
            entry(
                "(RU) MVO | Other",
                None,
                &[("1080p", "https://cdn.example/same.mp4?token=2#x")],
            ),
        ];
        assert_eq!(
            turbo_voice_rows(&entries),
            vec![(
                "Дубляж".to_string(),
                "https://cdn.example/same.mp4?token=1".to_string()
            )]
        );
    }

    #[test]
    fn voice_rows_keep_first_url_for_duplicate_titles() {
        let entries = vec![
            entry(
                "(RU) MVO | GoShows",
                None,
                &[("720p", "https://cdn.example/first.mp4")],
            ),
            entry(
                "(RU) MVO | GoShows",
                None,
                &[("720p", "https://cdn.example/second.mp4")],
            ),
        ];
        assert_eq!(
            turbo_voice_rows(&entries),
            vec![(
                "GoShows".to_string(),
                "https://cdn.example/first.mp4".to_string()
            )]
        );
    }

    #[test]
    fn voice_rows_generate_generic_names_for_blank_titles() {
        let entries = vec![
            entry("", None, &[("720p", "https://cdn.example/one.mp4")]),
            entry("   ", None, &[("720p", "https://cdn.example/two.mp4")]),
        ];
        assert_eq!(
            turbo_voice_rows(&entries),
            vec![
                (
                    "Озвучка 1".to_string(),
                    "https://cdn.example/one.mp4".to_string()
                ),
                (
                    "Озвучка 2".to_string(),
                    "https://cdn.example/two.mp4".to_string()
                ),
            ]
        );
    }

    #[test]
    fn serial_tracks_parse_s_e_labels_with_episode_names() {
        let entries = vec![entry(
            "(RU) DUB",
            Some("S01E02 - Начало"),
            &[
                ("720p", "https://cdn.example/e2-720.mp4"),
                ("1080p", "https://cdn.example/e2-1080.mp4"),
            ],
        )];
        let tracks = turbo_serial_tracks(&entries);
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].dub_id, "turbo|дубляж");
        assert_eq!(tracks[0].dub_title, "Дубляж");
        assert_eq!(tracks[0].season_number, 1);
        assert_eq!(tracks[0].episode_number, 2);
        assert_eq!(tracks[0].title.as_deref(), Some("Начало"));
        assert_eq!(tracks[0].player_url, "https://cdn.example/e2-1080.mp4");
        assert_eq!(tracks[0].audio_track_index, None);
    }

    #[test]
    fn serial_tracks_support_1x02_labels() {
        let entries = vec![entry(
            "(RU) DVO | Кубик в Кубе",
            Some("2x03 - Финал"),
            &[("720p", "https://cdn.example/e3.mp4")],
        )];
        let tracks = turbo_serial_tracks(&entries);
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].season_number, 2);
        assert_eq!(tracks[0].episode_number, 3);
        assert_eq!(tracks[0].title.as_deref(), Some("Финал"));
    }

    #[test]
    fn serial_tracks_slugify_cyrillic_titles_and_prefix_turbo() {
        let entries = vec![entry(
            "(RU) DUB | Кубик в Кубе | Kubik³",
            Some("S01E01 - Пилот"),
            &[("1080p", "https://cdn.example/pilot.mp4")],
        )];
        let tracks = turbo_serial_tracks(&entries);
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].dub_title, "Кубик в Кубе (дубляж)");
        assert_eq!(tracks[0].dub_id, "turbo|кубик-в-кубе-дубляж");
    }

    #[test]
    fn serial_tracks_drop_duplicate_stream_rows_per_episode() {
        let entries = vec![
            entry(
                "(RU) DUB",
                Some("S01E01 - Pilot"),
                &[("1080p", "https://cdn.example/e1.mp4?t=1")],
            ),
            entry(
                "(RU) MVO | Other",
                Some("S01E01 - Pilot"),
                &[("1080p", "https://cdn.example/e1.mp4?t=2")],
            ),
        ];
        let tracks = turbo_serial_tracks(&entries);
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].dub_title, "Дубляж");
    }

    #[test]
    fn serial_tracks_drop_orphans_when_proper_dub_exists() {
        let entries = vec![
            entry(
                "",
                Some("S01E01 - Pilot"),
                &[("720p", "https://cdn.example/orphan.mp4")],
            ),
            entry(
                "(RU) DUB",
                Some("S01E01 - Pilot"),
                &[("720p", "https://cdn.example/dub.mp4")],
            ),
        ];
        let tracks = turbo_serial_tracks(&entries);
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].dub_title, "Дубляж");
        assert_eq!(tracks[0].player_url, "https://cdn.example/dub.mp4");
    }

    #[test]
    fn serial_tracks_generic_names_when_every_dub_is_blank() {
        let entries = vec![
            entry(
                "",
                Some("S01E01"),
                &[("720p", "https://cdn.example/e1.mp4")],
            ),
            entry(
                "   ",
                Some("S01E02"),
                &[("720p", "https://cdn.example/e2.mp4")],
            ),
        ];
        let tracks = turbo_serial_tracks(&entries);
        assert_eq!(tracks.len(), 2);
        assert_eq!(tracks[0].dub_title, "Озвучка 1");
        assert_eq!(tracks[0].dub_id, "turbo|озвучка-1");
        assert_eq!(tracks[1].dub_title, "Озвучка 2");
        assert_eq!(tracks[1].episode_number, 2);
    }

    #[test]
    fn serial_tracks_ignore_entries_without_episode_labels() {
        let entries = vec![
            entry(
                "(RU) DUB",
                None,
                &[("1080p", "https://cdn.example/movie.mp4")],
            ),
            entry(
                "(RU) DUB",
                Some(""),
                &[("720p", "https://cdn.example/other.mp4")],
            ),
        ];
        assert!(turbo_serial_tracks(&entries).is_empty());
    }

    #[test]
    fn turbo_ladders_keyed_by_each_entry_best_url() {
        let entries = vec![
            entry(
                "(RU) DUB",
                None,
                &[
                    ("720p", "https://cdn.example/a720.mp4"),
                    ("1080p", "https://cdn.example/a1080.mp4"),
                ],
            ),
            entry(
                "(RU) MVO | X",
                None,
                &[("Auto", "https://cdn.example/b-auto.m3u8")],
            ),
        ];
        let ladders = turbo_ladders(&entries);
        let keys: Vec<&str> = ladders.keys().map(String::as_str).collect();
        assert_eq!(
            keys,
            [
                "https://cdn.example/a1080.mp4",
                "https://cdn.example/b-auto.m3u8"
            ]
        );
        let quality_keys: Vec<&str> = ladders["https://cdn.example/a1080.mp4"]
            .keys()
            .map(String::as_str)
            .collect();
        assert_eq!(quality_keys, ["720p", "1080p"]);
    }

    #[test]
    fn collaps_embed_parse_movie_exposes_first_audio_row() {
        let json = collaps_embed_parse(
            "collaps",
            r#"{"Referer":"https://collaps.example/"}"#,
            r#"{"Auto":"https://collaps.example/movie/master.m3u8"}"#,
            movie_html(),
        )
        .expect("movie parse");
        let value = parse_json(&json);
        assert_eq!(value["sourceName"], "Collaps");
        assert_eq!(value["url"], "https://collaps.example/movie/master.m3u8");
        assert_eq!(
            value["voiceRows"],
            json!([[
                "Рус. Дублированный",
                "https://collaps.example/movie/master.m3u8"
            ]])
        );
        assert_eq!(value["tracks"], json!([]));
        assert_eq!(
            value["qualities"],
            json!({"Auto": "https://collaps.example/movie/master.m3u8"})
        );
        assert_eq!(
            value["ladders"],
            json!({"https://collaps.example/movie/master.m3u8": {"Auto": "https://collaps.example/movie/master.m3u8"}})
        );
    }

    #[test]
    fn collaps_embed_parse_movie_falls_back_to_mp4() {
        let html = r#"<script>makePlayer({source:{download:"https://collaps.example/movie.mp4"}});</script>"#;
        let json = collaps_embed_parse(
            "collaps",
            "{}",
            r#"{"Auto":"https://collaps.example/movie.mp4"}"#,
            html,
        )
        .expect("mp4 movie parse");
        let value = parse_json(&json);
        assert_eq!(value["url"], "https://collaps.example/movie.mp4");
        assert_eq!(
            value["voiceRows"],
            json!([["Collaps", "https://collaps.example/movie.mp4"]])
        );
    }

    #[test]
    fn collaps_embed_parse_serial_maps_each_audio_name_to_a_track() {
        let json = collaps_embed_parse(
            "collaps",
            r#"{"Referer":"https://collaps.example/"}"#,
            r#"{"Auto":"https://collaps.example/e1.m3u8"}"#,
            serial_html(),
        )
        .expect("serial parse");
        let value = parse_json(&json);
        assert_eq!(value["sourceName"], "Collaps");
        assert_eq!(value["url"], "https://collaps.example/e1.m3u8");
        assert_eq!(value["voiceRows"], json!([]));

        let tracks = value["tracks"].as_array().expect("tracks");
        assert_eq!(tracks.len(), 3);
        assert_eq!(tracks[0]["dubId"], "collaps:0");
        assert_eq!(tracks[0]["dubTitle"], "Дубляж");
        assert_eq!(tracks[0]["seasonNumber"], 1);
        assert_eq!(tracks[0]["episodeNumber"], 1);
        assert_eq!(tracks[0]["title"], "Серия 1");
        assert_eq!(tracks[0]["playerUrl"], "https://collaps.example/e1.m3u8");
        assert_eq!(tracks[0]["audioTrackIndex"], 0);
        assert_eq!(tracks[1]["dubId"], "collaps:1");
        assert_eq!(tracks[1]["dubTitle"], "Original");
        assert_eq!(tracks[1]["audioTrackIndex"], 1);
        // Second episode carries no audio names: source name + null index.
        assert_eq!(tracks[2]["dubId"], "collaps:0");
        assert_eq!(tracks[2]["dubTitle"], "Collaps");
        assert_eq!(tracks[2]["episodeNumber"], 2);
        assert_eq!(tracks[2]["audioTrackIndex"], Value::Null);
        assert_eq!(
            value["ladders"],
            json!({
                "https://collaps.example/e1.m3u8": {"Auto": "https://collaps.example/e1.m3u8"},
                "https://collaps.example/e2.m3u8": {"Auto": "https://collaps.example/e2.m3u8"}
            })
        );
    }

    #[test]
    fn collaps_embed_parse_serial_without_audio_uses_source_name_and_null_index() {
        let html = r#"<script>makePlayer({playlist:{seasons:[{season:4,episodes:[
            {episode:7,hls:"https://collaps.example/s4e7.m3u8",title:"Финал"}
        ]}]}});</script>"#;
        let json = collaps_embed_parse(
            "mycollaps",
            "{}",
            r#"{"Auto":"https://collaps.example/s4e7.m3u8"}"#,
            html,
        )
        .expect("serial parse without audio");
        let value = parse_json(&json);
        assert_eq!(value["sourceName"], "Mycollaps");
        let track = &value["tracks"][0];
        assert_eq!(track["dubId"], "collaps:0");
        assert_eq!(track["dubTitle"], "Mycollaps");
        assert_eq!(track["seasonNumber"], 4);
        assert_eq!(track["episodeNumber"], 7);
        assert_eq!(track["title"], "Финал");
        assert_eq!(track["audioTrackIndex"], Value::Null);
    }

    #[test]
    fn collaps_embed_parse_raw_hls_fallback_when_make_player_missing() {
        let html = r#"<script>const cfg = {"hls":"https://raw.example/master.m3u8"};</script>"#;
        let qualities_json =
            r#"{"1080p":"https://raw.example/1080.m3u8","720p":"https://raw.example/720.m3u8"}"#;
        let json = collaps_embed_parse("custom", "{}", qualities_json, html).expect("raw fallback");
        let value = parse_json(&json);
        assert_eq!(value["sourceName"], "Custom");
        assert_eq!(value["url"], "https://raw.example/1080.m3u8");
        assert_eq!(
            value["voiceRows"],
            json!([["Custom", "https://raw.example/1080.m3u8"]])
        );
        assert_eq!(value["tracks"], json!([]));
        assert_eq!(
            value["qualities"],
            json!({
                "1080p": "https://raw.example/1080.m3u8",
                "720p": "https://raw.example/720.m3u8"
            })
        );
        assert_eq!(
            value["ladders"],
            json!({
                "https://raw.example/1080.m3u8": {
                    "1080p": "https://raw.example/1080.m3u8",
                    "720p": "https://raw.example/720.m3u8"
                }
            })
        );
    }

    #[test]
    fn collaps_embed_parse_empty_qualities_returns_none() {
        assert!(collaps_embed_parse("collaps", "{}", "{}", movie_html()).is_none());
        assert!(collaps_embed_parse("collaps", "{}", "not json", movie_html()).is_none());
    }

    #[test]
    fn collaps_embed_parse_tolerates_malformed_headers_json() {
        let json = collaps_embed_parse(
            "collaps",
            "not a json object",
            r#"{"Auto":"https://collaps.example/movie/master.m3u8"}"#,
            movie_html(),
        )
        .expect("parse despite bad headers");
        let value = parse_json(&json);
        assert_eq!(value["headers"], json!({}));
    }

    #[test]
    fn parse_generic_embed_turbo_movie_rows_and_ladder() {
        let html = turbo_embed_plain(fixture_movie_config());
        let json = parse_generic_embed(
            "myCustom",
            "custom|",
            "https://embed.example/watch/1",
            &html,
            r#"{"Referer":"https://custom.example/","User-Agent":"CustomUA"}"#,
        )
        .expect("generic turbo movie");
        let value = parse_json(&json);
        assert_eq!(value["sourceName"], "myCustom");
        assert_eq!(value["url"], "https://cdn.example/a1080.mp4");
        assert_eq!(
            value["headers"],
            json!({"Referer": "https://custom.example/", "User-Agent": "CustomUA"})
        );
        assert_eq!(
            value["voiceRows"],
            json!([
                ["Дубляж", "https://cdn.example/a1080.mp4"],
                ["GoShows", "https://cdn.example/b720.mp4"]
            ])
        );
        assert_eq!(
            value["qualities"],
            json!({
                "240p": "https://cdn.example/a240.mp4",
                "1080p": "https://cdn.example/a1080.mp4"
            })
        );
        assert_eq!(value["tracks"], json!([]));
        let ladder_keys: Vec<&str> = value["ladders"]
            .as_object()
            .expect("ladders")
            .keys()
            .map(String::as_str)
            .collect();
        assert_eq!(
            ladder_keys,
            [
                "https://cdn.example/a1080.mp4",
                "https://cdn.example/b720.mp4"
            ]
        );
        assert_eq!(value["headersByUrl"], json!({}));
    }

    #[test]
    fn parse_generic_embed_turbo_serial_prefixes_track_dub_ids() {
        let html = turbo_embed_plain(fixture_serial_config());
        let json = parse_generic_embed(
            "custom",
            "src|",
            "https://embed.example/serial/1",
            &html,
            "{}",
        )
        .expect("generic turbo serial");
        let value = parse_json(&json);
        assert_eq!(value["sourceName"], "custom");
        assert_eq!(value["url"], "https://cdn.example/e1-1080.mp4");
        assert_eq!(
            value["voiceRows"],
            json!([
                ["Дубляж", "https://cdn.example/e1-1080.mp4"],
                ["GoShows", "https://cdn.example/e1b-720.mp4"]
            ])
        );
        assert_eq!(
            value["qualities"],
            json!({
                "720p": "https://cdn.example/e1-720.mp4",
                "1080p": "https://cdn.example/e1-1080.mp4"
            })
        );

        let tracks = value["tracks"].as_array().expect("tracks");
        assert_eq!(tracks.len(), 3);
        assert_eq!(tracks[0]["dubId"], "src|turbo|дубляж");
        assert_eq!(tracks[0]["seasonNumber"], 1);
        assert_eq!(tracks[0]["episodeNumber"], 1);
        assert_eq!(tracks[0]["playerUrl"], "https://cdn.example/e1-1080.mp4");
        assert_eq!(tracks[1]["dubId"], "src|turbo|goshows");
        assert_eq!(tracks[2]["dubId"], "src|turbo|дубляж");
        assert_eq!(tracks[2]["episodeNumber"], 2);
    }

    #[test]
    fn parse_generic_embed_collaps_serial_prefixes_track_dub_ids() {
        let json = parse_generic_embed(
            "myCollaps",
            "pfx|",
            "https://embed.example/collaps/1",
            serial_html(),
            r#"{"Referer":"https://custom.example/"}"#,
        )
        .expect("generic collaps serial");
        let value = parse_json(&json);
        // The Collaps branch capitalizes the source name in Kotlin.
        assert_eq!(value["sourceName"], "MyCollaps");
        assert_eq!(value["url"], "https://collaps.example/e1.m3u8");
        assert_eq!(value["voiceRows"], json!([]));
        let tracks = value["tracks"].as_array().expect("tracks");
        assert_eq!(tracks.len(), 3);
        assert_eq!(tracks[0]["dubId"], "pfx|collaps:0");
        assert_eq!(tracks[1]["dubId"], "pfx|collaps:1");
        assert_eq!(tracks[2]["dubId"], "pfx|collaps:0");
        assert_eq!(
            value["qualities"],
            json!({"Auto": "https://collaps.example/e1.m3u8"})
        );
    }

    #[test]
    fn parse_generic_embed_returns_none_when_turbo_blob_has_no_rows() {
        // The decoded config yields qualities from a bare file field but no
        // `{"title":...}` entries, so turboBlob is present yet rows are empty.
        let html = turbo_embed_plain(r#"{"foo":"[720p]https://cdn.example/x.mp4"}"#);
        assert!(extract_from_embed(&html, "https://embed.example/").is_some());
        assert!(
            parse_generic_embed("custom", "p|", "https://embed.example/", &html, "{}").is_none()
        );
    }

    #[test]
    fn parse_generic_embed_returns_none_without_recognized_stream() {
        assert!(parse_generic_embed(
            "custom",
            "p|",
            "https://embed.example/",
            "<html>nothing</html>",
            "{}"
        )
        .is_none());
        assert!(parse_generic_embed("custom", "p|", "", "", "{}").is_none());
    }

    #[test]
    fn source_parse_json_has_exact_camel_case_shape() {
        let html = turbo_embed_plain(fixture_serial_config());
        let json = parse_generic_embed("custom", "p|", "https://embed.example/", &html, "{}")
            .expect("parse");
        let value = parse_json(&json);
        let keys: Vec<&str> = value
            .as_object()
            .expect("source parse object")
            .keys()
            .map(String::as_str)
            .collect();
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
        assert_eq!(
            track_keys(&value["tracks"][0]),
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
    fn malformed_inputs_never_panic() {
        let inputs = [
            "",
            "<html></html>",
            r#"new Player("!!!!")"#,
            r#"hls: """#,
            "\u{FFFD}\u{0}",
            r#"new Player("aGVsbG8=")"#,
            r#"{"hls":"https://x/y.m3u8"}"#,
        ];
        for html in inputs {
            let _ = turbo_blob(html);
            let _ = extract_from_embed(html, "not a url");
            let _ = extract_from_embed(html, "");
            let _ = collaps_embed_parse("x", "bad", "bad", html);
            let _ = collaps_embed_parse("x", "{}", r#"{"Auto":"https://x/y.m3u8"}"#, html);
            let _ = parse_generic_embed("x", "p|", "", html, "bad");
            let _ = turbo_voice_rows(&[entry("\u{FFFD}", None, &[("720p", "https://x/y.mp4")])]);
            let _ = turbo_serial_tracks(&[entry("x", Some("S01E01"), &[])]);
        }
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
        serde_json::from_str(&read_fixture("parity/collaps/expected.json"))
            .expect("parity/collaps/expected.json должен быть валидным JSON")
    }

    #[test]
    fn collaps_embed_parse_fixtures_match_shared_golden() {
        let expected = load_expected();
        let cases = expected["collapsEmbedParse"]
            .as_array()
            .expect("collapsEmbedParse должен быть массивом");
        assert!(cases.len() >= 4);

        for case in cases {
            let id = case["id"].as_str().expect("id");
            let fixture = case["fixture"].as_str().expect("fixture");
            let html = read_fixture(fixture);
            let type_name = case["typeName"].as_str().expect("typeName");
            let headers_json = case["headers"].to_string();
            let qualities_json = case["qualities"].to_string();

            let actual = collaps_embed_parse(type_name, &headers_json, &qualities_json, &html);
            match &case["expected"] {
                Value::Null => assert!(actual.is_none(), "{id}: ожидался None"),
                want => {
                    let json = actual.unwrap_or_else(|| panic!("{id}: ожидался SourceParse"));
                    let value: Value =
                        serde_json::from_str(&json).expect("валидный SourceParse JSON");
                    assert_eq!(&value, want, "{id}: collaps_embed_parse");
                }
            }
        }
    }

    #[test]
    fn parse_generic_embed_fixtures_match_shared_golden() {
        let expected = load_expected();
        let cases = expected["genericEmbed"]
            .as_array()
            .expect("genericEmbed должен быть массивом");
        assert!(cases.len() >= 3);

        for case in cases {
            let id = case["id"].as_str().expect("id");
            let fixture = case["fixture"].as_str().expect("fixture");
            let html = read_fixture(fixture);
            let source_name = case["sourceName"].as_str().expect("sourceName");
            let dub_id_prefix = case["dubIdPrefix"].as_str().expect("dubIdPrefix");
            let embed_url = case["embedUrl"].as_str().expect("embedUrl");
            let headers_json = case["headers"].to_string();

            let actual =
                parse_generic_embed(source_name, dub_id_prefix, embed_url, &html, &headers_json);
            match &case["expected"] {
                Value::Null => assert!(actual.is_none(), "{id}: ожидался None"),
                want => {
                    let json = actual.unwrap_or_else(|| panic!("{id}: ожидался SourceParse"));
                    let value: Value =
                        serde_json::from_str(&json).expect("валидный SourceParse JSON");
                    assert_eq!(&value, want, "{id}: parse_generic_embed");
                }
            }
        }
    }

    #[test]
    fn broken_and_empty_inputs_are_safe() {
        assert!(collaps_embed_parse("collaps", "{}", "{}", "").is_none());
        assert!(collaps_embed_parse("collaps", "{}", "not json", "<html></html>").is_none());
        assert!(parse_generic_embed("custom", "p|", "", "", "{}").is_none());
        assert!(parse_generic_embed(
            "custom",
            "p|",
            "https://embed.example/",
            "<html>nothing</html>",
            "{}"
        )
        .is_none());

        let html = r#"<script>makePlayer({source:{hls:"https://cdn.example/m.m3u8"}});</script>"#;
        let json = collaps_embed_parse(
            "collaps",
            "not json",
            r#"{"Auto":"https://cdn.example/m.m3u8"}"#,
            html,
        )
        .expect("парсинг с битыми headers");
        let value: Value = serde_json::from_str(&json).expect("валидный JSON");
        assert_eq!(value["headers"], serde_json::json!({}));
    }
}

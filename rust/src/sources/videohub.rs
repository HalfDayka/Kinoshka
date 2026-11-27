#![allow(dead_code)]

//! VideoHUB (cdnvideohub) catalog parser.
//!
//! Mirrors `VideoHubApi.fetchSeriesInternal` / `resolveVideo`: the playlist is a
//! flat episode × voice list keyed by Kinopoisk id, while each `video/{vkId}`
//! response carries the signed MP4 ladder. Network/cache stay in Kotlin; this
//! module only parses already-fetched JSON, so it can run on desktop, Android and
//! in plain unit tests.

use super::{EpisodeTrack, SourceParse};
use indexmap::IndexMap;
use serde_json::Value;
use std::collections::{BTreeMap, HashSet};

/// Player UA is part of the signed-link contract: the resolver and mpv must send
/// exactly the same value. Keep in sync with `VideoHubApi.UA`.
pub const USER_AGENT: &str =
    "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Mobile Safari/537.36";

/// Rows are capped exactly like Kotlin (`tracks.size >= 1500` after insertion).
pub const MAX_TRACKS: usize = 1500;

const LAZY_PREFIX: &str = "videohub://";
const FALLBACK_VOICE: &str = "Оригинал";

/// Field names in `sources` are historical and counter-intuitive: `mpeg2kUrl`
/// is the 4K encode, `mpeg4kUrl` is 2K. Order is the Kotlin insertion order and
/// therefore the order of the quality menu. `mpeg4kUrl`/`mpegQhdUrl` share
/// 1440p, so the first non-empty field wins (`putIfAbsent`).
const VIDEO_FIELDS: [(&str, &str); 9] = [
    ("mpeg2kUrl", "2160p"),
    ("mpeg4kUrl", "1440p"),
    ("mpegQhdUrl", "1440p"),
    ("mpegFullHdUrl", "1080p"),
    ("mpegHighUrl", "720p"),
    ("mpegMediumUrl", "480p"),
    ("mpegLowUrl", "360p"),
    ("mpegLowestUrl", "240p"),
    ("mpegTinyUrl", "144p"),
];

/// True for lazy series rows. Kotlin uses `startsWith(..., ignoreCase = true)`.
pub fn is_lazy_link(url: &str) -> bool {
    url.get(..LAZY_PREFIX.len())
        .map(|prefix| prefix.eq_ignore_ascii_case(LAZY_PREFIX))
        .unwrap_or(false)
}

/// Extracts the trimmed vkId from a lazy row. Unlike the historical Kotlin
/// `substringAfter`, the scheme check is case-insensitive.
pub fn lazy_vk_id(link: &str) -> Option<&str> {
    if !is_lazy_link(link) {
        return None;
    }
    let vk_id = link[LAZY_PREFIX.len()..].trim();
    if vk_id.is_empty() {
        None
    } else {
        Some(vk_id)
    }
}

/// Kotlin `voiceTitle`: trims both parts, drops service markers, de-duplicates
/// equal parts and joins with `" • "`; falls back to `"Оригинал"`.
pub fn voice_title(studio: &str, voice_type: &str) -> String {
    let mut parts: Vec<&str> = Vec::with_capacity(2);
    for raw in [studio, voice_type] {
        let part = raw.trim();
        if part.is_empty() || is_service_voice(part) {
            continue;
        }
        if !parts.contains(&part) {
            parts.push(part);
        }
    }
    if parts.is_empty() {
        FALLBACK_VOICE.to_string()
    } else {
        parts.join(" • ")
    }
}

fn is_service_voice(value: &str) -> bool {
    let lower = value.to_lowercase();
    matches!(
        lower.as_str(),
        "неизвестный" | "не требуется" | "без перевода" | "unknown"
    )
}

fn headers() -> BTreeMap<String, String> {
    BTreeMap::from([("User-Agent".to_string(), USER_AGENT.to_string())])
}

/// Parses an already-fetched playlist.
///
/// Series: produces lazy `videohub://{vkId}` rows, one track per
/// (episode × voice), preserving playlist order. Movies cannot be converted to
/// `SourceParse` without resolving every voice over the network, so this pure
/// parser returns `None` for them; the Kotlin network path stays authoritative.
pub fn parse_playlist(root: &Value, is_series: bool) -> Option<SourceParse> {
    let serial = opt_bool(root, "isSerial", false);
    if !is_series || !serial {
        return None;
    }
    let items = root.get("items")?.as_array()?;

    let mut voice_rows: Vec<(String, String)> = Vec::new();
    let mut tracks: Vec<EpisodeTrack> = Vec::new();
    let mut first_link: Option<String> = None;

    for item in items {
        let vk_id = opt_string(item, "vkId").trim().to_string();
        if vk_id.is_empty() {
            continue;
        }
        let season = opt_i64(item, "season", 0);
        if season <= 0 {
            continue;
        }
        let episode = opt_i64(item, "episode", 0);
        if episode <= 0 {
            continue;
        }

        let studio = opt_string(item, "voiceStudio").trim().to_string();
        let voice_type = opt_string(item, "voiceType").trim().to_string();
        let title = voice_title(&studio, &voice_type);
        let dub_id = format!("videohub|{studio}|{voice_type}");
        let link = format!("{LAZY_PREFIX}{vk_id}");

        if !voice_rows.iter().any(|(existing, _)| existing == &title) {
            voice_rows.push((title.clone(), link.clone()));
        }
        tracks.push(EpisodeTrack {
            dub_id,
            dub_title: title,
            season_number: season,
            episode_number: episode,
            title: None,
            player_url: link.clone(),
        });
        if first_link.is_none() {
            first_link = Some(link);
        }
        if tracks.len() >= MAX_TRACKS {
            break;
        }
    }

    let first_url = first_link?;
    let headers = headers();
    let mut seen_urls = HashSet::new();
    let mut headers_by_url = BTreeMap::new();
    for track in &tracks {
        if seen_urls.insert(track.player_url.clone()) {
            headers_by_url.insert(track.player_url.clone(), headers.clone());
        }
    }

    Some(SourceParse {
        source_name: "VideoHub".to_string(),
        url: first_url.clone(),
        headers: headers.clone(),
        qualities: BTreeMap::from([("Auto".to_string(), first_url)]),
        voice_rows,
        tracks,
        ladders: BTreeMap::new(),
        headers_by_url,
    })
}

/// Parses a `video/{vkId}` response into the ordered quality ladder.
/// Only `https://` sources are accepted; an empty ladder becomes `None`.
pub fn parse_video(root: &Value) -> Option<IndexMap<String, String>> {
    let sources = root.get("sources")?.as_object()?;
    let mut qualities = IndexMap::new();
    for (field, quality) in VIDEO_FIELDS {
        let value = sources
            .get(field)
            .map(|value| value.as_str().unwrap_or_default())
            .unwrap_or_default()
            .trim();
        let is_https = value
            .get(..8)
            .map(|prefix| prefix.eq_ignore_ascii_case("https://"))
            .unwrap_or(false);
        if is_https {
            qualities
                .entry(quality.to_string())
                .or_insert_with(|| value.to_string());
        }
    }
    if qualities.is_empty() {
        None
    } else {
        Some(qualities)
    }
}

/// Kotlin `maxByOrNull { key.removeSuffix("p").toIntOrNull() ?: 0 }`.
/// Ties keep the first inserted key, matching Kotlin's strict `>` comparison.
pub fn best_quality_key(qualities: &IndexMap<String, String>) -> Option<&str> {
    let mut best: Option<(&str, i32)> = None;
    for key in qualities.keys() {
        // Kotlin `removeSuffix("p")` leaves keys without the suffix intact.
        let numeric = key.strip_suffix('p').unwrap_or(key);
        let height = numeric.parse::<i32>().unwrap_or(0);
        match best {
            None => best = Some((key.as_str(), height)),
            Some((_, best_height)) if height > best_height => {
                best = Some((key.as_str(), height));
            }
            _ => {}
        }
    }
    best.map(|(key, _)| key)
}

fn opt_string(value: &Value, key: &str) -> String {
    match value.get(key) {
        Some(Value::String(string)) => string.clone(),
        Some(Value::Null) | None => String::new(),
        Some(other) => other.to_string(),
    }
}

fn opt_i64(value: &Value, key: &str, default: i64) -> i64 {
    match value.get(key) {
        // JSONObject.optInt accepts any Number and truncates doubles.
        Some(Value::Number(number)) => number
            .as_i64()
            .or_else(|| number.as_f64().map(|number| number as i64))
            .unwrap_or(default),
        Some(Value::String(string)) => string.trim().parse::<i64>().unwrap_or(default),
        _ => default,
    }
}

fn opt_bool(value: &Value, key: &str, default: bool) -> bool {
    match value.get(key) {
        Some(Value::Bool(flag)) => *flag,
        Some(Value::String(string)) => string.trim().eq_ignore_ascii_case("true"),
        _ => default,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn filters_service_voice_markers_and_joins_parts() {
        assert_eq!(
            voice_title("AniDUB", "Многоголосый"),
            "AniDUB • Многоголосый"
        );
        assert_eq!(voice_title("  AniDUB  ", " AniDUB "), "AniDUB");
        assert_eq!(voice_title("", "не требуется"), "Оригинал");
        assert_eq!(voice_title("", "Без перевода"), "Оригинал");
        assert_eq!(voice_title("", "Unknown"), "Оригинал");
        assert_eq!(voice_title("", "неизвестный"), "Оригинал");
        assert_eq!(voice_title("", "  "), "Оригинал");
    }

    #[test]
    fn lazy_prefix_is_case_insensitive() {
        assert!(is_lazy_link("videohub://123"));
        assert!(is_lazy_link("VIDEOHUB://123"));
        assert!(is_lazy_link("VideoHub://123"));
        assert!(!is_lazy_link(" videohub://123"));
        assert!(!is_lazy_link("videohub:123"));
        assert!(!is_lazy_link(""));
        assert_eq!(lazy_vk_id("VIDEOHUB:// 123 "), Some("123"));
        assert_eq!(lazy_vk_id("videohub://"), None);
        assert_eq!(lazy_vk_id("https://cdn/x.mp4"), None);
    }

    #[test]
    fn series_playlist_matches_kotlin_shape() {
        let root = json!({
            "titleName": "Тест",
            "isSerial": true,
            "items": [
                {
                    "vkId": " v1 ",
                    "season": 1,
                    "episode": 1,
                    "voiceStudio": "AniDUB",
                    "voiceType": "Многоголосый"
                },
                {
                    "vkId": "v2",
                    "season": 1,
                    "episode": 1,
                    "voiceStudio": " AniDUB ",
                    "voiceType": "Многоголосый"
                },
                {
                    "vkId": "v3",
                    "season": 1,
                    "episode": 2,
                    "voiceStudio": "",
                    "voiceType": "не требуется"
                },
                {"vkId": "", "season": 1, "episode": 1},
                {"vkId": "v4", "season": 0, "episode": 1},
                {"vkId": "v5", "season": 1, "episode": 0},
                {
                    "vkId": "v6",
                    "season": 2,
                    "episode": 3,
                    "voiceStudio": "AniDUB",
                    "voiceType": "unknown"
                }
            ]
        });

        let parse = parse_playlist(&root, true).expect("series parse");
        assert_eq!(parse.source_name, "VideoHub");
        assert_eq!(parse.url, "videohub://v1");
        assert_eq!(parse.headers["User-Agent"], USER_AGENT);
        assert_eq!(
            parse.qualities,
            BTreeMap::from([("Auto".to_string(), "videohub://v1".to_string())])
        );
        assert_eq!(
            parse.voice_rows,
            vec![
                (
                    "AniDUB • Многоголосый".to_string(),
                    "videohub://v1".to_string()
                ),
                ("Оригинал".to_string(), "videohub://v3".to_string()),
                ("AniDUB".to_string(), "videohub://v6".to_string()),
            ]
        );
        assert_eq!(parse.tracks.len(), 4);
        assert_eq!(parse.tracks[0].dub_id, "videohub|AniDUB|Многоголосый");
        assert_eq!(parse.tracks[1].dub_id, "videohub|AniDUB|Многоголосый");
        assert_eq!(parse.tracks[2].dub_id, "videohub||не требуется");
        assert_eq!(parse.tracks[3].dub_id, "videohub|AniDUB|unknown");
        assert_eq!(parse.tracks[3].season_number, 2);
        assert_eq!(parse.tracks[3].episode_number, 3);
        assert!(parse.tracks.iter().all(|track| track.title.is_none()));
        assert_eq!(parse.headers_by_url.len(), 4);
        assert_eq!(
            parse.headers_by_url["videohub://v1"]["User-Agent"],
            USER_AGENT
        );
        assert!(parse.ladders.is_empty());
    }

    #[test]
    fn series_playlist_limits_tracks_to_1500() {
        let items: Vec<Value> = (0..1501)
            .map(|index| {
                json!({
                    "vkId": format!("v{index}"),
                    "season": 1,
                    "episode": index + 1,
                    "voiceStudio": "AniDUB",
                    "voiceType": "Многоголосый"
                })
            })
            .collect();
        let root = json!({"isSerial": true, "items": items});

        let parse = parse_playlist(&root, true).expect("series parse");
        assert_eq!(parse.tracks.len(), 1500);
        assert_eq!(parse.url, "videohub://v0");
        assert_eq!(parse.tracks[1499].player_url, "videohub://v1499");
        assert_eq!(parse.headers_by_url.len(), 1500);
        assert_eq!(parse.voice_rows.len(), 1);
    }

    #[test]
    fn movie_playlist_has_no_pure_source_parse() {
        let root = json!({
            "isSerial": false,
            "items": [{"vkId": "v1", "voiceStudio": "AniDUB", "voiceType": "Дубляж"}]
        });
        assert!(parse_playlist(&root, false).is_none());
        assert!(parse_playlist(&root, true).is_none());
        assert!(parse_playlist(&json!({"isSerial": true}), true).is_none());
        assert!(parse_playlist(&json!({"isSerial": true, "items": []}), true).is_none());
    }

    #[test]
    fn video_ladder_uses_legacy_field_mapping_and_first_1440p() {
        let root = json!({
            "sources": {
                "mpeg2kUrl": " https://cdn/2160.mp4 ",
                "mpeg4kUrl": "https://cdn/1440-first.mp4",
                "mpegQhdUrl": "https://cdn/1440-second.mp4",
                "mpegFullHdUrl": "http://cdn/1080.mp4",
                "mpegHighUrl": "HTTPS://CDN/720.mp4",
                "mpegMediumUrl": "",
                "mpegLowUrl": "https://cdn/360.mp4",
                "mpegLowestUrl": "https://cdn/240.mp4",
                "mpegTinyUrl": "https://cdn/144.mp4"
            }
        });

        let ladder = parse_video(&root).expect("video ladder");
        assert_eq!(
            ladder.keys().map(String::as_str).collect::<Vec<_>>(),
            ["2160p", "1440p", "720p", "360p", "240p", "144p"]
        );
        assert_eq!(ladder["2160p"], "https://cdn/2160.mp4");
        assert_eq!(ladder["1440p"], "https://cdn/1440-first.mp4");
        assert_eq!(ladder["720p"], "HTTPS://CDN/720.mp4");
        assert!(!ladder.contains_key("1080p"));
    }

    #[test]
    fn video_ladder_is_none_for_empty_or_non_https_sources() {
        assert!(parse_video(&json!({"sources": {}})).is_none());
        assert!(parse_video(&json!({"sources": {"mpegHighUrl": "http://cdn/x.mp4"}})).is_none());
        assert!(parse_video(&json!({"sources": null})).is_none());
        assert!(parse_video(&json!({})).is_none());
    }

    #[test]
    fn best_quality_key_picks_highest_numeric_height_and_first_tie() {
        let ladder = IndexMap::from([
            ("1080p".to_string(), "a".to_string()),
            ("720p".to_string(), "b".to_string()),
            ("2160p".to_string(), "c".to_string()),
        ]);
        assert_eq!(best_quality_key(&ladder), Some("2160p"));

        let tie = IndexMap::from([
            ("1080".to_string(), "a".to_string()),
            ("1080p".to_string(), "b".to_string()),
        ]);
        assert_eq!(best_quality_key(&tie), Some("1080"));

        let auto = IndexMap::from([("Auto".to_string(), "a".to_string())]);
        assert_eq!(best_quality_key(&auto), Some("Auto"));

        let empty = IndexMap::new();
        assert_eq!(best_quality_key(&empty), None);
    }
}

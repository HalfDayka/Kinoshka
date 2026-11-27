#![allow(dead_code)]

//! Alloha catalog parser (api.alloha.tv).
//!
//! Playback of Alloha iframes still uses the Android WebView harvester; this
//! module owns the pure catalog shape: translations, seasons/episodes, voice
//! rows and iframe ladders. Mirrors `AllohaApi.parseCatalog`.

use super::{EpisodeTrack, SourceParse};
use serde_json::Value;
use std::collections::BTreeMap;

/// True for Alloha's protected iframe pages. The player host rotates, but the
/// `token_movie` query and `stravers.live` host are stable markers.
pub fn is_alloha_iframe(url: &str) -> bool {
    if url.to_ascii_lowercase().contains("token_movie=") {
        return true;
    }
    url::Url::parse(url)
        .ok()
        .and_then(|parsed| parsed.host_str().map(|host| host.to_ascii_lowercase()))
        .map(|host| host.contains("stravers.live"))
        .unwrap_or(false)
}

/// Alloha marks original-audio rows as "не требуется"; users expect "Оригинал".
pub fn normalize_translation_name(raw: &str) -> String {
    let name = raw.trim();
    match name.to_lowercase().as_str() {
        "" | "не требуется" | "none" | "null" | "-" => "Оригинал".to_string(),
        _ => name.to_string(),
    }
}

/// Pure parser; returns None for non-success/empty payloads.
pub fn parse_catalog(kinopoisk_id: i32, root: &Value) -> Option<SourceParse> {
    if !root
        .get("status")
        .and_then(Value::as_str)
        .map(|status| status.eq_ignore_ascii_case("success"))
        .unwrap_or(false)
    {
        return None;
    }
    let data = root.get("data")?.as_object()?;

    let mut voice_rows: Vec<(String, String)> = Vec::new();
    let mut ladders: BTreeMap<String, BTreeMap<String, String>> = BTreeMap::new();
    let mut tracks: Vec<EpisodeTrack> = Vec::new();

    let add_link = |name: &str, iframe: &str,
                        voice_rows: &mut Vec<(String, String)>,
                        ladders: &mut BTreeMap<String, BTreeMap<String, String>>| {
        if iframe.is_empty() {
            return;
        }
        let clean_name = normalize_translation_name(name);
        if !clean_name.trim().is_empty()
            && !voice_rows.iter().any(|(existing, _)| existing == &clean_name)
        {
            voice_rows.push((clean_name, iframe.to_string()));
        }
        ladders
            .entry(iframe.to_string())
            .or_insert_with(|| BTreeMap::from([("Auto".to_string(), iframe.to_string())]));
    };

    // Movies (and whole-title series links): one iframe per translation.
    if let Some(translations) = data.get("translation_iframe").and_then(Value::as_object) {
        for (key, translation) in translations {
            let Some(translation) = translation.as_object() else {
                continue;
            };
            let Some(iframe) = translation
                .get("iframe")
                .and_then(Value::as_str)
                .filter(|url| url.starts_with("http"))
            else {
                continue;
            };
            let name = normalize_translation_name(
                translation.get("name").and_then(Value::as_str).unwrap_or(""),
            );
            let fallback = format!("Alloha {key}");
            add_link(
                if name.is_empty() { &fallback } else { &name },
                iframe,
                &mut voice_rows,
                &mut ladders,
            );
        }
    }

    // Series: season -> episode -> translation; every row carries its iframe.
    if let Some(seasons) = data.get("seasons").and_then(Value::as_object) {
        for (season_key, season) in seasons {
            let Some(season) = season.as_object() else {
                continue;
            };
            let season_number = season
                .get("season")
                .and_then(Value::as_i64)
                .or_else(|| season_key.parse::<i64>().ok())
                .unwrap_or(1);
            let Some(episodes) = season.get("episodes").and_then(Value::as_object) else {
                continue;
            };
            for (episode_key, episode) in episodes {
                let Some(episode) = episode.as_object() else {
                    continue;
                };
                let episode_number = episode
                    .get("episode")
                    .and_then(Value::as_i64)
                    .or_else(|| episode_key.parse::<i64>().ok())
                    .unwrap_or(1);
                let Some(translations) = episode.get("translation").and_then(Value::as_object)
                else {
                    continue;
                };
                for (translation_key, translation) in translations {
                    let Some(translation) = translation.as_object() else {
                        continue;
                    };
                    let Some(iframe) = translation
                        .get("iframe")
                        .and_then(Value::as_str)
                        .filter(|url| url.starts_with("http"))
                    else {
                        continue;
                    };
                    let name = normalize_translation_name(
                        translation
                            .get("translation")
                            .and_then(Value::as_str)
                            .unwrap_or(""),
                    );
                    let name = if name.is_empty() {
                        format!("Alloha {translation_key}")
                    } else {
                        name
                    };
                    add_link(&name, iframe, &mut voice_rows, &mut ladders);
                    tracks.push(EpisodeTrack {
                        dub_id: format!("alloha|{translation_key}"),
                        dub_title: name,
                        season_number,
                        episode_number,
                        title: episode
                            .get("title")
                            .and_then(Value::as_str)
                            .filter(|title| !title.is_empty())
                            .map(str::to_string),
                        player_url: iframe.to_string(),
                    });
                }
            }
        }
    }

    // Single-link fallback: some movie entries expose only the default dub.
    if voice_rows.is_empty() && tracks.is_empty() {
        let iframe = data
            .get("iframe")
            .and_then(Value::as_str)
            .filter(|url| url.starts_with("http"))?;
        let name = data.get("name").and_then(Value::as_str).unwrap_or("");
        let name = if name.is_empty() { "Alloha" } else { name };
        add_link(name, iframe, &mut voice_rows, &mut ladders);
    }

    let first_url = tracks
        .first()
        .map(|track| track.player_url.clone())
        .or_else(|| voice_rows.first().map(|(_, url)| url.clone()))?;

    // `distinctBy(dubId to (season to episode))` in Kotlin: keep the first
    // occurrence, then stable-sort by season/episode.
    let mut seen = std::collections::HashSet::new();
    tracks.retain(|track| {
        seen.insert((
            track.dub_id.clone(),
            track.season_number,
            track.episode_number,
        ))
    });
    tracks.sort_by_key(|track| (track.season_number, track.episode_number));

    let qualities = ladders
        .get(&first_url)
        .cloned()
        .unwrap_or_else(|| BTreeMap::from([("Auto".to_string(), first_url.clone())]));

    let _ = kinopoisk_id;
    Some(SourceParse {
        source_name: "Alloha".to_string(),
        url: first_url,
        headers: BTreeMap::new(),
        qualities,
        voice_rows,
        tracks,
        ladders,
        headers_by_url: BTreeMap::new(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn detects_iframes() {
        assert!(is_alloha_iframe(
            "https://host/player?token_movie=abc&id=1"
        ));
        assert!(is_alloha_iframe("https://stravers.live/player/1"));
        assert!(!is_alloha_iframe("https://cdn.example/video.m3u8"));
    }

    #[test]
    fn normalizes_original_audio() {
        assert_eq!(normalize_translation_name("не требуется"), "Оригинал");
        assert_eq!(normalize_translation_name("  "), "Оригинал");
        assert_eq!(normalize_translation_name("AniDUB"), "AniDUB");
    }

    #[test]
    fn parses_series_tracks_and_movie_fallback() {
        let root = json!({
            "status": "success",
            "data": {
                "seasons": {
                    "1": {
                        "season": 1,
                        "episodes": {
                            "1": {
                                "episode": 1,
                                "title": "Pilot",
                                "translation": {
                                    "10": {
                                        "translation": "AniDUB",
                                        "iframe": "https://stravers.live/player/10"
                                    },
                                    "0": {
                                        "translation": "не требуется",
                                        "iframe": "https://stravers.live/player/orig"
                                    }
                                }
                            }
                        }
                    }
                }
            }
        });
        let parse = parse_catalog(42, &root).expect("series parse");
        assert_eq!(parse.source_name, "Alloha");
        assert!(parse.url.starts_with("https://stravers.live/player/"));
        assert_eq!(parse.tracks.len(), 2);
        assert!(parse
            .tracks
            .iter()
            .all(|track| track.season_number == 1 && track.episode_number == 1));
        assert!(parse
            .tracks
            .iter()
            .any(|track| track.title.as_deref() == Some("Pilot")));
        assert!(parse.tracks.iter().any(|t| t.dub_title == "Оригинал"));
        assert_eq!(
            parse.qualities.get("Auto").map(String::as_str),
            Some(parse.url.as_str())
        );

        let movie = json!({
            "status": "success",
            "data": {"iframe": "https://stravers.live/movie", "name": "Фильм"}
        });
        let parse = parse_catalog(7, &movie).expect("movie parse");
        assert_eq!(parse.url, "https://stravers.live/movie");
        assert_eq!(parse.voice_rows, vec![("Фильм".to_string(), "https://stravers.live/movie".to_string())]);
    }

    #[test]
    fn rejects_failed_status_and_empty_payload() {
        assert!(parse_catalog(1, &json!({"status": "error"})).is_none());
        assert!(parse_catalog(1, &json!({"status": "success", "data": {}})).is_none());
    }
}

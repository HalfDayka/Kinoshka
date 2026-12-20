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

#[cfg(test)]
mod fixture_tests {
    use super::*;
    use serde_json::Value;
    use std::collections::HashSet;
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
        serde_json::from_str(&read_fixture("parity/alloha/expected.json"))
            .expect("parity/alloha/expected.json должен быть валидным JSON")
    }

    /// Golden-поле может быть точным значением или списком допустимых вариантов,
    /// когда результат зависит от неопределённого порядка ключей JSON-объекта.
    fn assert_matches_expected(actual: &Value, expected: &Value, label: &str) {
        if let Some(allowed) = expected.as_array() {
            assert!(
                allowed.iter().any(|candidate| candidate == actual),
                "{label}: {actual} не входит в допустимые варианты {allowed:?}"
            );
        } else {
            assert_eq!(actual, expected, "{label}");
        }
    }

    #[test]
    fn fixture_catalogs_match_shared_golden() {
        let expected = load_expected();
        let source_name = expected["sourceName"]
            .as_str()
            .expect("expected sourceName");
        let fixtures = expected["fixtures"]
            .as_object()
            .expect("expected fixtures object");
        // 7 catalog fixtures + отдельно проверяемый iframe_cases.json = 8 файлов Alloha.
        assert_eq!(fixtures.len(), 7, "ожидалось 7 Alloha-каталогов");

        for (name, want) in fixtures {
            let body = read_fixture(&format!("sources/alloha/{name}"));
            let parsed = serde_json::from_str::<Value>(&body)
                .ok()
                .and_then(|root| parse_catalog(101, &root));

            if want["parsed"].as_bool() == Some(false) {
                assert!(parsed.is_none(), "{name}: ожидался None");
                continue;
            }

            let parse = parsed.unwrap_or_else(|| panic!("{name}: ожидался SourceParse"));
            let actual = serde_json::to_value(&parse).expect("SourceParse сериализуется");
            assert_eq!(
                actual["sourceName"].as_str(),
                Some(source_name),
                "{name}: sourceName"
            );
            assert_matches_expected(&actual["url"], &want["url"], &format!("{name}: url"));
            assert_eq!(actual["headers"], want["headers"], "{name}: headers");
            assert_matches_expected(
                &actual["qualities"],
                &want["qualities"],
                &format!("{name}: qualities"),
            );
            assert_eq!(actual["ladders"], want["ladders"], "{name}: ladders");
            assert_eq!(
                actual["headersByUrl"], want["headersByUrl"],
                "{name}: headersByUrl"
            );
            assert_eq!(actual["tracks"], want["tracks"], "{name}: tracks");

            let actual_rows = actual["voiceRows"]
                .as_array()
                .expect("voiceRows должен быть массивом");
            let expected_rows = want["voiceRows"]
                .as_array()
                .expect("ожидаемые voiceRows должны быть массивом");
            assert_eq!(
                actual_rows.len(),
                expected_rows.len(),
                "{name}: количество озвучек"
            );
            let mut seen_titles = HashSet::new();
            for (index, expected_row) in expected_rows.iter().enumerate() {
                let expected_pair = expected_row
                    .as_array()
                    .unwrap_or_else(|| panic!("{name}: voiceRows[{index}] не пара"));
                assert_eq!(expected_pair.len(), 2, "{name}: voiceRows[{index}]");
                let title = expected_pair[0]
                    .as_str()
                    .unwrap_or_else(|| panic!("{name}: voiceRows[{index}] title"));
                let allowed = expected_pair[1]
                    .as_array()
                    .unwrap_or_else(|| panic!("{name}: voiceRows[{index}] allowed urls"));
                assert!(
                    !allowed.is_empty(),
                    "{name}: voiceRows[{index}] пустой allowed list"
                );
                let actual_pair = actual_rows[index]
                    .as_array()
                    .unwrap_or_else(|| panic!("{name}: native voiceRows[{index}] не пара"));
                assert_eq!(actual_pair.len(), 2, "{name}: native voiceRows[{index}]");
                assert_eq!(
                    actual_pair[0].as_str(),
                    Some(title),
                    "{name}: порядок voiceRows[{index}]"
                );
                let url = actual_pair[1]
                    .as_str()
                    .unwrap_or_else(|| panic!("{name}: native voiceRows[{index}] URL"));
                assert!(
                    allowed.iter().any(|candidate| candidate.as_str() == Some(url)),
                    "{name}: voiceRows[{index}] URL '{url}' не входит в golden-варианты"
                );
                assert!(
                    seen_titles.insert(title.to_string()),
                    "{name}: дублирующийся title '{title}'"
                );
            }
        }
    }

    #[test]
    fn normalize_names_match_shared_golden() {
        let expected = load_expected();
        let cases = expected["normalizeName"]
            .as_array()
            .expect("ожидаемый normalizeName массив");
        assert!(!cases.is_empty());
        for case in cases {
            let raw = case["raw"].as_str().expect("raw");
            let want = case["expected"].as_str().expect("expected");
            assert_eq!(normalize_translation_name(raw), want, "normalize({raw:?})");
        }
    }

    #[test]
    fn iframe_cases_fixture_matches_native_marker_contract() {
        let root: Value = serde_json::from_str(&read_fixture("sources/alloha/iframe_cases.json"))
            .expect("iframe_cases.json должен быть валидным JSON");
        let cases = root["cases"].as_array().expect("cases массив");
        assert_eq!(cases.len(), 13);
        for case in cases {
            let raw_url = case["url"].as_str().expect("url");
            let expected = case["expected"].as_bool().expect("expected");
            let reason = case["reason"].as_str().unwrap_or("");
            let lower = raw_url.to_ascii_lowercase();
            let has_stable_marker = lower.contains("token_movie=")
                || url::Url::parse(raw_url)
                    .ok()
                    .and_then(|parsed| parsed.host_str().map(|host| host.to_ascii_lowercase()))
                    .map(|host| host.contains("stravers.live"))
                    .unwrap_or(false);
            let native = is_alloha_iframe(raw_url);
            if has_stable_marker {
                assert!(
                    native,
                    "нативный stable marker должен срабатывать для {raw_url}"
                );
            } else {
                assert!(
                    !native,
                    "без stable marker нативный детектор должен возвращать false: {raw_url}"
                );
            }
            if expected && !has_stable_marker {
                assert!(
                    reason.contains("host contains alloha") || reason.contains("rotating host"),
                    "ожидался Kotlin-эвристический true для {raw_url}: {reason}"
                );
            }
            let media_hint = [".m3u8", ".mp4", "/manifest"]
                .iter()
                .any(|hint| lower.contains(hint));
            if !expected && has_stable_marker {
                assert!(
                    media_hint,
                    "false-кейс со stable marker должен быть media URL, отсекаемым Kotlin: {raw_url}"
                );
            }
        }
    }
}

#![allow(dead_code)]

//! VideoCDN parser (svetacdn/cdnmovies backend).
//!
//! Mirrors `WebmasterStreamSources.parseVideocdnFiles` / `parseVideocdnQualityList`.
//! The API returns JSON; the `files` attribute is a two-layer entity-encoded
//! payload produced by Lampa. No network here: callers fetch the embed/API and
//! pass strings in.

use indexmap::IndexMap;
use once_cell::sync::Lazy;
use regex::Regex;
use serde_json::Value;

static QUALITY_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\[(\d{3,4})p\](.+)").expect("valid videocdn quality regex"));
static NUMERIC_ENTITY_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"&#(\d+);").expect("valid numeric entity regex"));

/// Per translation id -> folder key (`""` for a movie/null key) -> ordered
/// quality ladder. `IndexMap` preserves the upstream order: episode folder ids
/// are not lexicographically ordered (`1_10` must stay after `1_2`).
pub type VideocdnFiles = IndexMap<String, IndexMap<String, Vec<(String, String)>>>;

/// `"[1080p]//host/a.mp4 or https://backup/a.mp4,[720p]..."` -> ordered ladder.
/// Protocol-relative URLs are pinned to https; malformed/empty entries skipped;
/// the first URL for a quality wins.
pub fn parse_quality_list(raw: &str) -> Vec<(String, String)> {
    let mut out: Vec<(String, String)> = Vec::new();
    for segment in raw.split(',') {
        let Some(captures) = QUALITY_RE.captures(segment.trim()) else {
            continue;
        };
        let quality = format!("{}p", &captures[1]);
        let mut url = captures[2].trim().to_string();
        if let Some((first, _)) = url.split_once(" or ") {
            url = first.trim().to_string();
        }
        let url = normalize_protocol_url(&url);
        if !url.is_empty() && !out.iter().any(|(existing, _)| existing == &quality) {
            out.push((quality, url));
        }
    }
    out
}

/// Parses the `files` attribute payload. Values are entity-encoded JSON strings
/// (the second Lampa layer); translation `0` is intentionally ignored.
pub fn parse_files(files_value: &str) -> VideocdnFiles {
    let decoded = files_value.replace("&quot;", "\"");
    let Ok(outer) = serde_json::from_str::<Value>(&decoded) else {
        return VideocdnFiles::new();
    };
    let Some(outer) = outer.as_object() else {
        return VideocdnFiles::new();
    };

    let mut result = VideocdnFiles::new();
    for (translation_id, raw) in outer {
        if translation_id == "0" {
            continue;
        }
        let Some(raw) = raw.as_str() else {
            continue;
        };
        let inner = entity_decode(raw);
        let Ok(Value::Array(items)) = serde_json::from_str::<Value>(&inner) else {
            continue;
        };
        let mut by_folder: IndexMap<String, Vec<(String, String)>> = IndexMap::new();
        for item in &items {
            let Some(item) = item.as_object() else {
                continue;
            };
            if let Some(folders) = item.get("folder").and_then(Value::as_array) {
                for folder in folders {
                    let Some(folder) = folder.as_object() else {
                        continue;
                    };
                    let ladder = folder
                        .get("file")
                        .and_then(Value::as_str)
                        .map(parse_quality_list)
                        .unwrap_or_default();
                    if ladder.is_empty() {
                        continue;
                    }
                    let key = folder
                        .get("id")
                        .and_then(Value::as_str)
                        .unwrap_or("")
                        .trim()
                        .to_string();
                    by_folder.insert(key, ladder);
                }
            } else {
                let ladder = item
                    .get("file")
                    .and_then(Value::as_str)
                    .map(parse_quality_list)
                    .unwrap_or_default();
                if ladder.is_empty() {
                    continue;
                }
                let key = item
                    .get("id")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .trim()
                    .to_string();
                by_folder.insert(key, ladder);
            }
        }
        if !by_folder.is_empty() {
            result.insert(translation_id.clone(), by_folder);
        }
    }
    result
}

/// "1_2" -> (1, 2); None when the folder id carries no season/episode.
pub fn parse_folder_key(key: &str) -> Option<(u32, u32)> {
    let (season, episode) = key.split_once('_')?;
    if episode.contains('_') {
        return None;
    }
    Some((season.parse().ok()?, episode.parse().ok()?))
}

fn normalize_protocol_url(url: &str) -> String {
    if let Some(rest) = url.strip_prefix("//") {
        format!("https://{rest}")
    } else if url.starts_with("http") {
        url.to_string()
    } else {
        String::new()
    }
}

fn entity_decode(value: &str) -> String {
    let with_numeric =
        NUMERIC_ENTITY_RE.replace_all(value, |captures: &regex::Captures<'_>| {
            captures[1]
                .parse::<u32>()
                .ok()
                .and_then(char::from_u32)
                .map(|character| character.to_string())
                .unwrap_or_default()
        });
    with_numeric
        .replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&#39;", "'")
        .replace("&amp;", "&")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_ordered_ladder_and_first_or_alternative() {
        let raw = "[1080p]//cdn.example/movie/1080.mp4 or https://backup/1080.mp4,\
                   [720p]https://cdn.example/720.mp4,[480p]//cdn.example/480.mp4";
        assert_eq!(
            parse_quality_list(raw),
            vec![
                (
                    "1080p".to_string(),
                    "https://cdn.example/movie/1080.mp4".to_string()
                ),
                (
                    "720p".to_string(),
                    "https://cdn.example/720.mp4".to_string()
                ),
                (
                    "480p".to_string(),
                    "https://cdn.example/480.mp4".to_string()
                ),
            ]
        );
    }

    #[test]
    fn skips_bad_entries_and_duplicates() {
        let raw = "garbage,[720p]https://a/720.mp4,[720p]https://b/720.mp4,[1080p]ftp://x";
        assert_eq!(
            parse_quality_list(raw),
            vec![("720p".to_string(), "https://a/720.mp4".to_string())]
        );
    }

    #[test]
    fn parses_movie_and_folder_payloads() {
        let inner = serde_json::json!([
            {"id": "", "file": "[1080p]https://cdn/movie.mp4"},
            {"folder": [
                {"id": "1_1", "file": "[720p]https://cdn/s1e1.mp4"},
                {"id": "1_2", "file": "[1080p]https://cdn/s1e2.mp4"}
            ]}
        ])
        .to_string();
        let outer = serde_json::json!({
            "0": "ignored",
            "42": inner,
            "43": "not json"
        })
        .to_string();
        // The real payload is entity-encoded; emulate that second layer.
        let encoded = outer.replace('"', "&quot;");
        let files = parse_files(&encoded);
        assert_eq!(files.len(), 1);
        let translation = &files["42"];
        assert_eq!(translation.len(), 3);
        assert_eq!(
            translation["1_1"],
            vec![("720p".to_string(), "https://cdn/s1e1.mp4".to_string())]
        );
        assert_eq!(
            translation["1_2"],
            vec![("1080p".to_string(), "https://cdn/s1e2.mp4".to_string())]
        );
    }

    #[test]
    fn preserves_upstream_translation_and_folder_order() {
        let inner = serde_json::json!([
            {"folder": [
                {"id": "1_10", "file": "[720p]https://cdn/e10.mp4"},
                {"id": "1_2", "file": "[720p]https://cdn/e2.mp4"}
            ]}
        ])
        .to_string();
        let other = serde_json::json!([
            {"id": "", "file": "[1080p]https://cdn/movie.mp4"}
        ])
        .to_string();
        // Deliberately non-lexicographic order: 700 before 699, 1_10 before 1_2.
        let outer = serde_json::json!({"700": inner, "699": other}).to_string();
        let files = parse_files(&outer.replace('"', "&quot;"));

        assert_eq!(
            files.keys().map(String::as_str).collect::<Vec<_>>(),
            ["700", "699"]
        );
        let folders = &files["700"];
        assert_eq!(
            folders.keys().map(String::as_str).collect::<Vec<_>>(),
            ["1_10", "1_2"]
        );
    }

    #[test]
    fn parses_folder_keys() {
        assert_eq!(parse_folder_key("1_2"), Some((1, 2)));
        assert_eq!(parse_folder_key("1_2_3"), None);
        assert_eq!(parse_folder_key("movie"), None);
        assert_eq!(parse_folder_key("x_2"), None);
    }

    #[test]
    fn entities_decode() {
        assert_eq!(
            entity_decode("&quot;a&quot; &amp; &#39;b&#39; &lt;c&gt;"),
            "\"a\" & 'b' <c>"
        );
    }
}

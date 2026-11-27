//! Turbo/Player embed extraction.
//!
//! This is a line-for-line behavioural port of `DdbbStreamResolver`'s turbo
//! path. The embed obfuscates its JSON config with base64 and inserts junk
//! comments between base64 quanta; removing different junk shifts the decode
//! phase, so all four alignments are decoded and merged. Keeping this code in
//! Rust gives Android and desktop the same implementation and removes the
//! repeated base64/UTF-8 allocations from the JVM hot path.

use base64::{engine::general_purpose::STANDARD, Engine as _};
use once_cell::sync::Lazy;
use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;
use url::Url;

static TURBO_JUNK_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"//[A-Za-z0-9+/]*=[A-Z]?").expect("valid junk regex"));
static TURBO_FILE_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"\[([^\[\],]+)\]((?:https?:)(?:\\/|[^,"])+)"#).expect("valid file regex")
});
static TURBO_LABEL_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)^(Auto|[0-9]{3,4}[pi])$").expect("valid label regex"));
static QUALITY_MARKER_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\[\d{3,4}p\]").expect("valid quality regex"));
static UNESCAPE_UNICODE_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\\u([0-9a-fA-F]{4})").expect("valid unicode regex"));
static TITLE_MARKER_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r#"\{"title":"#).expect("valid title marker regex"));
static T1_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r#""t1"\s*:\s*"((?:[^"\\]|\\.)*)""#).expect("valid t1 regex"));

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TurboEntry {
    pub raw_title: String,
    pub label: Option<String>,
    pub ladder: Vec<(String, String)>,
}

/// Returns every decode window that looks like a player config, best first.
fn find_turbo_windows(blob: &str) -> Vec<String> {
    let stripped = TURBO_JUNK_RE.replace_all(blob, "");
    let mut windows: Vec<String> = Vec::with_capacity(4);

    for candidate in [stripped.as_ref(), blob] {
        let clean: String = candidate
            .chars()
            .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '/' | '='))
            .collect();
        if clean.len() < 8 {
            continue;
        }
        for phase in 0..4 {
            let Some(decoded) = full_decode_at(&clean, phase) else {
                continue;
            };
            if looks_like_turbo_payload(&decoded) && !windows.contains(&decoded) {
                windows.push(decoded);
            }
        }
        if !windows.is_empty() {
            // JSON-head windows first (structural parse succeeds there), then
            // the richest fuzzy window. Stable sort keeps phase order on ties.
            windows.sort_by(|a, b| {
                let head_a = is_plausible_json_head(a);
                let head_b = is_plausible_json_head(b);
                head_b.cmp(&head_a).then_with(|| b.len().cmp(&a.len()))
            });
            return windows;
        }
    }
    Vec::new()
}

/// One base64 decode of `clean` from `offset` to the nearest 4-char boundary.
fn full_decode_at(clean: &str, offset: usize) -> Option<String> {
    let length = clean.len().checked_sub(offset)?;
    if length < 4 {
        return None;
    }
    let usable = &clean[offset..offset + length / 4 * 4];
    let bytes = STANDARD.decode(usable).ok()?;
    Some(String::from_utf8_lossy(&bytes).into_owned())
}

fn looks_like_turbo_payload(decoded: &str) -> bool {
    QUALITY_MARKER_RE.is_match(decoded) && decoded.contains("https")
}

fn is_plausible_json_head(decoded: &str) -> bool {
    let trimmed = decoded.trim_start();
    trimmed.starts_with('[') || trimmed.starts_with('{')
}

fn unescape_json_unicode(value: &str) -> String {
    UNESCAPE_UNICODE_RE
        .replace_all(value, |caps: &regex::Captures<'_>| {
            let code = u32::from_str_radix(&caps[1], 16).unwrap_or(0xFFFD);
            char::from_u32(code).unwrap_or('\u{FFFD}').to_string()
        })
        .replace("\\/", "/")
        .replace("\\\"", "\"")
        .replace("\\\\", "\\")
}

fn is_valid_stream_url(url: &str) -> bool {
    if url.contains('\u{FFFD}') {
        return false;
    }
    if !url.chars().all(|c| (32..=126).contains(&(c as u32))) {
        return false;
    }
    Url::parse(url).is_ok()
}

fn parse_ladder(file_field: &str) -> Vec<(String, String)> {
    let mut out: Vec<(String, String)> = Vec::new();
    for caps in TURBO_FILE_RE.captures_iter(file_field) {
        let label = caps[1].trim();
        if !TURBO_LABEL_RE.is_match(label) {
            continue;
        }
        let url = caps[2].replace("\\/", "/");
        let url = url.trim();
        if !url.starts_with("http") || url.len() < 20 {
            continue;
        }
        if !is_valid_stream_url(url) {
            continue;
        }
        if !out.iter().any(|(existing, _)| existing == label) {
            out.push((label.to_string(), url.to_string()));
        }
    }
    out
}

fn collect_file_field_qualities(decoded: &str) -> Vec<(String, String)> {
    let mut out: Vec<(String, String)> = Vec::new();
    for caps in TURBO_FILE_RE.captures_iter(decoded) {
        let label = caps[1].trim();
        let url = caps[2].replace("\\/", "/");
        let url = url.trim();
        if !TURBO_LABEL_RE.is_match(label) {
            continue;
        }
        if !is_valid_stream_url(url) {
            continue;
        }
        if url.starts_with("http") && url.len() > 20 && !out.iter().any(|(l, _)| l == label) {
            out.push((label.to_string(), url.to_string()));
        }
    }
    out
}

fn parse_json_entries(decoded: &str) -> Option<Vec<TurboEntry>> {
    let root: Value = serde_json::from_str(decoded).ok()?;
    let arr = root.get("file")?.as_array()?;
    let mut entries = Vec::new();
    for item in arr {
        let Some(obj) = item.as_object() else {
            continue;
        };
        let raw = |key: &str| obj.get(key).and_then(Value::as_str).unwrap_or("");
        let title = unescape_json_unicode(raw("title")).trim().to_string();
        let label = unescape_json_unicode(raw("t1")).trim().to_string();
        let ladder = parse_ladder(&raw("file").replace("\\/", "/"));
        if !ladder.is_empty() {
            entries.push(TurboEntry {
                raw_title: title,
                label: if label.is_empty() { None } else { Some(label) },
                ladder,
            });
        }
    }
    Some(entries)
}

fn positional_scan_entries(decoded: &str) -> Vec<TurboEntry> {
    let markers: Vec<_> = TITLE_MARKER_RE.find_iter(decoded).collect();
    if markers.is_empty() {
        return Vec::new();
    }
    let mut entries = Vec::new();
    for (i, marker) in markers.iter().enumerate() {
        let start = marker.end();
        let end = markers
            .get(i + 1)
            .map(|m| m.start())
            .unwrap_or(decoded.len());
        let segment = &decoded[start..end.min(decoded.len())];
        let title = match segment.find("\",") {
            Some(idx) => &segment[..idx],
            None => segment,
        };
        let title = unescape_json_unicode(title).trim().to_string();
        let label = T1_RE
            .captures(segment)
            .map(|caps| unescape_json_unicode(&caps[1]).trim().to_string())
            .filter(|value| !value.is_empty());
        let truncated: String = segment.chars().take(12_000).collect();
        let ladder = parse_ladder(&truncated.replace("\\/", "/"));
        if !ladder.is_empty() {
            entries.push(TurboEntry {
                raw_title: title,
                label,
                ladder,
            });
        }
    }
    entries
}

fn parse_entries_from_window(decoded: &str) -> Vec<TurboEntry> {
    // Preferred path: a JSON-first window parses as the player config. The
    // positional scan is the fallback for junk-shifted, corrupted decodes.
    if let Some(entries) = parse_json_entries(decoded) {
        if !entries.is_empty() {
            return entries;
        }
    }
    positional_scan_entries(decoded)
}

pub fn decode_turbo_config(blob: &str) -> Option<String> {
    find_turbo_windows(blob).into_iter().next()
}

pub fn extract_turbo_qualities(blob: &str) -> Vec<(String, String)> {
    let Some(decoded) = decode_turbo_config(blob) else {
        return Vec::new();
    };
    collect_file_field_qualities(&decoded)
}

/// Parses every merged `(title, t1 label, quality ladder)` entry from a blob.
pub fn extract_turbo_entries(blob: &str) -> Vec<TurboEntry> {
    let windows = find_turbo_windows(blob);
    if windows.is_empty() {
        return Vec::new();
    }

    let mut merged: Vec<TurboEntry> = Vec::new();
    let mut indexes: HashMap<String, usize> = HashMap::new();
    for decoded in windows {
        for entry in parse_entries_from_window(&decoded) {
            if entry.ladder.is_empty() {
                continue;
            }
            let key = format!(
                "{}\u{0}{}",
                entry.raw_title.to_lowercase(),
                entry.label.as_deref().unwrap_or("")
            );
            match indexes.get(&key).copied() {
                None => {
                    indexes.insert(key, merged.len());
                    merged.push(entry);
                }
                Some(index) => {
                    let existing_label_blank = merged[index]
                        .label
                        .as_deref()
                        .map(str::trim)
                        .map(str::is_empty)
                        .unwrap_or(true);
                    let new_label_present = entry
                        .label
                        .as_deref()
                        .map(str::trim)
                        .map(|value| !value.is_empty())
                        .unwrap_or(false);
                    if existing_label_blank && new_label_present {
                        merged[index] = entry;
                    }
                }
            }
        }
    }
    merged
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::engine::general_purpose::STANDARD;

    fn obfuscate(json: &str) -> String {
        let prefix = "TU7OIX3m1TZWcJbYJa2VBWKETvEJCLzkwvf6qPVMqnvvwzRcUhGajjnQPbCYWIBNlKeKWX1w";
        let payload = STANDARD.encode(json.as_bytes());
        let mut with_junk = String::new();
        with_junk.push_str(&payload[..40]);
        with_junk.push_str("//dS91L3U=F");
        with_junk.push_str(&payload[40..]);
        format!("{prefix}{with_junk}")
    }

    fn sample_config() -> &'static str {
        r#"{"lang":"en","id":"player","file":[
            {"title":"(RU) DUB","t1":"","poster":"","duration":11706,
             "file":"[240p]https://cdn.example/stream/a240.mp4,[720p]https://cdn.example/stream/a720.mp4,[Auto]https://cdn.example/stream/a/index.m3u8",
             "subtitle":""},
            {"title":"(RU) MVO","t1":"","poster":"","duration":11712,
             "file":"[720p]https://cdn.example/stream/b720.mp4,[Auto]https://cdn.example/stream/b/index.m3u8",
             "subtitle":""}
        ]}"#
    }

    #[test]
    fn decodes_obfuscated_config() {
        let decoded = decode_turbo_config(&obfuscate(sample_config())).expect("decoded");
        assert!(decoded.contains("\"file\""));
        assert!(decoded.contains("[Auto]"));
    }

    #[test]
    fn decodes_plain_base64() {
        let blob = STANDARD.encode(sample_config());
        assert!(decode_turbo_config(&blob).is_some());
    }

    #[test]
    fn rejects_garbage() {
        assert!(decode_turbo_config("not-a-valid-blob-at-all").is_none());
    }

    #[test]
    fn extracts_qualities_in_order() {
        let qualities = extract_turbo_qualities(&obfuscate(sample_config()));
        assert_eq!(
            qualities,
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
    fn extracts_entries_and_ladders() {
        let entries = extract_turbo_entries(&obfuscate(sample_config()));
        assert_eq!(entries.len(), 2);
        // The positional fallback keeps the opening quote (same as the Kotlin
        // parser); `cleanDdbbDubTitle` strips it later.
        assert_eq!(entries[0].raw_title.trim_matches('"'), "(RU) DUB");
        assert_eq!(entries[0].label, None);
        assert_eq!(entries[0].ladder.len(), 3);
        assert_eq!(entries[1].ladder[0].0, "720p");
    }

    #[test]
    fn merges_serial_entries_across_phases() {
        let json = r#"{"file":[
            {"title":"(RU) DUB","t1":"S01E01 - Начало","file":"[720p]https://cdn.example/e1-720.mp4,[Auto]https://cdn.example/e1/index.m3u8"},
            {"title":"(RU) DUB","t1":"S01E02 - Продолжение","file":"[720p]https://cdn.example/e2-720.mp4"}
        ]}"#;
        let entries = extract_turbo_entries(&obfuscate(json));
        assert!(entries.len() >= 2);
        assert!(entries
            .iter()
            .any(|e| e.label.as_deref() == Some("S01E01 - Начало")));
        assert!(entries
            .iter()
            .any(|e| e.label.as_deref() == Some("S01E02 - Продолжение")));
    }
}

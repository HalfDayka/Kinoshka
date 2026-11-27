#![allow(dead_code)]

//! Smarthard (smarthard.net / shikivideos) pure parsers.
//!
//! Mirrors the pure half of `SmarthardApi.kt`: API record parsing, URL
//! cleaning, `(kind, author)` grouping and the stable translation ids derived
//! from Java's `String.hashCode()`. HTTP, DNS fallbacks, caches, coroutines and
//! `resolveLink` stay in Kotlin; every function here is deterministic and
//! panic-free on untrusted input.

use serde_json::{Map, Value};
use std::cmp::Reverse;
use std::collections::HashMap;

/// File extensions Kotlin treats as direct media links.
const DIRECT_EXTENSIONS: [&str; 5] = ["mp4", "m3u8", "webm", "mpd", "mkv"];

/// One shikivideos record.
///
/// Field names match the Kotlin `SmarthardRecord`; JSON serialization uses the
/// camelCase `animeId` key.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Record {
    pub id: i32,
    pub anime_id: i32,
    pub episode: i32,
    pub kind: String,
    pub language: String,
    pub author: String,
    pub url: String,
}

/// A row of records sharing one `(kind, author)` pair.
///
/// `episode_records` keeps the best record per episode in first-seen order
/// (i.e. ascending record id). `episode_candidates` keeps every record per
/// episode sorted by host priority, with ties in ascending record id.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Group {
    pub kind: String,
    pub author: String,
    pub translation_id: String,
    pub episode_records: Vec<(i32, Record)>,
    pub episode_candidates: Vec<(i32, Vec<Record>)>,
}

/// Parses an already-fetched shikivideos API array.
///
/// Mirrors Kotlin `parseRecords`: non-object array items are skipped, numbers
/// and numeric strings are coerced with `org.json.optInt` semantics, a
/// non-positive/missing episode falls back to `1`, and every URL goes through
/// Kotlin's `cleanUrl` normalization. Malformed JSON, or a root that is not an
/// array, yields an empty list.
pub fn parse_records(body: &str) -> Vec<Record> {
    let Ok(root) = serde_json::from_str::<Value>(body) else {
        return Vec::new();
    };
    let Some(items) = root.as_array() else {
        return Vec::new();
    };
    parse_record_items(items, true)
}

/// Serializes the API body as a JSON array with camelCase record keys:
/// `id, animeId, episode, kind, language, author, url`. Invalid input yields
/// `"[]"`.
pub fn records_json(body: &str) -> String {
    let records = parse_records(body);
    let array: Vec<Value> = records.iter().map(record_json).collect();
    serde_json::to_string(&array).unwrap_or_else(|_| "[]".to_string())
}

/// Groups records produced by [`records_json`] (camelCase keys are expected;
/// snake_case `anime_id` is accepted as a fallback).
///
/// Mirrors Kotlin `groupRecords`:
/// * records are stably sorted by `id`;
/// * blank URLs are ignored;
/// * groups are keyed by `kind|author` and ordered by their first sorted
///   record;
/// * the best record per episode is chosen by [`host_score`], ties keeping the
///   lower id;
/// * every episode's candidates are sorted by descending [`host_score`], ties
///   keeping ascending id.
///
/// URLs are not re-cleaned here: the input is the already-normalized record
/// shape, and Kotlin grouping does not mutate records either. Malformed input
/// yields an empty list.
pub fn group_records(records_json: &str) -> Vec<Group> {
    let Ok(root) = serde_json::from_str::<Value>(records_json) else {
        return Vec::new();
    };
    let Some(items) = root.as_array() else {
        return Vec::new();
    };
    let mut records = parse_record_items(items, false);
    records.sort_by_key(|record| record.id);

    let mut builders: Vec<GroupBuilder> = Vec::new();
    let mut group_slots: HashMap<String, usize> = HashMap::new();

    for record in &records {
        if is_blank(&record.url) {
            continue;
        }
        let key = format!("{}|{}", record.kind, record.author);
        let slot = match group_slots.get(&key) {
            Some(&slot) => slot,
            None => {
                let slot = builders.len();
                builders.push(GroupBuilder::new(&record.kind, &record.author));
                group_slots.insert(key, slot);
                slot
            }
        };
        builders[slot].offer_best(record);
    }

    for record in &records {
        if is_blank(&record.url) {
            continue;
        }
        let key = format!("{}|{}", record.kind, record.author);
        let Some(&slot) = group_slots.get(&key) else {
            continue;
        };
        builders[slot].add_candidate(record);
    }

    for builder in &mut builders {
        for (_, candidates) in &mut builder.group.episode_candidates {
            // Stable sort: equal host scores keep ascending record id.
            candidates.sort_by_key(|record| Reverse(host_score(&record.url)));
        }
    }

    builders.into_iter().map(|builder| builder.group).collect()
}

/// Serializes [`group_records`] as Kotlin-shaped group objects:
/// `kind, author, translationId, displayTitle, type, episodeRecords,
/// episodeCandidates` with insertion order preserved in both episode maps.
/// Invalid input yields `"[]"`.
pub fn groups_json(records_json: &str) -> String {
    let groups = group_records(records_json);
    let array: Vec<Value> = groups.iter().map(group_json).collect();
    serde_json::to_string(&array).unwrap_or_else(|_| "[]".to_string())
}

/// Returns the first group whose `translationId` equals `translation_id`, as a
/// serialized JSON group object. Missing ids and malformed arrays yield `None`.
pub fn group_by_id(groups_json: &str, translation_id: &str) -> Option<String> {
    let root: Value = serde_json::from_str(groups_json).ok()?;
    let groups = root.as_array()?;
    let group = groups
        .iter()
        .find(|group| group.get("translationId").and_then(Value::as_str) == Some(translation_id))?;
    serde_json::to_string(group).ok()
}

/// Stable row id derived exactly like Kotlin:
/// `"sh" + ((kind + "|" + author).hashCode() and 0x7fffffff)`.
///
/// Java hashes UTF-16 code units (`h = 31 * h + unit`, wrapping to `i32`), so
/// Cyrillic text and supplementary characters are handled by their surrogate
/// representation rather than by UTF-8 bytes.
pub fn translation_id_of(kind: &str, author: &str) -> String {
    let key = format!("{kind}|{author}");
    format!("sh{}", java_string_hash(&key) & 0x7fffffff)
}

/// Human-readable label for a record kind. Unknown non-blank kinds are kept
/// verbatim; blank kinds fall back to `"Озвучка"` (Kotlin `ifBlank`).
pub fn kind_label(kind: &str) -> String {
    match kind {
        "озвучка" => "Озвучка".to_string(),
        "субтитры" => "Субтитры".to_string(),
        "оригинал" => "Оригинал".to_string(),
        _ if kind.trim().is_empty() => "Озвучка".to_string(),
        _ => kind.to_string(),
    }
}

/// Maps a record kind to the app's translation type: `sub`, `orig` or `voice`.
pub fn kind_to_type(kind: &str) -> String {
    match kind {
        "субтитры" => "sub".to_string(),
        "оригинал" => "orig".to_string(),
        _ => "voice".to_string(),
    }
}

/// Rank used by the hentai resolver: Russian voice > other voice > Russian
/// subtitles > other subtitles > original > anything else.
pub fn kind_rank(kind: &str, language: &str) -> i32 {
    match (kind, language) {
        ("озвучка", "russian") => 0,
        ("озвучка", _) => 1,
        ("субтитры", "russian") => 2,
        ("субтитры", _) => 3,
        ("оригинал", _) => 4,
        _ => 5,
    }
}

/// True when a record is not directly playable without a VPN: neither a direct
/// media file nor a resolvable sibnet shell page.
pub fn needs_vpn_note(url: &str) -> bool {
    !is_direct_file(url) && !is_sibnet_shell(url)
}

/// Host priority for an episode: direct file (2) > sibnet embed (1) > other
/// embed (0). Kotlin keeps this helper private; exposing it lets parity tests
/// assert the ordering directly.
pub fn host_score(url: &str) -> i32 {
    if is_direct_file(url) {
        2
    } else if is_sibnet_shell(url) {
        1
    } else {
        0
    }
}

/// True for direct media links, mirroring the Kotlin regex
/// `\.(mp4|m3u8|webm|mpd|mkv)([?#].*)?$` with `RegexOption.IGNORE_CASE`.
///
/// The extension may be followed by the end of the string, a query or a
/// fragment. Java's `.` does not match line terminators, while `$` also matches
/// before one final line terminator; both details are reproduced here. Scanning
/// continues in case a later suffix matches.
pub fn is_direct_file(url: &str) -> bool {
    let bytes = url.as_bytes();
    for (index, byte) in bytes.iter().enumerate() {
        if *byte != b'.' {
            continue;
        }
        // `index` points at an ASCII dot, so `index + 1` is a char boundary.
        let rest = &url[index + 1..];
        for extension in DIRECT_EXTENSIONS {
            let Some(prefix) = rest.get(..extension.len()) else {
                continue;
            };
            if !prefix.eq_ignore_ascii_case(extension) {
                continue;
            }
            let tail = &rest[extension.len()..];
            // Optional `[?#].*` cannot cross a line terminator; `$` then has to
            // match the remaining (possibly final terminator) suffix.
            let remainder = if tail
                .as_bytes()
                .first()
                .is_some_and(|byte| *byte == b'?' || *byte == b'#')
            {
                match tail.find(is_java_line_terminator) {
                    Some(index) => &tail[index..],
                    None => "",
                }
            } else {
                tail
            };
            if is_java_end(remainder) {
                return true;
            }
        }
    }
    false
}

/// True for sibnet embed pages that `scrapeSibnet` can resolve to an MP4.
/// Kotlin uses case-sensitive `contains` checks, preserved here.
pub fn is_sibnet_shell(url: &str) -> bool {
    url.contains("video.sibnet.ru") && url.contains("shell.php") && url.contains("videoid=")
}

/// Kotlin `cleanUrl`: trims, repairs the dump's HTML-escaped ampersands and
/// upgrades sibnet links to HTTPS (case-insensitively on the URL prefix).
fn clean_url(url: &str) -> String {
    let trimmed = url.trim();
    let unescaped = trimmed.replace("&amp;", "&").replace("&amp", "&");
    replace_ascii_case_insensitive(
        &unescaped,
        "http://video.sibnet.ru",
        "https://video.sibnet.ru",
    )
}

/// `org.json.optString` equivalent: missing/null -> `""`, strings verbatim,
/// other JSON values rendered as their compact JSON text.
fn opt_string(value: &Value, key: &str) -> String {
    value.get(key).map(json_string).unwrap_or_default()
}

fn json_string(value: &Value) -> String {
    match value {
        Value::Null => String::new(),
        Value::String(string) => string.clone(),
        other => other.to_string(),
    }
}

/// `org.json.optInt` equivalent for one key.
fn opt_i32(value: &Value, key: &str, default: i32) -> i32 {
    value.get(key).and_then(coerce_i32).unwrap_or(default)
}

/// Reads the first present key from `keys`; used for `anime_id` in API payloads
/// and `animeId` in the camelCase record JSON produced by [`records_json`].
fn opt_i32_any(value: &Value, keys: &[&str], default: i32) -> i32 {
    for key in keys {
        if let Some(raw) = value.get(*key) {
            return coerce_i32(raw).unwrap_or(default);
        }
    }
    default
}

/// Number coercion matching the JVM `org.json` implementation: numbers
/// truncate (`Number.intValue()`), numeric strings accept fractions (`int`
/// cast), booleans/null/objects are not numbers.
fn coerce_i32(value: &Value) -> Option<i32> {
    match value {
        Value::Number(number) => number
            .as_i64()
            .map(|number| number as i32)
            .or_else(|| number.as_u64().map(|number| number as i32))
            .or_else(|| number.as_f64().map(|number| number as i32)),
        Value::String(string) => {
            let trimmed = string.trim();
            trimmed
                .parse::<i32>()
                .ok()
                .or_else(|| trimmed.parse::<f64>().ok().map(|number| number as i32))
        }
        _ => None,
    }
}

fn parse_record_items(items: &[Value], clean_urls: bool) -> Vec<Record> {
    let mut records = Vec::with_capacity(items.len());
    for item in items {
        if !item.is_object() {
            continue;
        }
        let mut episode = opt_i32(item, "episode", 0);
        if episode <= 0 {
            episode = 1;
        }
        let url = opt_string(item, "url");
        records.push(Record {
            id: opt_i32(item, "id", 0),
            anime_id: opt_i32_any(item, &["anime_id", "animeId"], 0),
            episode,
            kind: opt_string(item, "kind"),
            language: opt_string(item, "language"),
            author: opt_string(item, "author"),
            url: if clean_urls { clean_url(&url) } else { url },
        });
    }
    records
}

fn is_blank(value: &str) -> bool {
    value.trim().is_empty()
}

fn display_title(group: &Group) -> String {
    if is_blank(&group.author) {
        kind_label(&group.kind)
    } else {
        group.author.clone()
    }
}

fn record_json(record: &Record) -> Value {
    let mut object = Map::new();
    object.insert("id".to_string(), Value::from(record.id));
    object.insert("animeId".to_string(), Value::from(record.anime_id));
    object.insert("episode".to_string(), Value::from(record.episode));
    object.insert("kind".to_string(), Value::String(record.kind.clone()));
    object.insert(
        "language".to_string(),
        Value::String(record.language.clone()),
    );
    object.insert("author".to_string(), Value::String(record.author.clone()));
    object.insert("url".to_string(), Value::String(record.url.clone()));
    Value::Object(object)
}

fn group_json(group: &Group) -> Value {
    let mut object = Map::new();
    object.insert("kind".to_string(), Value::String(group.kind.clone()));
    object.insert("author".to_string(), Value::String(group.author.clone()));
    object.insert(
        "translationId".to_string(),
        Value::String(group.translation_id.clone()),
    );
    object.insert(
        "displayTitle".to_string(),
        Value::String(display_title(group)),
    );
    object.insert("type".to_string(), Value::String(kind_to_type(&group.kind)));

    let mut episode_records = Map::new();
    for (episode, record) in &group.episode_records {
        episode_records.insert(episode.to_string(), record_json(record));
    }
    object.insert("episodeRecords".to_string(), Value::Object(episode_records));

    let mut episode_candidates = Map::new();
    for (episode, candidates) in &group.episode_candidates {
        let records: Vec<Value> = candidates.iter().map(record_json).collect();
        episode_candidates.insert(episode.to_string(), Value::Array(records));
    }
    object.insert(
        "episodeCandidates".to_string(),
        Value::Object(episode_candidates),
    );

    Value::Object(object)
}

struct GroupBuilder {
    group: Group,
    record_slots: HashMap<i32, usize>,
    candidate_slots: HashMap<i32, usize>,
}

impl GroupBuilder {
    fn new(kind: &str, author: &str) -> Self {
        Self {
            group: Group {
                kind: kind.to_string(),
                author: author.to_string(),
                translation_id: translation_id_of(kind, author),
                episode_records: Vec::new(),
                episode_candidates: Vec::new(),
            },
            record_slots: HashMap::new(),
            candidate_slots: HashMap::new(),
        }
    }

    fn offer_best(&mut self, record: &Record) {
        let episode = record.episode;
        if let Some(&index) = self.record_slots.get(&episode) {
            if host_score(&record.url) > host_score(&self.group.episode_records[index].1.url) {
                self.group.episode_records[index].1 = record.clone();
            }
        } else {
            let index = self.group.episode_records.len();
            self.group.episode_records.push((episode, record.clone()));
            self.record_slots.insert(episode, index);
        }
    }

    fn add_candidate(&mut self, record: &Record) {
        let episode = record.episode;
        if let Some(&index) = self.candidate_slots.get(&episode) {
            self.group.episode_candidates[index].1.push(record.clone());
        } else {
            let index = self.group.episode_candidates.len();
            self.group
                .episode_candidates
                .push((episode, vec![record.clone()]));
            self.candidate_slots.insert(episode, index);
        }
    }
}

/// Java `String.hashCode()` over UTF-16 code units with wrapping `i32`
/// arithmetic.
fn java_string_hash(value: &str) -> i32 {
    let mut hash = 0i32;
    for unit in value.encode_utf16() {
        hash = hash.wrapping_mul(31).wrapping_add(i32::from(unit));
    }
    hash
}

/// Kotlin `String.replace(old, new, ignoreCase = true)` for ASCII patterns.
/// Matches only at ASCII byte starts, so slicing stays UTF-8 safe.
fn replace_ascii_case_insensitive(input: &str, needle: &str, replacement: &str) -> String {
    if needle.is_empty() {
        return input.to_string();
    }
    let bytes = input.as_bytes();
    let needle = needle.as_bytes();
    let mut output = String::with_capacity(input.len());
    let mut copied = 0;
    let mut index = 0;
    while index + needle.len() <= bytes.len() {
        if bytes[index..index + needle.len()].eq_ignore_ascii_case(needle) {
            output.push_str(&input[copied..index]);
            output.push_str(replacement);
            index += needle.len();
            copied = index;
        } else {
            index += 1;
        }
    }
    output.push_str(&input[copied..]);
    output
}

fn is_java_line_terminator(character: char) -> bool {
    matches!(character, '\n' | '\r' | '\u{85}' | '\u{2028}' | '\u{2029}')
}

/// Java's default `$` matches at the end of input or before one final line
/// terminator (`\r\n` counts as a single terminator).
fn is_java_end(value: &str) -> bool {
    matches!(
        value,
        "" | "\n" | "\r" | "\r\n" | "\u{85}" | "\u{2028}" | "\u{2029}"
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn record(id: i32, episode: i32, kind: &str, author: &str, url: &str) -> Value {
        json!({
            "id": id,
            "animeId": 1,
            "episode": episode,
            "kind": kind,
            "language": "russian",
            "author": author,
            "url": url,
        })
    }

    fn make_groups(records: Vec<Value>) -> Vec<Group> {
        group_records(&Value::Array(records).to_string())
    }

    fn candidate_ids(group: &Group, episode: i32) -> Vec<i32> {
        group
            .episode_candidates
            .iter()
            .find(|(number, _)| *number == episode)
            .map(|(_, records)| records.iter().map(|record| record.id).collect())
            .unwrap_or_default()
    }

    #[test]
    fn parses_snake_case_api_records() {
        let body = r#"[{"id":10,"anime_id":555,"episode":3,"kind":"озвучка","language":"russian","author":"AniDUB","url":"https://cdn/x.mp4"}]"#;
        assert_eq!(
            parse_records(body),
            vec![Record {
                id: 10,
                anime_id: 555,
                episode: 3,
                kind: "озвучка".to_string(),
                language: "russian".to_string(),
                author: "AniDUB".to_string(),
                url: "https://cdn/x.mp4".to_string(),
            }]
        );
    }

    #[test]
    fn coerces_numbers_and_numeric_strings_like_org_json() {
        let body = json!([
            {
                "id": "42",
                "anime_id": "7.9",
                "episode": "2.8",
                "kind": "озвучка",
                "language": "russian",
                "author": "A",
                "url": "https://cdn/a.mp4"
            },
            {
                "id": 3.9,
                "anime_id": 8.7,
                "episode": true,
                "kind": 7,
                "language": null,
                "author": "B",
                "url": "https://cdn/b.mp4"
            },
            {
                "id": null,
                "anime_id": null,
                "episode": null,
                "kind": "субтитры",
                "language": "russian",
                "author": "C",
                "url": "https://cdn/c.mp4"
            }
        ])
        .to_string();
        let records = parse_records(&body);

        assert_eq!(
            (records[0].id, records[0].anime_id, records[0].episode),
            (42, 7, 2)
        );
        assert_eq!(
            (records[1].id, records[1].anime_id, records[1].episode),
            (3, 8, 1)
        );
        assert_eq!(records[1].kind, "7");
        assert_eq!(records[1].language, "");
        assert_eq!(
            (records[2].id, records[2].anime_id, records[2].episode),
            (0, 0, 1)
        );
    }

    #[test]
    fn defaults_nonpositive_or_missing_episode_to_one() {
        let body = json!([
            {"id": 1, "episode": -4},
            {"id": 2, "episode": 0},
            {"id": 3, "episode": "abc"},
            {"id": 4},
            {}
        ])
        .to_string();
        let records = parse_records(&body);
        assert_eq!(
            records
                .iter()
                .map(|record| record.episode)
                .collect::<Vec<_>>(),
            vec![1, 1, 1, 1, 1]
        );
        assert_eq!(records[4].id, 0);
        assert_eq!(records[4].kind, "");
    }

    #[test]
    fn cleans_urls_like_kotlin() {
        let body = json!([
            {"url": "  https://cdn/a.mp4?x=1&amp;y=2  "},
            {"url": "https://cdn/b?x=1&ampy=2 &amp; z=3"},
            {"url": "http://VIDEO.SIBNET.RU/shell.php?videoid=3"},
            {"url": "HTTP://video.sibnet.ru/next?a=http://video.sibnet.ru/b"}
        ])
        .to_string();
        let urls: Vec<String> = parse_records(&body)
            .into_iter()
            .map(|record| record.url)
            .collect();

        assert_eq!(urls[0], "https://cdn/a.mp4?x=1&y=2");
        assert_eq!(urls[1], "https://cdn/b?x=1&y=2 & z=3");
        assert_eq!(urls[2], "https://video.sibnet.ru/shell.php?videoid=3");
        assert_eq!(
            urls[3],
            "https://video.sibnet.ru/next?a=https://video.sibnet.ru/b"
        );
    }

    #[test]
    fn skips_non_object_array_items() {
        let body = json!([
            null,
            5,
            "text",
            [],
            {"id": 1, "url": "https://cdn/1.mp4"}
        ])
        .to_string();
        let records = parse_records(&body);
        assert_eq!(records.len(), 1);
        assert_eq!(records[0].id, 1);
    }

    #[test]
    fn returns_empty_for_invalid_or_non_array_json() {
        assert!(parse_records("").is_empty());
        assert!(parse_records("not json").is_empty());
        assert!(parse_records("{}").is_empty());
        assert!(parse_records(r#"[{"id":1"#).is_empty());
        assert!(parse_records("null").is_empty());
    }

    #[test]
    fn preserves_input_order() {
        let body = json!([
            {"id": 5, "url": "https://cdn/5.mp4"},
            {"id": 2, "url": "https://cdn/2.mp4"},
            {"id": 9, "url": "https://cdn/9.mp4"}
        ])
        .to_string();
        assert_eq!(
            parse_records(&body)
                .iter()
                .map(|record| record.id)
                .collect::<Vec<_>>(),
            vec![5, 2, 9]
        );
    }

    #[test]
    fn records_json_emits_camel_case_fields_in_order() {
        let body = r#"[{"id":"7","anime_id":42,"episode":0,"kind":"озвучка","language":"russian","author":"A","url":" http://video.sibnet.ru/shell.php?videoid=1&amp;x=2 "}]"#;
        let value: Value = serde_json::from_str(&records_json(body)).unwrap();
        let array = value.as_array().unwrap();
        assert_eq!(array.len(), 1);
        let object = array[0].as_object().unwrap();
        assert_eq!(
            object.keys().map(String::as_str).collect::<Vec<_>>(),
            vec!["id", "animeId", "episode", "kind", "language", "author", "url"]
        );
        assert_eq!(object["id"], json!(7));
        assert_eq!(object["animeId"], json!(42));
        assert_eq!(object["episode"], json!(1));
        assert_eq!(
            object["url"],
            json!("https://video.sibnet.ru/shell.php?videoid=1&x=2")
        );
        assert_eq!(records_json("not json"), "[]");
    }

    #[test]
    fn sorts_records_and_orders_groups_by_first_record() {
        let groups = make_groups(vec![
            record(5, 1, "субтитры", "Subs", "https://cdn/5.mp4"),
            record(1, 2, "озвучка", "Voice", "https://cdn/1.mp4"),
            record(3, 1, "озвучка", "Voice", "https://cdn/3.mp4"),
            record(2, 2, "субтитры", "Subs", "https://cdn/2.mp4"),
        ]);

        assert_eq!(groups.len(), 2);
        assert_eq!(
            (groups[0].kind.as_str(), groups[0].author.as_str()),
            ("озвучка", "Voice")
        );
        assert_eq!(
            (groups[1].kind.as_str(), groups[1].author.as_str()),
            ("субтитры", "Subs")
        );
        assert_eq!(
            groups[0]
                .episode_records
                .iter()
                .map(|(episode, _)| *episode)
                .collect::<Vec<_>>(),
            vec![2, 1]
        );
        assert_eq!(
            groups[0]
                .episode_candidates
                .iter()
                .map(|(episode, _)| *episode)
                .collect::<Vec<_>>(),
            vec![2, 1]
        );
        assert_eq!(
            groups[0].translation_id,
            translation_id_of("озвучка", "Voice")
        );
    }

    #[test]
    fn skips_blank_urls() {
        let groups = make_groups(vec![
            record(1, 1, "озвучка", "A", ""),
            record(2, 1, "озвучка", "A", "   "),
            record(3, 1, "озвучка", "A", "\t\n"),
            record(4, 1, "озвучка", "A", "https://cdn/4.mp4"),
        ]);
        assert_eq!(groups.len(), 1);
        assert_eq!(groups[0].episode_records.len(), 1);
        assert_eq!(groups[0].episode_records[0].1.id, 4);
        assert_eq!(candidate_ids(&groups[0], 1), vec![4]);
        assert!(make_groups(vec![record(1, 1, "озвучка", "A", " ")]).is_empty());
    }

    #[test]
    fn best_episode_record_prefers_host_priority() {
        let groups = make_groups(vec![
            record(1, 1, "озвучка", "A", "https://host/embed/1"),
            record(
                2,
                1,
                "озвучка",
                "A",
                "https://video.sibnet.ru/shell.php?videoid=2",
            ),
            record(3, 1, "озвучка", "A", "https://cdn/3.mp4?token=1"),
            record(4, 1, "озвучка", "A", "https://cdn/4.MKV#t=1"),
        ]);
        let group = &groups[0];
        assert_eq!(group.episode_records.len(), 1);
        assert_eq!(group.episode_records[0].1.id, 3);
        assert_eq!(candidate_ids(group, 1), vec![3, 4, 2, 1]);
    }

    #[test]
    fn equal_host_score_keeps_the_lower_id() {
        let groups = make_groups(vec![
            record(9, 1, "озвучка", "A", "https://host/embed/9"),
            record(2, 1, "озвучка", "A", "https://host/embed/2"),
        ]);
        assert_eq!(groups[0].episode_records[0].1.id, 2);
        assert_eq!(candidate_ids(&groups[0], 1), vec![2, 9]);
    }

    #[test]
    fn separates_groups_by_kind_and_author() {
        let groups = make_groups(vec![
            record(1, 1, "озвучка", "A", "https://cdn/1.mp4"),
            record(2, 1, "субтитры", "A", "https://cdn/2.mp4"),
            record(3, 2, "озвучка", "B", "https://cdn/3.mp4"),
            record(
                4,
                1,
                "озвучка",
                "A",
                "https://video.sibnet.ru/shell.php?videoid=4",
            ),
        ]);
        assert_eq!(groups.len(), 3);
        assert_eq!(
            groups
                .iter()
                .map(|group| (group.kind.as_str(), group.author.as_str()))
                .collect::<Vec<_>>(),
            vec![("озвучка", "A"), ("субтитры", "A"), ("озвучка", "B")]
        );
        assert_eq!(groups[0].episode_records[0].1.id, 1);
        assert_eq!(candidate_ids(&groups[0], 1), vec![1, 4]);
    }

    #[test]
    fn group_records_accepts_snake_case_anime_id() {
        let groups = group_records(
            r#"[{"id":1,"anime_id":77,"episode":3,"kind":"озвучка","language":"russian","author":"A","url":"https://cdn/1.mp4"}]"#,
        );
        assert_eq!(groups.len(), 1);
        let record = &groups[0].episode_records[0].1;
        assert_eq!(record.anime_id, 77);
        assert_eq!(record.episode, 3);
    }

    #[test]
    fn group_records_returns_empty_for_malformed_input() {
        assert!(group_records("not json").is_empty());
        assert!(group_records("{}").is_empty());
        assert!(group_records("null").is_empty());
        assert!(group_records("[]").is_empty());
    }

    #[test]
    fn translation_id_matches_java_hash_vectors() {
        let vectors = [
            ("озвучка", "AniDUB", "sh1778765054"),
            ("субтитры", "AniDUB", "sh953769001"),
            ("озвучка", "Кубик в Кубе", "sh986831898"),
            ("оригинал", "", "sh175231631"),
            ("", "", "sh124"),
            ("озвучка", "", "sh174403881"),
            ("sub", "", "sh3541564"),
            ("Озвучка", "AniDUB", "sh776771870"),
            ("english sub", "Crunchyroll", "sh1889182045"),
        ];
        for (kind, author, expected) in vectors {
            assert_eq!(
                translation_id_of(kind, author),
                expected,
                "hash mismatch for {kind:?}|{author:?}"
            );
        }
    }

    #[test]
    fn translation_id_hashes_utf16_code_units() {
        // U+1F600 is a surrogate pair in Java; hashing UTF-8 bytes would differ.
        assert_eq!(translation_id_of("озвучка", "😀"), "sh100177996");
        assert_eq!(translation_id_of("t", "я"), "sh116423");
    }

    #[test]
    fn kind_labels_cover_known_and_blank_kinds() {
        assert_eq!(kind_label("озвучка"), "Озвучка");
        assert_eq!(kind_label("субтитры"), "Субтитры");
        assert_eq!(kind_label("оригинал"), "Оригинал");
        assert_eq!(kind_label("Дубляж"), "Дубляж");
        assert_eq!(kind_label(""), "Озвучка");
        assert_eq!(kind_label(" \t"), "Озвучка");
        assert_eq!(kind_label("Озвучка"), "Озвучка");
    }

    #[test]
    fn kind_types_match_the_app_model() {
        assert_eq!(kind_to_type("субтитры"), "sub");
        assert_eq!(kind_to_type("оригинал"), "orig");
        assert_eq!(kind_to_type("озвучка"), "voice");
        assert_eq!(kind_to_type(""), "voice");
        assert_eq!(kind_to_type("прочее"), "voice");
    }

    #[test]
    fn kind_ranks_prioritize_russian_voice_then_subtitles() {
        assert_eq!(kind_rank("озвучка", "russian"), 0);
        assert_eq!(kind_rank("озвучка", "english"), 1);
        assert_eq!(kind_rank("субтитры", "russian"), 2);
        assert_eq!(kind_rank("субтитры", "english"), 3);
        assert_eq!(kind_rank("оригинал", "russian"), 4);
        assert_eq!(kind_rank("прочее", "russian"), 5);
        assert_eq!(kind_rank("озвучка", "Russian"), 1);
    }

    #[test]
    fn direct_file_detection_handles_extensions_query_and_fragment() {
        for url in [
            "https://cdn/a.mp4",
            "https://cdn/a.MP4",
            "https://cdn/a.m3u8?token=1",
            "https://cdn/a.webm#t=2",
            "https://cdn/a.mpd?x=1#y",
            "https://cdn/a.Mkv?",
            "https://cdn/a.mp4#",
            "https://cdn/a.mp4\n",
            "https://cdn/a.mp4\r\n",
            "https://cdn/a.mp4\u{2028}",
            "https://cdn/a.mp4?x\n",
            "https://cdn/a.mp4?x\r\n",
            "https://cdn/a.mp4#x\u{2028}",
        ] {
            assert!(is_direct_file(url), "expected direct file: {url:?}");
        }
        for url in [
            "https://cdn/a.jpg",
            "https://cdn/a.mp4/",
            "https://cdn/a.mp4/?x=1",
            "https://cdn/a.mp4x",
            "mp4",
            "",
            "https://cdn/a.mp4\nmore",
            "https://cdn/a.mp4?x\nmore",
        ] {
            assert!(!is_direct_file(url), "expected non-direct: {url:?}");
        }
    }

    #[test]
    fn direct_file_detection_respects_java_line_terminators() {
        assert!(!is_direct_file("https://cdn/a.mp4?x\nmore"));
        assert!(!is_direct_file("https://cdn/a.mp4?x\u{2028}more"));
        assert!(!is_direct_file("https://cdn/a.mp4?x\n\n"));
        assert!(is_direct_file("https://cdn/a.mp4?x\n"));
        assert!(is_direct_file("https://cdn/a.mp4?x\u{2028}"));
        assert!(is_direct_file("https://cdn/a.mp4?x\nhttps://cdn/b.mp4"));
    }

    #[test]
    fn sibnet_shell_requires_all_case_sensitive_markers() {
        assert!(is_sibnet_shell(
            "https://video.sibnet.ru/shell.php?videoid=42"
        ));
        assert!(is_sibnet_shell(
            "prefix video.sibnet.ru/x shell.php videoid="
        ));
        assert!(!is_sibnet_shell("https://video.sibnet.ru/player/42"));
        assert!(!is_sibnet_shell("https://video.sibnet.ru/shell.php"));
        assert!(!is_sibnet_shell(
            "https://video.sibnet.ru/shell.php?video=42"
        ));
        assert!(!is_sibnet_shell(
            "https://VIDEO.SIBNET.RU/shell.php?videoid=42"
        ));
        assert!(!is_sibnet_shell("https://cdn/a.mp4"));
    }

    #[test]
    fn host_score_and_vpn_note_follow_host_priority() {
        let direct = "https://cdn/a.mp4";
        let sibnet = "https://video.sibnet.ru/shell.php?videoid=1";
        let embed = "https://host/embed/1";

        assert_eq!(host_score(direct), 2);
        assert_eq!(host_score(sibnet), 1);
        assert_eq!(host_score(embed), 0);
        assert!(!needs_vpn_note(direct));
        assert!(!needs_vpn_note(sibnet));
        assert!(needs_vpn_note(embed));
        // Kotlin's sibnet checks are case-sensitive, so an upper-case host is
        // still an unclassified embed page.
        assert!(needs_vpn_note(
            "HTTPS://VIDEO.SIBNET.RU/shell.php?videoid=1"
        ));
    }

    #[test]
    fn groups_json_matches_kotlin_shape_and_order() {
        let body = r#"[
            {"id":1,"anime_id":901,"episode":2,"kind":"озвучка","language":"russian","author":"AniDUB","url":"https://video.sibnet.ru/shell.php?videoid=1"},
            {"id":2,"anime_id":901,"episode":1,"kind":"озвучка","language":"russian","author":"AniDUB","url":"https://cdn/2.mp4"},
            {"id":3,"anime_id":901,"episode":1,"kind":"субтитры","language":"russian","author":"","url":"https://cdn/3.mp4"}
        ]"#;
        let output = groups_json(&records_json(body));
        let value: Value = serde_json::from_str(&output).unwrap();
        let groups = value.as_array().unwrap();
        assert_eq!(groups.len(), 2);

        let voice = groups[0].as_object().unwrap();
        assert_eq!(
            voice.keys().map(String::as_str).collect::<Vec<_>>(),
            vec![
                "kind",
                "author",
                "translationId",
                "displayTitle",
                "type",
                "episodeRecords",
                "episodeCandidates"
            ]
        );
        assert_eq!(voice["kind"], json!("озвучка"));
        assert_eq!(
            voice["translationId"],
            json!(translation_id_of("озвучка", "AniDUB"))
        );
        assert_eq!(voice["displayTitle"], json!("AniDUB"));
        assert_eq!(voice["type"], json!("voice"));

        let episode_records = voice["episodeRecords"].as_object().unwrap();
        assert_eq!(
            episode_records
                .keys()
                .map(String::as_str)
                .collect::<Vec<_>>(),
            vec!["2", "1"]
        );
        let first = episode_records["1"].as_object().unwrap();
        assert_eq!(
            first.keys().map(String::as_str).collect::<Vec<_>>(),
            vec!["id", "animeId", "episode", "kind", "language", "author", "url"]
        );
        assert_eq!(first["id"], json!(2));
        assert_eq!(first["animeId"], json!(901));
        assert_eq!(first["url"], json!("https://cdn/2.mp4"));

        let candidates = voice["episodeCandidates"].as_object().unwrap();
        assert_eq!(candidates["1"].as_array().unwrap().len(), 1);
        assert_eq!(candidates["1"][0]["id"], json!(2));

        let subtitles = groups[1].as_object().unwrap();
        assert_eq!(subtitles["author"], json!(""));
        assert_eq!(subtitles["displayTitle"], json!("Субтитры"));
        assert_eq!(subtitles["type"], json!("sub"));
    }

    #[test]
    fn groups_json_returns_empty_array_for_invalid_input() {
        assert_eq!(groups_json("not json"), "[]");
        assert_eq!(groups_json("{}"), "[]");
        assert_eq!(groups_json("[]"), "[]");
    }

    #[test]
    fn group_by_id_returns_the_matching_group_json() {
        let body = r#"[
            {"id":1,"anime_id":1,"episode":1,"kind":"озвучка","language":"russian","author":"AniDUB","url":"https://cdn/1.mp4"},
            {"id":2,"anime_id":1,"episode":1,"kind":"субтитры","language":"russian","author":"Subs","url":"https://cdn/2.mp4"}
        ]"#;
        let all = groups_json(&records_json(body));
        let id = translation_id_of("субтитры", "Subs");
        let found = group_by_id(&all, &id).expect("group");
        let value: Value = serde_json::from_str(&found).unwrap();
        let object = value.as_object().unwrap();
        assert_eq!(
            object.keys().map(String::as_str).collect::<Vec<_>>(),
            vec![
                "kind",
                "author",
                "translationId",
                "displayTitle",
                "type",
                "episodeRecords",
                "episodeCandidates"
            ]
        );
        assert_eq!(object["translationId"], json!(id));
        assert_eq!(object["kind"], json!("субтитры"));
        assert_eq!(object["displayTitle"], json!("Subs"));
    }

    #[test]
    fn group_by_id_handles_missing_and_first_match() {
        let body = r#"[
            {"id":1,"anime_id":1,"episode":1,"kind":"озвучка","language":"russian","author":"A","url":"https://cdn/1.mp4"}
        ]"#;
        let all = groups_json(&records_json(body));
        assert!(group_by_id(&all, "sh0").is_none());
        assert!(group_by_id("not json", "sh0").is_none());
        assert!(group_by_id("{}", "sh0").is_none());
        assert!(group_by_id("[]", "sh0").is_none());

        let duplicates = r#"[
            {"translationId":"x","kind":"first"},
            {"translationId":"x","kind":"second"}
        ]"#;
        let found = group_by_id(duplicates, "x").expect("first group");
        let value: Value = serde_json::from_str(&found).unwrap();
        assert_eq!(value["kind"], json!("first"));
    }
}

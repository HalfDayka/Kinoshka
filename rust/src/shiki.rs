//! Native Shikimori offline index: JSON bundle parsing + the same matching
//! cascade as Kotlin `ShikiOfflineIndex` (full → alias → spaceless → reverse →
//! quoted → core → prefix). The Kotlin class remains the fallback.
//!
//! The index is kept behind an opaque native handle so JVM callers do not
//! transfer 30+ MB of maps across FFI on every lookup.

use crate::title::{
    is_continuation_tail, normalize_title, season_aliases, strip_decorative_markers,
};
use serde::Deserialize;
use serde_json::Value;
use std::collections::{HashMap, HashSet};

#[derive(Clone, Copy)]
struct Entry {
    id: u32,
    score_bp: i32,
}

#[derive(Debug, Deserialize)]
pub struct ShikiQuery {
    pub norms: Vec<String>,
    pub solids: Vec<String>,
    pub cores: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ShikiMatch {
    pub entry_ids: Vec<u32>,
    pub level: String,
}

pub struct ShikiIndex {
    by_id: HashMap<u32, Entry>,
    norm_map: HashMap<String, Vec<u32>>,
    solid_map: HashMap<String, Vec<u32>>,
    core_map: HashMap<String, Vec<u32>>,
    quoted_map: HashMap<String, Vec<u32>>,
    sorted_norms: Vec<String>,
}

impl ShikiIndex {
    pub fn parse(bytes: &[u8]) -> Option<ShikiIndex> {
        let root: Value = serde_json::from_slice(bytes).ok()?;
        let entries = root.get("entries")?.as_array()?;

        let mut by_id = HashMap::with_capacity(34_000);
        let mut norm_map: HashMap<String, Vec<u32>> = HashMap::with_capacity(90_000);
        let mut solid_map: HashMap<String, Vec<u32>> = HashMap::with_capacity(90_000);
        let mut core_map: HashMap<String, Vec<u32>> = HashMap::with_capacity(60_000);
        let mut quoted_map: HashMap<String, Vec<u32>> = HashMap::with_capacity(512);

        for element in entries {
            let Some(row) = element.as_array() else {
                continue;
            };
            if row.len() < 9 {
                continue;
            }
            let Some(id) = row.first().and_then(Value::as_i64) else {
                continue;
            };
            if id <= 0 || id > u32::MAX as i64 {
                continue;
            }
            let id = id as u32;
            let score_bp = row
                .get(3)
                .and_then(Value::as_i64)
                .unwrap_or(0)
                .clamp(i32::MIN as i64, i32::MAX as i64) as i32;
            by_id.insert(id, Entry { id, score_bp });

            let mut titles: Vec<String> = Vec::with_capacity(8);
            let mut seen: HashSet<String> = HashSet::with_capacity(8);
            for column in [4usize, 5, 6] {
                let value = row.get(column).and_then(Value::as_str).unwrap_or("");
                let normalized = normalize_title(value);
                if !normalized.is_empty() && seen.insert(normalized.clone()) {
                    titles.push(normalized);
                }
            }
            if let Some(synonyms) = row.get(7).and_then(Value::as_array) {
                for synonym in synonyms {
                    let normalized = normalize_title(synonym.as_str().unwrap_or(""));
                    if !normalized.is_empty() && seen.insert(normalized.clone()) {
                        titles.push(normalized);
                    }
                }
            }

            for title in titles {
                add(&mut norm_map, &title, id);
                let solid = title.replace(' ', "");
                if !solid.is_empty() {
                    add(&mut solid_map, &solid, id);
                }
                let core = strip_decorative_markers(&title);
                if !core.is_empty() {
                    add(&mut core_map, &core, id);
                }
            }

            if let Some(quoted) = row.get(8).and_then(Value::as_array) {
                for alias in quoted {
                    let normalized = normalize_title(alias.as_str().unwrap_or(""));
                    if !normalized.is_empty() {
                        add(&mut quoted_map, &normalized, id);
                    }
                }
            }
        }

        let mut sorted_norms: Vec<String> = norm_map.keys().cloned().collect();
        sorted_norms.sort();

        Some(ShikiIndex {
            by_id,
            norm_map,
            solid_map,
            core_map,
            quoted_map,
            sorted_norms,
        })
    }

    pub fn match_titles(&self, query: &ShikiQuery) -> Option<ShikiMatch> {
        // L1: exact normalized name.
        for wanted in &query.norms {
            if let Some(candidates) = self.norm_map.get(wanted) {
                if let Some(hit) = self.top(candidates, "full") {
                    return Some(hit);
                }
            }
        }

        // L2: season aliases, keeping the season number.
        for wanted in &query.norms {
            let mut candidates = HashSet::new();
            for alias in season_aliases(wanted) {
                if let Some(ids) = self.norm_map.get(&alias) {
                    candidates.extend(ids.iter().copied());
                }
            }
            if let Some(hit) = self.top_set(&candidates, "alias") {
                return Some(hit);
            }
        }

        // L3: spaceless exact.
        let mut candidates = HashSet::new();
        for solid in &query.solids {
            if let Some(ids) = self.solid_map.get(solid) {
                candidates.extend(ids.iter().copied());
            }
        }
        if let Some(hit) = self.top_set(&candidates, "spaceless") {
            return Some(hit);
        }

        // L4: reverse prefix (wanted is the beginning of a candidate name).
        for wanted in &query.norms {
            let prefix = format!("{wanted} ");
            let lower_bound = self
                .sorted_norms
                .partition_point(|candidate| candidate.as_str() < prefix.as_str());
            let mut candidates = HashSet::new();
            for candidate in &self.sorted_norms[lower_bound..] {
                if !candidate.starts_with(&prefix) {
                    break;
                }
                let tail = candidate[prefix.len()..].trim();
                if !tail.is_empty() && !is_continuation_tail(tail) {
                    if let Some(ids) = self.norm_map.get(candidate) {
                        candidates.extend(ids.iter().copied());
                    }
                }
            }
            if let Some(hit) = self.top_set(&candidates, "reverse") {
                return Some(hit);
            }
        }

        // L5: quoted alias.
        let mut candidates = HashSet::new();
        for wanted in &query.norms {
            if let Some(ids) = self.quoted_map.get(wanted) {
                candidates.extend(ids.iter().copied());
            }
        }
        if let Some(hit) = self.top_set(&candidates, "quoted") {
            return Some(hit);
        }

        // L6: core without decorative markers.
        let mut candidates = HashSet::new();
        for core in &query.cores {
            if core.is_empty() {
                continue;
            }
            if let Some(ids) = self.core_map.get(core) {
                candidates.extend(ids.iter().copied());
            }
        }
        if let Some(hit) = self.top_set(&candidates, "core") {
            return Some(hit);
        }

        // L7: candidate is a prefix of the wanted query.
        for wanted in &query.norms {
            let words: Vec<&str> = wanted.split(' ').collect();
            let mut candidates = HashSet::new();
            for count in 1..words.len() {
                let prefix = words[..count].join(" ");
                let long_enough = prefix.chars().count() >= 6
                    || prefix.chars().any(|value| value as u32 >= 0x2E80);
                if !long_enough {
                    continue;
                }
                if let Some(ids) = self.norm_map.get(&prefix) {
                    candidates.extend(ids.iter().copied());
                }
            }
            if let Some(hit) = self.top_set(&candidates, "prefix") {
                return Some(hit);
            }
        }

        None
    }

    fn top(&self, candidates: &[u32], level: &str) -> Option<ShikiMatch> {
        let set: HashSet<u32> = candidates.iter().copied().collect();
        self.top_set(&set, level)
    }

    fn top_set(&self, candidates: &HashSet<u32>, level: &str) -> Option<ShikiMatch> {
        if candidates.is_empty() {
            return None;
        }
        let mut entries: Vec<&Entry> = candidates
            .iter()
            .filter_map(|id| self.by_id.get(id))
            .collect();
        if entries.is_empty() {
            return None;
        }
        entries.sort_by(|a, b| b.score_bp.cmp(&a.score_bp).then_with(|| a.id.cmp(&b.id)));
        entries.truncate(3);
        Some(ShikiMatch {
            entry_ids: entries.iter().map(|entry| entry.id).collect(),
            level: level.to_string(),
        })
    }
}

fn add(map: &mut HashMap<String, Vec<u32>>, key: &str, id: u32) {
    if key.is_empty() {
        return;
    }
    map.entry(key.to_string()).or_default().push(id);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bundle() -> &'static str {
        r#"{"entries":[
            [1,2011,"tv",900,"Steins;Gate","Врата Штейна","Steins;Gate",["Steins Gate"],[]],
            [2,2015,"tv",850,"Steins;Gate 0","Врата Штейна 0","Steins;Gate 0",[],[]],
            [3,2018,"tv",700,"Steins;Gate 0 Special","Врата Штейна 0 спешл","Steins;Gate 0 Special",[],[]]
        ]}"#
    }

    #[test]
    fn parses_and_matches_full_name() {
        let index = ShikiIndex::parse(bundle().as_bytes()).expect("index");
        let hit = index
            .match_titles(&ShikiQuery {
                norms: vec!["steins gate".to_string()],
                solids: vec!["steinsgate".to_string()],
                cores: vec!["steins gate".to_string()],
            })
            .expect("match");
        assert_eq!(hit.level, "full");
        assert_eq!(hit.entry_ids, vec![1]);
    }

    #[test]
    fn matches_russian_title() {
        let index = ShikiIndex::parse(bundle().as_bytes()).expect("index");
        let hit = index
            .match_titles(&ShikiQuery {
                norms: vec!["bpata шteйha".to_string()],
                solids: vec![],
                cores: vec![],
            })
            .expect("match");
        assert_eq!(hit.entry_ids, vec![1]);
    }

    #[test]
    fn matches_spaceless_and_alias() {
        let index = ShikiIndex::parse(bundle().as_bytes()).expect("index");
        let hit = index
            .match_titles(&ShikiQuery {
                norms: vec!["steins gate".to_string()],
                solids: vec!["steinsgate".to_string()],
                cores: vec![],
            })
            .expect("match");
        assert_eq!(hit.entry_ids, vec![1]);

        let alias_hit = index
            .match_titles(&ShikiQuery {
                norms: vec!["steins gate 0".to_string()],
                solids: vec![],
                cores: vec![],
            })
            .expect("match");
        assert_eq!(alias_hit.entry_ids, vec![2]);
    }
}

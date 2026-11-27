#![allow(dead_code)]

//! Shared quality-ladder rules for source resolvers and downloads.
//!
//! Mirrors `AnimePlaybackModels.kt`: descending preference, cap by a requested
//! quality, URL lookup and the short UI badge. Kept pure so it can be reused by
//! provider resolvers, the download engine and Kotlin through thin FFI later.

use std::collections::BTreeMap;

/// Best first. One constant so every resolver agrees what "Auto/max" means.
pub const QUALITY_PREFERENCE_DESC: [&str; 7] =
    ["2160p", "1440p", "1080p", "720p", "480p", "360p", "240p"];

/// Numeric rank of a `NNNNp` label; unknown/absent labels rank 0.
pub fn quality_rank(quality: Option<&str>) -> i32 {
    let Some(value) = quality else {
        return 0;
    };
    let number = value.split('p').next().unwrap_or("");
    if number.is_empty() || number.len() > 4 {
        return 0;
    }
    number.parse::<i32>().unwrap_or(0)
}

/// Returns the ladder key closest to `preferred` at or below it.
///
/// `None`/blank means the best available rung. If the requested cap is below
/// every advertised rung, the lowest known rung is returned (better than
/// failing). Empty ladders return `None`.
pub fn pick_capped_quality_key(
    ladder: &BTreeMap<String, String>,
    preferred: Option<&str>,
) -> Option<String> {
    if ladder.is_empty() {
        return None;
    }
    let best = QUALITY_PREFERENCE_DESC
        .iter()
        .find(|quality| ladder.contains_key(**quality))
        .map(|quality| (*quality).to_string());
    let cap = quality_rank(preferred);
    let preferred = preferred.unwrap_or("").trim();
    if preferred.is_empty() || cap <= 0 {
        return best.or_else(|| ladder.keys().next().cloned());
    }

    if let Some(key) = QUALITY_PREFERENCE_DESC
        .iter()
        .filter(|quality| {
            let rank = quality_rank(Some(**quality));
            (1..=cap).contains(&rank)
        })
        .find(|quality| ladder.contains_key(**quality))
    {
        return Some((*key).to_string());
    }

    ladder
        .keys()
        .filter(|key| quality_rank(Some(key.as_str())) > 0)
        .min_by_key(|key| quality_rank(Some(key.as_str())))
        .cloned()
        .or(best)
        .or_else(|| ladder.keys().next().cloned())
}

/// URL for the capped pick, if the ladder is non-empty.
pub fn pick_capped_quality_url(
    ladder: &BTreeMap<String, String>,
    preferred: Option<&str>,
) -> Option<String> {
    let key = pick_capped_quality_key(ladder, preferred)?;
    ladder.get(&key).cloned()
}

/// Short badge label: 2160p → 4K, 1440p → 2K, 1080p → FHD, 720p → HD,
/// <240p → LD, <720p → SD; otherwise `Np`. Unknown/under-100 labels → None.
pub fn quality_badge_label(quality: Option<&str>) -> Option<String> {
    let value = quality?;
    let number = value.split('p').next().unwrap_or("");
    if number.is_empty() || number.len() > 4 {
        return None;
    }
    let height = number.parse::<i32>().ok()?;
    if height < 100 {
        return None;
    }
    Some(match height {
        2160 => "4K".to_string(),
        1440 => "2K".to_string(),
        1080 => "FHD".to_string(),
        720 => "HD".to_string(),
        100..=239 => "LD".to_string(),
        240..=719 => "SD".to_string(),
        _ => format!("{height}p"),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ladder(entries: &[(&str, &str)]) -> BTreeMap<String, String> {
        entries
            .iter()
            .map(|(key, value)| ((*key).to_string(), (*value).to_string()))
            .collect()
    }

    #[test]
    fn ranks_known_and_unknown_labels() {
        assert_eq!(quality_rank(Some("1080p")), 1080);
        assert_eq!(quality_rank(Some("2160p")), 2160);
        assert_eq!(quality_rank(Some("Auto")), 0);
        assert_eq!(quality_rank(Some("")), 0);
        assert_eq!(quality_rank(None), 0);
        assert_eq!(quality_rank(Some("12345p")), 0);
    }

    #[test]
    fn picks_best_when_no_cap() {
        let map = ladder(&[("720p", "a"), ("1080p", "b"), ("480p", "c")]);
        assert_eq!(
            pick_capped_quality_key(&map, None).as_deref(),
            Some("1080p")
        );
        assert_eq!(
            pick_capped_quality_key(&map, Some("")).as_deref(),
            Some("1080p")
        );
    }

    #[test]
    fn caps_at_or_below_requested() {
        let map = ladder(&[("2160p", "a"), ("1080p", "b"), ("720p", "c")]);
        assert_eq!(
            pick_capped_quality_key(&map, Some("1080p")).as_deref(),
            Some("1080p")
        );
        assert_eq!(
            pick_capped_quality_key(&map, Some("900p")).as_deref(),
            Some("720p")
        );
    }

    #[test]
    fn falls_back_to_lowest_when_cap_is_tiny() {
        let map = ladder(&[("1080p", "a"), ("720p", "b"), ("480p", "c")]);
        assert_eq!(
            pick_capped_quality_key(&map, Some("360p")).as_deref(),
            Some("480p")
        );
    }

    #[test]
    fn returns_none_for_empty_ladder() {
        assert!(pick_capped_quality_key(&BTreeMap::new(), Some("1080p")).is_none());
        assert!(pick_capped_quality_url(&BTreeMap::new(), None).is_none());
    }

    #[test]
    fn resolves_url() {
        let map = ladder(&[("1080p", "https://cdn/1080.m3u8")]);
        assert_eq!(
            pick_capped_quality_url(&map, Some("1080p")).as_deref(),
            Some("https://cdn/1080.m3u8")
        );
    }

    #[test]
    fn badges_match_ui() {
        assert_eq!(quality_badge_label(Some("2160p")).as_deref(), Some("4K"));
        assert_eq!(quality_badge_label(Some("1440p")).as_deref(), Some("2K"));
        assert_eq!(quality_badge_label(Some("1080p")).as_deref(), Some("FHD"));
        assert_eq!(quality_badge_label(Some("720p")).as_deref(), Some("HD"));
        assert_eq!(quality_badge_label(Some("360p")).as_deref(), Some("SD"));
        assert_eq!(quality_badge_label(Some("144p")).as_deref(), Some("LD"));
        assert_eq!(quality_badge_label(Some("540p")).as_deref(), Some("SD"));
        assert_eq!(quality_badge_label(Some("90p")), None);
        assert_eq!(quality_badge_label(None), None);
    }
}

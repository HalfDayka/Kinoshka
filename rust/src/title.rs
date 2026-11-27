//! Title normalization and matching helpers shared by native resolvers.
//!
//! This mirrors `TitleMatching.kt`: normalization, decorative-marker stripping,
//! season aliases/tails, season-kind disambiguation and candidate scoring.
//! Keep the rules in sync with Kotlin when either side changes.
//!
//! Digit classes use `[0-9]` rather than `\d`: Kotlin/Java `\d` is ASCII-only by
//! default, while the Rust regex crate's `\d` is Unicode-aware. Normalization
//! keeps `\p{Nd}` digits of every script, so the distinction is observable.

// The scoring/season API is ported ahead of its native call sites: most
// consumers still run through Kotlin, so these entry points are dormant here.
#![allow(dead_code)]

use once_cell::sync::Lazy;
use regex::Regex;
use std::collections::BTreeSet;

static PARENS_RE: Lazy<Regex> = Lazy::new(|| Regex::new(r"\([^)]*\)").expect("valid parens regex"));
static NON_ALNUM_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"[^\p{L}\p{Nd}]+").expect("valid non-alnum regex"));
static SPACES_RE: Lazy<Regex> = Lazy::new(|| Regex::new(r"\s+").expect("valid spaces regex"));

static TRAILING_SEASON_MARKER_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(
        r"\s+(tv\s*[0-9]+|s[0-9]+|[0-9]+(?:nd|rd|th)?\s+season|season\s+[0-9]+|part\s+[0-9]+|тв\s*[0-9]+|[0-9]+)$",
    )
    .expect("valid trailing season regex")
});
static LEADING_MOVIE_MARKER_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"^(gekijouban|eiga)\s+").expect("valid leading movie regex"));

static TRAILING_TV_SEASON_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\s+tv\s*([0-9]+)$").expect("valid tv season regex"));
static TRAILING_S_SEASON_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\s+s([0-9]+)$").expect("valid s season regex"));
static TRAILING_BARE_SEASON_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\s+([0-9]+)$").expect("valid bare season regex"));

static SEQUEL_TAIL_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(
        r"^(tv\s*[0-9]+|s[0-9]+|[0-9]+(?:nd|rd|th)?\s+season|season\s+[0-9]+|part\s+[0-9]+|ii|iii|iv|[0-9]+)$",
    )
    .expect("valid sequel tail regex")
});
static NUMBERED_TAIL_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"^([0-9]+|ii|iii|iv)\b.*").expect("valid numbered tail regex"));

static TRAILING_EPISODE_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(^| )([0-9]{1,3})$").expect("valid trailing episode regex"));

static QUOTED_ALIAS_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r#""([^"]+)""#).expect("valid quoted alias regex"));

static RAW_SPECIAL_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"(^|\s|:)(спецвыпуск[а-я]*|спешл[а-я]*|specials?)(\s|$|:)")
        .expect("valid raw special regex")
});

static SEASON_TV_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\btv\s*([0-9]{1,2})\b").expect("valid tv season regex"));
static SEASON_TV_RU_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(^|\s)тв\s*([0-9]{1,2})(\s|$)").expect("valid ru tv season regex"));
static SEASON_S_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\bs([0-9]{1,2})\b").expect("valid s season regex"));
static SEASON_ORDINAL_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"\b([0-9]{1,2})(?:st|nd|rd|th)\s+seasons?\b").expect("valid ordinal season regex")
});
static SEASON_WORD_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\bseasons?\s+([0-9]{1,2})\b").expect("valid word season regex"));
static SEASON_RU_WORD_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"(^|\s)([0-9]{1,2})\s+сезон[а-я]*(\s|$)").expect("valid ru word season regex")
});
static SEASON_PART_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"(^|\s)(?:part|часть)\s*([0-9]{1,2})(\s|$)").expect("valid part season regex")
});
static SEASON_TRAILING_DIGIT_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\s([0-9])\s*$").expect("valid trailing digit season regex"));
static SEASON_ROMAN_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\b(ii|iii|iv|vi|vii|viii)\b").expect("valid roman season regex"));
static SEASON_WORDNAME_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(
        r"(^|\s)(?:first|second|third|fourth|fifth|sixth|первый|второй|третий|четвертый|пятый|шестой)\s+(?:season|сезон[а-я]*)(\s|$)",
    )
    .expect("valid wordname season regex")
});

static KIND_MOVIE_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"\b(gekijouban|eiga|movies?|films?)\b").expect("valid movie kind regex")
});
static KIND_MOVIE_RU_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(^|\s)фильм(\s|$)").expect("valid ru movie kind regex"));
static KIND_OVA_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\b(ova|oad)\b").expect("valid ova kind regex"));
static KIND_OVA_RU_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(^|\s)ова(\s|$)").expect("valid ru ova kind regex"));
static KIND_ONA_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\bona\b").expect("valid ona kind regex"));
static KIND_SPECIAL_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"\b(specials?)\b").expect("valid special kind regex"));
static KIND_SPECIAL_RU_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"(^|\s)(спешл[а-я]*|спецвыпуск[а-я]*|спецвыпуски)(\s|$)")
        .expect("valid ru special kind regex")
});
static KIND_TV_RE: Lazy<Regex> = Lazy::new(|| Regex::new(r"\btv\b").expect("valid tv kind regex"));
static KIND_TV_RU_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(^|\s)тв(\s|$)").expect("valid ru tv kind regex"));

/// Kind names used by [`SeasonKindInfo`] and the veto/conflict rules.
pub const KIND_TV: &str = "tv";
pub const KIND_TV_SPECIAL: &str = "tv_special";
pub const KIND_SPECIAL: &str = "special";
pub const KIND_MOVIE: &str = "movie";
pub const KIND_OVA: &str = "ova";
pub const KIND_ONA: &str = "ona";

/// Same as `TitleMatching.CandidateView`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CandidateView {
    pub key: String,
    pub title: String,
}

/// Season/kind signature of a title. `season = None` means a bare title,
/// `kind = None` means the kind is not expressed (or is ambiguous).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SeasonKindInfo {
    pub season: Option<i32>,
    pub kind: Option<&'static str>,
}

/// Same transformations as `TitleMatching.normalizeTitle`.
pub fn normalize_title(raw: &str) -> String {
    let mut value = raw.to_lowercase();
    value = value
        .replace(['ё', 'э'], "е")
        .replace(['ψ', 'Ψ'], "psi")
        .replace('а', "a")
        .replace('е', "e")
        .replace('о', "o")
        .replace('р', "p")
        .replace('с', "c")
        .replace('х', "x")
        .replace('і', "i")
        .replace('н', "h")
        .replace('м', "m")
        .replace('т', "t")
        .replace('к', "k")
        .replace('в', "b")
        .replace('у', "y");
    value = PARENS_RE.replace_all(&value, " ").into_owned();
    value = NON_ALNUM_RE.replace_all(&value, " ").into_owned();
    SPACES_RE.replace_all(value.trim(), " ").into_owned()
}

/// Same as `TitleMatching.stripDecorativeMarkers`.
pub fn strip_decorative_markers(normalized: &str) -> String {
    let without_trailing = TRAILING_SEASON_MARKER_RE.replace(normalized, "");
    let without_leading = LEADING_MOVIE_MARKER_RE.replace(without_trailing.trim(), "");
    let result = without_leading.trim();
    if result.is_empty() {
        normalized.to_string()
    } else {
        result.to_string()
    }
}

/// Same as `TitleMatching.isSequelTail`.
pub fn is_sequel_tail(tail: &str) -> bool {
    SEQUEL_TAIL_RE.is_match(tail)
}

/// Same as `TitleMatching.isContinuationTail`.
pub fn is_continuation_tail(tail: &str) -> bool {
    is_sequel_tail(tail) || NUMBERED_TAIL_RE.is_match(tail)
}

/// Same as `TitleMatching.seasonAliases`.
pub fn season_aliases(normalized: &str) -> Vec<String> {
    if let Some(caps) = TRAILING_TV_SEASON_RE.captures(normalized) {
        if let Some(value) = parse_number(&caps[1]) {
            return aliases_at(normalized, caps.get(0).unwrap().start(), value);
        }
    }
    if let Some(caps) = TRAILING_S_SEASON_RE.captures(normalized) {
        if let Some(value) = parse_number(&caps[1]) {
            return aliases_at(normalized, caps.get(0).unwrap().start(), value);
        }
    }
    if let Some(caps) = TRAILING_BARE_SEASON_RE.captures(normalized) {
        if let Some(value) = parse_number(&caps[1]) {
            if (2..=9).contains(&value) {
                return aliases_at(normalized, caps.get(0).unwrap().start(), value);
            }
        }
    }
    Vec::new()
}

fn aliases_at(normalized: &str, start: usize, n: i32) -> Vec<String> {
    let prefix = &normalized[..start];
    vec![
        format!("{} {} season", prefix, ordinal(n)),
        format!("{} season {}", prefix, n),
    ]
}

fn ordinal(n: i32) -> String {
    match n {
        1 => "1st".to_string(),
        2 => "2nd".to_string(),
        3 => "3rd".to_string(),
        _ => format!("{n}th"),
    }
}

fn parse_number(value: &str) -> Option<i32> {
    value.parse().ok()
}

/// Same as `TitleMatching.parseSeasonKindRaw`: parses the normalized title and
/// falls back to the raw string for Cyrillic specials that transliteration hides.
pub fn parse_season_kind_raw(raw: &str) -> SeasonKindInfo {
    let base = parse_season_kind(&normalize_title(raw));
    if base.kind.is_some() {
        return base;
    }
    let kind = if RAW_SPECIAL_RE.is_match(&raw.to_lowercase()) {
        Some(KIND_SPECIAL)
    } else {
        None
    };
    SeasonKindInfo { kind, ..base }
}

/// Same as `TitleMatching.parseSeasonKind`: several different season numbers or
/// kinds are ambiguous and collapse to `None`.
pub fn parse_season_kind(normalized: &str) -> SeasonKindInfo {
    let mut seasons = BTreeSet::new();
    for caps in SEASON_TV_RE.captures_iter(normalized) {
        add_season(&mut seasons, &caps[1]);
    }
    for caps in SEASON_TV_RU_RE.captures_iter(normalized) {
        add_season(&mut seasons, &caps[2]);
    }
    for caps in SEASON_S_RE.captures_iter(normalized) {
        add_season(&mut seasons, &caps[1]);
    }
    for caps in SEASON_ORDINAL_RE.captures_iter(normalized) {
        add_season(&mut seasons, &caps[1]);
    }
    for caps in SEASON_WORD_RE.captures_iter(normalized) {
        add_season(&mut seasons, &caps[1]);
    }
    for caps in SEASON_RU_WORD_RE.captures_iter(normalized) {
        add_season(&mut seasons, &caps[2]);
    }
    for caps in SEASON_PART_RE.captures_iter(normalized) {
        add_season(&mut seasons, &caps[2]);
    }
    if let Some(caps) = SEASON_TRAILING_DIGIT_RE.captures(normalized) {
        add_season(&mut seasons, &caps[1]);
    }
    for caps in SEASON_ROMAN_RE.captures_iter(normalized) {
        if let Some(season) = roman_season(&caps[1]) {
            seasons.insert(season);
        }
    }
    for caps in SEASON_WORDNAME_RE.captures_iter(normalized) {
        let matched = caps.get(0).map(|m| m.as_str()).unwrap_or("");
        if let Some(word) = matched.split_whitespace().next() {
            if let Some(season) = word_name_season(word) {
                seasons.insert(season);
            }
        }
    }

    let mut kinds = BTreeSet::new();
    add_kind(&mut kinds, KIND_MOVIE_RE.is_match(normalized), KIND_MOVIE);
    add_kind(
        &mut kinds,
        KIND_MOVIE_RU_RE.is_match(normalized),
        KIND_MOVIE,
    );
    add_kind(&mut kinds, KIND_OVA_RE.is_match(normalized), KIND_OVA);
    add_kind(&mut kinds, KIND_OVA_RU_RE.is_match(normalized), KIND_OVA);
    add_kind(&mut kinds, KIND_ONA_RE.is_match(normalized), KIND_ONA);
    add_kind(
        &mut kinds,
        KIND_SPECIAL_RE.is_match(normalized),
        KIND_SPECIAL,
    );
    add_kind(
        &mut kinds,
        KIND_SPECIAL_RU_RE.is_match(normalized),
        KIND_SPECIAL,
    );
    add_kind(&mut kinds, KIND_TV_RE.is_match(normalized), KIND_TV);
    add_kind(&mut kinds, KIND_TV_RU_RE.is_match(normalized), KIND_TV);

    SeasonKindInfo {
        season: if seasons.len() == 1 {
            seasons.first().copied()
        } else {
            None
        },
        kind: if kinds.len() == 1 {
            kinds.first().copied()
        } else {
            None
        },
    }
}

fn add_season(seasons: &mut BTreeSet<i32>, value: &str) {
    if let Ok(season) = value.parse::<i32>() {
        if (0..=12).contains(&season) {
            seasons.insert(season);
        }
    }
}

fn add_kind(kinds: &mut BTreeSet<&'static str>, present: bool, kind: &'static str) {
    if present {
        kinds.insert(kind);
    }
}

fn roman_season(value: &str) -> Option<i32> {
    match value {
        "ii" => Some(2),
        "iii" => Some(3),
        "iv" => Some(4),
        "vi" => Some(6),
        "vii" => Some(7),
        "viii" => Some(8),
        _ => None,
    }
}

fn word_name_season(word: &str) -> Option<i32> {
    match word {
        "first" | "первый" => Some(1),
        "second" | "второй" => Some(2),
        "third" | "третий" => Some(3),
        "fourth" | "четвертый" => Some(4),
        "fifth" | "пятый" => Some(5),
        "sixth" | "шестой" => Some(6),
        _ => None,
    }
}

/// Same as `TitleMatching.kindsCompatible`: `tv_special` bridges TV and specials.
pub fn kinds_compatible(a: &str, b: &str) -> bool {
    if a == b {
        return true;
    }
    matches!(
        (a, b),
        (KIND_TV, KIND_TV_SPECIAL)
            | (KIND_TV_SPECIAL, KIND_TV)
            | (KIND_SPECIAL, KIND_TV_SPECIAL)
            | (KIND_TV_SPECIAL, KIND_SPECIAL)
    )
}

/// Same as `TitleMatching.seasonKindVeto`: veto only on an explicit contradiction.
pub fn season_kind_veto(
    rel_season: Option<i32>,
    rel_kind: Option<&str>,
    rel_year: Option<i32>,
    cand_season: Option<i32>,
    cand_kind: Option<&str>,
    cand_year: Option<i32>,
) -> bool {
    if rel_season.is_some() && cand_season.is_some() && rel_season != cand_season {
        return true;
    }
    if rel_season.is_some()
        && cand_season.is_none()
        && rel_year.is_some()
        && cand_year.is_some()
        && rel_year != cand_year
    {
        return true;
    }
    if rel_kind.is_some()
        && cand_kind.is_some()
        && !kinds_compatible(rel_kind.unwrap(), cand_kind.unwrap())
    {
        return true;
    }
    false
}

/// Same as `TitleMatching.seasonKindConflict`: stricter one-sided season/special
/// checks on top of [`season_kind_veto`], used when picking a source by title.
pub fn season_kind_conflict(
    rel_season: Option<i32>,
    rel_kind: Option<&str>,
    cand_season: Option<i32>,
    cand_kind: Option<&str>,
) -> bool {
    if season_kind_veto(rel_season, rel_kind, None, cand_season, cand_kind, None) {
        return true;
    }
    if rel_season.is_some_and(|season| cand_season.is_none() && season > 1) {
        return true;
    }
    if cand_season.is_some_and(|season| rel_season.is_none() && season > 1) {
        return true;
    }
    if rel_kind
        .is_some_and(|kind| cand_kind.is_none() && matches!(kind, KIND_SPECIAL | KIND_TV_SPECIAL))
    {
        return true;
    }
    if cand_kind
        .is_some_and(|kind| rel_kind.is_none() && matches!(kind, KIND_SPECIAL | KIND_TV_SPECIAL))
    {
        return true;
    }
    false
}

/// Same as `TitleMatching.quotedAliases`: quoted segments are colloquial names.
pub fn quoted_aliases(normalized_candidate: &str) -> Vec<String> {
    QUOTED_ALIAS_RE
        .captures_iter(normalized_candidate)
        .map(|caps| normalize_title(&caps[1]))
        .filter(|alias| !alias.is_empty())
        .collect()
}

/// Same as `TitleMatching.slugWords`: article slug → human-readable words.
pub fn slug_words(path: &str) -> String {
    let file = path.rsplit('/').next().unwrap_or(path);
    let stem = file
        .split_once(".html")
        .map(|(head, _)| head)
        .unwrap_or(file);
    stem.replace('-', " ")
}

/// Same as `TitleMatching.trailingEpisode`: episode number or `i32::MAX`.
pub(crate) fn trailing_episode(normalized_title: &str) -> i32 {
    TRAILING_EPISODE_RE
        .captures(normalized_title)
        .and_then(|caps| caps.get(2))
        .and_then(|m| m.as_str().parse::<i32>().ok())
        .unwrap_or(i32::MAX)
}

/// Same as `TitleMatching.pickBest`: scores the hits and returns the best key.
///
/// `guard_title` is the original full title; it stops a derived query (e.g. the
/// short “Nukitashi”) from selecting the base season when looking for specials.
pub fn pick_best(
    items: &[CandidateView],
    query: &str,
    guard_title: Option<&str>,
) -> Option<String> {
    let wanted = normalize_title(query);
    if wanted.is_empty() {
        return None;
    }
    let normalized: Vec<(String, String)> = items
        .iter()
        .map(|item| (normalize_title(&item.title), item.key.clone()))
        .collect();
    pick_best_normalized(&normalized, &wanted, guard_title.map(parse_season_kind_raw))
}

/// Same as `TitleMatching.pickBestNormalized`: the scoring loop over
/// pre-normalized `(normalized_title, key)` pairs.
///
/// Equal scores go to the lowest trailing episode number, then to the shortest
/// title, then to the earliest candidate.
pub fn pick_best_normalized(
    normed: &[(String, String)],
    query: &str,
    guard: Option<SeasonKindInfo>,
) -> Option<String> {
    let wanted = normalize_title(query);
    if wanted.is_empty() {
        return None;
    }

    let cjk_wanted = wanted.chars().any(|ch| ch as u32 >= 0x2E80);
    let min_contain = if cjk_wanted { 3 } else { 6 };
    let contain_regex = if utf16_len(&wanted) >= min_contain {
        Some(
            Regex::new(&format!("(^| ){}( |$)", regex::escape(&wanted)))
                .expect("valid containment regex"),
        )
    } else {
        None
    };
    let solid_wanted = wanted.replace(' ', "");
    let wanted_season_kind = parse_season_kind(&wanted);

    let mut best_key: Option<String> = None;
    let mut best_score: i32 = 0;
    let mut best_length = usize::MAX;
    let mut best_episode = i32::MAX;

    for (candidate, key) in normed {
        if candidate.is_empty() {
            continue;
        }
        let candidate_season_kind = parse_season_kind(candidate);
        if season_kind_conflict(
            wanted_season_kind.season,
            wanted_season_kind.kind,
            candidate_season_kind.season,
            candidate_season_kind.kind,
        ) {
            continue;
        }
        if guard.is_some_and(|guard| {
            season_kind_conflict(
                guard.season,
                guard.kind,
                candidate_season_kind.season,
                candidate_season_kind.kind,
            )
        }) {
            continue;
        }
        let score = score_candidate(
            candidate,
            &wanted,
            min_contain,
            contain_regex.as_ref(),
            &solid_wanted,
        );
        if score <= 0 {
            continue;
        }
        let episode = trailing_episode(candidate);
        let length = utf16_len(candidate);
        if score > best_score
            || (score == best_score
                && (episode < best_episode || (episode == best_episode && length < best_length)))
        {
            best_score = score;
            best_length = length;
            best_episode = episode;
            best_key = Some(key.clone());
        }
    }

    best_key
}

/// Same as `TitleMatching.scoreCandidate` (private there as well).
fn score_candidate(
    candidate: &str,
    wanted: &str,
    min_contain: usize,
    contain_regex: Option<&Regex>,
    solid_wanted: &str,
) -> i32 {
    if candidate == wanted {
        return 100;
    }
    // Candidate starts with the whole wanted phrase → series entry; prefer low episode numbers.
    if let Some(rest) = candidate.strip_prefix(wanted) {
        if rest.is_empty() {
            return 95;
        }
        if let Some(tail) = rest.strip_prefix(' ') {
            let tail = tail.trim();
            if let Some(episode) = tail.parse::<i32>().ok().filter(|n| (1..=99).contains(n)) {
                return 90 - episode.min(20);
            }
            return if utf16_len(tail) <= 12 { 78 } else { 70 };
        }
    }
    // Wanted extends the candidate ("Kowaku no Toki" vs earlier franchise entry) — usable.
    if wanted
        .strip_prefix(candidate)
        .is_some_and(|rest| rest.starts_with(' '))
    {
        return 55;
    }
    // Whole-word containment, only for distinctive phrases.
    if contain_regex.is_some_and(|regex| regex.is_match(candidate)) {
        return 60;
    }
    // Romaji dash: «Oneechan» vs «Onee-chan» — compare without spaces.
    if utf16_len(solid_wanted) >= min_contain && candidate.replace(' ', "").contains(solid_wanted) {
        return 50;
    }
    -1
}

/// Kotlin `String.length` is UTF-16 code units; tie-breaks compare lengths.
fn utf16_len(value: &str) -> usize {
    value.encode_utf16().count()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn view(key: &str, title: &str) -> CandidateView {
        CandidateView {
            key: key.to_string(),
            title: title.to_string(),
        }
    }

    fn conflict(a: &str, b: &str) -> bool {
        let a = parse_season_kind(&normalize_title(a));
        let b = parse_season_kind(&normalize_title(b));
        season_kind_conflict(a.season, a.kind, b.season, b.kind)
    }

    /// Mirrors the argument preparation inside `pick_best_normalized`.
    fn score(candidate: &str, wanted: &str) -> i32 {
        let wanted = normalize_title(wanted);
        let candidate = normalize_title(candidate);
        let min_contain = if wanted.chars().any(|ch| ch as u32 >= 0x2E80) {
            3
        } else {
            6
        };
        let contain_regex = if utf16_len(&wanted) >= min_contain {
            Some(
                Regex::new(&format!("(^| ){}( |$)", regex::escape(&wanted)))
                    .expect("valid containment regex"),
            )
        } else {
            None
        };
        score_candidate(
            &candidate,
            &wanted,
            min_contain,
            contain_regex.as_ref(),
            &wanted.replace(' ', ""),
        )
    }

    #[test]
    fn normalizes_cyrillic_and_punctuation() {
        assert_eq!(normalize_title("Ёра"), "epa");
        assert_eq!(normalize_title("Steins;Gate"), "steins gate");
        assert_eq!(normalize_title("Steins;Gate 0"), "steins gate 0");
        assert_eq!(
            normalize_title("Saiki Kusuo no Ψ-nan"),
            "saiki kusuo no psi nan"
        );
        assert_eq!(normalize_title("Title (TV)"), "title");
        assert_eq!(normalize_title("  Multiple   spaces  "), "multiple spaces");
    }

    #[test]
    fn strips_markers() {
        assert_eq!(
            strip_decorative_markers("mob psycho 100 tv 2"),
            "mob psycho 100"
        );
        assert_eq!(
            strip_decorative_markers("gekijouban steins gate"),
            "steins gate"
        );
        assert_eq!(strip_decorative_markers("k on 2"), "k on");
        assert_eq!(strip_decorative_markers("oregairu zoku 2"), "oregairu zoku");
        assert_eq!(strip_decorative_markers("chaika tv 1"), "chaika");
        assert_eq!(strip_decorative_markers("plain title"), "plain title");
    }

    #[test]
    fn builds_season_aliases() {
        assert_eq!(
            season_aliases("k on tv 2"),
            vec!["k on 2nd season".to_string(), "k on season 2".to_string()]
        );
        assert_eq!(
            season_aliases("k on s2"),
            vec!["k on 2nd season".to_string(), "k on season 2".to_string()]
        );
        assert_eq!(
            season_aliases("k on 2"),
            vec!["k on 2nd season".to_string(), "k on season 2".to_string()]
        );
        assert_eq!(
            season_aliases("k on tv 12"),
            vec!["k on 12th season".to_string(), "k on season 12".to_string()]
        );
        assert!(season_aliases("k on 1").is_empty());
        assert!(season_aliases("k on 10").is_empty());
        assert!(season_aliases("k on").is_empty());
    }

    #[test]
    fn detects_continuation_tails() {
        assert!(is_continuation_tail("2nd season"));
        assert!(is_continuation_tail("season 2"));
        assert!(is_continuation_tail("tv 2"));
        assert!(is_continuation_tail("s2"));
        assert!(is_continuation_tail("part 2"));
        assert!(is_continuation_tail("ii"));
        assert!(is_continuation_tail("12"));
        assert!(is_continuation_tail("2 something"));
        assert!(is_continuation_tail("4 nikushimi"));
        assert!(is_continuation_tail("iv something"));
        assert!(!is_continuation_tail("vi something"));
        assert!(!is_continuation_tail("the movie"));
        assert!(!is_continuation_tail("second season"));
    }

    #[test]
    fn parses_season_kind_edge_cases() {
        let cases = [
            ("steins gate 0", Some(0), None),
            ("mob psycho 100 tv 2", Some(2), Some(KIND_TV)),
            ("mob psycho 100", None, None),
            ("cyberpunk edgerunners 2", Some(2), None),
            ("nukitashi the animation specials", None, Some(KIND_SPECIAL)),
            ("log horizon 2nd season", Some(2), None),
            ("k on tv 2", Some(2), Some(KIND_TV)),
            ("one punch man s2", Some(2), None),
            ("fate zero ii", Some(2), None),
            ("foo iii", Some(3), None),
            ("foo vi", Some(6), None),
            ("foo viii", Some(8), None),
            // "v" is deliberately absent from the roman set.
            ("foo v", None, None),
            ("fate zero part 2", Some(2), None),
            ("attack on titan season 12", Some(12), None),
            ("attack on titan second season", Some(2), None),
            ("foo part 0", Some(0), None),
            ("foo movie", None, Some(KIND_MOVIE)),
            ("foo ova", None, Some(KIND_OVA)),
            ("foo oad", None, Some(KIND_OVA)),
            ("foo ona", None, Some(KIND_ONA)),
            ("foo special", None, Some(KIND_SPECIAL)),
            ("foo tv", None, Some(KIND_TV)),
            ("foo tv special", None, None),
            ("foo tv 1 s2", None, Some(KIND_TV)),
            // Season 13 is out of the 0..=12 range, but the kind still matches.
            ("foo tv 13", None, Some(KIND_TV)),
        ];
        for (title, season, kind) in cases {
            let info = parse_season_kind(title);
            assert_eq!(info.season, season, "season for {title:?}");
            assert_eq!(info.kind, kind, "kind for {title:?}");
        }
    }

    #[test]
    fn parses_raw_cyrillic_specials() {
        let ru = parse_season_kind_raw("Нукитаси: Спецвыпуски");
        assert_eq!(ru.season, None);
        assert_eq!(ru.kind, Some(KIND_SPECIAL));

        let en = parse_season_kind_raw("Nukitashi the Animation Specials");
        assert_eq!(en.kind, Some(KIND_SPECIAL));

        let plain = parse_season_kind_raw("Nukitashi the Animation");
        assert_eq!(plain.kind, None);
    }

    #[test]
    fn russian_kind_markers_follow_kotlin_transliteration_quirk() {
        // normalizeTitle transliterates the last letters of «фильм»/«ова»/«тв»,
        // so the *_RU patterns (ported verbatim) cannot match afterwards. Kotlin
        // behaves the same; only specials are rescued by parseSeasonKindRaw.
        assert_eq!(parse_season_kind(&normalize_title("Фильм")).kind, None);
        assert_eq!(parse_season_kind_raw("Фильм").kind, None);
        assert_eq!(parse_season_kind(&normalize_title("ОВА")).kind, None);
    }

    #[test]
    fn checks_kind_compatibility() {
        assert!(kinds_compatible("tv", "tv"));
        assert!(kinds_compatible("tv", "tv_special"));
        assert!(kinds_compatible("tv_special", "special"));
        assert!(kinds_compatible("special", "tv_special"));
        assert!(!kinds_compatible("tv", "movie"));
        assert!(!kinds_compatible("special", "tv"));
        assert!(!kinds_compatible("ova", "ona"));
    }

    #[test]
    fn applies_season_kind_veto_rules() {
        assert!(season_kind_veto(Some(1), None, None, Some(2), None, None));
        assert!(!season_kind_veto(Some(1), None, None, Some(1), None, None));
        assert!(season_kind_veto(
            Some(1),
            None,
            Some(2010),
            None,
            None,
            Some(2013)
        ));
        assert!(!season_kind_veto(
            Some(1),
            None,
            Some(2010),
            None,
            None,
            Some(2010)
        ));
        assert!(!season_kind_veto(
            Some(1),
            None,
            None,
            None,
            None,
            Some(2013)
        ));
        assert!(season_kind_veto(
            None,
            Some("tv"),
            None,
            None,
            Some("movie"),
            None
        ));
        assert!(!season_kind_veto(
            None,
            Some("tv"),
            None,
            None,
            Some("tv_special"),
            None
        ));
        assert!(!season_kind_veto(
            None,
            Some("tv_special"),
            None,
            None,
            Some("special"),
            None
        ));
    }

    #[test]
    fn applies_season_kind_conflict_rules() {
        assert!(conflict(
            "Cyberpunk: Edgerunners 2",
            "Cyberpunk: Edgerunners"
        ));
        assert!(!conflict(
            "Cyberpunk: Edgerunners 2",
            "Cyberpunk: Edgerunners 2"
        ));
        assert!(conflict(
            "Nukitashi the Animation Specials",
            "Nukitashi the Animation"
        ));
        assert!(conflict(
            "Nukitashi the Animation",
            "Nukitashi the Animation Specials"
        ));
        assert!(!conflict(
            "Nukitashi the Animation",
            "Nukitashi the Animation"
        ));
        // OVA/movie markers are too noisy for a one-sided veto.
        assert!(!season_kind_conflict(None, None, None, Some(KIND_MOVIE)));
        assert!(!season_kind_conflict(None, Some(KIND_MOVIE), None, None));
        assert!(season_kind_conflict(
            None,
            None,
            None,
            Some(KIND_TV_SPECIAL)
        ));
        assert!(season_kind_conflict(
            None,
            Some(KIND_TV_SPECIAL),
            None,
            None
        ));
        assert!(conflict("Log Horizon 2nd Season", "Log Horizon"));
        assert!(conflict("Log Horizon", "Log Horizon 2nd Season"));
        assert!(!conflict("Log Horizon", "Log Horizon"));
        assert!(!conflict("Steins;Gate 0", "Steins;Gate"));
        assert!(!conflict("Steins;Gate 0", "Steins;Gate 0"));
        assert!(!conflict("Movie Title", "Movie Title"));
    }

    #[test]
    fn extracts_quoted_aliases() {
        assert_eq!(
            quoted_aliases(r#"foo "Shomin Sample" bar"#),
            vec!["shomin sample".to_string()]
        );
        assert_eq!(
            quoted_aliases(r#""A" "B 2" """#),
            vec!["a".to_string(), "b 2".to_string()]
        );
        assert!(quoted_aliases("no quotes here").is_empty());
    }

    #[test]
    fn converts_slug_words() {
        assert_eq!(slug_words("/anime/foo-bar.html"), "foo bar");
        assert_eq!(slug_words("foo-bar"), "foo bar");
        assert_eq!(
            slug_words("https://example.com/one-piece.html?ep=1"),
            "one piece"
        );
        assert_eq!(slug_words("https://example.com/one-piece"), "one piece");
        assert_eq!(slug_words(""), "");
    }

    #[test]
    fn finds_trailing_episodes() {
        assert_eq!(trailing_episode("bible black 1"), 1);
        assert_eq!(trailing_episode("bible black 12"), 12);
        assert_eq!(trailing_episode("bible black 123"), 123);
        assert_eq!(trailing_episode("bible black 0"), 0);
        assert_eq!(trailing_episode("bible black 1234"), i32::MAX);
        assert_eq!(trailing_episode("bible black"), i32::MAX);
        assert_eq!(trailing_episode("2 bible black"), i32::MAX);
        assert_eq!(trailing_episode("bible black ep 12"), 12);
    }

    #[test]
    fn scores_candidates_like_kotlin() {
        assert_eq!(score("Bible Black", "Bible Black"), 100);
        assert_eq!(score("Bible Black 1", "Bible Black"), 89);
        assert_eq!(score("Bible Black 5", "Bible Black"), 85);
        assert_eq!(score("Bible Black 20", "Bible Black"), 70);
        assert_eq!(score("Bible Black 100", "Bible Black"), 78);
        assert_eq!(score("Bible Black 0", "Bible Black"), 78);
        assert_eq!(score("Bible Black Extra", "Bible Black"), 78);
        assert_eq!(
            score("Bible Black The Complete Something", "Bible Black"),
            70
        );
        assert_eq!(score("The Bible Black 2", "Bible Black"), 60);
        assert_eq!(score("Maou Gakuin", "Maou Gakuin no Futekigousha"), 55);
        assert_eq!(score("Onee-chan", "Oneechan"), 50);
        assert_eq!(score("x 東京タワー y", "東京タワー"), 60);
        assert_eq!(score("x東京 y", "東京"), -1);
        assert_eq!(score("x foo y", "foo"), -1);
        assert_eq!(score("Totally Different", "Naruto"), -1);
    }

    #[test]
    fn exact_match_beats_prefix() {
        let items = vec![view("ep1", "Bible Black 1"), view("exact", "Bible Black")];
        assert_eq!(
            pick_best(&items, "Bible Black", None).as_deref(),
            Some("exact")
        );
    }

    #[test]
    fn picks_lowest_episode_among_equal_scores() {
        // Both are containment matches (60); the numbered entry must win
        // because its trailing episode is lower than "no episode" (MAX).
        // Higher numbers are vetoed earlier as one-sided seasons, as in Kotlin.
        let items = vec![
            view("bare", "The Bible Black"),
            view("episode-one", "The Bible Black 1"),
        ];
        assert_eq!(
            pick_best(&items, "Bible Black", None).as_deref(),
            Some("episode-one")
        );
    }

    #[test]
    fn breaks_full_ties_by_shorter_title_then_order() {
        let items = vec![view("long", "Foo Bar Baz"), view("short", "Foo Bar")];
        assert_eq!(pick_best(&items, "Foo", None).as_deref(), Some("short"));

        let same_title = vec![view("first", "Foo Bar"), view("second", "Foo Bar")];
        assert_eq!(
            pick_best(&same_title, "Foo", None).as_deref(),
            Some("first")
        );
    }

    #[test]
    fn rejects_first_season_for_sequel_query() {
        let items = vec![
            view("s1", "Киберпанк: Бегущие по краю"),
            view("s2", "Киберпанк: Бегущие по краю 2"),
        ];
        assert_eq!(
            pick_best(&items, "Киберпанк: Бегущие по краю 2", None).as_deref(),
            Some("s2")
        );
        assert_eq!(
            pick_best(&items, "Киберпанк: Бегущие по краю", None).as_deref(),
            Some("s1")
        );
    }

    #[test]
    fn tv_sequel_does_not_match_base_title() {
        let items = vec![
            view("base", "Mob Psycho 100"),
            view("s2", "Mob Psycho 100 TV-2"),
        ];
        assert_eq!(
            pick_best(&items, "Mob Psycho 100 TV-2", None).as_deref(),
            Some("s2")
        );
        assert_eq!(
            pick_best(&items, "Mob Psycho 100", None).as_deref(),
            Some("base")
        );
    }

    #[test]
    fn sequel_marker_blocks_bare_base_query() {
        let only_s2 = vec![view("s2", "Log Horizon 2nd Season")];
        assert_eq!(pick_best(&only_s2, "Log Horizon", None), None);
        // The wanted/candidate conflict is checked before the guard, so the
        // guard cannot resurrect this candidate for a bare query.
        assert_eq!(
            pick_best(&only_s2, "Log Horizon", Some("Log Horizon 2nd Season")),
            None
        );

        let items = vec![
            view("s2", "Log Horizon 2nd Season"),
            view("base", "Log Horizon"),
        ];
        assert_eq!(
            pick_best(&items, "Log Horizon", None).as_deref(),
            Some("base")
        );
    }

    #[test]
    fn season_zero_does_not_veto_bare_candidate() {
        let zero = parse_season_kind(&normalize_title("Steins;Gate 0"));
        let base = parse_season_kind(&normalize_title("Steins;Gate"));
        assert_eq!(zero.season, Some(0));
        assert!(!season_kind_conflict(
            zero.season,
            zero.kind,
            base.season,
            base.kind
        ));

        let items = vec![view("base", "Steins;Gate"), view("zero", "Steins;Gate 0")];
        assert_eq!(
            pick_best(&items, "Steins;Gate 0", None).as_deref(),
            Some("zero")
        );
    }

    #[test]
    fn guard_blocks_base_but_specials_need_a_special_query() {
        let items = vec![
            view("base", "Nukitashi the Animation"),
            view("specials", "Nukitashi the Animation Specials"),
        ];
        assert_eq!(
            pick_best(&items, "Nukitashi", None).as_deref(),
            Some("base")
        );
        // The guard vetoes the base season, but the short query itself has no
        // special kind, so the one-sided special rule vetoes the candidate too.
        // This ordering is Kotlin's: guard conflicts are checked after wanted.
        assert_eq!(
            pick_best(
                &items,
                "Nukitashi",
                Some("Nukitashi the Animation Specials")
            ),
            None
        );
        assert_eq!(
            pick_best(&items, "Nukitashi the Animation Specials", None).as_deref(),
            Some("specials")
        );
    }

    #[test]
    fn picks_from_pre_normalized_candidates() {
        let normed = vec![
            (normalize_title("Bible Black 5"), "five".to_string()),
            (normalize_title("Bible Black 1"), "one".to_string()),
        ];
        assert_eq!(
            pick_best_normalized(&normed, "Bible Black", None).as_deref(),
            Some("one")
        );
        assert_eq!(pick_best_normalized(&normed, "   ", None), None);
    }

    #[test]
    fn returns_none_for_empty_or_unrelated_queries() {
        let items = vec![view("other", "Totally Different")];
        assert_eq!(pick_best(&items, "   ", None), None);
        assert_eq!(pick_best(&items, "Naruto", None), None);
        assert_eq!(pick_best(&[view("x", "A Foo Show")], "foo", None), None);
    }
}

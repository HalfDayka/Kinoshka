#![allow(dead_code)]

//! Pure HDRezka (rezka.ag) parsers.
//!
//! Mirrors the network-free half of `HdrezkaApi`: search cards, translators,
//! post ids, season/episode tabs, Anubis Proof-of-Work and the stream ladder.
//! The Voidboost file decoder is duplicated here as a private helper (the same
//! Rezka backend): `#h` markers, `//_//` separators, junk base64 segments and
//! the two-character prefix phase shift.
//!
//! Kotlin's `URLEncoder` rules are reproduced byte-for-byte (space becomes
//! `+`, percent escapes use uppercase hex, `*` stays literal, `~` is escaped).
//! SHA-256 is implemented locally because the project has no `sha2` crate.

use base64::alphabet;
use base64::engine::general_purpose::{GeneralPurpose, GeneralPurposeConfig};
use base64::engine::{DecodePaddingMode, Engine as _};
use regex::Regex;
use serde::Serialize;
use serde_json::Value;
use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::fmt::Write as _;
use std::sync::LazyLock;

// Java's `\s` is ASCII-only; spell the class out so Rust's Unicode-aware
// shorthand cannot change what the Kotlin parsers accept. `\d` is likewise
// written as `[0-9]`.
static SEARCH_CARD_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r#"b-content__inline_item"[^>]*data-url="([^"]+)"(.*?)b-content__inline_item-link">[ \t\n\r\x0B\x0C]*<a[^>]*>(.*?)</a>[ \t\n\r\x0B\x0C]*<div>(.*?)</div>"#,
    )
    .expect("valid hdrezka search card regex")
});
static TAG_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"<[^>]+>").expect("valid hdrezka tag regex"));
static SPACE_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"[ \t\n\r\x0B\x0C]+").expect("valid hdrezka whitespace regex"));
static YEAR_META_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"((?:19|20)[0-9]{2})").expect("valid hdrezka metadata year regex")
});
static YEAR_URL_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"-((?:19|20)[0-9]{2})[-.]").expect("valid hdrezka url year regex")
});
static TRANSLATOR_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"data-translator_id="([0-9]+)"[^>]*>([^<]{1,80})<"#)
        .expect("valid hdrezka translator regex")
});
static POST_ID_ATTR_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"data-post_id="([0-9]+)""#).expect("valid hdrezka data-post_id regex")
});
static POST_ID_CDN_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"initCDN(?:Series|Movies)Events\(([0-9]+)")
        .expect("valid hdrezka CDN events post id regex")
});
static DEFAULT_TRANSLATOR_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"initCDN(?:Series|Movies)Events\([0-9]+,[ \t\n\r\x0B\x0C]*([0-9]+)")
        .expect("valid hdrezka default translator regex")
});
static SEASONS_BLOCK_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?s)simple-seasons-tabs[^>]*>(.*?)</ul>")
        .expect("valid hdrezka seasons block regex")
});
static SEASON_ID_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"data-tab_id="([0-9]+)""#).expect("valid hdrezka season id regex")
});
static EPISODE_ROW_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"data-episode_id="([0-9]+)"[^>]*>([^<]{0,120})<"#)
        .expect("valid hdrezka episode row regex")
});
static QUALITY_MARKER_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"\[[0-9]{3,4}p\]").expect("valid hdrezka quality marker regex"));
static CHUNK_QUALITY_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"([0-9]{3,4})p").expect("valid hdrezka quality label regex"));
static ANUBIS_CHALLENGE_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"(?s)<script id="anubis_challenge"[^>]*>(.*?)</script>"#)
        .expect("valid hdrezka anubis challenge regex")
});
static ANUBIS_BASE_PREFIX_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"(?s)<script id="anubis_base_prefix"[^>]*>(.*?)</script>"#)
        .expect("valid hdrezka anubis base prefix regex")
});

/// Best-first rung order, mirroring the Kotlin ladder preference. Known labels
/// always outrank unknown ones; labels outside the list fall back to their
/// numeric height (see [`best_of_ladder`]).
const LADDER_PREFERENCE: [&str; 7] = ["2160p", "1440p", "1080p", "720p", "480p", "360p", "240p"];

// --- public typed API -------------------------------------------------------

/// One search result card. `kind` is `"series"` for `/series/` URLs and
/// `"movie"` otherwise (`"unknown"` is reserved for callers that merge hits).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchHit {
    pub title: String,
    pub url: String,
    pub year: Option<i32>,
    pub kind: String,
}

/// One voice-over row from the title page.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Translator {
    pub id: String,
    pub name: String,
}

/// One episode tab entry. The title is `None` for untitled/blank rows.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct EpisodeRef {
    pub season: i32,
    pub number: i32,
    pub title: Option<String>,
}

/// Typed result of `loadTitle`. Seasons keep the Kotlin order (distinct and
/// ascending) and only seasons with at least one parsed episode are present.
///
/// The derived `Serialize` is structural (episodes as `(season, rows)` pairs);
/// [`title_page_json_with_base`] is the wire contract with episodes keyed by
/// season.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TitlePage {
    pub url: String,
    pub post_id: String,
    pub translators: Vec<Translator>,
    pub default_translator_id: Option<String>,
    pub seasons: Vec<i32>,
    pub episodes: Vec<(i32, Vec<EpisodeRef>)>,
}

impl TitlePage {
    /// Episode rows for `season`, or an empty slice when the tab was empty.
    pub fn episodes_for(&self, season: i32) -> &[EpisodeRef] {
        self.episodes
            .iter()
            .find(|(number, _)| *number == season)
            .map(|(_, rows)| rows.as_slice())
            .unwrap_or(&[])
    }
}

/// Anubis Proof-of-Work challenge parsed from the interstitial page.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AnubisChallenge {
    pub id: String,
    pub random_data: String,
    pub difficulty: u32,
    pub base_prefix: String,
}

// --- search -----------------------------------------------------------------

/// Normalizes a provider-relative link. Absolute `http(s)` URLs stay untouched,
/// protocol-relative `//host/path` links are promoted to https (the mirrors
/// always serve TLS), and relative links join `base` with exactly one slash.
/// Returns `None` for anything that cannot become an http(s) URL.
fn normalize_url(base: &str, raw: &str) -> Option<String> {
    let value = raw.trim();
    if value.is_empty() {
        return None;
    }
    if value.starts_with("http://") || value.starts_with("https://") {
        return Some(value.to_string());
    }
    if let Some(rest) = value.strip_prefix("//") {
        return Some(format!("https://{rest}"));
    }
    let base = base.trim().trim_end_matches('/');
    if base.is_empty() || !(base.starts_with("http://") || base.starts_with("https://")) {
        return None;
    }
    if let Some(rest) = value.strip_prefix('/') {
        return Some(format!("{base}/{rest}"));
    }
    Some(format!("{base}/{value}"))
}

/// Parses the first search-results page (`/search/?do=search...`).
///
/// Cards are matched with a deliberately narrow anchor (the inline item marker
/// plus its own `data-url`) so navigation/genre links cannot be mistaken for
/// results. Newlines are flattened first because the card regex is not DOTALL,
/// exactly like the Kotlin parser.
pub fn parse_search_hits(base: &str, html: &str) -> Vec<SearchHit> {
    let flat = html.replace('\n', " ");
    let mut out: Vec<SearchHit> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();

    for captures in SEARCH_CARD_RE.captures_iter(&flat) {
        let Some(url) = normalize_url(base, &captures[1]) else {
            continue;
        };
        if seen.contains(&url) {
            continue;
        }
        if !url.contains("/series/") && !url.contains("/films/") {
            continue;
        }

        let stripped = TAG_RE.replace_all(&captures[3], " ");
        let collapsed = SPACE_RE.replace_all(stripped.as_ref(), " ");
        let title = take_utf16_units(collapsed.trim(), 140);
        if title.encode_utf16().count() < 2 {
            continue;
        }

        let kind = if url.contains("/series/") {
            "series"
        } else {
            "movie"
        };
        let meta = &captures[4];
        let year = YEAR_META_RE
            .captures(meta)
            .and_then(|captures| captures[1].parse::<i32>().ok())
            .or_else(|| {
                YEAR_URL_RE
                    .captures(&url)
                    .and_then(|captures| captures[1].parse::<i32>().ok())
            });

        seen.insert(url.clone());
        out.push(SearchHit {
            title,
            url,
            year,
            kind: kind.to_string(),
        });
        if out.len() >= 12 {
            break;
        }
    }
    out
}

/// Kotlin's `String.take` counts UTF-16 code units, so an emoji consumes two
/// units. Rust cannot store a lone surrogate; if the limit splits a pair, the
/// pair is dropped instead of keeping an unrepresentable half.
fn take_utf16_units(value: &str, limit: usize) -> String {
    let mut units = 0;
    let mut out = String::with_capacity(value.len().min(limit));
    for character in value.chars() {
        let width = character.len_utf16();
        if units + width > limit {
            break;
        }
        units += width;
        out.push(character);
    }
    out
}

// --- title page -------------------------------------------------------------

/// Parses `translator_id` rows, collapsing whitespace and keeping the first
/// occurrence of each id.
pub fn parse_translators(html: &str) -> Vec<Translator> {
    let flat = html.replace('\n', " ");
    let mut out: Vec<Translator> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();
    for captures in TRANSLATOR_RE.captures_iter(&flat) {
        let id = captures[1].to_string();
        let name = SPACE_RE
            .replace_all(captures[2].trim(), " ")
            .trim()
            .to_string();
        if name.is_empty() || !seen.insert(id.clone()) {
            continue;
        }
        out.push(Translator { id, name });
    }
    out
}

/// `data-post_id="NNN"` first, then the `initCDN*Events(NNN, ...)` fallback.
pub fn parse_post_id(html: &str) -> Option<String> {
    POST_ID_ATTR_RE
        .captures(html)
        .or_else(|| POST_ID_CDN_RE.captures(html))
        .map(|captures| captures[1].to_string())
}

/// Second argument of `initCDN(Series|Movies)Events(postId, translatorId, ...)`.
pub fn parse_default_translator(html: &str) -> Option<String> {
    DEFAULT_TRANSLATOR_RE
        .captures(html)
        .map(|captures| captures[1].to_string())
}

/// Season ids inside the `simple-seasons-tabs` block, distinct and sorted.
pub fn parse_seasons(html: &str) -> Vec<i32> {
    let Some(block) = SEASONS_BLOCK_RE
        .captures(html)
        .and_then(|captures| captures.get(1))
    else {
        return Vec::new();
    };
    let mut ids = BTreeSet::new();
    for captures in SEASON_ID_RE.captures_iter(block.as_str()) {
        if let Ok(season) = captures[1].parse::<i32>() {
            ids.insert(season);
        }
    }
    ids.into_iter().collect()
}

/// Episode rows for one season, de-duplicated by episode number (first title
/// wins) and sorted ascending, matching `distinctBy { number }.sortedBy`.
pub fn parse_episodes(html: &str, season: i32) -> Vec<EpisodeRef> {
    let pattern = format!(r#"(?s)id="simple-episodes-list-{season}"[^>]*>(.*?)</ul>"#);
    let Ok(block_re) = Regex::new(&pattern) else {
        return Vec::new();
    };
    let Some(block) = block_re.captures(html).and_then(|captures| captures.get(1)) else {
        return Vec::new();
    };

    let mut by_number: BTreeMap<i32, Option<String>> = BTreeMap::new();
    for captures in EPISODE_ROW_RE.captures_iter(block.as_str()) {
        let Ok(number) = captures[1].parse::<i32>() else {
            continue;
        };
        let title = SPACE_RE.replace_all(captures[2].trim(), " ").to_string();
        let title = (!title.is_empty()).then_some(title);
        by_number.entry(number).or_insert(title);
    }
    by_number
        .into_iter()
        .map(|(number, title)| EpisodeRef {
            season,
            number,
            title,
        })
        .collect()
}

/// Typed `loadTitle` result. `None` when the page carries no post id, exactly
/// like Kotlin's `loadTitle` returning null. `base` is only used to resolve a
/// relative `url`; absolute hit URLs pass through untouched.
pub fn parse_title_page(base: &str, url: &str, html: &str) -> Option<TitlePage> {
    let post_id = parse_post_id(html)?;
    let page_url = if url.trim().is_empty() {
        base.trim().to_string()
    } else {
        normalize_url(base, url).unwrap_or_else(|| url.trim().to_string())
    };
    let seasons = parse_seasons(html);
    let episodes: Vec<(i32, Vec<EpisodeRef>)> = seasons
        .iter()
        .map(|season| (*season, parse_episodes(html, *season)))
        .filter(|(_, rows)| !rows.is_empty())
        .collect();

    Some(TitlePage {
        url: page_url,
        post_id,
        translators: parse_translators(html),
        default_translator_id: parse_default_translator(html),
        seasons,
        episodes,
    })
}

// --- Anubis Proof-of-Work ---------------------------------------------------

/// The marker is present in both the challenge page and the ajax guard body.
pub fn is_anubis_challenge(html: &str) -> bool {
    html.contains("anubis_challenge")
}

/// Parses the `anubis_challenge` JSON script and the `anubis_base_prefix`
/// script. Difficulty outside `1..=16` is rejected, exactly like Kotlin.
pub fn parse_anubis_challenge(html: &str) -> Option<AnubisChallenge> {
    let script = ANUBIS_CHALLENGE_RE.captures(html)?.get(1)?.as_str();
    let root: Value = serde_json::from_str(script).ok()?;
    let rules = root.get("rules")?.as_object()?;
    let challenge = root.get("challenge")?.as_object()?;

    let id = opt_json_string(challenge.get("id"));
    if id.is_empty() {
        return None;
    }
    let random_data = opt_json_string(challenge.get("randomData"));
    if random_data.is_empty() {
        return None;
    }
    let difficulty = opt_json_int(rules.get("difficulty"));
    if !(1..=16).contains(&difficulty) {
        return None;
    }

    let base_prefix = ANUBIS_BASE_PREFIX_RE
        .captures(html)
        .and_then(|captures| captures.get(1))
        .map(|matched| matched.as_str().trim().trim_matches('"').to_string())
        .unwrap_or_default();

    Some(AnubisChallenge {
        id,
        random_data,
        difficulty: difficulty as u32,
        base_prefix,
    })
}

/// SHA-256 proof-of-work in the Anubis "fast" algorithm: `difficulty / 2`
/// leading zero bytes and, for odd difficulties, a zero high nibble in the
/// next byte. Iterates `nonce` from 0 while `nonce < max_attempts`.
///
/// Hashing `randomData + decimal nonce` is byte-for-byte the Kotlin worker
/// contract. Difficulty 0 accepts the very first nonce; difficulties that
/// would need 32 or more zero bytes are impossible and return `None` instead
/// of indexing out of bounds.
pub fn solve_anubis_nonce(
    random_data: &str,
    difficulty: u32,
    max_attempts: u64,
) -> Option<(u64, String)> {
    let full_zero_bytes = (difficulty / 2) as usize;
    let needs_half_nibble = difficulty % 2 == 1;
    if full_zero_bytes >= 32 {
        return None;
    }

    let mut input = String::with_capacity(random_data.len() + 20);
    let mut nonce = 0u64;
    while nonce < max_attempts {
        input.clear();
        input.push_str(random_data);
        // Writing a decimal integer into a String cannot fail.
        let _ = write!(input, "{nonce}");

        let hash = sha256_digest(input.as_bytes());
        let mut ok = hash[..full_zero_bytes].iter().all(|&byte| byte == 0);
        if ok && needs_half_nibble && (hash[full_zero_bytes] >> 4) != 0 {
            ok = false;
        }
        if ok {
            return Some((nonce, hex_lower(&hash)));
        }
        nonce += 1;
    }
    None
}

/// Builds the Anubis `pass-challenge` URL. Query values go through Java
/// `URLEncoder` semantics (the Kotlin implementation calls it directly).
pub fn anubis_pass_url(
    base: &str,
    base_prefix: &str,
    id: &str,
    hash_hex: &str,
    nonce: u64,
    redir: &str,
    elapsed_ms: u64,
) -> String {
    format!(
        "{}{base_prefix}/.within.website/x/cmd/anubis/api/pass-challenge\
         ?id={}&response={}&nonce={nonce}&redir={}&elapsedTime={elapsed_ms}",
        base.trim_end_matches('/'),
        java_url_encode(id),
        java_url_encode(hash_hex),
        java_url_encode(redir),
    )
}

impl AnubisChallenge {
    /// Kotlin's `anubisPassUrl` for this challenge, with the challenged page
    /// URL supplied as `redir` so the server can return to it.
    pub fn pass_url(
        &self,
        base: &str,
        nonce: u64,
        hash_hex: &str,
        redir: &str,
        elapsed_ms: u64,
    ) -> String {
        anubis_pass_url(
            base,
            &self.base_prefix,
            &self.id,
            hash_hex,
            nonce,
            redir,
            elapsed_ms,
        )
    }
}

/// Challenge-value wrapper around [`anubis_pass_url`]. The challenge JSON does
/// not carry the page URL Kotlin passes as `redir`, so this convenience helper
/// uses the mirror `base`; call [`AnubisChallenge::pass_url`] directly when the
/// exact page URL matters.
pub fn anubis_pass_url_challenge(
    base: &str,
    challenge: &AnubisChallenge,
    nonce: u64,
    hash_hex: &str,
    elapsed_ms: u64,
) -> String {
    challenge.pass_url(
        base,
        nonce,
        hash_hex,
        base.trim_end_matches('/'),
        elapsed_ms,
    )
}

// --- stream ladder ----------------------------------------------------------

/// Parses an ajax `url` field into `(best player URL, ordered ladder)`.
///
/// Order of attempts is significant:
/// 1. a ready `[1080p]url,...` list (quality marker anywhere in `raw`);
/// 2. the encoded Voidboost/Rezka `file` blob;
/// 3. an unencoded direct URL up to the first comma/space.
///
/// Blank input and the literal `false` (geo-filter answer) return `None`.
pub fn ladder_from_url(raw: &str) -> Option<(String, Vec<(String, String)>)> {
    if raw.trim().is_empty() || raw.trim() == "false" {
        return None;
    }

    if QUALITY_MARKER_RE.is_match(raw) {
        let ladder = parse_voidboost_quality_chunks(raw);
        if !ladder.is_empty() {
            let best = best_of_ladder(&ladder)?;
            return Some((best.1.clone(), ladder));
        }
    }

    let decoded = decode_voidboost_file(raw);
    if !decoded.trim().is_empty() {
        let ladder = parse_voidboost_quality_chunks(&decoded);
        if !ladder.is_empty() {
            let best = best_of_ladder(&ladder)?;
            return Some((best.1.clone(), ladder));
        }
    }

    let direct = raw
        .trim()
        .split(',')
        .next()
        .unwrap_or("")
        .split(' ')
        .next()
        .unwrap_or("")
        .trim()
        .to_string();
    if direct.starts_with("http") {
        return Some((direct.clone(), vec![("Auto".to_string(), direct)]));
    }
    None
}

/// Numeric height for labels outside [`LADDER_PREFERENCE`] (`"999p"`,
/// `"1080"`, `"Auto"`). Non-numeric labels return `None`.
fn quality_height(quality: &str) -> Option<i32> {
    let numeric = quality.strip_suffix('p').unwrap_or(quality);
    numeric.parse::<i32>().ok()
}

/// Best rung: the first entry matching the earliest [`LADDER_PREFERENCE`] label
/// wins. When no label is in the list, the highest numeric height wins (first
/// inserted on ties); a ladder without numeric labels falls back to its first
/// entry, which is how the single `Auto` rung survives.
fn best_of_ladder(ladder: &[(String, String)]) -> Option<&(String, String)> {
    let preferred = ladder
        .iter()
        .filter_map(|entry| {
            LADDER_PREFERENCE
                .iter()
                .position(|quality| quality == &entry.0)
                .map(|index| (index, entry))
        })
        .min_by_key(|(index, _)| *index);
    if let Some((_, entry)) = preferred {
        return Some(entry);
    }

    let mut best: Option<(&(String, String), i32)> = None;
    for entry in ladder {
        let Some(height) = quality_height(&entry.0) else {
            continue;
        };
        match best {
            Some((_, best_height)) if height <= best_height => {}
            _ => best = Some((entry, height)),
        }
    }
    best.map(|(entry, _)| entry).or_else(|| ladder.first())
}

// --- Voidboost/Rezka decoder (duplicated from Webmaster) --------------------

/// Junk markers: every 2–3 char product of `@#!^$`, base64-encoded. Kotlin
/// replaces all two-char codes first, then the three-char ones.
static VOIDBOOST_TRASH_CODES: LazyLock<Vec<String>> = LazyLock::new(|| {
    let alphabet = ['@', '#', '!', '^', '$'];
    let encode = |value: String| base64::engine::general_purpose::STANDARD.encode(value.as_bytes());
    let mut codes = Vec::with_capacity(150);
    for a in alphabet {
        for b in alphabet {
            codes.push(encode(format!("{a}{b}")));
        }
    }
    for a in alphabet {
        for b in alphabet {
            for c in alphabet {
                codes.push(encode(format!("{a}{b}{c}")));
            }
        }
    }
    codes
});

/// Java's `Base64.getDecoder()` accepts input with or without trailing `=`.
static VOIDBOOST_B64: LazyLock<GeneralPurpose> = LazyLock::new(|| {
    GeneralPurpose::new(
        &alphabet::STANDARD,
        GeneralPurposeConfig::new().with_decode_padding_mode(DecodePaddingMode::Indifferent),
    )
});

/// Port of the Lampa rezka decoder. Returns `""` for garbage, matching the
/// Kotlin `runCatching { ... }.getOrDefault("")`.
fn decode_voidboost_file(raw: &str) -> String {
    let mut value = raw.replace("#h", "");
    value = value.split("//_//").collect::<String>();
    for code in VOIDBOOST_TRASH_CODES.iter() {
        value = value.replace(code.as_str(), "");
    }
    // Kotlin `s.substring(2)` counts chars; do not slice at a non-boundary.
    let Some((offset, _)) = value.char_indices().nth(2) else {
        return String::new();
    };
    match VOIDBOOST_B64.decode(&value[offset..]) {
        Ok(bytes) => String::from_utf8_lossy(&bytes).into_owned(),
        Err(_) => String::new(),
    }
}

/// `[1080p]//a/x.mp4 or //b/x.mp4,[720p]//c/y.mp4` -> ordered ladder.
/// Keeps the LAST `or` alternative and folds `1080p Ultra` onto plain `1080p`
/// (the first URL for a quality wins).
fn parse_voidboost_quality_chunks(decoded: &str) -> Vec<(String, String)> {
    let trimmed = decoded.trim();
    let body = trimmed.strip_prefix('[').unwrap_or(trimmed);
    let mut out: Vec<(String, String)> = Vec::new();
    for chunk in body.split(",[") {
        let Some(index) = chunk.find(']') else {
            continue;
        };
        if index == 0 {
            continue;
        }
        let label = chunk[..index].trim();
        let mut url = chunk[index + 1..].trim().to_string();
        if url.contains(" or ") {
            if let Some((_, last)) = url.rsplit_once(" or ") {
                url = last.trim().to_string();
            }
        }
        let url = normalize_protocol_url(&url);
        if url.is_empty() {
            continue;
        }
        let Some(captures) = CHUNK_QUALITY_RE.captures(label) else {
            continue;
        };
        let quality = format!("{}p", &captures[1]);
        if !out.iter().any(|(existing, _)| existing == &quality) {
            out.push((quality, url));
        }
    }
    out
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

// --- JSON contracts ---------------------------------------------------------

/// Array of `{"title","url","year","kind"}`. `year` serializes as `null`.
pub fn search_hits_json(base: &str, html: &str) -> String {
    serde_json::to_string(&parse_search_hits(base, html)).unwrap_or_else(|_| "[]".to_string())
}

/// Array of `{"id","name"}`.
pub fn translators_json(html: &str) -> String {
    serde_json::to_string(&parse_translators(html)).unwrap_or_else(|_| "[]".to_string())
}

/// Sorted season id array, e.g. `[1,2]`.
pub fn seasons_json(html: &str) -> String {
    serde_json::to_string(&parse_seasons(html)).unwrap_or_else(|_| "[]".to_string())
}

/// Array of `{"season","number","title"}` for one season.
pub fn episodes_json(html: &str, season: i32) -> String {
    serde_json::to_string(&parse_episodes(html, season)).unwrap_or_else(|_| "[]".to_string())
}

/// `loadTitle` contract. Returns `None` when the page has no post id, exactly
/// like the Kotlin `loadTitle` returning `null`. Only seasons with at least one
/// episode appear in the `episodes` object.
///
/// Kept at two arguments for the existing `HdrezkaNative` bridge; use
/// [`title_page_json_with_base`] when the page URL may be relative.
pub fn title_page_json(url: &str, html: &str) -> Option<String> {
    title_page_json_with_base("", url, html)
}

/// Task-shaped variant: resolves a relative `url` against `base` and emits
/// both the cross-language `snake_case` keys (`post_id`,
/// `default_translator_id`) and the historical `camelCase` keys read by the
/// current `HdrezkaNative` bridge.
pub fn title_page_json_with_base(base: &str, url: &str, html: &str) -> Option<String> {
    let page = parse_title_page(base, url, html)?;
    let mut episodes = serde_json::Map::new();
    for (season, rows) in &page.episodes {
        episodes.insert(season.to_string(), serde_json::to_value(rows).ok()?);
    }

    let post_id = page.post_id;
    let default_translator_id = page.default_translator_id;
    let value = serde_json::json!({
        "url": page.url,
        "post_id": post_id.clone(),
        "default_translator_id": default_translator_id.clone(),
        "postId": post_id,
        "defaultTranslatorId": default_translator_id,
        "translators": page.translators,
        "seasons": page.seasons,
        "episodes": Value::Object(episodes),
    });
    serde_json::to_string(&value).ok()
}

/// JNI-friendly variant: literal `null` instead of `None` when the page has no
/// post id.
pub fn title_page_json_or_null(base: &str, url: &str, html: &str) -> String {
    title_page_json_with_base(base, url, html).unwrap_or_else(|| "null".to_string())
}

/// `{"playerUrl","ladder":[[quality,url],...]}`. The ladder is an array of
/// pairs precisely so insertion order survives serialization.
pub fn ladder_from_url_json(raw: &str) -> Option<String> {
    let (player_url, ladder) = ladder_from_url(raw)?;
    let value = serde_json::json!({
        "playerUrl": player_url,
        "ladder": ladder,
    });
    serde_json::to_string(&value).ok()
}

/// JNI-friendly variant of [`ladder_from_url_json`]: literal `null` on failure.
pub fn ladder_from_url_json_or_null(raw: &str) -> String {
    ladder_from_url_json(raw).unwrap_or_else(|| "null".to_string())
}

/// `{"id","randomData","difficulty","basePrefix"}`.
pub fn anubis_challenge_json(html: &str) -> Option<String> {
    let challenge = parse_anubis_challenge(html)?;
    serde_json::to_string(&challenge).ok()
}

/// `{"nonce","hash"}` for a solved challenge.
pub fn solve_anubis_json(random_data: &str, difficulty: u32, max_attempts: u64) -> Option<String> {
    let (nonce, hash) = solve_anubis_nonce(random_data, difficulty, max_attempts)?;
    let value = serde_json::json!({ "nonce": nonce, "hash": hash });
    serde_json::to_string(&value).ok()
}

// --- org.json-like helpers --------------------------------------------------

/// `JSONObject.optString`: missing/NULL -> "", scalars -> toString.
fn opt_json_string(value: Option<&Value>) -> String {
    match value {
        None | Some(Value::Null) => String::new(),
        Some(Value::String(text)) => text.clone(),
        Some(Value::Bool(flag)) => flag.to_string(),
        Some(Value::Number(number)) => number.to_string(),
        Some(Value::Object(_)) | Some(Value::Array(_)) => String::new(),
    }
}

/// `JSONObject.optInt(key)` with the default 0: numbers truncate to int,
/// strings go through `Integer.parseInt` without trimming.
fn opt_json_int(value: Option<&Value>) -> i32 {
    match value {
        Some(Value::Number(number)) => number
            .as_i64()
            .map(|value| value as i32)
            .or_else(|| number.as_f64().map(|value| value as i32))
            .unwrap_or(0),
        Some(Value::String(text)) => text.parse::<i32>().unwrap_or(0),
        _ => 0,
    }
}

/// `java.net.URLEncoder.encode(value, "UTF-8")`: alphanumerics and `.-*_`
/// stay literal, space becomes `+`, and every other UTF-8 byte is escaped
/// with uppercase hex (`~` -> `%7E`, `*` -> `*`, `/` -> `%2F`).
fn java_url_encode(value: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut out = String::with_capacity(value.len());
    for &byte in value.as_bytes() {
        match byte {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'.' | b'-' | b'*' | b'_' => {
                out.push(byte as char);
            }
            b' ' => out.push('+'),
            _ => {
                out.push('%');
                out.push(HEX[(byte >> 4) as usize] as char);
                out.push(HEX[(byte & 0x0F) as usize] as char);
            }
        }
    }
    out
}

// --- SHA-256 ----------------------------------------------------------------

const SHA256_K: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

fn sha256_digest(input: &[u8]) -> [u8; 32] {
    let mut state: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab,
        0x5be0cd19,
    ];

    let full_blocks = input.len() / 64;
    for index in 0..full_blocks {
        let start = index * 64;
        let mut block = [0u8; 64];
        block.copy_from_slice(&input[start..start + 64]);
        sha256_compress(&mut state, &block);
    }

    let tail = &input[full_blocks * 64..];
    let mut padding = [0u8; 128];
    padding[..tail.len()].copy_from_slice(tail);
    padding[tail.len()] = 0x80;
    let padded_len = if tail.len() < 56 { 64 } else { 128 };
    let bit_len = (input.len() as u64).wrapping_mul(8);
    padding[padded_len - 8..padded_len].copy_from_slice(&bit_len.to_be_bytes());
    for start in (0..padded_len).step_by(64) {
        let mut block = [0u8; 64];
        block.copy_from_slice(&padding[start..start + 64]);
        sha256_compress(&mut state, &block);
    }

    let mut digest = [0u8; 32];
    for (index, word) in state.iter().enumerate() {
        digest[index * 4..index * 4 + 4].copy_from_slice(&word.to_be_bytes());
    }
    digest
}

fn sha256_compress(state: &mut [u32; 8], block: &[u8; 64]) {
    let mut words = [0u32; 64];
    for (index, word) in words.iter_mut().take(16).enumerate() {
        let offset = index * 4;
        *word = u32::from_be_bytes([
            block[offset],
            block[offset + 1],
            block[offset + 2],
            block[offset + 3],
        ]);
    }
    for index in 16..64 {
        let s0 = words[index - 15].rotate_right(7)
            ^ words[index - 15].rotate_right(18)
            ^ (words[index - 15] >> 3);
        let s1 = words[index - 2].rotate_right(17)
            ^ words[index - 2].rotate_right(19)
            ^ (words[index - 2] >> 10);
        words[index] = words[index - 16]
            .wrapping_add(s0)
            .wrapping_add(words[index - 7])
            .wrapping_add(s1);
    }

    let mut a = state[0];
    let mut b = state[1];
    let mut c = state[2];
    let mut d = state[3];
    let mut e = state[4];
    let mut f = state[5];
    let mut g = state[6];
    let mut h = state[7];

    for index in 0..64 {
        let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
        let choose = (e & f) ^ ((!e) & g);
        let temp1 = h
            .wrapping_add(s1)
            .wrapping_add(choose)
            .wrapping_add(SHA256_K[index])
            .wrapping_add(words[index]);
        let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
        let majority = (a & b) ^ (a & c) ^ (b & c);
        let temp2 = s0.wrapping_add(majority);

        h = g;
        g = f;
        f = e;
        e = d.wrapping_add(temp1);
        d = c;
        c = b;
        b = a;
        a = temp1.wrapping_add(temp2);
    }

    state[0] = state[0].wrapping_add(a);
    state[1] = state[1].wrapping_add(b);
    state[2] = state[2].wrapping_add(c);
    state[3] = state[3].wrapping_add(d);
    state[4] = state[4].wrapping_add(e);
    state[5] = state[5].wrapping_add(f);
    state[6] = state[6].wrapping_add(g);
    state[7] = state[7].wrapping_add(h);
}

fn hex_lower(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &byte in bytes {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0F) as usize] as char);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{json, Value};

    const ANUBIS_RANDOM: &str = "a7d06021fe4835a3cbe62ab7c81d2e1";

    fn card(url: &str, title: &str, meta: &str) -> String {
        format!(
            r#"<div class="b-content__inline_item" data-url="{url}"><div class="b-content__inline_item-link"><a href="x">{title}</a><div>{meta}</div></div></div>"#
        )
    }

    fn parsed_json(text: &str) -> Value {
        serde_json::from_str(text).expect("valid json")
    }

    #[test]
    fn search_hits_parse_titles_years_and_kinds() {
        let html = concat!(
            r#"<div class="b-content__inline_item" data-id="646" data-url="https://rezka.ag/series/thriller/646-vo-vse-tyazhkie-2008-latest.html">"#,
            r#"<div class="b-content__inline_item-cover"><a href="x"><img alt="Во все тяжкие" /></a></div>"#,
            r#"<div class="b-content__inline_item-link"><a href="x">Во все тяжкие</a><div>2008, США, Триллер</div></div></div>"#,
            r#"<div class="b-content__inline_item" data-id="32282" data-url="https://rezka.ag/films/drama/32282-el-camino-vo-vse-tyazhkie-2019-latest.html">"#,
            r#"<div class="b-content__inline_item-link"><a href="x">El Camino: Во все тяжкие</a><div>2019, США, Драма</div></div></div>"#,
        );
        let hits = parse_search_hits("https://rezka.ag", html);

        assert_eq!(hits.len(), 2);
        assert_eq!(hits[0].title, "Во все тяжкие");
        assert_eq!(
            hits[0].url,
            "https://rezka.ag/series/thriller/646-vo-vse-tyazhkie-2008-latest.html"
        );
        assert_eq!(hits[0].year, Some(2008));
        assert_eq!(hits[0].kind, "series");
        assert_eq!(hits[1].title, "El Camino: Во все тяжкие");
        assert_eq!(hits[1].year, Some(2019));
        assert_eq!(hits[1].kind, "movie");
    }

    #[test]
    fn search_hits_join_relative_urls_and_skip_unrelated() {
        let html = concat!(
            r#"<div class="b-content__inline_item" data-url="/series/drama/1-relative-2021.html">"#,
            r#"<div class="b-content__inline_item-link"><a href="/x">Относительный</a><div>2021, RU</div></div></div>"#,
            r#"<div class="b-content__inline_item" data-url="https://rezka.ag/genres/drama/">"#,
            r#"<div class="b-content__inline_item-link"><a href="/x">Жанры</a><div>2021</div></div></div>"#,
            r#"<div class="b-content__inline_item" data-url="/films/x-1.html">"#,
            r#"<div class="b-content__inline_item-link"><a href="/x"><b>x</b></a><div>2021</div></div></div>"#,
        );
        let hits = parse_search_hits("https://rezka.ag/", html);

        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].title, "Относительный");
        assert_eq!(
            hits[0].url,
            "https://rezka.ag/series/drama/1-relative-2021.html"
        );
    }

    #[test]
    fn search_hits_normalize_protocol_relative_and_bare_relative_links() {
        let html = format!(
            "{}{}",
            card(
                "//cdn.rezka.ag/series/protocol-2020.html",
                "Протокол",
                "2020"
            ),
            card("films/bare-2018.html", "Без слэша", "2018"),
        );
        let hits = parse_search_hits("https://rezka.ag/", &html);

        assert_eq!(hits.len(), 2);
        assert_eq!(
            hits[0].url,
            "https://cdn.rezka.ag/series/protocol-2020.html"
        );
        assert_eq!(hits[1].url, "https://rezka.ag/films/bare-2018.html");
        assert_eq!(hits[0].kind, "series");
        assert_eq!(hits[1].kind, "movie");
    }

    #[test]
    fn search_hits_fall_back_to_url_year_and_clean_markup() {
        let html = card(
            "https://rezka.ag/films/drama/7-film-2019-latest.html",
            "<span>El&nbsp;Camino</span>",
            "США, Драма",
        );
        let hits = parse_search_hits("https://rezka.ag", &html);

        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].title, "El&nbsp;Camino");
        assert_eq!(hits[0].year, Some(2019));

        let html = card(
            "https://rezka.ag/films/drama/8-film.html",
            "Без года",
            "США",
        );
        assert_eq!(parse_search_hits("https://rezka.ag", &html)[0].year, None);
    }

    #[test]
    fn search_hits_dedupe_by_url_and_cap_at_twelve() {
        let mut html = String::new();
        html.push_str(&card(
            "https://rezka.ag/films/x-0-2000.html",
            "Film 0",
            "2000, США",
        ));
        html.push_str(&card(
            "https://rezka.ag/films/x-0-2000.html",
            "Film 0 duplicate",
            "2000, США",
        ));
        for index in 1..=12 {
            html.push_str(&card(
                &format!("https://rezka.ag/films/x-{index}-2000.html"),
                &format!("Film {index}"),
                "2000, США",
            ));
        }

        let hits = parse_search_hits("https://rezka.ag", &html);
        assert_eq!(hits.len(), 12);
        assert_eq!(hits[0].title, "Film 0");
        assert_eq!(hits[11].title, "Film 11");
        assert_eq!(
            hits.iter()
                .filter(|hit| hit.url == "https://rezka.ag/films/x-0-2000.html")
                .count(),
            1
        );
    }

    #[test]
    fn search_hits_json_contract_includes_null_year() {
        let mut html = card("https://rezka.ag/series/x-2022.html", "Сериал", "2022, США");
        html.push_str(&card("https://rezka.ag/films/y.html", "Фильм", "США"));
        let value = parsed_json(&search_hits_json("https://rezka.ag", &html));

        assert_eq!(value.as_array().map(Vec::len), Some(2));
        assert_eq!(value[0]["title"], "Сериал");
        assert_eq!(value[0]["url"], "https://rezka.ag/series/x-2022.html");
        assert_eq!(value[0]["year"], 2022);
        assert_eq!(value[0]["kind"], "series");
        assert_eq!(value[1]["kind"], "movie");
        assert!(value[1]["year"].is_null());
    }

    #[test]
    fn translators_parse_collapse_and_distinct() {
        let html = concat!(
            r#"<ul><li><a data-translator_id="56" href="x">  Дубляж  </a></li>"#,
            r#"<li><a data-translator_id="1">лостфильм   (LostFilm)</a></li>"#,
            r#"<li><a data-translator_id="56">Дубляж дубль</a></li>"#,
            r#"<li><a data-translator_id="2">   </a></li>"#,
            "<li><a data-translator_id=\"3\">Многоголосый\nперевод</a></li></ul>",
        );
        let translators = parse_translators(html);

        assert_eq!(translators.len(), 3);
        assert_eq!(translators[0].id, "56");
        assert_eq!(translators[0].name, "Дубляж");
        assert_eq!(translators[1].id, "1");
        assert_eq!(translators[1].name, "лостфильм (LostFilm)");
        assert_eq!(translators[2].name, "Многоголосый перевод");
    }

    #[test]
    fn translators_json_is_an_ordered_array() {
        let html = concat!(
            r#"<a data-translator_id="56">Дубляж</a>"#,
            r#"<a data-translator_id="7">LostFilm</a>"#
        );
        let value = parsed_json(&translators_json(html));

        assert_eq!(value.as_array().map(Vec::len), Some(2));
        assert_eq!(value[0]["id"], "56");
        assert_eq!(value[0]["name"], "Дубляж");
        assert_eq!(value[1]["id"], "7");
        assert_eq!(value[1]["name"], "LostFilm");
    }

    #[test]
    fn post_id_prefers_data_attribute_and_falls_back_to_cdn_events() {
        let html = concat!(
            r#"<div data-post_id="646">"#,
            "<script>initCDNSeriesEvents(999, 565, 1, 1);</script></div>"
        );
        assert_eq!(parse_post_id(html).as_deref(), Some("646"));

        let html = "<script>initCDNSeriesEvents(646, 565, 1, 1);</script>";
        assert_eq!(parse_post_id(html).as_deref(), Some("646"));

        let html = "<script>initCDNMoviesEvents(77, 88);</script>";
        assert_eq!(parse_post_id(html).as_deref(), Some("77"));

        assert_eq!(parse_post_id("<html>no id</html>"), None);
    }

    #[test]
    fn default_translator_parses_both_cdn_event_dialects() {
        assert_eq!(
            parse_default_translator(
                "<script>initCDNSeriesEvents(646, 565, 1, 1, false);</script>"
            )
            .as_deref(),
            Some("565")
        );
        assert_eq!(
            parse_default_translator("<script>initCDNMoviesEvents(77,88);</script>").as_deref(),
            Some("88")
        );
        assert_eq!(
            parse_default_translator("<script>initCDNSeriesEvents(646, 565);</script>").as_deref(),
            Some("565")
        );
        assert_eq!(parse_default_translator("<html></html>"), None);
    }

    #[test]
    fn seasons_are_distinct_and_sorted() {
        let html = concat!(
            r#"<ul class="b-simple_season__list" id="simple-seasons-tabs">"#,
            r#"<a data-tab_id="2">Сезон 2</a><a data-tab_id="1">Сезон 1</a>"#,
            r#"<a data-tab_id="2">Сезон 2 дубль</a></ul>"#,
        );
        assert_eq!(parse_seasons(html), vec![1, 2]);
        assert_eq!(parsed_json(&seasons_json(html)), json!([1, 2]));
    }

    #[test]
    fn seasons_missing_block_is_empty() {
        assert!(parse_seasons("<html><body>no tabs</body></html>").is_empty());
        assert_eq!(seasons_json("<html></html>"), "[]");
    }

    #[test]
    fn episodes_sort_dedupe_and_normalize_titles() {
        let html = concat!(
            r#"<div class="simple-episodes-tabs"><ul id="simple-episodes-list-1">"#,
            r#"<a data-episode_id="3" href="e3"> Серия 3 </a>"#,
            r#"<a data-episode_id="1" href="e1">Серия   1</a>"#,
            r#"<a data-episode_id="2" href="e2">Серия 2</a>"#,
            r#"<a data-episode_id="2" href="e2b">Дубль</a>"#,
            r#"<a data-episode_id="4"></a>"#,
            r#"<a data-episode_id="x">bad</a></ul></div>"#,
        );
        let episodes = parse_episodes(html, 1);

        assert_eq!(
            episodes.iter().map(|ep| ep.number).collect::<Vec<_>>(),
            vec![1, 2, 3, 4]
        );
        assert_eq!(episodes[1].title.as_deref(), Some("Серия 2"));
        assert_eq!(episodes[2].title.as_deref(), Some("Серия 3"));
        assert_eq!(episodes[3].title, None);
        assert!(episodes.iter().all(|ep| ep.season == 1));
    }

    #[test]
    fn episodes_missing_season_is_empty() {
        let html = r#"<ul id="simple-episodes-list-1"><a data-episode_id="1">x</a></ul>"#;
        assert!(parse_episodes(html, 2).is_empty());
        assert!(parse_episodes("<html></html>", 1).is_empty());
    }

    #[test]
    fn episodes_json_has_season_number_and_nullable_title() {
        let html = concat!(
            r#"<ul id="simple-episodes-list-2">"#,
            r#"<a data-episode_id="1">Первая</a>"#,
            r#"<a data-episode_id="2"></a></ul>"#,
        );
        let value = parsed_json(&episodes_json(html, 2));

        assert_eq!(value.as_array().map(Vec::len), Some(2));
        assert_eq!(
            value[0],
            json!({"season": 2, "number": 1, "title": "Первая"})
        );
        assert_eq!(value[1], json!({"season": 2, "number": 2, "title": null}));
    }

    #[test]
    fn anubis_challenge_is_detected_and_parsed() {
        let html = concat!(
            r#"<html><script id="anubis_base_prefix" type="application/json"> "/rezka" </script>"#,
            r#"<script id="anubis_challenge" type="application/json">"#,
            r#"{"rules":{"algorithm":"fast","difficulty":2},"challenge":{"id":"01a0a5ec-74b2","randomData":"a7d06021fe48","difficulty":2,"spent":false}}"#,
            r#"</script></html>"#,
        );
        assert!(is_anubis_challenge(html));
        assert!(!is_anubis_challenge("<html><body>title</body></html>"));

        let challenge = parse_anubis_challenge(html).expect("challenge");
        assert_eq!(challenge.id, "01a0a5ec-74b2");
        assert_eq!(challenge.random_data, "a7d06021fe48");
        assert_eq!(challenge.difficulty, 2);
        assert_eq!(challenge.base_prefix, "/rezka");
    }

    #[test]
    fn anubis_challenge_rejects_invalid_difficulty_and_missing_fields() {
        fn challenge_html(difficulty: &str, id: &str, random_data: &str) -> String {
            format!(
                r#"<script id="anubis_challenge">{{"rules":{{"difficulty":{difficulty}}},"challenge":{{"id":"{id}","randomData":"{random_data}"}}}}</script>"#
            )
        }

        assert!(parse_anubis_challenge(&challenge_html("1", "id", "random")).is_some());
        assert!(parse_anubis_challenge(&challenge_html("16", "id", "random")).is_some());
        assert!(parse_anubis_challenge(&challenge_html("0", "id", "random")).is_none());
        assert!(parse_anubis_challenge(&challenge_html("17", "id", "random")).is_none());
        assert!(parse_anubis_challenge(&challenge_html("2", "", "random")).is_none());
        assert!(parse_anubis_challenge(&challenge_html("2", "id", "")).is_none());
        assert!(parse_anubis_challenge(
            r#"<script id="anubis_challenge">{"challenge":{"id":"x","randomData":"y"}}</script>"#
        )
        .is_none());
        assert!(
            parse_anubis_challenge(r#"<script id="anubis_challenge">{not json}</script>"#)
                .is_none()
        );
    }

    #[test]
    fn anubis_challenge_json_contract() {
        let html = concat!(
            r#"<script id="anubis_base_prefix">"/base"</script>"#,
            r#"<script id="anubis_challenge">{"rules":{"difficulty":3},"challenge":{"id":"abc","randomData":"deadbeef"}}</script>"#,
        );
        let value = parsed_json(&anubis_challenge_json(html).expect("json"));

        assert_eq!(value["id"], "abc");
        assert_eq!(value["randomData"], "deadbeef");
        assert_eq!(value["difficulty"], 3);
        assert_eq!(value["basePrefix"], "/base");
        assert!(anubis_challenge_json("<html></html>").is_none());
    }

    #[test]
    fn sha256_matches_known_vectors() {
        assert_eq!(
            hex_lower(&sha256_digest(b"")),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            hex_lower(&sha256_digest(b"abc")),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        assert_eq!(
            hex_lower(&sha256_digest(
                b"The quick brown fox jumps over the lazy dog"
            )),
            "d7a8fbb307d7809469ca9abcb0082e4f8d5651e46d3cdb762d02d0bf37c9e592"
        );
        assert_eq!(
            hex_lower(&sha256_digest(
                b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"
            )),
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
        );
        // Multi-block path: 100 bytes means one full block plus a padded tail.
        assert_eq!(
            hex_lower(&sha256_digest("a".repeat(100).as_bytes())),
            "2816597888e4a0d3a36b82b83316ab32680eb8f00f8cd3b904d681246d285a0e"
        );
    }

    #[test]
    fn solve_anubis_nonce_matches_known_hashes_for_difficulties_0_to_4() {
        let cases: [(u32, u64, &str); 5] = [
            (
                0,
                0,
                "603471d5573a5fbf243f1f786d36e5b5126cd23c2f2839363c00f86860cc7ccf",
            ),
            (
                1,
                55,
                "0ed24317496902a0f8ac0fa64954c38097601591665a9c5ed09081d67507db84",
            ),
            (
                2,
                163,
                "007bb5ab5f888555b3bac051415d1d7522d0e0278f8131283777b8456fd79bd1",
            ),
            (
                3,
                10657,
                "000beeb1e123bc2e5096508ff8efc9d5d85261fddc2d07d8469c360cdc41e48c",
            ),
            (
                4,
                153068,
                "0000b4a5997729d84cf79dc930b2fc33ab83a96845c8e276a480b8670d74c414",
            ),
        ];

        for (difficulty, expected_nonce, expected_hash) in cases {
            let (nonce, hash) =
                solve_anubis_nonce(ANUBIS_RANDOM, difficulty, 2_000_000).expect("solved");
            assert_eq!(nonce, expected_nonce, "difficulty {difficulty}");
            assert_eq!(hash, expected_hash, "difficulty {difficulty}");
        }

        // Difficulty 0 has no constraint: the very first nonce is accepted.
        assert_eq!(
            solve_anubis_nonce("abc", 0, 1),
            Some((
                0,
                "56abfbd7d2ea606e667945422de5a368b8b0272b8f29081cb058b594dd7e3249".to_string()
            ))
        );
    }

    #[test]
    fn solve_anubis_nonce_respects_max_attempts_and_impossible_difficulty() {
        assert_eq!(solve_anubis_nonce(ANUBIS_RANDOM, 0, 0), None);
        assert!(solve_anubis_nonce(ANUBIS_RANDOM, 1, 55).is_none());
        assert_eq!(
            solve_anubis_nonce(ANUBIS_RANDOM, 1, 56).map(|solved| solved.0),
            Some(55)
        );
        assert_eq!(solve_anubis_nonce("abc", 64, 1), None);
        assert_eq!(solve_anubis_nonce("abc", u32::MAX, 1), None);
    }

    #[test]
    fn solve_anubis_json_contract() {
        let value = parsed_json(&solve_anubis_json(ANUBIS_RANDOM, 2, 2_000_000).expect("json"));
        assert_eq!(value["nonce"], 163);
        assert_eq!(
            value["hash"],
            "007bb5ab5f888555b3bac051415d1d7522d0e0278f8131283777b8456fd79bd1"
        );
        assert!(solve_anubis_json(ANUBIS_RANDOM, 0, 0).is_none());
    }

    #[test]
    fn anubis_pass_url_percent_encodes_like_java() {
        let url = anubis_pass_url(
            "https://rezka.ag",
            "",
            "99",
            "deadbeef",
            412,
            "https://rezka.ag/films/x.html?q=a b&x=~*()!'",
            7,
        );
        assert_eq!(
            url,
            concat!(
                "https://rezka.ag/.within.website/x/cmd/anubis/api/pass-challenge?",
                "id=99&response=deadbeef&nonce=412&redir=",
                "https%3A%2F%2Frezka.ag%2Ffilms%2Fx.html%3Fq%3Da+b%26x%3D%7E*%28%29%21%27",
                "&elapsedTime=7"
            )
        );
    }

    #[test]
    fn anubis_pass_url_trims_base_and_uses_base_prefix() {
        let url = anubis_pass_url(
            "https://rezka.ag///",
            "/mirror",
            "a b/c",
            "ff",
            0,
            "https://rezka.ag/фильм?q=a b",
            1,
        );
        assert_eq!(
            url,
            concat!(
                "https://rezka.ag/mirror/.within.website/x/cmd/anubis/api/pass-challenge?",
                "id=a+b%2Fc&response=ff&nonce=0&redir=",
                "https%3A%2F%2Frezka.ag%2F%D1%84%D0%B8%D0%BB%D1%8C%D0%BC%3Fq%3Da+b",
                "&elapsedTime=1"
            )
        );
    }

    #[test]
    fn anubis_challenge_wrapper_uses_base_as_redirect() {
        let challenge = AnubisChallenge {
            id: "99".to_string(),
            random_data: "rd".to_string(),
            difficulty: 2,
            base_prefix: "/mirror".to_string(),
        };
        let wrapped =
            anubis_pass_url_challenge("https://rezka.ag/", &challenge, 412, "deadbeef", 7);
        let explicit =
            challenge.pass_url("https://rezka.ag/", 412, "deadbeef", "https://rezka.ag", 7);

        assert_eq!(wrapped, explicit);
        assert!(wrapped.starts_with(
            "https://rezka.ag/mirror/.within.website/x/cmd/anubis/api/pass-challenge?"
        ));
        assert!(wrapped.contains("id=99&response=deadbeef&nonce=412&redir="));
        assert!(wrapped.contains("redir=https%3A%2F%2Frezka.ag&elapsedTime=7"));
    }

    #[test]
    fn ladder_direct_url_uses_auto_quality() {
        let (player_url, ladder) =
            ladder_from_url(" https://s1/x/1.mp4?token=a,https://backup/1.mp4 ").expect("direct");
        assert_eq!(player_url, "https://s1/x/1.mp4?token=a");
        assert_eq!(ladder, vec![("Auto".to_string(), player_url.clone())]);

        let (player_url, _) =
            ladder_from_url("https://s1/x/y.mp4 extra words").expect("space separated");
        assert_eq!(player_url, "https://s1/x/y.mp4");
    }

    #[test]
    fn ladder_rejects_blank_false_and_garbage() {
        assert!(ladder_from_url("").is_none());
        assert!(ladder_from_url("   \n ").is_none());
        assert!(ladder_from_url("false").is_none());
        assert!(ladder_from_url("  false  ").is_none());
        assert!(ladder_from_url("garbage").is_none());
        assert!(ladder_from_url("[1080p]").is_none());
    }

    #[test]
    fn ladder_ready_quality_list_keeps_last_alternative_and_best_rung() {
        let raw = concat!(
            "[360p]https://s1/x/360.mp4:hls:manifest.m3u8 or https://s1/x/360b.mp4,",
            "[720p]https://s1/x/720.mp4:hls:manifest.m3u8,",
            "[1080p]https://s1/x/1080.mp4:hls:manifest.m3u8"
        );
        let (player_url, ladder) = ladder_from_url(raw).expect("ready ladder");

        assert_eq!(player_url, "https://s1/x/1080.mp4:hls:manifest.m3u8");
        assert_eq!(ladder.len(), 3);
        assert_eq!(
            ladder[0],
            ("360p".to_string(), "https://s1/x/360b.mp4".to_string())
        );

        let (best, _) = ladder_from_url(
            "[999p]https://a/u1.mp4,[720p]https://a/720.mp4,[2160p]https://a/2160.mp4",
        )
        .expect("best");
        assert_eq!(best, "https://a/2160.mp4");

        let (known_over_unknown, _) =
            ladder_from_url("[999p]https://a/u1.mp4,[720p]https://a/720.mp4").expect("known");
        assert_eq!(known_over_unknown, "https://a/720.mp4");

        let (first_unknown, _) =
            ladder_from_url("[999p]https://a/u1.mp4,[888p]https://a/u2.mp4").expect("unknown");
        assert_eq!(first_unknown, "https://a/u1.mp4");
    }

    #[test]
    fn ladder_best_uses_numeric_fallback_when_labels_are_unknown() {
        let (best, _) = ladder_from_url("[888p]https://a/low.mp4,[999p]https://a/high.mp4")
            .expect("numeric fallback");
        assert_eq!(best, "https://a/high.mp4");

        let (tie, _) = ladder_from_url("[888p]https://a/first.mp4,[888p]https://a/second.mp4")
            .expect("numeric tie");
        assert_eq!(tie, "https://a/first.mp4");
    }

    #[test]
    fn ladder_decodes_salted_voidboost_blob() {
        let decoded = concat!(
            "[1080p]//s1.voidboost.tv/p/1/1/1080.mp4,",
            "[720p]//s1.voidboost.tv/p/1/1/720.mp4"
        );
        let payload = format!(
            "xx{}",
            base64::engine::general_purpose::STANDARD.encode(decoded.as_bytes())
        );
        let junk = base64::engine::general_purpose::STANDARD.encode(b"@#");
        let raw = format!("#h{}//_//{}//_//{}", &payload[..12], junk, &payload[12..]);

        assert_eq!(decode_voidboost_file(&raw), decoded);
        let (player_url, ladder) = ladder_from_url(&raw).expect("decoded ladder");
        assert_eq!(player_url, "https://s1.voidboost.tv/p/1/1/1080.mp4");
        assert_eq!(
            ladder,
            vec![
                (
                    "1080p".to_string(),
                    "https://s1.voidboost.tv/p/1/1/1080.mp4".to_string()
                ),
                (
                    "720p".to_string(),
                    "https://s1.voidboost.tv/p/1/1/720.mp4".to_string()
                ),
            ]
        );

        assert_eq!(decode_voidboost_file("xxYWI"), "ab");
        assert_eq!(decode_voidboost_file("not base64 at all"), "");
        assert_eq!(decode_voidboost_file("#h"), "");
    }

    #[test]
    fn ladder_quality_labels_fold_ultra_and_skip_malformed() {
        assert_eq!(
            parse_voidboost_quality_chunks(
                "[1080p]//a/1.mp4 or //b/1.mp4,[1080p Ultra]//a/1u.mp4,[720p]//a/2.mp4,[]x,[999p]ftp://x"
            ),
            vec![
                (
                    "1080p".to_string(),
                    "https://b/1.mp4".to_string()
                ),
                (
                    "720p".to_string(),
                    "https://a/2.mp4".to_string()
                ),
            ]
        );
        assert!(parse_voidboost_quality_chunks("").is_empty());
    }

    #[test]
    fn ladder_json_preserves_insertion_order() {
        let value = parsed_json(
            &ladder_from_url_json(
                "[360p]https://a/360.mp4,[720p]https://a/720.mp4,[1080p]https://a/1080.mp4",
            )
            .expect("json"),
        );
        assert_eq!(value["playerUrl"], "https://a/1080.mp4");
        let ladder = value["ladder"].as_array().expect("ladder array");
        assert_eq!(ladder.len(), 3);
        assert_eq!(ladder[0], json!(["360p", "https://a/360.mp4"]));
        assert_eq!(ladder[1], json!(["720p", "https://a/720.mp4"]));
        assert_eq!(ladder[2], json!(["1080p", "https://a/1080.mp4"]));

        assert!(ladder_from_url_json("false").is_none());
        assert_eq!(ladder_from_url_json_or_null("false"), "null");
    }

    #[test]
    fn title_page_json_builds_episode_map_for_non_empty_seasons() {
        let html = concat!(
            r#"<div data-post_id="646">"#,
            "<script>initCDNSeriesEvents(646, 565, 1, 1, false);</script>",
            r#"<a data-translator_id="56">Дубляж</a>"#,
            r#"<a data-translator_id="1">LostFilm</a>"#,
            r#"<ul id="simple-seasons-tabs"><a data-tab_id="2">Сезон 2</a><a data-tab_id="1">Сезон 1</a></ul>"#,
            r#"<ul id="simple-episodes-list-1"><a data-episode_id="2">Серия 2</a><a data-episode_id="1">Серия 1</a></ul>"#,
            r#"<ul id="simple-episodes-list-2"></ul></div>"#,
        );
        let value = parsed_json(
            &title_page_json("https://rezka.ag/series/x.html", html).expect("title page"),
        );

        assert_eq!(value["url"], "https://rezka.ag/series/x.html");
        assert_eq!(value["post_id"], "646");
        assert_eq!(value["postId"], "646");
        assert_eq!(value["default_translator_id"], "565");
        assert_eq!(value["defaultTranslatorId"], "565");
        assert_eq!(value["translators"].as_array().map(Vec::len), Some(2));
        assert_eq!(value["seasons"], json!([1, 2]));
        assert_eq!(
            value["episodes"]["1"],
            json!([
                {"season": 1, "number": 1, "title": "Серия 1"},
                {"season": 1, "number": 2, "title": "Серия 2"}
            ])
        );
        assert!(value["episodes"].get("2").is_none());
    }

    #[test]
    fn typed_title_page_resolves_relative_url_and_exposes_episodes() {
        let html = concat!(
            r#"<div data-post_id="646">"#,
            r#"<a data-translator_id="56">Дубляж</a>"#,
            r#"<ul id="simple-seasons-tabs"><a data-tab_id="1">Сезон 1</a></ul>"#,
            r#"<ul id="simple-episodes-list-1"><a data-episode_id="1">Серия 1</a></ul>"#,
        );
        let page = parse_title_page("https://rezka.ag", "/series/rel.html", html).expect("page");

        assert_eq!(page.url, "https://rezka.ag/series/rel.html");
        assert_eq!(page.post_id, "646");
        assert_eq!(page.default_translator_id, None);
        assert_eq!(page.episodes_for(1).len(), 1);
        assert!(page.episodes_for(2).is_empty());

        let value = parsed_json(
            &title_page_json_with_base("https://rezka.ag", "/series/rel.html", html).expect("json"),
        );
        assert_eq!(value["url"], "https://rezka.ag/series/rel.html");
        assert_eq!(value["post_id"], "646");
        assert_eq!(
            title_page_json_or_null("https://rezka.ag", "/x", "<html/>"),
            "null"
        );
    }

    #[test]
    fn title_page_json_is_none_without_post_id() {
        assert!(title_page_json(
            "https://rezka.ag/series/x.html",
            r#"<a data-translator_id="56">Дубляж</a>"#
        )
        .is_none());
    }
}

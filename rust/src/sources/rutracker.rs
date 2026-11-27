#![allow(dead_code)]

//! Pure Rutracker tracker-page parsers.
//!
//! Mirrors the deterministic half of `RutrackerResolver`:
//! `parseUsername`, `isLoginPage`, `parseTrackerPage`, `unescapeHtml`, plus the
//! magnet regex from `fetchTopicMagnet`. Login, cookies, HTTP, mirror rotation,
//! caching and the top-N magnet enrichment loop stay in Kotlin; callers pass
//! already-fetched pages in.
//!
//! ## Contract notes
//!
//! * [`parse_tracker_page`] keys results by the rebuilt
//!   `<base>/forum/dl.php?t=<id>` URL. Only `viewtopic.php?t=<id>` and
//!   `./viewtopic.php?t=<id>` anchors match — a fully absolute `tLink` href is
//!   ignored, exactly like the Kotlin regex. `base_url` has trailing `/`
//!   removed, but is otherwise used verbatim.
//! * Rows and results keep document order; duplicate topic ids keep the first
//!   row (Kotlin `linkedMapOf` + `putIfAbsent`). The 30-row cap is applied to
//!   matched `<tr>` rows before parsing, matching `take(MAX_RESULTS)`.
//! * Magnet precedence lives in [`TorrentLink::primary_uri`]: magnet first,
//!   then the `dl.php` URL. [`extract_magnet`] keeps HTML entities (`&amp;`)
//!   because the Kotlin regex captures the raw attribute.
//! * Named entities are decoded in the same order as Kotlin; numeric entities
//!   are truncated to 16 bits (`Int.toChar()`). Surrogate code points cannot
//!   exist in a Rust `String`, so such entities are left verbatim where Kotlin
//!   would carry a lone surrogate.
//! * Kotlin's `\s` and `\d` are ASCII-only; the regexes below spell those
//!   classes out to stay byte-compatible with JVM matching.

use indexmap::IndexMap;
use once_cell::sync::Lazy;
use regex::Regex;
use serde::Serialize;

/// Kotlin `RutrackerResolver.SOURCE_NAME`.
pub const SOURCE_NAME: &str = "Rutracker";

/// Kotlin `MAX_RESULTS`: the cap applies to matched rows, not parsed links.
const MAX_RESULTS: usize = 30;

// --- fixed regexes ----------------------------------------------------------

/// One search-result row. `[\s\S]*?` in Kotlin becomes `(?s).*?`.
static ROW_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"(?s)<tr[^>]*class="hl-tr"[^>]*>(.*?)</tr>"#).expect("valid rutracker row regex")
});

/// Topic anchor inside a row. Java `\s+` / `\d+` are spelled out as ASCII.
static TOPIC_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(concat!(
        r#"(?s)<a[ \t\n\x0B\x0C\r]+class="tLink"[^>]*"#,
        r#"href="(?:\./)?viewtopic\.php\?t=([0-9]+)[^"]*"[^>]*>(.*?)</a>"#,
    ))
    .expect("valid rutracker topic regex")
});

/// Download anchor whose text is the human-readable size.
static SIZE_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"<a[^>]*href="(?:\./)?dl\.php\?t=[0-9]+"[^>]*>([^<]+)</a>"#)
        .expect("valid rutracker size regex")
});

/// Seeder counter. Matches both `<b class="seedmed">N</b>` and the nested
/// `<td class="row1 seedmed"><span class="seedmed">N</span></td>` form: the
/// first occurrence fails on `</`, so the engine moves to the inner marker.
static SEEDERS_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r#"seedmed"[^>]*>([^<]*)</"#).expect("valid rutracker seeders regex"));

/// Leecher counter, same shape as [`SEEDERS_RE`].
static LEECHERS_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"leechmed"[^>]*>([^<]*)</"#).expect("valid rutracker leechers regex")
});

/// Profile link used by the first username strategy.
static USERNAME_PROFILE_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"<a[^>]+href="[^"]*profile\.php\?mode=viewprofile[^"]*"[^>]*>([^<]{1,64})</a>"#)
        .expect("valid rutracker username profile regex")
});

/// "Вы зашли как" / "Logged in as" fallback for the username.
static USERNAME_PHRASE_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"(?i)(?:Вы зашли как|Logged in as)[^<]*<a[^>]*>([^<]{1,64})</a>"#)
        .expect("valid rutracker username phrase regex")
});

static TAG_RE: Lazy<Regex> = Lazy::new(|| Regex::new(r"<[^>]+>").expect("valid tag regex"));

/// Java's default `\s+` (ASCII whitespace only).
static WHITESPACE_RUN_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"[ \t\n\x0B\x0C\r]+").expect("valid whitespace regex"));

/// Decimal HTML entity. Kotlin's `\d` is ASCII-only.
static NUMERIC_ENTITY_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"&#([0-9]+);").expect("valid numeric entity regex"));

/// First btih magnet on a topic page. The hash may be hex or base32
/// (`[a-zA-Z0-9]{32}`), and the tail stops at quotes, ASCII whitespace or `<`.
static MAGNET_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"magnet:\?xt=urn:btih:[a-zA-Z0-9]{32}[^"' \t\n\x0B\x0C\r<]*"#)
        .expect("valid rutracker magnet regex")
});

// --- public model -----------------------------------------------------------

/// One Rutracker search result. Mirrors `AnimeStreamResolver.TorrentLink`
/// field for field (Kotlin defaults included) so the JSON contract can be
/// decoded into the shared model unchanged.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TorrentLink {
    pub quality: String,
    pub size: String,
    pub seeders: i32,
    pub leechers: i32,
    pub magnet: Option<String>,
    pub torrent_url: Option<String>,
    /// Range of episodes / release name (`"1-12"`, the release title here).
    pub label: Option<String>,
    /// btih hash; Rutracker rows do not expose one, so [`parse_tracker_page`]
    /// always leaves it `None` (the Kotlin enrichment step fills magnets).
    pub hash: Option<String>,
    /// Upload date (`"2024-01-02"`); unused by the tracker-page parser.
    pub uploaded_at: Option<String>,
    pub source: String,
    /// `"HEVC"` when the title carries a hevc/x265/h265 marker.
    pub codec: Option<String>,
}

impl TorrentLink {
    /// Primary URI for an external client: magnet first, `dl.php` as fallback
    /// (Kotlin `TorrentLink.primaryUri`).
    pub fn primary_uri(&self) -> Option<&str> {
        self.magnet.as_deref().or(self.torrent_url.as_deref())
    }

    /// Secondary URI: the `dl.php` link, but only when a magnet exists
    /// (Kotlin `TorrentLink.secondaryUri`).
    pub fn secondary_uri(&self) -> Option<&str> {
        if self.magnet.is_some() {
            self.torrent_url.as_deref()
        } else {
            None
        }
    }
}

// --- parsing helpers --------------------------------------------------------

/// Kotlin `hasHevcMarker(...)`: lowercase the text, then look for any of
/// `hevc`, `x265`, `h265`, `h.265`.
fn has_hevc_marker(text: &str) -> bool {
    let lowered = text.to_lowercase();
    ["hevc", "x265", "h265", "h.265"]
        .iter()
        .any(|marker| lowered.contains(marker))
}

/// Collapses ASCII whitespace runs and trims (Kotlin username cleanup).
fn clean_username(raw: &str) -> String {
    WHITESPACE_RUN_RE
        .replace_all(&unescape_html(raw), " ")
        .trim()
        .to_string()
}

/// Counter cell -> first matching `captures` group -> digits only -> `i32`.
/// Missing markup, empty text and out-of-range values all yield `0`, like
/// Kotlin's `.filter { it.isDigit() }.toIntOrNull() ?: 0`.
fn parse_counter(regex: &Regex, row: &str) -> i32 {
    regex
        .captures(row)
        .and_then(|captures| captures.get(1))
        .map(|value| {
            value
                .as_str()
                .chars()
                .filter(|character| character.is_ascii_digit())
                .collect::<String>()
        })
        .and_then(|digits| digits.parse::<i32>().ok())
        .unwrap_or(0)
}

/// Decodes one `&#NNN;` entity like Kotlin `toIntOrNull()?.toChar()`:
/// the `Int` is truncated to its low 16 bits. Values outside `i32`, and lone
/// surrogates (not representable in Rust), keep the original entity text.
fn decode_numeric_entity(digits: &str, original: &str) -> String {
    digits
        .parse::<i32>()
        .ok()
        .map(|value| (value as u32) & 0xFFFF)
        .and_then(char::from_u32)
        .map(|character| character.to_string())
        .unwrap_or_else(|| original.to_string())
}

// --- public API -------------------------------------------------------------

/// Kotlin `RutrackerResolver.parseUsername`.
///
/// Strategy 1: own-profile link (`profile.php?mode=viewprofile`) with 1–64
/// characters of anchor text. Strategy 2: the first anchor after
/// "Вы зашли как" / "Logged in as" (case-insensitive). Both unescape HTML,
/// collapse whitespace and trim; blank candidates fall through.
pub fn parse_username(html: &str) -> Option<String> {
    for captures in USERNAME_PROFILE_RE.captures_iter(html) {
        let Some(raw) = captures.get(1).map(|matched| matched.as_str()) else {
            continue;
        };
        let username = clean_username(raw);
        if !username.is_empty() {
            return Some(username);
        }
    }

    let captures = USERNAME_PHRASE_RE.captures(html)?;
    let raw = captures.get(1).map(|matched| matched.as_str())?;
    let username = clean_username(raw);
    (!username.is_empty()).then_some(username)
}

/// Kotlin `RutrackerResolver.isLoginPage`: `tracker.php` served the login form
/// (no session, or the session expired). The marker must be the exact
/// double-quoted `name="..."` attribute string.
pub fn is_login_page(html: &str) -> bool {
    html.contains("name=\"login_username\"") || html.contains("name=\"login_password\"")
}

/// Kotlin `RutrackerResolver.parseTrackerPage`.
///
/// Parses up to 30 `hl-tr` rows, rebuilding each download URL as
/// `"{base_url.trim_end_matches('/')}/forum/dl.php?t={topic_id}"`. Results are
/// deduplicated by that URL (first win) and keep document order. Malformed
/// rows, rows without a topic anchor and blank titles are skipped; empty or
/// foreign HTML yields an empty vector.
pub fn parse_tracker_page(html: &str, base_url: &str) -> Vec<TorrentLink> {
    let base = base_url.trim_end_matches('/');
    let mut results: IndexMap<String, TorrentLink> = IndexMap::new();

    for row_match in ROW_RE.captures_iter(html).take(MAX_RESULTS) {
        let Some(row) = row_match.get(1).map(|matched| matched.as_str()) else {
            continue;
        };
        let Some(topic) = TOPIC_RE.captures(row) else {
            continue;
        };
        let Some(topic_id) = topic.get(1).map(|matched| matched.as_str()) else {
            continue;
        };
        let Some(raw_title) = topic.get(2).map(|matched| matched.as_str()) else {
            continue;
        };

        // Tags become spaces, then entities are decoded, then whitespace runs
        // collapse — the exact Kotlin order (`&nbsp;` must become a space that
        // participates in the collapse).
        let without_tags = TAG_RE.replace_all(raw_title, " ");
        let title = WHITESPACE_RUN_RE
            .replace_all(&unescape_html(&without_tags), " ")
            .trim()
            .to_string();
        if title.is_empty() {
            continue;
        }

        // The size cell decodes only `&nbsp;` and NBSP; other entities stay
        // literal (`&amp;` included), matching Kotlin.
        let size = SIZE_RE
            .captures(row)
            .and_then(|captures| captures.get(1))
            .map(|matched| {
                matched
                    .as_str()
                    .replace("&nbsp;", " ")
                    .replace('\u{a0}', " ")
            })
            .map(|value| value.trim().to_string())
            .filter(|value| !value.is_empty())
            .unwrap_or_else(|| "?".to_string());

        let seeders = parse_counter(&SEEDERS_RE, row);
        let leechers = parse_counter(&LEECHERS_RE, row);

        // Kotlin checks `2160p`/`4K` case-insensitively for 2160p but the bare
        // `4K` test is case-sensitive; reproduce both branches exactly.
        let lowered = title.to_lowercase();
        let quality = if lowered.contains("2160p") || title.contains("4K") {
            "4K UHD".to_string()
        } else if lowered.contains("1080p") {
            "1080p".to_string()
        } else if lowered.contains("720p") {
            "720p".to_string()
        } else if lowered.contains("480p") {
            "480p".to_string()
        } else {
            title.chars().take(35).collect()
        };

        let torrent_url = format!("{base}/forum/dl.php?t={topic_id}");
        let link = TorrentLink {
            quality,
            size,
            seeders,
            leechers,
            magnet: None,
            torrent_url: Some(torrent_url.clone()),
            label: Some(title.chars().take(200).collect()),
            hash: None,
            uploaded_at: None,
            source: SOURCE_NAME.to_string(),
            codec: has_hevc_marker(&title).then(|| "HEVC".to_string()),
        };
        results.entry(torrent_url).or_insert(link);
    }

    results.into_values().collect()
}

/// Kotlin `RutrackerResolver.unescapeHtml`.
///
/// Named entities are replaced in Kotlin's order (`&nbsp;`, `&amp;`, `&quot;`,
/// `&#039;`, `&lt;`, `&gt;`), then decimal `&#NNN;` entities are decoded.
/// Because `&amp;` runs first, inputs such as `&amp;lt;` and `&amp;#65;` are
/// decoded twice, exactly like the original.
pub fn unescape_html(value: &str) -> String {
    let named = value
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#039;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">");
    NUMERIC_ENTITY_RE
        .replace_all(&named, |captures: &regex::Captures<'_>| {
            decode_numeric_entity(&captures[1], &captures[0])
        })
        .into_owned()
}

/// First btih magnet on a fetched topic page, verbatim (HTML entities are not
/// decoded). Mirrors the regex from `fetchTopicMagnet`; the network fetch and
/// top-N selection stay in Kotlin.
pub fn extract_magnet(page: &str) -> Option<String> {
    MAGNET_RE.find(page).map(|found| found.as_str().to_string())
}

/// JSON array of camelCase [`TorrentLink`] objects. Never null: invalid or
/// empty HTML yields `"[]"`. Intended for the C ABI / desktop bridge.
pub fn tracker_json(html: &str, base_url: &str) -> String {
    serde_json::to_string(&parse_tracker_page(html, base_url)).unwrap_or_else(|_| "[]".to_string())
}

/// Convenience alias for [`parse_username`] used by string-in/string-out
/// bridges (`null` for a guest page).
pub fn username_from_html(html: &str) -> Option<String> {
    parse_username(html)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    const BASE: &str = "https://rutracker.org";

    const TRACKER_PAGE: &str = r#"<table id="tor-tbl"><tbody>
        <tr class="hl-tr">
          <td class="row1"><a class="tLink" href="viewtopic.php?t=111">Матрица / The Matrix (1999) [1080p, HEVC]</a></td>
          <td class="row1"><a href="dl.php?t=111">2.45&nbsp;GB</a></td>
          <td class="row1"><b class="seedmed">123</b></td>
          <td class="row1"><b class="leechmed">4</b></td>
        </tr>
        <tr class="hl-tr">
          <td class="row1"><a class="tLink" href="./viewtopic.php?t=222"><span>Интерстеллар</span> (2014) 720p</a></td>
          <td class="row1"><a href="./dl.php?t=222">1.4 GB</a></td>
          <td class="row1 seedmed"><span class="seedmed">7</span></td>
          <td class="row1"><span class="leechmed">0</span></td>
        </tr>
        <tr class="hl-tr">
          <td class="row1">битая строка без ссылки</td>
        </tr>
        </tbody></table>"#;

    /// Compact, realistic search-result row.
    fn tracker_row(id: usize, title: &str, size: &str, seeds: i32, leech: i32) -> String {
        format!(
            concat!(
                r#"<tr class="hl-tr">"#,
                r#"<td><a class="tLink" href="viewtopic.php?t={id}">{title}</a></td>"#,
                r#"<td><a href="dl.php?t={id}">{size}</a></td>"#,
                r#"<td><b class="seedmed">{seeds}</b></td>"#,
                r#"<td><b class="leechmed">{leech}</b></td>"#,
                r#"</tr>"#,
            ),
            id = id,
            title = title,
            size = size,
            seeds = seeds,
            leech = leech,
        )
    }

    fn sample_link(magnet: Option<&str>, torrent_url: Option<&str>) -> TorrentLink {
        TorrentLink {
            quality: "1080p".to_string(),
            size: "1 GB".to_string(),
            seeders: 1,
            leechers: 0,
            magnet: magnet.map(str::to_string),
            torrent_url: torrent_url.map(str::to_string),
            label: None,
            hash: None,
            uploaded_at: None,
            source: SOURCE_NAME.to_string(),
            codec: None,
        }
    }

    // --- tracker rows -------------------------------------------------------

    #[test]
    fn parses_tracker_rows_like_kotlin_fixture() {
        let links = parse_tracker_page(TRACKER_PAGE, BASE);

        assert_eq!(links.len(), 2);

        let first = &links[0];
        assert_eq!(first.quality, "1080p");
        assert_eq!(first.size, "2.45 GB");
        assert_eq!(first.seeders, 123);
        assert_eq!(first.leechers, 4);
        assert_eq!(first.magnet, None);
        assert_eq!(
            first.torrent_url.as_deref(),
            Some("https://rutracker.org/forum/dl.php?t=111")
        );
        assert_eq!(first.source, "Rutracker");
        assert_eq!(first.codec.as_deref(), Some("HEVC"));
        assert_eq!(first.hash, None);
        assert_eq!(first.uploaded_at, None);
        assert!(first
            .label
            .as_deref()
            .is_some_and(|label| label.contains("Матрица")));

        let second = &links[1];
        assert_eq!(second.quality, "720p");
        assert_eq!(second.size, "1.4 GB");
        assert_eq!(second.seeders, 7);
        assert_eq!(second.leechers, 0);
        assert_eq!(second.codec, None);
        assert_eq!(
            second.torrent_url.as_deref(),
            Some("https://rutracker.org/forum/dl.php?t=222")
        );
        assert_eq!(
            second.label.as_deref(),
            Some("Интерстеллар (2014) 720p"),
            "tags become spaces and whitespace is collapsed"
        );
    }

    #[test]
    fn builds_absolute_download_url_from_relative_topic_href() {
        let html = tracker_row(7, "Title", "1 GB", 1, 2);
        let links = parse_tracker_page(&html, "https://rutracker.net");

        assert_eq!(
            links[0].torrent_url.as_deref(),
            Some("https://rutracker.net/forum/dl.php?t=7")
        );
    }

    #[test]
    fn trailing_slashes_in_base_url_are_removed() {
        let html = tracker_row(7, "Title", "1 GB", 1, 2);
        let links = parse_tracker_page(&html, "https://rutracker.net///");

        assert_eq!(
            links[0].torrent_url.as_deref(),
            Some("https://rutracker.net/forum/dl.php?t=7")
        );
    }

    #[test]
    fn accepts_dot_slash_topic_and_download_hrefs() {
        let html = r#"<tr class="hl-tr">
            <td><a class="tLink" href="./viewtopic.php?t=5&amp;start=50">Title</a></td>
            <td><a href="./dl.php?t=5">10 MB</a></td>
        </tr>"#;
        let links = parse_tracker_page(html, BASE);

        assert_eq!(links.len(), 1);
        assert_eq!(links[0].size, "10 MB");
        assert_eq!(
            links[0].torrent_url.as_deref(),
            Some("https://rutracker.org/forum/dl.php?t=5")
        );
    }

    #[test]
    fn absolute_topic_href_is_ignored_like_kotlin() {
        // Kotlin's topic regex only accepts `viewtopic.php?...` or
        // `./viewtopic.php?...`; keep the strict behavior instead of guessing
        // at a foreign host.
        let html = r#"<tr class="hl-tr">
            <td><a class="tLink" href="https://rutracker.org/forum/viewtopic.php?t=42">Title</a></td>
            <td><a href="dl.php?t=42">1 GB</a></td>
        </tr>"#;

        assert!(parse_tracker_page(html, BASE).is_empty());
    }

    #[test]
    fn deduplicates_by_download_url_keeping_first_and_order() {
        let mut html = String::new();
        html.push_str(&tracker_row(9, "First topic", "1 GB", 10, 1));
        html.push_str(&tracker_row(3, "Second topic", "2 GB", 20, 2));
        html.push_str(&tracker_row(9, "Duplicate topic", "3 GB", 30, 3));
        html.push_str(&tracker_row(5, "Third topic", "4 GB", 40, 4));

        let links = parse_tracker_page(&html, BASE);
        let ids: Vec<&str> = links
            .iter()
            .map(|link| link.torrent_url.as_deref().unwrap_or_default())
            .collect();

        assert_eq!(
            ids,
            vec![
                "https://rutracker.org/forum/dl.php?t=9",
                "https://rutracker.org/forum/dl.php?t=3",
                "https://rutracker.org/forum/dl.php?t=5",
            ]
        );
        assert_eq!(links[0].size, "1 GB", "first duplicate wins");
        assert!(links[0]
            .label
            .as_deref()
            .unwrap_or_default()
            .contains("First"));
    }

    #[test]
    fn limits_to_the_first_thirty_rows() {
        let mut html = String::new();
        for id in 1..=35 {
            html.push_str(&tracker_row(id, "Release", "1 GB", id as i32, 0));
        }

        let links = parse_tracker_page(&html, BASE);

        assert_eq!(links.len(), 30);
        assert_eq!(
            links.last().and_then(|link| link.torrent_url.as_deref()),
            Some("https://rutracker.org/forum/dl.php?t=30")
        );
    }

    // --- size / counters ----------------------------------------------------

    #[test]
    fn decodes_nbsp_and_nbsp_entities_in_size() {
        let html = concat!(
            r#"<tr class="hl-tr"><td><a class="tLink" href="viewtopic.php?t=1">A</a></td>"#,
            r#"<td><a href="dl.php?t=1">2.45&nbsp;GB &amp; more</a></td></tr>"#,
            r#"<tr class="hl-tr"><td><a class="tLink" href="viewtopic.php?t=2">B</a></td>"#,
            r#"<td><a href="dl.php?t=2">1&#160;TB</a></td></tr>"#,
        );
        let links = parse_tracker_page(html, BASE);

        // `&amp;` is intentionally not decoded for the size cell.
        assert_eq!(links[0].size, "2.45 GB &amp; more");
        // Numeric entity is also left for the size cell (Kotlin only replaces
        // literal `&nbsp;` and U+00A0).
        assert_eq!(links[1].size, "1&#160;TB");
    }

    #[test]
    fn blank_or_missing_size_falls_back_to_question_mark() {
        let html = concat!(
            r#"<tr class="hl-tr"><td><a class="tLink" href="viewtopic.php?t=1">A</a></td>"#,
            r#"<td><a href="dl.php?t=1">   </a></td></tr>"#,
            r#"<tr class="hl-tr"><td><a class="tLink" href="viewtopic.php?t=2">B</a></td></tr>"#,
        );
        let links = parse_tracker_page(html, BASE);

        assert_eq!(links[0].size, "?");
        assert_eq!(links[1].size, "?");
    }

    #[test]
    fn parses_seeders_and_leechers_from_nested_markup() {
        let html = r#"<tr class="hl-tr">
            <td><a class="tLink" href="viewtopic.php?t=1">Title</a></td>
            <td class="row1 seedmed"><span class="seedmed">1 234</span></td>
            <td><span class="leechmed">
                56
            </span></td>
        </tr>"#;
        let links = parse_tracker_page(html, BASE);

        assert_eq!(links[0].seeders, 1234, "non-digits are filtered out");
        assert_eq!(links[0].leechers, 56);
    }

    #[test]
    fn missing_counters_default_to_zero() {
        let html = r#"<tr class="hl-tr">
            <td><a class="tLink" href="viewtopic.php?t=1">Title</a></td>
            <td><a href="dl.php?t=1">1 GB</a></td>
        </tr>"#;
        let links = parse_tracker_page(html, BASE);

        assert_eq!(links[0].seeders, 0);
        assert_eq!(links[0].leechers, 0);
    }

    // --- titles / quality ---------------------------------------------------

    #[test]
    fn title_cleans_tags_entities_and_whitespace() {
        let html = r#"<tr class="hl-tr">
            <td><a class="tLink" href="viewtopic.php?t=1">  Матрица&nbsp;&amp;&nbsp;Ко
                <span>1080p</span>  </a></td>
            <td><a href="dl.php?t=1">1 GB</a></td>
        </tr>"#;
        let links = parse_tracker_page(html, BASE);

        assert_eq!(
            links[0].label.as_deref(),
            Some("Матрица & Ко 1080p"),
            "tag stripping precedes entity decoding, then whitespace collapses"
        );
        assert_eq!(links[0].quality, "1080p");
    }

    #[test]
    fn detects_4k_quality_and_hevc_codec() {
        let html = [
            tracker_row(1, "Movie 2160p HDR", "1 GB", 1, 0),
            tracker_row(2, "Movie 4K Remux", "1 GB", 1, 0),
            tracker_row(3, "Movie 4k lowercase", "1 GB", 1, 0),
        ]
        .concat();
        let links = parse_tracker_page(&html, BASE);

        assert_eq!(links[0].quality, "4K UHD");
        assert_eq!(links[1].quality, "4K UHD");
        // Kotlin's bare `4K` check is case-sensitive, so `4k` falls through to
        // the 35-character title prefix.
        assert_eq!(links[2].quality, "Movie 4k lowercase");
    }

    #[test]
    fn quality_ladder_detects_1080_720_and_480() {
        let html = [
            tracker_row(1, "Movie 1080p", "1 GB", 1, 0),
            tracker_row(2, "Movie 720p", "1 GB", 1, 0),
            tracker_row(3, "Movie 480p", "1 GB", 1, 0),
        ]
        .concat();
        let links = parse_tracker_page(&html, BASE);

        assert_eq!(links[0].quality, "1080p");
        assert_eq!(links[1].quality, "720p");
        assert_eq!(links[2].quality, "480p");
    }

    #[test]
    fn quality_falls_back_to_first_35_characters() {
        let title = "A".repeat(40);
        let html = tracker_row(1, &title, "1 GB", 1, 0);
        let links = parse_tracker_page(&html, BASE);

        assert_eq!(links[0].quality, "A".repeat(35));
    }

    #[test]
    fn label_is_truncated_to_200_characters() {
        let title = "B".repeat(250);
        let html = tracker_row(1, &title, "1 GB", 1, 0);
        let links = parse_tracker_page(&html, BASE);

        assert_eq!(links[0].label.as_deref().map(str::len), Some(200));
    }

    #[test]
    fn hevc_marker_is_case_insensitive() {
        let html = [
            tracker_row(1, "Release HEVC", "1 GB", 1, 0),
            tracker_row(2, "Release x265", "1 GB", 1, 0),
            tracker_row(3, "Release H.265", "1 GB", 1, 0),
            tracker_row(4, "Release h265", "1 GB", 1, 0),
            tracker_row(5, "Release AV1", "1 GB", 1, 0),
        ]
        .concat();
        let links = parse_tracker_page(&html, BASE);

        assert_eq!(links[0].codec.as_deref(), Some("HEVC"));
        assert_eq!(links[1].codec.as_deref(), Some("HEVC"));
        assert_eq!(links[2].codec.as_deref(), Some("HEVC"));
        assert_eq!(links[3].codec.as_deref(), Some("HEVC"));
        assert_eq!(links[4].codec, None);
    }

    // --- unescape_html ------------------------------------------------------

    #[test]
    fn unescape_html_matches_kotlin_order_and_double_decodes() {
        assert_eq!(unescape_html("&nbsp;&amp;&quot;&#039;&lt;&gt;"), " &\"'<>");
        // `&amp;` runs before `&lt;` / the numeric pass, so these decode twice.
        assert_eq!(unescape_html("&amp;lt;"), "<");
        assert_eq!(unescape_html("&amp;#65;"), "A");
    }

    #[test]
    fn unescape_html_decodes_numeric_entities() {
        assert_eq!(unescape_html("Т&#1105;тя"), "Тётя");
        assert_eq!(
            unescape_html("&#1052;&#1072;&#1090;&#1088;&#1080;&#1094;&#1072;"),
            "Матрица"
        );
        assert_eq!(unescape_html("&#039;"), "'");
    }

    #[test]
    fn unescape_html_keeps_unknown_and_out_of_range_entities() {
        assert_eq!(unescape_html("&#x27;"), "&#x27;");
        assert_eq!(unescape_html("&apos;"), "&apos;");
        assert_eq!(unescape_html("&AMP;"), "&AMP;");
        assert_eq!(unescape_html("&#99999999999;"), "&#99999999999;");
        // Lone surrogates cannot exist in a Rust String; leave the entity.
        assert_eq!(unescape_html("&#55357;"), "&#55357;");
    }

    #[test]
    fn unescape_html_is_utf8_safe_for_mixed_text() {
        assert_eq!(
            unescape_html("Кино &amp; сериалы &quot;2024&quot; — 4K"),
            "Кино & сериалы \"2024\" — 4K"
        );
        assert_eq!(unescape_html(""), "");
    }

    // --- login page ---------------------------------------------------------

    #[test]
    fn detects_login_page() {
        let form = r#"<form action="login.php" method="post">
            <input type="text" name="login_username" />
            <input type="password" name="login_password" />
        </form>"#;

        assert!(is_login_page(form));
        assert!(!is_login_page(TRACKER_PAGE));
        assert!(!is_login_page(""));
    }

    #[test]
    fn login_markers_require_exact_double_quoted_attribute_names() {
        assert!(is_login_page(r#"<input name="login_password">"#));
        assert!(!is_login_page(r#"<input name='login_username'>"#));
        assert!(!is_login_page(r#"<input name=login_username>"#));
    }

    // --- username -----------------------------------------------------------

    #[test]
    fn parses_username_from_profile_link() {
        let html = r#"<div class="topmenu"><a href="profile.php?mode=viewprofile&u=123">Кинолюбитель</a></div>"#;

        assert_eq!(parse_username(html).as_deref(), Some("Кинолюбитель"));
    }

    #[test]
    fn username_unescapes_entities_and_collapses_whitespace() {
        let html = r#"<a href="profile.php?mode=viewprofile&amp;u=9">
              Tom &amp; Jerry
            </a>"#;

        assert_eq!(parse_username(html).as_deref(), Some("Tom & Jerry"));
    }

    #[test]
    fn parses_username_after_login_phrase_in_any_case() {
        assert_eq!(
            parse_username(r#"Вы зашли как: <a href="/u/7">User_42</a>"#).as_deref(),
            Some("User_42")
        );
        assert_eq!(
            parse_username(r#"logged IN as <a href="/u/8">Nick</a>"#).as_deref(),
            Some("Nick")
        );
    }

    #[test]
    fn username_skips_blank_profile_link() {
        let html = concat!(
            r#"<a href="profile.php?mode=viewprofile&u=1">   </a>"#,
            r#"<a href="profile.php?mode=viewprofile&u=2">Real</a>"#,
        );

        assert_eq!(parse_username(html).as_deref(), Some("Real"));
    }

    #[test]
    fn username_returns_none_on_guest_pages() {
        assert_eq!(parse_username(TRACKER_PAGE), None);
        assert_eq!(parse_username(""), None);
        assert_eq!(parse_username(r#"<a href="/login.php">Вход</a>"#), None);
    }

    #[test]
    fn username_from_html_wraps_parse_username() {
        let html = r#"<a href="profile.php?mode=viewprofile&u=1">Nick</a>"#;

        assert_eq!(username_from_html(html).as_deref(), Some("Nick"));
        assert_eq!(username_from_html("<html></html>"), None);
    }

    // --- magnets / links ----------------------------------------------------

    #[test]
    fn extract_magnet_returns_first_match_and_stops_at_quotes() {
        let page = concat!(
            r#"<a href="magnet:?xt=urn:btih:ABCDEF0123456789ABCDEF0123456789&amp;dn=Movie&amp;tr=x">A</a>"#,
            r#"<a href="magnet:?xt=urn:btih:ZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZ">B</a>"#,
        );

        assert_eq!(
            extract_magnet(page).as_deref(),
            Some("magnet:?xt=urn:btih:ABCDEF0123456789ABCDEF0123456789&amp;dn=Movie&amp;tr=x")
        );
    }

    #[test]
    fn extract_magnet_accepts_single_quoted_attributes() {
        // A real v1 info hash is 40 hex chars; the pattern's mandatory part is
        // the first 32, the tail consumes the rest.
        let page =
            r#"<a href='magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=X'>X</a>"#;

        assert_eq!(
            extract_magnet(page).as_deref(),
            Some("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=X")
        );
    }

    #[test]
    fn extract_magnet_requires_a_full_32_character_btih() {
        assert_eq!(
            extract_magnet("magnet:?xt=urn:btih:ABCDEF0123456789ABCDEF012345678"),
            None
        );
        assert_eq!(extract_magnet("<html>no magnet</html>"), None);
        assert_eq!(extract_magnet(""), None);
    }

    #[test]
    fn primary_uri_prefers_magnet_and_secondary_keeps_torrent() {
        let both = sample_link(
            Some("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef"),
            Some("https://rutracker.org/forum/dl.php?t=1"),
        );
        assert_eq!(
            both.primary_uri(),
            Some("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef")
        );
        assert_eq!(
            both.secondary_uri(),
            Some("https://rutracker.org/forum/dl.php?t=1")
        );

        let torrent_only = sample_link(None, Some("https://rutracker.org/forum/dl.php?t=1"));
        assert_eq!(
            torrent_only.primary_uri(),
            Some("https://rutracker.org/forum/dl.php?t=1")
        );
        assert_eq!(torrent_only.secondary_uri(), None);

        let empty = sample_link(None, None);
        assert_eq!(empty.primary_uri(), None);
        assert_eq!(empty.secondary_uri(), None);
    }

    // --- JSON / malformed input --------------------------------------------

    #[test]
    fn tracker_json_uses_the_camel_case_contract() {
        let json = tracker_json(TRACKER_PAGE, BASE);
        let value: Value = serde_json::from_str(&json).expect("valid json");
        let rows = value.as_array().expect("array");

        assert_eq!(rows.len(), 2);
        let first = &rows[0];
        assert_eq!(first["quality"], "1080p");
        assert_eq!(first["size"], "2.45 GB");
        assert_eq!(first["seeders"], 123);
        assert_eq!(first["leechers"], 4);
        assert_eq!(first["magnet"], Value::Null);
        assert_eq!(
            first["torrentUrl"],
            "https://rutracker.org/forum/dl.php?t=111"
        );
        assert_eq!(first["source"], "Rutracker");
        assert_eq!(first["codec"], "HEVC");
        assert_eq!(first["hash"], Value::Null);
        assert_eq!(first["uploadedAt"], Value::Null);
        assert!(first.get("torrent_url").is_none());
        assert!(first.get("uploaded_at").is_none());
    }

    #[test]
    fn tracker_json_is_empty_array_for_empty_html() {
        assert_eq!(tracker_json("", BASE), "[]");
        assert_eq!(tracker_json("<html></html>", BASE), "[]");
    }

    #[test]
    fn malformed_html_does_not_panic() {
        let base = ""; // empty base is legal: links become `/forum/dl.php?t=...`
        assert!(parse_tracker_page("", base).is_empty());
        assert!(parse_tracker_page("<html><table></html>", base).is_empty());
        assert!(
            parse_tracker_page(r#"<tr class="hl-tr"><td>no topic anchor</td></tr>"#, base)
                .is_empty()
        );
        assert!(parse_tracker_page(
            r#"<tr class="hl-tr"><a class="tLink" href="viewtopic.php?t=1">Unclosed"#,
            base
        )
        .is_empty());
        assert!(parse_tracker_page(
            r#"<a class="tLink" href="viewtopic.php?t=1">Outside a row</a>"#,
            base
        )
        .is_empty());
        assert!(
            parse_tracker_page(r#"<tr class="hl-tr"></tr><tr class="hl-tr"></tr>"#, base)
                .is_empty()
        );
    }

    #[test]
    fn empty_html_is_not_a_login_page() {
        assert!(!is_login_page(""));
        assert!(!is_login_page("<html><body></body></html>"));
    }
}

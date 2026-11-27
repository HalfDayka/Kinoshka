#![allow(dead_code)]

//! Pure AniStar catalogue parsers.
//!
//! Mirrors the deterministic half of
//! `AniStarResolver.parsePlaylistPage` / `parseFileArray` / `extractTorrents`.
//! HTTP, mirror probing (`refreshBase`), caching and coroutines stay in Kotlin;
//! this module owns only the string/HTML/JS parsing so desktop, Android and
//! tests share one implementation.
//!
//! AniStar articles embed a player page whose script carries
//! `var playlst=[{title:"Серия N", media_id:"…", files:[…], files_mp4:[…]}]`.
//! Progressive MP4 renditions (`files_mp4`) are preferred over HLS (`files`);
//! the legacy `videoas.php` player instead stores a single
//! `file:"/test/player2/playlist_hls.php?360=…"` wrapper, of which only the
//! still-live static `360` rendition is decoded.
//!
//! ## Contract notes
//!
//! * [`parse_playlist_page`] returns `None` when the body has no `playlst`
//!   marker or no episode object at all; it returns `Some(vec![])` when
//!   episode objects exist but every one of them is unplayable. This is the
//!   exact Kotlin null-vs-empty split (callers treat both as "no result", but
//!   tests pin the distinction).
//! * [`episodes_json`] serializes only `label`, `url`, `quality` — the derived
//!   best variant — even though [`Episode`] also keeps the Kotlin `number` and
//!   ordered `qualities` ladder for callers that need the full menu.
//! * [`Torrent::quality`] exists for the provider-neutral UI model, but
//!   AniStar's extraction has no quality field, so it is always `None`.
//!
//! Regexes spell out Java's default `\s` class (`[ \t\n\x0B\x0C\r]`) and
//! ASCII digits (`[0-9]`) to stay byte-for-byte compatible with Kotlin/JVM
//! `Regex`, whose `\s`/`\d` are ASCII-only unless explicitly widened.

use indexmap::IndexMap;
use once_cell::sync::Lazy;
use regex::Regex;
use serde::Serialize;

// --- fixed regexes ----------------------------------------------------------

/// Start of one `playlst` episode object. The split key is `title` + `media_id`
/// (inner file objects have no `media_id`), so chunks never cut a file array.
static PLAYLIST_START_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(concat!(
        r##"\{[ \t\n\x0B\x0C\r]*title:"([^"]+)"[ \t\n\x0B\x0C\r]*,"##,
        r##"[ \t\n\x0B\x0C\r]*media_id:""##,
    ))
    .expect("valid anistar playlist start regex")
});

/// One `{title:"…", file:"…"}` entry inside a `files` / `files_mp4` array.
static FILE_ENTRY_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(concat!(
        r##"\{[ \t\n\x0B\x0C\r]*title:[ \t\n\x0B\x0C\r]*"([^"]*)""##,
        r##"[ \t\n\x0B\x0C\r]*,[ \t\n\x0B\x0C\r]*file:"##,
        r##"[ \t\n\x0B\x0C\r]*"([^"]+)""##,
    ))
    .expect("valid anistar file entry regex")
});

/// Legacy player: the first plain `file:"…"` scalar in the chunk.
static RAW_FILE_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r##"\bfile:"([^"]+)""##).expect("valid anistar raw file regex"));

/// `360=` query parameter of the legacy master-HLS wrapper.
static LEGACY_360_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r#"[?&]360=([^&"]+)"#).expect("valid anistar 360 regex"));

/// First 1–3 digit run in an episode label (Kotlin `\d{1,3}`).
static EPISODE_NUMBER_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"[0-9]{1,3}").expect("valid anistar episode number regex"));

/// Direct `.torrent` links inside an anchor tag.
static TORRENT_HREF_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r##"(?i)<a[^>]+href="([^"]+\.torrent(?:\?[^"]*)?)""##)
        .expect("valid anistar torrent href regex")
});

/// Magnet links anywhere in an `href` attribute.
static MAGNET_HREF_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r##"(?i)href="(magnet:\?[^"]+)""##).expect("valid anistar magnet regex")
});

/// DLE/engine download links; only kept when their anchor text says "torrent".
static ENGINE_DOWNLOAD_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(concat!(
        r##"(?i)<a[^>]+href="((?:https?://[^"]+)?/engine/download\.php\?id=[0-9]+[^"]*)""##,
        r##"[^>]*>([\s\S]{0,120}?)</a>"##,
    ))
    .expect("valid anistar engine download regex")
});

/// Anchor text: everything between the first `>` and the next `</a>`.
static ANCHOR_TEXT_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?s)>(.*?)</a>").expect("valid anistar anchor text regex"));

static TAG_RE: Lazy<Regex> = Lazy::new(|| Regex::new(r"<[^>]+>").expect("valid anistar tag regex"));

/// Java's default `\s+` (ASCII whitespace only).
static WHITESPACE_RUN_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"[ \t\n\x0B\x0C\r]+").expect("valid anistar whitespace regex"));

// --- public models ----------------------------------------------------------

/// One AniStar playlist entry.
///
/// Kotlin's `AniStarEpisode` stores `number`, `label` and an insertion-ordered
/// `qualities` map, deriving `bestQuality`/`bestUrl` from it. All of those are
/// preserved here; `url`/`quality` are the derived best variant and are
/// serialized alongside the ladder so Kotlin can rebuild the exact model.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Episode {
    /// Episode number parsed from the label, or `episodes.len() + 1`.
    pub number: i32,
    pub label: String,
    /// Insertion-ordered ladder (`"1080p" -> url`, `"360p" -> url`, `"Auto"`).
    pub qualities: IndexMap<String, String>,
    /// URL of the best-ranked ladder entry (Kotlin `bestUrl`).
    pub url: String,
    /// Key of the best-ranked ladder entry (Kotlin `bestQuality`).
    pub quality: String,
}

impl Episode {
    /// Highest-ranked quality key. Ties keep the first inserted entry, exactly
    /// like Kotlin's `maxByOrNull` (strict `>` comparison).
    pub fn best_quality(&self) -> Option<&str> {
        best_quality_key(&self.qualities)
    }

    /// URL of [`Episode::best_quality`].
    pub fn best_url(&self) -> Option<&str> {
        self.best_quality()
            .and_then(|quality| self.qualities.get(quality))
            .map(String::as_str)
    }
}

/// One torrent release extracted from an AniStar article's DLE "download"
/// block. Mirrors `AniStarResolver.AniStarTorrent` plus the UI's optional
/// quality slot (AniStar itself does not expose one).
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Torrent {
    pub label: Option<String>,
    pub url: Option<String>,
    pub magnet: Option<String>,
    pub quality: Option<String>,
}

impl Torrent {
    /// Primary URI for an external client: magnet first, page/torrent URL as
    /// fallback (Kotlin `AniStarTorrent.primaryUri`).
    pub fn primary_uri(&self) -> Option<&str> {
        self.magnet.as_deref().or(self.url.as_deref())
    }
}

// --- helpers ----------------------------------------------------------------

/// Builds `name\s*:\s*\[(body)\]`, mirroring Kotlin's unguarded interpolation
/// but escaping the caller-supplied name so untrusted input can never produce
/// an invalid/expensive pattern.
fn file_array_re(array_name: &str) -> Option<Regex> {
    let pattern = format!(
        r##"{name}[ \t\n\x0B\x0C\r]*:[ \t\n\x0B\x0C\r]*\[([\s\S]*?)\]"##,
        name = regex::escape(array_name)
    );
    Regex::new(&pattern).ok()
}

/// Kotlin `qualityRank`: `substringBefore("p")` when it is at most four chars,
/// parsed as a signed decimal; everything else ranks `0`.
pub fn quality_rank_of(quality: &str) -> i32 {
    let head = quality.split_once('p').map_or(quality, |(head, _)| head);
    if head.chars().count() <= 4 {
        head.parse::<i32>().unwrap_or(0)
    } else {
        0
    }
}

/// First maximum in insertion order (Kotlin `maxByOrNull` keeps ties stable).
fn best_quality_key(qualities: &IndexMap<String, String>) -> Option<&str> {
    let mut best: Option<(&str, i32)> = None;
    for quality in qualities.keys() {
        let rank = quality_rank_of(quality);
        if best.is_none_or(|(_, best_rank)| rank > best_rank) {
            best = Some((quality.as_str(), rank));
        }
    }
    best.map(|(quality, _)| quality)
}

/// Form-urlencoded decoding equivalent to `java.net.URLDecoder.decode(s, "UTF-8")`:
/// `+` becomes a space, `%XX` bytes are decoded, malformed escapes yield `None`
/// (the Kotlin `runCatching { … }.getOrNull()`), invalid UTF-8 is replaced.
fn decode_url_component(raw: &str) -> Option<String> {
    let bytes = raw.as_bytes();
    let mut decoded = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        match bytes[index] {
            b'+' => {
                decoded.push(b' ');
                index += 1;
            }
            b'%' => {
                let high = char::from(*bytes.get(index + 1)?).to_digit(16)?;
                let low = char::from(*bytes.get(index + 2)?).to_digit(16)?;
                decoded.push((high * 16 + low) as u8);
                index += 3;
            }
            byte => {
                decoded.push(byte);
                index += 1;
            }
        }
    }
    Some(String::from_utf8_lossy(&decoded).into_owned())
}

/// Normalizes a `files` entry title: trim, drop one trailing `"p"`, then append
/// `p` again; a blank title becomes `"Auto"`.
fn normalize_quality(title: &str) -> String {
    let trimmed = title.trim();
    let stem = trimmed.strip_suffix('p').unwrap_or(trimmed);
    if stem.is_empty() {
        "Auto".to_string()
    } else {
        format!("{stem}p")
    }
}

/// `<[^>]+>` → space, ASCII whitespace runs → one space, then trim.
/// `None` when nothing visible remains (Kotlin's `takeIf { it.isNotEmpty() }`).
fn clean_torrent_label(label: &str) -> Option<String> {
    let without_tags = TAG_RE.replace_all(label, " ");
    let collapsed = WHITESPACE_RUN_RE.replace_all(&without_tags, " ");
    let trimmed = collapsed.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_string())
}

/// Kotlin `url.substringAfterLast('/').substringBefore(".torrent")`; an empty
/// filename is kept as an empty label (matching `?.` chain semantics).
fn torrent_label_from_url(url: &str) -> String {
    let filename = url.rsplit('/').next().unwrap_or(url);
    filename
        .split_once(".torrent")
        .map_or(filename, |(before, _)| before)
        .to_string()
}

fn add_torrent(
    results: &mut IndexMap<String, Torrent>,
    label: Option<String>,
    url: Option<String>,
    magnet: Option<String>,
) {
    let Some(key) = url.clone().or_else(|| magnet.clone()) else {
        return;
    };
    let clean_label = label.as_deref().and_then(clean_torrent_label);
    let final_label = clean_label
        .or_else(|| url.as_deref().map(torrent_label_from_url))
        .unwrap_or_else(|| "Торрент".to_string());
    results.entry(key).or_insert(Torrent {
        label: Some(final_label),
        url,
        magnet,
        quality: None,
    });
}

// --- playlist parsing -------------------------------------------------------

/// Extracts one named JS file array (`files` or `files_mp4`) from an episode
/// chunk as `(quality, url)` pairs, preserving source order and duplicates.
pub fn parse_file_array(chunk: &str, array_name: &str) -> Vec<(String, String)> {
    let Some(regex) = file_array_re(array_name) else {
        return Vec::new();
    };
    let Some(captures) = regex.captures(chunk) else {
        return Vec::new();
    };
    let Some(array_body) = captures.get(1) else {
        return Vec::new();
    };
    FILE_ENTRY_RE
        .captures_iter(array_body.as_str())
        .filter_map(|entry| {
            let title = entry.get(1)?.as_str();
            let file = entry.get(2)?.as_str().trim();
            Some((normalize_quality(title), file.to_string()))
        })
        .collect()
}

/// Legacy `file:"/test/player2/playlist_hls.php?360=…"` fallback. Returns the
/// quality key and URL, or `None` when the scalar is not playable.
fn legacy_quality_url(raw: &str, base: &str) -> Option<(String, String)> {
    let decoded_360 = LEGACY_360_RE
        .captures(raw)
        .and_then(|captures| captures.get(1))
        .and_then(|value| decode_url_component(value.as_str()));
    if let Some(decoded) = decoded_360.filter(|value| value.starts_with("http")) {
        return Some(("360p".to_string(), decoded));
    }
    if raw.starts_with("http") {
        return Some(("Auto".to_string(), raw.to_string()));
    }
    if raw.starts_with('/') {
        return Some(("Auto".to_string(), format!("{base}{raw}")));
    }
    None
}

/// Parses a player page's `var playlst=[…]` into episodes.
///
/// Returns `None` when `body` has no `playlst` marker or no episode object;
/// returns `Some(vec![])` when episode objects exist but every one is
/// unplayable. MP4 renditions win over HLS for the same quality key.
pub fn parse_playlist_page(body: &str, base: &str) -> Option<Vec<Episode>> {
    if !body.contains("playlst") {
        return None;
    }
    let starts: Vec<(usize, String)> = PLAYLIST_START_RE
        .captures_iter(body)
        .filter_map(|captures| {
            let start = captures.get(0)?.start();
            let title = captures.get(1)?.as_str().to_string();
            Some((start, title))
        })
        .collect();
    if starts.is_empty() {
        return None;
    }

    let mut episodes: Vec<Episode> = Vec::new();
    for (index, (start, raw_label)) in starts.iter().enumerate() {
        let end = starts
            .get(index + 1)
            .map_or(body.len(), |(next_start, _)| *next_start);
        let Some(chunk) = body.get(*start..end) else {
            continue;
        };

        let mut qualities: IndexMap<String, String> = IndexMap::new();
        for (quality, url) in parse_file_array(chunk, "files_mp4") {
            if url.starts_with("http") {
                qualities.entry(quality).or_insert(url);
            }
        }
        for (quality, url) in parse_file_array(chunk, "files") {
            if url.starts_with("http") {
                qualities.entry(quality).or_insert(url);
            }
        }

        if qualities.is_empty() {
            let Some(raw) = RAW_FILE_RE
                .captures(chunk)
                .and_then(|captures| captures.get(1))
                .map(|value| value.as_str().trim())
            else {
                continue;
            };
            let Some((quality, url)) = legacy_quality_url(raw, base) else {
                continue;
            };
            qualities.insert(quality, url);
        }

        let label = raw_label.trim().to_string();
        let number = EPISODE_NUMBER_RE
            .find(&label)
            .and_then(|matched| matched.as_str().parse::<i32>().ok())
            .unwrap_or((episodes.len() + 1) as i32);
        let Some(best_quality) = best_quality_key(&qualities) else {
            continue;
        };
        let quality = best_quality.to_string();
        let Some(url) = qualities.get(&quality).cloned() else {
            continue;
        };
        episodes.push(Episode {
            number,
            label,
            qualities,
            url,
            quality,
        });
    }
    Some(episodes)
}

// --- torrent parsing --------------------------------------------------------

/// Text between the first `>` at/after `anchor_start` and the next `</a>`.
///
/// Kotlin limits the scan to 600 UTF-16 units. This port counts the same units
/// but never slices through a scalar value, so it stays UTF-8 safe. Returns
/// `None` for an out-of-range/non-boundary start or a missing closing tag.
pub fn anchor_text(body: &str, anchor_start: usize) -> Option<String> {
    let rest = body.get(anchor_start..)?;
    let mut units = 0usize;
    let mut end = rest.len();
    for (index, character) in rest.char_indices() {
        if units + character.len_utf16() > 600 {
            end = index;
            break;
        }
        units += character.len_utf16();
    }
    ANCHOR_TEXT_RE
        .captures(&rest[..end])
        .and_then(|captures| captures.get(1))
        .map(|value| value.as_str().to_string())
}

/// Extracts torrent links from an AniStar article body: direct `.torrent`
/// anchors first, then magnets, then DLE `/engine/download.php` links whose
/// text mentions a torrent. Results are deduplicated by URL (magnet for magnet
/// entries), keeping the first label/entry; this is the Kotlin `linkedMapOf`
/// order exactly.
pub fn extract_torrents(article_body: &str, base: &str) -> Vec<Torrent> {
    let mut results: IndexMap<String, Torrent> = IndexMap::new();

    for captures in TORRENT_HREF_RE.captures_iter(article_body) {
        let Some(href) = captures.get(1).map(|value| value.as_str()) else {
            continue;
        };
        let label = captures
            .get(0)
            .and_then(|whole| anchor_text(article_body, whole.start()));
        let url = if href.starts_with("//") {
            format!("https:{href}")
        } else if href.starts_with('/') {
            format!("{base}{href}")
        } else {
            href.to_string()
        };
        add_torrent(&mut results, label, Some(url), None);
    }

    for captures in MAGNET_HREF_RE.captures_iter(article_body) {
        let Some(magnet) = captures.get(1).map(|value| value.as_str()) else {
            continue;
        };
        let label = captures
            .get(0)
            .and_then(|whole| anchor_text(article_body, whole.start()));
        add_torrent(&mut results, label, None, Some(magnet.to_string()));
    }

    for captures in ENGINE_DOWNLOAD_RE.captures_iter(article_body) {
        let Some(text) = captures.get(2).map(|value| value.as_str()) else {
            continue;
        };
        // DLE download links also serve screenshots/archives: keep only
        // anchors that explicitly say "torrent" (case-insensitive, Unicode).
        let lowered = text.to_lowercase();
        if !lowered.contains("торрент") && !lowered.contains("torrent") {
            continue;
        }
        let Some(href) = captures.get(1).map(|value| value.as_str()) else {
            continue;
        };
        let url = if href.starts_with('/') {
            format!("{base}{href}")
        } else {
            href.to_string()
        };
        add_torrent(&mut results, Some(text.to_string()), Some(url), None);
    }

    results.into_values().collect()
}

// --- JSON contracts ---------------------------------------------------------

/// `Some(JSON array)` of `{number, label, qualities, url, quality}` for a
/// player page; `None` preserves [`parse_playlist_page`]'s null semantics.
pub fn episodes_json(body: &str, base: &str) -> Option<String> {
    let episodes = parse_playlist_page(body, base)?;
    serde_json::to_string(&episodes).ok()
}

/// JSON array of `{label, url, magnet, quality}`; never null, `"[]"` when the
/// article has no torrent block.
pub fn torrents_json(article_body: &str, base: &str) -> String {
    serde_json::to_string(&extract_torrents(article_body, base))
        .unwrap_or_else(|_| "[]".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    const BASE: &str = "https://v31.astar.bz";

    const PLAYER_PAGE: &str = r#"<html><body><script>
var playlst=[
 {title:"Серия 1",media_id:"101",
  files:[{title:"360",file:"https://sf2.an-media.org/hls/1/360.m3u8"}],
  files_mp4:[{title:"720",file:"https://sfhd.an-media.org/mp4/1/720.mp4"},
             {title:"1080",file:"https://sfhd.an-media.org/mp4/1/1080.mp4"}]},
 {title:"Серия 2",media_id:"102",
  files:[{title:"360",file:"https://sf2.an-media.org/hls/2/360.m3u8"}]}
];
</script></body></html>"#;

    fn episode_with_empty_files(title: &str, media_id: &str) -> String {
        format!(r#"{{title:"{title}",media_id:"{media_id}",files:[],files_mp4:[]}}"#)
    }

    #[test]
    fn playlist_parses_mp4_preferred_and_hls_fallback() {
        let episodes = parse_playlist_page(PLAYER_PAGE, BASE).expect("player page parses");
        assert_eq!(episodes.len(), 2);

        let first = &episodes[0];
        assert_eq!(first.number, 1);
        assert_eq!(first.label, "Серия 1");
        assert_eq!(first.quality, "1080p");
        assert_eq!(first.url, "https://sfhd.an-media.org/mp4/1/1080.mp4");
        assert_eq!(
            first
                .qualities
                .keys()
                .map(String::as_str)
                .collect::<Vec<_>>(),
            vec!["720p", "1080p", "360p"]
        );
        assert_eq!(first.best_quality(), Some("1080p"));
        assert_eq!(
            first.best_url(),
            Some("https://sfhd.an-media.org/mp4/1/1080.mp4")
        );

        let second = &episodes[1];
        assert_eq!(second.number, 2);
        assert_eq!(second.quality, "360p");
        assert_eq!(second.url, "https://sf2.an-media.org/hls/2/360.m3u8");
        assert_eq!(
            second
                .qualities
                .keys()
                .map(String::as_str)
                .collect::<Vec<_>>(),
            vec!["360p"]
        );
    }

    #[test]
    fn playlist_returns_none_without_playlst_marker() {
        let body = format!(
            r#"<script>var list=[{}];</script>"#,
            episode_with_empty_files("Серия 1", "1")
        );
        assert!(parse_playlist_page(&body, BASE).is_none());
    }

    #[test]
    fn playlist_returns_none_when_no_episode_object_starts() {
        // The marker exists, but `playlst` is empty / JSON-quoted: Kotlin's
        // `starts.isEmpty()` branch is null, not an empty list.
        assert!(parse_playlist_page("var playlst=[]; // playlst", BASE).is_none());
        assert!(
            parse_playlist_page(r#"var playlst=[{"title":"Серия 1","media_id":"1"}];"#, BASE)
                .is_none()
        );
        // Kotlin requires the opening quote after `media_id:`, not just the key.
        assert!(parse_playlist_page(
            concat!(
                r#"var playlst=[{title:"Серия 1",media_id:1,"#,
                r#"files:[{title:"360",file:"https://a/1.m3u8"}]}];"#
            ),
            BASE
        )
        .is_none());
    }

    #[test]
    fn playlist_returns_empty_vec_when_entries_are_unplayable() {
        let body = format!(
            "var playlst=[{}];",
            episode_with_empty_files("Серия 1", "1")
        );
        assert_eq!(parse_playlist_page(&body, BASE), Some(Vec::new()));
    }

    #[test]
    fn playlist_skips_unplayable_entries_and_numbers_by_success_count() {
        let body = concat!(
            r#"var playlst=["#,
            r#"{title:"Без файлов",media_id:"1",files:[],files_mp4:[]},"#,
            r#"{title:"Спешл",media_id:"2",files:[{title:"360",file:"https://a/1.m3u8"}]},"#,
            r#"{title:"Бонус",media_id:"3",files:[{title:"360",file:"ftp://a/2.m3u8"}]},"#,
            r#"{title:"Серия 7",media_id:"4",files:[{title:"360",file:"https://a/3.m3u8"}]}"#,
            r#"];"#
        );
        let episodes = parse_playlist_page(body, BASE).expect("mixed page");
        assert_eq!(episodes.len(), 2);
        assert_eq!(episodes[0].label, "Спешл");
        // No digits -> episodes.len() + 1, because the first entry was skipped.
        assert_eq!(episodes[0].number, 1);
        assert_eq!(episodes[0].url, "https://a/1.m3u8");
        assert_eq!(episodes[1].label, "Серия 7");
        assert_eq!(episodes[1].number, 7);
    }

    #[test]
    fn playlist_trims_label_and_uses_first_three_digits() {
        let body = concat!(
            r#"var playlst=["#,
            r#"{title:"  Серия 1234  ",media_id:"1",files:[{title:" 720p ",file:"https://a/1.m3u8"}]}"#,
            r#"];"#
        );
        let episodes = parse_playlist_page(body, BASE).expect("page");
        assert_eq!(episodes.len(), 1);
        assert_eq!(episodes[0].label, "Серия 1234");
        assert_eq!(episodes[0].number, 123);
        assert_eq!(episodes[0].quality, "720p");
    }

    #[test]
    fn playlist_decodes_legacy_360_query_and_ignores_dead_720() {
        let body = concat!(
            r#"var playlst=[{title:"Серия 1",media_id:"7","#,
            r#"file:"/test/player2/playlist_hls.php?360=https%3A%2F%2Fsf2.an-media.org%2Fhls%2F1%2F360.m3u8%3Ftoken%3Dabc%26x%3D1&720=https%3A%2F%2Fdead%2F720.m3u8"}]"#
        );
        let episodes = parse_playlist_page(body, BASE).expect("legacy page");
        assert_eq!(episodes.len(), 1);
        assert_eq!(episodes[0].label, "Серия 1");
        assert_eq!(episodes[0].quality, "360p");
        assert_eq!(
            episodes[0].url,
            "https://sf2.an-media.org/hls/1/360.m3u8?token=abc&x=1"
        );
        assert_eq!(
            episodes[0]
                .qualities
                .keys()
                .map(String::as_str)
                .collect::<Vec<_>>(),
            vec!["360p"]
        );
    }

    #[test]
    fn playlist_legacy_absolute_and_root_relative_files_use_auto() {
        let body = concat!(
            r#"var playlst=["#,
            r#"{title:"Серия 1",media_id:"1",file:"https://cdn.example/one.mp4"},"#,
            r#"{title:"Серия 2",media_id:"2",file:"/test/player2/two.m3u8"}"#,
            r#"];"#
        );
        let episodes = parse_playlist_page(body, BASE).expect("legacy files");
        assert_eq!(episodes.len(), 2);
        assert_eq!(episodes[0].quality, "Auto");
        assert_eq!(episodes[0].url, "https://cdn.example/one.mp4");
        assert_eq!(episodes[1].quality, "Auto");
        assert_eq!(
            episodes[1].url,
            "https://v31.astar.bz/test/player2/two.m3u8"
        );
    }

    #[test]
    fn playlist_ignores_non_http_file_entries() {
        let body = concat!(
            r#"var playlst=["#,
            r#"{title:"Серия 1",media_id:"1","#,
            r#"files:[{title:"360",file:"ftp://bad/1.m3u8"}],"#,
            r#"files_mp4:[{title:"720",file:"//cdn/2.mp4"}]}"#,
            r#"];"#
        );
        // Both entries fail Kotlin's strict `startsWith("http")`, so the
        // fallback scans the first `file:` scalar again (ftp) and rejects it.
        assert_eq!(parse_playlist_page(body, BASE), Some(Vec::new()));
    }

    #[test]
    fn playlist_legacy_fallback_reuses_first_filtered_relative_entry() {
        // Exact Kotlin quirk: arrays are filtered, but the legacy `file:`
        // fallback still sees the first scalar. A protocol-relative entry then
        // lands in the root-relative branch and is joined with `base`.
        let body = concat!(
            r#"var playlst=[{title:"Серия 1",media_id:"1","#,
            r#"files_mp4:[{title:"720",file:"//cdn.example/2.mp4"}]}]"#
        );
        let episodes = parse_playlist_page(body, BASE).expect("fallback page");
        assert_eq!(episodes.len(), 1);
        assert_eq!(episodes[0].quality, "Auto");
        assert_eq!(episodes[0].url, "https://v31.astar.bz//cdn.example/2.mp4");
    }

    #[test]
    fn playlist_duplicate_quality_keeps_first_url() {
        let body = concat!(
            r#"var playlst=[{title:"Серия 1",media_id:"1","#,
            r#"files_mp4:[{title:"720",file:"https://a/first.mp4"},"#,
            r#"{title:"720",file:"https://a/second.mp4"}]}]"#
        );
        let episodes = parse_playlist_page(body, BASE).expect("duplicate quality");
        assert_eq!(episodes.len(), 1);
        assert_eq!(episodes[0].qualities.len(), 1);
        assert_eq!(episodes[0].url, "https://a/first.mp4");
        assert_eq!(episodes[0].quality, "720p");
    }

    #[test]
    fn playlist_quality_ties_prefer_first_inserted_rendition() {
        let body = concat!(
            r#"var playlst=[{title:"Серия 1",media_id:"1","#,
            r#"files_mp4:[{title:"0720",file:"https://a/mp4.mp4"}],"#,
            r#"files:[{title:"720p",file:"https://a/hls.m3u8"}]}]"#
        );
        let episodes = parse_playlist_page(body, BASE).expect("tie page");
        assert_eq!(episodes[0].quality, "0720p");
        assert_eq!(episodes[0].url, "https://a/mp4.mp4");
        assert_eq!(episodes[0].qualities.len(), 2);
    }

    #[test]
    fn playlist_is_utf8_safe_with_cyrillic_and_emoji_labels() {
        let body = concat!(
            r#"var playlst=[{title:"Серия 1 😀",media_id:"1","#,
            r#"files:[{title:"360",file:"https://a/1.m3u8"}]}]"#
        );
        let episodes = parse_playlist_page(body, BASE).expect("utf8 page");
        assert_eq!(episodes[0].label, "Серия 1 😀");
        assert_eq!(episodes[0].number, 1);
    }

    #[test]
    fn file_array_normalizes_titles_and_keeps_source_order() {
        let chunk = concat!(
            r#"var cfg={files:[{title:"720p",file:"http://a/1"},"#,
            r#"{title:" 1080 ",file:"http://a/2"},"#,
            r#"{title:"",file:"https://a/3"},"#,
            r#"{title:"720P",file:"//a/4"}]};"#
        );
        assert_eq!(
            parse_file_array(chunk, "files"),
            vec![
                ("720p".to_string(), "http://a/1".to_string()),
                ("1080p".to_string(), "http://a/2".to_string()),
                ("Auto".to_string(), "https://a/3".to_string()),
                ("720Pp".to_string(), "//a/4".to_string()),
            ]
        );
    }

    #[test]
    fn file_array_returns_empty_for_missing_empty_or_unclosed_arrays() {
        assert!(parse_file_array("var files=[];", "files").is_empty());
        assert!(parse_file_array("var files:[{title:\"720\",file:\"x\"}", "files").is_empty());
        assert!(parse_file_array("var files:[];", "files").is_empty());
        assert!(parse_file_array("var other:[{title:\"720\",file:\"x\"}]", "files").is_empty());
    }

    #[test]
    fn file_array_reads_only_the_requested_name() {
        let chunk = concat!(
            r#"{files_mp4:[{title:"1080",file:"https://a/mp4"}],"#,
            r#"files:[{title:"360",file:"https://a/hls"}]}"#
        );
        assert_eq!(
            parse_file_array(chunk, "files_mp4"),
            vec![("1080p".to_string(), "https://a/mp4".to_string())]
        );
        assert_eq!(
            parse_file_array(chunk, "files"),
            vec![("360p".to_string(), "https://a/hls".to_string())]
        );
    }

    #[test]
    fn quality_rank_matches_kotlin_quality_rank() {
        let cases = [
            ("1080p", 1080),
            ("720p", 720),
            ("480p", 480),
            ("360p", 360),
            ("2160p", 2160),
            ("720", 720),
            ("1080p Ultra", 1080),
            ("720P", 0),
            ("Auto", 0),
            ("", 0),
            ("p", 0),
            ("p720", 0),
            ("99999p", 0),
            ("-1p", -1),
            ("+720p", 720),
            ("0001p", 1),
            ("4K", 0),
        ];
        for (quality, expected) in cases {
            assert_eq!(quality_rank_of(quality), expected, "{quality}");
        }
    }

    #[test]
    fn torrents_extract_relative_protocol_and_absolute_urls() {
        let html = concat!(
            r#"<article>"#,
            r#"<a href="/engine/download.php?id=5">Скачать торрент</a>"#,
            r#"<a href="/files/rel.torrent">Rel <b>1080p</b></a>"#,
            r#"<a href="//cdn.astar.bz/files/proto.torrent?token=1&amp;x=2">Proto</a>"#,
            r#"<a href="https://other.example/abs.torrent">Abs</a>"#,
            r#"</article>"#
        );
        let torrents = extract_torrents(html, BASE);
        assert_eq!(torrents.len(), 4);

        assert_eq!(torrents[0].label.as_deref(), Some("Rel 1080p"));
        assert_eq!(
            torrents[0].url.as_deref(),
            Some("https://v31.astar.bz/files/rel.torrent")
        );
        assert_eq!(torrents[0].magnet, None);
        assert_eq!(torrents[0].quality, None);

        assert_eq!(
            torrents[1].url.as_deref(),
            Some("https://cdn.astar.bz/files/proto.torrent?token=1&amp;x=2")
        );
        assert_eq!(
            torrents[2].url.as_deref(),
            Some("https://other.example/abs.torrent")
        );
        assert_eq!(torrents[3].label.as_deref(), Some("Скачать торрент"));
        assert_eq!(
            torrents[3].url.as_deref(),
            Some("https://v31.astar.bz/engine/download.php?id=5")
        );
        assert!(torrents.iter().all(|torrent| torrent.magnet.is_none()));
        assert!(torrents.iter().all(|torrent| torrent.quality.is_none()));
    }

    #[test]
    fn torrents_magnet_links_keep_magnet_and_fallback_label() {
        let html = concat!(
            r#"<a href="magnet:?xt=urn:btih:AAA&amp;dn=Title">Magnet <span>1080p</span></a>"#,
            r#"<a href="magnet:?xt=urn:btih:BBB"></a>"#
        );
        let torrents = extract_torrents(html, BASE);
        assert_eq!(torrents.len(), 2);

        assert_eq!(torrents[0].label.as_deref(), Some("Magnet 1080p"));
        assert_eq!(
            torrents[0].magnet.as_deref(),
            Some("magnet:?xt=urn:btih:AAA&amp;dn=Title")
        );
        assert_eq!(torrents[0].url, None);

        // Empty anchor text + no URL -> Kotlin's "Торрент" fallback.
        assert_eq!(torrents[1].label.as_deref(), Some("Торрент"));
        assert_eq!(
            torrents[1].magnet.as_deref(),
            Some("magnet:?xt=urn:btih:BBB")
        );
        assert_eq!(torrents[1].url, None);
    }

    #[test]
    fn torrents_fallback_label_uses_torrent_filename() {
        let html = concat!(
            r#"<a href="/files/My.Release.torrent"></a>"#,
            r#"<a href="//cdn.example/files/Query.torrent?token=9"></a>"#
        );
        let torrents = extract_torrents(html, BASE);
        assert_eq!(torrents.len(), 2);
        assert_eq!(torrents[0].label.as_deref(), Some("My.Release"));
        // Kotlin cuts after the last slash and before ".torrent", dropping the
        // query string as part of that suffix.
        assert_eq!(torrents[1].label.as_deref(), Some("Query"));
    }

    #[test]
    fn torrents_engine_links_require_torrent_text() {
        let html = concat!(
            r#"<a href="/engine/download.php?id=1">Скачать торрент</a>"#,
            r#"<a href="/engine/download.php?id=2">Скриншоты</a>"#,
            r#"<a href="/engine/download.php?id=3">ТОРРЕНТ (1080p)</a>"#,
            r#"<a href="/engine/download.php?id=4"><span>Torrent file</span></a>"#,
            r#"<a href="https://mirror.example/engine/download.php?id=6">Качать Torrent</a>"#,
            r#"<a href="/engine/download.php?id=abc">Торрент</a>"#
        );
        let torrents = extract_torrents(html, BASE);
        assert_eq!(torrents.len(), 4);
        assert_eq!(torrents[0].label.as_deref(), Some("Скачать торрент"));
        assert_eq!(torrents[1].label.as_deref(), Some("ТОРРЕНТ (1080p)"));
        assert_eq!(torrents[2].label.as_deref(), Some("Torrent file"));
        assert_eq!(
            torrents[3].url.as_deref(),
            Some("https://mirror.example/engine/download.php?id=6")
        );
    }

    #[test]
    fn torrents_deduplicate_by_url_and_keep_the_first_entry() {
        let html = concat!(
            r#"<a href="/f/a.torrent"><span> Первый </span></a>"#,
            r#"<a href="/f/a.torrent">Второй</a>"#,
            r#"<a href="magnet:?xt=urn:btih:AAA"> Magnet A </a>"#,
            r#"<a href="magnet:?xt=urn:btih:AAA">Magnet dup</a>"#
        );
        let torrents = extract_torrents(html, BASE);
        assert_eq!(torrents.len(), 2);
        assert_eq!(torrents[0].label.as_deref(), Some("Первый"));
        assert_eq!(
            torrents[0].url.as_deref(),
            Some("https://v31.astar.bz/f/a.torrent")
        );
        assert_eq!(torrents[1].label.as_deref(), Some("Magnet A"));
        assert_eq!(
            torrents[1].magnet.as_deref(),
            Some("magnet:?xt=urn:btih:AAA")
        );
    }

    #[test]
    fn torrents_order_is_direct_then_magnet_then_engine() {
        // Document order is deliberately reversed: the linked maps always emit
        // `.torrent` entries first, then magnets, then engine downloads.
        let html = concat!(
            r#"<a href="/engine/download.php?id=9">Торрент</a>"#,
            r#"<a href="magnet:?xt=urn:btih:MMM">Magnet</a>"#,
            r#"<a href="/f/z.torrent">Direct</a>"#
        );
        let torrents = extract_torrents(html, BASE);
        let labels: Vec<&str> = torrents
            .iter()
            .map(|torrent| torrent.label.as_deref().unwrap_or_default())
            .collect();
        assert_eq!(labels, vec!["Direct", "Magnet", "Торрент"]);
    }

    #[test]
    fn torrents_clean_labels_and_tolerate_malformed_markup() {
        let html = concat!(
            "<a href=\"/f/tabs.torrent\"><b> 1080p\n\t раздача </b></a>",
            "<a href='/f/single.torrent'>single quotes</a>",
            "<a href=\"/f/unclosed.torrent>broken</a>",
            // Must stay last: with no later `</a>`, anchorText is None.
            "<a href=\"/f/fallback.torrent\">no closing tag"
        );
        let torrents = extract_torrents(html, BASE);
        assert_eq!(torrents.len(), 2);
        assert_eq!(torrents[0].label.as_deref(), Some("1080p раздача"));
        // Missing `</a>` -> anchorText is None -> filename fallback.
        assert_eq!(torrents[1].label.as_deref(), Some("fallback"));
        assert!(extract_torrents("", BASE).is_empty());
        assert!(extract_torrents("<html><body>no links</body></html>", BASE).is_empty());
    }

    #[test]
    fn torrents_primary_uri_prefers_magnet() {
        let both = Torrent {
            label: Some("Both".to_string()),
            url: Some("https://x/a.torrent".to_string()),
            magnet: Some("magnet:?xt=urn:btih:AAA".to_string()),
            quality: Some("1080p".to_string()),
        };
        assert_eq!(both.primary_uri(), Some("magnet:?xt=urn:btih:AAA"));

        let url_only = Torrent {
            magnet: None,
            ..both.clone()
        };
        assert_eq!(url_only.primary_uri(), Some("https://x/a.torrent"));

        let empty = Torrent {
            label: None,
            url: None,
            magnet: None,
            quality: None,
        };
        assert_eq!(empty.primary_uri(), None);
    }

    #[test]
    fn anchor_text_extracts_raw_inner_html_and_enforces_window() {
        let body = r#"<div><a href="/x">Первый <b>текст</b></a><a href="/y"></a>"#;
        let first = body.find("<a href=\"/x\"").expect("first anchor");
        assert_eq!(
            anchor_text(body, first),
            Some("Первый <b>текст</b>".to_string())
        );

        let second = body.find("<a href=\"/y\"").expect("second anchor");
        assert_eq!(anchor_text(body, second), Some(String::new()));

        assert_eq!(anchor_text(body, body.len()), None);
        assert_eq!(anchor_text(body, body.len() + 10), None);
        // Non-UTF-8-boundary index must not panic.
        let cyrillic = "Жhref";
        assert_eq!(anchor_text(cyrillic, 1), None);

        let long = format!("<a>{}x</a>", "x".repeat(700));
        assert_eq!(anchor_text(&long, 0), None);
        let short = format!("<a>{}x</a>", "x".repeat(500));
        assert_eq!(
            anchor_text(&short, 0),
            Some(format!("{}x", "x".repeat(500)))
        );
    }

    #[test]
    fn episodes_json_emits_exact_contract_and_preserves_null_semantics() {
        let json = episodes_json(PLAYER_PAGE, BASE).expect("json page");
        let value: Value = serde_json::from_str(&json).expect("valid json");
        let array = value.as_array().expect("array");
        assert_eq!(array.len(), 2);

        let first = array[0].as_object().expect("first object");
        assert_eq!(first.len(), 5);
        assert_eq!(first["number"], 1);
        assert_eq!(first["label"], "Серия 1");
        assert_eq!(first["url"], "https://sfhd.an-media.org/mp4/1/1080.mp4");
        assert_eq!(first["quality"], "1080p");
        let qualities = first["qualities"].as_object().expect("qualities map");
        assert_eq!(qualities.len(), 3);
        assert_eq!(
            qualities["1080p"],
            "https://sfhd.an-media.org/mp4/1/1080.mp4"
        );

        assert_eq!(episodes_json("<html>no player</html>", BASE), None);
        assert_eq!(episodes_json("var playlst=[];", BASE), None);
        let empty_body = format!(
            "var playlst=[{}];",
            episode_with_empty_files("Серия 1", "1")
        );
        assert_eq!(episodes_json(&empty_body, BASE).as_deref(), Some("[]"));
    }

    #[test]
    fn torrents_json_emits_exact_contract_with_nullable_fields() {
        let html = concat!(
            r#"<a href="/f/q.torrent">Q</a>"#,
            r#"<a href="magnet:?xt=urn:btih:Z">M</a>"#
        );
        let json = torrents_json(html, BASE);
        let value: Value = serde_json::from_str(&json).expect("valid json");
        let array = value.as_array().expect("array");
        assert_eq!(array.len(), 2);

        let first = array[0].as_object().expect("first object");
        assert_eq!(first.len(), 4);
        assert_eq!(first["label"], "Q");
        assert_eq!(first["url"], "https://v31.astar.bz/f/q.torrent");
        assert_eq!(first["magnet"], Value::Null);
        assert_eq!(first["quality"], Value::Null);

        let second = array[1].as_object().expect("second object");
        assert_eq!(second["label"], "M");
        assert_eq!(second["url"], Value::Null);
        assert_eq!(second["magnet"], "magnet:?xt=urn:btih:Z");
        assert_eq!(second["quality"], Value::Null);

        assert_eq!(torrents_json("", BASE), "[]");
    }
}

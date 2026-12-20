#![allow(dead_code)]

//! Pure Collaps + Voidboost parsers for the "webmaster" source trio.
//!
//! Mirrors the pure (network-free) half of
//! `WebmasterStreamSources.parseCollapsMakePlayer` / `collapsEdl` and
//! `parseVoidboostEmbed` / `decodeVoidboostFile` /
//! `parseVoidboostQualityChunks`. Fetching, the quality ladder assembly and
//! `resolveVoidboost` stay in Kotlin; only the deterministic string/HTML
//! parsing lives here so Android and desktop share one implementation.
//!
//! The Collaps `makePlayer({...})` argument is *not* JSON: it carries raw JS
//! (`function(){...}`, `30 * 1000`). Kotlin therefore captures the
//! brace-balanced argument and parses only the data-bearing subtrees with
//! `org.json`, which is lenient (unquoted keys, single-quoted strings). The
//! small [`parse_lenient`] parser below mirrors exactly the part of
//! `org.json` those subtrees rely on.

use base64::alphabet;
use base64::engine::general_purpose::{GeneralPurpose, GeneralPurposeConfig};
use base64::engine::{DecodePaddingMode, Engine as _};
use indexmap::IndexMap;
use once_cell::sync::Lazy;
use regex::Regex;
use serde::Serialize;
use serde_json::Value;
use std::collections::HashSet;

// --- shared helpers ---------------------------------------------------------

static SEASONS_MARKER_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"seasons\s*:\s*\[").expect("valid collaps seasons regex"));
static SOURCE_MARKER_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"source\s*:\s*\{").expect("valid collaps source regex"));
static COLLAPS_DOWNLOAD_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r#"download\s*:\s*"([^"]+)""#).expect("valid collaps download regex"));
static SELECT_TRANSLATOR_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"(?s)<select name="translator"[^>]*>(.*?)</select>"#)
        .expect("valid voidboost translator regex")
});
static SELECT_SEASON_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"(?s)<select name="season"[^>]*>(.*?)</select>"#)
        .expect("valid voidboost season regex")
});
static SELECT_EPISODE_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"(?s)<select name="episode"[^>]*>(.*?)</select>"#)
        .expect("valid voidboost episode regex")
});
static OPTION_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"<option([^>]*)>([^<]*)</option>").expect("valid option regex"));
// Java's `\w` is ASCII-only; Rust's is Unicode-aware, so spell the class out.
static OPTION_ATTR_RE: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r#"([A-Za-z0-9_-]+)\s*=\s*"([^"]*)""#).expect("valid option attr regex")
});
static CHUNK_QUALITY_RE: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(\d{3,4})p").expect("valid voidboost label regex"));

/// Voidboost junk markers: every 2–3 char product of `@#!^$`, base64-encoded.
/// Order matters: the Kotlin decoder replaces all two-char codes first, then
/// the three-char ones.
static VOIDBOOST_TRASH_CODES: Lazy<Vec<String>> = Lazy::new(|| {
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
static VOIDBOOST_B64: Lazy<GeneralPurpose> = Lazy::new(|| {
    GeneralPurpose::new(
        &alphabet::STANDARD,
        GeneralPurposeConfig::new().with_decode_padding_mode(DecodePaddingMode::Indifferent),
    )
});

fn normalize_protocol_url(url: &str) -> String {
    if let Some(rest) = url.strip_prefix("//") {
        format!("https://{rest}")
    } else if url.starts_with("http") {
        url.to_string()
    } else {
        String::new()
    }
}

/// The substring from `start` (a byte offset that must point at `open`) to its
/// matching pair. String- and escape-aware, exactly like the Kotlin helper:
/// quotes may contain braces, `\` skips the following character.
fn balanced_span(s: &str, start: usize, open: u8, close: u8) -> Option<&str> {
    let bytes = s.as_bytes();
    if bytes.get(start).copied() != Some(open) {
        return None;
    }
    let mut depth: i32 = 0;
    let mut quote: Option<u8> = None;
    let mut i = start;
    while i < bytes.len() {
        let c = bytes[i];
        if let Some(active) = quote {
            if c == b'\\' {
                i += 1;
            } else if c == active {
                quote = None;
            }
        } else if c == b'\'' || c == b'"' {
            quote = Some(c);
        } else if c == open {
            depth += 1;
        } else if c == close {
            depth -= 1;
            if depth == 0 {
                return s.get(start..=i);
            }
        }
        i += 1;
    }
    None
}

/// The `makePlayer({...})` call argument (not the `function makePlayer(opts)`
/// definition the same page carries).
fn make_player_arg(flat: &str) -> Option<&str> {
    let start = flat.find("makePlayer({")?;
    balanced_span(flat, start + "makePlayer(".len(), b'{', b'}')
}

// --- lenient org.json-compatible parser -------------------------------------

/// Parses the subset of `org.json` syntax the Collaps subtrees use:
/// unquoted keys/values, single-quoted strings, `,`/`;` separators, JSON
/// escapes and bare `true`/`false`/`null`/numbers. Returns `None` on a syntax
/// error, matching `runCatching { JSONArray(...) }.getOrNull()`.
fn parse_lenient(input: &str) -> Option<Value> {
    let mut parser = LenientParser {
        bytes: input.as_bytes(),
        pos: 0,
    };
    let value = parser.parse_value()?;
    Some(value)
}

struct LenientParser<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> LenientParser<'a> {
    fn peek(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    fn skip_ws(&mut self) {
        while matches!(self.peek(), Some(b' ' | b'\t' | b'\r' | b'\n')) {
            self.pos += 1;
        }
    }

    fn parse_value(&mut self) -> Option<Value> {
        self.skip_ws();
        match self.peek()? {
            b'{' => self.parse_object(),
            b'[' => self.parse_array(),
            b'\'' | b'"' => self.parse_string().map(Value::String),
            _ => self.parse_bare(),
        }
    }

    fn parse_object(&mut self) -> Option<Value> {
        self.pos += 1; // '{'
        let mut object = serde_json::Map::new();
        self.skip_ws();
        if self.peek() == Some(b'}') {
            self.pos += 1;
            return Some(Value::Object(object));
        }
        loop {
            self.skip_ws();
            let key = match self.peek()? {
                b'\'' | b'"' => self.parse_string()?,
                _ => self.parse_bare_token()?,
            };
            self.skip_ws();
            if self.peek() != Some(b':') {
                return None;
            }
            self.pos += 1;
            let value = self.parse_value()?;
            object.insert(key, value);
            self.skip_ws();
            match self.peek()? {
                b'}' => {
                    self.pos += 1;
                    return Some(Value::Object(object));
                }
                b',' | b';' => {
                    self.pos += 1;
                    self.skip_ws();
                    if self.peek() == Some(b'}') {
                        self.pos += 1;
                        return Some(Value::Object(object));
                    }
                }
                _ => return None,
            }
        }
    }

    fn parse_array(&mut self) -> Option<Value> {
        self.pos += 1; // '['
        let mut array = Vec::new();
        self.skip_ws();
        if self.peek() == Some(b']') {
            self.pos += 1;
            return Some(Value::Array(array));
        }
        loop {
            array.push(self.parse_value()?);
            self.skip_ws();
            match self.peek()? {
                b']' => {
                    self.pos += 1;
                    return Some(Value::Array(array));
                }
                b',' | b';' => {
                    self.pos += 1;
                    self.skip_ws();
                    if self.peek() == Some(b']') {
                        self.pos += 1;
                        return Some(Value::Array(array));
                    }
                }
                _ => return None,
            }
        }
    }

    fn parse_string(&mut self) -> Option<String> {
        let quote = self.peek()?;
        self.pos += 1;
        let mut out = String::new();
        loop {
            let c = self.peek()?;
            self.pos += 1;
            match c {
                b'\\' => {
                    let escaped = self.peek()?;
                    self.pos += 1;
                    match escaped {
                        b'"' => out.push('"'),
                        b'\'' => out.push('\''),
                        b'\\' => out.push('\\'),
                        b'/' => out.push('/'),
                        b'b' => out.push('\u{0008}'),
                        b'f' => out.push('\u{000c}'),
                        b'n' => out.push('\n'),
                        b'r' => out.push('\r'),
                        b't' => out.push('\t'),
                        b'u' => {
                            let code = self.parse_hex4()?;
                            if (0xD800..=0xDBFF).contains(&code) {
                                // Try to pair a UTF-16 high surrogate with its low half.
                                let saved = self.pos;
                                if self.peek() == Some(b'\\')
                                    && self.bytes.get(self.pos + 1) == Some(&b'u')
                                {
                                    self.pos += 2;
                                    if let Some(low) = self.parse_hex4() {
                                        if (0xDC00..=0xDFFF).contains(&low) {
                                            let combined = 0x10000
                                                + (((code - 0xD800) as u32) << 10)
                                                + (low - 0xDC00) as u32;
                                            out.push(
                                                char::from_u32(combined).unwrap_or('\u{FFFD}'),
                                            );
                                            continue;
                                        }
                                    }
                                    self.pos = saved;
                                }
                                out.push('\u{FFFD}');
                            } else {
                                out.push(char::from_u32(code as u32).unwrap_or('\u{FFFD}'));
                            }
                        }
                        _ => out.push(escaped as char),
                    }
                }
                _ if c == quote => return Some(out),
                // org.json treats raw newlines inside strings as unterminated.
                b'\n' | b'\r' => return None,
                _ => {
                    // Re-decode the UTF-8 sequence starting at pos-1.
                    self.pos -= 1;
                    let rest = std::str::from_utf8(&self.bytes[self.pos..]).ok()?;
                    let ch = rest.chars().next()?;
                    out.push(ch);
                    self.pos += ch.len_utf8();
                }
            }
        }
    }

    fn parse_hex4(&mut self) -> Option<u16> {
        let end = self.pos.checked_add(4)?;
        let hex = std::str::from_utf8(self.bytes.get(self.pos..end)?).ok()?;
        let value = u16::from_str_radix(hex, 16).ok()?;
        self.pos = end;
        Some(value)
    }

    fn parse_bare(&mut self) -> Option<Value> {
        self.skip_ws();
        let token = self.parse_bare_token()?;
        Some(token_to_value(&token))
    }

    /// Mirrors `JSONTokener.nextValue`'s unquoted-token loop: stop at
    /// control characters and at `",:]}/\\[{;=#`.
    fn parse_bare_token(&mut self) -> Option<String> {
        let start = self.pos;
        while let Some(c) = self.peek() {
            if c < b' ' || b",:]}/\\[{;=#\"".contains(&c) {
                break;
            }
            self.pos += 1;
        }
        let token = std::str::from_utf8(self.bytes.get(start..self.pos)?)
            .ok()?
            .trim()
            .to_string();
        if token.is_empty() {
            return None;
        }
        Some(token)
    }
}

fn token_to_value(token: &str) -> Value {
    if token.eq_ignore_ascii_case("true") {
        return Value::Bool(true);
    }
    if token.eq_ignore_ascii_case("false") {
        return Value::Bool(false);
    }
    if token.eq_ignore_ascii_case("null") {
        return Value::Null;
    }
    let first = token.as_bytes().first().copied();
    if matches!(first, Some(b'0'..=b'9' | b'-')) {
        if let Ok(number) = serde_json::from_str::<serde_json::Number>(token) {
            return Value::Number(number);
        }
    }
    Value::String(token.to_string())
}

// --- org.json value helpers -------------------------------------------------

/// `JSONObject.optString`: missing/NULL -> "", numbers/bools -> toString.
fn opt_string(value: Option<&Value>) -> String {
    match value {
        None | Some(Value::Null) => String::new(),
        Some(Value::String(text)) => text.clone(),
        Some(Value::Bool(flag)) => flag.to_string(),
        Some(Value::Number(number)) => number.to_string(),
        Some(Value::Object(_)) | Some(Value::Array(_)) => String::new(),
    }
}

/// `JSONObject.optInt(key, default)` / `JSONArray.optInt(index, default)`:
/// numbers are truncated to `int`, strings go through `Integer.parseInt`.
fn opt_int(value: Option<&Value>, default: i32) -> i32 {
    match value {
        None | Some(Value::Null) => default,
        Some(Value::Number(number)) => number
            .as_i64()
            .map(|value| value as i32)
            .or_else(|| number.as_f64().map(|value| value as i32))
            .unwrap_or(default),
        Some(Value::String(text)) => text.parse::<i32>().unwrap_or(default),
        Some(Value::Bool(_)) | Some(Value::Object(_)) | Some(Value::Array(_)) => default,
    }
}

fn object(value: Option<&Value>) -> Option<&serde_json::Map<String, Value>> {
    value.and_then(Value::as_object)
}

fn array(value: Option<&Value>) -> Option<&Vec<Value>> {
    value.and_then(Value::as_array)
}

/// `audio.names`: trimmed non-empty entries, preserving order.
fn audio_names(item: &serde_json::Map<String, Value>) -> Vec<String> {
    let Some(names) = array(object(item.get("audio")).and_then(|audio| audio.get("names"))) else {
        return Vec::new();
    };
    names
        .iter()
        .filter_map(|value| {
            let text = opt_string(Some(value)).trim().to_string();
            (!text.is_empty()).then_some(text)
        })
        .collect()
}

/// `audio.order`: negative entries are dropped (Kotlin `optInt(i, -1) >= 0`).
fn audio_order(item: &serde_json::Map<String, Value>) -> Vec<i32> {
    let Some(order) = array(object(item.get("audio")).and_then(|audio| audio.get("order"))) else {
        return Vec::new();
    };
    order
        .iter()
        .filter_map(|value| {
            let index = opt_int(Some(value), -1);
            (index >= 0).then_some(index)
        })
        .collect()
}

// --- Collaps ----------------------------------------------------------------

/// A ready progressive MP4 with muxed audio (Collaps `download`).
fn collaps_mp4(raw: Option<&str>) -> Option<String> {
    raw.map(str::trim)
        .map(|value| value.replace("\\u0026", "&"))
        .map(|value| value.replace("\\/", "/"))
        .filter(|value| value.starts_with("http"))
}

/// One Collaps episode. Mirrors `WebmasterStreamSources.CollapsEpisode`.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CollapsEpisode {
    pub number: i64,
    pub hls: String,
    pub title: Option<String>,
    pub audio_names: Vec<String>,
    /// `audio.order`: display name `i` plays the master rendition `order[i]`.
    pub audio_order: Vec<i32>,
    pub mp4: Option<String>,
}

/// One Collaps season. Mirrors `WebmasterStreamSources.CollapsSeason`.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CollapsSeason {
    pub number: i64,
    pub episodes: Vec<CollapsEpisode>,
}

/// Mirrors `WebmasterStreamSources.CollapsParse`.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CollapsParse {
    pub seasons: Vec<CollapsSeason>,
    pub movie_hls: Option<String>,
    pub movie_audio: Vec<String>,
    pub movie_mp4: Option<String>,
}

impl CollapsParse {
    /// Movie URL preference used by `resolveCollaps`: HLS first, MP4 fallback.
    pub fn movie_player_url(&self) -> Option<String> {
        self.movie_hls.clone().or_else(|| self.movie_mp4.clone())
    }
}

/// Parses the embed's `makePlayer({...});` config. `None` when no playable
/// seasons/movie source is present (foreign embed, WAF page, "not found").
pub fn parse_collaps_make_player(html: &str) -> Option<CollapsParse> {
    let flat = html.replace('\n', "");
    let arg = make_player_arg(&flat)?;

    let seasons_value = SEASONS_MARKER_RE
        .find(arg)
        .and_then(|matched| balanced_span(arg, matched.end() - 1, b'[', b']'))
        .and_then(parse_lenient);
    let mut seasons = Vec::new();
    if let Some(items) = array(seasons_value.as_ref()) {
        for season in items {
            let Some(season) = season.as_object() else {
                continue;
            };
            let mut episodes = Vec::new();
            if let Some(items) = array(season.get("episodes")) {
                for episode in items {
                    let Some(episode) = episode.as_object() else {
                        continue;
                    };
                    let hls = opt_string(episode.get("hls")).trim().to_string();
                    if !hls.starts_with("http") {
                        continue;
                    }
                    let title = {
                        let value = opt_string(episode.get("title")).trim().to_string();
                        (!value.is_empty()).then_some(value)
                    };
                    episodes.push(CollapsEpisode {
                        number: opt_int(episode.get("episode"), 0) as i64,
                        hls,
                        title,
                        audio_names: audio_names(episode),
                        audio_order: audio_order(episode),
                        mp4: collaps_mp4(Some(&opt_string(episode.get("download")))),
                    });
                }
            }
            if !episodes.is_empty() {
                seasons.push(CollapsSeason {
                    number: opt_int(season.get("season"), 0) as i64,
                    episodes,
                });
            }
        }
    }

    let source = SOURCE_MARKER_RE
        .find(arg)
        .and_then(|matched| balanced_span(arg, matched.end() - 1, b'{', b'}'))
        .and_then(parse_lenient);
    let source = object(source.as_ref());
    let movie_hls = source
        .map(|source| opt_string(source.get("hls")).trim().to_string())
        .filter(|value| value.starts_with("http"));
    // Movies keep `download` in the player defaults (outside `source`), so the
    // first string-valued download field on the page belongs to the title.
    let movie_mp4 = source
        .and_then(|source| collaps_mp4(Some(&opt_string(source.get("download")))))
        .or_else(|| {
            COLLAPS_DOWNLOAD_RE
                .captures(html)
                .and_then(|captures| collaps_mp4(Some(&captures[1])))
        });
    let movie_audio = source.map(audio_names).unwrap_or_default();

    if seasons.is_empty() && movie_hls.is_none() && movie_mp4.is_none() {
        return None;
    }
    Some(CollapsParse {
        seasons,
        movie_hls,
        movie_audio,
        movie_mp4,
    })
}

/// mpv EDL with two independent HLS streams (video-only variant + one audio
/// rendition). The `%n%` fixed-length form keeps signed query strings intact.
pub fn collaps_edl(video_url: &str, audio_url: Option<&str>) -> String {
    let Some(audio_url) = audio_url.filter(|value| !value.trim().is_empty()) else {
        return video_url.to_string();
    };
    let video_len = video_url.len();
    let audio_len = audio_url.len();
    format!("edl://%{video_len}%{video_url};!new_stream;%{audio_len}%{audio_url}")
}

/// C ABI JSON: the typed `CollapsParse` plus the convenience `playerUrl` /
/// `mp4` / `qualities` fields. `playerUrl` prefers HLS; `qualities` mirrors the
/// movie `Auto` entry the Kotlin resolver would build (empty for series).
pub fn collaps_parse_json(html: &str) -> Option<String> {
    let parse = parse_collaps_make_player(html)?;
    let mut root = serde_json::to_value(&parse).ok()?;
    let movie_url = parse.movie_player_url();
    let qualities = match &movie_url {
        Some(url) => serde_json::json!({ "Auto": url }),
        None => serde_json::json!({}),
    };
    let object = root.as_object_mut()?;
    object.insert(
        "playerUrl".to_string(),
        serde_json::to_value(movie_url).ok()?,
    );
    object.insert(
        "mp4".to_string(),
        serde_json::to_value(parse.movie_mp4.clone()).ok()?,
    );
    object.insert("qualities".to_string(), qualities);
    serde_json::to_string(&root).ok()
}

// --- Voidboost (Rezka backend) ---------------------------------------------

/// Mirrors `WebmasterStreamSources.VoidboostVoice`.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct VoidboostVoice {
    pub token: String,
    pub name: String,
}

/// Mirrors `WebmasterStreamSources.VoidboostEpisodeRef`.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct VoidboostEpisodeRef {
    pub number: i64,
    pub title: Option<String>,
}

/// Mirrors `WebmasterStreamSources.VoidboostEmbed`.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct VoidboostEmbed {
    pub voices: Vec<VoidboostVoice>,
    pub seasons: Vec<i64>,
    pub episodes: Vec<VoidboostEpisodeRef>,
}

fn select_content<'a>(regex: &Regex, html: &'a str) -> Option<&'a str> {
    regex
        .captures(html)
        .and_then(|captures| captures.get(1))
        .map(|content| content.as_str())
}

/// One `<option>`: attribute map plus trimmed label.
fn parse_options(content: Option<&str>) -> Vec<(IndexMap<String, String>, String)> {
    let Some(content) = content else {
        return Vec::new();
    };
    OPTION_RE
        .captures_iter(content)
        .map(|captures| {
            let mut attrs = IndexMap::new();
            for attr in OPTION_ATTR_RE.captures_iter(&captures[1]) {
                attrs.insert(attr[1].to_string(), attr[2].to_string());
            }
            (attrs, captures[2].trim().to_string())
        })
        .collect()
}

fn parse_options_int(content: Option<&str>, key: &str) -> Vec<i32> {
    parse_options(content)
        .into_iter()
        .filter_map(|(attrs, _)| {
            attrs
                .get(key)
                .map(|value| value.trim().to_string())
                .and_then(|value| value.parse::<i32>().ok())
        })
        .collect()
}

/// Parses voices/seasons/episodes out of the Voidboost embed. Never fails:
/// a foreign page simply yields empty lists, exactly like the Kotlin parser.
pub fn parse_voidboost_embed(html: &str) -> VoidboostEmbed {
    let flat = html.replace('\n', "");
    let voices = parse_options(select_content(&SELECT_TRANSLATOR_RE, &flat))
        .into_iter()
        .filter_map(|(attrs, text)| {
            let token = attrs.get("data-token")?.trim().to_string();
            if token.is_empty() {
                return None;
            }
            Some(VoidboostVoice {
                token,
                name: if text.is_empty() {
                    "Озвучка".to_string()
                } else {
                    text
                },
            })
        })
        .collect();

    let mut seen = HashSet::new();
    let seasons = parse_options_int(select_content(&SELECT_SEASON_RE, &flat), "value")
        .into_iter()
        .filter(|season| seen.insert(*season))
        .map(i64::from)
        .collect();

    let episodes = parse_options(select_content(&SELECT_EPISODE_RE, &flat))
        .into_iter()
        .filter_map(|(attrs, text)| {
            let number = attrs.get("value")?.trim().parse::<i32>().ok()?;
            Some(VoidboostEpisodeRef {
                number: i64::from(number),
                title: (!text.is_empty()).then_some(text),
            })
        })
        .collect();

    VoidboostEmbed {
        voices,
        seasons,
        episodes,
    }
}

/// Port of the Lampa rezka decoder: the `file` blob is `#h`-marked base64
/// with `//_//` separators, junk-marker segments and a 2-char prefix phase
/// shift. Returns "" for garbage, like the Kotlin `runCatching`.
pub fn decode_voidboost_file(raw: &str) -> String {
    let mut value = raw.replace("#h", "");
    value = value.split("//_//").collect::<String>();
    for code in VOIDBOOST_TRASH_CODES.iter() {
        value = value.replace(code, "");
    }
    let Some(encoded) = value.get(2..) else {
        return String::new();
    };
    match VOIDBOOST_B64.decode(encoded) {
        Ok(bytes) => String::from_utf8_lossy(&bytes).into_owned(),
        Err(_) => String::new(),
    }
}

/// `[1080p]//a/x.mp4 or //b/x.mp4,[720p]//c/y.mp4` -> ordered ladder.
/// Keeps the LAST `or` alternative (Lampa's rezka massage) and folds
/// `1080p Ultra`-style labels onto their plain `NNNNp` key (first URL wins).
pub fn parse_voidboost_quality_chunks(decoded: &str) -> Vec<(String, String)> {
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
        if let Some((_, last)) = url.rsplit_once(" or ") {
            url = last.trim().to_string();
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

/// Serializes the ladder as an ordered JSON object (quality insertion order is
/// the UI menu order). An empty ladder yields `{}`.
pub fn voidboost_quality_chunks_json(decoded: &str) -> String {
    struct OrderedLadder<'a>(&'a [(String, String)]);

    impl Serialize for OrderedLadder<'_> {
        fn serialize<S>(&self, serializer: S) -> Result<S::Ok, S::Error>
        where
            S: serde::Serializer,
        {
            use serde::ser::SerializeMap;
            let mut map = serializer.serialize_map(Some(self.0.len()))?;
            for (quality, url) in self.0 {
                map.serialize_entry(quality, url)?;
            }
            map.end()
        }
    }

    serde_json::to_string(&OrderedLadder(&parse_voidboost_quality_chunks(decoded)))
        .unwrap_or_else(|_| "{}".to_string())
}

/// Serializes the embed with the exact camelCase contract `WebmasterNative`
/// decodes. Foreign/empty HTML yields empty arrays, never null.
pub fn voidboost_embed_json(html: &str) -> String {
    serde_json::to_string(&parse_voidboost_embed(html))
        .unwrap_or_else(|_| r#"{"voices":[],"seasons":[],"episodes":[]}"#.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn episode(parsed: &CollapsParse, season: usize, episode: usize) -> &CollapsEpisode {
        &parsed.seasons[season].episodes[episode]
    }

    #[test]
    fn collaps_series_config_parses_unquoted_keys() {
        let html = concat!(
            "<html><script>\nmakePlayer({title:\"Шоу\",playlist:{seasons:[{season:1,episodes:[",
            "{episode:1,hls:\"https://c/e1.m3u8\",title:\"Начало\",audio:{names:[\"Дубляж\"]},cc:[]},",
            "{episode:2,hls:\"https://c/e2.m3u8\",title:\"Второй\",audio:{names:[\"Дубляж\"]}}]}]}});\n</script>"
        );
        let parsed = parse_collaps_make_player(html).expect("series parse");

        assert_eq!(parsed.seasons.len(), 1);
        assert_eq!(parsed.seasons[0].number, 1);
        assert_eq!(parsed.seasons[0].episodes.len(), 2);
        assert_eq!(episode(&parsed, 0, 0).number, 1);
        assert_eq!(episode(&parsed, 0, 0).hls, "https://c/e1.m3u8");
        assert_eq!(episode(&parsed, 0, 0).title.as_deref(), Some("Начало"));
        assert_eq!(episode(&parsed, 0, 0).audio_names, vec!["Дубляж"]);
        assert_eq!(parsed.movie_hls, None);
        assert_eq!(parsed.movie_mp4, None);
    }

    #[test]
    fn collaps_movie_config_parses_source_hls_and_audio() {
        let html = "makePlayer({title:\"Фильм\",source:{hls:\"https://c/master.m3u8\",audio:{names:[\"Многоголосый\"]}}});";
        let parsed = parse_collaps_make_player(html).expect("movie parse");

        assert_eq!(parsed.movie_hls.as_deref(), Some("https://c/master.m3u8"));
        assert_eq!(parsed.movie_audio, vec!["Многоголосый"]);
        assert!(parsed.seasons.is_empty());
        assert_eq!(
            parsed.movie_player_url().as_deref(),
            Some("https://c/master.m3u8")
        );
    }

    #[test]
    fn collaps_2026_js_config_parses_only_data_subtrees() {
        let html = concat!(
            "<script>function makePlayer(opts) { var s; if (!window.VenomPlayer) { throw 'PLAYER_LOAD_FAIL_' } }</script>",
            "<script>makePlayer({",
            "poster: 'data:image/gif;base64,R0lGODlhAQABAICTAEAOw==',",
            "ui: { prevNext:  true  },",
            "playlist: { open: true , autoNext: true , id: 5780 , current: { season:  5 , episode: \"1\" },",
            "seasons:[{\"season\":1,\"blocked\":false,\"episodes\":[{\"episode\":\"1\",\"hls\":\"https://c/e1.m3u8\",",
            "\"title\":\"Пацаны (1 сезон) - 1 серия\",\"audio\":{\"order\":[0,1],\"names\":[\"LostFilm\",\"Кубик в кубе\"]},\"cc\":[],\"duration\":3609}]}],",
            "tracker: function() { var t = false; if (lastTracker + 3e5 < now) t = !t; return (t) ?\"wss://t5.zcvh.net/v1/ws\" :\"wss://t6.zcvh.net/v1/ws\" },",
            "longDownload: 30 * 1000 }",
            "});</script>"
        );
        let parsed = parse_collaps_make_player(html).expect("2026 parse");

        assert_eq!(parsed.seasons.len(), 1);
        assert_eq!(episode(&parsed, 0, 0).number, 1);
        assert_eq!(episode(&parsed, 0, 0).hls, "https://c/e1.m3u8");
        assert_eq!(
            episode(&parsed, 0, 0).title.as_deref(),
            Some("Пацаны (1 сезон) - 1 серия")
        );
        assert_eq!(
            episode(&parsed, 0, 0).audio_names,
            vec!["LostFilm", "Кубик в кубе"]
        );
        assert_eq!(episode(&parsed, 0, 0).audio_order, vec![0, 1]);
        assert_eq!(parsed.movie_hls, None);
    }

    #[test]
    fn collaps_audio_order_maps_display_names() {
        let html = concat!(
            "makePlayer({playlist:{seasons:[{season:1,episodes:[",
            "{episode:1,hls:\"https://c/e1.m3u8\",audio:{order:[3,1],names:[\"Первый\",\"Второй\"]}}",
            "]}]}});"
        );
        let parsed = parse_collaps_make_player(html).expect("order parse");
        let episode = episode(&parsed, 0, 0);
        assert_eq!(episode.audio_names, vec!["Первый", "Второй"]);
        assert_eq!(episode.audio_order, vec![3, 1]);
    }

    #[test]
    fn collaps_movie_download_fallback_decodes_escapes() {
        let html = "makePlayer({title:\"Фильм\",download:\"https:\\/\\/c\\/movie.mp4?x=1\\u0026y=2\",source:{hls:\"https://c/master.m3u8\"}});";
        let parsed = parse_collaps_make_player(html).expect("download parse");
        assert_eq!(
            parsed.movie_mp4.as_deref(),
            Some("https://c/movie.mp4?x=1&y=2")
        );
    }

    #[test]
    fn collaps_rejects_foreign_embeds_and_broken_balances() {
        assert!(parse_collaps_make_player("<html>no player here</html>").is_none());
        assert!(
            parse_collaps_make_player("makePlayer({source:{hls:\"https://c/x.m3u8\"}").is_none()
        );
        assert!(
            parse_collaps_make_player("makePlayer({source:{hls:\"ftp://c/x.m3u8\"}});").is_none()
        );
    }

    #[test]
    fn collaps_edl_uses_utf8_byte_lengths_and_keeps_query_strings() {
        assert_eq!(
            collaps_edl("https://c/v.m3u8?token=a&b=1", Some("https://c/a.m3u8")),
            "edl://%28%https://c/v.m3u8?token=a&b=1;!new_stream;%16%https://c/a.m3u8"
        );
        assert_eq!(
            collaps_edl("https://c/v.m3u8", Some("https://c/аудио.m3u8")),
            "edl://%16%https://c/v.m3u8;!new_stream;%25%https://c/аудио.m3u8"
        );
        assert_eq!(collaps_edl("https://c/v.m3u8", None), "https://c/v.m3u8");
        assert_eq!(
            collaps_edl("https://c/v.m3u8", Some("  ")),
            "https://c/v.m3u8"
        );
    }

    #[test]
    fn collaps_lenient_json_accepts_single_quotes_trailing_commas_and_unicode() {
        let html = concat!(
            "makePlayer({playlist:{seasons:[{season:'2',episodes:[{",
            "episode:'3',hls:'https://c/e3.m3u8',title:'\\u0424\\u0438\\u043d\\u0430\\u043b',",
            "audio:{names:['A','B',],},},],},],}});"
        );
        let parsed = parse_collaps_make_player(html).expect("lenient parse");
        let episode = episode(&parsed, 0, 0);
        assert_eq!(parsed.seasons[0].number, 2);
        assert_eq!(episode.number, 3);
        assert_eq!(episode.title.as_deref(), Some("Финал"));
        assert_eq!(episode.audio_names, vec!["A", "B"]);
    }

    #[test]
    fn collaps_real_delivembd_movie_embed_parses_source() {
        // Real api.delivembd.ws embed (kp=858406) kept as an app unit-test
        // fixture: a movie source with 17 audio names and no `seasons`.
        let html = include_str!("../../../app/src/test/resources/custom/delivembd_matrix_301.html");
        let parsed = parse_collaps_make_player(html).expect("real matrix embed");

        assert!(parsed.seasons.is_empty());
        assert_eq!(parsed.movie_audio.len(), 17);
        assert_eq!(parsed.movie_audio[0], "Рус. Дублированный");
        assert_eq!(parsed.movie_audio[16], "Eng.Original");
        let hls = parsed.movie_hls.as_deref().expect("movie hls");
        assert!(hls.starts_with("https://hye1eaipby4w.interkh.com/07_28_26/"));
        assert!(hls.contains("/master.m3u8?"));
        assert_eq!(parsed.movie_mp4, None);
    }

    #[test]
    fn collaps_json_contract_has_player_url_and_mp4() {
        let html = "makePlayer({download:\"https://c/movie.mp4\",source:{hls:\"https://c/master.m3u8\"}});";
        let json = collaps_parse_json(html).expect("json");
        let value: Value = serde_json::from_str(&json).expect("valid json");
        assert_eq!(value["movieHls"], "https://c/master.m3u8");
        assert_eq!(value["movieMp4"], "https://c/movie.mp4");
        assert_eq!(value["playerUrl"], "https://c/master.m3u8");
        assert_eq!(value["mp4"], "https://c/movie.mp4");
        assert_eq!(
            value["qualities"],
            serde_json::json!({"Auto": "https://c/master.m3u8"})
        );
        assert_eq!(value["seasons"], serde_json::json!([]));
        assert_eq!(value["movieAudio"], serde_json::json!([]));
    }

    #[test]
    fn voidboost_embed_parses_voices_seasons_and_episodes() {
        let html = concat!(
            "<select name=\"translator\" onchange=\"x()\">",
            "<option value=\"0\" data-token=\"abc123\">Дубляж</option>",
            "<option value=\"1\" data-token=\"def456\">Многоголосый</option>",
            "</select>",
            "<select name=\"season\"><option value=\"1\">1 сезон</option><option value=\"2\">2 сезон</option><option value=\"1\">дубль</option></select>",
            "<select name=\"episode\"><option value=\"1\">Серия 1</option><option value=\"2\">Серия 2</option></select>"
        );
        let embed = parse_voidboost_embed(html);

        assert_eq!(embed.voices.len(), 2);
        assert_eq!(embed.voices[0].token, "abc123");
        assert_eq!(embed.voices[0].name, "Дубляж");
        assert_eq!(embed.voices[1].token, "def456");
        assert_eq!(embed.seasons, vec![1, 2]);
        assert_eq!(embed.episodes.len(), 2);
        assert_eq!(embed.episodes[0].number, 1);
        assert_eq!(embed.episodes[0].title.as_deref(), Some("Серия 1"));
    }

    #[test]
    fn voidboost_embed_ignores_tokenless_options_and_empty_labels() {
        let html = concat!(
            "<select name=\"translator\"><option value=\"0\">Выберите перевод</option>",
            "<option value=\"1\" data-token=\"tok\"></option></select>"
        );
        let embed = parse_voidboost_embed(html);
        assert_eq!(embed.voices.len(), 1);
        assert_eq!(embed.voices[0].token, "tok");
        assert_eq!(embed.voices[0].name, "Озвучка");
        assert!(embed.seasons.is_empty());
        assert!(embed.episodes.is_empty());
    }

    #[test]
    fn voidboost_decode_strips_separators_junk_and_prefix_phase() {
        let decoded =
            "[1080p]//s1.voidboost.tv/p/1/1/1080.mp4,[720p]//s1.voidboost.tv/p/1/1/720.mp4";
        let payload = format!(
            "xx{}",
            base64::engine::general_purpose::STANDARD.encode(decoded.as_bytes())
        );
        let junk = base64::engine::general_purpose::STANDARD.encode(b"@#");
        let raw = format!("#h{}//_//{}//_//{}", &payload[..12], junk, &payload[12..]);

        assert_eq!(decode_voidboost_file(&raw), decoded);
    }

    #[test]
    fn voidboost_decode_accepts_unpadded_base64_and_rejects_garbage() {
        // "ab" -> "YWI" without padding; Java's decoder accepts it.
        assert_eq!(decode_voidboost_file("xxYWI"), "ab");
        assert_eq!(decode_voidboost_file("not base64 at all"), "");
        assert_eq!(decode_voidboost_file("#h"), "");
    }

    #[test]
    fn voidboost_quality_chunks_keep_last_alternative_and_fold_ultra() {
        let ladder = parse_voidboost_quality_chunks(
            "[1080p]//s1/x/1080.mp4 or //s2/x/1080.mp4,[720p]//s1/x/720.mp4,[1080p Ultra]//s1/x/1080u.mp4",
        );
        assert_eq!(
            ladder,
            vec![
                ("1080p".to_string(), "https://s2/x/1080.mp4".to_string()),
                ("720p".to_string(), "https://s1/x/720.mp4".to_string()),
            ]
        );
        assert_eq!(
            voidboost_quality_chunks_json("[1080p]//a/1.mp4,[720p]//a/2.mp4"),
            r#"{"1080p":"https://a/1.mp4","720p":"https://a/2.mp4"}"#
        );
        assert_eq!(voidboost_quality_chunks_json("garbage"), "{}");
    }

    #[test]
    fn voidboost_quality_chunks_skip_malformed_entries() {
        assert_eq!(
            parse_voidboost_quality_chunks("garbage,[]x,[720p]ftp://x,[1080p]//a/1.mp4"),
            vec![("1080p".to_string(), "https://a/1.mp4".to_string())]
        );
        assert!(parse_voidboost_quality_chunks("").is_empty());
    }
}

#[cfg(test)]
mod fixture_tests {
    use super::*;
    use serde_json::Value;
    use std::collections::HashMap;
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
        serde_json::from_str(&read_fixture("parity/collaps/expected.json"))
            .expect("parity/collaps/expected.json должен быть валидным JSON")
    }

    #[test]
    fn collaps_make_player_fixtures_match_shared_golden() {
        let expected = load_expected();
        let fixtures = expected["parseCollapsMakePlayer"]
            .as_object()
            .expect("parseCollapsMakePlayer должен быть объектом");
        assert_eq!(fixtures.len(), 3, "ожидались 3 Collaps-фикстуры");

        for (name, want) in fixtures {
            let html = read_fixture(&format!("sources/collaps/{name}"));
            let parsed = parse_collaps_make_player(&html);
            if want["parsed"].as_bool() == Some(false) {
                assert!(parsed.is_none(), "{name}: ожидался None");
                assert!(
                    collaps_parse_json(&html).is_none(),
                    "{name}: collaps_parse_json должен вернуть None"
                );
                continue;
            }

            let parsed = parsed.unwrap_or_else(|| panic!("{name}: ожидался CollapsParse"));
            let actual = serde_json::to_value(&parsed).expect("CollapsParse сериализуется");
            assert_eq!(&actual, &want["value"], "{name}: parse_collaps_make_player");
            let json = collaps_parse_json(&html)
                .unwrap_or_else(|| panic!("{name}: collaps_parse_json вернул None"));
            let value: Value = serde_json::from_str(&json).expect("валидный JSON");
            assert_eq!(
                value["seasons"], want["value"]["seasons"],
                "{name}: collaps_parse_json seasons"
            );
            assert_eq!(
                value["movieHls"], want["value"]["movieHls"],
                "{name}: collaps_parse_json movieHls"
            );
            assert_eq!(
                value["movieAudio"], want["value"]["movieAudio"],
                "{name}: collaps_parse_json movieAudio"
            );
            assert_eq!(
                value["movieMp4"], want["value"]["movieMp4"],
                "{name}: collaps_parse_json movieMp4"
            );
        }
    }

    #[test]
    fn collaps_edl_fixtures_match_shared_golden() {
        let expected = load_expected();
        let cases = expected["collapsEdl"]
            .as_array()
            .expect("collapsEdl должен быть массивом");
        assert!(!cases.is_empty());
        for case in cases {
            let video = case["videoUrl"].as_str().expect("videoUrl");
            let audio = case["audioUrl"].as_str();
            let want = case["expected"].as_str().expect("expected");
            assert_eq!(
                collaps_edl(video, audio),
                want,
                "collaps_edl({video:?}, {audio:?})"
            );
        }

        let masters = expected["collapsMaster"]
            .as_object()
            .expect("collapsMaster объект");
        for (fixture, master) in masters {
            let audio_uris: Vec<&str> = master["audioUris"]
                .as_array()
                .map(|items| items.iter().filter_map(Value::as_str).collect())
                .unwrap_or_default();
            let variants: HashMap<&str, &str> = master["variants"]
                .as_array()
                .map(|pairs| {
                    pairs
                        .iter()
                        .filter_map(|pair| {
                            Some((pair.get(0)?.as_str()?, pair.get(1)?.as_str()?))
                        })
                        .collect()
                })
                .unwrap_or_default();
            let Some(ladders) = master["ladders"].as_object() else {
                continue;
            };
            for (audio_index, ladder) in ladders {
                let index: usize = audio_index.parse().expect("audio index");
                let audio = audio_uris
                    .get(index)
                    .copied()
                    .or_else(|| audio_uris.first().copied());
                for (quality, edl) in ladder.as_object().expect("ladder объект") {
                    let video = variants
                        .get(quality.as_str())
                        .unwrap_or_else(|| panic!("{fixture}: нет варианта {quality}"));
                    assert_eq!(
                        collaps_edl(video, audio),
                        edl.as_str().expect("edl строка"),
                        "{fixture}: audio={audio_index} {quality}"
                    );
                }
            }
        }
    }

    #[test]
    fn videocdn_files_fixtures_match_shared_golden() {
        let expected = load_expected();
        let cases = expected["videocdnFiles"]
            .as_object()
            .expect("videocdnFiles объект");
        assert_eq!(cases.len(), 3, "ожидались 3 VideoCDN-фикстуры");

        for (name, want) in cases {
            let fixture = read_fixture(&format!("sources/collaps/{name}"));
            let files_value = if name.ends_with(".html") {
                let marker = "id=\"files\" value=\"";
                let start = fixture
                    .find(marker)
                    .unwrap_or_else(|| panic!("{name}: не найден id=files"))
                    + marker.len();
                let rest = &fixture[start..];
                let end = rest
                    .find('"')
                    .unwrap_or_else(|| panic!("{name}: не закрыт value id=files"));
                let value = rest[..end].to_string();
                if let Some(prefix) = want["extractPrefix"].as_str() {
                    assert!(
                        value.starts_with(prefix),
                        "{name}: files value не начинается с {prefix:?}"
                    );
                }
                value
            } else {
                fixture
            };

            let files = crate::sources::videocdn::parse_files(&files_value);
            let expected_translations = want["perTranslation"]
                .as_array()
                .expect("perTranslation массив");
            assert_eq!(
                files.len(),
                expected_translations.len(),
                "{name}: количество переводов"
            );
            for (expected_translation, (actual_id, actual_folders)) in
                expected_translations.iter().zip(files.iter())
            {
                assert_eq!(
                    actual_id.as_str(),
                    expected_translation["translationId"]
                        .as_str()
                        .expect("translationId"),
                    "{name}: порядок переводов"
                );
                let expected_folders = expected_translation["folders"]
                    .as_array()
                    .expect("folders массив");
                assert_eq!(
                    actual_folders.len(),
                    expected_folders.len(),
                    "{name}: количество папок у {actual_id}"
                );
                for (expected_folder, (actual_key, actual_ladder)) in
                    expected_folders.iter().zip(actual_folders.iter())
                {
                    assert_eq!(
                        actual_key.as_str(),
                        expected_folder["folderKey"].as_str().expect("folderKey"),
                        "{name}: порядок папок у {actual_id}"
                    );
                    let expected_ladder: Vec<(String, String)> = expected_folder["ladder"]
                        .as_array()
                        .expect("ladder массив")
                        .iter()
                        .map(|pair| {
                            let row = pair.as_array().expect("пара качество/url");
                            (
                                row[0].as_str().expect("quality").to_string(),
                                row[1].as_str().expect("url").to_string(),
                            )
                        })
                        .collect();
                    assert_eq!(
                        actual_ladder, &expected_ladder,
                        "{name}: лестница {actual_id}/{actual_key}"
                    );
                }
            }
        }
    }
}

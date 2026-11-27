//! Platform-neutral native core for Kinoshka.
//!
//! The crate is intentionally dependency-light and exposes a tiny C ABI.
//! JVM targets (desktop and Android) can bind it through JNA/JNI, while
//! other platforms can reuse the same exported functions without changes.

mod download;
mod hls;
#[cfg(feature = "mpv")]
mod mpv;
mod proxy;
mod quality;
mod shiki;
mod sources;
mod title;
mod turbo;

pub use sources::{videocdn, videohub, webmaster};

#[cfg(feature = "jni")]
mod jni_bridge;

#[cfg(feature = "mpv")]
pub use mpv::{
    kino_mpv_api_version, kino_mpv_bind_android_jni, kino_mpv_command, kino_mpv_create,
    kino_mpv_destroy, kino_mpv_get_property_double, kino_mpv_get_property_node_json,
    kino_mpv_get_property_string, kino_mpv_initialize, kino_mpv_observe_property,
    kino_mpv_request_log_messages,
    kino_mpv_set_option_i64, kino_mpv_set_option_string, kino_mpv_set_property_string,
    kino_mpv_unobserve_property, kino_mpv_wait_event_json,
};
pub use proxy::{
    kino_proxy_base_url, kino_proxy_register, kino_proxy_start, kino_proxy_stop,
    kino_proxy_unregister, KinoStreamProxy,
};
pub use shiki::{ShikiIndex, ShikiMatch, ShikiQuery};
pub use turbo::{decode_turbo_config, extract_turbo_entries, extract_turbo_qualities, TurboEntry};

use indexmap::IndexMap;
use serde::Serialize;
use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::panic::{catch_unwind, AssertUnwindSafe};

const NULL_LABEL: u32 = u32::MAX;

/// Returns the crate version as a newly allocated NUL-terminated string.
#[no_mangle]
pub extern "C" fn kino_core_version() -> *mut c_char {
    string_to_c("0.1.0")
}

/// Decodes the first player config window from an obfuscated turbo blob.
/// Returns null when no config can be decoded.
#[no_mangle]
pub extern "C" fn kino_turbo_window(blob: *const c_char) -> *mut c_char {
    ffi_string(blob, decode_turbo_config)
}

/// Parses every merged (title, t1, quality ladder) entry from a turbo blob.
/// Output is a JSON array; empty array means "parsed, nothing found".
#[no_mangle]
pub extern "C" fn kino_turbo_entries(blob: *const c_char) -> *mut c_char {
    ffi_string(blob, |input| {
        serde_json::to_string(&extract_turbo_entries(input)).ok()
    })
}

/// Extracts the first window's quality ladder as an ordered JSON array of
/// `[label, url]` pairs. Order is preserved for the UI dropdown.
#[no_mangle]
pub extern "C" fn kino_turbo_qualities(blob: *const c_char) -> *mut c_char {
    ffi_string(blob, |input| {
        let pairs = extract_turbo_qualities(input);
        serde_json::to_string(&pairs).ok()
    })
}

struct VideocdnLadderJson<'a>(&'a [(String, String)]);

impl Serialize for VideocdnLadderJson<'_> {
    fn serialize<S>(&self, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: serde::Serializer,
    {
        // A custom map keeps the ladder order; serde_json's default
        // `Value::Object` would sort the keys alphabetically.
        use serde::ser::SerializeMap;
        let mut map = serializer.serialize_map(Some(self.0.len()))?;
        for (quality, url) in self.0 {
            map.serialize_entry(quality, url)?;
        }
        map.end()
    }
}

struct VideocdnFoldersJson<'a>(&'a IndexMap<String, Vec<(String, String)>>);

impl Serialize for VideocdnFoldersJson<'_> {
    fn serialize<S>(&self, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: serde::Serializer,
    {
        use serde::ser::SerializeMap;
        let mut map = serializer.serialize_map(Some(self.0.len()))?;
        for (folder_key, ladder) in self.0 {
            map.serialize_entry(folder_key, &VideocdnLadderJson(ladder))?;
        }
        map.end()
    }
}

struct OrderedLadderJson<'a>(&'a IndexMap<String, String>);

impl Serialize for OrderedLadderJson<'_> {
    fn serialize<S>(&self, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: serde::Serializer,
    {
        // IndexMap has no serde feature enabled in this crate; a custom map
        // serializer keeps the quality menu order from `parse_video`.
        use serde::ser::SerializeMap;
        let mut map = serializer.serialize_map(Some(self.0.len()))?;
        for (quality, url) in self.0 {
            map.serialize_entry(quality, url)?;
        }
        map.end()
    }
}

struct VideocdnFilesJson<'a>(&'a videocdn::VideocdnFiles);

impl Serialize for VideocdnFilesJson<'_> {
    fn serialize<S>(&self, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: serde::Serializer,
    {
        use serde::ser::SerializeMap;
        let mut map = serializer.serialize_map(Some(self.0.len()))?;
        for (translation_id, folders) in self.0 {
            map.serialize_entry(translation_id, &VideocdnFoldersJson(folders))?;
        }
        map.end()
    }
}

/// Parses the VideoCDN quality ladder into a JSON array of `[quality, url]`
/// pairs; malformed input yields `[]`. Free the result with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_videocdn_parse_quality_list(raw: *const c_char) -> *mut c_char {
    ffi_string(raw, |input| {
        serde_json::to_string(&videocdn::parse_quality_list(input)).ok()
    })
}

/// Parses the VideoCDN `files` attribute payload into
/// `{translationId: {folderKey: {quality: url}}}`. An empty object means
/// "parsed, nothing usable"; free the result with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_videocdn_parse_files(files_value: *const c_char) -> *mut c_char {
    ffi_string(files_value, |input| {
        serde_json::to_string(&VideocdnFilesJson(&videocdn::parse_files(input))).ok()
    })
}

/// Parses a `"season_episode"` folder key into `[season, episode]`, or null
/// when the key carries no such numbers. Free with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_videocdn_parse_folder_key(key: *const c_char) -> *mut c_char {
    ffi_string(key, |input| {
        videocdn::parse_folder_key(input).map(|(season, episode)| format!("[{season},{episode}]"))
    })
}

/// Parses an Alloha API catalog response into `SourceParse` JSON with camelCase
/// fields. Empty/malformed JSON and non-`success` statuses yield null; free a
/// non-null result with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_alloha_parse_catalog(kinopoisk_id: i32, json: *const c_char) -> *mut c_char {
    ffi_string(json, |input| {
        let root: serde_json::Value = serde_json::from_str(input).ok()?;
        serde_json::to_string(&sources::alloha::parse_catalog(kinopoisk_id, &root)?).ok()
    })
}

/// Returns 1 when `url` is an Alloha protected iframe page, 0 otherwise.
#[no_mangle]
pub extern "C" fn kino_alloha_is_iframe(url: *const c_char) -> i32 {
    ffi_i32(url, |input| {
        if sources::alloha::is_alloha_iframe(input) {
            1
        } else {
            0
        }
    })
}

/// Normalizes an Alloha translation name (`"не требуется"` -> `"Оригинал"`).
/// Returns an owned string; free it with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_alloha_normalize_name(raw: *const c_char) -> *mut c_char {
    ffi_string(raw, |input| {
        Some(sources::alloha::normalize_translation_name(input))
    })
}

/// Parses a VideoHUB playlist into `SourceParse` JSON with camelCase fields.
///
/// Series playlists become lazy `videohub://{vkId}` rows. Movie playlists carry
/// no signed URLs and need one network resolution per voice, so the pure parser
/// returns null for them; the Kotlin movie path stays authoritative. Malformed
/// JSON, a missing `items` array, or a mismatched `isSerial` also yield null.
/// Free a non-null result with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_videohub_parse_playlist(
    json: *const c_char,
    is_series: i32,
) -> *mut c_char {
    ffi_string(json, |input| {
        let root: serde_json::Value = serde_json::from_str(input).ok()?;
        let parse = sources::videohub::parse_playlist(&root, is_series != 0)?;
        serde_json::to_string(&parse).ok()
    })
}

/// Parses a VideoHUB `video/{vkId}` response into an ordered `{quality: url}`
/// ladder. Only `https://` sources are kept; an empty ladder yields null.
/// Free a non-null result with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_videohub_parse_video(json: *const c_char) -> *mut c_char {
    ffi_string(json, |input| {
        let root: serde_json::Value = serde_json::from_str(input).ok()?;
        let ladder = sources::videohub::parse_video(&root)?;
        serde_json::to_string(&OrderedLadderJson(&ladder)).ok()
    })
}

/// Returns 1 when `url` starts with `videohub://` ignoring ASCII case, 0
/// otherwise. Mirrors `VideoHubApi.isLazyLink`.
#[no_mangle]
pub extern "C" fn kino_videohub_is_lazy(url: *const c_char) -> i32 {
    ffi_i32(url, |input| {
        if sources::videohub::is_lazy_link(input) {
            1
        } else {
            0
        }
    })
}

/// Parses the Collaps `makePlayer({...})` config into a JSON object with
/// camelCase fields: `seasons` (each with `episodes` -> `number`, `hls`,
/// `title`, `audioNames`, `audioOrder`, `mp4`), `movieHls`, `movieAudio`,
/// `movieMp4`, plus `playerUrl`/`mp4` convenience fields. Returns null for
/// foreign embeds and unbalanced configs. Free with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_collaps_parse_make_player(html: *const c_char) -> *mut c_char {
    ffi_string(html, sources::webmaster::collaps_parse_json)
}

/// Builds the two-stream mpv EDL (`edl://%len%video;!new_stream;%len%audio`).
/// A null/blank `audio` returns `video` unchanged; a null `video` returns null.
/// Free a non-null result with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_collaps_edl(video: *const c_char, audio: *const c_char) -> *mut c_char {
    ffi_string_pair(video, audio, |video, audio| {
        Some(sources::webmaster::collaps_edl(video, audio))
    })
}

/// Parses the Voidboost embed into JSON
/// `{voices:[{token,name}],seasons:[..],episodes:[{number,title}]}`.
/// Foreign/empty HTML yields empty arrays. Free with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_voidboost_parse_embed(html: *const c_char) -> *mut c_char {
    ffi_string(html, |input| {
        Some(sources::webmaster::voidboost_embed_json(input))
    })
}

/// Decodes the junk-salted Voidboost `file` blob (`#h` markers, `//_//`
/// separators, trash codes, 2-char phase shift, base64). Garbage yields an
/// empty string, mirroring the Kotlin `runCatching` fallback. Free with
/// [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_voidboost_decode_file(raw: *const c_char) -> *mut c_char {
    ffi_string(raw, |input| {
        Some(sources::webmaster::decode_voidboost_file(input))
    })
}

/// Parses decoded Voidboost chunks into an ordered JSON `{quality: url}`
/// object (last `or` alternative, `Ultra` labels folded). An empty object means
/// "parsed, nothing usable". Free with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_voidboost_parse_quality_chunks(decoded: *const c_char) -> *mut c_char {
    ffi_string(decoded, |input| {
        Some(sources::webmaster::voidboost_quality_chunks_json(input))
    })
}

// --- HDRezka ---------------------------------------------------------------

/// Parses a HDRezka search page into a JSON array of
/// `{title,url,year,kind}` hits. Free with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_hdrezka_search_hits(
    base: *const c_char,
    html: *const c_char,
) -> *mut c_char {
    ffi_string_pair(base, html, |base, html| {
        Some(sources::hdrezka::search_hits_json(base, html?))
    })
}

/// Parses a HDRezka title page into JSON `TitlePage` (postId, translators,
/// defaultTranslatorId, seasons, episodes). Null when no post id is present.
#[no_mangle]
pub extern "C" fn kino_hdrezka_title_page(
    url: *const c_char,
    html: *const c_char,
) -> *mut c_char {
    ffi_string_pair(url, html, |url, html| {
        sources::hdrezka::title_page_json(url, html?)
    })
}

/// Parses the translator list into JSON `[{id,name}]`.
#[no_mangle]
pub extern "C" fn kino_hdrezka_translators(html: *const c_char) -> *mut c_char {
    ffi_string(html, |input| Some(sources::hdrezka::translators_json(input)))
}

/// Returns the `data-post_id` / `initCDN*Events` post id.
#[no_mangle]
pub extern "C" fn kino_hdrezka_post_id(html: *const c_char) -> *mut c_char {
    ffi_string(html, sources::hdrezka::parse_post_id)
}

/// Returns the default translator id from `initCDN*Events`.
#[no_mangle]
pub extern "C" fn kino_hdrezka_default_translator(html: *const c_char) -> *mut c_char {
    ffi_string(html, sources::hdrezka::parse_default_translator)
}

/// Returns the season tabs as a JSON array of integers.
#[no_mangle]
pub extern "C" fn kino_hdrezka_seasons(html: *const c_char) -> *mut c_char {
    ffi_string(html, |input| Some(sources::hdrezka::seasons_json(input)))
}

/// Returns the episodes of `season` as JSON `[{season,number,title}]`.
#[no_mangle]
pub extern "C" fn kino_hdrezka_episodes(
    html: *const c_char,
    season: i32,
) -> *mut c_char {
    ffi_string(html, |input| {
        Some(sources::hdrezka::episodes_json(input, season))
    })
}

/// Parses the ajax `url` field into `{"playerUrl","ladder":[[q,url],...]}`.
#[no_mangle]
pub extern "C" fn kino_hdrezka_ladder_from_url(raw: *const c_char) -> *mut c_char {
    ffi_string(raw, sources::hdrezka::ladder_from_url_json)
}

/// Returns 1 when the HTML carries an Anubis challenge, 0 otherwise.
#[no_mangle]
pub extern "C" fn kino_hdrezka_is_anubis(html: *const c_char) -> i32 {
    ffi_i32(html, |input| {
        if sources::hdrezka::is_anubis_challenge(input) {
            1
        } else {
            0
        }
    })
}

/// Parses the Anubis challenge into JSON `{id,randomData,difficulty,basePrefix}`.
#[no_mangle]
pub extern "C" fn kino_hdrezka_anubis_challenge(html: *const c_char) -> *mut c_char {
    ffi_string(html, sources::hdrezka::anubis_challenge_json)
}

/// Solves the Anubis proof-of-work and returns `{"nonce","hash"}`.
///
/// # Safety
/// `random_data` must be null or a valid NUL-terminated UTF-8 string.
#[no_mangle]
pub unsafe extern "C" fn kino_hdrezka_solve_anubis(
    random_data: *const c_char,
    difficulty: i32,
    max_attempts: i64,
) -> *mut c_char {
    if random_data.is_null() {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: caller supplies a NUL-terminated string for this call.
        let input = unsafe { CStr::from_ptr(random_data) }.to_string_lossy();
        sources::hdrezka::solve_anubis_json(
            input.as_ref(),
            difficulty.max(0) as u32,
            max_attempts.max(0) as u64,
        )
    }));
    match result {
        Ok(Some(value)) => string_to_c(&value),
        _ => std::ptr::null_mut(),
    }
}

/// Builds the Anubis `pass-challenge` URL. Any null string returns null.
///
/// # Safety
/// Every string argument must be null or a valid NUL-terminated UTF-8 string.
#[no_mangle]
pub unsafe extern "C" fn kino_hdrezka_anubis_pass_url(
    base: *const c_char,
    base_prefix: *const c_char,
    id: *const c_char,
    hash_hex: *const c_char,
    nonce: i64,
    redir: *const c_char,
    elapsed_ms: i64,
) -> *mut c_char {
    if base.is_null()
        || base_prefix.is_null()
        || id.is_null()
        || hash_hex.is_null()
        || redir.is_null()
    {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: checked non-null; all point to NUL-terminated strings.
        let read = |ptr: *const c_char| unsafe { CStr::from_ptr(ptr) }
            .to_string_lossy()
            .into_owned();
        sources::hdrezka::anubis_pass_url(
            &read(base),
            &read(base_prefix),
            &read(id),
            &read(hash_hex),
            nonce.max(0) as u64,
            &read(redir),
            elapsed_ms.max(0) as u64,
        )
    }));
    match result {
        Ok(value) => string_to_c(&value),
        Err(_) => std::ptr::null_mut(),
    }
}

// --- Kodik -----------------------------------------------------------------

/// Parses Kodik candidates from either a `{"results":[...]}` object or a bare
/// item array into the camelCase candidate JSON consumed by `KodikNative.kt`.
#[no_mangle]
pub extern "C" fn kino_kodik_parse_candidates(source: *const c_char) -> *mut c_char {
    ffi_string(source, |input| {
        let trimmed = input.trim_start();
        let json = if trimmed.starts_with('[') {
            sources::kodik::parse_candidates_from_items_json(input)
        } else {
            sources::kodik::parse_candidates_json(input)
        };
        Some(json)
    })
}

/// Filters and ranks candidates for a `MoviePlaybackRequest` JSON.
#[no_mangle]
pub extern "C" fn kino_kodik_accepted_candidates(
    request_json: *const c_char,
    candidates_json: *const c_char,
    origin: *const c_char,
) -> *mut c_char {
    ffi_string_three(request_json, candidates_json, origin, |request, candidates, origin| {
        Some(sources::kodik::accepted_candidates_json(
            request, candidates, origin,
        ))
    })
}

/// Ranks candidates without the identity filter.
#[no_mangle]
pub extern "C" fn kino_kodik_rank(
    request_json: *const c_char,
    candidates_json: *const c_char,
) -> *mut c_char {
    ffi_string_pair(request_json, candidates_json, |request, candidates| {
        Some(sources::kodik::rank_json(request, candidates?))
    })
}

/// Kotlin-compatible `normalizeTitle` (lowercase, `ё`→`е`, punctuation
/// collapsed). Free with [`kino_string_free`].
#[no_mangle]
pub extern "C" fn kino_kodik_normalize_title(raw: *const c_char) -> *mut c_char {
    ffi_string(raw, |input| Some(sources::kodik::normalize_title(input)))
}

/// Kotlin-compatible IMDb id normalization (` TT0133093 ` → `tt0133093`).
#[no_mangle]
pub extern "C" fn kino_kodik_normalize_imdb(raw: *const c_char) -> *mut c_char {
    ffi_string(raw, |input| sources::kodik::normalize_imdb(Some(input)))
}

// --- Generic embed (custom / ddbb) -----------------------------------------

/// Parses an arbitrary embed page (turbo or Collaps/Venom) into SourceParse
/// JSON. All string arguments except `headers_json` are required.
///
/// # Safety
/// Every pointer must be a valid NUL-terminated UTF-8 string.
#[no_mangle]
pub unsafe extern "C" fn kino_generic_embed_parse(
    source_name: *const c_char,
    dub_id_prefix: *const c_char,
    embed_url: *const c_char,
    html: *const c_char,
    headers_json: *const c_char,
) -> *mut c_char {
    if source_name.is_null()
        || dub_id_prefix.is_null()
        || embed_url.is_null()
        || html.is_null()
        || headers_json.is_null()
    {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: checked non-null; all point to NUL-terminated strings.
        let read = |ptr: *const c_char| unsafe { CStr::from_ptr(ptr) }
            .to_string_lossy()
            .into_owned();
        sources::generic_embed::parse_generic_embed(
            &read(source_name),
            &read(dub_id_prefix),
            &read(embed_url),
            &read(html),
            &read(headers_json),
        )
    }));
    match result {
        Ok(Some(value)) => string_to_c(&value),
        _ => std::ptr::null_mut(),
    }
}

/// Parses a non-turbo Collaps/Venom embed into SourceParse JSON.
///
/// # Safety
/// Every pointer must be a valid NUL-terminated UTF-8 string.
#[no_mangle]
pub unsafe extern "C" fn kino_generic_embed_collaps(
    type_name: *const c_char,
    headers_json: *const c_char,
    qualities_json: *const c_char,
    html: *const c_char,
) -> *mut c_char {
    if type_name.is_null()
        || headers_json.is_null()
        || qualities_json.is_null()
        || html.is_null()
    {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: checked non-null; all point to NUL-terminated strings.
        let read = |ptr: *const c_char| unsafe { CStr::from_ptr(ptr) }
            .to_string_lossy()
            .into_owned();
        sources::generic_embed::collaps_embed_parse(
            &read(type_name),
            &read(headers_json),
            &read(qualities_json),
            &read(html),
        )
    }));
    match result {
        Ok(Some(value)) => string_to_c(&value),
        _ => std::ptr::null_mut(),
    }
}

/// Extracts `{headers,qualities}` from an embed page without building tracks.
#[no_mangle]
pub extern "C" fn kino_generic_embed_extract(
    html: *const c_char,
    embed_url: *const c_char,
) -> *mut c_char {
    ffi_string_pair(html, embed_url, |html, embed_url| {
        let (headers, qualities) =
            sources::generic_embed::extract_from_embed(html, embed_url?)?;
        let mut root = serde_json::Map::new();
        root.insert(
            "headers".to_string(),
            serde_json::Value::Object(
                headers
                    .into_iter()
                    .map(|(key, value)| (key, serde_json::Value::String(value)))
                    .collect(),
            ),
        );
        root.insert(
            "qualities".to_string(),
            serde_json::Value::Object(
                qualities
                    .into_iter()
                    .map(|(key, value)| (key, serde_json::Value::String(value)))
                    .collect(),
            ),
        );
        serde_json::to_string(&serde_json::Value::Object(root)).ok()
    })
}

// --- SourceParse merge/rank ------------------------------------------------

/// Merges a JSON array of `SourceParse` objects into one catalog-shaped parse.
#[no_mangle]
pub extern "C" fn kino_source_parse_merge(parses_json: *const c_char) -> *mut c_char {
    ffi_string(parses_json, |input| {
        Some(sources::source_parse::merged_json(input))
    })
}

/// Maps voice-row titles to the first parse's `sourceName` as JSON.
#[no_mangle]
pub extern "C" fn kino_source_parse_translation_sources(
    parses_json: *const c_char
) -> *mut c_char {
    ffi_string(parses_json, |input| {
        Some(sources::source_parse::translation_sources_json(input))
    })
}

/// Parses a master playlist into `[[quality,url],...]`, best bitrate per height
/// and descending heights.
#[no_mangle]
pub extern "C" fn kino_source_parse_hls_ladder(
    body: *const c_char,
    master_url: *const c_char,
) -> *mut c_char {
    ffi_string_pair(body, master_url, |body, base| {
        Some(sources::source_parse::hls_ladder_json(body, base?))
    })
}

/// Parses turbo's `file` field into `[[quality,url],...]`.
#[no_mangle]
pub extern "C" fn kino_source_parse_ladder(file_field: *const c_char) -> *mut c_char {
    ffi_string(file_field, |input| {
        Some(sources::source_parse::ladder_json(input))
    })
}

// --- HLS downloads ---------------------------------------------------------

/// Picks the variant URL from a master playlist, honouring an optional quality
/// cap. Null for an unparseable/empty master.
///
/// # Safety
/// All string arguments must be null or valid NUL-terminated UTF-8 strings;
/// `preferred_quality` may be null.
#[no_mangle]
pub unsafe extern "C" fn kino_download_pick_variant(
    master_body: *const c_char,
    base_url: *const c_char,
    preferred_quality: *const c_char,
) -> *mut c_char {
    if master_body.is_null() || base_url.is_null() {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: checked non-null; strings are NUL-terminated for this call.
        let master = unsafe { CStr::from_ptr(master_body) }.to_string_lossy();
        let base = unsafe { CStr::from_ptr(base_url) }.to_string_lossy();
        let preferred = if preferred_quality.is_null() {
            None
        } else {
            Some(unsafe { CStr::from_ptr(preferred_quality) }.to_string_lossy())
        };
        download::pick_variant(master.as_ref(), base.as_ref(), preferred.as_deref())
    }));
    match result {
        Ok(Some(value)) => string_to_c(&value),
        _ => std::ptr::null_mut(),
    }
}

/// Parses a master playlist into `[{url,height,bandwidth}]` variant JSON.
#[no_mangle]
pub extern "C" fn kino_download_variants(
    master_body: *const c_char,
    base_url: *const c_char,
) -> *mut c_char {
    ffi_string_pair(master_body, base_url, |master, base| {
        Some(download::variants_json(master, base?))
    })
}

/// Parses a media playlist into camelCase segment JSON (range/key/map/IV).
#[no_mangle]
pub extern "C" fn kino_download_segments(
    body: *const c_char,
    base_url: *const c_char,
) -> *mut c_char {
    ffi_string_pair(body, base_url, |body, base| {
        Some(download::segments_json(body, base?))
    })
}

/// Builds the local VOD playlist from `[[name,duration],...]` JSON.
#[no_mangle]
pub extern "C" fn kino_download_local_playlist(
    init_name: *const c_char,
    written_json: *const c_char,
) -> *mut c_char {
    ffi_string_pair(written_json, init_name, |written, init| {
        let rows: Vec<(String, f64)> = serde_json::from_str(written).ok()?;
        Some(download::build_local_playlist(init, &rows))
    })
}

/// AES-128-CBC/PKCS7 decrypt. Returns a newly allocated byte buffer and writes
/// its length to `out_len`; free with [`kino_bytes_free`]. Null on bad key/IV
/// length, ciphertext length, or padding.
///
/// # Safety
/// `cipher`/`key`/`iv` must be readable for their stated lengths, and `out_len`
/// must be a valid writable pointer.
#[no_mangle]
pub unsafe extern "C" fn kino_download_aes_decrypt(
    cipher: *const u8,
    cipher_len: u32,
    key: *const u8,
    iv: *const u8,
    out_len: *mut u32,
) -> *mut u8 {
    if cipher.is_null() || key.is_null() || iv.is_null() || out_len.is_null() {
        return std::ptr::null_mut();
    }
    unsafe { *out_len = 0 };
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: callers pass readable buffers of the documented lengths.
        let cipher = unsafe { std::slice::from_raw_parts(cipher, cipher_len as usize) };
        let key = unsafe { std::slice::from_raw_parts(key, 16) };
        let iv = unsafe { std::slice::from_raw_parts(iv, 16) };
        let key: [u8; 16] = key.try_into().ok()?;
        let iv: [u8; 16] = iv.try_into().ok()?;
        download::aes_128_cbc_decrypt(cipher, &key, &iv)
    }));
    match result {
        Ok(Some(bytes)) => {
            let boxed = bytes.into_boxed_slice();
            let len = boxed.len();
            // SAFETY: out_len is a valid writable pointer per the contract.
            unsafe { *out_len = len as u32 };
            Box::into_raw(boxed) as *mut u8
        }
        _ => std::ptr::null_mut(),
    }
}

// --- Anime core (AniLiberty + Kodik) ---------------------------------------

/// Parses AniLiberty release episodes into camelCase episode JSON.
#[no_mangle]
pub extern "C" fn kino_anime_aniliberty_episodes(release_json: *const c_char) -> *mut c_char {
    ffi_string(release_json, |input| {
        Some(sources::anime_core::episodes_json(input))
    })
}

/// Parses AniLiberty opening/ending timings keyed by episode number.
#[no_mangle]
pub extern "C" fn kino_anime_aniliberty_skips(release_json: *const c_char) -> *mut c_char {
    ffi_string(release_json, |input| {
        Some(sources::anime_core::skips_json(input))
    })
}

/// Decodes the `stable`/`unstable` Kodik token bundle into a JSON array.
#[no_mangle]
pub extern "C" fn kino_anime_kodik_tokens(body: *const c_char) -> *mut c_char {
    ffi_string(body, |input| {
        Some(
            serde_json::to_string(&sources::anime_core::parse_kodik_tokens(input))
                .unwrap_or_else(|_| "[]".to_string()),
        )
    })
}

/// Decodes one reversed-halves base64 Kodik token.
#[no_mangle]
pub extern "C" fn kino_anime_kodik_decode_token(value: *const c_char) -> *mut c_char {
    ffi_string(value, |input| {
        Some(sources::anime_core::decode_kodik_token(input))
    })
}

/// ROT/base64-decodes one Kodik URL.
#[no_mangle]
pub extern "C" fn kino_anime_kodik_decode_url(value: *const c_char) -> *mut c_char {
    ffi_string(value, |input| {
        Some(sources::anime_core::decode_kodik_url(input))
    })
}

/// Extracts Kodik quality links into `[[quality,url],...]` JSON.
#[no_mangle]
pub extern "C" fn kino_anime_kodik_links(body: *const c_char) -> *mut c_char {
    ffi_string(body, |input| {
        Some(sources::anime_core::kodik_links_json(input))
    })
}

/// Extracts serial episodes from one Kodik search item into episode JSON.
#[no_mangle]
pub extern "C" fn kino_anime_kodik_episodes(item_json: *const c_char) -> *mut c_char {
    ffi_string(item_json, |input| {
        Some(sources::anime_core::kodik_episodes_json(input))
    })
}

// --- Rutracker -------------------------------------------------------------

/// Parses a Rutracker search page into camelCase `TorrentLink` JSON.
#[no_mangle]
pub extern "C" fn kino_rutracker_tracker(
    html: *const c_char,
    base_url: *const c_char,
) -> *mut c_char {
    ffi_string_pair(html, base_url, |html, base| {
        Some(sources::rutracker::tracker_json(html, base?))
    })
}

/// Extracts the logged-in username, if the page carries one.
#[no_mangle]
pub extern "C" fn kino_rutracker_username(html: *const c_char) -> *mut c_char {
    ffi_string(html, sources::rutracker::parse_username)
}

/// Returns 1 for the login form, 0 otherwise.
#[no_mangle]
pub extern "C" fn kino_rutracker_is_login(html: *const c_char) -> i32 {
    ffi_i32(html, |input| {
        if sources::rutracker::is_login_page(input) {
            1
        } else {
            0
        }
    })
}

// --- Anixart ---------------------------------------------------------------

/// Parses `/episode/{release}` responders into sorted dubber JSON.
#[no_mangle]
pub extern "C" fn kino_anixart_dubbers(response_json: *const c_char) -> *mut c_char {
    ffi_string(response_json, |input| {
        Some(sources::anixart::dubbers_json(input))
    })
}

/// Parses official source rows into `[{id,name}]` JSON.
#[no_mangle]
pub extern "C" fn kino_anixart_sources(response_json: *const c_char) -> *mut c_char {
    ffi_string(response_json, |input| {
        Some(sources::anixart::sources_json(input))
    })
}

/// Parses one `/episode/updates/{release}/{page}` response for `dubber_id`.
#[no_mangle]
pub extern "C" fn kino_anixart_sources_updates(
    response_json: *const c_char,
    dubber_id: i32,
) -> *mut c_char {
    ffi_string(response_json, |input| {
        Some(sources::anixart::sources_updates_json(input, dubber_id))
    })
}

/// Parses an episode listing into sorted/deduped episode JSON.
#[no_mangle]
pub extern "C" fn kino_anixart_episodes(response_json: *const c_char) -> *mut c_char {
    ffi_string(response_json, |input| {
        Some(sources::anixart::episodes_json(input))
    })
}

/// Parses a signed target response, falling back to `fallback_position`.
#[no_mangle]
pub extern "C" fn kino_anixart_target(
    response_json: *const c_char,
    fallback_position: i32,
) -> *mut c_char {
    ffi_string(response_json, |input| {
        Some(sources::anixart::target_episode_json(input, fallback_position))
    })
}

/// Merges per-source episode JSON into `{episodes,bestQuality}`.
#[no_mangle]
pub extern "C" fn kino_anixart_union(per_source_json: *const c_char) -> *mut c_char {
    ffi_string(per_source_json, |input| {
        Some(sources::anixart::union_episodes_json(input))
    })
}

/// Orders sources so Kodik hosts resolve last.
#[no_mangle]
pub extern "C" fn kino_anixart_order_sources(sources_json: *const c_char) -> *mut c_char {
    ffi_string(sources_json, |input| {
        Some(sources::anixart::order_sources_json(input))
    })
}

// --- Smarthard -------------------------------------------------------------

/// Parses a shikivideos API array into camelCase record JSON.
#[no_mangle]
pub extern "C" fn kino_smarthard_records(body: *const c_char) -> *mut c_char {
    ffi_string(body, |input| {
        Some(sources::smarthard::records_json(input))
    })
}

/// Groups camelCase record JSON into Kotlin-shaped rows with best record per
/// episode and ordered resolve candidates.
#[no_mangle]
pub extern "C" fn kino_smarthard_groups(records_json: *const c_char) -> *mut c_char {
    ffi_string(records_json, |input| {
        Some(sources::smarthard::groups_json(input))
    })
}

// --- ShikimoriVideo --------------------------------------------------------

/// Parses a cvh playlist response into `{title,items}`. A blank body is the
/// licensed/hentai 204 answer and yields an empty item list.
#[no_mangle]
pub extern "C" fn kino_shikimori_playlist(body: *const c_char) -> *mut c_char {
    ffi_string(body, |input| {
        Some(sources::shikimori_video::playlist_json(Some(input)))
    })
}

/// Parses master-playlist variants into an ordered `[[quality,url],...]` array,
/// resolving relative URIs against `master_url`.
#[no_mangle]
pub extern "C" fn kino_shikimori_master_variants(
    master_body: *const c_char,
    master_url: *const c_char,
) -> *mut c_char {
    ffi_string_pair(master_body, master_url, |body, url| {
        let pairs =
            sources::shikimori_video::parse_master_variants_with_base(body, url?);
        serde_json::to_string(&pairs).ok()
    })
}

// --- Stremio ---------------------------------------------------------------

/// Parses a Stremio addon manifest into the five fields Kotlin keeps
/// (`id`, `version`, `name`, `hasMovieStream`, `hasSeriesStream`,
/// `hasSeriesMeta`). Null for malformed JSON or a missing id.
#[no_mangle]
pub extern "C" fn kino_stremio_manifest(raw: *const c_char) -> *mut c_char {
    ffi_string(raw, |input| {
        let manifest = sources::stremio::parse_manifest(input)?;
        let has_movie_stream = manifest.has_movie_stream();
        let has_series_stream = manifest.has_series_stream();
        let has_series_meta = manifest.has_series_meta();
        serde_json::to_string(&serde_json::json!({
            "id": manifest.id,
            "version": manifest.version,
            "name": manifest.name,
            "hasMovieStream": has_movie_stream,
            "hasSeriesStream": has_series_stream,
            "hasSeriesMeta": has_series_meta,
        }))
        .ok()
    })
}

/// Parses `{meta:{videos:[...]}}` into a JSON array of numbered episodes.
#[no_mangle]
pub extern "C" fn kino_stremio_meta_videos(raw: *const c_char) -> *mut c_char {
    ffi_string(raw, |input| {
        Some(sources::stremio::meta_videos_json(input))
    })
}

/// Parses a Stremio streams response into `{streams:[...],total:skipped}`.
#[no_mangle]
pub extern "C" fn kino_stremio_streams(raw: *const c_char) -> *mut c_char {
    ffi_string(raw, |input| Some(sources::stremio::streams_json(input)))
}

/// Extracts `behaviorHints.proxyHeaders.request` into a JSON object.
#[no_mangle]
pub extern "C" fn kino_stremio_proxy_headers(stream_json: *const c_char) -> *mut c_char {
    ffi_string(stream_json, |input| {
        let mut map = serde_json::Map::new();
        for (key, value) in sources::stremio::proxy_request_headers(input) {
            map.insert(key, serde_json::Value::String(value));
        }
        serde_json::to_string(&map).ok()
    })
}

// --- AniStar ---------------------------------------------------------------

/// Parses an AniStar player page into JSON episodes (`number`, `label`,
/// `qualities`, derived `url`/`quality`). Null preserves the Kotlin null
/// semantics for "no playlist / no episode object".
#[no_mangle]
pub extern "C" fn kino_anistar_episodes(
    body: *const c_char,
    base: *const c_char,
) -> *mut c_char {
    ffi_string_pair(body, base, |body, base| {
        sources::anistar::episodes_json(body, base?)
    })
}

/// Extracts the DLE torrent block into JSON torrents.
#[no_mangle]
pub extern "C" fn kino_anistar_torrents(
    article_body: *const c_char,
    base: *const c_char,
) -> *mut c_char {
    ffi_string_pair(article_body, base, |body, base| {
        Some(sources::anistar::torrents_json(body, base?))
    })
}

/// Binary variant of [`kino_turbo_entries`]: avoids JSON encode/decode on the
/// JVM hot path. Format (little-endian):
///
/// ```text
/// u32 count
/// count × {
///   u32 title_len, title bytes,
///   u32 label_len (0xFFFFFFFF = null), label bytes,
///   u32 ladder_len,
///   ladder_len × { u32 quality_len, quality bytes, u32 url_len, url bytes }
/// }
/// ```
///
/// `out_len` receives the buffer length. Free with [`kino_bytes_free`].
#[no_mangle]
pub extern "C" fn kino_turbo_entries_bin(blob: *const c_char, out_len: *mut u32) -> *mut u8 {
    ffi_binary(blob, out_len, |input| Some(turbo_entries_bytes(input)))
}

/// Binary variant of [`kino_turbo_qualities`], same pair encoding as the
/// ladder in [`kino_turbo_entries_bin`].
#[no_mangle]
pub extern "C" fn kino_turbo_qualities_bin(blob: *const c_char, out_len: *mut u32) -> *mut u8 {
    ffi_binary(blob, out_len, |input| Some(turbo_qualities_bytes(input)))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ShikiMatchOut {
    entry_ids: Vec<u32>,
    level: String,
}

/// Builds the Shikimori offline index from a JSON bundle.
///
/// The returned handle owns all maps; free it with [`kino_shiki_index_free`].
///
/// # Safety
/// `json` must point to at least `len` readable bytes for the duration of the call.
#[no_mangle]
pub unsafe extern "C" fn kino_shiki_index_create(json: *const u8, len: u32) -> *mut ShikiIndex {
    if json.is_null() || len == 0 {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: caller passes a readable buffer of `len` bytes for this call.
        let bytes = unsafe { std::slice::from_raw_parts(json, len as usize) };
        ShikiIndex::parse(bytes)
    }));
    match result {
        Ok(Some(index)) => Box::into_raw(Box::new(index)),
        _ => std::ptr::null_mut(),
    }
}

/// Matches one prepared release query against a native index.
///
/// `query_json` is `{"norms":[...],"solids":[...],"cores":[...]}`; the result is
/// `{"entryIds":[..],"level":"full"}` or null. Free the result with
/// [`kino_string_free`].
///
/// # Safety
/// `handle` must be a live handle from [`kino_shiki_index_create`], and
/// `query_json` must be a valid NUL-terminated UTF-8 string.
#[no_mangle]
pub unsafe extern "C" fn kino_shiki_index_match(
    handle: *mut ShikiIndex,
    query_json: *const c_char,
) -> *mut c_char {
    if handle.is_null() || query_json.is_null() {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: handle comes from kino_shiki_index_create and stays alive
        // until kino_shiki_index_free; query is a valid NUL-terminated string.
        let index = unsafe { &*handle };
        let query_text = unsafe { CStr::from_ptr(query_json) }.to_string_lossy();
        let query: ShikiQuery = serde_json::from_str(query_text.as_ref()).ok()?;
        let matched = index.match_titles(&query)?;
        serde_json::to_string(&ShikiMatchOut {
            entry_ids: matched.entry_ids,
            level: matched.level,
        })
        .ok()
    }));
    match result {
        Ok(Some(value)) => string_to_c(&value),
        _ => std::ptr::null_mut(),
    }
}

/// Frees an index handle returned by [`kino_shiki_index_create`].
///
/// # Safety
/// `handle` must be null or a handle returned by this library.
#[no_mangle]
pub unsafe extern "C" fn kino_shiki_index_free(handle: *mut ShikiIndex) {
    if !handle.is_null() {
        drop(Box::from_raw(handle));
    }
}

/// Frees a byte buffer returned by `kino_*_bin`.
///
/// # Safety
/// `ptr` and `len` must match a buffer returned by this library.
#[no_mangle]
pub unsafe extern "C" fn kino_bytes_free(ptr: *mut u8, len: u32) {
    if !ptr.is_null() {
        let slice = std::ptr::slice_from_raw_parts_mut(ptr, len as usize);
        drop(Box::from_raw(slice));
    }
}

/// Frees a string previously returned by this library.
///
/// # Safety
/// `ptr` must be null or a pointer returned by one of the `kino_*` functions.
#[no_mangle]
pub unsafe extern "C" fn kino_string_free(ptr: *mut c_char) {
    if !ptr.is_null() {
        drop(CString::from_raw(ptr));
    }
}

pub(crate) fn turbo_entries_bytes(input: &str) -> Vec<u8> {
    let entries = extract_turbo_entries(input);
    let mut out = Vec::with_capacity(entries.len() * 256);
    write_u32(&mut out, entries.len() as u32);
    for entry in &entries {
        write_str(&mut out, &entry.raw_title);
        match &entry.label {
            Some(label) => write_str(&mut out, label),
            None => write_u32(&mut out, NULL_LABEL),
        }
        write_u32(&mut out, entry.ladder.len() as u32);
        for (quality, url) in &entry.ladder {
            write_str(&mut out, quality);
            write_str(&mut out, url);
        }
    }
    out
}

pub(crate) fn turbo_qualities_bytes(input: &str) -> Vec<u8> {
    let pairs = extract_turbo_qualities(input);
    let mut out = Vec::with_capacity(pairs.len() * 64);
    write_u32(&mut out, pairs.len() as u32);
    for (quality, url) in &pairs {
        write_str(&mut out, quality);
        write_str(&mut out, url);
    }
    out
}

fn write_u32(out: &mut Vec<u8>, value: u32) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn write_str(out: &mut Vec<u8>, value: &str) {
    write_u32(out, value.len() as u32);
    out.extend_from_slice(value.as_bytes());
}

fn ffi_binary(
    blob: *const c_char,
    out_len: *mut u32,
    f: impl FnOnce(&str) -> Option<Vec<u8>>,
) -> *mut u8 {
    if blob.is_null() || out_len.is_null() {
        return std::ptr::null_mut();
    }
    // SAFETY: same contract as ffi_string; out_len is a valid writable pointer.
    unsafe { *out_len = 0 };
    let result = catch_unwind(AssertUnwindSafe(|| {
        let input = unsafe { CStr::from_ptr(blob) }.to_string_lossy();
        f(input.as_ref())
    }));
    match result {
        Ok(Some(bytes)) => {
            let boxed = bytes.into_boxed_slice();
            let len = boxed.len();
            unsafe { *out_len = len as u32 };
            Box::into_raw(boxed) as *mut u8
        }
        _ => std::ptr::null_mut(),
    }
}

pub(crate) fn string_to_c(value: &str) -> *mut c_char {
    CString::new(value)
        .map(CString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

fn ffi_string(blob: *const c_char, f: impl FnOnce(&str) -> Option<String>) -> *mut c_char {
    if blob.is_null() {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: the caller guarantees a valid NUL-terminated pointer, the
        // same contract every JNI/JNA string parameter has.
        let input = unsafe { CStr::from_ptr(blob) }.to_string_lossy();
        f(input.as_ref())
    }));
    match result {
        Ok(Some(value)) => string_to_c(&value),
        _ => std::ptr::null_mut(),
    }
}

/// [`ffi_string`] with a second optional argument; null means "absent".
fn ffi_string_pair(
    first: *const c_char,
    second: *const c_char,
    f: impl FnOnce(&str, Option<&str>) -> Option<String>,
) -> *mut c_char {
    if first.is_null() {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: same NUL-terminated string contract as ffi_string; the
        // second pointer is only dereferenced when non-null.
        let first = unsafe { CStr::from_ptr(first) }.to_string_lossy();
        let second = if second.is_null() {
            None
        } else {
            Some(unsafe { CStr::from_ptr(second) }.to_string_lossy())
        };
        f(first.as_ref(), second.as_deref())
    }));
    match result {
        Ok(Some(value)) => string_to_c(&value),
        _ => std::ptr::null_mut(),
    }
}

/// [`ffi_string`] with a second and third required string argument.
fn ffi_string_three(
    first: *const c_char,
    second: *const c_char,
    third: *const c_char,
    f: impl FnOnce(&str, &str, &str) -> Option<String>,
) -> *mut c_char {
    if first.is_null() || second.is_null() || third.is_null() {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: the caller guarantees three NUL-terminated UTF-8 pointers.
        let first = unsafe { CStr::from_ptr(first) }.to_string_lossy();
        let second = unsafe { CStr::from_ptr(second) }.to_string_lossy();
        let third = unsafe { CStr::from_ptr(third) }.to_string_lossy();
        f(first.as_ref(), second.as_ref(), third.as_ref())
    }));
    match result {
        Ok(Some(value)) => string_to_c(&value),
        _ => std::ptr::null_mut(),
    }
}

fn ffi_i32(blob: *const c_char, f: impl FnOnce(&str) -> i32) -> i32 {
    if blob.is_null() {
        return 0;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: same NUL-terminated string contract as ffi_string.
        let input = unsafe { CStr::from_ptr(blob) }.to_string_lossy();
        f(input.as_ref())
    }));
    result.unwrap_or(0)
}

#[cfg(test)]
mod videocdn_ffi_tests {
    use super::*;

    fn call(call: impl FnOnce(*const c_char) -> *mut c_char, input: &str) -> Option<String> {
        let input = CString::new(input).ok()?;
        let ptr = call(input.as_ptr());
        if ptr.is_null() {
            return None;
        }
        // SAFETY: every kino_videocdn_* function returns an owned C string
        // freed exactly once with kino_string_free.
        let value = unsafe { CStr::from_ptr(ptr) }
            .to_string_lossy()
            .into_owned();
        unsafe { kino_string_free(ptr) };
        Some(value)
    }

    #[test]
    fn quality_list_empty_and_garbage_inputs_are_empty_arrays() {
        assert_eq!(
            call(|ptr| kino_videocdn_parse_quality_list(ptr), "").as_deref(),
            Some("[]")
        );
        assert_eq!(
            call(|ptr| kino_videocdn_parse_quality_list(ptr), "not a ladder").as_deref(),
            Some("[]")
        );
        assert_eq!(
            call(
                |ptr| kino_videocdn_parse_quality_list(ptr),
                "[1080p]//h/x.mp4 or https://mirror/x.mp4"
            )
            .as_deref(),
            Some(r#"[["1080p","https://h/x.mp4"]]"#)
        );
    }

    #[test]
    fn files_empty_and_garbage_inputs_are_empty_objects() {
        assert_eq!(
            call(|ptr| kino_videocdn_parse_files(ptr), "").as_deref(),
            Some("{}")
        );
        assert_eq!(
            call(|ptr| kino_videocdn_parse_files(ptr), "{not json").as_deref(),
            Some("{}")
        );
        assert_eq!(
            call(|ptr| kino_videocdn_parse_files(ptr), "[]").as_deref(),
            Some("{}")
        );
    }

    #[test]
    fn files_c_abi_emits_nested_object_with_ordered_ladder() {
        let inner = serde_json::json!([
            {"id": "", "file": "[1080p]//h/a.mp4,[720p]//h/b.mp4"}
        ])
        .to_string();
        let outer = serde_json::json!({ "42": inner }).to_string();
        let encoded = outer.replace('"', "&quot;");

        assert_eq!(
            call(|ptr| kino_videocdn_parse_files(ptr), &encoded).as_deref(),
            Some(r#"{"42":{"":{"1080p":"https://h/a.mp4","720p":"https://h/b.mp4"}}}"#)
        );
    }

    #[test]
    fn folder_key_returns_json_pair_or_null() {
        assert_eq!(
            call(|ptr| kino_videocdn_parse_folder_key(ptr), "1_2").as_deref(),
            Some("[1,2]")
        );
        assert_eq!(
            call(|ptr| kino_videocdn_parse_folder_key(ptr), "movie"),
            None
        );
        assert_eq!(
            call(|ptr| kino_videocdn_parse_folder_key(ptr), "1_2_3"),
            None
        );
        assert_eq!(call(|ptr| kino_videocdn_parse_folder_key(ptr), ""), None);
    }

    #[test]
    fn null_pointers_are_rejected_without_panicking() {
        assert!(kino_videocdn_parse_quality_list(std::ptr::null()).is_null());
        assert!(kino_videocdn_parse_files(std::ptr::null()).is_null());
        assert!(kino_videocdn_parse_folder_key(std::ptr::null()).is_null());
    }
}

#[cfg(test)]
mod alloha_ffi_tests {
    use super::*;
    use serde_json::Value;

    fn call(call: impl FnOnce(*const c_char) -> *mut c_char, input: &str) -> Option<String> {
        let input = CString::new(input).ok()?;
        let ptr = call(input.as_ptr());
        if ptr.is_null() {
            return None;
        }
        // SAFETY: every kino_alloha_* string function returns an owned C string
        // freed exactly once with kino_string_free.
        let value = unsafe { CStr::from_ptr(ptr) }
            .to_string_lossy()
            .into_owned();
        unsafe { kino_string_free(ptr) };
        Some(value)
    }

    fn parse(input: &str) -> Option<Value> {
        let json = call(|ptr| kino_alloha_parse_catalog(42, ptr), input)?;
        serde_json::from_str(&json).ok()
    }

    #[test]
    fn parse_catalog_series_emits_camel_case_source_parse() {
        let input = serde_json::json!({
            "status": "success",
            "data": {
                "seasons": {
                    "1": {
                        "season": 1,
                        "episodes": {
                            "1": {
                                "episode": 1,
                                "title": "Pilot",
                                "translation": {
                                    "0": {
                                        "translation": "не требуется",
                                        "iframe": "https://stravers.live/player/orig"
                                    },
                                    "10": {
                                        "translation": "AniDUB",
                                        "iframe": "https://stravers.live/player/10"
                                    }
                                }
                            }
                        }
                    }
                }
            }
        })
        .to_string();

        let value = parse(&input).expect("series catalog JSON");
        assert_eq!(value["sourceName"], "Alloha");
        assert_eq!(value["url"], "https://stravers.live/player/orig");
        assert_eq!(value["headers"], serde_json::json!({}));
        assert_eq!(
            value["qualities"]["Auto"],
            "https://stravers.live/player/orig"
        );
        assert_eq!(value["voiceRows"].as_array().unwrap().len(), 2);
        assert_eq!(value["voiceRows"][0][0], "Оригинал");
        assert_eq!(value["voiceRows"][1][0], "AniDUB");

        let tracks = value["tracks"].as_array().expect("tracks array");
        assert_eq!(tracks.len(), 2);
        assert_eq!(tracks[0]["dubId"], "alloha|0");
        assert_eq!(tracks[0]["dubTitle"], "Оригинал");
        assert_eq!(tracks[0]["seasonNumber"], 1);
        assert_eq!(tracks[0]["episodeNumber"], 1);
        assert_eq!(tracks[0]["title"], "Pilot");
        assert_eq!(tracks[0]["playerUrl"], "https://stravers.live/player/orig");
        assert_eq!(tracks[1]["dubId"], "alloha|10");
        assert_eq!(tracks[1]["dubTitle"], "AniDUB");
        assert!(value["ladders"].is_object());
        assert!(value["headersByUrl"].is_object());
    }

    #[test]
    fn parse_catalog_movie_fallback_exposes_one_voice_row() {
        let input = serde_json::json!({
            "status": "success",
            "data": {"iframe": "https://stravers.live/movie", "name": "Фильм"}
        })
        .to_string();

        let value = parse(&input).expect("movie catalog JSON");
        assert_eq!(value["url"], "https://stravers.live/movie");
        assert_eq!(
            value["voiceRows"],
            serde_json::json!([["Фильм", "https://stravers.live/movie"]])
        );
        assert_eq!(value["tracks"], serde_json::json!([]));
        assert_eq!(
            value["qualities"],
            serde_json::json!({"Auto": "https://stravers.live/movie"})
        );
    }

    #[test]
    fn parse_catalog_rejects_error_status_and_garbage() {
        assert!(parse(r#"{"status":"error"}"#).is_none());
        assert!(parse(r#"{"status":"success","data":{}}"#).is_none());
        assert!(parse("not json").is_none());
        assert!(parse("").is_none());
        assert!(parse("null").is_none());
        assert!(kino_alloha_parse_catalog(1, std::ptr::null()).is_null());
    }

    #[test]
    fn iframe_detection_matches_rust_parser() {
        let token = CString::new("https://host/player?token_movie=abc&id=1").unwrap();
        let stravers = CString::new("https://stravers.live/player/1").unwrap();
        let media = CString::new("https://cdn.example/video.m3u8").unwrap();

        assert_eq!(kino_alloha_is_iframe(token.as_ptr()), 1);
        assert_eq!(kino_alloha_is_iframe(stravers.as_ptr()), 1);
        assert_eq!(kino_alloha_is_iframe(media.as_ptr()), 0);
        assert_eq!(kino_alloha_is_iframe(std::ptr::null()), 0);
    }

    #[test]
    fn normalize_name_returns_owned_utf8_string() {
        assert_eq!(
            call(|ptr| kino_alloha_normalize_name(ptr), "не требуется").as_deref(),
            Some("Оригинал")
        );
        assert_eq!(
            call(|ptr| kino_alloha_normalize_name(ptr), "  ").as_deref(),
            Some("Оригинал")
        );
        assert_eq!(
            call(|ptr| kino_alloha_normalize_name(ptr), "AniDUB").as_deref(),
            Some("AniDUB")
        );
        assert!(kino_alloha_normalize_name(std::ptr::null()).is_null());
    }
}

#[cfg(test)]
mod webmaster_ffi_tests {
    use super::*;
    use serde_json::Value;

    fn call(call: impl FnOnce(*const c_char) -> *mut c_char, input: &str) -> Option<String> {
        let input = CString::new(input).ok()?;
        let ptr = call(input.as_ptr());
        if ptr.is_null() {
            return None;
        }
        // SAFETY: every kino_collaps_*/kino_voidboost_* string function returns
        // an owned C string freed exactly once with kino_string_free.
        let value = unsafe { CStr::from_ptr(ptr) }
            .to_string_lossy()
            .into_owned();
        unsafe { kino_string_free(ptr) };
        Some(value)
    }

    fn parse_collaps(input: &str) -> Option<Value> {
        let json = call(|ptr| kino_collaps_parse_make_player(ptr), input)?;
        serde_json::from_str(&json).ok()
    }

    #[test]
    fn collaps_c_abi_emits_camel_case_seasons() {
        let html = concat!(
            "makePlayer({playlist:{seasons:[{season:3,episodes:[",
            "{episode:7,hls:\"https://c/e7.m3u8\",title:\"Финал\",audio:{order:[2],names:[\"Дубляж\"]},download:\"https://c/e7.mp4\"}",
            "]}]}});"
        );
        let value = parse_collaps(html).expect("collaps JSON");

        assert_eq!(value["movieHls"], Value::Null);
        // Kotlin's movie fallback scans the whole page, so the first
        // `download:` field wins even when it belongs to an episode.
        assert_eq!(value["movieMp4"], "https://c/e7.mp4");
        assert_eq!(value["playerUrl"], "https://c/e7.mp4");
        assert_eq!(value["seasons"][0]["number"], 3);
        let episode = &value["seasons"][0]["episodes"][0];
        assert_eq!(episode["number"], 7);
        assert_eq!(episode["hls"], "https://c/e7.m3u8");
        assert_eq!(episode["title"], "Финал");
        assert_eq!(episode["audioNames"], serde_json::json!(["Дубляж"]));
        assert_eq!(episode["audioOrder"], serde_json::json!([2]));
        assert_eq!(episode["mp4"], "https://c/e7.mp4");
    }

    #[test]
    fn collaps_c_abi_movie_exposes_player_url_and_mp4() {
        let html = "makePlayer({download:\"https://c/movie.mp4\",source:{hls:\"https://c/master.m3u8\"}});";
        let value = parse_collaps(html).expect("collaps movie JSON");
        assert_eq!(value["playerUrl"], "https://c/master.m3u8");
        assert_eq!(value["mp4"], "https://c/movie.mp4");
        assert_eq!(value["qualities"]["Auto"], "https://c/master.m3u8");
        assert_eq!(value["movieAudio"], serde_json::json!([]));
        assert!(parse_collaps("<html>no player</html>").is_none());
        assert!(kino_collaps_parse_make_player(std::ptr::null()).is_null());
    }

    #[test]
    fn collaps_edl_c_abi_handles_optional_audio() {
        let video = CString::new("https://c/v.m3u8?token=a&b=1").unwrap();
        let audio = CString::new("https://c/a.m3u8").unwrap();
        assert_eq!(
            call(|_| kino_collaps_edl(video.as_ptr(), audio.as_ptr()), "").as_deref(),
            Some("edl://%28%https://c/v.m3u8?token=a&b=1;!new_stream;%16%https://c/a.m3u8")
        );
        assert_eq!(
            call(|_| kino_collaps_edl(video.as_ptr(), std::ptr::null()), "").as_deref(),
            Some("https://c/v.m3u8?token=a&b=1")
        );
        assert!(kino_collaps_edl(std::ptr::null(), std::ptr::null()).is_null());
    }

    #[test]
    fn voidboost_embed_c_abi_emits_voices_and_seasons() {
        let html = concat!(
            "<select name=\"translator\"><option value=\"0\" data-token=\"abc123\">Дубляж</option></select>",
            "<select name=\"season\"><option value=\"1\">1</option><option value=\"1\">dup</option></select>",
            "<select name=\"episode\"><option value=\"2\">Серия 2</option></select>"
        );
        let json = call(|ptr| kino_voidboost_parse_embed(ptr), html).expect("embed JSON");
        let value: Value = serde_json::from_str(&json).expect("valid JSON");
        assert_eq!(value["voices"][0]["token"], "abc123");
        assert_eq!(value["voices"][0]["name"], "Дубляж");
        assert_eq!(value["seasons"], serde_json::json!([1]));
        assert_eq!(value["episodes"][0]["number"], 2);
        assert_eq!(value["episodes"][0]["title"], "Серия 2");

        let empty =
            call(|ptr| kino_voidboost_parse_embed(ptr), "<html></html>").expect("empty embed JSON");
        assert_eq!(empty, r#"{"voices":[],"seasons":[],"episodes":[]}"#);
    }

    #[test]
    fn voidboost_decode_and_chunks_c_abi() {
        assert_eq!(
            call(|ptr| kino_voidboost_decode_file(ptr), "xxYWI").as_deref(),
            Some("ab")
        );
        assert_eq!(
            call(|ptr| kino_voidboost_decode_file(ptr), "not base64").as_deref(),
            Some("")
        );
        assert_eq!(
            call(
                |ptr| kino_voidboost_parse_quality_chunks(ptr),
                "[1080p]//a/1.mp4 or //b/1.mp4,[720p Ultra]//a/2.mp4"
            )
            .as_deref(),
            Some(r#"{"1080p":"https://b/1.mp4","720p":"https://a/2.mp4"}"#)
        );
        assert_eq!(
            call(|ptr| kino_voidboost_parse_quality_chunks(ptr), "garbage").as_deref(),
            Some("{}")
        );
        assert!(kino_voidboost_parse_embed(std::ptr::null()).is_null());
        assert!(kino_voidboost_decode_file(std::ptr::null()).is_null());
        assert!(kino_voidboost_parse_quality_chunks(std::ptr::null()).is_null());
    }
}

#[cfg(test)]
mod videohub_ffi_tests {
    use super::*;
    use serde_json::Value;

    fn call(call: impl FnOnce(*const c_char) -> *mut c_char, input: &str) -> Option<String> {
        let input = CString::new(input).ok()?;
        let ptr = call(input.as_ptr());
        if ptr.is_null() {
            return None;
        }
        // SAFETY: every kino_videohub_* string function returns an owned C
        // string freed exactly once with kino_string_free.
        let value = unsafe { CStr::from_ptr(ptr) }
            .to_string_lossy()
            .into_owned();
        unsafe { kino_string_free(ptr) };
        Some(value)
    }

    fn parse_series(input: &str) -> Option<Value> {
        let json = call(|ptr| kino_videohub_parse_playlist(ptr, 1), input)?;
        serde_json::from_str(&json).ok()
    }

    fn parse_video(input: &str) -> Option<Value> {
        let json = call(|ptr| kino_videohub_parse_video(ptr), input)?;
        serde_json::from_str(&json).ok()
    }

    #[test]
    fn parse_playlist_series_emits_camel_case_source_parse() {
        let input = serde_json::json!({
            "isSerial": true,
            "items": [
                {
                    "vkId": "v1",
                    "season": 1,
                    "episode": 1,
                    "voiceStudio": "AniDUB",
                    "voiceType": "Многоголосый"
                },
                {
                    "vkId": "v2",
                    "season": 1,
                    "episode": 2,
                    "voiceStudio": "",
                    "voiceType": "не требуется"
                }
            ]
        })
        .to_string();

        let value = parse_series(&input).expect("series playlist JSON");
        assert_eq!(value["sourceName"], "VideoHub");
        assert_eq!(value["url"], "videohub://v1");
        assert_eq!(value["headers"]["User-Agent"], sources::videohub::USER_AGENT);
        assert_eq!(
            value["qualities"],
            serde_json::json!({"Auto": "videohub://v1"})
        );
        assert_eq!(
            value["voiceRows"],
            serde_json::json!([
                ["AniDUB • Многоголосый", "videohub://v1"],
                ["Оригинал", "videohub://v2"]
            ])
        );
        let tracks = value["tracks"].as_array().expect("tracks array");
        assert_eq!(tracks.len(), 2);
        assert_eq!(tracks[0]["dubId"], "videohub|AniDUB|Многоголосый");
        assert_eq!(tracks[0]["dubTitle"], "AniDUB • Многоголосый");
        assert_eq!(tracks[0]["seasonNumber"], 1);
        assert_eq!(tracks[0]["episodeNumber"], 1);
        assert_eq!(tracks[0]["title"], Value::Null);
        assert_eq!(tracks[0]["playerUrl"], "videohub://v1");
        assert_eq!(tracks[1]["dubId"], "videohub||не требуется");
        assert_eq!(value["ladders"], serde_json::json!({}));
        assert_eq!(
            value["headersByUrl"]["videohub://v1"]["User-Agent"],
            sources::videohub::USER_AGENT
        );
    }

    #[test]
    fn parse_playlist_rejects_movies_and_garbage() {
        let movie = serde_json::json!({
            "isSerial": false,
            "items": [{"vkId": "v1"}]
        })
        .to_string();
        assert!(call(|ptr| kino_videohub_parse_playlist(ptr, 0), &movie).is_none());
        assert!(call(|ptr| kino_videohub_parse_playlist(ptr, 1), &movie).is_none());
        assert!(parse_series("not json").is_none());
        assert!(parse_series("{}").is_none());
        assert!(kino_videohub_parse_playlist(std::ptr::null(), 1).is_null());
    }

    #[test]
    fn parse_video_emits_ordered_ladder() {
        let input = serde_json::json!({
            "sources": {
                "mpeg2kUrl": "https://cdn/2160.mp4",
                "mpeg4kUrl": "https://cdn/1440.mp4",
                "mpegQhdUrl": "https://cdn/1440-alt.mp4",
                "mpegFullHdUrl": "http://cdn/1080.mp4",
                "mpegHighUrl": "https://cdn/720.mp4"
            }
        })
        .to_string();

        let value = parse_video(&input).expect("video ladder JSON");
        assert_eq!(
            value,
            serde_json::json!({
                "2160p": "https://cdn/2160.mp4",
                "1440p": "https://cdn/1440.mp4",
                "720p": "https://cdn/720.mp4"
            })
        );
        assert_eq!(
            call(|ptr| kino_videohub_parse_video(ptr), &input).as_deref(),
            Some(r#"{"2160p":"https://cdn/2160.mp4","1440p":"https://cdn/1440.mp4","720p":"https://cdn/720.mp4"}"#)
        );
        assert!(parse_video(r#"{"sources":{}}"#).is_none());
        assert!(parse_video("not json").is_none());
        assert!(kino_videohub_parse_video(std::ptr::null()).is_null());
    }

    #[test]
    fn lazy_detection_is_case_insensitive() {
        let lazy = CString::new("VIDEOHUB://123").unwrap();
        let lazy_lower = CString::new("videohub://123").unwrap();
        let media = CString::new("https://cdn.example/video.m3u8").unwrap();
        assert_eq!(kino_videohub_is_lazy(lazy.as_ptr()), 1);
        assert_eq!(kino_videohub_is_lazy(lazy_lower.as_ptr()), 1);
        assert_eq!(kino_videohub_is_lazy(media.as_ptr()), 0);
        assert_eq!(kino_videohub_is_lazy(std::ptr::null()), 0);
    }
}

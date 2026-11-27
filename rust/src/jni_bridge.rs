//! Thin JNI surface for Android.
//!
//! The desktop path uses JNA against the C ABI; Android uses JNI directly so
//! the app does not need the JNA Android runtime. Both paths call exactly the
//! same parser and binary codec.
//!
//! Kotlin counterpart: `hd.kinoshka.app.data.source.AndroidRustCore`.

use crate::proxy::KinoStreamProxy;
use crate::{
    decode_turbo_config, turbo_entries_bytes, turbo_qualities_bytes, ShikiIndex, ShikiQuery,
};
use jni::objects::{JByteArray, JClass, JObjectArray, JString, JValue};
use jni::sys::{jboolean, jbyteArray, jdouble, jint, jlong, jobject, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde::Serialize;
use std::ffi::{CStr, CString};
use std::panic::{catch_unwind, AssertUnwindSafe};

#[cfg(feature = "mpv")]
use crate::{
    kino_mpv_bind_android_jni, kino_mpv_command, kino_mpv_create, kino_mpv_destroy,
    kino_mpv_get_property_double, kino_mpv_get_property_node_json, kino_mpv_get_property_string,
    kino_mpv_initialize, kino_mpv_observe_property, kino_mpv_request_log_messages,
    kino_mpv_set_option_i64, kino_mpv_set_option_string, kino_mpv_set_property_string,
    kino_mpv_unobserve_property, kino_mpv_wait_event_json, kino_string_free,
};
#[cfg(feature = "mpv")]
use jni::objects::GlobalRef;
#[cfg(feature = "mpv")]
use std::collections::HashMap;
#[cfg(feature = "mpv")]
use std::os::raw::c_void;
#[cfg(feature = "mpv")]
use std::sync::{Mutex, OnceLock};

fn with_input<T>(
    env: &mut JNIEnv<'_>,
    blob: &JString<'_>,
    block: impl FnOnce(&str) -> T,
) -> Option<T> {
    catch_unwind(AssertUnwindSafe(|| {
        let input: String = env.get_string(blob).ok()?.into();
        Some(block(input.as_str()))
    }))
    .ok()
    .flatten()
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeTurboWindow(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    blob: JString<'_>,
) -> jstring {
    let decoded = with_input(&mut env, &blob, decode_turbo_config);
    match decoded.flatten() {
        Some(value) => env
            .new_string(value)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeTurboEntries(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    blob: JString<'_>,
) -> jbyteArray {
    let bytes = with_input(&mut env, &blob, turbo_entries_bytes);
    bytes_to_array(&mut env, bytes)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeTurboQualities(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    blob: JString<'_>,
) -> jbyteArray {
    let bytes = with_input(&mut env, &blob, turbo_qualities_bytes);
    bytes_to_array(&mut env, bytes)
}

/// Calls one `kino_videocdn_*` C ABI function and copies its owned result into
/// a Java string. The C allocation is always released through
/// `kino_string_free`, including on the `new_string` failure path.
fn videocdn_string(
    env: &mut JNIEnv<'_>,
    input: &JString<'_>,
    call: impl FnOnce(*const std::os::raw::c_char) -> *mut std::os::raw::c_char,
) -> jstring {
    let json = with_input(env, input, |value| {
        let value = CString::new(value).ok()?;
        let ptr = call(value.as_ptr());
        if ptr.is_null() {
            return None;
        }
        // SAFETY: the C ABI returns an owned NUL-terminated UTF-8 string.
        let output = unsafe { CStr::from_ptr(ptr) }
            .to_string_lossy()
            .into_owned();
        // SAFETY: matching deallocator for every kino_* string result.
        unsafe { crate::kino_string_free(ptr) };
        Some(output)
    });
    match json.flatten() {
        Some(value) => env
            .new_string(value)
            .map(|string| string.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeVideocdnParseQualityList(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    raw: JString<'_>,
) -> jstring {
    videocdn_string(&mut env, &raw, |ptr| {
        crate::kino_videocdn_parse_quality_list(ptr)
    })
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeVideocdnParseFiles(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    files_value: JString<'_>,
) -> jstring {
    videocdn_string(&mut env, &files_value, |ptr| {
        crate::kino_videocdn_parse_files(ptr)
    })
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeVideocdnParseFolderKey(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key: JString<'_>,
) -> jstring {
    videocdn_string(&mut env, &key, |ptr| {
        crate::kino_videocdn_parse_folder_key(ptr)
    })
}

// --- Alloha -----------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAllohaParseCatalog(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    kinopoisk_id: jint,
    json: JString<'_>,
) -> jstring {
    // Same owned-string contract as the VideoCDN wrappers above.
    videocdn_string(&mut env, &json, |ptr| {
        crate::kino_alloha_parse_catalog(kinopoisk_id, ptr)
    })
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAllohaIsIframe(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    url: JString<'_>,
) -> jboolean {
    let result = with_input(&mut env, &url, |value| {
        let value = CString::new(value).ok()?;
        Some(crate::kino_alloha_is_iframe(value.as_ptr()) != 0)
    });
    match result.flatten() {
        Some(true) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAllohaNormalizeName(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    raw: JString<'_>,
) -> jstring {
    videocdn_string(&mut env, &raw, |ptr| crate::kino_alloha_normalize_name(ptr))
}

// --- VideoHub ---------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeVideohubParsePlaylist(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    json: JString<'_>,
    is_series: jboolean,
) -> jstring {
    // Same owned-string contract as the VideoCDN/Alloha wrappers above.
    videocdn_string(&mut env, &json, |ptr| {
        crate::kino_videohub_parse_playlist(ptr, is_series as i32)
    })
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeVideohubParseVideo(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    json: JString<'_>,
) -> jstring {
    videocdn_string(&mut env, &json, |ptr| crate::kino_videohub_parse_video(ptr))
}

/// Reads a Java string into a NUL-terminated buffer; `None` on embedded NUL.
fn read_c_string(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Option<CString> {
    let text: String = env.get_string(value).ok()?.into();
    CString::new(text).ok()
}

/// Copies an owned C string into a Java string and releases the C allocation.
fn owned_string_result(env: &mut JNIEnv<'_>, pointer: *mut std::os::raw::c_char) -> jstring {
    if pointer.is_null() {
        return std::ptr::null_mut();
    }
    // SAFETY: every `kino_*` string result is an owned NUL-terminated UTF-8 string.
    let text = unsafe { CStr::from_ptr(pointer) }
        .to_string_lossy()
        .into_owned();
    // SAFETY: matching deallocator for every kino_* string result.
    unsafe { crate::kino_string_free(pointer) };
    env.new_string(text)
        .map(|value| value.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

// --- HDRezka ---------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeHdrezkaSearchHits(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    base: JString<'_>,
    html: JString<'_>,
) -> jstring {
    let (Some(base), Some(html)) = (
        read_c_string(&mut env, &base),
        read_c_string(&mut env, &html),
    ) else {
        return std::ptr::null_mut();
    };
    let pointer = crate::kino_hdrezka_search_hits(base.as_ptr(), html.as_ptr());
    owned_string_result(&mut env, pointer)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeHdrezkaTitlePage(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    url: JString<'_>,
    html: JString<'_>,
) -> jstring {
    let (Some(url), Some(html)) = (
        read_c_string(&mut env, &url),
        read_c_string(&mut env, &html),
    ) else {
        return std::ptr::null_mut();
    };
    let pointer = crate::kino_hdrezka_title_page(url.as_ptr(), html.as_ptr());
    owned_string_result(&mut env, pointer)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeHdrezkaTranslators(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
) -> jstring {
    let Some(html) = read_c_string(&mut env, &html) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_hdrezka_translators(html.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeHdrezkaPostId(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
) -> jstring {
    let Some(html) = read_c_string(&mut env, &html) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_hdrezka_post_id(html.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeHdrezkaDefaultTranslator(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
) -> jstring {
    let Some(html) = read_c_string(&mut env, &html) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_hdrezka_default_translator(html.as_ptr()),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeHdrezkaSeasons(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
) -> jstring {
    let Some(html) = read_c_string(&mut env, &html) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_hdrezka_seasons(html.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeHdrezkaEpisodes(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
    season: jint,
) -> jstring {
    let Some(html) = read_c_string(&mut env, &html) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_hdrezka_episodes(html.as_ptr(), season),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeHdrezkaLadderFromUrl(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    raw: JString<'_>,
) -> jstring {
    let Some(raw) = read_c_string(&mut env, &raw) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_hdrezka_ladder_from_url(raw.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeHdrezkaIsAnubis(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
) -> jboolean {
    let Some(html) = read_c_string(&mut env, &html) else {
        return JNI_FALSE;
    };
    if crate::kino_hdrezka_is_anubis(html.as_ptr()) != 0 {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeHdrezkaAnubisChallenge(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
) -> jstring {
    let Some(html) = read_c_string(&mut env, &html) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_hdrezka_anubis_challenge(html.as_ptr()),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeHdrezkaSolveAnubis(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    random_data: JString<'_>,
    difficulty: jint,
    max_attempts: jint,
) -> jstring {
    let Some(random_data) = read_c_string(&mut env, &random_data) else {
        return std::ptr::null_mut();
    };
    // SAFETY: `random_data` is a live NUL-terminated CString for this call.
    let pointer = unsafe {
        crate::kino_hdrezka_solve_anubis(
            random_data.as_ptr(),
            difficulty,
            i64::from(max_attempts),
        )
    };
    owned_string_result(&mut env, pointer)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeHdrezkaAnubisPassUrl(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    base: JString<'_>,
    base_prefix: JString<'_>,
    id: JString<'_>,
    hash_hex: JString<'_>,
    nonce: jlong,
    redir: JString<'_>,
    elapsed_ms: jlong,
) -> jstring {
    let (
        Some(base),
        Some(base_prefix),
        Some(id),
        Some(hash_hex),
        Some(redir),
    ) = (
        read_c_string(&mut env, &base),
        read_c_string(&mut env, &base_prefix),
        read_c_string(&mut env, &id),
        read_c_string(&mut env, &hash_hex),
        read_c_string(&mut env, &redir),
    )
    else {
        return std::ptr::null_mut();
    };
    // SAFETY: all string buffers are live and NUL-terminated for this call.
    let pointer = unsafe {
        crate::kino_hdrezka_anubis_pass_url(
            base.as_ptr(),
            base_prefix.as_ptr(),
            id.as_ptr(),
            hash_hex.as_ptr(),
            nonce,
            redir.as_ptr(),
            elapsed_ms,
        )
    };
    owned_string_result(&mut env, pointer)
}

// --- Kodik -----------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeKodikParseCandidates(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    source: JString<'_>,
) -> jstring {
    let Some(source) = read_c_string(&mut env, &source) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_kodik_parse_candidates(source.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeKodikAcceptedCandidates(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    request_json: JString<'_>,
    candidates_json: JString<'_>,
    origin: JString<'_>,
) -> jstring {
    let (Some(request), Some(candidates), Some(origin)) = (
        read_c_string(&mut env, &request_json),
        read_c_string(&mut env, &candidates_json),
        read_c_string(&mut env, &origin),
    ) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_kodik_accepted_candidates(
            request.as_ptr(),
            candidates.as_ptr(),
            origin.as_ptr(),
        ),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeKodikRank(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    request_json: JString<'_>,
    candidates_json: JString<'_>,
) -> jstring {
    let (Some(request), Some(candidates)) = (
        read_c_string(&mut env, &request_json),
        read_c_string(&mut env, &candidates_json),
    ) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_kodik_rank(request.as_ptr(), candidates.as_ptr()),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeKodikNormalizeTitle(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    raw: JString<'_>,
) -> jstring {
    let Some(raw) = read_c_string(&mut env, &raw) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_kodik_normalize_title(raw.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeKodikNormalizeImdb(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    raw: JString<'_>,
) -> jstring {
    if raw.is_null() {
        return std::ptr::null_mut();
    }
    let Some(raw) = read_c_string(&mut env, &raw) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_kodik_normalize_imdb(raw.as_ptr()))
}

// --- Generic embed (custom / ddbb) -----------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeGenericEmbedParse(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    source_name: JString<'_>,
    dub_id_prefix: JString<'_>,
    embed_url: JString<'_>,
    html: JString<'_>,
    headers_json: JString<'_>,
) -> jstring {
    let (Some(source_name), Some(dub_id_prefix), Some(embed_url), Some(html), Some(headers)) = (
        read_c_string(&mut env, &source_name),
        read_c_string(&mut env, &dub_id_prefix),
        read_c_string(&mut env, &embed_url),
        read_c_string(&mut env, &html),
        read_c_string(&mut env, &headers_json),
    ) else {
        return std::ptr::null_mut();
    };
    // SAFETY: all buffers are live NUL-terminated CStrings for this call.
    let pointer = unsafe {
        crate::kino_generic_embed_parse(
            source_name.as_ptr(),
            dub_id_prefix.as_ptr(),
            embed_url.as_ptr(),
            html.as_ptr(),
            headers.as_ptr(),
        )
    };
    owned_string_result(&mut env, pointer)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeGenericEmbedCollaps(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    type_name: JString<'_>,
    headers_json: JString<'_>,
    qualities_json: JString<'_>,
    html: JString<'_>,
) -> jstring {
    let (Some(type_name), Some(headers), Some(qualities), Some(html)) = (
        read_c_string(&mut env, &type_name),
        read_c_string(&mut env, &headers_json),
        read_c_string(&mut env, &qualities_json),
        read_c_string(&mut env, &html),
    ) else {
        return std::ptr::null_mut();
    };
    // SAFETY: all buffers are live NUL-terminated CStrings for this call.
    let pointer = unsafe {
        crate::kino_generic_embed_collaps(
            type_name.as_ptr(),
            headers.as_ptr(),
            qualities.as_ptr(),
            html.as_ptr(),
        )
    };
    owned_string_result(&mut env, pointer)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeGenericEmbedExtract(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
    embed_url: JString<'_>,
) -> jstring {
    let (Some(html), Some(embed_url)) = (
        read_c_string(&mut env, &html),
        read_c_string(&mut env, &embed_url),
    ) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_generic_embed_extract(html.as_ptr(), embed_url.as_ptr()),
    )
}

// --- SourceParse merge/rank ------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeSourceParseMerge(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    parses_json: JString<'_>,
) -> jstring {
    let Some(parses_json) = read_c_string(&mut env, &parses_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_source_parse_merge(parses_json.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeSourceParseTranslationSources(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    parses_json: JString<'_>,
) -> jstring {
    let Some(parses_json) = read_c_string(&mut env, &parses_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_source_parse_translation_sources(parses_json.as_ptr()),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeSourceParseHlsLadder(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    body: JString<'_>,
    master_url: JString<'_>,
) -> jstring {
    let (Some(body), Some(master_url)) = (
        read_c_string(&mut env, &body),
        read_c_string(&mut env, &master_url),
    ) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_source_parse_hls_ladder(body.as_ptr(), master_url.as_ptr()),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeSourceParseLadder(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    file_field: JString<'_>,
) -> jstring {
    let Some(file_field) = read_c_string(&mut env, &file_field) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_source_parse_ladder(file_field.as_ptr()),
    )
}

// --- HLS downloads ---------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeDownloadPickVariant(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    master_body: JString<'_>,
    base_url: JString<'_>,
    preferred_quality: JString<'_>,
) -> jstring {
    let (Some(master), Some(base)) = (
        read_c_string(&mut env, &master_body),
        read_c_string(&mut env, &base_url),
    ) else {
        return std::ptr::null_mut();
    };
    let preferred = if preferred_quality.is_null() {
        None
    } else {
        read_c_string(&mut env, &preferred_quality)
    };
    let pointer = match preferred {
        Some(preferred) => {
            // SAFETY: all buffers are live NUL-terminated CStrings.
            unsafe {
                crate::kino_download_pick_variant(
                    master.as_ptr(),
                    base.as_ptr(),
                    preferred.as_ptr(),
                )
            }
        }
        None => unsafe {
            crate::kino_download_pick_variant(
                master.as_ptr(),
                base.as_ptr(),
                std::ptr::null(),
            )
        },
    };
    owned_string_result(&mut env, pointer)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeDownloadSegments(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    body: JString<'_>,
    base_url: JString<'_>,
) -> jstring {
    let (Some(body), Some(base)) = (
        read_c_string(&mut env, &body),
        read_c_string(&mut env, &base_url),
    ) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_download_segments(body.as_ptr(), base.as_ptr()),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeDownloadLocalPlaylist(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    init_name: JString<'_>,
    written_json: JString<'_>,
) -> jstring {
    let Some(written) = read_c_string(&mut env, &written_json) else {
        return std::ptr::null_mut();
    };
    let init = if init_name.is_null() {
        None
    } else {
        read_c_string(&mut env, &init_name)
    };
    let pointer = match init {
        Some(init) => crate::kino_download_local_playlist(init.as_ptr(), written.as_ptr()),
        None => crate::kino_download_local_playlist(std::ptr::null(), written.as_ptr()),
    };
    owned_string_result(&mut env, pointer)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeDownloadDecrypt(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    cipher: JByteArray<'_>,
    key: JByteArray<'_>,
    iv: JByteArray<'_>,
) -> jbyteArray {
    let Ok(cipher) = env.convert_byte_array(&cipher) else {
        return std::ptr::null_mut();
    };
    let Ok(key) = env.convert_byte_array(&key) else {
        return std::ptr::null_mut();
    };
    let Ok(iv) = env.convert_byte_array(&iv) else {
        return std::ptr::null_mut();
    };
    if key.len() != 16 || iv.len() != 16 {
        return std::ptr::null_mut();
    }
    let key: [u8; 16] = key.try_into().expect("length checked");
    let iv: [u8; 16] = iv.try_into().expect("length checked");
    let plain = crate::download::aes_128_cbc_decrypt(&cipher, &key, &iv);
    bytes_to_array(&mut env, plain)
}

// --- Anime core (AniLiberty + Kodik) ---------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnimeAnilibertyEpisodes(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    release_json: JString<'_>,
) -> jstring {
    let Some(release_json) = read_c_string(&mut env, &release_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_anime_aniliberty_episodes(release_json.as_ptr()),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnimeAnilibertySkips(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    release_json: JString<'_>,
) -> jstring {
    let Some(release_json) = read_c_string(&mut env, &release_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_anime_aniliberty_skips(release_json.as_ptr()),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnimeKodikTokens(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    body: JString<'_>,
) -> jstring {
    let Some(body) = read_c_string(&mut env, &body) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_anime_kodik_tokens(body.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnimeKodikDecodeToken(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    value: JString<'_>,
) -> jstring {
    let Some(value) = read_c_string(&mut env, &value) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_anime_kodik_decode_token(value.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnimeKodikDecodeUrl(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    value: JString<'_>,
) -> jstring {
    let Some(value) = read_c_string(&mut env, &value) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_anime_kodik_decode_url(value.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnimeKodikLinks(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    body: JString<'_>,
) -> jstring {
    let Some(body) = read_c_string(&mut env, &body) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_anime_kodik_links(body.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnimeKodikEpisodes(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    item_json: JString<'_>,
) -> jstring {
    let Some(item_json) = read_c_string(&mut env, &item_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_anime_kodik_episodes(item_json.as_ptr()))
}

// --- Rutracker -------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeRutrackerTracker(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
    base_url: JString<'_>,
) -> jstring {
    let (Some(html), Some(base_url)) = (
        read_c_string(&mut env, &html),
        read_c_string(&mut env, &base_url),
    ) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_rutracker_tracker(html.as_ptr(), base_url.as_ptr()),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeRutrackerUsername(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
) -> jstring {
    let Some(html) = read_c_string(&mut env, &html) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_rutracker_username(html.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeRutrackerIsLogin(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
) -> jboolean {
    let Some(html) = read_c_string(&mut env, &html) else {
        return JNI_FALSE;
    };
    if crate::kino_rutracker_is_login(html.as_ptr()) != 0 {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

// --- Anixart ---------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnixartDubbers(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    response_json: JString<'_>,
) -> jstring {
    let Some(response_json) = read_c_string(&mut env, &response_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_anixart_dubbers(response_json.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnixartSources(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    response_json: JString<'_>,
) -> jstring {
    let Some(response_json) = read_c_string(&mut env, &response_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_anixart_sources(response_json.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnixartSourcesUpdates(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    response_json: JString<'_>,
    dubber_id: jint,
) -> jstring {
    let Some(response_json) = read_c_string(&mut env, &response_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_anixart_sources_updates(response_json.as_ptr(), dubber_id),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnixartEpisodes(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    response_json: JString<'_>,
) -> jstring {
    let Some(response_json) = read_c_string(&mut env, &response_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_anixart_episodes(response_json.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnixartTarget(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    response_json: JString<'_>,
    fallback_position: jint,
) -> jstring {
    let Some(response_json) = read_c_string(&mut env, &response_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_anixart_target(response_json.as_ptr(), fallback_position),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnixartUnion(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    per_source_json: JString<'_>,
) -> jstring {
    let Some(per_source_json) = read_c_string(&mut env, &per_source_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_anixart_union(per_source_json.as_ptr()),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAnixartOrderSources(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    sources_json: JString<'_>,
) -> jstring {
    let Some(sources_json) = read_c_string(&mut env, &sources_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_anixart_order_sources(sources_json.as_ptr()),
    )
}

// --- Smarthard -------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeSmarthardRecords(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    body: JString<'_>,
) -> jstring {
    let Some(body) = read_c_string(&mut env, &body) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_smarthard_records(body.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeSmarthardGroups(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    records_json: JString<'_>,
) -> jstring {
    let Some(records_json) = read_c_string(&mut env, &records_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_smarthard_groups(records_json.as_ptr()),
    )
}

// --- ShikimoriVideo --------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeShikimoriPlaylist(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    body: JString<'_>,
) -> jstring {
    let Some(body) = read_c_string(&mut env, &body) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_shikimori_playlist(body.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeShikimoriMasterVariants(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    master_body: JString<'_>,
    master_url: JString<'_>,
) -> jstring {
    let (Some(master_body), Some(master_url)) = (
        read_c_string(&mut env, &master_body),
        read_c_string(&mut env, &master_url),
    ) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_shikimori_master_variants(master_body.as_ptr(), master_url.as_ptr()),
    )
}

// --- Stremio ---------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeStremioManifest(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    raw: JString<'_>,
) -> jstring {
    let Some(raw) = read_c_string(&mut env, &raw) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_stremio_manifest(raw.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeStremioMetaVideos(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    raw: JString<'_>,
) -> jstring {
    let Some(raw) = read_c_string(&mut env, &raw) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_stremio_meta_videos(raw.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeStremioStreams(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    raw: JString<'_>,
) -> jstring {
    let Some(raw) = read_c_string(&mut env, &raw) else {
        return std::ptr::null_mut();
    };
    owned_string_result(&mut env, crate::kino_stremio_streams(raw.as_ptr()))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeStremioProxyHeaders(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    stream_json: JString<'_>,
) -> jstring {
    let Some(stream_json) = read_c_string(&mut env, &stream_json) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_stremio_proxy_headers(stream_json.as_ptr()),
    )
}

// --- AniStar ---------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAniStarEpisodes(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    body: JString<'_>,
    base: JString<'_>,
) -> jstring {
    let (Some(body), Some(base)) = (
        read_c_string(&mut env, &body),
        read_c_string(&mut env, &base),
    ) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_anistar_episodes(body.as_ptr(), base.as_ptr()),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeAniStarTorrents(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    article_body: JString<'_>,
    base: JString<'_>,
) -> jstring {
    let (Some(article_body), Some(base)) = (
        read_c_string(&mut env, &article_body),
        read_c_string(&mut env, &base),
    ) else {
        return std::ptr::null_mut();
    };
    owned_string_result(
        &mut env,
        crate::kino_anistar_torrents(article_body.as_ptr(), base.as_ptr()),
    )
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeVideohubIsLazy(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    url: JString<'_>,
) -> jboolean {
    let result = with_input(&mut env, &url, |value| {
        let value = CString::new(value).ok()?;
        Some(crate::kino_videohub_is_lazy(value.as_ptr()) != 0)
    });
    match result.flatten() {
        Some(true) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

fn bytes_to_array(env: &mut JNIEnv<'_>, bytes: Option<Vec<u8>>) -> jbyteArray {
    let Some(bytes) = bytes else {
        return std::ptr::null_mut();
    };
    env.byte_array_from_slice(&bytes)
        .map(|array| array.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ShikiMatchOut {
    entry_ids: Vec<u32>,
    level: String,
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeShikiCreate(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    json: JByteArray<'_>,
) -> jlong {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = env.convert_byte_array(&json).ok()?;
        let index = ShikiIndex::parse(&bytes)?;
        Some(Box::into_raw(Box::new(index)) as jlong)
    }));
    result.ok().flatten().unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeShikiMatch(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    query: JString<'_>,
) -> jstring {
    let index = handle as *mut ShikiIndex;
    if index.is_null() {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let query_text: String = env.get_string(&query).ok()?.into();
        let query: ShikiQuery = serde_json::from_str(&query_text).ok()?;
        let matched = unsafe { &*index }.match_titles(&query)?;
        serde_json::to_string(&ShikiMatchOut {
            entry_ids: matched.entry_ids,
            level: matched.level,
        })
        .ok()
    }));
    match result.ok().flatten() {
        Some(value) => env
            .new_string(value)
            .map(|string| string.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeShikiFree(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) {
    let index = handle as *mut ShikiIndex;
    if !index.is_null() {
        let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
            drop(Box::from_raw(index));
        }));
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeProxyStart(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    host: JString<'_>,
    port: jint,
) -> jlong {
    let result = catch_unwind(AssertUnwindSafe(|| {
        if !(0..=65535).contains(&port) {
            return None;
        }
        let host: String = env.get_string(&host).ok()?.into();
        let (proxy, _actual_port) = KinoStreamProxy::start(&host, port as u16).ok()?;
        Some(Box::into_raw(proxy) as jlong)
    }));
    result.ok().flatten().unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeProxyBaseUrl(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    let proxy = handle as *mut KinoStreamProxy;
    if proxy.is_null() {
        return std::ptr::null_mut();
    }

    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: handle is a live proxy pointer per the JNI contract.
        unsafe { &*proxy }.base_url().to_string()
    }));

    match result {
        Ok(value) => env
            .new_string(value)
            .map(|string| string.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeProxyRegister(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    url: JString<'_>,
    headers_json: JString<'_>,
) -> jstring {
    let proxy = handle as *mut KinoStreamProxy;
    if proxy.is_null() || url.is_null() {
        return std::ptr::null_mut();
    }

    let result = catch_unwind(AssertUnwindSafe(|| {
        let url: String = env.get_string(&url).ok()?.into();
        let headers: Option<String> = if headers_json.is_null() {
            None
        } else {
            Some(env.get_string(&headers_json).ok()?.into())
        };
        // SAFETY: handle is a live proxy pointer per the JNI contract.
        unsafe { &*proxy }
            .register(&url, headers.as_deref())
            .and_then(|value| env.new_string(value).ok())
    }));

    match result.ok().flatten() {
        Some(value) => value.into_raw(),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeProxyUnregister(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    id_or_url: JString<'_>,
) -> jboolean {
    let proxy = handle as *mut KinoStreamProxy;
    if proxy.is_null() || id_or_url.is_null() {
        return JNI_FALSE;
    }

    let result = catch_unwind(AssertUnwindSafe(|| {
        let id_or_url: String = env.get_string(&id_or_url).ok()?.into();
        // SAFETY: handle is a live proxy pointer per the JNI contract.
        Some(unsafe { &*proxy }.unregister(&id_or_url))
    }));

    match result {
        Ok(Some(true)) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeProxyStop(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) {
    let proxy = handle as *mut KinoStreamProxy;
    if !proxy.is_null() {
        let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
            drop(Box::from_raw(proxy));
        }));
    }
}

// --- libmpv spike -----------------------------------------------------------
//
// Android-обёртки feature `mpv`: libmpv по-прежнему загружается динамически
// через libloading в `mpv.rs`, поэтому `libkino_core.so` не линкуется с
// `libmpv.so`. JNI слой только маршалит строки/handle. Все вызовы защищены
// catch_unwind; destroy идемпотентен на уровне ядра.

/// `MPV_ERROR_INVALID_PARAMETER` из client.h: возвращается, если JNI-строка
/// не читается или handle нулевой.
#[cfg(feature = "mpv")]
const MPV_ERROR_INVALID_PARAMETER: jint = -4;

#[cfg(feature = "mpv")]
fn mpv_handle(handle: jlong) -> *mut c_void {
    // На 32-битных Android jlong шире указателя; handle всегда пришёл из
    // kino_mpv_create(), поэтому старшие биты нулевые.
    handle as usize as *mut c_void
}

#[cfg(feature = "mpv")]
fn jstring_cstring(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Option<CString> {
    let text: String = env.get_string(value).ok()?.into();
    CString::new(text).ok()
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvCreate(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| kino_mpv_create())).unwrap_or(std::ptr::null_mut()) as jlong
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvSetOptionString(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    name: JString<'_>,
    value: JString<'_>,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let name = jstring_cstring(&mut env, &name)?;
        let value = jstring_cstring(&mut env, &value)?;
        // SAFETY: libmpv copies both strings during the call; the handle is
        // owned by the caller and the JNI wrapper only forwards it.
        Some(unsafe {
            kino_mpv_set_option_string(mpv_handle(handle), name.as_ptr(), value.as_ptr())
        })
    }));
    result.ok().flatten().unwrap_or(MPV_ERROR_INVALID_PARAMETER)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvInitialize(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jint {
    let result =
        catch_unwind(AssertUnwindSafe(|| unsafe { kino_mpv_initialize(mpv_handle(handle)) }));
    result.unwrap_or(MPV_ERROR_INVALID_PARAMETER)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvSetPropertyString(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    name: JString<'_>,
    value: JString<'_>,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let name = jstring_cstring(&mut env, &name)?;
        let value = jstring_cstring(&mut env, &value)?;
        // SAFETY: same contract as nativeMpvSetOptionString.
        Some(unsafe {
            kino_mpv_set_property_string(mpv_handle(handle), name.as_ptr(), value.as_ptr())
        })
    }));
    result.ok().flatten().unwrap_or(MPV_ERROR_INVALID_PARAMETER)
}

/// Runs an arbitrary mpv command (`args[0]` is the command name).
#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvCommand(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    args: JObjectArray<'_>,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let length = env.get_array_length(&args).ok()?;
        if length == 0 {
            return None;
        }
        let mut strings = Vec::with_capacity(length as usize);
        for index in 0..length {
            let element = env.get_object_array_element(&args, index).ok()?;
            let string = JString::from(element);
            strings.push(jstring_cstring(&mut env, &string)?);
        }
        let pointers: Vec<*const std::os::raw::c_char> =
            strings.iter().map(|value| value.as_ptr()).collect();
        // SAFETY: every pointer refers to a live CString in `strings` and the
        // array is valid for the duration of the call.
        Some(unsafe {
            kino_mpv_command(
                mpv_handle(handle),
                pointers.len() as u32,
                pointers.as_ptr(),
            )
        })
    }));
    result.ok().flatten().unwrap_or(MPV_ERROR_INVALID_PARAMETER)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvGetPropertyDouble(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    name: JString<'_>,
) -> jobject {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let name = jstring_cstring(&mut env, &name)?;
        let mut value: jdouble = 0.0;
        // SAFETY: `value` is writable and the handle is caller-owned.
        let rc = unsafe {
            kino_mpv_get_property_double(mpv_handle(handle), name.as_ptr(), &mut value)
        };
        if rc < 0 {
            return None;
        }
        env.new_object("java/lang/Double", "(D)V", &[JValue::Double(value)])
            .ok()
            .map(|object| object.into_raw())
    }));
    result.ok().flatten().unwrap_or(std::ptr::null_mut())
}

/// Returns a composite property as JSON (`track-list`, `chapter-list`, ...).
#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvGetPropertyNodeJson(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    name: JString<'_>,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let name = jstring_cstring(&mut env, &name)?;
        // SAFETY: same owned-string contract as nativeMpvGetPropertyString.
        let raw = unsafe { kino_mpv_get_property_node_json(mpv_handle(handle), name.as_ptr()) };
        if raw.is_null() {
            return None;
        }
        let value = unsafe { CStr::from_ptr(raw) }
            .to_string_lossy()
            .into_owned();
        unsafe { kino_string_free(raw) };
        Some(value)
    }));
    match result.ok().flatten() {
        Some(value) => env
            .new_string(value)
            .map(|string| string.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvObserveProperty(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    name: JString<'_>,
    userdata: jlong,
    format: jint,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let name = jstring_cstring(&mut env, &name)?;
        // SAFETY: libmpv copies the name; userdata is echoed in events.
        Some(unsafe {
            kino_mpv_observe_property(
                mpv_handle(handle),
                userdata as u64,
                name.as_ptr(),
                format,
            )
        })
    }));
    result.ok().flatten().unwrap_or(MPV_ERROR_INVALID_PARAMETER)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvUnobserveProperty(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    userdata: jlong,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| unsafe {
        kino_mpv_unobserve_property(mpv_handle(handle), userdata as u64)
    }));
    result.unwrap_or(MPV_ERROR_INVALID_PARAMETER)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvRequestLogMessages(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    level: JString<'_>,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let level = jstring_cstring(&mut env, &level)?;
        // SAFETY: same handle/string contract as nativeMpvSetOptionString.
        Some(unsafe { kino_mpv_request_log_messages(mpv_handle(handle), level.as_ptr()) })
    }));
    result.ok().flatten().unwrap_or(MPV_ERROR_INVALID_PARAMETER)
}

/// Runs `loadfile <url> replace` through the core command path.
#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvLoadFile(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    url: JString<'_>,
) -> jint {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let url = jstring_cstring(&mut env, &url)?;
        let command = CString::new("loadfile").ok()?;
        let replace = CString::new("replace").ok()?;
        let argv = [command.as_ptr(), url.as_ptr(), replace.as_ptr()];
        // SAFETY: argv is NULL-free and alive for the call; libmpv copies it.
        Some(unsafe { kino_mpv_command(mpv_handle(handle), argv.len() as u32, argv.as_ptr()) })
    }));
    result.ok().flatten().unwrap_or(MPV_ERROR_INVALID_PARAMETER)
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvGetPropertyString(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    name: JString<'_>,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let name = jstring_cstring(&mut env, &name)?;
        // SAFETY: the returned char* is owned by the caller; copy it into a
        // Rust string and hand the allocation back to the core allocator.
        let raw = unsafe { kino_mpv_get_property_string(mpv_handle(handle), name.as_ptr()) };
        if raw.is_null() {
            return None;
        }
        let value = unsafe { CStr::from_ptr(raw) }
            .to_string_lossy()
            .into_owned();
        // SAFETY: raw came from kino_mpv_get_property_string (a CString);
        // kino_string_free is the matching deallocator.
        unsafe { kino_string_free(raw) };
        Some(value)
    }));
    match result.ok().flatten() {
        Some(value) => env
            .new_string(value)
            .map(|string| string.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvWaitEventJson(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    timeout_ms: jint,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: same owned-string contract as nativeMpvGetPropertyString.
        let raw = unsafe { kino_mpv_wait_event_json(mpv_handle(handle), timeout_ms) };
        if raw.is_null() {
            return None;
        }
        let value = unsafe { CStr::from_ptr(raw) }
            .to_string_lossy()
            .into_owned();
        unsafe { kino_string_free(raw) };
        Some(value)
    }));
    match result.ok().flatten() {
        Some(value) => env
            .new_string(value)
            .map(|string| string.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

// --- Collaps / Voidboost ----------------------------------------------------

/// Calls one `kino_collaps_*` / `kino_voidboost_*` C ABI function and copies
/// the owned result into a Java string (same contract as `videocdn_string`).
#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeCollapsParseMakePlayer(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
) -> jstring {
    videocdn_string(&mut env, &html, |ptr| {
        crate::kino_collaps_parse_make_player(ptr)
    })
}

/// Builds the Collaps EDL; the audio argument is nullable (Kotlin `String?`).
#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeCollapsEdl(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    video: JString<'_>,
    audio: JString<'_>,
) -> jstring {
    if video.is_null() {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let video: String = env.get_string(&video).ok()?.into();
        let audio_text: Option<String> = if audio.is_null() {
            None
        } else {
            Some(env.get_string(&audio).ok()?.into())
        };
        let video = CString::new(video).ok()?;
        let audio = match audio_text {
            Some(value) => Some(CString::new(value).ok()?),
            None => None,
        };
        let pointer = crate::kino_collaps_edl(
            video.as_ptr(),
            audio
                .as_ref()
                .map_or(std::ptr::null(), |value| value.as_ptr()),
        );
        if pointer.is_null() {
            return None;
        }
        // SAFETY: the C ABI returns an owned NUL-terminated UTF-8 string.
        let output = unsafe { CStr::from_ptr(pointer) }
            .to_string_lossy()
            .into_owned();
        // SAFETY: matching deallocator for every kino_* string result.
        unsafe { crate::kino_string_free(pointer) };
        Some(output)
    }));
    match result.ok().flatten() {
        Some(value) => env
            .new_string(value)
            .map(|string| string.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeVoidboostParseEmbed(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    html: JString<'_>,
) -> jstring {
    videocdn_string(&mut env, &html, |ptr| {
        crate::kino_voidboost_parse_embed(ptr)
    })
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeVoidboostDecodeFile(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    raw: JString<'_>,
) -> jstring {
    videocdn_string(&mut env, &raw, |ptr| crate::kino_voidboost_decode_file(ptr))
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_KinoSourceNative_nativeVoidboostParseQualityChunks(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    decoded: JString<'_>,
) -> jstring {
    videocdn_string(&mut env, &decoded, |ptr| {
        crate::kino_voidboost_parse_quality_chunks(ptr)
    })
}

// --- Android video output: Surface global ref -> mpv `wid` -------------------
//
// This libmpv/Android build (same as mpv-android's `MPVLib.attachSurface`)
// expects the `wid` option to be a **global JNI reference to
// android.view.Surface**. The VO thread attaches to the JavaVM and resolves
// the ANativeWindow itself via `ANativeWindow_fromSurface`. Passing an
// `ANativeWindow*` instead makes libmpv treat it as a jobject and abort with
// "invalid JNI transition frame reference".
//
// Therefore the registry keeps the `GlobalRef` alive for as long as the mpv
// handle exists and deletes it only after `mpv_destroy` has stopped the VO.

/// One bound video surface. `_surface` keeps the Java `Surface` (and its
/// BufferQueue) alive while libmpv's VO thread uses the global reference.
#[cfg(feature = "mpv")]
struct BoundSurface {
    _surface: GlobalRef,
}

#[cfg(feature = "mpv")]
fn surface_registry() -> &'static Mutex<HashMap<jlong, BoundSurface>> {
    static SURFACES: OnceLock<Mutex<HashMap<jlong, BoundSurface>>> = OnceLock::new();
    SURFACES.get_or_init(|| Mutex::new(HashMap::new()))
}

#[cfg(feature = "mpv")]
fn take_bound_surface(handle: jlong) -> Option<BoundSurface> {
    surface_registry()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .remove(&handle)
}

/// Binds the process `JavaVM` to FFmpeg (`av_jni_set_java_vm`). Must be called
/// before `nativeMpvCreate`/`nativeMpvInitialize` if mediacodec/JNI helpers are
/// expected to work. Returns false when `libavcodec.so`/the symbol is missing.
#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvBindJavaVm(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let vm = env.get_java_vm().ok()?;
        let rc = kino_mpv_bind_android_jni(vm.get_java_vm_pointer() as *mut c_void);
        Some(rc >= 0)
    }));
    match result.ok().flatten() {
        Some(true) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

/// Binds an Android `Surface` to an uninitialized mpv handle:
/// `NewGlobalRef(surface)` -> registry, global ref -> `wid=<jobject>`.
/// Must be called before `nativeMpvInitialize`.
///
/// Returns false when the handle/surface is null or
/// `mpv_set_option("wid")` fails. On failure no global ref is kept.
#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvSetSurface(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    surface: jni::objects::JObject<'_>,
) -> jboolean {
    if handle == 0 || surface.as_raw().is_null() {
        return JNI_FALSE;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let global = match env.new_global_ref(&surface) {
            Ok(global) => global,
            Err(_) => return false,
        };
        let name = match CString::new("wid") {
            Ok(name) => name,
            Err(_) => return false,
        };
        // SAFETY: libmpv copies the option name. `wid` is a global jobject in
        // this Android build; the registry below keeps it alive until destroy.
        let rc = unsafe {
            kino_mpv_set_option_i64(
                mpv_handle(handle),
                name.as_ptr(),
                global.as_obj().as_raw() as usize as i64,
            )
        };
        if rc < 0 {
            // `global` is dropped here -> DeleteGlobalRef.
            return false;
        }
        let previous = surface_registry()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .insert(handle, BoundSurface { _surface: global });
        // Replacing a surface drops the old global ref exactly once.
        drop(previous);
        true
    }));
    match result {
        Ok(true) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

/// Drops the Surface global ref without destroying the mpv handle.
/// Returns true when a binding existed; repeated calls are no-ops.
///
/// Mirrors mpv-android's `detachSurface`: reset `wid` to 0 first, then delete
/// the global ref, so libmpv cannot observe a dangling jobject.
#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvClearSurface(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let Some(bound) = take_bound_surface(handle) else {
            return false;
        };
        if let Ok(name) = CString::new("wid") {
            // SAFETY: best-effort detach before the global ref is deleted.
            unsafe {
                kino_mpv_set_option_i64(mpv_handle(handle), name.as_ptr(), 0);
            }
        }
        // Dropping BoundSurface calls DeleteGlobalRef.
        drop(bound);
        true
    }));
    match result {
        Ok(true) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpvDestroy(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| {
        unsafe {
            kino_mpv_destroy(mpv_handle(handle));
        }
        // Destroy the handle first, then drop the Surface global ref: libmpv's
        // VO thread may still use it while tearing down.
        if let Some(bound) = take_bound_surface(handle) {
            drop(bound);
        }
    }));
}

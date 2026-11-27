//! Smoke tests for the dynamically loaded libmpv spike.
//!
//! They are compiled only with `--features mpv`. If `mpv/libmpv-2.dll` (or a
//! platform equivalent) is not present, every test skips instead of failing.
//! No video/audio device is required: all handles use `vo=null`/`ao=null`.

#![cfg(feature = "mpv")]

use kino_core::{
    kino_mpv_api_version, kino_mpv_command, kino_mpv_create, kino_mpv_destroy,
    kino_mpv_get_property_double, kino_mpv_get_property_string, kino_mpv_initialize,
    kino_mpv_observe_property, kino_mpv_set_option_i64, kino_mpv_set_option_string,
    kino_mpv_set_property_string, kino_mpv_unobserve_property, kino_mpv_wait_event_json,
    kino_string_free,
};
use serde_json::Value;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_void};
use std::ptr;
use std::time::{Duration, Instant};

/// `mpv_format` from client.h; the smoke tests need the scalar formats only.
const MPV_FORMAT_STRING: i32 = 1;
const MPV_FORMAT_FLAG: i32 = 3;
const MPV_FORMAT_DOUBLE: i32 = 5;

fn available() -> bool {
    let version = kino_mpv_api_version();
    if version == 0 {
        eprintln!("skipping: libmpv not found (set MPV_PATH to override)");
        return false;
    }
    true
}

fn c(value: &str) -> CString {
    CString::new(value).expect("test string must not contain NUL")
}

unsafe fn set_option(handle: *mut c_void, name: &str, value: &str) -> i32 {
    let name = c(name);
    let value = c(value);
    unsafe { kino_mpv_set_option_string(handle, name.as_ptr(), value.as_ptr()) }
}

unsafe fn set_property(handle: *mut c_void, name: &str, value: &str) -> i32 {
    let name = c(name);
    let value = c(value);
    unsafe { kino_mpv_set_property_string(handle, name.as_ptr(), value.as_ptr()) }
}

unsafe fn get_double(handle: *mut c_void, name: &str) -> Option<f64> {
    let name = c(name);
    let mut value = 0.0;
    let result = unsafe { kino_mpv_get_property_double(handle, name.as_ptr(), &mut value) };
    (result >= 0).then_some(value)
}

unsafe fn get_string(handle: *mut c_void, name: &str) -> Option<String> {
    let name = c(name);
    let pointer = unsafe { kino_mpv_get_property_string(handle, name.as_ptr()) };
    if pointer.is_null() {
        return None;
    }
    let value = unsafe { CStr::from_ptr(pointer) }
        .to_string_lossy()
        .into_owned();
    unsafe { kino_string_free(pointer) };
    Some(value)
}

unsafe fn command(handle: *mut c_void, args: &[&str]) -> i32 {
    let owned: Vec<CString> = args.iter().map(|arg| c(arg)).collect();
    let mut pointers: Vec<*const c_char> = owned.iter().map(|arg| arg.as_ptr()).collect();
    pointers.push(ptr::null());
    unsafe { kino_mpv_command(handle, args.len() as u32, pointers.as_ptr()) }
}

/// Reads one event as a parsed JSON value. The returned string is freed here;
/// nothing in `Value` points into libmpv.
unsafe fn wait_event(handle: *mut c_void, timeout_ms: i32) -> Option<Value> {
    let pointer = unsafe { kino_mpv_wait_event_json(handle, timeout_ms) };
    if pointer.is_null() {
        return None;
    }
    let text = unsafe { CStr::from_ptr(pointer) }
        .to_string_lossy()
        .into_owned();
    unsafe { kino_string_free(pointer) };
    serde_json::from_str(&text).ok()
}

fn create_null_handle() -> *mut c_void {
    unsafe {
        let handle = kino_mpv_create();
        assert!(!handle.is_null(), "kino_mpv_create returned null");
        assert_eq!(set_option(handle, "vo", "null"), 0);
        assert_eq!(set_option(handle, "ao", "null"), 0);
        assert_eq!(kino_mpv_set_option_i64(handle, c("idle").as_ptr(), 1), 0);
        assert_eq!(
            kino_mpv_set_option_i64(handle, c("keep-open").as_ptr(), 1),
            0
        );
        assert_eq!(
            kino_mpv_set_option_i64(handle, c("osd-level").as_ptr(), 1),
            0
        );
        assert_eq!(kino_mpv_initialize(handle), 0, "mpv_initialize failed");
        handle
    }
}

#[test]
fn api_version_is_a_supported_mpv_client_api() {
    let version = kino_mpv_api_version();
    if version == 0 {
        eprintln!("skipping: libmpv not found (set MPV_PATH to override)");
        return;
    }
    let major = version >> 16;
    let minor = version & 0xffff;
    eprintln!("libmpv client API version: {major}.{minor} (raw {version})");
    assert_eq!(major, 2, "unexpected libmpv major API version");
    assert!(
        minor >= 5,
        "libmpv client API 2.{minor} is older than the spike baseline 2.5"
    );
}

#[test]
fn create_configure_properties_commands_and_destroy() {
    if !available() {
        return;
    }
    let handle = create_null_handle();

    unsafe {
        let volume = get_double(handle, "volume").expect("volume must be readable");
        assert!((0.0..=1000.0).contains(&volume), "volume={volume}");

        assert_eq!(set_property(handle, "volume", "42.5"), 0);
        let volume = get_double(handle, "volume").expect("volume after set");
        assert!((volume - 42.5).abs() < 0.01, "volume={volume}");

        assert_eq!(command(handle, &["set", "volume", "37.25"]), 0);
        let volume = get_double(handle, "volume").expect("volume after command");
        assert!((volume - 37.25).abs() < 0.01, "volume={volume}");

        let text = get_string(handle, "volume").expect("string volume");
        let parsed: f64 = text.parse().expect("mpv volume must be numeric text");
        assert!((parsed - 37.25).abs() < 0.01, "volume text={text}");

        assert!(get_string(handle, "definitely-not-a-property").is_none());

        let mut ignored = 0.0;
        assert_eq!(
            kino_mpv_get_property_double(handle, ptr::null(), &mut ignored),
            -4
        );

        // Idempotent destroy + null destroy must be harmless.
        kino_mpv_destroy(handle);
        kino_mpv_destroy(handle);
        kino_mpv_destroy(ptr::null_mut());
    }
}

#[test]
fn observe_volume_pause_and_track_list_emit_property_change() {
    if !available() {
        return;
    }
    let handle = create_null_handle();
    let volume_name = c("volume");
    let pause_name = c("pause");
    let track_list_name = c("track-list");

    unsafe {
        assert!(
            kino_mpv_observe_property(handle, 1, volume_name.as_ptr(), MPV_FORMAT_DOUBLE) >= 0,
            "observe volume failed"
        );
        assert!(
            kino_mpv_observe_property(handle, 2, pause_name.as_ptr(), MPV_FORMAT_FLAG) >= 0,
            "observe pause failed"
        );
        // track-list is valid in idle; its initial value serializes as an owned
        // string ("[]" without a loaded file).
        assert!(
            kino_mpv_observe_property(handle, 3, track_list_name.as_ptr(), MPV_FORMAT_STRING) >= 0,
            "observe track-list failed"
        );

        assert_eq!(set_property(handle, "volume", "42.5"), 0);
        assert_eq!(set_property(handle, "pause", "yes"), 0);

        let deadline = Instant::now() + Duration::from_secs(5);
        let mut volume_seen = false;
        let mut pause_seen = false;
        let mut track_list_seen = false;
        while Instant::now() < deadline && !(volume_seen && pause_seen && track_list_seen) {
            let Some(event) = wait_event(handle, 100) else {
                break;
            };
            if event["name"] != "property-change" {
                continue;
            }
            match event["property"].as_str() {
                Some("volume")
                    if event["value"]
                        .as_f64()
                        .is_some_and(|value| (value - 42.5).abs() < 0.01) =>
                {
                    assert_eq!(event["replyUserdata"], 1);
                    volume_seen = true;
                }
                Some("pause") if event["value"].as_bool() == Some(true) => {
                    assert_eq!(event["replyUserdata"], 2);
                    pause_seen = true;
                }
                Some("track-list") => {
                    assert_eq!(event["replyUserdata"], 3);
                    assert!(
                        event["value"].is_string(),
                        "track-list must serialize as an owned string: {event}"
                    );
                    track_list_seen = true;
                }
                _ => {}
            }
        }

        assert!(volume_seen, "no property-change for volume");
        assert!(pause_seen, "no property-change for pause");
        assert!(track_list_seen, "no initial property-change for track-list");
        assert!(kino_mpv_unobserve_property(handle, 1) >= 0);
        assert!(kino_mpv_unobserve_property(handle, 2) >= 0);
        assert!(kino_mpv_unobserve_property(handle, 3) >= 0);
        kino_mpv_destroy(handle);
    }
}

#[test]
fn twenty_create_initialize_destroy_cycles() {
    if !available() {
        return;
    }
    for cycle in 0..20 {
        let handle = create_null_handle();
        unsafe {
            kino_mpv_destroy(handle);
            // A second destroy on the same (now stale) pointer must be a no-op.
            kino_mpv_destroy(handle);
        }
        if cycle == 0 {
            eprintln!("completed first create/initialize/destroy cycle");
        }
    }
}

#[test]
fn wait_event_timeout_returns_none_json() {
    if !available() {
        return;
    }
    let handle = create_null_handle();
    unsafe {
        // `idle=yes` posts an idle event asynchronously after initialize.
        // Wait for it so the queue is genuinely quiescent before measuring.
        let deadline = Instant::now() + Duration::from_secs(2);
        while Instant::now() < deadline {
            let event = wait_event(handle, 100).expect("event JSON");
            if event["name"] == "idle" {
                break;
            }
        }
        // Drain anything that was queued behind the idle event.
        for _ in 0..256 {
            let event = wait_event(handle, 0).expect("event JSON");
            if event["name"] == "none" {
                break;
            }
        }

        let started = Instant::now();
        let event = wait_event(handle, 100).expect("timeout event JSON");
        let elapsed = started.elapsed();
        kino_mpv_destroy(handle);

        assert_eq!(event["id"], 0);
        assert_eq!(event["name"], "none");
        assert!(
            elapsed >= Duration::from_millis(50),
            "wait_event_json returned too early: {elapsed:?}"
        );
    }
}

#[test]
fn missing_file_produces_end_file_json() {
    if !available() {
        return;
    }
    let handle = create_null_handle();
    let nonce = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_nanos())
        .unwrap_or(0);
    let missing = std::env::temp_dir().join(format!(
        "kino-mpv-missing-{}-{nonce}.mkv",
        std::process::id()
    ));
    let missing_text = missing.to_string_lossy().into_owned();

    unsafe {
        assert_eq!(command(handle, &["loadfile", &missing_text]), 0);

        let deadline = Instant::now() + Duration::from_secs(5);
        let mut end_file = None;
        while Instant::now() < deadline {
            let Some(event) = wait_event(handle, 250) else {
                break;
            };
            if event["name"] == "end-file" {
                end_file = Some(event);
                break;
            }
        }
        kino_mpv_destroy(handle);

        let event = end_file.expect("mpv must report end-file for a missing file");
        assert!(
            event["reason"].is_number(),
            "end-file.reason missing: {event}"
        );
        assert!(
            event["error"].is_number(),
            "end-file.error missing: {event}"
        );
        let error = event["error"].as_i64().unwrap_or(0);
        assert!(error < 0, "missing file should report an error: {event}");
    }
}

#[test]
fn null_handle_calls_fail_cleanly() {
    unsafe {
        assert!(kino_mpv_wait_event_json(ptr::null_mut(), 0).is_null());
        assert!(kino_mpv_get_property_string(ptr::null_mut(), c("volume").as_ptr()).is_null());
        assert_eq!(
            kino_mpv_set_option_string(ptr::null_mut(), c("vo").as_ptr(), c("null").as_ptr()),
            -4
        );
        assert_eq!(kino_mpv_initialize(ptr::null_mut()), -4);
        assert_eq!(kino_mpv_command(ptr::null_mut(), 0, ptr::null()), -4);
        assert_eq!(
            kino_mpv_observe_property(ptr::null_mut(), 1, c("volume").as_ptr(), MPV_FORMAT_DOUBLE),
            -4
        );
        assert_eq!(kino_mpv_unobserve_property(ptr::null_mut(), 1), -4);
    }
}

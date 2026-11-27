//! Dynamically loaded libmpv playback core (spike).
//!
//! This module deliberately does **not** link against libmpv. The library is
//! resolved at runtime through [`libloading`], so `kino_core.dll` has no hard
//! dependency on `libmpv-2.dll` and can still be loaded on machines where mpv
//! is not installed. When no usable library is found every entry point degrades
//! gracefully (`kino_mpv_api_version` returns 0, `create` returns null, the
//! rest return an mpv error or null).
//!
//! Search order:
//! 1. `MPV_PATH` (a library file or a directory containing one);
//! 2. `mpv/libmpv-2.dll`, `mpv/libmpv.so.2`, `mpv/libmpv.2.dylib` next to the
//!    current working directory or any of its ancestors;
//! 3. the same names next to the executable and its ancestors (covers a
//!    packaged desktop install, a macOS bundle `Contents/Frameworks`, etc.);
//! 4. the platform sonames (`libmpv-2.dll`, `libmpv.so.2`, `libmpv.dylib`),
//!    resolved by the OS loader / `PATH` / `LD_LIBRARY_PATH` / dyld paths.
//!
//! On Android `libmpv.so` is shipped by the `mpv-android-lib` AAR. The app
//! loads it through `System.loadLibrary("mpv")` (mpvEx does this at class
//! initialization); this module then reuses that mapped module via
//! `dlopen("libmpv.so")`/the path from `/proc/self/maps`. If the module is not
//! preloaded yet, the native-library directory of the already-mapped
//! `libkino_core.so` is tried as well. `libkino_core.so` never has a link-time
//! dependency on libmpv.
//!
//! The C ABI is documented in `rust/MPV.md`. Every pointer returned to the
//! caller is either a Rust allocation freed by [`crate::kino_string_free`] or
//! null; libmpv-owned pointers never escape a call. `mpv_wait_event` is
//! serialized per handle: only one thread may wait on a handle at a time.
//!
//! Property observation is exposed through [`kino_mpv_observe_property`] /
//! [`kino_mpv_unobserve_property`]; `property-change` events are serialized by
//! [`kino_mpv_wait_event_json`] as owned JSON.
//!
//! Not in this spike: rendering (`render.h`) and a full Android player UI.
//! Android JNI glue for `av_jni_set_java_vm` and a `Surface` option (`wid`,
//! passed as a global jobject reference) lives in `jni_bridge.rs`.

use crate::string_to_c;
use libloading::Library;
use serde_json::{Map, Value};
use std::collections::HashSet;
use std::env;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_int, c_ulong, c_void};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::{Path, PathBuf};
use std::ptr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

const MPV_ERROR_INVALID_PARAMETER: i32 = -4;
/// `MPV_ERROR_UNSUPPORTED` from client.h. Returned when an optional runtime
/// dependency (for example FFmpeg's `libavcodec.so`) cannot be resolved.
const MPV_ERROR_UNSUPPORTED: i32 = -18;

/// `mpv_format` values from client.h. Property-change events can only carry
/// the scalar formats (plus NONE for unavailable properties).
const MPV_FORMAT_NONE: c_int = 0;
const MPV_FORMAT_STRING: c_int = 1;
const MPV_FORMAT_OSD_STRING: c_int = 2;
const MPV_FORMAT_FLAG: c_int = 3;
const MPV_FORMAT_INT64: c_int = 4;
const MPV_FORMAT_DOUBLE: c_int = 5;
const MPV_FORMAT_NODE: c_int = 6;
const MPV_FORMAT_NODE_ARRAY: c_int = 7;
const MPV_FORMAT_NODE_MAP: c_int = 8;
const MPV_FORMAT_BYTE_ARRAY: c_int = 9;

const MPV_EVENT_NONE: c_int = 0;
const MPV_EVENT_SHUTDOWN: c_int = 1;
const MPV_EVENT_LOG_MESSAGE: c_int = 2;
const MPV_EVENT_END_FILE: c_int = 7;
const MPV_EVENT_FILE_LOADED: c_int = 8;
const MPV_EVENT_PAUSE: c_int = 12;
const MPV_EVENT_UNPAUSE: c_int = 13;
const MPV_EVENT_SEEK: c_int = 20;
const MPV_EVENT_PLAYBACK_RESTART: c_int = 21;
const MPV_EVENT_PROPERTY_CHANGE: c_int = 22;

/// Guard against absurd `argc` values coming from a broken JNA binding.
const MAX_COMMAND_ARGS: u32 = 4096;

#[repr(C)]
struct MpvEvent {
    event_id: c_int,
    error: c_int,
    reply_userdata: u64,
    data: *mut c_void,
}

#[repr(C)]
struct MpvEventEndFile {
    reason: c_int,
    error: c_int,
    playlist_entry_id: i64,
    playlist_insert_id: i64,
    playlist_insert_num_entries: c_int,
}

#[repr(C)]
struct MpvEventProperty {
    name: *const c_char,
    format: c_int,
    data: *mut c_void,
}

#[repr(C)]
struct MpvEventLogMessage {
    prefix: *const c_char,
    level: *const c_char,
    text: *const c_char,
    log_level: c_int,
}

/// `mpv_node` from client.h. Used to read composite properties such as
/// `track-list` and `chapter-list` and to serialize `MPV_FORMAT_NODE`
/// property-change events.
#[repr(C)]
struct MpvNode {
    u: MpvNodeU,
    format: c_int,
}

#[repr(C)]
union MpvNodeU {
    string: *mut c_char,
    flag: c_int,
    int64: i64,
    double: f64,
    list: *mut MpvNodeList,
    ba: *mut MpvByteArray,
}

#[repr(C)]
struct MpvNodeList {
    num: c_int,
    values: *mut MpvNode,
    keys: *mut *mut c_char,
}

#[repr(C)]
struct MpvByteArray {
    data: *mut c_void,
    size: usize,
}

type MpvClientApiVersion = unsafe extern "C" fn() -> c_ulong;
type MpvCreate = unsafe extern "C" fn() -> *mut c_void;
type MpvInitialize = unsafe extern "C" fn(*mut c_void) -> c_int;
type MpvSetOption = unsafe extern "C" fn(*mut c_void, *const c_char, c_int, *mut c_void) -> c_int;
type MpvSetOptionString = unsafe extern "C" fn(*mut c_void, *const c_char, *const c_char) -> c_int;
type MpvSetPropertyString =
    unsafe extern "C" fn(*mut c_void, *const c_char, *const c_char) -> c_int;
type MpvGetPropertyString = unsafe extern "C" fn(*mut c_void, *const c_char) -> *mut c_char;
type MpvGetProperty = unsafe extern "C" fn(*mut c_void, *const c_char, c_int, *mut c_void) -> c_int;
type MpvCommand = unsafe extern "C" fn(*mut c_void, *const *const c_char) -> c_int;
type MpvObserveProperty = unsafe extern "C" fn(*mut c_void, u64, *const c_char, c_int) -> c_int;
type MpvUnobserveProperty = unsafe extern "C" fn(*mut c_void, u64) -> c_int;
type MpvWaitEvent = unsafe extern "C" fn(*mut c_void, f64) -> *const MpvEvent;
type MpvRequestLogMessages = unsafe extern "C" fn(*mut c_void, *const c_char) -> c_int;
type MpvFreeNodeContents = unsafe extern "C" fn(*mut MpvNode);
type MpvFree = unsafe extern "C" fn(*mut c_void);
type MpvDestroy = unsafe extern "C" fn(*mut c_void);
type MpvTerminateDestroy = unsafe extern "C" fn(*mut c_void);

/// FFmpeg's `int av_jni_set_java_vm(void *vm, void *log_ctx)` from
/// `libavcodec/jni.h`. Returns 0 on success, a negative AVERROR otherwise.
#[cfg(target_os = "android")]
type AvJniSetJavaVm = unsafe extern "C" fn(*mut c_void, *mut c_void) -> c_int;

/// Resolved libmpv entry points. The `Library` field keeps the module loaded
/// for as long as any handle holds an `Arc<MpvApi>`.
struct MpvApi {
    _library: Library,
    api_version: MpvClientApiVersion,
    create: MpvCreate,
    initialize: MpvInitialize,
    set_option: MpvSetOption,
    set_option_string: MpvSetOptionString,
    set_property_string: MpvSetPropertyString,
    get_property_string: MpvGetPropertyString,
    get_property: MpvGetProperty,
    command: MpvCommand,
    observe_property: MpvObserveProperty,
    unobserve_property: MpvUnobserveProperty,
    wait_event: MpvWaitEvent,
    request_log_messages: Option<MpvRequestLogMessages>,
    free_node_contents: MpvFreeNodeContents,
    free: MpvFree,
    destroy: MpvDestroy,
    terminate_destroy: Option<MpvTerminateDestroy>,
}

impl MpvApi {
    /// # Safety
    /// `library` must be a successfully loaded libmpv module.
    unsafe fn from_library(library: Library) -> Result<Self, String> {
        macro_rules! sym {
            ($name:literal, $ty:ty) => {{
                let symbol: libloading::Symbol<'_, $ty> = unsafe { library.get($name) }
                    .map_err(|error| format!("missing {}: {error}", stringify!($name)))?;
                *symbol
            }};
        }

        let terminate_destroy = unsafe {
            library
                .get::<MpvTerminateDestroy>(b"mpv_terminate_destroy\0")
                .ok()
                .map(|symbol| *symbol)
        };
        let request_log_messages = unsafe {
            library
                .get::<MpvRequestLogMessages>(b"mpv_request_log_messages\0")
                .ok()
                .map(|symbol| *symbol)
        };

        Ok(Self {
            api_version: sym!(b"mpv_client_api_version\0", MpvClientApiVersion),
            create: sym!(b"mpv_create\0", MpvCreate),
            initialize: sym!(b"mpv_initialize\0", MpvInitialize),
            set_option: sym!(b"mpv_set_option\0", MpvSetOption),
            set_option_string: sym!(b"mpv_set_option_string\0", MpvSetOptionString),
            set_property_string: sym!(b"mpv_set_property_string\0", MpvSetPropertyString),
            get_property_string: sym!(b"mpv_get_property_string\0", MpvGetPropertyString),
            get_property: sym!(b"mpv_get_property\0", MpvGetProperty),
            command: sym!(b"mpv_command\0", MpvCommand),
            observe_property: sym!(b"mpv_observe_property\0", MpvObserveProperty),
            unobserve_property: sym!(b"mpv_unobserve_property\0", MpvUnobserveProperty),
            wait_event: sym!(b"mpv_wait_event\0", MpvWaitEvent),
            request_log_messages,
            free_node_contents: sym!(b"mpv_free_node_contents\0", MpvFreeNodeContents),
            free: sym!(b"mpv_free\0", MpvFree),
            destroy: sym!(b"mpv_destroy\0", MpvDestroy),
            terminate_destroy,
            _library: library,
        })
    }
}

struct MpvHandle {
    api: Arc<MpvApi>,
    raw: *mut c_void,
    initialized: AtomicBool,
    /// libmpv requires that only one thread calls `mpv_wait_event` at a time.
    wait_lock: Mutex<()>,
}

impl Drop for MpvHandle {
    fn drop(&mut self) {
        if self.raw.is_null() {
            return;
        }
        let raw = std::mem::replace(&mut self.raw, ptr::null_mut());
        // A panic must never cross the FFI boundary, not even from Drop.
        let _ = catch_unwind(AssertUnwindSafe(|| {
            if self.initialized.load(Ordering::Acquire) {
                if let Some(terminate_destroy) = self.api.terminate_destroy {
                    unsafe { terminate_destroy(raw) };
                    return;
                }
            }
            unsafe { (self.api.destroy)(raw) };
        }));
    }
}

/// Live raw pointers, so `kino_mpv_destroy` can be idempotent without reading
/// freed memory. Only the pointer value is stored; the handle itself is owned
/// by the `Box` created in `kino_mpv_create`.
fn live_handles() -> &'static Mutex<HashSet<usize>> {
    static LIVE: OnceLock<Mutex<HashSet<usize>>> = OnceLock::new();
    LIVE.get_or_init(|| Mutex::new(HashSet::new()))
}

fn lock_live_handles() -> std::sync::MutexGuard<'static, HashSet<usize>> {
    live_handles()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn library_names() -> &'static [&'static str] {
    #[cfg(target_os = "windows")]
    {
        &["libmpv-2.dll", "mpv-2.dll", "libmpv.dll"]
    }
    #[cfg(target_os = "macos")]
    {
        &["libmpv.2.dylib", "libmpv.dylib"]
    }
    // The Android AAR ships `libmpv.so` (SONAME `libmpv.so`). Bionic also
    // matches an already-mapped module by SONAME, so this is enough even when
    // the APK keeps the library uncompressed and mapped from `base.apk`.
    #[cfg(target_os = "android")]
    {
        &["libmpv.so"]
    }
    #[cfg(all(unix, not(any(target_os = "macos", target_os = "android"))))]
    {
        &["libmpv.so.2", "libmpv.so"]
    }
    #[cfg(not(any(unix, windows)))]
    {
        &["libmpv-2", "libmpv"]
    }
}

struct Candidates {
    seen: HashSet<PathBuf>,
    paths: Vec<PathBuf>,
}

impl Candidates {
    fn new() -> Self {
        Self {
            seen: HashSet::new(),
            paths: Vec::new(),
        }
    }

    fn push(&mut self, path: PathBuf) {
        if self.seen.insert(path.clone()) {
            self.paths.push(path);
        }
    }

    fn push_existing(&mut self, path: &Path) {
        if path.is_file() {
            self.push(path.to_path_buf());
        }
    }

    fn push_base(&mut self, base: &Path) {
        // Repository convention is `<root>/mpv/<library>`; a packaged jpackage
        // app puts app resources into `<app>/app/resources` on Windows/Linux
        // and `Contents/Resources` on macOS. Spell out the common case
        // variants because Linux filesystems are case-sensitive.
        const RESOURCE_DIRS: &[&str] = &[
            "mpv",
            "MPV",
            "lib",
            "Frameworks",
            "Resources",
            "resources",
            "app/resources",
            "app/Resources",
            "App/resources",
            "App/Resources",
            "app/mpv",
            "app/MPV",
            "App/mpv",
            "App/MPV",
            // jpackage on Linux keeps app resources under lib/app/resources.
            "lib/resources",
            "lib/app/resources",
            "lib/app/Resources",
            "lib/app/mpv",
            "lib/app/MPV",
        ];
        for name in library_names() {
            for dir in RESOURCE_DIRS {
                self.push_existing(&base.join(dir).join(name));
            }
            self.push_existing(&base.join(name));
        }
    }
}

/// Android-specific candidates. The mpv-AAR places `libmpv.so` into the same
/// APK/native-library set as `libkino_core.so`.
///
/// 1. A module already mapped by `System.loadLibrary("mpv")`: use its absolute
///    path from `/proc/self/maps` when the install extracts JNI libraries.
/// 2. The directory of the mapped `libkino_core.so` — on extracted installs
///    `libmpv.so` sits right next to it, so Rust can load it even when Kotlin
///    has not called `System.loadLibrary("mpv")` yet.
/// 3. The bare SONAME, resolved through the app namespace for APK-embedded
///    libraries.
#[cfg(target_os = "android")]
fn push_android_candidates(candidates: &mut Candidates) {
    if let Ok(maps) = std::fs::read_to_string("/proc/self/maps") {
        let mut native_dirs: Vec<PathBuf> = Vec::new();
        for line in maps.lines() {
            let Some(path) = line.split_whitespace().last() else {
                continue;
            };
            let module = Path::new(path);
            if path.ends_with("/libmpv.so") {
                candidates.push_existing(module);
            }
            if path.ends_with("/libkino_core.so") {
                if let Some(parent) = module.parent() {
                    native_dirs.push(parent.to_path_buf());
                }
            }
        }
        for dir in native_dirs {
            for name in library_names() {
                candidates.push_existing(&dir.join(name));
            }
        }
    }

    for name in library_names() {
        candidates.push(PathBuf::from(name));
    }
}

fn candidate_paths() -> Vec<PathBuf> {
    let mut candidates = Candidates::new();

    if let Some(raw) = env::var_os("MPV_PATH") {
        if !raw.is_empty() {
            let path = PathBuf::from(raw);
            if path.is_dir() {
                for name in library_names() {
                    candidates.push(path.join(name));
                }
            } else {
                candidates.push(path.clone());
                // Be forgiving if MPV_PATH points at a not-yet-created
                // directory without an extension.
                if path.extension().is_none() {
                    for name in library_names() {
                        candidates.push(path.join(name));
                    }
                }
            }
        }
    }

    #[cfg(target_os = "android")]
    push_android_candidates(&mut candidates);

    if let Ok(cwd) = env::current_dir() {
        for ancestor in cwd.ancestors() {
            candidates.push_base(ancestor);
        }
    }
    if let Ok(exe) = env::current_exe() {
        if let Some(dir) = exe.parent() {
            for ancestor in dir.ancestors() {
                candidates.push_base(ancestor);
            }
        }
    }

    // Let the OS loader search PATH / LD_LIBRARY_PATH / dyld paths.
    for name in library_names() {
        candidates.push(PathBuf::from(name));
    }

    candidates.paths
}

fn load_api() -> Option<Arc<MpvApi>> {
    for path in candidate_paths() {
        // SAFETY: loading arbitrary user-configured libraries is the point of
        // this module; symbol signatures are checked by from_library below.
        let library = match unsafe { Library::new(&path) } {
            Ok(library) => library,
            Err(_) => continue,
        };
        if let Ok(api) = unsafe { MpvApi::from_library(library) } {
            return Some(Arc::new(api));
        }
    }
    None
}

/// Candidate `libavcodec.so` modules for [`kino_mpv_bind_android_jni`].
///
/// The mpv-AAR ships `libavcodec.so` next to `libmpv.so`; Linux/Android
/// resolve an already-mapped module by SONAME, so `dlopen("libavcodec.so")`
/// reuses the instance that `libmpv.so` pulled in. The absolute path from
/// `/proc/self/maps` (and the directory of `libkino_core.so`) is tried first
/// to also cover installs that extract native libraries.
#[cfg(target_os = "android")]
fn libavcodec_candidates() -> Vec<PathBuf> {
    let mut candidates = Candidates::new();
    if let Ok(maps) = std::fs::read_to_string("/proc/self/maps") {
        let mut native_dirs: Vec<PathBuf> = Vec::new();
        for line in maps.lines() {
            let Some(path) = line.split_whitespace().last() else {
                continue;
            };
            let module = Path::new(path);
            if path.ends_with("/libavcodec.so") {
                candidates.push_existing(module);
            }
            if path.ends_with("/libkino_core.so") || path.ends_with("/libmpv.so") {
                if let Some(parent) = module.parent() {
                    native_dirs.push(parent.to_path_buf());
                }
            }
        }
        for dir in native_dirs {
            candidates.push_existing(&dir.join("libavcodec.so"));
        }
    }
    candidates.push(PathBuf::from("libavcodec.so"));
    candidates.paths
}

/// Binds the process JavaVM to FFmpeg's JNI layer through
/// `av_jni_set_java_vm`. FFmpeg's MediaCodec/JNI helpers need this before
/// `mpv_initialize`; without it they fall back to non-JNI paths (or fail when
/// `hwdec=mediacodec` is requested).
///
/// The library is resolved at runtime, so `libkino_core.so` never links
/// against `libavcodec.so`. Returns:
/// - `0` on success;
/// - [`MPV_ERROR_INVALID_PARAMETER`] when `vm` is null;
/// - [`MPV_ERROR_UNSUPPORTED`] when `libavcodec.so` or
///   `av_jni_set_java_vm` is unavailable (non-Android builds always take this
///   branch);
/// - a negative AVERROR from FFmpeg when the call itself fails.
#[no_mangle]
pub extern "C" fn kino_mpv_bind_android_jni(vm: *mut c_void) -> i32 {
    ffi_guard(MPV_ERROR_UNSUPPORTED, || {
        if vm.is_null() {
            return MPV_ERROR_INVALID_PARAMETER;
        }

        #[cfg(not(target_os = "android"))]
        {
            MPV_ERROR_UNSUPPORTED
        }

        #[cfg(target_os = "android")]
        {
            for path in libavcodec_candidates() {
                // SAFETY: the candidate is either an absolute path from the
                // process map or the app's own SONAME; the symbol signature is
                // FFmpeg's stable C ABI.
                let library = match unsafe { Library::new(&path) } {
                    Ok(library) => library,
                    Err(_) => continue,
                };
                let bind = match unsafe { library.get::<AvJniSetJavaVm>(b"av_jni_set_java_vm\0") } {
                    Ok(bind) => *bind,
                    Err(_) => continue,
                };
                // SAFETY: `vm` is the JavaVM pointer supplied by the JNI
                // bridge; FFmpeg only stores it. `library` stays loaded for
                // the whole call.
                let result = unsafe { bind(vm, ptr::null_mut()) };
                return if result < 0 { result } else { 0 };
            }
            MPV_ERROR_UNSUPPORTED
        }
    })
}

/// Runs an FFI body with panic unwinding contained at the boundary.
fn ffi_guard<T>(fallback: T, body: impl FnOnce() -> T) -> T {
    match catch_unwind(AssertUnwindSafe(body)) {
        Ok(value) => value,
        Err(_) => fallback,
    }
}

/// # Safety
/// `handle` must be null or a live handle returned by [`kino_mpv_create`].
unsafe fn handle_ref<'a>(handle: *mut c_void) -> Option<&'a MpvHandle> {
    if handle.is_null() {
        None
    } else {
        // SAFETY: the caller contract guarantees a live handle.
        Some(unsafe { &*(handle as *const MpvHandle) })
    }
}

/// Returns the libmpv client API version encoded as `major << 16 | minor`.
/// Returns 0 when libmpv cannot be loaded or a required symbol is missing.
#[no_mangle]
// c_ulong is u32 on Windows and u64 on Unix; the exported ABI is always u32.
#[allow(clippy::unnecessary_cast)]
pub extern "C" fn kino_mpv_api_version() -> u32 {
    ffi_guard(0, || {
        let Some(api) = load_api() else {
            return 0;
        };
        // SAFETY: the symbol was resolved from a loaded libmpv.
        unsafe { (api.api_version)() as u32 }
    })
}

/// Creates an uninitialized libmpv handle. Returns null when libmpv is
/// unavailable. Free with [`kino_mpv_destroy`].
#[no_mangle]
pub extern "C" fn kino_mpv_create() -> *mut c_void {
    ffi_guard(ptr::null_mut(), || {
        let Some(api) = load_api() else {
            return ptr::null_mut();
        };
        // SAFETY: resolved libmpv entry point.
        let raw = unsafe { (api.create)() };
        if raw.is_null() {
            return ptr::null_mut();
        }
        let handle = Box::new(MpvHandle {
            api,
            raw,
            initialized: AtomicBool::new(false),
            wait_lock: Mutex::new(()),
        });
        let pointer = Box::into_raw(handle) as *mut c_void;
        lock_live_handles().insert(pointer as usize);
        pointer
    })
}

/// # Safety
/// `handle` must be null or a live handle returned by [`kino_mpv_create`].
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_set_option_string(
    handle: *mut c_void,
    name: *const c_char,
    value: *const c_char,
) -> i32 {
    ffi_guard(MPV_ERROR_INVALID_PARAMETER, || {
        if name.is_null() || value.is_null() {
            return MPV_ERROR_INVALID_PARAMETER;
        }
        let Some(handle) = (unsafe { handle_ref(handle) }) else {
            return MPV_ERROR_INVALID_PARAMETER;
        };
        // SAFETY: libmpv copies the strings during the call; caller keeps them
        // alive for the duration of this function.
        unsafe { (handle.api.set_option_string)(handle.raw, name, value) }
    })
}

/// Sets an integer option through `mpv_set_option(..., MPV_FORMAT_INT64, ...)`.
/// libmpv's flag parser only accepts `yes`/`no`, so for values 0/1 the call
/// falls back to `MPV_FORMAT_FLAG` and finally to a decimal string. This lets
/// callers use `set_option_i64("idle", 1)` and `("keep-open", 1)` as well as
/// genuinely integer options such as `osd-level`.
///
/// # Safety
/// `handle` must be null or a live handle returned by [`kino_mpv_create`].
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_set_option_i64(
    handle: *mut c_void,
    name: *const c_char,
    value: i64,
) -> i32 {
    ffi_guard(MPV_ERROR_INVALID_PARAMETER, || {
        if name.is_null() {
            return MPV_ERROR_INVALID_PARAMETER;
        }
        let Some(handle) = (unsafe { handle_ref(handle) }) else {
            return MPV_ERROR_INVALID_PARAMETER;
        };

        let mut numeric = value;
        // SAFETY: MPV_FORMAT_INT64 reads exactly one int64_t from the pointer.
        let result = unsafe {
            (handle.api.set_option)(
                handle.raw,
                name,
                MPV_FORMAT_INT64,
                &mut numeric as *mut i64 as *mut c_void,
            )
        };
        if result >= 0 {
            return result;
        }

        if value == 0 || value == 1 {
            let mut flag = value as c_int;
            // SAFETY: MPV_FORMAT_FLAG reads exactly one int from the pointer.
            let flag_result = unsafe {
                (handle.api.set_option)(
                    handle.raw,
                    name,
                    MPV_FORMAT_FLAG,
                    &mut flag as *mut c_int as *mut c_void,
                )
            };
            if flag_result >= 0 {
                return flag_result;
            }
        }

        let Ok(text) = CString::new(value.to_string()) else {
            return MPV_ERROR_INVALID_PARAMETER;
        };
        // SAFETY: libmpv copies the string during the call.
        unsafe { (handle.api.set_option_string)(handle.raw, name, text.as_ptr()) }
    })
}

/// Initializes the handle. Options must be set before this call.
///
/// # Safety
/// `handle` must be null or a live handle returned by [`kino_mpv_create`].
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_initialize(handle: *mut c_void) -> i32 {
    ffi_guard(MPV_ERROR_INVALID_PARAMETER, || {
        let Some(handle) = (unsafe { handle_ref(handle) }) else {
            return MPV_ERROR_INVALID_PARAMETER;
        };
        // SAFETY: resolved libmpv entry point and a live handle.
        let result = unsafe { (handle.api.initialize)(handle.raw) };
        if result >= 0 {
            handle.initialized.store(true, Ordering::Release);
        }
        result
    })
}

/// Destroys a handle. Idempotent: a second call with the same pointer is a
/// no-op. Null is accepted. Never panics.
///
/// # Safety
/// `handle` must be null or a handle returned by [`kino_mpv_create`]. Destroy
/// must not race with other calls on the same handle (same contract as libmpv).
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_destroy(handle: *mut c_void) {
    if handle.is_null() {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let removed = lock_live_handles().remove(&(handle as usize));
        if removed {
            // SAFETY: the pointer was registered by kino_mpv_create and is
            // removed exactly once, under the registry lock.
            drop(unsafe { Box::from_raw(handle as *mut MpvHandle) });
        }
    }));
}

/// Runs an mpv command. `argv` does not need to be NULL-terminated; exactly
/// `argc` entries are read and a temporary NULL-terminated array is built.
///
/// # Safety
/// `handle` must be null or a live handle from [`kino_mpv_create`]; `argv`
/// must point to `argc` readable string pointers.
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_command(
    handle: *mut c_void,
    argc: u32,
    argv: *const *const c_char,
) -> i32 {
    ffi_guard(MPV_ERROR_INVALID_PARAMETER, || {
        if argc == 0 || argc > MAX_COMMAND_ARGS || argv.is_null() {
            return MPV_ERROR_INVALID_PARAMETER;
        }
        let Some(handle) = (unsafe { handle_ref(handle) }) else {
            return MPV_ERROR_INVALID_PARAMETER;
        };
        // SAFETY: the caller guarantees `argc` readable string pointers.
        let arguments = unsafe { std::slice::from_raw_parts(argv, argc as usize) };
        if arguments.iter().any(|argument| argument.is_null()) {
            return MPV_ERROR_INVALID_PARAMETER;
        }
        let mut terminated = Vec::with_capacity(arguments.len() + 1);
        terminated.extend_from_slice(arguments);
        terminated.push(ptr::null());
        // SAFETY: `terminated` is NULL-terminated and alive for the call.
        unsafe { (handle.api.command)(handle.raw, terminated.as_ptr()) }
    })
}

/// # Safety
/// `handle` must be null or a live handle from [`kino_mpv_create`]; `name` and
/// `value` must be valid NUL-terminated strings.
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_set_property_string(
    handle: *mut c_void,
    name: *const c_char,
    value: *const c_char,
) -> i32 {
    ffi_guard(MPV_ERROR_INVALID_PARAMETER, || {
        if name.is_null() || value.is_null() {
            return MPV_ERROR_INVALID_PARAMETER;
        }
        let Some(handle) = (unsafe { handle_ref(handle) }) else {
            return MPV_ERROR_INVALID_PARAMETER;
        };
        // SAFETY: libmpv copies the strings during the call.
        unsafe { (handle.api.set_property_string)(handle.raw, name, value) }
    })
}

/// Subscribes to property changes. `format` is an `mpv_format` value from
/// client.h: 0 = none, 1 = string, 3 = flag, 4 = int64, 5 = double,
/// 6 = node (composite properties are serialized as JSON).
///
/// The `userdata` value is echoed as `replyUserdata` in every
/// `property-change` event for this observation and is also the key passed to
/// [`kino_mpv_unobserve_property`]. Re-observing the same userdata replaces the
/// previous observation (libmpv semantics). Returns an mpv error code.
///
/// # Safety
/// `handle` must be null or a live handle from [`kino_mpv_create`]; `name`
/// must be a valid NUL-terminated string.
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_observe_property(
    handle: *mut c_void,
    userdata: u64,
    name: *const c_char,
    format: i32,
) -> i32 {
    ffi_guard(MPV_ERROR_INVALID_PARAMETER, || {
        if name.is_null() || !(MPV_FORMAT_NONE..=MPV_FORMAT_BYTE_ARRAY).contains(&format) {
            return MPV_ERROR_INVALID_PARAMETER;
        }
        let Some(handle) = (unsafe { handle_ref(handle) }) else {
            return MPV_ERROR_INVALID_PARAMETER;
        };
        // SAFETY: resolved libmpv entry point; libmpv copies the name and
        // stores the userdata/format for later property-change events.
        unsafe { (handle.api.observe_property)(handle.raw, userdata, name, format) }
    })
}

/// Removes every observation registered with `userdata`. Returns the number of
/// removed observations (>= 0) or an mpv error code. This does not emit an
/// event. Best-effort: an unknown userdata is not an error.
///
/// # Safety
/// `handle` must be null or a live handle from [`kino_mpv_create`].
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_unobserve_property(handle: *mut c_void, userdata: u64) -> i32 {
    ffi_guard(MPV_ERROR_INVALID_PARAMETER, || {
        let Some(handle) = (unsafe { handle_ref(handle) }) else {
            return MPV_ERROR_INVALID_PARAMETER;
        };
        // SAFETY: resolved libmpv entry point.
        unsafe { (handle.api.unobserve_property)(handle.raw, userdata) }
    })
}

/// Enables libmpv log messages for a handle. `level` is one of `no`, `fatal`,
/// `error`, `warn`, `info`, `v`, `debug`, `trace`. Log messages are delivered
/// as `log-message` events by [`kino_mpv_wait_event_json`].
///
/// Returns an mpv error code; `MPV_ERROR_UNSUPPORTED` when this libmpv build
/// lacks `mpv_request_log_messages`.
///
/// # Safety
/// `handle` must be null or a live handle from [`kino_mpv_create`]; `level`
/// must be a valid NUL-terminated string.
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_request_log_messages(
    handle: *mut c_void,
    level: *const c_char,
) -> i32 {
    ffi_guard(MPV_ERROR_INVALID_PARAMETER, || {
        if level.is_null() {
            return MPV_ERROR_INVALID_PARAMETER;
        }
        let Some(handle) = (unsafe { handle_ref(handle) }) else {
            return MPV_ERROR_INVALID_PARAMETER;
        };
        let Some(request) = handle.api.request_log_messages else {
            return MPV_ERROR_UNSUPPORTED;
        };
        // SAFETY: resolved libmpv entry point; libmpv copies the level string.
        unsafe { request(handle.raw, level) }
    })
}

/// Returns an owned copy of a string property, or null. Free with
/// [`crate::kino_string_free`].
///
/// # Safety
/// `handle` must be null or a live handle from [`kino_mpv_create`]; `name`
/// must be a valid NUL-terminated string.
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_get_property_string(
    handle: *mut c_void,
    name: *const c_char,
) -> *mut c_char {
    ffi_guard(ptr::null_mut(), || {
        if name.is_null() {
            return ptr::null_mut();
        }
        let Some(handle) = (unsafe { handle_ref(handle) }) else {
            return ptr::null_mut();
        };
        // SAFETY: resolved libmpv entry point and a live handle.
        let raw = unsafe { (handle.api.get_property_string)(handle.raw, name) };
        if raw.is_null() {
            return ptr::null_mut();
        }
        // SAFETY: mpv_get_property_string returns a NUL-terminated allocation
        // owned by the caller; copy it before handing memory back to libmpv.
        let value = unsafe { CStr::from_ptr(raw) }
            .to_string_lossy()
            .into_owned();
        // SAFETY: `raw` came from mpv_get_property_string; mpv_free is the
        // matching deallocator.
        unsafe { (handle.api.free)(raw as *mut c_void) };
        string_to_c(&value)
    })
}

/// Reads a double property. Returns an mpv error code; `out` is zeroed first.
///
/// # Safety
/// `handle` must be null or a live handle from [`kino_mpv_create`]; `name`
/// must be a valid NUL-terminated string and `out` a writable `double`.
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_get_property_double(
    handle: *mut c_void,
    name: *const c_char,
    out: *mut f64,
) -> i32 {
    ffi_guard(MPV_ERROR_INVALID_PARAMETER, || {
        if name.is_null() || out.is_null() {
            return MPV_ERROR_INVALID_PARAMETER;
        }
        // SAFETY: caller provides a writable double.
        unsafe { *out = 0.0 };
        let Some(handle) = (unsafe { handle_ref(handle) }) else {
            return MPV_ERROR_INVALID_PARAMETER;
        };
        // SAFETY: resolved libmpv entry point; MPV_FORMAT_DOUBLE writes one
        // double into `out`.
        unsafe {
            (handle.api.get_property)(handle.raw, name, MPV_FORMAT_DOUBLE, out as *mut c_void)
        }
    })
}

/// Reads a composite property (`track-list`, `chapter-list`, `metadata`, ...)
/// as owned JSON, or null when unavailable. Free with
/// [`crate::kino_string_free`].
///
/// # Safety
/// `handle` must be null or a live handle from [`kino_mpv_create`]; `name`
/// must be a valid NUL-terminated string.
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_get_property_node_json(
    handle: *mut c_void,
    name: *const c_char,
) -> *mut c_char {
    ffi_guard(ptr::null_mut(), || {
        if name.is_null() {
            return ptr::null_mut();
        }
        let Some(handle) = (unsafe { handle_ref(handle) }) else {
            return ptr::null_mut();
        };
        let mut node = MpvNode {
            u: MpvNodeU { int64: 0 },
            format: MPV_FORMAT_NONE,
        };
        // SAFETY: resolved libmpv entry point; MPV_FORMAT_NODE fills `node`
        // and the contents stay owned by libmpv until free_node_contents.
        let rc = unsafe {
            (handle.api.get_property)(
                handle.raw,
                name,
                MPV_FORMAT_NODE,
                &mut node as *mut MpvNode as *mut c_void,
            )
        };
        if rc < 0 {
            return ptr::null_mut();
        }
        // SAFETY: successful get_property(MPV_FORMAT_NODE) initializes node.
        let value = unsafe { node_to_value(&node) };
        // SAFETY: the node was initialized by libmpv; this is the matching
        // deallocator for its string/list/byte-array contents.
        unsafe { (handle.api.free_node_contents)(&mut node) };
        let json = serde_json::to_string(&value).unwrap_or_else(|_| "null".to_owned());
        string_to_c(&json)
    })
}

/// Waits for one event and returns it as owned camelCase JSON. `timeout_ms < 0`
/// waits indefinitely; `timeout_ms == 0` polls. Returns `{"id":0,"name":"none"}`
/// on timeout, or null on error/panic.
///
/// Supported payloads: `none`, `shutdown`, `file-loaded`, `end-file`
/// (`reason`, `error`), `pause`, `unpause`, `seek`, `playback-restart`,
/// `property-change` (`property`, `value`, `replyUserdata`) and `log-message`
/// (`prefix`, `level`, `text`, `logLevel`). Property change events are produced
/// for properties registered with [`kino_mpv_observe_property`]; `value` is a
/// string, boolean, integer, double or null (unavailable property), and the
/// JSON is fully owned either way.
///
/// # Safety
/// `handle` must be null or a live handle from [`kino_mpv_create`]. Destroy
/// must not race with this call.
#[no_mangle]
pub unsafe extern "C" fn kino_mpv_wait_event_json(
    handle: *mut c_void,
    timeout_ms: i32,
) -> *mut c_char {
    ffi_guard(ptr::null_mut(), || {
        let Some(handle) = (unsafe { handle_ref(handle) }) else {
            return ptr::null_mut();
        };
        let _waiter = handle
            .wait_lock
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let timeout = if timeout_ms < 0 {
            -1.0
        } else {
            f64::from(timeout_ms) / 1000.0
        };
        // SAFETY: the wait mutex guarantees a single mpv_wait_event caller per
        // handle; the returned event stays valid until the next call, and we
        // serialize it before releasing the mutex.
        let event = unsafe { (handle.api.wait_event)(handle.raw, timeout) };
        if event.is_null() {
            return ptr::null_mut();
        }
        // SAFETY: libmpv returned a valid event pointer for this call.
        let json = unsafe { event_to_json(&*event) };
        string_to_c(&json)
    })
}

fn event_name(event_id: c_int) -> &'static str {
    match event_id {
        MPV_EVENT_NONE => "none",
        MPV_EVENT_SHUTDOWN => "shutdown",
        MPV_EVENT_LOG_MESSAGE => "log-message",
        3 => "get-property-reply",
        4 => "set-property-reply",
        5 => "command-reply",
        6 => "start-file",
        MPV_EVENT_END_FILE => "end-file",
        MPV_EVENT_FILE_LOADED => "file-loaded",
        9 => "tracks-changed",
        10 => "track-switched",
        11 => "idle",
        MPV_EVENT_PAUSE => "pause",
        MPV_EVENT_UNPAUSE => "unpause",
        14 => "tick",
        15 => "script-input-dispatch",
        16 => "client-message",
        17 => "video-reconfig",
        18 => "audio-reconfig",
        19 => "metadata-update",
        MPV_EVENT_SEEK => "seek",
        MPV_EVENT_PLAYBACK_RESTART => "playback-restart",
        MPV_EVENT_PROPERTY_CHANGE => "property-change",
        24 => "queue-overflow",
        25 => "hook",
        _ => "unknown",
    }
}

unsafe fn c_string(pointer: *const c_char) -> Option<String> {
    if pointer.is_null() {
        None
    } else {
        // SAFETY: libmpv guarantees NUL-terminated event strings for the
        // duration of the call.
        Some(
            unsafe { CStr::from_ptr(pointer) }
                .to_string_lossy()
                .into_owned(),
        )
    }
}

fn string_value(value: Option<String>) -> Value {
    value.map(Value::String).unwrap_or(Value::Null)
}

unsafe fn property_value(format: c_int, data: *mut c_void) -> Value {
    if data.is_null() {
        return Value::Null;
    }
    match format {
        MPV_FORMAT_STRING | MPV_FORMAT_OSD_STRING => {
            // For events, data points to a char* (see mpv_event_property docs).
            let pointer = unsafe { *(data as *const *const c_char) };
            string_value(unsafe { c_string(pointer) })
        }
        MPV_FORMAT_FLAG => {
            // SAFETY: format tells us the pointee type.
            Value::Bool(unsafe { *(data as *const c_int) } != 0)
        }
        MPV_FORMAT_INT64 => {
            // SAFETY: format tells us the pointee type.
            Value::from(unsafe { *(data as *const i64) })
        }
        MPV_FORMAT_DOUBLE => {
            // SAFETY: format tells us the pointee type.
            let value = unsafe { *(data as *const f64) };
            serde_json::Number::from_f64(value)
                .map(Value::Number)
                .unwrap_or(Value::Null)
        }
        MPV_FORMAT_NODE => {
            // SAFETY: for MPV_FORMAT_NODE events `data` is an `mpv_node*`.
            unsafe { node_to_value(&*(data as *const MpvNode)) }
        }
        MPV_FORMAT_NONE => Value::Null,
        _ => Value::Null,
    }
}

/// Converts an `mpv_node` tree into `serde_json::Value`. Matches the shape of
/// `MPVNode.toJson()` from the Android AAR closely enough for the player UI:
/// maps become objects, arrays become arrays, byte arrays become null.
unsafe fn node_to_value(node: &MpvNode) -> Value {
    match node.format {
        MPV_FORMAT_STRING | MPV_FORMAT_OSD_STRING => {
            string_value(unsafe { c_string(node.u.string) })
        }
        MPV_FORMAT_FLAG => {
            // SAFETY: the active union field is selected by `format`.
            Value::Bool(unsafe { node.u.flag } != 0)
        }
        MPV_FORMAT_INT64 => {
            // SAFETY: the active union field is selected by `format`.
            Value::from(unsafe { node.u.int64 })
        }
        MPV_FORMAT_DOUBLE => {
            // SAFETY: the active union field is selected by `format`.
            let value = unsafe { node.u.double };
            serde_json::Number::from_f64(value)
                .map(Value::Number)
                .unwrap_or(Value::Null)
        }
        MPV_FORMAT_NODE_ARRAY | MPV_FORMAT_NODE_MAP => {
            // SAFETY: list formats store an `mpv_node_list*`.
            let list = unsafe { node.u.list };
            if list.is_null() {
                return Value::Null;
            }
            // SAFETY: libmpv owns the list for the duration of the node.
            let list = unsafe { &*list };
            if list.num <= 0 || list.values.is_null() {
                return if node.format == MPV_FORMAT_NODE_MAP {
                    Value::Object(Map::new())
                } else {
                    Value::Array(Vec::new())
                };
            }
            // SAFETY: `values` points to `num` initialized nodes.
            let values = unsafe { std::slice::from_raw_parts(list.values, list.num as usize) };
            if node.format == MPV_FORMAT_NODE_ARRAY {
                return Value::Array(
                    values
                        .iter()
                        .map(|value| unsafe { node_to_value(value) })
                        .collect(),
                );
            }
            let mut object = Map::new();
            for (index, value) in values.iter().enumerate() {
                let key = if list.keys.is_null() {
                    index.to_string()
                } else {
                    // SAFETY: map nodes carry a parallel `keys` array of
                    // `num` NUL-terminated strings.
                    let pointer = unsafe { *list.keys.add(index) };
                    unsafe { c_string(pointer) }.unwrap_or_else(|| index.to_string())
                };
                object.insert(key, unsafe { node_to_value(value) });
            }
            Value::Object(object)
        }
        _ => Value::Null,
    }
}

unsafe fn event_to_json(event: &MpvEvent) -> String {
    let event_id = event.event_id;
    let mut object = Map::new();
    object.insert("id".to_owned(), Value::from(event_id));
    object.insert(
        "name".to_owned(),
        Value::String(event_name(event_id).to_owned()),
    );
    if event.reply_userdata != 0 {
        object.insert(
            "replyUserdata".to_owned(),
            Value::from(event.reply_userdata),
        );
    }
    if event.error != 0 && event_id != MPV_EVENT_END_FILE {
        object.insert("error".to_owned(), Value::from(event.error));
    }

    match event_id {
        MPV_EVENT_END_FILE => {
            if event.data.is_null() {
                object.insert("reason".to_owned(), Value::Null);
                object.insert("error".to_owned(), Value::from(event.error));
            } else {
                // SAFETY: event_id selects mpv_event_end_file.
                let end_file = unsafe { &*(event.data as *const MpvEventEndFile) };
                object.insert("reason".to_owned(), Value::from(end_file.reason));
                object.insert("error".to_owned(), Value::from(end_file.error));
            }
        }
        MPV_EVENT_PROPERTY_CHANGE => {
            if event.data.is_null() {
                object.insert("property".to_owned(), Value::Null);
                object.insert("value".to_owned(), Value::Null);
            } else {
                // SAFETY: event_id selects mpv_event_property.
                let property = unsafe { &*(event.data as *const MpvEventProperty) };
                object.insert(
                    "property".to_owned(),
                    string_value(unsafe { c_string(property.name) }),
                );
                // SAFETY: the property data is valid for this event.
                object.insert("value".to_owned(), unsafe {
                    property_value(property.format, property.data)
                });
            }
        }
        MPV_EVENT_LOG_MESSAGE => {
            if !event.data.is_null() {
                // SAFETY: event_id selects mpv_event_log_message.
                let message = unsafe { &*(event.data as *const MpvEventLogMessage) };
                object.insert(
                    "prefix".to_owned(),
                    string_value(unsafe { c_string(message.prefix) }),
                );
                object.insert(
                    "level".to_owned(),
                    string_value(unsafe { c_string(message.level) }),
                );
                object.insert(
                    "text".to_owned(),
                    string_value(unsafe { c_string(message.text) }),
                );
                object.insert("logLevel".to_owned(), Value::from(message.log_level));
            }
        }
        // These events carry no payload in the spike ABI.
        MPV_EVENT_NONE
        | MPV_EVENT_SHUTDOWN
        | MPV_EVENT_FILE_LOADED
        | MPV_EVENT_PAUSE
        | MPV_EVENT_UNPAUSE
        | MPV_EVENT_SEEK
        | MPV_EVENT_PLAYBACK_RESTART => {}
        _ => {}
    }

    serde_json::to_string(&Value::Object(object))
        .unwrap_or_else(|_| "{\"id\":0,\"name\":\"none\"}".to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CString;

    #[test]
    fn event_names_match_the_c_api() {
        assert_eq!(event_name(MPV_EVENT_NONE), "none");
        assert_eq!(event_name(MPV_EVENT_SHUTDOWN), "shutdown");
        assert_eq!(event_name(MPV_EVENT_FILE_LOADED), "file-loaded");
        assert_eq!(event_name(MPV_EVENT_END_FILE), "end-file");
        assert_eq!(event_name(MPV_EVENT_PAUSE), "pause");
        assert_eq!(event_name(MPV_EVENT_SEEK), "seek");
        assert_eq!(event_name(MPV_EVENT_PLAYBACK_RESTART), "playback-restart");
        assert_eq!(event_name(MPV_EVENT_PROPERTY_CHANGE), "property-change");
    }

    #[test]
    fn none_event_is_camel_case_owned_json() {
        let event = MpvEvent {
            event_id: MPV_EVENT_NONE,
            error: 0,
            reply_userdata: 0,
            data: ptr::null_mut(),
        };
        let json = unsafe { event_to_json(&event) };
        assert_eq!(json, r#"{"id":0,"name":"none"}"#);
    }

    #[test]
    fn end_file_event_has_reason_and_error() {
        let mut end_file = MpvEventEndFile {
            reason: 0,
            error: 0,
            playlist_entry_id: 0,
            playlist_insert_id: 0,
            playlist_insert_num_entries: 0,
        };
        let event = MpvEvent {
            event_id: MPV_EVENT_END_FILE,
            error: 0,
            reply_userdata: 7,
            data: &mut end_file as *mut _ as *mut c_void,
        };
        let json = unsafe { event_to_json(&event) };
        assert!(json.contains(r#""id":7"#), "{json}");
        assert!(json.contains(r#""name":"end-file""#), "{json}");
        assert!(json.contains(r#""reason":0"#), "{json}");
        assert!(json.contains(r#""error":0"#), "{json}");
        assert!(json.contains(r#""replyUserdata":7"#), "{json}");
    }

    #[test]
    fn property_change_event_has_owned_value() {
        let value = 12.5_f64;
        let name = CString::new("time-pos").unwrap();
        let mut property = MpvEventProperty {
            name: name.as_ptr(),
            format: MPV_FORMAT_DOUBLE,
            data: &value as *const f64 as *mut c_void,
        };
        let event = MpvEvent {
            event_id: MPV_EVENT_PROPERTY_CHANGE,
            error: 0,
            reply_userdata: 1,
            data: &mut property as *mut _ as *mut c_void,
        };
        let json = unsafe { event_to_json(&event) };
        assert!(json.contains(r#""name":"property-change""#), "{json}");
        assert!(json.contains(r#""property":"time-pos""#), "{json}");
        assert!(json.contains(r#""value":12.5"#), "{json}");
        assert!(json.contains(r#""replyUserdata":1"#), "{json}");
    }

    #[test]
    fn property_change_serializes_every_observed_format() {
        fn render(name: &CString, format: c_int, data: *mut c_void) -> String {
            let mut property = MpvEventProperty {
                name: name.as_ptr(),
                format,
                data,
            };
            let event = MpvEvent {
                event_id: MPV_EVENT_PROPERTY_CHANGE,
                error: 0,
                reply_userdata: 9,
                data: &mut property as *mut _ as *mut c_void,
            };
            unsafe { event_to_json(&event) }
        }

        let track_list = CString::new("track-list").unwrap();
        let text = CString::new(r#"[{"id":1}]"#).unwrap();
        let text_pointer = text.as_ptr();
        let json = render(
            &track_list,
            MPV_FORMAT_STRING,
            &text_pointer as *const *const c_char as *mut c_void,
        );
        assert!(json.contains(r#""property":"track-list""#), "{json}");
        assert!(json.contains(r#""value":"[{\"id\":1}]""#), "{json}");

        let pause = CString::new("pause").unwrap();
        let mut flag: c_int = 1;
        let json = render(
            &pause,
            MPV_FORMAT_FLAG,
            &mut flag as *mut c_int as *mut c_void,
        );
        assert!(json.contains(r#""property":"pause""#), "{json}");
        assert!(json.contains(r#""value":true"#), "{json}");

        let count = CString::new("chapter-list/count").unwrap();
        let mut integer: i64 = -3;
        let json = render(
            &count,
            MPV_FORMAT_INT64,
            &mut integer as *mut i64 as *mut c_void,
        );
        assert!(json.contains(r#""value":-3"#), "{json}");

        let volume = CString::new("volume").unwrap();
        let json = render(&volume, MPV_FORMAT_DOUBLE, ptr::null_mut());
        assert!(json.contains(r#""property":"volume""#), "{json}");
        assert!(json.contains(r#""value":null"#), "{json}");

        let json = render(&volume, MPV_FORMAT_NONE, ptr::null_mut());
        assert!(json.contains(r#""value":null"#), "{json}");
    }

    #[test]
    fn node_to_value_serializes_scalars_arrays_and_maps() {
        let text = CString::new("hello").unwrap();
        let scalar = MpvNode {
            u: MpvNodeU {
                string: text.as_ptr() as *mut c_char,
            },
            format: MPV_FORMAT_STRING,
        };
        let json = serde_json::to_string(&unsafe { node_to_value(&scalar) }).unwrap();
        assert_eq!(json, r#""hello""#);

        let mut integer = MpvNode {
            u: MpvNodeU { int64: 7 },
            format: MPV_FORMAT_INT64,
        };
        let json = serde_json::to_string(&unsafe { node_to_value(&integer) }).unwrap();
        assert_eq!(json, "7");

        let mut values = [
            MpvNode {
                u: MpvNodeU { int64: 1 },
                format: MPV_FORMAT_INT64,
            },
            MpvNode {
                u: MpvNodeU { flag: 1 },
                format: MPV_FORMAT_FLAG,
            },
        ];
        let mut array_list = MpvNodeList {
            num: values.len() as c_int,
            values: values.as_mut_ptr(),
            keys: ptr::null_mut(),
        };
        let array = MpvNode {
            u: MpvNodeU {
                list: &mut array_list,
            },
            format: MPV_FORMAT_NODE_ARRAY,
        };
        let json = serde_json::to_string(&unsafe { node_to_value(&array) }).unwrap();
        assert_eq!(json, "[1,true]");

        let key = CString::new("id").unwrap();
        let mut map_values = [MpvNode {
            u: MpvNodeU { int64: 3 },
            format: MPV_FORMAT_INT64,
        }];
        let mut map_keys = [key.as_ptr() as *mut c_char];
        let mut map_list = MpvNodeList {
            num: 1,
            values: map_values.as_mut_ptr(),
            keys: map_keys.as_mut_ptr(),
        };
        let map = MpvNode {
            u: MpvNodeU { list: &mut map_list },
            format: MPV_FORMAT_NODE_MAP,
        };
        let json = serde_json::to_string(&unsafe { node_to_value(&map) }).unwrap();
        assert_eq!(json, r#"{"id":3}"#);

        integer.format = MPV_FORMAT_DOUBLE;
        integer.u.double = 2.5;
        let json = serde_json::to_string(&unsafe { node_to_value(&integer) }).unwrap();
        assert_eq!(json, "2.5");
    }

    #[test]
    fn observe_property_validates_arguments_without_a_handle() {
        let name = CString::new("volume").unwrap();
        unsafe {
            assert_eq!(
                kino_mpv_observe_property(ptr::null_mut(), 1, name.as_ptr(), MPV_FORMAT_DOUBLE),
                MPV_ERROR_INVALID_PARAMETER
            );
            assert_eq!(
                kino_mpv_observe_property(ptr::null_mut(), 1, ptr::null(), MPV_FORMAT_DOUBLE),
                MPV_ERROR_INVALID_PARAMETER
            );
            assert_eq!(
                kino_mpv_observe_property(ptr::null_mut(), 1, name.as_ptr(), 42),
                MPV_ERROR_INVALID_PARAMETER
            );
            assert_eq!(
                kino_mpv_unobserve_property(ptr::null_mut(), 1),
                MPV_ERROR_INVALID_PARAMETER
            );
        }
    }
}

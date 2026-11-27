//! Manual TLS smoke test for the loopback stream proxy.
//!
//! ```powershell
//! cargo run --release --example proxy_smoke
//! $env:KINO_PROXY_SMOKE_URL = "https://provider.example/master.m3u8"
//! cargo run --release --example proxy_smoke
//! ```
//!
//! This is intentionally not a unit test: it needs the public internet and a
//! provider URL that may change. It verifies rustls/webpki-roots, redirects and
//! playlist rewrite end-to-end through the same C ABI JNA uses.

use kino_core::{
    kino_proxy_base_url, kino_proxy_register, kino_proxy_start, kino_proxy_stop, kino_string_free,
};
use std::ffi::{CStr, CString};
use std::os::raw::c_char;

fn take_string(ptr: *mut c_char) -> String {
    if ptr.is_null() {
        return String::new();
    }
    let value = unsafe { CStr::from_ptr(ptr) }
        .to_string_lossy()
        .into_owned();
    unsafe { kino_string_free(ptr) };
    value
}

fn main() {
    let url = std::env::var("KINO_PROXY_SMOKE_URL")
        .unwrap_or_else(|_| "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8".to_string());
    let headers = r#"{"User-Agent":"KinoshkaProxySmoke/1.0"}"#;

    let host = CString::new("127.0.0.1").unwrap();
    let mut port = 0u32;
    let proxy = unsafe { kino_proxy_start(host.as_ptr(), 0, &mut port) };
    if proxy.is_null() {
        eprintln!("proxy start failed");
        std::process::exit(1);
    }
    let base = take_string(unsafe { kino_proxy_base_url(proxy) });
    println!("listening: {base} (port={port})");

    let url_c = CString::new(url.clone()).unwrap();
    let headers_c = CString::new(headers).unwrap();
    let proxy_url =
        take_string(unsafe { kino_proxy_register(proxy, url_c.as_ptr(), headers_c.as_ptr()) });
    if proxy_url.is_empty() {
        eprintln!("proxy register failed for {url}");
        unsafe { kino_proxy_stop(proxy) };
        std::process::exit(1);
    }
    println!("proxy URL: {proxy_url}");

    let response = ureq::get(&proxy_url)
        .header("User-Agent", "KinoshkaProxySmoke/1.0")
        .call();
    match response {
        Ok(mut response) => {
            let status = response.status().as_u16();
            let body = response.body_mut().read_to_string().unwrap_or_default();
            println!("status: {status}, bytes: {}", body.len());
            for line in body.lines().take(12) {
                println!("{line}");
            }
            if !body.contains("/s/") {
                eprintln!("warning: no rewritten /s/ URI in response");
            }
        }
        Err(error) => eprintln!("fetch failed: {error}"),
    }

    unsafe { kino_proxy_stop(proxy) };
}

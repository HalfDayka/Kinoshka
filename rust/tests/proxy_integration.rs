//! End-to-end test for the loopback stream proxy.
//!
//! A `tiny_http` upstream plays the provider CDN; the proxy is started through
//! the real C ABI, exactly like JNA does on desktop.

use kino_core::{
    kino_proxy_base_url, kino_proxy_register, kino_proxy_start, kino_proxy_stop,
    kino_proxy_unregister, KinoStreamProxy,
};
use std::ffi::{CStr, CString};
use std::io::Cursor;
use std::net::TcpListener;
use std::os::raw::c_char;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;
use tiny_http::{Header, Request, Response, Server, StatusCode};
use url::Url;

const PROVIDER_REFERER: &str = "https://provider.example/watch";
const PROVIDER_UA: &str = "KinoTest/1.0";
const HEADERS_JSON: &str =
    r#"{"Referer":"https://provider.example/watch","User-Agent":"KinoTest/1.0"}"#;

/// The test CDN is a loopback `tiny_http` server. Production policy blocks
/// loopback/private upstreams; this is the explicit test hook the native
/// proxy reads on start. Set once per test before `kino_proxy_start`.
fn allow_loopback_upstreams() {
    std::env::set_var("KINO_STREAM_PROXY_ALLOW_LOOPBACK", "1");
}

#[derive(Default)]
struct Seen {
    paths: Vec<String>,
    referers: Vec<String>,
    user_agents: Vec<String>,
    ranges: Vec<String>,
}

struct Upstream {
    address: String,
    stop: Arc<AtomicBool>,
    server: Arc<Server>,
    seen: Arc<Mutex<Seen>>,
    thread: Option<JoinHandle<()>>,
}

impl Upstream {
    fn start() -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let server = Arc::new(Server::from_listener(listener, None).unwrap());
        let stop = Arc::new(AtomicBool::new(false));
        let seen = Arc::new(Mutex::new(Seen::default()));

        let thread_server = Arc::clone(&server);
        let thread_stop = Arc::clone(&stop);
        let thread_seen = Arc::clone(&seen);
        let thread = thread::spawn(move || {
            while !thread_stop.load(Ordering::SeqCst) {
                match thread_server.recv_timeout(Duration::from_millis(50)) {
                    Ok(Some(request)) => handle_upstream(request, &thread_seen, address.port()),
                    Ok(None) => {}
                    Err(_) => break,
                }
            }
        });

        Self {
            address: format!("http://{}", address),
            stop,
            server,
            seen,
            thread: Some(thread),
        }
    }
}

impl Drop for Upstream {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        self.server.unblock();
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

fn header(name: &str, value: &str) -> Header {
    Header::from_bytes(name.as_bytes(), value.as_bytes()).unwrap()
}

fn request_header(request: &Request, name: &str) -> Option<String> {
    request
        .headers()
        .iter()
        .find(|header| header.field.as_str().as_str().eq_ignore_ascii_case(name))
        .map(|header| header.value.as_str().to_string())
}

fn handle_upstream(request: Request, seen: &Mutex<Seen>, port: u16) {
    let path = request
        .url()
        .split('?')
        .next()
        .unwrap_or_default()
        .to_string();
    {
        let mut seen = seen.lock().unwrap();
        seen.paths.push(path.clone());
        if let Some(value) = request_header(&request, "Referer") {
            seen.referers.push(value);
        }
        if let Some(value) = request_header(&request, "User-Agent") {
            seen.user_agents.push(value);
        }
        if let Some(value) = request_header(&request, "Range") {
            seen.ranges.push(value);
        }
    }

    match path.as_str() {
        "/master.m3u8" | "/real/master.m3u8" => {
            let mut response = Response::from_string(playlist(port));
            response.add_header(header("Content-Type", "application/vnd.apple.mpegurl"));
            let _ = request.respond(response);
        }
        "/redirect.m3u8" => {
            let mut response = Response::empty(302);
            response.add_header(header("Location", "/real/master.m3u8"));
            let _ = request.respond(response);
        }
        "/seg.ts" | "/real/seg.ts" => {
            let range = request_header(&request, "Range");
            if range.as_deref() == Some("bytes=0-3") {
                let mut response = Response::new(
                    StatusCode(206),
                    Vec::new(),
                    Cursor::new(b"0123".to_vec()),
                    Some(4),
                    None,
                )
                .with_chunked_threshold(usize::MAX);
                response.add_header(header("Content-Type", "video/mp2t"));
                response.add_header(header("Content-Range", "bytes 0-3/10"));
                response.add_header(header("Accept-Ranges", "bytes"));
                let _ = request.respond(response);
            } else {
                let mut response = Response::from_data(b"0123456789".to_vec());
                response.add_header(header("Content-Type", "video/mp2t"));
                response.add_header(header("Accept-Ranges", "bytes"));
                let _ = request.respond(response);
            }
        }
        "/key.bin" => {
            let mut response = Response::from_data(vec![0u8; 16]);
            response.add_header(header("Content-Type", "application/octet-stream"));
            let _ = request.respond(response);
        }
        "/plain.bin" => {
            let mut response = Response::from_data(b"plain-data".to_vec());
            response.add_header(header("Content-Type", "application/octet-stream"));
            response.add_header(header("Accept-Ranges", "bytes"));
            let _ = request.respond(response);
        }
        "/abs/seg2.ts" | "/proto/seg3.ts" => {
            let mut response = Response::from_data(b"segment".to_vec());
            response.add_header(header("Content-Type", "video/mp2t"));
            let _ = request.respond(response);
        }
        _ => {
            let _ = request.respond(Response::empty(404));
        }
    }
}

fn playlist(port: u16) -> String {
    format!(
        "#EXTM3U\n\
         #EXT-X-VERSION:3\n\
         #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"en\",URI=\"audio.m3u8\"\n\
         #EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n\
         #EXT-X-MAP:URI=\"init.mp4\"\n\
         #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=100000,URI=\"iframes.m3u8\"\n\
         #EXTINF:2.0,\n\
         seg.ts\n\
         #EXTINF:2.0,\n\
         /abs/seg2.ts\n\
         #EXTINF:2.0,\n\
         //127.0.0.1:{port}/proto/seg3.ts\n"
    )
}

fn take_string(pointer: *mut c_char) -> String {
    assert!(!pointer.is_null());
    // SAFETY: the pointer comes from the library and is freed exactly once.
    let value = unsafe { CStr::from_ptr(pointer) }
        .to_string_lossy()
        .into_owned();
    unsafe { kino_core::kino_string_free(pointer) };
    value
}

fn register(proxy: *mut KinoStreamProxy, url: &str, headers: &str) -> Option<String> {
    let url = CString::new(url).unwrap();
    let headers = CString::new(headers).unwrap();
    // SAFETY: proxy is live and both C strings outlive the call.
    let pointer = unsafe { kino_proxy_register(proxy, url.as_ptr(), headers.as_ptr()) };
    if pointer.is_null() {
        None
    } else {
        Some(take_string(pointer))
    }
}

fn unregister(proxy: *mut KinoStreamProxy, id_or_url: &str) -> i32 {
    let value = CString::new(id_or_url).unwrap();
    // SAFETY: proxy is live and the C string outlives the call.
    unsafe { kino_proxy_unregister(proxy, value.as_ptr()) }
}

fn test_agent() -> ureq::Agent {
    ureq::Agent::config_builder()
        .timeout_global(Some(Duration::from_secs(10)))
        .build()
        .into()
}

/// Agent that returns 4xx/5xx as responses instead of errors, so the status
/// of an unregistered route can be asserted directly.
fn status_agent() -> ureq::Agent {
    ureq::Agent::config_builder()
        .timeout_global(Some(Duration::from_secs(10)))
        .http_status_as_error(false)
        .build()
        .into()
}

fn response_header(response: &ureq::http::Response<ureq::Body>, name: &str) -> String {
    response
        .headers()
        .get(name)
        .and_then(|value| value.to_str().ok())
        .unwrap_or_default()
        .to_string()
}

fn assert_route_url(url: &str, base: &str) {
    assert!(url.starts_with(&format!("{base}/s/")), "{url}");
    assert!(!url.contains("?u="), "{url}");
}

fn attribute_url(line: &str) -> &str {
    let start = line.find("URI=\"").expect("attribute without URI") + 5;
    let end = line[start..].find('"').unwrap() + start;
    &line[start..end]
}

/// Fetching a short route is the only public way to observe its target: the
/// proxy map is private and playlists only expose opaque `/s/{id}` ids.
fn fetched_path(agent: &ureq::Agent, upstream: &Upstream, url: &str) -> String {
    let response = agent.get(url).call().unwrap();
    assert_eq!(response.status().as_u16(), 200, "{url}");
    upstream
        .seen
        .lock()
        .unwrap()
        .paths
        .last()
        .cloned()
        .expect("upstream request")
}

fn proxied_lines(playlist: &str) -> Vec<&str> {
    playlist
        .lines()
        .filter(|line| !line.starts_with('#') && !line.is_empty())
        .collect()
}

#[test]
fn rewrites_playlist_relays_range_and_sets_cors() {
    let upstream = Upstream::start();
    allow_loopback_upstreams();
    let mut port = 0u32;
    let host = CString::new("127.0.0.1").unwrap();
    // SAFETY: host is a valid C string and port points to writable memory.
    let proxy = unsafe { kino_proxy_start(host.as_ptr(), 0, &mut port) };
    assert!(!proxy.is_null(), "proxy failed to start");
    assert!(port > 0);
    let base = take_string(unsafe { kino_proxy_base_url(proxy) });
    assert_eq!(base, format!("http://127.0.0.1:{port}"));

    let master = register(
        proxy,
        &format!("{}/master.m3u8", upstream.address),
        HEADERS_JSON,
    )
    .expect("playlist registration failed");
    assert!(master.starts_with(&format!("{base}/s/")));
    assert!(!master.contains("?u="), "playlists use the bare route");

    let agent = test_agent();
    let mut response = agent.get(&master).call().unwrap();
    assert_eq!(response.status().as_u16(), 200);
    assert!(response_header(&response, "content-type").contains("mpegurl"));
    assert_eq!(
        response_header(&response, "access-control-allow-origin"),
        "*"
    );
    assert_eq!(
        response_header(&response, "access-control-allow-headers"),
        "Range, Content-Type, Origin"
    );
    assert_eq!(
        response_header(&response, "access-control-expose-headers"),
        "Content-Range, Content-Length, Accept-Ranges"
    );
    assert_eq!(
        response_header(&response, "access-control-allow-methods"),
        "GET, OPTIONS"
    );

    let body = response.body_mut().read_to_string().unwrap();
    assert!(body.starts_with("#EXTM3U"));
    assert!(
        !body.contains("#EXT-X-ENDLIST"),
        "live playlist must stay live"
    );

    let raw_uris = proxied_lines(&body);
    for (line, expected) in raw_uris.iter().zip(["/seg.ts", "/abs/seg2.ts", "/proto/seg3.ts"]) {
        assert_route_url(line, &base);
        assert_eq!(fetched_path(&agent, &upstream, line), expected);
    }

    let key = body
        .lines()
        .find(|line| line.starts_with("#EXT-X-KEY"))
        .unwrap();
    let map = body
        .lines()
        .find(|line| line.starts_with("#EXT-X-MAP"))
        .unwrap();
    let media = body
        .lines()
        .find(|line| line.starts_with("#EXT-X-MEDIA"))
        .unwrap();
    let iframe = body
        .lines()
        .find(|line| line.starts_with("#EXT-X-I-FRAME-STREAM-INF"))
        .unwrap();
    for line in [key, map, media, iframe] {
        assert_route_url(attribute_url(line), &base);
    }
    // The key is served by the test CDN, so the route's target is observable.
    assert_eq!(
        fetched_path(&agent, &upstream, attribute_url(key)),
        "/key.bin"
    );

    let segment = raw_uris[0];
    let response = agent
        .get(segment)
        .header("Range", "bytes=0-3")
        .call()
        .unwrap();
    assert_eq!(response.status().as_u16(), 206);
    assert_eq!(response_header(&response, "content-range"), "bytes 0-3/10");
    assert_eq!(response_header(&response, "content-length"), "4");
    assert_eq!(response_header(&response, "accept-ranges"), "bytes");
    assert_eq!(
        response_header(&response, "access-control-allow-origin"),
        "*"
    );
    let bytes = response.into_body().read_to_vec().unwrap();
    assert_eq!(bytes, b"0123");

    let response = agent.head(&master).call().unwrap();
    assert_eq!(response.status().as_u16(), 200);
    assert!(response_header(&response, "content-type").contains("mpegurl"));
    assert!(
        response_header(&response, "content-length")
            .parse::<usize>()
            .unwrap()
            > 0
    );
    assert!(response.into_body().read_to_vec().unwrap().is_empty());

    let response = agent.options(&master).call().unwrap();
    assert_eq!(response.status().as_u16(), 204);
    assert_eq!(
        response_header(&response, "access-control-allow-methods"),
        "GET, OPTIONS"
    );
    assert_eq!(
        response_header(&response, "access-control-allow-headers"),
        "Range, Content-Type, Origin"
    );

    {
        let seen = upstream.seen.lock().unwrap();
        assert!(seen.referers.len() >= 2);
        assert!(seen.referers.iter().all(|value| value == PROVIDER_REFERER));
        assert!(seen.user_agents.iter().all(|value| value == PROVIDER_UA));
        assert!(seen.ranges.iter().any(|value| value == "bytes=0-3"));
    }

    unsafe { kino_proxy_stop(proxy) };
}

#[test]
fn registers_without_probing_and_relays_non_playlist_bytes() {
    let upstream = Upstream::start();
    allow_loopback_upstreams();
    let mut port = 0u32;
    let host = CString::new("127.0.0.1").unwrap();
    let proxy = unsafe { kino_proxy_start(host.as_ptr(), 0, &mut port) };
    assert!(!proxy.is_null());
    let base = take_string(unsafe { kino_proxy_base_url(proxy) });

    let plain = format!("{}/plain.bin?token=abc", upstream.address);
    let local = register(proxy, &plain, HEADERS_JSON).expect("segment registration failed");
    assert!(local.starts_with(&format!("{base}/s/")));
    assert!(
        !local.contains("?u="),
        "register must not probe or encode the upstream"
    );
    assert!(
        upstream.seen.lock().unwrap().paths.is_empty(),
        "register must not touch the upstream"
    );

    let response = test_agent().get(&local).call().unwrap();
    assert_eq!(response.status().as_u16(), 200);
    assert_eq!(
        response_header(&response, "content-type"),
        "application/octet-stream"
    );
    assert_eq!(
        response_header(&response, "access-control-allow-origin"),
        "*"
    );
    assert_eq!(response.into_body().read_to_vec().unwrap(), b"plain-data");
    assert_eq!(
        upstream.seen.lock().unwrap().paths,
        vec!["/plain.bin".to_string()]
    );

    unsafe { kino_proxy_stop(proxy) };
}

#[test]
fn follows_redirects_and_rewrites_against_the_final_url() {
    let upstream = Upstream::start();
    allow_loopback_upstreams();
    let mut port = 0u32;
    let host = CString::new("127.0.0.1").unwrap();
    let proxy = unsafe { kino_proxy_start(host.as_ptr(), 0, &mut port) };
    assert!(!proxy.is_null());

    let master = register(
        proxy,
        &format!("{}/redirect.m3u8", upstream.address),
        HEADERS_JSON,
    )
    .expect("redirect registration failed");
    assert!(!master.contains("?u="), "the redirect target is a playlist");

    let base = take_string(unsafe { kino_proxy_base_url(proxy) });
    let agent = test_agent();
    let response = agent.get(&master).call().unwrap();
    let body = response.into_body().read_to_string().unwrap();
    let first_segment = proxied_lines(&body)[0];
    assert_route_url(first_segment, &base);
    assert_eq!(
        fetched_path(&agent, &upstream, first_segment),
        "/real/seg.ts"
    );

    unsafe { kino_proxy_stop(proxy) };
}

#[test]
fn unregister_by_id_path_and_full_url_makes_the_route_404() {
    allow_loopback_upstreams();
    let mut port = 0u32;
    let host = CString::new("127.0.0.1").unwrap();
    // SAFETY: host is a valid C string and port points to writable memory.
    let proxy = unsafe { kino_proxy_start(host.as_ptr(), 0, &mut port) };
    assert!(!proxy.is_null(), "proxy failed to start");
    let agent = status_agent();

    // Full proxy URL.
    let first = register(proxy, "https://cdn.example/first.m3u8", HEADERS_JSON)
        .expect("first registration failed");
    assert_eq!(
        unregister(proxy, &first),
        1,
        "full URL must remove the route"
    );
    assert_eq!(agent.get(&first).call().unwrap().status().as_u16(), 404);
    assert_eq!(unregister(proxy, &first), 0, "route is already gone");

    // Local path.
    let second = register(proxy, "https://cdn.example/second.m3u8", HEADERS_JSON)
        .expect("second registration failed");
    let path = Url::parse(&second).unwrap().path().to_string();
    assert_eq!(unregister(proxy, &path), 1, "path must remove the route");
    assert_eq!(agent.get(&second).call().unwrap().status().as_u16(), 404);

    // Bare id.
    let third = register(proxy, "https://cdn.example/third.m3u8", HEADERS_JSON)
        .expect("third registration failed");
    let id = Url::parse(&third)
        .unwrap()
        .path()
        .rsplit('/')
        .next()
        .unwrap()
        .to_string();
    assert_eq!(unregister(proxy, &id), 1, "id must remove the route");
    assert_eq!(agent.get(&third).call().unwrap().status().as_u16(), 404);

    // Unknown/invalid input and null pointers.
    assert_eq!(unregister(proxy, "missing-id"), 0);
    assert_eq!(unregister(proxy, "/s/missing-id"), 0);
    assert_eq!(unregister(proxy, ""), 0);
    assert_eq!(unregister(proxy, "/not-a-route"), 0);
    let valid = CString::new("missing-id").unwrap();
    assert_eq!(
        unsafe { kino_proxy_unregister(std::ptr::null_mut(), valid.as_ptr()) },
        0
    );
    assert_eq!(unsafe { kino_proxy_unregister(proxy, std::ptr::null()) }, 0);

    unsafe { kino_proxy_stop(proxy) };
}

#[test]
fn rejects_non_http_urls_and_bad_handles() {
    let upstream = Upstream::start();
    allow_loopback_upstreams();
    let mut port = 0u32;
    let host = CString::new("127.0.0.1").unwrap();
    let proxy = unsafe { kino_proxy_start(host.as_ptr(), 0, &mut port) };
    assert!(!proxy.is_null());

    assert!(register(proxy, "file:///etc/passwd", "{}").is_none());
    assert!(register(proxy, "ftp://example.com/a.ts", "{}").is_none());
    assert!(register(proxy, "not a url", "{}").is_none());
    assert!(register(
        proxy,
        &format!("{}/master.m3u8", upstream.address),
        r#"{"Referer":42}"#
    )
    .is_none());

    let url = CString::new(format!("{}/master.m3u8", upstream.address)).unwrap();
    assert!(
        unsafe { kino_proxy_register(std::ptr::null_mut(), url.as_ptr(), std::ptr::null()) }
            .is_null()
    );
    assert!(unsafe { kino_proxy_base_url(std::ptr::null_mut()) }.is_null());
    let mut unused_port = 0u32;
    assert!(unsafe { kino_proxy_start(std::ptr::null(), 0, &mut unused_port) }.is_null());
    assert!(unsafe { kino_proxy_start(host.as_ptr(), 0, std::ptr::null_mut()) }.is_null());
    unsafe { kino_proxy_stop(std::ptr::null_mut()) };

    unsafe { kino_proxy_stop(proxy) };
}

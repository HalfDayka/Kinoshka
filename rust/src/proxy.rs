//! Loopback HTTP proxy for HLS playlists and media segments.
//!
//! The proxy sits between the player and a provider CDN. It injects the
//! provider headers, follows redirects, and rewrites playlist URIs so that
//! nested requests keep going through the proxy. See `PROXY.md` for the
//! contract.
//!
//! Only `http`/`https` upstreams are accepted. The listener should normally be
//! bound to loopback; `host` is passed through verbatim so LAN/Cast use can be
//! enabled by the caller later.

use base64::engine::general_purpose::{URL_SAFE, URL_SAFE_NO_PAD};
use base64::Engine as _;
use serde_json::Value;
use std::collections::HashMap;
use std::ffi::CStr;
use std::io::{self, Cursor, Read};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, TcpListener};
use std::os::raw::{c_char, c_int};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, RwLock};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tiny_http::{Header, Method, Request, Response, Server, StatusCode};
use ureq::config::Config;
use ureq::unversioned::resolver::{DefaultResolver, ResolvedSocketAddrs, Resolver};
use ureq::unversioned::transport::{DefaultConnector, NextTimeout};
use ureq::{Agent, ResponseExt};
use url::Url;

const DEFAULT_USER_AGENT: &str = "KinoshkaProxy/0.1";

// Phase timeouts: the body itself is streamed, so there is deliberately no
// global deadline for it. `timeout_per_read` restarts on every transport
// read and catches stalled upstreams without killing long downloads.
const UPSTREAM_RESOLVE_TIMEOUT: Duration = Duration::from_secs(10);
const UPSTREAM_CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const UPSTREAM_REQUEST_TIMEOUT: Duration = Duration::from_secs(10);
const UPSTREAM_HEADER_TIMEOUT: Duration = Duration::from_secs(30);
const UPSTREAM_READ_IDLE_TIMEOUT: Duration = Duration::from_secs(45);
const UPSTREAM_WRITE_IDLE_TIMEOUT: Duration = Duration::from_secs(30);
const MAX_UPSTREAM_HEADER_BYTES: usize = 64 * 1024;
const MAX_REDIRECTS: usize = 10;

/// Number of bytes inspected before deciding whether a body is a playlist.
/// `#EXTM3U` is detected after a BOM/whitespace within a few bytes; this cap
/// only exists for hostile inputs with huge leading whitespace.
const HLS_SNIFF_BYTES: usize = 16 * 1024;
/// Playlists are rewritten in memory. Real-world playlists are far smaller;
/// anything above the cap is streamed through untouched rather than buffered.
const MAX_PLAYLIST_BYTES: usize = 8 * 1024 * 1024;

const CORS_ALLOW_HEADERS: &str = "Range, Content-Type, Origin";
const CORS_EXPOSE_HEADERS: &str = "Content-Range, Content-Length, Accept-Ranges";
const CORS_ALLOW_METHODS: &str = "GET, OPTIONS";

/// Idle lifetime of a registered route. Routes are not re-registered while a
/// playlist is playing, so an actively requested route is touched on lookup
/// and only truly idle routes expire.
// 6h idle timeout: a paused player may not request anything for a long time,
// and the Kotlin LRU may still hand out the same proxy URL on resume. The cap
// (512) keeps memory bounded, so a longer TTL is safe here.
const ROUTE_TTL: Duration = Duration::from_secs(6 * 60 * 60);
/// Hard upper bound for the route map. The oldest (least recently used) route
/// is evicted when a registration would exceed the cap.
// A single Collaps master expands into one nested route per video/audio segment; a
// feature-length title needs >8k routes before playback even starts. The old 8k cap
// evicted the EDL/master routes that mpv had not opened yet (HTTP 404 from loopback).
const MAX_ROUTES: usize = 65_536;

static ROUTE_COUNTER: AtomicU64 = AtomicU64::new(1);

/// Upstream host/IP policy. The proxy is only a loopback bridge to a provider
/// CDN, so any address that points into the local machine, a LAN, link-local
/// metadata, or multicast must never be fetched.
///
/// `allow_loopback` and `allowed_hosts` are explicit test/debug hooks. They are
/// configured once when the native proxy starts and never widen the policy for
/// normal application runs:
///
/// * `KINO_STREAM_PROXY_ALLOW_LOOPBACK=1` permits loopback upstreams only.
/// * `KINO_STREAM_PROXY_ALLOW_HOSTS=host1,host2` permits exactly those hosts
///   (useful for a local test CDN behind a hostname).
#[derive(Clone, Debug, Default)]
struct UpstreamPolicy {
    allow_loopback: bool,
    allowed_hosts: Arc<Vec<String>>,
}

impl UpstreamPolicy {
    fn from_env() -> Self {
        let allow_loopback = std::env::var("KINO_STREAM_PROXY_ALLOW_LOOPBACK")
            .map(|value| {
                matches!(
                    value.trim().to_ascii_lowercase().as_str(),
                    "1" | "true" | "yes"
                )
            })
            .unwrap_or(false);
        let allowed_hosts = std::env::var("KINO_STREAM_PROXY_ALLOW_HOSTS")
            .map(|value| {
                value
                    .split(',')
                    .map(normalize_host)
                    .filter(|host| !host.is_empty())
                    .collect::<Vec<_>>()
            })
            .unwrap_or_default();
        Self {
            allow_loopback,
            allowed_hosts: Arc::new(allowed_hosts),
        }
    }

    #[cfg(test)]
    fn loopback_for_tests() -> Self {
        Self {
            allow_loopback: true,
            allowed_hosts: Arc::new(Vec::new()),
        }
    }

    #[cfg(test)]
    fn allow_host_for_tests(host: &str) -> Self {
        Self {
            allow_loopback: false,
            allowed_hosts: Arc::new(vec![normalize_host(host)]),
        }
    }

    /// Fast, DNS-free check used when a route is registered and before every
    /// hop (including redirects and nested `?u=` targets).
    fn host_allowed(&self, raw_host: &str) -> bool {
        let host = normalize_host(raw_host);
        if host.is_empty() {
            return false;
        }
        if self.explicitly_allowed(&host) {
            return true;
        }
        if is_localhost_name(&host) {
            return self.allow_loopback;
        }
        match host.parse::<IpAddr>() {
            Ok(ip) => self.ip_allowed(ip),
            // Hostnames are checked again with resolved addresses by
            // `SafeResolver`; this call cannot do DNS without changing the
            // network-free registration contract.
            Err(_) => true,
        }
    }

    fn explicitly_allowed(&self, host: &str) -> bool {
        let host = normalize_host(host);
        self.allowed_hosts
            .iter()
            .any(|allowed| allowed.eq_ignore_ascii_case(&host))
    }

    fn ip_allowed(&self, ip: IpAddr) -> bool {
        match ip {
            IpAddr::V4(ipv4) => {
                (self.allow_loopback && ipv4.is_loopback()) || !is_blocked_ipv4(ipv4)
            }
            IpAddr::V6(ipv6) => {
                // Loopback is checked first: `to_ipv4()` would translate `::1`
                // to 0.0.0.1, which is not loopback. IPv4-mapped and the
                // deprecated IPv4-compatible forms then follow IPv4 rules so
                // `::ffff:127.0.0.1` / `::127.0.0.1` cannot slip through.
                if ipv6.is_loopback() {
                    return self.allow_loopback;
                }
                if let Some(ipv4) = ipv6.to_ipv4() {
                    return self.ip_allowed(IpAddr::V4(ipv4));
                }
                !is_blocked_ipv6(ipv6)
            }
        }
    }
}

fn normalize_host(raw: &str) -> String {
    let host = raw.trim().trim_end_matches('.');
    let host = host
        .strip_prefix('[')
        .and_then(|value| value.strip_suffix(']'))
        .unwrap_or(host);
    host.trim_end_matches('.').to_ascii_lowercase()
}

fn is_localhost_name(host: &str) -> bool {
    matches!(
        host,
        "localhost" | "localhost.localdomain" | "ip6-localhost" | "ip6-loopback"
    ) || host.ends_with(".localhost")
}

fn is_blocked_ipv4(ip: Ipv4Addr) -> bool {
    let octets = ip.octets();
    ip.is_unspecified()
        || ip.is_loopback()
        || ip.is_private()
        || ip.is_link_local()
        || ip.is_broadcast()
        || ip.is_multicast()
        // "This network" (0.0.0.0/8), CGNAT (100.64/10), benchmarking
        // (198.18/15), IETF protocol assignments (192.0.0/24) and the
        // reserved 240/4 block.
        || octets[0] == 0
        || (octets[0] == 100 && (64..=127).contains(&octets[1]))
        || (octets[0] == 198 && matches!(octets[1], 18 | 19))
        || (octets[0] == 192 && octets[1] == 0 && octets[2] == 0)
        || octets[0] >= 240
}

fn is_blocked_ipv6(ip: Ipv6Addr) -> bool {
    let segments = ip.segments();
    // Well-known NAT64 prefix 64:ff9b::/96 embeds an IPv4 target. Apply IPv4
    // rules so `64:ff9b::127.0.0.1` cannot reach loopback through a translator.
    if segments[0] == 0x0064
        && segments[1] == 0xff9b
        && segments[2..6].iter().all(|segment| *segment == 0)
    {
        let mapped = Ipv4Addr::new(
            (segments[6] >> 8) as u8,
            (segments[6] & 0xff) as u8,
            (segments[7] >> 8) as u8,
            (segments[7] & 0xff) as u8,
        );
        if is_blocked_ipv4(mapped) {
            return true;
        }
    }

    // IPv4-translated prefix `::ffff:0:0/96` (RFC 2765). Some stacks can
    // translate it to IPv4 even though `to_ipv4()` does not recognise it.
    if segments[..6] == [0, 0, 0, 0, 0xffff, 0] {
        let mapped = Ipv4Addr::new(
            (segments[6] >> 8) as u8,
            (segments[6] & 0xff) as u8,
            (segments[7] >> 8) as u8,
            (segments[7] & 0xff) as u8,
        );
        if is_blocked_ipv4(mapped) {
            return true;
        }
    }

    ip.is_unspecified()
        || ip.is_loopback()
        || ip.is_multicast()
        || ip.is_unicast_link_local()
        // Unique local fc00::/7 and the deprecated site-local fec0::/10.
        || (segments[0] & 0xfe00) == 0xfc00
        || (segments[0] & 0xffc0) == 0xfec0
}

fn blocked_upstream_error() -> ureq::Error {
    ureq::Error::Io(io::Error::new(
        io::ErrorKind::PermissionDenied,
        "upstream address blocked by policy",
    ))
}

/// Resolver adapter for ureq. It runs the normal system resolver and rejects
/// the request if any returned address is outside the policy. Because ureq
/// connects to exactly these addresses, this also covers DNS rebinding and
/// redirect targets resolved through the same agent.
#[derive(Debug, Clone)]
struct SafeResolver {
    policy: UpstreamPolicy,
}

impl Resolver for SafeResolver {
    fn resolve(
        &self,
        uri: &ureq::http::Uri,
        config: &Config,
        timeout: NextTimeout,
    ) -> Result<ResolvedSocketAddrs, ureq::Error> {
        let host = uri
            .authority()
            .map(|authority| authority.host())
            .unwrap_or_default();
        if !self.policy.host_allowed(host) {
            return Err(blocked_upstream_error());
        }

        let addresses = DefaultResolver::default().resolve(uri, config, timeout)?;
        if self.policy.explicitly_allowed(host) {
            return Ok(addresses);
        }
        for address in addresses.iter() {
            if !self.policy.ip_allowed(address.ip()) {
                return Err(blocked_upstream_error());
            }
        }
        Ok(addresses)
    }
}

#[derive(Clone)]
struct Route {
    url: Url,
    headers: Vec<(String, String)>,
    /// Registration time, refreshed on each successful lookup. TTL therefore
    /// behaves as an idle timeout and cannot kill a stream that is playing.
    created_at: Instant,
}

/// Route map with TTL cleanup and a hard capacity bound.
struct RouteTable {
    routes: HashMap<String, Route>,
    ttl: Duration,
    max_routes: usize,
}

impl RouteTable {
    fn with_limits(ttl: Duration, max_routes: usize) -> Self {
        Self {
            routes: HashMap::new(),
            ttl,
            max_routes: max_routes.max(1),
        }
    }

    fn purge_expired(&mut self, now: Instant) {
        let ttl = self.ttl;
        self.routes
            .retain(|_, route| now.saturating_duration_since(route.created_at) < ttl);
    }

    fn insert(&mut self, id: String, route: Route) {
        let now = Instant::now();
        self.purge_expired(now);

        // Evict the least recently used route before inserting a new one so
        // the map never exceeds `max_routes`.
        while self.routes.len() >= self.max_routes {
            let oldest = self
                .routes
                .iter()
                .min_by_key(|(_, route)| route.created_at)
                .map(|(id, _)| id.clone());
            let Some(oldest) = oldest else {
                break;
            };
            self.routes.remove(&oldest);
        }

        self.routes.insert(id, route);
    }

    /// Looks up a route and refreshes its timestamp. The clone is taken before
    /// the lock is released, so an in-flight request keeps its own copy even
    /// if the route is evicted or unregistered meanwhile.
    fn get(&mut self, id: &str) -> Option<Route> {
        let now = Instant::now();
        self.purge_expired(now);
        let route = self.routes.get_mut(id)?;
        route.created_at = now;
        Some(route.clone())
    }

    fn remove(&mut self, id: &str) -> bool {
        self.routes.remove(id).is_some()
    }
}

struct Shared {
    base_url: String,
    routes: RwLock<RouteTable>,
    policy: UpstreamPolicy,
    agent: Agent,
    server: Arc<Server>,
    stop: AtomicBool,
}

/// Opaque handle returned by [`kino_proxy_start`].
pub struct KinoStreamProxy {
    shared: Arc<Shared>,
    thread: Option<JoinHandle<()>>,
}

impl KinoStreamProxy {
    pub(crate) fn start(host: &str, port: u16) -> io::Result<(Box<Self>, u16)> {
        Self::start_with_policy(host, port, UpstreamPolicy::from_env())
    }

    fn start_with_policy(
        host: &str,
        port: u16,
        policy: UpstreamPolicy,
    ) -> io::Result<(Box<Self>, u16)> {
        let listener = TcpListener::bind((host, port))?;
        let local = listener.local_addr()?;
        let server = Server::from_listener(listener, None)
            .map_err(|error| io::Error::other(error.to_string()))?;
        let server = Arc::new(server);
        let agent = build_agent(policy.clone());

        let shared = Arc::new(Shared {
            base_url: format_base_url(local),
            routes: RwLock::new(RouteTable::with_limits(ROUTE_TTL, MAX_ROUTES)),
            policy,
            agent,
            server,
            stop: AtomicBool::new(false),
        });

        let loop_shared = Arc::clone(&shared);
        let thread = thread::Builder::new()
            .name("kino-stream-proxy".to_string())
            .spawn(move || run_server(loop_shared))?;

        Ok((
            Box::new(Self {
                shared,
                thread: Some(thread),
            }),
            local.port(),
        ))
    }

    pub(crate) fn base_url(&self) -> &str {
        &self.shared.base_url
    }

    pub(crate) fn register(&self, url_text: &str, headers_json: Option<&str>) -> Option<String> {
        let url = parse_upstream_url(url_text)?;
        if !self
            .shared
            .policy
            .host_allowed(url.host_str().unwrap_or_default())
        {
            return None;
        }
        let headers = parse_headers(headers_json)?;
        let id = new_route_id();

        // Registration must stay free of upstream traffic: signed segment URLs
        // are often single-use, and the response type (playlist vs bytes) is
        // only known once the real request is served. Store the original URL
        // and let `handle_request` follow redirects and rewrite playlists.
        {
            let mut routes = write_lock(&self.shared.routes);
            routes.insert(
                id.clone(),
                Route {
                    url,
                    headers,
                    created_at: Instant::now(),
                },
            );
        }

        Some(format!("{}/s/{}", self.shared.base_url, id))
    }

    /// Removes a route by id (`abc`), by local path (`/s/abc`), or by its full
    /// proxy URL (`http://host:port/s/abc`). Returns true when it existed.
    pub(crate) fn unregister(&self, id_or_url: &str) -> bool {
        let Some(id) = parse_route_id(id_or_url) else {
            return false;
        };
        write_lock(&self.shared.routes).remove(&id)
    }

    fn stop_inner(&mut self) {
        if self.shared.stop.swap(true, Ordering::SeqCst) {
            return;
        }
        self.shared.server.unblock();
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

impl Drop for KinoStreamProxy {
    fn drop(&mut self) {
        let _ = catch_unwind(AssertUnwindSafe(|| self.stop_inner()));
    }
}

fn build_agent(policy: UpstreamPolicy) -> Agent {
    let config = Agent::config_builder()
        .timeout_resolve(Some(UPSTREAM_RESOLVE_TIMEOUT))
        .timeout_connect(Some(UPSTREAM_CONNECT_TIMEOUT))
        .timeout_send_request(Some(UPSTREAM_REQUEST_TIMEOUT))
        .timeout_recv_response(Some(UPSTREAM_HEADER_TIMEOUT))
        .timeout_per_read(Some(UPSTREAM_READ_IDLE_TIMEOUT))
        .timeout_per_write(Some(UPSTREAM_WRITE_IDLE_TIMEOUT))
        // Redirects are followed manually in `fetch_upstream` so every hop can
        // be checked against the policy before a socket is opened.
        .max_redirects(0)
        .max_response_header_size(MAX_UPSTREAM_HEADER_BYTES)
        // Never inherit `HTTP_PROXY`/`HTTPS_PROXY`: a proxy would see the
        // target URL but not the resolved IP, bypassing the SSRF policy.
        .proxy(None)
        .http_status_as_error(false)
        .user_agent(DEFAULT_USER_AGENT)
        .build();
    Agent::with_parts(config, DefaultConnector::default(), SafeResolver { policy })
}

fn run_server(shared: Arc<Shared>) {
    while !shared.stop.load(Ordering::SeqCst) {
        match shared.server.recv_timeout(Duration::from_millis(100)) {
            Ok(Some(request)) => {
                let request_shared = Arc::clone(&shared);
                let spawned = thread::Builder::new()
                    .name("kino-stream-proxy-request".to_string())
                    .spawn(move || {
                        let _ = catch_unwind(AssertUnwindSafe(|| {
                            handle_request(request, &request_shared);
                        }));
                    });
                if spawned.is_err() {
                    // Without a worker the client connection is simply
                    // closed; the accept loop must keep running.
                    continue;
                }
            }
            Ok(None) => {}
            // `unblock()` during shutdown arrives here.
            Err(_) => break,
        }
    }
}

fn handle_request(request: Request, shared: &Shared) {
    if request.method() == &Method::Options {
        let response = empty_response(204);
        let _ = request.respond(response);
        return;
    }

    if request.method() != &Method::Get && request.method() != &Method::Head {
        let mut response = text_response(405, "method not allowed");
        if let Some(header) = make_header("Allow", "GET, HEAD, OPTIONS") {
            response = response.with_header(header);
        }
        let _ = request.respond(response);
        return;
    }

    let raw_url = request.url().to_string();
    let Some((id, explicit_upstream)) = parse_target(&raw_url) else {
        let _ = request.respond(text_response(404, "not found"));
        return;
    };

    // Write lock: lookup also purges expired routes and refreshes the route's
    // idle timestamp. The clone is independent of the table from here on.
    let Some(route) = write_lock(&shared.routes).get(&id) else {
        let _ = request.respond(text_response(404, "not found"));
        return;
    };

    let upstream = match explicit_upstream {
        Some(encoded) => match decode_upstream(&encoded) {
            Some(url) => url,
            None => {
                let _ = request.respond(text_response(400, "bad upstream"));
                return;
            }
        },
        None => route.url,
    };

    // Nested `?u=` targets come from a remote playlist, so they are untrusted:
    // re-check the host before opening a connection even though the resolver
    // will also enforce the policy.
    if !shared
        .policy
        .host_allowed(upstream.host_str().unwrap_or_default())
    {
        let _ = request.respond(text_response(403, "blocked upstream"));
        return;
    }

    let range = request_range(&request);
    let is_head = request.method() == &Method::Head;
    // HLS clients often send `Range: bytes=0-` even for playlists. Forwarding
    // that Range makes the body a 206 fragment, which cannot be rewritten; mpv
    // then resolves relative variant URLs against the loopback proxy and gets
    // 404s. Playlists are tiny, so fetch them whole and return 200. Real media
    // segments (.ts/.m4s/.mp4/...) keep normal Range semantics.
    let playlist_hint = !looks_like_segment_url(&upstream);
    // Extensionless providers (VideoHub) serve progressive MP4 under a bare
    // route URL. Their seek opens a `Range: bytes=<offset>-` request; treating
    // every extensionless URL as a playlist dropped that Range, so each seek
    // restarted the file from byte zero and mpv lost the playback position.
    // Only the open-ended `bytes=0-` request is safe to fetch whole; all other
    // ranges are real media reads and must pass through untouched.
    let open_from_start = range
        .as_deref()
        .is_none_or(|value| value.trim() == "bytes=0-");
    let upstream_range = if playlist_hint && open_from_start {
        None
    } else {
        range.as_deref()
    };
    // A ranged non-playlist response must stay byte-identical; rewriting a
    // playlist under Range is avoided unless the upstream ignored the Range
    // and returned the whole 200 body (then it is safe to rewrite).
    let fetched = match fetch_upstream(
        &shared.agent,
        &shared.policy,
        &upstream,
        &route.headers,
        upstream_range,
        is_head,
    ) {
        Ok(fetched) => fetched,
        Err(FetchError::Blocked) => {
            let _ = request.respond(text_response(403, "blocked upstream"));
            return;
        }
        Err(FetchError::Upstream) => {
            let _ = request.respond(text_response(502, "upstream error"));
            return;
        }
    };

    let rewrite_allowed = upstream_range.is_none() || fetched.status == 200;
    respond_prepared(
        request,
        prepare_response(
            fetched,
            shared,
            &route.headers,
            is_head,
            rewrite_allowed,
        ),
    );
}

fn respond_prepared(request: Request, prepared: Prepared) {
    let Prepared {
        status,
        headers,
        body,
        content_length,
    } = prepared;

    match body {
        BodyPayload::Bytes(bytes) => {
            // HEAD responses have an empty body but must keep the upstream
            // Content-Length; normal buffered bodies already carry their own.
            let length = content_length.unwrap_or(bytes.len());
            let response = Response::new(
                StatusCode(status),
                headers,
                Cursor::new(bytes),
                Some(length),
                None,
            )
            .with_chunked_threshold(usize::MAX);
            let _ = request.respond(response);
        }
        BodyPayload::Stream(reader) => {
            let response = Response::new(StatusCode(status), headers, reader, content_length, None)
                .with_chunked_threshold(usize::MAX);
            let _ = request.respond(response);
        }
    }
}

#[derive(Debug)]
enum FetchError {
    /// The request was rejected by the SSRF policy before any socket opened.
    Blocked,
    /// DNS, connect, protocol, read error, or too many redirects.
    Upstream,
}

enum BodyPayload {
    /// Fully buffered. Used for rewritten playlists and HEAD responses.
    Bytes(Vec<u8>),
    /// Pass-through reader. Large media bodies are never collected in memory.
    Stream(Box<dyn Read>),
}

struct Fetched {
    status: u16,
    final_url: Url,
    content_type: Option<String>,
    content_encoding: Option<String>,
    content_range: Option<String>,
    accept_ranges: Option<String>,
    content_length: Option<usize>,
    body: BodyPayload,
}

fn fetch_upstream(
    agent: &Agent,
    policy: &UpstreamPolicy,
    url: &Url,
    headers: &[(String, String)],
    range: Option<&str>,
    is_head: bool,
) -> Result<Fetched, FetchError> {
    let mut current = url.clone();
    let mut redirects = 0usize;

    loop {
        if !policy.host_allowed(current.host_str().unwrap_or_default()) {
            return Err(FetchError::Blocked);
        }

        let same_origin = current.origin() == url.origin();
        let mut request = if is_head {
            agent.head(current.as_str())
        } else {
            agent.get(current.as_str())
        };

        for (name, value) in headers {
            // Never forward provider credentials to another origin after a
            // redirect. ureq's own redirect machinery removes them too, but
            // redirects are handled manually here.
            if !same_origin && is_sensitive_header(name) {
                continue;
            }
            request = request.header(name.as_str(), value.as_str());
        }
        if !headers
            .iter()
            .any(|(name, _)| name.eq_ignore_ascii_case("user-agent"))
        {
            request = request.header("User-Agent", DEFAULT_USER_AGENT);
        }
        if let Some(range) = range {
            request = request.header("Range", range);
        }
        // Keep the relay byte-for-byte; the gzip feature is deliberately off.
        request = request.header("Accept-Encoding", "identity");

        let response = request.call().map_err(map_fetch_error)?;
        let status = response.status().as_u16();

        if is_redirect_status(status) {
            if let Some(location) = header_string(response.headers(), "location") {
                if redirects >= MAX_REDIRECTS {
                    return Err(FetchError::Upstream);
                }
                let location = location.trim();
                if location.is_empty() {
                    return Err(FetchError::Upstream);
                }
                let next = current.join(location).map_err(|_| FetchError::Upstream)?;
                if next.scheme() != "http" && next.scheme() != "https" {
                    return Err(FetchError::Blocked);
                }
                if !policy.host_allowed(next.host_str().unwrap_or_default()) {
                    return Err(FetchError::Blocked);
                }
                redirects += 1;
                current = next;
                continue;
            }
            // A 3xx without Location is relayed as a normal response.
        }

        let final_url =
            Url::parse(&response.get_uri().to_string()).unwrap_or_else(|_| current.clone());
        let content_type = header_string(response.headers(), "content-type");
        let content_encoding = header_string(response.headers(), "content-encoding");
        let content_range = header_string(response.headers(), "content-range");
        let accept_ranges = header_string(response.headers(), "accept-ranges");
        let content_length = header_string(response.headers(), "content-length")
            .and_then(|value| value.parse::<usize>().ok());

        let body = if is_head {
            BodyPayload::Bytes(Vec::new())
        } else {
            read_response_body(
                response,
                status,
                content_type.as_deref(),
                content_encoding.as_deref(),
                range.is_none() || status == 200,
            )?
        };

        return Ok(Fetched {
            status,
            final_url,
            content_type,
            content_encoding,
            content_range,
            accept_ranges,
            content_length,
            body,
        });
    }
}

fn map_fetch_error(error: ureq::Error) -> FetchError {
    match &error {
        ureq::Error::Io(error) if error.kind() == io::ErrorKind::PermissionDenied => {
            FetchError::Blocked
        }
        _ => FetchError::Upstream,
    }
}

fn is_redirect_status(status: u16) -> bool {
    matches!(status, 301 | 302 | 303 | 307 | 308)
}

fn is_sensitive_header(name: &str) -> bool {
    matches!(
        name.to_ascii_lowercase().as_str(),
        "authorization" | "cookie" | "proxy-authorization"
    )
}

fn read_response_body(
    response: ureq::http::Response<ureq::Body>,
    status: u16,
    content_type: Option<&str>,
    content_encoding: Option<&str>,
    sniff_playlist: bool,
) -> Result<BodyPayload, FetchError> {
    let mut reader = response.into_body().into_reader();
    let identity = content_encoding.is_none_or(|value| value.eq_ignore_ascii_case("identity"));
    if status != 200 || !identity || !sniff_playlist {
        return Ok(BodyPayload::Stream(Box::new(reader)));
    }

    // Declared playlists are read in full (bounded). Everything else is sniffed
    // for `#EXTM3U`; MP4/TS bodies fail the sniff after the first read and go
    // straight to the streaming path.
    let declared_playlist =
        content_type.is_some_and(|value| value.to_ascii_lowercase().contains("mpegurl"));
    let prefix = if declared_playlist {
        Vec::new()
    } else {
        read_playlist_prefix(&mut reader)?
    };

    if declared_playlist || looks_like_playlist(content_type, &prefix) {
        return match read_playlist_body(&mut reader, prefix)? {
            PlaylistRead::Complete(body) => Ok(BodyPayload::Bytes(body)),
            PlaylistRead::TooLarge(body) => {
                // Do not truncate or rewrite an unexpectedly huge playlist;
                // relay every byte we already consumed plus the rest.
                Ok(BodyPayload::Stream(Box::new(
                    Cursor::new(body).chain(reader),
                )))
            }
        };
    }

    Ok(BodyPayload::Stream(Box::new(
        Cursor::new(prefix).chain(reader),
    )))
}

/// Reads just enough to decide whether the body starts with `#EXTM3U`.
/// The loop stops as soon as the prefix can no longer become a playlist, so an
/// MP4 costs one small read rather than a body-sized allocation.
fn read_playlist_prefix(reader: &mut impl Read) -> Result<Vec<u8>, FetchError> {
    let mut prefix = Vec::with_capacity(64);
    let mut buffer = [0u8; 1024];

    while prefix.len() < HLS_SNIFF_BYTES {
        let wanted = (HLS_SNIFF_BYTES - prefix.len()).min(buffer.len());
        let read = reader
            .read(&mut buffer[..wanted])
            .map_err(|_| FetchError::Upstream)?;
        if read == 0 {
            break;
        }
        prefix.extend_from_slice(&buffer[..read]);
        // Wait for a complete BOM/line prefix before making a decision.
        if prefix.len() >= 8 && !could_be_playlist_prefix(&prefix) {
            break;
        }
    }

    Ok(prefix)
}

fn could_be_playlist_prefix(bytes: &[u8]) -> bool {
    let body = bytes.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(bytes);
    let start = body
        .iter()
        .position(|byte| !byte.is_ascii_whitespace())
        .unwrap_or(body.len());
    b"#EXTM3U".starts_with(&body[start..])
}

enum PlaylistRead {
    Complete(Vec<u8>),
    TooLarge(Vec<u8>),
}

fn read_playlist_body(
    reader: &mut impl Read,
    mut body: Vec<u8>,
) -> Result<PlaylistRead, FetchError> {
    let mut buffer = [0u8; 16 * 1024];
    while body.len() < MAX_PLAYLIST_BYTES {
        let wanted = (MAX_PLAYLIST_BYTES - body.len()).min(buffer.len());
        let read = reader
            .read(&mut buffer[..wanted])
            .map_err(|_| FetchError::Upstream)?;
        if read == 0 {
            return Ok(PlaylistRead::Complete(body));
        }
        body.extend_from_slice(&buffer[..read]);
    }

    // Exactly at the cap: try one more byte to distinguish an exact-size
    // playlist from one that must be streamed instead.
    let mut extra = [0u8; 1];
    match reader.read(&mut extra) {
        Ok(0) => Ok(PlaylistRead::Complete(body)),
        Ok(_) => {
            body.push(extra[0]);
            Ok(PlaylistRead::TooLarge(body))
        }
        Err(_) => Err(FetchError::Upstream),
    }
}

struct Prepared {
    status: u16,
    headers: Vec<Header>,
    body: BodyPayload,
    content_length: Option<usize>,
}

fn prepare_response(
    fetched: Fetched,
    shared: &Shared,
    headers: &[(String, String)],
    is_head: bool,
    rewrite_allowed: bool,
) -> Prepared {
    let Fetched {
        status,
        final_url,
        content_type: upstream_content_type,
        content_encoding,
        content_range,
        accept_ranges,
        content_length: upstream_content_length,
        body,
    } = fetched;

    let route_headers = headers;
    let mut headers = cors_headers();
    let mut content_type = upstream_content_type;
    let identity = content_encoding
        .as_deref()
        .is_none_or(|value| value.eq_ignore_ascii_case("identity"));

    let (body, rewritten) = match body {
        BodyPayload::Bytes(bytes)
            if rewrite_allowed
                && !is_head
                && status == 200
                && identity
                && looks_like_playlist(content_type.as_deref(), &bytes) =>
        {
            let text = String::from_utf8_lossy(&bytes).into_owned();
            let rewritten = rewrite_playlist(&text, &final_url, |target| {
                register_nested_route(shared, route_headers, target)
            });
            (BodyPayload::Bytes(rewritten.into_bytes()), true)
        }
        other => (other, false),
    };

    if rewritten {
        content_type = Some("application/vnd.apple.mpegurl".to_string());
    } else if content_type.is_none() {
        content_type = content_type_for_url(&final_url);
    }

    if let Some(content_type) = &content_type {
        push_header(&mut headers, "Content-Type", content_type);
    }
    if let Some(content_range) = &content_range {
        push_header(&mut headers, "Content-Range", content_range);
    }
    let accept_ranges = accept_ranges.as_deref().unwrap_or("bytes");
    push_header(&mut headers, "Accept-Ranges", accept_ranges);
    if let Some(content_encoding) = &content_encoding {
        if !content_encoding.eq_ignore_ascii_case("identity") {
            push_header(&mut headers, "Content-Encoding", content_encoding);
        }
    }

    let content_length = if is_head {
        upstream_content_length
    } else {
        match &body {
            BodyPayload::Bytes(bytes) => Some(bytes.len()),
            BodyPayload::Stream(_) => upstream_content_length,
        }
    };

    Prepared {
        status,
        headers,
        body,
        content_length,
    }
}

fn cors_headers() -> Vec<Header> {
    let mut headers = Vec::with_capacity(8);
    push_header(&mut headers, "Access-Control-Allow-Origin", "*");
    push_header(
        &mut headers,
        "Access-Control-Allow-Headers",
        CORS_ALLOW_HEADERS,
    );
    push_header(
        &mut headers,
        "Access-Control-Expose-Headers",
        CORS_EXPOSE_HEADERS,
    );
    push_header(
        &mut headers,
        "Access-Control-Allow-Methods",
        CORS_ALLOW_METHODS,
    );
    headers
}

fn push_header(headers: &mut Vec<Header>, name: &str, value: &str) {
    if let Some(header) = make_header(name, value) {
        headers.push(header);
    }
}

fn make_header(name: &str, value: &str) -> Option<Header> {
    Header::from_bytes(name.as_bytes(), value.as_bytes()).ok()
}

fn text_response(status: u16, text: &str) -> Response<Cursor<Vec<u8>>> {
    let mut headers = cors_headers();
    push_header(&mut headers, "Content-Type", "text/plain; charset=utf-8");
    let body = text.as_bytes().to_vec();
    Response::new(
        StatusCode(status),
        headers,
        Cursor::new(body),
        Some(text.len()),
        None,
    )
    .with_chunked_threshold(usize::MAX)
}

fn empty_response(status: u16) -> Response<Cursor<Vec<u8>>> {
    Response::new(
        StatusCode(status),
        cors_headers(),
        Cursor::new(Vec::new()),
        Some(0),
        None,
    )
    .with_chunked_threshold(usize::MAX)
}

fn request_range(request: &Request) -> Option<String> {
    request
        .headers()
        .iter()
        .find(|header| header.field.equiv("Range"))
        .map(|header| header.value.as_str().to_string())
}

fn header_string(headers: &ureq::http::HeaderMap, name: &str) -> Option<String> {
    headers
        .get(name)
        .and_then(|value| value.to_str().ok())
        .map(str::to_string)
}

fn parse_target(raw: &str) -> Option<(String, Option<String>)> {
    let (path, query) = match raw.split_once('?') {
        Some((path, query)) => (path, Some(query)),
        None => (raw, None),
    };
    let id = path.strip_prefix("/s/")?;
    if id.is_empty() || id.contains('/') {
        return None;
    }
    let explicit = query.and_then(|query| {
        url::form_urlencoded::parse(query.as_bytes())
            .find(|(key, _)| key == "u")
            .map(|(_, value)| value.into_owned())
    });
    Some((id.to_string(), explicit))
}

/// Accepts a bare route id (`abc`), a local path (`/s/abc`), or a full proxy
/// URL (`http://host:port/s/abc`, query/fragment ignored). Returns the id.
fn parse_route_id(raw: &str) -> Option<String> {
    let raw = raw.trim();
    if raw.is_empty() {
        return None;
    }

    let path = if raw.starts_with("http://") || raw.starts_with("https://") {
        Url::parse(raw).ok()?.path().to_string()
    } else {
        match raw.find(&['?', '#'][..]) {
            Some(index) => &raw[..index],
            None => raw,
        }
        .to_string()
    };

    let id = if let Some(id) = path.strip_prefix("/s/") {
        id
    } else if !path.contains('/') {
        path.as_str()
    } else {
        return None;
    };

    if id.is_empty() || id.contains('/') {
        None
    } else {
        Some(id.to_string())
    }
}

/// True for concrete media segments where Range must be forwarded unchanged.
/// Everything else (m3u8, extensionless playlists, route roots) is treated as
/// a playlist candidate and fetched whole so it can be rewritten.
fn looks_like_segment_url(url: &Url) -> bool {
    let path = url.path().to_ascii_lowercase();
    [".ts", ".m4s", ".mp4", ".m4a", ".aac", ".key"]
        .iter()
        .any(|extension| path.ends_with(extension))
}

fn resolve_uri(raw: &str, base: &Url) -> Option<Url> {
    let raw = raw.trim();
    if raw.is_empty() || raw.starts_with("data:") {
        return None;
    }

    let resolved = if raw.starts_with("//") {
        Url::parse(&format!("{}:{}", base.scheme(), raw)).ok()?
    } else if let Ok(absolute) = Url::parse(raw) {
        absolute
    } else {
        base.join(raw).ok()?
    };

    if resolved.scheme() == "http" || resolved.scheme() == "https" {
        Some(resolved)
    } else {
        None
    }
}

fn looks_like_playlist(content_type: Option<&str>, body: &[u8]) -> bool {
    let by_type = content_type.is_some_and(|value| value.to_ascii_lowercase().contains("mpegurl"));
    by_type || starts_with_extm3u(body)
}

fn starts_with_extm3u(body: &[u8]) -> bool {
    let body = body.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(body);
    let start = body
        .iter()
        .position(|byte| !byte.is_ascii_whitespace())
        .unwrap_or(body.len());
    body[start..].starts_with(b"#EXTM3U")
}

fn content_type_for_url(url: &Url) -> Option<String> {
    let extension = url.path().rsplit_once('.')?.1.to_ascii_lowercase();
    let content_type = match extension.as_str() {
        "m3u8" | "m3u" => "application/vnd.apple.mpegurl",
        "mp4" | "m4v" => "video/mp4",
        "ts" => "video/mp2t",
        "aac" => "audio/aac",
        "m4s" => "video/iso.segment",
        "m4a" => "audio/mp4",
        "vtt" => "text/vtt",
        "key" => "application/octet-stream",
        _ => return None,
    };
    Some(content_type.to_string())
}

fn parse_upstream_url(raw: &str) -> Option<Url> {
    let url = Url::parse(raw.trim()).ok()?;
    if url.scheme() != "http" && url.scheme() != "https" {
        return None;
    }
    url.host_str()?;
    Some(url)
}

#[cfg(test)]
fn encode_url(url: &Url) -> String {
    URL_SAFE_NO_PAD.encode(url.as_str())
}

fn decode_upstream(encoded: &str) -> Option<Url> {
    let bytes = URL_SAFE_NO_PAD
        .decode(encoded)
        .or_else(|_| URL_SAFE.decode(encoded))
        .ok()?;
    let text = String::from_utf8(bytes).ok()?;
    parse_upstream_url(&text)
}

#[cfg(test)]
fn proxy_target(base_url: &str, id: &str, target: &Url) -> String {
    format!("{}/s/{}?u={}", base_url, id, encode_url(target))
}

/// Registers a playlist child (variant, segment, key) as its own short route.
/// Signed provider URLs are often several KB; embedding them in `?u=` hits
/// HTTP request-line limits, so the rewritten playlist only carries `/s/{id}`.
fn register_nested_route(
    shared: &Shared,
    headers: &[(String, String)],
    target: &Url,
) -> String {
    if !shared
        .policy
        .host_allowed(target.host_str().unwrap_or_default())
    {
        // Do not hand a blocked/private URL back to the player; leave the
        // original absolute URI so the core fails closed at its own policy.
        return target.as_str().to_string();
    }
    let id = new_route_id();
    {
        let mut routes = write_lock(&shared.routes);
        routes.insert(
            id.clone(),
            Route {
                url: target.clone(),
                headers: headers.to_vec(),
                created_at: Instant::now(),
            },
        );
    }
    format!("{}/s/{}", shared.base_url, id)
}

/// Rewrites URI lines and `URI="..."` attributes. Everything else is copied
/// byte-for-byte, including line endings and `#EXT-X-ENDLIST`.
fn rewrite_playlist<F>(text: &str, base: &Url, make: F) -> String
where
    F: Fn(&Url) -> String,
{
    let (bom, text) = match text.strip_prefix('\u{feff}') {
        Some(rest) => ("\u{feff}", rest),
        None => ("", text),
    };
    let mut out = String::with_capacity(text.len() + text.len() / 8 + bom.len());
    out.push_str(bom);
    for line in text.split_inclusive('\n') {
        let (content, ending) = split_line_ending(line);
        if content.starts_with('#') {
            out.push_str(&rewrite_attributes(content, base, &make));
        } else if content.trim().is_empty() {
            out.push_str(content);
        } else if let Some(target) = resolve_uri(content, base) {
            out.push_str(&make(&target));
        } else {
            out.push_str(content);
        }
        out.push_str(ending);
    }
    out
}

fn split_line_ending(line: &str) -> (&str, &str) {
    if let Some(content) = line.strip_suffix("\r\n") {
        (content, "\r\n")
    } else if let Some(content) = line.strip_suffix('\n') {
        (content, "\n")
    } else {
        (line, "")
    }
}

fn rewrite_attributes<F>(line: &str, base: &Url, make: &F) -> String
where
    F: Fn(&Url) -> String,
{
    let mut out = String::with_capacity(line.len());
    let mut rest = line;

    loop {
        let double = rest.find("URI=\"");
        let single = rest.find("URI='");
        let (position, quote) = match (double, single) {
            (Some(double), Some(single)) if single < double => (single, '\''),
            (Some(double), _) => (double, '"'),
            (None, Some(single)) => (single, '\''),
            (None, None) => {
                out.push_str(rest);
                break;
            }
        };

        let value_start = position + "URI=".len() + 1;
        out.push_str(&rest[..value_start]);
        let after = &rest[value_start..];
        let Some(end) = after.find(quote) else {
            out.push_str(after);
            break;
        };

        let value = &after[..end];
        match resolve_uri(value, base) {
            Some(target) => out.push_str(&make(&target)),
            None => out.push_str(value),
        }
        out.push(quote);
        rest = &after[end + 1..];
    }

    out
}

fn parse_headers(headers_json: Option<&str>) -> Option<Vec<(String, String)>> {
    let Some(text) = headers_json else {
        return Some(Vec::new());
    };
    if text.trim().is_empty() {
        return Some(Vec::new());
    }

    let value: Value = serde_json::from_str(text).ok()?;
    let object = value.as_object()?;
    let mut headers = Vec::with_capacity(object.len());
    for (name, value) in object {
        let value = value.as_str()?;
        if !valid_header_name(name) || !valid_header_value(value) {
            continue;
        }
        // These are owned by the proxy/transport and must not come from the
        // provider header blob.
        if matches!(
            name.to_ascii_lowercase().as_str(),
            "host"
                | "content-length"
                | "range"
                | "accept-encoding"
                | "connection"
                | "transfer-encoding"
                | "proxy-authorization"
        ) {
            continue;
        }
        headers.push((name.clone(), value.to_string()));
    }
    Some(headers)
}

fn valid_header_name(name: &str) -> bool {
    !name.is_empty()
        && name.bytes().all(|byte| {
            byte.is_ascii_alphanumeric()
                || matches!(
                    byte,
                    b'!' | b'#'
                        | b'$'
                        | b'%'
                        | b'&'
                        | b'\''
                        | b'*'
                        | b'+'
                        | b'-'
                        | b'.'
                        | b'^'
                        | b'_'
                        | b'`'
                        | b'|'
                        | b'~'
                )
        })
}

fn valid_header_value(value: &str) -> bool {
    !value
        .bytes()
        .any(|byte| byte == b'\r' || byte == b'\n' || byte == 0)
}

fn new_route_id() -> String {
    use std::collections::hash_map::RandomState;
    use std::hash::{BuildHasher, Hasher};

    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_nanos())
        .unwrap_or(0);
    let counter = ROUTE_COUNTER.fetch_add(1, Ordering::Relaxed);

    let mut bytes = [0u8; 16];
    let mut write_hash = |offset: usize| {
        let mut hasher = RandomState::new().build_hasher();
        hasher.write_u128(nanos);
        hasher.write_u64(counter);
        hasher.write_u64(ROUTE_COUNTER.load(Ordering::Relaxed));
        bytes[offset..offset + 8].copy_from_slice(&hasher.finish().to_le_bytes());
    };
    write_hash(0);
    write_hash(8);

    URL_SAFE_NO_PAD.encode(bytes)
}

fn format_base_url(address: SocketAddr) -> String {
    match address.ip() {
        IpAddr::V6(ip) => format!("http://[{}]:{}", ip, address.port()),
        IpAddr::V4(ip) => format!("http://{}:{}", ip, address.port()),
    }
}

fn write_lock<T>(lock: &RwLock<T>) -> std::sync::RwLockWriteGuard<'_, T> {
    lock.write()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

// ---------------------------------------------------------------------------
// C ABI
// ---------------------------------------------------------------------------

/// Starts the proxy on `host:port`. `port = 0` binds an ephemeral port and
/// writes it to `out_port`. Returns null on error.
///
/// # Safety
/// `host` must be a valid NUL-terminated UTF-8 string, `out_port` a writable
/// `u32` pointer.
#[no_mangle]
pub unsafe extern "C" fn kino_proxy_start(
    host: *const c_char,
    port: u32,
    out_port: *mut u32,
) -> *mut KinoStreamProxy {
    if host.is_null() || out_port.is_null() || port > u32::from(u16::MAX) {
        return std::ptr::null_mut();
    }
    // SAFETY: out_port is checked for null and is caller-owned.
    unsafe { *out_port = 0 };

    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: host is a valid NUL-terminated string per the FFI contract.
        let host = unsafe { CStr::from_ptr(host) }.to_string_lossy();
        KinoStreamProxy::start(host.as_ref(), port as u16).ok()
    }));

    match result {
        Ok(Some((proxy, actual_port))) => {
            // SAFETY: out_port is checked for null and writable.
            unsafe { *out_port = u32::from(actual_port) };
            Box::into_raw(proxy)
        }
        _ => std::ptr::null_mut(),
    }
}

/// Returns the listener base URL (`http://host:port`) or null.
///
/// # Safety
/// `proxy` must be null or a live handle from [`kino_proxy_start`].
#[no_mangle]
pub unsafe extern "C" fn kino_proxy_base_url(proxy: *mut KinoStreamProxy) -> *mut c_char {
    if proxy.is_null() {
        return std::ptr::null_mut();
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: proxy is a live handle per the FFI contract.
        let proxy = unsafe { &*proxy };
        crate::string_to_c(proxy.base_url())
    }));
    match result {
        Ok(pointer) => pointer,
        Err(_) => std::ptr::null_mut(),
    }
}

/// Registers an upstream URL and returns a local `/s/<id>` URL, or null when
/// the URL is invalid, its scheme is not http(s), or the headers JSON is not
/// an object of strings.
///
/// # Safety
/// `proxy` must be a live handle; `url` a NUL-terminated UTF-8 string;
/// `headers_json` null or a NUL-terminated JSON object.
#[no_mangle]
pub unsafe extern "C" fn kino_proxy_register(
    proxy: *mut KinoStreamProxy,
    url: *const c_char,
    headers_json: *const c_char,
) -> *mut c_char {
    if proxy.is_null() || url.is_null() {
        return std::ptr::null_mut();
    }

    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: proxy is live and strings are NUL-terminated per contract.
        let proxy = unsafe { &*proxy };
        let url = unsafe { CStr::from_ptr(url) }.to_string_lossy();
        let headers = if headers_json.is_null() {
            None
        } else {
            Some(
                unsafe { CStr::from_ptr(headers_json) }
                    .to_string_lossy()
                    .into_owned(),
            )
        };
        proxy
            .register(url.as_ref(), headers.as_deref())
            .map(|value| crate::string_to_c(&value))
    }));

    match result {
        Ok(Some(pointer)) => pointer,
        _ => std::ptr::null_mut(),
    }
}

/// Removes a route previously created by [`kino_proxy_register`].
///
/// `id_or_url` may be the bare id (`abc`), the local path (`/s/abc`), or the
/// full proxy URL (`http://host:port/s/abc`). Returns `1` when a route was
/// removed, `0` for an unknown route, invalid input, a null pointer, or a
/// panic. In-flight requests keep their cloned route and are unaffected.
///
/// # Safety
/// `proxy` must be null or a live handle from [`kino_proxy_start`];
/// `id_or_url` must be null or a NUL-terminated UTF-8 string.
#[no_mangle]
pub unsafe extern "C" fn kino_proxy_unregister(
    proxy: *mut KinoStreamProxy,
    id_or_url: *const c_char,
) -> c_int {
    if proxy.is_null() || id_or_url.is_null() {
        return 0;
    }

    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: proxy is live and the string is NUL-terminated per contract.
        let proxy = unsafe { &*proxy };
        let id_or_url = unsafe { CStr::from_ptr(id_or_url) }.to_string_lossy();
        proxy.unregister(id_or_url.as_ref())
    }));

    match result {
        Ok(true) => 1,
        _ => 0,
    }
}

/// Stops the server, joins its thread, and frees the handle.
///
/// # Safety
/// `proxy` must be null or a handle returned by [`kino_proxy_start`] that has
/// not been stopped yet.
#[no_mangle]
pub unsafe extern "C" fn kino_proxy_stop(proxy: *mut KinoStreamProxy) {
    if proxy.is_null() {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: the caller transfers ownership of a live handle.
        drop(unsafe { Box::from_raw(proxy) });
    }));
}

#[cfg(test)]
mod tests {
    use super::*;

    const ID: &str = "test-id";

    fn rewrite(text: &str, base: &str) -> String {
        let base = Url::parse(base).unwrap();
        rewrite_playlist(text, &base, |target| {
            proxy_target("http://127.0.0.1:9", ID, target)
        })
    }

    fn decode_proxy_line(line: &str) -> String {
        let (_, query) = line.split_once('?').unwrap();
        let encoded = query.strip_prefix("u=").unwrap();
        let bytes = URL_SAFE_NO_PAD.decode(encoded).unwrap();
        String::from_utf8(bytes).unwrap()
    }

    fn resolve_nested_line(proxy: &KinoStreamProxy, line: &str) -> String {
        if let Some((_, query)) = line.split_once('?') {
            if let Some(encoded) = query.strip_prefix("u=") {
                let bytes = URL_SAFE_NO_PAD.decode(encoded).unwrap();
                return String::from_utf8(bytes).unwrap();
            }
        }
        let id = parse_route_id(line).expect("route id");
        let route = write_lock(&proxy.shared.routes)
            .get(&id)
            .expect("nested route");
        route.url.to_string()
    }

    fn uri_attribute(line: &str) -> String {
        let start = line.find("URI=\"").unwrap() + 5;
        let end = line[start..].find('"').unwrap() + start;
        let encoded = line[start..end].split_once("u=").unwrap().1;
        let bytes = URL_SAFE_NO_PAD.decode(encoded).unwrap();
        String::from_utf8(bytes).unwrap()
    }

    #[test]
    fn rewrites_relative_absolute_and_protocol_relative() {
        let text = "#EXTM3U\n\
                    #EXTINF:4,\n\
                    seg.ts\n\
                    #EXTINF:4,\n\
                    /root/seg.ts\n\
                    #EXTINF:4,\n\
                    //other.example/x.ts\n\
                    #EXTINF:4,\n\
                    https://third.example/y.ts\n";
        let out = rewrite(text, "https://cdn.example.com/live/master.m3u8?token=1");
        let uris: Vec<String> = out
            .lines()
            .filter(|line| !line.starts_with('#') && !line.is_empty())
            .map(decode_proxy_line)
            .collect();

        assert_eq!(
            uris,
            vec![
                "https://cdn.example.com/live/seg.ts",
                "https://cdn.example.com/root/seg.ts",
                "https://other.example/x.ts",
                "https://third.example/y.ts",
            ]
        );
    }

    #[test]
    fn rewrites_key_map_media_and_iframe_attributes() {
        let text = "#EXTM3U\n\
                    #EXT-X-KEY:METHOD=AES-128,URI=\"keys/k1.bin\",IV=0x01\n\
                    #EXT-X-MAP:URI=\"init.mp4\"\n\
                    #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"en\",URI=\"audio/a.m3u8\"\n\
                    #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=1000,URI=\"iframes.m3u8\"\n";
        let out = rewrite(text, "https://cdn.example.com/live/master.m3u8");

        assert_eq!(
            uri_attribute(out.lines().nth(1).unwrap()),
            "https://cdn.example.com/live/keys/k1.bin"
        );
        assert_eq!(
            uri_attribute(out.lines().nth(2).unwrap()),
            "https://cdn.example.com/live/init.mp4"
        );
        assert_eq!(
            uri_attribute(out.lines().nth(3).unwrap()),
            "https://cdn.example.com/live/audio/a.m3u8"
        );
        assert_eq!(
            uri_attribute(out.lines().nth(4).unwrap()),
            "https://cdn.example.com/live/iframes.m3u8"
        );
    }

    #[test]
    fn live_playlist_stays_live_and_vod_keeps_endlist() {
        let live = "#EXTM3U\n#EXTINF:2,\nseg.ts\n";
        let out = rewrite(live, "https://cdn.example.com/live.m3u8");
        assert!(!out.contains("#EXT-X-ENDLIST"));

        let vod = "#EXTM3U\n#EXTINF:2,\nseg.ts\n#EXT-X-ENDLIST\n";
        let out = rewrite(vod, "https://cdn.example.com/live.m3u8");
        assert!(out.contains("#EXT-X-ENDLIST"));
    }

    #[test]
    fn leaves_data_and_non_http_uris_untouched() {
        let text = "#EXTM3U\n\
                    #EXT-X-KEY:METHOD=AES-128,URI=\"data:text/plain;base64,AAAA\"\n\
                    skd://provider/asset\n";
        let out = rewrite(text, "https://cdn.example.com/master.m3u8");
        assert!(out.contains("URI=\"data:text/plain;base64,AAAA\""));
        assert!(out.contains("skd://provider/asset"));
        assert!(!out.contains("/s/test-id"));
    }

    #[test]
    fn keeps_utf8_bom_before_the_playlist_header() {
        let out = rewrite(
            "\u{feff}#EXTM3U\nseg.ts\n",
            "https://cdn.example.com/master.m3u8",
        );
        assert!(out.starts_with("\u{feff}#EXTM3U\n"));
        assert!(out.contains("/s/test-id?u="));
    }

    #[test]
    fn preserves_crlf_line_endings() {
        let text = "#EXTM3U\r\n#EXTINF:4,\r\nseg.ts\r\n#EXT-X-ENDLIST\r\n";
        let out = rewrite(text, "https://cdn.example.com/master.m3u8");
        assert_eq!(out.matches("\r\n").count(), 4);
        assert_eq!(out.matches('\n').count(), 4);
        assert!(!out.replace("\r\n", "").contains('\n'));
    }

    #[test]
    fn base64url_roundtrip_keeps_query_and_fragment() {
        let raw = "https://cdn.example.com/a/b.m3u8?token=abc+/=&x=1";
        let url = Url::parse(raw).unwrap();
        let encoded = encode_url(&url);
        assert!(!encoded.contains('+'));
        assert!(!encoded.contains('/'));
        assert_eq!(decode_upstream(&encoded).unwrap().as_str(), raw);
    }

    #[test]
    fn rejects_non_http_schemes() {
        assert!(parse_upstream_url("file:///etc/passwd").is_none());
        assert!(parse_upstream_url("ftp://example.com/a.ts").is_none());
        assert!(parse_upstream_url("not a url").is_none());
        assert!(parse_upstream_url("https://example.com/a.ts").is_some());

        let encoded = URL_SAFE_NO_PAD.encode("file:///etc/passwd");
        assert!(decode_upstream(&encoded).is_none());
    }

    #[test]
    fn detects_playlists_by_type_or_body() {
        assert!(looks_like_playlist(
            Some("application/vnd.apple.mpegurl"),
            b""
        ));
        assert!(looks_like_playlist(None, b"#EXTM3U\n"));
        assert!(looks_like_playlist(None, b"\xEF\xBB\xBF#EXTM3U\n"));
        assert!(!looks_like_playlist(Some("video/mp2t"), b"\x47segment"));
        assert!(!looks_like_playlist(Some("video/mp2t"), b""));
    }

    #[test]
    fn parses_headers_and_drops_unsafe_values() {
        let headers = parse_headers(Some(
            r#"{"Referer":"https://provider.example/","User-Agent":"UA","Range":"bytes=0-1","X-Bad":"a\r\nInjected: 1"}"#,
        ))
        .unwrap();
        assert!(headers
            .iter()
            .any(|(name, value)| name == "Referer" && value == "https://provider.example/"));
        assert!(headers.iter().any(|(name, _)| name == "User-Agent"));
        assert!(!headers.iter().any(|(name, _)| name == "Range"));
        assert!(!headers.iter().any(|(name, _)| name == "X-Bad"));

        assert!(parse_headers(Some("[]")).is_none());
        assert!(parse_headers(Some("{")).is_none());
        assert!(parse_headers(None).unwrap().is_empty());
    }

    #[test]
    fn maps_extensions_to_content_types() {
        assert_eq!(
            content_type_for_url(&Url::parse("https://x/a.m3u8").unwrap()).as_deref(),
            Some("application/vnd.apple.mpegurl")
        );
        assert_eq!(
            content_type_for_url(&Url::parse("https://x/a.ts?q=1").unwrap()).as_deref(),
            Some("video/mp2t")
        );
        assert_eq!(
            content_type_for_url(&Url::parse("https://x/a.mp4").unwrap()).as_deref(),
            Some("video/mp4")
        );
        assert_eq!(
            content_type_for_url(&Url::parse("https://x/a.aac").unwrap()).as_deref(),
            Some("audio/aac")
        );
        assert!(content_type_for_url(&Url::parse("https://x/a.bin").unwrap()).is_none());
    }

    #[test]
    fn parses_proxy_targets() {
        assert_eq!(
            parse_target("/s/abc?u=aHR0cA"),
            Some(("abc".to_string(), Some("aHR0cA".to_string())))
        );
        assert_eq!(parse_target("/s/abc"), Some(("abc".to_string(), None)));
        assert_eq!(parse_target("/other/abc"), None);
        assert_eq!(parse_target("/s/abc/def"), None);
    }

    fn route_aged(age: Duration) -> Route {
        Route {
            url: Url::parse("https://cdn.example/live/master.m3u8").unwrap(),
            headers: Vec::new(),
            created_at: Instant::now()
                .checked_sub(age)
                .expect("test age fits in Instant"),
        }
    }

    #[test]
    fn route_table_purges_expired_routes_on_lookup() {
        let mut table = RouteTable::with_limits(Duration::from_secs(60), 8);
        table
            .routes
            .insert("stale".to_string(), route_aged(Duration::from_secs(120)));
        table
            .routes
            .insert("fresh".to_string(), route_aged(Duration::from_secs(30)));

        assert!(table.get("stale").is_none());
        assert!(!table.routes.contains_key("stale"));

        let fresh = table.get("fresh").expect("fresh route must survive");
        assert!(table.routes.contains_key("fresh"));
        assert!(
            fresh.created_at > Instant::now() - Duration::from_secs(1),
            "lookup must refresh the idle timestamp"
        );
    }

    #[test]
    fn route_table_purges_expired_routes_on_insert() {
        let mut table = RouteTable::with_limits(Duration::from_secs(60), 8);
        table
            .routes
            .insert("stale".to_string(), route_aged(Duration::from_secs(120)));

        table.insert("new".to_string(), route_aged(Duration::ZERO));

        assert!(!table.routes.contains_key("stale"));
        assert!(table.routes.contains_key("new"));
        assert_eq!(table.routes.len(), 1);
    }

    #[test]
    fn route_table_cap_evicts_the_oldest_route() {
        let mut table = RouteTable::with_limits(Duration::from_secs(3600), 3);
        table.insert("oldest".to_string(), route_aged(Duration::from_secs(300)));
        table.insert("middle".to_string(), route_aged(Duration::from_secs(200)));
        table.insert("newest".to_string(), route_aged(Duration::from_secs(100)));
        assert_eq!(table.routes.len(), 3);

        table.insert("overflow".to_string(), route_aged(Duration::ZERO));

        assert_eq!(table.routes.len(), 3);
        assert!(!table.routes.contains_key("oldest"));
        assert!(table.routes.contains_key("middle"));
        assert!(table.routes.contains_key("newest"));
        assert!(table.routes.contains_key("overflow"));
    }

    #[test]
    fn parses_unregister_ids_paths_and_urls() {
        assert_eq!(parse_route_id("abc"), Some("abc".to_string()));
        assert_eq!(parse_route_id(" /s/abc "), Some("abc".to_string()));
        assert_eq!(
            parse_route_id("http://127.0.0.1:4567/s/abc"),
            Some("abc".to_string())
        );
        assert_eq!(
            parse_route_id("http://127.0.0.1:4567/s/abc?u=aHR0cA#frag"),
            Some("abc".to_string())
        );
        assert_eq!(parse_route_id("/s/abc"), Some("abc".to_string()));
        assert_eq!(parse_route_id("/s/abc?u=aHR0cA"), Some("abc".to_string()));

        assert_eq!(parse_route_id(""), None);
        assert_eq!(parse_route_id("   "), None);
        assert_eq!(parse_route_id("/s/"), None);
        assert_eq!(parse_route_id("/s/abc/def"), None);
        assert_eq!(parse_route_id("/other/abc"), None);
        assert_eq!(parse_route_id("not/a/route"), None);
        assert_eq!(parse_route_id("ftp://host/s/abc"), None);
    }

    // -----------------------------------------------------------------------
    // Hardening tests: SSRF policy, redirects, HLS sniffing and body streaming.
    // -----------------------------------------------------------------------

    use std::net::IpAddr as TestIpAddr;

    fn ip(text: &str) -> TestIpAddr {
        text.parse().expect("test IP literal")
    }

    #[test]
    fn blocks_private_loopback_link_local_and_multicast_ips() {
        let policy = UpstreamPolicy::default();
        for text in [
            "0.0.0.0",
            "127.0.0.1",
            "10.0.0.1",
            "172.16.0.1",
            "172.31.255.255",
            "192.168.1.1",
            "169.254.169.254",
            "100.64.0.1",
            "198.18.0.1",
            "224.0.0.1",
            "255.255.255.255",
            "240.0.0.1",
            "::",
            "::1",
            "fe80::1",
            "fc00::1",
            "fd12:3456::1",
            "ff02::1",
            "::ffff:127.0.0.1",
            "::ffff:10.0.0.1",
            "::ffff:169.254.169.254",
            "::127.0.0.1",
            "::10.0.0.1",
            "::a9fe:a9fe",
            "::ffff:0:127.0.0.1",
            "::ffff:0:10.0.0.1",
            "64:ff9b::127.0.0.1",
            "64:ff9b::10.0.0.1",
            "64:ff9b::a9fe:a9fe",
        ] {
            assert!(!policy.ip_allowed(ip(text)), "{text} must be blocked");
        }

        for text in [
            "8.8.8.8",
            "1.1.1.1",
            "203.0.113.10",
            "2606:4700::1111",
            "64:ff9b::808:808",
        ] {
            assert!(policy.ip_allowed(ip(text)), "{text} must be public");
        }
    }

    #[test]
    fn loopback_hook_only_unlocks_loopback_not_lan() {
        let policy = UpstreamPolicy::loopback_for_tests();
        assert!(policy.ip_allowed(ip("127.0.0.1")));
        assert!(policy.ip_allowed(ip("127.10.20.30")));
        assert!(policy.ip_allowed(ip("::1")));
        assert!(policy.ip_allowed(ip("::ffff:127.0.0.1")));
        assert!(policy.host_allowed("localhost"));
        assert!(policy.host_allowed("localhost."));
        assert!(!policy.ip_allowed(ip("10.0.0.1")));
        assert!(!policy.ip_allowed(ip("169.254.169.254")));
        assert!(!policy.ip_allowed(ip("fe80::1")));
        assert!(!policy.host_allowed("10.0.0.1"));

        let strict = UpstreamPolicy::default();
        assert!(!strict.host_allowed("localhost"));
        assert!(!strict.host_allowed("localhost."));
        assert!(!strict.host_allowed("foo.localhost"));
        assert!(strict.host_allowed("cdn.example.com"));
    }

    #[test]
    fn explicit_host_allowlist_is_exact() {
        let policy = UpstreamPolicy::allow_host_for_tests("127.0.0.1");
        assert!(policy.host_allowed("127.0.0.1"));
        assert!(policy.host_allowed("[127.0.0.1]"));
        assert!(!policy.host_allowed("127.0.0.2"));
        assert!(!policy.host_allowed("localhost"));
        assert!(!policy.host_allowed("10.0.0.1"));
    }

    #[test]
    fn safe_resolver_rejects_private_literals_before_connecting() {
        let resolver = SafeResolver {
            policy: UpstreamPolicy::default(),
        };
        let config = Config::default();
        for raw in [
            "http://127.0.0.1/",
            "http://10.0.0.1/",
            "http://192.168.1.1/",
            "http://169.254.169.254/latest/meta-data/",
            "http://[::1]/",
            "http://[fe80::1]/",
        ] {
            let uri: ureq::http::Uri = raw.parse().unwrap();
            let error = resolver
                .resolve(&uri, &config, NextTimeout::default())
                .err()
                .unwrap_or_else(|| panic!("{raw} must be rejected"));
            assert!(
                matches!(error, ureq::Error::Io(ref io) if io.kind() == io::ErrorKind::PermissionDenied),
                "{raw} rejected with {error}"
            );
        }

        let uri: ureq::http::Uri = "http://8.8.8.8/".parse().unwrap();
        let addresses = resolver
            .resolve(&uri, &config, NextTimeout::default())
            .expect("public literal resolves");
        assert!(addresses
            .iter()
            .any(|address| address.ip().to_string() == "8.8.8.8"));
    }

    #[test]
    fn register_rejects_private_upstreams_without_network_io() {
        let (proxy, _port) =
            KinoStreamProxy::start_with_policy("127.0.0.1", 0, UpstreamPolicy::default())
                .expect("proxy starts");

        for url in [
            "http://127.0.0.1:9/live.m3u8",
            "http://127.1/live.m3u8",
            "http://2130706433/live.m3u8",
            "http://0x7f000001/live.m3u8",
            "http://10.0.0.1/live.m3u8",
            "http://192.168.1.1/live.m3u8",
            "http://169.254.169.254/live.m3u8",
            "http://[::1]:9/live.m3u8",
            "http://[fe80::1]/live.m3u8",
            "http://[::ffff:127.0.0.1]/live.m3u8",
            "http://[::ffff:10.0.0.1]/live.m3u8",
            "http://localhost:9/live.m3u8",
            "http://foo.localhost/live.m3u8",
        ] {
            assert!(
                proxy.register(url, None).is_none(),
                "{url} must be rejected"
            );
        }
        assert!(proxy
            .register("https://cdn.example.com/live.m3u8", None)
            .is_some());
    }

    #[test]
    fn sniffs_only_a_small_prefix_of_binary_bodies() {
        let mut reader = Cursor::new(vec![0x42u8; 4 * 1024 * 1024]);
        let prefix = read_playlist_prefix(&mut reader).expect("prefix read");
        assert!(
            prefix.len() <= 1024,
            "binary body must not be buffered for sniffing, read {} bytes",
            prefix.len()
        );
        assert_eq!(reader.position(), prefix.len() as u64);
        assert!(!looks_like_playlist(Some("video/mp4"), &prefix));
    }

    #[test]
    fn detects_playlist_after_bom_and_whitespace() {
        let mut reader = Cursor::new(b"\xEF\xBB\xBF \r\n\t#EXTM3U\nseg.ts\n".to_vec());
        let prefix = read_playlist_prefix(&mut reader).expect("prefix read");
        assert!(looks_like_playlist(None, &prefix));
    }

    #[test]
    fn mp4_body_with_embedded_playlist_marker_is_not_rewritten() {
        let mut mp4 = b"\x00\x00\x00\x18ftypmp42\x00\x00\x00\x00mp42isom".to_vec();
        mp4.extend_from_slice(b"\n#EXTM3U\nseg.ts\n");
        let original = mp4.clone();
        let upstream = TestUpstream::start(move |request| {
            send_response(request, 200, &[("Content-Type", "video/mp4")], mp4.clone());
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/movie.mp4", upstream.base), None)
            .expect("route");

        let (status, body, headers) = http_get(&route, None);
        assert_eq!(status, 200);
        assert_eq!(
            header(&headers, "content-type").as_deref(),
            Some("video/mp4")
        );
        assert!(body == original, "MP4 bytes must pass through untouched");
        assert_eq!(
            header(&headers, "content-length"),
            Some(original.len().to_string())
        );
    }

    #[test]
    fn extensionless_hls_detected_from_body_is_rewritten() {
        let playlist = b"#EXTM3U\n#EXTINF:4,\nseg.ts\n#EXT-X-ENDLIST\n".to_vec();
        let upstream = TestUpstream::start(move |request| {
            send_response(
                request,
                200,
                &[("Content-Type", "application/octet-stream")],
                playlist.clone(),
            );
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/stream/UTN123", upstream.base), None)
            .expect("route");

        let (status, body, headers) = http_get(&route, None);
        assert_eq!(status, 200);
        assert_eq!(
            header(&headers, "content-type").as_deref(),
            Some("application/vnd.apple.mpegurl")
        );
        let text = String::from_utf8(body).expect("playlist utf-8");
        assert!(!text.contains("\nseg.ts"), "{text}");
        let line = text
            .lines()
            .find(|line| !line.trim().is_empty() && !line.starts_with('#'))
            .expect("rewritten segment line");
        assert_eq!(
            resolve_nested_line(&proxy, line),
            format!("{}/stream/seg.ts", upstream.base)
        );
    }

    #[test]
    fn large_body_is_streamed_with_content_length_and_range_headers() {
        let body: Vec<u8> = (0..4 * 1024 * 1024).map(|value| value as u8).collect();
        let upstream_body = body.clone();
        let upstream = TestUpstream::start(move |request| {
            send_response(
                request,
                200,
                &[("Content-Type", "video/mp4")],
                upstream_body.clone(),
            );
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/large.mp4", upstream.base), None)
            .expect("route");

        let (status, received, headers) = http_get(&route, None);
        assert_eq!(status, 200);
        assert!(received == body, "large body must pass through intact");
        assert_eq!(
            header(&headers, "content-length"),
            Some(body.len().to_string())
        );
        assert_eq!(header(&headers, "accept-ranges").as_deref(), Some("bytes"));
    }

    #[test]
    fn chunked_upstream_is_relayed_without_inventing_content_length() {
        let body = vec![b'z'; 256 * 1024];
        let upstream_body = body.clone();
        let upstream = TestUpstream::start(move |request| {
            send_chunked(
                request,
                200,
                &[("Content-Type", "video/mp2t")],
                upstream_body.clone(),
            );
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/segment.ts", upstream.base), None)
            .expect("route");

        let (status, received, headers) = http_get(&route, None);
        assert_eq!(status, 200);
        assert!(received == body, "chunked body must pass through intact");
        assert!(
            header(&headers, "content-length").is_none(),
            "chunked upstream must stay chunked"
        );
        assert_eq!(
            header(&headers, "transfer-encoding").as_deref(),
            Some("chunked")
        );
    }

    #[test]
    fn oversized_upstream_response_headers_are_rejected() {
        let upstream = TestUpstream::start(|request| {
            let huge = vec![b'a'; 70 * 1024];
            let headers = vec![Header::from_bytes(b"X-Huge", huge).unwrap()];
            let response = Response::new(
                StatusCode(200),
                headers,
                Cursor::new(b"body".to_vec()),
                Some(4usize),
                None,
            )
            .with_chunked_threshold(usize::MAX);
            let _ = request.respond(response);
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/huge-header.bin", upstream.base), None)
            .expect("route");

        let (status, body, _headers) = http_get(&route, None);
        assert_eq!(status, 502);
        assert_eq!(body, b"upstream error");
    }

    #[test]
    fn ranged_playlist_is_fetched_whole_and_rewritten() {
        let playlist = b"#EXTM3U\n#EXTINF:4,\nseg.ts\n#EXT-X-ENDLIST\n".to_vec();
        let upstream = TestUpstream::start(move |request| {
            send_response(
                request,
                200,
                &[("Content-Type", "application/vnd.apple.mpegurl")],
                playlist.clone(),
            );
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/master.m3u8", upstream.base), None)
            .expect("route");

        let (status, body, headers) = http_get(&route, Some("bytes=0-15"));
        assert_eq!(status, 200);
        assert_eq!(
            header(&headers, "content-type").as_deref(),
            Some("application/vnd.apple.mpegurl")
        );
        let text = String::from_utf8_lossy(&body);
        assert!(text.starts_with("#EXTM3U"), "playlist header lost: {text}");
        assert!(
            text.contains("/s/"),
            "relative segment must be rewritten to a short proxy route: {text}"
        );
        assert!(
            !text.contains("\nseg.ts\n"),
            "raw relative URL leaked to the player: {text}"
        );
    }

    #[test]
    fn head_preserves_upstream_content_length_without_a_body() {
        let upstream = TestUpstream::start(|request| {
            let headers = vec![Header::from_bytes(b"Content-Type", b"video/mp4").unwrap()];
            let response = Response::new(
                StatusCode(200),
                headers,
                Cursor::new(Vec::<u8>::new()),
                Some(123_456usize),
                None,
            )
            .with_chunked_threshold(usize::MAX);
            let _ = request.respond(response);
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/movie.mp4", upstream.base), None)
            .expect("route");

        let (status, headers) = http_head(&route);
        assert_eq!(status, 200);
        assert_eq!(
            header(&headers, "content-length"),
            Some("123456".to_string())
        );
    }

    #[test]
    fn range_status_body_and_headers_are_preserved() {
        let payload: Vec<u8> = (0..256).map(|value| value as u8).collect();
        let upstream_payload = payload.clone();
        let upstream = TestUpstream::start(move |request| {
            let range = request
                .headers()
                .iter()
                .find(|header| header.field.equiv("Range"))
                .map(|header| header.value.as_str().to_string());
            if range.as_deref() == Some("bytes=10-19") {
                send_response(
                    request,
                    206,
                    &[
                        ("Content-Type", "video/mp2t"),
                        ("Content-Range", "bytes 10-19/256"),
                        ("Accept-Ranges", "bytes"),
                    ],
                    upstream_payload[10..20].to_vec(),
                );
            } else {
                send_response(
                    request,
                    200,
                    &[("Content-Type", "video/mp2t")],
                    upstream_payload.clone(),
                );
            }
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/segment.ts", upstream.base), None)
            .expect("route");

        let (status, body, headers) = http_get(&route, Some("bytes=10-19"));
        assert_eq!(status, 206);
        assert_eq!(body, payload[10..20].to_vec());
        assert_eq!(
            header(&headers, "content-range").as_deref(),
            Some("bytes 10-19/256")
        );
        assert_eq!(header(&headers, "accept-ranges").as_deref(), Some("bytes"));
        assert_eq!(header(&headers, "content-length"), Some("10".to_string()));
    }

    #[test]
    fn follows_same_origin_redirect_and_rewrites_against_final_url() {
        let playlist = b"#EXTM3U\n#EXTINF:4,\nseg.ts\n#EXT-X-ENDLIST\n";
        let upstream = TestUpstream::start(move |request| match request.url() {
            "/start" => send_redirect(request, "/live/real.m3u8"),
            "/live/real.m3u8" => send_response(
                request,
                200,
                &[("Content-Type", "application/vnd.apple.mpegurl")],
                playlist.to_vec(),
            ),
            _ => send_response(request, 404, &[], Vec::new()),
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/start", upstream.base), None)
            .expect("route");

        let (status, body, _headers) = http_get(&route, None);
        assert_eq!(status, 200);
        let text = String::from_utf8(body).expect("playlist utf-8");
        let line = text
            .lines()
            .find(|line| !line.trim().is_empty() && !line.starts_with('#'))
            .expect("rewritten segment line");
        assert_eq!(
            resolve_nested_line(&proxy, line),
            format!("{}/live/seg.ts", upstream.base),
            "rewrite base must be the redirected URL"
        );
    }

    #[test]
    fn redirect_to_private_ip_is_blocked_before_connecting() {
        let hits = Arc::new(AtomicU64::new(0));
        let upstream_hits = Arc::clone(&hits);
        let upstream = TestUpstream::start(move |request| {
            upstream_hits.fetch_add(1, Ordering::SeqCst);
            send_redirect(request, "http://10.1.2.3/secret");
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/start", upstream.base), None)
            .expect("route");

        let (status, _body, _headers) = http_get(&route, None);
        assert_eq!(status, 403);
        assert_eq!(
            hits.load(Ordering::SeqCst),
            1,
            "only the initial allowed hop may reach upstream"
        );
    }

    #[test]
    fn redirect_to_localhost_is_blocked_even_when_ip_literal_is_allowlisted() {
        let hits = Arc::new(AtomicU64::new(0));
        let upstream_hits = Arc::clone(&hits);
        let upstream = TestUpstream::start(move |request| {
            upstream_hits.fetch_add(1, Ordering::SeqCst);
            send_redirect(request, "http://localhost/secret");
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::allow_host_for_tests("127.0.0.1"),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/start", upstream.base), None)
            .expect("route");

        let (status, _body, _headers) = http_get(&route, None);
        assert_eq!(status, 403);
        assert_eq!(hits.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn cross_origin_redirect_drops_provider_credentials() {
        let seen = Arc::new(std::sync::Mutex::new(Vec::<(String, String)>::new()));
        let seen_target = Arc::clone(&seen);
        let target_upstream = TestUpstream::start(move |request| {
            {
                let mut recorded = seen_target.lock().expect("seen lock");
                for header in request.headers() {
                    recorded.push((
                        header.field.as_str().as_str().to_ascii_lowercase(),
                        header.value.as_str().to_string(),
                    ));
                }
            }
            send_response(
                request,
                200,
                &[("Content-Type", "video/mp2t")],
                b"ok".to_vec(),
            );
        });
        let redirect_target = format!("{}/secret", target_upstream.base);
        let redirecting_upstream = TestUpstream::start(move |request| {
            send_redirect(request, &redirect_target);
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(
                &format!("{}/start", redirecting_upstream.base),
                Some(
                    r#"{"Referer":"https://provider.example/","Authorization":"Bearer secret","Cookie":"sid=1","X-Trace":"keep"}"#,
                ),
            )
            .expect("route");

        let (status, body, _headers) = http_get(&route, None);
        assert_eq!(status, 200);
        assert!(body == b"ok");

        let recorded = seen.lock().expect("seen lock");
        let value = |name: &str| {
            recorded
                .iter()
                .find(|(header, _)| header == name)
                .map(|(_, value)| value.as_str())
        };
        assert_eq!(value("referer"), Some("https://provider.example/"));
        assert_eq!(value("x-trace"), Some("keep"));
        assert_eq!(
            value("authorization"),
            None,
            "cross-origin redirect must drop Authorization"
        );
        assert_eq!(
            value("cookie"),
            None,
            "cross-origin redirect must drop Cookie"
        );
    }

    #[test]
    fn nested_private_upstream_is_blocked_before_upstream_hit() {
        let hits = Arc::new(AtomicU64::new(0));
        let upstream_hits = Arc::clone(&hits);
        let upstream = TestUpstream::start(move |request| {
            upstream_hits.fetch_add(1, Ordering::SeqCst);
            send_response(
                request,
                200,
                &[("Content-Type", "application/vnd.apple.mpegurl")],
                b"#EXTM3U\n".to_vec(),
            );
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/master.m3u8", upstream.base), None)
            .expect("route");
        let encoded = encode_url(&Url::parse("http://10.0.0.5/private-segment.ts").unwrap());

        let (status, _body, _headers) = http_get(&format!("{route}?u={encoded}"), None);
        assert_eq!(status, 403);
        assert_eq!(hits.load(Ordering::SeqCst), 0);
    }

    // ---- local upstream harness ----

    struct TestUpstream {
        base: String,
        server: Arc<Server>,
        stop: Arc<AtomicBool>,
        thread: Option<JoinHandle<()>>,
    }

    impl TestUpstream {
        fn start(handler: impl Fn(Request) + Send + Sync + 'static) -> Self {
            let listener = TcpListener::bind(("127.0.0.1", 0)).expect("bind test upstream");
            let port = listener.local_addr().expect("upstream address").port();
            let server =
                Arc::new(Server::from_listener(listener, None).expect("test upstream server"));
            let loop_server = Arc::clone(&server);
            let stop = Arc::new(AtomicBool::new(false));
            let loop_stop = Arc::clone(&stop);
            let handler = Arc::new(handler);
            let thread = thread::Builder::new()
                .name("kino-test-upstream".to_string())
                .spawn(move || {
                    while !loop_stop.load(Ordering::SeqCst) {
                        match loop_server.recv_timeout(Duration::from_millis(50)) {
                            Ok(Some(request)) => handler(request),
                            Ok(None) => {}
                            Err(_) => break,
                        }
                    }
                })
                .expect("spawn test upstream");

            Self {
                base: format!("http://127.0.0.1:{port}"),
                server,
                stop,
                thread: Some(thread),
            }
        }
    }

    impl Drop for TestUpstream {
        fn drop(&mut self) {
            self.stop.store(true, Ordering::SeqCst);
            self.server.unblock();
            if let Some(thread) = self.thread.take() {
                let _ = thread.join();
            }
        }
    }

    fn send_response(request: Request, status: u16, headers: &[(&str, &str)], body: Vec<u8>) {
        let length = body.len();
        let headers = headers
            .iter()
            .filter_map(|(name, value)| Header::from_bytes(name.as_bytes(), value.as_bytes()).ok())
            .collect::<Vec<_>>();
        let response = Response::new(
            StatusCode(status),
            headers,
            Cursor::new(body),
            Some(length),
            None,
        )
        .with_chunked_threshold(usize::MAX);
        let _ = request.respond(response);
    }

    fn send_chunked(request: Request, status: u16, headers: &[(&str, &str)], body: Vec<u8>) {
        let headers = headers
            .iter()
            .filter_map(|(name, value)| Header::from_bytes(name.as_bytes(), value.as_bytes()).ok())
            .collect::<Vec<_>>();
        let response = Response::new(StatusCode(status), headers, Cursor::new(body), None, None)
            .with_chunked_threshold(usize::MAX);
        let _ = request.respond(response);
    }

    fn send_redirect(request: Request, location: &str) {
        send_response(request, 302, &[("Location", location)], Vec::new());
    }

    fn http_get(url: &str, range: Option<&str>) -> (u16, Vec<u8>, ureq::http::HeaderMap) {
        let agent: Agent = Agent::config_builder()
            .http_status_as_error(false)
            .max_redirects(0)
            .timeout_global(Some(Duration::from_secs(20)))
            .build()
            .into();
        let mut request = agent.get(url);
        if let Some(range) = range {
            request = request.header("Range", range);
        }
        let mut response = request.call().expect("proxy request");
        let status = response.status().as_u16();
        let headers = response.headers().clone();
        let body = response
            .body_mut()
            .with_config()
            .limit(64 * 1024 * 1024)
            .read_to_vec()
            .expect("proxy body");
        (status, body, headers)
    }

    fn http_head(url: &str) -> (u16, ureq::http::HeaderMap) {
        let agent: Agent = Agent::config_builder()
            .http_status_as_error(false)
            .max_redirects(0)
            .timeout_global(Some(Duration::from_secs(20)))
            .build()
            .into();
        let mut response = agent.head(url).call().expect("proxy HEAD");
        let status = response.status().as_u16();
        let headers = response.headers().clone();
        let _ = response.body_mut().read_to_vec().expect("empty HEAD body");
        (status, headers)
    }

    fn header(headers: &ureq::http::HeaderMap, name: &str) -> Option<String> {
        headers
            .get(name)
            .and_then(|value| value.to_str().ok())
            .map(str::to_string)
    }

    #[test]
    fn extensionless_media_mid_range_is_forwarded() {
        let payload: Vec<u8> = (0..256).map(|value| value as u8).collect();
        let upstream_payload = payload.clone();
        let upstream = TestUpstream::start(move |request| {
            let range = request
                .headers()
                .iter()
                .find(|header| header.field.equiv("Range"))
                .map(|header| header.value.as_str().to_string());
            assert_eq!(
                range.as_deref(),
                Some("bytes=100-199"),
                "extensionless media must keep its byte range"
            );
            send_response(
                request,
                206,
                &[
                    ("Content-Type", "video/mp4"),
                    ("Content-Range", "bytes 100-199/256"),
                    ("Accept-Ranges", "bytes"),
                ],
                upstream_payload[100..200].to_vec(),
            );
        });
        let (proxy, _port) = KinoStreamProxy::start_with_policy(
            "127.0.0.1",
            0,
            UpstreamPolicy::loopback_for_tests(),
        )
        .expect("proxy starts");
        let route = proxy
            .register(&format!("{}/stream/UTN123", upstream.base), None)
            .expect("route");

        let (status, body, headers) = http_get(&route, Some("bytes=100-199"));
        assert_eq!(status, 206);
        assert_eq!(body, payload[100..200].to_vec());
        assert_eq!(
            header(&headers, "content-range").as_deref(),
            Some("bytes 100-199/256")
        );
        assert_eq!(
            header(&headers, "content-type").as_deref(),
            Some("video/mp4")
        );
        assert_eq!(header(&headers, "content-length"), Some("100".to_string()));
    }
}

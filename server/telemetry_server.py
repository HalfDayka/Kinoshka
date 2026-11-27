#!/usr/bin/env python3
"""Kinoshka telemetry collector and web admin dashboard.

Only the Python standard library is used, so the server can live next to the
existing static-file/update host without adding a runtime.

Endpoints
---------
POST /api/v1/telemetry
    JSON: {"install_id": "...", "event": "app_open", "app_version": "1.1.11-beta.17",
           "platform": "android", "ts": 1794900000000}
    Header: X-Kino-Key: <KINOSHKA_CLIENT_KEY>

GET /api/v1/stats?days=30&token=<KINOSHKA_ADMIN_TOKEN>
GET /admin  (or /) -> dashboard
GET /health
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sqlite3
import sys
import threading
import time
from collections import deque
from datetime import date, datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import parse_qs, quote, urlparse, urlsplit
from urllib.request import Request as UrlRequest, urlopen

SERVER_DIR = Path(__file__).resolve().parent
DB_PATH = Path(os.environ.get("KINOSHKA_DB", SERVER_DIR / "telemetry.sqlite3"))
ADMIN_TOKEN = os.environ.get("KINOSHKA_ADMIN_TOKEN", "").strip()
CLIENT_KEY = os.environ.get("KINOSHKA_CLIENT_KEY", "kino-2026").strip()
ANISTREAM_API_KEY = os.environ.get("ANISTREAM_API_KEY", "").strip()
ANISTREAM_BASE = os.environ.get(
    "ANISTREAM_API_BASE", "https://anistream.ru/api/public/v1"
).rstrip("/")
ALLOWED_EVENTS = {"app_open", "session", "play"}
ALLOWED_PLATFORMS = {"android", "desktop"}
MAX_BODY = 16 * 1024

_ANISTREAM_KEY_RE = re.compile(
    r"^(?:shikimori:\d+|tmdb:(?:movie|tv):\d+(?::season:\d+)?)$"
)
_ANISTREAM_CACHE_TTL = 300.0
_AVATAR_CACHE_TTL = 24 * 60 * 60
_AVATAR_MAX_BYTES = 2 * 1024 * 1024
_AVATAR_HOSTS = (
    "googleusercontent.com",
    "ggpht.com",
    "ytimg.com",
    "youtube.com",
    "jtvnw.net",
    "twitch.tv",
    "podster.fm",
    "boosty.to",
    "userapi.com",
    "vk.com",
)
_anistream_cache: dict[str, tuple[float, bytes]] = {}
_avatar_cache: dict[str, tuple[float, bytes, str]] = {}
_anistream_lock = threading.Lock()
_anistream_request_times: deque[float] = deque()


_db_lock = threading.Lock()


def connect() -> sqlite3.Connection:
    conn = sqlite3.connect(DB_PATH, timeout=10)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA busy_timeout=5000")
    return conn


def init_db() -> None:
    DB_PATH.parent.mkdir(parents=True, exist_ok=True)
    with _db_lock, connect() as conn:
        conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS users (
                install_id TEXT PRIMARY KEY,
                first_seen TEXT NOT NULL,
                last_seen TEXT NOT NULL,
                platform TEXT NOT NULL,
                app_version TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                install_id TEXT NOT NULL,
                event TEXT NOT NULL,
                day TEXT NOT NULL,
                ts INTEGER NOT NULL,
                app_version TEXT NOT NULL,
                platform TEXT NOT NULL,
                UNIQUE(install_id, event, day)
            );
            CREATE INDEX IF NOT EXISTS events_day_idx ON events(day);
            CREATE INDEX IF NOT EXISTS events_user_idx ON events(install_id);
            """
        )


def _today() -> str:
    return date.today().isoformat()


def _clean(value: object, limit: int = 64) -> str:
    text = str(value or "").strip()
    return text[:limit]


def _json_body(handler: BaseHTTPRequestHandler) -> object:
    length = int(handler.headers.get("Content-Length", "0"))
    if length <= 0 or length > MAX_BODY:
        raise ValueError("bad body length")
    raw = handler.rfile.read(length)
    return json.loads(raw.decode("utf-8"))


def record_event(payload: dict) -> None:
    install_id = _clean(payload.get("install_id"))
    event = _clean(payload.get("event"), 32)
    app_version = _clean(payload.get("app_version"), 40) or "unknown"
    platform = _clean(payload.get("platform"), 16) or "unknown"
    if len(install_id) < 8:
        raise ValueError("install_id")
    if event not in ALLOWED_EVENTS:
        raise ValueError("event")
    if platform not in ALLOWED_PLATFORMS:
        raise ValueError("platform")
    ts = int(payload.get("ts") or 0)
    if ts <= 0:
        ts = int(datetime.now(timezone.utc).timestamp() * 1000)
    day = _today()
    with _db_lock, connect() as conn:
        conn.execute(
            """
            INSERT INTO users(install_id, first_seen, last_seen, platform, app_version)
            VALUES(?, ?, ?, ?, ?)
            ON CONFLICT(install_id) DO UPDATE SET
                last_seen = excluded.last_seen,
                platform = excluded.platform,
                app_version = excluded.app_version
            """,
            (install_id, day, day, platform, app_version),
        )
        conn.execute(
            """
            INSERT OR IGNORE INTO events(install_id, event, day, ts, app_version, platform)
            VALUES(?, ?, ?, ?, ?, ?)
            """,
            (install_id, event, day, ts, app_version, platform),
        )


def stats(days: int) -> dict:
    days = max(1, min(days, 365))
    today = date.today()
    start = today - timedelta(days=days - 1)
    start_iso = start.isoformat()
    with _db_lock, connect() as conn:
        def scalar(sql: str, params: tuple = ()) -> int:
            row = conn.execute(sql, params).fetchone()
            return int(row[0] if row and row[0] is not None else 0)

        total_users = scalar("SELECT COUNT(*) FROM users")
        today_users = scalar("SELECT COUNT(DISTINCT install_id) FROM events WHERE day = ?", (today.isoformat(),))
        mau = scalar("SELECT COUNT(DISTINCT install_id) FROM events WHERE day >= ?", (start_iso,))
        events_today = scalar("SELECT COUNT(*) FROM events WHERE day = ?", (today.isoformat(),))

        dau_rows = conn.execute(
            "SELECT day, COUNT(DISTINCT install_id) AS users FROM events WHERE day >= ? GROUP BY day ORDER BY day",
            (start_iso,),
        ).fetchall()
        dau_map = {row["day"]: int(row["users"]) for row in dau_rows}

        new_rows = conn.execute(
            "SELECT first_seen, COUNT(*) AS users FROM users WHERE first_seen >= ? GROUP BY first_seen ORDER BY first_seen",
            (start_iso,),
        ).fetchall()
        new_map = {row["first_seen"]: int(row["users"]) for row in new_rows}

        series = []
        for offset in range(days):
            day = (start + timedelta(days=offset)).isoformat()
            series.append({"date": day, "users": dau_map.get(day, 0), "new_users": new_map.get(day, 0)})

        platforms = [
            {"platform": row["platform"], "users": int(row["users"])}
            for row in conn.execute(
                "SELECT platform, COUNT(*) AS users FROM users GROUP BY platform ORDER BY users DESC"
            ).fetchall()
        ]
        versions = [
            {"version": row["app_version"], "users": int(row["users"])}
            for row in conn.execute(
                "SELECT app_version, COUNT(*) AS users FROM users GROUP BY app_version ORDER BY users DESC LIMIT 20"
            ).fetchall()
        ]

    return {
        "total_users": total_users,
        "today_users": today_users,
        "mau": mau,
        "events_today": events_today,
        "days": days,
        "series": series,
        "platforms": platforms,
        "versions": versions,
        "generated_at": datetime.now().astimezone().isoformat(),
    }


def _allow_anistream_request() -> bool:
    """Keep our outbound use below the partner key's 60 req/min limit."""
    now = time.monotonic()
    with _anistream_lock:
        while _anistream_request_times and now - _anistream_request_times[0] >= 60:
            _anistream_request_times.popleft()
        if len(_anistream_request_times) >= 55:
            return False
        _anistream_request_times.append(now)
        return True


def anistream_title(external_key: str) -> tuple[int, bytes, dict[str, str]]:
    """Proxy one title card, caching successful responses for five minutes."""
    key = (external_key or "").strip()
    if not _ANISTREAM_KEY_RE.fullmatch(key):
        return 400, _json_bytes({"ok": False, "error": "bad_request"}), {}
    if not ANISTREAM_API_KEY:
        return 503, _json_bytes({"ok": False, "error": "anistream_not_configured"}), {}

    now = time.time()
    with _anistream_lock:
        cached = _anistream_cache.get(key)
        if cached and now - cached[0] < _ANISTREAM_CACHE_TTL:
            return 200, cached[1], {"X-AniStream-Cache": "HIT"}

    if not _allow_anistream_request():
        with _anistream_lock:
            stale = _anistream_cache.get(key)
        if stale:
            return 200, stale[1], {"X-AniStream-Cache": "STALE"}
        return 429, _json_bytes({
            "ok": False,
            "error": "rate_limit",
            "retry_after": 60,
        }), {"Retry-After": "60"}

    url = f"{ANISTREAM_BASE}/titles/by-key/{quote(key, safe=':')}"
    request = UrlRequest(
        url,
        headers={
            "X-Api-Key": ANISTREAM_API_KEY,
            "Accept": "application/json",
            "User-Agent": "KinoshkaPartner/1.0",
        },
    )
    try:
        with urlopen(request, timeout=20) as response:
            body = response.read()
            if response.status == 200:
                with _anistream_lock:
                    _anistream_cache[key] = (time.time(), body)
                return 200, body, {"X-AniStream-Cache": "MISS"}
            return 502, _json_bytes({"ok": False, "error": "upstream"}), {}
    except HTTPError as exc:
        if exc.code == 404:
            return 404, _json_bytes({"ok": False, "error": "not_found"}), {}
        if exc.code == 429:
            retry_after = exc.headers.get("Retry-After", "60") if exc.headers else "60"
            return 429, _json_bytes({
                "ok": False,
                "error": "rate_limit",
                "retry_after": retry_after,
            }), {"Retry-After": retry_after}
        sys.stderr.write(f"[anistream] upstream HTTP {exc.code}\n")
        return 502, _json_bytes({"ok": False, "error": "upstream"}), {}
    except Exception as exc:  # noqa: BLE001 - do not leak upstream details
        sys.stderr.write(f"[anistream] upstream error: {exc}\n")
        return 502, _json_bytes({"ok": False, "error": "upstream"}), {}


def _json_bytes(payload: object) -> bytes:
    return json.dumps(payload, ensure_ascii=False).encode("utf-8")


def anistream_avatar(raw_url: str) -> tuple[int, bytes, str]:
    """Fetch a streamer avatar through the server, with a host whitelist.

    Some CDNs (YouTube in particular) are unreachable from user networks; the
    server can fetch them and cache the small image. Never turn this into an open
    proxy: only known avatar hosts and image content types are allowed.
    """
    url = (raw_url or "").strip()
    parsed = urlsplit(url)
    if parsed.scheme != "https" or not parsed.hostname:
        return 400, b"", "text/plain; charset=utf-8"
    host = parsed.hostname.lower().rstrip(".")
    allowed = any(host == suffix or host.endswith("." + suffix) for suffix in _AVATAR_HOSTS)
    if not allowed:
        return 400, b"", "text/plain; charset=utf-8"

    now = time.time()
    with _anistream_lock:
        cached = _avatar_cache.get(url)
        if cached and now - cached[0] < _AVATAR_CACHE_TTL:
            return 200, cached[1], cached[2]

    request = UrlRequest(
        url,
        headers={
            "Accept": "image/avif,image/webp,image/jpeg,image/png,*/*;q=0.5",
            # YouTube/Twitch CDNs reject non-browser agents; this is only a
            # server-side image fetch for a whitelisted avatar host.
            "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
            "Referer": "https://www.youtube.com/",
        },
    )
    try:
        with urlopen(request, timeout=15) as response:
            content_type = response.headers.get("Content-Type", "image/jpeg").split(";")[0].strip()
            if not content_type.startswith("image/"):
                return 502, b"", "text/plain; charset=utf-8"
            body = response.read(_AVATAR_MAX_BYTES + 1)
            if len(body) > _AVATAR_MAX_BYTES:
                return 502, b"", "text/plain; charset=utf-8"
            with _anistream_lock:
                _avatar_cache[url] = (time.time(), body, content_type)
            return 200, body, content_type
    except Exception:
        return 404, b"", "text/plain; charset=utf-8"


class Handler(BaseHTTPRequestHandler):
    server_version = "KinoshkaTelemetry/1.0"

    def _send(
        self,
        code: int,
        body: bytes,
        content_type: str,
        cache_control: str = "no-store",
        extra_headers: dict[str, str] | None = None,
    ) -> None:
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", cache_control)
        for key, value in (extra_headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(body)

    def _json(
        self,
        code: int,
        payload: object,
        cache_control: str = "no-store",
        extra_headers: dict[str, str] | None = None,
    ) -> None:
        self._send(
            code,
            _json_bytes(payload),
            "application/json; charset=utf-8",
            cache_control,
            extra_headers,
        )

    def _error(self, code: int, message: str) -> None:
        self._json(code, {"ok": False, "error": message})

    def do_GET(self) -> None:  # noqa: N802
        parsed = urlparse(self.path)
        query = parse_qs(parsed.query)
        if parsed.path in ("/", "/admin", "/admin/"):
            html_path = SERVER_DIR / "admin.html"
            if not html_path.exists():
                self._error(500, "admin.html missing")
                return
            self._send(200, html_path.read_bytes(), "text/html; charset=utf-8")
            return
        if parsed.path == "/health":
            self._json(200, {"ok": True})
            return
        if parsed.path == "/api/v1/anistream/avatar":
            avatar_url = (query.get("url") or [""])[0]
            status, body, content_type = anistream_avatar(avatar_url)
            self._send(
                status,
                body,
                content_type,
                cache_control=("public, max-age=86400" if status == 200 else "no-store"),
            )
            return
        if parsed.path == "/api/v1/anistream/title":
            key = (query.get("key") or [""])[0]
            status, body, extra = anistream_title(key)
            self._send(
                status,
                body,
                "application/json; charset=utf-8",
                cache_control=("public, max-age=300" if status == 200 else "no-store"),
                extra_headers=extra,
            )
            return
        if parsed.path == "/api/v1/stats":
            token = (
                (query.get("token") or [""])[0]
                or self.headers.get("X-Admin-Token", "")
            )
            if not ADMIN_TOKEN or token != ADMIN_TOKEN:
                self._error(401, "unauthorized")
                return
            try:
                days = int((query.get("days") or ["30"])[0])
            except ValueError:
                days = 30
            self._json(200, stats(days))
            return
        self._error(404, "not found")

    def do_POST(self) -> None:  # noqa: N802
        if urlparse(self.path).path != "/api/v1/telemetry":
            self._error(404, "not found")
            return
        if CLIENT_KEY and self.headers.get("X-Kino-Key", "") != CLIENT_KEY:
            self._error(401, "unauthorized")
            return
        try:
            payload = _json_body(self)
            if not isinstance(payload, dict):
                raise ValueError("json object expected")
            record_event(payload)
        except Exception as exc:  # noqa: BLE001 - return a small, non-leaky error
            self._error(400, str(exc)[:120])
            return
        self._json(200, {"ok": True})

    def log_message(self, fmt: str, *args: object) -> None:
        sys.stderr.write("[telemetry] " + (fmt % args) + "\n")


def main() -> int:
    parser = argparse.ArgumentParser(description="Kinoshka telemetry server")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8088)
    args = parser.parse_args()

    if not ADMIN_TOKEN:
        print(
            "KINOSHKA_ADMIN_TOKEN is empty: /api/v1/stats will reject every request.\n"
            "Set it before starting, e.g. KINOSHKA_ADMIN_TOKEN='long-random-token'.",
            file=sys.stderr,
        )

    init_db()
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"Kinoshka telemetry listening on http://{args.host}:{args.port}")
    print(f"DB: {DB_PATH}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

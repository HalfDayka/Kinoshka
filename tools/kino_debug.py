#!/usr/bin/env python3
"""Kinoshka debug bridge CLI.

Requires a debug build installed (package hd.kinoshka.app.debug) and adb online.
Examples:
  python tools/kino_debug.py state
  python tools/kino_debug.py resolve --title "Фрирен" --shim 52991 --source ANIXART --ep 1
  python tools/kino_debug.py movie --kp 301 --title "Матрица"
  python tools/kino_debug.py adult --title "Bible Black" --provider HENTFLIX
  python tools/kino_debug.py health
  python tools/kino_debug.py health --deep
  python tools/kino_debug.py health --source ANIXART
  python tools/kino_debug.py attempts --limit 5
  python tools/kino_debug.py last-attempt
  python tools/kino_debug.py circuits
  python tools/kino_debug.py passive-health
  python tools/kino_debug.py remote-config
  python tools/kino_debug.py open details 301
  python tools/kino_debug.py play "https://example/master.m3u8" --title "Test"
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

PACKAGE = "hd.kinoshka.app.debug"
PORT = 18765
BASE = f"http://127.0.0.1:{PORT}"

# Russian titles and the JSON state contain characters outside a Windows cp1251 console.
if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")


def adb(*args: str, timeout: int = 30) -> subprocess.CompletedProcess:
    return subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)


def ensure_app() -> None:
    adb("forward", f"tcp:{PORT}", f"tcp:{PORT}")
    pid = adb("shell", "pidof", PACKAGE).stdout.strip()
    if not pid:
        adb("shell", "am", "start", "-n", f"{PACKAGE}/.MainActivity")
        time.sleep(2.0)


def request(path: str, query: dict[str, str] | None = None, timeout: int = 90) -> str:
    ensure_app()
    url = BASE + path
    if query:
        url += "?" + urllib.parse.urlencode(query)
    try:
        with urllib.request.urlopen(url, timeout=timeout) as response:
            return response.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as error:
        body = error.read().decode("utf-8", "replace")
        raise SystemExit(f"HTTP {error.code}: {body}")
    except Exception as error:
        raise SystemExit(f"bridge error: {error}")


def print_json(raw: str) -> None:
    try:
        print(json.dumps(json.loads(raw), ensure_ascii=False, indent=2))
    except json.JSONDecodeError:
        print(raw)


def main() -> int:
    parser = argparse.ArgumentParser(description="Kinoshka debug bridge")
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("state")
    sub.add_parser("events")
    health = sub.add_parser("health")
    health.add_argument("--deep", action="store_true", help="deep check (stream/manifest)")
    health.add_argument("--source", default=None, help="check a single source id")
    attempts = sub.add_parser("attempts")
    attempts.add_argument("--limit", type=int, default=20)
    sub.add_parser("last-attempt")
    sub.add_parser("circuits")
    sub.add_parser("passive-health")
    sub.add_parser("remote-config")

    resolve = sub.add_parser("resolve")
    resolve.add_argument("--title", required=True)
    resolve.add_argument("--shim", type=int, default=0)
    resolve.add_argument("--kp", type=int, default=0)
    resolve.add_argument("--source", default="ANIXART")
    resolve.add_argument("--ep", type=int, default=1)
    resolve.add_argument("--aliases", default="")

    movie = sub.add_parser("movie")
    movie.add_argument("--kp", type=int, required=True)
    movie.add_argument("--title", default="", help="optional title for logs")
    movie.add_argument("--series", action="store_true")
    movie.add_argument("--all", action="store_true", help="also probe dead/VPN-only sources")

    alloha = sub.add_parser("alloha")
    alloha.add_argument("url")

    collaps = sub.add_parser("collaps")
    collaps.add_argument("url")
    collaps.add_argument("--headers", default="")

    adult = sub.add_parser("adult")
    adult.add_argument("--title", required=True)
    adult.add_argument("--ru", default="")
    adult.add_argument("--provider", default="HENTFLIX")

    open_cmd = sub.add_parser("open")
    open_cmd.add_argument("screen", choices=["details", "anime", "anime_picker", "movie_picker"])
    open_cmd.add_argument("id", type=int)
    open_cmd.add_argument("--source", default="", help="movie_picker: COLLAPS/ALLOHA/...")
    open_cmd.add_argument("--dub", default="", help="movie_picker: dub title substring")
    open_cmd.add_argument("--season", type=int, default=1)
    open_cmd.add_argument("--ep", type=int, default=1)
    open_cmd.add_argument("--direct", action="store_true", help="movie_picker: bypass PENDING host")

    play = sub.add_parser("play")
    play.add_argument("url")
    play.add_argument("--title", default="Debug stream")
    play.add_argument("--headers", default="", help="Referer=...|User-Agent=...")

    args = parser.parse_args()
    if args.command == "state":
        print_json(request("/state"))
    elif args.command == "events":
        print(request("/events"))
    elif args.command == "health":
        query: dict[str, str] = {}
        if args.deep:
            query["deep"] = "1"
        if args.source:
            query["source"] = args.source
        print_json(request("/health", query or None))
    elif args.command == "attempts":
        print_json(request("/attempts", {"limit": str(args.limit)}))
    elif args.command == "last-attempt":
        print_json(request("/last-attempt"))
    elif args.command == "circuits":
        print_json(request("/circuits"))
    elif args.command == "passive-health":
        print_json(request("/passive-health"))
    elif args.command == "remote-config":
        print_json(request("/remote-config"))
    elif args.command == "resolve":
        query = {
            "title": args.title,
            "shim": str(args.shim),
            "kp": str(args.kp),
            "source": args.source,
            "ep": str(args.ep),
        }
        if args.aliases:
            query["aliases"] = args.aliases
        print_json(request("/resolve", query))
    elif args.command == "movie":
        query = {"kp": str(args.kp)}
        if args.series:
            query["series"] = "1"
        if args.all:
            query["all"] = "1"
        print_json(request("/movie", query, timeout=60))
    elif args.command == "alloha":
        print_json(request("/alloha", {"url": args.url}, timeout=90))
    elif args.command == "collaps":
        query = {"url": args.url}
        if args.headers:
            query["headers"] = args.headers
        print_json(request("/collaps", query, timeout=60))
    elif args.command == "adult":
        query = {"title": args.title, "provider": args.provider}
        if args.ru:
            query["ru"] = args.ru
        print_json(request("/adult", query, timeout=90))
    elif args.command == "open":
        query = {"screen": args.screen, "id": str(args.id)}
        if args.source:
            query["source"] = args.source
        if args.dub:
            query["dub"] = args.dub
        if args.season != 1:
            query["season"] = str(args.season)
        if args.ep != 1:
            query["ep"] = str(args.ep)
        if args.direct:
            query["direct"] = "1"
        print(request("/open", query))
    elif args.command == "play":
        query = {"url": args.url, "title": args.title}
        if args.headers:
            query["headers"] = args.headers
        print(request("/play", query))
    return 0


if __name__ == "__main__":
    sys.exit(main())

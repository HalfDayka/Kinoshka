#!/usr/bin/env python3
"""Publish Kinoshka Android APK and/or desktop MSI to the project update server.

Examples:
  python tools/publish_update.py --channel stable \
      --apk app/build/outputs/apk/release/kinoshka-v1.1.10.apk \
      --version 1.1.10 --changelog CHANGELOG.txt

  python tools/publish_update.py --msi desktopApp/build/compose/binaries/main/msi/Kinoshka-1.1.10.msi \
      --desktop-channel beta --desktop-version 1.1.10-beta.1 \
      --desktop-changelog DESKTOP-CHANGELOG.txt

The SSH key is read from ~/.ssh/kinoshka_ed25519 (KINOSHKA_SSH_KEY overrides).
"""
from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import os
import pathlib
import sys

try:
    import paramiko
except ImportError:
    sys.exit("paramiko is required: python -m pip install paramiko")

HOST = os.environ.get("KINOSHKA_SSH_HOST", "147.45.158.181")
USER = os.environ.get("KINOSHKA_SSH_USER", "root")
KEY = pathlib.Path(os.environ.get("KINOSHKA_SSH_KEY", pathlib.Path.home() / ".ssh" / "kinoshka_ed25519"))
REMOTE_DIR = "/var/www/kinoshka-updates/kinoshka"
BASE_URL = os.environ.get("KINOSHKA_UPDATE_BASE", "https://kinoshka.tw1.su/kinoshka/")
MANIFEST_REMOTE = f"{REMOTE_DIR}/updates.json"


def sha256(path: pathlib.Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def progress(done: int, total: int) -> None:
    if total <= 0:
        return
    percent = int(done * 100 / total)
    if percent != progress.last:
        progress.last = percent
        print(f"\rUploading… {percent}%", end="", flush=True)


progress.last = -1


def now_iso() -> str:
    return dt.datetime.now(dt.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def build_entry(path: pathlib.Path, version: str, prerelease: bool, notes: str, url_field: str, name_field: str) -> dict:
    return {
        "versionName": version,
        "prerelease": prerelease,
        name_field: path.name,
        url_field: path.name,
        "pageUrl": "./",
        "changelog": notes,
        "sizeBytes": path.stat().st_size,
        "sha256": sha256(path),
        "publishedAt": now_iso(),
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--channel", choices=["stable", "beta"], help="Android channel")
    parser.add_argument("--apk", type=pathlib.Path, help="Android APK")
    parser.add_argument("--version", help="Android versionName")
    parser.add_argument("--changelog", type=pathlib.Path, help="Android changelog file")
    parser.add_argument("--notes", default="", help="Android changelog text")

    parser.add_argument("--msi", type=pathlib.Path, help="Desktop MSI")
    parser.add_argument("--desktop-channel", choices=["stable", "beta"], default="stable")
    parser.add_argument("--desktop-version", help="Desktop versionName (e.g. 1.1.10-beta.1)")
    parser.add_argument("--desktop-changelog", type=pathlib.Path)
    parser.add_argument("--desktop-notes", default="")
    args = parser.parse_args()

    if not args.apk and not args.msi:
        sys.exit("Pass --apk and/or --msi")
    if args.apk and (not args.channel or not args.version):
        sys.exit("--channel and --version are required with --apk")
    if args.msi and not args.desktop_version:
        sys.exit("--desktop-version is required with --msi")
    if not KEY.is_file():
        sys.exit(f"SSH key not found: {KEY}")

    apk = args.apk.resolve() if args.apk else None
    msi = args.msi.resolve() if args.msi else None
    for path in (apk, msi):
        if path is not None and not path.is_file():
            sys.exit(f"File not found: {path}")

    notes = args.notes
    if args.changelog and args.changelog.is_file():
        notes = args.changelog.read_text(encoding="utf-8", errors="replace").strip()

    desktop_notes = args.desktop_notes
    if args.desktop_changelog and args.desktop_changelog.is_file():
        desktop_notes = args.desktop_changelog.read_text(encoding="utf-8", errors="replace").strip()
    if not desktop_notes:
        desktop_notes = notes

    client = paramiko.SSHClient()
    client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    client.connect(HOST, username=USER, key_filename=str(KEY), timeout=25)
    sftp = client.open_sftp()
    sftp.chdir(REMOTE_DIR)
    try:
        with sftp.open(MANIFEST_REMOTE, "r") as handle:
            manifest = json.loads(handle.read().decode("utf-8"))
    except IOError:
        manifest = {}
    except json.JSONDecodeError:
        manifest = {}

    def upload(path: pathlib.Path) -> None:
        remote_path = f"{REMOTE_DIR}/{path.name}"
        print(f"Uploading {path.name} ({path.stat().st_size} bytes) -> {remote_path}")
        sftp.put(str(path), remote_path, callback=progress)
        print()
        sftp.chmod(remote_path, 0o644)

    if apk is not None:
        upload(apk)
        manifest[args.channel] = build_entry(
            apk, args.version, args.channel == "beta", notes, "apkUrl", "apkName"
        )

    if msi is not None:
        upload(msi)
        key = "desktopBeta" if args.desktop_channel == "beta" else "desktop"
        manifest[key] = build_entry(
            msi,
            args.desktop_version,
            args.desktop_channel == "beta",
            desktop_notes,
            "msiUrl",
            "msiName",
        )

    manifest["schemaVersion"] = 1
    encoded = json.dumps(manifest, ensure_ascii=False, indent=2) + "\n"
    with sftp.open(MANIFEST_REMOTE, "w") as handle:
        handle.write(encoded.encode("utf-8"))
    sftp.chmod(MANIFEST_REMOTE, 0o644)
    sftp.close()
    client.close()
    if apk is not None:
        print(f"Published Android {args.channel}: {args.version}")
    if msi is not None:
        print(f"Published desktop {args.desktop_channel}: {args.desktop_version}")
    print(f"Manifest: {BASE_URL}updates.json")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

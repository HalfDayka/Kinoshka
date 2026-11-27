#!/usr/bin/env python3
"""Build an updates.json entry for one beta APK/MSI pair.

Usage:
  python scripts/publish_update.py \
    --version 1.1.11-beta.14 \
    --apk dist/kinoshka-v1.1.11-beta.14.apk \
    --msi dist/Kinoshka-1.1.11-beta.14.msi \
    --notes release-notes.md \
    --manifest updates-current.json \
    --out updates-new.json

The script never uploads anything; the release script does the scp.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import pathlib
from datetime import datetime, timezone


def sha256(path: pathlib.Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--version", required=True)
    parser.add_argument("--apk", required=True, type=pathlib.Path)
    parser.add_argument("--msi", required=True, type=pathlib.Path)
    parser.add_argument("--notes", required=True, type=pathlib.Path)
    parser.add_argument("--manifest", required=True, type=pathlib.Path)
    parser.add_argument("--out", required=True, type=pathlib.Path)
    args = parser.parse_args()

    for path in (args.apk, args.msi, args.notes, args.manifest):
        if not path.exists():
            raise SystemExit(f"missing: {path}")

    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    notes = args.notes.read_text(encoding="utf-8").strip()
    now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    apk_size = args.apk.stat().st_size
    msi_size = args.msi.stat().st_size
    apk_sha = sha256(args.apk)
    msi_sha = sha256(args.msi)

    manifest["beta"] = {
        "versionName": args.version,
        "prerelease": True,
        "apkName": args.apk.name,
        "apkUrl": args.apk.name,
        "pageUrl": "./",
        "changelog": notes,
        "sizeBytes": apk_size,
        "sha256": apk_sha,
        "publishedAt": now,
    }
    manifest["desktopBeta"] = {
        "versionName": args.version,
        "prerelease": True,
        "msiName": args.msi.name,
        "msiUrl": args.msi.name,
        "pageUrl": "./",
        "changelog": f"Обновление Киношки для ПК до {args.version}\n\n"
        + notes.split("\n", 2)[-1].strip(),
        "sizeBytes": msi_size,
        "sha256": msi_sha,
        "publishedAt": now,
    }

    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(f"version: {args.version}")
    print(f"apk: {apk_size} {apk_sha}")
    print(f"msi: {msi_size} {msi_sha}")
    print(f"stable: {manifest.get('stable', {}).get('versionName')}")
    print(f"written: {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

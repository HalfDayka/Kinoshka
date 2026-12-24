# Publishing Kinoshka updates

GitHub Releases are the primary update channel. The Android app checks
`https://api.github.com/repos/HalfDayka/Kinoshka/releases` first; if GitHub is
unreachable or returns an error, it falls back to the legacy update server
manifests `https://kinoshka.tw1.su/kinoshka/updates.json` and then
`https://norden.tw1.su/kinoshka/updates.json`. The desktop app checks GitHub
Releases as its primary source as well.

The legacy manifest still holds `stable` and `beta` entries for Android plus
`desktop` and `desktopBeta` for the PC build, with relative APK/MSI/page URLs so
the same manifest works through either fallback domain. It is kept only for old
clients and as a fallback and is no longer updated by `scripts/release.ps1`.

## One-time setup

- Install the GitHub CLI (`gh`) and authenticate with an account that can publish
  releases in `HalfDayka/Kinoshka`:

  ```powershell
  gh auth login
  gh auth status
  ```

- Legacy fallback server (only if the old manifest ever needs manual maintenance):
  - Deploy SSH key: `~/.ssh/kinoshka_ed25519` (public key is already in
    `/root/.ssh/authorized_keys` on `147.45.158.181`).
  - Nginx serves `/var/www/kinoshka-updates/kinoshka/` at
    `https://norden.tw1.su/kinoshka/` (and `https://kinoshka.tw1.su/kinoshka/`).

## Publish a release

Use the release script (recommended):

```powershell
# Build APK + MSI, stage, and publish to GitHub Releases:
.\scripts\release.ps1 -Publish

# Stage first, then publish without rebuilding:
.\scripts\release.ps1 -SkipTests -NotesPath .\release-notes.md
.\scripts\release.ps1 -SkipTests -SkipBuild -Publish
```

The script reads `versionName`/`versionCode` from `app/build.gradle.kts` and
`packageVersion` from `desktopApp/build.gradle.kts`, builds the APK and MSI
(passing `-Pkino.desktop.version=<versionName>` so the desktop app reports the
release version), stages files in `dist/<version>/`, and prints SHA-256 hashes.
With `-Publish` it runs `gh release create` with:

- repository `HalfDayka/Kinoshka` (override with `KINO_GITHUB_REPO`),
- tag and title `<versionName>`, target `git rev-parse HEAD`,
- assets `kinoshka-v<version>.apk` and `Kinoshka-<version>.msi`,
- notes from `-NotesPath` or `dist/<version>/release-notes.md`,
- `--prerelease` for versions containing `-alpha`, `-beta` or `-rc`; stable
  versions are normal releases.

You can also publish staged artifacts manually with `gh`:

```powershell
gh release create 1.1.10-beta.3 `
  dist/1.1.10-beta.3/kinoshka-v1.1.10-beta.3.apk `
  dist/1.1.10-beta.3/Kinoshka-1.1.10-beta.3.msi `
  --repo HalfDayka/Kinoshka `
  --target $(git rev-parse HEAD) `
  --title 1.1.10-beta.3 `
  --notes-file dist/1.1.10-beta.3/release-notes.md `
  --prerelease
```

Omit `--prerelease` for stable releases. Asset names must follow
`kinoshka-v<version>.apk` and `Kinoshka-<version>.msi`: the in-app updaters match
and compare versions from those names. GitHub shows a SHA-256 digest for each
uploaded asset; compare it with the local `Get-FileHash` output from the release
script. The PC updater downloads the MSI, verifies SHA-256, launches
`msiexec /passive`, and exits.

## Legacy fallback manifest (rare)

`tools/publish_update.py` and `scripts/publish_update.py` remain only for
maintaining the old fallback `updates.json` on the legacy server or for other
legacy needs. Do not use them as the main release flow, and do not expect a
GitHub Release to update the server manifest automatically.

For reference, the legacy server workflow is:

```powershell
python tools/publish_update.py --channel beta `
  --apk app/build/outputs/apk/release/app-release.apk `
  --version 1.1.10-beta.3 `
  --changelog C:\Users\HalfDay\Desktop\Contact\kinoshka-v1.1.10-beta.3-changelog.txt
```

Use `--channel stable` for a stable release; the other channel is preserved. For
the PC build, build the MSI with the desired in-app version (MSI metadata stays
numeric) and publish it to the legacy desktop channel:

```powershell
.\gradlew.bat :desktopApp:packageMsi "-Pkino.desktop.version=1.1.10-beta.1"
python tools/publish_update.py `
  --msi desktopApp/build/compose/binaries/main/msi/Kinoshka-1.1.10.msi `
  --desktop-channel beta `
  --desktop-version 1.1.10-beta.1 `
  --desktop-changelog C:\Users\HalfDay\Desktop\Contact\kinoshka-v1.1.10-beta.1-desktop-changelog.txt
```

Android and desktop entries can be published in one legacy call by passing both
`--apk` and `--msi`. The legacy manifest URL is configurable at build time with
`UPDATE_SERVER_URL` in `local.properties` or the Gradle property of the same name;
`UPDATE_SERVER_FALLBACK_URL` overrides the secondary fallback URL.

## Android TV smoke test

Without a physical TV, use the 1080p x86_64 TV AVD:

```powershell
.\tools\test-tv.ps1 -Abi x86_64 -Port 5556
```

The script boots `KinoTV64` headless (if needed), builds the x86_64 debug/test
APKs with Rust `libkino_core.so`, installs them, and runs all instrumentation
tests. Cast/PiP tests are skipped on Android TV; `TvPlatformTest` verifies the
leanback launcher and TV manifest.

Create the AVD once:

```powershell
avdmanager create avd -n KinoTV64 `
  -k "system-images;android-36;android-tv;x86_64" -d tv_1080p
```

Use `-Abi x86` with `Television_4K` for the 32-bit image. `-NoBuild` reuses the
existing APKs; `-ShowWindow` shows the emulator window.

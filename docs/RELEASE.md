# Release checklist

## 1. Bump versions

- `app/build.gradle.kts`: `versionCode` +1, `versionName` (for example `1.1.11-beta.14`).
- `desktopApp/build.gradle.kts`: `kino.desktop.version` and `packageVersion` (MSI).

## 2. Verify

```powershell
.\scripts\verify.ps1
```

This runs Android + desktop unit tests and assembles the debug APK. The GitHub
workflow `.github/workflows/unit-tests.yml` runs the Android unit tests without a
Rust toolchain.

## 3. Build and stage

```powershell
# Uses the versions currently in the Gradle files:
.\scripts\release.ps1 -SkipTests

# Explicit notes file:
.\scripts\release.ps1 -SkipTests -NotesPath .\release-notes.md
```

Artifacts and `updates.json` are written to `dist/<version>/`. The script prints
SHA-256 for the APK and MSI. It is a dry run unless `-Publish` is passed.
An external Gradle init script is not required: the scripts look for artifacts in
both `.tmp-build` and the standard Gradle `build` directories, choosing the newest file.

## 4. Publish

```powershell
$env:KINO_UPDATE_HOST = "root@example-host"
$env:KINO_UPDATE_KEY  = "$HOME\.ssh\kinoshka_ed25519"
$env:KINO_UPDATE_DIR  = "/var/www/kinoshka-updates/kinoshka"
.\scripts\release.ps1 -SkipTests -SkipBuild -NotesPath .\release-notes.md -Publish
```

The remote directory must already serve `updates.json` and the artifact files.
The script uploads APK, MSI and the manifest; it does not touch the stable
channel (`manifest["stable"]` stays as-is).

## 5. Post-check

```powershell
curl.exe -sL "https://kinoshka.tw1.su/kinoshka/updates.json" -o updates-live.json
python -c "import json; m=json.load(open('updates-live.json',encoding='utf-8')); print(m['beta']['versionName'], m['beta']['sha256'])"
```

Install the release APK on a phone and smoke-test:
- splash pivot into the K crosshair,
- vertical feed pinch hide/restore,
- horizontal theater open/tap/double-tap/long-press,
- quality, episodes, favorite voiceovers,
- back to feed on the last watched title.

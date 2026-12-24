# Release checklist

GitHub Releases are the primary distribution channel for Kinoshka installers
(`kinoshka-v<version>.apk` for Android and `Kinoshka-<version>.msi` for Windows).
The old update server manifest is a legacy fallback only and is not touched by
the release script.

## 1. Bump versions

- `app/build.gradle.kts`: `versionCode` +1, `versionName` (for example `1.1.11-beta.14`).
- `desktopApp/build.gradle.kts`: `kino.desktop.version` and `packageVersion` (MSI metadata, numeric).

`scripts/release.ps1` also passes `-Pkino.desktop.version=<versionName>` to the
`:desktopApp:packageMsi` build, so the in-app desktop version always matches the
release version even if `kino.desktop.version` in the Gradle file was not updated.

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

The script builds the release APK and (with `-Pkino.desktop.version=<versionName>`)
the MSI, unless `-SkipBuild` is passed. It stages the artifacts and release notes
in `dist/<version>/`:

- `dist/<version>/kinoshka-v<version>.apk`
- `dist/<version>/Kinoshka-<version>.msi`
- `dist/<version>/release-notes.md` (created as a stub if no `-NotesPath` is given)

It prints SHA-256 hashes for the APK and MSI and is a dry run unless `-Publish`
is passed. An external Gradle init script is not required: the script looks for
artifacts in both `.tmp-build` and the standard Gradle `build` directories,
choosing the newest file.

## 4. Publish to GitHub Releases

One-time setup: install the [GitHub CLI](https://cli.github.com/) and sign in with
an account that has write access to the repository:

```powershell
gh auth login
gh auth status
```

Stage first, then publish (or run tests/build and publish in one step):

```powershell
# Publish already staged artifacts (notes file optional if release-notes.md exists):
.\scripts\release.ps1 -SkipTests -SkipBuild -Publish

# Or run tests + build + publish:
.\scripts\release.ps1 -Publish

# With explicit notes:
.\scripts\release.ps1 -SkipTests -SkipBuild -NotesPath .\release-notes.md -Publish
```

What `-Publish` does:

- Creates a non-draft GitHub Release in `HalfDayka/Kinoshka` (override with the
  `KINO_GITHUB_REPO` environment variable).
- Uses `versionName` as both tag and release title, targeting the current
  `git rev-parse HEAD`.
- Uploads the APK and MSI from `dist/<version>/` as release assets and uses the
  supplied notes file (or the `release-notes.md` stub).
- Marks the release as a prerelease when `versionName` contains `-alpha`, `-beta`
  or `-rc`; stable versions are published as normal releases (the app's
  `/releases/latest` check ignores prereleases).
- Fails with a clear error if `gh` is missing, not authenticated, or
  `gh release create` fails. No `KINO_UPDATE_*` variables and no `scp` are needed.

The legacy update server manifest (`https://kinoshka.tw1.su/kinoshka/updates.json`,
with `https://norden.tw1.su/kinoshka/updates.json` as mirror) remains only as a
fallback for clients when GitHub is unreachable. `release.ps1` no longer downloads
or updates that manifest. For the rare legacy manifest update, see `tools/README.md`.

## 5. Post-check

```powershell
gh release view <version> --repo HalfDayka/Kinoshka --json tagName,isPrerelease,isDraft,assets
```

Confirm that the release is public, has the expected prerelease flag, and contains
`kinoshka-v<version>.apk` and `Kinoshka-<version>.msi`. GitHub shows the SHA-256
digest for each asset; compare it with the hashes printed by `release.ps1`.

Install the release APK on a phone and the MSI on Windows, then smoke-test:
- splash pivot into the K crosshair,
- vertical feed pinch hide/restore,
- horizontal theater open/tap/double-tap/long-press,
- quality, episodes, favorite voiceovers,
- back to feed on the last watched title,
- in-app update check shows the new version.

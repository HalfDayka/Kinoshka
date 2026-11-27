# Publishing Kinoshka updates

The app checks `https://kinoshka.tw1.su/kinoshka/updates.json` first, falls back to
`https://norden.tw1.su/kinoshka/updates.json`, and only then to GitHub. The manifest holds
`stable` and `beta` entries for Android plus `desktop` and `desktopBeta` for the PC build;
APK/MSI/page URLs are relative, so the same manifest works through either domain.

## One-time setup

- The deploy SSH key is `~/.ssh/kinoshka_ed25519` (public key is already in
  `/root/.ssh/authorized_keys` on `147.45.158.181`).
- Nginx serves `/var/www/kinoshka-updates/kinoshka/` at
  `https://norden.tw1.su/kinoshka/`.

## Publish a build

```powershell
python tools/publish_update.py --channel beta `
  --apk app/build/outputs/apk/release/app-release.apk `
  --version 1.1.10-beta.3 `
  --changelog C:\Users\HalfDay\Desktop\Contact\kinoshka-v1.1.10-beta.3-changelog.txt
```

Use `--channel stable` for a stable release. The other channel is preserved; the script
uploads the APK, computes SHA-256, and rewrites `updates.json` atomically over SFTP.

## Publish a PC build

Build the MSI with the desired in-app version (MSI metadata stays numeric):

```powershell
.\gradlew.bat :desktopApp:packageMsi "-Pkino.desktop.version=1.1.10-beta.1"
```

Then publish it to the beta or stable desktop channel:

```powershell
python tools/publish_update.py `
  --msi desktopApp/build/compose/binaries/main/msi/Kinoshka-1.1.10.msi `
  --desktop-channel beta `
  --desktop-version 1.1.10-beta.1 `
  --desktop-changelog C:\Users\HalfDay\Desktop\Contact\kinoshka-v1.1.10-beta.1-desktop-changelog.txt
```

The PC updater downloads the MSI, verifies SHA-256, launches `msiexec /passive`, and exits.
Betas are served from `desktopBeta`; stable builds use `desktop`. Android and desktop
entries can also be published in one call by passing both `--apk` and `--msi`.

The manifest URL is also configurable at build time with `UPDATE_SERVER_URL` in
`local.properties` or the Gradle property of the same name.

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

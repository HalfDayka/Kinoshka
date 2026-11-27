# MPVox engine in Kinoshka

Kinoshka now uses the shared Kotlin bridge from MPVox:

- `app.mpvox:mpv-engine:0.1.0` (classes-only AAR, `mavenLocal()`):
  `AndroidRustCore` (mpv JNI), `KinoMpvLib`, `RustMpvSession`.
- Kinoshka keeps its **own full** `libkino_core.so` built from `rust/`. It
  contains both symbol families:
  - `Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpv*` (engine),
  - `Java_hd_kinoshka_app_data_source_KinoSourceNative_native*` (resolvers).
- Resolver provider registration moved from `AndroidRustCore.install()` to
  `KinoSourceNative.install()`; `KinoApplication.onCreate()` calls it.
- `KinoMpvLib.kt` / `RustMpvSession.kt` were removed from the app and now come
  from the engine AAR.
- MPVox also publishes `app.mpvox:player-api:0.1.1` (`PlaybackHooks`,
  `PlaybackOption`) and `app.mpvox:player-ui:0.1.1` (`PlaybackOptionsRow`,
  `ResumePlaybackOverlay`).
- `hd.kinoshka.app.player.KinoPlaybackHooks` maps anime qualities,
  translations, seasons and episodes onto the shared rows. `PlayerActivity`
  installs it via `PlaybackHooksProvider.current`; the old
  AnimeQuality/Translation/Series dropdowns were replaced by
  `PlaybackOptionsRow`.

## Publishing engine changes

From `D:\Works\MPVox`:

```powershell
.\gradlew.bat :mpv-engine:publishToMavenLocal
```

Then rebuild Kinoshka. Bump the version in `mpv-engine/build.gradle.kts` when
the API changes.

## Rollback

A pre-integration copy is at `C:\Temp\opencode\kino-before-engine`:
`AndroidRustCore.kt`, `app-player/` (`KinoMpvLib`, `RustMpvSession`),
`rust-src/jni_bridge.rs`, and the Gradle/ProGuard files.

# MPVox engine in Kinoshka

Kinoshka now uses the shared Kotlin bridge from MPVox:

- `app.mpvox:mpv-engine:0.1.1` (classes-only AAR, `mavenLocal()`):
  `AndroidRustCore` (mpv JNI), `KinoMpvLib`, `RustMpvSession`.
- Kinoshka keeps its **own full** `libkino_core.so` built from `rust/`. It
  contains both symbol families:
  - `Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeMpv*` (engine),
  - `Java_hd_kinoshka_app_data_source_KinoSourceNative_native*` (resolvers).
- Resolver provider registration moved from `AndroidRustCore.install()` to
  `KinoSourceNative.install()`; `KinoApplication.onCreate()` calls it.
- `KinoMpvLib.kt` / `RustMpvSession.kt` were removed from the app and now come
  from the engine AAR.
- MPVox also publishes `app.mpvox:player-api:0.1.6` (`PlaybackHooks`,
  `PlaybackOption`, `onOptionsMenuOpen`), `app.mpvox:player-ui:0.1.21`
  (`PlayerControls`, landscape/portrait bars, seekbar, sliders,
  `PlaybackOptionsRow`, `ResumePlaybackOverlay`, `SharedPlayerActivity`,
  `BasePlayerViewModel`, all player preferences and shared theme enums) and
  `app.mpvox:player-core:0.6.5` (`MpvOptionSetup`, `MPVView`/`RustMpvView`,
  `MPVPipHelper`, `TrackSelector`, `PlayerEnums`, shared `Anime4KManager`,
  its shader assets, `CorePlayerActivity`, `BaseMediaPlaybackService`,
  `CoreMediaPlaybackServiceHost`, `CorePlayerViewModel`, shared intent/HTTP/subtitle helpers and
  `player_layout.xml`).
- Kinoshka uses the shared `PlayerControls` and the shared option row.
  `KinoPlayerControls` supplies the original Kino rows: season/episode and
  voiceover top-left, quality bottom-right before PiP. The player is Rust-only:
  no backend switch, saved `legacy` is ignored, AAR only auto-fallbacks when the
  Rust probe fails. Player settings are named "Настройки плеера"; stream loading
  uses the expressive Material3 `LoadingIndicator`.
  `KinoPlayerControls` is a thin adapter now: it only supplies skip-intro,
  next-episode overlays, skip ranges and the sheet/panel slots. Episode
  prev/next goes through `PlayerViewModel.hasPrevious/playPrevious` and
  `hasNext/playNext`, so the shared centre buttons work for anime too.
  Both `PlayerActivity` classes build on `CorePlayerActivity`, then the shared
  `SharedPlayerActivity`/`BasePlayerActivity` (back/key handling, playlist
  navigation, intent/file names, finish/result, window/insets, audio focus,
  noisy receiver, PiP hooks). `CorePlayerActivity` owns controls host, MPV
  lifecycle, config/font sync and window/system UI. `KinoMediaPlaybackService`
  and `MpvoxMediaPlaybackService` extend `BaseMediaPlaybackService`
  (MediaSession, notification, foreground cycle and MPV observers); Kinoshka
  only adds its notification icon/Activity and flushes `UserStateStore` on task
  removal. Both `PlayerViewModel` classes extend `CorePlayerViewModel`;
  Kinoshka's app class keeps anime episode/quality/translation state. MPVox uses
  `MpvoxPlaybackStateStore`; both apps use the shared
  `CoreMediaPlaybackServiceHost`. App classes keep source resolution, resume
  persistence, overlays and preference-backed window setup.
- `hd.kinoshka.app.player.KinoPlaybackHooks` maps anime qualities,
  translations, seasons and episodes onto the shared rows. It preserves the old
  semantics: quality labels come from ladder keys with `Auto` first, episodes
  use composite `season*100000+episode` numbers, translations are filtered by
  the current episode, and an open menu pauses the auto-hide timer.
  `PlayerActivity` installs it via `PlaybackHooksProvider.current`; the old
  AnimeQuality/Translation/Series dropdowns were removed.
- Movie playback uses the same PENDING handoff as desktop. The movie picker still
  owns season/episode/dub/source selection, but the final tap no longer extracts
  the stream inline: it stores the picker resolver in `PendingMovieRequestStore`
  and opens `PlayerActivity` immediately in `PENDING_MOVIE`. The player resolves
  the exact chosen row under its loading overlay. Retries use a fresh
  `MovieNativeLauncher` race instead of replaying a captured direct-CDN token.
  Verified live: `PENDING_MOVIE resolve done` + `file-loaded` for the movie
  "Волк с Уолл-стрит" and for "Триггер" S1E1 with the picked voiceover.
- Hardware decoding defaults to direct `mediacodec` (zero-copy GPU interop)
  instead of `mediacodec-copy`: copy-back spent ~26% of native samples in
  `memmove` and added a full-frame buffer. Settings → Decoder now has
  «Копировать кадры (совместимость)» to restore copy-back for damaged HLS
  segments. Measured on the phone release: 1080p24 69.8% → 55.6% process CPU,
  1080p60 104.3% → 88.7%; live 720p AniLiberty HLS 64.4%.
- x86 TV check: `Auto · 720p`, `Dub 1` / `Kodik · Озвучка`,
  `S1E2 · The Beginning`; the menu stays open past the control timeout.

## Automatic sync with MPVox

`settings.gradle.kts` includes `../MPVox` as a composite build when that checkout
exists. Gradle substitutes `app.mpvox:mpv-engine`, `player-api`, `player-ui` and
`player-core` with `:mpv-engine`, `:player-api`, `:player-ui` and `:player-core`
from MPVox, so changing the player in MPVox is picked up by the next Kinoshka
build without a manual publish.
If the checkout is absent, the declared `mavenLocal()` artifacts are used, then
the GitHub Packages copies (see below) when credentials are present.
For a reproducible release, pass `-Pkino.useMpvoxCheckout=false` to use the
published artifacts instead of the current working tree.

## Publishing engine changes

Day-to-day work needs no publish step: the composite build compiles the MPVox
modules from source. Published artifacts are for builds without the `MPVox`
checkout (`-Pkino.useMpvoxCheckout=false`, CI, other machines).

### GitHub Packages (shared)

MPVox publishes `app.mpvox:mpv-engine`, `player-api`, `player-ui` and
`player-core` to `https://maven.pkg.github.com/HalfDayka/MPVox`:

- on a `player-v*` tag push, and
- on demand via Actions → **Publish player modules** → *Run workflow*.

The workflow (`.github/workflows/publish-player.yml`) runs `./gradlew publish`
on JDK 21 with the Android SDK and the repository-scoped `GITHUB_TOKEN`
(`packages: write`). Ordinary pushes never publish. Each module's version is
the one in its own `build.gradle.kts`, so bump the modules that changed, tag the
commit, then update the versions in `app/build.gradle.kts`. GitHub Packages
rejects republishing an existing version, so the manual workflow has a `module` input (`all` or a single module) for partial releases. A single module can be published without touching the others.

To resolve the published artifacts instead of the checkout:

```powershell
$env:GITHUB_ACTOR = "<github-user>"
$env:GITHUB_TOKEN = "<token with read:packages>"
.\gradlew.bat :app:compileDebugKotlin "-Pkino.useMpvoxCheckout=false"
```

`settings.gradle.kts` registers that repository only when
`GITHUB_ACTOR`/`GITHUB_TOKEN` (or `MAVEN_USER`/`MAVEN_TOKEN`) are set, after
`mavenLocal()`, `google()` and `mavenCentral()`, and scoped to `app.mpvox`
artifacts. Without credentials nothing changes: the composite checkout or
mavenLocal is used.

### Local (mavenLocal)

From `D:\Works\MPVox`:

```powershell
.\gradlew.bat :mpv-engine:publishToMavenLocal
.\gradlew.bat :player-api:publishToMavenLocal :player-ui:publishToMavenLocal :player-core:publishToMavenLocal
```

Then rebuild Kinoshka. Bump the version in the MPVox module build files when
the API changes, and update the dependencies in `app/build.gradle.kts`.

## Rollback

A pre-integration copy is at `C:\Temp\opencode\kino-before-engine`:
`AndroidRustCore.kt`, `app-player/` (`KinoMpvLib`, `RustMpvSession`),
`rust-src/jni_bridge.rs`, and the Gradle/ProGuard files.



## Cast extraction

Chromecast lifecycle lives in `KinoCastController` (session start/end, relay
registration, remote-control intent). `PlayerActivity` passes a lazy state snapshot
(intent, movie-series context, active stream, title). PENDING_MOVIE resolve/retry now lives in `KinoPendingMovieController`.
Quality ladder helpers and QOM quality switching live in `KinoQualityController`;
source ladders, headers, lazy-link resolution, QOM voiceover loading and
cross-source fallback live in `KinoSourceController`. Anime extras, catalog wiring and episode/voiceover/quality callbacks live in
`KinoAnimeController`; movie-series extras, episode/voiceover/quality UI and the
series stream helpers (`seriesTranslationsFor`, `pickDirectSeriesStream`,
`applyMovieSeriesStream`) live in `KinoSeriesController`.

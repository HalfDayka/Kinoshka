# Player and feed architecture

## Feed

- **One ExoPlayer per stream URL** lives in `FeedPlayerPool`. The vertical card and
  the horizontal theater share the same instance, so opening the player does not
  re-download the video. The pool keeps a few neighbours warm and evicts idle
  players after 20 seconds.
- **`FeedTheaterState`** is the small app-level session for the theater:
  `open`, `startId`, `landscape`, `returnToFeed`. It survives the window
  re-creation caused by the landscape orientation; the theater itself is rendered
  at the root of `KinoApp`, not inside the feed section.
- **`FeedChromeState`** hides the bottom navigation pill when the vertical feed is
  pinch-zoomed and its card chrome is hidden.
- **`FeedDubOrder`** is a pure function that picks the user's favorite dubs
  (per-title favorite, then global usage, then a short fallback list). Keep the
  rules there, not in the UI.
- **`PlayerGestureRules`** contains the pure gesture decisions (edge double-tap
  seek, pinch chrome thresholds) and is unit-tested.

## Player UI

- `PlayerDesign` in `hd.kinoshka.app.ui.player` owns the shared visual tokens:
  control size, icon size, surface alpha, title font and bottom-sheet shape.
- `KinoPlayerControlButton`, `KinoPlayerOptionRow` and `KinoPlayerBottomSheet` are
  used by the feed theater. MPVEX's `ControlsButton` uses the same icon size and
  surface alpha, so the two players no longer drift visually.
- `KinoSpeedSheet` and `KinoAspectSheet` are shared sheet bodies: speed presets +
  slider and Fit/Crop/Stretch for the ExoPlayer `PlayerView`. MPVEX wrappers can
  reuse the same bodies while keeping their libmpv-specific pitch/zoom blocks.
- MPVEX-only panels (Anime4K, audio delay, video zoom/aspect, subtitles) remain in
  the MPVEX package because they are backed by libmpv and do not apply to the
  ExoPlayer-based feed theater.

## Cast

- `CastDiscovery` uses a wide discovery selector (Cast + remote-display) and the
  picker requests `NEARBY_WIFI_DEVICES` on Android 13+. Routes that only support
  mirroring are labelled and open the system Google Cast screen instead of
  attempting a default-receiver session.
- A real TV must be powered and on the same Wi-Fi network; the system Google Cast
  screen is the reference for whether the device is discoverable at that moment.

## Verification

Run `scripts/verify.ps1` from the repository root. It executes Android and desktop
unit tests and assembles the debug APK. Use `-SkipTests` or `-SkipBuild` for a
partial run.

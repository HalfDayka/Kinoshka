# kino-core: план развития

Обновлено после завершения переноса платформенного ядра (2026-11-12).
Статусы: ✅ сделано, 🟡 в работе/следующее, ⏳ позже.

## Сделано

- ✅ Rust-разбор turbo-конфигов Ddbb + бинарный C ABI; desktop JNA и Android JNI.
- ✅ Офлайн-индекс Shikimori в opaque handle; parity 600/600 названий.
- ✅ Release-APK проверен после R8: `.so` для arm64-v8a/armeabi-v7a, JNI-класс
  и native-методы не переименованы, logcat подтверждает загрузку ядра.
- ✅ На устройстве прямым harness проверены native turbo (window/entries/
  qualities) и Shiki (parse/match/free) из release `.so`; UI-прогон «Наруто»
  и «Матрица» прошёл, turbo через UI заблокирован недоступностью ddbb в сети.
- ✅ ПК-оболочка: кнопка fullscreen в TV-шапке, F11/Esc, сохранение
  размера/позиции окна, иконка и метаданные `Kinoshka.exe`; исправлен выход
  из fullscreen после maximized и сохранение maximized-геометрии.
- ✅ MSI-установщик собирается: `Kinoshka-1.1.10.msi`; метаданные MSI — ASCII
  из-за code page 1252 в WiX.
- ✅ Packaged-приложение проверено: bundled `kino_core.dll` загружается,
  окно восстанавливает геометрию, процесс завершается по закрытию.
- ✅ Сборка устойчива к отсутствию cargo/cargo-ndk/NDK: задачи пропускаются,
  Kotlin-фолбэк остаётся; `-Pkino.rust.require=true` для CI.
- ✅ `rustTest`, `rustClippy`, `rustClippyJni`, `rustCheck`, `rustDoctor`.
- ✅ **Жизненный цикл Shiki handle**: `AutoCloseable` у `ShikiOfflineIndex`,
  идемпотентный `close()`, lock вокруг native handle, закрытие при
  `onCleared`, тесты double-close/close-after-match/recreate; JNI close/recreate
  прошёл на Pixel 6 Pro.
- ✅ **Stream-proxy, первый инкремент**: Rust `tiny_http` + `ureq/rustls`,
  C ABI `kino_proxy_*`, JNI-символы, JNA desktop; rewrite HLS, Range/CORS,
  заголовки провайдера. Desktop HLS с headers идёт через loopback-прокси;
  mp4/EDL/без headers — direct. Rust 29+5 тестов, desktop 12 тестов прокси,
  arm64/armv7 cross-build, реальный TLS-smoke на mux HLS. Маршруты: короткие
  `/s/{id}` и для вложенных playlist-целей (подписанные URL длиннее лимита
  request-line), idle TTL 6 ч/cap 8192 в Rust, `kino_proxy_unregister`.
  Kill switch `KINO_STREAM_PROXY=0`.
- ✅ Desktop Alloha честно отключён без WebView: API-источник не участвует в
  гонке, iframe больше не уходит в mpv как 404. Android-путь не изменён.
- ✅ **kino-mpv, первый слой**: Rust динамически грузит libmpv (API 2.5),
  C ABI/JNA, commands/properties/events, observe
  time-pos/duration/pause/volume/mute/track-list. Rust-путь — default на
  desktop, Kotlin/JNA fallback; `libmpv` и `kino_core` упакованы в
  дистрибутив. Live smoke 4K (VideoHub), pause/seek, packaged-видео до EOF.
  Android пока остаётся на AAR.

## Ближайшее

1. 🟡 **Довести stream-proxy**: `forceHls` для extensionless HLS,
   SSRF-защита (allowlist/подпись `u`, private IP, redirect-хосты), потоковые
   большие тела, live-smoke на реальном HLS. TTL/cap/unregister уже сделаны.
2. ⏳ **HTML/JS-резолверы по одному**: Collaps, Alloha, VideoCDN, HDRezka.
   Для каждого — golden-вход, parity native/Kotlin, feature-flag.
3. ⏳ **Движок загрузок/офлайн-кэша**: очередь, пауза, докачка; заменить
   ПК-заглушку «Загрузки».
4. ✅ **Android Rust proxy**: `AndroidRustCore` ставит
   `StreamProxyNative.provider`, JNI `nativeProxy*`; instrumentation на
   Pixel 6 Pro проверил rewrite/Range/CORS/unregister. Плеер прокси пока не
   использует; Cast остаётся на `CastRelayServer`.
5. ✅ **mpvEx → Rust, desktop event-layer**: default Rust + libmpv в
   дистрибутиве; `property-change`/EOF/next episode/error-card подключены,
   polling остаётся JNA-fallback. 57 desktop-тестов.
6. ✅ **Android TV стенд**: debug-сборка `-Pkino.debugAbi=x86` (Rust core +
   mpv-AAR x86) запущена на AVD `Television_4K`; проверены TV-шапка, карточка,
   серия/озвучка/источник и реальное воспроизведение Kodik HLS. Release
   остаётся ARM-only.
7. ✅ **Android Rust libmpv primitives**: AAR `libmpv.so` грузится из Rust по
   `dlopen`, JavaVM биндится, Surface отдаётся в `wid`; на TV x86 Rust
   проиграл локальный MP4. 8 JNI-тестов (turbo/Shiki/proxy/mpv/Surface).
8. 🟡 **mpvEx → Rust, продолжение**: desktop-паритет почти закрыт —
   аудио/субтитры, главы, A-B loop, sleep timer готовы. Остался Android
   PlayerActivity на Rust (Surface lifecycle, audio, mediacodec, PiP/фон);
   UI остаётся Compose, отдельный ПК-плеер не делаем.

## Позже

- x86_64 ABI для Android-эмулятора.
- Браузерная версия: вынести платформенно-нейтральное ядро в WASM
  (`wasm-bindgen`/`wasm32-unknown-unknown`), UI оставить Compose Web/отдельным
  фронтендом; решать после стабилизации C ABI.
- Замеры памяти Shiki на слабом Android; бинарный формат запроса вместо JSON.
- Полная замена UI на Rust (egui/Tauri) — отдельное решение, не в этом цикле.

## Правила

- Сначала замер, потом порт; FFI не должен съедать выигрыш.
- Новый native-путь = Kotlin-фолбэк + parity-тест.
- C ABI маленький, panic не пересекает FFI, handle освобождается.
- Один инкремент — один проверяемый сценарий; без big-bang.


## Android Rust player: текущий статус

- Готово: `KinoMpvLib` facade, `RustMpvSession`, `RustMpvView`, переключение
  AAR/Rust через intent extra/SharedPreferences; **release и debug — Rust по
  умолчанию**, AAR остаётся аварийным fallback через настройки.
- Готово: `command`/property/node/observe JNI, `track-list` и `chapter-list`
  как `MPVNode`; аудио `audiotrack`, `mediacodec-copy`, HLS/TLS, UI-контролы.
- Проверено на реальном Pixel 9 Pro: release APK после R8, публичный HLS
  1080p через loopback-прокси, HOME/resume, PiP (Surface 576×324), локальный
  MP4, SRT; 51 Android instrumentation на Pixel 6 Pro, Rust lib-тесты.
- Дальше: ARM TV (физического нет), стресс Surface lifecycle на ТВ-приставках,
  удаление Kotlin-дублей после стабилизации флагов.

- Live UI smoke: реальный Alloha HLS («Айда!», серия 1) на TV x86 через
  Rust-ядро; thumbnail для уведомления теперь снимается через
  `screenshot-to-file` + BitmapFactory. Surface detach/attach покрыт тестом.

- Настройки → «Плеер»: переключатель Rust-ядра с сохранением выбора;
  release и debug стартуют на Rust, AAR выбирается только вручную.

- Внешние SRT-субтитры через Rust: `sub-add` → `track-list` → `sid` →
  `sub-text` покрыто instrumentation-тестом.

## План завершения миграции (аудит 2026-11-12)

Цель: Rust владеет движком (резолвинг, playback, proxy, downloads), Kotlin —
оболочкой (Compose/UI, Android lifecycle/WebView/SAF, Cast/MediaSession/PiP,
prefs/DI). Не переносим UI, WebView/Rhino и persistent user state.

1. Чистое ядро: `quality.rs` (готово), `hls.rs` (в работе), `title.rs`
   (полный TitleMatching — в работе), merge/rank `SourceParse`.
2. Первый вертикальный срез источника: VideoCDN (JSON+regex, без WebView),
   затем Collaps/Voidboost, HDRezka, Alloha (каталог), VideoHub.
3. Аниме/кастомные источники: Kodik первым (чистые ROT/base64/HLS-функции),
   затем Shikimori/AniStar/Anixart/Smarthard/Stremio/Custom/Rutracker.
4. Загрузки: Rust HLS parse/variant pick/AES-128-CBC/resume; Android-очередь
   и foreground service остаются glue.
5. Финиш: Rust proxy hardening, Android player default Rust, Android player
   через Rust proxy, удаление дублирующих Kotlin-парсеров под флагами.

Гейты: per-provider golden + desktop-JNA parity + Android-JNI smoke; live
smoke отдельно; откат `KINO_RUST_DISABLE` / `KINO_RUST_SOURCES` /
`KINO_PLAYER_CORE=legacy`.

## Source migration: сделано

- ✅ VideoCDN: native quality-list/files/folder-key, Kotlin fallback.
- ✅ Alloha: native catalog/iframe/normalize, Kotlin fallback.
- ✅ VideoHub: native playlist/video/lazy parsers, Kotlin fallback.
- ✅ Collaps/Voidboost: native makePlayer/EDL/embed/decode/quality chunks.
- ✅ HDRezka: native search cards, title page (postId/translators/seasons/
  episodes), Voidboost ladder, Anubis parse/SHA-256 PoW/pass URL. 31 Rust
  tests, desktop-JNA и Android-JNI parity, Kotlin fallback.
- ✅ Kodik: native candidate parsing (URLs/material_data/seasons/episodes/kind),
  normalizeTitle/imdb, IMDb-first identity filter и ranking. 36 Rust tests,
  desktop-JNA и Android-JNI parity, Kotlin fallback.
- ✅ Stremio: native manifest capabilities, meta videos, stream filtering/
  ranking/headers. 35 Rust tests, desktop-JNA и Android-JNI parity.
- ✅ AniStar: native player playlist (`files`/`files_mp4`, qualities, legacy
  `?360=` URLs) и torrent-блок статьи. 28 Rust tests, JNI parity.
- ✅ Smarthard: native records/grouping и Java-hash translation ids. 28 Rust
  tests, desktop-JNA parity.
- ✅ ShikimoriVideo: native cvh playlist, row helpers, master variants с
  Java-hash translation ids. 25 Rust tests, desktop-JNA parity.
- ✅ Anixart: native dubbers/sources/updates/episodes/target и union рядов.
  34 Rust tests, desktop-JNA и Android-JNI parity.
- ✅ Rutracker: native tracker rows/username/login detection/entity cleanup.
  37 Rust tests, desktop-JNA и Android-JNI parity.
- ✅ Anime core: AniLiberty episodes/skips + Kodik tokens/ROT-base64 URLs/
  m3u8 links/episodes. 35 Rust tests, desktop-JNA и Android-JNI parity.
- ✅ Downloads: native HLS variant pick, segment/Range/key/map/IV planner,
  local VOD playlist и AES-128-CBC/PKCS7. 59 Rust tests; Kotlin-очередь,
  HTTP и файлы остаются glue.
- ✅ SourceParse: native cross-source merge, translation attribution,
  source rank, HLS master ladders и turbo `file` ladders. 40 Rust tests.
- ✅ Generic embed: native turbo/Collaps разбор произвольных custom/ddbb
  embed-страниц, построение SourceParse/tracks/ladders. 36 Rust tests.
  569 Rust lib-тестов всего; desktop-JNA и Android-JNI parity.
- ✅ Pure core: HLS parser, quality ladder, full TitleMatching.

## Платформенная проверка (2026-11-12)

- ✅ Android TV (x86 и x86_64 AVD, 1080p): 53 instrumentation tests; Cast/PiP
  скрыты и не инициализируются на TV (PiP/Cast-тесты skip), TvPlatformTest
  проверяет leanback/отсутствие обязательного touchscreen; D-pad/focus,
  карточки, детали, выбор озвучки; реальный VideoHub → Rust-плеер → 1080p;
  HLS через Rust-proxy. Повторяемый прогон: `tools/test-tv.ps1`.
- ✅ Телефонный release на Pixel 9 Pro после TV-правок: HLS 1080p, Cast/PiP
  остаются доступны только на телефоне.
- ✅ Windows packaged: `createDistributable`, встроенная `kino_core.dll`
  грузится из jar (не dev-путь); внешний mpv-режим (`wid=0`) проверен
  smoke-тестом.
- 🟡 macOS/Linux: добавлен внешний mpv-окно fallback; нужен реальный прогон
  и затем `mpv_render_context` вместо HWND/NSView/X11.
- ✅ CI-матрица: Rust core + `:desktopApp:test` на Windows/macOS/Linux.

## Миграция ядра завершена (2026-11-12)

Rust владеет движком: разбор источников, playback через libmpv, stream-proxy,
download-планировщик и merge/rank каталога. Kotlin остаётся оболочкой:
Compose/UI, Android lifecycle/WebView/SAF, Cast/MediaSession/PiP, prefs/DI,
HTTP-транспорт и foreground download queue.

Гейты: 569 Rust lib + 7 mpv + 5 proxy, 316 app unit, 131 desktop, 53 Android
instrumentation на Pixel 6 Pro и 53 на Android TV; release APK проверен
на Pixel 9 Pro — HLS 1080p через Rust-proxy, HOME/resume, PiP, SRT.

Осознанно оставлено в Kotlin: WebView/JS-плагины (Rhino), сетевые клиенты и
кэши источников, Android-очередь загрузок, Kotlin-фолбэки всех парсеров под
флагами `KINO_RUST_DISABLE` / `KINO_RUST_SOURCES` / `KINO_PLAYER_CORE=legacy`.
Физического ARM TV нет; ТВ-специфика проверяется на реальных телефонах.

# kino-mpv: перенос playback-ядра mpvEx в Rust

Цель: одно playback-ядро mpvEx для desktop и Android, без переписывания
Compose-UI и без «нового плеера для ПК». Rust владеет libmpv-хендлом,
командами, свойствами и событиями; Kotlin/Compose остаётся UI и платформенным
glue (Surface/HWND, PiP, Cast, уведомления, жесты).

Статус:
- ✅ Rust-ядро `kino-mpv`: dynamic libmpv, API 2.5, commands/properties/events,
  observe `time-pos/duration/pause/volume/mute/track-list`.
- ✅ Desktop JNA-адаптер; live 4K VideoHub, pause/seek проверены.
- ✅ Rust-путь — default на desktop (`KINO_PLAYER_CORE=kotlin` — аварийный
  откат). `kino_core` извлекается из classpath, `libmpv-2.dll` лежит в
  `app/resources` дистрибутива; packaged-плеер проигрывает видео без env.
- ✅ Event-driven UI: `property-change` (time-pos/duration/pause/volume/mute),
  EOF/next episode, error-card; polling остаётся JNA-fallback.
- ✅ Аудио/субтитры desktop: `track-list`, `aid`/`sid`, меню дорожек и «Выкл»;
  проверено на MKV с 2 audio + 2 sub.
- ✅ Главы desktop: `chapter-list`/`chapter`, меню перехода; проверено на MKV
  с 3 главами.
- ✅ A-B loop и sleep timer desktop: `ab-loop-a/b`, таймер 15/30/60/90 мин,
  countdown и авто-пауза; live-проверено.
- ✅ Android Rust libmpv primitives: `libmpv.so` из AAR загружается через
  `dlopen`, JavaVM биндится, Surface передаётся в `wid`; на TV x86 Rust
  проиграл локальный MP4 (`vo-configured=yes`, `time-pos` растёт).
- ⏳ Android PlayerActivity на Rust: заменить AAR-обвязку на Rust-сессию
  (Surface lifecycle, audio, mediacodec, PiP/фон), сохранив UI.

## Границы

Rust-ядро (первый инкремент):
- создать/инициализировать/уничтожить mpv handle;
- `load`, pause, seek, speed, volume, mute, headers, stop;
- читать position/duration/properties;
- отдавать owned-события (`file-loaded`, `end-file`, `pause`, `seek`,
  `playback-restart`, `shutdown`, `log-message`);
- динамически грузить `libmpv-2.dll` / `libmpv.so.2` / `libmpv.dylib`
  через `libloading` (не тащить импорт-библиотеку в `kino_core.dll`).

НЕ входит:
- переписывание Compose-экранов/контролов/жестов;
- замена Android AAR `mpv-android-lib` в первом инкременте (там Surface/JNI/
  mediacodec/audio glue; сначала desktop parity);
- render API в Skiko;
- PiP/Cast/MediaSession/уведомления — остаются Kotlin.

## C ABI (spike)

```c
uint32_t kino_mpv_api_version(void);           // 0, если libmpv не найден
void*    kino_mpv_create(void);
int32_t  kino_mpv_set_option_string(void* h, const char* name, const char* value);
int32_t  kino_mpv_set_option_i64(void* h, const char* name, int64_t value);
int32_t  kino_mpv_initialize(void* h);
void     kino_mpv_destroy(void* h);

int32_t  kino_mpv_command(void* h, uint32_t argc, const char* const* argv);
int32_t  kino_mpv_set_property_string(void* h, const char* name, const char* value);
char*    kino_mpv_get_property_string(void* h, const char* name); // free: kino_string_free
int32_t  kino_mpv_get_property_double(void* h, const char* name, double* out);

int32_t  kino_mpv_observe_property(void* h, uint64_t userdata, const char* name, int32_t format);
int32_t  kino_mpv_unobserve_property(void* h, uint64_t userdata);

// timeout_ms < 0 — бесконечно; null — timeout/ошибка.
char*    kino_mpv_wait_event_json(void* h, int32_t timeout_ms);
void     kino_string_free(char* p);
```

`wait_event_json` копирует событие в owned JSON **до** следующего
`mpv_wait_event`; указатели libmpv не покидают вызов. Один waiter на handle
сериализуется мьютексом. Kotlin вызывает его из `Dispatchers.IO`.

Примеры:

```json
{"id":8,"name":"file-loaded","replyUserdata":1}
{"id":7,"name":"end-file","reason":0,"error":0,"replyUserdata":1}
{"id":22,"name":"pause","replyUserdata":1}
{"id":22,"name":"property-change","property":"time-pos","value":12.5}
{"id":0,"name":"none"}
```

## Desktop

- `MpvNative`/`MpvPlayer` сохраняют публичный API; внутри — JNA к `kino-mpv`.
- Windows: `wid`-видео в отдельном AWT-окне (`VideoBehindSurface`, Win32
  z-order). Это проверенный путь.
- macOS/Linux: временный fallback — mpv открывает собственное окно (`wid=0`),
  управление остаётся в Compose. Долгосрочно нужен `mpv_render_context` +
  общая GPU-текстура, чтобы убрать платформенные HWND/NSView/X11-хаки.
- Feature flag: `KINO_PLAYER_CORE=rust|kotlin` (default `rust`);
  `-Dkino.desktop.externalVideo=true` принудительно включает внешнее окно.
- При отсутствии `libmpv`/символов — Kotlin JNA fallback, без исключений.
- CI: `.github/workflows/ci.yml` гоняет Rust core и `:desktopApp:test` на
  Windows/macOS/Linux.

## Android

- Rust-путь реализован и является default: `KinoMpvLib` → `RustMpvSession` →
  `RustMpvView` (Surface + JNI), старый AAR выбирается только явно.

## Критерии первого spike

- [x] Rust динамически грузит `mpv/libmpv-2.dll`, api version 2.5.
- [x] create → options (`wid`, `vo`, `hwdec`, `keep-open`, `idle`) → initialize.
- [x] command/property/get работают; строки UTF-8, без утечек.
- [x] `wait_event_json` отдаёт `file-loaded`/`end-file`/`property-change`;
  JSON owned.
- [x] 20 циклов create/destroy без падений и утечек handle.
- [x] Kotlin JNA-тест: version/create/set/get/destroy, fallback при отсутствии.
- [x] Текущий desktop `PlayerScreen` не сломан; Rust-путь default, Kotlin fallback.


## Android production path (2026-11-12)

- `KinoMpvLib` — единый фасад для Android: UI-код продолжает вызывать
  `MPVLib.*`, но в режиме `RUST` вызовы уходят в `RustMpvSession`, в режиме
  `LEGACY` — в прежний mpv-AAR.
- `MPVView` теперь контейнер: внутри либо `LegacyMPVView` (AAR), либо
  `RustMpvView` (Rust + SurfaceView). Выбор — `kino_player_core=rust|legacy`
  в intent extra или `kino_player` SharedPreferences (`player_core`).
  Release и debug по умолчанию идут через Rust; AAR — аварийный fallback,
  проверенный на реальных ARM-устройствах (Pixel 9 Pro / Pixel 6 Pro).
- Rust JNI получил `command`, `get_property_double`, `get_property_node_json`,
  `observe_property`/`unobserve_property`; `track-list`/`chapter-list`
  приходят как JSON и конвертируются в `MPVNode` для Compose.
- Live-проверено на TV x86: локальный MP4 (h264 + mp3), HLS 1080p
  (`test-streams.mux.dev`), `AO: [audiotrack]`, `hwdec=mediacodec-copy`,
  `vo-configured=yes`, UI-контролы/seekbar, release APK после R8.
- PiP проверен на реальном Pixel 9 Pro (Surface 576×324, видео в окне),
  `grabThumbnail` работает, HOME/resume восстанавливает позицию. Физического
  ARM TV нет — ТВ-специфика проверяется на телефонах/планшетах.

- Реальный источник Alloha (сериал «Айда!», серия 1) открыт через обычный TV UI:
  Rust-ядро получило HLS, `file-loaded` (854x480, AAC), видео и звук идут,
  `grabThumbnail` вернул 854x480 JPEG для медиа-уведомления.
- Surface rebind проверен отдельным instrumentation-тестом: detach старого
  Surface и attach нового с `vo=null -> vo=gpu` восстанавливает
  `vo-configured=yes` и рост `time-pos`.

- В Settings → «Плеер» есть переключатель «Rust-ядро плеера»; release и debug
  по умолчанию используют Rust. Выбор сохраняется в `kino_player.player_core`
  и применяется к следующему запуску PlayerActivity.

- Внешние субтитры в Rust-режиме проверены: `sub-add` добавляет SRT,
  `track-list` отдаёт `type=sub`, `sid` выбирается, `sub-text` возвращает
  текст; это покрыто instrumentation-тестом.

## Source parsers moved to Rust (2026-11-12)

- `sources/alloha.rs` -> C ABI `kino_alloha_*` -> JNI/JNA -> `AllohaNative`;
  Kotlin `AllohaApi.parseCatalog` native-first with the old parser as fallback.
- `sources/videocdn.rs` -> `kino_videocdn_*` -> `VideocdnNative`;
  `WebmasterStreamSources` native-first for files/quality list/folder key.
- `sources/videohub.rs` -> `kino_videohub_*` -> `VideoHubNative`;
  playlist/video parsing native-first, network/cache stay Kotlin.
- Shared pure core: `hls.rs` (master/media, keys, byterange, live),
  `quality.rs` (rank/cap/badge), full `title.rs` TitleMatching.
- Stream-proxy hardened: SSRF/private-IP/DNS-rebinding, manual redirects with
  credential stripping, streaming large bodies, Range/HEAD, 1 MiB header cap.
  Android `PlayerActivity` now routes HLS with headers through the Rust loopback
  proxy; release starts on Rust by default, AAR remains opt-out/fallback.

# kino-core (Rust)

Платформенно-нейтральное нативное ядро Kinoshka: разбор источников,
HLS/download-планировщик, loopback stream-proxy и Rust-обвязка libmpv.
Один и тот же код собран для desktop (JNA) и Android (JNI).

## Зачем

- Один implementation для Android/desktop вместо копий парсера.
- Меньше аллокаций и GC-давления на JVM в горячем пути резолва потока.
- C ABI крошечный: библиотеку можно подключить из JNI, JNA, UniFFI или
  другого языка, не таща за собой Kotlin-рантайм.

Kotlin-реализация в `DdbbStreamResolver` **не удалена**: это полный фолбэк.
Если нативная библиотека не собрана/не загрузилась, приложение работает как
раньше. Пустой/недоступный ответ Rust тоже проверяется Kotlin-путём — баг
нативного парсера не должен молча «съедать» источник.

## Замеры

`cd rust && cargo run --release --example bench` — внутренняя скорость парсера.
`.\gradlew.bat :desktopApp:test --tests "*RustCoreBenchmarkTest*" --info` —
сравнение полного пути (FFI + бинарная передача) с Kotlin-фолбэком.

На машине разработки (Windows x64, JDK 21, release):

| Записей в turbo-конфиге | Rust + JNA | Kotlin | Отношение |
|---|---|---|---|
| 400 | ~4.8–5.1 мс | ~16.5–17.1 мс | ~3.2–3.6x |
| 4000 | ~54–56 мс | ~81–84 мс | ~1.45–1.56x |

Основной выигрыш — на типичном размере embed (фильм/несколько озвучек).
На очень больших конфигах доля растёт у обоих, но Rust всё равно быстрее.
JSON-вариант C ABI оставлен для отладки/других клиентов, JVM использует
бинарный формат без JSON-энкодинга. Цифры машинозависимы; ориентир — не
абсолютные миллисекунды, а порядок и стабильность отношения.

Отдельный крупный выигрыш — офлайн-индекс Shikimori: Rust разбирает 4.3 МБ
JSON и держит карты в opaque handle, Kotlin только передаёт запрос и получает
до 3 id. На Pixel 6 Pro (arm64, JNI): **~0.9 с против ~10.1 с** у Kotlin;
на desktop (JNA): ~0.5 с против ~0.8 с. Parity-тест на реальном индексе
(`ShikiIndexBenchmarkTest`) сравнивает выдачу native/Kotlin на наборе
русских и английских названий.

## Что уже подключено

Обе платформы выставляют провайдеры в Kotlin-мостах:

- desktop — `DesktopRustCore` через JNA;
- Android — `AndroidRustCore` через JNI (`libkino_core.so` в APK).

Подключённые провайдеры: turbo-конфиги Ddbb, Shikimori offline index,
stream-proxy, VideoCDN, Alloha, VideoHub, Collaps/Voidboost, HDRezka, Kodik,
Stremio, AniStar, Smarthard, ShikimoriVideo, Anixart, Rutracker, anime-core
(AniLiberty/Kodik), SourceParse merge/rank, generic embed (turbo/Collaps) и
HLS-download planner (variant/segments/AES-128-CBC).

Ключевые экспорты:

- `kino_turbo_window`, `kino_turbo_entries[_bin]`, `kino_turbo_qualities[_bin]`;
- `kino_shiki_index_create` / `_match` / `_free` — офлайн-индекс Shikimori;
- `kino_proxy_start` / `_base_url` / `_register` / `_unregister` / `_stop` —
  loopback HLS-прокси: заголовки провайдера, rewrite плейлистов, Range/CORS,
  короткие `/s/{id}`-маршруты для длинных signed URL, idle TTL 6 ч и cap 8192;
  подробности в [`PROXY.md`](PROXY.md);
- `kino_hdrezka_*`, `kino_kodik_*`, `kino_stremio_*`, `kino_anistar_*`,
  `kino_smarthard_*`, `kino_shikimori_*`, `kino_anixart_*`, `kino_rutracker_*`,
  `kino_anime_*`, `kino_source_parse_*`, `kino_generic_embed_*` — чистые
  парсеры/merge источников;
- `kino_download_*` — выбор HLS-варианта, сегменты/Range/ключи, локальный
  плейлист и AES-128-CBC/PKCS7;
- `Java_hd_kinoshka_app_data_source_AndroidRustCore_*` — JNI-обёртки Android
  поверх тех же функций.

Android-загрузчик вызывается из `KinoApplication.onCreate()` до первых
резолвов. Если `.so` нет в APK — провайдеры не ставятся, работают
Kotlin-фолбэки. Release и debug по умолчанию используют Rust-плеер и
Rust-прокси; AAR/legacy остаются аварийным переключателем.

## Сборка

```powershell
# Тесты и бенчмарк (без Gradle)
cd rust
cargo test --release
cargo run --release --example bench

# Обычный запуск desktop: Gradle сам вызовет cargo
cd ..
.\gradlew.bat :desktopApp:run

# Собрать только нативную библиотеку desktop
.\gradlew.bat :desktopApp:cargoBuild

# Android: cargo-ndk + .so в APK, затем обычная сборка
.\gradlew.bat :app:cargoNdkBuild
.\gradlew.bat :app:assembleDebug
```

Gradle кладёт desktop-артефакт в `desktopApp/build/rust-target/release/` и
копирует в `desktopApp/build/resources/main/native/<os>-<arch>/` (внутри jar).
Android-артефакты (`arm64-v8a`, `armeabi-v7a`) — в
`app/build/generated/rustJniLibs/` и дальше в APK.

Для Android нужны `cargo-ndk` и Rust-таргеты:

```powershell
cargo install cargo-ndk
rustup target add aarch64-linux-android armv7-linux-androideabi
```

`ANDROID_NDK_HOME` Gradle выставляет сам (берёт NDK из `local.properties`
sdk.dir). JNI-путь проверяется инструментальным тестом:

```powershell
.\gradlew.bat :app:assembleDebugAndroidTest
adb -s <device> install -r app\build\outputs\apk\debug\app-debug.apk
adb -s <device> install -r app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
adb -s <device> shell am instrument -w `
  -e class hd.kinoshka.app.AndroidRustCoreTest `
  hd.kinoshka.app.test/androidx.test.runner.AndroidJUnitRunner
```

Прокси-зависимости (`tiny_http`, `ureq` + `rustls`/`ring`) собираются
cargo-ndk для arm64-v8a и armeabi-v7a; TLS-корни встроены (`webpki-roots`),
системный OpenSSL не нужен.

Если `cargo`, `cargo-ndk` или NDK не найдены, Gradle **не падает**: задача
сборки ядра пропускается с предупреждением, приложение собирается на
Kotlin-фолбэке. Для CI, где native-путь обязателен:

```powershell
.\gradlew.bat :app:assembleRelease "-Pkino.rust.require=true"
```

Отключение:

- собрать без Rust: `-Pkino.rust.skip=true` (для desktop и Android);
- desktop с Kotlin-фолбэком: `KINO_RUST_DISABLE=1` или
  `-Dkino.rust.disable=true`;
- указать конкретную desktop-библиотеку: `KINO_CORE_LIB=D:\path\to\kino_core.dll`
  или `-Dkino.core.lib=...`.

## CI и диагностика

```powershell
.\gradlew.bat rustDoctor      # cargo, cargo-ndk, targets, NDK
.\gradlew.bat rustTest        # cargo test --release
.\gradlew.bat rustClippy      # clippy без JNI
.\gradlew.bat rustClippyJni   # clippy с feature jni
.\gradlew.bat rustCheck       # всё вместе
```

`rustDoctor` не требует сборки приложения и печатает пути инструментов.
Release-APK после R8 проверяется отдельно: `apkanalyzer dex packages` должен
показывать `AndroidRustCore` и `native*`-методы без переименования, а logcat —
`KinoRustCore: Rust core подключён`. Пошаговые чек-листы лежат в
[`../playbooks/`](../playbooks/).

## Stream proxy (desktop)

Первый инкремент включён для desktop: HLS `.m3u8` с непустыми заголовками
идёт через loopback-прокси; mp4/`edl://`/`file://`/потоки без заголовков —
напрямую. Прокси подставляет Referer/User-Agent, переписывает вложенные URI,
поддерживает Range/CORS. Kill switch:

```powershell
$env:KINO_STREAM_PROXY = "0"   # или -Dkino.streamProxy=0
```

Тесты: `desktopApp/src/test/.../StreamProxyIntegrationTest.kt` (JNA + локальный
upstream) и `StreamProxyFallbackTest.kt` (нет native, kill switch, кэш/close).
Проверка реального TLS/redirect/rewrite:

```powershell
cd rust
cargo run --release --example proxy_smoke
# или свой URL:
$env:KINO_PROXY_SMOKE_URL = "https://provider.example/master.m3u8"
cargo run --release --example proxy_smoke
```

Android JNI-символы уже в `.so`, но `AndroidRustCore` пока не ставит провайдер:
mpv на Android сам передаёт заголовки, выигрыш не доказан. Cast пока остаётся
на `CastRelayServer` (LAN + ladder + resume — другой контракт).

## Правила расширения

- Держать C ABI стабильным и маленьким; сложные структуры — JSON или
  примитивы, без JNI-объектов в публичной границе.
- Любая новая функция обязана иметь Kotlin-фолбэк до включения на Android.
- Вход/выход — UTF-8; JNA/JNI конвертируют Kotlin String автоматически.
- Панику не выпускать наружу: FFI-обёртки ловят `catch_unwind` и возвращают
  null (см. `lib.rs`).
- Новые hot paths-кандидаты: HTML/JS-экстракция остальных резолверов,
  локальный stream-proxy, загрузки/офлайн-кэш.

Текущий план и статусы — в [`ROADMAP.md`](ROADMAP.md); пошаговые сценарии —
в [`../playbooks/`](../playbooks/).


## Android playback

Android-сборка `libkino_core.so` содержит `jni,mpv`: Rust умеет загрузить
`libmpv.so` из mpv-AAR, создать handle, привязать JavaVM/Surface и играть
локальные MP4 и HLS. Production-путь включается через `KinoMpvLib`
(`kino_player_core=rust` / `kino_player.player_core`), при отключении остаётся
прежний mpv-AAR.

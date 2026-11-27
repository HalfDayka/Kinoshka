# Киношка

Фильмы, сериалы и аниме в одном приложении: каталог, библиотека, подробности о тайтлах и удобный просмотр.

<p align="center">Telegram-канал: <a href="https://t.me/Kinoshka_HalfDay">t.me/Kinoshka_HalfDay</a> — новые версии и обсуждение</p>

## Каталог

**Фильмы:** обсуждаемое, «Сейчас смотрят», топ-250, подборки по жанрам. Поиск, фильтры, случайный выбор и карточки с годом и рейтингом.

<p align="center"><img src="screenshots/02-home-films.jpg" width="270" /></p>

**Аниме:** новости, календарь выхода эпизодов с обратным отсчётом, онгоинги и подборки по жанрам.

<p align="center"><img src="screenshots/01-home-anime.jpg" width="270" /></p>

**Быстрый выбор:** листайте рекомендации и сразу переходите к просмотру.

<p align="center"><img src="screenshots/04-discovery.jpg" width="270" /></p>

## Карточка тайтла

Всё важное в одном месте: рейтинг, год, жанры, описание, кадры, трейлер, сезоны и эпизоды, персонажи и похожее.

<p align="center"><img src="screenshots/06-details-serial.jpg" width="270" /> <img src="screenshots/07-details-anime.jpg" width="270" /></p>

Для онгоингов видно, сколько эпизодов уже вышло и когда выйдет следующий.

## Библиотека

Ведите личную коллекцию: статусы «Смотрю», «В планах», «Просмотрено» и другие, прогресс по эпизодам, история просмотра.

Бейджи вроде «+3 эп.» подскажут, что вышли новые серии.

<p align="center"><img src="screenshots/03-library.jpg" width="270" /></p>

## Просмотр

Плеер с выбором серии, озвучки и качества вплоть до 1080p. Для сериалов и аниме легко переключаться между эпизодами прямо во время просмотра.

<p align="center"><img src="screenshots/08-player.jpg" width="800" /></p>

## Ещё

- **Загрузки** — скачанные серии и активные загрузки
- **Профиль** — аватарка и статистика активности
- **Настройки** — системная, светлая, тёмная и AMOLED-тема, фильтры, резервная копия библиотеки (импорт/экспорт)

<p align="center"><img src="screenshots/05-more.jpg" width="270" /></p>

## Установка

1. Откройте раздел **Releases** в этом репозитории.
2. Скачайте последний `app-release.apk`.
3. Установите на Android-устройство.

Требования: Android 8.0+ и подключение к интернету.

## ПК-версия

```powershell
.\gradlew.bat :desktopApp:run
```

Интерфейс — общий Android TV-дизайн (`HomeScreenTv`): та же шапка, drawer,
ряды и экран профиля, что на телевизоре. В шапке есть кнопка fullscreen;
`F11`/`Esc` работают с клавиатуры. Размер и позиция окна сохраняются между
запусками в `%USERPROFILE%\.kino-desktop\window.properties` (окно за пределами
подключённых мониторов автоматически центрируется).

Плеер — libmpv; на ПК playback-ядро mpvEx работает через Rust (`kino-mpv`):
libmpv загружается динамически, команды/свойства/события идут через C ABI/JNA,
Kotlin/JNA-путь остаётся аварийным фолбэком (`KINO_PLAYER_CORE=kotlin`).
libmpv и `kino_core` входят в дистрибутив/MSI. На ПК HLS-потоки с заголовками
провайдера идут через локальный Rust-прокси (Referer/UA, rewrite сегментов,
Range/CORS); отключается `KINO_STREAM_PROXY=0`. Android-сборка также собирает
`libkino_core.so` (arm64-v8a/armeabi-v7a), но Android-плеер пока использует
проверенный mpv-AAR — его перенос на Rust-ядро отдельный этап. Если Rust-тулчейна нет,
сборка не падает: соответствующие задачи пропускаются с предупреждением.
Для CI есть `:rustTest`, `:rustClippy`, `:rustClippyJni`, `:rustCheck` и
`:rustDoctor`.

Упакованная ПК-версия:

```powershell
.\gradlew.bat :desktopApp:createDistributable
.\gradlew.bat :desktopApp:packageMsi
# exe: desktopApp/build/compose/binaries/main/app/Kinoshka/Kinoshka.exe
# msi: desktopApp/build/compose/binaries/main/msi/Kinoshka-1.1.10.msi
```

Иконка, версия, вендор и установщик MSI настраиваются в
`desktopApp/build.gradle.kts`. Метаданные MSI — ASCII: WiX пишет их в базу с
code page 1252, кириллица в `description` даёт `LGHT0311`. Подробности и
чек-листы — в [`rust/README.md`](rust/README.md) и [`playbooks/`](playbooks/).

## Проверка и архитектура

```powershell
# Android + desktop unit-тесты и debug APK
.\scripts\verify.ps1
```

Архитектура ленты, общего пула ExoPlayer, жестов, любимых озвучек и каста —
[`docs/PLAYER.md`](docs/PLAYER.md). Для CI добавлен workflow
`.github/workflows/unit-tests.yml` (unit-тесты без Rust-тулчейна).

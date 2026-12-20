# Общие тестовые фикстуры (Kotlin + Rust)

Каталог `test-fixtures/` — единое хранилище синтетических тестовых данных,
которое читают и JVM-тесты (`:app`, `:desktopApp`), и интеграционные тесты
Rust-ядра (`rust/tests/`).

## Структура

```
test-fixtures/
├── README.md
├── manifests/                          # HLS/DASH/JSON-манифесты общего назначения
│   ├── master_basic.m3u8               # HLS master: 720p + 1080p
│   ├── master_multi_audio.m3u8         # #EXT-X-MEDIA: несколько аудиодорожек
│   ├── master_multi_audio_subtitles.m3u8 # аудио + субтитры (SUBTITLES=)
│   └── master_invalid.m3u8             # заведомо битый плейлист (без #EXTM3U)
└── sources/
    └── <SOURCE_ID>/                    # фикстуры конкретного источника (напр. kodik, hdrezka)
        └── ...                         # JSON-ответы, HTML, плейлисты, списки серий
```

`<SOURCE_ID>` — короткое имя резолвера/источника в нижнем регистре
(`kodik`, `hdrezka`, `anilibria`, …). Внутри — произвольная структура файлов;
главное, чтобы пути были стабильными и на них ссылались тесты.

## Правила безопасности

- Только синтетические или обезличенные данные. Никаких реальных токенов,
  cookies, заголовков авторизации (`Authorization`, `Cookie`, `Bearer ...`),
  паролей, ключей API, приватных URL и реальных медиафайлов (видео/аудио/картинок).
- Все URL и хосты — только на зарезервированных доменах `*.invalid`
  (например, `https://cdn.fixture.invalid/hls/...`). Домен `.invalid`
  зарезервирован RFC 2606 и гарантированно не разрешается, поэтому фикстура
  не может случайно сходить в реальную сеть или раскрыть чужой хост.
  Это правило проверяется smoke-тестом по всем файлам `manifests/` и `sources/`.
- Для 18+ источников — без реальных названий, постеров, изображений и ссылок
  на существующий контент; используйте нейтральные заглушки (`Fixture Title 1`).
- Не кладите в фикстуры реальные ответы API «как есть»: вычищайте
  идентификаторы, имена, почты, IP и любые персональные данные.
- Не храните в фикстурах крупные бинарные файлы; для тестов достаточно
  манифестов/плейлистов и коротких текстовых заглушек.

## Как добавить фикстуру

1. Создайте каталог `test-fixtures/sources/<SOURCE_ID>/` (или положите общий
   манифест в `test-fixtures/manifests/`).
2. Сохраните очищенный ответ/плейлист в UTF-8. Имя файла должно отражать
   сценарий: `search_movie.json`, `player_720p.m3u8`, `episodes_page.html`.
3. Убедитесь, что все URL/хосты используют `*.invalid`. При необходимости
   замените реальные значения на синтетические заглушки.
4. Добавьте тест, который читает фикстуру через загрузчик (см. ниже) и
   проверяет поведение резолвера/парсера.

### Правило «фикс источника = регрессионный тест»

Каждое исправление бага конкретного источника сопровождается фикстурой в
`test-fixtures/sources/<SOURCE_ID>/` и тестом, воспроизводящим исходную
проблему на этой фикстуре. Фикс без регрессионного теста не считается
завершённым.

## Как читают тесты

### Kotlin (JVM unit-тесты)

Gradle прокидывает путь к каталогу в system property `kino.fixtures`
(см. `app/build.gradle.kts` и `desktopApp/build.gradle.kts`). Если свойство
не задано (например, тест запущен из IDE), загрузчик ищет `test-fixtures`
вверх от `user.dir`.

- `:app`: `hd.kinoshka.app.data.source.SourceFixtureLoader`
- `:desktopApp`: `hd.kinoshka.desktop.SourceFixtureLoader`

```kotlin
val manifest = SourceFixtureLoader.text("manifests/master_basic.m3u8")
val json = SourceFixtureLoader.text("sources/kodik/search_movie.json")
val exists = SourceFixtureLoader.exists("sources/kodik/search_movie.json")
val files = SourceFixtureLoader.list("manifests") // пути относительно test-fixtures
SourceFixtureLoader.path("manifests/master_basic.m3u8") // java.io.File
```

### Rust (`rust/tests/*.rs`)

Хелперы лежат в `rust/tests/fixtures.rs`; корень вычисляется от
`CARGO_MANIFEST_DIR` (`rust/../test-fixtures`), поэтому тесты не зависят от
текущей рабочей директории и feature-флагов:

```rust
#[path = "fixtures.rs"]
mod fixtures;

let manifest = fixtures::read_fixture("manifests/master_basic.m3u8");
let root = fixtures::fixtures_root();
let exists = fixtures::fixture_exists("sources/kodik/search_movie.json");
```

Запуск: `cargo test --test fixtures` (или `cargo test`) в каталоге `rust`.

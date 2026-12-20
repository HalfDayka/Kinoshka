# Диагностика источников и воспроизведения

Руководство мейнтейнера по тому, что появилось в 1.2.1-beta.31: контракты стадий/ошибок, отчёты о попытках воспроизведения, SourceHealth v2, debug-мост и общие фикстуры.
Код контрактов — `SourceContracts.kt`, отчётов — `PlaybackAttempt*.kt` (пакет `hd.kinoshka.app.data.diagnostics`).

## 1. Стадии и ошибки источников

`SourceStage` (порядок `ordinal` важен — по нему считается resolve-время): `ENDPOINT → SEARCH → TITLE_MATCH → TRANSLATIONS → EPISODES → STREAM_RESOLVE → MANIFEST → MEDIA_DATA → PLAYER_OPEN → FIRST_FRAME`.
`SourceStageStatus`: `PASSED`, `FAILED`, `SKIPPED`, `INCONCLUSIVE` (недостаточно данных или проверочный тайтл не найден).

`SourceFailure` несёт только `sourceId`, `stage`, `code`, `httpStatus?`, `retryAfterMs?` — без URL, query, заголовков и тел ответов.
`SourceStageResult` (`SourceContracts.kt`): `durationMs >= 0`; `FAILED` обязан нести `failure`, `PASSED`/`SKIPPED` — не должны; `INCONCLUSIVE` может нести `failure` (например, `TITLE_NOT_FOUND`); `failure.stage == stage`. Сборка — через `passed/failed/skipped/inconclusive`.

`SourceErrorCode`: `NETWORK_UNAVAILABLE`, `DNS_FAILURE`, `CONNECTION_TIMEOUT`, `READ_TIMEOUT`, `HTTP_RATE_LIMIT`, `HTTP_SERVER_ERROR`, `REGION_RESTRICTED`, `AUTH_REQUIRED`, `ACCESS_DENIED`, `TITLE_NOT_FOUND`, `TRANSLATION_NOT_FOUND`, `EPISODE_NOT_FOUND`, `RESPONSE_FORMAT_CHANGED`, `PARSE_FAILED`, `STREAM_UNAVAILABLE`, `STREAM_EXPIRED`, `INVALID_MANIFEST`, `UNSUPPORTED_FORMAT`, `PLAYER_OPEN_FAILED`, `UNKNOWN`.

`SourceErrorClassifier`:
- `CancellationException` — не ошибка источника: `fromThrowable` пробрасывает её (даже при `explicitCode`), отмена корутины не пишется как `FAILED`.
- `fromHttp`: 401 → `AUTH_REQUIRED`, 403 → `ACCESS_DENIED` (403 сам по себе не означает `REGION_RESTRICTED` — регион задаётся только явным кодом), 429 → `HTTP_RATE_LIMIT` + разбор `Retry-After` (секунды и HTTP-дата), 5xx → `HTTP_SERVER_ERROR`, прочие (включая 404) → `UNKNOWN` с сохранённым `httpStatus`.
- 404 ≠ смерть домена: это может быть отсутствие тайтла или эндпоинта; здоровье решают остальные стадии и явные коды.
- `fromThrowable` идёт по цепочке `cause`; явный код приоритетнее эвристик: `UnknownHostException` → `DNS_FAILURE`, `SocketTimeoutException` → `READ_TIMEOUT`/`CONNECTION_TIMEOUT`, `ConnectException`/`NoRouteToHostException`/`IOException` → `NETWORK_UNAVAILABLE`, `JSONException`/`JsonParseException` → `PARSE_FAILED`.

## 2. Отчёты о попытках воспроизведения

`PlaybackAttemptReport`: `attemptId`, `startedAtMs`, `totalDurationMs`, `sourceId`, `implementation` (`Rust`/`Kotlin`/`Custom`), `engine` (`MPV`), `appVersion`, `platform`, `stages`, `outcome` (`FIRST_FRAME`/`FAILED`/`CANCELLED`), `failure` (обязателен для `FAILED`, запрещён для остальных), `fallbackAttempted`/`fallbackFromSourceId`, `adult`.
`PlaybackAttemptStore` — кольцевой буфер на **100** попыток (`recent(limit)` — новые первыми, `last()`, `stats()` по снимку). `PlaybackAttemptStats`:
- `successRate = FIRST_FRAME / (FIRST_FRAME + FAILED)`; `CANCELLED` в знаменатель не входит, при пустом знаменателе `0.0`;
- resolve-время — сумма `durationMs` стадий с `ordinal < PLAYER_OPEN`; `firstFrameP50/P95` — по `totalDurationMs` только `FIRST_FRAME`;
- перцентили nearest-rank; `failuresBySourceStageCode` группирует сбои `FAILED` по `(sourceId, stage, code)` (для `adult` ключ источника — `ADULT`).

`PlaybackAttemptRuntime` — мост picker → player (`KinoApplication` вызывает `configure(appVersion, platform)`).
Пикер/резолвер делает `start(...)`, кладёт `STREAM_RESOLVE` и `handoff(session)` (in-process, один pending-слот, TTL 30 с). `PlayerActivity` в `onCreate`/`onNewIntent` забирает `consumeHandoff` и вызывает `setActive`; `FILE_LOADED` добавляет `PLAYER_OPEN` + `FIRST_FRAME` и `finishActive(FIRST_FRAME)`; ошибка показа — `FAILED` с `PLAYER_OPEN/PLAYER_OPEN_FAILED`; уход/отмена — `CANCELLED`; новая активная попытка закрывает незавершённую как `CANCELLED`. Cross-source fallback в `KinoSourceController` помечает `markFallback`.

Инструментированы: кино-пикер (`MoviePlaybackSelectionScreen` и Android-экран), аниме-пикер (`AnimePlaybackSelectionSheet`/`AnimePlaybackSelectionScreen`), переключение серий/озвучек в плеере (`KinoAnimeController`, `KinoSeriesController`), picker-handoff `PENDING_MOVIE` (`KinoPendingMovieController`, только ветка `resolveSelection`), 18+ в `DetailsScreen` (встроенные и свои источники).
Осознанно не покрыты (отчёт не выдумывается): локальные/скачанные файлы, классический `PENDING_MOVIE` через `MovieNativeLauncher` (нет одного `sourceId`), Cast (`CastRemoteActivity`), desktop-приложение.

## 3. Приватность

В отчёт не попадают URL, query, токены, заголовки, названия тайтлов и озвучек.
`PlaybackAttemptFormatter` очищает свободные строки (`safeText`: URL → `<url>`, `?…` → `?<redacted>`, обрезка до 96 символов), а при `adult = true` маскирует `sourceId`/`fallbackFromSourceId` как `18+` в тексте и JSON; в статистике такие сбои идут под ключом `ADULT`. `SourceHealthEvaluator` вычищает URL и `token*` из сообщений.
Метрики локальные: буфер живёт в памяти процесса и никуда не отправляется автоматически; в отчёт `AppDiagnostics` он попадает только при ручной отправке.

## 4. SourceHealth v2

`SourceHealth.kt` (`SourceHealthStatus`, `SourceHealth`), `SourceHealthEvaluator.kt` (чистый вывод статуса/сообщения), `SourceHealthChecker.kt` (сетевые пробы).
Статусы: `HEALTHY`, `DEGRADED` (оба дают `ok = true` — совместимость с legacy `ok`), `UNAVAILABLE`, `REGION_RESTRICTED`, `AUTH_REQUIRED`, `INCOMPATIBLE`, `UNKNOWN`, `DISABLED`. `UNKNOWN`/`INCONCLUSIVE` — не поломка: пропавший проверочный тайтл или валидная пустая выдача не красят источник. HTTP 200 с пустым или изменившимся ответом не может дать `HEALTHY`.

Уровни: **L0** — `ENDPOINT`; **L1** — `SEARCH → TITLE_MATCH → TRANSLATIONS → EPISODES` через те же резолверы, что и воспроизведение; **L2** — `deep`: `STREAM_RESOLVE` и проверка потока/HLS-манифеста (или MP4 range). L2 — только вручную (`health --deep`, чип «Глубокая проверка»), не фоном. ALLOHA в deep честно пропускает поток (нужен WebView-харвест).
Пилоты: `ANIXART`, `KODIK`, `RUTUBE`, `ALLOHA`, `COLLAPS`, `ANILIBERTY`, `ANISTAR`, `HENTFLIX` (`HENTAI_HENTFLIX`). Остальные — legacy-проба (`ok` → `HEALTHY`, провал → `UNAVAILABLE`, один этап `ENDPOINT`).
Порядок `evaluate`: `AUTH_REQUIRED` → `REGION_RESTRICTED`; структурная несовместимость (`RESPONSE_FORMAT_CHANGED`/`INVALID_MANIFEST` на любом этапе, `PARSE_FAILED`/`UNSUPPORTED_FORMAT` на этапах каталога) → `INCOMPATIBLE`; провал `ENDPOINT`/`SEARCH` → `UNAVAILABLE`; поздний провал после пройденного раннего этапа → `DEGRADED`; только `INCONCLUSIVE`/`*_NOT_FOUND` → `UNKNOWN`; все применимые этапы `PASSED` → `HEALTHY`.

## 5. Debug bridge и CLI

`DebugBridge` поднимается только в debug-сборке (`BuildConfig.DEBUG`), порт 18765; в release его нет. Эндпоинты `/attempts?limit=`, `/last-attempt`, `/health` — **debug-only**.

```powershell
python tools/kino_debug.py attempts --limit 5
python tools/kino_debug.py last-attempt
python tools/kino_debug.py health
python tools/kino_debug.py health --deep
python tools/kino_debug.py health --source ANIXART
```

Отчёт из приложения: «Настройки → Помощь → Собрать отчёт о проблеме» (`AppDiagnostics`), раздел «Попытки воспроизведения» — последние 5 попыток и сводная статистика.

## 6. Тестовые фикстуры и команды

`test-fixtures/README.md`: структура (`manifests/`, `sources/<ID>/`, `parity/`), загрузчики и правила очистки. URL/хосты — только `*.invalid` (RFC 2606, это проверяет smoke-тест); никаких реальных токенов, cookies, 18+ контента и персональных данных. `test-fixtures/parity/` — golden для Kotlin↔Rust parity (`AllohaFixtureParityTest`, `SourceParseFixtureParityTest`).

```powershell
# Android unit (PowerShell: кавычки вокруг -P обязательны)
.\gradlew.bat :app:testDebugUnitTest "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --console=plain
```

В `rust/`: `cargo test --features jni,mpv --lib` и `cargo test --test fixtures`.

```powershell
.\gradlew.bat :desktopApp:test
```

Desktop parity требует собранного Rust core (JNA); без него тесты пропускаются через `assumeTrue` — в CI они не должны быть skipped. Локальный workaround при блокировке stale-ресурсов внешним процессом: `.\gradlew.bat :desktopApp:test -x :desktopApp:processResources`.

Правило: фикс источника = регрессионная фикстура и тест на неё (см. `docs/source-ownership.md` и `test-fixtures/README.md`).

## 7. β32: Resilience & Recovery

`SourceRegistry` — единый реестр описаний playback-источников (`SourceDescriptor`: категории, capabilities, implementation, tier, dependencyGroup, needsVpn, legacy); динамические custom-источники добавляются в рантайме. `SourceCircuitBreaker` — предохранитель на пару `(sourceId, scope)` (`CATALOG`, `SEARCH`, `STREAM`, `PLAYBACK`): `FAILURE_THRESHOLD = 3` подряд системных сбоя → `OPEN` с ступенчатым cooldown `2 → 5 → 15 мин` (дальше 15 мин); по истечении окна `HALF_OPEN` пропускает пробный запрос (успех → `CLOSED`, ошибка → снова `OPEN` со следующей ступенью). Не считаются поломкой источника (`isSystemic == false`): `TITLE_NOT_FOUND`, `TRANSLATION_NOT_FOUND`, `EPISODE_NOT_FOUND`, `REGION_RESTRICTED`, `STREAM_EXPIRED`, `PLAYER_OPEN_FAILED`, `UNSUPPORTED_FORMAT`, `UNKNOWN`. Открытая `PLAYBACK` не блокирует фолбэк, а `STREAM`/`CATALOG`/`SEARCH` — блокируют (`shouldSkipForPlayback`).

Debug-мост отдаёт `GET /circuits` (debug-only): JSON-массив снимков `SourceCircuitBreaker.snapshot()` с полями `sourceId`, `scope`, `state`, `consecutiveFailures`, `openedAtMs`, `openedUntilMs`, `cooldownMs`, `lastFailureCode` (null для `null`-значений), отсортированный по `sourceId`/`scope`; URL и токенов в нём нет. CLI: `python tools/kino_debug.py circuits`.

Смена сети: `NetworkChangeMonitor` (`app/.../data/net/NetworkChangeMonitor.kt`) регистрирует `registerDefaultNetworkCallback` в `KinoApplication.onCreate`; чистая `NetworkChangeGate` отсекает дубли `onAvailable`/`onCapabilitiesChanged` (стартовый callback для уже активной сети и смена только capabilities не считаются сменой). При реальной смене сети монитор вызывает `SourceCacheInvalidator.invalidateNetworkSensitiveCaches()` — сбрасывает `HostCooldown`, `SourceCircuitBreaker` и network-sensitive кэши резолверов (AnimeStreamResolver, ShikimoriVideoApi, DdbbStreamResolver, AllohaApi, HentaiStreamResolver, LinkppApi) — и только затем уведомляет слушателей на главном потоке.

В плеере (`PlayerActivity`) слушатель при возврате сети, если на экране висит карточка ошибки (`pendingResolveError != null`), резолв не идёт и с последнего авто-повтора прошло ≥ 12 с, пишет событие `network recovered → retry` и вызывает `PlayerViewModel.retryPendingResolve()` — ту же точку, что и кнопка «Повторить»: `onPendingRetry` для `PENDING_MOVIE` (свежий resolve) или `onStreamLoadRetry` для ошибки потока (сброс бюджета авто-ретраев + повтор `lastStreamLoadRetry`). Слушатель снимается в `onDestroy`.

## 8. β32/β33: Resilience, Coverage & Quality

### SourceRegistry

`SourceRegistry` (`shared/.../data/source/SourceRegistry.kt`) — единый реестр `SourceDescriptor`: дескрипторы всех **22** встроенных из `PlaybackSources.ALL`, legacy `VEOVEO` (tier D, `enabledByDefault = false`, `legacy = true`, без capabilities) и динамических custom-источников из `PlaybackSources.customSourceInfos` (tier D, `Custom`, группа `custom`; для id `CUSTOM`/`CUSTOM_*` без записи — обобщённый дескриптор). Поля: категории, `capabilities` (`SourceCapability`), `supportTier` A/B/C/D, `implementation` (`Kotlin`/`Rust`/`Custom`), `needsVpn`, `dependencyGroup`. Capabilities выводятся из категорий (у RUTUBE нет `SERIES`; custom без `CAST`; у legacy VEOVEO пустой набор) и точечно: `SUBTITLES` у KODIK/SHIKIMORI/SMARTHARD/HENTAI_HENTFLIX, `LIVE_HEALTH_CHECK` у 8 пилотов β31, `REQUIRES_AUTH` у HDREZKA. Группы: `webmaster` — VIDEOCDN/COLLAPS/VOIDBOOST; также `kodik`, `shikimori_video`, `anime_core`, `anixart`, `anistar`, `alloha`, `videohub`, `hdrezka`, `smarthard`, `self`, `adult`, `custom`. Tier синхронизированы с `docs/source-ownership.md` (в частности, VIDEOCDN — D). `SourceRegistry.implementationFor`/`isAdult` используются в `PlaybackAttemptRuntime` (поля `implementation`/`adult` отчёта и маскировка `18+`); `isAdult` также применяется в UI списка открытых предохранителей.

### SourceCircuitBreaker: обратная связь и сброс

Устройство предохранителя и `/circuits` описаны в §7 (scope `CATALOG`/`SEARCH`/`STREAM`/`PLAYBACK`, состояния `CLOSED`/`OPEN`/`HALF_OPEN`, 3 системные ошибки → `OPEN`, cooldown 2→5→15 мин, ошибка в `HALF_OPEN` сразу `OPEN` со следующей ступенью; не считаются поломкой `TITLE_NOT_FOUND`, `TRANSLATION_NOT_FOUND`, `EPISODE_NOT_FOUND`, `REGION_RESTRICTED`, `STREAM_EXPIRED`, `PLAYER_OPEN_FAILED`, `UNSUPPORTED_FORMAT`, `UNKNOWN`). Дополнительно:

- `PlaybackAttemptStore.record(report)` после записи в кольцевой буфер вызывает `SourceCircuitBreaker.recordAttempt(report)`: `FIRST_FRAME` → успех в `PLAYBACK`, `FAILED` → сбой в scope по стадии `failure`, `CANCELLED` игнорируется.
- Ручной выбор/retry источника в movie/anime picker сбрасывает его предохранитель (`SourceCircuitBreaker.reset`); «Повторить все»/кнопка в настройках — `resetAll()`; успешная health-проверка (`SourceHealthChecker`) сбрасывает предохранитель проверенного источника.

### SourceExecutionPolicy

`ResolutionBudget` по умолчанию: 12 с soft, 20 с hard, 3 источника, 1 сетевой retry, 2 параллельных источника. `MAX_AUTO_FALLBACK_ATTEMPTS = 2` (итого не более 3 источников), `MAX_AUTO_RETRIES = 1`. `shouldRetry` возвращает `true` только для временных сбоев (`NETWORK_UNAVAILABLE`, `DNS_FAILURE`, `CONNECTION_TIMEOUT`, `READ_TIMEOUT`, `HTTP_SERVER_ERROR`); `HTTP_RATE_LIMIT` и детерминированные коды не повторяются. `canAutoFallback(sourceId)` — источник известен реестру и `!SourceCircuitBreaker.shouldSkipForPlayback(id)` (открытые `STREAM`/`CATALOG`/`SEARCH` блокируют, открытая `PLAYBACK` — нет).

- Movie-picker (`MoviePlaybackSelectionScreen`): 1 retry на попытку (до 2 попыток с задержкой 700 мс и `forceAllohaRefresh` на повторе), затем same-episode fallback только по не-`OPEN` источникам и не более 2 альтернатив.
- QOM cross-source fallback (`KinoSourceController.tryAlternativeQomSource`) отсекает источники с открытым breaker и ограничен 2 кандидатами.
- Авто-fallback аниме не делается: смена озвучки без согласия пользователя недопустима.

### Сеть

`NetworkChangeMonitor`/`NetworkChangeGate` (`app/.../data/net/NetworkChangeMonitor.kt`): `NetworkChangeGate` отсекает дубли `onAvailable`/`onCapabilitiesChanged` (стартовый callback для активной сети и смена только capabilities не считаются сменой). При смене сети вызывается `SourceCacheInvalidator.invalidateNetworkSensitiveCaches()` — сбрасывает `HostCooldown`, `SourceCircuitBreaker` и сетевые кэши резолверов (AnimeStreamResolver, ShikimoriVideoApi, DdbbStreamResolver, AllohaApi, HentaiStreamResolver, LinkppApi); каталог/библиотека/история не чистятся. `PlayerActivity` при возврате сети автоматически повторяет загрузку, если показана ошибка (троттлинг 12 с, детали в §7). `ACCESS_NETWORK_STATE` уже объявлен в `AndroidManifest.xml`.

### UI

`SourceHealthSummary` (`SourceHealthSummary.kt`): `checked`/`enabled` и счётчики по `SourceHealthStatus`; строка «Проверено N из M · OK · частично · проблемы · неизвестно · отключено» (ненулевые «частично/проблемы/неизвестно/отключено»; `DEGRADED` в OK не входит; `unhealthy = unavailable + regionRestricted + authRequired + incompatible`). В `SourcesSettingsScreen`: строка открытых предохранителей (не-`CLOSED`, до 4 имён `ID (SCOPE)`, остальные `+N`; 18+ маскируется как `18+`) и кнопка «Сбросить предохранители» (`SourceCircuitBreaker.resetAll()` + `HostCooldown.reset()`).

### Custom / Stremio / JS (β33)

- `CustomSourceContract.kt`: `CUSTOM_SOURCE_CONTRACT_VERSION = 1`, `CustomSourceCompatibility`, `CustomSource.compatibility(manifestApi?)`, `JsSandbox.JsManifest.compatibility()`; для EMBED/STREMIO проверяется версия 1, для PLUGIN — `JsSandbox.JS_API_VERSION` (`kinoshkaApi` из `manifest()`). Несовместимая версия отклоняется с сообщением.
- `StremioAddonResolver.inspectManifest(raw): StremioManifestCheck` (`manifest?`, `errors`, `warnings`, `issues`, `supported`): проверяет `id`, `resources` (stream/meta), типы movie/series, `idPrefixes` с IMDb `tt`, наличие series meta. Терпимый `parseManifest` сохранён и в обоих путях (Kotlin и native) дополняет `StremioManifest.issues`.
- `JsPluginStore.saveCode`/`downloadCode`/`installDraft` и `JsPluginResolver.resolveOne`/`probeWithCode` повторно проверяют `manifest()`/`kinoshkaApi` перед сохранением и запуском; неподдерживаемая версия или битый manifest отклоняются. Контракт — `docs/js-plugins/README.md`.

### Покрытие фикстурами (β31/β33)

Офлайн-фикстуры и тесты в `app/src/test/.../data/source/`: пилоты β31 — `KodikFixtureTest`, `AniLibertyFixtureTest`, `AllohaFixtureTest`, `RutubeFixtureTest`, `CollapsFixtureTest`, `AnixartFixtureTest`, `AniStarFixtureTest`, `HentflixFixtureTest`; β33 — `ShikimoriFixtureTest`, `AniLibFixtureTest`, `SmarthardFixtureTest`, `VideoHubFixtureTest`, `HdrezkaFixtureTest`, `TurboFixtureTest`, `HentaiProvidersFixtureTest` (AllHentai/HentaiDream/HentaiZ/Hanime1/Oppai/BestHentai). `SourceFixtureSmokeTest` проверяет гигиену фикстур. В `test-fixtures/` 151 файл фикстур (+ `README.md`).

Parity Kotlin↔Rust на общих фикстурах: desktop `AllohaFixtureParityTest`, `CollapsFixtureParityTest`, `KodikFixtureParityTest`, `SourceParseFixtureParityTest` (+ `SourceFixtureSmokeTest`); Rust `fixture_tests` в `kodik.rs`, `alloha.rs`, `source_parse.rs`, `webmaster.rs`, `generic_embed.rs`. Ранее существующие parity/JNI-тесты перечислены в `docs/source-ownership.md` §5.

### Команды проверки

```powershell
# Android unit
.\gradlew.bat :app:testDebugUnitTest "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --console=plain

# Rust (в каталоге rust/): lib-тесты, fixtures-интеграция, clippy
cargo test --features jni,mpv --lib
cargo test --test fixtures
cargo clippy --all-targets --features jni,mpv -- -D warnings

# Desktop
.\gradlew.bat :desktopApp:test
# локальный workaround при блокировке stale-ресурсов внешним процессом:
.\gradlew.bat :desktopApp:test -x :desktopApp:processResources
```

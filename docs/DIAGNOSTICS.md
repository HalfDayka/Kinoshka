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
Пилоты β31: `ANIXART`, `KODIK`, `RUTUBE`, `ALLOHA`, `COLLAPS`, `ANILIBERTY`, `ANISTAR`, `HENTFLIX` (`HENTAI_HENTFLIX`). С β34 стадийная проба покрывает все встроенные id из `PlaybackSources.ALL` (на β38 было 22; с β40 — 23 активных, включая `FILMIX`) — см. §10. Legacy-проба (`ok` → `HEALTHY`, провал → `UNAVAILABLE`, один этап `ENDPOINT`) осталась только для custom/неизвестных id.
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

`SourceRegistry` (`shared/.../data/source/SourceRegistry.kt`) — единый реестр `SourceDescriptor`: дескрипторы всех **23** активных встроенных из `PlaybackSources.ALL` (на β38 было 22; с β40 — 23), legacy `VEOVEO` (tier D, `enabledByDefault = false`, `legacy = true`, без capabilities) и динамических custom-источников из `PlaybackSources.customSourceInfos` (tier D, `Custom`, группа `custom`; для id `CUSTOM`/`CUSTOM_*` без записи — обобщённый дескриптор). Поля: категории, `capabilities` (`SourceCapability`), `supportTier` A/B/C/D, `implementation` (`Kotlin`/`Rust`/`Custom`), `needsVpn`, `dependencyGroup`. Capabilities выводятся из категорий (у RUTUBE нет `SERIES`; custom без `CAST`; у legacy VEOVEO пустой набор) и точечно: `SUBTITLES` у KODIK/SHIKIMORI/SMARTHARD/HENTAI_HENTFLIX, `LIVE_HEALTH_CHECK` у 8 пилотов β31, `REQUIRES_AUTH` у HDREZKA/FILMIX. Группы: `webmaster` — VIDEOCDN/COLLAPS/VOIDBOOST; также `kodik`, `shikimori_video`, `anime_core`, `anixart`, `anistar`, `alloha`, `videohub`, `hdrezka`, `filmix`, `smarthard`, `self`, `adult`, `custom`. Tier синхронизированы с `docs/source-ownership.md` (в частности, VIDEOCDN — D, FILMIX — C). `SourceRegistry.implementationFor`/`isAdult` используются в `PlaybackAttemptRuntime` (поля `implementation`/`adult` отчёта и маскировка `18+`); `isAdult` также применяется в UI списка открытых предохранителей.

### SourceCircuitBreaker: обратная связь и сброс

Устройство предохранителя и `/circuits` описаны в §7 (scope `CATALOG`/`SEARCH`/`STREAM`/`PLAYBACK`, состояния `CLOSED`/`OPEN`/`HALF_OPEN`, 3 системные ошибки → `OPEN`, cooldown 2→5→15 мин, ошибка в `HALF_OPEN` сразу `OPEN` со следующей ступенью; не считаются поломкой `TITLE_NOT_FOUND`, `TRANSLATION_NOT_FOUND`, `EPISODE_NOT_FOUND`, `REGION_RESTRICTED`, `STREAM_EXPIRED`, `PLAYER_OPEN_FAILED`, `UNSUPPORTED_FORMAT`, `UNKNOWN`). Дополнительно:

- `PlaybackAttemptStore.record(report)` после записи в кольцевой буфер вызывает `SourceCircuitBreaker.recordAttempt(report)`: `FIRST_FRAME` → успех в `PLAYBACK`, `FAILED` → сбой в scope по стадии `failure`, `CANCELLED` игнорируется.
- Ручной выбор/retry источника в movie/anime picker сбрасывает его предохранитель (`SourceCircuitBreaker.reset`); «Повторить все»/кнопка в настройках — `resetAll()`; успешная health-проверка (`SourceHealthChecker`) сбрасывает предохранитель проверенного источника.

### Пассивный health по реальным попыткам

`SourcePassiveHealth` (`shared/.../data/source/SourcePassiveHealth.kt`) — потокобезопасный реестр последних реальных попыток воспроизведения по каноническому `sourceId` (не более 128 записей; при переполнении вытесняется запись с самым старым `lastAttemptAtMs`). `PlaybackAttemptStore.record(report)` после `SourceCircuitBreaker.recordAttempt(report)` вызывает `SourcePassiveHealth.recordAttempt(report)`: `FIRST_FRAME` → `SUCCESS` (сброс `consecutiveFailures`, обновление `lastSuccessAtMs`, очистка стадии/кода сбоя), `FAILED` → `FAILURE` (инкремент `consecutiveFailures`, `lastFailureStage`/`lastFailureCode`, прежний `lastSuccessAtMs` сохраняется), `CANCELLED` игнорируется. В `SourcesSettingsScreen` у встроенных и своих источников показывается компактная строка `formatLastAttempt` («реальная попытка: OK 2 мин назад» / «реальная попытка: ошибка STREAM_RESOLVE/PARSE_FAILED 5 мин назад (серия 2)») даже если активной проверки ещё не было; `sourceId`, URL и токены в строку не попадают (включая 18+). Debug-мост: `GET /passive-health` (JSON-массив записей с полями `sourceId`, `lastOutcome`, `lastAttemptAtMs`, `lastSuccessAtMs`, `lastFailureStage`, `lastFailureCode`, `consecutiveFailures`; 18+ `sourceId` маскируется как `18+`, URL редактируются) и `python tools/kino_debug.py passive-health`. `mergeIntoHealth` подтягивает `lastSuccessAtMs` пассивного health в `SourceHealth`, не меняя статус/сообщение.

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

## 9. Подписанная удалённая конфигурация источников (эксперимент)

`RemoteSourceConfig.kt` (`RemoteConfigVerifier`, `RemoteConfigStore`) и `SourceEndpointConfig.kt` — ограниченный эксперимент: только декларативные whitelisted-поля, без исполняемого кода. Envelope — строгий JSON `{"payload":"<json>","signature":"<base64>"}`, подпись `SHA256withECDSA` (EC P-256, PEM или base64 DER публичного ключа) над точными UTF-8 байтами строки `payload`; payload-объект не принимается. Схема `schemaVersion = 1`: `generation > 0`, `issuedAtMs` (не в будущем > 5 мин), `expiresAtMs > issuedAtMs` (истёкший → `expired`), `minAppVersionCode`, `disabledSources` (только встроенные id `SourceRegistry`, включая legacy `VEOVEO`, до 32), `endpointOverrides` (только `shikimori.api`/`shikimori.web`, абсолютный `https://` с доменом без IP/userinfo/query/fragment, путь с `/`, до 8), `healthTimeoutMs` (5 000..60 000). Неизвестные ключи/типы/значения отклоняются; payload <= 64 KiB, envelope <= 128 KiB, глубина JSON <= 4. `RemoteConfigStore` держит last-known-good в памяти и кэше `filesDir/remote-config.envelope.json` (tmp + atomic move), проверяет anti-rollback `generation > текущей`, при ошибке оставляет прежний конфиг; `rollbackToBuiltIns()` сбрасывает конфиг, generation и (по умолчанию) кэш. До β36 провайдер публичного ключа в `KinoApplication` возвращал `null`; с β36 ключ берётся из `BuildConfig.REMOTE_CONFIG_PUBLIC_KEY` (по умолчанию пуст — доставка выключена, см. ниже); потребители override — `ApiClient.buildShikimoriApi` (`SourceEndpointConfig.shikimoriApiBaseUrl()`) и `ShikimoriVideoApi.REFERER` (`shikimoriWebBaseUrl()`), то есть endpoint override работает для Shikimori API/web. С β35 `disabledSources` подключён к `SourceHealthChecker.check`/`checkAll` через `RemoteConfigStore.isSourceDisabled(canonical)`: отключённый конфигом встроенный источник возвращает `SourceHealthStatus.DISABLED` («Источник отключён конфигурацией») без сети, без сброса предохранителя и без обновления `lastSuccessAt`; `VEOVEO` остаётся `DISABLED` всегда. `healthTimeoutMs` задаёт эффективный таймаут по умолчанию `SourceHealthChecker.effectiveTimeoutMs()` (5 000..60 000 мс, без конфига 20 000 мс; дефолтный `timeoutMs` у `check`/`checkAll` и UI «Проверить»/«Проверить все» в `SourcesSettingsScreen` получают его автоматически, явный `timeoutMs` не переопределяется), а debug-мост `/health` использует значение конфига или прежние 8 000 мс. Диагностика — `RemoteConfigStore.statusJson()`: безопасный JSON без подписи/payload/URL (`active`, `generation`, `issuedAtMs`, `expiresAtMs`, `minAppVersionCode`, `disabledSources` с маскировкой 18+ как `18+`, `endpointOverrideKeys`, `healthTimeoutMs`, `expiresInMs`, `hasCachedFile`), `GET /remote-config` в debug-мосте и `python tools/kino_debug.py remote-config`. Тесты — `RemoteSourceConfigTest`, `RemoteConfigHealthTest`.

**Сетевая доставка (β36).** `app/build.gradle.kts` добавляет BuildConfig-поля `REMOTE_CONFIG_URL` (по умолчанию `https://kinoshka.tw1.su/kinoshka/remote-config.json`) и `REMOTE_CONFIG_PUBLIC_KEY` (по умолчанию `""`; base64 DER SubjectPublicKeyInfo одной строкой или PEM, литеральные `\n` разворачиваются; строки экранируются для BuildConfig). Приоритет источников: Gradle property (`-P...`) → `local.properties` → env (`REMOTE_CONFIG_URL`/`REMOTE_CONFIG_PUBLIC_KEY`). Пустой ключ = доставка выключена, сеть не используется.

`RemoteConfigUpdater` (`app/.../data/source/RemoteConfigUpdater.kt`): результат `RemoteConfigRefreshResult { Applied(generation, persisted, disabledCount, overrideKeys) / Skipped(reason) / Failed(reason) }`; `refresh(publicKey, appVersionCode, url, fetch)` — только `https://` URL (без userinfo, пробелов и control-символов, ≤ 2048), по умолчанию OkHttp с connect 6 с / read 10 с, тело ограничено потоково 160 KiB (`MAX_BODY_BYTES`), редиректы HTTPS→HTTP запрещены (`followSslRedirects(false)`), не-2xx/пустое тело/слишком большой ответ/сетевая ошибка/отклонённый envelope → `Failed`, `CancellationException` пробрасывается; тело, подпись, payload, ключ и URL не логируются. Пустой ключ/URL или невалидный URL → `Skipped` без сети. `refreshInBackground(scope, publicKey, appVersionCode, url)` запускает `refresh` на `Dispatchers.IO`, при пустом ключе/URL — no-op (`null`), логирует только короткий итог/класс ошибки.

`RemoteConfigStore.applySignedWithKey(envelopeJson, publicKey, nowMs, appVersionCode)` применяет envelope с явным публичным ключом, не читая и не мутируя провайдер `configureVerification`. `KinoApplication`: `configureVerification(publicKeyProvider = { ключ из BuildConfig или null }, appVersionCodeProvider = { BuildConfig.VERSION_CODE })`, `init(filesDir)`, затем `runCatching { RemoteConfigUpdater.refreshInBackground(appScope, ...) }`; last-known-good, anti-rollback и кэш `filesDir/remote-config.envelope.json` — как раньше. Включение: задать `REMOTE_CONFIG_PUBLIC_KEY` (при необходимости `REMOTE_CONFIG_URL`) при сборке. По-прежнему не подключено: `endpointOverrides`, кроме `shikimori.api`/`shikimori.web`; `disabledSources`/`healthTimeoutMs` подключены с β35. Тесты — `RemoteConfigUpdaterTest` (плюс `RemoteSourceConfigTest`, `RemoteConfigHealthTest`).

## 10. β34–β35: SourceHealth v2 для всех источников, Jellyfin

### SourceHealth v2: полное покрытие встроенных источников

Стадийная проба L0–L2 (`SourceHealthChecker`) идёт для всех **23** активных id из `PlaybackSources.ALL` (на β34 было 22; с β40 добавлен `FILMIX`, множество `STAGED_IDS`). К 8 пилотам β31 (`ANIXART`, `KODIK`, `RUTUBE`, `ALLOHA`, `COLLAPS`, `ANILIBERTY`, `ANISTAR`, `HENTAI_HENTFLIX`) добавлены 14 источников: `SHIKIMORI`, `ANILIB`, `SMARTHARD`, `TURBO`, `VIDEOCDN`, `VOIDBOOST`, `HDREZKA`, `VIDEOHUB` и 18+ `HENTAI_ALLHENTAI`, `HENTAI_HENTAIDREAM`, `HENTAI_HENTAIZ`, `HENTAI_HANIME1`, `HENTAI_OPPAI`, `HENTAI_BESTHENTAI`; с β40 — `FILMIX` (`probeFilmixPilot`).

- `SourceHealthChecker.stagedSourceIds()` возвращает набор staged-id; `usesStagedProbe(id)` проверяет вхождение с канонизацией (`PlaybackSources.canonical(id)`), поэтому `shikimori`/`Shikimori` попадают в `SHIKIMORI`.
- Legacy-проба (`checkLegacy`/`probeCustom`) осталась только для пользовательских и неизвестных id (например, `CUSTOM_FILMS`, `SOMETHING_UNKNOWN`); для всех встроенных из `ALL` она больше не используется.
- `VEOVEO` (объявлен в `PlaybackSources`, но не входит в `ALL`) проверяется без сети и возвращает `SourceHealth.disabled(...)`: статус `DISABLED`, сообщение «Источник отключён», `ok = false`, `isProblem = false`, этап `ENDPOINT` — `SKIPPED` (или пустой список), `latencyMs >= 0`. То же для `veoveo` в нижнем регистре и с `deep = true`.
- `deep = true` включает L2 (как в §4): `STREAM_RESOLVE` + проверка потока/HLS-манифеста или MP4 range; без `deep` проверяются только L0/L1. У части 18+ L2 честно `SKIPPED`: `HENTAI_HANIME1` и `HENTAI_OPPAI` в deep пропускают `STREAM_RESOLVE`/`MANIFEST`/`MEDIA_DATA` с сообщением «OK: поиск/каталог отвечает; поток не проверялся» (аналогично `ALLOHA`, где поток требует WebView-харвеста), а `HENTAI_HENTAIZ` при отсутствии `allData` не доходит до L2.
- Ключевые статусы: `HENTAI_BESTHENTAI` при живом каталоге/поиске и недоступном HLS-хосте `hanime.tv` получает `DEGRADED` (ранние этапы `PASSED`, провал `MANIFEST`/потока — деградация, а не `UNAVAILABLE`); `HENTAI_HENTAIZ` без legacy `allData` (`HentaiStreamResolver.parseHentaizAllData` вернул null/пусто) падает на каталожном этапе `EPISODES` с `UNSUPPORTED_FORMAT` → `INCOMPATIBLE` (историческое поведение до β40; в β40 новый `allData`-плеер поддержан, health-проба динамическая, при недоступном видеохосте — `DEGRADED`, см. §14). Правила вывода статусов — в §4 и `SourceHealthEvaluator`.
- Калибровка live-проб (23.12.2026): `KODIK` в deep-health считает ответы кино-каталога `NO_MATCHING_RESULTS`/`NO_PLAYABLE_REFERENCES` не провалом, а признаком живого API (этап `EPISODES` `PASSED`, сообщение «OK: аниме-каталог; кино-каталог отвечает (проверочный фильм не найден)»), тогда как сетевые/провайдерские ошибки и таймаут по-прежнему дают `DEGRADED`. `HDREZKA` классифицирует 403/404 потокового CDN (`MANIFEST`/`MEDIA_DATA`) как `REGION_RESTRICTED` (только в своей пробе) → статус `REGION_RESTRICTED` и сообщение «Регион ограничен: нужен VPN или прокси». `SMARTHARD` в deep пробует до 3 кандидатов (сначала direct, затем sibnet, затем embed с разных хостов); если ни один не играбелен — `DEGRADED` с сетевым кодом и сообщением «поток недоступен (нужен VPN)».
- Пассивный health по реальным попыткам (`SourcePassiveHealth`, `/passive-health`, `kino_debug.py passive-health`, `mergeIntoHealth`, строка «реальная попытка: …») описан в §8 и с β34 не менялся; стадийная проверка и пассивный health дополняют друг друга и не дублируют хранение.
- Удалённая конфигурация (β34/β35, §9): `isSourceDisabled` в `SourceHealthChecker.check` → `DISABLED` без сети/сброса предохранителя (VEOVEO отдельно); `healthTimeoutMs` → `SourceHealthChecker.effectiveTimeoutMs()` (5–60 с, default 20 с) как дефолтный `timeoutMs` у `check`/`checkAll` и для UI, `/health` в debug-мосте (с fallback 8 с); endpoint override продолжает работать для Shikimori API/web (`SourceEndpointConfig`); диагностика — `RemoteConfigStore.statusJson()` (`active`, `generation`, `issuedAtMs`, `expiresAtMs`, `minAppVersionCode`, `disabledSources` с маскировкой 18+ как `18+`, `endpointOverrideKeys`, `healthTimeoutMs`, `expiresInMs`, `hasCachedFile`), `GET /remote-config`, `python tools/kino_debug.py remote-config`. С β36 публичный ключ берётся из `BuildConfig.REMOTE_CONFIG_PUBLIC_KEY` (по умолчанию пуст — доставка выключена, §9).

### Jellyfin MVP

Jellyfin — отдельный пользовательский медиасервер, а не playback-источник в `PlaybackSources` (не входит в `ALL`/`SourceRegistry` и не участвует в health-проверках источников).

- **API-клиент:** `shared/src/jvmShared/kotlin/hd/kinoshka/app/data/jellyfin/JellyfinModels.kt` и `JellyfinApi.kt`.
  - `normalizeServerUrl(raw)`: только `http`/`https`, без userinfo/query/fragment/пробелов/`{}` и сегментов `.`/`..`; сохраняет LAN IP, `localhost`, порт и путь reverse proxy (`/jellyfin`), убирает завершающий `/`; невалидный адрес → `null` и понятная ошибка в UI.
  - `authenticate(...)` → `POST /Users/AuthenticateByName` с JSON `Username`/`Pw` и заголовком `X-Emby-Authorization` (MediaBrowser Client/Device/DeviceId/Version); парсит `AccessToken`, `User.Id`, `ServerId`, `ServerName`. Ошибки классифицируются через `SourceErrorClassifier` (401 → `AUTH_REQUIRED`, 429, 5xx, сеть/timeout, битый JSON → `PARSE_FAILED`); сообщения не содержат URL, логин, пароль или токен.
  - `fetchItems(session, parentId, includeItemTypes, searchTerm, recursive, startIndex, limit)` → `GET /Users/{userId}/Items` (по умолчанию Movie/Series, поиск `SearchTerm`, `StartIndex`/`Limit`, `Fields` включает `UserData`); `fetchItemsPage(...)` возвращает `JellyfinPage(items, totalCount?, startIndex)` (`TotalRecordCount`/`StartIndex`); `fetchSeasons(session, seriesId)` → `/Shows/{seriesId}/Seasons`; `fetchEpisodes(session, seriesId, seasonNumber)` → `/Shows/{seriesId}/Episodes` с сортировкой по сезону/серии. `markPlayed(session, itemId, played)` → `POST`/`DELETE /Users/{userId}/PlayedItems/{itemId}` (2xx — успех).
  - `UserData`: `JellyfinItem` получил `played` и `playbackPositionTicks`, `JellyfinEpisode` — `played`, `playbackPositionTicks` и `primaryImageTag?` (собственный тег постера эпизода); bool/строка/число, отрицательные/мусор → null. Хелперы `progressFraction(item|episode): Float?` (`played` → 1f, нет позиции/длительности → null, `position >= runtime` → 1f) и `formatPosition(positionTicks, runtimeTicks): String?` (`MM:SS`/`H:MM:SS`, `"12:34 / 24:00"`).
  - Direct Play: `streamUrl(...)` → `$base/Videos/{itemId}/stream?static=true` (+ опциональные `mediaSourceId` и `api_key` только при явном `includeApiKey`); `streamHeaders(session)` → `mapOf("X-Emby-Token" to session.accessToken)`; `stream(...)` собирает `JellyfinStream(url, headers, qualities = {"Auto": url})`. `JellyfinApi.imageUrl(...)` формирует `/Items/{id}/Images/Primary` (+ `tag`, `api_key` по умолчанию); UI грузит постеры 56×80 через `KinoshkaAsyncImage`.
  - Токен передаётся заголовком `X-Emby-Token`; `toString()` у `JellyfinSession`/`JellyfinStream`/`JellyfinHttpRequest`/`JellyfinHttpResponse` маскирует токен/тело.
- **Хранение сессии:** `app/src/main/java/hd/kinoshka/app/data/jellyfin/JellyfinSessionStore.kt` — `SharedPreferences` (`jellyfin_session`, `Context.MODE_PRIVATE`): `base_url`, `server_id`, `server_name`, `user_id`, `user_name`, `access_token`. `access_token` шифруется AES-256/GCM ключом Android Keystore (`JellyfinSecretCipher.kt`, alias `kinoshka_jellyfin_session`, случайный IV, формат `enc:v1:` + Base64); старый plaintext-токен читается и мигрирует при следующем `save`, при ошибке Keystore — безопасный plaintext-fallback без падения и без логирования токена; повреждённый зашифрованный токен при чтении даёт `null` (приложение показывает экран входа). `deviceId()` — стабильный UUID (`device_id`), создаётся один раз и **не** удаляется при `clear()`/«Выйти», чтобы сервер узнавал устройство. Пароль не сохраняется.
- **UI:** «Настройки → Jellyfin → Домашний медиасервер», Compose-маршрут `jellyfin` (`app/.../ui/screens/JellyfinScreens.kt`, подключён в `KinoApp.kt`). Экран входа: URL сервера, логин, пароль (маска ввода, не сохраняется), «Войти», ошибки без URL/токена (401 → «Неверный логин или пароль», 403 — доступ запрещён, 404 — сервер не найден, таймаут — проверьте адрес/сеть, и т.д.). Библиотека: поиск фильма/сериала (debounce 350 мс), строки фильмов/сериалов с постером 56×80 через `KinoshkaAsyncImage`/`JellyfinApi.imageUrl` (буквенный placeholder без тега), годом/рейтингом, прогрессом/«Просмотрено»; пагинация по 60 с кнопкой «Загрузить ещё» (append через `distinctBy { id }`, `endReached` по `totalCount`/полной странице, ошибка догрузки с «Повторить» без потери списка); кнопка-иконка отметки просмотра (`markPlayed`, блокировка повторного запроса для id, локальное обновление, ошибка в баннере); фильм запускается сразу, сериал → сезоны (горизонтальные чипы) → эпизоды (тоже с постерами, прогрессом и отметкой просмотра); «Выйти» очищает сессию; системный Back из сериала возвращает к каталогу (`BackHandler`), из каталога — назад в настройки; ошибки показываются карточкой с кнопкой «Повторить»; сериал без сезонов → «На сервере не найдено сезонов для этого сериала» + повтор.
- **Плеер (`PlayerActivity`):** `setHttpHeadersFromExtras` теперь читает **все** пары `[name, value, …]` из extra `headers` (раньше первая пара ожидалась как `User-Agent`; Jellyfin присылает только `X-Emby-Token`). Stream-proxy обходится для `anime_source_type == "JELLYFIN"` (`prepareStreamProxyTarget` возвращает `null`), чтобы LAN/Direct Play URL и заголовок `X-Emby-Token` попадали напрямую в mpv; `KinoApp` запускает плеер с `sourceType = "JELLYFIN"` и режимом `NativePlaybackMode.QUALITY_ONLY_MOVIE` (одно качество `Auto` для Direct Play).
- **Ограничения MVP:** только Direct Play (`?static=true`, без транскодирования/HLS); пагинация ручная (кнопка «Загрузить ещё»), `endReached` по `totalCount`/полной странице; прогресс из плеера отправляется только по событиям жизненного цикла (`onPause` → progress с `IsPaused = true`, `onStop`/`onDestroy`/смена тайтла → stopped) и `markPlayed` при досмотре; `onResume` не шлёт `IsPaused = false`, периодического progress во время проигрывания нет; агрегаты сериала после отметки эпизода не пересчитываются; без авто-перехода к следующей серии; без Quick Connect; шифрование Keystore не покрыто JVM-тестами; сериал без сезонов — ошибка с повтором. Тесты: `JellyfinApiTest`, `JellyfinModelsTest` (`app/src/test/.../data/jellyfin/`), `JellyfinProgressHookTest` (`app/src/test/.../data/jellyfin/`) и `JellyfinUiHelpersTest` (`app/src/test/.../ui/screens/`); команды запуска — в §6/§8.

### Прогресс воспроизведения Jellyfin из плеера (β36)

- **API:** `JellyfinApi.reportPlaybackProgress(session, itemId, positionMs, isPaused)` → `POST /Sessions/Playing/Progress` с JSON `{ItemId, PositionTicks = clamp(ms, 0, Long.MAX/10000) * 10000, IsPaused, PlayMethod = "DirectPlay"}`; `JellyfinApi.reportPlaybackStopped(session, itemId, positionMs)` → `POST /Sessions/Playing/Stopped` с `{ItemId, PositionTicks, PlayMethod}`. Токен — только заголовок `X-Emby-Token`; любой 2xx — успех, ошибки классифицируются через `SourceErrorClassifier` без URL/токена в сообщениях; пустой `itemId` → `UNKNOWN` без сети.
- **Учёт отчётов:** `JellyfinPlaybackReportTracker` (`JellyfinModels.kt`) — потокобезопасный дедуп/порог: progress с `isPaused = true` требует позицию > 0 и изменение ≥ 1000 мс, stopped — начавшееся воспроизведение (`FILE_LOADED` или позиция > 0) и изменение ≥ 1000 мс, `markPlayed` — не более одного раза на `itemId` за сессию плеера; `reset` сбрасывает прогресс/остановку при смене тайтла, но помнит уже отмеченные `markPlayed` id.
- **Проброс item id:** `NativePlayerArgs.jellyfinItemId` (`KinoApp`/`JellyfinScreens` передают id фильма/эпизода) → `MpvExPlayerScreen` кладёт extra `jellyfin_item_id` → `PlayerActivity.applyJellyfinIntent(intent)` (в `onCreate`/`onNewIntent` и при смене тайтла). Для не-Jellyfin источников extra отсутствует, все хуки выключены.
- **Хуки `PlayerActivity`:** `onPause` (если `!isFinishing`) → progress с `isPaused = true`; `onStop` → stopped, кроме PiP (`isInPictureInPictureMode`), переходного PiP (`pipTransitionInProgress`) и смены конфигурации (`isChangingConfigurations`); `onDestroy` при `isFinishing` → финальный stopped до `cleanupMPV`; `switchNativeTitle`/legacy `onNewIntent` → stopped старого item до сброса/установки нового `jellyfinItemId`; `onWatchedCommitted`/`forceWatched` (досмотр) → `markPlayed` по карте `mediaId → itemId` (не чаще раза на `itemId`). Позиция — из `MPVLib.getPropertyDouble("time-pos")` (секунды → мс; ≤ 0 или ошибка — не отправляется).
- **Очередь и ошибки:** отчёты идут в отдельном процессном IO-скоупе (`SupervisorJob + Dispatchers.IO`) с последовательной очередью на Activity — не блокируют UI и переживают `onDestroy`; ошибки сети/классификатора пишутся только как `AppDiagnostics.event("jellyfin progress <label> failed: <reason|HTTP code|Class>")` без URL и токена. Ограничения: `onResume` не шлёт `isPaused = false`, периодического progress во время проигрывания нет.

### Скрипты проверки и релиза (β35)

- `scripts/verify.ps1` проверяет `check-player-core.ps1` через `$?` (раньше пустой `$LASTEXITCODE` давал ложное падение); debug APK ищется в `.tmp-build` и `app/build`, выбирается самый свежий файл.
- `scripts/release.ps1` сам находит release APK/MSI в `.tmp-build` и стандартных `build`-путях через `Resolve-NewestArtifact` (самый свежий файл); внешний Gradle init-скрипт не нужен (`docs/RELEASE.md`); dry-run работает без ручного копирования артефактов в `.tmp-build`.

## 11. β37: Live-аудит источников и исправления

### LiveSourceAuditTest (opt-in)

- `app/src/test/.../data/source/LiveSourceAuditTest.kt` — живой аудит всех встроенных источников: `SourceHealthChecker.checkAll(PlaybackSources.ALL, timeoutMs = 45_000, deep = true)` (L0–L2) + пикер-пробы (`AnimeStreamResolver.fetchSourceMedia` для `ANIME_IDS`, `MovieStreamResolver.loadCatalog`/`RutubeApi`/`DdbbStreamResolver`/`AllohaApi`/`VideoHubApi` для `MOVIE_IDS`; 30 с на пробу; пробуются только источники, у которых health `ok`).
- Запуск только по явному согласию: без `KINO_LIVE_AUDIT=1` тест `skipped` через `assumeTrue` и не блокирует обычные unit-тесты/CI. Команда — в `docs/SMOKE_BETA37.md` (`$env:KINO_LIVE_AUDIT="1"; .\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.source.LiveSourceAuditTest" ...`).
- Вывод: таблица в stdout + JSON `app/build/reports/live-source-audit.json` (`generatedAt`, `deep`, `timeoutMs`, `durationMs`, `summary` по статусам, `sources[]` со стадиями и `pickerProbes[]` с `outcome`/`detail`/`durationMs`); сообщения уже очищены `SourceHealthEvaluator` (без URL/токенов).
- `HdrezkaLiveProbeTest` — opt-in диагностика HDREZKA (`KINO_HDREZKA_LIVE=1`, иначе skipped): печатает только санитизированные хосты/пути/статусы (`X-Routing`, `Content-Type`, `#EXTM3U`), без токенов, query и cookie.

### AniLiberty

- `AnimeStreamResolver.ANILIBERTY_API` переведён на живой API `https://api.anilibria.app` (ответ ~0.5 с из РФ); старые `anilibria.top`, `api.anilibria.tv` оставлены fallback для других регионов, `api.anilibria.pro` (NXDOMAIN) убран.
- Referer/Origin и база относительных URL — `https://anilibria.app` (`ANILIBERTY_WEB_BASE`, `ANILIBERTY_REFERER`), включая API, внешний плеер и торренты.
- `SourceHealthChecker` использует общий список `AnimeStreamResolver.ANILIBERTY_API`; исправлено несовпадение стадии в `httpFetch` (запрос помечался `SEARCH`, а сбой привязывался к `ENDPOINT` → `IllegalArgumentException` и `UNKNOWN`): теперь сетевые ошибки дают `READ_TIMEOUT`/`CONNECTION_TIMEOUT`/сетевой код.
- `tools/check_anime_sources.ps1` обновлён на `api.anilibria.app` (поиск и release по alias, Referer `https://anilibria.app/`).

### KODIK: кино-каталог и таймауты

- `MovieStreamResolver`: жёсткий общий бюджет `CATALOG_BUDGET_MS = 10_000L` на холодный `loadCatalog`/`search`, поверх — `withTimeoutOrNull` как страховка; логика остатка вынесена в чистый `MovieSearchBudget` (`remainingMs`, `capRemaining`, `canStartFallback`, `elapsedMs`) с инжектируемыми часами.
- kp/imdb-поиски идут параллельно, per-call cap 5 с, при первом принятом результате проигравший отменяется; title-эвристики — до 3 вариантов, cap 3 с, только при остатке ≥ 1.5 с и остановка на первом принятом; find-player — только при остатке ≥ 3 с, cap 4 с, отменяемый.
- Сетевые вызовы Kodik отменяемы: `AnimeStreamResolver.awaitOkHttpBody` (`suspendCancellableCoroutine` + `enqueue` + `call.cancel()` при отмене корутины); `kodikClient`: connect 4 с / read 5 с / write 4 с / callTimeout 5 с.
- Токены: `lastWorkingKodikToken` и `KODIK_TOKEN_FALLBACKS` пробуются первыми без похода на GitHub; GitHub-токены подтягиваются только после неудачи; успешный 200 с `results[]` (даже пустым) запоминается как рабочий токен.
- `fetchKodikFromFindPlayer` опрашивает 2 зеркала параллельно через короткий `kodikClient` (ранняя отмена после первого найденного `link`).
- Live-замеры: `MovieStreamResolver.loadCatalog(kp = 301)` — 0.65 с (было ~38 с); kp = 332 «Семь самураев» — 233 мс, `MovieCatalogResult.Available(candidates = 4)`.

### Health KODIK

- В `deep = true` `SourceHealthChecker` параллельно с cdnlibs проверяет `MovieStreamResolver.loadCatalog(probeMovieRequest())` (внешний `withTimeoutOrNull(CATALOG_BUDGET_MS)`).
- `NO_MATCHING_RESULTS`/`NO_PLAYABLE_REFERENCES` — soft-miss: этап `EPISODES` `PASSED`, статус `HEALTHY`, сообщение «OK: аниме-каталог; кино-каталог отвечает (проверочный фильм не найден)» (или «…без доступных плееров»). Сетевые/провайдерские ошибки и таймаут → `EPISODES` `FAILED` с сетевым/HTTP-кодом → `DEGRADED` и понятное сообщение (`kodikMovieHealthMessage`: «не ответил за 10 с» / «не ответил» / «вернул ошибку провайдера»).
- Тесты: `MovieSearchBudgetTest` (7 тестов: бюджет, гейты fallback, вывод статуса/сообщений KODIK).

### HDREZKA

- Live-разбор `HdrezkaLiveProbeTest` показал: парсер, URL и заголовки корректны; CDN `stream.voidboost.one` при VPN/датацентр-egress отдаёт пустой 404 (`X-Routing: sh`) на все качества и альтернативы.
- В `recordStreamCheck` добавлен параметр `httpErrorCode: (Int) -> SourceErrorCode?`; для HDREZKA `SourceHealthChecker.hdrezkaStreamErrorCode` мапит 403/404 потока (`MANIFEST`/`MEDIA_DATA`) в `REGION_RESTRICTED` → статус `REGION_RESTRICTED`, сообщение «Регион ограничен: нужен VPN или прокси». Остальные источники используют прежний `SourceErrorClassifier` (403 → `ACCESS_DENIED`, 404 → `UNKNOWN`).
- Тест: `SourceHealthProbeAccuracyTest` (классификация, итоговый статус/сообщение, отсутствие изменений без явного классификатора).

### SMARTHARD

- `SourceHealthChecker.orderSmarthardProbeCandidates(records, limit = 3)`: приоритет direct → sibnet → embed, уникальные URL и разные хосты. Deep-проба перебирает до 3 кандидатов в общем бюджете 10 с (`SMARTHARD_PROBE_STREAM_BUDGET_MS`); успех любого → `HEALTHY`, все сетевые/неиграбельные → `DEGRADED` с сетевым кодом (`CONNECTION_TIMEOUT`/`READ_TIMEOUT`/`NETWORK_UNAVAILABLE`) и сообщением «Частично: каталог OK, поток недоступен (нужен VPN)».
- `SmarthardFixtureTest` дополнен тестом порядка/лимита/разных хостов кандидатов.

### Итог live-аудита 23.12.2026 (после фиксов β37)

- 22 источника: 12 `HEALTHY`, 3 `DEGRADED`, 4 `UNAVAILABLE`, 1 `REGION_RESTRICTED`, 1 `AUTH_REQUIRED`, 1 `INCOMPATIBLE`, 0 `UNKNOWN`.
- Пикер-пробы: 10 `OK` / 1 ожидаемый `UNAVAILABLE` (`NO_MATCHING_RESULTS` у Kodik kp = 301, 673 мс).
- Исправлены ANILIBERTY и KODIK (`HEALTHY`). Оставшиеся не-зелёные — сеть/гео/VPN: SHIKIMORI `DEGRADED` (`/sv/video` 403; **исправлено в β38 — см. §12**), SMARTHARD `DEGRADED` (CDN), TURBO `DEGRADED` (403), VOIDBOOST `UNAVAILABLE` (403), VIDEOCDN `AUTH_REQUIRED` (401, исторический), HDREZKA `REGION_RESTRICTED` (CDN 404), ALLHENTAI/OPPAI/BESTHENTAI таймауты, HENTAIZ `INCOMPATIBLE` (старый плеер не поддерживается).

## 12. β38: Shikimori, AniStar, AniLiberty — live-проверка нескольких тайтлов

### SHIKIMORI

- Домен в коде уже актуальный — `https://shiki-mori.com/` (`shikimori.io`/`.one`/`.me` с сети таймаутят; менять не нужно).
- Причина 403 на `/sv/video`: cdnvideohub требует `Origin: https://shiki-mori.com` вместе с `Referer: https://shiki-mori.com/` (без `Origin` — 403 на любом `Referer`; с ними — 200, `sources.hlsUrl` на okcdn, мастер 200).
- В `ShikimoriVideoApi`: `originOf()`, `requestHeaders()`, `Origin` согласован с `Referer` (работает и при remote-config override `shikimori.web`); сериализация сетевых промахов `/sv/video` мьютексом; ретрай HTTP 429 (до 2, backoff 900/1800 мс); 429/5xx/сетевые ошибки не пишутся в 3-минутный негативный кэш.
- В `AnimeStreamResolver`: бейдж качества в пикере пробует только первые 2 ряда (`SHIKIMORI_QUALITY_PROBE_LIMIT = 2`), остальные резолвятся лениво при воспроизведении — иначе burst ловил 429 и FMAB получал `NO_STREAM`.
- Live: `resolveVideo` — 6 качеств `1080p..144p`, master 200, 2211 B, `#EXTM3U`; в multi-title 3/3 доступных тайтла PLAYABLE (HLS media 200 + сегмент 206): Ковбой Бибоп, SAO, FMAB; Наруто / Атака титанов / Тетрадь смерти — легитимно EMPTY (лицензия / нет в каталоге, playlist 200 `items:[]`).
- Тесты: `ShikimoriFixtureTest` +2 (origin/headers, ретрай/негативный кэш/лимит).

### ANILIBERTY

- `firstReleaseMatchingAlias(..., expectedShikimoriId)` приоритетно матчит точный `shikimori.id`, отклоняет релизы с другим явным id, релизы без id матчит по названию.
- `isAniLibertyResponseUsable`: валидный JSON-ответ (даже пустой список) считается авторитетным, fallback-зеркала (`anilibria.top`/`api.anilibria.tv`) не опрашиваются (было ~22 с таймаута на отсутствующих тайтлах).
- Live: Наруто (id 20) больше не подменяется Shippuden (id 1735) → быстрое EMPTY ~0.45 с; Атака титанов EMPTY; multi-title 4/6 PLAYABLE (Ковбой Бибоп, Тетрадь смерти, SAO, FMAB), 2 отсутствуют.
- Примечание: у AniLiberty «Тетрадь смерти» — это live-action Netflix 2017 (`death-note-netflix`), которому сам API AniLiberty приписал `shikimori.id=1535`; это данные провайдера, не парсер.
- Тесты: `AniLibertyFixtureTest` +2.

### ANISTAR

- Поддержан новый плеер `/playlist_anistar2.php?link=...` (разбор `onclick="play<SITE>('url', this)"`, группировка серий, кандидаты direct → Rutube API → Sibnet scrape; VK/myvi/kiwi/hdgo/YouTube пропускаются).
- Скрытый Kodik-плеер (`//kodikplayer.com/(serial|video|seria)/...`) используется как fallback через `AnimeStreamResolver.resolveKodikHls` (serial — до 80 серий).
- Выбор статей — только максимальный score (до 6), исправлены spin-off маркеры (`shippuuden`/`шиппуден`, фильмы, сезоны 2+), бонус `[ТВ-N]`, проверка совместимости вида каталога (фильм/ТВ), кэш по `article|path`; нет отката на заведомо менее подходящую статью.
- Live: Ковбой Бибоп (26 эп.), Атака титанов (25), SAO ТВ-1 (25), FMAB (68) — PLAYABLE HLS media 200 + сегмент 206; Наруто и Тетрадь смерти — честно EMPTY (статьи только с внешними площадками; Rutube id мертвы, Sibnet 403, VK без логина не извлекается, myvi/kiwi мертвы). Больше нет подмены Наруто → Shippuden 391–500 / Тетрадь смерти → фильм.
- Тесты: `AniStarNewPlayerTest` (14), `AniStarFixtureTest` (8), `AniStarLiveCheckTest` (opt-in `KINO_ANISTAR_LIVE=1`); новые фикстуры `test-fixtures/sources/anistar/{article_new_player.html,playlist_new.html,rutube_options.json,sibnet_shell.html,kodik_serial.html}`.

### Health-пробы

- Согласованная аниме-пара `PROBE_SHIKIMORI_ID = 1`, `PROBE_ANIME_TITLE = "Ковбой Бибоп"`, `PROBE_ANIME_TITLE_ALIASES = listOf("Cowboy Bebop")` для KODIK / ANILIBERTY / ANILIB / ANISTAR / ANIXART (ранее id=1 искали с title «Naruto», после точного матчинга AniLiberty/AniStar давали UNKNOWN; Anixart хардкодил «Наруто»). `LiveSourceAuditTest` picker-проба тоже переведена на «Ковбой Бибоп» + алиас; `SourceHealthProbeAccuracyTest` +1 offline-тест.
- Live health: ANILIBERTY, ANISTAR, SHIKIMORI, KODIK, ANILIB, ANIXART — HEALTHY; все 6 аниме picker-проб OK.

### Multi-title live-аудиты (opt-in, в обычных тестах skipped)

- `LiveAnimeMultiTitleAuditTest` (`KINO_LIVE_MULTI_AUDIT=1`): 6 аниме-источников × 6 тайтлов (Ковбой Бибоп, Наруто, Атака титанов, Тетрадь смерти, SAO, FMAB); каждый запуск — `fetchSourceMedia` → `resolveStream(ep=1)` → реальная проверка HLS media-playlist + первого сегмента Range 0-1023 (или MP4 Range 0-2047). Итог: KODIK 6/6, ANIXART 6/6, ANILIB 5/6, ANILIBERTY 4/6, ANISTAR 4/6, SHIKIMORI 3/6; пустые — легитимное отсутствие/лицензия/неподдерживаемые внешние площадки, не таймауты. Отчёт: `app/build/reports/live-anime-multi-title-audit.json`.
- `LiveMovieMultiTitleAuditTest` (`KINO_LIVE_MULTI_AUDIT=1`): 9 кино-источников + VEOVEO на 9 тайтлах (Матрица 301, Начало 447301, Интерстеллар 258687, Побег из Шоушенка 326, Семь самураев 332, Тёмный рыцарь 111543, Бойцовский клуб 361, Иван Васильевич меняет профессию 42664, Джентльмены удачи 44386; HDREZKA — 3 тайтла). Итог: RUTUBE 9/9 PLAYABLE; COLLAPS 7/9 (один внешний HTTP 422 rate-limit `api.ortified.ws`, один kp=332 — JVM-ограничение PSL/asset, в Android доступно; в production-логике багов нет); VIDEOHUB 6/9 PLAYABLE, 3 отсутствуют в каталоге (`items=0`); KODIK 3/9 PLAYABLE (`332`, `42664`, `44386`), остальные 6 отсутствуют в Kodik API (`total=0`), без таймаутов; ALLOHA 9/9 каталог/озвучки OK, поток только Android WebView (в JVM `CATALOG_ONLY`); TURBO 9/9 `REGION_RESTRICTED` (embed 403); VOIDBOOST 9/9 `REGION_RESTRICTED` (403/TLS); HDREZKA 3/3 `REGION_RESTRICTED` (парсер корректен, CDN `stream.voidboost.one` 404 с текущего egress-IP); VIDEOCDN 9/9 ERROR (DNS/403, API мёртв); VEOVEO `DISABLED`. Реальных багов movie-логики не найдено. Отчёт: `app/build/reports/live-movie-multi-title-audit.json`.
- **Историческая live-сводка для β38/β39 (22 активных источника; актуальная сводка для 23 источников — в §14).** Итоговая live-сводка health 22 источников (23.12.2026, β39): `HEALTHY=12, DEGRADED=2 (SMARTHARD, TURBO), UNAVAILABLE=6 (COLLAPS — временный внешний 422 api.ortified.ws, VOIDBOOST, VIDEOCDN — публичный API закрыт, 3 18+ таймаута), REGION_RESTRICTED=1 (HDREZKA), AUTH_REQUIRED=0, INCOMPATIBLE=1 (HENTAI_HENTAIZ), UNKNOWN=0`; picker-пробы: 9 OK / 1 ожидаемый UNAVAILABLE (Kodik kp=301 `NO_MATCHING_RESULTS`) / 1 SKIPPED (Collaps из-за внешнего 422). `VIDEOCDN` — закрытый публичный API: его 401 от мёртвого зеркала больше не трактуется как приглашение авторизоваться (см. β39), статус `UNAVAILABLE` с сообщением «Недоступен: публичный API VideoCDN больше не работает» (ранее `UNAVAILABLE=5` и `AUTH_REQUIRED=1`). Collaps внешний 422 — транзиентный WAF/rate-limit после объёмного аудита, не баг парсера.

## 13. β39: VideoCDN — закрытый источник без тупиковой авторизации

- Причина: 401 от мёртвого зеркала VideoCDN классифицировался как `AUTH_REQUIRED`, и карточка источника показывала «Требуется авторизация» вместо недоступности.
- `SourceHealthChecker`: `VIDEOCDN_UNAVAILABLE_MESSAGE = "Недоступен: публичный API VideoCDN больше не работает"`; `videoCdnClosedFailureCode(...)` нормализует `AUTH_REQUIRED`/`REGION_RESTRICTED` → `ACCESS_DENIED`, структурные и not-found коды → `STREAM_UNAVAILABLE`; `probeSourceParse` получил опциональные `unavailableMessage`/`unavailableOnEmptyParse`/`failureCodeTransform`, `probeVideoCdnPilot` их использует, `checkStaged` нормализует stages для `VIDEOCDN`.
- `PlaybackSources`: описание `VIDEOCDN` — «Источник закрыт: публичный API VideoCDN больше не работает; оставлен для истории». Для остальных источников классификация 401 → `AUTH_REQUIRED` сохранена.
- Live-аудит: `VIDEOCDN | UNAVAILABLE | ok=false | 7574ms | Недоступен: публичный API VideoCDN больше не работает | stages: [ENDPOINT:FAILED(ACCESS_DENIED/401)]`; сводка `HEALTHY=12, DEGRADED=2, UNAVAILABLE=6, REGION_RESTRICTED=1, AUTH_REQUIRED=0, INCOMPATIBLE=1, UNKNOWN=0` (историческая сводка β39 для 22 источников; актуальная для 23 источников — в §14).
- Тесты: `SourceHealthProbeAccuracyTest` +3 offline-теста (401/403/DNS/network/пустой parse VideoCDN → `UNAVAILABLE`, не `AUTH_REQUIRED`; все коды `videoCdnClosedFailureCode` → `UNAVAILABLE`; другие источники 401 → `AUTH_REQUIRED`).

## 14. β40: Filmix (привязка аккаунта) и HentaiZ (новый плеер)

### Filmix (`FILMIX`, `FILMS`)

- **API и разбор:** `FilmixApi.kt` работает с `http://filmixapp.cyou/api/v2/` (HTTP, как в Lampa). Device-code flow: `token_request` → `user_code` (4 симв.) вводится на `filmix.ac/consoles` → polling `user_profile` → сохранение токена. Поиск по названию/году/типу (фильм/сериал), загрузка `post/<id>`, разбор `player_links.movie`/`playlist` (озвучки, сезоны, серии; качества `[360,480,720,1080]` / `%s.mp4` / `_quality.mp4`), сборка `SourceParse` с озвучками (`voiceRows`/`dubbing`), `tracks` и `ladders`. Токен и URL с токеном не логируются.
- **Тесты:** `FilmixApiTest` (18 pure-функциональных тестов: поиск/матчинг, movie/series-плееры, лестницы качеств, сборка `SourceParse`, auth/health-контракты, гигиена фикстур; плюс 3 контрактных/интеграционных — всего 21) и фикстуры `test-fixtures/sources/filmix/*` (только `*.invalid`, без реальных токенов). `FilmixLiveProbeTest` — opt-in (`KINO_FILMIX_LIVE=1`, опционально `KINO_FILMIX_TOKEN`): без токена проверяет `token_request` и анонимный поиск, с токеном — профиль/resolve/range-проверку потока; без токена live-прогон ожидаемо показывает Filmix `AUTH_REQUIRED`.
- **Интеграция:** `PlaybackSources.FILMIX` в `ALL` и `MOVIE_IDS`; `AnimeSourceType.FILMIX`; `SourceRegistry` — tier C, группа `filmix`, `REQUIRES_AUTH`; `SourceIcons` — `FilmixBadge`; `MoviePlaybackSelectionScreen.startFilmix()` — отдельный запуск с таймаутом 25 с: без токена сразу `Empty` без сети, с токеном парсинг в кино-пикер.

### Auth

- `FilmixAuthState.kt`: `FilmixAuthState` (токен не попадает в `toString`), `FilmixAuthProvider`, `FilmixAuthRuntime`.
- Android: `FilmixAuthStore` на `EncryptedSharedPreferences` с fallback на обычные prefs; desktop: `DesktopFilmixAuthStore` на `KinoPrefs`.
- Инициализация: `KinoApplication.onCreate` (Android) и `desktop Main.kt`; `deviceId` постоянный (переживает «Отвязать»). При отсутствии провайдера состояние «не привязан», resolve возвращает null, health — `AUTH_REQUIRED` без падений.

### UI

- В настройках источников у Filmix — статус аккаунта и кнопка «Привязать Filmix»/«Отвязать».
- Диалог показывает 4-символьный код и инструкцию «Введите код на filmix.ac/consoles», кнопки «Копировать код»/«Открыть сайт», polling каждые 5 с до подтверждения/истечения/закрытия.
- После привязки показывает логин и PRO/PRO+ / `proDate`; при ошибке — понятное сообщение и «Повторить».

### Health

- `SourceHealthChecker.probeFilmixPilot`: без привязки — `AUTH_REQUIRED` с сообщением «Требуется привязать аккаунт Filmix» (в UI есть кнопка); невалидный токен → «Привязка Filmix недействительна — привяжите аккаунт заново»; с токеном проверяются профиль/поиск/пост/поток (`ENDPOINT` → `SEARCH` → `TITLE_MATCH` → `TRANSLATIONS` → `EPISODES` → L2 `STREAM_RESOLVE`/`MEDIA_DATA` в deep).
- Live-проверка без токена (`KINO_FILMIX_LIVE=1`): `token_request` live отвечает `status=ok`, длина `code=32`, `user_code=4`, `expire` присутствует; анонимный поиск «Матрица» — 12 результатов, найден id `1113` (Матрица, 1999, MOVIE). Реальные `post`/поток с токеном не проверены — нужна привязка аккаунта пользователем.

### HentaiZ (18+)

- **Причина `INCOMPATIBLE`:** health-проба была захардкожена на статью `/1711-chernaya-bibliya.html`, которая сейчас отдаёт `Template not found` без плеера; резолвер брал только первую статью. Парсер `parseHentaizAllData` был хрупок к новым вариантам `allData`.
- **Исправлено:** `parseHentaizAllData` поддерживает `const`/`let`/`var`/`window.allData`, сбалансированные скобки/строки, несколько блоков `allData`, дорожки `translator`/`subtitles`/`original`/`player`, `audio`/`subtitle`, `file` строкой/массивом/объектом и `qualities`; `hentaizArticleCandidates`/`findHentaizEntry` перебирают до 3 кандидатов; health-проба ищет статью по нейтральному запросу и перебирает кандидатов. Описание источника в `PlaybackSources`: «Хентай-источник: русские озвучки/сабы; новые видео на основном домене (может требовать VPN)».
- **Live:** статус `DEGRADED` / «Частично: поиск OK, медиаданные — таймаут сети» (`ENDPOINT/SEARCH/TITLE_MATCH/TRANSLATIONS/EPISODES/STREAM_RESOLVE:PASSED`, `MEDIA_DATA:FAILED(READ_TIMEOUT)`), больше не `INCOMPATIBLE`. Поток резолвится (720p), но видеохосты `hentaiz.org`/`videos.hentaiz.org` с текущего egress недоступны (нужен VPN); зеркало `ru.hentaiiz.org` новые видео не хостит.
- **Тесты:** `HentaiProvidersFixtureTest` + новая фикстура `test-fixtures/sources/hentaiz/article_new_player.html`; `SourceHealthProbeAccuracyTest` (рабочий парсер + недоступный видеохост → `DEGRADED`, не `INCOMPATIBLE`; классификация каталожных сбоев сохранена).

### Итоговый live health (23 источника, 23.12.2026)

- `HEALTHY=12`, `DEGRADED=3` (`SMARTHARD`, `TURBO`, `HENTAI_HENTAIZ`), `UNAVAILABLE=6` (`COLLAPS` — внешний 422 `api.ortified.ws`, `VOIDBOOST`, `VIDEOCDN`, 3 18+ таймаута), `AUTH_REQUIRED=1` (`FILMIX` — аккаунт не привязан в live-прогоне), `REGION_RESTRICTED=1` (`HDREZKA`), `INCOMPATIBLE=0`, `UNKNOWN=0`.
- Пикер-пробы: 6 аниме-проб OK; `FILMIX` picker `SKIPPED` (health `AUTH_REQUIRED`), `COLLAPS` `SKIPPED` (внешний 422), Kodik kp=301 `UNAVAILABLE`/`NO_MATCHING_RESULTS`.
- `VIDEOCDN` — `UNAVAILABLE` с сообщением «Недоступен: публичный API VideoCDN больше не работает» (исправлено в β39).
- Offline: Android — 823 теста, 0 падений, 7 skipped (opt-in live); desktop — 150 тестов, 0 падений, 3 skipped; Rust parity выполнялись, Rust не менялся.

## 15. β41: PENDING_MOVIE preview — без мигания чужим интерфейсом плеера

- **Причина:** при запуске фильма из кино-пикера (`PENDING_MOVIE`) плеер открывался сразу, но до фонового резолва `PlayerViewModel` был пуст: `KinoPlayerControls` не строил `sourceRows` → MPVox рисовал общий `mediaTitle + PlaybackOptionsRow` («Побег из Шоушенка / Auto»), а `AnimeQualityDropdown` — «HD Auto». После резолва UI перерисовывался в выбранную озвучку («Дублирован…») и «Auto · 462p».
- **Решение:** в `MoviePlaybackModels.kt` добавлены `PendingMoviePreview` и чистые helper'ы `pendingMoviePreviewTranslationId`, `pendingMoviePreviewAutoRungHint`, `buildPendingMoviePreview`; `PendingMovieRequestStore.PendingMovieLaunch` получил поле `preview`. `MoviePlaybackSelectionScreen.launchOrResolve` строит preview выбранной строки и передаёт его в `onDeferredPlay`, `DetailsScreen` кладёт preview в `PendingMovieLaunch`. `KinoPendingMovieController.setExtras` применяет `launch.preview` до фонового резолва; `PlayerActivity.applyPendingMoviePreview` заполняет только UI state (`FlatTranslation`, episodes, current episode, qualities, `Auto`, `autoQualityRungHint`, seasons, `pendingPickerTranslationId`, сброс ошибки) — без сети, воспроизведения, usage, watchdog и callbacks. Финальные `applyQualityOnlyMovieSetup`/`setupMovieSeriesControls` затем перезаписывают state.
- **Данные preview:** озвучка (source/translationId/dubTitle/dubType), лестница качеств (если известна), сезон/серия/эпизоды/сезоны для сериала, rung hint (`pendingMoviePreviewAutoRungHint`: 1080p/720p и прочие предпочтительные ранги, нестандартные высоты вроде `462p`, `edl://`-лестницы; для `Auto`-only — без ранга). Для прямых источников с известной лестницей (Collaps/Turbo/VideoHub и др.) сразу видны выбранная озвучка и `Auto · <ранг>`; для Kodik-фильма до HLS-резолва честно `Auto` без выдуманного ранга; для сериала — сразу озвучка и сезон/серия. Ошибка/повтор резолва сохраняют preview.
- **Ограничения и тесты:** на реальном устройстве UI не проверялся (ADB не подключён); `PendingMoviePreviewTest` (11 тестов: rung hint 1080/720/462p/EDL/Auto-only, маппинг translationId для фильма/сериала/Kodik, сборка preview для фильма и сериала). Offline: Android — 834 теста, 0 ошибок, 7 skipped; desktop — 150 тестов, 0 ошибок, 3 skipped.

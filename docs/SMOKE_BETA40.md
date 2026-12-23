# Smoke 1.2.1-beta.40 (Android / TV / desktop)

Ручная проверка из корня репозитория. Debug-мост и CLI (`tools/kino_debug.py`) работают только на debug-сборке; в release их ожидаемо нет. Для release проверяются установка, UI и воспроизведение.

## 1. Установка

- [ ] Debug APK: `adb install -r .tmp-build/app/outputs/apk/debug/app-debug.apk` (или свежий из `app/build/outputs/apk/debug/app-debug.apk`) — приложение устанавливается и стартует без краша.
- [ ] Версия в приложении/логе — `1.2.1-beta.40` (`versionCode` 113); desktop-версия не менялась.
- [ ] В настройках открываются список источников и кнопка «Проверить все»; приложение не падает при запуске.

## 2. Filmix: привязка аккаунта (Android / desktop)

- [ ] «Настройки → Источники → Filmix»: статус «Аккаунт не привязан» и кнопка «Привязать Filmix».
- [ ] Нажать «Привязать Filmix»: диалог показывает 4-символьный код, инструкцию «Введите код на filmix.ac/consoles» и кнопки «Копировать код» / «Открыть сайт».
- [ ] Ввести код на `filmix.ac/consoles` в привязанном аккаунте Filmix (Android) и повторить сценарий на desktop — код и инструкция отображаются, polling идёт каждые ~5 с.
- [ ] Дождаться подтверждения: статус меняется на «Привязано: <login> (PRO)» / «Привязано: <login> (PRO+)» или «Привязано: <login>» без плана; в диалоге виден логин и `PRO`/`PRO+` (`proDate`, если пришёл).
- [ ] Закрыть диалог кнопкой «Готово»; в списке источников у Filmix отображается привязанный аккаунт и кнопка «Отвязать».
- [ ] Нажать «Отвязать»: статус возвращается к «Аккаунт не привязан», кнопка снова «Привязать Filmix»; `deviceId` не меняется (повторная привязка работает).
- [ ] Проверить ошибку привязки (например, без сети): диалог показывает понятное сообщение и кнопку «Повторить», приложение не падает.
- [ ] Без привязки в настройках источников health Filmix — `AUTH_REQUIRED` с сообщением «Требуется привязать аккаунт Filmix» и кнопкой привязки (не тупик); в логе нет токена и URL с токеном.

## 3. Filmix в кино-пикере и health

- [ ] После привязки открыть кино-пикер (например, «Матрица», 1999): Filmix запускается отдельно (таймаут 25 с), находит фильм и показывает озвучки/качества; воспроизведение стартует, выбор качества и озвучки работает.
- [ ] Проверить сериал (например, «Во все тяжкие»): Filmix показывает озвучки, сезоны/серии и лестницы качеств; переключение серии/озвучки работает.
- [ ] Без привязки Filmix в кино-пикере сразу возвращает пустой результат без зависания и сетевых ошибок; health-кнопка ведёт к привязке.
- [ ] Невалидный/отозванный токен (если воспроизводимо): health показывает «Привязка Filmix недействительна — привяжите аккаунт заново» и предлагает перепривязать аккаунт.

## 4. HentaiZ (18+) на устройстве

- [ ] Карточка `HentaiZ` в настройках источников не показывает «Требуется обновление»/`INCOMPATIBLE`; описание — «Хентай-источник: русские озвучки/сабы; новые видео на основном домене (может требовать VPN)».
- [ ] Health-проверка (кнопка «Проверить» и `python tools/kino_debug.py health --deep`) находит статью динамическим поиском и разбирает новый `allData`-плеер: ранние этапы `PASSED`, `TRANSLATIONS`/`EPISODES` OK.
- [ ] При включённом VPN (или доступном видеохосте `hentaiz.org`/`videos.hentaiz.org`) поток резолвится (до 720p) и воспроизводится.
- [ ] Без VPN health показывает `DEGRADED` с сообщением «Частично: поиск OK, медиаданные — таймаут сети» (`MEDIA_DATA:FAILED(READ_TIMEOUT)`), а не `INCOMPATIBLE`; приложение не зависает.

## 5. Live-аудит источников и Filmix probe

```powershell
$env:KINO_LIVE_AUDIT="1"
.\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.source.LiveSourceAuditTest" "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --no-build-cache --console=plain
```

- [ ] Открыть `app/build/reports/live-source-audit.json` (и таблицу в выводе): `summary.total=23` (23 активных источника в `PlaybackSources.ALL`, без legacy `VEOVEO`).
- [ ] Ожидаемая сводка (допустимы сетевые отклонения): `HEALTHY=12, DEGRADED=3 (SMARTHARD, TURBO, HENTAI_HENTAIZ), UNAVAILABLE=6 (COLLAPS — внешний 422 api.ortified.ws, VOIDBOOST, VIDEOCDN, 3 18+ таймаута), AUTH_REQUIRED=1 (FILMIX — аккаунт не привязан в live-прогоне), REGION_RESTRICTED=1 (HDREZKA), INCOMPATIBLE=0, UNKNOWN=0`.
- [ ] `VIDEOCDN` — `UNAVAILABLE` с сообщением «Недоступен: публичный API VideoCDN больше не работает»; `HENTAI_HENTAIZ` — `DEGRADED`, не `INCOMPATIBLE`; `FILMIX` без привязки — `AUTH_REQUIRED` (ожидаемо).
- [ ] Picker-пробы: 6 аниме-проб OK; `FILMIX` — `SKIPPED` (health `AUTH_REQUIRED`), `COLLAPS` — `SKIPPED` (внешний 422), Kodik kp=301 — `UNAVAILABLE`/`NO_MATCHING_RESULTS`.

```powershell
$env:KINO_FILMIX_LIVE="1"
# опционально для проверки профиля/resolve/потока:
# $env:KINO_FILMIX_TOKEN="<токен привязанного аккаунта>"
.\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.source.FilmixLiveProbeTest" "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --no-build-cache --console=plain
```

- [ ] Без `KINO_FILMIX_TOKEN`: `token_request` live — `status=ok`, длина `code=32`, `user_code=4`, `expire` присутствует; анонимный поиск «Матрица» — 12 результатов, найден id `1113` (1999, MOVIE); тест с токеном `skipped`, токены/URL не печатаются.
- [ ] С `KINO_FILMIX_TOKEN` (опционально, после привязки): профиль, `resolve` и range-запрос потока (`200/206`, непустое тело) проходят; в выводе нет токена и полного URL с токеном.
- [ ] Без `KINO_LIVE_AUDIT`/`KINO_FILMIX_LIVE` соответствующие тесты `skipped` и не блокируют обычный offline-прогон.

## 6. Автоматическая проверка

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.source.FilmixApiTest" --tests "hd.kinoshka.app.data.source.HentaiProvidersFixtureTest" --tests "hd.kinoshka.app.data.source.SourceHealthProbeAccuracyTest" "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --no-build-cache --console=plain
```

- [ ] Три набора проходят: `FilmixApiTest` (21 тест: 18 pure + 3 контрактных), `HentaiProvidersFixtureTest` (включая `article_new_player.html`), `SourceHealthProbeAccuracyTest` (Filmix `AUTH_REQUIRED`/невалидный токен/healthy/unknown; HentaiZ `DEGRADED`, не `INCOMPATIBLE`).
- [ ] Полный offline-прогон Android — 823 теста, 0 падений, 7 skipped (opt-in live); desktop — 150 тестов, 0 падений, 3 skipped; Rust parity выполняются, Rust не менялся.

## 7. Регрессии β31–β39

- [ ] Кратко пройти `docs/SMOKE_BETA39.md` (VideoCDN `UNAVAILABLE` с понятным сообщением, без ложной авторизации) и `docs/SMOKE_BETA38.md` (Shikimori, AniStar, AniLiberty, multi-title live-аудиты).
- [ ] Проверить `docs/SMOKE_BETA37.md` (live health, Kodik без зависаний) и базовое воспроизведение обычных источников/гостевой режим.

---

**Автоматически на устройстве не выполнялось (ADB-устройство не подключено) — требуется ручной прогон.**

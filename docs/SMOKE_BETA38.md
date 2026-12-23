# Smoke 1.2.1-beta.38 (Android / TV / desktop)

Ручная проверка из корня репозитория. Debug-мост и CLI (`tools/kino_debug.py`) работают только на debug-сборке; в release их ожидаемо нет. Для release проверяются установка, UI и воспроизведение.

## 1. Установка

- [ ] Debug APK: `adb install -r .tmp-build/app/outputs/apk/debug/app-debug.apk` (или свежий из `app/build/outputs/apk/debug/app-debug.apk`) — приложение устанавливается и стартует без краша.
- [ ] Версия в приложении/логе — `1.2.1-beta.38` (`versionCode` 111); desktop-версия не менялась.
- [ ] В настройках открываются список источников и кнопка «Проверить все»; приложение не падает при запуске.

## 2. Live-аудит источников с ПК

```powershell
$env:KINO_LIVE_AUDIT="1"
.\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.source.LiveSourceAuditTest" "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --no-build-cache --console=plain
```

- [ ] Открыть `app/build/reports/live-source-audit.json` (и таблицу в выводе): `summary` содержит `total=22`.
- [ ] `SHIKIMORI`, `ANILIBERTY`, `ANISTAR`, `KODIK`, `ANILIB`, `ANIXART` — `HEALTHY`.
- [ ] Все 6 аниме picker-проб — `OK` (проверочная пара — «Ковбой Бибоп» / алиас «Cowboy Bebop», `shikimori.id=1`).
- [ ] Пикер-проба Kodik kp=301 — `UNAVAILABLE`/`NO_MATCHING_RESULTS` (не `TIMEOUT`).
- [ ] `HDREZKA` — `REGION_RESTRICTED` (понятное сообщение про регион/VPN).
- [ ] Общая сводка в норме: `HEALTHY=12, DEGRADED=2 (SMARTHARD, TURBO), UNAVAILABLE=5 (в т.ч. Collaps — временный внешний 422 api.ortified.ws, VOIDBOOST, 3 18+ таймаута), REGION_RESTRICTED=1 (HDREZKA), AUTH_REQUIRED=1 (VIDEOCDN), INCOMPATIBLE=1 (HENTAI_HENTAIZ), UNKNOWN=0`; допустимы сетевые отклонения, в т.ч. Collaps 422 (транзиентный WAF/rate-limit, не баг парсера). Пикер-пробы: 9 `OK` / 1 ожидаемый `UNAVAILABLE` (Kodik kp=301) / 1 `SKIPPED` (Collaps из-за внешнего 422).
- [ ] Без `$env:KINO_LIVE_AUDIT` тот же тест `skipped` и не блокирует обычный прогон unit-тестов/CI.

## 3. Multi-title live-аудиты (opt-in)

```powershell
$env:KINO_LIVE_MULTI_AUDIT="1"
.\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.source.LiveAnimeMultiTitleAuditTest" --tests "hd.kinoshka.app.data.source.LiveMovieMultiTitleAuditTest" "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --no-build-cache --console=plain
```

- [ ] Отчёты созданы: `app/build/reports/live-anime-multi-title-audit.json` и `app/build/reports/live-movie-multi-title-audit.json`.
- [ ] Аниме (6 источников × 6 тайтлов): KODIK 6/6, ANIXART 6/6, ANILIB 5/6, ANILIBERTY 4/6, ANISTAR 4/6, SHIKIMORI 3/6; пустые — легитимное отсутствие/лицензия/неподдерживаемые внешние площадки, не таймауты.
- [ ] Shikimori: 3 доступных тайтла (Ковбой Бибоп, SAO, FMAB) `PLAYABLE` (HLS media 200 + сегмент 206); Наруто/Атака титанов/Тетрадь смерти — `EMPTY`.
- [ ] AniLiberty: Наруто (id 20) больше не подменяется Shippuden (id 1735) → быстрое `EMPTY` (~0.45 с); Атака титанов `EMPTY`; Ковбой Бибоп, Тетрадь смерти, SAO, FMAB — `PLAYABLE`.
- [ ] AniStar: Ковбой Бибоп, Атака титанов, SAO ТВ-1, FMAB — `PLAYABLE`; Наруто и Тетрадь смерти — честно `EMPTY` (без подмены на Shippuden 391–500 или фильм).
- [ ] Кино (9 источников + VEOVEO, 9 тайтлов): RUTUBE 9/9 `PLAYABLE`; COLLAPS 7/9 (внешний 422 и kp=332 — JVM-ограничение); VIDEOHUB 6/9; KODIK 3/9 (`332`, `42664`, `44386`) без таймаутов; ALLOHA 9/9 каталог/озвучки (`CATALOG_ONLY` в JVM); TURBO/VOIDBOOST/HDREZKA — `REGION_RESTRICTED`; VIDEOCDN — `ERROR`; VEOVEO — `DISABLED`; реальных багов movie-логики нет.
- [ ] Без `$env:KINO_LIVE_MULTI_AUDIT` оба теста `skipped`.

## 4. На устройстве/эмуляторе

- [ ] Shikimori: аниме-пикер показывает озвучки/эпизоды, видео запускается (HLS), переключение качества работает.
- [ ] AniLiberty: озвучки и эпизоды загружаются; для «Наруто» не показывается чужой сезон (Shippuden), при отсутствии тайтла источник быстро пустой.
- [ ] AniStar: показывает правильные тайтлы/сезоны (Ковбой Бибоп, Атака титанов, SAO ТВ-1, FMAB), не подменяет Наруто на Shippuden 391–500 и Тетрадь смерти на фильм; при наличии скрытого Kodik-плеера воспроизведение стартует через него.
- [ ] Кино-пикер: Kodik открывается быстро (не 38 секунд); Rutube/Collaps/VideoHub/Alloha доступны; при отсутствии тайтла в Kodik остальные источники не блокируются.
- [ ] HDREZKA / Turbo / Voidboost: понятное сообщение про регион/VPN, без бесконечного ожидания.
- [ ] Health в настройках источников соответствует live-аудиту (Shikimori/AniLiberty/AniStar/Kodik/AniLib/Anixart зелёные, HDREZKA — регион, Smarthard/Turbo — деградация/OK по сети).

```powershell
adb forward tcp:18765 tcp:18765
python tools/kino_debug.py health --deep
```

- [ ] `kino_debug.py health --deep` показывает те же статусы и сообщения (без URL/токенов), что и live-аудит.

## 5. Автоматическая проверка

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.source.SourceHealthProbeAccuracyTest" --tests "hd.kinoshka.app.data.source.AniStarNewPlayerTest" --tests "hd.kinoshka.app.data.source.ShikimoriFixtureTest" --tests "hd.kinoshka.app.data.source.AniLibertyFixtureTest" "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --no-build-cache --console=plain
```

- [ ] Юнит-тесты `SourceHealthProbeAccuracyTest`, `AniStarNewPlayerTest`, `ShikimoriFixtureTest`, `AniLibertyFixtureTest` проходят успешно.

## 6. Регрессии β31–β37

- [ ] Кратко пройти чек-лист `docs/SMOKE_BETA37.md` (AniLiberty API, Kodik без зависаний, health-тексты, live-скрипт) и `docs/SMOKE_BETA36.md` (Jellyfin, remote-config, SourceHealth v2, пассивный health).
- [ ] Проверить, что базовое воспроизведение обычных источников и гостевой режим не затронуты.

---

**Автоматически на устройстве не выполнялось (ADB-устройство не подключено) — требуется ручной прогон.**

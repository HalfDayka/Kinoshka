# Smoke 1.2.1-beta.37 (Android / TV / desktop)

Ручная проверка из корня репозитория. Debug-мост и CLI (`tools/kino_debug.py`) работают только на debug-сборке; в release их ожидаемо нет. Для release проверяются установка, UI и воспроизведение.

## 1. Установка

- [ ] Debug APK: `adb install -r .tmp-build/app/outputs/apk/debug/app-debug.apk` (или свежий из `app/build/outputs/apk/debug/app-debug.apk`) — приложение устанавливается и стартует без краша.
- [ ] Версия в приложении/логе — `1.2.1-beta.37` (`versionCode` 110); desktop-версия не менялась.
- [ ] В настройках открываются список источников и кнопка «Проверить все»; приложение не падает при запуске.

## 2. Live-аудит источников с ПК

```powershell
$env:KINO_LIVE_AUDIT="1"
.\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.source.LiveSourceAuditTest" "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --no-build-cache --console=plain
```

- [ ] Открыть `app/build/reports/live-source-audit.json` (и таблицу в выводе): `summary` содержит `total=22`.
- [ ] `ANILIBERTY` — `HEALTHY`, `KODIK` — `HEALTHY`; пикер-проба Kodik без `TIMEOUT` (ожидаемо `UNAVAILABLE`/`NO_MATCHING_RESULTS` для kp=301 или `OK`).
- [ ] `HDREZKA` — `REGION_RESTRICTED` (при VPN/без — сообщение про регион/VPN); остальные источники — по списку (в норме 12 HEALTHY, 3 DEGRADED, 4 UNAVAILABLE, 1 REGION_RESTRICTED, 1 AUTH_REQUIRED, 1 INCOMPATIBLE, 0 UNKNOWN; допустимы отклонения из-за сети/гео).
- [ ] `pickerProbes`: 10 `OK` / 1 ожидаемый `UNAVAILABLE` (Kodik kp=301, `NO_MATCHING_RESULTS`); нет `TIMEOUT`/`ERROR`.
- [ ] Без `$env:KINO_LIVE_AUDIT` тот же тест `skipped` и не блокирует обычный прогон unit-тестов/CI.
- [ ] `tools/check_anime_sources.ps1 -ShikimoriId 1 -AnimeTitle "Cowboy Bebop"` → запросы AniLiberty API (`api.anilibria.app`) возвращают 200.

## 3. На устройстве/эмуляторе

- [ ] Аниме-пикер: AniLiberty показывает озвучки и эпизоды (не пусто и не висит); Kodik, AniLib, AniStar, Anixart, Shikimori — по списку.
- [ ] Запуск эпизода AniLiberty: поток стартует, переключение озвучки/эпизода работает.
- [ ] Кино-пикер: Kodik открывается быстро (не 38 секунд); если тайтла нет в Kodik, остальные источники (Rutube/Collaps/Alloha/VideoHub) доступны.
- [ ] HDREZKA при VPN и без: понятное сообщение «Регион ограничен» (нужен VPN или прокси), без бесконечного ожидания.
- [ ] Health в настройках источников соответствует live-аудиту (Kodik/AniLiberty зелёные, HDREZKA — регион, Smarthard — деградация/OK по сети).

```powershell
adb forward tcp:18765 tcp:18765
python tools/kino_debug.py health --deep
```

- [ ] `kino_debug.py health --deep` показывает те же статусы и сообщения (без URL/токенов), что и live-аудит.

## 4. Автоматическая проверка

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.source.MovieSearchBudgetTest" --tests "hd.kinoshka.app.data.source.SourceHealthProbeAccuracyTest" "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --no-build-cache --console=plain
```

- [ ] Юнит-тесты `MovieSearchBudgetTest` и `SourceHealthProbeAccuracyTest` проходят успешно.

## 5. Регрессии β31–β36

- [ ] Кратко пройти чек-лист `docs/SMOKE_BETA36.md`: Jellyfin (прогресс из плеера, «Просмотрено», PiP), remote-config/`/health`, SourceHealth v2, пассивный health.
- [ ] Проверить, что базовое воспроизведение обычных источников и гостевой режим не затронуты.

---

**Автоматически на устройстве не выполнялось (ADB-устройство не подключено) — требуется ручной прогон.**

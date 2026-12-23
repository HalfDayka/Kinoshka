# Smoke 1.2.1-beta.39 (Android / TV / desktop)

Ручная проверка из корня репозитория. Debug-мост и CLI (`tools/kino_debug.py`) работают только на debug-сборке; в release их ожидаемо нет. Для release проверяются установка, UI и воспроизведение.

## 1. Установка

- [ ] Debug APK: `adb install -r .tmp-build/app/outputs/apk/debug/app-debug.apk` (или свежий из `app/build/outputs/apk/debug/app-debug.apk`) — приложение устанавливается и стартует без краша.
- [ ] Версия в приложении/логе — `1.2.1-beta.39` (`versionCode` 112); desktop-версия не менялась.
- [ ] В настройках открываются список источников и кнопка «Проверить все»; приложение не падает при запуске.

## 2. Live-аудит источников с ПК

```powershell
$env:KINO_LIVE_AUDIT="1"
.\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.source.LiveSourceAuditTest" "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --no-build-cache --console=plain
```

- [ ] Открыть `app/build/reports/live-source-audit.json` (и таблицу в выводе): `summary` содержит `total=22`.
- [ ] `VIDEOCDN` — `UNAVAILABLE` с сообщением «Недоступен: публичный API VideoCDN больше не работает» (stages `ENDPOINT:FAILED`, не `AUTH_REQUIRED`).
- [ ] В сводке `AUTH_REQUIRED=0`; `VIDEOCDN` входит в `UNAVAILABLE` (в норме `HEALTHY=12, DEGRADED=2, UNAVAILABLE=6, REGION_RESTRICTED=1, AUTH_REQUIRED=0, INCOMPATIBLE=1, UNKNOWN=0`; допустимы сетевые отклонения).
- [ ] Остальные источники не изменили классификацию: 401 на прочих источниках по-прежнему даёт `AUTH_REQUIRED`.
- [ ] Без `$env:KINO_LIVE_AUDIT` тот же тест `skipped` и не блокирует обычный прогон unit-тестов/CI.

## 3. На устройстве/эмуляторе

- [ ] Health в настройках источников (и `python tools/kino_debug.py health --deep`): карточка `VIDEOCDN` показывает статус недоступности и сообщение «Недоступен: публичный API VideoCDN больше не работает», а не «Требуется авторизация»; кнопок/подсказок для входа у VideoCDN нет.
- [ ] Описание VideoCDN в списке источников: «Источник закрыт: публичный API VideoCDN больше не работает; оставлен для истории».
- [ ] Кино-пикер: VideoCDN не предлагает авторизоваться и не блокирует остальные источники (Kodik/Rutube/Collaps/VideoHub/Alloha доступны).
- [ ] Остальные источники (Shikimori, AniLiberty, AniStar, Kodik, AniLib, Anixart, HDREZKA) работают как в β38.

```powershell
adb forward tcp:18765 tcp:18765
python tools/kino_debug.py health --deep
```

- [ ] `kino_debug.py health --deep` показывает те же статусы и сообщения (без URL/токенов), что и live-аудит.

## 4. Автоматическая проверка

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.source.SourceHealthProbeAccuracyTest" "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --no-build-cache --console=plain
```

- [ ] `SourceHealthProbeAccuracyTest` проходит: сбои VideoCDN (401/403/DNS/сеть/пустой parse) → `UNAVAILABLE`, не `AUTH_REQUIRED`; у других источников 401 → `AUTH_REQUIRED`.

## 5. Регрессии β31–β38

- [ ] Кратко пройти чек-лист `docs/SMOKE_BETA38.md` (Shikimori, AniLiberty, AniStar, multi-title live-аудиты) и `docs/SMOKE_BETA37.md` (live health, Kodik без зависаний).
- [ ] Проверить, что базовое воспроизведение обычных источников и гостевой режим не затронуты.

---

**Автоматически на устройстве не выполнялось (ADB-устройство не подключено) — требуется ручной прогон.**

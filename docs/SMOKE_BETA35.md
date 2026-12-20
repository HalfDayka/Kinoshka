# Smoke 1.2.1-beta.35 (Android / TV / desktop)

Ручная проверка из корня репозитория. Debug-мост и CLI (`tools/kino_debug.py`) работают только на debug-сборке; в release их ожидаемо нет. Для release проверяются установка, UI и воспроизведение.

## 1. Установка

- [ ] Debug APK: `adb install -r .tmp-build/app/outputs/apk/debug/app-debug.apk` (или свежий из `app/build/outputs/apk/debug/app-debug.apk`) — приложение устанавливается и стартует без краша.
- [ ] Версия в приложении/логе — `1.2.1-beta.35` (`versionCode` 108); desktop-версия не менялась.
- [ ] «Настройки → Jellyfin»: без сохранённой сессии показывается экран входа; с сохранённой — библиотека.

## 2. Jellyfin (нужен локальный Jellyfin-сервер в той же сети)

- [ ] Библиотека: у фильмов и сериалов показываются постеры 56×80 (через `JellyfinApi.imageUrl`), при отсутствии тега — буквенный placeholder без битой картинки.
- [ ] Сериал → сезоны → эпизоды: у эпизодов тоже есть постеры, прогресс/«Просмотрено» и кнопка отметки.
- [ ] «Загрузить ещё» на сервере с >60 фильмами/сериалами (если такого нет — проверить на сервере с большим каталогом и отметить): кнопка появляется при наличии следующей страницы, догружает элементы с append без дублей.
- [ ] Конец списка: при достижении `TotalRecordCount` или неполной странице кнопка «Загрузить ещё» исчезает; если сервер не отдаёт `TotalRecordCount` — отметить поведение по полной/неполной странице.
- [ ] Ошибка догрузки следующей страницы (остановить сервер) → карточка/«Повторить» без потери уже загруженного списка.
- [ ] Прогресс/«Просмотрено» из `UserData`: у частично просмотренного фильма/эпизода виден прогресс и позиция (`MM:SS` / `H:MM:SS`), у просмотренного — отметка «Просмотрено».
- [ ] После перезапуска приложения прогресс и отметки сохраняются (данные приходят с сервера из `UserData`).
- [ ] Кнопка отметки просмотра: нажать на фильме/эпизоде → состояние меняется локально без перезагрузки списка; повторный запрос для того же id не дублируется.
- [ ] Ошибка отметки (401/сеть — остановить сервер или испортить токен) → баннер ошибки, список и остальные элементы не ломаются.
- [ ] Перезапуск приложения с зашифрованным токеном: после входа и перезапуска сессия сохраняется, если Android Keystore доступен; в `SharedPreferences` лежит `enc:v1:…`, а не plaintext (fallback plaintext — только при ошибке Keystore, отметить на устройстве).
- [ ] Повреждённый токен: при подмене `access_token` на битый `enc:v1:…` приложение не падает и показывает экран входа.
- [ ] Direct Play: запуск фильма/эпизода идёт на LAN-адрес `/Videos/{id}/stream?static=true` с заголовком `X-Emby-Token`, без stream-proxy; воспроизведение стартует.
- [ ] «Выйти» очищает сессию; Back из сериала возвращает к каталогу, из каталога — в настройки.

## 3. Remote config (эксперимент, debug APK)

```powershell
adb forward tcp:18765 tcp:18765
python tools/kino_debug.py remote-config
python tools/kino_debug.py health
```

- [ ] `remote-config`: по умолчанию `active: false`, `generation: null`, `issuedAtMs: null`, `expiresAtMs: null`, `minAppVersionCode: null`.
- [ ] `disabledSources: []`, `endpointOverrideKeys: []`, `healthTimeoutMs: null`, `expiresInMs: null`, `hasCachedFile` соответствует наличию кэша.
- [ ] В выводе `remote-config` нет подписи, payload и URL (18+ источники в `disabledSources` маскируются как `18+`).
- [ ] Без публичного ключа конфигурация не применяется: сеть за конфигом не ходит, список источников и поведение приложения не меняются.
- [ ] `health` по-прежнему работает; `/health` в debug-мосте использует `healthTimeoutMs` активной конфигурации, а без конфига таймаут не изменился (8 с).
- [ ] Отметить: публичный ключ и сетевая загрузка не подключены; `isSourceDisabled`/`effectiveTimeoutMs` проверяются юнит-тестами `RemoteConfigHealthTest`.
- [ ] Отключённые конфигом источники (`DISABLED` без сети/сброса предохранителя, `VEOVEO` отдельно) — проверить юнит-тестами, не ручным UI.

## 4. Скрипты проверки и релиза

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify.ps1 -SkipTests -SkipBuild
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\release.ps1 -SkipTests -SkipBuild -NotesPath .\release-notes-beta34.md
```

- [ ] `verify.ps1 -SkipTests -SkipBuild` → `OK` (без ложного падения на `check-player-core.ps1` из-за пустого `$LASTEXITCODE`).
- [ ] `release.ps1 -SkipTests -SkipBuild -NotesPath .\release-notes-beta34.md` (или `.\release-notes-beta35.md`) — dry-run находит APK/MSI в `.tmp-build`/стандартных `build`-путях (`Resolve-NewestArtifact`) без ручного копирования.
- [ ] Dry-run печатает SHA-256 артефактов; внешний Gradle init-скрипт не требуется.
- [ ] Если артефакты ещё не собраны — проверить, что скрипты без `-SkipBuild` собирают их и выбирают самый свежий файл из двух путей.

## 5. Регрессии β31–β34

- [ ] Кратко пройти чек-лист `docs/SMOKE_BETA34.md`: SourceHealth v2 по всем 22 источникам, deep-пробы, 18+ маскировка, пассивный health.
- [ ] Jellyfin вход/ошибки/сериалы/выход, remote-config/`/health`, playback Direct Play и источники.

---

**Автоматически на устройстве не выполнялось (ADB-устройство не подключено) — требуется ручной прогон.**

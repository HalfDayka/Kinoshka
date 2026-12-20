# Smoke 1.2.1-beta.36 (Android / TV / desktop)

Ручная проверка из корня репозитория. Debug-мост и CLI (`tools/kino_debug.py`) работают только на debug-сборке; в release их ожидаемо нет. Для release проверяются установка, UI и воспроизведение.

## 1. Установка

- [ ] Debug APK: `adb install -r .tmp-build/app/outputs/apk/debug/app-debug.apk` (или свежий из `app/build/outputs/apk/debug/app-debug.apk`) — приложение устанавливается и стартует без краша.
- [ ] Версия в приложении/логе — `1.2.1-beta.36` (`versionCode` 109); desktop-версия не менялась.
- [ ] «Настройки → Jellyfin»: без сохранённой сессии показывается экран входа; с сохранённой — библиотека.

## 2. Jellyfin: прогресс из плеера и «Просмотрено» (нужен локальный Jellyfin-сервер)

- [ ] Вход в Jellyfin, запуск фильма и эпизода сериала: воспроизведение стартует как раньше (Direct Play).
- [ ] Пауза или уход приложения в фон во время просмотра (`onPause`, плеер не закрывается) → уходит `POST /Sessions/Playing/Progress` с `IsPaused = true`; после возврата в Jellyfin у тайтла видна позиция/«Продолжить» с этого места.
- [ ] Выход из плеера (`onStop`) → уходит `POST /Sessions/Playing/Stopped`; позиция сохраняется на сервере (проверить в другом клиенте/веб-интерфейсе Jellyfin).
- [ ] Сворачивание плеера в PiP (и переход в PiP) не отправляет stopped, воспроизведение продолжается; stopped уходит только при реальном уходе с экрана.
- [ ] Досмотр до порога/до конца → `markPlayed` ставит «Просмотрено» в Jellyfin; после перезагрузки библиотеки/эпизодов в UI тоже отображается «Просмотрено».
- [ ] Переключение на другой тайтл из плеера → stopped старого item с его позицией, новый item начинает учёт заново.
- [ ] Повторная пауза на той же позиции не шлёт дубль progress (порог ~1 с), а остановка на той же позиции не дублирует stopped.
- [ ] Поворот/смена конфигурации экрана не отправляет stopped (`isChangingConfigurations`), а закрытие Activity (`isFinishing`) отправляет финальный stopped до очистки mpv.
- [ ] Ошибка сети или неверный токен → в `AppDiagnostics` (events) только короткое событие `jellyfin progress ... failed: ...` без URL и токена; приложение и воспроизведение не падают.
- [ ] Не-Jellyfin источник (обычный фильм/аниме звукозапись) не отправляет запросов к Jellyfin (проверить по отсутствию событий/запросов).
- [ ] Отметить ограничения: `onResume` не шлёт `IsPaused = false`, периодического progress во время проигрывания нет — это ожидаемо для β36.

## 3. Remote config (эксперимент, debug APK)

```powershell
adb forward tcp:18765 tcp:18765
python tools/kino_debug.py remote-config
```

- [ ] По умолчанию (без `REMOTE_CONFIG_PUBLIC_KEY`): `remote-config` → `active: false`, `generation: null`, `hasCachedFile: false` (или соответствует кэшу); в логах нет запросов за конфигом.
- [ ] Сборка с ключом: `.\gradlew.bat :app:assembleDebug "-PREMOTE_CONFIG_PUBLIC_KEY=<base64 DER SubjectPublicKeyInfo / PEM>" "-PREMOTE_CONFIG_URL=https://..."` (или через `local.properties`/env) и доступном URL.
- [ ] Валидный подписанный envelope применяется в фоне после старта; `python tools/kino_debug.py remote-config` → `active: true`, заполнены `generation`, `healthTimeoutMs`, `disabledSources` (и `endpointOverrideKeys`, если заданы).
- [ ] Битая подпись или истёкший envelope → конфигурация не применяется, остаётся last-known-good/кэш; при наличии прежнего валидного конфига он сохраняется и после перезапуска приложения.
- [ ] В логах обновления только короткий итог (`applied generation=...`, `skipped`/`failed: reason`), без тела, подписи, payload, ключей и URL.
- [ ] Без ключа сеть за конфигом не используется (по умолчанию `REMOTE_CONFIG_PUBLIC_KEY=""`, доставка выключена).
- [ ] В выводе `remote-config` нет подписи, payload и URL; 18+ источники в `disabledSources` маскируются как `18+`.
- [ ] `endpointOverrides` по-прежнему работают только для Shikimori API/web, `disabledSources`/`healthTimeoutMs` — из β35.

## 4. Регрессии β31–β35

- [ ] Кратко пройти чек-лист `docs/SMOKE_BETA35.md`: Jellyfin (постеры, пагинация, прогресс из `UserData`, отметка, Keystore, Direct Play), remote-config/`/health`, SourceHealth v2, пассивный health.
- [ ] Проверить, что базовое воспроизведение обычных источников и гостевой режим не затронуты.

## 5. Автоматическая проверка

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.source.RemoteConfigUpdaterTest" --tests "hd.kinoshka.app.data.jellyfin.JellyfinProgressHookTest" "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --no-build-cache --console=plain
```

- [ ] Юнит-тесты `RemoteConfigUpdaterTest` и `JellyfinProgressHookTest` проходят успешно.

---

**Автоматически на устройстве не выполнялось (ADB-устройство не подключено) — требуется ручной прогон.**

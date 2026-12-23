# Smoke 1.2.1-beta.41 (Android / TV / desktop)

Ручная проверка из корня репозитория. Debug-мост и CLI (`tools/kino_debug.py`) работают только на debug-сборке; в release их ожидаемо нет. Для release проверяются установка, UI и воспроизведение.

## 1. Установка

- [ ] Debug APK: `adb install -r .tmp-build/app/outputs/apk/debug/app-debug.apk` (или свежий из `app/build/outputs/apk/debug/app-debug.apk`) — приложение устанавливается и стартует без краша.
- [ ] Версия в приложении/логе — `1.2.1-beta.41` (`versionCode` 114); desktop-версия не менялась.
- [ ] `adb shell dumpsys package hd.kinoshka.app.debug | findstr versionCode` — `114`.

## 2. PENDING_MOVIE preview: запуск из кино-пикера

- [ ] Прямой источник с известной лестницей (Collaps/Turbo/VideoHub), фильм: запуск из кино-пикера — с первого кадра контролов плеера видна выбранная озвучка и `Auto · <ранг>` (например, `Auto · 462p`).
- [ ] В этот момент НЕ появляются общий заголовок «название фильма + Auto» и «HD Auto» без ранга; после фонового резолва UI не «прыгает» на другую озвучку/качество.
- [ ] Kodik-фильм: сразу показывается правильная выбранная озвучка; ранг появляется после HLS-резолва, без промежуточного «название фильма + Auto» и «HD Auto».
- [ ] Сериал (прямой источник/Kodik): сразу видны выбранная озвучка и сезон/серия; после резолва серии/озвучки не сбрасываются.
- [ ] Ошибка резолва и повтор (retry): preview сохраняет выбранную озвучку/сезон, сообщение об ошибке отображается корректно, приложение не падает.
- [ ] EDL-поток (Collaps) и нестандартная высота (`462p`): ранг в `Auto · <ранг>` соответствует выбранной лестнице.

## 3. Автоматическая проверка

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests "hd.kinoshka.app.data.model.PendingMoviePreviewTest" "-Pkino.rust.skip=true" "-Pmpvox.rust.skip=true" "-Pmpvox.rust.require=false" --no-build-cache --console=plain
```

- [ ] `PendingMoviePreviewTest` проходит (11 тестов: rung hint 1080/720/462p/EDL/Auto-only, маппинг translationId для фильма/сериала/Kodik, сборка preview).
- [ ] Полный offline-прогон Android — 834 теста, 0 ошибок, 7 skipped; desktop — 150 тестов, 0 ошибок, 3 skipped.

## 4. Регрессии β31–β40

- [ ] Кратко пройти `docs/SMOKE_BETA40.md` (Filmix привязка/пикер, HentaiZ 18+) и `docs/SMOKE_BETA39.md` (VideoCDN `UNAVAILABLE` без ложной авторизации).
- [ ] Базовое воспроизведение обычных источников, гостевой режим и desktop не сломаны.

---

**Автоматически на устройстве не выполнялось (ADB-устройство не подключено) — требуется ручной прогон.**

# Playbook: desktop JNA и упаковка

Цель: собрать ПК-версию с Rust-ядром, проверить окно и packaged-дистрибутив.

## Запуск и сборка

```powershell
.\gradlew.bat :desktopApp:run
.\gradlew.bat :desktopApp:createDistributable
.\gradlew.bat :desktopApp:packageMsi
```

Дистрибутив: `desktopApp/build/compose/binaries/main/app/Kinoshka/`.
MSI: `desktopApp/build/compose/binaries/main/msi/Kinoshka-1.1.10.msi`.
Внутри — `Kinoshka.exe`, runtime и `app/desktopApp-*.jar`, в jar лежит
`native/windows-x64/kino_core.dll`. `Kinoshka.exe` берёт версию/иконку из
`nativeDistributions` в `desktopApp/build.gradle.kts`.

## Что проверять

1. `[Kino] Rust core подключён: ...` при старте.
2. Шапка TV-дизайна: кнопка fullscreen (только desktop, на Android её нет),
   F11 — вход/выход, Esc — выход.
3. Размер/позиция окна сохраняются в
   `%USERPROFILE%\.kino-desktop\window.properties`; окно за пределами
   мониторов центрируется.
4. Закрытие окна завершает процесс (в т.ч. packaged), а не оставляет
   `Kinoshka.exe` в диспетчере задач.
5. `Kinoshka.exe` → Свойства: ProductName/FileVersion/CompanyName/иконка.

## Локальный smoke без резолверов

```powershell
$env:KINO_PLAYER_URL = "file:///C:/Temp/opencode/kino-tracks.mkv"
$env:KINO_PLAYER_TITLE = "Track Test"
.\gradlew.bat :desktopApp:run
```

Открывает файл напрямую в Rust-плеере; удобно проверять дорожки/субтитры.
Убрать переменные после запуска.

## Автоматизация окна

`agent-desktop` (Vercel Labs) читает accessibility tree:

```powershell
agent-desktop list-windows
agent-desktop move-window --window-id <id> --x 180 --y 140
agent-desktop resize-window --window-id <id> --width 1360 --height 840
agent-desktop click '@<snapshot>:e5'   # кнопка заголовка
```

Важно: Compose Desktop рисует UI в Skiko-canvas, поэтому accessibility-tree
видит только нативное окно/заголовок, но не кнопки внутри приложения. Для
внутренних элементов используйте скриншоты + координаты, для окон — UIA.

## Грабли

- JNA на Windows: путь к DLL только с прямыми слешами или экранированными
  `\\`; строка `D:\...` в `local.properties` съедается как escape.
- `-Pkino.rust.skip=true` отключает Rust; тесты native автоматически
  пропускаются (`Assume`), Kotlin-фолбэк остаётся.
- При закрытии окна OkHttp/корутины держат non-daemon потоки. Не вызывайте
  `exitProcess(0)` сразу: `PlayerScreen.flush` живёт в `onDispose`. Сначала
  `exitApplication()`, затем daemon-watchdog: через ~3 с `halt(0)`, только
  если JVM ещё жива.
- Compose 1.12: `placement = Maximized` не снимает native fullscreen.
  Выход из fullscreen — всегда через `Floating`, и только потом (отдельным
  шагом) `Maximized`; иначе окно застревает в fullscreen.
- `close-app`/WM_CLOSE иногда не доставляются jpackage-окну через
  автоматизацию; Alt+F4 и клик по нативной кнопке закрытия работают.
- MSI/WiX пишет `description` в базу с code page 1252. Кириллица и `—`
  дают `LGHT0311` и exit code 311; метаданные установщика держите ASCII,
  русский UI приложения это не затрагивает.

## Критерии готовности

- [ ] `:desktopApp:test` зелёный, parity native/Kotlin проходит.
- [ ] `:desktopApp:createDistributable` собирается.
- [ ] Packaged exe стартует и подхватывает bundled DLL.
- [ ] Окно восстанавливает геометрию после перезапуска.
- [ ] Fullscreen/Esc работают, процесс завершается по закрытию.
- [ ] Версия/иконка/вендор видны в свойствах exe.

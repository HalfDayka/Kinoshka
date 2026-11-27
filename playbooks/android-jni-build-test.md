# Playbook: Android JNI, сборка и release-smoke

Цель: собрать `libkino_core.so`, проверить JNI на устройстве и убедиться, что
R8 не сломал native-путь в release APK.

## Требования

- Android NDK (Gradle берёт последний из `$SDK/ndk`).
- `cargo-ndk` в PATH и targets:
  `aarch64-linux-android`, `armv7-linux-androideabi`.
- `local.properties`: `sdk.dir=...`.

Проверка окружения:

```powershell
.\gradlew.bat rustDoctor
```

## Сборка

```powershell
.\gradlew.bat :app:cargoNdkBuild
.\gradlew.bat :app:assembleDebug
```

`.so` попадают в `app/build/generated/rustJniLibs/{arm64-v8a,armeabi-v7a}`.
Если cargo/cargo-ndk/NDK нет, задача **пропускается** с предупреждением, APK
собирается на Kotlin-фолбэке. Для CI, где пропуск недопустим:

```powershell
.\gradlew.bat :app:assembleRelease "-Pkino.rust.require=true"
```

## Инструментальный тест

```powershell
.\gradlew.bat :app:assembleDebugAndroidTest
adb -s <device> install -r app\build\outputs\apk\debug\app-debug.apk
adb -s <device> install -r app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
adb -s <device> shell am instrument -w `
  -e class hd.kinoshka.app.AndroidRustCoreTest `
  hd.kinoshka.app.test/androidx.test.runner.AndroidJUnitRunner
```

## Android TV / эмулятор (debug x86)

Release остаётся ARM-only. Для TV-эмулятора с x86:

```powershell
rustup target add i686-linux-android
.\gradlew.bat :app:assembleDebug "-Pkino.debugAbi=x86"
adb -s emulator-5554 install -r app\build\outputs\apk\debug\app-debug.apk
adb -s emulator-5554 shell am start -n hd.kinoshka.app/.MainActivity
```

`-Pkino.debugAbi=x86_64` — для x86_64-эмулятора. Свойство меняет и ABI-фильтр
APK, и список целей `cargo ndk`; без него release/debug собираются под
`arm64-v8a` + `armeabi-v7a`. Проверено на AVD `Television_4K` (android-tv,
API 36, x86): шапка, карточка, выбор серии, `KinoRustCore` загружается.

## Release-smoke после R8

1. Соберите `:app:assembleRelease`, установите APK (подпись release).
2. Проверьте, что JNI-класс и методы не переименованы:

```powershell
D:\Android\Sdk\cmdline-tools\latest\bin\apkanalyzer.bat dex packages `
  app\build\outputs\apk\release\app-release.apk |
  Select-String "AndroidRustCore|nativeShiki|nativeTurbo"
```

3. Запустите приложение и проверьте лог:

```powershell
adb logcat -c
adb shell am start -n hd.kinoshka.app/.MainActivity
adb logcat -d | Select-String "KinoRustCore"
```

Ожидаемо: `Rust core подключён (turbo-разбор + Shiki index)`.

## Грабли

- **R8**: без `-keep class ...AndroidRustCore { *; }` и
  `-keepclasseswithmembernames class * { native <methods>; }` JNI-символы
  перестанут совпадать, и приложение молча уйдёт в Kotlin-фолбэк.
- Имя JNI-функции должно точно совпадать с package/class/method:
  `Java_hd_kinoshka_app_data_source_AndroidRustCore_nativeShikiCreate`.
- `cargo ndk` собирает только выбранные ABI; x86_64 для эмулятора добавляется
  отдельно.
- Не логируйте содержимое Shiki-запросов и пользовательские данные.

## Критерии готовности

- [ ] `rustDoctor` показывает cargo, cargo-ndk, NDK и targets.
- [ ] Debug instrumentation проходит.
- [ ] Release APK содержит `.so` для arm64-v8a и armeabi-v7a.
- [ ] В release log есть сообщение о подключении Rust core.
- [ ] `-Pkino.rust.require=true` падает с понятной ошибкой без тулчейна.

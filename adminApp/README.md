# Kinoshka Admin

Приватное Android-приложение для просмотра телеметрии Kinoshka. Токен админки
вшивается в `BuildConfig.ADMIN_TOKEN` при сборке и в интерфейсе не показывается.

## Сборка

Токен берётся из `local.properties` (файл в `.gitignore`), из Gradle property
`KINOSHKA_ADMIN_TOKEN` или из переменной окружения с тем же именем:

```properties
KINOSHKA_ADMIN_TOKEN=...
```

```powershell
.\gradlew.bat :adminApp:assembleRelease
```

APK: `adminApp/build/outputs/apk/release/adminApp-release.apk`.

## Установка

```powershell
adb install -r adminApp/build/outputs/apk/release/adminApp-release.apk
```

## Важно

- APK содержит встроенный токен: не публиковать его и не передавать другим.
- При утечке APK сменить `KINOSHKA_ADMIN_TOKEN` на сервере и пересобрать приложение.
- Адрес API по умолчанию: `https://kinoshka.tw1.su/kinoshka/api/v1/stats`.
  Переопределяется через `KINOSHKA_ADMIN_STATS_URL` в `local.properties`.

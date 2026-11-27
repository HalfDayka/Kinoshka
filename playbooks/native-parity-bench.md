# Playbook: parity и бенчмарк native/Kotlin

Цель: доказать, что Rust-путь даёт тот же результат и реальный выигрыш, а не
просто «собрался».

## Правила замера

1. Один и тот же вход для native и Kotlin; реальные данные приветствуются.
2. Прогрев 3–5 итераций (JIT, кэши, page faults).
3. Замер 10–20 итераций; сравнивайте среднее/медиану, не один запуск.
4. Перед Kotlin-замером **отключите native-провайдер**, иначе Kotlin-путь
   снова уйдёт в native.
5. Фиксируйте машину/устройство, версию Rust/JDK и размер данных.

## Где лежат эталоны

- `desktopApp/src/test/kotlin/.../RustCoreBenchmarkTest.kt` — turbo.
- `desktopApp/src/test/kotlin/.../ShikiIndexBenchmarkTest.kt` — Shiki parity.
- `app/src/androidTest/.../AndroidRustCoreTest.kt` — JNI на устройстве.
- `rust/src/*/tests` — unit-тесты парсера/матчинга.

## Команды

```powershell
cd rust
cargo run --release --example bench
cd ..
.\gradlew.bat :desktopApp:test --tests "*RustCoreBenchmarkTest*" --info
.\gradlew.bat :desktopApp:test --tests "*ShikiIndexBenchmarkTest*" --info
.\gradlew.bat :app:testDebugUnitTest
```

Полная проверка ядра:

```powershell
.\gradlew.bat rustCheck
```

## Parity

Сравнивайте нормализованный результат целиком:

- turbo: title, label, порядок и URL качеств;
- Shiki: список `entryIds` и уровень совпадения (`full`/`partial`);
- ошибки: пустой вход, мусор, отсутствующие поля, не-UTF8.

Если native вернул `null`, вызывающий код обязан попробовать Kotlin-путь.
Пустой список — валидный результат «ничего не найдено», не ошибка.

## Критерии готовности

- [ ] Parity на реальном наборе (не только 2–3 синтетических строки).
- [ ] Бенчмарк воспроизводим; цифры записаны в `rust/README.md`.
- [ ] Нет регрессии по памяти/времени на типичном размере.
- [ ] При отключённом Rust все тесты проходят на Kotlin-фолбэке.

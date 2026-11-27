# Playbook: перенос модуля в Rust

Цель: перенести платформенно-нейтральный hot path в `rust/kino-core`, не потеряв
Kotlin-фолбэк и не сломав Android/desktop.

## 1. Замер до порта

1. Найдите полный путь вызова (не только парсер): сеть, JSON, аллокации.
2. Замерьте Kotlin-путь на реальных данных: 3 прогрева + 10–20 итераций.
3. Оцените долю FFI: если операция < ~50 мкс и вызывается редко, порт не нужен.
4. Зафиксируйте цифры в `rust/README.md` (таблица «было/стало»).

## 2. Контракт

- C ABI: примитивы, `*const c_char`/`*mut u8`, opaque handle.
- Сложные структуры: компактный little-endian формат или JSON для отладки.
- Для горячего JVM-пути — бинарный формат, без JSON-энкодинга.
- Паника не пересекает FFI: `catch_unwind`, `null`/`0` = ошибка.
- Строки — UTF-8; JNA: `Library.OPTION_STRING_ENCODING = "UTF-8"`.
- Handle освобождается явно (`*_free`); в Kotlin — `close()`/`use`.

## 3. Реализация

1. `rust/src/<module>.rs`: чистые функции + unit-тесты на краевые случаи.
2. `rust/src/lib.rs`: тонкие `extern "C"` обёртки; никакой логики в них.
3. JNI-обёртки (`jni_bridge.rs`) — только если Android идёт через JNI.
4. Kotlin: провайдер (`object XxxNative`) + полный Kotlin-фолбэк.
5. Провайдер ставится в `KinoApplication.onCreate()` (Android) или
   `DesktopRustCore.install()` (desktop) до первых вызовов.

## 4. Проверка

```powershell
cd rust
cargo test --release
cargo clippy --release --all-targets -- -D warnings
cargo clippy --release --features jni --all-targets -- -D warnings
```

Parity: один и тот же вход прогоняется native и Kotlin; сравните **всю**
структуру ответа, а не только количество. Для недетерминированных источников
сравнивайте нормализованный результат.

## 5. Критерии готовности

- [ ] Kotlin-фолбэк остался и покрыт тестом.
- [ ] Native-путь проверен на реальном устройстве/ПК.
- [ ] Parity-тест на реальных данных (не только синтетике).
- [ ] Бенчмарк показывает выигрыш или отсутствие регрессии.
- [ ] `catch_unwind`, освобождение handle, UTF-8 проверены.
- [ ] Обновлены `rust/README.md` и общий план.

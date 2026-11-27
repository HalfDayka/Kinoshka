package hd.kinoshka.app.data.source

/**
 * Мост к нативной (Rust) реализации разбора turbo-конфигов.
 *
 * Kotlin-реализация в [DdbbStreamResolver] остаётся полным фолбэком: провайдеры
 * выставляются только на тех платформах, где нативная библиотека собрана и
 * загружена (сейчас — desktop; Android подключится тем же C ABI через NDK).
 * `null` от провайдера означает «нативного пути нет / он упал», пустой список —
 * «нечего разобрать». В обоих случаях вызывающий код проверяет Kotlin-путём:
 * нативный парсер ускоряет успешный разбор, но не становится единственной
 * точкой отказа.
 */
object DdbbTurboNative {
    /** Разобранные записи: title, t1-метка, упорядоченная лестница качеств. */
    data class Entry(
        val rawTitle: String,
        val label: String?,
        val ladder: List<Pair<String, String>>
    )

    @Volatile
    var windowProvider: ((String) -> String?)? = null
    @Volatile
    var entriesProvider: ((String) -> List<Entry>?)? = null
    @Volatile
    var qualitiesProvider: ((String) -> List<Pair<String, String>>?)? = null
}

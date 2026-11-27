package hd.kinoshka.app.data.streamproxy

/**
 * Мост к нативному Rust stream-прокси (C ABI / JNI).
 *
 * Провайдер ставит платформенный загрузчик ядра: на desktop — DesktopRustCore,
 * на Android — AndroidRustCore (позже). Владелец [Delegate] — StreamProxy: он
 * закрывает делегат при остановке. Если провайдер не установлен, приложение
 * работает напрямую, как раньше.
 */
object StreamProxyNative {
    interface Delegate : AutoCloseable {
        /** База listener'а, например `http://127.0.0.1:45678`. */
        val baseUrl: String

        /**
         * Регистрирует upstream и возвращает локальный `/s/<id>` URL.
         * `headersJson` — JSON-объект строк или null. null — регистрация не удалась.
         *
         * Может вызываться конкурентно с [close] (например, из shutdown hook).
         * Реализация обязана сериализовать FFI и освобождение handle: close не
         * должен освободить handle, пока register ещё внутри вызова.
         */
        fun register(url: String, headersJson: String?): String?

        /**
         * Удаляет маршрут по id, `/s/<id>` или полному proxy URL.
         *
         * Default no-op: делегат без native-unregister (например, старый
         * Android-провайдер) продолжает работать, а Rust сам подчищает маршруты
         * по TTL/cap. Ошибки реализации не должны ломать воспроизведение —
         * вызывающий оборачивает вызов в runCatching.
         */
        fun unregister(idOrUrl: String) = Unit

        /** Останавливает сервер и освобождает handle; реализация идемпотентна. */
        override fun close() = Unit
    }

    interface Provider {
        /** Запускает прокси на `host:port`; `port = 0` — эфемерный. */
        fun start(host: String, port: Int): Delegate?
    }

    @Volatile
    var provider: Provider? = null
}

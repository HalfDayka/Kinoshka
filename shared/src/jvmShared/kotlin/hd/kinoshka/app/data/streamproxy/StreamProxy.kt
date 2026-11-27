package hd.kinoshka.app.data.streamproxy

import com.google.gson.JsonObject

/**
 * Process-global фасад над Rust stream-прокси.
 *
 * Первый инкремент включается только для `http(s)` HLS-плейлистов (`.m3u8`),
 * к которым приложены заголовки провайдера: прокси сам подставляет Referer/UA
 * и переписывает вложенные URI. Всё остальное (mp4, `edl://`, `file://`,
 * потоки без заголовков, extensionless HLS) идёт напрямую, как раньше.
 *
 * Любая проблема native-слоя (нет провайдера, нет символа, паника, ошибка
 * регистрации) даёт direct-фолбэк без исключений. Регистрации кешируются по
 * паре `url + headers`, поэтому повторные запуски одного потока не плодят
 * маршруты в Rust. Кеш — LRU на [MAX_REGISTRATIONS] записей: при переполнении
 * самый старый маршрут вытесняется и явно удаляется в native-слое.
 */
object StreamProxy {
    data class LoadTarget(
        val url: String,
        val headers: Map<String, String>,
        /** true — URL ведёт на локальный прокси, headers уже не нужны клиенту. */
        val proxied: Boolean,
    )

    private const val PROXY_HOST = "127.0.0.1"
    private const val PROXY_PORT = 0
    private const val MAX_REGISTRATIONS = 128

    private var delegate: StreamProxyNative.Delegate? = null
    private var startAttempted = false
    private var closed = false
    private var hookInstalled = false

    /** access-order: чтение существующей записи делает её самой свежей. */
    private val registrations = LinkedHashMap<String, String>(MAX_REGISTRATIONS, 0.75f, true)

    /**
     * Возвращает цель для mpv. [forceHls] разрешает прокси для extensionless
     * HLS, когда тип потока известен вызывающему.
     */
    @Synchronized
    fun prepare(
        url: String,
        headers: Map<String, String>,
        forceHls: Boolean = false,
    ): LoadTarget {
        val direct = LoadTarget(url, headers, proxied = false)
        if (headers.isEmpty()) return direct
        if (!isHlsUrl(url, forceHls)) return direct
        if (isDisabled()) return direct

        return try {
            val active = startLocked() ?: return direct
            val headersJson = headersJson(headers)
            val key = url + '\u0000' + headersJson
            val registered = registrations[key] ?: run {
                val created = active.register(url, headersJson)
                if (created.isNullOrBlank()) return direct
                rememberLocked(active, key, created)
            }
            LoadTarget(registered, emptyMap(), proxied = true)
        } catch (t: Throwable) {
            // UnsatisfiedLinkError тоже сюда: старый DLL без proxy-символов не
            // должен ломать воспроизведение.
            println("[Kino] stream proxy: ${t::class.simpleName}: ${t.message}; напрямую")
            direct
        }
    }

    /**
     * Кладёт регистрацию в LRU, вытесняя самый старый маршрут. Вытесненный
     * маршрут сразу удаляется в native: иначе Rust-карта жила бы до TTL/cap, а
     * Kotlin уже никогда бы к нему не обратился.
     */
    private fun rememberLocked(
        active: StreamProxyNative.Delegate,
        key: String,
        proxyUrl: String,
    ): String {
        while (registrations.size >= MAX_REGISTRATIONS) {
            val eldest = registrations.entries.firstOrNull() ?: break
            registrations.remove(eldest.key)
            runCatching { active.unregister(eldest.value) }
                .onFailure {
                    println("[Kino] stream proxy unregister: ${it::class.simpleName}: ${it.message}")
                }
        }
        registrations[key] = proxyUrl
        return proxyUrl
    }

    /** Останавливает прокси; повторные вызовы ничего не делают. */
    @Synchronized
    fun close() {
        closed = true
        // Server stop освобождает карту маршрутов в native; отдельный
        // unregister на каждую запись не нужен. Главное — не оставлять handles.
        registrations.clear()
        val current = delegate
        delegate = null
        if (current != null) runCatching { current.close() }
    }

    /**
     * Сбрасывает process-global состояние (кеш, delegate, флаги) между тестами.
     * В приложении не используется.
     */
    @Synchronized
    fun resetForTests() {
        val current = delegate
        delegate = null
        if (current != null) runCatching { current.close() }
        registrations.clear()
        startAttempted = false
        closed = false
    }

    /** true — прокси выключен env/property kill switch'ем. */
    private fun isDisabled(): Boolean =
        System.getenv("KINO_STREAM_PROXY")?.trim() == "0" ||
            System.getProperty("kino.streamProxy")?.trim() == "0"

    private fun isHlsUrl(url: String, forceHls: Boolean): Boolean {
        val trimmed = url.trim()
        val scheme = trimmed.substringBefore("://", "").lowercase()
        if (scheme != "http" && scheme != "https") return false
        if (forceHls) return true
        val path = trimmed.substringBefore('#').substringBefore('?').lowercase()
        return path.endsWith(".m3u8")
    }

    private fun headersJson(headers: Map<String, String>): String {
        val json = JsonObject()
        headers.forEach { (name, value) ->
            if (name.isNotBlank()) json.addProperty(name, value)
        }
        return json.toString()
    }

    /** Стартует native-прокси один раз; null — native недоступен. */
    private fun startLocked(): StreamProxyNative.Delegate? {
        if (closed) return null
        delegate?.let { return it }
        if (startAttempted) return null
        startAttempted = true

        val provider = StreamProxyNative.provider ?: return null
        val started = try {
            provider.start(PROXY_HOST, PROXY_PORT)
        } catch (t: Throwable) {
            println("[Kino] stream proxy недоступен: ${t::class.simpleName}: ${t.message}")
            null
        } ?: return null

        if (started.baseUrl.isBlank()) {
            runCatching { started.close() }
            return null
        }

        delegate = started
        // Порт — не секрет; upstream URL/токены сюда не попадают.
        println("[Kino] stream proxy: ${started.baseUrl}")
        installShutdownHookLocked()
        return started
    }

    private fun installShutdownHookLocked() {
        if (hookInstalled) return
        hookInstalled = true
        try {
            Runtime.getRuntime().addShutdownHook(
                Thread({ close() }, "kino-stream-proxy-shutdown")
            )
        } catch (t: Throwable) {
            println("[Kino] stream proxy: shutdown hook не установлен (${t.message})")
        }
    }
}

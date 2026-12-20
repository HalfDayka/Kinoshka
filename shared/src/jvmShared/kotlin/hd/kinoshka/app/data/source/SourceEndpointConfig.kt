package hd.kinoshka.app.data.source

/**
 * Whitelist endpoint-override'ов из подписанной удалённой конфигурации
 * ([RemoteConfigStore.endpointOverride]) с безопасным fallback на канонические хосты.
 */
object SourceEndpointConfig {
    const val SHIKIMORI_API = "shikimori.api"
    const val SHIKIMORI_WEB = "shikimori.web"
    const val DEFAULT_SHIKIMORI_BASE_URL = "https://shiki-mori.com/"

    /** Единственные ключи, допустимые в `endpointOverrides` удалённого конфига. */
    internal val ALLOWED_OVERRIDE_KEYS: Set<String> = setOf(SHIKIMORI_API, SHIKIMORI_WEB)

    /** Base URL Shikimori API (trailing slash гарантирован). */
    fun shikimoriApiBaseUrl(): String = resolve(SHIKIMORI_API)

    /** Base URL веб-хоста Shikimori (Referer для cdnvideohub, trailing slash гарантирован). */
    fun shikimoriWebBaseUrl(): String = resolve(SHIKIMORI_WEB)

    private fun resolve(key: String): String {
        val override = RemoteConfigStore.endpointOverride(key)?.trim().orEmpty()
        if (override.isEmpty()) return DEFAULT_SHIKIMORI_BASE_URL
        return if (override.endsWith("/")) override else "$override/"
    }
}

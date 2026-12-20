package hd.kinoshka.app.data.source

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Инвалидатор сетевозависимых кэшей источников (смена сети/VPN, «Повторить все»).
 *
 * Сбрасывает [HostCooldown] и [SourceCircuitBreaker], затем выполняет
 * зарегистрированные хуки очистки кэшей резолверов. Каждый хук изолирован
 * (`runCatching`): падение одного не мешает остальным и не пробрасывается
 * вызывающему. Пользовательские данные (библиотека, история, избранное,
 * каталоги Shikimori/аниме/ленты) не затрагиваются.
 */
object SourceCacheInvalidator {
    private class Hook(val name: String, val action: () -> Unit)

    private val lock = Any()
    private val hooks = CopyOnWriteArrayList<Hook>()

    init {
        registerBuiltIns()
    }

    /**
     * Регистрирует хук с уникальным именем [name]. Повторная регистрация с тем
     * же именем игнорируется (защита от дублей).
     */
    fun register(name: String, hook: () -> Unit) {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty()) { "hook name must not be blank" }
        synchronized(lock) {
            if (hooks.any { it.name == cleanName }) return
            hooks.add(Hook(cleanName, hook))
        }
    }

    /** Удаляет хук по имени; `true`, если хук был зарегистрирован. */
    fun unregister(name: String): Boolean {
        val cleanName = name.trim()
        return synchronized(lock) {
            hooks.removeIf { it.name == cleanName }
        }
    }

    /** Имена зарегистрированных хуков в порядке регистрации. */
    fun registeredNames(): List<String> = hooks.map { it.name }

    /**
     * Сбрасывает [HostCooldown] и все предохранители [SourceCircuitBreaker],
     * затем последовательно выполняет все хуки. Исключения хуков подавляются.
     */
    fun invalidateNetworkSensitiveCaches() {
        runCatching { HostCooldown.reset() }
        runCatching { SourceCircuitBreaker.resetAll() }
        for (hook in hooks) {
            runCatching { hook.action() }
        }
    }

    private fun registerBuiltIns() {
        register("anime_stream_resolver") { AnimeStreamResolver.evictAllSourceCaches() }
        register("shikimori_video") { ShikimoriVideoApi.evictResolveCache(null) }
        register("ddbb_stream_resolver") { DdbbStreamResolver.evictNetworkSensitiveCaches() }
        register("alloha_api") { AllohaApi.evictAll() }
        register("hentai_stream_resolver") { HentaiStreamResolver.evictNetworkSensitiveCaches() }
        register("linkpp_api") { LinkppApi.evictNetworkSensitive() }
    }
}

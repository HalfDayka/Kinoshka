package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.AnimeSourceType

/**
 * Единый реестр всех источников видео: аниме-пикер, прямые ссылки для кино/сериалов
 * и 18+-провайдеры. Идентификаторы стабильны (пишутся в настройки и кэши):
 * для аниме/хентая совпадают с [AnimeSourceType.name], для прямых — верхнерегистрные
 * имена провайдеров ("TURBO", "VIDEOCDN", ...).
 */
/**
 * Категории страницы «Источники»: один источник может обслуживать несколько
 * разделов (Kodik — и кино, и аниме; AniStar/Smarthard — аниме и 18+).
 */
enum class SourceCategory(val title: String) {
    FILMS("Фильмы"),
    ANIME("Аниме"),
    ADULT("18+")
}

data class PlaybackSourceInfo(
    val id: String,
    val displayName: String,
    val description: String,
    val categories: Set<SourceCategory>,
    val needsVpn: Boolean = false,
    val animeSourceType: AnimeSourceType? = null
)

object PlaybackSources {
    const val KODIK = "KODIK"
    const val SHIKIMORI = "SHIKIMORI"
    const val ANILIBERTY = "ANILIBERTY"
    const val ANILIB = "ANILIB"
    const val ANISTAR = "ANISTAR"
    const val ANIXART = "ANIXART"
    const val SMARTHARD = "SMARTHARD"

    const val TURBO = "TURBO"
    const val VIDEOCDN = "VIDEOCDN"
    const val COLLAPS = "COLLAPS"
    const val VOIDBOOST = "VOIDBOOST"
    const val ALLOHA = "ALLOHA"
    const val VIDEOHUB = "VIDEOHUB"
    const val VEOVEO = "VEOVEO"
    const val HDREZKA = "HDREZKA"
    const val RUTUBE = "RUTUBE"
    const val FILMIX = "FILMIX"

    const val HENTAI_ALLHENTAI = "HENTAI_ALLHENTAI"
    const val HENTAI_HENTAIDREAM = "HENTAI_HENTAIDREAM"
    const val HENTAI_HENTAIZ = "HENTAI_HENTAIZ"
    const val HENTAI_HANIME1 = "HENTAI_HANIME1"
    const val HENTAI_OPPAI = "HENTAI_OPPAI"
    const val HENTAI_HENTFLIX = "HENTAI_HENTFLIX"
    const val HENTAI_BESTHENTAI = "HENTAI_BESTHENTAI"

    val ALL: List<PlaybackSourceInfo> = listOf(
        PlaybackSourceInfo(
            KODIK, "Kodik",
            "Большой каталог озвучек и субтитров — аниме, фильмы и сериалы",
            setOf(SourceCategory.FILMS, SourceCategory.ANIME), animeSourceType = AnimeSourceType.KODIK
        ),
        PlaybackSourceInfo(
            SHIKIMORI, "Shikimori",
            "Плеер Shikimori: озвучки и субтитры, HLS до 1080p",
            setOf(SourceCategory.ANIME), animeSourceType = AnimeSourceType.SHIKIMORI
        ),
        PlaybackSourceInfo(
            ANILIBERTY, "AniLiberty",
            "Релизы AniLiberty с качествами 1080p/720p/480p",
            setOf(SourceCategory.ANIME), animeSourceType = AnimeSourceType.ANILIBERTY
        ),
        PlaybackSourceInfo(
            ANILIB, "AnimeLib",
            "Каталог AnimeLib (animelib.org), озвучки по командам",
            setOf(SourceCategory.ANIME), animeSourceType = AnimeSourceType.ANILIB
        ),
        PlaybackSourceInfo(
            ANISTAR, "AniStar",
            "Свои озвучки AniStar, MP4/HLS 360–720p",
            setOf(SourceCategory.ANIME, SourceCategory.ADULT), animeSourceType = AnimeSourceType.ANISTAR
        ),
        PlaybackSourceInfo(
            ANIXART, "Anixart",
            "Озвучки Anixart: Kodik, Sibnet, Libria и другие",
            setOf(SourceCategory.ANIME), animeSourceType = AnimeSourceType.ANIXART
        ),
        PlaybackSourceInfo(
            SMARTHARD, "Smarthard",
            "Архив shikicinema для 18+: озвучки и субтитры; часть ссылок требует VPN",
            setOf(SourceCategory.ADULT), needsVpn = true,
            animeSourceType = AnimeSourceType.SMARTHARD
        ),
        PlaybackSourceInfo(
            TURBO, "Turbo",
            "Прямые ссылки Turbo: embed-хост отвечает 403 из РФ, нужен VPN",
            setOf(SourceCategory.FILMS), needsVpn = true, animeSourceType = AnimeSourceType.TURBO
        ),
        PlaybackSourceInfo(
            VIDEOCDN, "VideoCDN",
            "Источник закрыт: публичный API VideoCDN больше не работает; оставлен для истории",
            setOf(SourceCategory.FILMS), animeSourceType = AnimeSourceType.VIDEOCDN
        ),
        PlaybackSourceInfo(
            COLLAPS, "Collaps",
            "Встраиваемый плеер Collaps: HLS на серию/фильм",
            setOf(SourceCategory.FILMS), animeSourceType = AnimeSourceType.COLLAPS
        ),
        PlaybackSourceInfo(
            VOIDBOOST, "Voidboost",
            "Бэкенд Rezka: домены .net/.tv не отвечают; нужен VPN",
            setOf(SourceCategory.FILMS), needsVpn = true, animeSourceType = AnimeSourceType.VOIDBOOST
        ),
        PlaybackSourceInfo(
            ALLOHA, "Alloha",
            "Alloha: каталог озвучек по Kinopoisk id, HLS/MP4 через встроенный плеер",
            setOf(SourceCategory.FILMS), animeSourceType = AnimeSourceType.ALLOHA
        ),
        PlaybackSourceInfo(
            VIDEOHUB, "VideoHub",
            "VideoHub: прямые MP4 по Kinopoisk id, озвучки и качества до 4К",
            setOf(SourceCategory.FILMS), animeSourceType = AnimeSourceType.VIDEOHUB
        ),
        PlaybackSourceInfo(
            HDREZKA, "HDRezka",
            "HDRezka теперь требует вход/зеркало; без VPN и аккаунта недоступна",
            setOf(SourceCategory.FILMS), needsVpn = true, animeSourceType = AnimeSourceType.HDREZKA
        ),
        PlaybackSourceInfo(
            RUTUBE, "Rutube",
            "Официальный Rutube: полные фильмы, HLS до 1080p, без токена и VPN",
            setOf(SourceCategory.FILMS), animeSourceType = AnimeSourceType.RUTUBE
        ),
        PlaybackSourceInfo(
            FILMIX, "Filmix",
            "Фильмы и сериалы Filmix; требуется привязка аккаунта (код на filmix.ac/consoles)",
            setOf(SourceCategory.FILMS), animeSourceType = AnimeSourceType.FILMIX
        ),
        PlaybackSourceInfo(
            HENTAI_ALLHENTAI, "AllHentai",
            "Хентай-источник: русские озвучки",
            setOf(SourceCategory.ADULT), needsVpn = true, animeSourceType = AnimeSourceType.HENTAI_ALLHENTAI
        ),
        PlaybackSourceInfo(
            HENTAI_HENTAIDREAM, "HentaiDream",
            "Хентай-источник: русские озвучки",
            setOf(SourceCategory.ADULT), animeSourceType = AnimeSourceType.HENTAI_HENTAIDREAM
        ),
        PlaybackSourceInfo(
            HENTAI_HENTAIZ, "HentaiZ",
            "Хентай-источник: русские озвучки/сабы; новые видео на основном домене (может требовать VPN)",
            setOf(SourceCategory.ADULT), animeSourceType = AnimeSourceType.HENTAI_HENTAIZ
        ),
        PlaybackSourceInfo(
            HENTAI_HANIME1, "Hanime1.me",
            "Хентай-источник: оригинал с японскими титрами; нужен VPN",
            setOf(SourceCategory.ADULT), needsVpn = true, animeSourceType = AnimeSourceType.HENTAI_HANIME1
        ),
        PlaybackSourceInfo(
            HENTAI_OPPAI, "Oppai.Stream",
            "Хентай-источник: MP4 720/1080p",
            setOf(SourceCategory.ADULT), needsVpn = true, animeSourceType = AnimeSourceType.HENTAI_OPPAI
        ),
        PlaybackSourceInfo(
            HENTAI_HENTFLIX, "Hentflix",
            "Хентай-источник: русская озвучка/сабы, HLS 720–1080p",
            setOf(SourceCategory.ADULT), animeSourceType = AnimeSourceType.HENTAI_HENTFLIX
        ),
        PlaybackSourceInfo(
            HENTAI_BESTHENTAI, "BestHentaiTube",
            "Хентай-источник: английский каталог, HLS 720p+; нужен VPN",
            setOf(SourceCategory.ADULT), needsVpn = true, animeSourceType = AnimeSourceType.HENTAI_BESTHENTAI
        )
    )

    /** Источники аниме-страницы выбора (порядок как в ANIME_PICKER_SOURCES). */
    val ANIME_IDS: List<String> = listOf(KODIK, SHIKIMORI, ANILIBERTY, ANILIB, ANISTAR, ANIXART)

    /**
     * Источники кино-страницы выбора. Мёртвые/требующие VPN (Turbo, VideoCDN, Voidboost,
     * HDRezka) остаются в [ALL] и на экране «Источники», но не грузятся по умолчанию:
     * иначе каждый пикер тратил 15–30 секунд на их таймауты.
     */
    val MOVIE_IDS: List<String> =
        listOf(KODIK, RUTUBE, COLLAPS, ALLOHA, VIDEOHUB, FILMIX)

    val ADULT_IDS: List<String> = listOf(
        HENTAI_ALLHENTAI, HENTAI_HENTAIDREAM, HENTAI_HENTAIZ, HENTAI_HANIME1, HENTAI_OPPAI,
        HENTAI_HENTFLIX, HENTAI_BESTHENTAI
    )

    private val byId: Map<String, PlaybackSourceInfo> = ALL.associateBy { it.id }

    /**
     * Свои источники (вариант A) поверх реестра: обновляется при старте приложения и
     * при каждом сохранении/удалении ([setCustomSourceInfos]). Volatile — читается
     * резолверами с IO-потоков без синхронизации.
     */
    @Volatile
    var customSourceInfos: List<PlaybackSourceInfo> = emptyList()
        private set

    fun setCustomSourceInfos(infos: List<PlaybackSourceInfo>) {
        customSourceInfos = infos.toList()
    }

    /** Встроенные + свои — для списков UI (настройки, пикер). */
    fun allInfos(): List<PlaybackSourceInfo> = ALL + customSourceInfos

    fun customInfo(source: CustomSource): PlaybackSourceInfo = PlaybackSourceInfo(
        id = source.id,
        displayName = source.name,
        description = buildString {
            if (source.kind == CustomSourceKind.STREMIO) {
                append("Свой источник (Stremio JSON): ${source.stremioHost() ?: source.endpoint}")
            } else if (source.kind == CustomSourceKind.PLUGIN) {
                append("Свой источник (JS-плагин): ${source.pluginCodeHost() ?: source.endpoint}")
                if (source.pluginVersion.isNotBlank()) append(" v${source.pluginVersion}")
            } else {
                append("Свой источник: ${source.embedHost() ?: source.urlTemplate}")
            }
            val cats = source.categories.ifEmpty { setOf(SourceCategory.FILMS) }
            if (cats != setOf(SourceCategory.FILMS)) {
                append(" · ")
                append(cats.sortedBy { it.ordinal }.joinToString { it.title })
            }
            if (source.useProxy) append(" · прокси")
        },
        categories = source.categories.ifEmpty { setOf(SourceCategory.FILMS) },
        animeSourceType = AnimeSourceType.CUSTOM
    )

    fun info(id: String): PlaybackSourceInfo? {
        val key = id.uppercase()
        return byId[key] ?: customSourceInfos.firstOrNull { it.id == key }
    }

    fun displayName(id: String): String = info(id)?.displayName ?: id

    fun isKnown(id: String): Boolean {
        val key = id.uppercase()
        return byId.containsKey(key) || customSourceInfos.any { it.id == key }
    }

    /** Нормализация пользовательского/сериализованного id к каноническому (верхний регистр). */
    fun canonical(id: String): String = id.trim().uppercase()

    /**
     * Имя источника из [DdbbStreamResolver.SourceParse]/[WebmasterStreamSources]
     * ("Turbo", "VideoCDN", "Voidboost", ...) → id реестра. Null для неизвестных.
     */
    fun ddbbSourceNameToId(sourceName: String): String? = when (sourceName.trim().lowercase()) {
        "turbo" -> TURBO
        "videocdn" -> VIDEOCDN
        "collaps" -> COLLAPS
        "voidboost" -> VOIDBOOST
        "alloha" -> ALLOHA
        "videohub" -> VIDEOHUB
        "veoveo" -> VEOVEO
        "hdrezka" -> HDREZKA
        "rutube" -> RUTUBE
        "filmix" -> FILMIX
        "kodik" -> KODIK
        else -> null
    }

    /** Обратное отображение: id реестра → имя для [DdbbStreamResolver.sourceRank]. */
    fun idToDdbbSourceName(id: String): String = when (canonical(id)) {
        VIDEOCDN -> "videocdn"
        else -> canonical(id).lowercase()
    }

    /**
     * Тип строки плеера для id реестра кино-источника: прямые провайдеры несут свой
     * собственный тип (Turbo/HDRezka/VideoCDN/Collaps/Voidboost), а не общий DDBB —
     * иначе в дропдауне озвучек плеера все строки кино помечены «DDBB» (как у аниме
     * каждая строка несёт свой источник). Неизвестные id → [AnimeSourceType.DDBB].
     */
    fun animeSourceTypeFor(id: String): AnimeSourceType {
        if (CustomSource.isCustomId(id)) return AnimeSourceType.CUSTOM
        return info(id)?.animeSourceType
            ?: runCatching { AnimeSourceType.valueOf(canonical(id)) }.getOrDefault(AnimeSourceType.DDBB)
    }

    /**
     * Тип строки плеера по сырому dubId прямого каталога. DubId уже несут пространство
     * имён провайдера (turbo|…, videocdn|…, voidboost|…, hdrezka, collaps) — см. продюсеры
     * [DdbbStreamResolver]/[WebmasterStreamSources]/[HdrezkaApi]. Без префикса → DDBB.
     */
    fun animeSourceTypeForDubId(dubId: String): AnimeSourceType {
        val lower = dubId.trim().lowercase()
        return when {
            lower == "hdrezka" || lower == "collaps" -> animeSourceTypeFor(lower)
            // Collaps series tracks are keyed "collaps:0", "collaps:3", … (audio rendition).
            lower.startsWith("collaps:") -> AnimeSourceType.COLLAPS
            lower.startsWith("turbo|") -> AnimeSourceType.TURBO
            lower.startsWith("filmix|") -> AnimeSourceType.FILMIX
            lower.startsWith("alloha|") -> AnimeSourceType.ALLOHA
            lower.startsWith("videohub|") -> AnimeSourceType.VIDEOHUB
            lower.startsWith("videocdn|") -> AnimeSourceType.VIDEOCDN
            lower.startsWith("voidboost|") -> AnimeSourceType.VOIDBOOST
            lower.startsWith("custom|") -> AnimeSourceType.CUSTOM
            else -> AnimeSourceType.DDBB
        }
    }

    /** «1 источник», «3 источника», «8 источников» — подпись строки озвучки кино-пикера. */
    fun sourcesCountLabel(count: Int): String {
        val word = when {
            count % 10 == 1 && count % 100 != 11 -> "источник"
            count % 10 in 2..4 && (count % 100 < 12 || count % 100 > 14) -> "источника"
            else -> "источников"
        }
        return "$count $word"
    }
}

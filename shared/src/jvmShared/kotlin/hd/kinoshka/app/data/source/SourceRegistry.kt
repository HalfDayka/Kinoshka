package hd.kinoshka.app.data.source

/**
 * Возможности playback-источника, которые можно показывать в UI и использовать
 * в политиках выбора/фолбэка. Набор осмысленно согласован с
 * `docs/source-ownership.md` и категориями [PlaybackSources].
 */
enum class SourceCapability {
    MOVIES,
    SERIES,
    ANIME,
    SEARCH_BY_EXTERNAL_ID,
    SEARCH_BY_TITLE,
    MULTIPLE_TRANSLATIONS,
    MULTIPLE_QUALITIES,
    SUBTITLES,
    CAST,
    DOWNLOAD,
    LIVE_HEALTH_CHECK,
    REQUIRES_AUTH
}

/** Уровень поддержки источника (см. `docs/source-ownership.md` §1). */
enum class SupportTier {
    A,
    B,
    C,
    D
}

/** Основная реализация источника. [label] — строковое значение для диагностики. */
enum class SourceImplementation(val label: String) {
    KOTLIN("Kotlin"),
    RUST("Rust"),
    CUSTOM("Custom")
}

/**
 * Описание playback-источника: метаданные реестра [PlaybackSources] плюс
 * владелец реализации, tier, группа зависимостей и возможности.
 *
 * @property enabledByDefault включён ли источник по умолчанию (legacy VEOVEO — нет).
 * @property legacy исторический/выведенный источник без рабочей реализации.
 */
data class SourceDescriptor(
    val id: String,
    val displayName: String,
    val categories: Set<SourceCategory>,
    val capabilities: Set<SourceCapability>,
    val implementation: SourceImplementation,
    val supportTier: SupportTier,
    val needsVpn: Boolean,
    val dependencyGroup: String,
    val enabledByDefault: Boolean = true,
    val legacy: Boolean = false
)

/**
 * Единый реестр описаний playback-источников: 23 встроенных из [PlaybackSources.ALL],
 * legacy `VEOVEO` (нет в `ALL`, нет реализации) и динамические custom-источники.
 *
 * Группы зависимостей (`dependencyGroup`):
 * - `webmaster` — VIDEOCDN/COLLAPS/VOIDBOOST (общий [WebmasterStreamSources]);
 * - `kodik`, `shikimori_video`, `anime_core`, `anixart`, `anistar`, `alloha`,
 *   `videohub`, `hdrezka`, `filmix`, `smarthard` — общие модули/пайплайны из ownership-документа;
 * - `self` — самостоятельные TURBO/RUTUBE/ANILIB/VEOVEO;
 * - `adult` — Kotlin-only 18+ провайдеры (`HENTAI_*`);
 * - `custom` — пользовательские источники.
 *
 * Capabilities строятся по категориям: FILMS → MOVIES/SERIES/SEARCH_BY_TITLE/
 * MULTIPLE_TRANSLATIONS/MULTIPLE_QUALITIES/DOWNLOAD/CAST (RUTUBE без SERIES);
 * ANIME → ANIME/SEARCH_BY_EXTERNAL_ID/SEARCH_BY_TITLE/MULTIPLE_TRANSLATIONS/
 * MULTIPLE_QUALITIES/DOWNLOAD/CAST; ADULT → SEARCH_BY_TITLE/MULTIPLE_TRANSLATIONS/
 * MULTIPLE_QUALITIES/DOWNLOAD. Точечные надстройки: SUBTITLES у KODIK/SHIKIMORI/
 * SMARTHARD/HENTAI_HENTFLIX, LIVE_HEALTH_CHECK у 8 пилотов β31, REQUIRES_AUTH у
 * HDREZKA/FILMIX. Custom-источники получают capabilities по категориям без CAST; legacy
 * VEOVEO не имеет возможностей.
 */
object SourceRegistry {
    private const val CUSTOM_SOURCE_TYPE = "CUSTOM"
    private const val GROUP_WEBMASTER = "webmaster"
    private const val GROUP_SELF = "self"
    private const val GROUP_ADULT = "adult"
    private const val GROUP_CUSTOM = "custom"

    private val RUST_SOURCES: Set<String> = setOf(
        PlaybackSources.KODIK,
        PlaybackSources.SHIKIMORI,
        PlaybackSources.ANILIBERTY,
        PlaybackSources.ANISTAR,
        PlaybackSources.ANIXART,
        PlaybackSources.SMARTHARD,
        PlaybackSources.COLLAPS,
        PlaybackSources.VOIDBOOST,
        PlaybackSources.VIDEOCDN,
        PlaybackSources.ALLOHA,
        PlaybackSources.VIDEOHUB,
        PlaybackSources.HDREZKA
    )

    private val TIER_A: Set<String> = setOf(
        PlaybackSources.KODIK,
        PlaybackSources.SHIKIMORI,
        PlaybackSources.ANILIBERTY,
        PlaybackSources.ANISTAR,
        PlaybackSources.ANIXART,
        PlaybackSources.ALLOHA,
        PlaybackSources.COLLAPS,
        PlaybackSources.VIDEOHUB,
        PlaybackSources.RUTUBE,
        PlaybackSources.HENTAI_HENTFLIX
    )

    private val TIER_B: Set<String> = setOf(
        PlaybackSources.ANILIB,
        PlaybackSources.SMARTHARD,
        PlaybackSources.HENTAI_HENTAIDREAM
    )

    private val TIER_C: Set<String> = setOf(
        PlaybackSources.TURBO,
        PlaybackSources.VOIDBOOST,
        PlaybackSources.HDREZKA,
        PlaybackSources.FILMIX,
        PlaybackSources.HENTAI_ALLHENTAI,
        PlaybackSources.HENTAI_HANIME1,
        PlaybackSources.HENTAI_OPPAI,
        PlaybackSources.HENTAI_BESTHENTAI
    )

    private val TIER_D: Set<String> = setOf(
        PlaybackSources.VEOVEO,
        PlaybackSources.VIDEOCDN,
        PlaybackSources.HENTAI_HENTAIZ
    )

    private val LIVE_HEALTH_CHECK_SOURCES: Set<String> = setOf(
        PlaybackSources.KODIK,
        PlaybackSources.ANIXART,
        PlaybackSources.RUTUBE,
        PlaybackSources.ALLOHA,
        PlaybackSources.COLLAPS,
        PlaybackSources.ANILIBERTY,
        PlaybackSources.ANISTAR,
        PlaybackSources.HENTAI_HENTFLIX
    )

    private val SUBTITLES_SOURCES: Set<String> = setOf(
        PlaybackSources.KODIK,
        PlaybackSources.SHIKIMORI,
        PlaybackSources.SMARTHARD,
        PlaybackSources.HENTAI_HENTFLIX
    )

    private val AUTH_REQUIRED_SOURCES: Set<String> = setOf(
        PlaybackSources.HDREZKA,
        PlaybackSources.FILMIX
    )

    private val LEGACY_VEOVEO: SourceDescriptor = SourceDescriptor(
        id = PlaybackSources.VEOVEO,
        displayName = "VeoVeo",
        categories = setOf(SourceCategory.FILMS),
        capabilities = emptySet(),
        implementation = SourceImplementation.KOTLIN,
        supportTier = SupportTier.D,
        needsVpn = false,
        dependencyGroup = GROUP_SELF,
        enabledByDefault = false,
        legacy = true
    )

    private val builtInById: Map<String, SourceDescriptor> = buildMap {
        for (info in PlaybackSources.ALL) {
            put(info.id, descriptorFromInfo(info))
        }
        put(LEGACY_VEOVEO.id, LEGACY_VEOVEO)
    }

    private val builtInOrder: List<SourceDescriptor> =
        PlaybackSources.ALL.map { builtInById.getValue(it.id) } + LEGACY_VEOVEO

    /** Все встроенные дескрипторы: 23 из [PlaybackSources.ALL] + legacy VEOVEO. */
    fun builtInDescriptors(): List<SourceDescriptor> = builtInOrder

    /** Дескрипторы динамических пользовательских источников из [PlaybackSources.customSourceInfos]. */
    fun customDescriptors(): List<SourceDescriptor> =
        PlaybackSources.customSourceInfos.map { customDescriptorFromInfo(it) }

    /** Встроенные + пользовательские дескрипторы. */
    fun all(): List<SourceDescriptor> = builtInOrder + customDescriptors()

    /**
     * Дескриптор по id (канонизируется в верхний регистр). Для custom-источников
     * ищет запись в [PlaybackSources.customSourceInfos], а при отсутствии записи
     * (но с префиксом `CUSTOM_`/id `CUSTOM`) возвращает обобщённый custom-дескриптор.
     * Неизвестный id → `null`.
     */
    fun descriptor(id: String): SourceDescriptor? {
        val key = PlaybackSources.canonical(id)
        if (key.isEmpty()) return null
        builtInById[key]?.let { return it }
        val info = PlaybackSources.customSourceInfos
            .firstOrNull { it.id.equals(key, ignoreCase = true) }
        if (info != null) return customDescriptorFromInfo(info)
        if (isCustomLike(key)) return genericCustomDescriptor(key)
        return null
    }

    /** Основная реализация источника или `null` для неизвестного id. */
    fun implementationFor(id: String): SourceImplementation? = descriptor(id)?.implementation

    /**
     * `true` для 18+-источников: [PlaybackSources.ADULT_IDS], `HENTAI_*`, запись
     * реестра/дескриптор с категорией [SourceCategory.ADULT] или custom с ADULT.
     * Неизвестные id безопасно дают `false`.
     */
    fun isAdult(id: String): Boolean {
        val key = PlaybackSources.canonical(id)
        if (key.isEmpty()) return false
        if (key in PlaybackSources.ADULT_IDS || key.startsWith("HENTAI_")) return true
        val descriptor = descriptor(key) ?: return false
        return SourceCategory.ADULT in descriptor.categories
    }

    /** Группа зависимостей источника или `null` для неизвестного id. */
    fun dependencyGroup(id: String): String? = descriptor(id)?.dependencyGroup

    /** Все id (встроенные, затем custom), входящие в группу [group]. */
    fun dependencyGroupIds(group: String): List<String> =
        all().filter { it.dependencyGroup == group }.map { it.id }

    /** Возможности источника; для неизвестного id — пустой набор. */
    fun capabilities(id: String): Set<SourceCapability> =
        descriptor(id)?.capabilities ?: emptySet()

    /** Tier поддержки источника или `null` для неизвестного id. */
    fun supportTier(id: String): SupportTier? = descriptor(id)?.supportTier

    private fun descriptorFromInfo(info: PlaybackSourceInfo): SourceDescriptor {
        val id = info.id
        val legacy = id == PlaybackSources.VEOVEO
        return SourceDescriptor(
            id = id,
            displayName = info.displayName,
            categories = info.categories,
            capabilities = if (legacy) emptySet() else capabilitiesFor(id, info.categories, includeCast = true),
            implementation = if (id in RUST_SOURCES) SourceImplementation.RUST else SourceImplementation.KOTLIN,
            supportTier = tierFor(id),
            needsVpn = info.needsVpn,
            dependencyGroup = dependencyGroupFor(id, info.categories),
            enabledByDefault = !legacy,
            legacy = legacy
        )
    }

    private fun customDescriptorFromInfo(info: PlaybackSourceInfo): SourceDescriptor {
        val id = PlaybackSources.canonical(info.id)
        val categories = info.categories.ifEmpty { setOf(SourceCategory.FILMS) }
        return SourceDescriptor(
            id = id,
            displayName = info.displayName,
            categories = categories,
            capabilities = capabilitiesFor(id, categories, includeCast = false),
            implementation = SourceImplementation.CUSTOM,
            supportTier = SupportTier.D,
            needsVpn = info.needsVpn,
            dependencyGroup = GROUP_CUSTOM,
            enabledByDefault = true,
            legacy = false
        )
    }

    private fun genericCustomDescriptor(id: String): SourceDescriptor = SourceDescriptor(
        id = id,
        displayName = id,
        categories = setOf(SourceCategory.FILMS),
        capabilities = capabilitiesFor(id, setOf(SourceCategory.FILMS), includeCast = false),
        implementation = SourceImplementation.CUSTOM,
        supportTier = SupportTier.D,
        needsVpn = false,
        dependencyGroup = GROUP_CUSTOM,
        enabledByDefault = true,
        legacy = false
    )

    private fun isCustomLike(canonicalId: String): Boolean =
        canonicalId == CUSTOM_SOURCE_TYPE ||
            CustomSource.isCustomId(canonicalId) ||
            PlaybackSources.customSourceInfos.any { it.id.equals(canonicalId, ignoreCase = true) }

    private fun capabilitiesFor(
        id: String,
        categories: Set<SourceCategory>,
        includeCast: Boolean
    ): Set<SourceCapability> {
        val caps = LinkedHashSet<SourceCapability>()
        if (SourceCategory.FILMS in categories) {
            caps += SourceCapability.MOVIES
            if (id != PlaybackSources.RUTUBE) caps += SourceCapability.SERIES
            caps += SourceCapability.SEARCH_BY_TITLE
            caps += SourceCapability.MULTIPLE_TRANSLATIONS
            caps += SourceCapability.MULTIPLE_QUALITIES
            caps += SourceCapability.DOWNLOAD
            if (includeCast) caps += SourceCapability.CAST
        }
        if (SourceCategory.ANIME in categories) {
            caps += SourceCapability.ANIME
            caps += SourceCapability.SEARCH_BY_EXTERNAL_ID
            caps += SourceCapability.SEARCH_BY_TITLE
            caps += SourceCapability.MULTIPLE_TRANSLATIONS
            caps += SourceCapability.MULTIPLE_QUALITIES
            caps += SourceCapability.DOWNLOAD
            if (includeCast) caps += SourceCapability.CAST
        }
        if (SourceCategory.ADULT in categories) {
            caps += SourceCapability.SEARCH_BY_TITLE
            caps += SourceCapability.MULTIPLE_TRANSLATIONS
            caps += SourceCapability.MULTIPLE_QUALITIES
            caps += SourceCapability.DOWNLOAD
        }
        if (id in SUBTITLES_SOURCES) caps += SourceCapability.SUBTITLES
        if (id in LIVE_HEALTH_CHECK_SOURCES) caps += SourceCapability.LIVE_HEALTH_CHECK
        if (id in AUTH_REQUIRED_SOURCES) caps += SourceCapability.REQUIRES_AUTH
        return caps
    }

    private fun tierFor(id: String): SupportTier = when (id) {
        in TIER_A -> SupportTier.A
        in TIER_B -> SupportTier.B
        in TIER_C -> SupportTier.C
        in TIER_D -> SupportTier.D
        else -> SupportTier.D
    }

    private fun dependencyGroupFor(id: String, categories: Set<SourceCategory>): String = when (id) {
        PlaybackSources.VIDEOCDN,
        PlaybackSources.COLLAPS,
        PlaybackSources.VOIDBOOST -> GROUP_WEBMASTER
        PlaybackSources.KODIK -> "kodik"
        PlaybackSources.SHIKIMORI -> "shikimori_video"
        PlaybackSources.ANILIBERTY -> "anime_core"
        PlaybackSources.ANIXART -> "anixart"
        PlaybackSources.ANISTAR -> "anistar"
        PlaybackSources.ALLOHA -> "alloha"
        PlaybackSources.VIDEOHUB -> "videohub"
        PlaybackSources.HDREZKA -> "hdrezka"
        PlaybackSources.FILMIX -> "filmix"
        PlaybackSources.SMARTHARD -> "smarthard"
        PlaybackSources.TURBO,
        PlaybackSources.RUTUBE,
        PlaybackSources.ANILIB,
        PlaybackSources.VEOVEO -> GROUP_SELF
        else -> if (categories == setOf(SourceCategory.ADULT)) GROUP_ADULT else GROUP_SELF
    }
}

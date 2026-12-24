package hd.kinoshka.app.data.local

/**
 * Модели пользовательского состояния, общие для Android и desktop.
 * Извлечены из UserStateStore (app), чтобы playback-модели в shared могли на них ссылаться.
 */
enum class UserFilmStatus {
    WATCHING,
    PLANNED,
    COMPLETED,
    REWATCHING,
    ON_HOLD,
    DROPPED
}

/**
 * Одна точка истории рейтинга аниме (Shikimori community score на момент открытия
 * карточки). История нужна, чтобы отслеживать, как меняется оценка с выходом серий.
 */
data class AnimeRatingPoint(
    val atMillis: Long,
    val score: Double
)

data class UserFilmProfile(
    val kinopoiskId: Int,
    val title: String,
    val subtitle: String?,
    val posterUrl: String?,
    val ratingText: String?,
    val type: String?,
    val isRussian: Boolean? = null,
    val status: UserFilmStatus?,
    val userRating: Int?,
    val note: String?,
    val watchedSeasons: Int?,
    val watchedEpisodes: Int?,
    val totalEpisodesInSeason: Int?,
    val totalSeasons: Int?,
    val totalEpisodes: Int?,
    val updatedAt: Long,
    /**
     * Провенанс оболочки: "anixart" — создана импортом пула (серверное содержимое,
     * пользователь не трогал). Такие оболочки пуши не отправляют никуда, пока их
     * не коснётся явная правка (редактор/плеер/adopt) — иначе restore эхом давил бы
     * сервер (инцидент 09.09: 9 тайтлов уехали из «Завершено» в «Смотрю»).
     * null — локальное/пользовательское, пушится как раньше.
     */
    val importSource: String? = null
)

/**
 * Сводка сезонов KP-сериала для плитки/группировки библиотеки, переживающая перезапуск.
 * Полный список серий не храним (он нужен только странице): на плитке достаточно
 * общего числа сезонов/серий и размера первого сезона для прогресса.
 */
data class SeasonSummary(
    val totalSeasons: Int = 0,
    val totalEpisodes: Int = 0,
    val totalEpisodesInSeason: Int? = null
)

/**
 * Пакетное обновление метаданных существующего профиля (см.
 * UserStateStoreBase.updateProfilesMetadata): только метаданные карточки,
 * пользовательские поля и updatedAt не затрагиваются.
 */
data class ProfileMetadataUpdate(
    val kinopoiskId: Int,
    val ratingText: String? = null,
    val posterUrl: String? = null,
    val title: String? = null,
    val type: String? = null,
    val subtitle: String? = null,
    val totalEpisodesInSeason: Int? = null,
    val totalSeasons: Int? = null,
    val totalEpisodes: Int? = null
)

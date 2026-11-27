package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Оценка одной серии TMDB, привязанная к номеру серии источника. */
data class EpisodeRating(
    val score: Double,
    val votes: Int,
    val seasonNumber: Int,
    val tmdbEpisodeNumber: Int,
    val name: String? = null,
    val airDate: String? = null
)

/**
 * Реальные оценки серий из TMDB через уже используемый в проекте прокси Wyzie.
 *
 * Оценки не интерполируются: если у серии на TMDB нет голосов, записи для неё нет,
 * и UI показывает свой локальный фолбэк (если он есть). Сетевые/парсинговые ошибки
 * никогда не пробрасываются наружу — возвращается пустая карта.
 */
object EpisodeRatingsRepository {

    private const val TAG = "EpisodeRatingsRepository"

    private const val ENCODED_EPISODE_START = 100_000
    private const val MAX_SEASONS_PER_CALL = 8
    private const val MIN_TITLE_MATCH_LENGTH = 6

    private const val SUCCESS_TTL_MS = 6 * 60 * 60 * 1000L
    private const val EMPTY_TTL_MS = 30 * 60 * 1000L
    private const val SEASON_JSON_TTL_MS = 6 * 60 * 60 * 1000L
    private const val MAX_CACHE_ENTRIES = 64
    // Сезонный JSON большой (в ответе TMDB есть съёмочная группа каждой серии), поэтому
    // держим его короче, чем компактные карты оценок.
    private const val MAX_JSON_CACHE_ENTRIES = 16

    private val API_BASES = listOf(
        "https://sub.wyzie.io",
        "https://sub.wyzie.ru"
    )

    private const val USER_AGENT = "Kinoshka/1.0"

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private data class RatingsCacheEntry(
        val ratings: Map<Int, EpisodeRating>,
        val savedAtMs: Long,
        val ttlMs: Long
    )

    private data class JsonCacheEntry(
        val json: JSONObject,
        val savedAtMs: Long
    )

    private val ratingsCache = ConcurrentHashMap<String, RatingsCacheEntry>()
    private val detailsCache = ConcurrentHashMap<Int, JsonCacheEntry>()
    private val seasonCache = ConcurrentHashMap<String, JsonCacheEntry>()

    /**
     * Возвращает оценки серий TMDB, ключ — [AnimeEpisode.number] источника
     * (включая закодированные номера `season * 100000 + episode`).
     */
    suspend fun fetchForAnime(
        titleCandidates: List<String>,
        year: Int?,
        episodes: List<AnimeEpisode>
    ): Map<Int, EpisodeRating> = withContext(Dispatchers.IO) {
        if (episodes.isEmpty()) return@withContext emptyMap()
        val queries = titleCandidates
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (queries.isEmpty()) return@withContext emptyMap()

        val key = cacheKey(queries, year, episodes)
        cachedRatings(key)?.let { return@withContext it }

        try {
            val ratings = fetchInternal(queries, year, episodes)
            putRatings(key, ratings)
            ratings
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            KLog.w(TAG, "fetch failed for ${queries.joinToString(" | ")}: ${e.message}", e)
            emptyMap()
        }
    }

    private suspend fun fetchInternal(
        queries: List<String>,
        year: Int?,
        episodes: List<AnimeEpisode>
    ): Map<Int, EpisodeRating> {
        val hits = collectTvHits(queries)
        if (hits.isEmpty()) return emptyMap()

        val show = pickBestTvShow(hits, queries, year) ?: return emptyMap()
        KLog.i(TAG, "picked TMDB show ${show.id} '${show.title}' for ${queries.joinToString(" | ")}")

        val seasons = try {
            fetchSeasons(show.id)
        } catch (e: Exception) {
            KLog.w(TAG, "details failed for TMDB ${show.id}, falling back to season 1: ${e.message}")
            emptyList()
        }.ifEmpty {
            listOf(TmdbSeason(number = 1, episodeCount = 0))
        }

        // У каждой серии источника — несколько кандидатов TMDB в порядке убывания
        // вероятности: явный сезон, абсолютная нумерация, закодированный номер,
        // сезон 1 + номер, любой сезон, где такой номер существует, и спецвыпуски.
        val sortedEpisodes = episodes.sortedBy { it.number }
        val targetsByEpisode = LinkedHashMap<Int, List<TmdbTarget>>()
        for (episode in sortedEpisodes) {
            val candidates = targetCandidates(episode, seasons)
            if (candidates.isEmpty()) continue
            val existing = targetsByEpisode[episode.number].orEmpty()
            targetsByEpisode[episode.number] = (existing + candidates).distinct()
        }
        if (targetsByEpisode.isEmpty()) return emptyMap()

        // Явные сезоны источника важнее производных кандидатов: при лимите в 8
        // сезонов они не должны быть вытеснены первыми сезонами шоу.
        val candidateSeasons = LinkedHashSet<Int>()
        for (episode in sortedEpisodes) {
            episode.season?.takeIf { it > 0 }?.let(candidateSeasons::add)
        }
        for (targets in targetsByEpisode.values) {
            for (target in targets) candidateSeasons += target.season
        }

        val initialSeasons = ArrayList<Int>(MAX_SEASONS_PER_CALL + 1)
        for (season in candidateSeasons) {
            if (season > 0 && initialSeasons.size < MAX_SEASONS_PER_CALL) initialSeasons += season
        }
        // Сезон 0 (спецвыпуски) качаем только если он реально попал в кандидаты.
        if (candidateSeasons.contains(0)) initialSeasons += 0

        KLog.i(
            TAG,
            "TMDB ${show.id}: ${targetsByEpisode.size} source keys, " +
                "${candidateSeasons.size} candidate seasons, fetching ${initialSeasons.sorted()}"
        )

        val seasonEpisodes = LinkedHashMap<Int, Map<Int, RawSeasonEpisode>>()
        seasonEpisodes.putAll(fetchSeasonMaps(show.id, initialSeasons))

        val result = LinkedHashMap<Int, EpisodeRating>()
        var unresolved = ArrayList<Int>()
        for ((sourceNumber, targets) in targetsByEpisode) {
            val match = pickTarget(targets, seasonEpisodes)
            if (match != null) {
                result[sourceNumber] = match.toRating()
            } else {
                unresolved += sourceNumber
            }
        }

        // Split-cour / неверный сезон источника: номера могут не выдавать сезон TMDB.
        // Добираем оставшиеся реальные сезоны в пределах общего лимита и пробуем снова.
        val fetchedRealSeasons = seasonEpisodes.keys.count { it > 0 }
        if (unresolved.isNotEmpty() && fetchedRealSeasons < MAX_SEASONS_PER_CALL) {
            val extraSeasons = seasons.asSequence()
                .filter { it.number > 0 && it.episodeCount > 0 }
                .map { it.number }
                .filter { it !in seasonEpisodes }
                .sorted()
                .take(MAX_SEASONS_PER_CALL - fetchedRealSeasons)
                .toList()
            if (extraSeasons.isNotEmpty()) {
                KLog.i(
                    TAG,
                    "TMDB ${show.id}: ${unresolved.size} unrated, retrying with ${extraSeasons.sorted()}"
                )
                seasonEpisodes.putAll(fetchSeasonMaps(show.id, extraSeasons))
                // Пересобираем выбор по всем сериям: ранее выбранный фолбэк-сезон мог
                // оказаться хуже кандидата из только что загруженного сезона.
                result.clear()
                unresolved = ArrayList<Int>(targetsByEpisode.size)
                for ((sourceNumber, targets) in targetsByEpisode) {
                    val match = pickTarget(targets, seasonEpisodes)
                    if (match != null) {
                        result[sourceNumber] = match.toRating()
                    } else {
                        unresolved += sourceNumber
                    }
                }
            }
        }

        applyTitleFallback(show.id, sortedEpisodes, targetsByEpisode, seasonEpisodes, unresolved, result)

        KLog.i(TAG, "TMDB ${show.id}: rated ${result.size}/${targetsByEpisode.size} source episodes")
        return result
    }

    // ---------------------------------------------------------------------------------------------
    // Поиск и выбор шоу
    // ---------------------------------------------------------------------------------------------

    private data class TvHit(
        val id: Int,
        val title: String,
        val originalTitle: String?,
        val releaseYear: Int?,
        val popularity: Double
    )

    private data class TmdbSeason(val number: Int, val episodeCount: Int)

    private data class TmdbTarget(val season: Int, val episode: Int)

    private data class RawSeasonEpisode(
        val score: Double,
        val votes: Int,
        val name: String?,
        val airDate: String?
    )

    private data class TmdbMatch(
        val target: TmdbTarget,
        val episode: RawSeasonEpisode
    )

    private data class NamedEpisode(
        val season: Int,
        val episode: Int,
        val normalizedName: String,
        val detail: RawSeasonEpisode
    )

    private fun collectTvHits(queries: List<String>): List<TvHit> {
        val hits = ArrayList<TvHit>()
        val seenIds = HashSet<Int>()
        for (query in queries) {
            val results = try {
                searchTv(query)
            } catch (e: Exception) {
                KLog.w(TAG, "search failed for '$query': ${e.message}")
                continue
            }
            var exactMatch = false
            for (hit in results) {
                if (!seenIds.add(hit.id)) continue
                hits += hit
                if (bestTitleScore(hit, queries) >= SCORE_EXACT) exactMatch = true
            }
            if (exactMatch) break
        }
        return hits
    }

    private fun pickBestTvShow(hits: List<TvHit>, queries: List<String>, year: Int?): TvHit? {
        var best: TvHit? = null
        var bestScore = -1
        for (hit in hits) {
            val titleScore = bestTitleScore(hit, queries)
            if (titleScore <= 0) continue
            val yearBonus = if (year != null && hit.releaseYear != null &&
                abs(hit.releaseYear - year) <= 1
            ) YEAR_MATCH_BONUS else 0
            val score = titleScore + yearBonus
            if (best == null || score > bestScore ||
                (score == bestScore && hit.popularity > best.popularity)
            ) {
                best = hit
                bestScore = score
            }
        }
        if (best != null) return best
        // Фолбэк только при полном отсутствии выбора: единственный TV-результат по всем запросам.
        return hits.singleOrNull()
    }

    private fun bestTitleScore(hit: TvHit, queries: List<String>): Int {
        var best = 0
        for (query in queries) {
            best = maxOf(best, titleScore(hit.title, query))
            hit.originalTitle?.let { original -> best = maxOf(best, titleScore(original, query)) }
            if (best >= SCORE_EXACT) break
        }
        return best
    }

    private fun titleScore(candidate: String, query: String): Int {
        val a = normalizeTitle(candidate)
        val b = normalizeTitle(query)
        if (a.isEmpty() || b.isEmpty()) return 0
        val compactA = a.replace(" ", "")
        val compactB = b.replace(" ", "")
        if (compactA == compactB) return SCORE_EXACT
        if (compactA.length >= 4 && compactB.length >= 4) {
            if (compactA.startsWith(compactB) || compactB.startsWith(compactA)) return SCORE_PREFIX
            if (compactA.contains(compactB) || compactB.contains(compactA)) return SCORE_CONTAINS
        }
        val tokensA = significantTokens(a)
        val tokensB = significantTokens(b)
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0
        val common = tokensA.intersect(tokensB).size
        if (common == 0) return 0
        val overlap = common.toDouble() / minOf(tokensA.size, tokensB.size)
        return when {
            overlap >= 0.8 -> SCORE_TOKEN_STRONG
            overlap >= 0.5 -> SCORE_TOKEN_WEAK
            else -> 0
        }
    }

    private const val SCORE_EXACT = 100
    private const val SCORE_PREFIX = 82
    private const val SCORE_CONTAINS = 68
    private const val SCORE_TOKEN_STRONG = 55
    private const val SCORE_TOKEN_WEAK = 38
    private const val YEAR_MATCH_BONUS = 10

    private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{Nd}]+")
    private val SPACES_REGEX = Regex("\\s+")
    private val SHORT_TOKENS = setOf(
        "the", "a", "an", "and", "of", "to", "in", "on", "no", "wa", "ga", "de", "du"
    )

    private fun normalizeTitle(raw: String): String =
        raw.lowercase()
            .replace('ё', 'е')
            .replace(NON_ALNUM_REGEX, " ")
            .trim()
            .replace(SPACES_REGEX, " ")

    private fun significantTokens(normalized: String): Set<String> =
        normalized.split(' ')
            .filter { it.length > 2 && it !in SHORT_TOKENS }
            .toSet()

    // ---------------------------------------------------------------------------------------------
    // TMDB endpoints
    // ---------------------------------------------------------------------------------------------

    private fun searchTv(query: String): List<TvHit> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val root = getJson("/api/tmdb/search?q=$encoded")
        val results = root.optJSONArray("results") ?: return emptyList()
        val hits = ArrayList<TvHit>(results.length())
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            if (!item.optString("mediaType").equals("tv", ignoreCase = true)) continue
            val id = item.optInt("id", 0)
            val title = item.optString("title").trim()
            if (id <= 0 || title.isEmpty()) continue
            hits += TvHit(
                id = id,
                title = title,
                originalTitle = item.optString("originalTitle")
                    .trim()
                    .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) },
                releaseYear = parseYear(item.opt("releaseYear")?.toString()),
                popularity = item.optDouble("popularity", 0.0).takeIf { it.isFinite() } ?: 0.0
            )
        }
        return hits
    }

    private fun parseYear(raw: String?): Int? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.equals("null", ignoreCase = true)) return null
        val year = text.take(4).toIntOrNull() ?: return null
        return year.takeIf { it in 1900..2100 }
    }

    private fun fetchSeasons(tmdbId: Int): List<TmdbSeason> {
        val root = cachedJson(detailsCache, tmdbId) {
            getJson("/api/tmdb/tv/$tmdbId")
        }
        val seasons = root.optJSONArray("seasons") ?: return emptyList()
        val result = ArrayList<TmdbSeason>(seasons.length())
        for (i in 0 until seasons.length()) {
            val item = seasons.optJSONObject(i) ?: continue
            val number = item.optInt("season_number", 0)
            val count = item.optInt("episode_count", 0)
            // Сезон 0 — спецвыпуски: в абсолютной нумерации серий не участвует,
            // но используется как последний кандидат (см. targetCandidates).
            if (number < 0 || count <= 0) continue
            result += TmdbSeason(number, count)
        }
        return result.sortedBy { it.number }
    }

    private suspend fun fetchSeasonEpisodes(
        tmdbId: Int,
        season: Int
    ): Map<Int, RawSeasonEpisode> = withContext(Dispatchers.IO) {
        val root = cachedJson(seasonCache, seasonCacheKey(tmdbId, season)) {
            getJson("/api/tmdb/tv/$tmdbId/$season")
        }
        val episodes = root.optJSONArray("episodes") ?: return@withContext emptyMap()
        val result = HashMap<Int, RawSeasonEpisode>(episodes.length())
        for (i in 0 until episodes.length()) {
            val item = episodes.optJSONObject(i) ?: continue
            val number = item.optInt("episode_number", 0)
            if (number <= 0) continue
            val score = item.optDouble("vote_average", 0.0)
            val votes = item.optInt("vote_count", 0)
            val name = item.optString("name").trim()
                .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            val airDate = item.optString("air_date").trim()
                .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            result[number] = RawSeasonEpisode(
                score = if (score.isFinite()) score else 0.0,
                votes = votes.coerceAtLeast(0),
                name = name,
                airDate = airDate
            )
        }
        result
    }

    private suspend fun fetchSeasonMaps(
        tmdbId: Int,
        seasons: List<Int>
    ): Map<Int, Map<Int, RawSeasonEpisode>> {
        if (seasons.isEmpty()) return emptyMap()
        return coroutineScope {
            seasons.distinct().map { season ->
                async {
                    season to try {
                        fetchSeasonEpisodes(tmdbId, season)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        KLog.w(TAG, "season $season failed for TMDB $tmdbId: ${e.message}")
                        emptyMap()
                    }
                }
            }.awaitAll().toMap()
        }
    }

    private fun getJson(path: String): JSONObject {
        var lastError: Exception? = null
        for (base in API_BASES) {
            try {
                val request = Request.Builder()
                    .url("$base$path")
                    .header("Accept", "application/json")
                    .header("User-Agent", USER_AGENT)
                    .get()
                    .build()
                val body = httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code} from $base$path")
                    }
                    response.body.string()
                }
                if (body.isBlank()) throw IOException("empty body from $base$path")
                return JSONObject(body)
            } catch (e: Exception) {
                lastError = e
                KLog.w(TAG, "request failed on $base$path: ${e.message}")
            }
        }
        throw IOException("all Wyzie hosts failed for $path", lastError)
    }

    // ---------------------------------------------------------------------------------------------
    // Маппинг серий источника на сезон/серию TMDB
    // ---------------------------------------------------------------------------------------------

    /**
     * Все правдоподобные цели для серии источника, в порядке убывания вероятности.
     * Одна серия может соответствовать нескольким сезонам TMDB: выбирать будет
     * [pickTarget] по первому кандидату с реальной оценкой.
     */
    private fun targetCandidates(episode: AnimeEpisode, seasons: List<TmdbSeason>): List<TmdbTarget> {
        val number = episode.number
        if (number <= 0) return emptyList()

        val realSeasons = seasons.filter { it.number > 0 && it.episodeCount > 0 }.sortedBy { it.number }
        val specials = seasons.firstOrNull { it.number == 0 && it.episodeCount > 0 }

        val encoded = number >= ENCODED_EPISODE_START
        val encodedSeason = if (encoded) number / ENCODED_EPISODE_START else 0
        val episodeInSeason = if (encoded) number % ENCODED_EPISODE_START else number
        if (episodeInSeason <= 0) return emptyList()

        val targets = ArrayList<TmdbTarget>(MAX_SEASONS_PER_CALL + 4)

        // Primary: явный сезон источника (или закодированный в номере) + номер внутри сезона.
        val explicitSeason = episode.season?.takeIf { it > 0 }
        val primarySeason = explicitSeason ?: encodedSeason.takeIf { it > 0 }
        val primaryMeta = primarySeason?.let { season -> realSeasons.firstOrNull { it.number == season } }
        val primaryPlausible = primarySeason != null &&
            (primaryMeta == null || episodeInSeason <= primaryMeta.episodeCount)
        if (primarySeason != null && primaryPlausible) {
            targets += TmdbTarget(primarySeason, episodeInSeason)
        }

        // Абсолютная нумерация по неспециальным сезонам — даже если явный сезон указан:
        // источник мог проставить «сезон 1» всему шоу, а TMDB разбил его на куски.
        var remaining = episodeInSeason
        for (season in realSeasons) {
            if (remaining <= season.episodeCount) {
                targets += TmdbTarget(season.number, remaining)
                break
            }
            remaining -= season.episodeCount
        }

        // Закодированный номер: season * 100000 + episode.
        if (encodedSeason > 0) {
            targets += TmdbTarget(encodedSeason, episodeInSeason)
        }

        // Явный/закодированный сезон вне своего диапазона: всё ещё пробуем, но после
        // абсолютного маппинга.
        if (primarySeason != null && !primaryPlausible) {
            targets += TmdbTarget(primarySeason, episodeInSeason)
        }

        // Источники «только сезон 1» и случаи, когда детали TMDB неполные.
        targets += TmdbTarget(1, episodeInSeason)

        // Номер существует и в других сезонах (источник проставил не тот сезон).
        for (season in realSeasons.take(MAX_SEASONS_PER_CALL)) {
            if (episodeInSeason <= season.episodeCount) {
                targets += TmdbTarget(season.number, episodeInSeason)
            }
        }

        // Последний шанс — спецвыпуски. Оценка проверяется в pickTarget,
        // поэтому спецвыпуск без голосов (vote_average <= 0) не будет использован.
        if (specials != null && episodeInSeason <= specials.episodeCount) {
            targets += TmdbTarget(0, episodeInSeason)
        }

        return targets.distinct()
    }

    private fun pickTarget(
        targets: List<TmdbTarget>,
        seasonEpisodes: Map<Int, Map<Int, RawSeasonEpisode>>
    ): TmdbMatch? {
        for (target in targets) {
            val episode = seasonEpisodes[target.season]?.get(target.episode) ?: continue
            if (!episode.score.isFinite() || episode.score <= 0.0) continue
            return TmdbMatch(target, episode)
        }
        return null
    }

    private fun TmdbMatch.toRating(): EpisodeRating = EpisodeRating(
        score = episode.score,
        votes = episode.votes,
        seasonNumber = target.season,
        tmdbEpisodeNumber = target.episode,
        name = episode.name,
        airDate = episode.airDate
    )

    private fun NamedEpisode.toRating(): EpisodeRating = EpisodeRating(
        score = detail.score,
        votes = detail.votes,
        seasonNumber = season,
        tmdbEpisodeNumber = episode,
        name = detail.name,
        airDate = detail.airDate
    )

    // «Серия 1», «Эпизод 1», «Episode 1», «Special 1», «Сезон 2, Серия 1» и их VPN-варианты
    // ничего не говорят о серии — по таким названиям оценки не подбираем.
    private val SYNTHETIC_EPISODE_TITLE_REGEX = Regex(
        "^(?:(?:season|сезон)\\s+\\d+\\s+)?" +
            "(?:" +
            "(?:series|серия|эпизод|episode|ep|special|specials|спешл|спецвыпуск)\\s+\\d+" +
            "(?:\\s+(?:из|of)\\s+\\d+)?" +
            "|\\d+\\s+(?:series|серия|эпизод|episode|ep)" +
            "|s\\d+e\\d+" +
            ")" +
            "(?:\\s+vpn)?$"
    )

    private fun isSyntheticEpisodeTitle(normalized: String): Boolean =
        normalized.isEmpty() || SYNTHETIC_EPISODE_TITLE_REGEX.matches(normalized)

    private fun strongTitleMatch(source: String, tmdb: String): Boolean {
        if (source.isEmpty() || tmdb.isEmpty()) return false
        if (source == tmdb) return true
        val shorter = if (source.length <= tmdb.length) source else tmdb
        val longer = if (source.length <= tmdb.length) tmdb else source
        return shorter.length >= MIN_TITLE_MATCH_LENGTH && longer.contains(shorter)
    }

    /**
     * Фолбэк по названиям серий: номера могут не совпадать (спецвыпуски, split-cour,
     * сдвиг нумерации), но реальные названия серий обычно совпадают с TMDB.
     */
    private fun applyTitleFallback(
        tmdbId: Int,
        episodes: List<AnimeEpisode>,
        targetsByEpisode: Map<Int, List<TmdbTarget>>,
        seasonEpisodes: Map<Int, Map<Int, RawSeasonEpisode>>,
        unresolved: List<Int>,
        result: MutableMap<Int, EpisodeRating>
    ) {
        if (unresolved.isEmpty()) return
        val unresolvedNumbers = unresolved.toHashSet()

        val namedEpisodes = ArrayList<NamedEpisode>()
        for ((season, episodesInSeason) in seasonEpisodes.entries.sortedBy { it.key }) {
            for ((episodeNumber, raw) in episodesInSeason.entries.sortedBy { it.key }) {
                if (!raw.score.isFinite() || raw.score <= 0.0) continue
                val normalized = raw.name?.let(::normalizeTitle)?.takeIf { it.isNotEmpty() } ?: continue
                if (isSyntheticEpisodeTitle(normalized)) continue
                namedEpisodes += NamedEpisode(season, episodeNumber, normalized, raw)
            }
        }
        if (namedEpisodes.isEmpty()) return

        var matched = 0
        for (episode in episodes) {
            val number = episode.number
            if (number !in unresolvedNumbers || result.containsKey(number)) continue
            val sourceName = episode.title?.let(::normalizeTitle)?.takeIf { it.isNotEmpty() } ?: continue
            if (isSyntheticEpisodeTitle(sourceName)) continue

            val preferredSeasons = targetsByEpisode[number].orEmpty().map { it.season }
            val hit = namedEpisodes
                .asSequence()
                .filter { strongTitleMatch(sourceName, it.normalizedName) }
                .minWithOrNull(
                    compareBy<NamedEpisode>(
                        { candidate ->
                            val index = preferredSeasons.indexOf(candidate.season)
                            if (index >= 0) index else Int.MAX_VALUE
                        },
                        { it.season },
                        { it.episode }
                    )
                ) ?: continue

            result[number] = hit.toRating()
            matched++
        }
        if (matched > 0) {
            KLog.i(TAG, "TMDB $tmdbId: title fallback rated $matched of ${unresolved.size} unresolved episodes")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Кэш
    // ---------------------------------------------------------------------------------------------

    private fun cacheKey(
        queries: List<String>,
        year: Int?,
        episodes: List<AnimeEpisode>
    ): String = buildString {
        append(queries.map(::normalizeTitle).filter { it.isNotEmpty() }.distinct().sorted().joinToString("|"))
        append('#')
        append(year ?: 0)
        append('#')
        append(
            episodes
                .map { "${it.number}:${it.season ?: 0}" }
                .distinct()
                .sorted()
                .joinToString(",")
        )
    }

    private fun cachedRatings(key: String): Map<Int, EpisodeRating>? {
        val entry = ratingsCache[key] ?: return null
        val age = System.currentTimeMillis() - entry.savedAtMs
        if (age in 0..entry.ttlMs) return entry.ratings
        ratingsCache.remove(key)
        return null
    }

    private fun putRatings(key: String, ratings: Map<Int, EpisodeRating>) {
        val now = System.currentTimeMillis()
        if (ratingsCache.size >= MAX_CACHE_ENTRIES) {
            ratingsCache.entries.minByOrNull { it.value.savedAtMs }?.key?.let(ratingsCache::remove)
        }
        ratingsCache[key] = RatingsCacheEntry(
            ratings = ratings,
            savedAtMs = now,
            ttlMs = if (ratings.isEmpty()) EMPTY_TTL_MS else SUCCESS_TTL_MS
        )
    }

    private fun cachedJson(
        cache: ConcurrentHashMap<Int, JsonCacheEntry>,
        key: Int,
        load: () -> JSONObject
    ): JSONObject = cachedJsonInternal(cache, key, load)

    private fun cachedJson(
        cache: ConcurrentHashMap<String, JsonCacheEntry>,
        key: String,
        load: () -> JSONObject
    ): JSONObject = cachedJsonInternal(cache, key, load)

    private fun <K> cachedJsonInternal(
        cache: ConcurrentHashMap<K, JsonCacheEntry>,
        key: K,
        load: () -> JSONObject
    ): JSONObject {
        val now = System.currentTimeMillis()
        val entry = cache[key]
        if (entry != null && now - entry.savedAtMs in 0..SEASON_JSON_TTL_MS) return entry.json
        val json = load()
        if (cache.size >= MAX_JSON_CACHE_ENTRIES) {
            cache.entries.minByOrNull { it.value.savedAtMs }?.key?.let(cache::remove)
        }
        cache[key] = JsonCacheEntry(json, now)
        return json
    }

    private fun seasonCacheKey(tmdbId: Int, season: Int): String = "$tmdbId:$season"
}

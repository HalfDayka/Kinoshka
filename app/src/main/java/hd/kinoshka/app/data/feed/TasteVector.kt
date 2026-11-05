package hd.kinoshka.app.data.feed

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Признаки тайтла в пространстве вкуса: разреженный набор измерений
 * «жанр / страна / десятилетие / тип» + приоритет качества по рейтингу.
 */
data class TasteFeatures(
    val dims: Set<String>,
    val franchiseKey: String? = null,
    val ratingPrior: Double = 0.0
)

/** Разложение скора карточки — целиком уходит в диагностику. */
data class TasteScore(
    val total: Double,
    val centroidPart: Double,
    val sarPart: Double,
    val noise: Double,
    /** Карточка добыта исследованием: шум заметно повлиял на исход. */
    val explored: Boolean
)

fun tasteFeaturesOf(item: FeedItem, genresOverride: List<String>? = null): TasteFeatures {
    val dims = mutableSetOf<String>()
    val genres = genresOverride ?: item.genres.ifEmpty {
        item.sourceGenre?.let { listOf(it) }.orEmpty()
    }
    genres.forEach { g ->
        val k = normalizeGenre(g)
        if (k.isNotBlank()) dims += "g:$k"
    }
    // Теги хентая — собственные измерения вкуса 18+-раздела: лайк по тегу тянет
    // за собой похожесть по тегам, а не только общее «хентай».
    item.tags.forEach { t ->
        val k = t.trim().lowercase()
        if (k.isNotBlank()) dims += "h:$k"
    }
    item.countries.forEach { dims += "c:${it.trim().lowercase()}" }
    item.year?.let { dims += "d:${it / 10 * 10}s" }
    dims += when {
        item.isAnime -> "t:ANIME"
        item.contentType == "MOVIE" -> "t:MOVIE"
        else -> "t:SERIES"
    }
    return TasteFeatures(
        dims = dims,
        franchiseKey = franchiseKeyOf(item.title),
        ratingPrior = item.rating?.let { ((it - 6.5) / 5.0).coerceIn(-0.4, 0.4) } ?: 0.0
    )
}

/**
 * Вектор вкуса пользователя + SAR-память последних голосов.
 *
 * Голоса — источник истины: центроид пересобирается из них, поэтому отмена и смена
 * лайка/дизлайка точные. Библиотечный слой хранится отдельно (priorDims): его можно
 * заменить при следующем изучении библиотеки, не трогая явные голоса.
 */
class TasteVectorStore(context: Context, scope: String = "GLOBAL") {
    private val prefs = context.getSharedPreferences("$PREFS_NAME-$scope", Context.MODE_PRIVATE)

    private var dims: MutableMap<String, Double> = LinkedHashMap()
    private var priorDims: MutableMap<String, Double> = LinkedHashMap()
    private val votes = ArrayDeque<Vote>()
    private var feedbackCount: Int = 0
    private val sessionSeed = Random.nextLong()

    /** Один голос в SAR-памяти: с id тайтла, чтобы переголосование могло его зачеркнуть. */
    private data class Vote(
        val itemId: Int,
        val dims: Set<String>,
        val weight: Double,
        val at: Long = System.currentTimeMillis()
    )

    init {
        runCatching { load() }
            .onFailure { Log.w(TAG, "load failed: ${it.javaClass.simpleName}") }
    }

    fun feedbackCount(): Int = feedbackCount

    /** Топ измерений вкуса по модулю — для просмотра «что система про меня поняла». */
    @Synchronized
    fun centroidTop(): List<Pair<String, Double>> =
        combinedDims().entries.sortedByDescending { kotlin.math.abs(it.value) }.take(14).map { it.key to it.value }

    /** Все измерения вкуса (копия) — для сводки «Всё» поверх векторов разделов. */
    @Synchronized
    fun centroidDims(): Map<String, Double> = combinedDims()

    @Synchronized
    fun applyVote(itemId: Int, features: TasteFeatures, liked: Boolean) {
        val delta = if (liked) LIKE_DELTA else DISLIKE_DELTA
        // Переголосование заменяет старый голос, а не добавляет второй.
        removeVotesFor(itemId)
        votes.addLast(Vote(itemId, features.dims, delta))
        while (votes.size > VOTES_MAX) votes.removeFirst()
        feedbackCount = votes.size
        rebuildDims()
        persist()
    }

    /** Отмена голоса: убирает ровно этот голос и пересобирает центроид. */
    @Synchronized
    fun undoVote(itemId: Int, features: TasteFeatures, wasLiked: Boolean) {
        removeVotesFor(itemId)
        feedbackCount = votes.size
        rebuildDims()
        persist()
    }

    /** Библиотечный слой: заменяет предыдущий, не смешиваясь с явными голосами. */
    @Synchronized
    fun applyLibrarySignals(
        genres: Map<String, Double>,
        countries: Map<String, Double>,
        decades: Map<String, Double>
    ) {
        val combined = LinkedHashMap<String, Double>()
        genres.entries.forEach { (k, v) -> combined["g:${k.trim().lowercase()}"] = v }
        countries.entries.forEach { (k, v) -> combined["c:${k.trim().lowercase()}"] = v * 0.8 }
        decades.entries.forEach { (k, v) -> combined["d:${k.trim().lowercase()}"] = v * 0.6 }
        val maxAbs = combined.values.maxOfOrNull { kotlin.math.abs(it) } ?: 0.0
        priorDims = if (maxAbs < 1e-6) {
            LinkedHashMap()
        } else {
            LinkedHashMap(combined.mapValues { (_, v) -> (v / maxAbs) * LIBRARY_PRIOR_WEIGHT })
        }
        persist()
    }

    /** Онбординг: выбранные жанры сразу видны в «Мои вкусы» и влияют на центроид. */
    @Synchronized
    fun addOnboardingGenres(genres: List<String>) {
        genres.forEach { raw ->
            val key = "g:${normalizeGenre(raw)}"
            if (key.length > 2) {
                priorDims[key] = (priorDims[key] ?: 0.0) + ONBOARDING_PRIOR_WEIGHT
            }
        }
        persist()
    }

    @Synchronized
    fun resetPrior() {
        priorDims.clear()
        persist()
    }

    @Synchronized
    fun resetAll() {
        dims.clear()
        priorDims.clear()
        votes.clear()
        feedbackCount = 0
        persist()
    }

    @Synchronized
    fun scoreOf(features: TasteFeatures): TasteScore {
        val n = feedbackCount.coerceAtLeast(1)
        val sigma = 0.30 * exp(-n / 35.0)
        // Детерминированный шум в рамках сессии: один и тот же тайтл не должен
        // пересортировываться при каждом повторном проходе ранжирования.
        val noise = if (sigma > 1e-4) {
            val rnd = Random((features.hashCode().toLong() * 31L) xor sessionSeed)
            rnd.nextDouble(-2.0, 2.0) * sigma
        } else 0.0

        val centroidPart = cosineWithCentroid(features.dims)
        val sarPart = sarSum(features.dims)

        val total = 0.9 * centroidPart + 1.3 * sarPart + features.ratingPrior + noise
        return TasteScore(
            total = total,
            centroidPart = centroidPart,
            sarPart = sarPart,
            noise = noise,
            explored = kotlin.math.abs(noise) > 0.10
        )
    }

    /** Жаккар по измерениям: |A∩B| / |A∪B|; пустые наборы считаем непохожими. */
    fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.count { it in b }.toDouble()
        return inter / (a.size + b.size - inter)
    }

    private fun combinedDims(): Map<String, Double> {
        if (priorDims.isEmpty()) return dims.toMap()
        val result = dims.toMutableMap()
        priorDims.forEach { (k, v) -> result[k] = (result[k] ?: 0.0) + v }
        return result
    }

    private fun cosineWithCentroid(itemDims: Set<String>): Double {
        if (itemDims.isEmpty() || dims.isEmpty() && priorDims.isEmpty()) return 0.0
        val centroid = combinedDims()
        var dot = 0.0
        var normSq = 0.0
        for (v in centroid.values) normSq += v * v
        for (d in itemDims) dot += centroid[d] ?: 0.0
        val norm = sqrt(normSq)
        if (norm < 1e-6) return 0.0
        return dot / norm / sqrt(itemDims.size.toDouble())
    }

    /** SAR: Σ вес_голоса × жаккар(кандидат, голосованный), нормированный числом голосов. */
    private fun sarSum(itemDims: Set<String>): Double {
        if (votes.isEmpty()) return 0.0
        val now = System.currentTimeMillis()
        var sum = 0.0
        var norm = 0.0
        for (vote in votes) {
            val ageDays = ((now - vote.at).coerceAtLeast(0L) / DAY_MS).toDouble()
            val recency = exp(-ln(2.0) * ageDays / SAR_HALF_LIFE_DAYS)
            val w = vote.weight * recency
            sum += w * jaccard(itemDims, vote.dims)
            norm += kotlin.math.abs(w)
        }
        if (norm < 1e-6) return 0.0
        return (sum / norm).coerceIn(-1.5, 1.5)
    }

    private fun removeVotesFor(itemId: Int) {
        for (i in votes.indices.reversed()) {
            if (votes[i].itemId == itemId) votes.removeAt(i)
        }
    }

    /** Центроид из голосов с временным затуханием + отдельный библиотечный prior. */
    private fun rebuildDims() {
        dims.clear()
        val now = System.currentTimeMillis()
        votes.forEach { vote ->
            val ageDays = ((now - vote.at).coerceAtLeast(0L) / DAY_MS).toDouble()
            val recency = exp(-ln(2.0) * ageDays / CENTROID_HALF_LIFE_DAYS)
            val contribution = vote.weight * recency * 0.25
            vote.dims.forEach { d -> dims[d] = (dims[d] ?: 0.0) + contribution }
        }
    }

    @Synchronized
    private fun persist() {
        val root = JSONObject()
        val dObj = JSONObject()
        dims.forEach { (k, v) -> dObj.put(k, v) }
        root.put("dims", dObj)
        val pObj = JSONObject()
        priorDims.forEach { (k, v) -> pObj.put(k, v) }
        root.put("prior", pObj)
        root.put("n", feedbackCount)
        val arr = JSONArray()
        votes.forEach { v ->
            arr.put(
                JSONObject()
                    .put("i", v.itemId)
                    .put("d", JSONArray(v.dims))
                    .put("w", v.weight)
                    .put("at", v.at)
            )
        }
        root.put("votes", arr)
        prefs.edit().putString(KEY_STATE, root.toString()).apply()
    }

    private fun load() {
        val raw = prefs.getString(KEY_STATE, null) ?: return
        val root = JSONObject(raw)
        val dObj = root.optJSONObject("dims") ?: JSONObject()
        for (k in dObj.keys()) dims[k] = dObj.optDouble(k, 0.0)
        val pObj = root.optJSONObject("prior") ?: JSONObject()
        for (k in pObj.keys()) priorDims[k] = pObj.optDouble(k, 0.0)
        feedbackCount = root.optInt("n", 0)
        root.optJSONArray("votes")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val set = mutableSetOf<String>()
                val dArr = o.optJSONArray("d") ?: JSONArray()
                for (j in 0 until dArr.length()) set.add(dArr.getString(j))
                votes.addLast(
                    Vote(
                        itemId = o.optInt("i", 0),
                        dims = set,
                        weight = o.optDouble("w", 1.0),
                        at = o.optLong("at", System.currentTimeMillis())
                    )
                )
            }
        }
        // Старые версии хранили только dims/votes — пересобираем центроид,
        // чтобы после обновления не осталось «застывших» весов.
        rebuildDims()
    }

    companion object {
        private const val TAG = "TasteVector"
        private const val PREFS_NAME = "feed_taste_vector"
        private const val KEY_STATE = "state"
        private const val VOTES_MAX = 60
        private const val DAY_MS = 24L * 60L * 60L * 1000L
        private const val CENTROID_HALF_LIFE_DAYS = 90.0
        private const val SAR_HALF_LIFE_DAYS = 45.0
        private const val LIBRARY_PRIOR_WEIGHT = 0.9
        private const val ONBOARDING_PRIOR_WEIGHT = 0.7

        /** Вклад голоса: лайк +1, дизлайк −1.5 (дизлайк информативнее лайка). */
        const val LIKE_DELTA = 1.0
        const val DISLIKE_DELTA = -1.5

        /** Затухание старых измерений на каждый новый голос. */
        private const val DECAY = 0.98
    }
}

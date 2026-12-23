package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.MovieCatalogResult
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * Opt-in live audit of ALL built-in sources ([PlaybackSources.ALL]) through the real
 * [SourceHealthChecker] (staged deep probe L0-L2, public resolver probes, real network).
 *
 * Skipped by default so the normal unit-test suite / CI stays offline and fast.
 * Run explicitly with `KINO_LIVE_AUDIT=1` (e.g. Gradle `--tests` for this class).
 *
 * Besides the health report, for every picker source ([PlaybackSources.ANIME_IDS] and
 * [PlaybackSources.MOVIE_IDS]) that health marked HEALTHY/DEGRADED, one additional
 * public catalog/picker call is made (30 s timeout) to catch resolver failures hidden
 * behind an optimistic health result.
 *
 * Output:
 *  - stdout table (id | status | ok | latencyMs | message | stages: [...]) + summary;
 *  - JSON report in `<app>/build/reports/live-source-audit.json` (never committed).
 * Messages are already sanitized by [SourceHealthEvaluator]; probe details never contain
 * URLs or tokens.
 */
class LiveSourceAuditTest {

    @Before
    fun requireLiveOptIn() {
        assumeTrue(
            "Live source audit is opt-in: set KINO_LIVE_AUDIT=1 to run it",
            System.getenv("KINO_LIVE_AUDIT") == "1"
        )
    }

    @Test
    fun `live deep audit of all built in sources`() {
        val generatedAt = Instant.now().toString()
        val ids = PlaybackSources.ALL.map { it.id }
        val auditStarted = System.currentTimeMillis()

        val (healths, pickerResults) = runBlocking {
            val health = SourceHealthChecker.checkAll(
                ids = ids,
                timeoutMs = HEALTH_TIMEOUT_MS,
                deep = true
            )
            val probes = runPickerProbes(health)
            health to probes
        }
        val auditDurationMs = (System.currentTimeMillis() - auditStarted).coerceAtLeast(0L)

        assertEquals("every built-in source must have a health result", ids.size, healths.size)
        ids.forEach { id -> assertEquals("missing health for $id", true, healths.containsKey(id)) }

        println("=== KINO LIVE SOURCE AUDIT ===")
        println(
            "generatedAt=$generatedAt deep=true timeoutMs=$HEALTH_TIMEOUT_MS " +
                "sources=${ids.size} durationMs=$auditDurationMs"
        )
        for (info in PlaybackSources.ALL) {
            val health = healths[info.id] ?: missingHealth(info.id)
            println(formatHealthLine(info, health))
        }

        val counts = SourceHealthStatus.values().associateWith { status ->
            healths.values.count { it.status == status }
        }
        println(
            "SUMMARY: total=${ids.size} " +
                counts.entries.joinToString(" ") { "${it.key}=${it.value}" }
        )
        val problems = healths.values
            .filter { !it.ok }
            .joinToString(", ") { "${it.id}(${it.status})" }
            .ifEmpty { "none" }
        println("NOT_OK SOURCES: $problems")

        println("--- PICKER PROBES (public catalog calls, timeoutMs=$PICKER_TIMEOUT_MS) ---")
        for (probe in pickerResults) {
            println(
                "${probe.sourceId} | ${probe.kind} | ${probe.outcome} | " +
                    "${probe.durationMs}ms | ${probe.call} | ${probe.detail}"
            )
        }
        val pickerOk = pickerResults.count { it.outcome == "OK" }
        val pickerEmpty = pickerResults.count { it.outcome == "EMPTY" }
        val pickerFailed = pickerResults.count {
            it.outcome == "ERROR" || it.outcome == "TIMEOUT" || it.outcome == "UNAVAILABLE"
        }
        val pickerSkipped = pickerResults.count { it.outcome == "SKIPPED" }
        println(
            "PICKER SUMMARY: total=${pickerResults.size} OK=$pickerOk EMPTY=$pickerEmpty " +
                "FAILED=$pickerFailed SKIPPED=$pickerSkipped"
        )

        val report = buildReport(
            generatedAt = generatedAt,
            healths = healths,
            counts = counts,
            pickerResults = pickerResults,
            auditDurationMs = auditDurationMs
        )
        val reportFile = reportFile()
        try {
            reportFile.parentFile?.mkdirs()
            reportFile.writeText(report.toString(2), Charsets.UTF_8)
            println("REPORT: ${reportFile.absolutePath}")
        } catch (e: Throwable) {
            println("REPORT WRITE FAILED: ${e.javaClass.simpleName}")
        }
    }

    private fun missingHealth(id: String): SourceHealth = SourceHealth(
        id = id,
        ok = false,
        latencyMs = 0L,
        message = "No health result",
        status = SourceHealthStatus.UNKNOWN
    )

    private fun formatHealthLine(info: PlaybackSourceInfo, health: SourceHealth): String {
        val stages = health.stages.joinToString(", ") { result ->
            val base = "${result.stage.name}:${result.status.name}"
            val failure = result.failure
            if (failure == null) {
                base
            } else {
                val http = failure.httpStatus?.toString() ?: "-"
                "$base(${failure.code.name}/$http)"
            }
        }
        return "${info.id} | ${health.status} | ok=${health.ok} | ${health.latencyMs}ms | " +
            "${health.message} | stages: [$stages]"
    }

    // ============================ Picker probes (opt-in live) ============================

    private data class PickerProbeDef(
        val sourceId: String,
        val kind: String,
        val call: String,
        val block: suspend () -> PickerOutcome
    )

    private data class PickerOutcome(val outcome: String, val detail: String)

    private data class PickerProbeResult(
        val sourceId: String,
        val kind: String,
        val call: String,
        val outcome: String,
        val detail: String,
        val durationMs: Long
    )

    private suspend fun runPickerProbes(healths: Map<String, SourceHealth>): List<PickerProbeResult> =
        coroutineScope {
            val definitions = buildList {
                for (id in PlaybackSources.ANIME_IDS) {
                    val type = PlaybackSources.animeSourceTypeFor(id)
                    add(
                        PickerProbeDef(
                            sourceId = id,
                            kind = "ANIME_PICKER",
                            call = "AnimeStreamResolver.fetchSourceMedia($PROBE_SHIKIMORI_ID, " +
                                "\"$PROBE_ANIME_TITLE\", ${type.name}, $PROBE_ANIME_TITLE_ALIASES)"
                        ) {
                            val rows = AnimeStreamResolver.fetchSourceMedia(
                                PROBE_SHIKIMORI_ID,
                                PROBE_ANIME_TITLE,
                                type,
                                PROBE_ANIME_TITLE_ALIASES
                            )
                            if (rows.isEmpty()) {
                                PickerOutcome("EMPTY", "translations=0 episodes=0")
                            } else {
                                val episodes = rows.sumOf { it.episodes.size }
                                PickerOutcome("OK", "translations=${rows.size} episodes=$episodes")
                            }
                        }
                    )
                }
                for (id in PlaybackSources.MOVIE_IDS) {
                    add(moviePickerProbeDef(id))
                }
            }
            definitions.map { def ->
                async {
                    val health = healths[def.sourceId]
                    if (health == null || !health.ok) {
                        PickerProbeResult(
                            sourceId = def.sourceId,
                            kind = def.kind,
                            call = def.call,
                            outcome = "SKIPPED",
                            detail = "health=${health?.status ?: SourceHealthStatus.UNKNOWN}",
                            durationMs = 0L
                        )
                    } else {
                        executePickerProbe(def)
                    }
                }
            }.awaitAll()
        }

    private fun moviePickerProbeDef(id: String): PickerProbeDef = when (id) {
        PlaybackSources.KODIK -> PickerProbeDef(
            sourceId = id,
            kind = "MOVIE_PICKER",
            call = "MovieStreamResolver.loadCatalog(kp=$PROBE_KINOPOISK_ID)"
        ) {
            when (val catalog = MovieStreamResolver.loadCatalog(movieProbeRequest())) {
                is MovieCatalogResult.Available -> {
                    val episodes = catalog.candidates.sumOf { it.episodes.size }
                    PickerOutcome(
                        "OK",
                        "candidates=${catalog.candidates.size} episodes=$episodes"
                    )
                }
                is MovieCatalogResult.Unavailable ->
                    PickerOutcome("UNAVAILABLE", "reason=${catalog.reason}")
            }
        }
        PlaybackSources.RUTUBE -> PickerProbeDef(
            sourceId = id,
            kind = "MOVIE_PICKER",
            call = "RutubeApi.resolve(kp=$PROBE_KINOPOISK_ID)"
        ) {
            parseOutcome(RutubeApi.resolve(movieProbeRequest()))
        }
        PlaybackSources.FILMIX -> PickerProbeDef(
            sourceId = id,
            kind = "MOVIE_PICKER",
            call = "FilmixApi.resolve(kp=$PROBE_KINOPOISK_ID)"
        ) {
            val token = hd.kinoshka.app.data.local.FilmixAuthRuntime.token()
            if (token.isNullOrBlank()) {
                PickerOutcome("SKIPPED", "Filmix account is not linked")
            } else {
                parseOutcome(FilmixApi.resolve(movieProbeRequest(), token))
            }
        }
        PlaybackSources.COLLAPS -> PickerProbeDef(
            sourceId = id,
            kind = "MOVIE_PICKER",
            call = "DdbbStreamResolver.fetchSourceParses(kp=$PROBE_KINOPOISK_ID)[collaps]"
        ) {
            val parses = DdbbStreamResolver.fetchSourceParses(PROBE_KINOPOISK_ID)
            val collaps = parses.filter { it.sourceName.equals("collaps", ignoreCase = true) }
            if (collaps.isEmpty()) {
                PickerOutcome("EMPTY", "collaps=0 allParses=${parses.size}")
            } else {
                PickerOutcome("OK", "collaps=${collaps.size} ${parseDetail(collaps.first())}")
            }
        }
        PlaybackSources.ALLOHA -> PickerProbeDef(
            sourceId = id,
            kind = "MOVIE_PICKER",
            call = "AllohaApi.fetch(kp=$PROBE_KINOPOISK_ID)"
        ) {
            parseOutcome(AllohaApi.fetch(PROBE_KINOPOISK_ID))
        }
        PlaybackSources.VIDEOHUB -> PickerProbeDef(
            sourceId = id,
            kind = "MOVIE_PICKER",
            call = "VideoHubApi.fetch(kp=$PROBE_KINOPOISK_ID, isSeries=false)"
        ) {
            parseOutcome(VideoHubApi.fetch(PROBE_KINOPOISK_ID, false))
        }
        else -> PickerProbeDef(
            sourceId = id,
            kind = "MOVIE_PICKER",
            call = "none"
        ) {
            PickerOutcome("SKIPPED", "no picker probe defined")
        }
    }

    private suspend fun executePickerProbe(def: PickerProbeDef): PickerProbeResult {
        val started = System.currentTimeMillis()
        val outcome = try {
            withTimeoutOrNull(PICKER_TIMEOUT_MS) { def.block() }
                ?: PickerOutcome("TIMEOUT", "no answer in ${PICKER_TIMEOUT_MS}ms")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            PickerOutcome("ERROR", e.javaClass.simpleName)
        }
        val durationMs = (System.currentTimeMillis() - started).coerceAtLeast(0L)
        return PickerProbeResult(
            sourceId = def.sourceId,
            kind = def.kind,
            call = def.call,
            outcome = outcome.outcome,
            detail = outcome.detail,
            durationMs = durationMs
        )
    }

    private fun parseOutcome(parse: DdbbStreamResolver.SourceParse?): PickerOutcome =
        if (parse == null) {
            PickerOutcome("EMPTY", "parse=null")
        } else {
            PickerOutcome("OK", parseDetail(parse))
        }

    private fun parseDetail(parse: DdbbStreamResolver.SourceParse): String =
        "voiceRows=${parse.voiceRows.size} tracks=${parse.tracks.size} " +
            "qualities=${parse.qualities.size} url=${if (parse.url.isNotBlank()) "yes" else "no"}"

    private fun movieProbeRequest(): MoviePlaybackRequest = MoviePlaybackRequest(
        kinopoiskId = PROBE_KINOPOISK_ID,
        imdbId = null,
        titles = listOf(PROBE_MOVIE_TITLE),
        year = PROBE_MOVIE_YEAR,
        kind = MovieContentKind.MOVIE
    )

    // ============================ JSON report ============================

    private fun buildReport(
        generatedAt: String,
        healths: Map<String, SourceHealth>,
        counts: Map<SourceHealthStatus, Int>,
        pickerResults: List<PickerProbeResult>,
        auditDurationMs: Long
    ): JSONObject {
        val summary = JSONObject()
        summary.put("total", PlaybackSources.ALL.size)
        counts.forEach { (status, count) -> summary.put(status.name, count) }

        val sourcesArray = JSONArray()
        for (info in PlaybackSources.ALL) {
            val health = healths[info.id] ?: missingHealth(info.id)
            val stagesArray = JSONArray()
            for (stage in health.stages) {
                val stageJson = JSONObject()
                stageJson.put("stage", stage.stage.name)
                stageJson.put("status", stage.status.name)
                stageJson.put("durationMs", stage.durationMs)
                val failure = stage.failure
                if (failure == null) {
                    stageJson.put("failure", JSONObject.NULL)
                } else {
                    stageJson.put(
                        "failure",
                        JSONObject()
                            .put("code", failure.code.name)
                            .put("httpStatus", failure.httpStatus ?: JSONObject.NULL)
                            .put("retryAfterMs", failure.retryAfterMs ?: JSONObject.NULL)
                    )
                }
                stagesArray.put(stageJson)
            }
            val sourceJson = JSONObject()
                .put("id", info.id)
                .put("displayName", info.displayName)
                .put("needsVpn", info.needsVpn)
                .put("categories", JSONArray(info.categories.map { it.name }))
                .put("status", health.status.name)
                .put("ok", health.ok)
                .put("latencyMs", health.latencyMs)
                .put("message", health.message)
                .put("deep", health.deep)
                .put("stages", stagesArray)
            sourcesArray.put(sourceJson)
        }

        val pickerArray = JSONArray()
        for (probe in pickerResults) {
            pickerArray.put(
                JSONObject()
                    .put("sourceId", probe.sourceId)
                    .put("kind", probe.kind)
                    .put("call", probe.call)
                    .put("outcome", probe.outcome)
                    .put("detail", probe.detail)
                    .put("durationMs", probe.durationMs)
            )
        }

        return JSONObject()
            .put("generatedAt", generatedAt)
            .put("deep", true)
            .put("timeoutMs", HEALTH_TIMEOUT_MS)
            .put("durationMs", auditDurationMs)
            .put("summary", summary)
            .put("sources", sourcesArray)
            .put("pickerProbes", pickerArray)
    }

    private fun reportFile(): File {
        val userDir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val appDir = when {
            File(userDir, "app/build.gradle.kts").isFile -> File(userDir, "app")
            userDir.name == "app" -> userDir
            File(userDir, "build.gradle.kts").isFile -> userDir
            else -> File(userDir, "app")
        }
        return File(File(appDir, "build/reports"), "live-source-audit.json")
    }

    private companion object {
        const val HEALTH_TIMEOUT_MS = 45_000L
        const val PICKER_TIMEOUT_MS = 30_000L

        /** Same public probes the health checker uses. */
        const val PROBE_KINOPOISK_ID = SourceHealthChecker.PROBE_KINOPOISK_ID
        const val PROBE_SHIKIMORI_ID = 1
        const val PROBE_ANIME_TITLE = "Ковбой Бибоп"
        val PROBE_ANIME_TITLE_ALIASES = listOf("Cowboy Bebop")
        const val PROBE_MOVIE_TITLE = "Матрица"
        const val PROBE_MOVIE_YEAR = 1999
    }
}

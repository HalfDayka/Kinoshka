package hd.kinoshka.desktop

import com.google.gson.JsonParser
import hd.kinoshka.app.data.model.DdbbEpisodeTrack
import hd.kinoshka.app.data.source.DdbbStreamResolver
import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.data.source.SourceParseNative
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Desktop-JNA parity/golden для SourceParse: merge, translationSources, HLS ladder и
 * turbo config ladder на общих фикстурах `test-fixtures/parity/source_parse/`.
 *
 * Каждый вход прогоняется через нативный провайдер `SourceParseNative` и через
 * Kotlin-фолбэк (провайдер временно отключается) и сверяется с общим `expected.json`.
 */
class SourceParseFixtureParityTest {

    private fun requireNative() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            DesktopRustCore.isLoaded && SourceParseNative.provider != null,
        )
    }

    private fun <T> kotlinOnly(block: () -> T): T {
        val saved = SourceParseNative.provider
        SourceParseNative.provider = null
        return try {
            block()
        } finally {
            SourceParseNative.provider = saved
        }
    }

    private fun expectedJson(): JSONObject =
        JSONObject(SourceFixtureLoader.text("parity/source_parse/expected.json"))

    private fun stringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>(obj.length())
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out[key] = obj.optString(key)
        }
        return out
    }

    private fun nestedStringMap(obj: JSONObject?): Map<String, Map<String, String>> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, Map<String, String>>(obj.length())
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val nested = obj.optJSONObject(key) ?: continue
            out[key] = stringMap(nested)
        }
        return out
    }

    private fun pairs(array: JSONArray?): List<Pair<String, String>> {
        if (array == null) return emptyList()
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                val row = array.optJSONArray(index) ?: continue
                if (row.length() < 2) continue
                add(row.getString(0) to row.getString(1))
            }
        }
    }

    private fun parseTrack(obj: JSONObject): DdbbEpisodeTrack {
        val titleValue = obj.opt("title")
        val title = if (titleValue == null || titleValue == JSONObject.NULL) {
            null
        } else {
            titleValue.toString().takeIf { it.isNotBlank() }
        }
        val audioValue = obj.opt("audioTrackIndex")
        val audioTrackIndex = if (audioValue == null || audioValue == JSONObject.NULL) {
            null
        } else {
            (audioValue as? Number)?.toInt()
        }
        return DdbbEpisodeTrack(
            dubId = obj.optString("dubId"),
            dubTitle = obj.optString("dubTitle"),
            seasonNumber = obj.optInt("seasonNumber", 0),
            episodeNumber = obj.optInt("episodeNumber", 0),
            title = title,
            playerUrl = obj.optString("playerUrl"),
            audioTrackIndex = audioTrackIndex,
        )
    }

    private fun parses(array: JSONArray): List<DdbbStreamResolver.SourceParse> =
        buildList(array.length()) {
            for (index in 0 until array.length()) {
                val obj = array.getJSONObject(index)
                add(
                    DdbbStreamResolver.SourceParse(
                        sourceName = obj.optString("sourceName"),
                        url = obj.optString("url"),
                        headers = stringMap(obj.optJSONObject("headers")),
                        qualities = stringMap(obj.optJSONObject("qualities")),
                        voiceRows = pairs(obj.optJSONArray("voiceRows")),
                        tracks = obj.optJSONArray("tracks")?.let { tracks ->
                            buildList(tracks.length()) {
                                for (trackIndex in 0 until tracks.length()) {
                                    add(parseTrack(tracks.getJSONObject(trackIndex)))
                                }
                            }
                        }.orEmpty(),
                        ladders = nestedStringMap(obj.optJSONObject("ladders")),
                        headersByUrl = nestedStringMap(obj.optJSONObject("headersByUrl")),
                    )
                )
            }
        }

    private fun toSourceParse(obj: JSONObject): DdbbStreamResolver.SourceParse =
        DdbbStreamResolver.SourceParse(
            sourceName = obj.optString("sourceName"),
            url = obj.optString("url"),
            headers = stringMap(obj.optJSONObject("headers")),
            qualities = stringMap(obj.optJSONObject("qualities")),
            voiceRows = pairs(obj.optJSONArray("voiceRows")),
            tracks = obj.optJSONArray("tracks")?.let { tracks ->
                buildList(tracks.length()) {
                    for (index in 0 until tracks.length()) {
                        add(parseTrack(tracks.getJSONObject(index)))
                    }
                }
            }.orEmpty(),
            ladders = nestedStringMap(obj.optJSONObject("ladders")),
            headersByUrl = nestedStringMap(obj.optJSONObject("headersByUrl")),
        )

    private fun ladderMap(array: JSONArray): Map<String, String> =
        pairs(array).toMap(LinkedHashMap())

    private fun ladderOrder(array: JSONArray): List<String> =
        pairs(array).map { it.first }

    private fun expectedBestRung(case: JSONObject): String? =
        if (case.isNull("bestRung")) null else case.getString("bestRung")

    @Test
    fun `merge fixture matches kotlin and rust golden`() {
        requireNative()
        val expectedRoot = expectedJson()
        val case = expectedRoot.getJSONObject("mergePriority")
        val inputText = SourceFixtureLoader.text(case.getString("input"))
        val inputParses = parses(JSONArray(inputText))
        assertEquals(3, inputParses.size)
        val expectedMerged = toSourceParse(case.getJSONObject("merged"))

        val native = SourceParseNative.merge(inputParses)
        assertNotNull("native merge вернул null", native)
        val kotlin = kotlinOnly { DdbbStreamResolver.mergeSourceParses(inputParses) }
        assertEquals("Kotlin fallback merge != golden", expectedMerged, kotlin)
        assertEquals("native merge != golden", expectedMerged, native)
        assertEquals("Kotlin и Rust merge различаются", kotlin, native)

        val merged = native!!
        assertEquals("Turbo", merged.sourceName)
        assertEquals("https://turbo.fixture.invalid/movie/1080.mp4", merged.url)
        assertEquals(
            mapOf(
                "Referer" to "https://turbo.fixture.invalid/",
                "User-Agent" to "KinoFixtures/1.0",
                "Origin" to "https://turbo.fixture.invalid",
            ),
            merged.headers,
        )
        assertEquals(
            mapOf(
                "1080p" to "https://turbo.fixture.invalid/movie/1080.mp4",
                "720p" to "https://turbo.fixture.invalid/movie/720.mp4",
            ),
            merged.qualities,
        )
        assertEquals(
            listOf(
                "Дубляж" to "https://turbo.fixture.invalid/movie/1080.mp4",
                "Многоголосая" to "https://turbo.fixture.invalid/movie/720.mp4",
                "Оригинал" to "https://turbo.fixture.invalid/movie/orig.mp4",
                "Озвучка 2" to "https://videocdn.fixture.invalid/x/voice2.mp4",
                "Субтитры" to "https://collaps.fixture.invalid/subs.m3u8",
            ),
            merged.voiceRows,
        )
        assertEquals(4, merged.tracks.size)
        assertEquals(
            listOf("turbo|dub", "turbo|dub", "videocdn|netflix", "collaps|subs"),
            merged.tracks.map { it.dubId },
        )
        assertEquals(
            listOf(1, 1, 1, 2),
            merged.tracks.map { it.seasonNumber },
        )
        assertEquals(
            listOf(1, 2, 1, 1),
            merged.tracks.map { it.episodeNumber },
        )
        assertEquals(
            listOf("Серия 1", "Серия 2", null, "Серия 1"),
            merged.tracks.map { it.title },
        )
        assertEquals(
            listOf(0, null, 2, null),
            merged.tracks.map { it.audioTrackIndex },
        )
        assertEquals(
            "https://turbo.fixture.invalid/s/1/1-dub.mp4",
            merged.tracks.first().playerUrl,
        )
        assertTrue(
            "дублирующийся по (dubId, season, episode) трек VideoCDN не должен попасть в tracks",
            merged.tracks.none { it.playerUrl == "https://videocdn.fixture.invalid/dup.mp4" },
        )
        assertEquals(4, merged.ladders.size)
        assertEquals(
            mapOf("1080p" to "https://turbo.fixture.invalid/s/1/1-1080.mp4", "720p" to "https://turbo.fixture.invalid/s/1/1-720.mp4"),
            merged.ladders["https://turbo.fixture.invalid/s/1/1-dub.mp4"],
        )
        assertEquals(
            mapOf(
                "Referer" to "https://turbo.fixture.invalid/",
                "User-Agent" to "KinoFixtures/1.0",
                "Origin" to "https://turbo.fixture.invalid",
            ),
            merged.headersByUrl["https://turbo.fixture.invalid/movie/720.mp4"],
        )
        assertEquals(
            mapOf(
                "Referer" to "https://videocdn.fixture.invalid/",
                "User-Agent" to "KinoFixtures/1.0",
            ),
            merged.headersByUrl["https://videocdn.fixture.invalid/dup.mp4"],
        )
        assertEquals(
            mapOf(
                "Referer" to "https://videocdn.fixture.invalid/",
                "User-Agent" to "KinoFixtures/1.0",
            ),
            merged.headersByUrl["https://videocdn.fixture.invalid/s/1/1-480.mp4"],
        )
        assertNull(
            "устаревший headersByUrl из входа не должен попадать в результат",
            merged.headersByUrl["https://stale.fixture.invalid/ignored.mp4"],
        )
        assertEquals(19, merged.headersByUrl.size)

        // Порядок вставки в сыром JSON Rust-ядра (до декодирования через org.json).
        val active = requireNotNull(SourceParseNative.provider)
        val rawMerged = requireNotNull(active.mergeJson(inputText))
        val expectedGson = JsonParser.parseString(
            SourceFixtureLoader.text("parity/source_parse/expected.json")
        ).asJsonObject.getAsJsonObject("mergePriority").getAsJsonObject("merged")
        val rawGson = JsonParser.parseString(rawMerged).asJsonObject
        assertEquals(expectedGson, rawGson)
        assertEquals(
            expectedGson.getAsJsonObject("ladders").keySet().toList(),
            rawGson.getAsJsonObject("ladders").keySet().toList(),
        )
        assertEquals(
            expectedGson.getAsJsonObject("headersByUrl").keySet().toList(),
            rawGson.getAsJsonObject("headersByUrl").keySet().toList(),
        )

        val expectedSources = stringMap(case.getJSONObject("translationSources"))
        val nativeSources = SourceParseNative.translationSources(inputParses)
        val kotlinSources = kotlinOnly { DdbbStreamResolver.translationSources(inputParses) }
        assertEquals(expectedSources, nativeSources)
        assertEquals(expectedSources, kotlinSources)
        assertEquals(kotlinSources, nativeSources)
    }

    @Test
    fun `translation sources fixture matches kotlin and rust golden`() {
        requireNative()
        val expectedRoot = expectedJson()
        val case = expectedRoot.getJSONObject("translationSources")
        val inputText = SourceFixtureLoader.text(case.getString("input"))
        val inputParses = parses(JSONArray(inputText))
        assertEquals(4, inputParses.size)
        val expected = stringMap(case.getJSONObject("expected"))

        val native = SourceParseNative.translationSources(inputParses)
        val kotlin = kotlinOnly { DdbbStreamResolver.translationSources(inputParses) }
        assertEquals("Kotlin fallback translationSources != golden", expected, kotlin)
        assertEquals("native translationSources != golden", expected, native)
        assertEquals("Kotlin и Rust translationSources различаются", kotlin, native)
        assertEquals(
            listOf("Дубляж", "Многоголосая", "Оригинал", "Субтитры"),
            kotlin.keys.toList(),
        )

        val active = requireNotNull(SourceParseNative.provider)
        val raw = JsonParser.parseString(requireNotNull(active.translationSourcesJson(inputText)))
            .asJsonObject
        assertEquals(
            listOf("Дубляж", "Многоголосая", "Оригинал", "Субтитры"),
            raw.keySet().toList(),
        )
        assertEquals("Turbo", raw.get("Дубляж").asString)
        assertEquals("VideoCDN", raw.get("Оригинал").asString)
        assertEquals("Collaps", raw.get("Субтитры").asString)
    }

    @Test
    fun `hls ladder fixtures match kotlin and rust golden`() {
        requireNative()
        val expectedRoot = expectedJson()
        val cases = expectedRoot.getJSONArray("hlsLadders")
        assertEquals(5, cases.length())
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val fixture = case.getString("fixture")
            val masterUrl = case.getString("masterUrl")
            val body = SourceFixtureLoader.text(fixture)
            val expectedLadder = ladderMap(case.getJSONArray("ladder"))
            val expectedOrder = ladderOrder(case.getJSONArray("ladder"))

            val native = DdbbStreamResolver.parseHlsVariantLadder(body, masterUrl)
            val kotlin = kotlinOnly { DdbbStreamResolver.parseHlsVariantLadder(body, masterUrl) }
            assertEquals("$fixture: Kotlin ladder != golden", expectedLadder, kotlin)
            assertEquals("$fixture: native ladder != golden", expectedLadder, native)
            assertEquals("$fixture: Kotlin и Rust ladder различаются", kotlin, native)
            assertEquals("$fixture: native порядок качеств", expectedOrder, native.keys.toList())
            assertEquals("$fixture: Kotlin порядок качеств", expectedOrder, kotlin.keys.toList())

            val expectedBest = expectedBestRung(case)
            val nativeBest = DdbbStreamResolver.bestOfLadder(native)
                ?.let { "${it.first}|${it.second}" }
            val kotlinBest = DdbbStreamResolver.bestOfLadder(kotlin)
                ?.let { "${it.first}|${it.second}" }
            assertEquals("$fixture: native best-of-ladder", expectedBest, nativeBest)
            assertEquals("$fixture: Kotlin best-of-ladder", expectedBest, kotlinBest)
        }
    }

    @Test
    fun `turbo config ladder fixture matches kotlin and rust golden`() {
        requireNative()
        val expectedRoot = expectedJson()
        val case = expectedRoot.getJSONObject("turboLadder")
        val input = SourceFixtureLoader.text(case.getString("fixture")).trim()
        val expectedLadder = ladderMap(case.getJSONArray("ladder"))
        val expectedOrder = ladderOrder(case.getJSONArray("ladder"))

        val native = SourceParseNative.parseLadder(input)
        assertNotNull("native parseLadder вернул null", native)
        val kotlin = kotlinOnly { DdbbStreamResolver.parseLadder(input) }
        assertEquals("Kotlin fallback parseLadder != golden", expectedLadder, kotlin)
        assertEquals("native parseLadder != golden", expectedLadder, native)
        assertEquals("Kotlin и Rust parseLadder различаются", kotlin, native)
        assertEquals("native порядок качеств", expectedOrder, native!!.keys.toList())
        assertEquals("Kotlin порядок качеств", expectedOrder, kotlin.keys.toList())

        val expectedBest = expectedBestRung(case)
        val nativeBest = DdbbStreamResolver.bestOfLadder(native)
            ?.let { "${it.first}|${it.second}" }
        val kotlinBest = DdbbStreamResolver.bestOfLadder(kotlin)
            ?.let { "${it.first}|${it.second}" }
        assertEquals("native best-of-ladder", expectedBest, nativeBest)
        assertEquals("Kotlin best-of-ladder", expectedBest, kotlinBest)
    }

    @Test
    fun `broken and empty inputs are safe and match golden`() {
        requireNative()
        val expectedRoot = expectedJson()
        val case = expectedRoot.getJSONObject("broken")
        val broken = SourceFixtureLoader.text(case.getString("fixture"))
        val expectedNone = toSourceParse(case.getJSONObject("noneSource"))
        val expectedSources = stringMap(case.getJSONObject("translationSources"))

        val active = requireNotNull(SourceParseNative.provider)
        val rawMerged = requireNotNull(active.mergeJson(broken))
        assertEquals(
            "сырой native merge на битом входе != none-source",
            expectedNone,
            toSourceParse(JSONObject(rawMerged)),
        )
        val rawSources = requireNotNull(active.translationSourcesJson(broken))
        assertEquals("{}", rawSources)
        assertEquals(expectedSources, stringMap(JSONObject(rawSources)))

        val nativeEmpty = SourceParseNative.merge(emptyList())
        val kotlinEmpty = kotlinOnly { DdbbStreamResolver.mergeSourceParses(emptyList()) }
        assertEquals("Kotlin fallback merge(empty) != none-source", expectedNone, kotlinEmpty)
        assertEquals("native merge(empty) != none-source", expectedNone, nativeEmpty)
        assertEquals("Kotlin и Rust merge(empty) различаются", kotlinEmpty, nativeEmpty)

        assertEquals(
            "Kotlin fallback translationSources(empty)",
            expectedSources,
            kotlinOnly { DdbbStreamResolver.translationSources(emptyList()) },
        )
        assertEquals(
            "native translationSources(empty)",
            expectedSources,
            SourceParseNative.translationSources(emptyList()),
        )

        assertEquals(
            "native parseLadder на битом входе",
            emptyMap<String, String>(),
            SourceParseNative.parseLadder(broken),
        )
        assertEquals(
            "Kotlin parseLadder на пустом входе",
            emptyMap<String, String>(),
            kotlinOnly { DdbbStreamResolver.parseLadder("") },
        )
        assertEquals(
            "native HLS ladder на битом входе",
            emptyMap<String, String>(),
            DdbbStreamResolver.parseHlsVariantLadder(
                broken,
                "https://cdn.fixture.invalid/hls/master.m3u8",
            ),
        )
        assertEquals(
            "Kotlin HLS ladder на пустом входе",
            emptyMap<String, String>(),
            kotlinOnly {
                DdbbStreamResolver.parseHlsVariantLadder(
                    "",
                    "https://cdn.fixture.invalid/hls/master.m3u8",
                )
            },
        )
        assertTrue(expectedNone.voiceRows.isEmpty())
        assertTrue(expectedNone.tracks.isEmpty())
        assertTrue(expectedNone.ladders.isEmpty())
    }
}

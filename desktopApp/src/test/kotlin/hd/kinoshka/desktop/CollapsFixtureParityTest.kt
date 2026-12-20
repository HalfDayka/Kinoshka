package hd.kinoshka.desktop

import hd.kinoshka.app.data.model.DdbbEpisodeTrack
import hd.kinoshka.app.data.source.DdbbStreamResolver
import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.data.source.GenericEmbedNative
import hd.kinoshka.app.data.source.VideocdnNative
import hd.kinoshka.app.data.source.WebmasterNative
import hd.kinoshka.app.data.source.WebmasterStreamSources
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Desktop-JNA parity/golden для Collaps и связанных webmaster-парсеров на общих
 * фикстурах `test-fixtures/sources/collaps/` и ожиданиях
 * `test-fixtures/parity/collaps/expected.json`.
 *
 * `parseCollapsMakePlayer`, `collapsEmbedParse`, `parseGenericEmbed` и `collapsEdl`
 * сравниваются native (Rust) ↔ Kotlin fallback ↔ golden. `parseCollapsMaster` —
 * Kotlin-only (Rust-пары нет), его golden проверяется напрямую, а собираемые им EDL
 * строки проходят через Rust `collaps_edl`. VideoCDN `files` проверяется через
 * `VideocdnNative` ↔ Kotlin fallback ↔ golden (Rust-пара в `sources/videocdn.rs`).
 */
class CollapsFixtureParityTest {

    private fun requireNative() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            DesktopRustCore.isLoaded &&
                WebmasterNative.provider != null &&
                GenericEmbedNative.provider != null &&
                VideocdnNative.provider != null,
        )
    }

    private fun <T> withoutWebmaster(block: () -> T): T {
        val saved = WebmasterNative.provider
        WebmasterNative.provider = null
        return try {
            block()
        } finally {
            WebmasterNative.provider = saved
        }
    }

    private fun <T> withoutGeneric(block: () -> T): T {
        val saved = GenericEmbedNative.provider
        GenericEmbedNative.provider = null
        return try {
            block()
        } finally {
            GenericEmbedNative.provider = saved
        }
    }

    private fun <T> withoutVideocdn(block: () -> T): T {
        val saved = VideocdnNative.provider
        VideocdnNative.provider = null
        return try {
            block()
        } finally {
            VideocdnNative.provider = saved
        }
    }

    private fun <T> pureCollapsKotlin(block: () -> T): T =
        withoutWebmaster { withoutGeneric { block() } }

    private fun expectedJson(): JSONObject =
        JSONObject(SourceFixtureLoader.text("parity/collaps/expected.json"))

    private fun optionalString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.getString(key)
    }

    private fun optionalInt(obj: JSONObject, key: String): Int? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.getInt(key)
    }

    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { array.getString(it) }
    }

    private fun intList(array: JSONArray?): List<Int> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { array.getInt(it) }
    }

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

    private fun collapsParseFromJson(obj: JSONObject): WebmasterStreamSources.CollapsParse {
        val seasons = obj.optJSONArray("seasons")?.let { array ->
            (0 until array.length()).map { index ->
                val season = array.getJSONObject(index)
                val episodes = season.optJSONArray("episodes")?.let { episodeArray ->
                    (0 until episodeArray.length()).map { episodeIndex ->
                        val episode = episodeArray.getJSONObject(episodeIndex)
                        WebmasterStreamSources.CollapsEpisode(
                            number = episode.getInt("number"),
                            hls = episode.getString("hls"),
                            title = optionalString(episode, "title"),
                            audioNames = stringList(episode.optJSONArray("audioNames")),
                            audioOrder = intList(episode.optJSONArray("audioOrder")),
                            mp4 = optionalString(episode, "mp4"),
                        )
                    }
                }.orEmpty()
                WebmasterStreamSources.CollapsSeason(
                    number = season.getInt("number"),
                    episodes = episodes,
                )
            }
        }.orEmpty()
        return WebmasterStreamSources.CollapsParse(
            seasons = seasons,
            movieHls = optionalString(obj, "movieHls"),
            movieAudio = stringList(obj.optJSONArray("movieAudio")),
            movieMp4 = optionalString(obj, "movieMp4"),
        )
    }

    private fun trackFromJson(obj: JSONObject): DdbbEpisodeTrack =
        DdbbEpisodeTrack(
            dubId = obj.getString("dubId"),
            dubTitle = obj.getString("dubTitle"),
            seasonNumber = obj.getInt("seasonNumber"),
            episodeNumber = obj.getInt("episodeNumber"),
            title = optionalString(obj, "title"),
            playerUrl = obj.getString("playerUrl"),
            audioTrackIndex = optionalInt(obj, "audioTrackIndex"),
        )

    private fun sourceParseFromJson(obj: JSONObject): DdbbStreamResolver.SourceParse =
        DdbbStreamResolver.SourceParse(
            sourceName = obj.getString("sourceName"),
            url = obj.getString("url"),
            headers = stringMap(obj.optJSONObject("headers")),
            qualities = stringMap(obj.optJSONObject("qualities")),
            voiceRows = pairs(obj.optJSONArray("voiceRows")),
            tracks = obj.optJSONArray("tracks")?.let { array ->
                (0 until array.length()).map { trackFromJson(array.getJSONObject(it)) }
            }.orEmpty(),
            ladders = nestedStringMap(obj.optJSONObject("ladders")),
            headersByUrl = nestedStringMap(obj.optJSONObject("headersByUrl")),
        )

    private fun expectedVideocdnFiles(
        case: JSONObject,
    ): LinkedHashMap<String, LinkedHashMap<String?, LinkedHashMap<String, String>>> {
        val out = LinkedHashMap<String, LinkedHashMap<String?, LinkedHashMap<String, String>>>()
        val translations = case.getJSONArray("perTranslation")
        for (index in 0 until translations.length()) {
            val translation = translations.getJSONObject(index)
            val translationId = translation.getString("translationId")
            val folders = LinkedHashMap<String?, LinkedHashMap<String, String>>()
            val folderArray = translation.getJSONArray("folders")
            for (folderIndex in 0 until folderArray.length()) {
                val folder = folderArray.getJSONObject(folderIndex)
                val folderKey = folder.getString("folderKey").takeIf { it.isNotEmpty() }
                val ladder = LinkedHashMap<String, String>()
                val ladderArray = folder.getJSONArray("ladder")
                for (ladderIndex in 0 until ladderArray.length()) {
                    val pair = ladderArray.getJSONArray(ladderIndex)
                    ladder[pair.getString(0)] = pair.getString(1)
                }
                folders[folderKey] = ladder
            }
            out[translationId] = folders
        }
        return out
    }

    private fun assertVideocdnOrder(
        label: String,
        expected: Map<String, Map<String?, Map<String, String>>>,
        actual: Map<String, Map<String?, Map<String, String>>>,
    ) {
        assertEquals("$label: порядок переводов", expected.keys.toList(), actual.keys.toList())
        for ((translationId, expectedFolders) in expected) {
            val actualFolders = actual.getValue(translationId)
            assertEquals(
                "$label: порядок папок $translationId",
                expectedFolders.keys.toList(),
                actualFolders.keys.toList(),
            )
            for ((folderKey, expectedLadder) in expectedFolders) {
                val actualLadder = actualFolders.getValue(folderKey)
                assertEquals(
                    "$label: порядок качеств $translationId/$folderKey",
                    expectedLadder.keys.toList(),
                    actualLadder.keys.toList(),
                )
            }
        }
    }

    @Test
    fun `parseCollapsMakePlayer fixtures match kotlin and rust golden`() {
        requireNative()
        val fixtures = expectedJson().getJSONObject("parseCollapsMakePlayer")
        assertEquals(3, fixtures.length())
        val names = fixtures.keys()
        var checked = 0
        while (names.hasNext()) {
            val name = names.next()
            val want = fixtures.getJSONObject(name)
            val html = SourceFixtureLoader.text("sources/collaps/$name")
            val native = WebmasterNative.parseCollapsMakePlayer(html)
            val viaSource = WebmasterStreamSources.parseCollapsMakePlayer(html)
            val kotlin = withoutWebmaster {
                WebmasterStreamSources.parseCollapsMakePlayer(html)
            }

            if (!want.getBoolean("parsed")) {
                assertNull("$name: native должен вернуть null", native)
                assertNull("$name: viaSource должен вернуть null", viaSource)
                assertNull("$name: Kotlin fallback должен вернуть null", kotlin)
            } else {
                val expected = collapsParseFromJson(want.getJSONObject("value"))
                assertNotNull("$name: native вернул null", native)
                assertNotNull("$name: Kotlin fallback вернул null", kotlin)
                assertEquals("$name: native != golden", expected, native)
                assertEquals("$name: viaSource != golden", expected, viaSource)
                assertEquals("$name: Kotlin fallback != golden", expected, kotlin)
                assertEquals("$name: Kotlin и Rust различаются", kotlin, native)
            }
            checked += 1
        }
        assertEquals("Ожидались все 3 Collaps makePlayer-фикстуры", 3, checked)
    }

    @Test
    fun `collapsEmbedParse fixtures match kotlin and rust golden`() {
        requireNative()
        val cases = expectedJson().getJSONArray("collapsEmbedParse")
        assertTrue(cases.length() >= 4)
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val id = case.getString("id")
            val html = SourceFixtureLoader.text(case.getString("fixture"))
            val typeName = case.getString("typeName")
            val headers = stringMap(case.optJSONObject("headers"))
            val qualities = stringMap(case.optJSONObject("qualities"))
            val expected = if (case.isNull("expected")) {
                null
            } else {
                sourceParseFromJson(case.getJSONObject("expected"))
            }

            val native = DdbbStreamResolver.collapsEmbedParse(
                typeName,
                headers,
                qualities,
                html,
            )
            val kotlin = pureCollapsKotlin {
                DdbbStreamResolver.collapsEmbedParse(typeName, headers, qualities, html)
            }
            if (expected == null) {
                assertNull("$id: native должен вернуть null", native)
                assertNull("$id: Kotlin fallback должен вернуть null", kotlin)
            } else {
                assertEquals("$id: native != golden", expected, native)
                assertEquals("$id: Kotlin fallback != golden", expected, kotlin)
                assertEquals("$id: Kotlin и Rust различаются", kotlin, native)
            }
        }
    }

    @Test
    fun `parseGenericEmbed fixtures match kotlin and rust golden`() {
        requireNative()
        val cases = expectedJson().getJSONArray("genericEmbed")
        assertTrue(cases.length() >= 3)
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val id = case.getString("id")
            val html = SourceFixtureLoader.text(case.getString("fixture"))
            val sourceName = case.getString("sourceName")
            val dubIdPrefix = case.getString("dubIdPrefix")
            val embedUrl = case.getString("embedUrl")
            val headers = stringMap(case.optJSONObject("headers"))
            val expected = if (case.isNull("expected")) {
                null
            } else {
                sourceParseFromJson(case.getJSONObject("expected"))
            }

            val native = DdbbStreamResolver.parseGenericEmbed(
                sourceName,
                dubIdPrefix,
                embedUrl,
                html,
                headers,
            )
            val kotlin = pureCollapsKotlin {
                DdbbStreamResolver.parseGenericEmbed(
                    sourceName,
                    dubIdPrefix,
                    embedUrl,
                    html,
                    headers,
                )
            }
            if (expected == null) {
                assertNull("$id: native должен вернуть null", native)
                assertNull("$id: Kotlin fallback должен вернуть null", kotlin)
            } else {
                assertEquals("$id: native != golden", expected, native)
                assertEquals("$id: Kotlin fallback != golden", expected, kotlin)
                assertEquals("$id: Kotlin и Rust различаются", kotlin, native)
            }
        }
    }

    @Test
    fun `collaps master and edl fixtures match kotlin and rust golden`() {
        requireNative()
        val expectedRoot = expectedJson()
        val masters = expectedRoot.getJSONObject("collapsMaster")
        assertEquals(2, masters.length())
        val names = masters.keys()
        var checked = 0
        while (names.hasNext()) {
            val name = names.next()
            val case = masters.getJSONObject(name)
            val masterUrl = case.getString("masterUrl")
            val master = SourceFixtureLoader.text("sources/collaps/$name")
            val expectedAudio = stringList(case.getJSONArray("audioUris"))
            val expectedVariants = LinkedHashMap<String, String>()
            val variantsArray = case.getJSONArray("variants")
            for (index in 0 until variantsArray.length()) {
                val pair = variantsArray.getJSONArray(index)
                expectedVariants[pair.getString(0)] = pair.getString(1)
            }

            val parsed = WebmasterStreamSources.parseCollapsMaster(masterUrl, master)
            assertEquals("$name: audioUris", expectedAudio, parsed.audioUris)
            assertEquals(
                "$name: порядок вариантов",
                expectedVariants.keys.toList(),
                parsed.variants.keys.toList(),
            )
            assertEquals("$name: variants", expectedVariants, parsed.variants)

            val expectedLadderOrder = stringList(case.getJSONArray("ladderOrder"))
            if (case.isNull("ladders")) {
                assertNull(
                    "$name: native ladder должен быть null",
                    WebmasterStreamSources.buildCollapsMasterLadder(masterUrl, master, 0),
                )
                assertNull(
                    "$name: Kotlin fallback ladder должен быть null",
                    withoutWebmaster {
                        WebmasterStreamSources.buildCollapsMasterLadder(masterUrl, master, 0)
                    },
                )
            } else {
                val ladders = case.getJSONObject("ladders")
                val audioKeys = ladders.keys()
                var ladderCount = 0
                while (audioKeys.hasNext()) {
                    val audioKey = audioKeys.next()
                    val audioIndex = audioKey.toInt()
                    val expectedLadder = stringMap(ladders.getJSONObject(audioKey))
                    val nativeLadder = WebmasterStreamSources.buildCollapsMasterLadder(
                        masterUrl,
                        master,
                        audioIndex,
                    )
                    val kotlinLadder = withoutWebmaster {
                        WebmasterStreamSources.buildCollapsMasterLadder(
                            masterUrl,
                            master,
                            audioIndex,
                        )
                    }
                    assertNotNull("$name: native ladder audio=$audioIndex", nativeLadder)
                    assertNotNull("$name: Kotlin ladder audio=$audioIndex", kotlinLadder)
                    assertEquals(
                        "$name: native ladder audio=$audioIndex != golden",
                        expectedLadder,
                        nativeLadder,
                    )
                    assertEquals(
                        "$name: Kotlin ladder audio=$audioIndex != golden",
                        expectedLadder,
                        kotlinLadder,
                    )
                    assertEquals(
                        "$name: ladder parity audio=$audioIndex",
                        kotlinLadder,
                        nativeLadder,
                    )
                    assertEquals(
                        "$name: native ladder order audio=$audioIndex",
                        expectedLadderOrder,
                        nativeLadder!!.keys.toList(),
                    )
                    assertEquals(
                        "$name: Kotlin ladder order audio=$audioIndex",
                        expectedLadderOrder,
                        kotlinLadder!!.keys.toList(),
                    )
                    ladderCount += 1
                }
                assertTrue("$name: ожидались лестницы", ladderCount >= 1)
            }
            checked += 1
        }
        assertEquals("Ожидались 2 Collaps master-фикстуры", 2, checked)

        val edlCases = expectedRoot.getJSONArray("collapsEdl")
        assertTrue(edlCases.length() >= 4)
        for (index in 0 until edlCases.length()) {
            val case = edlCases.getJSONObject(index)
            val video = case.getString("videoUrl")
            val audio = optionalString(case, "audioUrl")
            val want = case.getString("expected")
            assertEquals(
                "native collapsEdl video=$video audio=$audio",
                want,
                WebmasterNative.collapsEdl(video, audio),
            )
            assertEquals(
                "kotlin collapsEdl video=$video audio=$audio",
                want,
                withoutWebmaster { WebmasterStreamSources.collapsEdl(video, audio) },
            )
        }
    }

    @Test
    fun `videocdn files fixtures match kotlin and rust golden`() {
        requireNative()
        val cases = expectedJson().getJSONObject("videocdnFiles")
        assertEquals(3, cases.length())
        val names = cases.keys()
        var checked = 0
        while (names.hasNext()) {
            val name = names.next()
            val case = cases.getJSONObject(name)
            val text = SourceFixtureLoader.text("sources/collaps/$name")
            val filesValue = if (name.endsWith(".html")) {
                val extracted = WebmasterStreamSources.extractVideocdnFilesValue(text)
                assertNotNull("$name: extractVideocdnFilesValue вернул null", extracted)
                if (case.has("extractPrefix") && !case.isNull("extractPrefix")) {
                    assertTrue(
                        "$name: files value не начинается с ожидаемого префикса",
                        extracted!!.startsWith(case.getString("extractPrefix")),
                    )
                }
                extracted!!
            } else {
                text
            }

            val expectedFiles = expectedVideocdnFiles(case)
            val nativeFiles = WebmasterStreamSources.parseVideocdnFiles(filesValue).perTranslation
            val kotlinFiles = withoutVideocdn {
                WebmasterStreamSources.parseVideocdnFiles(filesValue).perTranslation
            }
            assertEquals("$name: native != golden", expectedFiles, nativeFiles)
            assertEquals("$name: Kotlin fallback != golden", expectedFiles, kotlinFiles)
            assertEquals("$name: Kotlin и Rust различаются", kotlinFiles, nativeFiles)
            assertVideocdnOrder("$name native", expectedFiles, nativeFiles)
            assertVideocdnOrder("$name kotlin", expectedFiles, kotlinFiles)
            checked += 1
        }
        assertEquals("Ожидались все 3 VideoCDN files-фикстуры", 3, checked)
        assertNull(
            "extractVideocdnFilesValue без id=files",
            WebmasterStreamSources.extractVideocdnFilesValue("<html></html>"),
        )
    }

    @Test
    fun `broken and empty inputs are safe and match golden`() {
        requireNative()
        val expectedRoot = expectedJson()
        val brokenHtml = SourceFixtureLoader.text("sources/collaps/embed_broken.html")

        assertNull("native broken makePlayer", WebmasterNative.parseCollapsMakePlayer(brokenHtml))
        assertNull(
            "kotlin broken makePlayer",
            withoutWebmaster { WebmasterStreamSources.parseCollapsMakePlayer(brokenHtml) },
        )
        assertNull(
            "native collapsEmbedParse без qualities",
            DdbbStreamResolver.collapsEmbedParse("collaps", emptyMap(), emptyMap(), brokenHtml),
        )
        assertNull(
            "kotlin collapsEmbedParse без qualities",
            pureCollapsKotlin {
                DdbbStreamResolver.collapsEmbedParse(
                    "collaps",
                    emptyMap(),
                    emptyMap(),
                    brokenHtml,
                )
            },
        )
        assertNull(
            "native parseGenericEmbed на пустом входе",
            DdbbStreamResolver.parseGenericEmbed("custom", "p|", "", "", emptyMap()),
        )
        assertNull(
            "kotlin parseGenericEmbed на пустом входе",
            pureCollapsKotlin {
                DdbbStreamResolver.parseGenericEmbed("custom", "p|", "", "", emptyMap())
            },
        )

        val invalidMaster = SourceFixtureLoader.text("sources/collaps/master_invalid.m3u8")
        val invalidUrl = expectedRoot.getJSONObject("collapsMaster")
            .getJSONObject("master_invalid.m3u8")
            .getString("masterUrl")
        val parsed = WebmasterStreamSources.parseCollapsMaster(invalidUrl, invalidMaster)
        assertTrue("invalid master audioUris", parsed.audioUris.isEmpty())
        assertTrue("invalid master variants", parsed.variants.isEmpty())
        assertNull(
            "native invalid master ladder",
            WebmasterStreamSources.buildCollapsMasterLadder(invalidUrl, invalidMaster, 0),
        )
        assertNull(
            "kotlin invalid master ladder",
            withoutWebmaster {
                WebmasterStreamSources.buildCollapsMasterLadder(invalidUrl, invalidMaster, 0)
            },
        )
        assertNull(
            "empty master ladder",
            WebmasterStreamSources.buildCollapsMasterLadder(invalidUrl, "", 0),
        )
        assertEquals("", WebmasterNative.collapsEdl("", null))
        assertEquals(
            "",
            withoutWebmaster { WebmasterStreamSources.collapsEdl("", null) },
        )
    }
}

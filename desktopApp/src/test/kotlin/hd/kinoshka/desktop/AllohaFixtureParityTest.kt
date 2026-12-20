package hd.kinoshka.desktop

import hd.kinoshka.app.data.source.AllohaApi
import hd.kinoshka.app.data.source.AllohaNative
import hd.kinoshka.app.data.source.DdbbStreamResolver
import hd.kinoshka.app.data.source.DesktopRustCore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Desktop-JNA parity/golden для Alloha на общих фикстурах `test-fixtures/sources/alloha/`
 * и ожиданиях `test-fixtures/parity/alloha/expected.json`.
 *
 * Каждая фикстура прогоняется через нативный C ABI (`AllohaNative`) и через исторический
 * Kotlin-фолбэк (провайдер временно отключается), после чего сравнивается с общим golden.
 * Порядок ключей JSON-объектов в org.json не определён, поэтому для полей, где первый
 * победитель зависит от порядка обхода (`url` вложенных сезонов, дублирующиеся названия
 * озвучек), golden задаёт список допустимых вариантов, а не единственное значение.
 */
class AllohaFixtureParityTest {

    private fun requireNative() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            DesktopRustCore.isLoaded && AllohaNative.provider != null,
        )
    }

    private fun <T> kotlinOnly(block: () -> T): T {
        val saved = AllohaNative.provider
        AllohaNative.provider = null
        return try {
            block()
        } finally {
            AllohaNative.provider = saved
        }
    }

    private data class NormalizedTrack(
        val dubId: String,
        val dubTitle: String,
        val seasonNumber: Int,
        val episodeNumber: Int,
        val title: String?,
        val playerUrl: String,
    )

    private data class NormalizedAlloha(
        val sourceName: String,
        val url: String,
        val headers: Map<String, String>,
        val qualities: Map<String, String>,
        val voiceRows: List<Pair<String, String>>,
        val tracks: List<NormalizedTrack>,
        val ladders: Map<String, Map<String, String>>,
        val headersByUrl: Map<String, Map<String, String>>,
    )

    private fun normalize(parse: DdbbStreamResolver.SourceParse): NormalizedAlloha =
        NormalizedAlloha(
            sourceName = parse.sourceName,
            url = parse.url,
            headers = parse.headers,
            qualities = parse.qualities,
            voiceRows = parse.voiceRows,
            tracks = parse.tracks.map { track ->
                NormalizedTrack(
                    dubId = track.dubId,
                    dubTitle = track.dubTitle,
                    seasonNumber = track.seasonNumber,
                    episodeNumber = track.episodeNumber,
                    title = track.title,
                    playerUrl = track.playerUrl,
                )
            },
            ladders = parse.ladders,
            headersByUrl = parse.headersByUrl,
        )

    private fun expectedJson(): JSONObject =
        JSONObject(SourceFixtureLoader.text("parity/alloha/expected.json"))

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

    private fun expectedTracks(array: JSONArray): List<NormalizedTrack> =
        buildList(array.length()) {
            for (index in 0 until array.length()) {
                val track = array.getJSONObject(index)
                val titleValue = track.opt("title")
                val title = if (titleValue == null || titleValue == JSONObject.NULL) {
                    null
                } else {
                    titleValue.toString()
                }
                add(
                    NormalizedTrack(
                        dubId = track.getString("dubId"),
                        dubTitle = track.getString("dubTitle"),
                        seasonNumber = track.getInt("seasonNumber"),
                        episodeNumber = track.getInt("episodeNumber"),
                        title = title,
                        playerUrl = track.getString("playerUrl"),
                    )
                )
            }
        }

    private fun allowedStrings(expected: Any): List<String> {
        val array = expected as? JSONArray
            ?: throw AssertionError("Ожидался JSONArray допустимых значений, получено: $expected")
        return (0 until array.length()).map { array.getString(it) }
    }

    private fun assertStringOrAllowedEquals(actual: String, expected: Any, label: String) {
        when (expected) {
            is JSONArray -> {
                val allowed = allowedStrings(expected)
                assertTrue("$label: '$actual' не входит в $allowed", actual in allowed)
            }
            is String -> assertEquals(label, expected, actual)
            else -> throw AssertionError("$label: неожиданный тип golden-значения: $expected")
        }
    }

    private fun assertMapOrAllowedEquals(
        actual: Map<String, String>,
        expected: Any,
        label: String,
    ) {
        when (expected) {
            is JSONArray -> {
                val allowed = (0 until expected.length()).map { index ->
                    stringMap(expected.getJSONObject(index))
                }
                assertTrue("$label: $actual не входит в $allowed", actual in allowed)
            }
            is JSONObject -> assertEquals(label, stringMap(expected), actual)
            else -> throw AssertionError("$label: неожиданный тип golden-значения: $expected")
        }
    }

    private fun assertGolden(
        label: String,
        actual: NormalizedAlloha,
        want: JSONObject,
        expectedSourceName: String,
    ) {
        assertEquals("$label.sourceName", expectedSourceName, actual.sourceName)
        assertEquals("$label.headers", stringMap(want.getJSONObject("headers")), actual.headers)
        assertEquals("$label.qualities invariant", mapOf("Auto" to actual.url), actual.qualities)
        assertMapOrAllowedEquals(actual.qualities, want.get("qualities"), "$label.qualities")
        assertStringOrAllowedEquals(actual.url, want.get("url"), "$label.url")
        assertEquals(
            "$label.ladders",
            nestedStringMap(want.getJSONObject("ladders")),
            actual.ladders,
        )
        assertEquals(
            "$label.headersByUrl",
            nestedStringMap(want.getJSONObject("headersByUrl")),
            actual.headersByUrl,
        )
        assertEquals(
            "$label.tracks",
            expectedTracks(want.getJSONArray("tracks")),
            actual.tracks,
        )

        val expectedRows = want.getJSONArray("voiceRows")
        assertEquals("$label.voiceRows count", expectedRows.length(), actual.voiceRows.size)
        val expectedAllowed = LinkedHashMap<String, List<String>>()
        for (index in 0 until expectedRows.length()) {
            val row = expectedRows.getJSONArray(index)
            val title = row.getString(0)
            val allowed = allowedStrings(row.get(1))
            assertTrue("$label: пустой golden allowed list для '$title'", allowed.isNotEmpty())
            assertNull("$label: дублирующийся golden title '$title'", expectedAllowed.put(title, allowed))
        }
        val actualTitles = HashSet<String>()
        for ((title, url) in actual.voiceRows) {
            assertTrue("$label: пустой title озвучки", title.isNotBlank())
            assertTrue("$label: дублирующийся title '$title'", actualTitles.add(title))
            val allowed = expectedAllowed[title]
            assertNotNull("$label: неожиданный title озвучки '$title'", allowed)
            assertTrue(
                "$label: URL озвучки '$title' ($url) не входит в $allowed",
                url in allowed!!,
            )
            assertTrue("$label: URL озвучки '$title' отсутствует в ladders: $url", url in actual.ladders)
        }
        assertEquals("$label.voiceRows titles", expectedAllowed.keys, actualTitles)
    }

    private fun assertParity(
        label: String,
        kotlin: NormalizedAlloha,
        native: NormalizedAlloha,
        want: JSONObject,
    ) {
        assertEquals("$label parity.sourceName", kotlin.sourceName, native.sourceName)
        assertEquals("$label parity.headers", kotlin.headers, native.headers)
        assertEquals("$label parity.ladders", kotlin.ladders, native.ladders)
        assertEquals("$label parity.headersByUrl", kotlin.headersByUrl, native.headersByUrl)
        assertEquals("$label parity.tracks", kotlin.tracks, native.tracks)

        val expectedUrl = want.get("url")
        if (expectedUrl is JSONArray) {
            // Вложенные сезоны/эпизоды обходятся Kotlin JSONObject и Rust serde в разном
            // порядке, поэтому первый URL/qualities может отличаться, оставаясь допустимым.
            val allowed = allowedStrings(expectedUrl)
            assertTrue("$label parity: native.url '$native.url' не входит в $allowed", native.url in allowed)
            assertTrue("$label parity: kotlin.url '$kotlin.url' не входит в $allowed", kotlin.url in allowed)
            assertEquals("$label parity.native.qualities", mapOf("Auto" to native.url), native.qualities)
            assertEquals("$label parity.kotlin.qualities", mapOf("Auto" to kotlin.url), kotlin.qualities)
        } else {
            assertEquals("$label parity.url", kotlin.url, native.url)
            assertEquals("$label parity.qualities", kotlin.qualities, native.qualities)
        }

        val nativeRows = native.voiceRows.toMap()
        val kotlinRows = kotlin.voiceRows.toMap()
        assertEquals("$label parity.voiceRow titles", nativeRows.keys, kotlinRows.keys)
        val expectedRows = want.getJSONArray("voiceRows")
        val allowedByTitle = LinkedHashMap<String, List<String>>()
        for (index in 0 until expectedRows.length()) {
            val row = expectedRows.getJSONArray(index)
            allowedByTitle[row.getString(0)] = allowedStrings(row.get(1))
        }
        for ((title, nativeUrl) in nativeRows) {
            val kotlinUrl = kotlinRows.getValue(title)
            val allowed = allowedByTitle.getValue(title)
            if (allowed.size == 1) {
                assertEquals("$label parity.voiceRow '$title' URL", nativeUrl, kotlinUrl)
                assertEquals("$label parity.voiceRow '$title' golden", allowed.single(), nativeUrl)
            } else {
                assertTrue("$label parity.voiceRow '$title' native URL '$nativeUrl'", nativeUrl in allowed)
                assertTrue("$label parity.voiceRow '$title' kotlin URL '$kotlinUrl'", kotlinUrl in allowed)
            }
        }
    }

    @Test
    fun `catalog fixtures match kotlin and rust golden`() {
        requireNative()
        val expectedRoot = expectedJson()
        val expectedSourceName = expectedRoot.getString("sourceName")
        val fixtures = expectedRoot.getJSONObject("fixtures")
        val names = fixtures.keys()
        var checked = 0
        while (names.hasNext()) {
            val fileName = names.next()
            val want = fixtures.getJSONObject(fileName)
            val body = SourceFixtureLoader.text("sources/alloha/$fileName")
            val parsed = want.getBoolean("parsed")

            if (!parsed) {
                assertNull(
                    "$fileName: нативный парсер должен вернуть null",
                    AllohaNative.parseCatalog(101, body),
                )
                assertNull(
                    "$fileName: Kotlin fallback должен вернуть null",
                    kotlinOnly { AllohaApi.parseCatalogBody(101, body) },
                )
                assertNull(
                    "$fileName: AllohaApi с провайдером должен вернуть null",
                    AllohaApi.parseCatalogBody(101, body),
                )
                checked += 1
                continue
            }

            val nativeParse = AllohaNative.parseCatalog(101, body)
            assertNotNull("$fileName: native parse вернул null", nativeParse)
            val kotlinParse = kotlinOnly { AllohaApi.parseCatalogBody(101, body) }
            assertNotNull("$fileName: Kotlin fallback вернул null", kotlinParse)
            val viaApi = AllohaApi.parseCatalogBody(101, body)
            assertNotNull("$fileName: AllohaApi с провайдером вернул null", viaApi)
            // AllohaApi передаёт в native JSONObject.toString(): порядок ключей там совпадает
            // с Kotlin-обходом, поэтому интеграционный путь сравниваем с Kotlin-фолбэком,
            // а прямой native-вызов с исходным текстом — через нормализованный parity ниже.
            assertEquals(
                "$fileName: AllohaApi с провайдером должен совпадать с Kotlin fallback",
                kotlinParse,
                viaApi,
            )

            assertTrue(
                "$fileName: native audioTrackIndex должен быть null",
                nativeParse!!.tracks.all { it.audioTrackIndex == null },
            )
            assertTrue(
                "$fileName: kotlin audioTrackIndex должен быть null",
                kotlinParse!!.tracks.all { it.audioTrackIndex == null },
            )

            val normalizedNative = normalize(nativeParse)
            val normalizedKotlin = normalize(kotlinParse)
            assertGolden("$fileName native", normalizedNative, want, expectedSourceName)
            assertGolden("$fileName kotlin", normalizedKotlin, want, expectedSourceName)
            assertParity(fileName, normalizedKotlin, normalizedNative, want)
            checked += 1
        }
        assertEquals("Ожидались все 7 Alloha-каталогов", 7, checked)
    }

    @Test
    fun `normalize name cases match kotlin and rust golden`() {
        requireNative()
        val expectedRoot = expectedJson()
        val cases = expectedRoot.getJSONArray("normalizeName")
        assertTrue(cases.length() >= 8)
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val raw = case.getString("raw")
            val want = case.getString("expected")
            assertEquals(
                "native normalizeName($raw)",
                want,
                AllohaNative.normalizeName(raw),
            )
            val catalog = JSONObject().apply {
                put("status", "success")
                put(
                    "data",
                    JSONObject().put(
                        "translation_iframe",
                        JSONObject().put(
                            "1",
                            JSONObject().apply {
                                put("name", raw)
                                put(
                                    "iframe",
                                    "https://player.fixture.invalid/embed?token_movie=fixture-norm",
                                )
                            },
                        ),
                    ),
                )
            }.toString()
            val nativeParse = AllohaNative.parseCatalog(1, catalog)
            assertNotNull("normalizeName($raw): native parse", nativeParse)
            val kotlinParse = kotlinOnly { AllohaApi.parseCatalogBody(1, catalog) }
            assertNotNull("normalizeName($raw): kotlin parse", kotlinParse)
            assertEquals(
                "normalizeName($raw): native voice row",
                want,
                nativeParse!!.voiceRows.single().first,
            )
            assertEquals(
                "normalizeName($raw): kotlin voice row",
                want,
                kotlinParse!!.voiceRows.single().first,
            )
        }
    }

    @Test
    fun `iframe cases fixture matches kotlin and rust golden`() {
        requireNative()
        val root = JSONObject(SourceFixtureLoader.text("sources/alloha/iframe_cases.json"))
        val cases = root.getJSONArray("cases")
        assertEquals(13, cases.length())
        var expectedTrue = 0
        var expectedFalse = 0
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val url = case.getString("url")
            val expected = case.getBoolean("expected")
            val reason = case.optString("reason")
            val kotlin = kotlinOnly { AllohaApi.isAllohaIframe(url) }
            val nativeReady = AllohaApi.isAllohaIframe(url)
            assertEquals("case #$index ($reason) kotlin: $url", expected, kotlin)
            assertEquals("case #$index ($reason) native: $url", expected, nativeReady)
            assertEquals("case #$index ($reason) parity: $url", kotlin, nativeReady)
            assertNotNull(
                "case #$index ($reason): нативный провайдер isIframe вернул null",
                AllohaNative.isIframe(url),
            )
            if (expected) expectedTrue += 1 else expectedFalse += 1
        }
        assertEquals(4, expectedTrue)
        assertEquals(9, expectedFalse)
    }
}

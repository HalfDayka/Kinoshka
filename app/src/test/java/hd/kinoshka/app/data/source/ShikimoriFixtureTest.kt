package hd.kinoshka.app.data.source

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URI

/**
 * Offline regression tests for the Shikimori cdnvideohub playlist / master-HLS parsers
 * based on shared synthetic fixtures in `test-fixtures/sources/shikimori/`.
 */
class ShikimoriFixtureTest {

    private var savedProvider: ShikimoriVideoNative.Provider? = null

    @Before
    fun isolateKotlinParser() {
        savedProvider = ShikimoriVideoNative.provider
        ShikimoriVideoNative.provider = null
    }

    @After
    fun restoreNativeProvider() {
        ShikimoriVideoNative.provider = savedProvider
    }

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/shikimori/$name")

    @Test
    fun `playlist fixture parses title items and skips blank vk ids`() {
        val parsed = ShikimoriVideoApi.parsePlaylist(fixture("playlist_multi.json"))

        assertEquals("Fixture Shikimori Show", parsed.title)
        assertEquals(
            listOf(
                ShikimoriVideoApi.CvhItem("vk-fixture-101", "Fixture Studio", "Многоголосый", 1, 1),
                ShikimoriVideoApi.CvhItem("vk-fixture-102", "Fixture Studio", "Одноголосый", 1, 2),
                ShikimoriVideoApi.CvhItem("vk-fixture-103", "Fixture Studio", "Субтитры", 1, 1),
                ShikimoriVideoApi.CvhItem("vk-fixture-104", "Fixture Dub Two", "Двухголосый", 2, 3),
                ShikimoriVideoApi.CvhItem("vk-fixture-105", "", "Субтитры", 1, 1),
                ShikimoriVideoApi.CvhItem("vk-fixture-106", "", "Оригинал", 1, 1),
                ShikimoriVideoApi.CvhItem("vk-fixture-107", "", "Неизвестно", 1, 1)
            ),
            parsed.items
        )
    }

    @Test
    fun `playlist fixture groups voice types by studio and keeps subtitles separate`() {
        val parsed = ShikimoriVideoApi.parsePlaylist(fixture("playlist_multi.json"))
        val groups = parsed.items.groupBy { ShikimoriVideoApi.rowKey(it) }

        assertEquals(
            listOf(
                "fixture studio|voice",
                "fixture studio|sub",
                "fixture dub two|voice",
                "|субтитры",
                "|оригинал",
                "|неизвестно"
            ),
            groups.keys.toList()
        )
        assertEquals(
            listOf("vk-fixture-101", "vk-fixture-102"),
            groups.getValue("fixture studio|voice").map { it.vkId }
        )
        assertEquals("Fixture Studio", ShikimoriVideoApi.rowTitle(groups.getValue("fixture studio|voice").first()))
        assertEquals("voice", ShikimoriVideoApi.rowType(groups.getValue("fixture studio|voice").first()))
        assertEquals("sub", ShikimoriVideoApi.rowType(groups.getValue("fixture studio|sub").first()))
        assertEquals("Субтитры", ShikimoriVideoApi.rowTitle(groups.getValue("|субтитры").first()))
        assertEquals("sub", ShikimoriVideoApi.rowType(groups.getValue("|субтитры").first()))
        assertEquals("Оригинал", ShikimoriVideoApi.rowTitle(groups.getValue("|оригинал").first()))
        assertEquals("voice", ShikimoriVideoApi.rowType(groups.getValue("|оригинал").first()))
        assertEquals("Неизвестная озвучка", ShikimoriVideoApi.rowTitle(groups.getValue("|неизвестно").first()))

        assertEquals("cvh1093561411", ShikimoriVideoApi.translationIdOf("fixture studio|voice"))
        assertEquals("cvh995547537", ShikimoriVideoApi.translationIdOf("fixture studio|sub"))
        assertEquals("cvh2064892476", ShikimoriVideoApi.translationIdOf("fixture dub two|voice"))
        assertEquals("cvh204449124", ShikimoriVideoApi.translationIdOf("|субтитры"))
        assertEquals("cvh1089987593", ShikimoriVideoApi.translationIdOf("|оригинал"))
        assertEquals("cvh1481132312", ShikimoriVideoApi.translationIdOf("|неизвестно"))
    }

    @Test
    fun `missing fields fixture defaults season episode and accepts non-string values`() {
        val parsed = ShikimoriVideoApi.parsePlaylist(fixture("playlist_missing_fields.json"))

        assertNull(parsed.title)
        assertEquals(
            listOf(
                ShikimoriVideoApi.CvhItem("vk-fixture-201", "Fixture Bare", "", 1, 1),
                ShikimoriVideoApi.CvhItem("vk-fixture-202", "", "", 0, 1),
                ShikimoriVideoApi.CvhItem("vk-fixture-203", "7", "true", 2, 4),
                ShikimoriVideoApi.CvhItem("vk-fixture-204", "", "", -1, 1)
            ),
            parsed.items
        )
    }

    @Test
    fun `empty and broken playlist fixtures return controlled empty results`() {
        val empty = ShikimoriVideoApi.parsePlaylist(fixture("playlist_empty.json"))
        assertEquals("Fixture Empty Playlist", empty.title)
        assertTrue(empty.items.isEmpty())

        val broken = ShikimoriVideoApi.parsePlaylist(fixture("playlist_broken.json"))
        assertNull(broken.title)
        assertTrue(broken.items.isEmpty())

        val blank = ShikimoriVideoApi.parsePlaylist("")
        assertNull(blank.title)
        assertTrue(blank.items.isEmpty())
        assertTrue(ShikimoriVideoApi.parsePlaylist(null).items.isEmpty())
        assertTrue(ShikimoriVideoApi.parsePlaylist("  \n\t ").items.isEmpty())
    }

    @Test
    fun `changed playlist structure keeps title but drops nested items`() {
        val changed = ShikimoriVideoApi.parsePlaylist(fixture("playlist_changed_format.json"))

        assertEquals("Fixture Changed Format", changed.title)
        assertTrue(changed.items.isEmpty())
    }

    @Test
    fun `master playlist fixture orders qualities resolves uris and keeps first duplicate`() {
        val masterUrl = "https://cdn.fixture.invalid/hls/fixture/master.m3u8"
        val variants = ShikimoriVideoApi.parseMasterVariantsFromText(
            fixture("master_multi_quality.m3u8"),
            masterUrl
        )

        assertEquals(listOf("1080p", "720p", "480p", "360p"), variants.keys.toList())
        assertEquals(
            linkedMapOf(
                "1080p" to "https://cdn.fixture.invalid/hls/fixture/1080/index.m3u8?token=fixture",
                "720p" to "https://cdn.fixture.invalid/hls/fixture/720/index.m3u8",
                "480p" to "https://cdn2.fixture.invalid/hls/fixture/480/index.m3u8?token=fixture",
                "360p" to "https://cdn.fixture.invalid/hls/360/index.m3u8"
            ),
            variants
        )
        assertFalse(variants.containsKey("240p"))
        assertFalse(variants.values.any { it.contains("duplicate-ignored") })
        for (url in variants.values) {
            assertTrue("Ожидался хост *.invalid: $url", URI(url).host.endsWith(".invalid"))
        }
    }

    @Test
    fun `invalid master fixture and malformed base url yield empty variants`() {
        val masterUrl = "https://cdn.fixture.invalid/hls/fixture/master.m3u8"

        assertTrue(
            ShikimoriVideoApi.parseMasterVariantsFromText(
                fixture("master_invalid.m3u8"),
                masterUrl
            ).isEmpty()
        )
        assertTrue(
            ShikimoriVideoApi.parseMasterVariantsFromText(
                fixture("master_multi_quality.m3u8"),
                "not a url"
            ).isEmpty()
        )
        assertTrue(ShikimoriVideoApi.parseMasterVariantsFromText("", masterUrl).isEmpty())
    }

    @Test
    fun `video response fixture parses hls url and rejects missing sources`() {
        val response = fixture("video_response.json")
        val expected = "https://cdn.fixture.invalid/hls/fixture/master.m3u8?token=fixture"
        assertEquals(expected, ShikimoriVideoApi.parseVideoHlsUrl(response))

        val withoutSources = JSONObject(response).apply { remove("sources") }
        assertNull(ShikimoriVideoApi.parseVideoHlsUrl(withoutSources.toString()))

        val relativeHls = JSONObject(response).apply {
            getJSONObject("sources").put("hlsUrl", "/hls/fixture/master.m3u8")
        }
        assertNull(ShikimoriVideoApi.parseVideoHlsUrl(relativeHls.toString()))

        assertNull(ShikimoriVideoApi.parseVideoHlsUrl("{"))
        assertNull(ShikimoriVideoApi.parseVideoHlsUrl(null))

        assertNull(ShikimoriVideoApi.playlistTitle(999999))
        ShikimoriVideoApi.evictResolveCache("vk-fixture-101")
        ShikimoriVideoApi.evictResolveCache(null)
    }

    @Test
    fun `origin derives scheme host and optional port from web base`() {
        assertEquals("https://shiki-mori.com", ShikimoriVideoApi.originOf("https://shiki-mori.com/"))
        assertEquals("https://web-mirror.invalid", ShikimoriVideoApi.originOf("https://web-mirror.invalid/"))
        assertEquals("https://web-mirror.invalid", ShikimoriVideoApi.originOf("https://web-mirror.invalid"))
        assertEquals("https://mirror.invalid:8443", ShikimoriVideoApi.originOf("https://mirror.invalid:8443/shiki/?x=1#f"))
        assertEquals("http://localhost:8080", ShikimoriVideoApi.originOf("http://localhost:8080/"))
        assertEquals("https://mirror.invalid", ShikimoriVideoApi.originOf("https://mirror.invalid/shiki/"))
        assertEquals("not a url", ShikimoriVideoApi.originOf("not a url/"))
        assertEquals("", ShikimoriVideoApi.originOf(""))
    }

    @Test
    fun `get request headers include matching origin for referer overrides`() {
        val defaultHeaders = ShikimoriVideoApi.requestHeaders("https://shiki-mori.com/")
        assertEquals("https://shiki-mori.com/", defaultHeaders["Referer"])
        assertEquals("https://shiki-mori.com", defaultHeaders["Origin"])
        assertEquals("application/json", defaultHeaders["Accept"])
        assertTrue(defaultHeaders.getValue("User-Agent").contains("Chrome"))

        val overrideHeaders = ShikimoriVideoApi.requestHeaders("https://web-mirror.invalid/")
        assertEquals("https://web-mirror.invalid/", overrideHeaders["Referer"])
        assertEquals("https://web-mirror.invalid", overrideHeaders["Origin"])

        val portHeaders = ShikimoriVideoApi.requestHeaders("https://mirror.invalid:8443/shiki/")
        assertEquals("https://mirror.invalid:8443", portHeaders["Origin"])

        assertFalse(ShikimoriVideoApi.requestHeaders("").containsKey("Origin"))
    }

    @Test
    fun `rate limited video responses are retried and never negative cached`() {
        assertTrue(ShikimoriVideoApi.shouldRetryShikimoriVideoRequest(429, 0))
        assertTrue(ShikimoriVideoApi.shouldRetryShikimoriVideoRequest(429, 1))
        assertFalse(ShikimoriVideoApi.shouldRetryShikimoriVideoRequest(429, 2))
        assertFalse(ShikimoriVideoApi.shouldRetryShikimoriVideoRequest(403, 0))
        assertFalse(ShikimoriVideoApi.shouldRetryShikimoriVideoRequest(200, 0))
        assertFalse(ShikimoriVideoApi.shouldRetryShikimoriVideoRequest(null, 0))

        assertFalse(ShikimoriVideoApi.isDefinitiveShikimoriVideoFailure(429))
        assertFalse(ShikimoriVideoApi.isDefinitiveShikimoriVideoFailure(500))
        assertFalse(ShikimoriVideoApi.isDefinitiveShikimoriVideoFailure(null))
        assertTrue(ShikimoriVideoApi.isDefinitiveShikimoriVideoFailure(403))
        assertTrue(ShikimoriVideoApi.isDefinitiveShikimoriVideoFailure(404))
    }

    @Test
    fun `shikimori quality probe is capped to first rows to avoid burst rate limit`() {
        assertEquals(0, AnimeStreamResolver.shikimoriQualityProbeLimit(0))
        assertEquals(1, AnimeStreamResolver.shikimoriQualityProbeLimit(1))
        assertEquals(2, AnimeStreamResolver.shikimoriQualityProbeLimit(2))
        assertEquals(2, AnimeStreamResolver.shikimoriQualityProbeLimit(7))
    }
}

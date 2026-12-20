package hd.kinoshka.app.data.source

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class RutubeFixtureTest {

    private val fhdBase = "https://play.fixture.invalid/api/play/options/fixture-film-1001/"
    private val relativeBase = "https://play.fixture.invalid/hls/fixture/master.m3u8"

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/rutube/$name")

    private fun searchHits(name: String): List<RutubeApi.Hit> =
        RutubeApi.parseSearch(JSONObject(fixture(name)))

    @Test
    fun `search response filters unavailable entries and keeps metadata`() {
        val hits = searchHits("search_multi.json")

        assertEquals(
            listOf("fixture-film-1001", "fixture-trailer-1003", "fixture-series-1005"),
            hits.map { it.id }
        )
        val keptIds = hits.map { it.id }.toSet()
        for (excluded in listOf(
            "fixture-hidden-1002",
            "fixture-deleted-1004",
            "fixture-live-1006",
            "fixture-audio-1007"
        )) {
            assertFalse("Фильтр должен отбросить $excluded", excluded in keptIds)
        }

        val film = hits[0]
        assertEquals("Fixture Film (фильм, 2019)", film.title)
        assertEquals(7200, film.durationSec)
        assertEquals("https://rutube.fixture.invalid/video/fixture-film-1001/", film.videoUrl)
        assertEquals(2019, film.year)
        assertEquals("Фильм", film.contentType)

        val trailer = hits[1]
        assertEquals("Fixture Film (трейлер, 2019)", trailer.title)
        assertEquals(95, trailer.durationSec)
        assertEquals(2019, trailer.year)
        assertEquals("Трейлер", trailer.contentType)

        val series = hits[2]
        assertEquals("Fixture Series (сериал, 2020)", series.title)
        assertEquals(2700, series.durationSec)
        assertEquals(2020, series.year)
        assertEquals("Сериал", series.contentType)
    }

    @Test
    fun `search response skips missing fields and falls back to canonical video url`() {
        val hits = searchHits("search_missing_fields.json")

        assertEquals(
            listOf(
                "fixture-no-url-2001",
                "fixture-null-url-2002",
                "fixture-no-duration-2006",
                "fixture-no-meta-2007",
                "fixture-blank-content-type-2008"
            ),
            hits.map { it.id }
        )
        assertEquals(listOf(2018, 2017, 2022, 2021, 2020), hits.map { it.year })
        assertTrue(hits.all { it.title.isNotBlank() })

        val noUrl = hits[0]
        assertEquals(6600, noUrl.durationSec)
        assertEquals("Фильм", noUrl.contentType)
        assertTrue(noUrl.videoUrl.startsWith("https://"))
        assertTrue(noUrl.videoUrl.endsWith("/video/fixture-no-url-2001/"))
        assertFalse(noUrl.videoUrl.contains("fixture.invalid"))

        val nullUrl = hits[1]
        assertEquals("Фильм", nullUrl.contentType)
        assertTrue(nullUrl.videoUrl.startsWith("https://"))
        assertTrue(nullUrl.videoUrl.endsWith("/video/fixture-null-url-2002/"))
        assertFalse(nullUrl.videoUrl.contains("fixture.invalid"))

        val noDuration = hits[2]
        assertEquals(0, noDuration.durationSec)
        assertNull(noDuration.contentType)
        assertEquals(
            "https://rutube.fixture.invalid/video/no-duration/",
            noDuration.videoUrl
        )

        val noMeta = hits[3]
        assertNull(noMeta.contentType)
        assertEquals(
            "https://rutube.fixture.invalid/video/no-meta/",
            noMeta.videoUrl
        )

        val blankContentType = hits[4]
        assertNull(blankContentType.contentType)
        assertEquals(
            "https://rutube.fixture.invalid/video/blank-content-type/",
            blankContentType.videoUrl
        )
    }

    @Test
    fun `remake year matching prefers exact year and filters series season and clips`() {
        val hits = searchHits("search_remake_years.json")
        assertEquals(10, hits.size)
        assertEquals(2019, hits.first { it.id == "remake-2019" }.year)
        assertEquals("Сериал", hits.first { it.id == "remake-series" }.contentType)
        assertEquals("Фильм", hits.first { it.id == "season-only" }.contentType)

        // Точный год побеждает другие ремейки и сиквел.
        assertEquals("remake-2019", RutubeApi.pickBestHit(hits, listOf("Fixture Remake"), 2019)?.id)
        assertEquals("remake-1999", RutubeApi.pickBestHit(hits, listOf("Fixture Remake"), 1999)?.id)
        assertEquals("remake-2020", RutubeApi.pickBestHit(hits, listOf("Fixture Remake"), 2020)?.id)

        // ±1 год допускается, но только когда точного кандидата нет.
        assertEquals("remake-2019", RutubeApi.pickBestHit(hits, listOf("Fixture Remake"), 2018)?.id)
        assertNull(RutubeApi.pickBestHit(hits, listOf("Fixture Remake"), 2022))

        // Сиквел находится по собственному названию.
        assertEquals(
            "remake-sequel",
            RutubeApi.pickBestHit(hits, listOf("Fixture Remake: Возвращение"), 2019)?.id
        )

        // Сериалы, сезоны/серии (даже с content_type "Фильм") и короткие клипы не подходят.
        assertNull(RutubeApi.pickBestHit(hits, listOf("Fixture Only Series"), 2020))
        assertNull(RutubeApi.pickBestHit(hits, listOf("Fixture Only Season"), 2021))
        assertNull(RutubeApi.pickBestHit(hits, listOf("Fixture Only Clip"), 2022))

        // Нет совпадения названия/года либо пустые входные данные.
        assertNull(RutubeApi.pickBestHit(hits, listOf("Fixture Unknown"), 2019))
        assertNull(RutubeApi.pickBestHit(emptyList(), listOf("Fixture Remake"), 2019))
        assertNull(RutubeApi.pickBestHit(hits, emptyList(), 2019))
        assertNull(RutubeApi.pickBestHit(hits, listOf("   "), 2019))
    }

    @Test
    fun `broken and empty search bodies return empty list`() {
        assertTrue(RutubeApi.parseSearchBody(fixture("search_broken.json")).isEmpty())
        assertTrue(RutubeApi.parseSearchBody(fixture("search_empty.json")).isEmpty())
        // Отсутствующий results и пустое тело тоже не должны ронять парсер.
        assertTrue(RutubeApi.parseSearchBody("""{"detail":"no results"}""").isEmpty())
        assertTrue(RutubeApi.parseSearchBody("{}").isEmpty())
        assertTrue(RutubeApi.parseSearchBody("").isEmpty())
    }

    @Test
    fun `fhd ladder maps ultrawide to 1080p and picks best rung`() {
        val ladder = RutubeApi.parseLadder(fixture("master_fhd_cdn.m3u8"), fhdBase)

        assertEquals(listOf("1080p", "720p", "480p", "360p", "240p"), ladder.keys.toList())
        assertEquals(5, ladder.size)
        assertFalse(ladder.containsKey("800p"))

        val expected1080 =
            "https://cdn.fixture.invalid/.rutube.ru/hls/fhd/1080p-ultrawide/index.m3u8"
        assertEquals(expected1080, ladder["1080p"])
        assertEquals("1080p" to expected1080, RutubeApi.pickBestRung(ladder))
    }

    @Test
    fun `ladder prefers official cdn and higher bandwidth within official`() {
        val ladder = RutubeApi.parseLadder(fixture("master_fhd_cdn.m3u8"), fhdBase)

        // 1920x1080 и 1920x800 схлопнуты в 1080p; официальный CDN с меньшим BANDWIDTH
        // побеждает региональный вариант с BANDWIDTH=5500000.
        assertEquals(
            "https://cdn.fixture.invalid/.rutube.ru/hls/fhd/1080p-ultrawide/index.m3u8",
            ladder["1080p"]
        )
        // Среди двух официальных 720p побеждает больший BANDWIDTH (3200000 > 2400000).
        assertEquals(
            "https://cdn.fixture.invalid/.rutube.ru/hls/fhd/720p-high/index.m3u8",
            ladder["720p"]
        )
        // При равном BANDWIDTH среди официальных остаётся первый вариант.
        assertEquals(
            "https://cdn.fixture.invalid/.rutube.ru/hls/fhd/360p-first/index.m3u8",
            ladder["360p"]
        )
        // Региональные варианты используются, когда официальной альтернативы для rung нет.
        assertEquals(
            "https://rtbcdn.fixture.invalid/hls/fhd/480p/index.m3u8",
            ladder["480p"]
        )
        assertEquals(
            "https://rtbcdn.fixture.invalid/hls/fhd/240p/index.m3u8",
            ladder["240p"]
        )
    }

    @Test
    fun `no fhd ladder resolves relative uris and skips malformed variants`() {
        val ladder = RutubeApi.parseLadder(fixture("master_no_fhd_relative.m3u8"), relativeBase)

        assertEquals(listOf("720p", "480p", "360p"), ladder.keys.toList())
        assertFalse(ladder.containsKey("1080p"))
        assertFalse(ladder.containsKey("2160p"))
        assertEquals(
            "https://play.fixture.invalid/hls/fixture/720p/index.m3u8",
            ladder["720p"]
        )
        assertEquals(
            "https://play.fixture.invalid/hls/abs/480p/index.m3u8",
            ladder["480p"]
        )
        assertEquals(
            "https://play.fixture.invalid/hls/shared/360p/index.m3u8",
            ladder["360p"]
        )

        val expectedBest =
            "720p" to "https://play.fixture.invalid/hls/fixture/720p/index.m3u8"
        assertEquals(expectedBest, RutubeApi.pickBestRung(ladder))

        for (url in ladder.values) {
            assertTrue("Ожидался абсолютный https URL: $url", url.startsWith("https://"))
            assertTrue("Ожидался хост *.invalid: $url", URI(url).host.endsWith(".invalid"))
        }
    }

    @Test
    fun `invalid and empty masters yield empty ladder and pickBestRung handles auto`() {
        assertTrue(RutubeApi.parseLadder(fixture("master_invalid.m3u8"), relativeBase).isEmpty())
        assertTrue(RutubeApi.parseLadder("", relativeBase).isEmpty())
        assertTrue(RutubeApi.parseLadder("  \n\t\n", relativeBase).isEmpty())
        assertNull(RutubeApi.pickBestRung(emptyMap()))

        val autoUrl = "https://play.fixture.invalid/hls/fixture/auto.m3u8"
        assertEquals("Auto" to autoUrl, RutubeApi.pickBestRung(mapOf("Auto" to autoUrl)))

        val sevenTwentyUrl = "https://play.fixture.invalid/hls/fixture/720p.m3u8"
        assertEquals(
            "720p" to sevenTwentyUrl,
            RutubeApi.pickBestRung(
                mapOf(
                    "720p" to sevenTwentyUrl,
                    "Auto" to autoUrl
                )
            )
        )
    }
}

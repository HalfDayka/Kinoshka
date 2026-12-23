package hd.kinoshka.app.data.source

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Offline regression tests for the Smarthard (shikivideos) record parsing, grouping and
 * Sibnet/embed link extraction based on shared synthetic fixtures in
 * `test-fixtures/sources/smarthard/`.
 */
class SmarthardFixtureTest {

    private var savedProvider: SmarthardNative.Provider? = null

    @Before
    fun isolateKotlinParser() {
        savedProvider = SmarthardNative.provider
        SmarthardNative.provider = null
    }

    @After
    fun restoreNativeProvider() {
        SmarthardNative.provider = savedProvider
    }

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/smarthard/$name")

    @Test
    fun `records fixture parses multiple dubs and cleans escaped urls`() {
        val records = SmarthardApi.parseRecords(fixture("records_multi_dubs.json"))

        assertEquals(9, records.size)
        assertEquals(listOf(15, 11, 12, 13, 14, 21, 22, 31, 41), records.map { it.id })
        assertEquals(
            listOf(
                SmarthardApi.SmarthardRecord(
                    15, 501, 2, "озвучка", "russian", "Fixture Dub One",
                    "https://cdn.fixture.invalid/media/fixture-15.mp4?token=fixture&part=2"
                ),
                SmarthardApi.SmarthardRecord(
                    11, 501, 1, "озвучка", "russian", "Fixture Dub One",
                    "https://video.sibnet.ru.fixture.invalid/shell.php?videoid=1101&quality=720"
                ),
                SmarthardApi.SmarthardRecord(
                    12, 501, 1, "озвучка", "russian", "Fixture Dub One",
                    "https://cdn.fixture.invalid/media/fixture-12.mp4"
                ),
                SmarthardApi.SmarthardRecord(
                    13, 501, 1, "озвучка", "russian", "Fixture Dub One",
                    "https://embed.fixture.invalid/player/fixture-13"
                ),
                SmarthardApi.SmarthardRecord(
                    14, 501, 2, "озвучка", "russian", "Fixture Dub One",
                    "https://video.sibnet.ru.fixture.invalid/shell.php?videoid=1401"
                ),
                SmarthardApi.SmarthardRecord(
                    21, 501, 1, "субтитры", "russian", "Fixture Subs",
                    "https://cdn.fixture.invalid/media/fixture-21.m3u8"
                ),
                SmarthardApi.SmarthardRecord(
                    22, 501, 1, "субтитры", "russian", "Fixture Subs",
                    "https://embed.fixture.invalid/player/fixture-22"
                ),
                SmarthardApi.SmarthardRecord(
                    31, 501, 1, "озвучка", "english", "Fixture Dub Two",
                    "https://embed.fixture.invalid/player/fixture-31"
                ),
                SmarthardApi.SmarthardRecord(
                    41, 501, 1, "озвучка", "russian", "Fixture Dub One", ""
                )
            ),
            records
        )
    }

    @Test
    fun `missing fields fixture coerces numbers defaults episode and skips non-objects`() {
        val records = SmarthardApi.parseRecords(fixture("records_missing_fields.json"))

        assertEquals(
            listOf(
                SmarthardApi.SmarthardRecord(
                    42, 7, 2, "озвучка", "russian", "Fixture Numeric",
                    "https://cdn.fixture.invalid/media/fixture-42.mp4?x=1&y=2"
                ),
                SmarthardApi.SmarthardRecord(
                    3, 8, 1, "7", "", "Fixture Loose Types",
                    "https://video.sibnet.ru.fixture.invalid/shell.php?videoid=43"
                ),
                SmarthardApi.SmarthardRecord(
                    0, 0, 1, "", "", "",
                    "https://cdn.fixture.invalid/media/fixture-default.mp4"
                ),
                SmarthardApi.SmarthardRecord(44, 501, 1, "", "", "", "")
            ),
            records
        )
    }

    @Test
    fun `empty broken and changed format fixtures return empty records`() {
        assertTrue(SmarthardApi.parseRecords(fixture("records_empty.json")).isEmpty())
        assertTrue(SmarthardApi.parseRecords(fixture("records_broken.json")).isEmpty())
        assertTrue(SmarthardApi.parseRecords(fixture("records_changed_format.json")).isEmpty())
        assertTrue(SmarthardApi.parseRecords("").isEmpty())
        assertTrue(SmarthardApi.parseRecords("{}").isEmpty())
        assertTrue(SmarthardApi.parseRecords("null").isEmpty())
    }

    @Test
    fun `group fixture prefers direct then sibnet and keeps all episode candidates`() {
        val records = SmarthardApi.parseRecords(fixture("records_multi_dubs.json"))
        val groups = SmarthardApi.groupRecords(records)

        assertEquals(3, groups.size)
        assertEquals(
            listOf("озвучка|Fixture Dub One", "субтитры|Fixture Subs", "озвучка|Fixture Dub Two"),
            groups.map { "${it.kind}|${it.author}" }
        )
        assertEquals(
            listOf("sh1968368631", "sh419144894", "sh1968373725"),
            groups.map { it.translationId }
        )
        assertEquals(
            listOf("Fixture Dub One", "Fixture Subs", "Fixture Dub Two"),
            groups.map { it.displayTitle }
        )
        assertEquals(listOf("voice", "sub", "voice"), groups.map { it.type })

        val dubOne = groups[0]
        assertEquals(listOf(1, 2), dubOne.episodeRecords.keys.toList())
        assertEquals(12, dubOne.episodeRecords.getValue(1).id)
        assertEquals(
            "https://cdn.fixture.invalid/media/fixture-12.mp4",
            dubOne.episodeRecords.getValue(1).url
        )
        assertEquals(15, dubOne.episodeRecords.getValue(2).id)
        assertEquals(listOf(12, 11, 13), dubOne.episodeCandidates.getValue(1).map { it.id })
        assertEquals(listOf(15, 14), dubOne.episodeCandidates.getValue(2).map { it.id })

        val subs = groups[1]
        assertEquals(listOf(1), subs.episodeRecords.keys.toList())
        assertEquals(21, subs.episodeRecords.getValue(1).id)
        assertEquals(listOf(21, 22), subs.episodeCandidates.getValue(1).map { it.id })

        val dubTwo = groups[2]
        assertEquals(31, dubTwo.episodeRecords.getValue(1).id)
        assertEquals(listOf(31), dubTwo.episodeCandidates.getValue(1).map { it.id })

        assertTrue(dubOne.episodeCandidates.values.flatten().none { it.id == 41 })
        assertTrue(subs.episodeCandidates.values.flatten().none { it.id == 41 })
    }

    @Test
    fun `probe candidate order prefers direct then sibnet then embed and distinct hosts`() {
        val records = SmarthardApi.parseRecords(fixture("records_multi_dubs.json"))

        val picked = SourceHealthChecker.orderSmarthardProbeCandidates(records)
        assertEquals(listOf(12, 11, 13), picked.map { it.id })
        assertEquals(listOf(12, 11), SourceHealthChecker.orderSmarthardProbeCandidates(records, limit = 2).map { it.id })
        assertTrue(SourceHealthChecker.orderSmarthardProbeCandidates(records, limit = 0).isEmpty())

        val synthetic = listOf(
            SmarthardApi.SmarthardRecord(1, 1, 1, "озвучка", "russian", "A", "https://smotret-anime.org/embed/1"),
            SmarthardApi.SmarthardRecord(2, 1, 1, "озвучка", "russian", "A", "https://cdn.example.invalid/video.mp4"),
            SmarthardApi.SmarthardRecord(3, 1, 1, "озвучка", "russian", "A", "https://video.sibnet.ru/shell.php?videoid=1"),
            SmarthardApi.SmarthardRecord(4, 1, 1, "озвучка", "russian", "A", "https://other.example.invalid/embed/4")
        )
        assertEquals(listOf(2, 3, 1), SourceHealthChecker.orderSmarthardProbeCandidates(synthetic).map { it.id })
    }

    @Test
    fun `link classification kind ranks and group lookup follow fixture values`() {
        val records = SmarthardApi.parseRecords(fixture("records_multi_dubs.json"))
        val direct = records.first { it.id == 12 }.url
        val sibnet = records.first { it.id == 11 }.url
        val embed = records.first { it.id == 13 }.url

        assertTrue(SmarthardApi.isDirectFile(direct))
        assertFalse(SmarthardApi.isDirectFile(sibnet))
        assertTrue(SmarthardApi.isSibnetShell(sibnet))
        assertFalse(SmarthardApi.isSibnetShell(embed))
        assertFalse(SmarthardApi.needsVpnNote(direct))
        assertFalse(SmarthardApi.needsVpnNote(sibnet))
        assertTrue(SmarthardApi.needsVpnNote(embed))
        assertTrue(
            SmarthardApi.isDirectFile("https://cdn.fixture.invalid/media/fixture-21.M3U8?token=fixture")
        )
        assertFalse(SmarthardApi.isDirectFile("https://cdn.fixture.invalid/media/fixture-12.mp4/"))

        val groups = SmarthardApi.groupRecords(records)
        val dubTwo = groups.first { it.author == "Fixture Dub Two" }
        assertTrue(dubTwo.episodeRecords.values.all { SmarthardApi.needsVpnNote(it.url) })
        val dubOne = groups.first { it.author == "Fixture Dub One" }
        assertFalse(dubOne.episodeRecords.values.all { SmarthardApi.needsVpnNote(it.url) })
        assertEquals(dubOne.translationId, SmarthardApi.groupById(groups, "sh1968368631")?.translationId)
        assertNull(SmarthardApi.groupById(groups, "sh0"))

        assertEquals(0, SmarthardApi.kindRank(records.first { it.id == 12 }))
        assertEquals(1, SmarthardApi.kindRank(records.first { it.id == 31 }))
        assertEquals(2, SmarthardApi.kindRank(records.first { it.id == 21 }))
        assertEquals("Озвучка", SmarthardApi.kindLabel("озвучка"))
        assertEquals("Субтитры", SmarthardApi.kindLabel("субтитры"))
        assertEquals("Оригинал", SmarthardApi.kindLabel("оригинал"))
        assertEquals("Дубляж", SmarthardApi.kindLabel("Дубляж"))
        assertEquals("Озвучка", SmarthardApi.kindLabel(""))
        assertEquals("voice", SmarthardApi.kindToType("озвучка"))
        assertEquals("sub", SmarthardApi.kindToType("субтитры"))
        assertEquals("orig", SmarthardApi.kindToType("оригинал"))
        assertEquals("voice", SmarthardApi.kindToType("прочее"))
    }

    @Test
    fun `search fixture ranks anime ids by record count with stable ties`() {
        val text = fixture("search_counts.json")

        assertEquals(7, SmarthardApi.parseRecords(text).size)
        assertEquals(listOf(603, 602, 601, 604), SmarthardApi.parseSearchAnimeIds(text))
        assertTrue(SmarthardApi.parseSearchAnimeIds("[]").isEmpty())
        assertTrue(SmarthardApi.parseSearchAnimeIds(fixture("records_broken.json")).isEmpty())
    }

    @Test
    fun `sibnet shell fixture resolves relative mp4 and falls back to absolute sibnet url`() {
        val html = fixture("sibnet_shell.html")
        val resolved = SmarthardApi.parseSibnetHtml(html)

        assertNotNull(resolved)
        assertEquals("https://video.sibnet.ru/v/fixture-hash/12345.mp4", resolved!!.url)
        assertEquals(mapOf("Referer" to "https://video.sibnet.ru/"), resolved.headers)

        val fallbackHtml = html.replace(
            "player.src([{src: \"/v/fixture-hash/12345.mp4\", type: \"video/mp4\"}]);",
            "player.src([]);"
        )
        val fallback = SmarthardApi.parseSibnetHtml(fallbackHtml)
        assertNotNull(fallback)
        assertEquals("https://video.sibnet.ru.fixture.invalid/fallback/fixture.mp4", fallback!!.url)
        assertEquals(mapOf("Referer" to "https://video.sibnet.ru/"), fallback.headers)

        assertNull(SmarthardApi.parseSibnetHtml("<html>no player here</html>"))
        assertNull(SmarthardApi.parseSibnetHtml(""))
    }

    @Test
    fun `embed page fixture extracts direct media and ignores decoys`() {
        val pageUrl = "https://embed.fixture.invalid/player/fixture-1"
        val resolved = SmarthardApi.parseEmbedHtml(fixture("embed_page.html"), pageUrl)

        assertNotNull(resolved)
        assertEquals(
            "https://cdn.fixture.invalid/embed/fixture-720.m3u8?token=fixture",
            resolved!!.url
        )
        assertEquals(mapOf("Referer" to "https://embed.fixture.invalid/"), resolved.headers)
        assertFalse(resolved.url.contains("sibnet"))
        assertFalse(resolved.url.contains("advast"))
        assertFalse(resolved.url.endsWith("a.mp4"))

        assertNull(SmarthardApi.parseEmbedHtml("", pageUrl))
        assertNull(SmarthardApi.parseEmbedHtml("<html><body>no media</body></html>", pageUrl))

        val fileFallback = SmarthardApi.parseEmbedHtml(
            """<script>player.setup({file: "/f.mp4"});</script>""",
            "https://embed.fixture.invalid/player/fixture-2"
        )
        assertNotNull(fileFallback)
        assertEquals("https://embed.fixture.invalid/f.mp4", fileFallback!!.url)
        assertEquals(mapOf("Referer" to "https://embed.fixture.invalid/"), fileFallback.headers)
    }
}

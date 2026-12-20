package hd.kinoshka.app.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AniStarFixtureTest {

    private val base = "https://v2.astar.invalid"

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/anistar/$name")

    private fun withKotlinParser(block: () -> Unit) {
        val saved = AniStarNative.provider
        AniStarNative.provider = null
        try {
            block()
        } finally {
            AniStarNative.provider = saved
        }
    }

    @Test
    fun `search page parses labels and encodes windows-1251 query`() {
        val articles = AniStarResolver.parseSearchArticles(fixture("search_articles.html"))
        assertEquals(
            listOf(
                "/1234-fixture-romaji-title.html" to "Fixture Romaji Title",
                "/2001-fixture-spinoff.html" to "Fixture Spin-off [ТВ-2]",
                "/2006-fixture-requiem.html" to "Fixture Romaji Title: Requiem",
                "/2011-fixture-romaji-title-2.html" to "Fixture Romaji Title 2",
                "/3002-fixture_no_underscore.html" to "Fixture Two Season & More",
                "/5004-fixture-min-length.html" to "Ab",
                "/6005-fixture-cyrillic-title.html" to "Фикстурный заголовок"
            ),
            articles.map { it.path to it.label }
        )
        assertTrue(AniStarResolver.parseSearchArticles(fixture("search_empty.html")).isEmpty())
        assertTrue(AniStarResolver.parseSearchArticles("").isEmpty())

        // Windows-1251, not UTF-8; ASCII unreserved chars stay intact.
        assertEquals("%C0%F2%E0%EA%E0", AniStarResolver.encodeSearchQuery("Атака"))
        assertEquals("Fixture%20Title", AniStarResolver.encodeSearchQuery("Fixture Title"))
        assertEquals("v2.astar.invalid", AniStarResolver.encodeSearchQuery("v2.astar.invalid"))
    }

    @Test
    fun `p2p playlist merges variants prefers mp4 and picks best quality`() {
        withKotlinParser {
            val episodes = AniStarResolver.parsePlaylistPage(fixture("playlist_p2p.html"), base)
            requireNotNull(episodes)
            assertEquals(4, episodes.size)
            assertEquals(listOf(1, 2, 3, 4), episodes.map { it.number })
            assertEquals(
                listOf("Серия 1", "Серия 2", "Серия 3", "Серия 4"),
                episodes.map { it.label }
            )

            // Episode 1 is listed twice (voice + subtitles): merged into one row, first label
            // kept, MP4 URLs win over HLS, new qualities from the variant are appended.
            val ep1 = episodes[0]
            assertEquals(listOf("720p", "360p", "1080p"), ep1.qualities.keys.toList())
            assertEquals("https://mp4.fixture.invalid/ep1/720.mp4", ep1.qualities["720p"])
            assertEquals("https://mp4.fixture.invalid/ep1/360.mp4", ep1.qualities["360p"])
            assertEquals("https://mp4.fixture.invalid/ep1sub/1080.mp4", ep1.qualities["1080p"])
            assertEquals("1080p", ep1.bestQuality)
            assertEquals("https://mp4.fixture.invalid/ep1sub/1080.mp4", ep1.bestUrl)

            val ep2 = episodes[1]
            assertEquals(listOf("720p", "480p"), ep2.qualities.keys.toList())
            assertEquals("720p", ep2.bestQuality)
            assertEquals("https://mp4.fixture.invalid/ep2/720.mp4", ep2.bestUrl)

            val ep3 = episodes[2]
            assertEquals(listOf("360p"), ep3.qualities.keys.toList())
            assertEquals("360p", ep3.bestQuality)
            assertEquals("https://hls.fixture.invalid/ep3/360/index.m3u8", ep3.bestUrl)

            val ep4 = episodes[3]
            assertEquals(listOf("720p"), ep4.qualities.keys.toList())
            assertEquals("https://mp4.fixture.invalid/ep4/720.mp4", ep4.bestUrl)
        }
    }

    @Test
    fun `legacy playlist decodes static 360 hls and resolves relative links`() {
        withKotlinParser {
            val episodes = AniStarResolver.parsePlaylistPage(fixture("playlist_legacy.html"), base)
            requireNotNull(episodes)
            assertEquals(3, episodes.size)
            assertEquals(listOf(1, 2, 3), episodes.map { it.number })

            // playlist_hls.php: only the static 360 variant is decoded, 720 is ignored.
            val ep1 = episodes[0]
            assertEquals("Серия 1", ep1.label)
            assertEquals(listOf("360p"), ep1.qualities.keys.toList())
            assertEquals("https://hls.fixture.invalid/legacy/ep1-360.m3u8", ep1.bestUrl)

            val ep2 = episodes[1]
            assertEquals("Серия 2", ep2.label)
            assertEquals(listOf("Auto"), ep2.qualities.keys.toList())
            assertEquals("https://direct.fixture.invalid/legacy/ep2.m3u8", ep2.bestUrl)

            // Labels without a number get the next sequential number; "/" links use base.
            val bonus = episodes[2]
            assertEquals("Бонус", bonus.label)
            assertEquals(3, bonus.number)
            assertEquals(listOf("Auto"), bonus.qualities.keys.toList())
            assertEquals("$base/media/legacy/bonus.m3u8", bonus.bestUrl)
        }
    }

    @Test
    fun `broken playlist and missing fields degrade safely`() {
        withKotlinParser {
            // playlst marker exists but no entry has a playable URL.
            val broken = AniStarResolver.parsePlaylistPage(fixture("playlist_broken.html"), base)
            assertEquals(emptyList<AniStarResolver.AniStarEpisode>(), broken)

            assertNull(AniStarResolver.parsePlaylistPage("<html><body>no player script</body></html>", base))
            assertNull(AniStarResolver.parsePlaylistPage("", base))
            assertNull(AniStarResolver.parsePlaylistPage("var playlst=[", base))
            assertEquals(
                emptyList<AniStarResolver.AniStarEpisode>(),
                AniStarResolver.parsePlaylistPage(
                    """var playlst=[{title:"Серия 1",media_id:"x"}]""",
                    base
                )
            )

            // mergeEpisodeVariants drops empty variants and keeps the first label/qualities.
            val merged = AniStarResolver.mergeEpisodeVariants(
                listOf(
                    AniStarResolver.AniStarEpisode(2, "Empty", emptyMap()),
                    AniStarResolver.AniStarEpisode(1, "First", emptyMap()),
                    AniStarResolver.AniStarEpisode(
                        1,
                        "First alt",
                        mapOf("720p" to "https://cdn.fixture.invalid/1-720.mp4")
                    )
                )
            )
            assertEquals(listOf(1), merged.map { it.number })
            assertEquals("First", merged.single().label)
            assertEquals(
                mapOf("720p" to "https://cdn.fixture.invalid/1-720.mp4"),
                merged.single().qualities
            )

            // Direct file-array parsing keeps quality labels normalized to "NNNp".
            val pairs = AniStarResolver.parseFileArray(
                """files_mp4:[{title:"720",file:"https://cdn.fixture.invalid/720.mp4"},""" +
                    """{title:"",file:"https://cdn.fixture.invalid/auto.mp4"}]""",
                "files_mp4"
            )
            assertEquals(
                listOf(
                    "720p" to "https://cdn.fixture.invalid/720.mp4",
                    "Auto" to "https://cdn.fixture.invalid/auto.mp4"
                ),
                pairs
            )
        }
    }

    @Test
    fun `article player path prefers p2p and normalizes html entities`() {
        assertEquals(
            "/test/player2/videoas_p2p_new.php?id=222&hash=0123456789abcdef",
            AniStarResolver.extractPlayerPath(fixture("article_player.html"))
        )
        val legacyOnly =
            """<iframe src="https://v2.astar.invalid/test/player2/videoas.php?id=111&amp;hash=abcdef"></iframe>"""
        assertEquals(
            "/test/player2/videoas.php?id=111&hash=abcdef",
            AniStarResolver.extractPlayerPath(legacyOnly)
        )
        assertNull(AniStarResolver.extractPlayerPath("<html><body>no iframe</body></html>"))
        assertNull(AniStarResolver.extractPlayerPath(""))
    }

    @Test
    fun `torrent extraction keeps torrent magnet and dle links`() {
        val torrents = AniStarResolver.extractTorrents(fixture("torrents_article.html"), base)
        assertEquals(
            listOf(
                "Fixture 720p",
                "Fixture 1080p",
                "Fixture SD",
                "Magnet Fixture",
                "Торрент-раздача (DLE)",
                "Torrent archive"
            ),
            torrents.map { it.label }
        )
        assertEquals(
            listOf(
                "https://dl.fixture.invalid/torrents/fixture-720p.torrent",
                "https://dl.fixture.invalid/torrents/fixture-1080p.torrent",
                "$base/downloads/fixture-sd.torrent",
                null,
                "$base/engine/download.php?id=501",
                "https://dl.fixture.invalid/engine/download.php?id=503"
            ),
            torrents.map { it.torrentUrl }
        )
        val magnet = torrents[3]
        assertNull(magnet.torrentUrl)
        assertEquals(
            "magnet:?xt=urn:btih:0000000000000000000000000000000000000001",
            magnet.magnet
        )
        assertEquals(magnet.magnet, magnet.primaryUri)
        assertEquals(
            "https://dl.fixture.invalid/torrents/fixture-1080p.torrent",
            torrents[1].primaryUri
        )
        // Non-torrent DLE downloads (screenshots) are ignored.
        assertTrue(torrents.none { it.label == "Скриншоты" })
        assertTrue(AniStarResolver.extractTorrents("<html></html>", base).isEmpty())
        assertTrue(AniStarResolver.extractTorrents("", base).isEmpty())
    }

    @Test
    fun `address page extracts v mirror host and stream headers include referer`() {
        assertEquals(
            "v31.astar.invalid",
            AniStarResolver.extractBaseHostFromAddressPage(fixture("address_page.html"))
        )
        // The old regex took the word "AniStar" from the title as a host; only full URLs count.
        assertNull(
            AniStarResolver.extractBaseHostFromAddressPage(
                "<title>AniStar</title><body>no links</body>"
            )
        )
        // appspot/service hosts are never treated as the AniStar mirror.
        assertNull(
            AniStarResolver.extractBaseHostFromAddressPage(
                "https://anistar2.fixture.appspot.invalid/"
            )
        )

        val headers = AniStarResolver.headersForBase("https://v31.astar.invalid")
        assertEquals("https://v31.astar.invalid/", headers["Referer"])
        assertTrue(headers.getValue("User-Agent").contains("Mozilla/5.0"))

        val runtimeHeaders = AniStarResolver.streamHeaders()
        assertEquals(setOf("User-Agent", "Referer"), runtimeHeaders.keys)
        assertTrue(runtimeHeaders.getValue("Referer").startsWith("https://"))
        assertTrue(runtimeHeaders.getValue("Referer").endsWith("/"))
        assertEquals(headers["User-Agent"], runtimeHeaders["User-Agent"])
    }

    @Test
    fun `ranked search skips cyrillic after latin match and rejects spinoffs`() {
        val parsed = AniStarResolver.parseSearchArticles(fixture("search_articles.html"))

        val calls = mutableListOf<String>()
        val ranked = AniStarResolver.collectRankedArticles(
            attempts = listOf("Fixture Romaji Title", "Фикстурный заголовок"),
            requestedTitle = "Fixture Romaji Title"
        ) { query ->
            calls += query
            parsed
        }
        // Latin match is authoritative: the slow Cyrillic DLE query is not executed.
        assertEquals(listOf("Fixture Romaji Title"), calls)
        // Season-2 entry is rejected, Requiem spin-off is filtered by the spin-off marker.
        assertEquals(
            listOf("/1234-fixture-romaji-title.html"),
            ranked.map { it.article.path }
        )
        assertTrue(ranked.none { it.article.path == "/2006-fixture-requiem.html" })
        assertTrue(ranked.none { it.article.path == "/2011-fixture-romaji-title-2.html" })

        // When the Latin query yields nothing, the Cyrillic fallback still runs.
        val fallbackCalls = mutableListOf<String>()
        val fallbackRanked = AniStarResolver.collectRankedArticles(
            attempts = listOf("Fixture Romaji Title", "Фикстурный заголовок"),
            requestedTitle = "Fixture Romaji Title"
        ) { query ->
            fallbackCalls += query
            if (query == "Fixture Romaji Title") emptyList() else parsed
        }
        assertEquals(
            listOf("Fixture Romaji Title", "Фикстурный заголовок"),
            fallbackCalls
        )
        assertEquals(
            listOf("/6005-fixture-cyrillic-title.html"),
            fallbackRanked.map { it.article.path }
        )
    }
}

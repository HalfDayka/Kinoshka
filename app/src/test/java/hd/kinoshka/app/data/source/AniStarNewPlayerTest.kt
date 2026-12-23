package hd.kinoshka.app.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline regression tests for the new AniStar player (/playlist_anistar2.php), hidden Kodik
 * fallback parsers, platform helpers (Rutube/Sibnet), catalog compatibility and article
 * selection fixes. All fixtures are synthetic and use `.invalid` hosts only.
 */
class AniStarNewPlayerTest {

    private val base = "https://v2.astar.invalid"

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/anistar/$name")

    // ============================ article extractors ============================

    @Test
    fun `new player path extracts relative absolute and entity variants`() {
        val body = fixture("article_new_player.html")
        assertEquals(
            "/playlist_anistar2.php?link=fixture-link-9001&season=1",
            AniStarResolver.extractNewPlayerPath(body)
        )

        val absoluteDouble = """<iframe src="https://v3.astar.invalid/playlist_anistar2.php?link=fixture-abs&amp;x=1"></iframe>"""
        assertEquals(
            "/playlist_anistar2.php?link=fixture-abs&x=1",
            AniStarResolver.extractNewPlayerPath(absoluteDouble)
        )

        val absoluteSingle = """<iframe src='//v3.astar.invalid/playlist_anistar2.php?link=fixture-single'></iframe>"""
        assertEquals(
            "/playlist_anistar2.php?link=fixture-single",
            AniStarResolver.extractNewPlayerPath(absoluteSingle)
        )

        assertNull(AniStarResolver.extractNewPlayerPath("<html><body>no new player</body></html>"))
        assertNull(AniStarResolver.extractNewPlayerPath(""))
    }

    @Test
    fun `hidden kodik player url normalizes protocol relative and keeps fixture host`() {
        val body = fixture("article_new_player.html")
        assertEquals(
            "https://kodikplayer.fixture.invalid/serial/90001/fixturehash01/720p",
            AniStarResolver.extractKodikPlayerUrl(body)
        )

        val video = """let urlFrameGlobal='//kodikplayer.fixture.invalid/video/90002/fixturehash02/1080p?uid=0&amp;episode=1'"""
        assertEquals(
            "https://kodikplayer.fixture.invalid/video/90002/fixturehash02/1080p",
            AniStarResolver.extractKodikPlayerUrl(video)
        )

        val seria = """https://kodikplayer.fixture.invalid/seria/90003/fixturehash03/480p?episode=2"""
        assertEquals(
            "https://kodikplayer.fixture.invalid/seria/90003/fixturehash03/480p",
            AniStarResolver.extractKodikPlayerUrl(seria)
        )

        assertNull(
            AniStarResolver.extractKodikPlayerUrl(
                "https://player.fixture.invalid/serial/90001/fixturehash01/720p"
            )
        )
        assertNull(AniStarResolver.extractKodikPlayerUrl("https://kodikplayer.fixture.invalid/serial/1/a"))
        assertNull(AniStarResolver.extractKodikPlayerUrl(""))
    }

    // ============================ new player page parser ============================

    @Test
    fun `new player page groups episodes candidates and cleans labels`() {
        val episodes = AniStarResolver.parseNewPlayerPage(fixture("playlist_new.html"), base)
        assertEquals(listOf(1, 2, 3, 4, 5), episodes.map { it.number })
        assertEquals(
            listOf("Серия 1", "Серия 2", "Серия 3", "Серия 4", "Бонус"),
            episodes.map { it.label }
        )

        val ep1 = episodes[0].candidates
        assertEquals(listOf("myvi", "kiwi", "sibnet", "rutube"), ep1.map { it.site })
        assertEquals(
            listOf(
                "https://myvi.fixture.invalid/player/flash/fixture-token-1",
                "https://v.kiwi.fixture.invalid/v2/fixture-1",
                "https://video.sibnet.ru.fixture.invalid/shell.swf?videoid=900001",
                "https://video.rutube.fixture.invalid/0123456789abcdef0123456789abcdef"
            ),
            ep1.map { it.url }
        )

        val ep2 = episodes[1].candidates
        assertEquals(listOf("sibnet", "vk", "rutube"), ep2.map { it.site })
        assertEquals(
            listOf(
                "https://video.sibnet.ru.fixture.invalid/shell.php?videoid=900002&quality=720",
                "https://vk.fixture.invalid/video_ext.php?oid=1&id=2&hash=fixturehash",
                "https://cdn.fixture.invalid/direct/ep2.mp4?sig=fixture"
            ),
            ep2.map { it.url }
        )

        val ep3 = episodes[2].candidates
        assertEquals(listOf("rutube", "myvi", "rutube"), ep3.map { it.site })
        assertEquals(
            listOf(
                "https://rutube.fixture.invalid/play/embed/fixtureembed01",
                "https://myvi.fixture.invalid/player/flash/fixture-token-2",
                "$base/fixture/relative-rutube"
            ),
            ep3.map { it.url }
        )

        assertEquals(
            listOf("youtube", "anistar"),
            episodes[3].candidates.map { it.site }
        )
        assertEquals(
            listOf("https://youtube.fixture.invalid/watch?v=fixture", "https://hdgo.fixture.invalid/embed/fixture"),
            episodes[3].candidates.map { it.url }
        )

        assertEquals(listOf("dailymotion"), episodes[4].candidates.map { it.site })
        assertEquals(
            listOf("https://dailymotion.fixture.invalid/video/fixture"),
            episodes[4].candidates.map { it.url }
        )

        // scrollasd/non-play spans never become episodes or candidates.
        assertTrue(episodes.all { ep -> ep.candidates.none { it.url.contains("scroll") } })
        assertTrue(AniStarResolver.parseNewPlayerPage("", base).isEmpty())
        assertTrue(AniStarResolver.parseNewPlayerPage("<html><body>no spans</body></html>", base).isEmpty())
    }

    @Test
    fun `candidate ordering prefers direct then rutube then sibnet and skips unsupported`() {
        val episodes = AniStarResolver.parseNewPlayerPage(fixture("playlist_new.html"), base)

        // Episode 2 has a direct MP4 (handler playRutube) — it must go first regardless of order.
        val orderedEp2 = AniStarResolver.orderNewPlayerCandidates(episodes[1].candidates)
        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/direct/ep2.mp4?sig=fixture",
                "https://video.sibnet.ru.fixture.invalid/shell.php?videoid=900002&quality=720",
                "https://vk.fixture.invalid/video_ext.php?oid=1&id=2&hash=fixturehash"
            ),
            orderedEp2.map { it.url }
        )

        val orderedEp1 = AniStarResolver.orderNewPlayerCandidates(episodes[0].candidates)
        assertEquals(listOf("rutube", "sibnet", "myvi", "kiwi"), orderedEp1.map { it.site })

        // Unsupported platforms are not attempted (and direct check ignores query strings).
        val unsupportedOnly = episodes[3].candidates
        assertTrue(
            AniStarResolver.orderNewPlayerCandidates(unsupportedOnly).all { it.site in setOf("youtube", "anistar") }
        )
        val dup = listOf(
            AniStarResolver.NewPlayerCandidate("rutube", "https://rutube.fixture.invalid/play/embed/a"),
            AniStarResolver.NewPlayerCandidate("rutube", "https://rutube.fixture.invalid/play/embed/a")
        )
        assertEquals(1, AniStarResolver.orderNewPlayerCandidates(dup).size)
    }

    // ============================ Rutube helpers ============================

    @Test
    fun `rutube id extraction handles all path shapes and fixture hosts`() {
        val hex = "0123456789abcdef0123456789abcdef"
        assertEquals(hex, AniStarResolver.extractRutubeId("https://video.rutube.ru/$hex"))
        assertEquals(hex, AniStarResolver.extractRutubeId("https://rutube.ru/video/embed/$hex/"))
        assertEquals(hex, AniStarResolver.extractRutubeId("https://rutube.ru/video/$hex/"))
        assertEquals(hex, AniStarResolver.extractRutubeId("https://rutube.ru/play/embed/$hex?foo=1"))
        assertEquals(
            "fixture-video-id",
            AniStarResolver.extractRutubeId("https://video.rutube.fixture.invalid/fixture-video-id")
        )
        assertEquals(
            "fixture-id",
            AniStarResolver.extractRutubeId("https://rutube.fixture.invalid/video/embed/fixture-id")
        )
        assertEquals(
            "fixture-id",
            AniStarResolver.extractRutubeId("https://rutube.fixture.invalid/video/fixture-id")
        )
        assertEquals(
            "fixture-id",
            AniStarResolver.extractRutubeId("https://rutube.fixture.invalid/play/embed/fixture-id")
        )
        assertNull(AniStarResolver.extractRutubeId("https://vk.fixture.invalid/video/123"))
        assertNull(AniStarResolver.extractRutubeId("https://rutube.fixture.invalid/"))
        assertNull(AniStarResolver.extractRutubeId("https://rutube.fixture.invalid/video/private/abc"))
        assertNull(AniStarResolver.extractRutubeId(""))
    }

    @Test
    fun `rutube play options prefers balancer falls back to default and respects acl`() {
        assertEquals(
            "https://cdn.fixture.invalid/rutube/fixture-master.m3u8",
            AniStarResolver.parseRutubePlayOptions(fixture("rutube_options.json"))
        )
        assertEquals(
            "https://cdn.fixture.invalid/rutube/fallback.m3u8",
            AniStarResolver.parseRutubePlayOptions(
                """{"video_balancer":{"m3u8":"ftp://cdn.fixture.invalid/x.m3u8"},"default":"https://cdn.fixture.invalid/rutube/fallback.m3u8"}"""
            )
        )
        assertEquals(
            "https://cdn.fixture.invalid/rutube/default-only.m3u8",
            AniStarResolver.parseRutubePlayOptions(
                """{"default":"https://cdn.fixture.invalid/rutube/default-only.m3u8"}"""
            )
        )
        assertEquals(
            "https://cdn.fixture.invalid/rutube/balancer.m3u8",
            AniStarResolver.parseRutubePlayOptions(
                """{"acl_access":{"allowed":true},"video_balancer":{"m3u8":"https://cdn.fixture.invalid/rutube/balancer.m3u8"}}"""
            )
        )
        assertNull(
            AniStarResolver.parseRutubePlayOptions(
                """{"acl_access":{"allowed":false},"video_balancer":{"m3u8":"https://cdn.fixture.invalid/rutube/denied.m3u8"}}"""
            )
        )
        assertNull(
            AniStarResolver.parseRutubePlayOptions(
                """{"default":"/relative/not-http.m3u8"}"""
            )
        )
        assertNull(AniStarResolver.parseRutubePlayOptions("not json"))
        assertNull(AniStarResolver.parseRutubePlayOptions("{}"))
        assertNull(AniStarResolver.parseRutubePlayOptions(""))
    }

    // ============================ Sibnet helpers ============================

    @Test
    fun `sibnet shell url normalizes swf and rejects non-shell links`() {
        assertEquals(
            "https://video.sibnet.ru.fixture.invalid/shell.php?videoid=900001&quality=720",
            AniStarResolver.normalizeSibnetShellUrl(
                "https://video.sibnet.ru.fixture.invalid/shell.swf?videoid=900001&quality=720"
            )
        )
        assertEquals(
            "https://video.sibnet.ru.fixture.invalid/shell.php?videoid=900001",
            AniStarResolver.normalizeSibnetShellUrl(
                "//video.sibnet.ru.fixture.invalid/shell.swf?videoid=900001"
            )
        )
        assertEquals(
            "https://video.sibnet.ru.fixture.invalid/shell.php?videoid=900001",
            AniStarResolver.normalizeSibnetShellUrl(
                "https://video.sibnet.ru.fixture.invalid/shell.php?videoid=900001"
            )
        )
        assertNull(
            AniStarResolver.normalizeSibnetShellUrl(
                "https://video.sibnet.ru.fixture.invalid/shell.php?foo=1"
            )
        )
        assertNull(
            AniStarResolver.normalizeSibnetShellUrl(
                "https://video.sibnet.ru.fixture.invalid/v/fixture/1.mp4?videoid=1"
            )
        )
        assertNull(
            AniStarResolver.normalizeSibnetShellUrl(
                "https://cdn.fixture.invalid/shell.php?videoid=900001"
            )
        )
        assertNull(AniStarResolver.normalizeSibnetShellUrl(""))
    }

    @Test
    fun `sibnet shell fixture parses auto quality url`() {
        val qualities = AniStarResolver.parseSibnetQualities(fixture("sibnet_shell.html"))
        assertNotNull(qualities)
        assertEquals(
            mapOf("Auto" to "https://video.sibnet.ru.fixture.invalid/v/fixture-hash/900001.mp4"),
            qualities
        )
        assertNull(AniStarResolver.parseSibnetQualities("<html><body>no player.src</body></html>"))
        assertNull(AniStarResolver.parseSibnetQualities(""))
    }

    // ============================ Kodik serial parser ============================

    @Test
    fun `kodik serial page prefers first box dedups ids and parses title`() {
        val serial = AniStarResolver.parseKodikSerial(fixture("kodik_serial.html"))
        assertEquals("Fixture Kodik Serial & Friends", serial.title)
        assertEquals(3, serial.episodes.size)
        assertEquals(listOf(1, 2, 3), serial.episodes.map { it.number })
        assertEquals(listOf("1 серия", "2 серия", "3 серия"), serial.episodes.map { it.label })
        assertEquals(
            listOf("fixture-id-1", "fixture-id-2", "fixture-id-3"),
            serial.episodes.map { it.id }
        )
        assertEquals(
            listOf("fixturehash01", "fixturehash02", "fixturehash03"),
            serial.episodes.map { it.hash }
        )
        assertEquals(serial.episodes, AniStarResolver.parseKodikSerialPage(fixture("kodik_serial.html")))
    }

    @Test
    fun `kodik serial page falls back to all options when box missing`() {
        val html = """
            <html><head><title>  Fixture <b>Serial</b> &amp; Co  </title></head><body>
            <select>
              <option data-id='f1' data-hash='h1' data-title='1 серия'>1 серия</option>
              <option data-id="f1" data-hash="h1" data-title="дубль">дубль</option>
              <option data-id="f2" data-hash="h2" value="7">7 серия</option>
              <option data-id="f3" data-hash="h3">Бонус</option>
              <option data-id="f4">без хэша</option>
            </select></body></html>
        """.trimIndent()
        val serial = AniStarResolver.parseKodikSerial(html)
        assertEquals("Fixture Serial & Co", serial.title)
        assertEquals(listOf(1, 7, 3), serial.episodes.map { it.number })
        assertEquals(listOf("1 серия", "7 серия", "Бонус"), serial.episodes.map { it.label })
        assertEquals(listOf("f1", "f2", "f3"), serial.episodes.map { it.id })
        assertEquals(listOf("h1", "h2", "h3"), serial.episodes.map { it.hash })

        val empty = AniStarResolver.parseKodikSerial("<html><head><title>Empty</title></head><body></body></html>")
        assertEquals("Empty", empty.title)
        assertTrue(empty.episodes.isEmpty())
        assertTrue(AniStarResolver.parseKodikSerialPage("").isEmpty())
        assertNull(AniStarResolver.parseKodikSerial("").title)
    }

    // ============================ catalog compatibility ============================

    @Test
    fun `catalog compatibility rejects film catalog for non-movie guard and tv catalog for movie guard`() {
        val film = listOf(
            AniStarResolver.AniStarEpisode(1, "Фильм", mapOf("720p" to "https://cdn.fixture.invalid/film.mp4"))
        )
        val englishFilm = listOf(
            AniStarResolver.AniStarEpisode(1, "Movie", mapOf("720p" to "https://cdn.fixture.invalid/movie.mp4"))
        )
        val tv = listOf(
            AniStarResolver.AniStarEpisode(1, "Серия 1", mapOf("720p" to "https://cdn.fixture.invalid/1.mp4")),
            AniStarResolver.AniStarEpisode(2, "Серия 2", mapOf("720p" to "https://cdn.fixture.invalid/2.mp4"))
        )

        assertFalse(AniStarResolver.isCatalogCompatible(film, "Тетрадь смерти"))
        assertFalse(AniStarResolver.isCatalogCompatible(film, "Мастера меча онлайн"))
        assertFalse(AniStarResolver.isCatalogCompatible(englishFilm, "Death Note"))
        assertFalse(AniStarResolver.isCatalogCompatible(film, "Наруто"))
        assertTrue(AniStarResolver.isCatalogCompatible(film, "Тетрадь смерти: Фильм"))
        assertTrue(AniStarResolver.isCatalogCompatible(film, "Death Note Movie"))
        assertFalse(AniStarResolver.isCatalogCompatible(tv, "Death Note Movie"))
        assertFalse(AniStarResolver.isCatalogCompatible(tv, "Тетрадь смерти: Фильм"))
        assertTrue(AniStarResolver.isCatalogCompatible(tv, "Тетрадь смерти"))
        assertTrue(AniStarResolver.isCatalogCompatible(tv, "Мастера меча онлайн"))
        assertTrue(AniStarResolver.isCatalogCompatible(tv, null))
        assertTrue(AniStarResolver.isCatalogCompatible(film, null))
        assertFalse(AniStarResolver.isCatalogCompatible(emptyList(), "Тетрадь смерти"))
    }

    // ============================ article selection regressions ============================

    @Test
    fun `naruto filters shippuuden labels boosts tv season and keeps lower score out of selection`() {
        val articles = listOf(
            AniStarResolver.Article(
                "/2658-naruto-shippuuden.html",
                "Naruto Shippuuden / Наруто Шиппуден / Наруто (2 сезон)"
            ),
            AniStarResolver.Article("/3541-naruto-tv1.html", "Naruto [ТВ-1] / Наруто (1 сезон)"),
            AniStarResolver.Article("/6008-naruto.html", "Наруто / Naruto")
        )
        val ranked = AniStarResolver.collectRankedArticles(listOf("Naruto"), "Naruto") { articles }
        assertEquals(
            listOf("/3541-naruto-tv1.html", "/6008-naruto.html"),
            ranked.map { it.article.path }
        )
        assertEquals(82, ranked[0].score)
        assertEquals(60, ranked[1].score)
        assertTrue(ranked.none { it.article.path == "/2658-naruto-shippuuden.html" })

        // Only the top score is tried: the lower-score article must not become a fallback.
        assertEquals(
            listOf("/3541-naruto-tv1.html"),
            AniStarResolver.selectCandidateArticles(ranked).map { it.article.path }
        )

        // Marker variants: double-u Latin, Cyrillic шиппуден/шиппууден, movie/фильм.
        val variants = listOf(
            AniStarResolver.Article("/1-naruto-shippuden.html", "Naruto Shippuden"),
            AniStarResolver.Article("/2-naruto-shippuuden.html", "Naruto Shippuuden"),
            AniStarResolver.Article("/3-naruto-shippuden-ru.html", "Наруто: Шиппуден"),
            AniStarResolver.Article("/4-naruto-shippuuden-ru.html", "Наруто: Шиппууден"),
            AniStarResolver.Article("/5-naruto-movie.html", "Наруто: Фильм"),
            AniStarResolver.Article("/6-naruto-base.html", "Наруто [ТВ-1] / Naruto")
        )
        val filteredLatin = AniStarResolver.collectRankedArticles(listOf("Naruto"), "Naruto") { variants }
        assertEquals(listOf("/6-naruto-base.html"), filteredLatin.map { it.article.path })
        val filteredCyrillic = AniStarResolver.collectRankedArticles(listOf("Наруто"), "Наруто") { variants }
        assertEquals(listOf("/6-naruto-base.html"), filteredCyrillic.map { it.article.path })

        // The query itself containing the marker is not filtered.
        val shippudenOnly = listOf(
            AniStarResolver.Article("/2658-naruto-shippuden-tv1.html", "Naruto Shippuden [ТВ-1]")
        )
        val rankedShippuden = AniStarResolver.collectRankedArticles(
            listOf("Naruto Shippuden"),
            "Naruto Shippuden"
        ) { shippudenOnly }
        assertEquals(
            listOf("/2658-naruto-shippuden-tv1.html"),
            rankedShippuden.map { it.article.path }
        )
    }

    @Test
    fun `sao filters alternative and movie boosts bracketed tv season above no-player entry`() {
        val articles = listOf(
            AniStarResolver.Article("/8707-sword-art-online.html", "Sword Art Online!"),
            AniStarResolver.Article(
                "/375-mastera-mecha-online-sword-art-online.html",
                "Мастера Меча Онлайн [ТВ-1] - (25 эп.)"
            ),
            AniStarResolver.Article(
                "/9999-sword-art-online-alternative.html",
                "Sword Art Online Alternative: Gun Gale Online"
            ),
            AniStarResolver.Article(
                "/9998-sword-art-online-progressive-movie.html",
                "Sword Art Online: Progressive Movie"
            )
        )
        val ranked = AniStarResolver.collectRankedArticles(
            listOf("Sword Art Online"),
            "Sword Art Online"
        ) { articles }
        assertEquals(
            listOf(
                "/375-mastera-mecha-online-sword-art-online.html",
                "/8707-sword-art-online.html"
            ),
            ranked.map { it.article.path }
        )
        assertEquals(72, ranked[0].score)
        assertEquals(70, ranked[1].score)
        assertEquals(
            listOf("/375-mastera-mecha-online-sword-art-online.html"),
            AniStarResolver.selectCandidateArticles(ranked).map { it.article.path }
        )

        // Query containing the marker itself is not filtered out.
        val alternative = listOf(
            AniStarResolver.Article(
                "/9999-sword-art-online-alternative.html",
                "Sword Art Online Alternative: Gun Gale Online"
            )
        )
        val rankedAlternative = AniStarResolver.collectRankedArticles(
            listOf("Sword Art Online Alternative"),
            "Sword Art Online Alternative"
        ) { alternative }
        assertEquals(
            listOf("/9999-sword-art-online-alternative.html"),
            rankedAlternative.map { it.article.path }
        )
    }

    @Test
    fun `fmab brotherhood boosted top and lower score article excluded from candidates`() {
        val articles = listOf(
            AniStarResolver.Article(
                "/12559-stalnoj-alhimik-bratstvo-fullmetal-alchemist-brotherhood.html",
                "Стальной алхимик: Братство / Fullmetal Alchemist: Brotherhood [ТВ-1]"
            ),
            AniStarResolver.Article("/6565-fullmetal-alchemist.html", "Fullmetal Alchemist: Brotherhood")
        )
        val ranked = AniStarResolver.collectRankedArticles(
            listOf("Fullmetal Alchemist: Brotherhood"),
            "Fullmetal Alchemist: Brotherhood"
        ) { articles }
        assertEquals(
            listOf(
                "/12559-stalnoj-alhimik-bratstvo-fullmetal-alchemist-brotherhood.html",
                "/6565-fullmetal-alchemist.html"
            ),
            ranked.map { it.article.path }
        )
        assertEquals(72, ranked[0].score)
        assertEquals(70, ranked[1].score)
        assertEquals(
            listOf("/12559-stalnoj-alhimik-bratstvo-fullmetal-alchemist-brotherhood.html"),
            AniStarResolver.selectCandidateArticles(ranked).map { it.article.path }
        )

        val ordered = listOf(
            AniStarResolver.ScoredArticle(
                AniStarResolver.Article("/12559-brotherhood.html", "Стальной алхимик: Братство"),
                82
            ),
            AniStarResolver.ScoredArticle(
                AniStarResolver.Article("/6565-full-metal-alchemist.html", "Full Metal Alchemist"),
                70
            ),
            AniStarResolver.ScoredArticle(
                AniStarResolver.Article("/7777-another.html", "Another"),
                70
            ),
            AniStarResolver.ScoredArticle(
                AniStarResolver.Article("/8888-lower.html", "Lower"),
                55
            )
        )
        // Equal top scores stay; lower scores are not tried; at most 6 candidates.
        assertEquals(
            listOf("/12559-brotherhood.html"),
            AniStarResolver.selectCandidateArticles(ordered).map { it.article.path }
        )
        val equalTop = listOf(
            AniStarResolver.ScoredArticle(AniStarResolver.Article("/1-a.html", "A"), 80),
            AniStarResolver.ScoredArticle(AniStarResolver.Article("/2-b.html", "B"), 80),
            AniStarResolver.ScoredArticle(AniStarResolver.Article("/3-c.html", "C"), 70)
        )
        assertEquals(
            listOf("/1-a.html", "/2-b.html"),
            AniStarResolver.selectCandidateArticles(equalTop).map { it.article.path }
        )
        val manySame = (1..8).map {
            AniStarResolver.ScoredArticle(AniStarResolver.Article("/$it-a.html", "A"), 80)
        }
        assertEquals(6, AniStarResolver.selectCandidateArticles(manySame).size)
        assertTrue(AniStarResolver.selectCandidateArticles(emptyList()).isEmpty())
    }
}

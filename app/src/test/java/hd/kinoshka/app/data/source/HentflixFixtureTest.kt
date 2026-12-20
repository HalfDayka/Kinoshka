package hd.kinoshka.app.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HentflixFixtureTest {

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/hentflix/$name")

    private fun episodes(name: String): List<HentaiStreamResolver.HentflixEpisode> =
        HentaiStreamResolver.parseHentflixSearch(fixture(name))

    @Test
    fun `search response parses episodes and picks best title episode and fallback`() {
        val hits = episodes("search_ok.json")

        assertEquals(
            listOf(
                "Fixture Series 3",
                "Fixture Series 1",
                "Fixture Series 2",
                "Fixture Exact",
                "Fixture Exact 2",
                "Fixture Year (2019)",
                "Fixture Year (2024)",
                "Fixture Other"
            ),
            hits.map { it.title }
        )
        assertEquals(
            "https://hentflix.fixture.invalid/episode/fixture-series-3",
            hits.first().url
        )

        // Эпизод 1 побеждает эпизоды 3 и 2, хотя в выдаче идёт не первым.
        assertEquals(
            "https://hentflix.fixture.invalid/episode/fixture-series-1",
            HentaiStreamResolver.pickHentflixResult(hits, "Fixture Series")?.url
        )
        // Точное совпадение с номером эпизода важнее более раннего топа выдачи.
        assertEquals(
            "https://hentflix.fixture.invalid/episode/fixture-series-2",
            HentaiStreamResolver.pickHentflixResult(hits, "Fixture Series 2")?.url
        )
        assertEquals(
            "https://hentflix.fixture.invalid/episode/fixture-exact",
            HentaiStreamResolver.pickHentflixResult(hits, "Fixture Exact")?.url
        )
        assertEquals(
            "https://hentflix.fixture.invalid/episode/fixture-exact-2",
            HentaiStreamResolver.pickHentflixResult(hits, "Fixture Exact 2")?.url
        )
        // Год в скобках снимается нормализацией, метаданное year не участвует: равные
        // кандидаты сохраняют порядок выдачи, поэтому побеждает первый.
        assertEquals(
            "https://hentflix.fixture.invalid/episode/fixture-year-2019",
            HentaiStreamResolver.pickHentflixResult(hits, "Fixture Year")?.url
        )
        // Если совпадения по названию нет — фолбэк на первый хит поиска.
        assertEquals(
            "https://hentflix.fixture.invalid/episode/fixture-series-3",
            HentaiStreamResolver.pickHentflixResult(hits, "Fixture Unknown")?.url
        )
        assertNull(HentaiStreamResolver.pickHentflixResult(emptyList(), "Fixture Series"))
    }

    @Test
    fun `empty broken and malformed search bodies return no episodes`() {
        assertTrue(episodes("search_empty.json").isEmpty())
        assertTrue(episodes("search_broken.json").isEmpty())

        assertEquals(emptyList<HentaiStreamResolver.HentflixEpisode>(), HentaiStreamResolver.parseHentflixSearch(""))
        assertEquals(
            emptyList<HentaiStreamResolver.HentflixEpisode>(),
            HentaiStreamResolver.parseHentflixSearch("{}")
        )
        assertEquals(
            emptyList<HentaiStreamResolver.HentflixEpisode>(),
            HentaiStreamResolver.parseHentflixSearch("""{"results":{}}""")
        )
        assertEquals(
            emptyList<HentaiStreamResolver.HentflixEpisode>(),
            HentaiStreamResolver.parseHentflixSearch("""{"results":{"episodes":null}}""")
        )
    }

    @Test
    fun `search skips entries without http url and falls back to slug title`() {
        val hits = episodes("search_missing_fields.json")

        assertEquals(
            listOf("fallback-slug", "blank-title", "Fixture Trimmed"),
            hits.map { it.title }
        )
        assertEquals(
            listOf(
                "https://hentflix.fixture.invalid/episode/fallback-slug",
                "https://hentflix.fixture.invalid/episode/blank-title",
                "https://hentflix.fixture.invalid/episode/trimmed"
            ),
            hits.map { it.url }
        )
    }

    @Test
    fun `episode page picks dub version and resolves relative player url`() {
        val versions = HentaiStreamResolver.parseHentflixPlayerVersions(
            fixture("episode_versions_dub.html")
        )

        assertEquals(listOf("sub", "DUB", "original"), versions.map { it.kind })
        // JSON-экранирование слэшей внутри одинарного HTML-атрибута снимается парсером.
        assertEquals(
            "https://player.fixture.invalid/embed/fixture-sub",
            versions[0].playerUrl
        )
        assertEquals("/players/fixture-dub?autoplay=1", versions[1].playerUrl)

        val picked = HentaiStreamResolver.pickHentflixVersion(versions)
        assertEquals(versions[1], picked)
        assertEquals(
            "https://v2.hentflix.org/players/fixture-dub?autoplay=1",
            HentaiStreamResolver.resolveHentflixPlayerUrl(picked!!.playerUrl)
        )

        assertEquals(
            "https://player.fixture.invalid/embed/protocol",
            HentaiStreamResolver.resolveHentflixPlayerUrl("//player.fixture.invalid/embed/protocol")
        )
        assertEquals(
            "https://player.fixture.invalid/embed/absolute",
            HentaiStreamResolver.resolveHentflixPlayerUrl("  https://player.fixture.invalid/embed/absolute  ")
        )
        assertEquals(
            "https://v2.hentflix.org/embed/root-relative",
            HentaiStreamResolver.resolveHentflixPlayerUrl("/embed/root-relative")
        )
        assertNull(HentaiStreamResolver.resolveHentflixPlayerUrl(""))
        assertNull(HentaiStreamResolver.resolveHentflixPlayerUrl("ftp://player.fixture.invalid/embed"))
        assertNull(HentaiStreamResolver.resolveHentflixPlayerUrl("javascript:fixture"))
    }

    @Test
    fun `episode page falls back to first version and tolerates broken attribute`() {
        val versions = HentaiStreamResolver.parseHentflixPlayerVersions(
            fixture("episode_versions_non_dub.html")
        )
        assertEquals(listOf("sub", "original"), versions.map { it.kind })
        assertEquals("/embed/fixture-sub-first", versions[0].playerUrl)

        val picked = HentaiStreamResolver.pickHentflixVersion(versions)
        assertEquals(versions[0], picked)
        val playerUrl = HentaiStreamResolver.resolveHentflixPlayerUrl(picked!!.playerUrl)
        assertTrue(playerUrl!!.startsWith("https://"))
        assertTrue(playerUrl.endsWith("/embed/fixture-sub-first"))

        assertTrue(
            HentaiStreamResolver.parseHentflixPlayerVersions("<html><body>no player</body></html>").isEmpty()
        )
        assertTrue(
            HentaiStreamResolver.parseHentflixPlayerVersions(
                "<div data-player-versions='[{\"kind\":\"dub\"}'></div>"
            ).isEmpty()
        )
        assertTrue(
            HentaiStreamResolver.parseHentflixPlayerVersions(
                """<div data-player-versions='{"kind":"dub","player_url":"https://player.fixture.invalid/x"}'></div>"""
            ).isEmpty()
        )
        assertTrue(
            HentaiStreamResolver.parseHentflixPlayerVersions(
                """<div data-player-versions='[1,"x",null]'></div>"""
            ).isEmpty()
        )
        assertTrue(
            HentaiStreamResolver.parseHentflixPlayerVersions(
                """<div data-player-versions='[]'></div>"""
            ).isEmpty()
        )
        assertNull(HentaiStreamResolver.pickHentflixVersion(emptyList()))

        // Версия без player_url не роняет парсер, но абсолютный URL из неё не собирается.
        val noUrl = HentaiStreamResolver.parseHentflixPlayerVersions(
            """<div data-player-versions='[{"kind":"dub"}]'></div>"""
        )
        assertEquals(listOf(HentaiStreamResolver.HentflixVersion("dub", "")), noUrl)
        assertNull(HentaiStreamResolver.resolveHentflixPlayerUrl(noUrl.single().playerUrl))
    }

    @Test
    fun `player page parses quality ladder skips premium and deduplicates`() {
        val qualities = HentaiStreamResolver.parseHentflixPlayerSources(
            fixture("player_sources_multi.html")
        )

        assertEquals(listOf("720p", "1080p", "480p", "144p"), qualities.keys.toList())
        assertEquals(
            "https://cdn.fixture.invalid/hentflix/fixture-720p/index.m3u8?token=fixture&quality=720",
            qualities["720p"]
        )
        assertEquals(
            "https://cdn.fixture.invalid/hentflix/fixture-1080p/index.m3u8",
            qualities["1080p"]
        )
        assertEquals(
            "https://cdn.fixture.invalid/hentflix/fixture-480p-new/index.m3u8",
            qualities["480p"]
        )
        assertEquals(
            "https://cdn.fixture.invalid/hentflix/fixture-144p/index.m3u8",
            qualities["144p"]
        )
        assertFalse(qualities.containsKey("360p"))
        assertFalse(qualities.containsKey("0p"))
        assertFalse(qualities.containsKey("Auto"))
        assertTrue(qualities.values.none { it.contains("/premium/") || it.contains("premium_") })
        assertTrue(qualities.values.none { it.startsWith("/") })

        val filtered = HentaiStreamResolver.filterHentflixPremium(
            linkedMapOf(
                "1080p" to "https://cdn.fixture.invalid/premium/fixture-1080p.m3u8",
                "720p" to "https://cdn.fixture.invalid/hentflix/premium_fixture-720p.m3u8",
                "480p" to "https://cdn.fixture.invalid/hentflix/fixture-480p.m3u8",
                "360p" to "/relative/fixture-360p.m3u8",
                "240p" to "javascript:fixture"
            )
        )
        assertEquals(
            mapOf("480p" to "https://cdn.fixture.invalid/hentflix/fixture-480p.m3u8"),
            filtered
        )
    }

    @Test
    fun `player page falls back to m3u8 auto and empty or broken page yields no sources`() {
        val fallback = HentaiStreamResolver.parseHentflixPlayerSources(
            fixture("player_sources_fallback.html")
        )
        assertEquals(
            mapOf(
                "Auto" to
                    "https://cdn.fixture.invalid/hentflix/fixture-auto/master.m3u8?token=fixture&quality=auto"
            ),
            fallback
        )

        assertTrue(HentaiStreamResolver.parseHentflixPlayerSources("").isEmpty())
        assertTrue(
            HentaiStreamResolver.parseHentflixPlayerSources("<html><body>no sources</body></html>").isEmpty()
        )
        assertTrue(
            HentaiStreamResolver.parseHentflixPlayerSources(
                """<source src="https://cdn.fixture.invalid/hentflix/fixture.mp4" type="video/mp4">"""
            ).isEmpty()
        )
        assertTrue(
            HentaiStreamResolver.parseHentflixPlayerSources(
                """<source src="https://cdn.fixture.invalid/premium/fixture.m3u8" type="application/x-mpegURL">"""
            ).isEmpty()
        )
        assertTrue(
            HentaiStreamResolver.parseHentflixPlayerSources(
                """<source src="https://cdn.fixture.invalid/hentflix/premium_fixture.m3u8" type="application/x-mpegURL">"""
            ).isEmpty()
        )
    }

    @Test
    fun `stream assembly carries qualities headers and filters non-direct links`() {
        val episode = HentaiStreamResolver.HentflixEpisode(
            "Fixture Title 1",
            "https://hentflix.fixture.invalid/episode/fixture-1"
        )
        val playerUrl = "https://player.fixture.invalid/embed/fixture-player"
        val fallbackQualities = HentaiStreamResolver.parseHentflixPlayerSources(
            fixture("player_sources_fallback.html")
        )

        val autoStream = HentaiStreamResolver.buildHentflixStream(episode, playerUrl, fallbackQualities)!!
        assertEquals(
            "https://cdn.fixture.invalid/hentflix/fixture-auto/master.m3u8?token=fixture&quality=auto",
            autoStream.url
        )
        assertEquals("Auto", autoStream.quality)
        assertEquals("Fixture Title 1", autoStream.title)
        assertEquals(fallbackQualities, autoStream.qualities)
        assertEquals(
            mapOf(
                "User-Agent" to HentaiStreamResolver.HENTAI_USER_AGENT,
                "Referer" to playerUrl
            ),
            autoStream.headers
        )

        val multiQualities = HentaiStreamResolver.parseHentflixPlayerSources(
            fixture("player_sources_multi.html")
        )
        val multiStream = HentaiStreamResolver.buildHentflixStream(episode, playerUrl, multiQualities)!!
        assertEquals("1080p", multiStream.quality)
        assertEquals(
            "https://cdn.fixture.invalid/hentflix/fixture-1080p/index.m3u8",
            multiStream.url
        )
        assertEquals(playerUrl, multiStream.headers["Referer"])

        val untitled = HentaiStreamResolver.buildHentflixStream(
            HentaiStreamResolver.HentflixEpisode("   ", episode.url),
            playerUrl,
            fallbackQualities
        )
        assertEquals("Hentflix", untitled?.title)
        assertNull(HentaiStreamResolver.buildHentflixStream(episode, playerUrl, emptyMap()))

        val raw = HentaiStream(
            url = "https://cdn.fixture.invalid/hentflix/fixture-autoplay.m3u8",
            qualities = linkedMapOf(
                "1080p" to "https://cdn.fixture.invalid/hentflix/fixture-1080p.m3u8",
                "720p" to "https://cdn.fixture.invalid/hentflix/fixture-720p.m3u8",
                "480p" to "/relative/fixture-480p.m3u8",
                "360p" to "javascript:fixture",
                "Auto" to "mailto:fixture@fixture.invalid"
            ),
            headers = autoStream.headers,
            quality = "1080p",
            title = "Fixture Title 1"
        )
        val playable = HentaiStreamResolver.playableHentaiStream(raw)!!
        assertEquals(raw.url, playable.url)
        assertEquals(listOf("1080p", "720p"), playable.qualities.keys.toList())
        assertEquals(raw.headers, playable.headers)
        assertEquals("Fixture Title 1", playable.title)

        val episodeFallback = HentaiStream(
            url = "https://player.fixture.invalid/embed/fixture",
            qualities = linkedMapOf(
                "720p" to "https://player.fixture.invalid/embed/fixture-720p"
            ),
            episodes = listOf(
                HentaiEpisode("Серия 1", "https://player.fixture.invalid/embed/fixture-1"),
                HentaiEpisode("Серия 2", "https://cdn.fixture.invalid/hentflix/fixture-2.mp4?token=1")
            )
        )
        val recovered = HentaiStreamResolver.playableHentaiStream(episodeFallback)!!
        assertEquals(
            "https://cdn.fixture.invalid/hentflix/fixture-2.mp4?token=1",
            recovered.url
        )
        assertEquals(listOf("Серия 2"), recovered.episodes.map { it.label })
        assertEquals(
            mapOf("Auto" to "https://cdn.fixture.invalid/hentflix/fixture-2.mp4?token=1"),
            recovered.qualities
        )

        val embedOnly = HentaiStream(
            url = "https://player.fixture.invalid/embed/fixture",
            qualities = linkedMapOf("720p" to "https://player.fixture.invalid/embed/fixture-720p"),
            episodes = listOf(
                HentaiEpisode("Серия 1", "https://player.fixture.invalid/embed/fixture-1")
            )
        )
        assertNull(HentaiStreamResolver.playableHentaiStream(embedOnly))
    }
}

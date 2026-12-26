package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.AnimeSourceType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline regression tests for the AnimeLib (cdnlibs + legacy anilib.me) parsers based on
 * shared synthetic fixtures in `test-fixtures/sources/anilib/`.
 */
class AniLibFixtureTest {

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/anilib/$name")

    private fun episodesFixture(): List<AnimeEpisode> =
        AnimeStreamResolver.parseAniLibEpisodesBody(fixture("episodes_list.json"))

    @Test
    fun `search fixture matches title by shikimori id and by localized names`() {
        val text = fixture("search_titles.json")
        val titles = JSONObject(text).getJSONArray("data")

        assertEquals(10001, AnimeStreamResolver.aniLibShikiId(titles.getJSONObject(0)))
        assertEquals(20002, AnimeStreamResolver.aniLibShikiId(titles.getJSONObject(1)))
        assertEquals(0, AnimeStreamResolver.aniLibShikiId(titles.getJSONObject(2)))

        assertEquals(9002, AnimeStreamResolver.pickAniLibTitle(text, 20002, "Wrong Title")?.optInt("id"))
        assertEquals(9002, AnimeStreamResolver.pickAniLibTitle(text, 0, "Фикстура Цель")?.optInt("id"))
        assertEquals(9002, AnimeStreamResolver.pickAniLibTitle(text, 0, "Fixture Target English")?.optInt("id"))
        assertEquals(9003, AnimeStreamResolver.pickAniLibTitle(text, 0, "Fixture Name Only")?.optInt("id"))
        assertEquals(9004, AnimeStreamResolver.pickAniLibTitle(text, 40004, "")?.optInt("id"))

        assertNull(AnimeStreamResolver.pickAniLibTitle(text, 99999, "Completely Unknown"))
    }

    @Test
    fun `search supports items wrapper direct object and rejects empty broken changed responses`() {
        val titles = JSONObject(fixture("search_titles.json"))
        val itemsWrapper = JSONObject().put("items", titles.getJSONArray("data"))
        assertEquals(9002, AnimeStreamResolver.pickAniLibTitle(itemsWrapper.toString(), 20002, "")?.optInt("id"))

        val directObject = JSONObject()
            .put("id", 9005)
            .put("name", "Fixture Direct")
            .put("shikimori_href", "https://shikimori.fixture.invalid/animes/50005")
        assertEquals(9005, AnimeStreamResolver.pickAniLibTitle(directObject.toString(), 50005, "")?.optInt("id"))

        assertNull(AnimeStreamResolver.pickAniLibTitle(fixture("search_empty.json"), 0, "Fixture"))
        assertNull(AnimeStreamResolver.pickAniLibTitle(fixture("search_broken.json"), 0, "Fixture"))
        assertNull(AnimeStreamResolver.pickAniLibTitle(fixture("search_changed_format.json"), 10001, "Fixture"))
        assertNull(AnimeStreamResolver.pickAniLibTitle("", 0, "Fixture"))
        assertNull(AnimeStreamResolver.pickAniLibTitle("null", 0, "Fixture"))
    }

    @Test
    fun `episodes fixture sorts deduplicates and fills missing titles`() {
        val episodes = episodesFixture()

        assertEquals((1..7).toList(), episodes.map { it.number })
        assertEquals(
            listOf(
                "Fixture Episode One",
                "Серия 2",
                "Fixture Episode Three",
                "Серия 4",
                "Серия 5",
                "Fixture Episode Six",
                "Fixture Episode Seven"
            ),
            episodes.map { it.title }
        )
        assertEquals(listOf(7001, 7002, 7003, 7004, null, 7006, 7007), episodes.map { it.id })
        assertTrue(episodes.all { it.link == null && it.maxQuality == null })
    }

    @Test
    fun `episode detail fixture exposes labels types and normalized sources`() {
        val detail = JSONObject(fixture("episode_detail_players.json"))
        val players = AnimeStreamResolver.aniLibPlayers(detail)

        assertEquals(6, players.size)
        assertEquals(
            listOf(
                "Fixture Team Alpha",
                "fixture-beta",
                "Fixture Name Only",
                "Fixture Missing Src",
                "Fixture Direct Team",
                "Fixture Unknown Team"
            ),
            players.map { AnimeStreamResolver.aniLibPlayerLabel(it) }
        )
        assertEquals(
            listOf(true, false, true, true, true, true),
            players.map { AnimeStreamResolver.aniLibPlayerIsVoice(it) }
        )
        assertEquals(
            listOf(
                "https://kodikplayer.fixture.invalid/seria/fixture-hash/7001/720p",
                "https://kodikplayer.fixture.invalid/seria/fixture-hash/7001/1080p",
                "https://kodikplayer.com/seria/fixture-hash/7001/480p",
                null,
                "https://cdn.fixture.invalid/hls/fixture/7001/master.m3u8",
                "https://kodikplayer.fixture.invalid/seria/fixture-hash/7001/720p"
            ),
            players.map { AnimeStreamResolver.aniLibPlayerSrc(it) }
        )
    }

    @Test
    fun `team rows from fixtures map teams episodes qualities and adapt to kodik`() {
        val episodes = episodesFixture()
        val detail = JSONObject(fixture("episode_detail_players.json"))
        val rows = AnimeStreamResolver.buildAniLibTeamRows("Fixture Release", episodes, mapOf(1 to detail))

        assertEquals(
            listOf(
                "v0|Fixture Team Alpha",
                "s1|fixture-beta",
                "v2|Fixture Name Only",
                "v3|Fixture Unknown Team"
            ),
            rows.map { it.translationId }
        )
        assertEquals(
            listOf("Fixture Team Alpha", "fixture-beta", "Fixture Name Only", "Fixture Unknown Team"),
            rows.map { it.title }
        )
        assertEquals(listOf("voice", "sub", "voice", "voice"), rows.map { it.type })
        assertEquals(listOf("720p", "1080p", "480p", "720p"), rows.map { it.episodes.first().maxQuality })

        rows.forEach { row ->
            assertEquals(AnimeSourceType.ANILIB, row.source)
            assertEquals(episodes.map { it.number }, row.episodes.map { it.number })
            assertEquals(episodes.map { it.title }, row.episodes.map { it.title })
            assertTrue(row.episodes.all { it.link == null })
            assertTrue(AnimeStreamResolver.isCdnlibsTranslationId(row.translationId))
        }

        val adapted = AnimeStreamResolver.adaptCdnlibsRowsToKodik(rows)
        assertEquals(rows.map { it.translationId }, adapted.map { it.translationId })
        assertTrue(adapted.all { it.source == AnimeSourceType.KODIK })
        assertEquals(rows.first().episodes, adapted.first().episodes)
    }

    @Test
    fun `flat detail without kodik players falls back to single default row`() {
        val episodes = episodesFixture()
        val flat = JSONObject(fixture("episode_detail_flat.json"))
        val players = AnimeStreamResolver.aniLibPlayers(flat)

        assertEquals(2, players.size)
        assertEquals(
            listOf("Fixture Direct One", "Fixture Direct Two"),
            players.map { AnimeStreamResolver.aniLibPlayerLabel(it) }
        )
        assertEquals(
            listOf(true, false),
            players.map { AnimeStreamResolver.aniLibPlayerIsVoice(it) }
        )
        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/hls/fixture/7002/1080.m3u8",
                "https://cdn.fixture.invalid/hls/fixture/7002/720.m3u8"
            ),
            players.map { AnimeStreamResolver.aniLibPlayerSrc(it) }
        )

        val rows = AnimeStreamResolver.buildAniLibTeamRows("Fixture Fallback Release", episodes, mapOf(2 to flat))
        assertEquals(1, rows.size)
        assertEquals("default", rows.single().translationId)
        assertEquals("Fixture Fallback Release", rows.single().title)
        assertEquals("voice", rows.single().type)
        assertEquals(AnimeSourceType.ANILIB, rows.single().source)
        assertEquals(episodes, rows.single().episodes)

        val emptyPlayersFallback =
            AnimeStreamResolver.buildAniLibTeamRows("Fixture Empty Detail", episodes, mapOf(1 to JSONObject("{}")))
        assertEquals("default", emptyPlayersFallback.single().translationId)
        assertEquals("Fixture Empty Detail", emptyPlayersFallback.single().title)
        assertTrue(AnimeStreamResolver.buildAniLibTeamRows("X", emptyList(), mapOf(1 to flat)).isEmpty())
        assertTrue(AnimeStreamResolver.buildAniLibTeamRows("X", episodes, emptyMap()).isEmpty())

        assertEquals(
            "Фикстура Релиз",
            AnimeStreamResolver.getAniLibTitle(
                JSONObject("""{"ruTitle":"Фикстура Релиз","name":"Fixture Release"}""")
            )
        )
        assertEquals(
            "Fixture Release",
            AnimeStreamResolver.getAniLibTitle(JSONObject("""{"ruTitle":"","name":"Fixture Release"}"""))
        )
        assertEquals("AnimeLib", AnimeStreamResolver.getAniLibTitle(JSONObject("{}")))
    }

    @Test
    fun `legacy detail fixture parses teams subtitles and quality ladder`() {
        val text = fixture("legacy_episode_detail.json")
        val data = AnimeStreamResolver.legacyDataObject(text)
        assertNotNull(data)

        val playlist = AnimeStreamResolver.legacyArray(data, "playlist", "videos", "players")
        assertNotNull(playlist)
        val entries = List(playlist!!.length()) { playlist.getJSONObject(it) }

        assertEquals(
            listOf(
                "Fixture Legacy Studio",
                "Fixture Legacy Team Title",
                "Fixture Team Name",
                "Fixture Bare Name",
                "Озвучка AnimeLib"
            ),
            entries.map { AnimeStreamResolver.legacyEntryLabel(it) }
        )
        assertEquals(
            listOf(false, true, false, false, false),
            entries.map { AnimeStreamResolver.legacyEntryIsSub(it) }
        )
        assertEquals(
            linkedMapOf(
                "480p" to "https://cdn.fixture.invalid/hls/fixture/sd.m3u8",
                "720p" to "https://cdn.fixture.invalid/hls/fixture/hd.m3u8",
                "1080p" to "https://cdn.fixture.invalid/hls/fixture/fhd.m3u8",
                "2160p" to "https://cdn.fixture.invalid/hls/fixture/4k.m3u8"
            ),
            AnimeStreamResolver.legacyEntryQualities(entries[0])
        )
        assertEquals(
            linkedMapOf(
                "720p" to "https://cdn.fixture.invalid/hls/fixture/sub-720.m3u8",
                "1440p" to "https://cdn.fixture.invalid/hls/fixture/sub-1440.m3u8"
            ),
            AnimeStreamResolver.legacyEntryQualities(entries[1])
        )
        assertEquals(
            linkedMapOf("480p" to "https://cdn.fixture.invalid/hls/fixture/fallback-480.mp4"),
            AnimeStreamResolver.legacyEntryQualities(entries[2])
        )
        assertEquals(
            linkedMapOf(
                "2160p" to "https://cdn.fixture.invalid/hls/fixture/uhd.m3u8",
                "1080p" to "https://cdn.fixture.invalid/hls/fixture/1080.m3u8"
            ),
            AnimeStreamResolver.legacyEntryQualities(entries[3])
        )
        assertTrue(AnimeStreamResolver.legacyEntryQualities(entries[4]).isEmpty())

        assertEquals("2160p", AnimeStreamResolver.legacyQualityFromKey("4K"))
        assertEquals("2160p", AnimeStreamResolver.legacyQualityFromKey("uhd"))
        assertEquals("1440p", AnimeStreamResolver.legacyQualityFromKey("2k"))
        assertEquals("1080p", AnimeStreamResolver.legacyQualityFromKey("full_hd"))
        assertEquals("720p", AnimeStreamResolver.legacyQualityFromKey("HD"))
        assertEquals("480p", AnimeStreamResolver.legacyQualityFromKey("SD"))
        assertNull(AnimeStreamResolver.legacyQualityFromKey("unknown"))

        assertNull(AnimeStreamResolver.legacyDataObject(""))
        assertNull(AnimeStreamResolver.legacyDataObject("null"))
        assertNull(AnimeStreamResolver.legacyDataObject("not json"))
        assertNull(AnimeStreamResolver.legacyArray(null, "playlist"))
        val directRoot = AnimeStreamResolver.legacyDataObject("""{"playlist":[]}""")
        assertNotNull(directRoot)
        assertNull(AnimeStreamResolver.legacyArray(directRoot, "playlist"))
    }

    @Test
    fun `broken changed and empty bodies yield empty episodes and players`() {
        assertTrue(AnimeStreamResolver.parseAniLibEpisodesBody(fixture("search_broken.json")).isEmpty())
        assertTrue(AnimeStreamResolver.parseAniLibEpisodesBody(fixture("search_changed_format.json")).isEmpty())
        assertTrue(AnimeStreamResolver.parseAniLibEpisodesBody(fixture("search_empty.json")).isEmpty())
        assertTrue(AnimeStreamResolver.parseAniLibEpisodesBody("").isEmpty())
        assertTrue(AnimeStreamResolver.parseAniLibEpisodesBody(null).isEmpty())
        assertTrue(AnimeStreamResolver.parseAniLibEpisodesBody("{}").isEmpty())

        assertTrue(AnimeStreamResolver.aniLibPlayers(JSONObject("{}")).isEmpty())
        assertTrue(AnimeStreamResolver.aniLibPlayers(JSONObject("""{"data":{}}""")).isEmpty())
    }

    @Test
    fun `pickAniLibTitle refuses another known shikimori id and subtitle base fallback`() {
        val expected = "Драконий жемчуг: Супер — Бирус"
        val oldDbSuper = JSONObject()
            .put("id", 10443)
            .put("name", "Драконий жемчуг: Супер")
            .put("rus_name", "Драконий жемчуг: Супер")
            .put("eng_name", "Dragon Ball Super")
            .put("shikimori_href", "https://shikimori.one/animes/30694")
        val newBeerus = JSONObject()
            .put("id", 26806)
            .put("name", "Dragon Ball Super: Beerus")
            .put("rus_name", "Драконий жемчуг Супер: Бирус")
            .put("eng_name", "Dragon Ball Super: Beerus")
            .put("shikimori_href", "https://shikimori.one/animes/63367")

        val oldOnly = JSONObject().put("data", org.json.JSONArray().put(oldDbSuper)).toString()
        // The Russian query returns the old series; its known shikimori id must not be fuzzy-matched.
        assertNull(AnimeStreamResolver.pickAniLibTitle(oldOnly, 63367, expected))

        val both = JSONObject().put("data", org.json.JSONArray().put(oldDbSuper).put(newBeerus)).toString()
        assertEquals(26806, AnimeStreamResolver.pickAniLibTitle(both, 63367, expected)?.optInt("id"))
        // Exact shikimori id still wins even when the expected title is the base series.
        assertEquals(26806, AnimeStreamResolver.pickAniLibTitle(both, 63367, "Драконий жемчуг: Супер")?.optInt("id"))

        // Older payloads without shikimori_href: a base title must not masquerade as a subtitle entry.
        val oldWithoutId = JSONObject(oldDbSuper.toString()).put("shikimori_href", "")
        val legacyOldOnly = JSONObject().put("data", org.json.JSONArray().put(oldWithoutId)).toString()
        assertNull(AnimeStreamResolver.pickAniLibTitle(legacyOldOnly, 63367, expected))

        // A direct id-less exact title is still accepted (legacy compatibility).
        val legacyNew = JSONObject(newBeerus.toString()).put("shikimori_href", "")
        val legacyNewOnly = JSONObject().put("data", org.json.JSONArray().put(legacyNew)).toString()
        assertEquals(26806, AnimeStreamResolver.pickAniLibTitle(legacyNewOnly, 0, expected)?.optInt("id"))
    }

    @Test
    fun `anilib search queries try full title and English alias before derived base prefix`() {
        val title = "Драконий жемчуг: Супер — Бирус"
        val queries = AnimeStreamResolver.buildAniLibSearchQueries(
            title,
            listOf("Драконий жемчуг: Супер — Бирус", "Dragon Ball Super: Beerus")
        )

        assertEquals(title, queries.first())
        assertTrue("Dragon Ball Super: Beerus" in queries.take(4))
        assertTrue(queries.indexOf("Dragon Ball Super: Beerus") < queries.indexOf("Драконий жемчуг: Супер"))
        assertTrue(queries.any { it == "Бирус" })
        assertFalse(queries.any { it.equals("Драконий жемчуг", ignoreCase = true) })

        val withoutAliases = AnimeStreamResolver.buildAniLibSearchQueries(title)
        assertEquals(title, withoutAliases.first())
        assertTrue(withoutAliases.any { it == "Бирус" })
        assertTrue(
            withoutAliases.indexOf("Драконий жемчуг: Супер") <
                withoutAliases.indexOf("Бирус")
        )
    }

    @Test
    fun `team rows cover only episodes where each team has a kodik player with per-episode quality`() {
        fun episode(number: Int, id: Int) = AnimeEpisode(number = number, title = "Серия $number", id = id)
        fun player(team: String, quality: String) = JSONObject()
            .put("team", JSONObject().put("name", team))
            .put("translation_type", JSONObject().put("id", 2).put("label", "Озвучка"))
            .put("src", "//kodikplayer.fixture.invalid/seria/h/$team/$quality")
        fun detail(vararg players: JSONObject) = JSONObject().put("players", org.json.JSONArray(players.toList()))

        val episodes = listOf(episode(1, 101), episode(2, 102), episode(3, 103))
        val details = mapOf(
            1 to detail(player("Team A", "720p"), player("Team B", "1080p")),
            2 to detail(player("Team A", "480p")),
            3 to detail(player("Team B", "720p"), player("Team C", "1080p"))
        )

        val rows = AnimeStreamResolver.buildAniLibTeamRows("Beerus", episodes, details)
        assertEquals(listOf("Team A", "Team B", "Team C"), rows.map { it.title })

        val rowA = rows.first { it.title == "Team A" }
        assertEquals(listOf(1, 2), rowA.episodes.map { it.number })
        assertEquals(listOf("720p", "480p"), rowA.episodes.map { it.maxQuality })
        assertEquals(listOf("Серия 1", "Серия 2"), rowA.episodes.map { it.title })

        val rowB = rows.first { it.title == "Team B" }
        assertEquals(listOf(1, 3), rowB.episodes.map { it.number })
        assertEquals(listOf("1080p", "720p"), rowB.episodes.map { it.maxQuality })

        val rowC = rows.first { it.title == "Team C" }
        assertEquals(listOf(3), rowC.episodes.map { it.number })
        assertEquals(listOf("1080p"), rowC.episodes.map { it.maxQuality })
    }

    @Test
    fun `team rows merge duplicate team players by highest per-episode quality`() {
        fun player(quality: String) = JSONObject()
            .put("team", JSONObject().put("name", "Team A"))
            .put("translation_type", JSONObject().put("id", 2).put("label", "Озвучка"))
            .put("src", "//kodikplayer.fixture.invalid/seria/h/a/$quality")
        val episodes = listOf(AnimeEpisode(number = 1, title = "Серия 1", id = 101))
        val detail = JSONObject().put("players", org.json.JSONArray(listOf(player("480p"), player("1080p"))))

        val rows = AnimeStreamResolver.buildAniLibTeamRows("Release", episodes, mapOf(1 to detail))
        assertEquals(1, rows.size)
        assertEquals(listOf("1080p"), rows.single().episodes.map { it.maxQuality })
    }

    @Test
    fun `team rows add unresolved episodes as fallback to every found team row`() {
        fun player(src: String) = JSONObject()
            .put("team", JSONObject().put("name", "Team A"))
            .put("translation_type", JSONObject().put("id", 2).put("label", "Озвучка"))
            .put("src", src)
        val episodes = listOf(
            AnimeEpisode(number = 1, title = "Серия 1", id = 101),
            AnimeEpisode(number = 2, title = "Серия 2", id = 102),
            AnimeEpisode(number = 3, title = "Серия 3", id = 103)
        )
        val kodikDetail = JSONObject().put(
            "players",
            org.json.JSONArray(listOf(player("//kodikplayer.fixture.invalid/seria/h/a/720p")))
        )
        val directOnlyDetail = JSONObject().put(
            "players",
            org.json.JSONArray(listOf(player("https://cdn.fixture.invalid/hls/102/master.m3u8")))
        )

        // ep2 has only direct (non-Kodik) players, ep3 detail did not load at all.
        val rows = AnimeStreamResolver.buildAniLibTeamRows(
            "Partial Release",
            episodes,
            mapOf(1 to kodikDetail, 2 to directOnlyDetail)
        )
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals(listOf(1, 2, 3), row.episodes.map { it.number })
        assertEquals("720p", row.episodes[0].maxQuality)
        assertNull(row.episodes[1].maxQuality)
        assertNull(row.episodes[2].maxQuality)
    }

    @Test
    fun `episode detail fetch plan covers normal shows and caps long ones`() {
        val shortShow = (1..100).map { AnimeEpisode(number = it, title = "Серия $it", id = it) }
        assertEquals((1..100).toList(), AnimeStreamResolver.aniLibEpisodesForDetailFetch(shortShow).map { it.number })

        val longShow = (1..300).map { AnimeEpisode(number = it, title = "Серия $it", id = it) }
        val capped = AnimeStreamResolver.aniLibEpisodesForDetailFetch(longShow)
        assertEquals(120, capped.size)
        assertEquals((1..120).toList(), capped.map { it.number })

        val withMissingIds = listOf(
            AnimeEpisode(number = 1, title = "Серия 1", id = null),
            AnimeEpisode(number = 2, title = "Серия 2", id = 202)
        )
        assertEquals(listOf(2), AnimeStreamResolver.aniLibEpisodesForDetailFetch(withMissingIds).map { it.number })
    }
}

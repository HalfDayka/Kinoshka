package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.EpisodeSkips
import hd.kinoshka.app.data.model.SkipRange
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AniLibertyFixtureTest {

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/aniliberty/$name")

    @Test
    fun `release detail parses episodes qualities and skips`() {
        val text = fixture("release_detail.json")
        val release = JSONObject(text)

        val episodes = AnimeStreamResolver.parseAniLibertyEpisodes(release)
        assertEquals(listOf(1, 2, 3), episodes.map { it.number })
        assertEquals("Первый эпизод", episodes[0].title)
        assertEquals(9001, episodes[0].id)
        assertEquals("1080p", episodes[0].maxQuality)
        assertEquals("Second", episodes[1].title)
        assertEquals("720p", episodes[1].maxQuality)
        assertEquals("Серия 3", episodes[2].title)
        assertNull(episodes[2].maxQuality)

        val rawEpisodes = release.getJSONArray("episodes")
        assertEquals(
            mapOf(
                "1080p" to "https://cdn.fixture.invalid/hls/7001/1080.m3u8",
                "720p" to "https://cdn.fixture.invalid/hls/7001/720.m3u8",
                "480p" to "https://cdn.fixture.invalid/hls/7001/480.m3u8"
            ),
            AnimeStreamResolver.extractAniLibertyQualities(rawEpisodes.getJSONObject(0))
        )
        assertEquals(
            mapOf("720p" to "https://cdn.fixture.invalid/hls/7002/720.m3u8"),
            AnimeStreamResolver.extractAniLibertyQualities(rawEpisodes.getJSONObject(1))
        )
        assertTrue(
            AnimeStreamResolver.extractAniLibertyQualities(rawEpisodes.getJSONObject(2)).isEmpty()
        )

        val skips = AnimeStreamResolver.parseAniLibertySkips(release)
        assertEquals(setOf(1, 2), skips.keys)
        assertEquals(
            EpisodeSkips(
                opening = SkipRange(90, 180),
                ending = SkipRange(1320, 1410),
                sourceDurationSec = 1450
            ),
            skips[1]
        )
        assertEquals(
            EpisodeSkips(
                opening = SkipRange(30, 120),
                ending = null,
                sourceDurationSec = 1400
            ),
            skips[2]
        )

        val parsed = AnimeStreamResolver.parseAniLibertyRelease(
            text,
            "fixture-release",
            "Fixture Release"
        )
        assertNotNull(parsed)
        assertEquals("fixture-release", parsed?.optString("alias"))
    }

    @Test
    fun `release list matches alias title and refuses unrelated fallback`() {
        val text = fixture("release_alias_list.json")

        val byAlias = AnimeStreamResolver.parseAniLibertyRelease(
            text,
            "fixture-release",
            "Wrong Title"
        )
        assertNotNull(byAlias)
        assertEquals("fixture-release", byAlias?.optString("alias"))

        val byTitle = AnimeStreamResolver.parseAniLibertyRelease(
            text,
            "missing-alias",
            "Fixture Release"
        )
        assertNotNull(byTitle)
        assertEquals("fixture-release", byTitle?.optString("alias"))

        val byEnglish = AnimeStreamResolver.parseAniLibertyRelease(
            text,
            null,
            "Fixture Alt English"
        )
        assertNotNull(byEnglish)
        assertEquals("fixture-alt", byEnglish?.optString("alias"))

        assertNull(
            AnimeStreamResolver.parseAniLibertyRelease(
                text,
                "missing-alias",
                "Completely Unknown"
            )
        )

        val fallbackFirst = AnimeStreamResolver.parseAniLibertyRelease(text, null, null)
        assertNotNull(fallbackFirst)
        assertEquals("fixture-other", fallbackFirst?.optString("alias"))
        assertTrue(AnimeStreamResolver.parseAniLibertyEpisodes(fallbackFirst!!).isEmpty())

        val episodes = AnimeStreamResolver.parseAniLibertyEpisodes(byAlias!!)
        assertEquals(1, episodes.size)
        assertEquals("Only Episode", episodes.single().title)
        assertEquals("720p", episodes.single().maxQuality)
    }

    @Test
    fun `nested release wrapper is tolerated`() {
        val text = fixture("release_nested.json")

        val release = AnimeStreamResolver.parseAniLibertyRelease(
            text,
            "fixture-nested",
            "Nested Fixture"
        )
        assertNotNull(release)
        assertEquals("fixture-nested", release?.optString("alias"))

        val episodes = AnimeStreamResolver.parseAniLibertyEpisodes(release!!)
        assertEquals(1, episodes.size)
        assertEquals("Nested One", episodes.single().title)
        assertEquals("1080p", episodes.single().maxQuality)
    }

    @Test
    fun `missing optional fields and invalid skips are handled`() {
        val release = JSONObject(fixture("release_missing_optional.json"))

        val episodes = AnimeStreamResolver.parseAniLibertyEpisodes(release)
        assertEquals(listOf(1, 2, 3, 4, 5), episodes.map { it.number })
        assertEquals(
            listOf("Bare One", "Серия 2", "Id Fallback", "Bad Skips", "Null Skips"),
            episodes.map { it.title }
        )
        assertNull(episodes[0].id)
        assertNull(episodes[0].maxQuality)
        assertEquals(12002, episodes[1].id)
        assertEquals(3, episodes[2].id)
        assertNull(episodes[2].maxQuality)

        val rawEpisodes = release.getJSONArray("episodes")
        assertEquals(
            mapOf("480p" to "https://cdn.fixture.invalid/hls/3/480.m3u8"),
            AnimeStreamResolver.extractAniLibertyQualities(rawEpisodes.getJSONObject(10))
        )

        assertTrue(AnimeStreamResolver.parseAniLibertySkips(release).isEmpty())
    }

    @Test
    fun `null episodes return empty lists and direct release parse`() {
        val text = fixture("release_no_episodes.json")
        val release = JSONObject(text)

        assertTrue(AnimeStreamResolver.parseAniLibertyEpisodes(release).isEmpty())
        assertTrue(AnimeStreamResolver.parseAniLibertySkips(release).isEmpty())

        val parsed = AnimeStreamResolver.parseAniLibertyRelease(
            text,
            "fixture-null-episodes",
            null
        )
        assertNotNull(parsed)
        assertEquals("fixture-null-episodes", parsed?.optString("alias"))

        assertTrue(AnimeStreamResolver.parseAniLibertyEpisodes(JSONObject("{}")).isEmpty())
        assertTrue(AnimeStreamResolver.parseAniLibertySkips(JSONObject("{}")).isEmpty())
    }

    @Test
    fun `large series episode list is sorted deduplicated and parsed`() {
        val release = JSONObject(fixture("release_many_episodes.json"))

        val episodes = AnimeStreamResolver.parseAniLibertyEpisodes(release)
        assertEquals(30, episodes.size)
        assertEquals((1..30).toList(), episodes.map { it.number })
        assertEquals("Серия 1", episodes[0].title)
        assertEquals("720p", episodes[0].maxQuality)
        assertEquals("Episode 2", episodes[1].title)
        assertNull(episodes[1].maxQuality)
        assertEquals("Серия 3", episodes[2].title)
        assertEquals("1080p", episodes[2].maxQuality)

        val seventh = episodes[6]
        assertEquals(7, seventh.number)
        assertEquals("Серия 7", seventh.title)
        assertEquals("720p", seventh.maxQuality)
        assertEquals(14007, seventh.id)

        val skips = AnimeStreamResolver.parseAniLibertySkips(release)
        assertEquals(setOf(5, 10, 15, 20, 25, 30), skips.keys)
        assertEquals(SkipRange(10, 40), skips[30]?.opening)
    }

    @Test
    fun `empty and broken release responses return null`() {
        val empty = fixture("release_empty.json")
        assertNull(AnimeStreamResolver.parseAniLibertyRelease(empty, "missing", "Missing"))
        assertNull(AnimeStreamResolver.parseAniLibertyRelease(empty, null, null))

        val broken = fixture("release_broken.json")
        assertNull(AnimeStreamResolver.parseAniLibertyRelease(broken, "broken-fixture", "Broken"))
        assertNull(AnimeStreamResolver.parseAniLibertyRelease(broken, null, null))
    }
}

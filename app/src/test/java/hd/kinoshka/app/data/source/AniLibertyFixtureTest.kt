package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.EpisodeSkips
import hd.kinoshka.app.data.model.SkipRange
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun `release matching rejects another shikimori id even on title containment`() {
        val list = JSONArray()
            .put(
                JSONObject()
                    .put("id", 413)
                    .put("alias", "naruto-shippuuden")
                    .put("type", JSONObject().put("value", "TV"))
                    .put(
                        "name",
                        JSONObject()
                            .put("main", "Наруто Ураганные хроники")
                            .put("english", "Naruto: Shippuuden")
                    )
                    .put("shikimori", JSONObject().put("id", 1735))
                    .put("episodes", JSONArray())
            )
            .put(
                JSONObject()
                    .put("id", 8443)
                    .put("alias", "cowboy-bebop")
                    .put("type", JSONObject().put("value", "TV"))
                    .put(
                        "name",
                        JSONObject()
                            .put("main", "Ковбой Бибоп")
                            .put("english", "Cowboy Bebop")
                    )
                    .put("shikimori", JSONObject().put("id", 1))
                    .put("episodes", JSONArray())
            )
        val text = list.toString()

        // "Наруто" (20) must not fall back to the sequel release (1735) by title substring.
        assertNull(AnimeStreamResolver.parseAniLibertyRelease(text, "наруто", "Наруто", 20))
        // Exact shikimori id wins regardless of query/title.
        assertEquals(
            "naruto-shippuuden",
            AnimeStreamResolver.parseAniLibertyRelease(text, null, "Наруто", 1735)?.optString("alias")
        )
        assertEquals(
            "cowboy-bebop",
            AnimeStreamResolver.parseAniLibertyRelease(text, "cowboy-bebop", "Ковбой Бибоп", 1)?.optString("alias")
        )

        // Releases without a shikimori block still match by title (older payload tolerance).
        val legacy = JSONArray().put(
            JSONObject()
                .put("id", 7)
                .put("alias", "legacy-release")
                .put("name", JSONObject().put("main", "Старый релиз"))
                .put("episodes", JSONArray())
        )
        assertEquals(
            "legacy-release",
            AnimeStreamResolver.parseAniLibertyRelease(legacy.toString(), null, "Старый релиз", 99)
                ?.optString("alias")
        )
    }

    @Test
    fun `host response usability accepts empty catalog and rejects non api bodies`() {
        assertTrue(AnimeStreamResolver.isAniLibertyResponseUsable("[]"))
        assertTrue(AnimeStreamResolver.isAniLibertyResponseUsable("""{"data":[],"meta":{}}"""))
        assertTrue(AnimeStreamResolver.isAniLibertyResponseUsable("""{"data":{"id":1,"episodes":[]}}"""))
        assertFalse(AnimeStreamResolver.isAniLibertyResponseUsable(null))
        assertFalse(AnimeStreamResolver.isAniLibertyResponseUsable(""))
        assertFalse(AnimeStreamResolver.isAniLibertyResponseUsable("null"))
        assertFalse(AnimeStreamResolver.isAniLibertyResponseUsable("{}"))
        assertFalse(AnimeStreamResolver.isAniLibertyResponseUsable("<html>blocked</html>"))
    }

    @Test
    fun `beerus sequel matching rejects old base id and subtitle containment across ids`() {
        val oldDbSuper = JSONObject()
            .put("id", 10443)
            .put("alias", "dragon-ball-super")
            .put("type", JSONObject().put("value", "TV"))
            .put("name", JSONObject().put("main", "Драконий жемчуг: Супер").put("english", "Dragon Ball Super"))
            .put("shikimori", JSONObject().put("id", 30694))
            .put("episodes", JSONArray())
        val newBeerus = JSONObject()
            .put("id", 26806)
            .put("alias", "dragon-ball-super-beerus")
            .put("type", JSONObject().put("value", "TV"))
            .put("name", JSONObject().put("main", "Драконий жемчуг Супер: Бирус").put("english", "Dragon Ball Super: Beerus"))
            .put("shikimori", JSONObject().put("id", 63367))
            .put("episodes", JSONArray())
        val expected = "Драконий жемчуг: Супер — Бирус"

        val oldOnly = JSONArray().put(oldDbSuper).toString()
        assertNull(AnimeStreamResolver.parseAniLibertyRelease(oldOnly, "драконий-жемчуг-супер", expected, 63367))

        val both = JSONArray().put(oldDbSuper).put(newBeerus).toString()
        assertEquals(
            "dragon-ball-super-beerus",
            AnimeStreamResolver.parseAniLibertyRelease(both, null, expected, 63367)?.optString("alias")
        )

        // Legacy release without shikimori block must not match a longer subtitle title.
        val legacyOld = JSONObject(oldDbSuper.toString()).apply { remove("shikimori") }
        val legacyOnly = JSONArray().put(legacyOld).toString()
        assertNull(AnimeStreamResolver.parseAniLibertyRelease(legacyOnly, null, expected, 63367))
    }

    @Test
    fun `search aliases include latin alias before russian derived prefixes`() {
        val aliases = AnimeStreamResolver.buildAniLibertySearchAliases(
            "Драконий жемчуг: Супер — Бирус",
            listOf("Драконий жемчуг: Супер — Бирус", "Dragon Ball Super: Beerus")
        )
        val englishIndex = aliases.indexOf("Dragon Ball Super: Beerus")
        assertTrue(englishIndex >= 0)
        assertTrue(aliases.indexOf("dragon-ball-super-beerus") in 0 until englishIndex)
        val oldPrefixIndex = aliases.indexOf("Драконий жемчуг: Супер")
        assertTrue(oldPrefixIndex < 0 || englishIndex < oldPrefixIndex)
        assertTrue(aliases.any { it.equals("Бирус", ignoreCase = true) })
    }
}

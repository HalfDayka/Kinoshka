package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.DdbbEpisodeTrack
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Offline regression tests for the VideoHUB (cdnvideohub) Kotlin parsers, driven by
 * synthetic fixtures in `test-fixtures/sources/videohub/`.
 */
class VideoHubFixtureTest {

    private var savedProvider: VideoHubNative.Provider? = null
    private val expectedHeaders = mapOf(
        "User-Agent" to
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Mobile Safari/537.36"
    )

    @Before
    fun isolateKotlinParser() {
        savedProvider = VideoHubNative.provider
        VideoHubNative.provider = null
    }

    @After
    fun restoreNativeProvider() {
        VideoHubNative.provider = savedProvider
    }

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/videohub/$name")

    @Test
    fun `series playlist fixture parses voices tracks headers and lazy links`() {
        val parse = VideoHubApi.parsePlaylist(fixture("playlist_series_multi.json"), isSeries = true)
        assertNotNull(parse)
        parse!!

        assertEquals("VideoHub", parse.sourceName)
        assertEquals("videohub://vh-s1e1-ru", parse.url)
        assertEquals(expectedHeaders, parse.headers)
        assertEquals(expectedHeaders, VideoHubApi.headers())
        assertEquals(setOf("User-Agent"), parse.headers.keys)
        assertEquals(mapOf("Auto" to "videohub://vh-s1e1-ru"), parse.qualities)
        assertTrue(parse.ladders.isEmpty())

        assertEquals(
            listOf(
                "AniDUB • Многоголосый" to "videohub://vh-s1e1-ru",
                "Оригинал" to "videohub://vh-s1e1-orig",
                "Original" to "videohub://vh-s2e1-orig",
            ),
            parse.voiceRows,
        )
        assertEquals(
            listOf(
                DdbbEpisodeTrack(
                    dubId = "videohub|AniDUB|Многоголосый",
                    dubTitle = "AniDUB • Многоголосый",
                    seasonNumber = 1,
                    episodeNumber = 1,
                    title = null,
                    playerUrl = "videohub://vh-s1e1-ru",
                ),
                DdbbEpisodeTrack(
                    dubId = "videohub||не требуется",
                    dubTitle = "Оригинал",
                    seasonNumber = 1,
                    episodeNumber = 1,
                    title = null,
                    playerUrl = "videohub://vh-s1e1-orig",
                ),
                DdbbEpisodeTrack(
                    dubId = "videohub|AniDUB|Многоголосый",
                    dubTitle = "AniDUB • Многоголосый",
                    seasonNumber = 1,
                    episodeNumber = 2,
                    title = null,
                    playerUrl = "videohub://vh-s1e2-ru",
                ),
                DdbbEpisodeTrack(
                    dubId = "videohub|Original|unknown",
                    dubTitle = "Original",
                    seasonNumber = 2,
                    episodeNumber = 1,
                    title = null,
                    playerUrl = "videohub://vh-s2e1-orig",
                ),
                DdbbEpisodeTrack(
                    dubId = "videohub|AniDUB|Многоголосый",
                    dubTitle = "AniDUB • Многоголосый",
                    seasonNumber = 2,
                    episodeNumber = 2,
                    title = null,
                    playerUrl = "videohub://vh-s2e2-dup",
                ),
            ),
            parse.tracks,
        )
        assertEquals(
            setOf(
                "videohub://vh-s1e1-ru",
                "videohub://vh-s1e1-orig",
                "videohub://vh-s1e2-ru",
                "videohub://vh-s2e1-orig",
                "videohub://vh-s2e2-dup",
            ),
            parse.headersByUrl.keys,
        )
        assertTrue(parse.headersByUrl.values.all { it == expectedHeaders })

        assertEquals("vh-s1e1-ru", VideoHubApi.lazyId(parse.url))
        for (track in parse.tracks) {
            assertTrue("Ожидалась lazy-ссылка: ${track.playerUrl}", VideoHubApi.isLazyLink(track.playerUrl))
            assertEquals(
                track.playerUrl.removePrefix("videohub://"),
                VideoHubApi.lazyId(track.playerUrl),
            )
        }
    }

    @Test
    fun `series duplicates fixture dedupes voices while keeping tracks and skipping invalid items`() {
        val parse = VideoHubApi.parsePlaylist(
            fixture("playlist_series_duplicates.json"),
            isSeries = true,
        )
        assertNotNull(parse)
        parse!!

        assertEquals(listOf("Same" to "videohub://dup-1"), parse.voiceRows)
        assertEquals(3, parse.tracks.size)
        assertEquals(
            listOf(1 to 1, 1 to 1, 1 to 2),
            parse.tracks.map { it.seasonNumber to it.episodeNumber },
        )
        assertEquals(
            listOf("dup-1", "dup-1", "dup-2"),
            parse.tracks.map { it.playerUrl.removePrefix("videohub://") },
        )
        assertEquals(
            listOf("videohub|Same|Same", "videohub|Same|Same", "videohub|Same|Same"),
            parse.tracks.map { it.dubId },
        )
        assertEquals("videohub://dup-1", parse.url)
        assertEquals(setOf("videohub://dup-1", "videohub://dup-2"), parse.headersByUrl.keys)
        assertTrue(parse.headersByUrl.values.all { it == expectedHeaders })
        assertFalse(parse.voiceRows.any { it.first.contains("Blank") || it.first.contains("Bad") })
    }

    @Test
    fun `movie playlist fixture has no pure parse while video ladder drives movie qualities`() {
        val moviePlaylist = fixture("playlist_movie.json")
        assertTrue(moviePlaylist.contains("movie-v1"))
        assertNull(VideoHubApi.parsePlaylist(moviePlaylist, isSeries = false))
        assertNull(VideoHubApi.parsePlaylist(moviePlaylist, isSeries = true))

        val ladder = VideoHubApi.parseVideo(JSONObject(fixture("video_movie_ladder.json")))
        assertNotNull(ladder)
        ladder!!
        assertEquals(
            listOf("2160p", "1440p", "720p", "480p", "240p", "144p"),
            ladder.keys.toList(),
        )
        assertEquals(
            "https://cdn.fixture.invalid/videohub/movie/2160.mp4",
            ladder["2160p"],
        )
        assertEquals(
            "https://cdn.fixture.invalid/videohub/movie/1440-first.mp4",
            ladder["1440p"],
        )
        assertEquals(
            "HTTPS://cdn.fixture.invalid/videohub/movie/720.mp4",
            ladder["720p"],
        )
        assertEquals(
            "https://cdn.fixture.invalid/videohub/movie/480.mp4",
            ladder["480p"],
        )
        assertEquals(
            "https://cdn.fixture.invalid/videohub/movie/240.mp4",
            ladder["240p"],
        )
        assertEquals(
            "https://cdn.fixture.invalid/videohub/movie/144.mp4",
            ladder["144p"],
        )
        assertEquals("2160p", VideoHubNative.bestQualityKey(ladder))
    }

    @Test
    fun `missing fields fixture keeps only valid https rungs`() {
        val root = JSONObject(fixture("video_missing_fields.json"))
        val ladder = VideoHubApi.parseVideo(root)
        assertNotNull(ladder)
        assertEquals(listOf("1440p", "144p"), ladder!!.keys.toList())
        assertEquals(
            "https://cdn.fixture.invalid/videohub/partial/1440.mp4",
            ladder["1440p"],
        )
        assertEquals(
            "https://cdn.fixture.invalid/videohub/partial/144.mp4",
            ladder["144p"],
        )

        root.remove("sources")
        assertNull(VideoHubApi.parseVideo(root))
        assertNull(VideoHubApi.parseVideo(JSONObject("""{"sources": null}""")))
        assertNull(VideoHubApi.parseVideo(JSONObject("""{"sources": {}}""")))
    }

    @Test
    fun `changed format fixture returns null without throwing`() {
        val changed = JSONObject(fixture("video_changed_format.json"))
        assertTrue(changed.get("sources") is JSONArray)
        assertNull(VideoHubApi.parseVideo(changed))

        val changedPlaylist =
            """{"isSerial": true, "items": {"vkId": "x", "season": 1, "episode": 1}}"""
        assertNull(VideoHubApi.parsePlaylist(changedPlaylist, isSeries = true))
    }

    @Test
    fun `empty and broken fixtures return null without throwing`() {
        val broken = fixture("playlist_broken.json")
        assertTrue(broken.isNotBlank())
        assertNull(VideoHubApi.parsePlaylist(broken, isSeries = true))
        assertNull(VideoHubApi.parsePlaylist(broken, isSeries = false))
        assertNull(VideoHubApi.parsePlaylist(fixture("playlist_empty.json"), isSeries = true))
        assertNull(VideoHubApi.parsePlaylist("", isSeries = true))
        assertNull(VideoHubApi.parsePlaylist("[]", isSeries = true))
        assertNull(VideoHubApi.parsePlaylist("""{"isSerial": true}""", isSeries = true))
    }

    @Test
    fun `lazy link helpers accept case-insensitive scheme and trim ids`() {
        for (url in listOf("videohub://v1", "VIDEOHUB://v1", "VideoHub://v1")) {
            assertTrue(VideoHubApi.isLazyLink(url))
        }
        assertFalse(VideoHubApi.isLazyLink("https://cdn.fixture.invalid/v1.mp4"))
        assertFalse(VideoHubApi.isLazyLink("videohub:v1"))
        assertFalse(VideoHubApi.isLazyLink(" videohub://v1"))
        assertFalse(VideoHubApi.isLazyLink(""))

        assertEquals("abc", VideoHubApi.lazyId("VIDEOHUB://  abc "))
        assertNull(VideoHubApi.lazyId("videohub://"))
        assertNull(VideoHubApi.lazyId("videohub://   "))
        assertNull(VideoHubApi.lazyId("https://cdn.fixture.invalid/v1.mp4"))
    }
}

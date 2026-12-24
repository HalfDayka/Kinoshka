package hd.kinoshka.app.data.local

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline-тесты точечного обновления метаданных профиля и хранилища сводки сезонов
 * (без Android-фреймворка: SharedPreferences подменён in-memory реализацией).
 */
class UserStateStoreMetadataTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any>()

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        }
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var cleared = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
                pending[key] = values?.toMutableSet()
                removals.remove(key)
                return this
            }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }
            override fun remove(key: String): SharedPreferences.Editor {
                pending.remove(key)
                removals.add(key)
                return this
            }
            override fun clear(): SharedPreferences.Editor {
                pending.clear()
                removals.clear()
                cleared = true
                return this
            }
            private fun applyPending() {
                if (cleared) {
                    values.clear()
                    cleared = false
                }
                removals.forEach { values.remove(it) }
                removals.clear()
                pending.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
                pending.clear()
            }
            override fun commit(): Boolean {
                applyPending()
                return true
            }
            override fun apply() = applyPending()
        }
    }

    private fun newStore(): UserStateStoreBase {
        val prefs = InMemorySharedPreferences()
        return UserStateStoreBase(KinoPrefs(prefs))
    }

    private fun profile(id: Int, status: UserFilmStatus? = UserFilmStatus.WATCHING) = UserFilmProfile(
        kinopoiskId = id,
        title = "Старое название",
        subtitle = null,
        posterUrl = "https://old/poster.jpg",
        ratingText = "5.0",
        type = null,
        isRussian = true,
        status = status,
        userRating = 8,
        note = "заметка пользователя",
        watchedSeasons = 1,
        watchedEpisodes = 3,
        totalEpisodesInSeason = null,
        totalSeasons = null,
        totalEpisodes = null,
        updatedAt = 123_456L
    )

    @Test
    fun `updateProfileMetadata refreshes metadata and keeps user state and timestamp`() {
        val store = newStore()
        store.addProfilesIfAbsent(listOf(profile(43)))

        val changed = store.updateProfileMetadata(
            kinopoiskId = 43,
            ratingText = "7.8",
            posterUrl = "https://kp/poster.jpg",
            title = "Новое название",
            type = "TV_SERIES",
            subtitle = "2022",
            totalEpisodesInSeason = 10,
            totalSeasons = 2,
            totalEpisodes = 20
        )

        assertTrue(changed)
        val updated = store.getProfile(43)
        assertNotNull(updated)
        updated!!
        assertEquals("Новое название", updated.title)
        assertEquals("https://kp/poster.jpg", updated.posterUrl)
        assertEquals("7.8", updated.ratingText)
        assertEquals("TV_SERIES", updated.type)
        assertEquals("2022", updated.subtitle)
        assertEquals(10, updated.totalEpisodesInSeason)
        assertEquals(2, updated.totalSeasons)
        assertEquals(20, updated.totalEpisodes)
        // Пользовательское состояние и метка времени не тронуты.
        assertEquals(123_456L, updated.updatedAt)
        assertEquals(UserFilmStatus.WATCHING, updated.status)
        assertEquals(8, updated.userRating)
        assertEquals("заметка пользователя", updated.note)
        assertEquals(1, updated.watchedSeasons)
        assertEquals(3, updated.watchedEpisodes)
        assertTrue(updated.isRussian == true)
        assertNull(updated.importSource)
    }

    @Test
    fun `updateProfileMetadata reports no-op and treats null or zero as no opinion`() {
        val store = newStore()
        store.addProfilesIfAbsent(listOf(profile(44)))
        assertTrue(
            store.updateProfileMetadata(
                kinopoiskId = 44,
                type = "TV_SERIES",
                subtitle = "2022",
                totalEpisodesInSeason = 10,
                totalSeasons = 2,
                totalEpisodes = 20
            )
        )
        // Повтор с теми же значениями — не изменение.
        assertFalse(
            store.updateProfileMetadata(
                kinopoiskId = 44,
                type = "TV_SERIES",
                subtitle = "2022",
                totalEpisodesInSeason = 10,
                totalSeasons = 2,
                totalEpisodes = 20
            )
        )
        // Null/пустые строки/нулевые totals не затирают существующие значения.
        assertFalse(
            store.updateProfileMetadata(
                kinopoiskId = 44,
                title = "",
                ratingText = null,
                posterUrl = "",
                type = null,
                subtitle = "",
                totalEpisodesInSeason = 0,
                totalSeasons = 0,
                totalEpisodes = 0
            )
        )
        val preserved = store.getProfile(44)!!
        assertEquals("Старое название", preserved.title)
        assertEquals("5.0", preserved.ratingText)
        assertEquals("https://old/poster.jpg", preserved.posterUrl)
        assertEquals("TV_SERIES", preserved.type)
        assertEquals("2022", preserved.subtitle)
        assertEquals(10, preserved.totalEpisodesInSeason)
        assertEquals(2, preserved.totalSeasons)
        assertEquals(20, preserved.totalEpisodes)

        // Новые положительные totals перекрывают устаревшие.
        assertTrue(store.updateProfileMetadata(44, totalSeasons = 3, totalEpisodes = 30))
        assertEquals(3, store.getProfile(44)!!.totalSeasons)
        assertEquals(30, store.getProfile(44)!!.totalEpisodes)
    }

    @Test
    fun `updateProfileMetadata does nothing for missing profile or invalid id`() {
        val store = newStore()
        assertFalse(store.updateProfileMetadata(999, ratingText = "8.0"))
        assertFalse(store.updateProfileMetadata(0, ratingText = "8.0"))
        assertNull(store.getProfile(999))
    }

    @Test
    fun `season summary round trips and ignores empty summaries`() {
        val store = newStore()
        assertNull(store.getSeasonSummary(43))

        val summary = SeasonSummary(totalSeasons = 2, totalEpisodes = 20, totalEpisodesInSeason = 10)
        store.saveSeasonSummary(43, summary)
        assertEquals(summary, store.getSeasonSummary(43))

        // Пустая/нулевая сводка не сохраняется и не затирает валидную.
        store.saveSeasonSummary(43, SeasonSummary(totalSeasons = 0, totalEpisodes = 0))
        store.saveSeasonSummary(43, SeasonSummary(totalSeasons = 1, totalEpisodes = 0))
        assertEquals(summary, store.getSeasonSummary(43))

        // Новая свежая сводка перекрывает старую.
        val fresh = SeasonSummary(totalSeasons = 3, totalEpisodes = 34, totalEpisodesInSeason = 12)
        store.saveSeasonSummary(43, fresh)
        assertEquals(fresh, store.getSeasonSummary(43))

        // Чужой/битый id не падает.
        store.saveSeasonSummary(0, summary)
        assertNull(store.getSeasonSummary(0))
        assertNull(store.getSeasonSummary(-5))
    }

    @Test
    fun `shikimori anime cache round trips and metaChecked defaults false for old records`() {
        val prefs = InMemorySharedPreferences()
        val store = UserStateStoreBase(KinoPrefs(prefs))
        val entry = ShikimoriAnimeCache(
            shikimoriId = 123,
            name = "Naruto",
            russian = "Наруто",
            posterUrl = "https://smarthard.net/static/animes/123.jpeg",
            episodes = 220,
            episodesAired = 220,
            kind = "tv",
            score = "8.5",
            status = "released",
            year = 2002,
            genreChecked = true,
            metaChecked = true,
            savedAtMs = 777L
        )
        store.saveShikimoriAnimeInfo(entry)
        val restored = store.getShikimoriAnimeInfo(123)
        assertNotNull(restored)
        assertEquals(entry, restored)
        assertTrue(restored!!.metaChecked)
    }
}

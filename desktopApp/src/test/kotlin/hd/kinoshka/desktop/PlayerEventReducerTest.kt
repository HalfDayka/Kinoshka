package hd.kinoshka.desktop

import com.google.gson.JsonNull
import com.google.gson.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerEventReducerTest {

    // --- next episode selection -------------------------------------------------

    @Test
    fun `next episode is selected by current key`() {
        assertEquals(3, PlayerEventReducer.nextEpisodeKey(2, listOf(1, 2, 3, 4)))
    }

    @Test
    fun `last episode has no next`() {
        assertNull(PlayerEventReducer.nextEpisodeKey(4, listOf(1, 2, 3, 4)))
    }

    @Test
    fun `unknown current key has no next`() {
        assertNull(PlayerEventReducer.nextEpisodeKey(99, listOf(1, 2, 3)))
    }

    @Test
    fun `single or empty episode list has no next`() {
        assertNull(PlayerEventReducer.nextEpisodeKey(1, listOf(1)))
        assertNull(PlayerEventReducer.nextEpisodeKey(1, emptyList()))
    }

    // --- end-file reasons -------------------------------------------------------

    @Test
    fun `eof reason mapping`() {
        assertTrue(PlayerEventReducer.isEof(PlayerEventReducer.END_FILE_REASON_EOF))
        assertFalse(PlayerEventReducer.isEof(PlayerEventReducer.END_FILE_REASON_STOP))
        assertFalse(PlayerEventReducer.isEof(PlayerEventReducer.END_FILE_REASON_ERROR))
        assertFalse(PlayerEventReducer.isEof(null))
    }

    @Test
    fun `eof with next episode plays it`() {
        val action = PlayerEventReducer.endFileAction(
            reason = PlayerEventReducer.END_FILE_REASON_EOF,
            errorCode = 0,
            nextEpisodeKey = 7,
        )
        assertEquals(PlayerEventReducer.EndFileAction.PlayNext(7), action)
    }

    @Test
    fun `eof without next episode finishes cleanly`() {
        val action = PlayerEventReducer.endFileAction(
            reason = PlayerEventReducer.END_FILE_REASON_EOF,
            errorCode = 0,
            nextEpisodeKey = null,
        )
        assertEquals(PlayerEventReducer.EndFileAction.Finished, action)
    }

    @Test
    fun `error reason produces error card`() {
        val action = PlayerEventReducer.endFileAction(
            reason = PlayerEventReducer.END_FILE_REASON_ERROR,
            errorCode = -10,
            nextEpisodeKey = null,
        )
        assertTrue(action is PlayerEventReducer.EndFileAction.ShowError)
        val message = (action as PlayerEventReducer.EndFileAction.ShowError).message
        assertTrue(message.contains("загрузить", ignoreCase = true))
        assertTrue(message.contains("mpv"))
    }

    @Test
    fun `unknown mpv error still has readable message`() {
        val message = PlayerEventReducer.endFileErrorMessage(-999)
        assertTrue(message.contains("Воспроизведение прервано"))
        assertTrue(message.contains("-999"))
    }

    @Test
    fun `stop quit and redirect are not errors`() {
        listOf(
            PlayerEventReducer.END_FILE_REASON_STOP,
            PlayerEventReducer.END_FILE_REASON_QUIT,
            PlayerEventReducer.END_FILE_REASON_REDIRECT,
        ).forEach { reason ->
            assertEquals(
                "reason=$reason must not be an error",
                PlayerEventReducer.EndFileAction.Ignore,
                PlayerEventReducer.endFileAction(reason, 0, nextEpisodeKey = 2),
            )
        }
    }

    @Test
    fun `missing reason is ignored`() {
        assertEquals(
            PlayerEventReducer.EndFileAction.Ignore,
            PlayerEventReducer.endFileAction(null, null, nextEpisodeKey = 2),
        )
    }

    // --- property-change parsing -------------------------------------------------

    @Test
    fun `time-pos is ignored while seeking`() {
        assertFalse(PlayerEventReducer.shouldApplyTimePos(isSeeking = true))
        assertTrue(PlayerEventReducer.shouldApplyTimePos(isSeeking = false))
    }

    @Test
    fun `pause at the end is inferred as eof for keep-open`() {
        assertTrue(PlayerEventReducer.isEofPosition(position = 9.97, duration = 10.0))
        assertTrue(PlayerEventReducer.isEofPosition(position = 9.5, duration = 10.0))
        assertFalse(PlayerEventReducer.isEofPosition(position = 5.0, duration = 10.0))
    }

    @Test
    fun `pause inference needs known duration and started playback`() {
        assertFalse(PlayerEventReducer.isEofPosition(position = 0.0, duration = 0.0))
        assertFalse(PlayerEventReducer.isEofPosition(position = 0.0, duration = 10.0))
        assertFalse(PlayerEventReducer.isEofPosition(position = 0.0, duration = 0.3))
    }

    @Test
    fun `numeric property values are parsed safely`() {
        assertEquals(12.5, PlayerEventReducer.numberOrNull(JsonPrimitive(12.5)))
        assertNull(PlayerEventReducer.numberOrNull(JsonNull.INSTANCE))
        assertNull(PlayerEventReducer.numberOrNull(JsonPrimitive("12.5")))
        assertNull(PlayerEventReducer.numberOrNull(null))
    }

    @Test
    fun `flag property values are parsed safely`() {
        assertEquals(true, PlayerEventReducer.flagOrNull(JsonPrimitive(true)))
        assertEquals(false, PlayerEventReducer.flagOrNull(JsonPrimitive(false)))
        assertEquals(true, PlayerEventReducer.flagOrNull(JsonPrimitive("yes")))
        assertEquals(false, PlayerEventReducer.flagOrNull(JsonPrimitive("no")))
        assertNull(PlayerEventReducer.flagOrNull(JsonNull.INSTANCE))
        assertNull(PlayerEventReducer.flagOrNull(null))
    }
}

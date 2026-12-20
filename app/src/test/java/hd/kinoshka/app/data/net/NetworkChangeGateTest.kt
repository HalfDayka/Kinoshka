package hd.kinoshka.app.data.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkChangeGateTest {

    @Test
    fun `first available key is reported as change`() {
        val gate = NetworkChangeGate()
        assertNull(gate.currentKey)
        assertTrue(gate.onAvailable("net-1"))
        assertEquals("net-1", gate.currentKey)
    }

    @Test
    fun `duplicate available key is ignored`() {
        val gate = NetworkChangeGate()
        assertTrue(gate.onAvailable("net-1"))
        assertFalse(gate.onAvailable("net-1"))
        assertEquals("net-1", gate.currentKey)
    }

    @Test
    fun `different available key is reported and replaces current`() {
        val gate = NetworkChangeGate()
        assertTrue(gate.onAvailable("net-1"))
        assertTrue(gate.onAvailable("net-2"))
        assertEquals("net-2", gate.currentKey)
    }

    @Test
    fun `blank key is ignored`() {
        val gate = NetworkChangeGate()
        assertFalse(gate.onAvailable(""))
        assertFalse(gate.onAvailable("   "))
        assertNull(gate.currentKey)

        assertTrue(gate.onAvailable("net-1"))
        assertFalse(gate.onAvailable(""))
        assertEquals("net-1", gate.currentKey)
    }

    @Test
    fun `initial key suppresses startup callback for already active network`() {
        val gate = NetworkChangeGate(initialKey = "net-1")
        assertEquals("net-1", gate.currentKey)
        assertFalse(gate.onAvailable("net-1"))
        assertTrue(gate.onAvailable("net-2"))
        assertEquals("net-2", gate.currentKey)
    }

    @Test
    fun `blank initial key is treated as no network`() {
        val gate = NetworkChangeGate(initialKey = "  ")
        assertNull(gate.currentKey)
        assertTrue(gate.onAvailable("net-1"))
    }

    @Test
    fun `lost matching key clears current so same key is a change again`() {
        val gate = NetworkChangeGate()
        assertTrue(gate.onAvailable("net-1"))
        gate.onLost("net-1")
        assertNull(gate.currentKey)
        assertTrue(gate.onAvailable("net-1"))
    }

    @Test
    fun `lost other key keeps current`() {
        val gate = NetworkChangeGate()
        assertTrue(gate.onAvailable("net-1"))
        gate.onLost("net-0")
        assertEquals("net-1", gate.currentKey)
        assertFalse(gate.onAvailable("net-1"))
    }

    @Test
    fun `lost when there is no current network is no-op`() {
        val gate = NetworkChangeGate()
        gate.onLost("net-1")
        assertNull(gate.currentKey)
        gate.onLost("")
        assertNull(gate.currentKey)
    }
}

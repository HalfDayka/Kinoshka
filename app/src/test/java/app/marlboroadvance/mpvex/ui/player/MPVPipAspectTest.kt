package app.marlboroadvance.mpvex.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MPVPipAspectTest {
    @Test
    fun `real video aspect wins over the letterboxed output rect`() {
        // 2.39:1 movie rendered inside a 16:9 output: the old dw/dh path returned 16:9
        // and PiP showed black bars. The source aspect must win.
        val aspect = resolvePipAspect(
            override = null,
            paramsAspect = 2.39,
            codedWidth = 1920,
            codedHeight = 804,
            outWidth = 1920,
            outHeight = 1080,
            rotate = 0
        )
        assertEquals(2.39f, aspect!!, 0.001f)
    }

    @Test
    fun `coded frame fallback keeps 4 by 3`() {
        val aspect = resolvePipAspect(
            override = null,
            paramsAspect = null,
            codedWidth = 1440,
            codedHeight = 1080,
            outWidth = 1920,
            outHeight = 1080,
            rotate = 0
        )
        assertEquals(4f / 3f, aspect!!, 0.001f)
    }

    @Test
    fun `rotate 90 swaps the aspect`() {
        val aspect = resolvePipAspect(
            override = null,
            paramsAspect = 16.0 / 9.0,
            codedWidth = 1920,
            codedHeight = 1080,
            outWidth = 0,
            outHeight = 0,
            rotate = 90
        )
        assertEquals(9f / 16f, aspect!!, 0.001f)
    }

    @Test
    fun `explicit override wins`() {
        val aspect = resolvePipAspect(
            override = 1.85,
            paramsAspect = 2.39,
            codedWidth = 1920,
            codedHeight = 804,
            outWidth = 0,
            outHeight = 0,
            rotate = 0
        )
        assertEquals(1.85f, aspect!!, 0.001f)
    }

    @Test
    fun `ultrawide is clamped to the Android PiP limit`() {
        val aspect = resolvePipAspect(
            override = null,
            paramsAspect = 2.76,
            codedWidth = 0,
            codedHeight = 0,
            outWidth = 0,
            outHeight = 0,
            rotate = 0
        )
        assertEquals(2.39f, aspect!!, 0.001f)
    }

    @Test
    fun `21 by 9 keeps its own shape instead of a 16 by 9 window`() {
        val aspect = resolvePipAspect(
            override = null,
            paramsAspect = 21.0 / 9.0,
            codedWidth = 0,
            codedHeight = 0,
            outWidth = 0,
            outHeight = 0,
            rotate = 0
        )
        assertEquals(21f / 9f, aspect!!, 0.001f)
    }

    @Test
    fun `ultra tall vertical is clamped to the PiP limit, not to 1 by 2`() {
        val aspect = resolvePipAspect(
            override = null,
            paramsAspect = 9.0 / 24.0,
            codedWidth = 0,
            codedHeight = 0,
            outWidth = 0,
            outHeight = 0,
            rotate = 0
        )
        assertEquals((1f / 2.39f), aspect!!, 0.001f)
    }

    @Test
    fun `no dimensions means no forced ratio`() {
        assertNull(
            resolvePipAspect(
                override = null,
                paramsAspect = null,
                codedWidth = 0,
                codedHeight = 0,
                outWidth = 0,
                outHeight = 0,
                rotate = 0
            )
        )
    }
}

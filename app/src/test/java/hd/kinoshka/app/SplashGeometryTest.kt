package hd.kinoshka.app

import org.junit.Assert.assertEquals
import org.junit.Test

class SplashGeometryTest {

    @Test
    fun `pivot is the scaled crosshair of the K`() {
        // (512 + (569.997 - 512) * 0.62) / 1024
        assertEquals(0.5351154f, SplashGeometry.pivotXFraction, 0.000001f)
        // (512 + (513.951 - 512) * 0.62) / 1024
        assertEquals(0.5011819f, SplashGeometry.pivotYFraction, 0.000001f)
    }

    @Test
    fun `pivot stays slightly right of the vector box centre`() {
        assert(SplashGeometry.pivotXFraction > 0.53f)
        assert(SplashGeometry.pivotYFraction > 0.50f)
    }
}

package hd.kinoshka.app

/**
 * Geometry of the splash glyph. The SVG K is scaled 0.62 around the 1024 viewport
 * centre, so the visible crosshair of the letter is not at (512, 512). Keeping the
 * math in one pure object makes it testable and prevents the old "eyeballed 0.532"
 * pivot from creeping back in.
 */
object SplashGeometry {
    const val VIEWPORT = 1024f
    const val GROUP_SCALE = 0.62f
    /** Intersection of the K's diagonal arms in the raw SVG path. */
    const val CROSS_X = 569.997f
    const val CROSS_Y = 513.951f

    val pivotXFraction: Float =
        (VIEWPORT / 2f + (CROSS_X - VIEWPORT / 2f) * GROUP_SCALE) / VIEWPORT

    val pivotYFraction: Float =
        (VIEWPORT / 2f + (CROSS_Y - VIEWPORT / 2f) * GROUP_SCALE) / VIEWPORT
}

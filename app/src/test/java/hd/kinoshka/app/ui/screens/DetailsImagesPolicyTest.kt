package hd.kinoshka.app.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailsImagesPolicyTest {

    @Test
    fun `empty loaded block without trailer is hidden`() {
        assertFalse(shouldShowImagesCard(imageCount = 0, hasTrailer = false, imagesLoaded = true))
    }

    @Test
    fun `loading placeholders are shown`() {
        assertTrue(shouldShowImagesCard(imageCount = 0, hasTrailer = false, imagesLoaded = false))
    }

    @Test
    fun `stills keep the block visible`() {
        assertTrue(shouldShowImagesCard(imageCount = 1, hasTrailer = false, imagesLoaded = true))
    }

    @Test
    fun `trailer keeps the block visible without stills`() {
        assertTrue(shouldShowImagesCard(imageCount = 0, hasTrailer = true, imagesLoaded = true))
    }
}

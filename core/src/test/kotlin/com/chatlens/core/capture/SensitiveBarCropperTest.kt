package com.chatlens.core.capture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SensitiveBarCropperTest {

    @Test
    fun cropsPortraitWithoutAndWithSafeInsets() {
        val defaultBounds = SensitiveBarCropper.computeCropBounds(width = 1080, height = 2400)
        assertEquals(132, defaultBounds.topPx)
        assertEquals(2160, defaultBounds.bottomPx)
        assertEquals(2028, defaultBounds.heightPx)

        val insetBounds = SensitiveBarCropper.computeCropBounds(
            width = 1080,
            height = 2400,
            safeTopPx = 168,
            safeBottomPx = 300,
        )
        assertEquals(168, insetBounds.topPx)
        assertEquals(2100, insetBounds.bottomPx)
        assertEquals(1932, insetBounds.heightPx)
    }

    @Test
    fun cropsLandscapeWithLandscapeRatios() {
        val bounds = SensitiveBarCropper.computeCropBounds(width = 2400, height = 1080)
        assertEquals(54, bounds.topPx)
        assertEquals(994, bounds.bottomPx)
        assertEquals(940, bounds.heightPx)
    }

    @Test
    fun clampsOversizedSafeInsetsAndPreservesAtLeastHalfHeight() {
        val clamped = SensitiveBarCropper.computeCropBounds(
            width = 1080,
            height = 2400,
            safeTopPx = 1200,
            safeBottomPx = 1500,
        )
        assertEquals(480, clamped.topPx)
        assertEquals(1728, clamped.bottomPx)
        assertEquals(1248, clamped.heightPx)
        assertTrue(clamped.heightPx >= 2400 / 2)

        val degenerateSmall = SensitiveBarCropper.computeCropBounds(
            width = 1080,
            height = 160,
            safeTopPx = 60,
            safeBottomPx = 60,
        )
        assertEquals(VerticalCropBounds(0, 160), degenerateSmall)
    }

    @Test
    fun fallsBackToFullHeightForTinyOrNonPositiveDimensions() {
        assertEquals(VerticalCropBounds(0, 159), SensitiveBarCropper.computeCropBounds(1080, 159, 20, 20))
        assertEquals(VerticalCropBounds(0, 2400), SensitiveBarCropper.computeCropBounds(0, 2400, 100, 100))
        assertEquals(VerticalCropBounds(0, 0), SensitiveBarCropper.computeCropBounds(1080, 0, 100, 100))
        assertEquals(VerticalCropBounds(0, 0), SensitiveBarCropper.computeCropBounds(1080, -10))
    }

    @Test
    fun preservesHalfHeightInvariantAcrossResolutionsAndInsets() {
        val sizes = listOf(720 to 1600, 1080 to 2400, 1440 to 3200, 2400 to 1080, 1080 to 1080, 320 to 160)
        val insets = listOf(0, 40, 120, 400, 1000, Int.MAX_VALUE)
        for ((w, h) in sizes) {
            for (topInset in insets) {
                for (bottomInset in insets) {
                    val b = SensitiveBarCropper.computeCropBounds(w, h, topInset, bottomInset)
                    assertTrue(b.topPx in 0..h, "top out of range for ${w}x${h} ($topInset,$bottomInset): $b")
                    assertTrue(b.bottomPx in b.topPx..h, "bottom out of range for ${w}x${h} ($topInset,$bottomInset): $b")
                    assertTrue(b.heightPx * 2 >= h, "height < 50% for ${w}x${h} ($topInset,$bottomInset): $b")
                }
            }
        }
    }

    @Test
    fun computesTopHeaderMaskRectSafelyForPortraitAndCroppedFrames() {
        val uncropped = SensitiveBarCropper.computeTopHeaderMaskRect(1080, 2400, alreadyCroppedBars = false)
        assertTrue(uncropped.isValid)
        assertTrue(uncropped.top in 90..120)
        assertTrue(uncropped.bottom in 260..300)
        assertEquals(1080, uncropped.right)

        val cropped = SensitiveBarCropper.computeTopHeaderMaskRect(1080, 2000, alreadyCroppedBars = true)
        assertTrue(cropped.isValid)
        assertEquals(0, cropped.top)
        assertTrue(cropped.bottom in 120..180)
    }
}

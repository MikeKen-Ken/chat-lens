package com.chatlens.core.capture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LongScreenshotSlicerTest {

    @Test
    fun normalPhoneScreenshotIsNotSlicedAndMatchesSensitiveBarCropper() {
        val raw = LongScreenshotSlicer.planSingleImage(1080, 2400, cropSensitiveBars = false)
        assertFalse(raw.isLongScreenshot)
        assertEquals(listOf(SliceRect(0, 2400)), raw.slices)
        assertEquals(0, raw.truncatedTopCount)

        val cropped = LongScreenshotSlicer.planSingleImage(1080, 2400, cropSensitiveBars = true)
        val expected = SensitiveBarCropper.computeCropBounds(1080, 2400)
        assertFalse(cropped.isLongScreenshot)
        assertEquals(listOf(SliceRect(expected.topPx, expected.bottomPx)), cropped.slices)
        assertEquals(0, cropped.truncatedTopCount)
    }

    @Test
    fun narrowFoldableCoverScreensAreNotMisclassifiedAsLongScreenshots() {
        val foldDevices = listOf(
            904 to 2316, // Z Fold4/5 cover screen (AR 2.56)
            968 to 2376, // Z Fold6 cover screen (AR 2.455)
            832 to 2268, // Z Fold3 cover screen (AR 2.726)
        )
        for ((w, h) in foldDevices) {
            val raw = LongScreenshotSlicer.planSingleImage(w, h, cropSensitiveBars = false)
            assertFalse(raw.isLongScreenshot, "${w}x${h} should not be sliced")
            assertEquals(1, raw.slices.size)
            val cropped = LongScreenshotSlicer.planSingleImage(w, h, cropSensitiveBars = true)
            assertFalse(cropped.isLongScreenshot, "${w}x${h} cropped should not be sliced")
            assertEquals(1, cropped.slices.size)
        }
    }

    @Test
    fun borderlineLongScreenshotTrimmedToSingleScreenReportsFalse() {
        // 1080 x 3150 (AR 2.917 > 2.80); cropped ~ 3150 - 108 - 151 = 2891 (AR 2.677 <= 2.80).
        val cropped = LongScreenshotSlicer.planSingleImage(1080, 3150, cropSensitiveBars = true)
        assertFalse(cropped.isLongScreenshot)
        assertEquals(1, cropped.slices.size)
        assertEquals(0, cropped.truncatedTopCount)
    }

    @Test
    fun landscapeAndSquareImagesAreNotSliced() {
        val landscape = LongScreenshotSlicer.planSingleImage(1920, 1080, cropSensitiveBars = false)
        assertFalse(landscape.isLongScreenshot)
        assertEquals(listOf(SliceRect(0, 1080)), landscape.slices)

        val square = LongScreenshotSlicer.planSingleImage(1080, 1080, cropSensitiveBars = false)
        assertFalse(square.isLongScreenshot)
        assertEquals(listOf(SliceRect(0, 1080)), square.slices)
    }

    @Test
    fun scrollingLongScreenshotsHaveEvenlySpacedModerateOverlap() {
        val heights = listOf(7500, 15000, 40000)
        for (h in heights) {
            val plan = LongScreenshotSlicer.planSingleImage(1080, h, maxSlices = 20, cropSensitiveBars = false)
            assertTrue(plan.isLongScreenshot)
            assertTrue(plan.slices.size >= 2)
            assertEquals(h, plan.slices.last().bottomPx)
            if (plan.truncatedTopCount == 0) {
                assertEquals(0, plan.slices.first().topPx)
            }

            val expectedTile = (1080 * 1.9f).toInt()
            for (slice in plan.slices) {
                assertEquals(expectedTile, slice.heightPx)
            }
            for (i in 1 until plan.slices.size) {
                val prev = plan.slices[i - 1]
                val cur = plan.slices[i]
                val overlap = prev.bottomPx - cur.topPx
                val overlapRatio = overlap.toFloat() / expectedTile.toFloat()
                assertTrue(overlapRatio >= 0.07f, "h=$h slice $i overlapRatio=$overlapRatio too low")
                assertTrue(overlapRatio <= 0.45f, "h=$h slice $i overlapRatio=$overlapRatio too high (near duplicate)")
            }
        }
    }

    @Test
    fun longScreenshotPrivacyCropUsesWidthRatioNotTotalHeightRatio() {
        val bounds = LongScreenshotSlicer.computePrivacyTrimmedBounds(
            width = 1080,
            height = 10000,
            isLongScreenshot = true,
            cropSensitiveBars = true,
        )
        assertEquals(108, bounds.topPx)
        assertEquals(10000 - 151, bounds.bottomPx)

        // Too short after trim falls back to full height.
        val tinyFallback = LongScreenshotSlicer.computePrivacyTrimmedBounds(
            width = 100,
            height = 150,
            isLongScreenshot = true,
            cropSensitiveBars = true,
        )
        assertEquals(SliceRect(0, 150), tinyFallback)
    }

    @Test
    fun ultraLongScreenshotKeepsNewestBottomSlicesWhenExceedingMax() {
        val plan = LongScreenshotSlicer.planSingleImage(1080, 35000, maxSlices = 12, cropSensitiveBars = false)
        assertTrue(plan.isLongScreenshot)
        assertEquals(12, plan.slices.size)
        assertTrue(plan.truncatedTopCount > 0)
        assertEquals(35000, plan.slices.last().bottomPx)
        assertTrue(plan.slices.first().topPx > 0)
    }

    @Test
    fun multiImageAllocationCombinesNormalAndLongScreenshotsAndRespectsMaxFrames() {
        val allocation = LongScreenshotSlicer.planMultiImageAllocation(
            imageSizes = listOf(
                1080 to 2340,
                1080 to 9000,
                1080 to 12000,
            ),
            maxFrames = 6,
            cropSensitiveBars = true,
        )
        assertEquals(3, allocation.totalImages)
        assertEquals(2, allocation.longScreenshotCount)
        assertEquals(6, allocation.items.size)
        assertTrue(allocation.droppedTopSlicesCount > 0)
        assertTrue(allocation.items.last().isLastSliceOfImage)
        assertEquals(2, allocation.items.last().imageIndex)
    }

    @Test
    fun invalidInputsReturnEmptyPlansSafely() {
        assertTrue(LongScreenshotSlicer.planSingleImage(0, 1000).slices.isEmpty())
        assertTrue(LongScreenshotSlicer.planSingleImage(1080, -5).slices.isEmpty())
        assertTrue(LongScreenshotSlicer.planSingleImage(1080, 2000, maxSlices = 0).slices.isEmpty())

        val emptyMulti = LongScreenshotSlicer.planMultiImageAllocation(emptyList(), maxFrames = 10)
        assertTrue(emptyMulti.items.isEmpty())
        assertEquals(0, emptyMulti.longScreenshotCount)

        val zeroCap = LongScreenshotSlicer.planMultiImageAllocation(listOf(1080 to 2400), maxFrames = 0)
        assertTrue(zeroCap.items.isEmpty())
    }
}

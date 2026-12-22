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
    fun landscapeAndSquareImagesAreNotSliced() {
        val landscape = LongScreenshotSlicer.planSingleImage(1920, 1080, cropSensitiveBars = false)
        assertFalse(landscape.isLongScreenshot)
        assertEquals(listOf(SliceRect(0, 1080)), landscape.slices)

        val square = LongScreenshotSlicer.planSingleImage(1080, 1080, cropSensitiveBars = false)
        assertFalse(square.isLongScreenshot)
        assertEquals(listOf(SliceRect(0, 1080)), square.slices)
    }

    @Test
    fun scrollingLongScreenshotProducesOverlappingFullCoverageWithoutThinTail() {
        val plan = LongScreenshotSlicer.planSingleImage(1080, 7500, maxSlices = 20, cropSensitiveBars = false)
        assertTrue(plan.isLongScreenshot)
        assertEquals(0, plan.truncatedTopCount)
        assertTrue(plan.slices.size >= 4)

        val first = plan.slices.first()
        val last = plan.slices.last()
        assertEquals(0, first.topPx)
        assertEquals(7500, last.bottomPx)

        val expectedTile = (1080 * 1.9f).toInt()
        for (slice in plan.slices) {
            assertEquals(expectedTile, slice.heightPx)
        }
        for (i in 1 until plan.slices.size) {
            val prev = plan.slices[i - 1]
            val cur = plan.slices[i]
            assertTrue(cur.topPx < prev.bottomPx, "adjacent slices should overlap")
            assertTrue(cur.topPx > prev.topPx, "slices should advance downward")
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
        // Width-based trims: top ~ 108px, bottom trim ~ 151px (far smaller than 5.5% / 10% of 10000px).
        assertEquals(108, bounds.topPx)
        assertEquals(10000 - 151, bounds.bottomPx)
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

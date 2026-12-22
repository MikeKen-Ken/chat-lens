package com.chatlens.core.capture

import kotlin.math.roundToInt

data class SliceRect(
    val topPx: Int,
    val bottomPx: Int,
) {
    val heightPx: Int
        get() = (bottomPx - topPx).coerceAtLeast(0)
}

data class SingleImageSlicePlan(
    val slices: List<SliceRect>,
    val isLongScreenshot: Boolean,
    val truncatedTopCount: Int,
)

data class AllocatedSlice(
    val imageIndex: Int,
    val rect: SliceRect,
    val isLongScreenshot: Boolean,
    val isFirstSliceOfImage: Boolean,
    val isLastSliceOfImage: Boolean,
)

data class MultiImageSlicePlan(
    val items: List<AllocatedSlice>,
    val totalImages: Int,
    val longScreenshotCount: Int,
    val droppedTopSlicesCount: Int,
)

/**
 * Pure Kotlin planner that trims sensitive top/bottom bars conservatively and slices
 * scrolling long screenshots into overlapping screen-sized regions, preserving the
 * newest (bottom-most) slices when exceeding frame limits.
 */
object LongScreenshotSlicer {
    private const val MAX_INTERNAL_SLICES_PER_IMAGE = 200

    fun computePrivacyTrimmedBounds(
        width: Int,
        height: Int,
        isLongScreenshot: Boolean,
        cropSensitiveBars: Boolean,
    ): SliceRect {
        if (!cropSensitiveBars || width <= 0 || height <= 0) {
            return SliceRect(0, height.coerceAtLeast(0))
        }
        if (!isLongScreenshot) {
            val bounds = SensitiveBarCropper.computeCropBounds(width, height)
            return SliceRect(bounds.topPx, bounds.bottomPx)
        }
        val top = (width * 0.10f).roundToInt().coerceAtMost((height * 0.15f).roundToInt())
        val bottomTrim = (width * 0.14f).roundToInt().coerceAtMost((height * 0.15f).roundToInt())
        val bottom = (height - bottomTrim).coerceAtLeast(top)
        val minAllowed = maxOf(width / 2, 160)
        return if (bottom - top < minAllowed) {
            SliceRect(0, height)
        } else {
            SliceRect(top, bottom)
        }
    }

    fun planSingleImage(
        width: Int,
        height: Int,
        maxSlices: Int = 20,
        cropSensitiveBars: Boolean = false,
        tileAspectRatio: Float = 1.9f,
        longThresholdRatio: Float = 2.45f,
        overlapFraction: Float = 0.12f,
    ): SingleImageSlicePlan {
        if (width <= 0 || height <= 0 || maxSlices <= 0) {
            return SingleImageSlicePlan(
                slices = emptyList(),
                isLongScreenshot = false,
                truncatedTopCount = 0,
            )
        }

        val isLong = (height.toFloat() / width.toFloat()) > longThresholdRatio
        val trimmed = computePrivacyTrimmedBounds(width, height, isLong, cropSensitiveBars)
        val workTop = trimmed.topPx
        val workBottom = trimmed.bottomPx
        val workH = trimmed.heightPx
        if (workH <= 0) {
            return SingleImageSlicePlan(
                slices = emptyList(),
                isLongScreenshot = isLong,
                truncatedTopCount = 0,
            )
        }

        if (!isLong || (workH.toFloat() / width.toFloat()) <= longThresholdRatio) {
            return SingleImageSlicePlan(
                slices = listOf(SliceRect(workTop, workBottom)),
                isLongScreenshot = isLong,
                truncatedTopCount = 0,
            )
        }

        val tileHeight = (width * tileAspectRatio).roundToInt().coerceIn(1, workH)
        val overlapPx = (tileHeight * overlapFraction).roundToInt().coerceIn(0, tileHeight / 2)
        val step = (tileHeight - overlapPx).coerceAtLeast(1)
        val minLastHeight = (tileHeight * 0.55f).roundToInt()

        val allSlices = mutableListOf<SliceRect>()
        var curTop = workTop
        while (true) {
            var curBottom = (curTop + tileHeight).coerceAtMost(workBottom)
            if (curBottom == workBottom && curTop > workTop && (curBottom - curTop) < minLastHeight) {
                curTop = (workBottom - tileHeight).coerceAtLeast(workTop)
                curBottom = workBottom
            }
            val candidate = SliceRect(curTop, curBottom)
            if (allSlices.lastOrNull() == candidate) {
                break
            }
            allSlices.add(candidate)
            if (curBottom >= workBottom) {
                break
            }
            val nextTop = curTop + step
            if (nextTop <= curTop) {
                break
            }
            curTop = nextTop
        }

        return if (allSlices.size > maxSlices) {
            val truncated = allSlices.size - maxSlices
            SingleImageSlicePlan(
                slices = allSlices.takeLast(maxSlices),
                isLongScreenshot = true,
                truncatedTopCount = truncated,
            )
        } else {
            SingleImageSlicePlan(
                slices = allSlices,
                isLongScreenshot = true,
                truncatedTopCount = 0,
            )
        }
    }

    fun planMultiImageAllocation(
        imageSizes: List<Pair<Int, Int>>,
        maxFrames: Int,
        cropSensitiveBars: Boolean = false,
    ): MultiImageSlicePlan {
        if (imageSizes.isEmpty() || maxFrames <= 0) {
            return MultiImageSlicePlan(
                items = emptyList(),
                totalImages = imageSizes.size,
                longScreenshotCount = 0,
                droppedTopSlicesCount = 0,
            )
        }

        val allItems = mutableListOf<AllocatedSlice>()
        var longCount = 0
        var droppedInternal = 0

        for ((index, size) in imageSizes.withIndex()) {
            val (w, h) = size
            if (w <= 0 || h <= 0) continue
            val single = planSingleImage(
                width = w,
                height = h,
                maxSlices = MAX_INTERNAL_SLICES_PER_IMAGE,
                cropSensitiveBars = cropSensitiveBars,
            )
            if (single.slices.isEmpty()) continue
            if (single.isLongScreenshot) longCount += 1
            droppedInternal += single.truncatedTopCount

            val lastIdx = single.slices.lastIndex
            for ((sliceIdx, rect) in single.slices.withIndex()) {
                allItems.add(
                    AllocatedSlice(
                        imageIndex = index,
                        rect = rect,
                        isLongScreenshot = single.isLongScreenshot,
                        isFirstSliceOfImage = sliceIdx == 0,
                        isLastSliceOfImage = sliceIdx == lastIdx,
                    ),
                )
            }
        }

        return if (allItems.size > maxFrames) {
            val dropped = (allItems.size - maxFrames) + droppedInternal
            MultiImageSlicePlan(
                items = allItems.takeLast(maxFrames),
                totalImages = imageSizes.size,
                longScreenshotCount = longCount,
                droppedTopSlicesCount = dropped,
            )
        } else {
            MultiImageSlicePlan(
                items = allItems,
                totalImages = imageSizes.size,
                longScreenshotCount = longCount,
                droppedTopSlicesCount = droppedInternal,
            )
        }
    }
}

package com.chatlens.core.capture

import kotlin.math.ceil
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
 * scrolling long screenshots into evenly spaced overlapping screen-sized regions,
 * preserving the newest (bottom-most) slices when exceeding frame limits.
 */
object LongScreenshotSlicer {
    private const val MAX_INTERNAL_SLICES_PER_IMAGE = 200
    const val DEFAULT_LONG_THRESHOLD_RATIO = 2.80f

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
        longThresholdRatio: Float = DEFAULT_LONG_THRESHOLD_RATIO,
        overlapFraction: Float = 0.12f,
    ): SingleImageSlicePlan {
        if (width <= 0 || height <= 0 || maxSlices <= 0) {
            return SingleImageSlicePlan(
                slices = emptyList(),
                isLongScreenshot = false,
                truncatedTopCount = 0,
            )
        }

        val isRawLong = (height.toFloat() / width.toFloat()) > longThresholdRatio
        val trimmed = computePrivacyTrimmedBounds(width, height, isRawLong, cropSensitiveBars)
        val workTop = trimmed.topPx
        val workBottom = trimmed.bottomPx
        val workH = trimmed.heightPx
        if (workH <= 0) {
            return SingleImageSlicePlan(
                slices = emptyList(),
                isLongScreenshot = false,
                truncatedTopCount = 0,
            )
        }

        if (!isRawLong || (workH.toFloat() / width.toFloat()) <= longThresholdRatio) {
            return SingleImageSlicePlan(
                slices = listOf(SliceRect(workTop, workBottom)),
                isLongScreenshot = false,
                truncatedTopCount = 0,
            )
        }

        val tileHeight = (width * tileAspectRatio).roundToInt().coerceIn(1, workH)
        if (workH <= tileHeight) {
            return SingleImageSlicePlan(
                slices = listOf(SliceRect(workTop, workBottom)),
                isLongScreenshot = false,
                truncatedTopCount = 0,
            )
        }

        // Closed-form evenly spaced distribution eliminates near-duplicate trailing slices.
        val span = workH - tileHeight
        val safeOverlap = overlapFraction.coerceIn(0.05f, 0.40f)
        val effectiveMinOverlap = minOf(safeOverlap, 0.08f).coerceAtLeast(0.05f)
        val maxStep = (tileHeight * (1f - effectiveMinOverlap)).roundToInt().coerceAtLeast(1)
        val intervals = ceil(span.toDouble() / maxStep.toDouble()).toInt().coerceAtLeast(1)
        val totalSlices = intervals + 1

        val keepCount = minOf(totalSlices, maxSlices)
        val startIdx = totalSlices - keepCount
        val truncatedTopCount = startIdx

        val slices = ArrayList<SliceRect>(keepCount)
        for (i in startIdx until totalSlices) {
            val top = if (i == totalSlices - 1) {
                workBottom - tileHeight
            } else {
                workTop + ((span.toLong() * i) / intervals).toInt()
            }
            val bottom = (top + tileHeight).coerceAtMost(workBottom)
            slices.add(SliceRect(top, bottom))
        }

        return SingleImageSlicePlan(
            slices = slices,
            isLongScreenshot = slices.size > 1,
            truncatedTopCount = truncatedTopCount,
        )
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

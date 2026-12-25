package com.chatlens.core.capture

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

data class LumaStats(
    val mean: Float,
    val stdDev: Float,
    val isLikelyBlankOrSecure: Boolean,
)

data class ShiftMatch(
    val shiftRows: Int,
    val mad: Float,
)

data class AlignmentMetrics(
    val bestShift: Int,
    val globalChangedRatio: Float,
    val bottomBandChangedRatio: Float,
    val topBandChangedRatio: Float,
)

/**
 * Compact grayscale fingerprint of the central chat area of a screen frame.
 * Used for sub-2ms motion detection and scroll deduplication without encoding PNG/JPEG.
 */
data class FrameFingerprint(
    val width: Int,
    val height: Int,
    val luma: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "Fingerprint dimensions must be positive." }
        require(luma.size == width * height) {
            "Expected ${width * height} luma samples, got ${luma.size}."
        }
    }

    /**
     * Fast (<0.1ms) statistical check for black (`FLAG_SECURE`), pure-white, or blank frames
     * using only the grayscale luma grid — zero OCR or extra dependencies.
     */
    fun computeLumaStats(
        darkMeanThreshold: Float = 12f,
        flatStdDevThreshold: Float = 3.5f,
    ): LumaStats {
        val n = luma.size
        if (n == 0) return LumaStats(0f, 0f, isLikelyBlankOrSecure = true)
        var sum = 0.0
        for (i in 0 until n) {
            sum += (luma[i].toInt() and 0xFF)
        }
        val mean = sum / n
        var varSum = 0.0
        for (i in 0 until n) {
            val d = (luma[i].toInt() and 0xFF) - mean
            varSum += d * d
        }
        val stdDev = sqrt(varSum / n).toFloat()
        val meanF = mean.toFloat()
        return LumaStats(
            mean = meanF,
            stdDev = stdDev,
            isLikelyBlankOrSecure = meanF < darkMeanThreshold || stdDev < flatStdDevThreshold,
        )
    }

    /**
     * Normalized Mean Absolute Difference in [0f, 1f].
     */
    fun meanAbsDiff(other: FrameFingerprint): Float {
        require(width == other.width && height == other.height) {
            "Fingerprint dimensions mismatch: ${width}x$height vs ${other.width}x${other.height}."
        }
        var sum = 0L
        for (i in luma.indices) {
            val a = luma[i].toInt() and 0xFF
            val b = other.luma[i].toInt() and 0xFF
            sum += abs(a - b)
        }
        return sum.toFloat() / (luma.size * 255f)
    }

    /**
     * Checks whether this frame is simply a tiny vertical shift or near-duplicate of [other].
     * Returns the minimum MAD across small vertical offsets in [-maxRowShift, +maxRowShift].
     */
    fun minAlignedDiff(other: FrameFingerprint, maxRowShift: Int = 2): Float {
        require(width == other.width && height == other.height)
        var best = meanAbsDiff(other)
        if (maxRowShift <= 0) return best

        for (shift in -maxRowShift..maxRowShift) {
            if (shift == 0) continue
            val startRow = maxOf(0, -shift)
            val endRow = minOf(height, height - shift)
            val comparedRows = endRow - startRow
            if (comparedRows <= height / 2) continue

            var sum = 0L
            for (y in startRow until endRow) {
                val srcOff = y * width
                val dstOff = (y + shift) * width
                for (x in 0 until width) {
                    val a = luma[srcOff + x].toInt() and 0xFF
                    val b = other.luma[dstOff + x].toInt() and 0xFF
                    sum += abs(a - b)
                }
            }
            val mad = sum.toFloat() / (comparedRows * width * 255f)
            if (mad < best) best = mad
        }
        return best
    }

    /**
     * Searches within [-maxShift, +maxShift] for the vertical row shift with minimum MAD
     * where overlapping rows >= minOverlapRows. Returns null if no valid shift exists.
     */
    fun bestVerticalShift(
        other: FrameFingerprint,
        maxShiftFraction: Float = 0.9f,
        minOverlapFraction: Float = 0.25f,
    ): ShiftMatch? {
        require(width == other.width && height == other.height) {
            "Fingerprint dimensions mismatch: ${width}x$height vs ${other.width}x${other.height}."
        }
        val maxShift = (height * maxShiftFraction).toInt().coerceIn(0, height - 1)
        val minOverlapRows = ceil((height * minOverlapFraction).toDouble()).toInt().coerceAtLeast(1)

        var bestMatch: ShiftMatch? = null
        for (shift in -maxShift..maxShift) {
            val startRow = maxOf(0, -shift)
            val endRow = minOf(height, height - shift)
            val comparedRows = endRow - startRow
            if (comparedRows < minOverlapRows) continue

            var sum = 0L
            for (y in startRow until endRow) {
                val srcOff = y * width
                val dstOff = (y + shift) * width
                for (x in 0 until width) {
                    val a = luma[srcOff + x].toInt() and 0xFF
                    val b = other.luma[dstOff + x].toInt() and 0xFF
                    sum += abs(a - b)
                }
            }
            val mad = sum.toFloat() / (comparedRows * width * 255f)
            val curBest = bestMatch
            if (curBest == null || mad < curBest.mad || (mad == curBest.mad && abs(shift) < abs(curBest.shiftRows))) {
                bestMatch = ShiftMatch(shiftRows = shift, mad = mad)
            }
        }
        return bestMatch
    }

    /**
     * Minimum fraction of cells whose luma changed by at least [cellDiffThreshold],
     * evaluated at the best full-frame vertical alignment within [-maxRowShift, +maxRowShift].
     * Much more sensitive to low-contrast light-gray / white-green chat bubbles than raw MAD alone.
     */
    fun minAlignedChangedCellRatio(
        other: FrameFingerprint,
        maxRowShift: Int = 2,
        cellDiffThreshold: Int = 14,
    ): Float {
        require(width == other.width && height == other.height)
        val bestShift = findBestVerticalShift(other, maxRowShift)
        return changedCellRatioAtShift(
            other = other,
            regionStartRow = 0,
            regionEndRow = height,
            shift = bestShift,
            cellDiffThreshold = cellDiffThreshold,
        )
    }

    /**
     * Changed-cell ratio inside the bottom [bottomFraction] of the chat area
     * (where the newest 1-3 chat messages appear), aligned using the full-frame vertical shift.
     * Prevents missing small bottom updates that get diluted below global full-screen thresholds,
     * while clamping out-of-bounds rows so brand-new bottom lines are never silently skipped.
     */
    fun bottomBandMinAlignedChangedCellRatio(
        other: FrameFingerprint,
        bottomFraction: Float = 0.28f,
        maxRowShift: Int = 2,
        cellDiffThreshold: Int = 14,
    ): Float {
        require(width == other.width && height == other.height)
        val bestShift = findBestVerticalShift(other, maxRowShift)
        val bandRows = (height * bottomFraction).toInt().coerceIn(2, height)
        val startRow = (height - bandRows).coerceAtLeast(0)
        return changedCellRatioAtShift(
            other = other,
            regionStartRow = startRow,
            regionEndRow = height,
            shift = bestShift,
            cellDiffThreshold = cellDiffThreshold,
        )
    }

    /**
     * Changed-cell ratio inside the top [topFraction] of the chat area
     * (where older messages appear when scrolling up), aligned using the full-frame vertical shift.
     */
    fun topBandMinAlignedChangedCellRatio(
        other: FrameFingerprint,
        topFraction: Float = 0.28f,
        maxRowShift: Int = 2,
        cellDiffThreshold: Int = 14,
    ): Float {
        require(width == other.width && height == other.height)
        val bestShift = findBestVerticalShift(other, maxRowShift)
        val bandRows = (height * topFraction).toInt().coerceIn(2, height)
        return changedCellRatioAtShift(
            other = other,
            regionStartRow = 0,
            regionEndRow = bandRows,
            shift = bestShift,
            cellDiffThreshold = cellDiffThreshold,
        )
    }

    /**
     * Computes full-frame, bottom-band, and top-band changed-cell ratios in a single alignment pass,
     * avoiding redundant vertical shift searches when callers inspect multiple bands.
     */
    fun computeAlignmentMetrics(
        other: FrameFingerprint,
        maxRowShift: Int = 2,
        cellDiffThreshold: Int = 14,
        bottomFraction: Float = 0.28f,
        topFraction: Float = 0.28f,
    ): AlignmentMetrics {
        require(width == other.width && height == other.height)
        val bestShift = findBestVerticalShift(other, maxRowShift)
        val bottomBandRows = (height * bottomFraction).toInt().coerceIn(2, height)
        val bottomStartRow = (height - bottomBandRows).coerceAtLeast(0)
        val topBandRows = (height * topFraction).toInt().coerceIn(2, height)

        var globalChanged = 0
        var bottomChanged = 0
        var topChanged = 0
        for (y in 0 until height) {
            val otherY = (y + bestShift).coerceIn(0, height - 1)
            val srcOff = y * width
            val dstOff = otherY * width
            var rowChanged = 0
            for (x in 0 until width) {
                val a = luma[srcOff + x].toInt() and 0xFF
                val b = other.luma[dstOff + x].toInt() and 0xFF
                if (abs(a - b) >= cellDiffThreshold) {
                    rowChanged += 1
                }
            }
            globalChanged += rowChanged
            if (y >= bottomStartRow) bottomChanged += rowChanged
            if (y < topBandRows) topChanged += rowChanged
        }

        val totalGlobal = (height * width).toFloat()
        val totalBottom = (bottomBandRows * width).toFloat()
        val totalTop = (topBandRows * width).toFloat()
        return AlignmentMetrics(
            bestShift = bestShift,
            globalChangedRatio = globalChanged.toFloat() / totalGlobal,
            bottomBandChangedRatio = bottomChanged.toFloat() / totalBottom,
            topBandChangedRatio = topChanged.toFloat() / totalTop,
        )
    }

    private fun findBestVerticalShift(other: FrameFingerprint, maxRowShift: Int): Int {
        val effectiveShift = maxRowShift.coerceAtLeast(0)
        var bestShift = 0
        var bestMad = Float.MAX_VALUE
        for (shift in -effectiveShift..effectiveShift) {
            var sum = 0L
            for (y in 0 until height) {
                val otherY = (y + shift).coerceIn(0, height - 1)
                val srcOff = y * width
                val dstOff = otherY * width
                for (x in 0 until width) {
                    val a = luma[srcOff + x].toInt() and 0xFF
                    val b = other.luma[dstOff + x].toInt() and 0xFF
                    sum += abs(a - b)
                }
            }
            val mad = sum.toFloat() / (height * width * 255f)
            if (mad < bestMad) {
                bestMad = mad
                bestShift = shift
            }
        }
        return bestShift
    }

    private fun changedCellRatioAtShift(
        other: FrameFingerprint,
        regionStartRow: Int,
        regionEndRow: Int,
        shift: Int,
        cellDiffThreshold: Int,
    ): Float {
        val regionRows = regionEndRow - regionStartRow
        if (regionRows <= 0) return 0f

        var changed = 0
        val total = regionRows * width
        for (y in regionStartRow until regionEndRow) {
            val otherY = (y + shift).coerceIn(0, height - 1)
            val srcOff = y * width
            val dstOff = otherY * width
            for (x in 0 until width) {
                val a = luma[srcOff + x].toInt() and 0xFF
                val b = other.luma[dstOff + x].toInt() and 0xFF
                if (abs(a - b) >= cellDiffThreshold) {
                    changed += 1
                }
            }
        }
        return changed.toFloat() / total.toFloat()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FrameFingerprint) return false
        return width == other.width && height == other.height && luma.contentEquals(other.luma)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + luma.contentHashCode()
        return result
    }
}

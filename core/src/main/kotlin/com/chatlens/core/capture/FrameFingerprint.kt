package com.chatlens.core.capture

import kotlin.math.abs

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

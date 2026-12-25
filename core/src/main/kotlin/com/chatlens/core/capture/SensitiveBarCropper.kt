package com.chatlens.core.capture

import kotlin.math.roundToInt

data class VerticalCropBounds(
    val topPx: Int,
    val bottomPx: Int,
) {
    val heightPx: Int
        get() = (bottomPx - topPx).coerceAtLeast(0)
}

data class MaskRectPx(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val isValid: Boolean
        get() = right > left && bottom > top
}

/**
 * Computes conservative top/bottom crop bounds to trim system status bar,
 * navigation bar, and input chrome from captured chat screenshots.
 */
object SensitiveBarCropper {
    fun computeCropBounds(
        width: Int,
        height: Int,
        safeTopPx: Int = 0,
        safeBottomPx: Int = 0,
    ): VerticalCropBounds {
        if (width <= 0 || height <= 0) {
            return VerticalCropBounds(0, height.coerceAtLeast(0))
        }
        if (height < 160) {
            return VerticalCropBounds(0, height)
        }

        val isPortrait = height >= width
        val defaultTop = (height * if (isPortrait) 0.055f else 0.05f).roundToInt()
        val defaultBottom = (height * if (isPortrait) 0.90f else 0.92f).roundToInt()

        val top = maxOf(safeTopPx.coerceAtLeast(0), defaultTop)
            .coerceAtMost((height * 0.20f).roundToInt())
        val bottom = minOf(height - safeBottomPx.coerceAtLeast(0), defaultBottom)
            .coerceAtLeast((height * 0.72f).roundToInt())

        val minAllowedHeight = maxOf((height * 0.50f).roundToInt(), 120)
        if (bottom - top < minAllowedHeight) {
            return VerticalCropBounds(0, height)
        }
        return VerticalCropBounds(topPx = top, bottomPx = bottom)
    }

    /**
     * Computes an optional mask rectangle covering the top chat title bar (contact remark,
     * group name, or avatar) right below the system status bar.
     */
    fun computeTopHeaderMaskRect(
        width: Int,
        height: Int,
        alreadyCroppedBars: Boolean = false,
    ): MaskRectPx {
        if (width <= 0 || height < 120) return MaskRectPx(0, 0, 0, 0)
        val isPortrait = height >= width
        val topFraction = if (alreadyCroppedBars) 0f else if (isPortrait) 0.045f else 0.03f
        val bottomFraction = if (alreadyCroppedBars) {
            if (isPortrait) 0.075f else 0.09f
        } else {
            if (isPortrait) 0.118f else 0.13f
        }
        val top = (height * topFraction).roundToInt().coerceIn(0, height - 1)
        val bottom = (height * bottomFraction).roundToInt().coerceIn(top + 1, height)
        return MaskRectPx(left = 0, top = top, right = width, bottom = bottom)
    }
}

package com.chatlens.app.capture

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import com.chatlens.core.capture.FrameFingerprint
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Extracts a compact grayscale fingerprint from the central chat area (14%..85% vertically,
 * 4%..93% horizontally), ignoring status bar, top header, right scrollbar, bottom input bar,
 * and the floating ChatLens overlay pill if present.
 * Uses 3-row box averaging per cell to suppress 1-2px elastic bounce & font anti-aliasing jitter.
 */
fun Bitmap.toChatFingerprint(
    gridWidth: Int = 24,
    gridHeight: Int = 40,
    topRatio: Float = 0.14f,
    bottomRatio: Float = 0.85f,
    leftRatio: Float = 0.04f,
    rightRatio: Float = 0.93f,
    excludeRect: Rect? = null,
): FrameFingerprint {
    val startX = (width * leftRatio).roundToInt().coerceIn(0, width - 1)
    val endX = (width * rightRatio).roundToInt().coerceIn(startX + 1, width)
    val startY = (height * topRatio).roundToInt().coerceIn(0, height - 1)
    val endY = (height * bottomRatio).roundToInt().coerceIn(startY + 1, height)
    val regionWidth = endX - startX
    val regionHeight = endY - startY

    val expandedExclude = excludeRect?.let {
        Rect(
            (it.left - 32).coerceAtLeast(0),
            (it.top - 16).coerceAtLeast(0),
            (it.right + 32).coerceAtMost(width),
            (it.bottom + 16).coerceAtMost(height),
        )
    }

    val luma = ByteArray(gridWidth * gridHeight)
    val stepX = regionWidth.toFloat() / gridWidth
    val stepY = regionHeight.toFloat() / gridHeight
    val rowBuffer = IntArray(regionWidth)

    for (gy in 0 until gridHeight) {
        val cellTop = startY + (gy * stepY).toInt()
        val cellBottom = (startY + ((gy + 1) * stepY).toInt()).coerceIn(cellTop + 1, height)
        val cellMidY = ((cellTop + cellBottom) ushr 1).coerceIn(0, height - 1)
        val sampleRows = intArrayOf(
            (cellTop + (cellBottom - cellTop) / 4).coerceIn(0, height - 1),
            cellMidY,
            (cellTop + (cellBottom - cellTop) * 3 / 4).coerceIn(0, height - 1),
        )
        val rowOffset = gy * gridWidth

        val rowLumas = Array(sampleRows.size) { rowIdx ->
            getPixels(rowBuffer, 0, regionWidth, startX, sampleRows[rowIdx], regionWidth, 1)
            rowBuffer.copyOf()
        }

        for (gx in 0 until gridWidth) {
            val cellLeftRel = (gx * stepX).toInt().coerceIn(0, regionWidth - 1)
            val cellRightRel = ((gx + 1) * stepX).toInt().coerceIn(cellLeftRel + 1, regionWidth)
            val cellCenterX = startX + ((cellLeftRel + cellRightRel) ushr 1)

            if (expandedExclude != null && expandedExclude.contains(cellCenterX, cellMidY)) {
                luma[rowOffset + gx] = 0
                continue
            }

            val sampleXs = intArrayOf(
                (cellLeftRel + (cellRightRel - cellLeftRel) / 4).coerceIn(0, regionWidth - 1),
                ((cellLeftRel + cellRightRel) ushr 1).coerceIn(0, regionWidth - 1),
                (cellLeftRel + (cellRightRel - cellLeftRel) * 3 / 4).coerceIn(0, regionWidth - 1),
            )

            var lumaSum = 0
            var count = 0
            for (rPixels in rowLumas) {
                for (rx in sampleXs) {
                    val argb = rPixels[rx]
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    lumaSum += (77 * r + 150 * g + 29 * b) ushr 8
                    count += 1
                }
            }
            val avg = (lumaSum / count).coerceIn(0, 255)
            luma[rowOffset + gx] = avg.toByte()
        }
    }
    return FrameFingerprint(gridWidth, gridHeight, luma)
}

/**
 * Resizes the screenshot so its longer side is at most [maxLongEdge] px and encodes as JPEG Base64.
 * Keeps Chinese chat text razor-sharp while keeping payload reasonable.
 */
fun Bitmap.encodeForVisionModel(
    maxLongEdge: Int = 1560,
    jpegQuality: Int = 82,
): Pair<String, Pair<Int, Int>> {
    val longest = max(width, height)
    var scaled: Bitmap? = null
    return try {
        val targetBitmap = if (longest > maxLongEdge) {
            val scale = maxLongEdge.toFloat() / longest
            val targetW = (width * scale).roundToInt().coerceAtLeast(1)
            val targetH = (height * scale).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(this, targetW, targetH, true).also { scaled = it }
        } else {
            this
        }

        val out = ByteArrayOutputStream()
        targetBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
        val finalSize = targetBitmap.width to targetBitmap.height
        val base64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        base64 to finalSize
    } finally {
        val temp = scaled
        if (temp != null && temp !== this && !temp.isRecycled) {
            temp.recycle()
        }
    }
}

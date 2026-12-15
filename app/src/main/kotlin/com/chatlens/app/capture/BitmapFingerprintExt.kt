package com.chatlens.app.capture

import android.graphics.Bitmap
import android.util.Base64
import com.chatlens.core.capture.FrameFingerprint
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Extracts a compact grayscale fingerprint from the central chat area (12%..85% vertically),
 * ignoring status bar, top header, and bottom input bar / keyboard blink.
 */
fun Bitmap.toChatFingerprint(
    gridWidth: Int = 24,
    gridHeight: Int = 40,
    topRatio: Float = 0.12f,
    bottomRatio: Float = 0.85f,
): FrameFingerprint {
    val startY = (height * topRatio).roundToInt().coerceIn(0, height - 1)
    val endY = (height * bottomRatio).roundToInt().coerceIn(startY + 1, height)
    val regionHeight = endY - startY

    val luma = ByteArray(gridWidth * gridHeight)
    val stepX = width.toFloat() / gridWidth
    val stepY = regionHeight.toFloat() / gridHeight

    for (gy in 0 until gridHeight) {
        val py = (startY + (gy + 0.5f) * stepY).toInt().coerceIn(0, height - 1)
        val rowOffset = gy * gridWidth
        for (gx in 0 until gridWidth) {
            val px = ((gx + 0.5f) * stepX).toInt().coerceIn(0, width - 1)
            val argb = getPixel(px, py)
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            // ITU-R BT.601 luma
            val y = ((77 * r + 150 * g + 29 * b) ushr 8).coerceIn(0, 255)
            luma[rowOffset + gx] = y.toByte()
        }
    }
    return FrameFingerprint(gridWidth, gridHeight, luma)
}

/**
 * Resizes the screenshot so its longer side is at most [maxLongEdge] px and encodes as JPEG Base64.
 * Keeps Chinese chat text razor-sharp while reducing payload to ~80-140 KB per frame.
 */
fun Bitmap.encodeForVisionModel(
    maxLongEdge: Int = 1280,
    jpegQuality: Int = 78,
): Pair<String, Pair<Int, Int>> {
    val longest = max(width, height)
    val scaled = if (longest > maxLongEdge) {
        val scale = maxLongEdge.toFloat() / longest
        val targetW = (width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (height * scale).roundToInt().coerceAtLeast(1)
        Bitmap.createScaledBitmap(this, targetW, targetH, true)
    } else {
        this
    }

    val out = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
    val finalSize = scaled.width to scaled.height
    if (scaled !== this) {
        scaled.recycle()
    }
    val base64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    return base64 to finalSize
}

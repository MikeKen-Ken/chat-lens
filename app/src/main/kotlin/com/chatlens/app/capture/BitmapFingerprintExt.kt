package com.chatlens.app.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.util.Base64
import com.chatlens.core.ai.CapturedFrame
import com.chatlens.core.capture.FrameFingerprint
import com.chatlens.core.capture.SensitiveBarCropper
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
 * Optionally crops top/bottom sensitive bars before resizing. Keeps Chinese chat text razor-sharp
 * while keeping payload reasonable.
 */
fun Bitmap.encodeForVisionModel(
    maxLongEdge: Int = 1560,
    jpegQuality: Int = 82,
    cropSensitiveBars: Boolean = false,
    safeTopPx: Int = 0,
    safeBottomPx: Int = 0,
): Pair<String, Pair<Int, Int>> {
    var cropped: Bitmap? = null
    var scaled: Bitmap? = null
    return try {
        val workingBitmap = if (cropSensitiveBars) {
            val bounds = SensitiveBarCropper.computeCropBounds(width, height, safeTopPx, safeBottomPx)
            if (bounds.heightPx > 0 && (bounds.topPx > 0 || bounds.bottomPx < height)) {
                Bitmap.createBitmap(this, 0, bounds.topPx, width, bounds.heightPx).also { cropped = it }
            } else {
                this
            }
        } else {
            this
        }

        val longest = max(workingBitmap.width, workingBitmap.height)
        val targetBitmap = if (longest > maxLongEdge) {
            val scale = maxLongEdge.toFloat() / longest
            val targetW = (workingBitmap.width * scale).roundToInt().coerceAtLeast(1)
            val targetH = (workingBitmap.height * scale).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(workingBitmap, targetW, targetH, true).also {
                if (it !== workingBitmap) {
                    scaled = it
                }
            }
        } else {
            workingBitmap
        }

        val out = ByteArrayOutputStream()
        targetBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(1, 100), out)
        val finalSize = targetBitmap.width to targetBitmap.height
        val base64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        base64 to finalSize
    } finally {
        val tempScaled = scaled
        if (tempScaled != null && tempScaled !== this && tempScaled !== cropped && !tempScaled.isRecycled) {
            tempScaled.recycle()
        }
        val tempCropped = cropped
        if (tempCropped != null && tempCropped !== this && !tempCropped.isRecycled) {
            tempCropped.recycle()
        }
    }
}

/**
 * Decodes an existing JPEG Base64 frame, crops top/bottom sensitive bars conservatively,
 * and re-encodes it as JPEG Base64 while preserving [CapturedFrame.index] and [CapturedFrame.timestampMs].
 * Returns [frame] unchanged when decoding fails or no vertical crop is needed.
 */
fun cropBase64JpegFrame(
    frame: CapturedFrame,
    jpegQuality: Int = 82,
): CapturedFrame {
    if (frame.jpegBase64.isBlank()) return frame
    val bytes = runCatching { Base64.decode(frame.jpegBase64, Base64.DEFAULT) }.getOrNull() ?: return frame
    val src = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull() ?: return frame
    var cropped: Bitmap? = null
    return try {
        val bounds = SensitiveBarCropper.computeCropBounds(src.width, src.height)
        if (bounds.heightPx <= 0 || (bounds.topPx <= 0 && bounds.bottomPx >= src.height)) {
            frame
        } else {
            val next = Bitmap.createBitmap(src, 0, bounds.topPx, src.width, bounds.heightPx).also {
                cropped = it
            }
            val out = ByteArrayOutputStream()
            next.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(1, 100), out)
            val encoded = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            frame.copy(
                jpegBase64 = encoded,
                width = next.width,
                height = next.height,
            )
        }
    } finally {
        val tempCropped = cropped
        if (tempCropped != null && tempCropped !== src && !tempCropped.isRecycled) {
            tempCropped.recycle()
        }
        if (!src.isRecycled) {
            src.recycle()
        }
    }
}

package com.chatlens.app.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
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
    val cellLumaSums = IntArray(gridWidth)
    val cellSampleX = Array(gridWidth) { gx ->
        val cellLeftRel = (gx * stepX).toInt().coerceIn(0, regionWidth - 1)
        val cellRightRel = ((gx + 1) * stepX).toInt().coerceIn(cellLeftRel + 1, regionWidth)
        intArrayOf(
            (cellLeftRel + (cellRightRel - cellLeftRel) / 4).coerceIn(0, regionWidth - 1),
            ((cellLeftRel + cellRightRel) ushr 1).coerceIn(0, regionWidth - 1),
            (cellLeftRel + (cellRightRel - cellLeftRel) * 3 / 4).coerceIn(0, regionWidth - 1),
        )
    }
    val cellCenterX = IntArray(gridWidth) { gx ->
        val cellLeftRel = (gx * stepX).toInt().coerceIn(0, regionWidth - 1)
        val cellRightRel = ((gx + 1) * stepX).toInt().coerceIn(cellLeftRel + 1, regionWidth)
        startX + ((cellLeftRel + cellRightRel) ushr 1)
    }
    val sampleRows = IntArray(3)

    for (gy in 0 until gridHeight) {
        val cellTop = startY + (gy * stepY).toInt()
        val cellBottom = (startY + ((gy + 1) * stepY).toInt()).coerceIn(cellTop + 1, height)
        val cellMidY = ((cellTop + cellBottom) ushr 1).coerceIn(0, height - 1)
        sampleRows[0] = (cellTop + (cellBottom - cellTop) / 4).coerceIn(0, height - 1)
        sampleRows[1] = cellMidY
        sampleRows[2] = (cellTop + (cellBottom - cellTop) * 3 / 4).coerceIn(0, height - 1)
        val rowOffset = gy * gridWidth
        cellLumaSums.fill(0)

        for (rIdx in sampleRows.indices) {
            getPixels(rowBuffer, 0, regionWidth, startX, sampleRows[rIdx], regionWidth, 1)
            for (gx in 0 until gridWidth) {
                if (expandedExclude != null && expandedExclude.contains(cellCenterX[gx], cellMidY)) {
                    continue
                }
                val xs = cellSampleX[gx]
                var s = 0
                for (xi in xs.indices) {
                    val argb = rowBuffer[xs[xi]]
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    s += (77 * r + 150 * g + 29 * b) ushr 8
                }
                cellLumaSums[gx] += s
            }
        }

        for (gx in 0 until gridWidth) {
            if (expandedExclude != null && expandedExclude.contains(cellCenterX[gx], cellMidY)) {
                luma[rowOffset + gx] = 0
            } else {
                luma[rowOffset + gx] = (cellLumaSums[gx] / 9).coerceIn(0, 255).toByte()
            }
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

/**
 * Lightweight local pre-check for black (`FLAG_SECURE`), pure-white, or blank frames.
 * Decodes a downsampled thumbnail and checks grayscale variance via [FrameFingerprint.computeLumaStats].
 */
fun isCapturedFrameLikelyBlank(frame: CapturedFrame): Boolean {
    if (frame.jpegBase64.isBlank()) return true
    val bytes = runCatching { Base64.decode(frame.jpegBase64, Base64.DEFAULT) }.getOrNull() ?: return false
    val opts = BitmapFactory.Options().apply {
        inSampleSize = 8
        inPreferredConfig = Bitmap.Config.RGB_565
    }
    val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull() ?: return false
    return try {
        bmp.toChatFingerprint(topRatio = 0.05f, bottomRatio = 0.95f, leftRatio = 0.02f, rightRatio = 0.98f)
            .computeLumaStats()
            .isLikelyBlankOrSecure
    } finally {
        if (!bmp.isRecycled) {
            bmp.recycle()
        }
    }
}

/**
 * Draws solid opaque privacy-mask rectangles (normalized `[0..1]` coordinates) directly onto
 * an in-memory copy of the screenshot frame and re-encodes as JPEG Base64. Never touches gallery originals.
 */
fun applyNormalizedMasksToFrame(
    frame: CapturedFrame,
    normalizedRects: List<RectF>,
    jpegQuality: Int = 82,
): CapturedFrame {
    if (frame.jpegBase64.isBlank() || normalizedRects.isEmpty()) return frame
    val bytes = runCatching { Base64.decode(frame.jpegBase64, Base64.DEFAULT) }.getOrNull() ?: return frame
    val mutableOpts = BitmapFactory.Options().apply { inMutable = true }
    val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, mutableOpts) }.getOrNull() ?: return frame
    return try {
        val canvas = Canvas(bmp)
        val paint = Paint().apply {
            color = Color.parseColor("#181C28")
            style = Paint.Style.FILL
            isAntiAlias = false
        }
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        for (r in normalizedRects) {
            val left = (minOf(r.left, r.right).coerceIn(0f, 1f)) * w
            val top = (minOf(r.top, r.bottom).coerceIn(0f, 1f)) * h
            val right = (maxOf(r.left, r.right).coerceIn(0f, 1f)) * w
            val bottom = (maxOf(r.top, r.bottom).coerceIn(0f, 1f)) * h
            if (right - left >= 2f && bottom - top >= 2f) {
                canvas.drawRect(left, top, right, bottom, paint)
            }
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(1, 100), out)
        frame.copy(
            jpegBase64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP),
            width = bmp.width,
            height = bmp.height,
        )
    } finally {
        if (!bmp.isRecycled) bmp.recycle()
    }
}

/**
 * Masks the top chat title bar (contact remark / group name) using [SensitiveBarCropper.computeTopHeaderMaskRect].
 */
fun maskTopHeaderOnFrame(
    frame: CapturedFrame,
    alreadyCroppedBars: Boolean,
    jpegQuality: Int = 82,
): CapturedFrame {
    val rectPx = SensitiveBarCropper.computeTopHeaderMaskRect(frame.width, frame.height, alreadyCroppedBars)
    if (!rectPx.isValid || frame.height <= 0 || frame.width <= 0) return frame
    val norm = RectF(
        rectPx.left.toFloat() / frame.width.toFloat(),
        rectPx.top.toFloat() / frame.height.toFloat(),
        rectPx.right.toFloat() / frame.width.toFloat(),
        rectPx.bottom.toFloat() / frame.height.toFloat(),
    )
    return applyNormalizedMasksToFrame(frame, listOf(norm), jpegQuality)
}

package com.chatlens.core.ocr.ppocr

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class TensorNormMode {
    DET,
    REC,
}

/**
 * Image preprocessing helpers for PaddleOCR PP-OCRv6 ONNX models.
 * Outputs CHW float tensors in BGR channel order matching PaddleOCR's `DecodeImage(BGR)` pipeline.
 */
object PpOcrImageOps {

    private val DET_MEAN_BGR = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val DET_STD_BGR = floatArrayOf(0.229f, 0.224f, 0.225f)

    fun detInputSize(w: Int, h: Int, maxSide: Int): Pair<Int, Int> {
        require(w > 0 && h > 0 && maxSide >= 32)
        val scale = min(1f, maxSide.toFloat() / max(w, h).toFloat())
        val dstW = max(32, ((w * scale / 32f).roundToInt() * 32))
        val dstH = max(32, ((h * scale / 32f).roundToInt() * 32))
        return dstW to dstH
    }

    /**
     * Resizes the [crop] (or full image if null) from ARGB [argb] into CHW BGR normalized floats
     * written into [out] starting at [outOffset], using stride [tensorW] per row.
     * Downscaling uses area-average box filtering; upscaling uses bilinear interpolation.
     * Any horizontal padding region `[dstW, tensorW)` is filled with 0f.
     */
    fun resizeAreaToTensor(
        argb: IntArray,
        srcW: Int,
        srcH: Int,
        crop: PpOcrBox?,
        dstW: Int,
        dstH: Int,
        out: FloatArray,
        outOffset: Int,
        tensorW: Int,
        mode: TensorNormMode,
    ) {
        require(srcW > 0 && srcH > 0)
        require(dstW > 0 && dstH > 0 && tensorW >= dstW)
        require(argb.size >= srcW * srcH)

        val cropLeft = (crop?.left ?: 0).coerceIn(0, srcW - 1)
        val cropTop = (crop?.top ?: 0).coerceIn(0, srcH - 1)
        val cropRight = (crop?.right ?: srcW).coerceIn(cropLeft + 1, srcW)
        val cropBottom = (crop?.bottom ?: srcH).coerceIn(cropTop + 1, srcH)
        val cw = cropRight - cropLeft
        val ch = cropBottom - cropTop

        val planeSize = dstH * tensorW
        val offB = outOffset
        val offG = outOffset + planeSize
        val offR = outOffset + planeSize * 2

        val pureUpscale = dstW >= cw && dstH >= ch
        val scaleX = cw.toFloat() / dstW.toFloat()
        val scaleY = ch.toFloat() / dstH.toFloat()

        for (dy in 0 until dstH) {
            val rowOff = dy * tensorW
            for (dx in 0 until dstW) {
                val bVal: Float
                val gVal: Float
                val rVal: Float

                if (pureUpscale) {
                    val fx = (cropLeft + (dx + 0.5f) * scaleX - 0.5f)
                        .coerceIn(cropLeft.toFloat(), (cropRight - 1).toFloat())
                    val fy = (cropTop + (dy + 0.5f) * scaleY - 0.5f)
                        .coerceIn(cropTop.toFloat(), (cropBottom - 1).toFloat())
                    val x0 = floor(fx).toInt()
                    val y0 = floor(fy).toInt()
                    val x1 = min(x0 + 1, cropRight - 1)
                    val y1 = min(y0 + 1, cropBottom - 1)
                    val wx = fx - x0
                    val wy = fy - y0

                    val p00 = argb[y0 * srcW + x0]
                    val p10 = argb[y0 * srcW + x1]
                    val p01 = argb[y1 * srcW + x0]
                    val p11 = argb[y1 * srcW + x1]

                    val w00 = (1f - wx) * (1f - wy)
                    val w10 = wx * (1f - wy)
                    val w01 = (1f - wx) * wy
                    val w11 = wx * wy

                    bVal = (p00 and 0xFF) * w00 + (p10 and 0xFF) * w10 +
                        (p01 and 0xFF) * w01 + (p11 and 0xFF) * w11
                    gVal = ((p00 ushr 8) and 0xFF) * w00 + ((p10 ushr 8) and 0xFF) * w10 +
                        ((p01 ushr 8) and 0xFF) * w01 + ((p11 ushr 8) and 0xFF) * w11
                    rVal = ((p00 ushr 16) and 0xFF) * w00 + ((p10 ushr 16) and 0xFF) * w10 +
                        ((p01 ushr 16) and 0xFF) * w01 + ((p11 ushr 16) and 0xFF) * w11
                } else {
                    val rawSx0 = cropLeft + dx * scaleX
                    val rawSx1 = cropLeft + (dx + 1) * scaleX
                    val rawSy0 = cropTop + dy * scaleY
                    val rawSy1 = cropTop + (dy + 1) * scaleY

                    val sx0: Float
                    val sx1: Float
                    if (rawSx1 - rawSx0 < 1f) {
                        val cx = (rawSx0 + rawSx1) * 0.5f - 0.5f
                        sx0 = cx.coerceIn(cropLeft.toFloat(), (cropRight - 1).toFloat())
                        sx1 = (sx0 + 1f).coerceAtMost(cropRight.toFloat())
                    } else {
                        sx0 = rawSx0
                        sx1 = rawSx1
                    }

                    val sy0: Float
                    val sy1: Float
                    if (rawSy1 - rawSy0 < 1f) {
                        val cy = (rawSy0 + rawSy1) * 0.5f - 0.5f
                        sy0 = cy.coerceIn(cropTop.toFloat(), (cropBottom - 1).toFloat())
                        sy1 = (sy0 + 1f).coerceAtMost(cropBottom.toFloat())
                    } else {
                        sy0 = rawSy0
                        sy1 = rawSy1
                    }

                    val ix0 = floor(sx0).toInt().coerceIn(cropLeft, cropRight - 1)
                    val ix1 = (ceil(sx1).toInt() - 1).coerceIn(ix0, cropRight - 1)
                    val iy0 = floor(sy0).toInt().coerceIn(cropTop, cropBottom - 1)
                    val iy1 = (ceil(sy1).toInt() - 1).coerceIn(iy0, cropBottom - 1)

                    var sumB = 0f
                    var sumG = 0f
                    var sumR = 0f
                    var sumW = 0f
                    for (iy in iy0..iy1) {
                        val wy = min(sy1, (iy + 1).toFloat()) - max(sy0, iy.toFloat())
                        if (wy <= 0f) continue
                        val srcRowOff = iy * srcW
                        for (ix in ix0..ix1) {
                            val wx = min(sx1, (ix + 1).toFloat()) - max(sx0, ix.toFloat())
                            if (wx <= 0f) continue
                            val w = wx * wy
                            val px = argb[srcRowOff + ix]
                            sumB += (px and 0xFF) * w
                            sumG += ((px ushr 8) and 0xFF) * w
                            sumR += ((px ushr 16) and 0xFF) * w
                            sumW += w
                        }
                    }
                    val invW = if (sumW > 0f) 1f / sumW else 1f
                    bVal = sumB * invW
                    gVal = sumG * invW
                    rVal = sumR * invW
                }

                val idx = rowOff + dx
                when (mode) {
                    TensorNormMode.DET -> {
                        out[offB + idx] = (bVal / 255f - DET_MEAN_BGR[0]) / DET_STD_BGR[0]
                        out[offG + idx] = (gVal / 255f - DET_MEAN_BGR[1]) / DET_STD_BGR[1]
                        out[offR + idx] = (rVal / 255f - DET_MEAN_BGR[2]) / DET_STD_BGR[2]
                    }

                    TensorNormMode.REC -> {
                        out[offB + idx] = (bVal / 255f - 0.5f) / 0.5f
                        out[offG + idx] = (gVal / 255f - 0.5f) / 0.5f
                        out[offR + idx] = (rVal / 255f - 0.5f) / 0.5f
                    }
                }
            }
            for (dx in dstW until tensorW) {
                val idx = rowOff + dx
                out[offB + idx] = 0f
                out[offG + idx] = 0f
                out[offR + idx] = 0f
            }
        }
    }
}

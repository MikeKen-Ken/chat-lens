package com.chatlens.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.chatlens.core.ocr.FrameOcrResult
import com.chatlens.core.ocr.OcrTextLine
import com.chatlens.core.ocr.ppocr.PpOcrEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Offline bundled Chinese+Latin OCR engine powered by PaddleOCR PP-OCRv6_small
 * running on ONNX Runtime.
 */
class LocalChatOcrEngine(context: Context) {

    private val appContext = context.applicationContext
    private val initLock = Any()

    @Volatile
    private var engine: PpOcrEngine? = null

    private fun obtainEngine(): PpOcrEngine {
        engine?.let { return it }
        synchronized(initLock) {
            engine?.let { return it }
            val detModel = appContext.assets.open(ASSET_DET).use { it.readBytes() }
            val recModel = appContext.assets.open(ASSET_REC).use { it.readBytes() }
            val dictLines = appContext.assets.open(ASSET_DICT).bufferedReader(Charsets.UTF_8).use { reader ->
                reader.readLines().map { it.trimEnd('\r') }
            }
            return PpOcrEngine(detModel, recModel, dictLines).also { engine = it }
        }
    }

    suspend fun warmUp() {
        withContext(Dispatchers.Default) {
            runCatching { obtainEngine().warmUp() }
        }
    }

    suspend fun recognize(
        bitmap: Bitmap,
        frameIndex: Int,
        excludeRect: Rect?,
    ): FrameOcrResult? = withContext(Dispatchers.Default) {
        runCatching {
            if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return@runCatching null
            val wPx = bitmap.width
            val hPx = bitmap.height
            val pixels = IntArray(wPx * hPx)
            bitmap.getPixels(pixels, 0, wPx, 0, 0, wPx, hPx)

            val w = wPx.toFloat()
            val h = hPx.toFloat()
            val expandedExclude = excludeRect?.let {
                Rect(
                    (it.left - 24).coerceAtLeast(0),
                    (it.top - 16).coerceAtLeast(0),
                    (it.right + 24).coerceAtMost(wPx),
                    (it.bottom + 16).coerceAtMost(hPx),
                )
            }

            val recognized = obtainEngine().recognize(pixels, wPx, hPx)
            val lines = mutableListOf<OcrTextLine>()
            for (item in recognized) {
                val box = item.box
                if (expandedExclude != null) {
                    val cx = (box.left + box.right) / 2
                    val cy = (box.top + box.bottom) / 2
                    if (expandedExclude.contains(cx, cy)) continue
                }
                lines.add(
                    OcrTextLine(
                        text = item.text,
                        leftRatio = (box.left / w).coerceIn(0f, 1f),
                        topRatio = (box.top / h).coerceIn(0f, 1f),
                        rightRatio = (box.right / w).coerceIn(0f, 1f),
                        bottomRatio = (box.bottom / h).coerceIn(0f, 1f),
                    ),
                )
            }
            FrameOcrResult(frameIndex = frameIndex, lines = lines)
        }.getOrNull()
    }

    fun close() {
        synchronized(initLock) {
            runCatching { engine?.close() }
            engine = null
        }
    }

    companion object {
        private const val ASSET_DET = "ocr/ppocrv6_small_det.onnx"
        private const val ASSET_REC = "ocr/ppocrv6_small_rec.onnx"
        private const val ASSET_DICT = "ocr/ppocrv6_dict.txt"
    }
}

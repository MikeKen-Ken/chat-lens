package com.chatlens.app.capture

import android.graphics.Bitmap
import android.graphics.Rect
import com.chatlens.core.ocr.FrameOcrResult
import com.chatlens.core.ocr.OcrTextLine
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Offline bundled Chinese+Latin OCR engine powered by Google ML Kit.
 * Does not require Google Play Services and runs on the full-resolution screenshot bitmap.
 */
class LocalChatOcrEngine {

    @Volatile
    private var warmed = false

    private val recognizer: TextRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    suspend fun warmUp() {
        if (warmed) return
        runCatching {
            val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            try {
                bmp.eraseColor(0xFFFFFFFF.toInt())
                suspendCancellableCoroutine<Unit> { cont ->
                    val input = InputImage.fromBitmap(bmp, 0)
                    recognizer.process(input)
                        .addOnSuccessListener {
                            if (cont.isActive) cont.resume(Unit)
                        }
                        .addOnFailureListener {
                            if (cont.isActive) cont.resume(Unit)
                        }
                }
            } finally {
                if (!bmp.isRecycled) {
                    bmp.recycle()
                }
                warmed = true
            }
        }
    }

    suspend fun recognize(
        bitmap: Bitmap,
        frameIndex: Int,
        excludeRect: Rect?,
    ): FrameOcrResult? = runCatching {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return@runCatching null
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        val expandedExclude = excludeRect?.let {
            Rect(
                (it.left - 24).coerceAtLeast(0),
                (it.top - 16).coerceAtLeast(0),
                (it.right + 24).coerceAtMost(bitmap.width),
                (it.bottom + 16).coerceAtMost(bitmap.height),
            )
        }

        val visionText = suspendCancellableCoroutine<Text?> { cont ->
            val input = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(input)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume(null)
                }
        } ?: return@runCatching null

        val lines = mutableListOf<OcrTextLine>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val text = line.text.trim()
                if (text.isEmpty()) continue
                val box = line.boundingBox ?: continue
                if (expandedExclude != null) {
                    val cx = box.centerX()
                    val cy = box.centerY()
                    if (expandedExclude.contains(cx, cy)) continue
                }
                lines.add(
                    OcrTextLine(
                        text = text,
                        leftRatio = (box.left / w).coerceIn(0f, 1f),
                        topRatio = (box.top / h).coerceIn(0f, 1f),
                        rightRatio = (box.right / w).coerceIn(0f, 1f),
                        bottomRatio = (box.bottom / h).coerceIn(0f, 1f),
                    ),
                )
            }
        }
        FrameOcrResult(frameIndex = frameIndex, lines = lines)
    }.getOrNull()

    fun close() {
        runCatching { recognizer.close() }
    }
}

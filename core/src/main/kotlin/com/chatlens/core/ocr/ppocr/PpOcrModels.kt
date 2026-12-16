package com.chatlens.core.ocr.ppocr

data class PpOcrConfig(
    val detMaxSideLen: Int = 1280,
    val detThresh: Float = 0.2f,
    val detBoxThresh: Float = 0.45f,
    val detUnclipRatio: Float = 1.4f,
    val detMinBoxSide: Int = 3,
    val maxCandidates: Int = 3000,
    val recImageHeight: Int = 48,
    val recMinWidth: Int = 320,
    val recMaxWidth: Int = 3200,
    val recBatchSize: Int = 6,
    val recMinScore: Float = 0.5f,
    val intraOpThreads: Int = 4,
)

/**
 * Axis-aligned bounding box in source image pixel coordinates ([right] and [bottom] exclusive).
 */
data class PpOcrBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

data class PpOcrLine(
    val text: String,
    val score: Float,
    val box: PpOcrBox,
)

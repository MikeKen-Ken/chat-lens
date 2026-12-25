package com.chatlens.core.ai

import kotlin.math.ceil

data class ContextBudgetEstimate(
    val estimatedInputTokens: Int,
    val estimatedPayloadBytes: Long,
    val modelContextLimitTokens: Int?,
    val warningMessage: String?,
) {
    val isOverBudgetWarning: Boolean
        get() = warningMessage != null
}

/**
 * Pure JVM estimator for multimodal vision payload size and approximate input token usage.
 * Helps warn users before sending large batches to small-context models (e.g. 8k / 32k).
 */
object RequestCostEstimator {
    private val MODEL_K_LIMIT_REGEX = Regex("""(?i)(?:^|[-_./\s])(\d{1,4})k(?:$|[-_./\s])""")

    fun estimate(
        frames: List<CapturedFrame>,
        imageDetailMode: ImageDetailMode,
        modelId: String,
        extraTextChars: Int = 0,
    ): ContextBudgetEstimate {
        var totalBase64Bytes = 0L
        var totalImageTokens = 0
        for (frame in frames) {
            totalBase64Bytes += frame.jpegBase64.length.toLong()
            totalImageTokens += estimateFrameTokens(frame.width, frame.height, imageDetailMode)
        }
        val basePromptTokens = 550 + (extraTextChars.coerceAtLeast(0) / 2)
        val estimatedTokens = totalImageTokens + basePromptTokens
        val estimatedPayloadBytes = totalBase64Bytes + 4096L + (extraTextChars.coerceAtLeast(0) * 3L)
        val limit = inferContextLimitTokens(modelId)

        val warning = when {
            limit != null && estimatedTokens > (limit * 0.85f).toInt() ->
                "预计约 ${formatTokens(estimatedTokens)} tokens，接近或超出模型 ${limit / 1000}k 上下文上限，建议切换「标准省流」或减少屏数。"
            estimatedTokens > 24_000 ->
                "预计约 ${formatTokens(estimatedTokens)} tokens（${formatPayloadSize(estimatedPayloadBytes)}），建议确认是否需高清精读。"
            else -> null
        }

        return ContextBudgetEstimate(
            estimatedInputTokens = estimatedTokens,
            estimatedPayloadBytes = estimatedPayloadBytes,
            modelContextLimitTokens = limit,
            warningMessage = warning,
        )
    }

    internal fun estimateFrameTokens(
        width: Int,
        height: Int,
        imageDetailMode: ImageDetailMode,
    ): Int {
        if (width <= 0 || height <= 0) return 512
        return when (imageDetailMode) {
            ImageDetailMode.STANDARD -> 512
            ImageDetailMode.HIGH -> {
                val maxSide = maxOf(width, height).toDouble()
                val scale = if (maxSide > 1560.0) 1560.0 / maxSide else 1.0
                val scaledW = (width * scale).coerceAtLeast(1.0)
                val scaledH = (height * scale).coerceAtLeast(1.0)
                val tilesX = ceil(scaledW / 512.0).toInt().coerceAtLeast(1)
                val tilesY = ceil(scaledH / 512.0).toInt().coerceAtLeast(1)
                85 + tilesX * tilesY * 170
            }
        }
    }

    internal fun inferContextLimitTokens(modelId: String): Int? {
        val m = MODEL_K_LIMIT_REGEX.find(modelId.trim()) ?: return null
        val k = m.groupValues[1].toIntOrNull() ?: return null
        return if (k in 4..2048) k * 1000 else null
    }

    fun formatTokens(tokens: Int): String =
        if (tokens >= 1000) String.format(java.util.Locale.US, "%.1fk", tokens / 1000.0) else "$tokens"

    fun formatPayloadSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes B"
    }
}

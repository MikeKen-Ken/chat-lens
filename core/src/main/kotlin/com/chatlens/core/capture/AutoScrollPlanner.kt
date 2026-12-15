package com.chatlens.core.capture

enum class CaptureMode(val id: String) {
    AUTO_SCROLL("auto"),
    MANUAL("manual"),
    ;

    companion object {
        fun byId(id: String?): CaptureMode = entries.firstOrNull { it.id == id } ?: AUTO_SCROLL
    }
}

data class AutoScrollConfig(
    val maxFrames: Int = 12,
    val noMovementMad: Float = 0.012f,
    val maxConsecutiveNoMovement: Int = 2,
) {
    init {
        require(maxFrames >= 1)
        require(noMovementMad in 0f..1f)
        require(maxConsecutiveNoMovement >= 1)
    }
}

enum class AutoStep {
    CAPTURE,
    SWIPE_AGAIN,
    FINISH_REACHED_END,
    FINISH_FULL,
}

/**
 * Deterministic decision engine for automatic long-screenshot scrolling.
 * Tracks consecutive unchanged screens after swipe gestures to detect reaching top/end.
 */
class AutoScrollPlanner(
    val config: AutoScrollConfig = AutoScrollConfig(),
) {
    private var consecutiveNoMovement = 0

    fun afterSwipe(
        settled: FrameFingerprint,
        lastCaptured: FrameFingerprint,
        capturedCount: Int,
    ): AutoStep {
        if (settled.minAlignedDiff(lastCaptured, 2) <= config.noMovementMad) {
            consecutiveNoMovement += 1
            return if (consecutiveNoMovement >= config.maxConsecutiveNoMovement) {
                AutoStep.FINISH_REACHED_END
            } else {
                AutoStep.SWIPE_AGAIN
            }
        }
        consecutiveNoMovement = 0
        return if (capturedCount >= config.maxFrames) {
            AutoStep.FINISH_FULL
        } else {
            AutoStep.CAPTURE
        }
    }

    fun reset() {
        consecutiveNoMovement = 0
    }
}

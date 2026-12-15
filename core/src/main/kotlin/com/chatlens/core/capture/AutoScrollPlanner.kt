package com.chatlens.core.capture

enum class CaptureMode(val id: String) {
    AUTO_SCROLL("auto"),
    MANUAL("manual"),
    ;

    companion object {
        fun byId(id: String?): CaptureMode = entries.firstOrNull { it.id == id } ?: AUTO_SCROLL
    }
}

enum class ScrollDirection(val id: String) {
    DOWN("down"), // 从上往下：手指上滑，逐屏截到更新的消息（默认）
    UP("up"),     // 从下往上：手指下滑，逐屏翻更早的历史
    ;

    companion object {
        fun byId(id: String?): ScrollDirection = entries.firstOrNull { it.id == id } ?: DOWN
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

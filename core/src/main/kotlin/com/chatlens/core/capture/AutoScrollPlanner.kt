package com.chatlens.core.capture

import kotlin.math.abs

enum class CaptureMode(val id: String) {
    AUTO_SCROLL("auto"),
    MANUAL("manual"),
    ;

    companion object {
        fun byId(id: String?): CaptureMode = entries.firstOrNull { it.id == id } ?: MANUAL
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
    val direction: ScrollDirection = ScrollDirection.DOWN,
    val noMovementMad: Float = 0.028f,
    val noMovementChangedCellRatio: Float = 0.08f,
    val noMovementEdgeBandRatio: Float = 0.14f,
    val shiftMatchMaxMad: Float = 0.045f,
    val minScrollRows: Int = 2,
    val partialScrollFraction: Float = 0.30f,
    val maxConsecutiveNoMovement: Int = if (direction == ScrollDirection.DOWN) 1 else 2,
) {
    init {
        require(maxFrames >= 1)
        require(noMovementMad in 0f..1f)
        require(noMovementChangedCellRatio in 0f..1f)
        require(noMovementEdgeBandRatio in 0f..1f)
        require(shiftMatchMaxMad in 0f..1f)
        require(minScrollRows >= 1)
        require(partialScrollFraction in 0f..1f)
        require(maxConsecutiveNoMovement >= 1)
    }
}

enum class AutoStep {
    CAPTURE,
    SWIPE_AGAIN,
    FINISH_REACHED_END,
    FINISH_FULL,
    FINISH_INTERRUPTED,
}

/**
 * Deterministic decision engine for automatic long-screenshot scrolling.
 * Combines directional vertical-shift verification, changed-cell ratios,
 * edge-band novelty, and historical frame loop detection to stop promptly at top/bottom.
 */
class AutoScrollPlanner(
    val config: AutoScrollConfig = AutoScrollConfig(),
) {
    private var consecutiveNoMovement = 0
    private var lastScrollWasPartial = false
    private val seenFingerprints = mutableListOf<FrameFingerprint>()

    fun seedInitial(frame: FrameFingerprint) {
        seenFingerprints.clear()
        seenFingerprints.add(frame)
    }

    fun shouldStopBeforeSwipe(capturedCount: Int): Boolean = capturedCount >= config.maxFrames

    fun afterSwipe(
        settled: FrameFingerprint,
        lastCaptured: FrameFingerprint,
        capturedCount: Int,
    ): AutoStep {
        if (seenFingerprints.isEmpty()) {
            seenFingerprints.add(lastCaptured)
        }

        val shiftMatch = settled.bestVerticalShift(lastCaptured)
        val expectedSign = if (config.direction == ScrollDirection.DOWN) 1 else -1
        val directedShift = shiftMatch?.let { it.shiftRows * expectedSign } ?: 0
        val rawMad = settled.meanAbsDiff(lastCaptured)
        val hasDirectionalScroll = shiftMatch != null &&
            rawMad > config.shiftMatchMaxMad &&
            shiftMatch.mad <= config.shiftMatchMaxMad &&
            directedShift >= config.minScrollRows

        val alignedMad = settled.minAlignedDiff(lastCaptured, 1)
        val metrics = settled.computeAlignmentMetrics(
            other = lastCaptured,
            maxRowShift = 1,
            cellDiffThreshold = 14,
        )
        val changedRatio = metrics.globalChangedRatio
        val edgeBandRatio = if (config.direction == ScrollDirection.DOWN) {
            metrics.bottomBandChangedRatio
        } else {
            metrics.topBandChangedRatio
        }

        val isStationary = !hasDirectionalScroll && (
            (alignedMad <= config.noMovementMad && edgeBandRatio < config.noMovementEdgeBandRatio) ||
                (changedRatio <= config.noMovementChangedCellRatio && edgeBandRatio < config.noMovementEdgeBandRatio) ||
                (
                    shiftMatch != null &&
                        abs(shiftMatch.shiftRows) < config.minScrollRows &&
                        changedRatio <= 0.14f &&
                        edgeBandRatio < config.noMovementEdgeBandRatio
                    )
            )

        val isLoopDuplicate = seenFingerprints.dropLast(1).any { prev ->
            settled.minAlignedDiff(prev, 1) <= config.noMovementMad &&
                settled.minAlignedChangedCellRatio(prev, maxRowShift = 1, cellDiffThreshold = 14) <=
                config.noMovementChangedCellRatio
        }

        if (isStationary || isLoopDuplicate) {
            consecutiveNoMovement += 1
            val effectiveLimit = if (lastScrollWasPartial || isLoopDuplicate) 1 else config.maxConsecutiveNoMovement
            return if (consecutiveNoMovement >= effectiveLimit) {
                AutoStep.FINISH_REACHED_END
            } else {
                AutoStep.SWIPE_AGAIN
            }
        }

        consecutiveNoMovement = 0
        lastScrollWasPartial = hasDirectionalScroll &&
            (directedShift.toFloat() / settled.height.toFloat() < config.partialScrollFraction)

        return if (capturedCount >= config.maxFrames) {
            AutoStep.FINISH_FULL
        } else {
            seenFingerprints.add(settled)
            AutoStep.CAPTURE
        }
    }

    fun reset() {
        consecutiveNoMovement = 0
        lastScrollWasPartial = false
        seenFingerprints.clear()
    }
}

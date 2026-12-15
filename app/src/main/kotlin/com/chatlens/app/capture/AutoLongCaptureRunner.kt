package com.chatlens.app.capture

import android.graphics.Rect
import com.chatlens.app.accessibility.ChatLensAccessibilityService
import com.chatlens.core.capture.AutoScrollConfig
import com.chatlens.core.capture.AutoScrollPlanner
import com.chatlens.core.capture.AutoStep
import com.chatlens.core.capture.ScrollDirection
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Drives automatic scrolling via [ChatLensAccessibilityService] while letting
 * [ScreenCaptureSession] capture each settled screen and restore chronological order at end.
 */
class AutoLongCaptureRunner(
    private val session: ScreenCaptureSession,
    private val service: ChatLensAccessibilityService,
    private val screenW: Int,
    private val screenH: Int,
    private val maxFrames: Int,
    private val direction: ScrollDirection,
    private val avoidRect: () -> Rect?,
    private val onStatus: (String) -> Unit,
) {
    private val planner = AutoScrollPlanner(
        AutoScrollConfig(
            maxFrames = maxFrames,
            direction = direction,
        ),
    )

    suspend fun run(): AutoStep {
        session.autoActive = true
        session.beginAutoBlock()
        try {
            onStatus("准备自动长截图…")
            val initialSettled = session.awaitSettledFingerprint()
            if (initialSettled == null) {
                onStatus("未获取到画面，请重试")
                session.markAutoReachedEnd()
                return AutoStep.FINISH_REACHED_END
            }

            val existingLast = session.lastCapturedFingerprint()
            var last = if (
                session.currentCapturedCount > 0 &&
                existingLast != null &&
                initialSettled.minAlignedDiff(existingLast, 1) <= 0.028f &&
                initialSettled.minAlignedChangedCellRatio(existingLast, maxRowShift = 1) <= 0.08f
            ) {
                existingLast
            } else {
                session.captureForAuto() ?: return AutoStep.FINISH_FULL
            }
            planner.seedInitial(last)

            val fromY = if (direction == ScrollDirection.DOWN) screenH * 0.74f else screenH * 0.24f
            val toY = if (direction == ScrollDirection.DOWN) screenH * 0.24f else screenH * 0.76f
            val swipingStatus = if (direction == ScrollDirection.DOWN) "正在自动下翻…" else "正在自动上翻…"
            val maxSwipeAttempts = (maxFrames * 2).coerceAtLeast(4)
            var swipeAttempts = 0

            while (swipeAttempts < maxSwipeAttempts) {
                swipeAttempts += 1
                val swipeX = chooseSafeSwipeX(fromY, toY)
                onStatus(swipingStatus)
                val swiped = service.swipeVertical(
                    x = swipeX,
                    fromY = fromY,
                    toY = toY,
                )
                if (!swiped) {
                    onStatus("无障碍手势失败，请检查无障碍开关")
                    session.markAutoReachedEnd()
                    return AutoStep.FINISH_REACHED_END
                }

                // Wait for Android 12+ overscroll stretch/spring animation to settle before probing.
                delay(280L)
                val settled = session.awaitSettledFingerprint() ?: run {
                    session.markAutoReachedEnd()
                    return AutoStep.FINISH_REACHED_END
                }

                when (planner.afterSwipe(settled, last, session.currentCapturedCount)) {
                    AutoStep.CAPTURE -> {
                        last = session.captureForAuto() ?: return AutoStep.FINISH_FULL
                    }
                    AutoStep.SWIPE_AGAIN -> {
                        // Retry swipe once in UP mode before confirming top reached.
                    }
                    AutoStep.FINISH_REACHED_END -> {
                        session.markAutoReachedEnd()
                        return AutoStep.FINISH_REACHED_END
                    }
                    AutoStep.FINISH_FULL -> return AutoStep.FINISH_FULL
                }
            }
            session.markAutoReachedEnd()
            return AutoStep.FINISH_REACHED_END
        } finally {
            session.endAutoBlock(reverse = direction == ScrollDirection.UP)
            session.autoActive = false
        }
    }

    private fun chooseSafeSwipeX(fromY: Float, toY: Float): Float {
        val defaultX = screenW * 0.50f
        val rect = avoidRect() ?: return defaultX
        val yMin = minOf(fromY, toY).roundToInt()
        val yMax = maxOf(fromY, toY).roundToInt()
        val overlapsVertically = rect.bottom >= yMin && rect.top <= yMax
        if (!overlapsVertically) return defaultX

        val pad = (screenW * 0.04f).roundToInt()
        fun intersectsX(x: Float): Boolean {
            val xi = x.roundToInt()
            return xi in (rect.left - pad)..(rect.right + pad)
        }
        if (!intersectsX(defaultX)) return defaultX
        val leftX = screenW * 0.25f
        if (!intersectsX(leftX)) return leftX
        val rightX = screenW * 0.75f
        if (!intersectsX(rightX)) return rightX
        return defaultX
    }
}

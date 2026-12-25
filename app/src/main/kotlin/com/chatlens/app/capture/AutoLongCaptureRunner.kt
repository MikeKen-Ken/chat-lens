package com.chatlens.app.capture

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.PowerManager
import com.chatlens.app.accessibility.ChatLensAccessibilityService
import com.chatlens.core.capture.AutoScrollConfig
import com.chatlens.core.capture.AutoScrollPlanner
import com.chatlens.core.capture.AutoStep
import com.chatlens.core.capture.ForegroundAppGuard
import com.chatlens.core.capture.ForegroundGuardState
import com.chatlens.core.capture.ScrollDirection
import kotlinx.coroutines.delay
import kotlin.math.abs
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
    private val screenSizeProvider: () -> Pair<Int, Int> = { screenW to screenH },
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
            if (!isDeviceInteractiveAndUnlocked()) {
                onStatus("已锁屏或熄屏，自动长截图已中止")
                session.markAutoInterrupted()
                return AutoStep.FINISH_INTERRUPTED
            }
            onStatus("准备自动长截图…")
            val initialSettled = session.awaitSettledFingerprint()
            if (initialSettled == null) {
                onStatus("未获取到画面，请重试")
                session.markAutoInterrupted()
                return AutoStep.FINISH_INTERRUPTED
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
            val appGuard = ForegroundAppGuard(service.currentForegroundSnapshot(), service.packageName)
            if (checkSwitchedAway(appGuard)) {
                return AutoStep.FINISH_INTERRUPTED
            }

            val swipingStatus = if (direction == ScrollDirection.DOWN) "正在自动下翻…" else "正在自动上翻…"
            val maxSwipeAttempts = (maxFrames * 2).coerceAtLeast(4)
            var swipeAttempts = 0

            while (swipeAttempts < maxSwipeAttempts) {
                if (planner.shouldStopBeforeSwipe(session.currentCapturedCount)) {
                    return AutoStep.FINISH_FULL
                }
                if (!isDeviceInteractiveAndUnlocked()) {
                    onStatus("已锁屏或熄屏，自动长截图已中止")
                    session.markAutoInterrupted()
                    return AutoStep.FINISH_INTERRUPTED
                }
                if (checkSwitchedAway(appGuard)) {
                    return AutoStep.FINISH_INTERRUPTED
                }
                val (curW, curH) = screenSizeProvider()
                if (curW <= 0 || curH <= 0) {
                    onStatus("屏幕尺寸异常，自动长截图已中止")
                    session.markAutoInterrupted()
                    return AutoStep.FINISH_INTERRUPTED
                }
                val fromY = if (direction == ScrollDirection.DOWN) curH * 0.74f else curH * 0.24f
                val toY = if (direction == ScrollDirection.DOWN) curH * 0.24f else curH * 0.76f
                val swipeX = chooseSafeSwipeX(curW, fromY, toY)
                if (swipeX == null) {
                    onStatus("悬浮窗遮挡滑动区域，自动长截图已中止")
                    session.markAutoInterrupted()
                    return AutoStep.FINISH_INTERRUPTED
                }

                swipeAttempts += 1
                onStatus(swipingStatus)
                val swiped = service.swipeVertical(
                    x = swipeX,
                    fromY = fromY,
                    toY = toY,
                )
                if (!swiped) {
                    val hint = if (ChatLensAccessibilityService.isConnected()) {
                        "自动采屏已由你或系统手势打断，已保留 ${session.currentCapturedCount} 屏"
                    } else {
                        "无障碍手势失败，请检查无障碍开关"
                    }
                    onStatus(hint)
                    session.markAutoInterrupted()
                    return AutoStep.FINISH_INTERRUPTED
                }

                // Wait for Android 12+ overscroll stretch/spring animation to settle before probing.
                delay(280L)
                if (!isDeviceInteractiveAndUnlocked()) {
                    onStatus("已锁屏或熄屏，自动长截图已中止")
                    session.markAutoInterrupted()
                    return AutoStep.FINISH_INTERRUPTED
                }
                if (checkSwitchedAway(appGuard)) {
                    return AutoStep.FINISH_INTERRUPTED
                }
                val settled = session.awaitSettledFingerprint() ?: run {
                    session.markAutoInterrupted()
                    return AutoStep.FINISH_INTERRUPTED
                }
                if (checkSwitchedAway(appGuard)) {
                    return AutoStep.FINISH_INTERRUPTED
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
                    AutoStep.FINISH_INTERRUPTED -> {
                        session.markAutoInterrupted()
                        return AutoStep.FINISH_INTERRUPTED
                    }
                }
            }
            session.markAutoReachedEnd()
            return AutoStep.FINISH_REACHED_END
        } finally {
            session.endAutoBlock(reverse = direction == ScrollDirection.UP)
            session.autoActive = false
        }
    }

    private fun checkSwitchedAway(appGuard: ForegroundAppGuard): Boolean {
        if (appGuard.check(service.currentForegroundSnapshot()) == ForegroundGuardState.SWITCHED_AWAY) {
            onStatus("检测到切换应用或弹窗，自动长截图已中止")
            session.markAutoInterrupted()
            return true
        }
        return false
    }

    private fun isDeviceInteractiveAndUnlocked(): Boolean {
        val pm = service.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) return false
        val km = service.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km != null && km.isKeyguardLocked) return false
        return true
    }

    private fun chooseSafeSwipeX(curW: Int, fromY: Float, toY: Float): Float? {
        val w = curW.toFloat()
        val defaultX = w * 0.50f
        val rect = avoidRect() ?: return defaultX
        val yMin = minOf(fromY, toY).roundToInt()
        val yMax = maxOf(fromY, toY).roundToInt()
        val overlapsVertically = rect.bottom >= yMin && rect.top <= yMax
        if (!overlapsVertically) return defaultX

        val pad = (w * 0.04f).roundToInt()
        fun intersectsX(x: Float): Boolean {
            val xi = x.roundToInt()
            return xi in (rect.left - pad)..(rect.right + pad)
        }

        val candidates = listOf(defaultX, w * 0.25f, w * 0.75f, w * 0.12f, w * 0.88f)
        candidates.firstOrNull { !intersectsX(it) }?.let { return it }

        val edgeMargin = w * 0.06f
        val safeLeft = edgeMargin.coerceIn(0f, w)
        val safeRight = (w - edgeMargin).coerceIn(0f, w)
        val rectCenterX = (rect.left + rect.right) / 2f
        val farthest = if (abs(safeLeft - rectCenterX) >= abs(safeRight - rectCenterX)) {
            safeLeft
        } else {
            safeRight
        }
        return if (!intersectsX(farthest)) farthest else null
    }
}

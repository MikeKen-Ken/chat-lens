package com.chatlens.core.capture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.random.Random

class AutoScrollPlannerTest {

    private fun frame(seed: Int, width: Int = 24, height: Int = 40): FrameFingerprint {
        val rng = Random(seed * 997 + 13)
        return FrameFingerprint(width, height, ByteArray(width * height) { rng.nextInt(256).toByte() })
    }

    @Test
    fun returnsCaptureWhenScreenMovedAndBelowMaxFrames() {
        val planner = AutoScrollPlanner(AutoScrollConfig(maxFrames = 5, maxConsecutiveNoMovement = 2))
        val f1 = frame(1)
        val f2 = frame(2)

        assertEquals(AutoStep.CAPTURE, planner.afterSwipe(settled = f2, lastCaptured = f1, capturedCount = 1))
    }

    @Test
    fun returnsSwipeAgainOnceThenFinishReachedEndAfterConsecutiveNoMovement() {
        val planner = AutoScrollPlanner(AutoScrollConfig(maxFrames = 5, maxConsecutiveNoMovement = 2))
        val f1 = frame(1)
        val f2 = frame(2)

        assertEquals(AutoStep.SWIPE_AGAIN, planner.afterSwipe(settled = f1, lastCaptured = f1, capturedCount = 1))
        assertEquals(AutoStep.FINISH_REACHED_END, planner.afterSwipe(settled = f1, lastCaptured = f1, capturedCount = 1))

        // Movement resets consecutive counter
        assertEquals(AutoStep.CAPTURE, planner.afterSwipe(settled = f2, lastCaptured = f1, capturedCount = 2))
        assertEquals(AutoStep.SWIPE_AGAIN, planner.afterSwipe(settled = f2, lastCaptured = f2, capturedCount = 2))
        planner.reset()
        assertEquals(AutoStep.SWIPE_AGAIN, planner.afterSwipe(settled = f2, lastCaptured = f2, capturedCount = 2))
    }

    @Test
    fun returnsFinishFullWhenMovedScreenHitsMaxFramesCap() {
        val planner = AutoScrollPlanner(AutoScrollConfig(maxFrames = 3))
        val f1 = frame(1)
        val f2 = frame(2)

        assertEquals(AutoStep.FINISH_FULL, planner.afterSwipe(settled = f2, lastCaptured = f1, capturedCount = 3))
    }

    @Test
    fun captureModeByIdFallsBackToAutoScroll() {
        assertEquals(CaptureMode.AUTO_SCROLL, CaptureMode.byId("auto"))
        assertEquals(CaptureMode.MANUAL, CaptureMode.byId("manual"))
        assertEquals(CaptureMode.AUTO_SCROLL, CaptureMode.byId("unknown"))
        assertEquals(CaptureMode.AUTO_SCROLL, CaptureMode.byId(null))
    }

    @Test
    fun scrollDirectionByIdFallsBackToDown() {
        assertEquals(ScrollDirection.DOWN, ScrollDirection.byId("down"))
        assertEquals(ScrollDirection.UP, ScrollDirection.byId("up"))
        assertEquals(ScrollDirection.DOWN, ScrollDirection.byId("x"))
        assertEquals(ScrollDirection.DOWN, ScrollDirection.byId(null))
    }
}

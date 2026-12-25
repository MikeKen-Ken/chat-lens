package com.chatlens.core.capture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.random.Random

class AutoScrollPlannerTest {

    private fun frame(seed: Int, width: Int = 24, height: Int = 40): FrameFingerprint {
        val rng = Random(seed * 997 + 13)
        return FrameFingerprint(width, height, ByteArray(width * height) { rng.nextInt(256).toByte() })
    }

    private fun shiftedUpFrame(
        base: FrameFingerprint,
        upwardRows: Int,
        newSeed: Int,
    ): FrameFingerprint {
        val rng = Random(newSeed * 31337 + 7)
        val w = base.width
        val h = base.height
        val out = ByteArray(base.luma.size)
        for (y in 0 until h) {
            val srcY = y + upwardRows
            for (x in 0 until w) {
                out[y * w + x] = if (srcY in 0 until h) {
                    base.luma[srcY * w + x]
                } else {
                    rng.nextInt(256).toByte()
                }
            }
        }
        return FrameFingerprint(w, h, out)
    }

    @Test
    fun returnsCaptureWhenScreenMovedAndBelowMaxFrames() {
        val planner = AutoScrollPlanner(AutoScrollConfig(maxFrames = 5, direction = ScrollDirection.DOWN))
        val f1 = frame(1)
        val f2 = frame(2)
        planner.seedInitial(f1)

        assertEquals(AutoStep.CAPTURE, planner.afterSwipe(settled = f2, lastCaptured = f1, capturedCount = 1))
    }

    @Test
    fun downDirectionStopsImmediatelyOnFirstStationarySwipe() {
        val planner = AutoScrollPlanner(AutoScrollConfig(maxFrames = 5, direction = ScrollDirection.DOWN))
        val f1 = frame(1)
        val f2 = frame(2)
        planner.seedInitial(f1)

        assertEquals(AutoStep.CAPTURE, planner.afterSwipe(settled = f2, lastCaptured = f1, capturedCount = 1))
        assertEquals(AutoStep.FINISH_REACHED_END, planner.afterSwipe(settled = f2, lastCaptured = f2, capturedCount = 2))
    }

    @Test
    fun downDirectionStopsWhenBottomHasMinorAnimatedNoiseOrStickerJitter() {
        val planner = AutoScrollPlanner(AutoScrollConfig(maxFrames = 5, direction = ScrollDirection.DOWN))
        val base = frame(11)
        planner.seedInitial(base)

        // Simulate minor animated emoji/clock noise (~5% cells changed by 24, MAD < 0.028)
        val noisy = base.luma.copyOf()
        val totalCells = base.width * base.height
        for (i in 0 until (totalCells / 20)) {
            val idx = i * 19
            if (idx < noisy.size) {
                val cur = noisy[idx].toInt() and 0xFF
                noisy[idx] = ((cur + 24) % 255).toByte()
            }
        }
        val slightlyNoisy = FrameFingerprint(base.width, base.height, noisy)

        assertEquals(
            AutoStep.FINISH_REACHED_END,
            planner.afterSwipe(settled = slightlyNoisy, lastCaptured = base, capturedCount = 1),
        )
    }

    @Test
    fun upDirectionRetriesOnceThenStopsAtTop() {
        val planner = AutoScrollPlanner(
            AutoScrollConfig(maxFrames = 5, direction = ScrollDirection.UP, maxConsecutiveNoMovement = 2),
        )
        val f1 = frame(1)
        val f2 = frame(2)
        planner.seedInitial(f1)

        assertEquals(AutoStep.SWIPE_AGAIN, planner.afterSwipe(settled = f1, lastCaptured = f1, capturedCount = 1))
        assertEquals(AutoStep.FINISH_REACHED_END, planner.afterSwipe(settled = f1, lastCaptured = f1, capturedCount = 1))

        // Movement resets consecutive counter
        assertEquals(AutoStep.CAPTURE, planner.afterSwipe(settled = f2, lastCaptured = f1, capturedCount = 2))
        assertEquals(AutoStep.SWIPE_AGAIN, planner.afterSwipe(settled = f2, lastCaptured = f2, capturedCount = 2))
        planner.reset()
        assertEquals(AutoStep.SWIPE_AGAIN, planner.afterSwipe(settled = f2, lastCaptured = f2, capturedCount = 2))
    }

    @Test
    fun partialScrollFollowedByNoMovementStopsImmediatelyEvenInUpMode() {
        val planner = AutoScrollPlanner(
            AutoScrollConfig(maxFrames = 6, direction = ScrollDirection.DOWN, maxConsecutiveNoMovement = 2),
        )
        val f1 = frame(21)
        planner.seedInitial(f1)

        // Small partial scroll (6 / 40 = 15% < 30%) -> captures the tail, marks partial
        val f2 = shiftedUpFrame(f1, upwardRows = 6, newSeed = 22)
        assertEquals(AutoStep.CAPTURE, planner.afterSwipe(settled = f2, lastCaptured = f1, capturedCount = 1))

        // Next swipe doesn't move -> stops immediately instead of swiping again
        assertEquals(AutoStep.FINISH_REACHED_END, planner.afterSwipe(settled = f2, lastCaptured = f2, capturedCount = 2))
    }

    @Test
    fun oscillationLoopBackToEarlierFrameTerminatesImmediately() {
        val planner = AutoScrollPlanner(
            AutoScrollConfig(maxFrames = 10, direction = ScrollDirection.UP, maxConsecutiveNoMovement = 2),
        )
        val f1 = frame(31)
        val f2 = frame(32)
        planner.seedInitial(f1)

        assertEquals(AutoStep.CAPTURE, planner.afterSwipe(settled = f2, lastCaptured = f1, capturedCount = 1))
        // Bounce back to f1 -> detected as loop duplicate and stops immediately
        assertEquals(AutoStep.FINISH_REACHED_END, planner.afterSwipe(settled = f1, lastCaptured = f2, capturedCount = 2))
    }

    @Test
    fun returnsFinishFullWhenMovedScreenHitsMaxFramesCap() {
        val planner = AutoScrollPlanner(AutoScrollConfig(maxFrames = 3))
        val f1 = frame(1)
        val f2 = frame(2)

        assertEquals(AutoStep.FINISH_FULL, planner.afterSwipe(settled = f2, lastCaptured = f1, capturedCount = 3))
        assertEquals(true, planner.shouldStopBeforeSwipe(3))
        assertEquals(false, planner.shouldStopBeforeSwipe(2))
    }

    @Test
    fun sparseBlankBackgroundWithMinorNoiseStopsInsteadOfFalseDirectionalScroll() {
        val planner = AutoScrollPlanner(AutoScrollConfig(maxFrames = 5, direction = ScrollDirection.DOWN))
        val w = 24
        val h = 40
        val baseLuma = ByteArray(w * h) { 245.toByte() }
        // Tiny sparse marker near middle-bottom
        baseLuma[20 * w + 5] = 200.toByte()
        baseLuma[20 * w + 6] = 200.toByte()
        val movedNoiseLuma = ByteArray(w * h) { 245.toByte() }
        movedNoiseLuma[17 * w + 5] = 200.toByte()
        movedNoiseLuma[17 * w + 6] = 200.toByte()
        val base = FrameFingerprint(w, h, baseLuma)
        val noisy = FrameFingerprint(w, h, movedNoiseLuma)
        planner.seedInitial(base)

        assertEquals(
            AutoStep.FINISH_REACHED_END,
            planner.afterSwipe(settled = noisy, lastCaptured = base, capturedCount = 1),
        )
    }

    @Test
    fun captureModeByIdFallsBackToManual() {
        assertEquals(CaptureMode.AUTO_SCROLL, CaptureMode.byId("auto"))
        assertEquals(CaptureMode.MANUAL, CaptureMode.byId("manual"))
        assertEquals(CaptureMode.MANUAL, CaptureMode.byId("unknown"))
        assertEquals(CaptureMode.MANUAL, CaptureMode.byId(null))
    }

    @Test
    fun scrollDirectionByIdFallsBackToDown() {
        assertEquals(ScrollDirection.DOWN, ScrollDirection.byId("down"))
        assertEquals(ScrollDirection.UP, ScrollDirection.byId("up"))
        assertEquals(ScrollDirection.DOWN, ScrollDirection.byId("x"))
        assertEquals(ScrollDirection.DOWN, ScrollDirection.byId(null))
    }
}

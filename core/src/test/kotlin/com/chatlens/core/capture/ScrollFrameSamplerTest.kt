package com.chatlens.core.capture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

class ScrollFrameSamplerTest {

    private fun patternedFrame(seed: Int, width: Int = 24, height: Int = 40): FrameFingerprint {
        val rng = Random(seed * 1009 + 17)
        val bytes = ByteArray(width * height) { rng.nextInt(256).toByte() }
        return FrameFingerprint(width, height, bytes)
    }

    private fun shiftedVertical(frame: FrameFingerprint, rowShift: Int): FrameFingerprint {
        val out = ByteArray(frame.luma.size)
        for (y in 0 until frame.height) {
            val srcY = (y - rowShift).coerceIn(0, frame.height - 1)
            for (x in 0 until frame.width) {
                out[y * frame.width + x] = frame.luma[srcY * frame.width + x]
            }
        }
        return FrameFingerprint(frame.width, frame.height, out)
    }

    @Test
    fun capturesFirstFrameImmediatelyThenSkipsDuringFastScrollAndCapturesWhenSettled() {
        val sampler = ScrollFrameSampler()
        val page1 = patternedFrame(1)
        val midScroll = patternedFrame(2)
        val page2 = patternedFrame(3)

        val d0 = sampler.onProbe(page1, 0L)
        assertEquals(SampleDecision.Capture(CaptureReason.FIRST_FRAME, 1), d0)

        // User starts flinging: big diff -> skipped as IN_MOTION
        val d1 = sampler.onProbe(midScroll, 250L)
        assertEquals(SampleDecision.Skip(SkipReason.IN_MOTION), d1)

        // Still scrolling onto page2 -> first probe of page2 differs from midScroll -> IN_MOTION
        val d2 = sampler.onProbe(page2, 500L)
        assertEquals(SampleDecision.Skip(SkipReason.IN_MOTION), d2)

        // Finger stops on page2: 1st stable probe -> WAIT_SETTLE
        val d3 = sampler.onProbe(page2, 750L)
        assertEquals(SampleDecision.Skip(SkipReason.WAIT_SETTLE), d3)

        // 2nd stable probe (elapsed 1000ms >= 600ms cooldown) -> SETTLED_AFTER_SCROLL
        val d4 = sampler.onProbe(page2, 1000L)
        assertEquals(SampleDecision.Capture(CaptureReason.SETTLED_AFTER_SCROLL, 2), d4)
    }

    @Test
    fun deduplicatesWhenUserScrollsBackToPreviouslyCapturedPage() {
        val sampler = ScrollFrameSampler()
        val page1 = patternedFrame(10)
        val page2 = patternedFrame(20)

        assertTrue(sampler.onProbe(page1, 0L) is SampleDecision.Capture)

        // Scroll to page2 and settle
        sampler.onProbe(page2, 250L)
        sampler.onProbe(page2, 500L)
        assertTrue(sampler.onProbe(page2, 750L) is SampleDecision.Capture)

        // User scrolls back to page1 (even slightly shifted by 1 row) -> should be deduplicated
        val page1Shifted = shiftedVertical(page1, rowShift = 1)
        sampler.onProbe(page1Shifted, 1200L)
        sampler.onProbe(page1Shifted, 1450L)
        val decision = sampler.onProbe(page1Shifted, 1700L)
        assertEquals(SampleDecision.Skip(SkipReason.DUPLICATE_CONTENT), decision)
        assertEquals(2, sampler.capturedCount)
    }

    @Test
    fun continuousSlowScrollFallbackCapturesWithoutPause() {
        val sampler = ScrollFrameSampler(
            ScrollSamplerConfig(
                forcedCaptureWhileScrollingMs = 750L,
                minCaptureCooldownMs = 600L,
            ),
        )
        assertTrue(sampler.onProbe(patternedFrame(1), 0L) is SampleDecision.Capture)
        assertEquals(SampleDecision.Skip(SkipReason.IN_MOTION), sampler.onProbe(patternedFrame(2), 250L))
        assertEquals(SampleDecision.Skip(SkipReason.IN_MOTION), sampler.onProbe(patternedFrame(3), 500L))
        assertEquals(SampleDecision.Skip(SkipReason.IN_MOTION), sampler.onProbe(patternedFrame(4), 750L))

        // motionStartMs = 250L -> at 1000L motionDuration = 750ms -> fallback captures!
        val fallback = sampler.onProbe(patternedFrame(5), 1000L)
        assertEquals(SampleDecision.Capture(CaptureReason.CONTINUOUS_SCROLL_FALLBACK, 2), fallback)
    }

    @Test
    fun respectsSessionFrameCapAndAllowsManualForceWithinCap() {
        val sampler = ScrollFrameSampler(ScrollSamplerConfig(maxFramesPerSession = 2))
        assertTrue(sampler.onProbe(patternedFrame(1), 0L) is SampleDecision.Capture)
        assertEquals(
            SampleDecision.Capture(CaptureReason.MANUAL_FORCE, 2),
            sampler.requestManualCapture(patternedFrame(2), 100L),
        )
        assertEquals(
            SampleDecision.Skip(SkipReason.SESSION_FULL),
            sampler.onProbe(patternedFrame(3), 1000L),
        )
    }
}

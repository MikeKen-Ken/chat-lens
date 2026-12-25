package com.chatlens.core.capture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

    private fun realScrollFrame(
        base: FrameFingerprint,
        upwardShiftRows: Int,
        newSeed: Int,
    ): FrameFingerprint {
        val rng = Random(newSeed * 31337 + 7)
        val out = ByteArray(base.luma.size)
        val h = base.height
        val w = base.width
        for (y in 0 until h) {
            val srcY = y + upwardShiftRows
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
    fun continuousSlowScrollFallbackCapturesWithoutPause() {
        val sampler = ScrollFrameSampler(
            ScrollSamplerConfig(
                forcedCaptureWhileScrollingMs = 750L,
                minCaptureCooldownMs = 600L,
                allowCaptureWhileMoving = true,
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

    private fun lightChatFrame(
        width: Int = 24,
        height: Int = 40,
        bottomBubbleRows: Int = 0,
    ): FrameFingerprint {
        // Light gray WeChat-like background (#EDEDED ~= 237)
        val bytes = ByteArray(width * height) { 237.toByte() }
        // Existing top message bubble (white 255 with dark text cells 40)
        for (y in 4..8) {
            for (x in 3..15) {
                bytes[y * width + x] = if (y == 6 && x in 5..13) 40.toByte() else 255.toByte()
            }
        }
        // Optional new message near bottom (12% ~= 5 rows on a 40-row grid)
        if (bottomBubbleRows > 0) {
            val startY = (height - bottomBubbleRows).coerceAtLeast(0)
            for (y in startY until height) {
                for (x in 2..18) {
                    bytes[y * width + x] = if (y == startY + bottomBubbleRows / 2 && x in 4..16) {
                        35.toByte()
                    } else {
                        255.toByte()
                    }
                }
            }
        }
        return FrameFingerprint(width, height, bytes)
    }

    @Test
    fun capturesSmallBottomRegionUpdateEvenWhenGlobalMadIsWellBelowTwelvePercent() {
        val sampler = ScrollFrameSampler()
        val before = lightChatFrame(bottomBubbleRows = 0)
        val afterNewBottomMsg = lightChatFrame(bottomBubbleRows = 5) // ~12.5% height at bottom

        // Sanity check: global MAD on light chat UI is far below 0.12 (would previously be missed!)
        assertTrue(afterNewBottomMsg.minAlignedDiff(before) < 0.05f)

        assertEquals(SampleDecision.Capture(CaptureReason.FIRST_FRAME, 1), sampler.onProbe(before, 0L))
        // Settle on new bottom message
        sampler.onProbe(afterNewBottomMsg, 300L)
        sampler.onProbe(afterNewBottomMsg, 600L)
        val decision = sampler.onProbe(afterNewBottomMsg, 900L)
        assertEquals(SampleDecision.Capture(CaptureReason.SETTLED_AFTER_SCROLL, 2), decision)
    }

    @Test
    fun requestTailCaptureIfNovelCapturesTinyBottomMessageAndSkipsDuplicates() {
        val sampler = ScrollFrameSampler()
        val before = lightChatFrame(bottomBubbleRows = 0)
        val tinyBottomMsg = lightChatFrame(bottomBubbleRows = 2) // Just 1 short line (~5% height)

        assertEquals(SampleDecision.Capture(CaptureReason.FIRST_FRAME, 1), sampler.onProbe(before, 0L))

        // Identical frame should not be duplicated when tapping Summarize
        assertEquals(
            SampleDecision.Skip(SkipReason.DUPLICATE_CONTENT),
            sampler.requestTailCaptureIfNovel(before, 200L),
        )

        // Small newest message at bottom should be captured on Summarize
        assertEquals(
            SampleDecision.Capture(CaptureReason.TAIL_FINALIZE, 2),
            sampler.requestTailCaptureIfNovel(tinyBottomMsg, 400L),
        )

        // Re-finalizing same frame stays deduplicated
        assertEquals(
            SampleDecision.Skip(SkipReason.DUPLICATE_CONTENT),
            sampler.requestTailCaptureIfNovel(tinyBottomMsg, 600L),
        )
    }

    @Test
    fun defaultConfigSkipsContinuousMotionBeyondFallbackWindowToPreventGhosting() {
        val sampler = ScrollFrameSampler()
        assertTrue(sampler.onProbe(patternedFrame(1), 0L) is SampleDecision.Capture)
        assertEquals(SampleDecision.Skip(SkipReason.IN_MOTION), sampler.onProbe(patternedFrame(2), 250L))
        assertEquals(SampleDecision.Skip(SkipReason.IN_MOTION), sampler.onProbe(patternedFrame(3), 500L))
        assertEquals(SampleDecision.Skip(SkipReason.IN_MOTION), sampler.onProbe(patternedFrame(4), 750L))
        assertEquals(SampleDecision.Skip(SkipReason.IN_MOTION), sampler.onProbe(patternedFrame(5), 1000L))
        assertEquals(SampleDecision.Skip(SkipReason.IN_MOTION), sampler.onProbe(patternedFrame(6), 1250L))
        assertEquals(1, sampler.capturedCount)
    }

    @Test
    fun bestVerticalShiftDetectsPositiveAndNegativeRowShifts() {
        val base = patternedFrame(77)
        val shiftedUp10 = realScrollFrame(base, upwardShiftRows = 10, newSeed = 88)
        val shiftedDown10 = realScrollFrame(base, upwardShiftRows = -10, newSeed = 99)

        val upMatch = shiftedUp10.bestVerticalShift(base)
        assertEquals(10, upMatch?.shiftRows)
        assertTrue((upMatch?.mad ?: 1f) < 0.001f)

        val downMatch = shiftedDown10.bestVerticalShift(base)
        assertEquals(-10, downMatch?.shiftRows)
        assertTrue((downMatch?.mad ?: 1f) < 0.001f)
    }

    @Test
    fun skipsSmallScrollBelowMinimumNewContentFractionAndCapturesLargeScroll() {
        val sampler = ScrollFrameSampler()
        val page1 = patternedFrame(31)
        assertEquals(SampleDecision.Capture(CaptureReason.FIRST_FRAME, 1), sampler.onProbe(page1, 0L))

        // 10 / 40 = 25% new content (< 40%) -> settled frame should be skipped as DUPLICATE_CONTENT
        val smallScroll = realScrollFrame(page1, upwardShiftRows = 10, newSeed = 32)
        assertEquals(SampleDecision.Skip(SkipReason.IN_MOTION), sampler.onProbe(smallScroll, 250L))
        assertEquals(SampleDecision.Skip(SkipReason.WAIT_SETTLE), sampler.onProbe(smallScroll, 500L))
        assertEquals(SampleDecision.Skip(SkipReason.DUPLICATE_CONTENT), sampler.onProbe(smallScroll, 750L))

        // 13 / 40 = 32.5% new content (>= 30%) -> settled frame should now be captured (slow manual scroll)
        val mediumScroll = realScrollFrame(page1, upwardShiftRows = 13, newSeed = 33)
        assertEquals(SampleDecision.Skip(SkipReason.IN_MOTION), sampler.onProbe(mediumScroll, 1000L))
        assertEquals(SampleDecision.Skip(SkipReason.WAIT_SETTLE), sampler.onProbe(mediumScroll, 1250L))
        assertEquals(
            SampleDecision.Capture(CaptureReason.SETTLED_AFTER_SCROLL, 2),
            sampler.onProbe(mediumScroll, 1500L),
        )
    }

    @Test
    fun lumaStatsDetectsBlackAndFlatBlankFramesWithoutFalsePositivesOnChatPattern() {
        val black = FrameFingerprint(24, 40, ByteArray(24 * 40) { 0 })
        assertTrue(black.computeLumaStats().isLikelyBlankOrSecure)

        val flatWhite = FrameFingerprint(24, 40, ByteArray(24 * 40) { 250.toByte() })
        assertTrue(flatWhite.computeLumaStats().isLikelyBlankOrSecure)

        val chat = patternedFrame(42)
        assertFalse(chat.computeLumaStats().isLikelyBlankOrSecure)
    }
}

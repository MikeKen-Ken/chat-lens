package com.chatlens.core.capture

import kotlin.math.abs

/**
 * Tuning knobs for manual-scroll adaptive capture.
 *
 * Default behavior:
 * 1. Lightweight probe every 250ms (4 Hz) on a small central grayscale grid.
 * 2. Skip frames while the user is actively flinging/scrolling (diff > 4%) to avoid motion blur.
 * 3. Capture once the screen settles for 2 consecutive probes (~300-500ms) AND shows >= 40%
 *    new vertical scroll content (or >= 12% global/bottom novelty when no clean scroll shift matches).
 * 4. Optional fallback (disabled by default to avoid motion ghosting): when [allowCaptureWhileMoving]
 *    is true and the user slow-scrolls continuously for >= 750ms without pausing, capture a frame anyway.
 * 5. Hard throttle: at least 600ms between accepted frames, max 12 frames per session.
 */
data class ScrollSamplerConfig(
    val probeIntervalMs: Long = 250L,
    val motionThreshold: Float = 0.04f,
    val stableThreshold: Float = 0.015f,
    val stableProbeCount: Int = 2,
    val noveltyThreshold: Float = 0.12f,
    val noveltyCellDiffThreshold: Int = 14,
    val noveltyChangedCellRatio: Float = 0.14f,
    val bottomBandFraction: Float = 0.28f,
    val bottomBandChangedCellRatio: Float = 0.22f,
    val tailCaptureChangedCellRatio: Float = 0.08f,
    val minCaptureCooldownMs: Long = 600L,
    val forcedCaptureWhileScrollingMs: Long = 750L,
    val maxFramesPerSession: Int = 12,
    val duplicateRowShiftTolerance: Int = 2,
    val allowCaptureWhileMoving: Boolean = false,
    val shiftMatchMaxMad: Float = 0.035f,
    val minNewContentFraction: Float = 0.40f,
) {
    init {
        require(probeIntervalMs > 0)
        require(stableThreshold in 0f..motionThreshold)
        require(stableProbeCount >= 1)
        require(noveltyThreshold in 0f..1f)
        require(noveltyCellDiffThreshold in 1..255)
        require(noveltyChangedCellRatio in 0f..1f)
        require(bottomBandFraction in 0.05f..1f)
        require(bottomBandChangedCellRatio in 0f..1f)
        require(tailCaptureChangedCellRatio in 0f..1f)
        require(minCaptureCooldownMs >= 0)
        require(forcedCaptureWhileScrollingMs >= minCaptureCooldownMs)
        require(maxFramesPerSession >= 1)
        require(shiftMatchMaxMad in 0f..1f)
        require(minNewContentFraction in 0f..1f)
    }
}

enum class CaptureReason {
    FIRST_FRAME,
    SETTLED_AFTER_SCROLL,
    CONTINUOUS_SCROLL_FALLBACK,
    MANUAL_FORCE,
    TAIL_FINALIZE,
    AUTO_SCROLL,
}

enum class SkipReason {
    SESSION_FULL,
    COOLDOWN,
    IN_MOTION,
    WAIT_SETTLE,
    DUPLICATE_CONTENT,
}

sealed interface SampleDecision {
    data class Capture(val reason: CaptureReason, val capturedCount: Int) : SampleDecision
    data class Skip(val reason: SkipReason) : SampleDecision
}

/**
 * Stateful, deterministic sampler deciding when a probed screen frame should be encoded
 * and added to the current conversation capture batch.
 */
class ScrollFrameSampler(
    val config: ScrollSamplerConfig = ScrollSamplerConfig(),
) {
    private val capturedFingerprints = mutableListOf<FrameFingerprint>()
    private var previousProbe: FrameFingerprint? = null
    private var consecutiveStableProbes = 0
    private var motionStartMs: Long? = null
    private var lastCaptureMs: Long = Long.MIN_VALUE

    val capturedCount: Int
        get() = capturedFingerprints.size

    fun reset() {
        capturedFingerprints.clear()
        previousProbe = null
        consecutiveStableProbes = 0
        motionStartMs = null
        lastCaptureMs = Long.MIN_VALUE
    }

    fun onProbe(fingerprint: FrameFingerprint, timestampMs: Long): SampleDecision {
        if (capturedFingerprints.size >= config.maxFramesPerSession) {
            previousProbe = fingerprint
            return SampleDecision.Skip(SkipReason.SESSION_FULL)
        }

        if (capturedFingerprints.isEmpty()) {
            return commitCapture(fingerprint, timestampMs, CaptureReason.FIRST_FRAME)
        }

        val prev = previousProbe
        previousProbe = fingerprint

        val stepDiff = prev?.meanAbsDiff(fingerprint) ?: 0f
        val elapsedSinceLastCapture = timestampMs - lastCaptureMs

        if (stepDiff > config.motionThreshold) {
            consecutiveStableProbes = 0
            if (motionStartMs == null) {
                motionStartMs = timestampMs
            }
            if (config.allowCaptureWhileMoving) {
                val motionDuration = timestampMs - (motionStartMs ?: timestampMs)
                val canFallback = motionDuration >= config.forcedCaptureWhileScrollingMs &&
                    elapsedSinceLastCapture >= config.minCaptureCooldownMs
                if (canFallback && isNovel(fingerprint)) {
                    motionStartMs = timestampMs
                    return commitCapture(fingerprint, timestampMs, CaptureReason.CONTINUOUS_SCROLL_FALLBACK)
                }
            }
            return SampleDecision.Skip(SkipReason.IN_MOTION)
        }

        motionStartMs = null

        if (stepDiff <= config.stableThreshold) {
            consecutiveStableProbes += 1
        } else {
            // Mild transition between stable and fast motion; wait one more probe to settle cleanly.
            consecutiveStableProbes = 0
            return SampleDecision.Skip(SkipReason.WAIT_SETTLE)
        }

        if (consecutiveStableProbes < config.stableProbeCount) {
            return SampleDecision.Skip(SkipReason.WAIT_SETTLE)
        }

        if (elapsedSinceLastCapture < config.minCaptureCooldownMs) {
            return SampleDecision.Skip(SkipReason.COOLDOWN)
        }

        if (!isNovel(fingerprint)) {
            return SampleDecision.Skip(SkipReason.DUPLICATE_CONTENT)
        }

        return commitCapture(fingerprint, timestampMs, CaptureReason.SETTLED_AFTER_SCROLL)
    }

    fun requestManualCapture(fingerprint: FrameFingerprint, timestampMs: Long): SampleDecision {
        if (capturedFingerprints.size >= config.maxFramesPerSession) {
            previousProbe = fingerprint
            return SampleDecision.Skip(SkipReason.SESSION_FULL)
        }
        return commitCapture(fingerprint, timestampMs, CaptureReason.MANUAL_FORCE)
    }

    fun requestAutoCapture(fingerprint: FrameFingerprint, timestampMs: Long): SampleDecision {
        if (capturedFingerprints.size >= config.maxFramesPerSession) {
            previousProbe = fingerprint
            return SampleDecision.Skip(SkipReason.SESSION_FULL)
        }
        return commitCapture(fingerprint, timestampMs, CaptureReason.AUTO_SCROLL)
    }

    /**
     * Called right when the user taps "总结" so any small new messages at the bottom of the
     * current screen (even below normal auto-scroll novelty thresholds) are never missed.
     */
    fun requestTailCaptureIfNovel(fingerprint: FrameFingerprint, timestampMs: Long): SampleDecision {
        if (capturedFingerprints.size >= config.maxFramesPerSession) {
            previousProbe = fingerprint
            return SampleDecision.Skip(SkipReason.SESSION_FULL)
        }
        if (capturedFingerprints.isEmpty()) {
            return commitCapture(fingerprint, timestampMs, CaptureReason.FIRST_FRAME)
        }
        if (!isNovelForTailFinalize(fingerprint)) {
            previousProbe = fingerprint
            return SampleDecision.Skip(SkipReason.DUPLICATE_CONTENT)
        }
        return commitCapture(fingerprint, timestampMs, CaptureReason.TAIL_FINALIZE)
    }

    private fun isNovel(candidate: FrameFingerprint): Boolean {
        for (existing in capturedFingerprints) {
            if (!differsMeaningfully(candidate, existing)) {
                return false
            }
        }
        return true
    }

    private fun isNovelForTailFinalize(candidate: FrameFingerprint): Boolean {
        for (existing in capturedFingerprints) {
            if (differsMeaningfully(candidate, existing)) continue
            val globalRatio = candidate.minAlignedChangedCellRatio(
                other = existing,
                maxRowShift = config.duplicateRowShiftTolerance,
                cellDiffThreshold = config.noveltyCellDiffThreshold,
            )
            val bottomRatio = candidate.bottomBandMinAlignedChangedCellRatio(
                other = existing,
                bottomFraction = config.bottomBandFraction,
                maxRowShift = config.duplicateRowShiftTolerance,
                cellDiffThreshold = config.noveltyCellDiffThreshold,
            )
            if (globalRatio < config.tailCaptureChangedCellRatio &&
                bottomRatio < config.tailCaptureChangedCellRatio
            ) {
                return false
            }
        }
        return true
    }

    private fun differsMeaningfully(candidate: FrameFingerprint, existing: FrameFingerprint): Boolean {
        val shiftMatch = candidate.bestVerticalShift(existing)
        if (shiftMatch != null &&
            shiftMatch.mad <= config.shiftMatchMaxMad &&
            abs(shiftMatch.shiftRows) > config.duplicateRowShiftTolerance &&
            candidate.meanAbsDiff(existing) > config.shiftMatchMaxMad
        ) {
            return abs(shiftMatch.shiftRows).toFloat() / candidate.height.toFloat() >= config.minNewContentFraction
        }

        val diff = candidate.minAlignedDiff(existing, config.duplicateRowShiftTolerance)
        if (diff >= config.noveltyThreshold) return true

        val globalChangedRatio = candidate.minAlignedChangedCellRatio(
            other = existing,
            maxRowShift = config.duplicateRowShiftTolerance,
            cellDiffThreshold = config.noveltyCellDiffThreshold,
        )
        if (globalChangedRatio >= config.noveltyChangedCellRatio) return true

        val bottomChangedRatio = candidate.bottomBandMinAlignedChangedCellRatio(
            other = existing,
            bottomFraction = config.bottomBandFraction,
            maxRowShift = config.duplicateRowShiftTolerance,
            cellDiffThreshold = config.noveltyCellDiffThreshold,
        )
        return bottomChangedRatio >= config.bottomBandChangedCellRatio
    }

    private fun commitCapture(
        fingerprint: FrameFingerprint,
        timestampMs: Long,
        reason: CaptureReason,
    ): SampleDecision.Capture {
        capturedFingerprints.add(fingerprint)
        previousProbe = fingerprint
        consecutiveStableProbes = 0
        lastCaptureMs = timestampMs
        return SampleDecision.Capture(reason, capturedFingerprints.size)
    }
}

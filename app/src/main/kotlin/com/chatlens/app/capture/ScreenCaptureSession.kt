package com.chatlens.app.capture

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import com.chatlens.core.ai.CapturedFrame
import com.chatlens.core.ai.ImageDetailMode
import com.chatlens.core.capture.CaptureReason
import com.chatlens.core.capture.FrameFingerprint
import com.chatlens.core.capture.SampleDecision
import com.chatlens.core.capture.ScrollFrameSampler
import com.chatlens.core.capture.ScrollSamplerConfig
import com.chatlens.core.capture.SkipReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

data class CaptureProgress(
    val capturedCount: Int,
    val maxFrames: Int,
    val statusText: String,
    val justCaptured: Boolean,
)

data class FinalizeCaptureResult(
    val frames: List<CapturedFrame>,
    val tailAutoCaptured: Boolean,
)

/**
 * Owns a single MediaProjection + VirtualDisplay + ImageReader session and drives
 * [ScrollFrameSampler] in manual mode or supports [AutoLongCaptureRunner] in auto mode.
 */
class ScreenCaptureSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val config: ScrollSamplerConfig = ScrollSamplerConfig(),
    private val imageDetailMode: ImageDetailMode = ImageDetailMode.STANDARD,
    private val excludeOverlayRect: () -> Rect? = { null },
    private val cropSensitiveBars: Boolean = true,
    private val safeInsetsProvider: () -> Pair<Int, Int> = { 0 to 0 },
    private val maxSessionDurationMs: Long = DEFAULT_MAX_SESSION_DURATION_MS,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val onProgress: (CaptureProgress) -> Unit,
    private val onStoppedUnexpectedly: (String) -> Unit,
) {
    private val sampler = ScrollFrameSampler(config)
    private val capturedFrames = CopyOnWriteArrayList<CapturedFrame>()
    private val running = AtomicBoolean(false)
    private val probeLock = Any()
    private val encodeLock = Any()
    private var sessionGeneration: Long = 0L

    @Volatile
    var autoActive: Boolean = false

    @Volatile
    var autoReachedEnd: Boolean = false

    @Volatile
    var autoInterrupted: Boolean = false

    private var autoBlockStart: Int = -1

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var probeJob: Job? = null

    private var lastBitmap: Bitmap? = null
    private var lastFingerprint: FrameFingerprint? = null
    private var lastCapturedFp: FrameFingerprint? = null
    private var frameVersion: Long = 0L
    private var sessionStartedAtMs: Long = 0L
    private var lastFrameCapturedAtMs: Long = 0L

    fun start(
        resultCode: Int,
        data: Intent,
        startInAutoMode: Boolean = false,
    ): Boolean {
        if (!running.compareAndSet(false, true)) return false

        val (captureWidth, captureHeight) = resolvePhysicalScreenSize()
        val densityDpi = context.resources.displayMetrics.densityDpi

        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        var mp: MediaProjection? = null
        var callback: MediaProjection.Callback? = null
        var thread: HandlerThread? = null
        var reader: ImageReader? = null
        var display: VirtualDisplay? = null

        try {
            mp = manager.getMediaProjection(resultCode, data) ?: run {
                running.set(false)
                return false
            }

            thread = HandlerThread("ChatLensCapture").apply { start() }
            val handler = Handler(thread.looper)

            callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (stopAndReturnWasRunning()) {
                        onStoppedUnexpectedly("系统已结束录屏授权。")
                    }
                }
            }
            mp.registerCallback(callback, handler)

            reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
            display = mp.createVirtualDisplay(
                "ChatLensScrollCapture",
                captureWidth,
                captureHeight,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler,
            )
        } catch (_: Throwable) {
            cleanupResources(display, reader, mp, callback, thread)
            running.set(false)
            return false
        }

        var committed = false
        synchronized(probeLock) {
            if (!running.get()) {
                committed = false
            } else {
                projection = mp
                projectionCallback = callback
                imageReader = reader
                virtualDisplay = display
                handlerThread = thread

                sampler.reset()
                capturedFrames.clear()
                clearCachedFrameLocked()
                lastCapturedFp = null
                frameVersion = 0L
                val now = SystemClock.elapsedRealtime()
                sessionStartedAtMs = now
                lastFrameCapturedAtMs = now
                autoActive = startInAutoMode
                autoReachedEnd = false
                autoInterrupted = false
                autoBlockStart = -1

                probeJob = scope.launch(Dispatchers.Default) {
                    delay(350L)
                    while (isActive && running.get()) {
                        val timeoutReason = checkSessionTimeout()
                        if (timeoutReason != null) {
                            if (stopAndReturnWasRunning()) {
                                onStoppedUnexpectedly(timeoutReason)
                            }
                            return@launch
                        }
                        probeOnce(manualForce = false)
                        delay(config.probeIntervalMs)
                    }
                }
                committed = true
            }
        }
        if (!committed) {
            cleanupResources(display, reader, mp, callback, thread)
            return false
        }
        return true
    }

    fun captureManualNow() {
        if (!running.get()) return
        scope.launch(Dispatchers.Default) {
            probeOnce(manualForce = true)
        }
    }

    val currentCapturedCount: Int
        get() = capturedFrames.size

    fun lastCapturedFingerprint(): FrameFingerprint? = synchronized(probeLock) {
        lastCapturedFp
    }

    fun markAutoReachedEnd() {
        autoReachedEnd = true
    }

    fun markAutoInterrupted() {
        autoInterrupted = true
        autoReachedEnd = true
    }

    fun clearAutoInterrupted() {
        autoInterrupted = false
    }

    fun snapshotFrames(): List<CapturedFrame> = capturedFrames.toList()

    fun beginAutoBlock() {
        synchronized(probeLock) {
            autoBlockStart = capturedFrames.size
            autoReachedEnd = false
            autoInterrupted = false
        }
    }

    fun endAutoBlock(reverse: Boolean) {
        synchronized(probeLock) {
            val start = autoBlockStart
            if (start < 0 || start >= capturedFrames.size) {
                autoBlockStart = -1
                return
            }
            val list = capturedFrames.toMutableList()
            if (reverse) {
                list.subList(start, list.size).reverse()
            }
            val reindexed = list.mapIndexed { idx, frame -> frame.copy(index = idx + 1) }
            capturedFrames.clear()
            capturedFrames.addAll(reindexed)
            autoBlockStart = -1
        }
    }

    suspend fun awaitSettledFingerprint(
        timeoutMs: Long = 2000L,
        intervalMs: Long = 140L,
    ): FrameFingerprint? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var previous: FrameFingerprint? = null
        var previousVersion = -1L
        var stableCount = 0
        var latest: FrameFingerprint? = null

        while (running.get()) {
            var curVersion: Long
            latest = synchronized(probeLock) {
                refreshLatestFrameLocked()
                curVersion = frameVersion
                lastFingerprint
            }

            if (latest != null && previous != null) {
                val versionUnchanged = curVersion == previousVersion
                val tinyMad = latest.meanAbsDiff(previous) <= 0.008f
                val tinyCells = latest.minAlignedChangedCellRatio(previous, maxRowShift = 0) <= 0.025f
                if (versionUnchanged || (tinyMad && tinyCells)) {
                    stableCount += 1
                    if (stableCount >= 2) {
                        return latest
                    }
                } else {
                    stableCount = 0
                }
            } else {
                stableCount = 0
            }

            previous = latest
            previousVersion = curVersion
            if (SystemClock.elapsedRealtime() >= deadline) {
                return latest
            }
            delay(intervalMs)
        }
        return latest
    }

    fun captureForAuto(): FrameFingerprint? {
        synchronized(probeLock) {
            if (!running.get()) return null
            refreshLatestFrameLocked()
            val activeBitmap = lastBitmap ?: return null
            val activeFingerprint = lastFingerprint ?: return null
            if (activeBitmap.isRecycled) return null

            val now = SystemClock.elapsedRealtime()
            val decision = sampler.requestAutoCapture(activeFingerprint, now)
            if (decision is SampleDecision.Capture) {
                commitCapturedFrameLocked(
                    activeBitmap = activeBitmap,
                    activeFingerprint = activeFingerprint,
                    capturedCount = decision.capturedCount,
                    timestampMs = now,
                )
                onProgress(
                    CaptureProgress(
                        capturedCount = decision.capturedCount,
                        maxFrames = config.maxFramesPerSession,
                        statusText = "自动截第 ${decision.capturedCount} 屏",
                        justCaptured = true,
                    ),
                )
                return activeFingerprint
            }
            return null
        }
    }

    fun finalizeAndSnapshotFrames(): List<CapturedFrame> =
        finalizeAndSnapshotWithMeta().frames

    fun finalizeAndSnapshotWithMeta(): FinalizeCaptureResult = synchronized(encodeLock) {
        synchronized(probeLock) {
            var tailAdded = false
            if (running.get()) {
                refreshLatestFrameLocked()
                val activeBitmap = lastBitmap
                val activeFingerprint = lastFingerprint
                val lastFp = lastCapturedFp
                val redundantAtAutoEnd = autoReachedEnd &&
                    activeFingerprint != null &&
                    lastFp != null &&
                    activeFingerprint.minAlignedDiff(lastFp, 1) <= 0.025f &&
                    activeFingerprint.minAlignedChangedCellRatio(lastFp, maxRowShift = 1) <= 0.08f

                if (!autoInterrupted && !redundantAtAutoEnd && activeBitmap != null && activeFingerprint != null && !activeBitmap.isRecycled) {
                    val now = SystemClock.elapsedRealtime()
                    val decision = sampler.requestTailCaptureIfNovel(activeFingerprint, now)
                    if (decision is SampleDecision.Capture) {
                        commitCapturedFrameLocked(
                            activeBitmap = activeBitmap,
                            activeFingerprint = activeFingerprint,
                            capturedCount = decision.capturedCount,
                            timestampMs = now,
                        )
                        tailAdded = true
                    }
                }
            }
            FinalizeCaptureResult(
                frames = capturedFrames.toList(),
                tailAutoCaptured = tailAdded,
            )
        }
    }

    fun stop() {
        stopAndReturnWasRunning()
    }

    private fun stopAndReturnWasRunning(): Boolean {
        if (!running.compareAndSet(true, false)) return false
        val jobToCancel = synchronized(probeLock) {
            val j = probeJob
            probeJob = null
            j
        }
        jobToCancel?.cancel()
        synchronized(probeLock) {
            val display = virtualDisplay
            val reader = imageReader
            val mp = projection
            val cb = projectionCallback
            val thread = handlerThread
            virtualDisplay = null
            imageReader = null
            projection = null
            projectionCallback = null
            handlerThread = null

            cleanupResources(display, reader, mp, cb, thread)

            clearCachedFrameLocked()
            sessionGeneration += 1L
            lastCapturedFp = null
            capturedFrames.clear()
            sampler.reset()
            frameVersion = 0L
            autoActive = false
            autoReachedEnd = false
            autoInterrupted = false
            autoBlockStart = -1
            sessionStartedAtMs = 0L
            lastFrameCapturedAtMs = 0L
        }
        return true
    }

    private fun cleanupResources(
        display: VirtualDisplay?,
        reader: ImageReader?,
        mp: MediaProjection?,
        callback: MediaProjection.Callback?,
        thread: HandlerThread?,
    ) {
        runCatching { display?.release() }
        runCatching { reader?.close() }
        if (mp != null && callback != null) {
            runCatching { mp.unregisterCallback(callback) }
        }
        runCatching { mp?.stop() }
        runCatching { thread?.quitSafely() }
    }

    private fun checkSessionTimeout(): String? {
        val (started, lastNew) = synchronized(probeLock) {
            sessionStartedAtMs to lastFrameCapturedAtMs
        }
        val now = SystemClock.elapsedRealtime()
        if (started > 0L && maxSessionDurationMs > 0L && now - started >= maxSessionDurationMs) {
            return "单次采集已达 10 分钟上限，已自动停止。"
        }
        if (lastNew > 0L && idleTimeoutMs > 0L && now - lastNew >= idleTimeoutMs) {
            return "已超过 3 分钟无新画面，已自动停止采集。"
        }
        return null
    }

    private fun clearCachedFrameLocked() {
        lastBitmap?.let { if (!it.isRecycled) it.recycle() }
        lastBitmap = null
        lastFingerprint = null
    }

    private data class PendingFrameEncode(
        val sessionGen: Long,
        val bitmapCopy: Bitmap,
        val fingerprint: FrameFingerprint,
        val capturedCount: Int,
        val timestampMs: Long,
        val safeTopPx: Int,
        val safeBottomPx: Int,
    )

    private fun prepareFrameEncodeLocked(
        activeBitmap: Bitmap,
        activeFingerprint: FrameFingerprint,
        capturedCount: Int,
        timestampMs: Long,
    ): PendingFrameEncode? {
        if (activeBitmap.isRecycled) return null
        val copy = runCatching {
            activeBitmap.copy(activeBitmap.config ?: Bitmap.Config.ARGB_8888, false)
        }.getOrNull() ?: return null
        val (safeTopPx, safeBottomPx) = if (cropSensitiveBars) {
            val raw = runCatching { safeInsetsProvider() }.getOrDefault(0 to 0)
            raw.first.coerceAtLeast(0) to raw.second.coerceAtLeast(0)
        } else {
            0 to 0
        }
        lastCapturedFp = activeFingerprint
        lastFrameCapturedAtMs = timestampMs
        return PendingFrameEncode(
            sessionGen = sessionGeneration,
            bitmapCopy = copy,
            fingerprint = activeFingerprint,
            capturedCount = capturedCount,
            timestampMs = timestampMs,
            safeTopPx = safeTopPx,
            safeBottomPx = safeBottomPx,
        )
    }

    private fun executeAndCommitFrameEncode(pending: PendingFrameEncode): Boolean {
        val (b64, size) = try {
            pending.bitmapCopy.encodeForVisionModel(
                maxLongEdge = imageDetailMode.maxLongEdge,
                jpegQuality = imageDetailMode.jpegQuality,
                cropSensitiveBars = cropSensitiveBars,
                safeTopPx = pending.safeTopPx,
                safeBottomPx = pending.safeBottomPx,
            )
        } finally {
            if (!pending.bitmapCopy.isRecycled) {
                pending.bitmapCopy.recycle()
            }
        }
        synchronized(probeLock) {
            if (!running.get() || sessionGeneration != pending.sessionGen) {
                return false
            }
            capturedFrames.add(
                CapturedFrame(
                    index = pending.capturedCount,
                    timestampMs = pending.timestampMs,
                    jpegBase64 = b64,
                    width = size.first,
                    height = size.second,
                ),
            )
            return true
        }
    }

    private fun commitCapturedFrameLocked(
        activeBitmap: Bitmap,
        activeFingerprint: FrameFingerprint,
        capturedCount: Int,
        timestampMs: Long,
    ) {
        val (safeTopPx, safeBottomPx) = if (cropSensitiveBars) {
            val raw = runCatching { safeInsetsProvider() }.getOrDefault(0 to 0)
            raw.first.coerceAtLeast(0) to raw.second.coerceAtLeast(0)
        } else {
            0 to 0
        }
        val (b64, size) = activeBitmap.encodeForVisionModel(
            maxLongEdge = imageDetailMode.maxLongEdge,
            jpegQuality = imageDetailMode.jpegQuality,
            cropSensitiveBars = cropSensitiveBars,
            safeTopPx = safeTopPx,
            safeBottomPx = safeBottomPx,
        )
        capturedFrames.add(
            CapturedFrame(
                index = capturedCount,
                timestampMs = timestampMs,
                jpegBase64 = b64,
                width = size.first,
                height = size.second,
            ),
        )
        lastCapturedFp = activeFingerprint
        lastFrameCapturedAtMs = timestampMs
    }

    private fun resolvePhysicalScreenSize(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val defaultDisplay = dm.getDisplay(Display.DEFAULT_DISPLAY)
            val wm = if (defaultDisplay != null) {
                val windowCtx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.createWindowContext(
                        defaultDisplay,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        null,
                    )
                } else {
                    context.createDisplayContext(defaultDisplay)
                        .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                }
                windowCtx.getSystemService(WindowManager::class.java)
            } else {
                context.getSystemService(WindowManager::class.java)
            }
            if (wm != null) {
                val bounds = wm.maximumWindowMetrics.bounds
                return bounds.width().coerceAtLeast(360) to bounds.height().coerceAtLeast(640)
            }
        }
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val realMetrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(realMetrics)
        return realMetrics.widthPixels.coerceAtLeast(360) to realMetrics.heightPixels.coerceAtLeast(640)
    }

    private fun refreshLatestFrameLocked() {
        val reader = imageReader ?: return
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            val freshBitmap = image.toTightBitmap()
            if (freshBitmap != null) {
                val prev = lastBitmap
                try {
                    val fp = freshBitmap.toChatFingerprint(excludeRect = excludeOverlayRect())
                    lastBitmap = freshBitmap
                    lastFingerprint = fp
                    frameVersion += 1L
                    if (prev != null && prev !== freshBitmap && !prev.isRecycled) {
                        prev.recycle()
                    }
                } catch (t: Throwable) {
                    if (!freshBitmap.isRecycled) freshBitmap.recycle()
                    throw t
                }
            }
        } finally {
            image.close()
        }
    }

    private fun probeOnce(manualForce: Boolean) {
        var pendingEncode: PendingFrameEncode? = null
        var captureLabel: String? = null
        var skipHint: String? = null
        var skipCount = 0

        synchronized(probeLock) {
            if (!running.get()) return
            refreshLatestFrameLocked()
            if (!manualForce && (autoActive || autoInterrupted)) return

            val activeBitmap = lastBitmap ?: return
            val activeFingerprint = lastFingerprint ?: return
            if (activeBitmap.isRecycled) return

            val now = SystemClock.elapsedRealtime()
            val decision = if (manualForce) {
                sampler.requestManualCapture(activeFingerprint, now)
            } else {
                sampler.onProbe(activeFingerprint, now)
            }

            when (decision) {
                is SampleDecision.Capture -> {
                    pendingEncode = prepareFrameEncodeLocked(
                        activeBitmap = activeBitmap,
                        activeFingerprint = activeFingerprint,
                        capturedCount = decision.capturedCount,
                        timestampMs = now,
                    )
                    captureLabel = when (decision.reason) {
                        CaptureReason.FIRST_FRAME -> "已采首屏，请上下滑动聊天记录"
                        CaptureReason.SETTLED_AFTER_SCROLL -> "停顿已抓第 ${decision.capturedCount} 屏"
                        CaptureReason.CONTINUOUS_SCROLL_FALLBACK -> "连滑兜底第 ${decision.capturedCount} 屏"
                        CaptureReason.MANUAL_FORCE -> "手动补抓第 ${decision.capturedCount} 屏"
                        CaptureReason.TAIL_FINALIZE -> "补抓尾屏第 ${decision.capturedCount} 屏"
                        CaptureReason.AUTO_SCROLL -> "自动截第 ${decision.capturedCount} 屏"
                    }
                }

                is SampleDecision.Skip -> {
                    skipCount = capturedFrames.size
                    skipHint = when (decision.reason) {
                        SkipReason.IN_MOTION -> "滑动中，停顿即自动抓帧…"
                        SkipReason.WAIT_SETTLE -> "等待画面稳定…"
                        SkipReason.DUPLICATE_CONTENT -> "已读过该屏，继续滑动即可"
                        SkipReason.SESSION_FULL -> "已达 ${config.maxFramesPerSession} 屏上限，点「总结」"
                        SkipReason.COOLDOWN -> null
                    }
                }
            }
        }

        val pending = pendingEncode
        if (pending != null && captureLabel != null) {
            val committed = synchronized(encodeLock) {
                executeAndCommitFrameEncode(pending)
            }
            if (committed) {
                onProgress(CaptureProgress(pending.capturedCount, config.maxFramesPerSession, captureLabel, true))
            }
        } else if (skipHint != null) {
            onProgress(CaptureProgress(skipCount, config.maxFramesPerSession, skipHint, false))
        }
    }

    private fun Image.toTightBitmap(): Bitmap? {
        val plane = planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0 || width <= 0 || height <= 0) return null
        val rowPadding = rowStride - pixelStride * width
        if (rowPadding < 0) return null
        val paddedWidth = width + rowPadding / pixelStride
        if (paddedWidth < width) return null
        var padded: Bitmap? = null
        return try {
            val created = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            padded = created
            created.copyPixelsFromBuffer(buffer)
            if (paddedWidth == width) {
                padded = null
                created
            } else {
                Bitmap.createBitmap(created, 0, 0, width, height)
            }
        } finally {
            padded?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    companion object {
        const val DEFAULT_MAX_SESSION_DURATION_MS = 10L * 60L * 1000L
        const val DEFAULT_IDLE_TIMEOUT_MS = 3L * 60L * 1000L
    }
}

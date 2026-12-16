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
import com.chatlens.core.ai.RecognitionMode
import com.chatlens.core.capture.CaptureReason
import com.chatlens.core.capture.FrameFingerprint
import com.chatlens.core.capture.SampleDecision
import com.chatlens.core.capture.ScrollFrameSampler
import com.chatlens.core.capture.ScrollSamplerConfig
import com.chatlens.core.capture.SkipReason
import com.chatlens.core.ocr.FrameOcrResult
import com.chatlens.core.ocr.OcrTranscriptMerger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class CaptureProgress(
    val capturedCount: Int,
    val maxFrames: Int,
    val statusText: String,
    val justCaptured: Boolean,
)

data class FinalizedCaptureBatch(
    val frames: List<CapturedFrame>,
    val ocrTranscript: String,
)

/**
 * Owns a single MediaProjection + VirtualDisplay + ImageReader session, drives [ScrollFrameSampler]
 * in manual mode or supports [AutoLongCaptureRunner] in auto mode, and runs pipelined offline OCR.
 */
class ScreenCaptureSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val config: ScrollSamplerConfig = ScrollSamplerConfig(),
    private val imageDetailMode: ImageDetailMode = ImageDetailMode.STANDARD,
    private val recognitionMode: RecognitionMode = RecognitionMode.OCR_AND_VISION,
    private val ocrEngine: LocalChatOcrEngine? = null,
    private val excludeOverlayRect: () -> Rect? = { null },
    private val onProgress: (CaptureProgress) -> Unit,
    private val onStoppedUnexpectedly: (String) -> Unit,
) {
    private val sampler = ScrollFrameSampler(config)
    private val capturedFrames = CopyOnWriteArrayList<CapturedFrame>()
    private val capturedFrameIds = CopyOnWriteArrayList<Long>()
    private val ocrJobs = ConcurrentHashMap<Long, Deferred<FrameOcrResult?>>()
    private val ocrSemaphore = Semaphore(1)
    private val nextFrameId = AtomicLong(0L)
    private val running = AtomicBoolean(false)
    private val probeLock = Any()

    @Volatile
    var autoActive: Boolean = false

    @Volatile
    var autoReachedEnd: Boolean = false

    private var autoBlockStart: Int = -1

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var probeJob: Job? = null

    private var lastBitmap: Bitmap? = null
    private var lastFingerprint: FrameFingerprint? = null
    private var lastCapturedFp: FrameFingerprint? = null
    private var frameVersion: Long = 0L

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

            mp.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (running.get()) {
                            stop()
                            onStoppedUnexpectedly("系统已结束录屏授权。")
                        }
                    }
                },
                handler,
            )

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
            runCatching { display?.release() }
            runCatching { reader?.close() }
            runCatching { mp?.stop() }
            runCatching { thread?.quitSafely() }
            running.set(false)
            return false
        }

        projection = mp
        imageReader = reader
        virtualDisplay = display
        handlerThread = thread

        sampler.reset()
        capturedFrames.clear()
        capturedFrameIds.clear()
        cancelOcrJobs()
        clearCachedFrame()
        lastCapturedFp = null
        frameVersion = 0L
        autoActive = startInAutoMode
        autoReachedEnd = false
        autoBlockStart = -1

        probeJob = scope.launch(Dispatchers.Default) {
            delay(350L)
            while (isActive && running.get()) {
                probeOnce(manualForce = false)
                delay(config.probeIntervalMs)
            }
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

    fun snapshotFrames(): List<CapturedFrame> = capturedFrames.toList()

    fun beginAutoBlock() {
        synchronized(probeLock) {
            autoBlockStart = capturedFrames.size
            autoReachedEnd = false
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
            val idList = capturedFrameIds.toMutableList()
            if (reverse) {
                list.subList(start, list.size).reverse()
                idList.subList(start, idList.size).reverse()
            }
            val reindexed = list.mapIndexed { idx, frame -> frame.copy(index = idx + 1) }
            capturedFrames.clear()
            capturedFrames.addAll(reindexed)
            capturedFrameIds.clear()
            capturedFrameIds.addAll(idList)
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

    fun finalizeAndSnapshotFrames(): List<CapturedFrame> {
        synchronized(probeLock) {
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

                if (!redundantAtAutoEnd && activeBitmap != null && activeFingerprint != null && !activeBitmap.isRecycled) {
                    val now = SystemClock.elapsedRealtime()
                    val decision = sampler.requestTailCaptureIfNovel(activeFingerprint, now)
                    if (decision is SampleDecision.Capture) {
                        commitCapturedFrameLocked(
                            activeBitmap = activeBitmap,
                            activeFingerprint = activeFingerprint,
                            capturedCount = decision.capturedCount,
                            timestampMs = now,
                        )
                    }
                }
            }
        }
        return capturedFrames.toList()
    }

    suspend fun finalizeAndCollectBatch(): FinalizedCaptureBatch {
        val frames = finalizeAndSnapshotFrames()
        val transcript = if (frames.isEmpty()) "" else awaitOcrTranscript()
        return FinalizedCaptureBatch(
            frames = frames,
            ocrTranscript = transcript,
        )
    }

    suspend fun awaitOcrTranscript(timeoutMs: Long = 6500L): String {
        if (!recognitionMode.usesLocalOcr || ocrEngine == null || capturedFrames.isEmpty()) {
            return ""
        }

        val ids = synchronized(probeLock) { capturedFrameIds.toList() }
        val ocrResults = mutableListOf<FrameOcrResult>()
        withTimeoutOrNull(timeoutMs) {
            for ((idx, frameId) in ids.withIndex()) {
                val job = ocrJobs[frameId] ?: continue
                val res = runCatching { job.await() }.getOrNull()
                if (res != null) {
                    ocrResults.add(res.copy(frameIndex = idx + 1))
                }
            }
        }
        val merged = OcrTranscriptMerger.merge(ocrResults)
        return merged.formattedText
    }

    fun stop(cancelOcr: Boolean = true) {
        if (!running.compareAndSet(true, false)) return
        probeJob?.cancel()
        probeJob = null
        if (cancelOcr) {
            cancelOcrJobs()
        }
        synchronized(probeLock) {
            runCatching { virtualDisplay?.release() }
            runCatching { imageReader?.close() }
            runCatching { projection?.stop() }
            runCatching { handlerThread?.quitSafely() }
            virtualDisplay = null
            imageReader = null
            projection = null
            handlerThread = null
            lastBitmap?.recycle()
            lastBitmap = null
            lastFingerprint = null
            lastCapturedFp = null
        }
    }

    private fun clearCachedFrame() {
        synchronized(probeLock) {
            lastBitmap?.recycle()
            lastBitmap = null
            lastFingerprint = null
        }
    }

    fun cancelOcrJobs() {
        for (job in ocrJobs.values) {
            job.cancel()
        }
        ocrJobs.clear()
    }

    private fun commitCapturedFrameLocked(
        activeBitmap: Bitmap,
        activeFingerprint: FrameFingerprint,
        capturedCount: Int,
        timestampMs: Long,
    ) {
        val frameId = nextFrameId.incrementAndGet()
        val (b64, size) = activeBitmap.encodeForVisionModel(
            maxLongEdge = imageDetailMode.maxLongEdge,
            jpegQuality = imageDetailMode.jpegQuality,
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
        capturedFrameIds.add(frameId)
        lastCapturedFp = activeFingerprint
        enqueueOcrForBitmapLocked(frameId, activeBitmap)
    }

    private fun enqueueOcrForBitmapLocked(frameId: Long, bitmap: Bitmap) {
        val engine = ocrEngine ?: return
        if (!recognitionMode.usesLocalOcr || bitmap.isRecycled) return
        val copy = runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return
        val excludeRect = excludeOverlayRect()
        val deferred = scope.async(Dispatchers.Default) {
            try {
                ocrSemaphore.withPermit {
                    engine.recognize(copy, frameIndex = 0, excludeRect = excludeRect)
                }
            } finally {
                if (!copy.isRecycled) {
                    copy.recycle()
                }
            }
        }
        ocrJobs[frameId] = deferred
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
                lastBitmap?.recycle()
                lastBitmap = freshBitmap
                lastFingerprint = freshBitmap.toChatFingerprint(excludeRect = excludeOverlayRect())
                frameVersion += 1L
            }
        } finally {
            image.close()
        }
    }

    private fun probeOnce(manualForce: Boolean) {
        synchronized(probeLock) {
            if (!running.get()) return
            refreshLatestFrameLocked()
            if (!manualForce && autoActive) return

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
                    commitCapturedFrameLocked(
                        activeBitmap = activeBitmap,
                        activeFingerprint = activeFingerprint,
                        capturedCount = decision.capturedCount,
                        timestampMs = now,
                    )
                    val label = when (decision.reason) {
                        CaptureReason.FIRST_FRAME -> "已采首屏，请上下滑动聊天记录"
                        CaptureReason.SETTLED_AFTER_SCROLL -> "停顿已抓第 ${decision.capturedCount} 屏"
                        CaptureReason.CONTINUOUS_SCROLL_FALLBACK -> "连滑兜底第 ${decision.capturedCount} 屏"
                        CaptureReason.MANUAL_FORCE -> "手动补抓第 ${decision.capturedCount} 屏"
                        CaptureReason.TAIL_FINALIZE -> "补抓尾屏第 ${decision.capturedCount} 屏"
                        CaptureReason.AUTO_SCROLL -> "自动截第 ${decision.capturedCount} 屏"
                    }
                    onProgress(CaptureProgress(decision.capturedCount, config.maxFramesPerSession, label, true))
                }

                is SampleDecision.Skip -> {
                    val hint = when (decision.reason) {
                        SkipReason.IN_MOTION -> "滑动中，停顿即自动抓帧…"
                        SkipReason.WAIT_SETTLE -> "等待画面稳定…"
                        SkipReason.DUPLICATE_CONTENT -> "已读过该屏，继续滑动即可"
                        SkipReason.SESSION_FULL -> "已达 ${config.maxFramesPerSession} 屏上限，点「总结」"
                        SkipReason.COOLDOWN -> null
                    }
                    if (hint != null) {
                        onProgress(CaptureProgress(capturedFrames.size, config.maxFramesPerSession, hint, false))
                    }
                }
            }
        }
    }

    private fun Image.toTightBitmap(): Bitmap? {
        val plane = planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0) return null
        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + rowPadding / pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buffer)
        return if (paddedWidth == width) {
            padded
        } else {
            val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
            padded.recycle()
            cropped
        }
    }
}

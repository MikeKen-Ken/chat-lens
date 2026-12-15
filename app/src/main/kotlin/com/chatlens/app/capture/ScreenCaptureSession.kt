package com.chatlens.app.capture

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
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

/**
 * Owns a single MediaProjection + VirtualDisplay + ImageReader session and drives
 * [ScrollFrameSampler] on a lightweight 250ms probe cadence while the user scrolls manually.
 */
class ScreenCaptureSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val config: ScrollSamplerConfig = ScrollSamplerConfig(),
    private val imageDetailMode: ImageDetailMode = ImageDetailMode.STANDARD,
    private val onProgress: (CaptureProgress) -> Unit,
    private val onStoppedUnexpectedly: (String) -> Unit,
) {
    private val sampler = ScrollFrameSampler(config)
    private val capturedFrames = CopyOnWriteArrayList<CapturedFrame>()
    private val running = AtomicBoolean(false)
    private val probeLock = Any()

    @Volatile
    var autoActive: Boolean = false
    private var autoBlockStart: Int = -1

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var probeJob: Job? = null

    // Retain only the latest decoded screen frame in memory so static ticks
    // (when SurfaceFlinger emits no new frame and acquireLatestImage() returns null)
    // still advance the settle detector and support manual +1 capture.
    private var lastBitmap: Bitmap? = null
    private var lastFingerprint: FrameFingerprint? = null

    fun start(resultCode: Int, data: Intent): Boolean {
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
        clearCachedFrame()
        autoActive = false
        autoBlockStart = -1

        probeJob = scope.launch(Dispatchers.Default) {
            // Brief warm-up so the system consent dialog fully dismisses before frame 1.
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

    fun snapshotFrames(): List<CapturedFrame> = capturedFrames.toList()

    fun beginAutoBlock() {
        synchronized(probeLock) {
            autoBlockStart = capturedFrames.size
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
        timeoutMs: Long = 1800L,
        intervalMs: Long = 120L,
    ): FrameFingerprint? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var previous: FrameFingerprint? = null
        var stableCount = 0
        var latest: FrameFingerprint? = null

        while (running.get()) {
            latest = synchronized(probeLock) {
                refreshLatestFrameLocked()
                lastFingerprint
            }
            if (latest != null && previous != null && latest.meanAbsDiff(previous) <= config.stableThreshold) {
                stableCount += 1
                if (stableCount >= 2) {
                    return latest
                }
            } else {
                stableCount = 0
            }
            previous = latest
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
                val (b64, size) = activeBitmap.encodeForVisionModel(
                    maxLongEdge = imageDetailMode.maxLongEdge,
                    jpegQuality = imageDetailMode.jpegQuality,
                )
                capturedFrames.add(
                    CapturedFrame(
                        index = decision.capturedCount,
                        timestampMs = now,
                        jpegBase64 = b64,
                        width = size.first,
                        height = size.second,
                    ),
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

    /**
     * Pulls the latest screen frame synchronously before stopping the session and appends it
     * if it contains any uncaptured tail content (e.g. a small newest message at the bottom).
     */
    fun finalizeAndSnapshotFrames(): List<CapturedFrame> {
        synchronized(probeLock) {
            if (running.get()) {
                refreshLatestFrameLocked()
                val activeBitmap = lastBitmap
                val activeFingerprint = lastFingerprint
                if (activeBitmap != null && activeFingerprint != null && !activeBitmap.isRecycled) {
                    val now = SystemClock.elapsedRealtime()
                    val decision = sampler.requestTailCaptureIfNovel(activeFingerprint, now)
                    if (decision is SampleDecision.Capture) {
                        val (b64, size) = activeBitmap.encodeForVisionModel(
                            maxLongEdge = imageDetailMode.maxLongEdge,
                            jpegQuality = imageDetailMode.jpegQuality,
                        )
                        capturedFrames.add(
                            CapturedFrame(
                                index = decision.capturedCount,
                                timestampMs = now,
                                jpegBase64 = b64,
                                width = size.first,
                                height = size.second,
                            ),
                        )
                    }
                }
            }
        }
        return capturedFrames.toList()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        probeJob?.cancel()
        probeJob = null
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
        }
    }

    private fun clearCachedFrame() {
        synchronized(probeLock) {
            lastBitmap?.recycle()
            lastBitmap = null
            lastFingerprint = null
        }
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
                lastFingerprint = freshBitmap.toChatFingerprint()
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
                    val (b64, size) = activeBitmap.encodeForVisionModel(
                        maxLongEdge = imageDetailMode.maxLongEdge,
                        jpegQuality = imageDetailMode.jpegQuality,
                    )
                    capturedFrames.add(
                        CapturedFrame(
                            index = decision.capturedCount,
                            timestampMs = now,
                            jpegBase64 = b64,
                            width = size.first,
                            height = size.second,
                        ),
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

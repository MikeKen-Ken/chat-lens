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
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.chatlens.core.ai.CapturedFrame
import com.chatlens.core.capture.CaptureReason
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
    private val onProgress: (CaptureProgress) -> Unit,
    private val onStoppedUnexpectedly: (String) -> Unit,
) {
    private val sampler = ScrollFrameSampler(config)
    private val capturedFrames = CopyOnWriteArrayList<CapturedFrame>()
    private val running = AtomicBoolean(false)
    private val probeLock = Any()

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var probeJob: Job? = null

    fun start(resultCode: Int, data: Intent): Boolean {
        if (!running.compareAndSet(false, true)) return false

        val metrics = context.resources.displayMetrics
        val captureWidth = metrics.widthPixels.coerceAtLeast(360)
        val captureHeight = metrics.heightPixels.coerceAtLeast(640)
        val densityDpi = metrics.densityDpi

        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = manager.getMediaProjection(resultCode, data) ?: run {
            running.set(false)
            return false
        }

        val thread = HandlerThread("ChatLensCapture").apply { start() }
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

        val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        val display = mp.createVirtualDisplay(
            "ChatLensScrollCapture",
            captureWidth,
            captureHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler,
        )

        projection = mp
        imageReader = reader
        virtualDisplay = display
        handlerThread = thread

        sampler.reset()
        capturedFrames.clear()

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

    fun snapshotFrames(): List<CapturedFrame> = capturedFrames.toList()

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        probeJob?.cancel()
        probeJob = null
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.stop() }
        runCatching { handlerThread?.quitSafely() }
        virtualDisplay = null
        imageReader = null
        projection = null
        handlerThread = null
    }

    private fun probeOnce(manualForce: Boolean) {
        synchronized(probeLock) {
            if (!running.get()) return
            val reader = imageReader ?: return
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        var bitmap: Bitmap? = null
        try {
            bitmap = image.toTightBitmap() ?: return
            val fingerprint = bitmap.toChatFingerprint()
            val now = SystemClock.elapsedRealtime()
            val decision = if (manualForce) {
                sampler.requestManualCapture(fingerprint, now)
            } else {
                sampler.onProbe(fingerprint, now)
            }

            when (decision) {
                is SampleDecision.Capture -> {
                    val (b64, size) = bitmap.encodeForVisionModel()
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
                        CaptureReason.SETTLED_AFTER_SCROLL -> "滑停已抓第 ${decision.capturedCount} 屏"
                        CaptureReason.CONTINUOUS_SCROLL_FALLBACK -> "连滑兜底已抓第 ${decision.capturedCount} 屏"
                        CaptureReason.MANUAL_FORCE -> "手动补抓第 ${decision.capturedCount} 屏"
                    }
                    onProgress(CaptureProgress(decision.capturedCount, config.maxFramesPerSession, label, true))
                }

                is SampleDecision.Skip -> {
                    val hint = when (decision.reason) {
                        SkipReason.IN_MOTION -> "滑动中，停顿即自动抓帧…"
                        SkipReason.WAIT_SETTLE -> "等待画面稳定…"
                        SkipReason.DUPLICATE_CONTENT -> "已读过该屏，继续滑动即可"
                        SkipReason.SESSION_FULL -> "已达 ${config.maxFramesPerSession} 屏上限，点击「总结」"
                        SkipReason.COOLDOWN -> null
                    }
                    if (hint != null) {
                        onProgress(CaptureProgress(capturedFrames.size, config.maxFramesPerSession, hint, false))
                    }
                }
            }
        } finally {
            bitmap?.recycle()
            image.close()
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

package com.chatlens.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.chatlens.core.capture.ForegroundAppGuard
import com.chatlens.core.capture.ForegroundSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Accessibility service dedicated solely to vertical scroll gestures during auto long-capture.
 * Intentionally sets canRetrieveWindowContent=false and never reads window or node trees.
 */
class ChatLensAccessibilityService : AccessibilityService() {

    @Volatile
    private var lastForegroundPackage: String? = null
    private val foregroundEventSeq = AtomicLong(0L)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        lastForegroundPackage = null
        if (instance === this) {
            instance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        lastForegroundPackage = null
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.trim()
        if (!ForegroundAppGuard.isIgnorablePackage(pkg, packageName)) {
            lastForegroundPackage = pkg
            foregroundEventSeq.incrementAndGet()
        }
    }

    fun currentForegroundSnapshot(): ForegroundSnapshot {
        val seq = foregroundEventSeq.get()
        return ForegroundSnapshot(lastForegroundPackage, seq)
    }

    override fun onInterrupt() {
        // No-op.
    }

    /**
     * Performs a two-stage vertical drag (move + brief hold) to scroll without inertial fling.
     */
    suspend fun swipeVertical(
        x: Float,
        fromY: Float,
        toY: Float,
        moveMs: Long = 450L,
        holdMs: Long = 180L,
    ): Boolean = withContext(Dispatchers.Main) {
        if (!x.isFinite() || !fromY.isFinite() || !toY.isFinite()) return@withContext false
        if (moveMs <= 0L || holdMs < 0L) return@withContext false
        val (screenW, screenH) = resolveScreenSize()
        val maxX = screenW.toFloat()
        val maxY = screenH.toFloat()
        if (x !in 0f..maxX || fromY !in 0f..maxY || toY !in 0f..maxY) return@withContext false
        if (abs(toY - fromY) < MIN_SWIPE_DISTANCE_PX) return@withContext false

        val hasHold = holdMs > 0L
        val movePath = Path().apply {
            moveTo(x, fromY)
            lineTo(x, toY)
        }
        val moveStroke = GestureDescription.StrokeDescription(movePath, 0L, moveMs, hasHold)
        val moved = dispatchSingleStroke(
            stroke = moveStroke,
            onCompletedAfterCancel = if (hasHold) {
                { releaseContinuedStroke(moveStroke, x, toY) }
            } else {
                null
            },
        )
        if (!moved) return@withContext false
        if (!hasHold) return@withContext true

        if (!isActive) {
            releaseContinuedStroke(moveStroke, x, toY)
            return@withContext false
        }
        val holdPath = Path().apply {
            moveTo(x, toY)
        }
        val holdStroke = runCatching {
            moveStroke.continueStroke(holdPath, 0L, holdMs, false)
        }.getOrElse {
            releaseContinuedStroke(moveStroke, x, toY)
            return@withContext false
        }
        dispatchSingleStroke(holdStroke)
    }

    private fun releaseContinuedStroke(
        stroke: GestureDescription.StrokeDescription,
        x: Float,
        y: Float,
    ) {
        runCatching {
            val liftPath = Path().apply { moveTo(x, y) }
            val liftStroke = stroke.continueStroke(liftPath, 0L, 1L, false)
            val liftGesture = GestureDescription.Builder()
                .addStroke(liftStroke)
                .build()
            dispatchGesture(liftGesture, null, null)
        }
    }

    private fun resolveScreenSize(): Pair<Int, Int> {
        val resolved = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
                val wm = if (display != null) {
                    val windowCtx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        createWindowContext(
                            display,
                            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                            null,
                        )
                    } else {
                        createDisplayContext(display)
                            .createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
                    }
                    windowCtx.getSystemService(WindowManager::class.java)
                } else {
                    getSystemService(WindowManager::class.java)
                }
                val bounds = wm?.maximumWindowMetrics?.bounds
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    return@runCatching bounds.width() to bounds.height()
                }
            }
            val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm != null) {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.getRealMetrics(metrics)
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    return@runCatching metrics.widthPixels to metrics.heightPixels
                }
            }
            null
        }.getOrNull()
        if (resolved != null) return resolved
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
    }

    private suspend fun dispatchSingleStroke(
        stroke: GestureDescription.StrokeDescription,
        onCompletedAfterCancel: (() -> Unit)? = null,
    ): Boolean = suspendCancellableCoroutine { cont ->
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()
        val dispatched = runCatching {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) {
                            cont.resume(true)
                        } else {
                            onCompletedAfterCancel?.invoke()
                        }
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null,
            )
        }.getOrDefault(false)
        if (!dispatched && cont.isActive) {
            cont.resume(false)
        }
    }

    companion object {
        private const val MIN_SWIPE_DISTANCE_PX = 24f

        @Volatile
        var instance: ChatLensAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null

        fun isEnabledInSettings(context: Context): Boolean {
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            val target = ComponentName(context, ChatLensAccessibilityService::class.java)
            val expectedFlat = target.flattenToString()
            val expectedShort = target.flattenToShortString()
            return enabledServices
                .split(':')
                .any { entry ->
                    val trimmed = entry.trim()
                    trimmed.equals(expectedFlat, ignoreCase = true) ||
                        trimmed.equals(expectedShort, ignoreCase = true)
                }
        }
    }
}

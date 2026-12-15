package com.chatlens.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Accessibility service dedicated solely to vertical scroll gestures during auto long-capture.
 * Intentionally sets canRetrieveWindowContent=false and never reads window or node trees.
 */
class ChatLensAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty: window content retrieval is disabled.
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
        val movePath = Path().apply {
            moveTo(x, fromY)
            lineTo(x, toY)
        }
        val moveStroke = GestureDescription.StrokeDescription(movePath, 0L, moveMs, true)
        if (!dispatchSingleStroke(moveStroke)) return@withContext false

        val holdPath = Path().apply {
            moveTo(x, toY)
        }
        val holdStroke = moveStroke.continueStroke(holdPath, 0L, holdMs, false)
        dispatchSingleStroke(holdStroke)
    }

    private suspend fun dispatchSingleStroke(
        stroke: GestureDescription.StrokeDescription,
    ): Boolean = suspendCancellableCoroutine { cont ->
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            },
            null,
        )
        if (!dispatched && cont.isActive) {
            cont.resume(false)
        }
    }

    companion object {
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

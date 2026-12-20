package com.chatlens.app.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.chatlens.app.overlay.FloatingAssistantService

/**
 * Transparent bridge activity launched from the floating bubble to request
 * Android's one-time MediaProjection screen capture consent.
 */
class ProjectionConsentActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CODE_CAPTURE)
        }
    }

    @Deprecated("Required for Activity without AppCompat overhead on translucent dialog bridge")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_CAPTURE) {
            val serviceIntent = Intent(this, FloatingAssistantService::class.java).apply {
                if (resultCode == RESULT_OK && data != null) {
                    action = FloatingAssistantService.ACTION_PROJECTION_GRANTED
                    putExtra(FloatingAssistantService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(FloatingAssistantService.EXTRA_RESULT_DATA, data)
                } else {
                    action = FloatingAssistantService.ACTION_PROJECTION_DENIED
                }
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            finish()
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val REQUEST_CODE_CAPTURE = 4109
    }
}

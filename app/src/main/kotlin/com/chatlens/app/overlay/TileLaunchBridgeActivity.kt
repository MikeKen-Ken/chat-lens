package com.chatlens.app.overlay

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.chatlens.app.MainActivity
import com.chatlens.app.storage.SettingsStore

/**
 * Non-exported translucent bridge launched only as a fallback from [ChatLensTileService]
 * when strict OEM ROMs block background foreground-service start directly from a QS tile.
 */
class TileLaunchBridgeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先在屏语首页授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            openMainActivity()
            finishNoAnim()
            return
        }

        val settings = SettingsStore(this).load()
        if (settings.baseUrl.isBlank() || settings.apiKey.isBlank() || settings.model.isBlank()) {
            Toast.makeText(this, "请先在屏语完成 AI 模型配置", Toast.LENGTH_SHORT).show()
            openMainActivity()
            finishNoAnim()
            return
        }

        val started = runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, FloatingAssistantService::class.java).apply {
                    action = FloatingAssistantService.ACTION_START
                },
            )
        }.isSuccess

        Toast.makeText(
            this,
            if (started) "屏语悬浮球已开启" else "系统限制后台启动，请从屏语首页点击开启",
            Toast.LENGTH_SHORT,
        ).show()
        finishNoAnim()
    }

    private fun openMainActivity() {
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }
    }

    private fun finishNoAnim() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}

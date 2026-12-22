package com.chatlens.app.overlay

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.chatlens.app.MainActivity
import com.chatlens.app.R
import com.chatlens.app.storage.SettingsStore

/**
 * Passive Quick Settings tile to toggle the ChatLens floating bubble on demand so users
 * do not need to keep an overlay or accessibility service running while using banking apps.
 * Does NOT declare ACTIVE_TILE=true so the system refreshes state on every shade pull.
 */
class ChatLensTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        syncTileState()
    }

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { handleToggle() }
        } else {
            handleToggle()
        }
    }

    private fun handleToggle() {
        if (FloatingAssistantService.isRunning.value) {
            runCatching {
                stopService(Intent(this, FloatingAssistantService::class.java))
            }
            updateTileAppearance(running = false)
            Toast.makeText(this, "已关闭屏语悬浮球", Toast.LENGTH_SHORT).show()
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先在屏语首页授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            launchActivityCompat(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            updateTileAppearance(running = false)
            return
        }

        val settings = SettingsStore(this).load()
        if (settings.baseUrl.isBlank() || settings.apiKey.isBlank() || settings.model.isBlank()) {
            Toast.makeText(this, "请先在屏语完成 AI 模型配置", Toast.LENGTH_SHORT).show()
            launchActivityCompat(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            updateTileAppearance(running = false)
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

        if (started) {
            // Do not optimistically flip to ACTIVE before FloatingAssistantService promotes to foreground.
            requestTileRefresh(this)
            Toast.makeText(this, "正在开启屏语悬浮球", Toast.LENGTH_SHORT).show()
        } else {
            // Some strict OEM ROMs block background FGS start directly from QS tiles.
            launchActivityCompat(
                Intent(this, TileLaunchBridgeActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }
    }

    private fun syncTileState() {
        updateTileAppearance(FloatingAssistantService.isRunning.value)
    }

    private fun updateTileAppearance(running: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_floating_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) "运行中 · 点此关闭" else "已关闭 · 点此开启"
        }
        runCatching { tile.updateTile() }
    }

    private fun launchActivityCompat(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                TILE_PENDING_INTENT_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            runCatching { startActivityAndCollapse(pi) }
        } else {
            @Suppress("DEPRECATION")
            runCatching { startActivityAndCollapse(intent) }
        }
    }

    companion object {
        private const val TILE_PENDING_INTENT_REQUEST_CODE = 7105

        fun requestTileRefresh(context: Context) {
            runCatching {
                val appCtx = context.applicationContext
                requestListeningState(appCtx, ComponentName(appCtx, ChatLensTileService::class.java))
            }
        }
    }
}

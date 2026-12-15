package com.chatlens.app.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.chatlens.app.MainActivity
import com.chatlens.app.R
import com.chatlens.app.capture.CaptureProgress
import com.chatlens.app.capture.ProjectionConsentActivity
import com.chatlens.app.capture.ScreenCaptureSession
import com.chatlens.app.storage.SettingsStore
import com.chatlens.core.ai.AnalysisRequest
import com.chatlens.core.ai.CapturedFrame
import com.chatlens.core.ai.ChatAnalysisResult
import com.chatlens.core.ai.OpenAiVisionClient
import com.chatlens.core.capture.ScrollSamplerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Foreground service hosting the non-intrusive floating bubble, manual-scroll capture pill,
 * and result overlay sheet with one-tap clipboard copy.
 */
class FloatingAssistantService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val aiClient = OpenAiVisionClient()

    private lateinit var windowManager: WindowManager
    private lateinit var settingsStore: SettingsStore

    private var currentView: View? = null
    private var currentParams: WindowManager.LayoutParams? = null
    private var captureSession: ScreenCaptureSession? = null
    private var lastFrames: List<CapturedFrame> = emptyList()

    private var pillCountView: TextView? = null
    private var pillHintView: TextView? = null

    private var bubbleX = 24
    private var bubbleY = 320

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        settingsStore = SettingsStore(this)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_STOP -> {
                stopCaptureSession()
                lastFrames = emptyList()
                removeOverlay()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_PROJECTION_GRANTED -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (resultCode == Activity.RESULT_OK && data != null) {
                    promoteForeground(capturing = true)
                    startManualScrollCapture(resultCode, data)
                } else {
                    promoteForeground(capturing = false)
                    showIdleBubble()
                }
            }

            ACTION_PROJECTION_DENIED -> {
                promoteForeground(capturing = false)
                Toast.makeText(this, "已取消屏幕采集授权", Toast.LENGTH_SHORT).show()
                showIdleBubble()
            }

            else -> {
                promoteForeground(capturing = false)
                if (currentView == null) {
                    showIdleBubble()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopCaptureSession()
        removeOverlay()
        lastFrames = emptyList()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startManualScrollCapture(resultCode: Int, data: Intent) {
        stopCaptureSession()
        lastFrames = emptyList()
        showCapturingPill()

        val settings = settingsStore.load()
        val samplerConfig = ScrollSamplerConfig(maxFramesPerSession = settings.maxFrames)
        val session = ScreenCaptureSession(
            context = this,
            scope = serviceScope,
            config = samplerConfig,
            onProgress = { progress ->
                serviceScope.launch { updateCapturingPill(progress) }
            },
            onStoppedUnexpectedly = { reason ->
                serviceScope.launch {
                    Toast.makeText(this@FloatingAssistantService, reason, Toast.LENGTH_SHORT).show()
                    promoteForeground(capturing = false)
                    showIdleBubble()
                }
            },
        )
        captureSession = session
        if (!session.start(resultCode, data)) {
            Toast.makeText(this, "屏幕采集启动失败，请重试", Toast.LENGTH_SHORT).show()
            promoteForeground(capturing = false)
            showIdleBubble()
        }
    }

    private fun finishCaptureAndAnalyze(extraInstruction: String = "") {
        val frames = captureSession?.snapshotFrames().orEmpty().ifEmpty { lastFrames }
        stopCaptureSession()
        promoteForeground(capturing = false)

        if (frames.isEmpty()) {
            Toast.makeText(this, "还没有采到聊天画面，请滑屏后再点总结", Toast.LENGTH_SHORT).show()
            showIdleBubble()
            return
        }

        lastFrames = frames
        val settings = settingsStore.load()
        if (settings.apiKey.isBlank()) {
            Toast.makeText(this, "请先在主界面配置 AI API Key", Toast.LENGTH_LONG).show()
            showIdleBubble()
            return
        }

        showLoadingPill("正在阅读 ${frames.size} 屏对话…")
        serviceScope.launch {
            val result = withContext(Dispatchers.IO) {
                aiClient.analyze(
                    config = settings.toAiProviderConfig(),
                    request = AnalysisRequest(
                        frames = frames,
                        userInstruction = extraInstruction,
                        personaHint = settings.personaHint,
                    ),
                )
            }
            result.fold(
                onSuccess = { analysis -> showResultSheet(analysis, frames.size) },
                onFailure = { err ->
                    Toast.makeText(
                        this@FloatingAssistantService,
                        err.message ?: "AI 总结失败",
                        Toast.LENGTH_LONG,
                    ).show()
                    showIdleBubble()
                },
            )
        }
    }

    private fun stopCaptureSession() {
        captureSession?.stop()
        captureSession = null
    }

    // region Overlay Views

    private fun showIdleBubble() {
        removeOverlay()
        val bubble = TextView(this).apply {
            text = "屏语"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedBg(Color.parseColor("#E64F5BD5"), dp(22).toFloat(), Color.parseColor("#44FFFFFF"))
            elevation = dp(6).toFloat()
        }

        val params = baseOverlayParams(focusable = false).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bubbleX
            y = bubbleY
        }

        attachDragAndClick(
            view = bubble,
            params = params,
            onClick = { launchProjectionConsent() },
        )

        addOverlay(bubble, params)
    }

    private fun showCapturingPill() {
        removeOverlay()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedBg(Color.parseColor("#EB1B1E2B"), dp(24).toFloat(), Color.parseColor("#664F5BD5"))
            elevation = dp(8).toFloat()
        }

        val statusCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), 0, dp(8), 0)
        }
        val countTv = TextView(this).apply {
            text = "● 已采 0 屏"
            setTextColor(Color.parseColor("#22B07D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val hintTv = TextView(this).apply {
            text = "请上下滑动聊天记录…"
            setTextColor(Color.parseColor("#CBD2E0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            maxLines = 1
        }
        statusCol.addView(countTv)
        statusCol.addView(hintTv)

        val summarizeBtn = makePillButton("总结", Color.parseColor("#4F5BD5"), Color.WHITE) {
            finishCaptureAndAnalyze()
        }
        val manualBtn = makePillButton("+1", Color.parseColor("#2E344A"), Color.WHITE) {
            captureSession?.captureManualNow()
        }
        val cancelBtn = makePillButton("✕", Color.parseColor("#3B2A32"), Color.parseColor("#FF8A9A")) {
            stopCaptureSession()
            lastFrames = emptyList()
            promoteForeground(capturing = false)
            showIdleBubble()
        }

        container.addView(statusCol)
        container.addView(summarizeBtn)
        container.addView(space(dp(6)))
        container.addView(manualBtn)
        container.addView(space(dp(6)))
        container.addView(cancelBtn)

        pillCountView = countTv
        pillHintView = hintTv

        val params = baseOverlayParams(focusable = false).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(46)
        }

        attachDragAndClick(container, params, persistPosition = false, onClick = {})
        addOverlay(container, params)
    }

    private fun updateCapturingPill(progress: CaptureProgress) {
        pillCountView?.text = "● 已采 ${progress.capturedCount}/${progress.maxFrames} 屏"
        pillHintView?.text = progress.statusText
        if (progress.justCaptured) {
            vibrateSubtleTick()
        }
    }

    private fun showLoadingPill(message: String) {
        removeOverlay()
        val label = TextView(this).apply {
            text = "⏳ $message"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = roundedBg(Color.parseColor("#EB1B1E2B"), dp(22).toFloat(), Color.parseColor("#664F5BD5"))
        }
        val params = baseOverlayParams(focusable = false).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(60)
        }
        addOverlay(label, params)
    }

    private fun showResultSheet(result: ChatAnalysisResult, frameCount: Int) {
        removeOverlay()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedBg(Color.parseColor("#FA1B1E2B"), dp(18).toFloat(), Color.parseColor("#554F5BD5"))
            elevation = dp(10).toFloat()
        }

        // Header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "屏语总结（基于 $frameCount 屏）"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = makePillButton("收起并清空", Color.parseColor("#2E344A"), Color.parseColor("#CBD2E0")) {
            lastFrames = emptyList()
            showIdleBubble()
        }
        header.addView(title)
        header.addView(closeBtn)
        root.addView(header)

        // Scrollable content area
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.48f).toInt(),
            ).apply {
                topMargin = dp(10)
            }
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Summary block
        body.addView(sectionLabel("对话脉络"))
        body.addView(
            TextView(this).apply {
                text = result.summary
                setTextColor(Color.parseColor("#EEF1F8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = roundedBg(Color.parseColor("#262B3E"), dp(10).toFloat())
            },
        )

        if (result.keyPoints.isNotEmpty()) {
            body.addView(sectionLabel("关键信息"))
            body.addView(bulletCard(result.keyPoints, Color.parseColor("#D5DCF0")))
        }
        if (result.openQuestions.isNotEmpty()) {
            body.addView(sectionLabel("待确认点"))
            body.addView(bulletCard(result.openQuestions, Color.parseColor("#FFD27D")))
        }

        if (result.replies.isNotEmpty()) {
            body.addView(sectionLabel("建议回复（点击卡片一键复制）"))
            for (reply in result.replies) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = roundedBg(Color.parseColor("#262D47"), dp(12).toFloat(), Color.parseColor("#554F5BD5"))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) }
                    setOnClickListener {
                        copyToClipboard(reply.text)
                        Toast.makeText(
                            this@FloatingAssistantService,
                            "已复制「${reply.style}」回复，可直接粘贴发送",
                            Toast.LENGTH_SHORT,
                        ).show()
                        lastFrames = emptyList()
                        showIdleBubble()
                    }
                }
                val styleRow = TextView(this).apply {
                    val intentSuffix = if (reply.intent.isNotBlank()) " · ${reply.intent}" else ""
                    text = "${reply.style}$intentSuffix"
                    setTextColor(Color.parseColor("#8FA0FF"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.DEFAULT_BOLD
                }
                val replyText = TextView(this).apply {
                    text = reply.text
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setPadding(0, dp(4), 0, 0)
                    setLineSpacing(dp(2).toFloat(), 1f)
                }
                card.addView(styleRow)
                card.addView(replyText)
                body.addView(card)
            }
        }

        scroll.addView(body)
        root.addView(scroll)

        // Refine bar (re-runs on cached frames without scrolling again!)
        val refineRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        val refineInput = EditText(this).apply {
            hint = "补充要求，如：婉拒 / 约明天下午"
            setHintTextColor(Color.parseColor("#8B92A6"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(Color.parseColor("#262B3E"), dp(10).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val refineBtn = makePillButton("重写", Color.parseColor("#4F5BD5"), Color.WHITE) {
            val instruction = refineInput.text.toString().trim()
            if (instruction.isNotEmpty()) {
                finishCaptureAndAnalyze(extraInstruction = instruction)
            }
        }
        refineRow.addView(refineInput)
        refineRow.addView(space(dp(8)))
        refineRow.addView(refineBtn)
        root.addView(refineRow)

        val widthPx = (resources.displayMetrics.widthPixels * 0.92f).toInt()
        val params = baseOverlayParams(focusable = true).apply {
            width = widthPx
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(24)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        addOverlay(root, params)
    }

    // endregion

    private fun launchProjectionConsent() {
        val intent = Intent(this, ProjectionConsentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        startActivity(intent)
    }

    private fun baseOverlayParams(focusable: Boolean): WindowManager.LayoutParams {
        val baseFlags = if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            baseFlags,
            PixelFormat.TRANSLUCENT,
        )
    }

    private fun attachDragAndClick(
        view: View,
        params: WindowManager.LayoutParams,
        persistPosition: Boolean = true,
        onClick: () -> Unit,
    ) {
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false
        val slop = dp(8)

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > slop || abs(dy) > slop) moved = true
                    if (moved) {
                        params.x = initialX + dx
                        params.y = initialY + dy
                        if (persistPosition) {
                            bubbleX = params.x
                            bubbleY = params.y
                        }
                        runCatching { windowManager.updateViewLayout(view, params) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) onClick()
                    true
                }

                else -> false
            }
        }
    }

    private fun addOverlay(view: View, params: WindowManager.LayoutParams) {
        currentView = view
        currentParams = params
        windowManager.addView(view, params)
    }

    private fun removeOverlay() {
        currentView?.let { runCatching { windowManager.removeView(it) } }
        currentView = null
        currentParams = null
        pillCountView = null
        pillHintView = null
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("ChatLens Reply", text))
    }

    private fun vibrateSubtleTick() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(18L, 80))
        }
    }

    private fun promoteForeground(capturing: Boolean) {
        val notification = buildNotification(capturing)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = if (capturing) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            if (fgsType != 0) {
                startForeground(NOTIFICATION_ID, notification, fgsType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(capturing: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingAssistantService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE,
        )
        val title = getString(if (capturing) R.string.notification_capturing_title else R.string.notification_idle_title)
        val text = getString(if (capturing) R.string.notification_capturing_text else R.string.notification_idle_text)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_chatlens)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(0, "关闭悬浮球", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#9AA1B2"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(10), 0, dp(4))
    }

    private fun bulletCard(items: List<String>, textColor: Int): TextView = TextView(this).apply {
        text = items.joinToString("\n") { "• $it" }
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setLineSpacing(dp(2).toFloat(), 1f)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = roundedBg(Color.parseColor("#262B3E"), dp(10).toFloat())
    }

    private fun makePillButton(
        label: String,
        bgColor: Int,
        fgColor: Int,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(fgColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = roundedBg(bgColor, dp(14).toFloat())
        setOnClickListener { onClick() }
    }

    private fun roundedBg(fillColor: Int, radiusPx: Float, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokeColor != null) {
                setStroke(dp(1), strokeColor)
            }
        }

    private fun space(widthPx: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(widthPx, 1)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val CHANNEL_ID = "chatlens_overlay_channel"
        private const val NOTIFICATION_ID = 7102

        const val ACTION_START = "com.chatlens.app.ACTION_START"
        const val ACTION_STOP = "com.chatlens.app.ACTION_STOP"
        const val ACTION_PROJECTION_GRANTED = "com.chatlens.app.ACTION_PROJECTION_GRANTED"
        const val ACTION_PROJECTION_DENIED = "com.chatlens.app.ACTION_PROJECTION_DENIED"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
    }
}

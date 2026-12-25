package com.chatlens.app.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.os.PersistableBundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Base64
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.chatlens.app.MainActivity
import com.chatlens.app.R
import com.chatlens.app.accessibility.ChatLensAccessibilityService
import com.chatlens.app.capture.AutoLongCaptureRunner
import com.chatlens.app.capture.CaptureProgress
import com.chatlens.app.capture.ProjectionConsentActivity
import com.chatlens.app.capture.ScreenCaptureSession
import com.chatlens.app.capture.cropBase64JpegFrame
import com.chatlens.app.capture.toChatFingerprint
import com.chatlens.app.storage.AnalysisArchiveStore
import com.chatlens.app.storage.BubbleAnchor
import com.chatlens.app.storage.SettingsStore
import com.chatlens.core.ai.AnalysisRequest
import com.chatlens.core.ai.AnalysisSession
import com.chatlens.core.ai.CapturedFrame
import com.chatlens.core.ai.ChatAnalysisResult
import com.chatlens.core.ai.ChatPresets
import com.chatlens.core.ai.FollowUpContextMode
import com.chatlens.core.ai.FollowUpRequest
import com.chatlens.core.ai.OpenAiVisionClient
import com.chatlens.core.ai.PromptBuilder
import com.chatlens.core.ai.ProviderPresets
import com.chatlens.core.ai.RequestCostEstimator
import com.chatlens.core.ai.StreamAnalysisEvent
import com.chatlens.core.capture.AutoStep
import com.chatlens.core.capture.CaptureMode
import com.chatlens.core.capture.ScrollDirection
import com.chatlens.core.capture.ScrollSamplerConfig
import com.chatlens.core.overlay.BubbleDockMetrics
import com.chatlens.core.overlay.BubbleDockMode
import com.chatlens.core.overlay.BubbleEdge
import com.chatlens.core.overlay.BubbleTapOutcome
import com.chatlens.core.overlay.FloatingBubbleDockModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Foreground service hosting the non-intrusive floating bubble, manual-scroll capture pill,
 * loading/retry indicator, and result overlay sheet with one-tap clipboard copy.
 */
class FloatingAssistantService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val aiClient = OpenAiVisionClient()

    private lateinit var windowManager: WindowManager
    private lateinit var settingsStore: SettingsStore
    private lateinit var archiveStore: AnalysisArchiveStore

    private var currentView: View? = null
    private var currentParams: WindowManager.LayoutParams? = null

    @Volatile
    private var overlayScreenRect: Rect? = null

    private var captureSession: ScreenCaptureSession? = null
    private var analyzeJob: Job? = null
    private var autoJob: Job? = null
    private var idleDimJob: Job? = null
    private var idleAutoStopJob: Job? = null
    private var collapsedMemoryTtlJob: Job? = null

    private var sessionMode: CaptureMode = CaptureMode.MANUAL
    private var lastFrames: List<CapturedFrame> = emptyList()
    private var lastCaptureIncludesTailFrame: Boolean = false
    private var lastCaptureWasCropped: Boolean = true
    private var lastArchiveRecordId: String? = null
    private var screenOffReceiverRegistered: Boolean = false
    private var stoppedByScreenOff: Boolean = false
    private var singleShotCaptureMode: Boolean = false
    private var lastReportedProgressCount: Int = -1
    private var lastReportedProgressHint: String = ""

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_OFF) return
            serviceScope.launch {
                val shouldAutoStop = runCatching {
                    settingsStore.load().autoStopBubbleOnScreenOff
                }.getOrDefault(true)
                val hadActiveCapture = captureSession != null || autoJob != null
                stoppedByScreenOff = true
                cancelAnalysis()
                stopCaptureSession()
                clearMemoryFrames()
                stoppedByScreenOff = false
                if (shouldAutoStop) {
                    setRunningState(false)
                    removeOverlay()
                    stopSelf()
                    return@launch
                }
                if (hadActiveCapture) {
                    if (!promoteForeground(capturing = false)) return@launch
                }
                if (Settings.canDrawOverlays(this@FloatingAssistantService)) {
                    showIdleBubble()
                } else {
                    setRunningState(false)
                    removeOverlay()
                    stopSelf()
                }
            }
        }
    }
    private var lastExtraInstruction: String = ""
    private var lastAttemptLoadingLabel: String = ""
    private var lastAttemptFromSettingsEdit: Boolean = false
    private var lastResult: ChatAnalysisResult? = null
    private var activeAnalysisSession: AnalysisSession? = null
    private var lastErrorMessage: String = ""
    private var draftExtraInstruction: String = ""
    private var collapsedRestore: (() -> Unit)? = null

    private var pillCountView: TextView? = null
    private var pillHintView: TextView? = null
    private var modeChipView: TextView? = null
    private var manualBtnView: View? = null
    private var lastPillCountText: String = "● 已采 0 屏"
    private var lastPillHintText: String = ""
    private var lastAppliedNightMode: Int = 0
    private var lastAppliedOrientation: Int = Configuration.ORIENTATION_UNDEFINED
    private var activeOverlayRebuilder: (() -> Unit)? = null
    private var bubbleDockMode: BubbleDockMode = BubbleDockMode.EXPANDED
    private var bubbleEdge: BubbleEdge = BubbleEdge.LEFT
    private var bubbleSnapAnimator: ValueAnimator? = null
    private var activeBubbleExpander: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = resolveVisualWindowManager()
        settingsStore = SettingsStore(this)
        archiveStore = AnalysisArchiveStore(this)
        lastAppliedNightMode = OverlayTheme.nightModeBits(this)
        lastAppliedOrientation = resources.configuration.orientation
        ensureNotificationChannel()
        ContextCompat.registerReceiver(
            this,
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        screenOffReceiverRegistered = true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val nightBits = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val orientationChanged = newConfig.orientation != lastAppliedOrientation
        if (nightBits != lastAppliedNightMode || orientationChanged) {
            lastAppliedNightMode = nightBits
            lastAppliedOrientation = newConfig.orientation
            if (currentView != null) {
                activeOverlayRebuilder?.invoke()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always handle ACTION_STOP first before checking overlay permission.
        if (intent?.action == ACTION_STOP) {
            setRunningState(false)
            cancelIdleAutoStop()
            cancelAnalysis()
            stopCaptureSession()
            clearMemoryFrames()
            removeOverlay()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            // Satisfy Android 12-15 startForegroundService contract before stopping.
            promoteForeground(capturing = false)
            Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            setRunningState(false)
            removeOverlay()
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_PROJECTION_GRANTED -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (resultCode == Activity.RESULT_OK && data != null) {
                    if (!promoteForeground(capturing = true)) return START_NOT_STICKY
                    setRunningState(true)
                    startManualScrollCapture(resultCode, data)
                } else {
                    singleShotCaptureMode = false
                    if (!promoteForeground(capturing = false)) return START_NOT_STICKY
                    setRunningState(true)
                    showIdleBubble()
                }
            }

            ACTION_PROJECTION_DENIED -> {
                singleShotCaptureMode = false
                if (!promoteForeground(capturing = false)) return START_NOT_STICKY
                setRunningState(true)
                Toast.makeText(this, "已取消屏幕采集授权", Toast.LENGTH_SHORT).show()
                showIdleBubble()
            }

            else -> {
                if (!promoteForeground(capturing = false)) return START_NOT_STICKY
                setRunningState(true)
                if (currentView == null) {
                    showIdleBubble()
                } else {
                    activeBubbleExpander?.invoke()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        setRunningState(false)
        cancelIdleAutoStop()
        cancelCollapsedMemoryTtl()
        if (screenOffReceiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenOffReceiverRegistered = false
        }
        cancelAnalysis()
        stopCaptureSession()
        removeOverlay()
        clearMemoryFrames()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startManualScrollCapture(resultCode: Int, data: Intent) {
        if (!ensureOverlayPermission()) return
        cancelCollapsedMemoryTtl()
        autoJob?.cancel()
        autoJob = null
        cancelAnalysis()
        stopCaptureSession()
        clearMemoryFrames()
        lastCaptureIncludesTailFrame = false

        val settings = settingsStore.load()
        lastCaptureWasCropped = settings.cropSensitiveBars
        val isSingleShot = singleShotCaptureMode
        sessionMode = if (!isSingleShot && settings.captureMode == CaptureMode.AUTO_SCROLL) {
            if (ChatLensAccessibilityService.isConnected()) {
                CaptureMode.AUTO_SCROLL
            } else {
                Toast.makeText(
                    this,
                    "无障碍未开启（划掉后台或一键清理会被系统关闭），请到屏语首页重新开启；本次使用手动模式",
                    Toast.LENGTH_LONG,
                ).show()
                CaptureMode.MANUAL
            }
        } else {
            CaptureMode.MANUAL
        }

        lastPillCountText = if (isSingleShot) "● 单屏快析" else "● 已采 0 屏"
        lastPillHintText = when {
            isSingleShot -> "正在抓取当前画面…"
            sessionMode == CaptureMode.AUTO_SCROLL -> "准备自动长截图…"
            else -> "请上下滑动聊天记录…"
        }
        lastReportedProgressCount = -1
        lastReportedProgressHint = ""
        showCapturingPill()

        val samplerConfig = ScrollSamplerConfig(maxFramesPerSession = if (isSingleShot) 1 else settings.maxFrames)
        var createdSession: ScreenCaptureSession? = null
        val session = ScreenCaptureSession(
            context = this,
            scope = serviceScope,
            config = samplerConfig,
            imageDetailMode = settings.imageDetailMode,
            excludeOverlayRect = { overlayScreenRect },
            cropSensitiveBars = settings.cropSensitiveBars,
            safeInsetsProvider = {
                val insets = resolveSafeInsets()
                insets.top to insets.bottom
            },
            onProgress = { progress ->
                if (!progress.justCaptured &&
                    progress.capturedCount == lastReportedProgressCount &&
                    progress.statusText == lastReportedProgressHint
                ) {
                    return@ScreenCaptureSession
                }
                lastReportedProgressCount = progress.capturedCount
                lastReportedProgressHint = progress.statusText
                serviceScope.launch {
                    if (createdSession != null && captureSession === createdSession) {
                        updateCapturingPill(progress)
                        if (singleShotCaptureMode && progress.justCaptured && progress.capturedCount >= 1) {
                            singleShotCaptureMode = false
                            finishCaptureToPreSend()
                        }
                    }
                }
            },
            onStoppedUnexpectedly = { reason ->
                serviceScope.launch {
                    val activeSess = createdSession ?: return@launch
                    if (captureSession !== activeSess) return@launch
                    val shouldPreserve = !stoppedByScreenOff && activeSess.currentCapturedCount > 0
                    val snapshot = if (shouldPreserve) {
                        withContext(Dispatchers.Default) {
                            runCatching { activeSess.finalizeAndSnapshotWithMeta() }.getOrNull()
                        }
                    } else {
                        null
                    }
                    stopCaptureSession()
                    promoteForeground(capturing = false)
                    if (snapshot != null && snapshot.frames.isNotEmpty() && Settings.canDrawOverlays(this@FloatingAssistantService)) {
                        lastFrames = snapshot.frames
                        lastCaptureIncludesTailFrame = snapshot.tailAutoCaptured
                        lastResult = null
                        activeAnalysisSession = null
                        lastArchiveRecordId = null
                        lastExtraInstruction = ""
                        lastAttemptLoadingLabel = ""
                        lastAttemptFromSettingsEdit = false
                        draftExtraInstruction = ""
                        Toast.makeText(
                            this@FloatingAssistantService,
                            "$reason 已为你保留 ${snapshot.frames.size} 屏",
                            Toast.LENGTH_LONG,
                        ).show()
                        showPreSendPanel(fromResult = false)
                    } else {
                        clearMemoryFrames()
                        Toast.makeText(this@FloatingAssistantService, reason, Toast.LENGTH_SHORT).show()
                        if (Settings.canDrawOverlays(this@FloatingAssistantService)) {
                            showIdleBubble()
                        } else {
                            removeOverlay()
                            stopSelf()
                        }
                    }
                }
            },
        )
        createdSession = session
        captureSession = session
        if (!session.start(resultCode, data, startInAutoMode = (sessionMode == CaptureMode.AUTO_SCROLL))) {
            if (captureSession === session) {
                captureSession = null
            }
            session.stop()
            Toast.makeText(this, "屏幕采集启动失败，请重试", Toast.LENGTH_SHORT).show()
            promoteForeground(capturing = false)
            showIdleBubble()
            return
        }

        if (sessionMode == CaptureMode.AUTO_SCROLL) {
            startAutoRun()
        }
    }

    private fun startAutoRun() {
        autoJob?.cancel()
        val session = captureSession ?: return
        val service = ChatLensAccessibilityService.instance
        if (service == null) {
            Toast.makeText(
                this,
                "无障碍未开启（划掉后台或一键清理会被系统关闭），请到屏语首页重新开启",
                Toast.LENGTH_SHORT,
            ).show()
            sessionMode = CaptureMode.MANUAL
            refreshPillModeUi()
            return
        }
        val settings = settingsStore.load()
        val direction = settings.autoScrollDirection
        val (screenW, screenH) = resolveScreenSize()
        autoJob = serviceScope.launch {
            delay(600L)
            if (captureSession !== session) return@launch
            val runner = AutoLongCaptureRunner(
                session = session,
                service = service,
                screenW = screenW,
                screenH = screenH,
                maxFrames = settings.maxFrames,
                direction = direction,
                avoidRect = { overlayScreenRect },
                onStatus = { status ->
                    serviceScope.launch {
                        if (captureSession === session) {
                            lastPillHintText = status
                            pillHintView?.text = status
                        }
                    }
                },
                screenSizeProvider = ::resolveScreenSize,
            )
            val outcome = runner.run()
            if (captureSession === session && pillHintView != null) {
                val count = session.currentCapturedCount
                val reachedLabel = if (direction == ScrollDirection.DOWN) "已翻到底" else "已翻到顶"
                val finalHint = when (outcome) {
                    AutoStep.FINISH_REACHED_END -> "$reachedLabel，共 $count 屏，点「总结」"
                    AutoStep.FINISH_FULL -> "已达 $count 屏上限，点「总结」"
                    AutoStep.FINISH_INTERRUPTED -> "已安全中止自动采屏，共 $count 屏，点「总结」"
                    else -> "自动采屏已停止，共 $count 屏，点「总结」"
                }
                sessionMode = CaptureMode.MANUAL
                refreshPillModeUi()
                lastPillHintText = finalHint
                pillHintView?.text = finalHint
                vibrateSubtleTick()
            }
        }
    }

    private fun toggleCaptureMode() {
        val activeSession = captureSession ?: return
        if (sessionMode == CaptureMode.AUTO_SCROLL) {
            sessionMode = CaptureMode.MANUAL
            activeSession.clearAutoInterrupted()
            refreshPillModeUi()
            settingsStore.saveCaptureMode(CaptureMode.MANUAL)
            val pendingAuto = autoJob
            autoJob = null
            serviceScope.launch {
                pendingAuto?.cancel()
                pendingAuto?.join()
                if (captureSession === activeSession) {
                    val hint = "已切到手动，请上下滑动聊天记录"
                    lastPillHintText = hint
                    pillHintView?.text = hint
                }
            }
        } else {
            if (!ChatLensAccessibilityService.isConnected()) {
                Toast.makeText(
                    this,
                    "无障碍未开启（划掉后台或一键清理会被系统关闭），请到屏语首页重新开启",
                    Toast.LENGTH_SHORT,
                ).show()
                return
            }
            sessionMode = CaptureMode.AUTO_SCROLL
            refreshPillModeUi()
            settingsStore.saveCaptureMode(CaptureMode.AUTO_SCROLL)
            startAutoRun()
        }
    }

    private fun refreshPillModeUi() {
        val palette = OverlayTheme.resolve(this)
        val isAuto = sessionMode == CaptureMode.AUTO_SCROLL
        modeChipView?.apply {
            text = if (isAuto) "自动" else "手动"
            background = roundedBg(
                if (isAuto) palette.modeAutoBg else palette.neutralBtnBg,
                dp(14).toFloat(),
            )
            setTextColor(if (isAuto) palette.modeAutoFg else palette.textSecondary)
        }
        manualBtnView?.visibility = if (isAuto) View.GONE else View.VISIBLE
    }

    private fun refreshOverlayScreenRect(view: View? = currentView) {
        if (view == null || view.width <= 0 || view.height <= 0) {
            overlayScreenRect = null
            return
        }
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        overlayScreenRect = Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
    }

    private fun finishCaptureToPreSend() {
        val pendingAuto = autoJob
        autoJob = null
        pendingAuto?.cancel()

        val activeSession = captureSession
        captureSession = null
        cancelAnalysis()

        if (activeSession == null) {
            promoteForeground(capturing = false)
            if (lastFrames.isNotEmpty()) {
                showPreSendPanel(fromResult = false)
            } else {
                showIdleBubble()
            }
            return
        }

        showLoadingPill("正在整理画面…")
        analyzeJob = serviceScope.launch {
            val finalizeResult = try {
                pendingAuto?.join()
                withContext(Dispatchers.Default) {
                    activeSession.finalizeAndSnapshotWithMeta()
                }
            } catch (ce: CancellationException) {
                activeSession.stop()
                promoteForeground(capturing = false)
                throw ce
            }
            activeSession.stop()
            promoteForeground(capturing = false)

            val frames = finalizeResult.frames
            lastFrames = frames
            lastCaptureIncludesTailFrame = finalizeResult.tailAutoCaptured
            lastResult = null
            activeAnalysisSession = null
            lastArchiveRecordId = null
            lastExtraInstruction = ""
            lastAttemptLoadingLabel = ""
            lastAttemptFromSettingsEdit = false
            draftExtraInstruction = ""

            if (frames.isEmpty()) {
                Toast.makeText(
                    this@FloatingAssistantService,
                    "还没有采到聊天画面，请滑屏后再点总结",
                    Toast.LENGTH_SHORT,
                ).show()
                showIdleBubble()
                return@launch
            }

            showPreSendPanel(fromResult = false)
        }
    }

    private fun analyzeCachedFrames(
        extraInstruction: String = "",
        loadingLabel: String = "",
        fromSettingsEdit: Boolean = false,
    ) {
        cancelAnalysis()
        analyzeJob = serviceScope.launch {
            runAnalysisInCurrentJob(
                frames = lastFrames,
                extraInstruction = extraInstruction,
                loadingLabel = loadingLabel,
                fromSettingsEdit = fromSettingsEdit,
            )
        }
    }

    private suspend fun runAnalysisInCurrentJob(
        frames: List<CapturedFrame>,
        extraInstruction: String = "",
        loadingLabel: String = "",
        fromSettingsEdit: Boolean = false,
    ) {
        if (frames.isEmpty()) {
            Toast.makeText(this, "还没有采到聊天画面，请滑屏后再点总结", Toast.LENGTH_SHORT).show()
            showIdleBubble()
            return
        }

        lastFrames = frames
        lastExtraInstruction = extraInstruction
        lastAttemptLoadingLabel = loadingLabel
        lastAttemptFromSettingsEdit = fromSettingsEdit

        val settings = settingsStore.load()
        if (settings.baseUrl.isBlank() || settings.apiKey.isBlank() || settings.model.isBlank()) {
            showRetryCard("模型配置尚未完成（缺少地址、API Key 或模型名），点「去设置」填好后回来点「重试分析」即可。")
            return
        }

        val providerName = ProviderPresets.byId(settings.presetId).shortName
        val existingSession = activeAnalysisSession
        val canContinue = existingSession != null &&
            existingSession.canContinueWith(settings.imageDetailMode)

        if (canContinue && existingSession != null) {
            val loadingText = when {
                loadingLabel.isNotBlank() -> "正在延续对话按「$loadingLabel」重写…"
                fromSettingsEdit -> "正在按新设定续写回复…"
                else -> "正在延续对话重写回复…"
            }
            showLoadingPill(loadingText)

            val useTextOnly = !fromSettingsEdit && settings.textOnlyRefine && existingSession.latestResult.summary.isNotBlank()
            val followUp = FollowUpRequest(
                instruction = extraInstruction,
                relationHint = ChatPresets.relationById(settings.relationId).promptDesc,
                goalHint = ChatPresets.goalById(settings.goalId).promptDesc,
                preferredStyles = ChatPresets.resolveStylePrompts(settings.selectedReplyStyleIds),
                repliesPerStyle = settings.repliesPerStyle,
                personaHint = settings.personaHint,
                fromSettingsEdit = fromSettingsEdit,
                loadingLabel = loadingLabel,
                contextMode = if (useTextOnly) {
                    FollowUpContextMode.TEXT_ONLY_REFINE
                } else {
                    FollowUpContextMode.FULL_VISION_KV_CACHE
                },
            )
            val startedAtMs = SystemClock.elapsedRealtime()
            try {
                val result = withContext(Dispatchers.IO) {
                    aiClient.analyzeFollowUp(
                        config = settings.toAiProviderConfig(),
                        session = existingSession,
                        followUp = followUp,
                    )
                }
                val latencyMs = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(1L)
                val outcome = result.getOrNull()
                val sentImagesCount = outcome?.sentImagesCount ?: existingSession.sentImagesCount()
                val recordedPrompt = outcome?.sentPrompt ?: PromptBuilder.buildFollowUpUserPrompt(
                    followUp = followUp,
                    alreadyHasHumorousPlaybook = false,
                )

                if (settings.autoSaveArchive) {
                    val savedRecord = withContext(Dispatchers.IO) {
                        runCatching {
                            archiveStore.saveRecord(
                                providerName = providerName,
                                model = settings.model.trim(),
                                captureModeId = sessionMode.id,
                                imageDetailModeId = settings.imageDetailMode.id,
                                sentImagesCount = sentImagesCount,
                                frames = frames,
                                sentUserPrompt = "[多轮续聊 · 复用对话缓存]\n$recordedPrompt",
                                extraInstruction = extraInstruction,
                                latencyMs = latencyMs,
                                succeeded = result.isSuccess,
                                errorMessage = result.exceptionOrNull()?.message.orEmpty(),
                                analysis = outcome?.result,
                            )
                        }.getOrNull()
                    }
                    if (savedRecord != null) {
                        lastArchiveRecordId = savedRecord.id
                    }
                }

                result.fold(
                    onSuccess = { followUpOutcome ->
                        activeAnalysisSession = followUpOutcome.updatedSession
                        lastResult = followUpOutcome.result
                        settingsStore.markVisionModelVerified(settings.presetId, settings.model)
                        showResultSheet(followUpOutcome.result, frames.size)
                    },
                    onFailure = { err ->
                        showRetryCard(err.message ?: "AI 续写失败，请检查网络或模型配置")
                    },
                )
            } catch (_: CancellationException) {
                // User explicitly cancelled the request.
            }
            return
        }

        activeAnalysisSession = null
        val request = AnalysisRequest(
            frames = frames,
            userInstruction = extraInstruction,
            personaHint = settings.personaHint,
            relationHint = ChatPresets.relationById(settings.relationId).promptDesc,
            goalHint = ChatPresets.goalById(settings.goalId).promptDesc,
            preferredStyles = ChatPresets.resolveStylePrompts(settings.selectedReplyStyleIds),
            repliesPerStyle = settings.repliesPerStyle,
        )
        val sentImagesCount = frames.size
        showLoadingPill("正在发送 ${frames.size} 屏截图给视觉模型…")
        val sentPrompt = PromptBuilder.buildUserInstruction(request)
        val startedAtMs = SystemClock.elapsedRealtime()

        try {
            val result = try {
                var completedAnalysis: ChatAnalysisResult? = null
                aiClient.analyzeStream(
                    config = settings.toAiProviderConfig(),
                    request = request,
                ).collect { event ->
                    when (event) {
                        is StreamAnalysisEvent.Status -> {
                            showLoadingPill(event.text)
                        }
                        is StreamAnalysisEvent.Partial -> {
                            showStreamingPreviewCard(event.partialResult)
                        }
                        is StreamAnalysisEvent.Completed -> {
                            completedAnalysis = event.result
                        }
                    }
                }
                val finalAnalysis = completedAnalysis
                    ?: throw IllegalStateException("AI 未返回完整分析结果。")
                Result.success(finalAnalysis)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
            val latencyMs = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(1L)

            if (settings.autoSaveArchive) {
                val savedRecord = withContext(Dispatchers.IO) {
                    runCatching {
                        archiveStore.saveRecord(
                            providerName = providerName,
                            model = settings.model.trim(),
                            captureModeId = sessionMode.id,
                            imageDetailModeId = settings.imageDetailMode.id,
                            sentImagesCount = sentImagesCount,
                            frames = frames,
                            sentUserPrompt = sentPrompt,
                            extraInstruction = extraInstruction,
                            latencyMs = latencyMs,
                            succeeded = result.isSuccess,
                            errorMessage = result.exceptionOrNull()?.message.orEmpty(),
                            analysis = result.getOrNull(),
                        )
                    }.getOrNull()
                }
                if (savedRecord != null) {
                    lastArchiveRecordId = savedRecord.id
                }
            }

            result.fold(
                onSuccess = { analysis ->
                    activeAnalysisSession = AnalysisSession.createFromInitial(
                        request = request,
                        imageDetailMode = settings.imageDetailMode,
                        result = analysis,
                    )
                    lastResult = analysis
                    settingsStore.markVisionModelVerified(settings.presetId, settings.model)
                    showResultSheet(analysis, frames.size)
                },
                onFailure = { err ->
                    showRetryCard(err.message ?: "AI 总结失败，请检查网络或模型配置")
                },
            )
        } catch (_: CancellationException) {
            // User explicitly cancelled the request.
        }
    }

    private fun cancelAnalysis() {
        analyzeJob?.cancel()
        analyzeJob = null
    }

    private fun stopCaptureSession() {
        singleShotCaptureMode = false
        autoJob?.cancel()
        autoJob = null
        captureSession?.stop()
        captureSession = null
    }

    private fun cancelCollapsedMemoryTtl() {
        collapsedMemoryTtlJob?.cancel()
        collapsedMemoryTtlJob = null
    }

    private fun clearMemoryFrames() {
        cancelCollapsedMemoryTtl()
        lastFrames = emptyList()
        lastCaptureIncludesTailFrame = false
        lastCaptureWasCropped = true
        lastArchiveRecordId = null
        lastExtraInstruction = ""
        lastAttemptLoadingLabel = ""
        lastAttemptFromSettingsEdit = false
        lastResult = null
        activeAnalysisSession = null
        lastErrorMessage = ""
        draftExtraInstruction = ""
        collapsedRestore = null
    }

    private fun openArchiveInApp(recordId: String?) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (!recordId.isNullOrBlank()) {
                putExtra(MainActivity.EXTRA_OPEN_ARCHIVE_ID, recordId)
            }
        }
        clearMemoryFrames()
        showIdleBubble()
        startActivity(intent)
    }

    // region Overlay Views

    private fun cancelIdleAutoStop() {
        idleAutoStopJob?.cancel()
        idleAutoStopJob = null
    }

    private fun scheduleIdleAutoStop() {
        cancelIdleAutoStop()
        val minutes = runCatching { settingsStore.load().autoStopBubbleIdleMinutes }.getOrDefault(5)
        if (minutes <= 0) return
        val timeoutMs = minutes * 60L * 1000L
        idleAutoStopJob = serviceScope.launch {
            delay(timeoutMs)
            idleAutoStopJob = null
            if (captureSession == null && analyzeJob?.isActive != true && collapsedRestore == null) {
                setRunningState(false)
                clearMemoryFrames()
                removeOverlay()
                Toast.makeText(
                    this@FloatingAssistantService,
                    "悬浮球空闲满 $minutes 分钟，已自动关闭防风控",
                    Toast.LENGTH_SHORT,
                ).show()
                stopSelf()
            }
        }
    }

    private fun showIdleBubble() {
        cancelCollapsedMemoryTtl()
        collapsedRestore = null
        showBubble(
            label = "屏语",
            accent = false,
            onLongPress = { showBubbleQuickMenu(hasSavedResult = false) },
        ) {
            cancelIdleAutoStop()
            singleShotCaptureMode = false
            launchProjectionConsent()
        }
        scheduleIdleAutoStop()
    }

    private fun collapseTo(label: String, restore: () -> Unit) {
        removeOverlay()
        cancelCollapsedMemoryTtl()
        collapsedRestore = restore
        collapsedMemoryTtlJob = serviceScope.launch {
            delay(COLLAPSED_MEMORY_TTL_MS)
            collapsedMemoryTtlJob = null
            if (collapsedRestore != null && captureSession == null && analyzeJob?.isActive != true) {
                clearMemoryFrames()
                if (Settings.canDrawOverlays(this@FloatingAssistantService)) {
                    showIdleBubble()
                } else {
                    removeOverlay()
                    stopSelf()
                }
                Toast.makeText(
                    this@FloatingAssistantService,
                    "长时间未使用，已自动清空暂存画面",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        val restoreFn = restore
        showBubble(
            label = label,
            accent = true,
            onLongPress = { showBubbleQuickMenu(hasSavedResult = true) },
        ) {
            cancelCollapsedMemoryTtl()
            val r = collapsedRestore
            collapsedRestore = null
            if (r != null) {
                r()
            } else {
                singleShotCaptureMode = false
                launchProjectionConsent()
            }
        }
    }

    private fun showBubbleQuickMenu(hasSavedResult: Boolean) {
        val savedRestore = collapsedRestore
        cancelIdleAutoStop()
        removeOverlay()
        activeOverlayRebuilder = { showBubbleQuickMenu(hasSavedResult) }
        val palette = OverlayTheme.resolve(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedBg(palette.panelBg, dp(16).toFloat(), palette.panelBorder)
            elevation = dp(10).toFloat()
        }
        val title = TextView(this).apply {
            text = "屏语快捷操作"
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), 0, dp(4), dp(8))
        }
        root.addView(title)

        fun addMenuItem(label: String, bg: Int, fg: Int, onClick: () -> Unit) {
            val btn = makePillButton(label, bg, fg) { onClick() }.apply {
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) }
            }
            root.addView(btn)
        }

        addMenuItem("⚡ 单屏秒分析（免翻页）", palette.accent, Color.WHITE) {
            cancelCollapsedMemoryTtl()
            collapsedRestore = null
            singleShotCaptureMode = true
            launchProjectionConsent()
        }
        addMenuItem("滑屏长截图", palette.neutralBtnBg, palette.neutralBtnFg) {
            cancelCollapsedMemoryTtl()
            collapsedRestore = null
            singleShotCaptureMode = false
            launchProjectionConsent()
        }
        if (hasSavedResult && savedRestore != null) {
            addMenuItem("恢复上次结果", palette.accentSoftBg, palette.accentSoftFg) {
                cancelCollapsedMemoryTtl()
                collapsedRestore = null
                savedRestore()
            }
        }
        addMenuItem("关闭悬浮球", palette.dangerBtnBg, palette.dangerBtnFg) {
            setRunningState(false)
            cancelIdleAutoStop()
            cancelAnalysis()
            stopCaptureSession()
            clearMemoryFrames()
            removeOverlay()
            Toast.makeText(this, "已关闭悬浮球", Toast.LENGTH_SHORT).show()
            stopSelf()
        }
        addMenuItem("返回悬浮球", palette.chipUnselectedBg, palette.chipUnselectedFg) {
            if (hasSavedResult && savedRestore != null) {
                collapseTo("屏语·结果", savedRestore)
            } else {
                showIdleBubble()
            }
        }

        val (screenW, _) = resolveScreenSize()
        val safeInsets = resolveSafeInsets()
        val params = baseOverlayParams(focusable = false).apply {
            width = minOf((screenW * 0.68f).toInt(), dp(260))
            gravity = Gravity.CENTER_VERTICAL or if (bubbleEdge.isRight) Gravity.END else Gravity.START
            x = dp(12)
            y = 0
        }
        addOverlay(root, params)
    }

    private fun showBubble(
        label: String,
        accent: Boolean,
        initialMode: BubbleDockMode = BubbleDockMode.EXPANDED,
        onLongPress: (() -> Unit)? = null,
        onClick: () -> Unit,
    ) {
        removeOverlay()
        activeOverlayRebuilder = { showBubble(label, accent, bubbleDockMode, onLongPress, onClick) }

        val anchor = settingsStore.loadBubbleAnchor()
        bubbleEdge = BubbleEdge.fromSnapRight(anchor.snapRight)
        bubbleDockMode = initialMode

        val root = FrameLayout(this)

        val expandedView = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = if (accent) {
                roundedBg(Color.parseColor("#E6237A5E"), dp(22).toFloat(), Color.parseColor("#886EE7B7"))
            } else {
                roundedBg(Color.parseColor("#E64B57D1"), dp(22).toFloat(), Color.parseColor("#55FFFFFF"))
            }
            elevation = dp(6).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
            visibility = if (initialMode == BubbleDockMode.EXPANDED) View.VISIBLE else View.GONE
        }

        val dockedWidthPx = dp(22)
        val dockedHeightPx = dp(50)
        val dockPillWidthPx = dp(15)
        val dockPillHeightPx = dp(44)
        val dockCornerRadius = dp(9).toFloat()
        val dockFillColor = if (accent) Color.parseColor("#DB237A5E") else Color.parseColor("#CC4B57D1")
        val dockStrokeColor = if (accent) Color.parseColor("#886EE7B7") else Color.parseColor("#55FFFFFF")
        val dockGripColor = if (accent) Color.parseColor("#FF86EFAC") else Color.parseColor("#E6FFFFFF")

        val dockGripBar = View(this).apply {
            background = roundedBg(dockGripColor, dp(2).toFloat())
            layoutParams = FrameLayout.LayoutParams(dp(3), dp(16), Gravity.CENTER)
        }
        val dockHandlePill = FrameLayout(this).apply {
            elevation = dp(4).toFloat()
            addView(dockGripBar)
            layoutParams = FrameLayout.LayoutParams(
                dockPillWidthPx,
                dockPillHeightPx,
                if (bubbleEdge.isRight) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL,
            )
        }
        val dockedView = FrameLayout(this).apply {
            addView(dockHandlePill)
            layoutParams = FrameLayout.LayoutParams(dockedWidthPx, dockedHeightPx)
            visibility = if (initialMode == BubbleDockMode.DOCKED) View.VISIBLE else View.GONE
        }

        fun updateDockedEdgeVisual(edge: BubbleEdge) {
            val lp = dockHandlePill.layoutParams as FrameLayout.LayoutParams
            lp.gravity = if (edge.isRight) {
                Gravity.END or Gravity.CENTER_VERTICAL
            } else {
                Gravity.START or Gravity.CENTER_VERTICAL
            }
            dockHandlePill.layoutParams = lp
            dockHandlePill.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = if (edge.isRight) {
                    floatArrayOf(dockCornerRadius, dockCornerRadius, 0f, 0f, 0f, 0f, dockCornerRadius, dockCornerRadius)
                } else {
                    floatArrayOf(0f, 0f, dockCornerRadius, dockCornerRadius, dockCornerRadius, dockCornerRadius, 0f, 0f)
                }
                setColor(dockFillColor)
                setStroke(dp(1), dockStrokeColor)
            }
        }

        fun buildBubbleMetrics(): BubbleDockMetrics {
            val (screenW, screenH) = resolveScreenSize()
            val safeInsets = resolveSafeInsets()
            val (expW, expH) = measureViewSize(expandedView)
            return BubbleDockMetrics(
                screenWidth = screenW,
                screenHeight = screenH,
                safeTop = safeInsets.top,
                safeBottom = safeInsets.bottom,
                expandedWidth = expW.coerceAtLeast(dp(56)),
                expandedHeight = expH.coerceAtLeast(dp(38)),
                dockedWidth = dockedWidthPx,
                dockedHeight = dockedHeightPx,
                expandedEdgeMargin = dp(10),
                verticalMargin = dp(6),
            )
        }

        root.addView(expandedView)
        root.addView(dockedView)
        root.alpha = if (initialMode == BubbleDockMode.DOCKED) 0.78f else 1f
        updateDockedEdgeVisual(bubbleEdge)

        val initialMetrics = buildBubbleMetrics()
        val initialPos = FloatingBubbleDockModel.positionForFraction(
            edge = bubbleEdge,
            mode = initialMode,
            yFraction = anchor.yFraction,
            metrics = initialMetrics,
        )
        val params = baseOverlayParams(focusable = false).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialPos.x
            y = initialPos.y
        }

        fun cancelBubbleAnimations() {
            idleDimJob?.cancel()
            idleDimJob = null
            bubbleSnapAnimator?.cancel()
            bubbleSnapAnimator = null
            root.animate().cancel()
            expandedView.animate().cancel()
            expandedView.scaleX = 1f
            expandedView.scaleY = 1f
        }

        fun applyBubbleMode(
            targetMode: BubbleDockMode,
            targetEdge: BubbleEdge,
            animatePop: Boolean = false,
        ) {
            if (currentView !== root || !root.isAttachedToWindow) return
            cancelBubbleAnimations()
            val metrics = buildBubbleMetrics()
            val fromHeight = if (bubbleDockMode == BubbleDockMode.DOCKED) {
                metrics.dockedHeight
            } else {
                metrics.expandedHeight
            }
            bubbleDockMode = targetMode
            bubbleEdge = targetEdge
            updateDockedEdgeVisual(targetEdge)

            expandedView.visibility = if (targetMode == BubbleDockMode.EXPANDED) View.VISIBLE else View.GONE
            dockedView.visibility = if (targetMode == BubbleDockMode.DOCKED) View.VISIBLE else View.GONE
            root.alpha = if (targetMode == BubbleDockMode.DOCKED) 0.78f else 1f

            val targetPos = FloatingBubbleDockModel.transitionPosition(
                currentY = params.y,
                fromHeight = fromHeight,
                targetEdge = targetEdge,
                targetMode = targetMode,
                metrics = metrics,
            )
            params.x = targetPos.x
            params.y = targetPos.y
            runCatching { windowManager.updateViewLayout(root, params) }

            if (animatePop && targetMode == BubbleDockMode.EXPANDED) {
                expandedView.scaleX = 0.88f
                expandedView.scaleY = 0.88f
                expandedView.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(150L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
            root.post {
                if (currentView === root && root.isAttachedToWindow) {
                    applyEdgeGestureExclusion(root)
                    refreshOverlayScreenRect(root)
                }
            }
        }

        fun animateBubbleXTo(
            targetX: Int,
            durationMs: Long,
            onComplete: (() -> Unit)? = null,
        ) {
            bubbleSnapAnimator?.cancel()
            bubbleSnapAnimator = null
            val startX = params.x
            if (startX == targetX) {
                onComplete?.invoke()
                return
            }
            var cancelled = false
            val animator = ValueAnimator.ofInt(startX, targetX).apply {
                duration = durationMs
                interpolator = DecelerateInterpolator()
                addUpdateListener { valueAnimator ->
                    if (cancelled || currentView !== root || !root.isAttachedToWindow) return@addUpdateListener
                    params.x = valueAnimator.animatedValue as Int
                    runCatching { windowManager.updateViewLayout(root, params) }
                    refreshOverlayScreenRect(root)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (bubbleSnapAnimator === animation) {
                            bubbleSnapAnimator = null
                        }
                        if (!cancelled && currentView === root && root.isAttachedToWindow) {
                            onComplete?.invoke()
                        }
                    }
                })
            }
            bubbleSnapAnimator = animator
            animator.start()
        }

        fun scheduleBubbleAutoDock() {
            if (bubbleDockMode == BubbleDockMode.DOCKED) return
            idleDimJob?.cancel()
            idleDimJob = serviceScope.launch {
                delay(FloatingBubbleDockModel.DEFAULT_IDLE_DOCK_DELAY_MS)
                if (currentView !== root || !root.isAttachedToWindow) return@launch
                if (bubbleDockMode != BubbleDockMode.EXPANDED) return@launch
                val metrics = buildBubbleMetrics()
                val edge = bubbleEdge
                val slideTargetX = if (edge.isRight) {
                    (metrics.screenWidth - metrics.expandedWidth).coerceAtLeast(0)
                } else {
                    0
                }
                animateBubbleXTo(targetX = slideTargetX, durationMs = 140L) {
                    applyBubbleMode(BubbleDockMode.DOCKED, edge, animatePop = false)
                }
            }
        }

        attachBubbleDragAndClick(
            root = root,
            params = params,
            expandedView = expandedView,
            dockedView = dockedView,
            buildMetrics = ::buildBubbleMetrics,
            onTouchDown = {
                cancelBubbleAnimations()
                if (bubbleDockMode == BubbleDockMode.EXPANDED) {
                    root.alpha = 1f
                }
            },
            onStartDragFromDocked = {
                bubbleDockMode = BubbleDockMode.EXPANDED
                expandedView.visibility = View.VISIBLE
                dockedView.visibility = View.GONE
                root.alpha = 1f
            },
            onTap = {
                when (FloatingBubbleDockModel.onTap(bubbleDockMode)) {
                    BubbleTapOutcome.EXPAND -> {
                        applyBubbleMode(BubbleDockMode.EXPANDED, bubbleEdge, animatePop = true)
                        scheduleBubbleAutoDock()
                    }

                    BubbleTapOutcome.TRIGGER_ACTION -> {
                        cancelBubbleAnimations()
                        onClick()
                    }
                }
            },
            onLongPress = onLongPress?.let { lp ->
                {
                    cancelBubbleAnimations()
                    vibrateSubtleTick()
                    lp()
                }
            },
            onDragFinished = { snapResult ->
                bubbleEdge = snapResult.edge
                updateDockedEdgeVisual(snapResult.edge)
                settingsStore.saveBubbleAnchor(
                    BubbleAnchor(
                        snapRight = snapResult.edge.isRight,
                        yFraction = snapResult.yFraction,
                    ),
                )
                params.y = snapResult.position.y
                runCatching { windowManager.updateViewLayout(root, params) }
                animateBubbleXTo(targetX = snapResult.position.x, durationMs = 180L) {
                    applyEdgeGestureExclusion(root)
                    refreshOverlayScreenRect(root)
                }
                scheduleBubbleAutoDock()
            },
            onTouchCancelled = {
                if (bubbleDockMode == BubbleDockMode.EXPANDED) {
                    scheduleBubbleAutoDock()
                }
            },
        )

        activeBubbleExpander = {
            if (currentView === root && root.isAttachedToWindow) {
                if (bubbleDockMode == BubbleDockMode.DOCKED) {
                    applyBubbleMode(BubbleDockMode.EXPANDED, bubbleEdge, animatePop = true)
                } else {
                    root.alpha = 1f
                }
                scheduleBubbleAutoDock()
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (currentView === v) {
                    applyEdgeGestureExclusion(v)
                }
            }
        }

        addOverlay(root, params)
        root.post {
            if (currentView !== root || !root.isAttachedToWindow) return@post
            val metrics = buildBubbleMetrics()
            if (bubbleEdge.isRight) {
                val alignedX = FloatingBubbleDockModel.xFor(bubbleEdge, bubbleDockMode, metrics)
                if (params.x != alignedX) {
                    params.x = alignedX
                    runCatching { windowManager.updateViewLayout(root, params) }
                }
            }
            applyEdgeGestureExclusion(root)
            refreshOverlayScreenRect(root)
            if (initialMode == BubbleDockMode.EXPANDED) {
                scheduleBubbleAutoDock()
            }
        }
    }

    private fun measureViewSize(view: View): Pair<Int, Int> {
        val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(spec, spec)
        return view.measuredWidth to view.measuredHeight
    }

    private fun applyEdgeGestureExclusion(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && view.width > 0 && view.height > 0) {
            view.systemGestureExclusionRects = listOf(Rect(0, 0, view.width, view.height))
        }
    }

    private fun attachBubbleDragAndClick(
        root: FrameLayout,
        params: WindowManager.LayoutParams,
        expandedView: View,
        dockedView: View,
        buildMetrics: () -> BubbleDockMetrics,
        onTouchDown: () -> Unit,
        onStartDragFromDocked: () -> Unit,
        onTap: () -> Unit,
        onLongPress: (() -> Unit)? = null,
        onDragFinished: (com.chatlens.core.overlay.BubbleSnapResult) -> Unit,
        onTouchCancelled: () -> Unit,
    ) {
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false
        var longPressed = false
        var longPressJob: Job? = null
        val slop = dp(8)

        root.setOnTouchListener { v, event ->
            val metrics = buildMetrics()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    onTouchDown()
                    initialX = params.x
                    initialY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    longPressed = false
                    longPressJob?.cancel()
                    if (onLongPress != null) {
                        longPressJob = serviceScope.launch {
                            delay(500L)
                            if (!moved && currentView === root && root.isAttachedToWindow) {
                                longPressed = true
                                onLongPress()
                            }
                        }
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) {
                        moved = true
                        longPressJob?.cancel()
                        longPressJob = null
                        if (longPressed) return@setOnTouchListener true
                        if (bubbleDockMode == BubbleDockMode.DOCKED) {
                            onStartDragFromDocked()
                            val startPos = FloatingBubbleDockModel.resolveDragStartFromDocked(
                                fingerRawX = event.rawX,
                                fingerRawY = event.rawY,
                                metrics = metrics,
                            )
                            params.x = startPos.x
                            params.y = startPos.y
                            initialX = startPos.x
                            initialY = startPos.y
                            downRawX = event.rawX
                            downRawY = event.rawY
                            runCatching { windowManager.updateViewLayout(v, params) }
                            refreshOverlayScreenRect(v)
                            return@setOnTouchListener true
                        }
                    }
                    if (moved) {
                        val moveDx = (event.rawX - downRawX).toInt()
                        val moveDy = (event.rawY - downRawY).toInt()
                        val activeWidth = if (bubbleDockMode == BubbleDockMode.DOCKED) {
                            dockedView.width.takeIf { it > 0 } ?: metrics.dockedWidth
                        } else {
                            expandedView.width.takeIf { it > 0 } ?: metrics.expandedWidth
                        }
                        val activeHeight = if (bubbleDockMode == BubbleDockMode.DOCKED) {
                            dockedView.height.takeIf { it > 0 } ?: metrics.dockedHeight
                        } else {
                            expandedView.height.takeIf { it > 0 } ?: metrics.expandedHeight
                        }
                        val maxX = (metrics.screenWidth - activeWidth).coerceAtLeast(0)
                        params.x = (initialX + moveDx).coerceIn(0, maxX)
                        params.y = FloatingBubbleDockModel.clampY(initialY + moveDy, activeHeight, metrics)
                        runCatching { windowManager.updateViewLayout(v, params) }
                        refreshOverlayScreenRect(v)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    longPressJob?.cancel()
                    longPressJob = null
                    if (longPressed) {
                        longPressed = false
                        return@setOnTouchListener true
                    }
                    if (!moved) {
                        onTap()
                    } else {
                        val snapResult = FloatingBubbleDockModel.resolveSnapAfterDrag(
                            currentX = params.x,
                            currentY = params.y,
                            viewWidth = expandedView.width.takeIf { it > 0 } ?: metrics.expandedWidth,
                            viewHeight = expandedView.height.takeIf { it > 0 } ?: metrics.expandedHeight,
                            metrics = metrics,
                        )
                        onDragFinished(snapResult)
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    longPressJob?.cancel()
                    longPressJob = null
                    longPressed = false
                    if (moved) {
                        val snapResult = FloatingBubbleDockModel.resolveSnapAfterDrag(
                            currentX = params.x,
                            currentY = params.y,
                            viewWidth = expandedView.width.takeIf { it > 0 } ?: metrics.expandedWidth,
                            viewHeight = expandedView.height.takeIf { it > 0 } ?: metrics.expandedHeight,
                            metrics = metrics,
                        )
                        onDragFinished(snapResult)
                    } else {
                        onTouchCancelled()
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun showCapturingPill() {
        removeOverlay()
        activeOverlayRebuilder = { showCapturingPill() }
        val palette = OverlayTheme.resolve(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedBg(palette.panelBg, dp(24).toFloat(), palette.panelBorder)
            elevation = dp(8).toFloat()
        }

        val statusCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val countTv = TextView(this).apply {
            text = lastPillCountText
            setTextColor(palette.successFg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val hintTv = TextView(this).apply {
            text = lastPillHintText.ifBlank {
                if (sessionMode == CaptureMode.AUTO_SCROLL) "准备自动长截图…" else "请上下滑动聊天记录…"
            }
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusCol.addView(countTv)
        statusCol.addView(hintTv)

        val modeChip = makePillButton("自动", palette.modeAutoBg, palette.modeAutoFg) {
            toggleCaptureMode()
        }
        val summarizeBtn = makePillButton("总结", palette.accent, Color.WHITE, filterObscured = true) {
            finishCaptureToPreSend()
        }
        val manualBtn = makePillButton("+1", palette.neutralBtnBg, palette.neutralBtnFg) {
            captureSession?.captureManualNow()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(6)
            }
        }
        val cancelBtn = makePillButton("✕", palette.dangerBtnBg, palette.dangerBtnFg) {
            stopCaptureSession()
            clearMemoryFrames()
            promoteForeground(capturing = false)
            showIdleBubble()
        }

        container.addView(statusCol)
        container.addView(modeChip)
        container.addView(space(dp(6)))
        container.addView(summarizeBtn)
        container.addView(manualBtn)
        container.addView(space(dp(6)))
        container.addView(cancelBtn)

        pillCountView = countTv
        pillHintView = hintTv
        modeChipView = modeChip
        manualBtnView = manualBtn
        refreshPillModeUi()

        val (screenW, _) = resolveScreenSize()
        val safeInsets = resolveSafeInsets()
        val params = baseOverlayParams(focusable = false).apply {
            width = minOf((screenW * 0.94f).toInt(), dp(520))
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = safeInsets.top + dp(10)
        }

        attachDragAndClick(
            view = container,
            params = params,
            snapToEdge = false,
            onClick = {},
        )
        addOverlay(container, params)
    }

    private fun updateCapturingPill(progress: CaptureProgress) {
        val countText = "● 已采 ${progress.capturedCount}/${progress.maxFrames} 屏"
        lastPillCountText = countText
        lastPillHintText = progress.statusText
        pillCountView?.text = countText
        pillHintView?.text = progress.statusText
        if (progress.justCaptured) {
            vibrateSubtleTick()
        }
    }

    private fun showLoadingPill(message: String) {
        removeOverlay()
        activeOverlayRebuilder = { showLoadingPill(message) }
        val palette = OverlayTheme.resolve(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(10), dp(8))
            background = roundedBg(palette.panelBg, dp(24).toFloat(), palette.panelBorder)
            elevation = dp(8).toFloat()
        }
        val label = TextView(this).apply {
            text = "⏳ $message"
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, 0, dp(10), 0)
        }
        val cancelBtn = makePillButton("取消", palette.dangerBtnBg, palette.dangerBtnFg) {
            cancelAnalysis()
            if (lastFrames.isNotEmpty()) {
                showRetryCard("已取消本次分析，你可以点击「重试分析」或「清空」。")
            } else {
                showIdleBubble()
            }
        }
        container.addView(label)
        container.addView(cancelBtn)

        val safeInsets = resolveSafeInsets()
        val params = baseOverlayParams(focusable = false, secure = true).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = safeInsets.top + dp(10)
        }
        addOverlay(container, params)
    }

    private fun showStreamingPreviewCard(partial: ChatAnalysisResult) {
        removeOverlay()
        activeOverlayRebuilder = { showStreamingPreviewCard(partial) }
        val palette = OverlayTheme.resolve(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedBg(palette.panelBg, dp(18).toFloat(), palette.panelBorder)
            elevation = dp(10).toFloat()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = if (partial.replies.isNotEmpty()) {
                "⏳ 正在生成回复（已出 ${partial.replies.size} 条）…"
            } else {
                "⏳ 已解析脉络，正在生成回复…"
            }
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val cancelBtn = makePillButton("取消", palette.dangerBtnBg, palette.dangerBtnFg) {
            cancelAnalysis()
            if (lastFrames.isNotEmpty()) {
                showRetryCard("已取消本次分析，你可以点击「重试分析」或「清空」。")
            } else {
                showIdleBubble()
            }
        }
        header.addView(title)
        header.addView(cancelBtn)
        root.addView(header)

        if (partial.summary.isNotBlank()) {
            root.addView(
                TextView(this).apply {
                    text = partial.summary
                    setTextColor(palette.textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    maxLines = 4
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(8), 0, 0)
                },
            )
        }
        for (reply in partial.replies.take(3)) {
            root.addView(
                TextView(this).apply {
                    text = "${reply.style.ifBlank { "回复" }}：${reply.text}"
                    setTextColor(palette.textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    background = roundedBg(palette.cardBg, dp(10).toFloat(), palette.cardBorder)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(6) }
                },
            )
        }

        val (screenW, _) = resolveScreenSize()
        val safeInsets = resolveSafeInsets()
        val params = baseOverlayParams(focusable = false, secure = true).apply {
            width = minOf((screenW * 0.92f).toInt(), dp(520))
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = safeInsets.bottom + dp(12)
        }
        addOverlay(root, params)
    }

    private fun showRetryCard(errorMessage: String) {
        removeOverlay()
        activeOverlayRebuilder = { showRetryCard(errorMessage) }
        val palette = OverlayTheme.resolve(this)
        lastErrorMessage = errorMessage
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedBg(palette.panelBg, dp(18).toFloat(), palette.errorPanelBorder)
            elevation = dp(10).toFloat()
        }

        val title = TextView(this).apply {
            text = "分析未完成（已保留 ${lastFrames.size} 屏画面）"
            setTextColor(palette.dangerTitleFg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val detail = TextView(this).apply {
            text = errorMessage
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(6), 0, dp(12))
            maxLines = 4
        }

        val actionsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val dismissBtn = makePillButton("清空", palette.dangerBtnBg, palette.dangerBtnFg) {
            clearMemoryFrames()
            showIdleBubble()
        }
        val collapseBtn = makePillButton("收起", palette.neutralBtnBg, palette.neutralBtnFg) {
            collapseTo("屏语·待重试") { showRetryCard(lastErrorMessage) }
        }
        val archiveId = lastArchiveRecordId
        val editModeBtn = makePillButton("换设定", palette.neutralBtnBg, palette.neutralBtnFg) {
            showPreSendPanel(fromResult = lastResult != null, expandSettingsInitially = true)
        }
        val settingsBtn = makePillButton("去设置", palette.neutralBtnBg, palette.neutralBtnFg) {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }
        val retryBtn = makePillButton("重试分析", palette.accent, Color.WHITE, filterObscured = true) {
            analyzeCachedFrames(
                extraInstruction = lastExtraInstruction,
                loadingLabel = lastAttemptLoadingLabel,
                fromSettingsEdit = lastAttemptFromSettingsEdit,
            )
        }
        actions.addView(dismissBtn)
        actions.addView(space(dp(6)))
        actions.addView(collapseBtn)
        if (!archiveId.isNullOrBlank()) {
            actions.addView(space(dp(6)))
            actions.addView(
                makePillButton("看留档", palette.neutralBtnBg, palette.neutralBtnFg) {
                    openArchiveInApp(archiveId)
                },
            )
        }
        actions.addView(space(dp(6)))
        actions.addView(editModeBtn)
        actions.addView(space(dp(6)))
        actions.addView(settingsBtn)
        actions.addView(space(dp(6)))
        actions.addView(retryBtn)
        actionsScroll.addView(actions)

        root.addView(title)
        root.addView(detail)
        root.addView(actionsScroll)

        val (screenW, _) = resolveScreenSize()
        val safeInsets = resolveSafeInsets()
        val params = baseOverlayParams(focusable = false, secure = true).apply {
            width = minOf((screenW * 0.90f).toInt(), dp(520))
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = safeInsets.bottom + dp(16)
        }
        addOverlay(root, params)
    }

    private fun showPreSendPanel(
        fromResult: Boolean,
        expandSettingsInitially: Boolean = fromResult,
    ) {
        removeOverlay()
        var settingsExpanded = expandSettingsInitially
        activeOverlayRebuilder = {
            showPreSendPanel(
                fromResult = fromResult,
                expandSettingsInitially = settingsExpanded,
            )
        }
        val palette = OverlayTheme.resolve(this)
        val settings = settingsStore.load()
        var relationId = settings.relationId
        var goalId = settings.goalId
        val styles = settings.selectedReplyStyleIds.toMutableList()
        var persona = settings.personaHint
        var perStyle = settings.repliesPerStyle
        var cropPrefEnabled = settings.cropSensitiveBars
        var cropInProgress = false
        var openDropdown: String? = null

        val thumbBitmaps = mutableListOf<Bitmap>()
        val thumbImageViews = mutableListOf<ImageView>()
        var thumbLoadJob: Job? = null
        var cropJob: Job? = null
        var panelDetached = false
        var thumbGen = 0L

        fun recycleThumbBitmaps() {
            thumbGen += 1L
            thumbLoadJob?.cancel()
            thumbLoadJob = null
            for (iv in thumbImageViews) {
                iv.setImageDrawable(null)
            }
            thumbImageViews.clear()
            for (bmp in thumbBitmaps) {
                if (!bmp.isRecycled) bmp.recycle()
            }
            thumbBitmaps.clear()
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedBg(palette.panelBg, dp(18).toFloat(), palette.panelBorder)
            elevation = dp(10).toFloat()
        }
        root.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    panelDetached = false
                }

                override fun onViewDetachedFromWindow(v: View) {
                    panelDetached = true
                    cropJob?.cancel()
                    cropJob = null
                    recycleThumbBitmaps()
                }
            },
        )

        // 1. Header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "发送前确认 · ${lastFrames.size} 屏"
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val budget = RequestCostEstimator.estimate(
            frames = lastFrames,
            imageDetailMode = settings.imageDetailMode,
            modelId = settings.model,
            extraTextChars = draftExtraInstruction.length,
        )
        val statusTv = TextView(this).apply {
            text = "${settings.imageDetailMode.label} · ${RequestCostEstimator.formatTokens(budget.estimatedInputTokens)}"
            setTextColor(if (budget.isOverBudgetWarning) palette.warnFg else palette.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        header.addView(title)
        header.addView(statusTv)
        root.addView(header)

        val tailNotice: TextView? = if (!fromResult) {
            TextView(this).apply {
                text = "含自动补抓的当前尾屏，请确认无敏感通知"
                setTextColor(if (palette.isDark) Color.parseColor("#FFE08A") else Color.parseColor("#92400E"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = roundedBg(
                    if (palette.isDark) Color.parseColor("#3B3014") else Color.parseColor("#FEF3C7"),
                    dp(10).toFloat(),
                    if (palette.isDark) Color.parseColor("#B4881E") else Color.parseColor("#D97706"),
                )
                visibility = if (lastCaptureIncludesTailFrame) View.VISIBLE else View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(8)
                }
            }.also { root.addView(it) }
        } else {
            null
        }

        val lowEntropyNotice = TextView(this).apply {
            setTextColor(if (palette.isDark) Color.parseColor("#FFE08A") else Color.parseColor("#92400E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedBg(
                if (palette.isDark) Color.parseColor("#3B3014") else Color.parseColor("#FEF3C7"),
                dp(10).toFloat(),
                if (palette.isDark) Color.parseColor("#B4881E") else Color.parseColor("#D97706"),
            )
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6)
            }
        }.also { root.addView(it) }

        val (screenW, screenH) = resolveScreenSize()
        val safeInsets = resolveSafeInsets()
        val usableHeight = (screenH - safeInsets.top - safeInsets.bottom).coerceAtLeast(dp(360))
        val thumbHeightPx = dp(if (usableHeight < dp(520)) 64 else 82)
        val thumbWidthPx = dp(if (usableHeight < dp(520)) 46 else 58)
        val thumbDecodeTargetW = thumbWidthPx.coerceAtLeast(120)
        val thumbDecodeTargetH = thumbHeightPx.coerceAtLeast(160)

        // 1b. Horizontal thumbnail strip (tap to preview, tap ✕ to remove single frame)
        val thumbScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
            }
        }
        val thumbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        thumbScroll.addView(thumbRow)
        root.addView(thumbScroll)

        // 1c. Compact privacy crop toggle row
        val cropToggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedBg(palette.cardBg, dp(10).toFloat(), palette.cardBorder)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6)
            }
        }
        val cropToggleLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val cropToggleBadge = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(7), dp(2), dp(7), dp(2))
        }
        cropToggleRow.addView(cropToggleLabel)
        cropToggleRow.addView(space(dp(6)))
        cropToggleRow.addView(cropToggleBadge)
        root.addView(cropToggleRow)

        val styleChips = mutableListOf<Pair<String, TextView>>()
        val countChips = mutableListOf<Pair<Int, TextView>>()
        lateinit var extraInput: EditText
        lateinit var settingsSummaryTv: TextView
        lateinit var settingsToggleTv: TextView
        lateinit var settingsBodyWrap: LinearLayout
        lateinit var relationTrigger: LinearLayout
        lateinit var relationValueTv: TextView
        lateinit var relationArrowTv: TextView
        lateinit var goalTrigger: LinearLayout
        lateinit var goalValueTv: TextView
        lateinit var goalArrowTv: TextView
        lateinit var dropdownCard: LinearLayout
        lateinit var clearStylesBtn: TextView
        lateinit var resetStylesBtn: TextView
        lateinit var personaRow: LinearLayout
        lateinit var personaTv: TextView
        lateinit var clearPersonaBtn: TextView
        lateinit var sendBtn: TextView
        lateinit var refreshAll: () -> Unit
        lateinit var populateThumbStrip: () -> Unit

        fun deleteFrameAt(index: Int) {
            if (cropInProgress) return
            val oldSize = lastFrames.size
            if (index !in 0 until oldSize) return
            val removedLast = index == oldSize - 1
            val remaining = lastFrames.toMutableList()
                .apply { removeAt(index) }
                .mapIndexed { idx, frame -> frame.copy(index = idx + 1) }
            lastFrames = remaining
            if (removedLast && lastCaptureIncludesTailFrame) {
                lastCaptureIncludesTailFrame = false
            }
            activeAnalysisSession = null
            if (remaining.isEmpty()) {
                clearMemoryFrames()
                Toast.makeText(this@FloatingAssistantService, "已清空全部画面", Toast.LENGTH_SHORT).show()
                showIdleBubble()
                return
            }
            refreshAll()
            populateThumbStrip()
        }

        populateThumbStrip = {
            recycleThumbBitmaps()
            thumbRow.removeAllViews()
            val framesSnapshot = lastFrames.toList()
            val imageViewsForGen = ArrayList<ImageView>(framesSnapshot.size)
            for ((idx, frame) in framesSnapshot.withIndex()) {
                val isTailFrame = lastCaptureIncludesTailFrame && idx == framesSnapshot.lastIndex
                val card = FrameLayout(this).apply {
                    setPadding(dp(1), dp(1), dp(1), dp(1))
                    background = roundedBg(palette.cardBg, dp(8).toFloat(), palette.cardBorder)
                    clipToOutline = true
                    layoutParams = LinearLayout.LayoutParams(thumbWidthPx, thumbHeightPx).apply {
                        if (idx < framesSnapshot.lastIndex) marginEnd = dp(8)
                    }
                    setOnClickListener {
                        if (cropInProgress) return@setOnClickListener
                        showFramePreviewOverlay(
                            initialIndex = idx,
                            fromResult = fromResult,
                            expandSettingsInitially = settingsExpanded,
                        )
                    }
                }
                val iv = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    contentDescription = "第 ${idx + 1} 屏缩略图"
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    )
                }
                card.addView(iv)
                thumbImageViews.add(iv)
                imageViewsForGen.add(iv)

                val badge = TextView(this).apply {
                    text = if (isTailFrame) "${idx + 1}·尾" else "#${idx + 1}"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(4), dp(1), dp(4), dp(1))
                    background = roundedBg(
                        if (isTailFrame) Color.parseColor("#E6D97706") else Color.parseColor("#B3000000"),
                        dp(5).toFloat(),
                    )
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM or Gravity.START,
                    ).apply {
                        marginStart = dp(3)
                        bottomMargin = dp(3)
                    }
                }
                card.addView(badge)

                val removeBtn = TextView(this).apply {
                    text = "✕"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    filterTouchesWhenObscured = true
                    contentDescription = "删除第 ${idx + 1} 屏"
                    background = roundedBg(Color.parseColor("#D9C6364B"), dp(15).toFloat())
                    layoutParams = FrameLayout.LayoutParams(dp(30), dp(30), Gravity.TOP or Gravity.END).apply {
                        topMargin = dp(2)
                        marginEnd = dp(2)
                    }
                    setOnClickListener {
                        deleteFrameAt(idx)
                    }
                }
                card.addView(removeBtn)
                thumbRow.addView(card)
            }

            val gen = ++thumbGen
            val blankIndices = mutableListOf<Int>()
            lowEntropyNotice.visibility = View.GONE
            thumbLoadJob = serviceScope.launch {
                for ((idx, frame) in framesSnapshot.withIndex()) {
                    val targetIv = imageViewsForGen.getOrNull(idx) ?: break
                    val decodedRef = AtomicReference<Bitmap?>(null)
                    var isLikelyBlank = false
                    val decoded = try {
                        withContext(Dispatchers.Default) {
                            if (!isActive) return@withContext null
                            val bmp = decodeBase64SampledBitmap(
                                base64 = frame.jpegBase64,
                                targetWidthPx = thumbDecodeTargetW,
                                targetHeightPx = thumbDecodeTargetH,
                            )
                            if (!isActive) {
                                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                                null
                            } else {
                                if (bmp != null && !bmp.isRecycled) {
                                    isLikelyBlank = bmp.toChatFingerprint(
                                        topRatio = 0.05f,
                                        bottomRatio = 0.95f,
                                        leftRatio = 0.02f,
                                        rightRatio = 0.98f,
                                    ).computeLumaStats().isLikelyBlankOrSecure
                                }
                                decodedRef.set(bmp)
                                bmp
                            }
                        }
                    } catch (ce: CancellationException) {
                        decodedRef.getAndSet(null)?.let { if (!it.isRecycled) it.recycle() }
                        throw ce
                    }
                    decodedRef.set(null)
                    if (decoded != null) {
                        if (panelDetached || gen != thumbGen || !isActive || currentView !== root) {
                            if (!decoded.isRecycled) decoded.recycle()
                            return@launch
                        }
                        thumbBitmaps.add(decoded)
                        targetIv.setImageBitmap(decoded)
                        if (isLikelyBlank) {
                            blankIndices.add(idx + 1)
                            lowEntropyNotice.text = "⚠ 检测到第 ${blankIndices.joinToString("、")} 屏疑似黑屏/纯色空白，建议点 ✕ 删除后再分析"
                            lowEntropyNotice.visibility = View.VISIBLE
                        }
                    }
                }
            }
        }

        fun hideKeyboard() {
            runCatching {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(root.windowToken, 0)
            }
        }

        fun applyChipStyle(tv: TextView, selected: Boolean) {
            tv.background = if (selected) {
                roundedBg(palette.chipSelectedBg, dp(14).toFloat())
            } else {
                roundedBg(palette.chipUnselectedBg, dp(14).toFloat(), palette.chipUnselectedBorder)
            }
            tv.setTextColor(if (selected) palette.chipSelectedFg else palette.chipUnselectedFg)
        }

        fun styleTriggerBox(box: LinearLayout, arrowTv: TextView, active: Boolean, hasNonDefault: Boolean) {
            val borderColor = when {
                active -> palette.accent
                hasNonDefault -> palette.accent.copyAlpha(0.65f)
                else -> palette.cardBorder
            }
            val bgColor = if (active) palette.accentSoftBg else palette.panelBg
            box.background = roundedBg(bgColor, dp(11).toFloat(), borderColor)
            arrowTv.text = if (active) "▴" else "▾"
            arrowTv.setTextColor(if (active) palette.accent else palette.textMuted)
        }

        // 2. Primary extra instruction input (always visible directly under header)
        extraInput = EditText(this).apply {
            hint = "本次额外要求（可选），如：约明天下午 3 点"
            setHintTextColor(palette.textHint)
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSingleLine = false
            minLines = 2
            maxLines = 3
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBg(palette.cardBg, dp(12).toFloat(), palette.accent.copyAlpha(0.55f))
            setText(draftExtraInstruction)
            setSelection(text.length)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
            }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus && openDropdown != null) {
                    openDropdown = null
                    refreshAll()
                }
            }
            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        draftExtraInstruction = s?.toString().orEmpty()
                    }
                },
            )
        }
        root.addView(extraInput)

        // 3. Collapsible settings card (relation/goal + tones + count + persona)
        val settingsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(palette.cardBg, dp(12).toFloat(), palette.cardBorder)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
            }
        }

        val settingsHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(9), dp(11), dp(9))
        }
        val settingsHeaderLeft = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val settingsTitleTv = TextView(this).apply {
            text = "回复风格与设定"
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        settingsSummaryTv = TextView(this).apply {
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), dp(8), 0)
        }
        settingsHeaderLeft.addView(settingsTitleTv)
        settingsHeaderLeft.addView(settingsSummaryTv)

        settingsToggleTv = TextView(this).apply {
            setTextColor(palette.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        settingsHeader.addView(settingsHeaderLeft)
        settingsHeader.addView(settingsToggleTv)
        settingsCard.addView(settingsHeader)

        settingsBodyWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (settingsExpanded) View.VISIBLE else View.GONE
        }
        settingsBodyWrap.addView(
            View(this).apply {
                setBackgroundColor(palette.dividerColor)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(1).coerceAtLeast(1),
                )
            },
        )

        val maxBodyHeight = (usableHeight * if (usableHeight < dp(520)) 0.24f else 0.30f)
            .toInt()
            .coerceAtLeast(dp(96))
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val incomingMode = MeasureSpec.getMode(heightMeasureSpec)
                val incomingSize = MeasureSpec.getSize(heightMeasureSpec)
                val cap = if (incomingMode == MeasureSpec.UNSPECIFIED) {
                    maxBodyHeight
                } else {
                    minOf(maxBodyHeight, incomingSize)
                }
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }

        // 3a. Side-by-side Dropdown Selectors: 对方关系 × 沟通目的
        val dropdownRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        fun makeDropdownTrigger(caption: String): Triple<LinearLayout, TextView, TextView> {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(7), dp(10), dp(7))
                background = roundedBg(palette.panelBg, dp(11).toFloat(), palette.cardBorder)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val capTv = TextView(this).apply {
                text = caption
                setTextColor(palette.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            }
            val valRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, 0)
            }
            val valueTv = TextView(this).apply {
                setTextColor(palette.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val arrowTv = TextView(this).apply {
                text = "▾"
                setTextColor(palette.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(4), 0, 0, 0)
            }
            valRow.addView(valueTv)
            valRow.addView(arrowTv)
            box.addView(capTv)
            box.addView(valRow)
            return Triple(box, valueTv, arrowTv)
        }

        val relationTriple = makeDropdownTrigger("对方关系")
        relationTrigger = relationTriple.first
        relationValueTv = relationTriple.second
        relationArrowTv = relationTriple.third
        val goalTriple = makeDropdownTrigger("沟通目的")
        goalTrigger = goalTriple.first
        goalValueTv = goalTriple.second
        goalArrowTv = goalTriple.third
        dropdownRow.addView(relationTrigger)
        dropdownRow.addView(space(dp(8)))
        dropdownRow.addView(goalTrigger)
        body.addView(dropdownRow)

        // 3b. Inline 2-column dropdown picker
        dropdownCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = roundedBg(palette.dropdownPopupBg, dp(11).toFloat(), palette.panelBorder)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6)
            }
        }
        body.addView(dropdownCard)

        fun populateDropdownMenu(kind: String?) {
            if (kind == null) {
                dropdownCard.visibility = View.GONE
                return
            }
            dropdownCard.removeAllViews()
            val items: List<Triple<String, String, Boolean>> = if (kind == "relation") {
                ChatPresets.relationOptions.map { opt ->
                    Triple(opt.id, opt.label, opt.id == relationId)
                }
            } else {
                ChatPresets.goalOptions.map { opt ->
                    Triple(opt.id, opt.label, opt.id == goalId)
                }
            }

            // 2-column compact grid inside inline dropdown picker
            var rowLayout: LinearLayout? = null
            for ((index, item) in items.withIndex()) {
                val (optId, optLabel, isSelected) = item
                if (index % 2 == 0) {
                    rowLayout = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            if (index > 0) topMargin = dp(6)
                        }
                    }
                    dropdownCard.addView(rowLayout)
                }
                val cell = TextView(this).apply {
                    text = if (isSelected) "✓ $optLabel" else optLabel
                    setTextColor(if (isSelected) palette.dropdownSelectedFg else palette.textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = if (isSelected) {
                        roundedBg(palette.dropdownSelectedBg, dp(9).toFloat(), palette.accent)
                    } else {
                        roundedBg(palette.cardBg, dp(9).toFloat(), palette.cardBorder)
                    }
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (index % 2 == 1) marginStart = dp(6)
                    }
                    setOnClickListener {
                        if (kind == "relation") {
                            relationId = optId
                            settingsStore.saveRelationId(optId)
                        } else {
                            goalId = optId
                            settingsStore.saveGoalId(optId)
                        }
                        openDropdown = null
                        refreshAll()
                    }
                }
                rowLayout?.addView(cell)
                if (index % 2 == 0 && index == items.lastIndex) {
                    rowLayout?.addView(
                        View(this).apply {
                            layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(6) }
                        },
                    )
                }
            }
            dropdownCard.visibility = View.VISIBLE
        }

        // 3c. Tone header row + chip flow
        val styleHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(6))
        }
        val styleLabel = TextView(this).apply {
            text = "表达语气（可多选，不选由 AI 挑）"
            setTextColor(palette.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        clearStylesBtn = TextView(this).apply {
            text = "清空"
            setTextColor(palette.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener {
                styles.clear()
                settingsStore.saveReplyStyleIds(styles)
                refreshAll()
            }
        }
        resetStylesBtn = TextView(this).apply {
            text = "恢复默认"
            setTextColor(palette.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6), dp(2), dp(2), dp(2))
            setOnClickListener {
                styles.clear()
                styles.addAll(ChatPresets.defaultReplyStyleIds)
                settingsStore.saveReplyStyleIds(styles)
                refreshAll()
            }
        }
        styleHeader.addView(styleLabel)
        styleHeader.addView(clearStylesBtn)
        styleHeader.addView(resetStylesBtn)
        body.addView(styleHeader)

        // Single-screen wrapping flow of all 13 pure tones (zero horizontal scroll)
        val styleFlow = FlowChipLayout(this, horizontalSpacingPx = dp(6), verticalSpacingPx = dp(6)).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        for (opt in ChatPresets.replyStyleOptions) {
            val chip = makePillButton(opt.label, palette.chipUnselectedBg, palette.chipUnselectedFg) {
                if (opt.id in styles) {
                    styles.removeAll { it == opt.id }
                } else {
                    styles.add(opt.id)
                }
                settingsStore.saveReplyStyleIds(styles)
                refreshAll()
            }
            styleChips += opt.id to chip
            styleFlow.addView(chip)
        }
        body.addView(styleFlow)

        // 3d. Compact single-line count selector
        val countRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(2))
        }
        countRow.addView(
            TextView(this).apply {
                text = "每种条数"
                setTextColor(palette.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        for ((idx, count) in ChatPresets.repliesPerStyleOptions.withIndex()) {
            if (idx > 0) countRow.addView(space(dp(6)))
            val chip = makePillButton("${count} 条", palette.chipUnselectedBg, palette.chipUnselectedFg) {
                perStyle = count
                settingsStore.saveRepliesPerStyle(count)
                refreshAll()
            }
            countChips += count to chip
            countRow.addView(chip)
        }
        body.addView(countRow)

        // 3e. Optional persona summary row (only shown when non-empty)
        personaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        personaTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedBg(palette.panelBg, dp(10).toFloat(), palette.cardBorder)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        clearPersonaBtn = makePillButton("清除", palette.dangerBtnBg, palette.dangerBtnFg) {
            persona = ""
            settingsStore.savePersonaHint("")
            refreshAll()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(8)
            }
        }
        personaRow.addView(personaTv)
        personaRow.addView(clearPersonaBtn)
        body.addView(personaRow)

        scroll.addView(body)
        settingsBodyWrap.addView(scroll)
        settingsCard.addView(settingsBodyWrap)
        root.addView(settingsCard)

        // 4. Bottom actions
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(10)
            }
        }
        val leftBtn = if (fromResult && lastResult != null) {
            makePillButton("返回结果", palette.neutralBtnBg, palette.neutralBtnFg) {
                showResultSheet(lastResult!!, lastFrames.size)
            }
        } else {
            makePillButton("放弃", palette.dangerBtnBg, palette.dangerBtnFg) {
                clearMemoryFrames()
                showIdleBubble()
            }
        }
        val collapseBtn = makePillButton("收起", palette.neutralBtnBg, palette.neutralBtnFg) {
            collapseTo("屏语·待发送") {
                showPreSendPanel(fromResult = fromResult, expandSettingsInitially = settingsExpanded)
            }
        }
        sendBtn = makePillButton("发送分析", palette.accent, Color.WHITE, filterObscured = true) {
            if (cropInProgress) return@makePillButton
            analyzeCachedFrames(
                extraInstruction = draftExtraInstruction.trim(),
                fromSettingsEdit = fromResult,
            )
        }
        actions.addView(leftBtn)
        actions.addView(space(dp(6)))
        actions.addView(collapseBtn)
        actions.addView(space(dp(6)))
        actions.addView(sendBtn)
        root.addView(actions)

        refreshAll = {
            title.text = "发送前确认 · ${lastFrames.size} 屏"
            val liveBudget = RequestCostEstimator.estimate(
                frames = lastFrames,
                imageDetailMode = settings.imageDetailMode,
                modelId = settings.model,
                extraTextChars = draftExtraInstruction.length,
            )
            statusTv.text = "${settings.imageDetailMode.label} · ${RequestCostEstimator.formatTokens(liveBudget.estimatedInputTokens)}"
            statusTv.setTextColor(if (liveBudget.isOverBudgetWarning) palette.warnFg else palette.textMuted)
            tailNotice?.visibility = if (lastCaptureIncludesTailFrame && !fromResult) View.VISIBLE else View.GONE
            sendBtn.text = "发送分析 (${lastFrames.size}图)"
            sendBtn.isEnabled = !cropInProgress
            sendBtn.alpha = if (cropInProgress) 0.55f else 1f

            cropToggleLabel.text = when {
                cropInProgress -> "遮蔽顶底敏感区：处理中…"
                cropPrefEnabled -> "遮蔽顶底敏感区：已开启"
                else -> "遮蔽顶底敏感区：已关闭"
            }
            cropToggleBadge.text = when {
                cropInProgress -> "裁剪中"
                !cropPrefEnabled && lastCaptureWasCropped -> "本批已裁剪"
                cropPrefEnabled && lastCaptureWasCropped -> "本批生效"
                else -> "本批未裁剪"
            }
            if (cropPrefEnabled) {
                cropToggleRow.background = roundedBg(
                    palette.modeAutoBg,
                    dp(10).toFloat(),
                    palette.modeAutoFg.copyAlpha(0.35f),
                )
                cropToggleLabel.setTextColor(palette.modeAutoFg)
                cropToggleBadge.setTextColor(palette.modeAutoFg)
                cropToggleBadge.background = roundedBg(palette.panelBg.copyAlpha(0.65f), dp(8).toFloat())
            } else {
                cropToggleRow.background = roundedBg(palette.cardBg, dp(10).toFloat(), palette.cardBorder)
                cropToggleLabel.setTextColor(palette.textSecondary)
                cropToggleBadge.setTextColor(palette.textMuted)
                cropToggleBadge.background = roundedBg(palette.neutralBtnBg, dp(8).toFloat())
            }

            settingsSummaryTv.text = ChatPresets.formatPreSendSettingsSummary(
                relationId = relationId,
                goalId = goalId,
                selectedStyleIds = styles,
                repliesPerStyle = perStyle,
                personaHint = persona,
            )
            settingsToggleTv.text = if (settingsExpanded) "收起 ▴" else "展开 ▾"
            settingsBodyWrap.visibility = if (settingsExpanded) View.VISIBLE else View.GONE

            val activeRel = ChatPresets.relationById(relationId)
            val activeGoal = ChatPresets.goalById(goalId)
            relationValueTv.text = activeRel.label
            goalValueTv.text = activeGoal.label
            styleTriggerBox(
                relationTrigger,
                relationArrowTv,
                active = openDropdown == "relation",
                hasNonDefault = activeRel.id != ChatPresets.defaultRelationId,
            )
            styleTriggerBox(
                goalTrigger,
                goalArrowTv,
                active = openDropdown == "goal",
                hasNonDefault = activeGoal.id != ChatPresets.defaultGoalId,
            )

            val selectedSet = styles.toSet()
            for ((id, tv) in styleChips) {
                applyChipStyle(tv, id in selectedSet)
            }
            clearStylesBtn.visibility = if (styles.isNotEmpty()) View.VISIBLE else View.GONE
            resetStylesBtn.visibility = if (styles != ChatPresets.defaultReplyStyleIds) View.VISIBLE else View.GONE

            for ((n, tv) in countChips) {
                applyChipStyle(tv, n == perStyle)
            }

            if (persona.isBlank()) {
                personaRow.visibility = View.GONE
            } else {
                personaRow.visibility = View.VISIBLE
                personaTv.text = "偏好：$persona"
                personaTv.setTextColor(palette.textSecondary)
                clearPersonaBtn.visibility = View.VISIBLE
            }
            populateDropdownMenu(if (settingsExpanded) openDropdown else null)
        }

        cropToggleRow.setOnClickListener {
            if (cropInProgress) return@setOnClickListener
            val next = !cropPrefEnabled
            cropPrefEnabled = next
            settingsStore.saveCropSensitiveBars(next)
            if (next && !lastCaptureWasCropped) {
                val snapshot = lastFrames.toList()
                val quality = settings.imageDetailMode.jpegQuality
                cropInProgress = true
                refreshAll()
                cropJob?.cancel()
                cropJob = serviceScope.launch {
                    try {
                        val croppedFrames = withContext(Dispatchers.Default) {
                            snapshot.mapIndexed { idx, frame ->
                                if (!isActive) return@withContext null
                                cropBase64JpegFrame(frame, quality).copy(index = idx + 1)
                            }
                        }
                        if (croppedFrames != null && !panelDetached && currentView === root) {
                            lastFrames = croppedFrames
                            activeAnalysisSession = null
                            lastCaptureWasCropped = true
                            cropInProgress = false
                            refreshAll()
                            populateThumbStrip()
                            Toast.makeText(
                                this@FloatingAssistantService,
                                "已裁剪当前截图顶底敏感区",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } finally {
                        cropJob = null
                        if (cropInProgress) {
                            cropInProgress = false
                            if (!panelDetached && currentView === root) {
                                refreshAll()
                            }
                        }
                    }
                }
            } else if (!next && lastCaptureWasCropped) {
                refreshAll()
                Toast.makeText(
                    this,
                    "已关闭，下次采屏生效（当前截图已裁剪）",
                    Toast.LENGTH_SHORT,
                ).show()
            } else if (next && lastCaptureWasCropped) {
                refreshAll()
                Toast.makeText(this, "已开启，下次采屏生效", Toast.LENGTH_SHORT).show()
            } else {
                refreshAll()
                Toast.makeText(this, "已关闭遮蔽顶底敏感区", Toast.LENGTH_SHORT).show()
            }
        }
        settingsHeader.setOnClickListener {
            hideKeyboard()
            settingsExpanded = !settingsExpanded
            if (!settingsExpanded) {
                openDropdown = null
            }
            refreshAll()
        }
        relationTrigger.setOnClickListener {
            hideKeyboard()
            openDropdown = if (openDropdown == "relation") null else "relation"
            refreshAll()
        }
        goalTrigger.setOnClickListener {
            hideKeyboard()
            openDropdown = if (openDropdown == "goal") null else "goal"
            refreshAll()
        }

        refreshAll()

        val params = baseOverlayParams(focusable = true, secure = true).apply {
            width = minOf((screenW * 0.92f).toInt(), dp(520))
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = safeInsets.bottom + dp(12)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        addOverlay(root, params)
        if (currentView === root) {
            populateThumbStrip()
        }
    }

    private fun showFramePreviewOverlay(
        initialIndex: Int,
        fromResult: Boolean,
        expandSettingsInitially: Boolean,
    ) {
        removeOverlay()
        if (lastFrames.isEmpty()) {
            showIdleBubble()
            return
        }
        var currentIndex = initialIndex.coerceIn(0, lastFrames.lastIndex)
        activeOverlayRebuilder = {
            showFramePreviewOverlay(
                initialIndex = currentIndex,
                fromResult = fromResult,
                expandSettingsInitially = expandSettingsInitially,
            )
        }
        val palette = OverlayTheme.resolve(this)
        val (screenW, screenH) = resolveScreenSize()
        val safeInsets = resolveSafeInsets()
        val usableHeight = (screenH - safeInsets.top - safeInsets.bottom).coerceAtLeast(dp(360))
        val previewTargetW = minOf(screenW, 1280).coerceAtLeast(360)
        val previewTargetH = minOf(usableHeight, 1920).coerceAtLeast(480)

        val previewBitmaps = mutableListOf<Bitmap>()
        var previewJob: Job? = null
        var previewDetached = false
        var previewGen = 0L

        lateinit var previewImageView: ImageView
        fun recyclePreviewBitmaps() {
            previewGen += 1L
            previewJob?.cancel()
            previewJob = null
            previewImageView.setImageDrawable(null)
            for (bmp in previewBitmaps) {
                if (!bmp.isRecycled) bmp.recycle()
            }
            previewBitmaps.clear()
        }

        val previewRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedBg(palette.panelBg, dp(18).toFloat(), palette.panelBorder)
            elevation = dp(12).toFloat()
        }
        previewRoot.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    previewDetached = false
                }

                override fun onViewDetachedFromWindow(v: View) {
                    previewDetached = true
                    recyclePreviewBitmaps()
                }
            },
        )

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tailBadgeTv = TextView(this).apply {
            text = "尾屏"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = roundedBg(Color.parseColor("#E6D97706"), dp(8).toFloat())
            visibility = View.GONE
        }
        header.addView(titleTv)
        header.addView(tailBadgeTv)
        previewRoot.addView(header)

        val imageContainer = FrameLayout(this).apply {
            background = roundedBg(Color.parseColor("#FF101218"), dp(12).toFloat())
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        }
        previewImageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "聊天截图大图预览"
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        imageContainer.addView(previewImageView)
        previewRoot.addView(imageContainer)

        val actionsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        lateinit var prevBtn: TextView
        lateinit var nextBtn: TextView
        lateinit var renderPreview: () -> Unit

        prevBtn = makePillButton("上一张", palette.neutralBtnBg, palette.neutralBtnFg) {
            if (currentIndex > 0) {
                currentIndex -= 1
                renderPreview()
            }
        }
        nextBtn = makePillButton("下一张", palette.neutralBtnBg, palette.neutralBtnFg) {
            if (currentIndex < lastFrames.lastIndex) {
                currentIndex += 1
                renderPreview()
            }
        }
        val deleteBtn = makePillButton("删除此屏", palette.dangerBtnBg, palette.dangerBtnFg, filterObscured = true) {
            val oldSize = lastFrames.size
            if (currentIndex !in 0 until oldSize) return@makePillButton
            val removedLast = currentIndex == oldSize - 1
            val remaining = lastFrames.toMutableList()
                .apply { removeAt(currentIndex) }
                .mapIndexed { idx, frame -> frame.copy(index = idx + 1) }
            lastFrames = remaining
            if (removedLast && lastCaptureIncludesTailFrame) {
                lastCaptureIncludesTailFrame = false
            }
            activeAnalysisSession = null
            if (remaining.isEmpty()) {
                clearMemoryFrames()
                Toast.makeText(this@FloatingAssistantService, "已清空全部画面", Toast.LENGTH_SHORT).show()
                showIdleBubble()
                return@makePillButton
            }
            currentIndex = currentIndex.coerceAtMost(remaining.lastIndex)
            renderPreview()
        }
        val backBtn = makePillButton("返回确认", palette.accent, Color.WHITE) {
            showPreSendPanel(
                fromResult = fromResult,
                expandSettingsInitially = expandSettingsInitially,
            )
        }
        actionsRow.addView(prevBtn)
        actionsRow.addView(space(dp(6)))
        actionsRow.addView(nextBtn)
        actionsRow.addView(space(dp(6)))
        actionsRow.addView(deleteBtn)
        actionsRow.addView(space(dp(6)))
        actionsRow.addView(backBtn)
        actionsScroll.addView(actionsRow)
        previewRoot.addView(actionsScroll)

        renderPreview = {
            if (lastFrames.isEmpty()) {
                clearMemoryFrames()
                showIdleBubble()
            } else {
                currentIndex = currentIndex.coerceIn(0, lastFrames.lastIndex)
                val frame = lastFrames[currentIndex]
                titleTv.text = "第 ${currentIndex + 1}/${lastFrames.size} 屏"
                tailBadgeTv.visibility = if (lastCaptureIncludesTailFrame && currentIndex == lastFrames.lastIndex) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
                val canPrev = currentIndex > 0
                val canNext = currentIndex < lastFrames.lastIndex
                prevBtn.isEnabled = canPrev
                prevBtn.alpha = if (canPrev) 1f else 0.4f
                nextBtn.isEnabled = canNext
                nextBtn.alpha = if (canNext) 1f else 0.4f

                recyclePreviewBitmaps()
                val gen = ++previewGen
                previewJob = serviceScope.launch {
                    val decodedRef = AtomicReference<Bitmap?>(null)
                    val decoded = try {
                        withContext(Dispatchers.Default) {
                            if (!isActive) return@withContext null
                            val bmp = decodeBase64SampledBitmap(
                                base64 = frame.jpegBase64,
                                targetWidthPx = previewTargetW,
                                targetHeightPx = previewTargetH,
                            )
                            if (!isActive) {
                                if (bmp != null && !bmp.isRecycled) bmp.recycle()
                                null
                            } else {
                                decodedRef.set(bmp)
                                bmp
                            }
                        }
                    } catch (ce: CancellationException) {
                        decodedRef.getAndSet(null)?.let { if (!it.isRecycled) it.recycle() }
                        throw ce
                    }
                    decodedRef.set(null)
                    if (decoded != null) {
                        if (previewDetached || gen != previewGen || !isActive || currentView !== previewRoot) {
                            if (!decoded.isRecycled) decoded.recycle()
                            return@launch
                        }
                        previewBitmaps.add(decoded)
                        previewImageView.setImageBitmap(decoded)
                    }
                }
            }
        }

        val params = baseOverlayParams(focusable = true, secure = true).apply {
            width = (screenW * 0.94f).toInt()
            height = (usableHeight * 0.92f).toInt()
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = safeInsets.top + (usableHeight * 0.04f).toInt()
        }
        addOverlay(previewRoot, params)
        if (currentView === previewRoot) {
            renderPreview()
        }
    }

    private fun decodeBase64SampledBitmap(
        base64: String,
        targetWidthPx: Int,
        targetHeightPx: Int,
    ): Bitmap? {
        if (base64.isBlank()) return null
        val bytes = runCatching { Base64.decode(base64, Base64.DEFAULT) }.getOrNull() ?: return null
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        val srcW = boundsOpts.outWidth
        val srcH = boundsOpts.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        var sampleSize = 1
        val safeTargetW = targetWidthPx.coerceAtLeast(1)
        val safeTargetH = targetHeightPx.coerceAtLeast(1)
        while (
            sampleSize < 64 &&
            (srcW / (sampleSize * 2)) >= safeTargetW &&
            (srcH / (sampleSize * 2)) >= safeTargetH
        ) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize.coerceAtLeast(1)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) }.getOrNull()
    }

    private fun showResultSheet(result: ChatAnalysisResult, frameCount: Int) {
        removeOverlay()
        activeOverlayRebuilder = { showResultSheet(result, frameCount) }
        val palette = OverlayTheme.resolve(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedBg(palette.panelBg, dp(18).toFloat(), palette.panelBorder)
            elevation = dp(10).toFloat()
        }

        // Header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "总结 · $frameCount 屏"
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        var autoCollapseAfterCopy = runCatching { settingsStore.load().autoCollapseAfterCopy }.getOrDefault(false)
        var textOnlyRefine = runCatching { settingsStore.load().textOnlyRefine }.getOrDefault(false)
        var exitArmed = false
        var exitResetJob: Job? = null
        val archiveId = lastArchiveRecordId
        val collapseBtn = makePillButton("收起", palette.neutralBtnBg, palette.neutralBtnFg) {
            collapseTo("屏语·结果") { showResultSheet(result, frameCount) }
        }
        lateinit var exitBubbleBtn: TextView
        exitBubbleBtn = makePillButton("关球", palette.dangerBtnBg, palette.dangerBtnFg) {
            if (!exitArmed) {
                exitArmed = true
                exitBubbleBtn.text = "确认关球"
                exitResetJob?.cancel()
                exitResetJob = serviceScope.launch {
                    delay(2500L)
                    exitArmed = false
                    exitBubbleBtn.text = "关球"
                }
                Toast.makeText(this, "再点一次「确认关球」关闭悬浮球", Toast.LENGTH_SHORT).show()
                return@makePillButton
            }
            exitResetJob?.cancel()
            setRunningState(false)
            cancelIdleAutoStop()
            cancelAnalysis()
            stopCaptureSession()
            clearMemoryFrames()
            removeOverlay()
            Toast.makeText(this, "已关闭悬浮球", Toast.LENGTH_SHORT).show()
            stopSelf()
        }
        exitBubbleBtn.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    exitResetJob?.cancel()
                    exitResetJob = null
                }
            },
        )
        val autoCollapseChip = makePillButton(
            label = if (autoCollapseAfterCopy) "复制后收起 ✓" else "复制后收起",
            bgColor = if (autoCollapseAfterCopy) palette.accentSoftBg else palette.chipUnselectedBg,
            fgColor = if (autoCollapseAfterCopy) palette.accentSoftFg else palette.chipUnselectedFg,
        ) {}
        autoCollapseChip.setOnClickListener {
            autoCollapseAfterCopy = !autoCollapseAfterCopy
            settingsStore.saveAutoCollapseAfterCopy(autoCollapseAfterCopy)
            autoCollapseChip.text = if (autoCollapseAfterCopy) "复制后收起 ✓" else "复制后收起"
            autoCollapseChip.background = roundedBg(
                if (autoCollapseAfterCopy) palette.accentSoftBg else palette.chipUnselectedBg,
                dp(14).toFloat(),
            )
            autoCollapseChip.setTextColor(
                if (autoCollapseAfterCopy) palette.accentSoftFg else palette.chipUnselectedFg,
            )
        }
        header.addView(title)
        if (!archiveId.isNullOrBlank()) {
            header.addView(
                makePillButton("留档", palette.neutralBtnBg, palette.neutralBtnFg) {
                    openArchiveInApp(archiveId)
                },
            )
            header.addView(space(dp(5)))
        }
        header.addView(collapseBtn)
        header.addView(space(dp(5)))
        header.addView(exitBubbleBtn)
        root.addView(header)

        val textOnlyChip = makePillButton(
            label = if (textOnlyRefine) "省流微调 ✓" else "省流微调",
            bgColor = if (textOnlyRefine) palette.accentSoftBg else palette.chipUnselectedBg,
            fgColor = if (textOnlyRefine) palette.accentSoftFg else palette.chipUnselectedFg,
        ) {}
        textOnlyChip.setOnClickListener {
            textOnlyRefine = !textOnlyRefine
            settingsStore.saveTextOnlyRefine(textOnlyRefine)
            textOnlyChip.text = if (textOnlyRefine) "省流微调 ✓" else "省流微调"
            textOnlyChip.background = roundedBg(
                if (textOnlyRefine) palette.accentSoftBg else palette.chipUnselectedBg,
                dp(14).toFloat(),
            )
            textOnlyChip.setTextColor(
                if (textOnlyRefine) palette.accentSoftFg else palette.chipUnselectedFg,
            )
        }
        val optionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
        optionsRow.addView(textOnlyChip)
        optionsRow.addView(space(dp(6)))
        optionsRow.addView(autoCollapseChip)
        root.addView(optionsRow)

        // Scrollable content area with AT_MOST cap so short results don't force dead half-screen blank space
        val (screenW, screenH) = resolveScreenSize()
        val safeInsets = resolveSafeInsets()
        val usableHeight = (screenH - safeInsets.top - safeInsets.bottom).coerceAtLeast(dp(360))
        val maxBodyHeight = (usableHeight * 0.52f).toInt()
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedHeightSpec = View.MeasureSpec.makeMeasureSpec(maxBodyHeight, View.MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedHeightSpec)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
            }
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val warningLines = buildList {
            if (result.parseFallback) {
                add("⚠ 模型返回格式不完整，已保留上一轮有效建议或展示原文，可点下方重试。")
            }
            if (result.riskWarning.isNotBlank()) {
                add("⚠ 风险提示：${result.riskWarning.trim()}")
            }
            val localHints = detectLocalRiskHints(result)
            if (localHints.isNotEmpty()) {
                add("⚠ 安全提醒：检测到${localHints.joinToString("；")}，请核实对方身份后再操作（不限制正常复制）。")
            }
        }
        if (warningLines.isNotEmpty()) {
            body.addView(
                TextView(this).apply {
                    text = warningLines.joinToString("\n")
                    setTextColor(if (palette.isDark) Color.parseColor("#FFE08A") else Color.parseColor("#92400E"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = roundedBg(
                        if (palette.isDark) Color.parseColor("#3B3014") else Color.parseColor("#FEF3C7"),
                        dp(10).toFloat(),
                        if (palette.isDark) Color.parseColor("#B4881E") else Color.parseColor("#D97706"),
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) }
                },
            )
        }

        // Collapsible summary / key points / open questions so suggested replies appear immediately
        val defaultExpandSummary = result.replies.isEmpty()
        if (result.summary.isNotBlank()) {
            body.addView(
                collapsibleSection(
                    title = "对话脉络",
                    titleColor = palette.textSecondary,
                    initiallyExpanded = defaultExpandSummary,
                    palette = palette,
                    contentView = TextView(this).apply {
                        text = result.summary
                        setTextColor(palette.textPrimary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        setLineSpacing(dp(3).toFloat(), 1f)
                    },
                ),
            )
        }
        if (result.keyPoints.isNotEmpty()) {
            body.addView(
                collapsibleSection(
                    title = "关键信息 · ${result.keyPoints.size} 条",
                    titleColor = palette.textSecondary,
                    initiallyExpanded = false,
                    palette = palette,
                    contentView = TextView(this).apply {
                        text = result.keyPoints.joinToString("\n") { "• $it" }
                        setTextColor(palette.textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setLineSpacing(dp(2).toFloat(), 1f)
                    },
                ),
            )
        }
        if (result.openQuestions.isNotEmpty()) {
            body.addView(
                collapsibleSection(
                    title = "待确认点 · ${result.openQuestions.size} 条",
                    titleColor = palette.warnFg,
                    initiallyExpanded = false,
                    palette = palette,
                    contentView = TextView(this).apply {
                        text = result.openQuestions.joinToString("\n") { "• $it" }
                        setTextColor(palette.warnFg)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setLineSpacing(dp(2).toFloat(), 1f)
                    },
                ),
            )
        }

        if (result.replies.isNotEmpty()) {
            body.addView(sectionLabel("建议回复（点任意一条一键复制，不关闭面板）", palette))
            val cardViews = mutableListOf<Pair<LinearLayout, TextView>>()
            val grouped = result.replies.groupBy { it.style.ifBlank { "回复" } }
            for ((styleName, list) in grouped) {
                body.addView(
                    TextView(this).apply {
                        text = "$styleName · ${list.size} 条"
                        setTextColor(palette.accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(2), dp(6), dp(2), dp(4))
                    },
                )
                for (reply in list) {
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = roundedBg(palette.cardBg, dp(12).toFloat(), palette.cardBorder)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(8) }
                    }
                    val topRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val intentRow = TextView(this).apply {
                        text = reply.intent
                        setTextColor(palette.textMuted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val copyBadge = TextView(this).apply {
                        text = "复制"
                        setTextColor(palette.accentSoftFg)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        typeface = Typeface.DEFAULT_BOLD
                        background = roundedBg(palette.accentSoftBg, dp(8).toFloat())
                        setPadding(dp(8), dp(3), dp(8), dp(3))
                    }
                    topRow.addView(intentRow)
                    topRow.addView(copyBadge)

                    val replyText = TextView(this).apply {
                        text = reply.text
                        setTextColor(palette.textPrimary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        setPadding(0, dp(4), 0, 0)
                        setLineSpacing(dp(2).toFloat(), 1f)
                    }
                    card.addView(topRow)
                    card.addView(replyText)
                    cardViews += card to copyBadge

                    val onCopyClick = View.OnClickListener {
                        copyToClipboard(reply.text)
                        vibrateSubtleTick()
                        for ((otherCard, otherBadge) in cardViews) {
                            otherCard.background = roundedBg(
                                palette.cardBg,
                                dp(12).toFloat(),
                                palette.cardBorder,
                            )
                            otherBadge.text = "复制"
                            otherBadge.setTextColor(palette.accentSoftFg)
                            otherBadge.background = roundedBg(palette.accentSoftBg, dp(8).toFloat())
                        }
                        card.background = roundedBg(
                            palette.successBg,
                            dp(12).toFloat(),
                            palette.successBorder,
                        )
                        copyBadge.text = "✓ 已复制"
                        copyBadge.setTextColor(palette.successFg)
                        copyBadge.background = roundedBg(palette.successBg, dp(8).toFloat())
                        if (autoCollapseAfterCopy) {
                            Toast.makeText(
                                this@FloatingAssistantService,
                                "已复制并收起，点胶囊可恢复",
                                Toast.LENGTH_SHORT,
                            ).show()
                            collapseTo("屏语·结果") { showResultSheet(result, frameCount) }
                        } else {
                            Toast.makeText(
                                this@FloatingAssistantService,
                                "已复制，可直接粘贴",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                    card.setOnClickListener(onCopyClick)
                    copyBadge.setOnClickListener(onCopyClick)
                    body.addView(card)
                }
            }
        }

        scroll.addView(body)
        root.addView(scroll)

        // One-tap horizontal quick-refine pills (single clean row)
        val quickScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        quickRow.addView(
            makePillButton("换设定", palette.accent, Color.WHITE) {
                showPreSendPanel(fromResult = true, expandSettingsInitially = true)
            },
        )
        for (pair in ChatPresets.quickRefineOptions) {
            val (label, prompt) = pair
            quickRow.addView(space(dp(6)))
            quickRow.addView(
                makePillButton(label, palette.chipUnselectedBg, palette.chipUnselectedFg, filterObscured = true) {
                    analyzeCachedFrames(
                        extraInstruction = prompt,
                        loadingLabel = label,
                        fromSettingsEdit = false,
                    )
                },
            )
        }
        quickScroll.addView(quickRow)
        root.addView(quickScroll)

        // Custom refine input row (re-runs on cached frames without re-scrolling)
        val refineRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val refineInput = EditText(this).apply {
            hint = "自定义要求，如：约明天下午 3 点"
            setHintTextColor(palette.textHint)
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(palette.cardBg, dp(10).toFloat(), palette.cardBorder)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val refineBtn = makePillButton("重写", palette.accent, Color.WHITE, filterObscured = true) {
            val instruction = refineInput.text.toString().trim()
            if (instruction.isNotEmpty()) {
                analyzeCachedFrames(
                    extraInstruction = instruction,
                    loadingLabel = "",
                    fromSettingsEdit = false,
                )
            }
        }
        refineRow.addView(refineInput)
        refineRow.addView(space(dp(8)))
        refineRow.addView(refineBtn)
        root.addView(refineRow)

        val params = baseOverlayParams(focusable = true, secure = true).apply {
            width = minOf((screenW * 0.92f).toInt(), dp(520))
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = safeInsets.bottom + dp(12)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        addOverlay(root, params)
    }

    // endregion

    private fun setRunningState(running: Boolean) {
        if (_isRunning.value == running) return
        _isRunning.value = running
        ChatLensTileService.requestTileRefresh(this)
    }

    private fun launchProjectionConsent() {
        if (!ensureOverlayPermission()) return
        val intent = Intent(this, ProjectionConsentActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        startActivity(intent)
    }

    private fun ensureOverlayPermission(): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            cancelAnalysis()
            stopCaptureSession()
            clearMemoryFrames()
            removeOverlay()
            Toast.makeText(this, "悬浮窗权限已失效，请重新授予", Toast.LENGTH_SHORT).show()
            stopSelf()
            return false
        }
        return true
    }

    private fun detectLocalRiskHints(result: ChatAnalysisResult): List<String> {
        val combined = buildString {
            append(result.summary)
            append('\n')
            for (reply in result.replies) {
                append(reply.text)
                append('\n')
            }
        }
        val hints = mutableListOf<String>()
        if (URL_PATTERN.containsMatchIn(combined)) {
            hints += "外部链接"
        }
        if (VERIFY_CODE_PATTERN.containsMatchIn(combined)) {
            hints += "验证码"
        }
        if (MONEY_RISK_PATTERN.containsMatchIn(combined)) {
            hints += "转账/汇款/银行卡"
        }
        return hints
    }

    private fun resolveVisualWindowManager(): WindowManager {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val defaultDisplay = dm.getDisplay(Display.DEFAULT_DISPLAY)
            if (defaultDisplay != null) {
                val windowCtx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    createWindowContext(
                        defaultDisplay,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        null,
                    )
                } else {
                    createDisplayContext(defaultDisplay)
                        .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                }
                windowCtx.getSystemService(WindowManager::class.java)?.let { return it }
            }
        }
        return getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    private fun resolveScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(360) to bounds.height().coerceAtLeast(640)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels.coerceAtLeast(360) to metrics.heightPixels.coerceAtLeast(640)
        }
    }

    private fun resolveSafeInsets(): Rect {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = windowManager.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            return Rect(insets.left, insets.top, insets.right, insets.bottom)
        }
        val statusResId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val navResId = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        val top = if (statusResId > 0) resources.getDimensionPixelSize(statusResId) else dp(28)
        val bottom = if (navResId > 0) resources.getDimensionPixelSize(navResId) else dp(16)
        return Rect(0, top, 0, bottom)
    }

    private fun baseOverlayParams(
        focusable: Boolean,
        secure: Boolean = false,
    ): WindowManager.LayoutParams {
        var baseFlags = if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        if (secure) {
            baseFlags = baseFlags or WindowManager.LayoutParams.FLAG_SECURE
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            baseFlags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // We explicitly clamp overlay coordinates using resolveSafeInsets()
                // so disable automatic system-bar inset shifting to avoid double offsets.
                fitInsetsTypes = 0
            }
        }
    }

    private fun attachDragAndClick(
        view: View,
        params: WindowManager.LayoutParams,
        snapToEdge: Boolean,
        onTouchActive: () -> Unit = {},
        onTouchIdle: () -> Unit = {},
        onClick: () -> Unit,
    ) {
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false
        val slop = dp(8)

        view.setOnTouchListener { v, event ->
            val (screenW, screenH) = resolveScreenSize()
            val safeInsets = resolveSafeInsets()
            val viewW = v.width.coerceAtLeast(dp(56))
            val viewH = v.height.coerceAtLeast(dp(40))
            val minY = safeInsets.top + dp(6)
            val maxY = (screenH - safeInsets.bottom - viewH - dp(6)).coerceAtLeast(minY)

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    onTouchActive()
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
                        val isCenteredX = (params.gravity and Gravity.HORIZONTAL_GRAVITY_MASK) == Gravity.CENTER_HORIZONTAL
                        val clampedX = if (isCenteredX) {
                            val maxHalfOffset = ((screenW - viewW) / 2 - dp(6)).coerceAtLeast(0)
                            (initialX + dx).coerceIn(-maxHalfOffset, maxHalfOffset)
                        } else {
                            (initialX + dx).coerceIn(dp(6), (screenW - viewW - dp(6)).coerceAtLeast(dp(6)))
                        }
                        params.x = clampedX
                        params.y = (initialY + dy).coerceIn(minY, maxY)
                        runCatching { windowManager.updateViewLayout(v, params) }
                        refreshOverlayScreenRect(v)
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!moved && event.action == MotionEvent.ACTION_UP) {
                        onClick()
                    } else if (moved && snapToEdge) {
                        val centerX = params.x + viewW / 2
                        val snapRight = centerX >= screenW / 2
                        params.x = if (snapRight) {
                            (screenW - viewW - dp(10)).coerceAtLeast(dp(10))
                        } else {
                            dp(10)
                        }
                        params.y = params.y.coerceIn(minY, maxY)
                        val fraction = if (maxY > minY) {
                            (params.y - minY).toFloat() / (maxY - minY).toFloat()
                        } else {
                            0.28f
                        }
                        settingsStore.saveBubbleAnchor(BubbleAnchor(snapRight = snapRight, yFraction = fraction))
                        runCatching { windowManager.updateViewLayout(v, params) }
                    }
                    onTouchIdle()
                    true
                }

                else -> false
            }
        }
    }

    private fun addOverlay(view: View, params: WindowManager.LayoutParams) {
        if (!ensureOverlayPermission()) return
        val added = runCatching { windowManager.addView(view, params) }.isSuccess
        if (added) {
            currentView = view
            currentParams = params
            view.post {
                if (currentView === view) {
                    refreshOverlayScreenRect(view)
                }
            }
        } else {
            Toast.makeText(this, "悬浮窗绘制失败，请检查系统悬浮窗权限", Toast.LENGTH_SHORT).show()
            stopSelf()
        }
    }

    private fun removeOverlay() {
        idleDimJob?.cancel()
        idleDimJob = null
        cancelIdleAutoStop()
        bubbleSnapAnimator?.cancel()
        bubbleSnapAnimator = null
        activeBubbleExpander = null
        activeOverlayRebuilder = null
        overlayScreenRect = null
        currentView?.let { runCatching { windowManager.removeView(it) } }
        currentView = null
        currentParams = null
        pillCountView = null
        pillHintView = null
        modeChipView = null
        manualBtnView = null
    }

    private fun copyToClipboard(text: String, sensitive: Boolean = false) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("ChatLens Reply", text)
        if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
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

    private fun promoteForeground(capturing: Boolean): Boolean {
        val notification = buildNotification(capturing)
        val ok = runCatching {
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
        }.isSuccess
        if (!ok) {
            setRunningState(false)
            cancelIdleAutoStop()
            cancelAnalysis()
            stopCaptureSession()
            clearMemoryFrames()
            removeOverlay()
            stopSelf()
        }
        return ok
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

    private fun sectionLabel(text: String, palette: OverlayPalette): TextView = TextView(this).apply {
        this.text = text
        setTextColor(palette.textMuted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(10), 0, dp(4))
    }

    private fun collapsibleSection(
        title: String,
        titleColor: Int,
        initiallyExpanded: Boolean,
        palette: OverlayPalette,
        contentView: View,
    ): LinearLayout {
        var expanded = initiallyExpanded
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(palette.cardBg, dp(10).toFloat(), palette.cardBorder)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val titleTv = TextView(this).apply {
            text = title
            setTextColor(titleColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val indicatorTv = TextView(this).apply {
            text = if (expanded) "收起 ▴" else "展开 ▾"
            setTextColor(palette.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        header.addView(titleTv)
        header.addView(indicatorTv)

        val divider = View(this).apply {
            setBackgroundColor(palette.dividerColor)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1).coerceAtLeast(1),
            )
        }
        contentView.setPadding(dp(10), dp(8), dp(10), dp(10))
        val contentWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (expanded) View.VISIBLE else View.GONE
            addView(divider)
            addView(contentView)
        }
        header.setOnClickListener {
            expanded = !expanded
            contentWrap.visibility = if (expanded) View.VISIBLE else View.GONE
            indicatorTv.text = if (expanded) "收起 ▴" else "展开 ▾"
        }
        card.addView(header)
        card.addView(contentWrap)
        return card
    }

    private fun Int.copyAlpha(alphaFraction: Float): Int {
        val alpha = (255 * alphaFraction).toInt().coerceIn(0, 255)
        return Color.argb(alpha, Color.red(this), Color.green(this), Color.blue(this))
    }

    private fun makePillButton(
        label: String,
        bgColor: Int,
        fgColor: Int,
        filterObscured: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        maxLines = 1
        isSingleLine = true
        setTextColor(fgColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = roundedBg(bgColor, dp(14).toFloat())
        filterTouchesWhenObscured = filterObscured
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
        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private const val CHANNEL_ID = "chatlens_overlay_channel"
        private const val NOTIFICATION_ID = 7102
        private const val COLLAPSED_MEMORY_TTL_MS = 15L * 60L * 1000L
        private val URL_PATTERN = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
        private val VERIFY_CODE_PATTERN = Regex("""验证码|校验码|动态码""")
        private val MONEY_RISK_PATTERN = Regex("""转账|汇款|银行卡|安全账户|打款|刷单""")

        const val ACTION_START = "com.chatlens.app.ACTION_START"
        const val ACTION_STOP = "com.chatlens.app.ACTION_STOP"
        const val ACTION_PROJECTION_GRANTED = "com.chatlens.app.ACTION_PROJECTION_GRANTED"
        const val ACTION_PROJECTION_DENIED = "com.chatlens.app.ACTION_PROJECTION_DENIED"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
    }
}

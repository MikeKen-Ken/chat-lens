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
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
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
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.chatlens.app.MainActivity
import com.chatlens.app.R
import com.chatlens.app.accessibility.ChatLensAccessibilityService
import com.chatlens.app.capture.AutoLongCaptureRunner
import com.chatlens.app.capture.CaptureProgress
import com.chatlens.app.capture.LocalChatOcrEngine
import com.chatlens.app.capture.ProjectionConsentActivity
import com.chatlens.app.capture.ScreenCaptureSession
import com.chatlens.app.storage.AnalysisArchiveStore
import com.chatlens.app.storage.BubbleAnchor
import com.chatlens.app.storage.SettingsStore
import com.chatlens.core.ai.AnalysisRequest
import com.chatlens.core.ai.AnalysisSession
import com.chatlens.core.ai.CapturedFrame
import com.chatlens.core.ai.ChatAnalysisResult
import com.chatlens.core.ai.ChatPresets
import com.chatlens.core.ai.FollowUpRequest
import com.chatlens.core.ai.FollowUpStrategy
import com.chatlens.core.ai.OpenAiVisionClient
import com.chatlens.core.ai.PromptBuilder
import com.chatlens.core.ai.ProviderPresets
import com.chatlens.core.ai.RecognitionMode
import com.chatlens.core.capture.AutoStep
import com.chatlens.core.capture.CaptureMode
import com.chatlens.core.capture.ScrollDirection
import com.chatlens.core.capture.ScrollSamplerConfig
import com.chatlens.core.ocr.FrameOcrResult
import com.chatlens.core.ocr.OcrTranscriptMerger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private var ocrEngine: LocalChatOcrEngine? = null

    private var currentView: View? = null
    private var currentParams: WindowManager.LayoutParams? = null

    @Volatile
    private var overlayScreenRect: Rect? = null

    private var captureSession: ScreenCaptureSession? = null
    private var analyzeJob: Job? = null
    private var autoJob: Job? = null
    private var idleDimJob: Job? = null

    private var sessionMode: CaptureMode = CaptureMode.AUTO_SCROLL
    private var captureUsedLocalOcr: Boolean = false
    private var lastFrames: List<CapturedFrame> = emptyList()
    private var lastOcrTranscript: String = ""
    private var lastOcrCompleted: Boolean = false
    private var lastArchiveRecordId: String? = null
    private var lastExtraInstruction: String = ""
    private var lastAttemptLoadingLabel: String = ""
    private var lastAttemptFromSettingsEdit: Boolean = false
    private var lastResult: ChatAnalysisResult? = null
    private var activeAnalysisSession: AnalysisSession? = null
    private var lastResultHeaderTag: String = ""
    private var lastErrorMessage: String = ""
    private var pendingOcrJob: Deferred<String>? = null
    private var draftExtraInstruction: String = ""
    private var collapsedRestore: (() -> Unit)? = null
    private var panelStatusJob: Job? = null

    private var pillCountView: TextView? = null
    private var pillHintView: TextView? = null
    private var modeChipView: TextView? = null
    private var manualBtnView: View? = null
    private var lastPillCountText: String = "● 已采 0 屏"
    private var lastPillHintText: String = ""
    private var lastAppliedNightMode: Int = 0
    private var activeOverlayRebuilder: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = resolveVisualWindowManager()
        settingsStore = SettingsStore(this)
        archiveStore = AnalysisArchiveStore(this)
        lastAppliedNightMode = OverlayTheme.nightModeBits(this)
        ensureNotificationChannel()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val nightBits = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (nightBits != lastAppliedNightMode) {
            lastAppliedNightMode = nightBits
            if (currentView != null) {
                activeOverlayRebuilder?.invoke()
            }
        }
    }

    private fun getOrCreateOcrEngine(): LocalChatOcrEngine =
        ocrEngine ?: LocalChatOcrEngine(applicationContext).also { ocrEngine = it }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_STOP -> {
                _isRunning.value = false
                cancelAnalysis()
                stopCaptureSession()
                clearMemoryFrames()
                removeOverlay()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_PROJECTION_GRANTED -> {
                _isRunning.value = true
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
                _isRunning.value = true
                promoteForeground(capturing = false)
                Toast.makeText(this, "已取消屏幕采集授权", Toast.LENGTH_SHORT).show()
                showIdleBubble()
            }

            else -> {
                _isRunning.value = true
                promoteForeground(capturing = false)
                if (currentView == null) {
                    showIdleBubble()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        _isRunning.value = false
        cancelAnalysis()
        stopCaptureSession()
        removeOverlay()
        clearMemoryFrames()
        runCatching { ocrEngine?.close() }
        ocrEngine = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startManualScrollCapture(resultCode: Int, data: Intent) {
        autoJob?.cancel()
        autoJob = null
        cancelAnalysis()
        stopCaptureSession()
        clearMemoryFrames()

        val settings = settingsStore.load()
        sessionMode = if (settings.captureMode == CaptureMode.AUTO_SCROLL) {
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

        lastPillCountText = "● 已采 0 屏"
        lastPillHintText = if (sessionMode == CaptureMode.AUTO_SCROLL) "准备自动长截图…" else "请上下滑动聊天记录…"
        showCapturingPill()

        val samplerConfig = ScrollSamplerConfig(maxFramesPerSession = settings.maxFrames)
        val activeOcrEngine = if (settings.recognitionMode.usesLocalOcr) getOrCreateOcrEngine() else null
        captureUsedLocalOcr = (activeOcrEngine != null)
        if (activeOcrEngine != null) {
            serviceScope.launch(Dispatchers.Default) {
                activeOcrEngine.warmUp()
            }
        }
        val session = ScreenCaptureSession(
            context = this,
            scope = serviceScope,
            config = samplerConfig,
            imageDetailMode = settings.imageDetailMode,
            recognitionMode = settings.recognitionMode,
            ocrEngine = activeOcrEngine,
            excludeOverlayRect = { overlayScreenRect },
            onProgress = { progress ->
                serviceScope.launch { updateCapturingPill(progress) }
            },
            onStoppedUnexpectedly = { reason ->
                serviceScope.launch {
                    stopCaptureSession()
                    clearMemoryFrames()
                    Toast.makeText(this@FloatingAssistantService, reason, Toast.LENGTH_SHORT).show()
                    promoteForeground(capturing = false)
                    showIdleBubble()
                }
            },
        )
        captureSession = session
        if (!session.start(resultCode, data, startInAutoMode = (sessionMode == CaptureMode.AUTO_SCROLL))) {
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
            )
            val outcome = runner.run()
            if (captureSession === session && pillHintView != null) {
                val count = session.currentCapturedCount
                val reachedLabel = if (direction == ScrollDirection.DOWN) "已翻到底" else "已翻到顶"
                val finalHint = when (outcome) {
                    AutoStep.FINISH_REACHED_END -> "$reachedLabel，共 $count 屏，点「总结」"
                    AutoStep.FINISH_FULL -> "已达 $count 屏上限，点「总结」"
                    else -> "自动采屏已停止，共 $count 屏，点「总结」"
                }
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
            val frames = try {
                pendingAuto?.join()
                withContext(Dispatchers.Default) {
                    activeSession.finalizeAndSnapshotFrames()
                }
            } catch (ce: CancellationException) {
                activeSession.stop()
                promoteForeground(capturing = false)
                throw ce
            }
            val sessionRanOcr = captureUsedLocalOcr
            activeSession.stop(cancelOcr = !sessionRanOcr)
            promoteForeground(capturing = false)

            pendingOcrJob?.cancel()
            pendingOcrJob = null
            lastFrames = frames
            lastOcrTranscript = ""
            lastOcrCompleted = false
            lastResult = null
            activeAnalysisSession = null
            lastResultHeaderTag = ""
            lastArchiveRecordId = null
            lastExtraInstruction = ""
            lastAttemptLoadingLabel = ""
            lastAttemptFromSettingsEdit = false
            draftExtraInstruction = ""

            if (frames.isEmpty()) {
                activeSession.cancelOcrJobs()
                Toast.makeText(
                    this@FloatingAssistantService,
                    "还没有采到聊天画面，请滑屏后再点总结",
                    Toast.LENGTH_SHORT,
                ).show()
                showIdleBubble()
                return@launch
            }

            if (sessionRanOcr) {
                pendingOcrJob = serviceScope.async {
                    try {
                        val merged = activeSession.awaitOcrTranscript()
                        if (lastFrames === frames) {
                            lastOcrTranscript = merged
                            lastOcrCompleted = true
                        }
                        merged
                    } finally {
                        activeSession.cancelOcrJobs()
                    }
                }
            } else {
                activeSession.cancelOcrJobs()
            }
            showPreSendPanel(fromResult = false)
        }
    }

    private fun ensureOcrStartedForCachedFrames(): Deferred<String>? {
        val framesSnapshot = lastFrames
        if (framesSnapshot.isEmpty() || lastOcrCompleted) return null
        val existing = pendingOcrJob
        if (existing != null && !existing.isCancelled) return existing

        val engine = getOrCreateOcrEngine()
        val job = serviceScope.async {
            val merged = runOnDemandOcrForFrames(framesSnapshot, engine)
            if (lastFrames === framesSnapshot) {
                lastOcrTranscript = merged
                lastOcrCompleted = true
            }
            merged
        }
        pendingOcrJob = job
        return job
    }

    private suspend fun runOnDemandOcrForFrames(
        frames: List<CapturedFrame>,
        engine: LocalChatOcrEngine,
    ): String = withContext(Dispatchers.Default) {
        engine.warmUp()
        val results = mutableListOf<FrameOcrResult>()
        for ((idx, frame) in frames.withIndex()) {
            if (!currentCoroutineContext().isActive) break
            val bytes = runCatching { Base64.decode(frame.jpegBase64, Base64.DEFAULT) }.getOrNull()
                ?: continue
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
            try {
                val res = engine.recognize(bitmap, frameIndex = idx + 1, excludeRect = null)
                if (res != null) {
                    results.add(res)
                }
            } finally {
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }
        }
        OcrTranscriptMerger.merge(results).formattedText
    }

    private fun analyzeCachedFrames(
        extraInstruction: String = "",
        loadingLabel: String = "",
        fromSettingsEdit: Boolean = false,
    ) {
        cancelAnalysis()
        val settings = settingsStore.load()
        val needsOcr = settings.recognitionMode.usesLocalOcr
        val ocrJob = if (needsOcr) ensureOcrStartedForCachedFrames() else null
        if (ocrJob != null && !ocrJob.isCompleted) {
            showLoadingPill("等待本机 OCR 完成…")
        }
        analyzeJob = serviceScope.launch {
            val transcript = if (needsOcr) {
                if (ocrJob != null) {
                    val t = try {
                        ocrJob.await()
                    } catch (ce: CancellationException) {
                        if (!isActive) throw ce
                        lastOcrTranscript
                    } catch (_: Throwable) {
                        lastOcrTranscript
                    }
                    if (pendingOcrJob === ocrJob) {
                        pendingOcrJob = null
                    }
                    lastOcrTranscript = t
                    lastOcrCompleted = true
                    t
                } else {
                    lastOcrTranscript
                }
            } else {
                ""
            }
            runAnalysisInCurrentJob(
                frames = lastFrames,
                ocrTranscript = transcript,
                extraInstruction = extraInstruction,
                loadingLabel = loadingLabel,
                fromSettingsEdit = fromSettingsEdit,
            )
        }
    }

    private suspend fun runAnalysisInCurrentJob(
        frames: List<CapturedFrame>,
        ocrTranscript: String,
        extraInstruction: String = "",
        loadingLabel: String = "",
        fromSettingsEdit: Boolean = false,
    ) {
        if (frames.isEmpty() && ocrTranscript.isBlank()) {
            Toast.makeText(this, "还没有采到聊天画面，请滑屏后再点总结", Toast.LENGTH_SHORT).show()
            showIdleBubble()
            return
        }

        lastFrames = frames
        if (ocrTranscript.isNotBlank()) {
            lastOcrTranscript = ocrTranscript
        }
        lastExtraInstruction = extraInstruction
        lastAttemptLoadingLabel = loadingLabel
        lastAttemptFromSettingsEdit = fromSettingsEdit

        val settings = settingsStore.load()
        if (settings.baseUrl.isBlank() || settings.apiKey.isBlank() || settings.model.isBlank()) {
            showRetryCard("模型配置尚未完成（缺少地址、API Key 或模型名），点「去设置」填好后回来点「重试分析」即可。")
            return
        }

        val effectiveOcr = if (settings.recognitionMode.usesLocalOcr) ocrTranscript.trim() else ""
        val providerName = ProviderPresets.byId(settings.presetId).shortName
        val existingSession = activeAnalysisSession
        val canContinue = existingSession != null &&
            existingSession.canContinueWith(settings.recognitionMode, settings.imageDetailMode)

        if (canContinue && existingSession != null) {
            val strategy = existingSession.selectFollowUpStrategy(fromSettingsEdit)
            val loadingText = when (strategy) {
                FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY ->
                    if (loadingLabel.isNotBlank()) "正在按「$loadingLabel」重新润色…" else "正在按新要求重写回复…"

                FollowUpStrategy.MULTI_TURN_WITH_CACHE ->
                    when {
                        loadingLabel.isNotBlank() -> "正在延续对话按「$loadingLabel」重写…"
                        fromSettingsEdit -> "正在按新设定续写回复…"
                        else -> "正在延续对话重写回复…"
                    }
            }
            showLoadingPill(loadingText)

            val followUp = FollowUpRequest(
                instruction = extraInstruction,
                relationHint = ChatPresets.relationById(settings.relationId).promptDesc,
                goalHint = ChatPresets.goalById(settings.goalId).promptDesc,
                preferredStyles = ChatPresets.resolveStylePrompts(settings.selectedReplyStyleIds),
                repliesPerStyle = settings.repliesPerStyle,
                personaHint = settings.personaHint,
                fromSettingsEdit = fromSettingsEdit,
                loadingLabel = loadingLabel,
            )
            val startedAtMs = SystemClock.elapsedRealtime()
            try {
                val result = withContext(Dispatchers.IO) {
                    aiClient.analyzeFollowUp(
                        config = settings.toAiProviderConfig(),
                        session = existingSession,
                        followUp = followUp,
                        strategy = strategy,
                    )
                }
                val latencyMs = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(1L)
                val outcome = result.getOrNull()
                val sentImagesCount = outcome?.sentImagesCount ?: existingSession.sentImagesCountFor(strategy)
                val strategyTag = if (strategy == FollowUpStrategy.LIGHTWEIGHT_TEXT_ONLY) {
                    "[轻量续写 · 不重传截图]"
                } else {
                    "[多轮续聊 · 复用对话缓存]"
                }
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
                                recognitionModeId = settings.recognitionMode.id,
                                imageDetailModeId = settings.imageDetailMode.id,
                                sentImagesCount = sentImagesCount,
                                frames = frames,
                                ocrTranscript = effectiveOcr,
                                sentUserPrompt = "$strategyTag\n$recordedPrompt",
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
                        val hasEffectiveOcr = existingSession.initialRequest.hasEffectiveOcr()
                        val initialSentImages = existingSession.initialRequest.sentImagesCount()
                        val headerTag = RecognitionMode.resultHeaderTag(
                            mode = existingSession.initialRequest.recognitionMode,
                            hasEffectiveOcr = hasEffectiveOcr,
                            sentImagesCount = initialSentImages,
                        )
                        lastResultHeaderTag = headerTag
                        settingsStore.markVisionModelVerified(settings.presetId, settings.model)
                        showResultSheet(followUpOutcome.result, frames.size, modeTag = headerTag)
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
            ocrTranscript = effectiveOcr,
            recognitionMode = settings.recognitionMode,
        )
        val hasOcr = request.hasEffectiveOcr()
        val sentImagesCount = request.sentImagesCount()
        val loadingText = when {
            hasOcr && sentImagesCount > 0 ->
                "正在结合 OCR 与 ${frames.size} 屏画面分析…"
            hasOcr ->
                "正在分析本机 OCR 提取的 ${frames.size} 屏对话…"
            else ->
                "正在发送 ${frames.size} 屏原图给视觉模型…"
        }
        showLoadingPill(loadingText)
        val sentPrompt = PromptBuilder.buildUserInstruction(request)
        val startedAtMs = SystemClock.elapsedRealtime()

        try {
            val result = withContext(Dispatchers.IO) {
                aiClient.analyze(
                    config = settings.toAiProviderConfig(),
                    request = request,
                )
            }
            val latencyMs = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(1L)

            if (settings.autoSaveArchive) {
                val savedRecord = withContext(Dispatchers.IO) {
                    runCatching {
                        archiveStore.saveRecord(
                            providerName = providerName,
                            model = settings.model.trim(),
                            captureModeId = sessionMode.id,
                            recognitionModeId = settings.recognitionMode.id,
                            imageDetailModeId = settings.imageDetailMode.id,
                            sentImagesCount = sentImagesCount,
                            frames = frames,
                            ocrTranscript = effectiveOcr,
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
                    val headerTag = RecognitionMode.resultHeaderTag(
                        mode = settings.recognitionMode,
                        hasEffectiveOcr = hasOcr,
                        sentImagesCount = sentImagesCount,
                    )
                    lastResultHeaderTag = headerTag
                    settingsStore.markVisionModelVerified(settings.presetId, settings.model)
                    showResultSheet(analysis, frames.size, modeTag = headerTag)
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
        autoJob?.cancel()
        autoJob = null
        captureSession?.stop()
        captureSession = null
    }

    private fun clearMemoryFrames() {
        pendingOcrJob?.cancel()
        pendingOcrJob = null
        captureUsedLocalOcr = false
        lastFrames = emptyList()
        lastOcrTranscript = ""
        lastOcrCompleted = false
        lastArchiveRecordId = null
        lastExtraInstruction = ""
        lastAttemptLoadingLabel = ""
        lastAttemptFromSettingsEdit = false
        lastResult = null
        activeAnalysisSession = null
        lastResultHeaderTag = ""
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

    private fun showIdleBubble() {
        collapsedRestore = null
        showBubble(label = "屏语", accent = false) {
            launchProjectionConsent()
        }
    }

    private fun collapseTo(label: String, restore: () -> Unit) {
        removeOverlay()
        collapsedRestore = restore
        showBubble(label = label, accent = true) {
            val r = collapsedRestore
            collapsedRestore = null
            if (r != null) {
                r()
            } else {
                launchProjectionConsent()
            }
        }
    }

    private fun showBubble(label: String, accent: Boolean, onClick: () -> Unit) {
        removeOverlay()
        activeOverlayRebuilder = { showBubble(label, accent, onClick) }
        val bubble = TextView(this).apply {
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
        }

        val (screenW, screenH) = resolveScreenSize()
        val safeInsets = resolveSafeInsets()
        val anchor = settingsStore.loadBubbleAnchor()
        val minY = safeInsets.top + dp(10)
        val maxY = (screenH - safeInsets.bottom - dp(58)).coerceAtLeast(minY)
        val initialY = (minY + (maxY - minY) * anchor.yFraction).toInt().coerceIn(minY, maxY)
        val estimatedWidth = if (accent) dp(92) else dp(60)
        val initialX = if (anchor.snapRight) {
            (screenW - estimatedWidth - dp(10)).coerceAtLeast(dp(10))
        } else {
            dp(10)
        }

        val params = baseOverlayParams(focusable = false).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
        }

        attachDragAndClick(
            view = bubble,
            params = params,
            snapToEdge = true,
            onTouchActive = { wakeBubbleAlpha(bubble) },
            onTouchIdle = { scheduleBubbleDim(bubble) },
            onClick = onClick,
        )

        addOverlay(bubble, params)
        // Re-align exact right edge after first layout pass so bubble never clips off-screen.
        if (anchor.snapRight) {
            bubble.post {
                val (sw, _) = resolveScreenSize()
                params.x = (sw - bubble.width - dp(10)).coerceAtLeast(dp(10))
                runCatching { windowManager.updateViewLayout(bubble, params) }
            }
        }
        scheduleBubbleDim(bubble)
    }

    private fun wakeBubbleAlpha(view: View) {
        idleDimJob?.cancel()
        view.animate().cancel()
        view.alpha = 1f
    }

    private fun scheduleBubbleDim(view: View) {
        idleDimJob?.cancel()
        idleDimJob = serviceScope.launch {
            delay(3500L)
            if (currentView === view) {
                view.animate().alpha(0.55f).setDuration(260L).start()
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
        }
        val countTv = TextView(this).apply {
            text = lastPillCountText
            setTextColor(palette.successFg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val hintTv = TextView(this).apply {
            text = lastPillHintText.ifBlank {
                if (sessionMode == CaptureMode.AUTO_SCROLL) "准备自动长截图…" else "请上下滑动聊天记录…"
            }
            setTextColor(palette.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            maxLines = 1
        }
        statusCol.addView(countTv)
        statusCol.addView(hintTv)

        val modeChip = makePillButton("自动", palette.modeAutoBg, palette.modeAutoFg) {
            toggleCaptureMode()
        }
        val summarizeBtn = makePillButton("总结", palette.accent, Color.WHITE) {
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

        val safeInsets = resolveSafeInsets()
        val params = baseOverlayParams(focusable = false).apply {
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
        val params = baseOverlayParams(focusable = false).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = safeInsets.top + dp(10)
        }
        addOverlay(container, params)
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
            showPreSendPanel(fromResult = lastResult != null)
        }
        val settingsBtn = makePillButton("去设置", palette.neutralBtnBg, palette.neutralBtnFg) {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }
        val retryBtn = makePillButton("重试分析", palette.accent, Color.WHITE) {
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
        val params = baseOverlayParams(focusable = false).apply {
            width = (screenW * 0.90f).toInt()
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = safeInsets.bottom + dp(16)
        }
        addOverlay(root, params)
    }

    private fun showPreSendPanel(fromResult: Boolean) {
        removeOverlay()
        activeOverlayRebuilder = { showPreSendPanel(fromResult) }
        val palette = OverlayTheme.resolve(this)
        val settings = settingsStore.load()
        var recognitionMode = settings.recognitionMode
        var relationId = settings.relationId
        var goalId = settings.goalId
        val styles = settings.selectedReplyStyleIds.toMutableList()
        var persona = settings.personaHint
        var perStyle = settings.repliesPerStyle
        var openDropdown: String? = null

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedBg(palette.panelBg, dp(18).toFloat(), palette.panelBorder)
            elevation = dp(10).toFloat()
        }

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
        val statusTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        header.addView(title)
        header.addView(statusTv)
        root.addView(header)

        val (screenW, screenH) = resolveScreenSize()
        val safeInsets = resolveSafeInsets()
        val usableHeight = (screenH - safeInsets.top - safeInsets.bottom).coerceAtLeast(dp(360))

        // 2. Send mode confirmation: 仅发 OCR / OCR + 发图 / 仅发原图
        val modeSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(palette.cardBg, dp(11).toFloat(), palette.cardBorder)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
            }
        }
        val modeSegmentedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modeOptions = listOf(
            RecognitionMode.OCR_TEXT_ONLY to "仅发 OCR",
            RecognitionMode.OCR_AND_VISION to "OCR + 发图",
            RecognitionMode.VISION_ONLY to "仅发原图",
        )
        val modeSegmentViews = mutableListOf<Pair<RecognitionMode, TextView>>()
        val modeHintTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(2), dp(6), dp(2), 0)
        }

        // 3. Side-by-side Dropdown Selectors: 对方关系 × 沟通目的
        val dropdownRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
            }
        }

        fun makeDropdownTrigger(caption: String): Triple<LinearLayout, TextView, TextView> {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(7), dp(10), dp(7))
                background = roundedBg(palette.cardBg, dp(11).toFloat(), palette.cardBorder)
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

        val (relationTrigger, relationValueTv, relationArrowTv) = makeDropdownTrigger("对方关系")
        val (goalTrigger, goalValueTv, goalArrowTv) = makeDropdownTrigger("沟通目的")
        dropdownRow.addView(relationTrigger)
        dropdownRow.addView(space(dp(8)))
        dropdownRow.addView(goalTrigger)

        // 4. Layered content area: normal form + in-panel 2-column dropdown popup
        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
            }
        }

        val formWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val maxBodyHeight = (usableHeight * 0.38f).toInt()
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedHeightSpec = MeasureSpec.makeMeasureSpec(maxBodyHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedHeightSpec)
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
        }

        val styleChips = mutableListOf<Pair<String, TextView>>()
        val countChips = mutableListOf<Pair<Int, TextView>>()
        lateinit var clearStylesBtn: TextView
        lateinit var resetStylesBtn: TextView
        lateinit var personaRow: LinearLayout
        lateinit var personaTv: TextView
        lateinit var clearPersonaBtn: TextView
        lateinit var dropdownScrim: FrameLayout
        lateinit var dropdownCard: LinearLayout
        lateinit var extraInput: EditText
        lateinit var sendBtn: TextView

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
            val bgColor = if (active) palette.accentSoftBg else palette.cardBg
            box.background = roundedBg(bgColor, dp(11).toFloat(), borderColor)
            arrowTv.text = if (active) "▴" else "▾"
            arrowTv.setTextColor(if (active) palette.accent else palette.textMuted)
        }

        lateinit var refreshAll: () -> Unit

        fun observePendingOcrIfNeeded() {
            if (!recognitionMode.usesLocalOcr) return
            val job = ensureOcrStartedForCachedFrames() ?: return
            panelStatusJob?.cancel()
            panelStatusJob = serviceScope.launch {
                try {
                    job.await()
                } catch (ce: CancellationException) {
                    if (!isActive) throw ce
                } catch (_: Throwable) {
                    // Ignore transient OCR error on status badge; fallback happens at send time.
                }
                if (currentView === root) {
                    refreshAll()
                }
            }
        }

        for ((idx, pair) in modeOptions.withIndex()) {
            val (mode, label) = pair
            val seg = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(6), dp(6), dp(6), dp(6))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                }
                setOnClickListener {
                    if (recognitionMode == mode) return@setOnClickListener
                    hideKeyboard()
                    openDropdown = null
                    recognitionMode = mode
                    settingsStore.saveRecognitionMode(mode)
                    if (mode.usesLocalOcr) {
                        observePendingOcrIfNeeded()
                    }
                    refreshAll()
                }
            }
            modeSegmentViews += mode to seg
            modeSegmentedRow.addView(seg)
        }
        modeSection.addView(modeSegmentedRow)
        modeSection.addView(modeHintTv)
        root.addView(modeSection)
        root.addView(dropdownRow)

        fun populateDropdownMenu(kind: String?) {
            if (kind == null) {
                dropdownScrim.visibility = View.GONE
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

            // 2-column compact grid inside dropdown popup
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
            dropdownScrim.visibility = View.VISIBLE
        }

        refreshAll = {
            val ocrChars = lastOcrTranscript.trim().length
            when {
                !recognitionMode.usesLocalOcr -> {
                    statusTv.text = "不用 OCR"
                    statusTv.setTextColor(palette.textMuted)
                }
                lastOcrCompleted && ocrChars > 0 -> {
                    statusTv.text = "OCR 就绪 · ${ocrChars}字"
                    statusTv.setTextColor(palette.successFg)
                }
                lastOcrCompleted -> {
                    statusTv.text = "OCR 无文字"
                    statusTv.setTextColor(palette.warnFg)
                }
                else -> {
                    statusTv.text = "OCR 整理中…"
                    statusTv.setTextColor(palette.warnFg)
                }
            }

            for ((mode, segView) in modeSegmentViews) {
                val selected = mode == recognitionMode
                segView.background = if (selected) {
                    roundedBg(palette.chipSelectedBg, dp(9).toFloat())
                } else {
                    roundedBg(palette.panelBg, dp(9).toFloat(), palette.chipUnselectedBorder)
                }
                segView.setTextColor(if (selected) palette.chipSelectedFg else palette.textSecondary)
            }
            val modeSummary = recognitionMode.describePreSend(
                frameCount = lastFrames.size,
                ocrCompleted = lastOcrCompleted,
                ocrCharCount = ocrChars,
            )
            modeHintTv.text = modeSummary.hintText
            modeHintTv.setTextColor(if (modeSummary.isWarningHint) palette.warnFg else palette.textSecondary)
            sendBtn.text = modeSummary.sendButtonLabel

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
            populateDropdownMenu(openDropdown)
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

        // Tone header row
        val styleHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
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

        // Compact single-line count selector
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

        // Optional persona summary row (only shown when non-empty)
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
            background = roundedBg(palette.cardBg, dp(10).toFloat(), palette.cardBorder)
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
        formWrap.addView(scroll)

        // Extra instruction input
        extraInput = EditText(this).apply {
            hint = "本次额外要求（可选），如：约明天下午 3 点"
            setHintTextColor(palette.textHint)
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(palette.cardBg, dp(10).toFloat(), palette.cardBorder)
            setText(draftExtraInstruction)
            setSelection(text.length)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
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
        formWrap.addView(extraInput)

        // Bottom actions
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
                showResultSheet(lastResult!!, lastFrames.size, lastResultHeaderTag)
            }
        } else {
            makePillButton("放弃", palette.dangerBtnBg, palette.dangerBtnFg) {
                clearMemoryFrames()
                showIdleBubble()
            }
        }
        val collapseBtn = makePillButton("收起", palette.neutralBtnBg, palette.neutralBtnFg) {
            collapseTo("屏语·待发送") { showPreSendPanel(fromResult) }
        }
        sendBtn = makePillButton("发送分析", palette.accent, Color.WHITE) {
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
        formWrap.addView(actions)

        // Dropdown popup overlay layer inside contentFrame
        dropdownScrim = FrameLayout(this).apply {
            visibility = View.GONE
            background = roundedBg(palette.scrimColor, dp(12).toFloat())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setOnClickListener {
                openDropdown = null
                refreshAll()
            }
        }
        dropdownCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = roundedBg(palette.dropdownPopupBg, dp(14).toFloat(), palette.panelBorder)
            elevation = dp(8).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
            setOnClickListener { /* consume click so scrim doesn't close prematurely */ }
        }
        dropdownScrim.addView(dropdownCard)

        contentFrame.addView(formWrap)
        contentFrame.addView(dropdownScrim)
        root.addView(contentFrame)

        refreshAll()
        observePendingOcrIfNeeded()

        val params = baseOverlayParams(focusable = true).apply {
            width = (screenW * 0.92f).toInt()
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = safeInsets.bottom + dp(12)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        addOverlay(root, params)
    }

    private fun showResultSheet(result: ChatAnalysisResult, frameCount: Int, modeTag: String = "") {
        removeOverlay()
        activeOverlayRebuilder = { showResultSheet(result, frameCount, modeTag) }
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
            val tagSuffix = if (modeTag.isNotBlank()) " · $modeTag" else ""
            text = "总结 · $frameCount 屏$tagSuffix"
            setTextColor(palette.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val archiveId = lastArchiveRecordId
        val collapseBtn = makePillButton("收起", palette.neutralBtnBg, palette.neutralBtnFg) {
            collapseTo("屏语·结果") { showResultSheet(result, frameCount, modeTag) }
        }
        val closeBtn = makePillButton("清空", palette.dangerBtnBg, palette.dangerBtnFg) {
            clearMemoryFrames()
            showIdleBubble()
        }
        header.addView(title)
        if (!archiveId.isNullOrBlank()) {
            header.addView(
                makePillButton("留档", palette.neutralBtnBg, palette.neutralBtnFg) {
                    openArchiveInApp(archiveId)
                },
            )
            header.addView(space(dp(6)))
        }
        header.addView(collapseBtn)
        header.addView(space(dp(6)))
        header.addView(closeBtn)
        root.addView(header)

        // Scrollable content area (respects safe screen height so it never hits status bar)
        val (screenW, screenH) = resolveScreenSize()
        val safeInsets = resolveSafeInsets()
        val usableHeight = (screenH - safeInsets.top - safeInsets.bottom).coerceAtLeast(dp(360))
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (usableHeight * 0.48f).toInt(),
            ).apply {
                topMargin = dp(10)
            }
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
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
                        Toast.makeText(
                            this@FloatingAssistantService,
                            "已复制，可直接粘贴",
                            Toast.LENGTH_SHORT,
                        ).show()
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
                showPreSendPanel(fromResult = true)
            },
        )
        for (pair in ChatPresets.quickRefineOptions) {
            val (label, prompt) = pair
            quickRow.addView(space(dp(6)))
            quickRow.addView(
                makePillButton(label, palette.chipUnselectedBg, palette.chipUnselectedFg) {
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
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg(palette.cardBg, dp(10).toFloat(), palette.cardBorder)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val refineBtn = makePillButton("重写", palette.accent, Color.WHITE) {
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

        val params = baseOverlayParams(focusable = true).apply {
            width = (screenW * 0.92f).toInt()
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = safeInsets.bottom + dp(12)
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
        panelStatusJob?.cancel()
        panelStatusJob = null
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
        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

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

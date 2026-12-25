package com.chatlens.app

import android.content.Context
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import androidx.lifecycle.ViewModel
import com.chatlens.app.capture.SharedImageImporter
import com.chatlens.app.capture.applyNormalizedMasksToFrame
import com.chatlens.app.capture.cropBase64JpegFrame
import com.chatlens.app.capture.isCapturedFrameLikelyBlank
import com.chatlens.app.capture.maskTopHeaderOnFrame
import com.chatlens.app.storage.AnalysisArchiveStore
import com.chatlens.app.storage.AppSettings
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
import com.chatlens.core.ai.StreamAnalysisEvent
import com.chatlens.core.archive.AnalysisArchiveRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

internal data class ImportFrameItem(
    val uid: Long,
    val frame: CapturedFrame,
)

internal data class ImportAnalyzeAttempt(
    val extraInstruction: String,
    val loadingLabel: String,
    val fromSettingsEdit: Boolean,
    val wasFollowUp: Boolean,
    val forceFresh: Boolean,
)

internal data class ImportUiState(
    val active: Boolean = false,
    val launchedFromShare: Boolean = false,
    val generationId: Long = 0L,
    val phase: ImportAnalyzePhase = ImportAnalyzePhase.PreSend,
    val sourceUris: List<Uri> = emptyList(),
    val frames: List<ImportFrameItem> = emptyList(),
    val lowEntropyFrameUids: Set<Long> = emptySet(),
    val hasManualDeletions: Boolean = false,
    val framesChangedSinceSession: Boolean = false,
    val sourceImageCount: Int = 0,
    val longScreenshotCount: Int = 0,
    val droppedTopSlicesCount: Int = 0,
    val skippedCount: Int = 0,
    val failedSlicesCount: Int = 0,
    val wasAutoSortedByTime: Boolean = false,
    val extraInstruction: String = "",
    val lastArchiveRecordId: String? = null,
    val session: AnalysisSession? = null,
    val lastAttempt: ImportAnalyzeAttempt? = null,
    val expandSettingsOnPreSend: Boolean = false,
    val canReturnToResult: Boolean = false,
) {
    val deletableMediaStoreUris: List<Uri>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            sourceUris.filter { it.authority.equals(MediaStore.AUTHORITY, ignoreCase = true) }
        } else {
            emptyList()
        }
}

/**
 * Survives configuration changes (rotation, foldable posture, dark-mode toggle) so imported
 * chat screenshots, in-flight vision API requests, and multi-turn sessions are never lost.
 */
internal class ImportAnalyzeViewModel : ViewModel() {
    private val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val aiClient = OpenAiVisionClient()
    private val frameUidSeq = AtomicLong(1L)
    private val generationSeq = AtomicLong(1L)
    private val analyzeTokenSeq = AtomicLong(0L)
    private val loadTokenSeq = AtomicLong(0L)

    private var loadJob: Job? = null
    private var analyzeJob: Job? = null
    @Volatile
    private var activeAnalyzeToken: Long = 0L
    @Volatile
    private var activeLoadToken: Long = 0L

    private val _uiState = MutableStateFlow(ImportUiState())
    val uiState: StateFlow<ImportUiState> = _uiState.asStateFlow()

    fun startImportFromUris(
        context: Context,
        uris: List<Uri>,
        maxFrames: Int,
        imageDetailMode: com.chatlens.core.ai.ImageDetailMode,
        cropSensitiveBars: Boolean,
        launchedFromShare: Boolean,
        onFinishedEmpty: () -> Unit,
    ) {
        if (uris.isEmpty()) return
        val appContext = context.applicationContext
        cancelPendingJobs()
        val genId = generationSeq.incrementAndGet()
        val loadToken = loadTokenSeq.incrementAndGet()
        activeLoadToken = loadToken

        _uiState.value = ImportUiState(
            active = true,
            launchedFromShare = launchedFromShare,
            generationId = genId,
            phase = ImportAnalyzePhase.LoadingImages,
            sourceUris = uris,
        )

        loadJob = vmScope.launch {
            val imported = SharedImageImporter.importImageUris(
                context = appContext,
                uris = uris,
                maxFrames = maxFrames,
                imageDetailMode = imageDetailMode,
                cropSensitiveBars = cropSensitiveBars,
            )
            if (activeLoadToken != loadToken) return@launch
            val items = imported.frames.map { ImportFrameItem(uid = frameUidSeq.incrementAndGet(), frame = it) }
            val lowEntropyUids = withContext(Dispatchers.Default) {
                items.filter { isCapturedFrameLikelyBlank(it.frame) }.map { it.uid }.toSet()
            }
            if (activeLoadToken != loadToken) return@launch
            _uiState.update { state ->
                state.copy(
                    phase = ImportAnalyzePhase.PreSend,
                    frames = items,
                    lowEntropyFrameUids = lowEntropyUids,
                    sourceImageCount = imported.sourceImageCount,
                    longScreenshotCount = imported.longScreenshotCount,
                    droppedTopSlicesCount = imported.droppedTopSlicesCount,
                    skippedCount = imported.skippedCount,
                    failedSlicesCount = imported.failedSlicesCount,
                    wasAutoSortedByTime = imported.wasAutoSortedByTime,
                    hasManualDeletions = false,
                    framesChangedSinceSession = false,
                    session = null,
                    lastAttempt = null,
                    lastArchiveRecordId = null,
                    canReturnToResult = false,
                    expandSettingsOnPreSend = false,
                )
            }
            if (items.isEmpty()) {
                onFinishedEmpty()
            }
        }
    }

    fun toggleCropSensitiveBars(
        context: Context,
        enabled: Boolean,
        maxFrames: Int,
        imageDetailMode: com.chatlens.core.ai.ImageDetailMode,
        onRollbackCrop: (Boolean, String) -> Unit,
        onToast: (String) -> Unit,
    ) {
        val snapshot = _uiState.value
        val appContext = context.applicationContext

        if (!snapshot.hasManualDeletions && snapshot.sourceUris.isNotEmpty()) {
            cancelPendingJobs()
            val loadToken = loadTokenSeq.incrementAndGet()
            activeLoadToken = loadToken
            val previousFrames = snapshot.frames
            val previousMeta = snapshot
            _uiState.update { it.copy(phase = ImportAnalyzePhase.LoadingImages) }
            loadJob = vmScope.launch {
                val imported = SharedImageImporter.importImageUris(
                    context = appContext,
                    uris = snapshot.sourceUris,
                    maxFrames = maxFrames,
                    imageDetailMode = imageDetailMode,
                    cropSensitiveBars = enabled,
                )
                if (activeLoadToken != loadToken) return@launch
                if (imported.frames.isEmpty()) {
                    // Preserve existing decoded frames if temporary share URI permissions expired.
                    _uiState.update {
                        it.copy(
                            phase = ImportAnalyzePhase.PreSend,
                            frames = previousFrames,
                            sourceImageCount = previousMeta.sourceImageCount,
                            longScreenshotCount = previousMeta.longScreenshotCount,
                            droppedTopSlicesCount = previousMeta.droppedTopSlicesCount,
                            skippedCount = previousMeta.skippedCount,
                            failedSlicesCount = previousMeta.failedSlicesCount,
                            wasAutoSortedByTime = previousMeta.wasAutoSortedByTime,
                        )
                    }
                    onRollbackCrop(!enabled, "原图访问权限已过期，已保留当前预览截图")
                    return@launch
                }
                val newItems = imported.frames.map { ImportFrameItem(uid = frameUidSeq.incrementAndGet(), frame = it) }
                val newLowEntropy = withContext(Dispatchers.Default) {
                    newItems.filter { isCapturedFrameLikelyBlank(it.frame) }.map { it.uid }.toSet()
                }
                if (activeLoadToken != loadToken) return@launch
                _uiState.update {
                    it.copy(
                        phase = ImportAnalyzePhase.PreSend,
                        frames = newItems,
                        lowEntropyFrameUids = newLowEntropy,
                        sourceImageCount = imported.sourceImageCount,
                        longScreenshotCount = imported.longScreenshotCount,
                        droppedTopSlicesCount = imported.droppedTopSlicesCount,
                        skippedCount = imported.skippedCount,
                        failedSlicesCount = imported.failedSlicesCount,
                        wasAutoSortedByTime = imported.wasAutoSortedByTime,
                        session = null,
                        canReturnToResult = false,
                        framesChangedSinceSession = true,
                    )
                }
            }
            return
        }

        // Preserve user's manual deletions: never re-import deleted sensitive frames.
        if (enabled && snapshot.frames.isNotEmpty()) {
            vmScope.launch {
                val cropped = withContext(Dispatchers.Default) {
                    snapshot.frames.map { item ->
                        item.copy(frame = cropBase64JpegFrame(item.frame, imageDetailMode.jpegQuality))
                    }
                }
                val croppedLowEntropy = withContext(Dispatchers.Default) {
                    cropped.filter { isCapturedFrameLikelyBlank(it.frame) }.map { it.uid }.toSet()
                }
                _uiState.update {
                    it.copy(
                        frames = cropped,
                        lowEntropyFrameUids = croppedLowEntropy,
                        session = null,
                        canReturnToResult = false,
                        framesChangedSinceSession = true,
                    )
                }
                onToast("已对当前保留的 ${cropped.size} 屏应用隐私裁剪")
            }
        } else if (!enabled && snapshot.hasManualDeletions) {
            onRollbackCrop(true, "已手动删帧；如需还原未裁剪原图，请点「重选」重新导入")
        }
    }

    fun removeFrame(uid: Long) {
        _uiState.update { state ->
            val filtered = state.frames.filterNot { it.uid == uid }
            if (filtered.size == state.frames.size) {
                state
            } else {
                val reindexed = filtered.mapIndexed { idx, item ->
                    item.copy(frame = item.frame.copy(index = idx + 1))
                }
                state.copy(
                    frames = reindexed,
                    lowEntropyFrameUids = state.lowEntropyFrameUids - uid,
                    hasManualDeletions = true,
                    framesChangedSinceSession = true,
                    session = null,
                    canReturnToResult = false,
                )
            }
        }
    }

    fun applyMaskRectsToFrame(
        uid: Long,
        normalizedRects: List<RectF>,
        jpegQuality: Int,
        onDone: (String) -> Unit,
    ) {
        if (normalizedRects.isEmpty()) return
        val current = _uiState.value.frames.firstOrNull { it.uid == uid } ?: return
        vmScope.launch {
            val (masked, isBlank) = withContext(Dispatchers.Default) {
                val m = applyNormalizedMasksToFrame(current.frame, normalizedRects, jpegQuality)
                m to isCapturedFrameLikelyBlank(m)
            }
            _uiState.update { state ->
                val updatedFrames = state.frames.map { item ->
                    if (item.uid == uid) item.copy(frame = masked) else item
                }
                val updatedBlank = if (isBlank) state.lowEntropyFrameUids + uid else state.lowEntropyFrameUids - uid
                state.copy(
                    frames = updatedFrames,
                    lowEntropyFrameUids = updatedBlank,
                    hasManualDeletions = true,
                    framesChangedSinceSession = true,
                    session = null,
                    canReturnToResult = false,
                )
            }
            onDone("已在本地打码 ${normalizedRects.size} 处敏感区域（不改相册原图）")
        }
    }

    fun maskTopHeaderOnAllFrames(
        alreadyCroppedBars: Boolean,
        jpegQuality: Int,
        onDone: (String) -> Unit,
    ) {
        val snapshot = _uiState.value.frames
        if (snapshot.isEmpty()) return
        vmScope.launch {
            val (maskedList, blankUids) = withContext(Dispatchers.Default) {
                val next = snapshot.map { item ->
                    item.copy(frame = maskTopHeaderOnFrame(item.frame, alreadyCroppedBars, jpegQuality))
                }
                val blanks = next.filter { isCapturedFrameLikelyBlank(it.frame) }.map { it.uid }.toSet()
                next to blanks
            }
            _uiState.update { state ->
                state.copy(
                    frames = maskedList,
                    lowEntropyFrameUids = blankUids,
                    hasManualDeletions = true,
                    framesChangedSinceSession = true,
                    session = null,
                    canReturnToResult = false,
                )
            }
            onDone("已遮挡全部 ${maskedList.size} 屏顶部联系人栏（不改相册原图）")
        }
    }

    fun updateExtraInstruction(value: String) {
        _uiState.update { it.copy(extraInstruction = value) }
    }

    fun editSettingsFromResult() {
        _uiState.update { state ->
            if (state.session == null) {
                state.copy(phase = ImportAnalyzePhase.PreSend, expandSettingsOnPreSend = true)
            } else {
                state.copy(
                    phase = ImportAnalyzePhase.PreSend,
                    expandSettingsOnPreSend = true,
                    canReturnToResult = true,
                )
            }
        }
    }

    fun returnToLatestResult() {
        _uiState.update { state ->
            val latest = state.session?.latestResult
            if (latest != null) {
                state.copy(
                    phase = ImportAnalyzePhase.Result(latest),
                    canReturnToResult = false,
                    expandSettingsOnPreSend = false,
                )
            } else {
                state
            }
        }
    }

    fun consumeExpandSettingsFlag() {
        _uiState.update { it.copy(expandSettingsOnPreSend = false) }
    }

    fun startFromPreSend(
        context: Context,
        settings: AppSettings,
        settingsStore: SettingsStore,
        archiveStore: AnalysisArchiveStore,
        onVisionVerified: (Set<String>) -> Unit,
        onArchiveSaved: () -> Unit,
    ) {
        val state = _uiState.value
        val continueWithNewSettings = state.canReturnToResult &&
            state.session != null &&
            !state.framesChangedSinceSession &&
            state.session.canContinueWith(settings.imageDetailMode)
        runAnalysis(
            context = context,
            settings = settings,
            settingsStore = settingsStore,
            archiveStore = archiveStore,
            extraInstruction = state.extraInstruction.trim(),
            loadingLabel = if (continueWithNewSettings) "新设定" else "",
            fromSettingsEdit = continueWithNewSettings,
            forceFresh = !continueWithNewSettings,
            onVisionVerified = onVisionVerified,
            onArchiveSaved = onArchiveSaved,
        )
    }

    fun runQuickOrCustomRefine(
        context: Context,
        settings: AppSettings,
        settingsStore: SettingsStore,
        archiveStore: AnalysisArchiveStore,
        extraInstruction: String,
        loadingLabel: String,
        onVisionVerified: (Set<String>) -> Unit,
        onArchiveSaved: () -> Unit,
    ) {
        runAnalysis(
            context = context,
            settings = settings,
            settingsStore = settingsStore,
            archiveStore = archiveStore,
            extraInstruction = extraInstruction,
            loadingLabel = loadingLabel,
            fromSettingsEdit = false,
            forceFresh = false,
            onVisionVerified = onVisionVerified,
            onArchiveSaved = onArchiveSaved,
        )
    }

    fun retryLastAttempt(
        context: Context,
        settings: AppSettings,
        settingsStore: SettingsStore,
        archiveStore: AnalysisArchiveStore,
        onVisionVerified: (Set<String>) -> Unit,
        onArchiveSaved: () -> Unit,
    ) {
        val attempt = _uiState.value.lastAttempt
        if (attempt == null) {
            startFromPreSend(
                context = context,
                settings = settings,
                settingsStore = settingsStore,
                archiveStore = archiveStore,
                onVisionVerified = onVisionVerified,
                onArchiveSaved = onArchiveSaved,
            )
            return
        }
        runAnalysis(
            context = context,
            settings = settings,
            settingsStore = settingsStore,
            archiveStore = archiveStore,
            extraInstruction = attempt.extraInstruction,
            loadingLabel = attempt.loadingLabel,
            fromSettingsEdit = attempt.fromSettingsEdit,
            forceFresh = attempt.forceFresh,
            onVisionVerified = onVisionVerified,
            onArchiveSaved = onArchiveSaved,
        )
    }

    private fun runAnalysis(
        context: Context,
        settings: AppSettings,
        settingsStore: SettingsStore,
        archiveStore: AnalysisArchiveStore,
        extraInstruction: String,
        loadingLabel: String,
        fromSettingsEdit: Boolean,
        forceFresh: Boolean,
        onVisionVerified: (Set<String>) -> Unit,
        onArchiveSaved: () -> Unit,
    ) {
        val currentState = _uiState.value
        val framesToSend = currentState.frames.map { it.frame }
        if (framesToSend.isEmpty()) return

        if (settings.baseUrl.isBlank() || settings.apiKey.isBlank() || settings.model.isBlank()) {
            _uiState.update {
                it.copy(
                    phase = ImportAnalyzePhase.Error(
                        "模型配置尚未完成（缺少地址、API Key 或模型名），点「去设置」填好后回来点「重试分析」即可。",
                    ),
                    lastAttempt = ImportAnalyzeAttempt(
                        extraInstruction = extraInstruction,
                        loadingLabel = loadingLabel,
                        fromSettingsEdit = fromSettingsEdit,
                        wasFollowUp = !forceFresh && it.session != null,
                        forceFresh = forceFresh,
                    ),
                )
            }
            return
        }

        analyzeJob?.cancel()
        val token = analyzeTokenSeq.incrementAndGet()
        activeAnalyzeToken = token

        val providerName = ProviderPresets.byId(settings.presetId).shortName
        val existingSession = if (forceFresh) null else currentState.session
        val canContinue = existingSession != null && existingSession.canContinueWith(settings.imageDetailMode)
        val attempt = ImportAnalyzeAttempt(
            extraInstruction = extraInstruction,
            loadingLabel = loadingLabel,
            fromSettingsEdit = fromSettingsEdit,
            wasFollowUp = canContinue,
            forceFresh = forceFresh,
        )

        _uiState.update { it.copy(lastAttempt = attempt, canReturnToResult = false, expandSettingsOnPreSend = false) }

        val appContext = context.applicationContext
        analyzeJob = vmScope.launch {
            try {
                if (canContinue && existingSession != null) {
                    val statusText = when {
                        loadingLabel.isNotBlank() -> "正在延续对话按「$loadingLabel」重写…"
                        fromSettingsEdit -> "正在按新设定续写回复…"
                        else -> "正在延续对话重写回复…"
                    }
                    _uiState.update { it.copy(phase = ImportAnalyzePhase.Analyzing(statusText)) }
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
                    val result = withContext(Dispatchers.IO) {
                        aiClient.analyzeFollowUp(
                            config = settings.toAiProviderConfig(),
                            session = existingSession,
                            followUp = followUp,
                        )
                    }
                    if (activeAnalyzeToken != token) return@launch
                    val latencyMs = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(1L)
                    val outcome = result.getOrNull()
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
                                    captureModeId = AnalysisArchiveRecord.CAPTURE_MODE_SHARED,
                                    imageDetailModeId = settings.imageDetailMode.id,
                                    sentImagesCount = outcome?.sentImagesCount ?: existingSession.sentImagesCount(),
                                    frames = framesToSend,
                                    sentUserPrompt = "[多轮续聊 · 截图导入]\n$recordedPrompt",
                                    extraInstruction = extraInstruction,
                                    latencyMs = latencyMs,
                                    succeeded = result.isSuccess,
                                    errorMessage = result.exceptionOrNull()?.message.orEmpty(),
                                    analysis = outcome?.result,
                                )
                            }.getOrNull()
                        }
                        if (savedRecord != null) {
                            _uiState.update { it.copy(lastArchiveRecordId = savedRecord.id) }
                            onArchiveSaved()
                        }
                    }
                    if (activeAnalyzeToken != token) return@launch
                    result.fold(
                        onSuccess = { followUpOutcome ->
                            val updatedVerified = settingsStore.markVisionModelVerified(settings.presetId, settings.model)
                            onVisionVerified(updatedVerified)
                            _uiState.update {
                                it.copy(
                                    session = followUpOutcome.updatedSession,
                                    framesChangedSinceSession = false,
                                    phase = ImportAnalyzePhase.Result(followUpOutcome.result),
                                )
                            }
                        },
                        onFailure = { err ->
                            _uiState.update {
                                it.copy(phase = ImportAnalyzePhase.Error(err.message ?: "AI 续写失败，请检查网络或模型配置"))
                            }
                        },
                    )
                    return@launch
                }

                _uiState.update { it.copy(session = null) }
                val request = AnalysisRequest(
                    frames = framesToSend,
                    userInstruction = extraInstruction,
                    personaHint = settings.personaHint,
                    relationHint = ChatPresets.relationById(settings.relationId).promptDesc,
                    goalHint = ChatPresets.goalById(settings.goalId).promptDesc,
                    preferredStyles = ChatPresets.resolveStylePrompts(settings.selectedReplyStyleIds),
                    repliesPerStyle = settings.repliesPerStyle,
                )
                _uiState.update { it.copy(phase = ImportAnalyzePhase.Analyzing("正在发送 ${framesToSend.size} 屏截图给视觉模型…")) }
                val sentPrompt = PromptBuilder.buildUserInstruction(request)
                val startedAtMs = SystemClock.elapsedRealtime()
                val result = try {
                    var completedResult: ChatAnalysisResult? = null
                    aiClient.analyzeStream(
                        config = settings.toAiProviderConfig(),
                        request = request,
                    ).collect { event ->
                        if (activeAnalyzeToken != token) return@collect
                        when (event) {
                            is StreamAnalysisEvent.Status -> {
                                _uiState.update { state ->
                                    val curPartial = (state.phase as? ImportAnalyzePhase.Analyzing)?.partial
                                    state.copy(phase = ImportAnalyzePhase.Analyzing(event.text, curPartial))
                                }
                            }
                            is StreamAnalysisEvent.Partial -> {
                                val p = event.partialResult
                                val label = if (p.replies.isNotEmpty()) {
                                    "正在生成建议回复（已出 ${p.replies.size} 条）…"
                                } else {
                                    "已解析对话脉络，正在生成建议回复…"
                                }
                                _uiState.update { it.copy(phase = ImportAnalyzePhase.Analyzing(label, p)) }
                            }
                            is StreamAnalysisEvent.Completed -> {
                                completedResult = event.result
                            }
                        }
                    }
                    val finalResult = completedResult
                        ?: throw IllegalStateException("AI 未返回完整分析结果。")
                    Result.success(finalResult)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                if (activeAnalyzeToken != token) return@launch
                val latencyMs = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(1L)
                if (settings.autoSaveArchive) {
                    val savedRecord = withContext(Dispatchers.IO) {
                        runCatching {
                            archiveStore.saveRecord(
                                providerName = providerName,
                                model = settings.model.trim(),
                                captureModeId = AnalysisArchiveRecord.CAPTURE_MODE_SHARED,
                                imageDetailModeId = settings.imageDetailMode.id,
                                sentImagesCount = framesToSend.size,
                                frames = framesToSend,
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
                        _uiState.update { it.copy(lastArchiveRecordId = savedRecord.id) }
                        onArchiveSaved()
                    }
                }
                if (activeAnalyzeToken != token) return@launch
                result.fold(
                    onSuccess = { analysis ->
                        val newSession = AnalysisSession.createFromInitial(
                            request = request,
                            imageDetailMode = settings.imageDetailMode,
                            result = analysis,
                        )
                        val updatedVerified = settingsStore.markVisionModelVerified(settings.presetId, settings.model)
                        onVisionVerified(updatedVerified)
                        _uiState.update {
                            it.copy(
                                session = newSession,
                                framesChangedSinceSession = false,
                                phase = ImportAnalyzePhase.Result(analysis),
                            )
                        }
                    },
                    onFailure = { err ->
                        _uiState.update {
                            it.copy(phase = ImportAnalyzePhase.Error(err.message ?: "AI 总结失败，请检查网络或模型配置"))
                        }
                    },
                )
            } catch (_: CancellationException) {
                // Only update UI if this cancelled coroutine is still the latest active attempt.
                if (activeAnalyzeToken == token) {
                    val state = _uiState.value
                    val fallbackPhase = if (state.lastAttempt?.wasFollowUp == true && state.session != null) {
                        ImportAnalyzePhase.Result(state.session.latestResult)
                    } else {
                        ImportAnalyzePhase.PreSend
                    }
                    _uiState.update { it.copy(phase = fallbackPhase) }
                }
            }
        }
    }

    fun cancelAnalysis() {
        val prevToken = activeAnalyzeToken
        analyzeJob?.cancel()
        analyzeJob = null
        if (activeAnalyzeToken == prevToken) {
            val state = _uiState.value
            val fallbackPhase = if (state.lastAttempt?.wasFollowUp == true && state.session != null) {
                ImportAnalyzePhase.Result(state.session.latestResult)
            } else {
                ImportAnalyzePhase.PreSend
            }
            _uiState.update { it.copy(phase = fallbackPhase) }
        }
    }

    fun markSourceUrisClearedAfterDelete(deletedUris: Set<Uri>) {
        _uiState.update { state ->
            state.copy(sourceUris = state.sourceUris.filterNot { it in deletedUris })
        }
    }

    fun clearAndClose() {
        cancelPendingJobs()
        _uiState.value = ImportUiState()
    }

    private fun cancelPendingJobs() {
        activeLoadToken = loadTokenSeq.incrementAndGet()
        activeAnalyzeToken = analyzeTokenSeq.incrementAndGet()
        loadJob?.cancel()
        loadJob = null
        analyzeJob?.cancel()
        analyzeJob = null
    }

    override fun onCleared() {
        cancelPendingJobs()
        vmScope.cancel()
        super.onCleared()
    }
}

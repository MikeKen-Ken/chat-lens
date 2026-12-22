package com.chatlens.app

import android.Manifest
import android.app.StatusBarManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chatlens.app.accessibility.ChatLensAccessibilityService
import com.chatlens.app.capture.SharedImageImporter
import com.chatlens.app.capture.cropBase64JpegFrame
import com.chatlens.app.overlay.ChatLensTileService
import com.chatlens.app.overlay.FloatingAssistantService
import com.chatlens.app.storage.AnalysisArchiveStore
import com.chatlens.app.storage.AppSettings
import com.chatlens.app.storage.SettingsSaveResult
import com.chatlens.app.storage.SettingsStore
import com.chatlens.app.update.ApkInstallLaunchResult
import com.chatlens.app.update.ApkUpdateInstaller
import com.chatlens.core.ai.AiProviderConfig
import com.chatlens.core.ai.AnalysisRequest
import com.chatlens.core.ai.AnalysisSession
import com.chatlens.core.ai.CapturedFrame
import com.chatlens.core.ai.ChatPresets
import com.chatlens.core.ai.FollowUpRequest
import com.chatlens.core.ai.ImageDetailMode
import com.chatlens.core.ai.ModelCatalogHelper
import com.chatlens.core.ai.OpenAiVisionClient
import com.chatlens.core.ai.PromptBuilder
import com.chatlens.core.ai.ProviderPreset
import com.chatlens.core.ai.ProviderPresets
import com.chatlens.core.archive.AnalysisArchiveRecord
import com.chatlens.core.capture.CaptureMode
import com.chatlens.core.capture.ScrollDirection
import com.chatlens.core.update.AppReleaseInfo
import com.chatlens.core.update.AppUpdateChecker
import com.chatlens.core.update.DownloadProgress
import com.chatlens.core.update.UpdateCheckOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

private enum class AppScreen {
    HOME,
    SETTINGS,
    ARCHIVE,
    IMPORT_ANALYZE,
}

private data class SharedImportPayload(
    val id: Long,
    val uris: List<Uri>,
)

private const val AUTO_UPDATE_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L

class MainActivity : ComponentActivity() {
    private val requestedArchiveIdFlow = MutableStateFlow<String?>(null)
    private val incomingSharedImportFlow = MutableStateFlow<SharedImportPayload?>(null)
    private val shareSeq = AtomicLong(0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (handleStartFloatingAndFinishIntent(intent)) {
            return
        }
        requestedArchiveIdFlow.value = intent?.getStringExtra(EXTRA_OPEN_ARCHIVE_ID)
        consumeShareIntent(intent)
        enableEdgeToEdge()
        val store = SettingsStore(this)
        setContent {
            val darkTheme = isSystemInDarkTheme()
            DisposableEffect(darkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                    navigationBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(
                            AndroidColor.TRANSPARENT,
                            AndroidColor.argb(0x80, 0x1B, 0x1B, 0x1B),
                        )
                    },
                )
                onDispose {}
            }

            ChatLensTheme(darkTheme = darkTheme) {
                ChatLensHomeScreen(
                    store = store,
                    requestedArchiveIdFlow = requestedArchiveIdFlow,
                    onConsumeRequestedArchiveId = { requestedArchiveIdFlow.value = null },
                    incomingSharedImportFlow = incomingSharedImportFlow,
                    onConsumeIncomingSharedImport = { incomingSharedImportFlow.value = null },
                    onSetWindowSecure = { secure ->
                        if (secure) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        }
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleStartFloatingAndFinishIntent(intent)) {
            return
        }
        val openId = intent.getStringExtra(EXTRA_OPEN_ARCHIVE_ID)
        if (!openId.isNullOrBlank()) {
            requestedArchiveIdFlow.value = openId
        }
        consumeShareIntent(intent)
    }

    private fun handleStartFloatingAndFinishIntent(intent: Intent?): Boolean {
        if (intent?.getBooleanExtra(EXTRA_START_FLOATING_AND_FINISH, false) != true) {
            return false
        }
        intent.removeExtra(EXTRA_START_FLOATING_AND_FINISH)
        if (Settings.canDrawOverlays(this)) {
            runCatching {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, FloatingAssistantService::class.java).apply {
                        action = FloatingAssistantService.ACTION_START
                    },
                )
            }
            Toast.makeText(this, "悬浮球已开启", Toast.LENGTH_SHORT).show()
            finish()
            return true
        }
        return false
    }

    private fun consumeShareIntent(intent: Intent?) {
        val uris = extractSharedImageUris(intent)
        if (uris.isNotEmpty()) {
            incomingSharedImportFlow.value = SharedImportPayload(
                id = shareSeq.incrementAndGet(),
                uris = uris,
            )
            // Clear action so configuration changes do not re-trigger the same import.
            intent?.action = null
        }
    }

    private fun extractSharedImageUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val action = intent.action ?: return emptyList()
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) {
            return emptyList()
        }
        val collected = LinkedHashSet<Uri>()
        if (action == Intent.ACTION_SEND) {
            val single = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (single != null) collected.add(single)
        } else {
            val multiple = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            multiple?.forEach { if (it != null) collected.add(it) }
        }
        val clip = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { collected.add(it) }
            }
        }
        return collected
            .filter { it.scheme.equals("content", ignoreCase = true) }
            .take(SharedImageImporter.MAX_IMPORT_URIS)
    }

    companion object {
        const val EXTRA_OPEN_ARCHIVE_ID = "open_archive_id"
        const val EXTRA_START_FLOATING_AND_FINISH = "start_floating_and_finish"
    }
}

@Composable
private fun ChatLensTheme(
    darkTheme: Boolean,
    content: @Composable () -> Unit,
) {
    val scheme = if (darkTheme) {
        darkColorScheme(
            primary = Color(0xFF7B88FF),
            onPrimary = Color(0xFF10152B),
            primaryContainer = Color(0xFF232B52),
            onPrimaryContainer = Color(0xFFDDE1FF),
            background = Color(0xFF0F121A),
            onBackground = Color(0xFFEEF1FA),
            surface = Color(0xFF181C28),
            onSurface = Color(0xFFEEF1FA),
            surfaceVariant = Color(0xFF22283A),
            onSurfaceVariant = Color(0xFF9AA3BA),
            outline = Color(0xFF2E364D),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF4B57D1),
            onPrimary = Color.White,
            primaryContainer = Color(0xFFECEEFF),
            onPrimaryContainer = Color(0xFF25309B),
            background = Color(0xFFF4F6FB),
            onBackground = Color(0xFF141826),
            surface = Color.White,
            onSurface = Color(0xFF141826),
            surfaceVariant = Color(0xFFEDF0F8),
            onSurfaceVariant = Color(0xFF60687E),
            outline = Color(0xFFE2E6F0),
        )
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ChatLensHomeScreen(
    store: SettingsStore,
    requestedArchiveIdFlow: StateFlow<String?>,
    onConsumeRequestedArchiveId: () -> Unit,
    incomingSharedImportFlow: StateFlow<SharedImportPayload?>,
    onConsumeIncomingSharedImport: () -> Unit,
    onSetWindowSecure: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val aiClient = remember { OpenAiVisionClient() }
    val updateChecker = remember { AppUpdateChecker() }
    val archiveStore = remember { AnalysisArchiveStore(context) }
    val appVersionName = remember { ApkUpdateInstaller.resolveAppVersionName(context) }
    val initial = remember { store.load() }
    val initialProfile = remember { store.loadProviderProfile(initial.presetId, allowLegacyFallback = true) }
    val isFloatingRunning by FloatingAssistantService.isRunning.collectAsStateWithLifecycle()
    val archiveVersion by AnalysisArchiveStore.archiveVersion.collectAsStateWithLifecycle()
    val requestedArchiveId by requestedArchiveIdFlow.collectAsStateWithLifecycle()
    val incomingSharedImport by incomingSharedImportFlow.collectAsStateWithLifecycle()

    var importPhase by remember { mutableStateOf<ImportAnalyzePhase>(ImportAnalyzePhase.PreSend) }
    var importSourceUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var importFrames by remember { mutableStateOf<List<CapturedFrame>>(emptyList()) }
    var importSourceImageCount by remember { mutableIntStateOf(0) }
    var importLongScreenshotCount by remember { mutableIntStateOf(0) }
    var importDroppedTopCount by remember { mutableIntStateOf(0) }
    var importSkippedCount by remember { mutableIntStateOf(0) }
    var importExtraInstruction by remember { mutableStateOf("") }
    var importLastArchiveId by remember { mutableStateOf<String?>(null) }
    var importSession by remember { mutableStateOf<AnalysisSession?>(null) }
    var importLoadJob by remember { mutableStateOf<Job?>(null) }
    var importAnalyzeJob by remember { mutableStateOf<Job?>(null) }

    var currentScreen by remember { mutableStateOf(AppScreen.HOME) }
    var presetId by remember { mutableStateOf(initial.presetId) }
    var baseUrl by remember { mutableStateOf(initial.baseUrl) }
    var apiKey by remember { mutableStateOf(initial.apiKey) }
    var apiKeyDecryptFailed by remember { mutableStateOf(initialProfile.apiKeyDecryptFailed) }
    var keySaveError by remember { mutableStateOf<String?>(null) }
    var hasUserEditedSettings by remember { mutableStateOf(false) }
    var model by remember { mutableStateOf(initial.model) }
    var relationId by remember { mutableStateOf(initial.relationId) }
    var goalId by remember { mutableStateOf(initial.goalId) }
    var personaHint by remember { mutableStateOf(initial.personaHint) }
    var selectedReplyStyleIds by remember { mutableStateOf(initial.selectedReplyStyleIds) }
    var repliesPerStyle by remember { mutableIntStateOf(initial.repliesPerStyle) }
    var maxFrames by remember { mutableIntStateOf(initial.maxFrames) }
    var imageDetailMode by remember { mutableStateOf(initial.imageDetailMode) }
    var autoSaveArchive by remember { mutableStateOf(initial.autoSaveArchive) }
    var cropSensitiveBars by remember { mutableStateOf(initial.cropSensitiveBars) }
    var captureMode by remember { mutableStateOf(initial.captureMode) }
    var autoScrollDirection by remember { mutableStateOf(initial.autoScrollDirection) }
    var timeoutSeconds by remember { mutableLongStateOf(initial.timeoutSeconds) }

    var archiveRecords by remember { mutableStateOf<List<AnalysisArchiveRecord>>(emptyList()) }
    var archiveTotalBytes by remember { mutableLongStateOf(0L) }
    var selectedArchiveRecord by remember { mutableStateOf<AnalysisArchiveRecord?>(null) }

    var cachedModels by remember { mutableStateOf(initialProfile.cachedModels) }
    var modelsFetchedAtMs by remember { mutableLongStateOf(initialProfile.modelsFetchedAtMs) }
    var verifiedVisionModels by remember { mutableStateOf(initialProfile.verifiedVisionModels) }

    var showApiKey by remember { mutableStateOf(false) }

    val shouldSecureWindow = currentScreen == AppScreen.ARCHIVE ||
        currentScreen == AppScreen.IMPORT_ANALYZE ||
        (currentScreen == AppScreen.SETTINGS && showApiKey)
    DisposableEffect(shouldSecureWindow) {
        onSetWindowSecure(shouldSecureWindow)
        onDispose {
            if (shouldSecureWindow) {
                onSetWindowSecure(false)
            }
        }
    }

    LaunchedEffect(currentScreen) {
        if (currentScreen != AppScreen.SETTINGS && showApiKey) {
            showApiKey = false
        }
    }

    LaunchedEffect(initialProfile.apiKeyDecryptFailed) {
        if (initialProfile.apiKeyDecryptFailed) {
            Toast.makeText(
                context,
                "密钥库读取失败，原有 API Key 密文已保留未被删除，请手动重填或重启后重试",
                Toast.LENGTH_LONG,
            ).show()
        }
    }
    var showAdvanced by remember { mutableStateOf(false) }
    var showProviderSheet by remember { mutableStateOf(false) }
    var showModelPickerSheet by remember { mutableStateOf(false) }
    var showUpdateSheet by remember { mutableStateOf(false) }
    var showHelpSheet by remember { mutableStateOf(false) }
    var showReplyStyleSheet by remember { mutableStateOf(false) }
    var showPersonaSheet by remember { mutableStateOf(false) }
    var showCapturePrefsSheet by remember { mutableStateOf(false) }

    var configuredProviders by remember { mutableStateOf(store.configuredProviderIds()) }
    var checkState by remember { mutableStateOf<ConnectionCheckState>(ConnectionCheckState.Idle) }
    var modelFetchState by remember { mutableStateOf<ModelFetchState>(ModelFetchState.Idle) }
    var updateState by remember { mutableStateOf<AppUpdateState>(AppUpdateState.Idle) }
    var downloadState by remember { mutableStateOf<ApkDownloadState>(ApkDownloadState.Idle) }
    var testJob by remember { mutableStateOf<Job?>(null) }
    var fetchJob by remember { mutableStateOf<Job?>(null) }
    var updateCheckJob by remember { mutableStateOf<Job?>(null) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    var activeDownloadToken by remember { mutableLongStateOf(0L) }

    fun clearImportState() {
        importLoadJob?.cancel()
        importLoadJob = null
        importAnalyzeJob?.cancel()
        importAnalyzeJob = null
        importSourceUris = emptyList()
        importFrames = emptyList()
        importSourceImageCount = 0
        importLongScreenshotCount = 0
        importDroppedTopCount = 0
        importSkippedCount = 0
        importExtraInstruction = ""
        importLastArchiveId = null
        importSession = null
        importPhase = ImportAnalyzePhase.PreSend
    }

    BackHandler(enabled = currentScreen != AppScreen.HOME) {
        when {
            currentScreen == AppScreen.ARCHIVE && selectedArchiveRecord != null -> {
                selectedArchiveRecord = null
            }
            currentScreen == AppScreen.IMPORT_ANALYZE -> {
                clearImportState()
                currentScreen = AppScreen.HOME
            }
            else -> currentScreen = AppScreen.HOME
        }
    }

    fun reloadArchives() {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                archiveStore.listRecords() to archiveStore.totalStorageBytes()
            }
            archiveRecords = loaded.first
            archiveTotalBytes = loaded.second
            val currentSelectedId = selectedArchiveRecord?.id
            if (currentSelectedId != null) {
                selectedArchiveRecord = loaded.first.firstOrNull { it.id == currentSelectedId }
            }
        }
    }

    LaunchedEffect(archiveVersion) {
        reloadArchives()
    }

    LaunchedEffect(requestedArchiveId) {
        val targetId = requestedArchiveId
        if (!targetId.isNullOrBlank()) {
            val loaded = withContext(Dispatchers.IO) {
                archiveStore.loadRecord(targetId)
            }
            reloadArchives()
            selectedArchiveRecord = loaded
            currentScreen = AppScreen.ARCHIVE
            onConsumeRequestedArchiveId()
        }
    }

    fun startImportFromUris(uris: List<Uri>, cropEnabled: Boolean = cropSensitiveBars) {
        if (uris.isEmpty()) return
        importLoadJob?.cancel()
        importAnalyzeJob?.cancel()
        importSourceUris = uris
        importSession = null
        importLastArchiveId = null
        importPhase = ImportAnalyzePhase.LoadingImages
        currentScreen = AppScreen.IMPORT_ANALYZE
        val targetMaxFrames = maxFrames
        val targetDetail = imageDetailMode
        importLoadJob = scope.launch {
            val imported = SharedImageImporter.importImageUris(
                context = context,
                uris = uris,
                maxFrames = targetMaxFrames,
                imageDetailMode = targetDetail,
                cropSensitiveBars = cropEnabled,
            )
            importFrames = imported.frames
            importSourceImageCount = imported.sourceImageCount
            importLongScreenshotCount = imported.longScreenshotCount
            importDroppedTopCount = imported.droppedTopSlicesCount
            importSkippedCount = imported.skippedCount
            importPhase = ImportAnalyzePhase.PreSend
            if (imported.frames.isEmpty()) {
                Toast.makeText(context, "未能读取所选图片，请重新选择聊天截图", Toast.LENGTH_SHORT).show()
            }
        }
    }

    LaunchedEffect(incomingSharedImport?.id) {
        val payload = incomingSharedImport ?: return@LaunchedEffect
        onConsumeIncomingSharedImport()
        importExtraInstruction = ""
        startImportFromUris(payload.uris, cropEnabled = cropSensitiveBars)
    }

    fun buildTargetSignature(pId: String, url: String, key: String): String =
        "$pId|${url.trim().trimEnd('/')}|${key.trim().hashCode()}"

    // Track already-synced target signature so opening app with cached models won't spam requests,
    // while pasting/typing a new API Key or Base URL immediately auto-fetches the model list.
    var lastSyncedSignature by remember {
        mutableStateOf(
            if (initialProfile.cachedModels.isNotEmpty() && initial.apiKey.isNotBlank()) {
                buildTargetSignature(initial.presetId, initial.baseUrl, initial.apiKey)
            } else {
                ""
            },
        )
    }

    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasAccessibilityEnabled by remember {
        mutableStateOf(ChatLensAccessibilityService.isEnabledInSettings(context))
    }
    val lifecycleOwner = LocalLifecycleOwner.current

    fun currentSettings(): AppSettings = AppSettings(
        presetId = presetId,
        baseUrl = baseUrl,
        apiKey = apiKey,
        apiKeyDecryptFailed = apiKeyDecryptFailed,
        model = model,
        relationId = relationId,
        goalId = goalId,
        personaHint = personaHint,
        selectedReplyStyleIds = selectedReplyStyleIds,
        repliesPerStyle = repliesPerStyle,
        maxFrames = maxFrames,
        imageDetailMode = imageDetailMode,
        autoSaveArchive = autoSaveArchive,
        captureMode = captureMode,
        autoScrollDirection = autoScrollDirection,
        timeoutSeconds = timeoutSeconds,
        cropSensitiveBars = cropSensitiveBars,
    )

    fun persistSettings(
        clearApiKeyExplicitly: Boolean = false,
        preserveExistingKey: Boolean = apiKeyDecryptFailed,
        showErrorToast: Boolean = false,
    ): AppSettings {
        val current = currentSettings()
        when (val saveResult = store.save(
            settings = current,
            clearApiKeyExplicitly = clearApiKeyExplicitly,
            preserveExistingKey = preserveExistingKey,
        )) {
            SettingsSaveResult.Saved -> {
                if (clearApiKeyExplicitly || current.apiKey.trim().isNotEmpty()) {
                    apiKeyDecryptFailed = false
                }
                keySaveError = null
            }
            is SettingsSaveResult.EncryptFailed -> {
                keySaveError = saveResult.message
                if (showErrorToast) {
                    Toast.makeText(context, saveResult.message, Toast.LENGTH_LONG).show()
                }
            }
        }
        configuredProviders = store.configuredProviderIds()
        return current
    }

    fun runImportAnalysis(
        extraInstruction: String,
        loadingLabel: String = "",
        fromSettingsEdit: Boolean = false,
        forceFresh: Boolean = false,
    ) {
        val framesToSend = importFrames
        if (framesToSend.isEmpty()) {
            Toast.makeText(context, "请先选择聊天截图", Toast.LENGTH_SHORT).show()
            return
        }
        val saved = persistSettings(preserveExistingKey = apiKeyDecryptFailed)
        if (saved.baseUrl.isBlank() || saved.apiKey.isBlank() || saved.model.isBlank()) {
            importPhase = ImportAnalyzePhase.Error("模型配置尚未完成（缺少地址、API Key 或模型名），点「去设置」填好后回来点「重试分析」即可。")
            return
        }
        importAnalyzeJob?.cancel()
        val providerName = ProviderPresets.byId(saved.presetId).shortName
        val existingSession = if (forceFresh) null else importSession
        val canContinue = existingSession != null && existingSession.canContinueWith(saved.imageDetailMode)

        importAnalyzeJob = scope.launch {
            try {
                if (canContinue && existingSession != null) {
                    val statusText = when {
                        loadingLabel.isNotBlank() -> "正在延续对话按「$loadingLabel」重写…"
                        fromSettingsEdit -> "正在按新设定续写回复…"
                        else -> "正在延续对话重写回复…"
                    }
                    importPhase = ImportAnalyzePhase.Analyzing(statusText)
                    val followUp = FollowUpRequest(
                        instruction = extraInstruction,
                        relationHint = ChatPresets.relationById(saved.relationId).promptDesc,
                        goalHint = ChatPresets.goalById(saved.goalId).promptDesc,
                        preferredStyles = ChatPresets.resolveStylePrompts(saved.selectedReplyStyleIds),
                        repliesPerStyle = saved.repliesPerStyle,
                        personaHint = saved.personaHint,
                        fromSettingsEdit = fromSettingsEdit,
                        loadingLabel = loadingLabel,
                    )
                    val startedAtMs = System.currentTimeMillis()
                    val result = withContext(Dispatchers.IO) {
                        aiClient.analyzeFollowUp(
                            config = saved.toAiProviderConfig(),
                            session = existingSession,
                            followUp = followUp,
                        )
                    }
                    val latencyMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L)
                    val outcome = result.getOrNull()
                    if (saved.autoSaveArchive) {
                        val savedRecord = withContext(Dispatchers.IO) {
                            runCatching {
                                archiveStore.saveRecord(
                                    providerName = providerName,
                                    model = saved.model.trim(),
                                    captureModeId = AnalysisArchiveRecord.CAPTURE_MODE_SHARED,
                                    imageDetailModeId = saved.imageDetailMode.id,
                                    sentImagesCount = outcome?.sentImagesCount ?: existingSession.sentImagesCount(),
                                    frames = framesToSend,
                                    sentUserPrompt = "[多轮续聊 · 截图导入]\n${outcome?.sentPrompt ?: extraInstruction}",
                                    extraInstruction = extraInstruction,
                                    latencyMs = latencyMs,
                                    succeeded = result.isSuccess,
                                    errorMessage = result.exceptionOrNull()?.message.orEmpty(),
                                    analysis = outcome?.result,
                                )
                            }.getOrNull()
                        }
                        if (savedRecord != null) {
                            importLastArchiveId = savedRecord.id
                            reloadArchives()
                        }
                    }
                    result.fold(
                        onSuccess = { followUpOutcome ->
                            importSession = followUpOutcome.updatedSession
                            verifiedVisionModels = store.markVisionModelVerified(saved.presetId, saved.model)
                            importPhase = ImportAnalyzePhase.Result(followUpOutcome.result)
                        },
                        onFailure = { err ->
                            importPhase = ImportAnalyzePhase.Error(err.message ?: "AI 续写失败，请检查网络或模型配置")
                        },
                    )
                    return@launch
                }

                importSession = null
                val request = AnalysisRequest(
                    frames = framesToSend,
                    userInstruction = extraInstruction,
                    personaHint = saved.personaHint,
                    relationHint = ChatPresets.relationById(saved.relationId).promptDesc,
                    goalHint = ChatPresets.goalById(saved.goalId).promptDesc,
                    preferredStyles = ChatPresets.resolveStylePrompts(saved.selectedReplyStyleIds),
                    repliesPerStyle = saved.repliesPerStyle,
                )
                importPhase = ImportAnalyzePhase.Analyzing("正在发送 ${framesToSend.size} 屏截图给视觉模型…")
                val sentPrompt = PromptBuilder.buildUserInstruction(request)
                val startedAtMs = System.currentTimeMillis()
                val result = withContext(Dispatchers.IO) {
                    aiClient.analyze(
                        config = saved.toAiProviderConfig(),
                        request = request,
                    )
                }
                val latencyMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L)
                if (saved.autoSaveArchive) {
                    val savedRecord = withContext(Dispatchers.IO) {
                        runCatching {
                            archiveStore.saveRecord(
                                providerName = providerName,
                                model = saved.model.trim(),
                                captureModeId = AnalysisArchiveRecord.CAPTURE_MODE_SHARED,
                                imageDetailModeId = saved.imageDetailMode.id,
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
                        importLastArchiveId = savedRecord.id
                        reloadArchives()
                    }
                }
                result.fold(
                    onSuccess = { analysis ->
                        importSession = AnalysisSession.createFromInitial(
                            request = request,
                            imageDetailMode = saved.imageDetailMode,
                            result = analysis,
                        )
                        verifiedVisionModels = store.markVisionModelVerified(saved.presetId, saved.model)
                        importPhase = ImportAnalyzePhase.Result(analysis)
                    },
                    onFailure = { err ->
                        importPhase = ImportAnalyzePhase.Error(err.message ?: "AI 总结失败，请检查网络或模型配置")
                    },
                )
            } catch (_: CancellationException) {
                importPhase = ImportAnalyzePhase.PreSend
            }
        }
    }

    fun triggerAppUpdateCheck(manual: Boolean) {
        updateCheckJob?.cancel()
        updateState = AppUpdateState.Checking
        updateCheckJob = scope.launch {
            val result = updateChecker.checkForUpdate(appVersionName)
            store.saveLastUpdateCheckAtMs(System.currentTimeMillis())
            result.fold(
                onSuccess = { outcome ->
                    when (outcome) {
                        is UpdateCheckOutcome.UpdateAvailable -> {
                            val previousTag = (updateState as? AppUpdateState.Available)?.release?.tagName
                            if (previousTag != null && previousTag != outcome.release.tagName) {
                                activeDownloadToken += 1L
                                downloadJob?.cancel()
                                downloadJob = null
                                downloadState = ApkDownloadState.Idle
                            }
                            updateState = AppUpdateState.Available(outcome.release)
                            if (manual) {
                                showUpdateSheet = true
                            }
                        }

                        is UpdateCheckOutcome.UpToDate -> {
                            updateState = AppUpdateState.UpToDate(outcome.currentVersion)
                            if (manual) {
                                Toast.makeText(
                                    context,
                                    "当前已是最新版本 v${outcome.currentVersion}",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    }
                },
                onFailure = { err ->
                    val msg = err.message ?: "检查更新失败"
                    updateState = if (manual) AppUpdateState.Error(msg) else AppUpdateState.Idle
                    if (manual) {
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
    }

    fun launchApkInstall(apkFile: File, expectedSha256: String?) {
        val effectiveSha = expectedSha256
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: (updateState as? AppUpdateState.Available)?.release?.expectedSha256
        when (
            val launchRes = ApkUpdateInstaller.launchInstaller(
                context = context,
                apkFile = apkFile,
                expectedSha256 = effectiveSha,
                requireSha256 = true,
            )
        ) {
            ApkInstallLaunchResult.Launched -> {
                downloadState = ApkDownloadState.ReadyToInstall(apkFile, effectiveSha)
            }
            ApkInstallLaunchResult.NeedsInstallPermission -> {
                val alreadyPrompted = downloadState is ApkDownloadState.NeedsPermission
                downloadState = ApkDownloadState.NeedsPermission(apkFile, effectiveSha)
                if (alreadyPrompted) {
                    Toast.makeText(
                        context,
                        "尚未开启安装权限，请先点右侧「去开启安装权限」",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            is ApkInstallLaunchResult.Failed -> {
                downloadState = ApkDownloadState.Error(launchRes.message)
            }
        }
    }

    fun startApkDownload(release: AppReleaseInfo) {
        downloadJob?.cancel()
        val token = activeDownloadToken + 1L
        activeDownloadToken = token
        downloadState = ApkDownloadState.Downloading(DownloadProgress(0L, release.apkSizeBytes))
        downloadJob = scope.launch {
            val res = ApkUpdateInstaller.downloadReleaseApk(
                context = context,
                checker = updateChecker,
                release = release,
                onProgress = { progress ->
                    scope.launch(Dispatchers.Main.immediate) {
                        if (activeDownloadToken == token) {
                            downloadState = ApkDownloadState.Downloading(progress)
                        }
                    }
                },
            )
            if (activeDownloadToken != token) return@launch
            res.fold(
                onSuccess = { apkFile ->
                    launchApkInstall(apkFile, release.expectedSha256)
                },
                onFailure = { err ->
                    downloadState = ApkDownloadState.Error(err.message ?: "下载安装包失败，请重试")
                },
            )
        }
    }

    // Silent background update check at most once every 12 hours.
    LaunchedEffect(Unit) {
        val lastCheck = store.loadLastUpdateCheckAtMs()
        if (System.currentTimeMillis() - lastCheck >= AUTO_UPDATE_CHECK_INTERVAL_MS) {
            triggerAppUpdateCheck(manual = false)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    val fresh = store.load()
                    relationId = fresh.relationId
                    goalId = fresh.goalId
                    personaHint = fresh.personaHint
                    selectedReplyStyleIds = fresh.selectedReplyStyleIds
                    repliesPerStyle = fresh.repliesPerStyle
                    captureMode = fresh.captureMode
                    cropSensitiveBars = fresh.cropSensitiveBars
                    hasOverlayPermission = Settings.canDrawOverlays(context)
                    hasAccessibilityEnabled = ChatLensAccessibilityService.isEnabledInSettings(context)
                    verifiedVisionModels = store.loadVerifiedVisionModels(presetId)
                    reloadArchives()
                    if (apiKeyDecryptFailed && apiKey.isBlank()) {
                        val retryProfile = store.loadProviderProfile(presetId, allowLegacyFallback = true)
                        if (!retryProfile.apiKeyDecryptFailed && retryProfile.apiKey.isNotBlank()) {
                            apiKey = retryProfile.apiKey
                            apiKeyDecryptFailed = false
                            keySaveError = null
                            configuredProviders = store.configuredProviderIds()
                        }
                    }
                    val curDownload = downloadState
                    if (curDownload is ApkDownloadState.NeedsPermission &&
                        ApkUpdateInstaller.canRequestPackageInstalls(context)
                    ) {
                        val expectedSha = curDownload.expectedSha256
                            ?: (updateState as? AppUpdateState.Available)?.release?.expectedSha256
                        scope.launch {
                            val verifyError = withContext(Dispatchers.IO) {
                                ApkUpdateInstaller.verifyApkBeforeInstall(
                                    context = context,
                                    apkFile = curDownload.apkFile,
                                    expectedSha256 = expectedSha,
                                    requireSha256 = true,
                                )
                            }
                            if (downloadState === curDownload) {
                                downloadState = if (verifyError == null) {
                                    ApkDownloadState.ReadyToInstall(curDownload.apkFile, expectedSha)
                                } else {
                                    ApkDownloadState.Error(verifyError)
                                }
                            }
                        }
                    }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    showApiKey = false
                    if (hasUserEditedSettings || !(apiKeyDecryptFailed && apiKey.isBlank())) {
                        persistSettings(preserveExistingKey = apiKeyDecryptFailed)
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Auto-save model settings after a short debounce without ever wiping undecryptable ciphertexts.
    LaunchedEffect(presetId, baseUrl, apiKey, model, timeoutSeconds) {
        if (!hasUserEditedSettings) return@LaunchedEffect
        if (apiKeyDecryptFailed && apiKey.isBlank()) return@LaunchedEffect
        delay(350L)
        persistSettings(preserveExistingKey = apiKeyDecryptFailed, showErrorToast = false)
    }

    var hasNotificationPermission by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasNotificationPermission = granted
    }

    val multiContentFallbackLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            importExtraInstruction = ""
            startImportFromUris(uris, cropEnabled = cropSensitiveBars)
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(SharedImageImporter.MAX_IMPORT_URIS),
    ) { uris ->
        if (uris.isNotEmpty()) {
            importExtraInstruction = ""
            startImportFromUris(uris, cropEnabled = cropSensitiveBars)
        }
    }

    fun launchScreenshotPicker() {
        val launched = runCatching {
            photoPickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
        }.isSuccess
        if (!launched) {
            runCatching {
                multiContentFallbackLauncher.launch("image/*")
            }.onFailure {
                Toast.makeText(context, "无法打开系统相册，请直接从相册或微信分享图片给屏语", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun requestAddQuickSettingsTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val statusBarManager = context.getSystemService(StatusBarManager::class.java)
            if (statusBarManager != null) {
                val component = ComponentName(context, ChatLensTileService::class.java)
                val icon = Icon.createWithResource(context, R.drawable.ic_tile_chatlens)
                val label = context.getString(R.string.tile_floating_label)
                val requested = runCatching {
                    statusBarManager.requestAddTileService(
                        component,
                        label,
                        icon,
                        context.mainExecutor,
                    ) { resultCode ->
                        val msg = when (resultCode) {
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                                "已添加到状态栏快捷开关，下拉即可秒开/秒关悬浮球"
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                                "已在状态栏快捷开关中，下拉即可秒开/秒关悬浮球"
                            else ->
                                "已取消，可随时在下拉状态栏 → 编辑开关中添加「屏语悬浮球」"
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                }.isSuccess
                if (requested) return
            }
        }
        Toast.makeText(
            context,
            "请下拉状态栏 → 点「编辑」快捷开关 → 拖入「屏语悬浮球」",
            Toast.LENGTH_LONG,
        ).show()
    }

    fun cancelConnectionTest() {
        testJob?.cancel()
        testJob = null
        checkState = ConnectionCheckState.Idle
    }

    fun cancelModelFetch() {
        fetchJob?.cancel()
        fetchJob = null
        modelFetchState = ModelFetchState.Idle
    }

    fun refreshModels(autoTriggered: Boolean) {
        val targetPresetId = presetId
        val targetPreset = ProviderPresets.byId(targetPresetId)
        val saved = persistSettings()
        val targetSignature = buildTargetSignature(targetPresetId, saved.baseUrl, saved.apiKey)

        fetchJob?.cancel()
        modelFetchState = ModelFetchState.Loading
        fetchJob = scope.launch {
            val res = aiClient.fetchModels(
                config = saved.toAiProviderConfig(),
                recommendedModelIds = targetPreset.recommendedModels,
                verifiedVisionModelIds = verifiedVisionModels,
            )
            // Ignore stale responses if the user already switched providers or edited URL/Key.
            if (presetId != targetPresetId ||
                buildTargetSignature(presetId, baseUrl, apiKey) != targetSignature
            ) {
                return@launch
            }

            res.fold(
                onSuccess = { listResult ->
                    cachedModels = listResult.models
                    val now = System.currentTimeMillis()
                    modelsFetchedAtMs = now
                    store.saveCachedModels(targetPresetId, listResult.models, now)
                    lastSyncedSignature = targetSignature

                    val visionCount = listResult.models.count { it.isChatCandidate && it.isVisionCandidate }
                    modelFetchState = ModelFetchState.Success(
                        totalCount = listResult.models.size,
                        visionCount = visionCount,
                        latencyMs = listResult.latencyMs,
                    )

                    // If no model is selected yet (e.g. first-time custom endpoint), auto-pick best vision model.
                    if (model.isBlank()) {
                        val best = ModelCatalogHelper.pickBestDefaultModel(
                            models = listResult.models,
                            recommendedModelIds = targetPreset.recommendedModels,
                            verifiedVisionModelIds = verifiedVisionModels,
                        )
                        if (!best.isNullOrBlank()) {
                            model = best
                            persistSettings()
                        }
                    } else if (!autoTriggered) {
                        Toast.makeText(
                            context,
                            "已刷新 ${listResult.models.size} 个模型（$visionCount 个推荐视觉）",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
                onFailure = { err ->
                    // Record signature on auto-trigger so we don't retry-loop on an invalid key until user edits it.
                    if (autoTriggered) {
                        lastSyncedSignature = targetSignature
                    }
                    modelFetchState = ModelFetchState.Error(err.message ?: "获取模型列表失败")
                },
            )
        }
    }

    // Automatically fetch remote model list shortly after the user pastes/enters a safe HTTPS/loopback Base URL + API Key.
    LaunchedEffect(presetId, baseUrl, apiKey) {
        val trimmedUrl = baseUrl.trim()
        val trimmedKey = apiKey.trim()
        val urlLooksValid = trimmedUrl.startsWith("http://", ignoreCase = true) ||
            trimmedUrl.startsWith("https://", ignoreCase = true)
        val keyLooksValid = trimmedKey.length >= 6 &&
            trimmedKey.none { it.isWhitespace() || it.code > 0x7E || it.code < 0x20 }
        if (!urlLooksValid || !keyLooksValid) return@LaunchedEffect

        val sig = buildTargetSignature(presetId, trimmedUrl, trimmedKey)
        if (sig == lastSyncedSignature) return@LaunchedEffect

        val candidateConfig = AiProviderConfig(
            baseUrl = trimmedUrl,
            apiKey = trimmedKey,
            model = model,
        )
        if (!OpenAiVisionClient.isSafeAutoFetchModelsUrl(candidateConfig)) {
            delay(750L)
            if (sig != lastSyncedSignature) {
                lastSyncedSignature = sig
                modelFetchState = ModelFetchState.Error("非 HTTPS 且非本机回环地址，已跳过自动拉取；请改用 https:// 或点「刷新模型」确认")
            }
            return@LaunchedEffect
        }

        delay(750L)
        if (sig != lastSyncedSignature) {
            refreshModels(autoTriggered = true)
        }
    }

    fun selectProvider(newPreset: ProviderPreset) {
        cancelConnectionTest()
        cancelModelFetch()
        showApiKey = false
        keySaveError = null
        // Save current provider edits before switching without clearing undecryptable keys.
        persistSettings(preserveExistingKey = apiKeyDecryptFailed)
        val profile = store.loadProviderProfile(newPreset.id)
        presetId = newPreset.id
        baseUrl = profile.baseUrl
        model = profile.model
        apiKey = profile.apiKey
        apiKeyDecryptFailed = profile.apiKeyDecryptFailed
        cachedModels = profile.cachedModels
        modelsFetchedAtMs = profile.modelsFetchedAtMs
        verifiedVisionModels = profile.verifiedVisionModels
        hasUserEditedSettings = false
        showAdvanced = false
        lastSyncedSignature = if (profile.cachedModels.isNotEmpty() && profile.apiKey.isNotBlank()) {
            buildTargetSignature(newPreset.id, profile.baseUrl, profile.apiKey)
        } else {
            ""
        }
        persistSettings(preserveExistingKey = profile.apiKeyDecryptFailed)
        if (profile.apiKeyDecryptFailed) {
            Toast.makeText(
                context,
                "该服务商原有 API Key 解密失败，密文已保留未删除，可重填或重启重试",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    fun startOrBringBubbleToFront(toastMessage: String) {
        hasOverlayPermission = Settings.canDrawOverlays(context)
        if (!hasOverlayPermission) {
            Toast.makeText(context, "请先开启悬浮窗权限", Toast.LENGTH_SHORT).show()
            return
        }
        if (baseUrl.isBlank() || apiKey.isBlank() || model.isBlank()) {
            currentScreen = AppScreen.SETTINGS
            val lack = when {
                baseUrl.isBlank() -> "请先填写接口地址（Base URL）"
                apiKey.isBlank() -> "请先填写 API Key"
                else -> "请先选择或填写视觉模型"
            }
            Toast.makeText(context, lack, Toast.LENGTH_SHORT).show()
            return
        }
        persistSettings()
        val intent = Intent(context, FloatingAssistantService::class.java).apply {
            action = FloatingAssistantService.ACTION_START
        }
        ContextCompat.startForegroundService(context, intent)
        Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
    }

    val activePreset = ProviderPresets.byId(presetId)
    val effectiveModels = remember(activePreset, cachedModels, verifiedVisionModels) {
        if (cachedModels.isNotEmpty()) {
            val upgraded = ModelCatalogHelper.applyVerifiedAndUpdatedRules(
                models = cachedModels,
                verifiedVisionModelIds = verifiedVisionModels,
            )
            ModelCatalogHelper.sortModels(upgraded, activePreset.recommendedModels, verifiedVisionModels)
        } else {
            val combinedIds = (verifiedVisionModels + activePreset.recommendedModels)
                .distinctBy { it.lowercase() }
            val classified = combinedIds.map {
                ModelCatalogHelper.classifyModelId(it, activePreset.recommendedModels, verifiedVisionModels)
            }
            ModelCatalogHelper.sortModels(classified, activePreset.recommendedModels, verifiedVisionModels)
        }
    }
    val currentModelInfo = remember(model, effectiveModels, activePreset, verifiedVisionModels) {
        val trimmed = model.trim()
        if (trimmed.isBlank()) {
            null
        } else {
            effectiveModels.firstOrNull { it.id.equals(trimmed, ignoreCase = true) }
                ?: ModelCatalogHelper.classifyModelId(trimmed, activePreset.recommendedModels, verifiedVisionModels)
        }
    }

    val isAiConfigured = baseUrl.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()
    val colors = MaterialTheme.colorScheme
    val availableUpdate = updateState as? AppUpdateState.Available

    Scaffold(
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        when (currentScreen) {
            AppScreen.SETTINGS -> {
                SettingsScreenContent(
                    modifier = Modifier.padding(innerPadding),
                    appVersionName = appVersionName,
                    activePreset = activePreset,
                    baseUrl = baseUrl,
                    model = model,
                    currentModelInfo = currentModelInfo,
                    apiKey = apiKey,
                    apiKeyDecryptFailed = apiKeyDecryptFailed,
                    keySaveError = keySaveError,
                    timeoutSeconds = timeoutSeconds,
                    showApiKey = showApiKey,
                    showAdvanced = showAdvanced,
                    effectiveModels = effectiveModels,
                    hasRemoteModels = cachedModels.isNotEmpty(),
                    modelsFetchedAtMs = modelsFetchedAtMs,
                    configuredCount = configuredProviders.size,
                    modelFetchState = modelFetchState,
                    checkState = checkState,
                    updateState = updateState,
                    onBack = { currentScreen = AppScreen.HOME },
                    onOpenProviderPicker = { showProviderSheet = true },
                    onOpenKeyPortal = { url ->
                        openAllowedKeyPortalUrl(context, url)
                    },
                    onOpenModelPicker = { showModelPickerSheet = true },
                    onRefreshModels = { refreshModels(autoTriggered = false) },
                    onModelChange = {
                        hasUserEditedSettings = true
                        model = it
                        cancelConnectionTest()
                    },
                    onBaseUrlChange = {
                        hasUserEditedSettings = true
                        baseUrl = it
                        cancelConnectionTest()
                        cancelModelFetch()
                        if (it.isBlank()) lastSyncedSignature = ""
                    },
                    onApiKeyChange = {
                        hasUserEditedSettings = true
                        apiKey = it
                        keySaveError = null
                        cancelConnectionTest()
                        cancelModelFetch()
                        if (it.isBlank()) lastSyncedSignature = ""
                    },
                    onPasteApiKey = {
                        val pasted = readClipboardText(context)?.trim().orEmpty()
                        if (pasted.isBlank()) {
                            Toast.makeText(context, "剪贴板为空", Toast.LENGTH_SHORT).show()
                        } else {
                            hasUserEditedSettings = true
                            apiKey = pasted
                            keySaveError = null
                            lastSyncedSignature = ""
                            cancelConnectionTest()
                            cancelModelFetch()
                            val urlReady = baseUrl.trim().startsWith("http://", ignoreCase = true) ||
                                baseUrl.trim().startsWith("https://", ignoreCase = true)
                            val safeAutoUrl = OpenAiVisionClient.isSafeAutoFetchUrl(baseUrl.trim())
                            val keyReady = pasted.length >= 6 &&
                                pasted.none { it.isWhitespace() || it.code > 0x7E || it.code < 0x20 }
                            val msg = when {
                                !urlReady -> "已粘贴 API Key，填完接口地址后将自动拉取模型列表"
                                !safeAutoUrl -> "已粘贴 API Key，非 HTTPS 地址已跳过自动拉取"
                                !keyReady -> "已粘贴 API Key，请确认格式正确后点「刷新模型」"
                                else -> "已粘贴 API Key，正在自动拉取模型列表…"
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onClearApiKey = {
                        hasUserEditedSettings = true
                        apiKey = ""
                        apiKeyDecryptFailed = false
                        keySaveError = null
                        lastSyncedSignature = ""
                        cancelConnectionTest()
                        cancelModelFetch()
                        persistSettings(clearApiKeyExplicitly = true, preserveExistingKey = false, showErrorToast = true)
                    },
                    onToggleShowApiKey = { showApiKey = !showApiKey },
                    onToggleAdvanced = { showAdvanced = !showAdvanced },
                    onTimeoutChange = {
                        hasUserEditedSettings = true
                        timeoutSeconds = it
                        store.saveTimeoutSeconds(it)
                    },
                    onResetPresetDefaults = {
                        hasUserEditedSettings = true
                        if (activePreset.baseUrl.isNotBlank()) baseUrl = activePreset.baseUrl
                        if (activePreset.defaultModel.isNotBlank()) model = activePreset.defaultModel
                        cancelConnectionTest()
                        persistSettings(preserveExistingKey = apiKeyDecryptFailed, showErrorToast = true)
                        Toast.makeText(context, "已恢复 ${activePreset.shortName} 默认地址与模型", Toast.LENGTH_SHORT).show()
                    },
                    onClearProviderCache = {
                        cachedModels = emptyList()
                        modelsFetchedAtMs = 0L
                        lastSyncedSignature = ""
                        store.clearCachedModels(presetId)
                        modelFetchState = ModelFetchState.Idle
                        Toast.makeText(context, "已清空当前服务商的模型列表缓存", Toast.LENGTH_SHORT).show()
                    },
                    onTestConnection = {
                        cancelConnectionTest()
                        val saved = persistSettings()
                        val testSig = "${buildTargetSignature(presetId, saved.baseUrl, saved.apiKey)}|${saved.model.trim()}"
                        checkState = ConnectionCheckState.Testing
                        testJob = scope.launch {
                            val res = aiClient.testConnection(saved.toAiProviderConfig())
                            val currentSig = "${buildTargetSignature(presetId, baseUrl, apiKey)}|${model.trim()}"
                            if (currentSig != testSig) return@launch
                            checkState = res.fold(
                                onSuccess = {
                                    if (it.visionVerified) {
                                        verifiedVisionModels = store.markVisionModelVerified(presetId, saved.model)
                                    }
                                    ConnectionCheckState.Success(
                                        "视觉识图可用 · ${it.latencyMs}ms · ${it.modelEcho}",
                                    )
                                },
                                onFailure = {
                                    ConnectionCheckState.Error(it.message ?: "连接失败，请核对配置")
                                },
                            )
                        }
                    },
                    onCheckUpdate = { triggerAppUpdateCheck(manual = true) },
                    onOpenUpdateSheet = { showUpdateSheet = true },
                    onOpenReleasesWeb = {
                        val url = availableUpdate?.release?.htmlUrl
                            ?.ifBlank { AppUpdateChecker.RELEASES_PAGE_URL }
                            ?: AppUpdateChecker.RELEASES_PAGE_URL
                        openExternalHttpsUrl(context, url)
                    },
                )
            }

            AppScreen.ARCHIVE -> {
                ArchiveScreenContent(
                    modifier = Modifier.padding(innerPadding),
                    records = archiveRecords,
                    selectedRecord = selectedArchiveRecord,
                    totalBytes = archiveTotalBytes,
                    autoSaveArchive = autoSaveArchive,
                    loadFrameBytes = { recId, fileName ->
                        archiveStore.readFrameBytes(recId, fileName)
                    },
                    onToggleAutoSave = { enabled ->
                        autoSaveArchive = enabled
                        store.saveAutoSaveArchive(enabled)
                    },
                    onSelectRecord = { rec ->
                        selectedArchiveRecord = rec
                    },
                    onDeleteRecord = { recId ->
                        scope.launch {
                            val deleted = withContext(Dispatchers.IO) { archiveStore.deleteRecord(recId) }
                            reloadArchives()
                            if (deleted) {
                                if (selectedArchiveRecord?.id == recId) {
                                    selectedArchiveRecord = null
                                }
                                Toast.makeText(context, "已删除该条记录", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, "删除失败，请重试", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onDeleteRecords = { ids ->
                        scope.launch {
                            val deleted = withContext(Dispatchers.IO) { archiveStore.deleteRecords(ids) }
                            reloadArchives()
                            val msg = if (deleted > 0) "已删除 $deleted 条记录" else "未删除任何记录"
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onClearAll = {
                        scope.launch {
                            val cleared = withContext(Dispatchers.IO) { archiveStore.clearAll() }
                            if (cleared) {
                                selectedArchiveRecord = null
                                reloadArchives()
                                Toast.makeText(context, "已清空全部留档记录", Toast.LENGTH_SHORT).show()
                            } else {
                                reloadArchives()
                                Toast.makeText(context, "清空失败，请重试", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onCopyText = { label, content, isSensitive ->
                        copyTextToClipboard(context, label, content, isSensitive = isSensitive)
                        Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
                    },
                    onBack = {
                        if (selectedArchiveRecord != null) {
                            selectedArchiveRecord = null
                        } else {
                            currentScreen = AppScreen.HOME
                        }
                    },
                )
            }

            AppScreen.IMPORT_ANALYZE -> {
                ImportAnalyzeScreenContent(
                    modifier = Modifier.padding(innerPadding),
                    phase = importPhase,
                    frames = importFrames,
                    sourceImageCount = importSourceImageCount,
                    longScreenshotCount = importLongScreenshotCount,
                    droppedTopSlicesCount = importDroppedTopCount,
                    skippedCount = importSkippedCount,
                    cropSensitiveBars = cropSensitiveBars,
                    relationId = relationId,
                    goalId = goalId,
                    selectedReplyStyleIds = selectedReplyStyleIds,
                    repliesPerStyle = repliesPerStyle,
                    personaHint = personaHint,
                    extraInstruction = importExtraInstruction,
                    lastArchiveRecordId = importLastArchiveId,
                    onBack = {
                        clearImportState()
                        currentScreen = AppScreen.HOME
                    },
                    onPickImages = { launchScreenshotPicker() },
                    onRemoveFrame = { removeIdx ->
                        if (removeIdx in importFrames.indices) {
                            importFrames = importFrames
                                .filterIndexed { idx, _ -> idx != removeIdx }
                                .mapIndexed { idx, frame -> frame.copy(index = idx + 1) }
                            importSession = null
                        }
                    },
                    onToggleCropSensitiveBars = { enabled ->
                        cropSensitiveBars = enabled
                        store.saveCropSensitiveBars(enabled)
                        if (importSourceUris.isNotEmpty()) {
                            startImportFromUris(importSourceUris, cropEnabled = enabled)
                        } else if (enabled && importFrames.isNotEmpty()) {
                            importFrames = importFrames.map { frame ->
                                cropBase64JpegFrame(frame, imageDetailMode.jpegQuality)
                            }
                            importSession = null
                        }
                    },
                    onRelationChange = { chosen ->
                        relationId = chosen
                        store.saveRelationId(chosen)
                    },
                    onGoalChange = { chosen ->
                        goalId = chosen
                        store.saveGoalId(chosen)
                    },
                    onOpenReplyStyleSheet = { showReplyStyleSheet = true },
                    onOpenPersonaSheet = { showPersonaSheet = true },
                    onExtraInstructionChange = { importExtraInstruction = it },
                    onStartAnalyze = {
                        runImportAnalysis(
                            extraInstruction = importExtraInstruction.trim(),
                            forceFresh = true,
                        )
                    },
                    onCancelAnalyze = {
                        importAnalyzeJob?.cancel()
                        importAnalyzeJob = null
                        importPhase = ImportAnalyzePhase.PreSend
                    },
                    onQuickRefine = { label, prompt ->
                        runImportAnalysis(
                            extraInstruction = prompt,
                            loadingLabel = label,
                            fromSettingsEdit = false,
                        )
                    },
                    onCustomRefine = { instruction ->
                        runImportAnalysis(
                            extraInstruction = instruction,
                            loadingLabel = "",
                            fromSettingsEdit = false,
                        )
                    },
                    onEditSettingsFromResult = {
                        importPhase = ImportAnalyzePhase.PreSend
                    },
                    onOpenArchive = { targetId ->
                        scope.launch {
                            val loaded = withContext(Dispatchers.IO) { archiveStore.loadRecord(targetId) }
                            reloadArchives()
                            selectedArchiveRecord = loaded
                            currentScreen = AppScreen.ARCHIVE
                        }
                    },
                    onOpenSettings = {
                        currentScreen = AppScreen.SETTINGS
                    },
                    onCopyText = { label, content, isSensitive ->
                        copyTextToClipboard(context, label, content, isSensitive = isSensitive)
                        Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
                    },
                )
            }

            AppScreen.HOME -> {
                val dark = isSystemInDarkTheme()
                val activeGreen = if (dark) Color(0xFF34D399) else Color(0xFF18A974)
                val warnAmber = if (dark) Color(0xFFFBBF24) else Color(0xFFD97706)

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // 1. Minimal Top Bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "屏语",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = colors.onBackground,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TopActionIconButton(
                                icon = Icons.Rounded.Info,
                                contentDescription = "使用说明",
                                onClick = { showHelpSheet = true },
                            )
                            val badgeColor = when {
                                !isAiConfigured -> warnAmber
                                availableUpdate != null -> colors.primary
                                else -> null
                            }
                            TopActionIconButton(
                                icon = Icons.Rounded.Settings,
                                contentDescription = "AI 与应用设置",
                                badgeColor = badgeColor,
                                onClick = { currentScreen = AppScreen.SETTINGS },
                            )
                        }
                    }

                    // 2. Conditional Alert / Update Banners (zero footprint when healthy)
                    if (!isAiConfigured) {
                        val bannerText = if (apiKeyDecryptFailed) {
                            "API Key 读取异常，原有密文已保留未删除"
                        } else {
                            "尚未配置 AI 模型，配一次即可长期使用"
                        }
                        CompactBannerRow(
                            text = bannerText,
                            actionLabel = if (apiKeyDecryptFailed) "去检查 →" else "去配置 →",
                            tint = warnAmber,
                            onClick = { currentScreen = AppScreen.SETTINGS },
                        )
                    }
                    if (availableUpdate != null) {
                        CompactBannerRow(
                            text = "发现新版本 v${availableUpdate.release.versionName}",
                            actionLabel = "去更新 →",
                            tint = colors.primary,
                            onClick = { showUpdateSheet = true },
                        )
                    }
                    if (!hasOverlayPermission) {
                        PermissionAlertRow(
                            text = "尚未开启悬浮窗权限，开启后可在聊天界面悬浮使用",
                            actionLabel = "去开启",
                            onClick = {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}"),
                                )
                                context.startActivity(intent)
                            },
                        )
                    }
                    if (hasAccessibilityEnabled) {
                        PermissionAlertRow(
                            text = "系统无障碍已开启（银行/支付转账可能风控），建议用手动滑屏或长截图分享并关闭",
                            actionLabel = "去关闭",
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                }.onFailure {
                                    Toast.makeText(context, "无法打开无障碍设置", Toast.LENGTH_SHORT).show()
                                }
                            },
                        )
                    } else if (captureMode == CaptureMode.AUTO_SCROLL) {
                        PermissionAlertRow(
                            text = "当前为自动长截图模式，需开启无障碍（可能触发转账风控）",
                            actionLabel = "去开启",
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                }.onFailure {
                                    Toast.makeText(context, "无法打开无障碍设置", Toast.LENGTH_SHORT).show()
                                }
                            },
                        )
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
                        PermissionAlertRow(
                            text = "建议允许通知栏提醒，防止后台悬浮服务被系统回收",
                            actionLabel = "授权",
                            onClick = { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                        )
                    }

                    // 3. Compact Floating Ball Single-Toggle Card
                    FlatCard(
                        borderColor = if (isFloatingRunning) activeGreen.copy(alpha = 0.55f) else colors.outline,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .background(
                                                    if (isFloatingRunning) activeGreen else colors.onSurfaceVariant.copy(alpha = 0.4f),
                                                    CircleShape,
                                                ),
                                        )
                                        Text(
                                            text = if (isFloatingRunning) "悬浮球运行中" else "悬浮球已关闭",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.onSurface,
                                        )
                                    }
                                    Text(
                                        text = if (isFloatingRunning) {
                                            "切到聊天界面轻点「屏语」即可"
                                        } else {
                                            "平时关闭防风控，用时从状态栏下拉秒开"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }

                                Spacer(modifier = Modifier.width(8.dp))

                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (isFloatingRunning) {
                                        Surface(
                                            modifier = Modifier
                                                .height(36.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable { startOrBringBubbleToFront("已重新置顶悬浮球") },
                                            color = colors.surfaceVariant,
                                            shape = RoundedCornerShape(10.dp),
                                        ) {
                                            Box(
                                                modifier = Modifier.padding(horizontal = 11.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    text = "置顶",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    color = colors.onSurfaceVariant,
                                                )
                                            }
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                context.stopService(Intent(context, FloatingAssistantService::class.java))
                                                Toast.makeText(context, "已关闭悬浮球", Toast.LENGTH_SHORT).show()
                                            },
                                            shape = RoundedCornerShape(10.dp),
                                            border = BorderStroke(1.dp, activeGreen.copy(alpha = 0.55f)),
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                                            modifier = Modifier.height(36.dp),
                                        ) {
                                            Text(
                                                text = "关闭",
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.SemiBold,
                                                color = activeGreen,
                                            )
                                        }
                                    } else {
                                        Button(
                                            onClick = {
                                                startOrBringBubbleToFront("悬浮球已开启，切到聊天界面轻点「屏语」即可")
                                            },
                                            shape = RoundedCornerShape(10.dp),
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                                            modifier = Modifier.height(36.dp),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.PlayArrow,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Spacer(modifier = Modifier.width(3.dp))
                                            Text(
                                                text = "开启",
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                        }
                                    }
                                }
                            }
                            HorizontalDivider(color = colors.outline.copy(alpha = 0.5f))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { requestAddQuickSettingsTile() }
                                    .padding(vertical = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "下拉状态栏快捷开关（免进 App 秒开/秒关）",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        "一键添加 →"
                                    } else {
                                        "添加指引 →"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.primary,
                                )
                            }
                        }
                    }

                    // 3b. Zero-Overlay Screenshot / Long Screenshot Import Entry
                    FlatCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { launchScreenshotPicker() },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Share,
                                        contentDescription = null,
                                        tint = colors.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = "导入截图 / 长截图分析",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onSurface,
                                    )
                                }
                                Text(
                                    text = "免悬浮窗·免无障碍，微信截长图后可直接「分享 → 屏语」",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = { launchScreenshotPicker() },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                modifier = Modifier.height(34.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Add,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(modifier = Modifier.width(2.dp))
                                Text(
                                    text = "选图",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }

                    // 4. Orthogonal Reply Settings Card: Relation × Goal Dropdowns + Tone + Persona
                    FlatCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CompactDropdownField(
                                    modifier = Modifier.weight(1f),
                                    caption = "对方关系",
                                    selectedId = relationId,
                                    defaultId = ChatPresets.defaultRelationId,
                                    options = ChatPresets.relationOptions.map { it.id to it.label },
                                    onSelect = { chosen ->
                                        relationId = chosen
                                        store.saveRelationId(chosen)
                                    },
                                )
                                CompactDropdownField(
                                    modifier = Modifier.weight(1f),
                                    caption = "沟通目的",
                                    selectedId = goalId,
                                    defaultId = ChatPresets.defaultGoalId,
                                    options = ChatPresets.goalOptions.map { it.id to it.label },
                                    onSelect = { chosen ->
                                        goalId = chosen
                                        store.saveGoalId(chosen)
                                    },
                                )
                            }
                            HorizontalDivider(color = colors.outline.copy(alpha = 0.55f))
                            PreferenceSummaryRow(
                                title = "表达语气",
                                badgeText = if (selectedReplyStyleIds.isNotEmpty()) {
                                    "${selectedReplyStyleIds.size} 种 × $repliesPerStyle"
                                } else {
                                    "× $repliesPerStyle"
                                },
                                summary = ChatPresets.formatSelectedStyleSummary(selectedReplyStyleIds),
                                onClick = { showReplyStyleSheet = true },
                            )
                            HorizontalDivider(color = colors.outline.copy(alpha = 0.55f))
                            PreferenceSummaryRow(
                                title = "我的身份与偏好",
                                badgeText = null,
                                summary = personaHint.ifBlank { "未设置，点击补充自身身份或说话习惯" },
                                isPlaceholder = personaHint.isBlank(),
                                onClick = { showPersonaSheet = true },
                            )
                        }
                    }

                    // 6. Compact Capture Quick-Toggle Card (Single-tap buttons + detail sheet)
                    FlatCard(contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "采屏设置",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                Surface(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { showCapturePrefsSheet = true },
                                    color = colors.primaryContainer,
                                    shape = RoundedCornerShape(8.dp),
                                ) {
                                    Text(
                                        text = "最多 $maxFrames 屏 ▾",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                    )
                                }
                            }

                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                val isAuto = captureMode == CaptureMode.AUTO_SCROLL
                                QuickTogglePill(
                                    label = if (isAuto) "自动长截图 ⇄" else "手动滑动 ⇄",
                                    highlighted = isAuto,
                                    onClick = {
                                        val next = if (isAuto) CaptureMode.MANUAL else CaptureMode.AUTO_SCROLL
                                        captureMode = next
                                        store.saveCaptureMode(next)
                                    },
                                )

                                if (isAuto) {
                                    val isDown = autoScrollDirection == ScrollDirection.DOWN
                                    QuickTogglePill(
                                        label = if (isDown) "下翻最新 ⇄" else "上翻历史 ⇄",
                                        highlighted = !isDown,
                                        onClick = {
                                            val next = if (isDown) ScrollDirection.UP else ScrollDirection.DOWN
                                            autoScrollDirection = next
                                            store.saveAutoScrollDirection(next)
                                        },
                                    )
                                }

                                val isHigh = imageDetailMode == ImageDetailMode.HIGH
                                QuickTogglePill(
                                    label = if (isHigh) "高清精读 ⇄" else "标准省流 ⇄",
                                    highlighted = isHigh,
                                    onClick = {
                                        val next = if (isHigh) ImageDetailMode.STANDARD else ImageDetailMode.HIGH
                                        imageDetailMode = next
                                        store.saveCapturePrefs(maxFrames, next)
                                    },
                                )
                            }
                        }
                    }

                    // 7. Compact AI Engine Entry Row (opens Settings sub-page)
                    FlatCard(
                        borderColor = if (isAiConfigured) colors.outline else warnAmber.copy(alpha = 0.5f),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { currentScreen = AppScreen.SETTINGS },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = "AI 引擎",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                Text(
                                    text = if (isAiConfigured) {
                                        "${activePreset.shortName} · $model"
                                    } else {
                                        "未完成配置 · 点击填写 API Key"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isAiConfigured) colors.onSurfaceVariant else warnAmber,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (isAiConfigured) "设置" else "去配置",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (isAiConfigured) colors.onSurfaceVariant else colors.primary,
                                    fontWeight = FontWeight.Medium,
                                )
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = "打开 AI 与应用设置",
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }

                    // 8. Compact Analysis Archive Entry Row
                    FlatCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    selectedArchiveRecord = null
                                    currentScreen = AppScreen.ARCHIVE
                                },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = "分析记录",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                Text(
                                    text = if (archiveRecords.isEmpty()) {
                                        "自动留档发给 AI 的截图与返回结果"
                                    } else {
                                        val sizeTxt = formatFileSize(archiveTotalBytes).ifBlank { "0 KB" }
                                        "共 ${archiveRecords.size} 条 · $sizeTxt · 点击查看截图与 AI 返回"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "管理",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.onSurfaceVariant,
                                    fontWeight = FontWeight.Medium,
                                )
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = "查看分析记录",
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showReplyStyleSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showReplyStyleSheet = false },
            sheetState = sheetState,
            containerColor = colors.surface,
        ) {
            ReplyStyleSheetContent(
                selectedReplyStyleIds = selectedReplyStyleIds,
                repliesPerStyle = repliesPerStyle,
                onRepliesPerStyleChange = { count ->
                    repliesPerStyle = count
                    store.saveRepliesPerStyle(count)
                },
                onToggleReplyStyle = { styleId ->
                    val current = selectedReplyStyleIds
                    val next = if (styleId in current) {
                        current.filterNot { it == styleId }
                    } else {
                        current + styleId
                    }
                    selectedReplyStyleIds = next
                    store.saveReplyStyleIds(next)
                },
                onClearReplyStyles = {
                    selectedReplyStyleIds = emptyList()
                    store.saveReplyStyleIds(emptyList())
                },
                onResetReplyStyles = {
                    selectedReplyStyleIds = ChatPresets.defaultReplyStyleIds
                    store.saveReplyStyleIds(ChatPresets.defaultReplyStyleIds)
                },
                onDone = { showReplyStyleSheet = false },
            )
        }
    }

    if (showPersonaSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showPersonaSheet = false },
            sheetState = sheetState,
            containerColor = colors.surface,
        ) {
            PersonaSheetContent(
                personaHint = personaHint,
                onPersonaChange = {
                    personaHint = it
                    store.savePersonaHint(it)
                },
                onDone = { showPersonaSheet = false },
            )
        }
    }

    if (showCapturePrefsSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showCapturePrefsSheet = false },
            sheetState = sheetState,
            containerColor = colors.surface,
        ) {
            CapturePrefsSheetContent(
                captureMode = captureMode,
                autoScrollDirection = autoScrollDirection,
                imageDetailMode = imageDetailMode,
                maxFrames = maxFrames,
                cropSensitiveBars = cropSensitiveBars,
                onCaptureModeChange = {
                    captureMode = it
                    store.saveCaptureMode(it)
                },
                onAutoScrollDirectionChange = {
                    autoScrollDirection = it
                    store.saveAutoScrollDirection(it)
                },
                onDetailModeChange = {
                    imageDetailMode = it
                    store.saveCapturePrefs(maxFrames, it)
                },
                onMaxFramesChange = { maxFrames = it },
                onMaxFramesFinished = { store.saveCapturePrefs(maxFrames, imageDetailMode) },
                onCropSensitiveBarsChange = { enabled ->
                    cropSensitiveBars = enabled
                    store.saveCropSensitiveBars(enabled)
                },
                onDone = { showCapturePrefsSheet = false },
            )
        }
    }

    if (showHelpSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showHelpSheet = false },
            sheetState = sheetState,
            containerColor = colors.surface,
        ) {
            HelpGuideSheetContent(
                accessibilityEnabled = hasAccessibilityEnabled,
                onOpenAccessibilitySettings = {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }.onFailure {
                        Toast.makeText(context, "无法打开无障碍设置", Toast.LENGTH_SHORT).show()
                    }
                },
                onOpenAppDetails = {
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    )
                    runCatching {
                        context.startActivity(intent)
                    }.onFailure {
                        Toast.makeText(context, "无法打开应用信息", Toast.LENGTH_SHORT).show()
                    }
                },
                onOpenBatterySettings = {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }.onFailure {
                        Toast.makeText(
                            context,
                            "无法打开电池设置，请在系统设置中手动调整",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
        }
    }

    // Provider Picker Bottom Sheet
    if (showProviderSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showProviderSheet = false },
            sheetState = sheetState,
            containerColor = colors.surface,
        ) {
            ProviderPickerSheetContent(
                activePresetId = presetId,
                configuredIds = configuredProviders,
                onSelect = { chosen ->
                    selectProvider(chosen)
                    showProviderSheet = false
                },
            )
        }
    }

    // Searchable Model Picker Bottom Sheet
    if (showModelPickerSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showModelPickerSheet = false },
            sheetState = sheetState,
            containerColor = colors.surface,
        ) {
            ModelPickerSheetContent(
                providerName = activePreset.shortName,
                selectedModel = model,
                models = effectiveModels,
                hasRemoteModels = cachedModels.isNotEmpty(),
                fetchState = modelFetchState,
                onRefresh = { refreshModels(autoTriggered = false) },
                onSelectModel = { chosenId ->
                    model = chosenId
                    cancelConnectionTest()
                    persistSettings()
                    showModelPickerSheet = false
                },
            )
        }
    }

    // In-App Release Update Bottom Sheet (dismissible while downloading; download continues in background)
    val releaseToShow = availableUpdate?.release
    if (showUpdateSheet && releaseToShow != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showUpdateSheet = false },
            sheetState = sheetState,
            containerColor = colors.surface,
        ) {
            UpdateReleaseSheetContent(
                currentVersion = appVersionName,
                release = releaseToShow,
                downloadState = downloadState,
                onStartDownload = { startApkDownload(releaseToShow) },
                onCancelDownload = {
                    activeDownloadToken += 1L
                    downloadJob?.cancel()
                    downloadJob = null
                    downloadState = ApkDownloadState.Idle
                },
                onInstallFile = { file, expectedSha -> launchApkInstall(file, expectedSha) },
                onOpenInstallPermission = {
                    runCatching { ApkUpdateInstaller.openInstallPermissionSettings(context) }
                        .onFailure { Toast.makeText(context, "无法打开安装权限设置", Toast.LENGTH_SHORT).show() }
                },
                onOpenBrowser = {
                    val targetUrl = releaseToShow.htmlUrl.ifBlank { AppUpdateChecker.RELEASES_PAGE_URL }
                    openExternalHttpsUrl(context, targetUrl)
                },
            )
        }
    }
}

@Composable
private fun TopActionIconButton(
    icon: ImageVector,
    contentDescription: String,
    badgeColor: Color? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box {
        Surface(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onClick),
            color = colors.surfaceVariant,
            shape = RoundedCornerShape(10.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
        if (badgeColor != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = (-3).dp, y = 3.dp)
                    .size(7.dp)
                    .background(badgeColor, CircleShape),
            )
        }
    }
}

@Composable
private fun CompactBannerRow(
    text: String,
    actionLabel: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        color = tint.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.4f)),
        shape = RoundedCornerShape(12.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = tint,
            )
        }
    }
}

@Composable
internal fun CompactDropdownField(
    caption: String,
    selectedId: String,
    defaultId: String,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == selectedId }?.second
        ?: options.firstOrNull()?.second.orEmpty()
    val highlighted = selectedId != defaultId

    Box(modifier = modifier) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable { expanded = true },
            color = if (highlighted) colors.primaryContainer.copy(alpha = 0.55f) else colors.surfaceVariant.copy(alpha = 0.6f),
            border = BorderStroke(
                width = 1.dp,
                color = if (highlighted) colors.primary.copy(alpha = 0.6f) else colors.outline,
            ),
            shape = RoundedCornerShape(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        text = caption,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                    Text(
                        text = selectedLabel,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = if (highlighted) colors.onPrimaryContainer else colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "选择$caption",
                    tint = if (highlighted) colors.primary else colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = colors.surface,
        ) {
            for ((optId, optLabel) in options) {
                val isSelected = optId == selectedId
                DropdownMenuItem(
                    text = {
                        Text(
                            text = optLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isSelected) colors.primary else colors.onSurface,
                        )
                    },
                    trailingIcon = if (isSelected) {
                        {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = colors.primary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    } else {
                        null
                    },
                    onClick = {
                        onSelect(optId)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun PreferenceSummaryRow(
    title: String,
    badgeText: String?,
    summary: String,
    isPlaceholder: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                if (badgeText != null) {
                    Surface(
                        color = colors.primaryContainer,
                        shape = RoundedCornerShape(6.dp),
                    ) {
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
            }
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = if (isPlaceholder) colors.onSurfaceVariant.copy(alpha = 0.75f) else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = "编辑$title",
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
internal fun QuickTogglePill(
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        color = if (highlighted) colors.primaryContainer else colors.surfaceVariant.copy(alpha = 0.75f),
        border = BorderStroke(
            width = 1.dp,
            color = if (highlighted) colors.primary.copy(alpha = 0.55f) else colors.outline,
        ),
        shape = RoundedCornerShape(10.dp),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 11.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
                color = if (highlighted) colors.onPrimaryContainer else colors.onSurface,
            )
        }
    }
}

@Composable
private fun PermissionAlertRow(
    text: String,
    actionLabel: String,
    onClick: () -> Unit,
) {
    Surface(
        color = Color(0xFFD97706).copy(alpha = 0.12f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = null,
                    tint = Color(0xFFD97706),
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            TextButton(
                onClick = onClick,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFD97706)),
            ) {
                Text(actionLabel, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

private fun readClipboardText(context: Context): String? {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val clip = clipboard.primaryClip ?: return null
    if (clip.itemCount <= 0) return null
    return clip.getItemAt(0)?.coerceToText(context)?.toString()
}

private fun copyTextToClipboard(
    context: Context,
    label: String,
    text: String,
    isSensitive: Boolean = false,
) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText(label, text)
    if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    clipboard.setPrimaryClip(clip)
}

private fun openExternalHttpsUrl(context: Context, rawUrl: String) {
    val trimmed = rawUrl.trim()
    if (!AppUpdateChecker.isAllowedReleaseBrowserUrl(trimmed)) {
        Toast.makeText(context, "链接未通过安全校验，已阻止打开", Toast.LENGTH_SHORT).show()
        return
    }
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)))
    }.onFailure {
        Toast.makeText(context, "无法打开浏览器", Toast.LENGTH_SHORT).show()
    }
}

private fun openAllowedKeyPortalUrl(context: Context, rawUrl: String) {
    val trimmed = rawUrl.trim()
    val isBuiltInHttpsPortal = trimmed.startsWith("https://", ignoreCase = true) &&
        ProviderPresets.all.any { it.keyPortalUrl == trimmed }
    if (!isBuiltInHttpsPortal) {
        Toast.makeText(context, "链接未通过安全校验，已阻止打开", Toast.LENGTH_SHORT).show()
        return
    }
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)))
    }.onFailure {
        Toast.makeText(context, "无法打开浏览器，请手动访问官网控制台", Toast.LENGTH_SHORT).show()
    }
}

private fun splitPersonaParts(current: String): MutableList<String> =
    current.split("；", ";", "\n")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toMutableList()

internal fun hasPersonaSnippet(current: String, snippet: String): Boolean =
    splitPersonaParts(current).any { it == snippet }

internal fun togglePersonaSnippet(current: String, snippet: String): String {
    val parts = splitPersonaParts(current)
    val existingIndex = parts.indexOfFirst { it == snippet }
    if (existingIndex >= 0) {
        parts.removeAt(existingIndex)
    } else {
        parts.add(snippet)
    }
    return parts.joinToString("；")
}

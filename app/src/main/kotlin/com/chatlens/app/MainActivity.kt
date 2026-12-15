package com.chatlens.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chatlens.app.accessibility.ChatLensAccessibilityService
import com.chatlens.app.overlay.FloatingAssistantService
import com.chatlens.app.storage.AppSettings
import com.chatlens.app.storage.SettingsStore
import com.chatlens.app.update.ApkInstallLaunchResult
import com.chatlens.app.update.ApkUpdateInstaller
import com.chatlens.core.ai.AiProviderConfig
import com.chatlens.core.ai.ChatPresets
import com.chatlens.core.ai.ImageDetailMode
import com.chatlens.core.ai.ModelCatalogHelper
import com.chatlens.core.ai.OpenAiVisionClient
import com.chatlens.core.ai.ProviderPreset
import com.chatlens.core.ai.ProviderPresets
import com.chatlens.core.ai.RemoteModelInfo
import com.chatlens.core.ai.VisionSupport
import com.chatlens.core.capture.CaptureMode
import com.chatlens.core.capture.ScrollDirection
import com.chatlens.core.update.AppReleaseInfo
import com.chatlens.core.update.AppUpdateChecker
import com.chatlens.core.update.DownloadProgress
import com.chatlens.core.update.UpdateCheckOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

private enum class HomeTab(val label: String) {
    MODEL("模型配置"),
    CAPTURE("采屏与人设"),
}

private enum class ModelFilterMode(val label: String) {
    VISION("推荐视觉"),
    CHAT("全部对话"),
    ALL("全部模型"),
}

private sealed interface ConnectionCheckState {
    data object Idle : ConnectionCheckState
    data object Testing : ConnectionCheckState
    data class Success(val message: String) : ConnectionCheckState
    data class Error(val message: String) : ConnectionCheckState
}

private sealed interface ModelFetchState {
    data object Idle : ModelFetchState
    data object Loading : ModelFetchState
    data class Success(val totalCount: Int, val visionCount: Int, val latencyMs: Long) : ModelFetchState
    data class Error(val message: String) : ModelFetchState
}

private sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(val versionName: String) : AppUpdateState
    data class Available(val release: AppReleaseInfo) : AppUpdateState
    data class Error(val message: String) : AppUpdateState
}

private sealed interface ApkDownloadState {
    data object Idle : ApkDownloadState
    data class Downloading(val progress: DownloadProgress) : ApkDownloadState
    data class ReadyToInstall(val apkFile: File) : ApkDownloadState
    data class NeedsPermission(val apkFile: File) : ApkDownloadState
    data class Error(val message: String) : ApkDownloadState
}

private val TIMEOUT_OPTIONS = listOf(45L, 90L, 120L, 180L)
private const val AUTO_UPDATE_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
                ChatLensHomeScreen(store = store)
            }
        }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatLensHomeScreen(store: SettingsStore) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val aiClient = remember { OpenAiVisionClient() }
    val updateChecker = remember { AppUpdateChecker() }
    val appVersionName = remember { ApkUpdateInstaller.resolveAppVersionName(context) }
    val initial = remember { store.load() }
    val initialProfile = remember { store.loadProviderProfile(initial.presetId, allowLegacyFallback = true) }
    val isFloatingRunning by FloatingAssistantService.isRunning.collectAsStateWithLifecycle()

    var activeTab by remember { mutableStateOf(HomeTab.MODEL) }
    var presetId by remember { mutableStateOf(initial.presetId) }
    var baseUrl by remember { mutableStateOf(initial.baseUrl) }
    var apiKey by remember { mutableStateOf(initial.apiKey) }
    var model by remember { mutableStateOf(initial.model) }
    var personaHint by remember { mutableStateOf(initial.personaHint) }
    var selectedReplyStyleIds by remember { mutableStateOf(initial.selectedReplyStyleIds) }
    var maxFrames by remember { mutableIntStateOf(initial.maxFrames) }
    var imageDetailMode by remember { mutableStateOf(initial.imageDetailMode) }
    var captureMode by remember { mutableStateOf(initial.captureMode) }
    var autoScrollDirection by remember { mutableStateOf(initial.autoScrollDirection) }
    var timeoutSeconds by remember { mutableLongStateOf(initial.timeoutSeconds) }

    var cachedModels by remember { mutableStateOf(initialProfile.cachedModels) }
    var modelsFetchedAtMs by remember { mutableLongStateOf(initialProfile.modelsFetchedAtMs) }
    var verifiedVisionModels by remember { mutableStateOf(initialProfile.verifiedVisionModels) }

    var showApiKey by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    var showProviderSheet by remember { mutableStateOf(false) }
    var showModelPickerSheet by remember { mutableStateOf(false) }
    var showUpdateSheet by remember { mutableStateOf(false) }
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
        model = model,
        personaHint = personaHint,
        selectedReplyStyleIds = selectedReplyStyleIds,
        maxFrames = maxFrames,
        imageDetailMode = imageDetailMode,
        captureMode = captureMode,
        autoScrollDirection = autoScrollDirection,
        timeoutSeconds = timeoutSeconds,
    )

    fun persistSettings(): AppSettings {
        val current = currentSettings()
        store.save(current)
        configuredProviders = store.configuredProviderIds()
        return current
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

    fun launchApkInstall(apkFile: File) {
        when (val launchRes = ApkUpdateInstaller.launchInstaller(context, apkFile)) {
            ApkInstallLaunchResult.Launched -> {
                downloadState = ApkDownloadState.ReadyToInstall(apkFile)
            }
            ApkInstallLaunchResult.NeedsInstallPermission -> {
                val alreadyPrompted = downloadState is ApkDownloadState.NeedsPermission
                downloadState = ApkDownloadState.NeedsPermission(apkFile)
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
                    launchApkInstall(apkFile)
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
                    hasOverlayPermission = Settings.canDrawOverlays(context)
                    hasAccessibilityEnabled = ChatLensAccessibilityService.isEnabledInSettings(context)
                    verifiedVisionModels = store.loadVerifiedVisionModels(presetId)
                    val curDownload = downloadState
                    if (curDownload is ApkDownloadState.NeedsPermission &&
                        ApkUpdateInstaller.canRequestPackageInstalls(context)
                    ) {
                        downloadState = ApkDownloadState.ReadyToInstall(curDownload.apkFile)
                    }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    persistSettings()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Auto-save model settings after a short debounce so users never lose typed keys or selections.
    LaunchedEffect(presetId, baseUrl, apiKey, model, timeoutSeconds) {
        delay(350L)
        persistSettings()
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

    // Automatically fetch remote model list shortly after the user pastes/enters a valid API Key + Base URL.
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

        delay(750L)
        if (sig != lastSyncedSignature) {
            refreshModels(autoTriggered = true)
        }
    }

    fun selectProvider(newPreset: ProviderPreset) {
        cancelConnectionTest()
        cancelModelFetch()
        // Save current provider edits before switching so user never loses typed keys.
        persistSettings()
        val profile = store.loadProviderProfile(newPreset.id)
        presetId = newPreset.id
        baseUrl = profile.baseUrl
        model = profile.model
        apiKey = profile.apiKey
        cachedModels = profile.cachedModels
        modelsFetchedAtMs = profile.modelsFetchedAtMs
        verifiedVisionModels = profile.verifiedVisionModels
        showAdvanced = false
        lastSyncedSignature = if (profile.cachedModels.isNotEmpty() && profile.apiKey.isNotBlank()) {
            buildTargetSignature(newPreset.id, profile.baseUrl, profile.apiKey)
        } else {
            ""
        }
        persistSettings()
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

    val missingConfigReason = when {
        baseUrl.isBlank() -> "未填接口地址"
        apiKey.isBlank() -> "待填 Key"
        model.isBlank() -> "待选模型"
        !hasOverlayPermission -> "缺悬浮窗权限"
        else -> null
    }
    val isReady = missingConfigReason == null
    val colors = MaterialTheme.colorScheme

    Scaffold(
        containerColor = colors.background,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1. Top Brand Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "屏语",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = colors.onBackground,
                    )
                    Surface(
                        color = colors.primaryContainer,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                if (updateState is AppUpdateState.Available) {
                                    showUpdateSheet = true
                                } else {
                                    triggerAppUpdateCheck(manual = true)
                                }
                            },
                    ) {
                        Text(
                            text = "v$appVersionName",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onPrimaryContainer,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }

                StatusBadge(
                    ready = isReady,
                    label = missingConfigReason ?: if (isFloatingRunning) "悬浮球运行中" else "配置就绪",
                )
            }

            // Optional New Version Update Banner
            val availableUpdate = updateState as? AppUpdateState.Available
            if (availableUpdate != null) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { showUpdateSheet = true },
                    color = colors.primaryContainer.copy(alpha = 0.75f),
                    border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.55f)),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "发现新版本 v${availableUpdate.release.versionName}",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onPrimaryContainer,
                            )
                            Text(
                                text = "当前 v$appVersionName · 支持应用内下载并平滑覆盖升级",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "去更新 →",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = colors.primary,
                        )
                    }
                }
            }

            // 2. Hero Launch Card
            FlatCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val modeText = if (captureMode == CaptureMode.AUTO_SCROLL) {
                        if (autoScrollDirection == ScrollDirection.DOWN) "自动长截图·下翻" else "自动长截图·上翻"
                    } else {
                        "手动滑动"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${activePreset.shortName} · ${model.ifBlank { "未设模型" }} · $modeText · 最多 $maxFrames 屏",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (isFloatingRunning) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Surface(
                                color = Color(0xFF18A974).copy(alpha = 0.14f),
                                shape = RoundedCornerShape(6.dp),
                            ) {
                                Text(
                                    text = "运行中",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF18A974),
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }

                    if (!hasOverlayPermission) {
                        PermissionAlertRow(
                            text = "尚未开启悬浮窗权限，开启后可在微信等界面悬浮使用",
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

                    AccessibilityAutoCaptureCard(
                        enabled = hasAccessibilityEnabled,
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

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
                        PermissionAlertRow(
                            text = "建议允许通知栏提醒，防止后台悬浮服务被系统回收",
                            actionLabel = "授权",
                            onClick = { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(12.dp),
                            onClick = {
                                hasOverlayPermission = Settings.canDrawOverlays(context)
                                if (!hasOverlayPermission) {
                                    Toast.makeText(context, "请先开启悬浮窗权限", Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                if (baseUrl.isBlank() || apiKey.isBlank() || model.isBlank()) {
                                    activeTab = HomeTab.MODEL
                                    val lack = when {
                                        baseUrl.isBlank() -> "请先填写接口地址（Base URL）"
                                        apiKey.isBlank() -> "请先填写 API Key"
                                        else -> "请先选择或填写视觉模型"
                                    }
                                    Toast.makeText(context, lack, Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                persistSettings()
                                val intent = Intent(context, FloatingAssistantService::class.java).apply {
                                    action = FloatingAssistantService.ACTION_START
                                }
                                ContextCompat.startForegroundService(context, intent)
                                Toast.makeText(
                                    context,
                                    "悬浮球已开启，切到聊天界面轻点「屏语」即可",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (isFloatingRunning) "重新置顶悬浮球" else "开启悬浮球",
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        OutlinedButton(
                            modifier = Modifier.height(48.dp),
                            shape = RoundedCornerShape(12.dp),
                            enabled = isFloatingRunning,
                            border = BorderStroke(1.dp, colors.outline),
                            onClick = {
                                context.stopService(Intent(context, FloatingAssistantService::class.java))
                                Toast.makeText(context, "已关闭悬浮球", Toast.LENGTH_SHORT).show()
                            },
                        ) {
                            Text("关闭")
                        }
                    }
                }
            }

            // 3. 2-Tab Segmented Switcher
            SegmentedTabBar(
                activeTab = activeTab,
                onSelect = { activeTab = it },
            )

            // 4. Focused Tab Content
            when (activeTab) {
                HomeTab.MODEL -> {
                    ModelConfigSection(
                        activePreset = activePreset,
                        baseUrl = baseUrl,
                        model = model,
                        currentModelInfo = currentModelInfo,
                        apiKey = apiKey,
                        timeoutSeconds = timeoutSeconds,
                        showApiKey = showApiKey,
                        showAdvanced = showAdvanced,
                        effectiveModels = effectiveModels,
                        hasRemoteModels = cachedModels.isNotEmpty(),
                        modelsFetchedAtMs = modelsFetchedAtMs,
                        configuredCount = configuredProviders.size,
                        modelFetchState = modelFetchState,
                        checkState = checkState,
                        onOpenProviderPicker = { showProviderSheet = true },
                        onOpenKeyPortal = { url ->
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            }.onFailure {
                                Toast.makeText(context, "无法打开浏览器，请手动访问官网控制台", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onOpenModelPicker = { showModelPickerSheet = true },
                        onRefreshModels = { refreshModels(autoTriggered = false) },
                        onModelChange = {
                            model = it
                            cancelConnectionTest()
                        },
                        onBaseUrlChange = {
                            baseUrl = it
                            cancelConnectionTest()
                            cancelModelFetch()
                            if (it.isBlank()) lastSyncedSignature = ""
                        },
                        onApiKeyChange = {
                            apiKey = it
                            cancelConnectionTest()
                            cancelModelFetch()
                            if (it.isBlank()) lastSyncedSignature = ""
                        },
                        onPasteApiKey = {
                            val pasted = readClipboardText(context)?.trim().orEmpty()
                            if (pasted.isBlank()) {
                                Toast.makeText(context, "剪贴板为空", Toast.LENGTH_SHORT).show()
                            } else {
                                apiKey = pasted
                                lastSyncedSignature = ""
                                cancelConnectionTest()
                                cancelModelFetch()
                                val urlReady = baseUrl.trim().startsWith("http://", ignoreCase = true) ||
                                    baseUrl.trim().startsWith("https://", ignoreCase = true)
                                val keyReady = pasted.length >= 6 &&
                                    pasted.none { it.isWhitespace() || it.code > 0x7E || it.code < 0x20 }
                                val msg = when {
                                    !urlReady -> "已粘贴 API Key，填完接口地址后将自动拉取模型列表"
                                    !keyReady -> "已粘贴 API Key，请确认格式正确后点「刷新模型」"
                                    else -> "已粘贴 API Key，正在自动拉取模型列表…"
                                }
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onClearApiKey = {
                            apiKey = ""
                            lastSyncedSignature = ""
                            cancelConnectionTest()
                            cancelModelFetch()
                            persistSettings()
                        },
                        onToggleShowApiKey = { showApiKey = !showApiKey },
                        onToggleAdvanced = { showAdvanced = !showAdvanced },
                        onTimeoutChange = {
                            timeoutSeconds = it
                            store.saveTimeoutSeconds(it)
                        },
                        onResetPresetDefaults = {
                            if (activePreset.baseUrl.isNotBlank()) baseUrl = activePreset.baseUrl
                            if (activePreset.defaultModel.isNotBlank()) model = activePreset.defaultModel
                            cancelConnectionTest()
                            persistSettings()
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
                    )
                }

                HomeTab.CAPTURE -> {
                    CaptureAndPersonaSection(
                        selectedReplyStyleIds = selectedReplyStyleIds,
                        personaHint = personaHint,
                        captureMode = captureMode,
                        autoScrollDirection = autoScrollDirection,
                        imageDetailMode = imageDetailMode,
                        maxFrames = maxFrames,
                        onToggleReplyStyle = { styleId ->
                            val current = selectedReplyStyleIds
                            val next = if (styleId in current) {
                                current.filterNot { it == styleId }
                            } else {
                                if (current.size >= 5) {
                                    Toast.makeText(
                                        context,
                                        "最多同时选择 5 种风格/语气，避免结果卡片过长",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                    current
                                } else {
                                    current + styleId
                                }
                            }
                            selectedReplyStyleIds = next
                            store.saveReplyStyleIds(next)
                        },
                        onResetReplyStyles = {
                            selectedReplyStyleIds = ChatPresets.defaultReplyStyleIds
                            store.saveReplyStyleIds(ChatPresets.defaultReplyStyleIds)
                        },
                        onPersonaChange = {
                            personaHint = it
                            store.savePersonaHint(it)
                        },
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
                    )
                }
            }

            // 5. App Version & In-App Update Card
            AppVersionCard(
                currentVersion = appVersionName,
                updateState = updateState,
                onCheckUpdate = { triggerAppUpdateCheck(manual = true) },
                onOpenUpdateSheet = { showUpdateSheet = true },
                onOpenReleasesWeb = {
                    val url = (updateState as? AppUpdateState.Available)?.release?.htmlUrl
                        ?.ifBlank { AppUpdateChecker.RELEASES_PAGE_URL }
                        ?: AppUpdateChecker.RELEASES_PAGE_URL
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    }.onFailure {
                        Toast.makeText(context, "无法打开浏览器", Toast.LENGTH_SHORT).show()
                    }
                },
            )

            // Privacy Footer
            Text(
                text = "隐私边界：手动滑屏读聊 · 截屏仅驻留内存并在关闭后清空 · 不注入第三方 App · 不自动发送",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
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
    val releaseToShow = (updateState as? AppUpdateState.Available)?.release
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
                onInstallFile = { file -> launchApkInstall(file) },
                onOpenInstallPermission = {
                    runCatching { ApkUpdateInstaller.openInstallPermissionSettings(context) }
                        .onFailure { Toast.makeText(context, "无法打开安装权限设置", Toast.LENGTH_SHORT).show() }
                },
                onOpenBrowser = {
                    val targetUrl = releaseToShow.htmlUrl.ifBlank {
                        releaseToShow.apkDownloadUrl.ifBlank { AppUpdateChecker.RELEASES_PAGE_URL }
                    }
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                    }.onFailure {
                        Toast.makeText(context, "无法打开浏览器", Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
    }
}

@Composable
private fun ModelConfigSection(
    activePreset: ProviderPreset,
    baseUrl: String,
    model: String,
    currentModelInfo: RemoteModelInfo?,
    apiKey: String,
    timeoutSeconds: Long,
    showApiKey: Boolean,
    showAdvanced: Boolean,
    effectiveModels: List<RemoteModelInfo>,
    hasRemoteModels: Boolean,
    modelsFetchedAtMs: Long,
    configuredCount: Int,
    modelFetchState: ModelFetchState,
    checkState: ConnectionCheckState,
    onOpenProviderPicker: () -> Unit,
    onOpenKeyPortal: (String) -> Unit,
    onOpenModelPicker: () -> Unit,
    onRefreshModels: () -> Unit,
    onModelChange: (String) -> Unit,
    onBaseUrlChange: (String) -> Unit,
    onApiKeyChange: (String) -> Unit,
    onPasteApiKey: () -> Unit,
    onClearApiKey: () -> Unit,
    onToggleShowApiKey: () -> Unit,
    onToggleAdvanced: () -> Unit,
    onTimeoutChange: (Long) -> Unit,
    onResetPresetDefaults: () -> Unit,
    onClearProviderCache: () -> Unit,
    onTestConnection: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val successColor = if (dark) Color(0xFF34D399) else Color(0xFF13865B)
    val warnColor = if (dark) Color(0xFFFBBF24) else Color(0xFFB45309)
    val errorColor = if (dark) Color(0xFFF87171) else Color(0xFFCC3B3B)

    val quickCandidates = remember(effectiveModels) {
        val visionOnly = effectiveModels.filter { it.isChatCandidate && it.isVisionCandidate }
        (if (visionOnly.isNotEmpty()) visionOnly else effectiveModels.filter { it.isChatCandidate })
            .take(6)
            .map { it.id }
    }
    val visionTotal = remember(effectiveModels) {
        effectiveModels.count { it.isChatCandidate && it.isVisionCandidate }
    }
    val isFetchingModels = modelFetchState is ModelFetchState.Loading

    FlatCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Step 1: Provider Picker Trigger Row
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onOpenProviderPicker),
                color = colors.surfaceVariant.copy(alpha = 0.65f),
                shape = RoundedCornerShape(12.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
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
                                text = activePreset.displayName,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                            )
                            RegionChip(activePreset.regionTag)
                        }
                        Text(
                            text = activePreset.notes,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "切换",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "切换服务商",
                            tint = colors.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            // Step 2: Custom Base URL exposed directly when manual setup is required
            if (activePreset.requiresManualSetup) {
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = baseUrl,
                    onValueChange = onBaseUrlChange,
                    label = { Text("接口地址（Base URL）") },
                    placeholder = { Text("例如 https://your-proxy.com/v1") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                )
            }

            // Step 2b: API Key Input with Quick Paste / Show-Hide / Clear + Get Key portal link
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "API Key",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    if (activePreset.keyPortalUrl.isNotBlank()) {
                        Text(
                            text = "获取 ${activePreset.shortName} Key →",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.primary,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onOpenKeyPortal(activePreset.keyPortalUrl) }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                }

                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = apiKey,
                    onValueChange = onApiKeyChange,
                    placeholder = { Text(activePreset.keyHint) },
                    visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (apiKey.isBlank()) {
                                TextButton(
                                    onClick = onPasteApiKey,
                                    contentPadding = PaddingValues(horizontal = 10.dp),
                                ) {
                                    Text("粘贴", style = MaterialTheme.typography.labelMedium)
                                }
                            } else {
                                TextButton(
                                    onClick = onToggleShowApiKey,
                                    contentPadding = PaddingValues(horizontal = 6.dp),
                                ) {
                                    Text(if (showApiKey) "隐藏" else "显示", style = MaterialTheme.typography.labelMedium)
                                }
                                IconButton(
                                    onClick = onClearApiKey,
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "清空 API Key",
                                        tint = colors.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                )

                Text(
                    text = if (activePreset.requiresManualSetup) {
                        "填完地址与 Key 后自动拉取模型列表 · 仅在本机 Keystore 加密保存"
                    } else {
                        "粘贴或填完 Key 后将自动拉取可用模型列表 · 仅在本机 Keystore 加密保存"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }

            HorizontalDivider(color = colors.outline.copy(alpha = 0.6f))

            // Step 3: Vision Model Picker + Refresh Models Action (First-class top-level section)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "视觉模型",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface,
                        )
                        val sourceHint = if (hasRemoteModels) {
                            val timeSuffix = formatRelativeSyncTime(modelsFetchedAtMs)
                            "已同步 ${effectiveModels.size} 个（$visionTotal 个视觉）$timeSuffix"
                        } else {
                            "当前展示内置推荐，填 Key 后可刷新远端模型"
                        }
                        Text(
                            text = sourceHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = onRefreshModels,
                        enabled = !isFetchingModels,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.5f)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.height(34.dp),
                    ) {
                        if (isFetchingModels) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text("刷新中", style = MaterialTheme.typography.labelMedium)
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "刷新模型列表",
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("刷新模型", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }

                // Current Model Selector Bar (opens searchable Model Picker BottomSheet)
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(onClick = onOpenModelPicker),
                    color = colors.surfaceVariant.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, colors.outline),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                text = model.ifBlank { "点击选择或搜索视觉模型" },
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (model.isBlank()) FontWeight.Normal else FontWeight.SemiBold,
                                color = if (model.isBlank()) colors.onSurfaceVariant else colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (currentModelInfo != null) {
                                VisionSupportBadge(currentModelInfo.visionSupport, currentModelInfo.isChatCandidate)
                            }
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (effectiveModels.isNotEmpty()) "选择(${effectiveModels.size})" else "填写",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowDown,
                                contentDescription = "打开模型选择器",
                                tint = colors.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                // Warn inline if user picked a model unlikely to support image input
                if (currentModelInfo != null &&
                    (!currentModelInfo.isChatCandidate || currentModelInfo.visionSupport == VisionSupport.UNLIKELY)
                ) {
                    Surface(
                        color = warnColor.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "⚠ 该模型可能是纯文本或非对话模型，读聊天截图需要支持图片输入的视觉模型，建议点「测试视觉连接」确认。",
                            style = MaterialTheme.typography.bodySmall,
                            color = warnColor,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }

                // Model Fetch Status Banner
                when (modelFetchState) {
                    ModelFetchState.Idle -> Unit
                    ModelFetchState.Loading -> Unit
                    is ModelFetchState.Success -> {
                        Surface(
                            color = successColor.copy(alpha = 0.12f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "✓ 已拉取 ${modelFetchState.totalCount} 个模型（${modelFetchState.visionCount} 个推荐视觉）· ${modelFetchState.latencyMs}ms",
                                style = MaterialTheme.typography.bodySmall,
                                color = successColor,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }

                    is ModelFetchState.Error -> {
                        Surface(
                            color = errorColor.copy(alpha = 0.12f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "✕ 拉取模型失败：${modelFetchState.message}",
                                style = MaterialTheme.typography.bodySmall,
                                color = errorColor,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }
                }

                // Quick-pick visual model chips
                if (quickCandidates.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(quickCandidates) { candidate ->
                            FilterChip(
                                selected = model.trim().equals(candidate, ignoreCase = true),
                                onClick = { onModelChange(candidate) },
                                label = {
                                    Text(
                                        text = candidate,
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                    )
                                },
                            )
                        }
                    }
                }
            }

            // Step 4: Collapsible Advanced Section (Base URL override, Endpoint Preview, Manual Model ID, Timeout)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onToggleAdvanced),
                color = Color.Transparent,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (showAdvanced) {
                            "高级设置（接口地址 / 手动模型 / 超时）"
                        } else {
                            "高级设置 · 超时 ${timeoutSeconds}s"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.onSurfaceVariant,
                    )
                    Icon(
                        imageVector = if (showAdvanced) {
                            Icons.Rounded.KeyboardArrowUp
                        } else {
                            Icons.Rounded.KeyboardArrowDown
                        },
                        contentDescription = null,
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            AnimatedVisibility(visible = showAdvanced) {
                val previewCfg = AiProviderConfig(baseUrl = baseUrl, apiKey = apiKey, model = model)
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (!activePreset.requiresManualSetup) {
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = baseUrl,
                            onValueChange = onBaseUrlChange,
                            label = { Text("Base URL（覆盖默认接口地址）") },
                            placeholder = { Text(activePreset.baseUrl) },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                        )
                    }

                    if (baseUrl.isNotBlank()) {
                        Surface(
                            color = colors.surfaceVariant.copy(alpha = 0.5f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = "对话接口：${previewCfg.normalizedEndpoint()}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "模型列表：${previewCfg.normalizedModelsEndpoint()}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(),
                        value = model,
                        onValueChange = onModelChange,
                        label = { Text("手动填写模型名 / 接入点 ID") },
                        placeholder = { Text("例如 gpt-4.1-mini / qwen-vl-max / ep-...") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "识图请求超时（多屏高清图或慢速中转可调大）",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (sec in TIMEOUT_OPTIONS) {
                                FilterChip(
                                    selected = timeoutSeconds == sec,
                                    onClick = { onTimeoutChange(sec) },
                                    label = { Text("${sec}s", style = MaterialTheme.typography.labelMedium) },
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        if (hasRemoteModels) {
                            TextButton(onClick = onClearProviderCache) {
                                Text("清模型缓存", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        if (!activePreset.requiresManualSetup) {
                            TextButton(onClick = onResetPresetDefaults) {
                                Text("恢复默认", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            // Connection Test Result Banner
            when (checkState) {
                ConnectionCheckState.Idle -> Unit
                ConnectionCheckState.Testing -> Unit
                is ConnectionCheckState.Success -> {
                    Surface(
                        color = successColor.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "✓ ${checkState.message}",
                            style = MaterialTheme.typography.bodySmall,
                            color = successColor,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }

                is ConnectionCheckState.Error -> {
                    Surface(
                        color = errorColor.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "✕ ${checkState.message}",
                            style = MaterialTheme.typography.bodySmall,
                            color = errorColor,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }

            // Step 5: Primary Vision Connectivity Test Button + Auto-save Status
            Button(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
                shape = RoundedCornerShape(12.dp),
                enabled = checkState !is ConnectionCheckState.Testing,
                onClick = onTestConnection,
            ) {
                if (checkState is ConnectionCheckState.Testing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = colors.onPrimary,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("正在发送测试图验证识图能力…")
                } else {
                    Text("测试视觉连接", fontWeight = FontWeight.SemiBold)
                }
            }

            Text(
                text = "配置修改已自动加密保存 · 已配 $configuredCount 个服务商 Key",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ModelPickerSheetContent(
    providerName: String,
    selectedModel: String,
    models: List<RemoteModelInfo>,
    hasRemoteModels: Boolean,
    fetchState: ModelFetchState,
    onRefresh: () -> Unit,
    onSelectModel: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var searchQuery by remember { mutableStateOf("") }
    val visionModels = remember(models) { models.filter { it.isChatCandidate && it.isVisionCandidate } }
    val chatModels = remember(models) { models.filter { it.isChatCandidate } }
    val hasNonChat = remember(models) { models.any { !it.isChatCandidate } }

    var filterMode by remember(providerName) {
        mutableStateOf(
            if (visionModels.isNotEmpty()) ModelFilterMode.VISION else ModelFilterMode.CHAT,
        )
    }

    val baseList = when (filterMode) {
        ModelFilterMode.VISION -> visionModels
        ModelFilterMode.CHAT -> chatModels
        ModelFilterMode.ALL -> models
    }
    val trimmedQuery = searchQuery.trim()
    val filteredList = remember(models, baseList, trimmedQuery) {
        if (trimmedQuery.isBlank()) {
            baseList
        } else {
            // Search across all models when user types a query so they never miss a model due to filter tab.
            models.filter {
                it.id.contains(trimmedQuery, ignoreCase = true) ||
                    it.ownedBy.contains(trimmedQuery, ignoreCase = true)
            }
        }
    }
    val exactMatchExists = remember(filteredList, trimmedQuery) {
        trimmedQuery.isNotBlank() && filteredList.any { it.id.equals(trimmedQuery, ignoreCase = true) }
    }
    val isRefreshing = fetchState is ModelFetchState.Loading

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "选择 $providerName 视觉模型",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                )
                Text(
                    text = if (hasRemoteModels) {
                        "已从服务端同步 ${models.size} 个模型，优先置顶支持识图的模型"
                    } else {
                        "当前为内置推荐，点击右侧「刷新」可从服务端拉取完整列表"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            OutlinedButton(
                onClick = onRefresh,
                enabled = !isRefreshing,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.height(34.dp),
            ) {
                if (isRefreshing) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("刷新中", style = MaterialTheme.typography.labelMedium)
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新",
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("刷新", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        // Search input (also doubles as manual model ID entry)
        OutlinedTextField(
            modifier = Modifier.fillMaxWidth(),
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("搜索模型名，或直接输入自定义模型 ID / ep-...") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "清空搜索",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
        )

        // Filter Chips
        if (trimmedQuery.isBlank()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    FilterChip(
                        selected = filterMode == ModelFilterMode.VISION,
                        onClick = { filterMode = ModelFilterMode.VISION },
                        label = { Text("推荐视觉 (${visionModels.size})", style = MaterialTheme.typography.labelMedium) },
                    )
                }
                item {
                    FilterChip(
                        selected = filterMode == ModelFilterMode.CHAT,
                        onClick = { filterMode = ModelFilterMode.CHAT },
                        label = { Text("全部对话 (${chatModels.size})", style = MaterialTheme.typography.labelMedium) },
                    )
                }
                if (hasNonChat) {
                    item {
                        FilterChip(
                            selected = filterMode == ModelFilterMode.ALL,
                            onClick = { filterMode = ModelFilterMode.ALL },
                            label = { Text("含嵌入/全部 (${models.size})", style = MaterialTheme.typography.labelMedium) },
                        )
                    }
                }
            }
        }

        if (fetchState is ModelFetchState.Error) {
            val errorColor = if (isSystemInDarkTheme()) Color(0xFFF87171) else Color(0xFFCC3B3B)
            Surface(
                color = errorColor.copy(alpha = 0.12f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "✕ ${fetchState.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = errorColor,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                )
            }
        }

        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp),
        ) {
            if (trimmedQuery.isNotBlank() && !exactMatchExists) {
                item(key = "__manual_custom__") {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelectModel(trimmedQuery) },
                        color = colors.primaryContainer.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, colors.primary),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "直接使用输入模型：$trimmedQuery",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onPrimaryContainer,
                                )
                                Text(
                                    text = "适用于新发布模型、中转别名或火山方舟 ep-... 接入点",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            if (filteredList.isEmpty() && trimmedQuery.isBlank()) {
                item(key = "__empty__") {
                    Text(
                        text = "当前筛选下暂无模型，可点击右上角「刷新」或切换到「全部对话」查看。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp, horizontal = 4.dp),
                    )
                }
            }

            items(filteredList, key = { it.id }) { item ->
                val isSelected = selectedModel.trim().equals(item.id, ignoreCase = true)
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onSelectModel(item.id) },
                    color = if (isSelected) {
                        colors.primaryContainer.copy(alpha = 0.65f)
                    } else {
                        colors.surfaceVariant.copy(alpha = 0.4f)
                    },
                    border = BorderStroke(
                        width = if (isSelected) 1.5.dp else 1.dp,
                        color = if (isSelected) colors.primary else colors.outline.copy(alpha = 0.5f),
                    ),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                text = item.id,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                VisionSupportBadge(item.visionSupport, item.isChatCandidate)
                                if (item.ownedBy.isNotBlank()) {
                                    Text(
                                        text = item.ownedBy,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (isSelected) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "已选中",
                                tint = colors.primary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VisionSupportBadge(
    support: VisionSupport,
    isChatCandidate: Boolean,
) {
    val dark = isSystemInDarkTheme()
    val (label, tint) = when {
        !isChatCandidate -> "非对话模型" to (if (dark) Color(0xFFF87171) else Color(0xFFCC3B3B))
        support == VisionSupport.CONFIRMED -> "支持识图" to (if (dark) Color(0xFF34D399) else Color(0xFF13865B))
        support == VisionSupport.LIKELY -> "视觉模型" to MaterialTheme.colorScheme.primary
        support == VisionSupport.UNLIKELY -> "可能纯文本" to (if (dark) Color(0xFFFBBF24) else Color(0xFFB45309))
        else -> "未标明识图" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        color = tint.copy(alpha = 0.14f),
        shape = RoundedCornerShape(6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CaptureAndPersonaSection(
    selectedReplyStyleIds: List<String>,
    personaHint: String,
    captureMode: CaptureMode,
    autoScrollDirection: ScrollDirection,
    imageDetailMode: ImageDetailMode,
    maxFrames: Int,
    onToggleReplyStyle: (String) -> Unit,
    onResetReplyStyles: () -> Unit,
    onPersonaChange: (String) -> Unit,
    onCaptureModeChange: (CaptureMode) -> Unit,
    onAutoScrollDirectionChange: (ScrollDirection) -> Unit,
    onDetailModeChange: (ImageDetailMode) -> Unit,
    onMaxFramesChange: (Int) -> Unit,
    onMaxFramesFinished: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Multi-select Reply Style & Tone Card
        FlatCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "回复风格与语气（多选）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (selectedReplyStyleIds != ChatPresets.defaultReplyStyleIds) {
                        TextButton(
                            onClick = onResetReplyStyles,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        ) {
                            Text("恢复默认", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                Text(
                    text = if (selectedReplyStyleIds.isEmpty()) {
                        "未勾选时默认生成 3 条通用风格；多选后总结会按你选的每种风格/语气各生成 1 条，方便到时候直接挑一条复制。"
                    } else {
                        "已选 ${selectedReplyStyleIds.size}/5 种风格或语气，总结时将按所选各生成 1 条，到时候挑一条复制即可。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for (option in ChatPresets.replyStyleOptions) {
                        val isSelected = option.id in selectedReplyStyleIds
                        FilterChip(
                            selected = isSelected,
                            onClick = { onToggleReplyStyle(option.id) },
                            leadingIcon = if (isSelected) {
                                {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            label = { Text(option.label, style = MaterialTheme.typography.labelMedium) },
                        )
                    }
                }
            }
        }

        // Identity & Background Card (Additive tags + freeform note)
        FlatCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "身份背景与额外偏好（可选，可叠加）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for ((label, prompt) in ChatPresets.personaStarters) {
                        val contained = hasPersonaSnippet(personaHint, prompt)
                        FilterChip(
                            selected = contained,
                            onClick = {
                                val next = togglePersonaSnippet(personaHint, prompt)
                                onPersonaChange(next)
                            },
                            leadingIcon = if (contained) {
                                {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                        )
                    }
                }
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = personaHint,
                    onValueChange = onPersonaChange,
                    placeholder = { Text("例如：我是项目负责人，对方是甲方客户，不要轻易承诺死时间") },
                    maxLines = 3,
                    shape = RoundedCornerShape(12.dp),
                )
            }
        }

        // Capture Mode, Image Quality & Max Frames Card
        FlatCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "采集模式",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val modeOptions = listOf(
                        Triple(
                            CaptureMode.AUTO_SCROLL,
                            "自动长截图",
                            "无障碍自动滑动聊天记录，到边界或满屏停止",
                        ),
                        Triple(
                            CaptureMode.MANUAL,
                            "手动滑动",
                            "自己滑动并停顿抓帧，或点 +1 补抓",
                        ),
                    )
                    for ((optionMode, optionLabel, optionSub) in modeOptions) {
                        val selected = captureMode == optionMode
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onCaptureModeChange(optionMode) },
                            color = if (selected) colors.primaryContainer else colors.surfaceVariant.copy(alpha = 0.5f),
                            border = BorderStroke(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) colors.primary else colors.outline,
                            ),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = optionLabel,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (selected) colors.onPrimaryContainer else colors.onSurface,
                                )
                                Text(
                                    text = optionSub,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                if (captureMode == CaptureMode.AUTO_SCROLL) {
                    Text(
                        text = "自动滚动方向",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val directionOptions = listOf(
                            Triple(
                                ScrollDirection.DOWN,
                                "从上往下（默认）",
                                "先把聊天停在要开始的位置，自动往下截到最新消息",
                            ),
                            Triple(
                                ScrollDirection.UP,
                                "从下往上",
                                "从当前位置往上翻历史，发送前自动整理为从旧到新",
                            ),
                        )
                        for ((dirOption, dirLabel, dirSub) in directionOptions) {
                            val selected = autoScrollDirection == dirOption
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { onAutoScrollDirectionChange(dirOption) },
                                color = if (selected) colors.primaryContainer else colors.surfaceVariant.copy(alpha = 0.5f),
                                border = BorderStroke(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) colors.primary else colors.outline,
                                ),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        text = dirLabel,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (selected) colors.onPrimaryContainer else colors.onSurface,
                                    )
                                    Text(
                                        text = dirSub,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = colors.outline.copy(alpha = 0.6f))

                Text(
                    text = "识图清晰度",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    for (mode in ImageDetailMode.entries) {
                        val selected = imageDetailMode == mode
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onDetailModeChange(mode) },
                            color = if (selected) colors.primaryContainer else colors.surfaceVariant.copy(alpha = 0.5f),
                            border = BorderStroke(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) colors.primary else colors.outline,
                            ),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = mode.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (selected) colors.onPrimaryContainer else colors.onSurface,
                                )
                                Text(
                                    text = mode.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = colors.outline.copy(alpha = 0.6f))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "单次最多采集屏数",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Surface(
                        color = colors.primaryContainer,
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            text = "$maxFrames 屏",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = colors.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
                Slider(
                    value = maxFrames.toFloat(),
                    onValueChange = { onMaxFramesChange(it.toInt()) },
                    onValueChangeFinished = onMaxFramesFinished,
                    valueRange = 4f..20f,
                    steps = 15,
                )
                Text(
                    text = "每屏即一张去重后的有效截图，无需滑满即可点「总结」；停顿约 0.4 秒自动抓帧，底部新消息与点「总结」时自动补抓尾屏。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ProviderPickerSheetContent(
    activePresetId: String,
    configuredIds: Set<String>,
    onSelect: (ProviderPreset) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .padding(bottom = 16.dp),
    ) {
        Text(
            text = "选择视觉大模型服务商",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = colors.onSurface,
        )
        Text(
            text = "各服务商的 API Key 与模型列表独立保存，可随时切换",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp, bottom = 12.dp),
        )
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            items(ProviderPresets.all) { preset ->
                val isSelected = preset.id == activePresetId
                val isConfigured = preset.id in configuredIds
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { onSelect(preset) },
                    color = if (isSelected) colors.primaryContainer.copy(alpha = 0.7f) else colors.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(
                        width = if (isSelected) 1.5.dp else 1.dp,
                        color = if (isSelected) colors.primary else colors.outline.copy(alpha = 0.6f),
                    ),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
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
                                    text = preset.displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                RegionChip(preset.regionTag)
                                if (isConfigured) {
                                    val configuredColor = if (isSystemInDarkTheme()) {
                                        Color(0xFF34D399)
                                    } else {
                                        Color(0xFF13865B)
                                    }
                                    Surface(
                                        color = configuredColor.copy(alpha = 0.16f),
                                        shape = RoundedCornerShape(6.dp),
                                    ) {
                                        Text(
                                            text = "已配 Key",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = configuredColor,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                        )
                                    }
                                }
                            }
                            Text(
                                text = preset.notes,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isSelected) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "已选中",
                                tint = colors.primary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SegmentedTabBar(
    activeTab: HomeTab,
    onSelect: (HomeTab) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = colors.surfaceVariant,
        shape = RoundedCornerShape(14.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (tab in HomeTab.entries) {
                val selected = activeTab == tab
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onSelect(tab) },
                    color = if (selected) colors.surface else Color.Transparent,
                    shadowElevation = if (selected) 1.dp else 0.dp,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Box(
                        modifier = Modifier.padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = tab.label,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) colors.primary else colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FlatCard(content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = colors.surface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, colors.outline),
    ) {
        Box(modifier = Modifier.padding(16.dp)) {
            content()
        }
    }
}

@Composable
private fun StatusBadge(ready: Boolean, label: String) {
    val dotColor = if (ready) Color(0xFF18A974) else Color(0xFFD97706)
    Surface(
        color = dotColor.copy(alpha = 0.14f),
        shape = RoundedCornerShape(999.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(dotColor, CircleShape),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = dotColor,
            )
        }
    }
}

@Composable
private fun RegionChip(tag: String) {
    val isDomestic = tag.contains("国内")
    val tint = if (isDomestic) Color(0xFF18A974) else MaterialTheme.colorScheme.primary
    Surface(
        color = tint.copy(alpha = 0.12f),
        shape = RoundedCornerShape(6.dp),
    ) {
        Text(
            text = tag,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccessibilityAutoCaptureCard(
    enabled: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAppDetails: () -> Unit,
    onOpenBatterySettings: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val accent = if (enabled) Color(0xFF18A974) else Color(0xFFD97706)
    Surface(
        color = colors.surfaceVariant.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, if (enabled) accent.copy(alpha = 0.35f) else colors.outline),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "自动长截图（无障碍）",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                Surface(
                    color = accent.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Text(
                        text = if (enabled) "已开启" else "未开启",
                        style = MaterialTheme.typography.labelSmall,
                        color = accent,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            Text(
                text = "仅模拟滑动，不读取文字。注意：部分手机划掉后台或一键清理会强行停止屏语，系统会随之自动关闭无障碍，请在最近任务里给屏语加锁，并把电池设为「无限制」。Android 13 及以上如果开关是灰色的，先到「应用信息 → 右上角 ⋮ → 允许受限设置」。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OutlinedButton(
                    onClick = onOpenAccessibilitySettings,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = if (enabled) "无障碍设置" else "去开启",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                OutlinedButton(
                    onClick = onOpenAppDetails,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = "应用信息",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                OutlinedButton(
                    onClick = onOpenBatterySettings,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = "电池优化",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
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
                .padding(horizontal = 12.dp, vertical = 8.dp),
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

private fun formatRelativeSyncTime(fetchedAtMs: Long): String {
    if (fetchedAtMs <= 0L) return ""
    val diffMs = (System.currentTimeMillis() - fetchedAtMs).coerceAtLeast(0L)
    val mins = diffMs / 60_000L
    return when {
        mins < 1L -> " · 刚刚"
        mins < 60L -> " · ${mins}分钟前"
        mins < 24 * 60L -> " · ${mins / 60L}小时前"
        else -> " · ${mins / (24 * 60L)}天前"
    }
}

private fun splitPersonaParts(current: String): MutableList<String> =
    current.split("；", ";", "\n")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toMutableList()

private fun hasPersonaSnippet(current: String, snippet: String): Boolean =
    splitPersonaParts(current).any { it == snippet }

private fun togglePersonaSnippet(current: String, snippet: String): String {
    val parts = splitPersonaParts(current)
    val existingIndex = parts.indexOfFirst { it == snippet }
    if (existingIndex >= 0) {
        parts.removeAt(existingIndex)
    } else {
        parts.add(snippet)
    }
    return parts.joinToString("；")
}

private fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format(Locale.US, "%.1f MB", mb)
    } else {
        "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    }
}

@Composable
private fun AppVersionCard(
    currentVersion: String,
    updateState: AppUpdateState,
    onCheckUpdate: () -> Unit,
    onOpenUpdateSheet: () -> Unit,
    onOpenReleasesWeb: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isChecking = updateState is AppUpdateState.Checking
    val available = updateState as? AppUpdateState.Available

    FlatCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "应用版本 · v$currentVersion",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                val subtitle = when (updateState) {
                    AppUpdateState.Idle -> "支持通过 GitHub Releases 应用内平滑覆盖升级"
                    AppUpdateState.Checking -> "正在检查 GitHub 最新正式版本…"
                    is AppUpdateState.UpToDate -> "当前已是最新版本"
                    is AppUpdateState.Available -> "发现新版本 v${updateState.release.versionName}，可一键升级"
                    is AppUpdateState.Error -> updateState.message
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (available != null) colors.primary else colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (updateState is AppUpdateState.Error) {
                    Text(
                        text = "去 GitHub Releases 网页查看 →",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.primary,
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(onClick = onOpenReleasesWeb)
                            .padding(vertical = 2.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            if (available != null) {
                Button(
                    onClick = onOpenUpdateSheet,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.height(36.dp),
                ) {
                    Text("去更新", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                }
            } else {
                OutlinedButton(
                    onClick = onCheckUpdate,
                    enabled = !isChecking,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, colors.outline),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.height(36.dp),
                ) {
                    if (isChecking) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(5.dp))
                        Text("检查中", style = MaterialTheme.typography.labelMedium)
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "检查更新",
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("检查更新", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdateReleaseSheetContent(
    currentVersion: String,
    release: AppReleaseInfo,
    downloadState: ApkDownloadState,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onInstallFile: (File) -> Unit,
    onOpenInstallPermission: () -> Unit,
    onOpenBrowser: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val warnColor = if (dark) Color(0xFFFBBF24) else Color(0xFFB45309)
    val errorColor = if (dark) Color(0xFFF87171) else Color(0xFFCC3B3B)
    val sizeText = formatFileSize(release.apkSizeBytes)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .padding(bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = "发现新版本 v${release.versionName}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = colors.onSurface,
            )
            Text(
                text = buildString {
                    append("当前 v$currentVersion → 最新 v${release.versionName}")
                    if (sizeText.isNotBlank()) append(" · $sizeText")
                    if (!release.expectedSha256.isNullOrBlank()) append(" · 含 SHA-256 校验")
                },
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }

        if (release.releaseNotes.isNotBlank()) {
            Surface(
                color = colors.surfaceVariant.copy(alpha = 0.55f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp),
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp),
                ) {
                    Text(
                        text = release.releaseNotes,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurface,
                    )
                }
            }
        }

        when (downloadState) {
            ApkDownloadState.Idle -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, colors.outline),
                        onClick = onOpenBrowser,
                    ) {
                        Text("浏览器打开")
                    }
                    Button(
                        modifier = Modifier
                            .weight(1.4f)
                            .height(44.dp),
                        shape = RoundedCornerShape(12.dp),
                        enabled = release.apkDownloadUrl.isNotBlank(),
                        onClick = onStartDownload,
                    ) {
                        Text("下载并安装", fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            is ApkDownloadState.Downloading -> {
                val p = downloadState.progress
                val pct = if (p.fraction >= 0f) "${(p.fraction * 100f).toInt()}%" else "下载中"
                val detail = if (p.totalBytes > 0L) {
                    "${formatFileSize(p.downloadedBytes)} / ${formatFileSize(p.totalBytes)}"
                } else {
                    formatFileSize(p.downloadedBytes)
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "正在下载安装包… $pct",
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.onSurface,
                        )
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    if (p.fraction >= 0f) {
                        LinearProgressIndicator(
                            progress = { p.fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    OutlinedButton(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp),
                        shape = RoundedCornerShape(12.dp),
                        onClick = onCancelDownload,
                    ) {
                        Text("取消下载")
                    }
                }
            }

            is ApkDownloadState.NeedsPermission -> {
                Surface(
                    color = warnColor.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "安装包已下载并校验通过。请先在系统设置中允许「屏语」安装应用更新，返回后点「立即安装」。",
                        style = MaterialTheme.typography.bodySmall,
                        color = warnColor,
                        modifier = Modifier.padding(10.dp),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                        shape = RoundedCornerShape(12.dp),
                        onClick = { onInstallFile(downloadState.apkFile) },
                    ) {
                        Text("立即安装")
                    }
                    Button(
                        modifier = Modifier
                            .weight(1.3f)
                            .height(44.dp),
                        shape = RoundedCornerShape(12.dp),
                        onClick = onOpenInstallPermission,
                    ) {
                        Text("去开启安装权限", fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            is ApkDownloadState.ReadyToInstall -> {
                Text(
                    text = "✓ 安装包已就绪并通过完整性校验，覆盖安装不会丢失已保存的 API Key 与配置。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                Button(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                    onClick = { onInstallFile(downloadState.apkFile) },
                ) {
                    Text("立即安装 v${release.versionName}", fontWeight = FontWeight.SemiBold)
                }
            }

            is ApkDownloadState.Error -> {
                Surface(
                    color = errorColor.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "✕ ${downloadState.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = errorColor,
                        modifier = Modifier.padding(10.dp),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                        shape = RoundedCornerShape(12.dp),
                        onClick = onOpenBrowser,
                    ) {
                        Text("浏览器下载")
                    }
                    Button(
                        modifier = Modifier
                            .weight(1.3f)
                            .height(44.dp),
                        shape = RoundedCornerShape(12.dp),
                        onClick = onStartDownload,
                    ) {
                        Text("重试下载", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

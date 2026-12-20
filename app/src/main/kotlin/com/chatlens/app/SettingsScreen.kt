package com.chatlens.app

import android.os.Build
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.chatlens.core.ai.AiProviderConfig
import com.chatlens.core.ai.ProviderPreset
import com.chatlens.core.ai.ProviderPresets
import com.chatlens.core.ai.RemoteModelInfo
import com.chatlens.core.ai.VisionSupport
import com.chatlens.core.update.AppReleaseInfo
import com.chatlens.core.update.AppUpdateChecker
import com.chatlens.core.update.DownloadProgress
import java.io.File
import java.util.Locale

internal enum class ModelFilterMode(val label: String) {
    VISION("推荐视觉"),
    CHAT("全部对话"),
    ALL("全部模型"),
}

internal sealed interface ConnectionCheckState {
    data object Idle : ConnectionCheckState
    data object Testing : ConnectionCheckState
    data class Success(val message: String) : ConnectionCheckState
    data class Error(val message: String) : ConnectionCheckState
}

internal sealed interface ModelFetchState {
    data object Idle : ModelFetchState
    data object Loading : ModelFetchState
    data class Success(val totalCount: Int, val visionCount: Int, val latencyMs: Long) : ModelFetchState
    data class Error(val message: String) : ModelFetchState
}

internal sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(val versionName: String) : AppUpdateState
    data class Available(val release: AppReleaseInfo) : AppUpdateState
    data class Error(val message: String) : AppUpdateState
}

internal sealed interface ApkDownloadState {
    data object Idle : ApkDownloadState
    data class Downloading(val progress: DownloadProgress) : ApkDownloadState
    data class ReadyToInstall(val apkFile: File, val expectedSha256: String? = null) : ApkDownloadState
    data class NeedsPermission(val apkFile: File, val expectedSha256: String? = null) : ApkDownloadState
    data class Error(val message: String) : ApkDownloadState
}

internal val TIMEOUT_OPTIONS = listOf(45L, 90L, 120L, 180L)

@Composable
internal fun SettingsScreenContent(
    appVersionName: String,
    activePreset: ProviderPreset,
    baseUrl: String,
    model: String,
    currentModelInfo: RemoteModelInfo?,
    apiKey: String,
    apiKeyDecryptFailed: Boolean = false,
    keySaveError: String? = null,
    timeoutSeconds: Long,
    showApiKey: Boolean,
    showAdvanced: Boolean,
    effectiveModels: List<RemoteModelInfo>,
    hasRemoteModels: Boolean,
    modelsFetchedAtMs: Long,
    configuredCount: Int,
    modelFetchState: ModelFetchState,
    checkState: ConnectionCheckState,
    updateState: AppUpdateState,
    onBack: () -> Unit,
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
    onCheckUpdate: () -> Unit,
    onOpenUpdateSheet: () -> Unit,
    onOpenReleasesWeb: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val hostView = LocalView.current
    DisposableEffect(hostView) {
        val prevAutofill = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            hostView.importantForAutofill
        } else {
            0
        }
        val prevContentCapture = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            hostView.importantForContentCapture
        } else {
            0
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            hostView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            hostView.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        onDispose {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                hostView.importantForAutofill = prevAutofill
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                hostView.importantForContentCapture = prevContentCapture
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回主页",
                    tint = colors.onBackground,
                )
            }
            Text(
                text = "AI 与应用设置",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = colors.onBackground,
            )
        }

        ModelConfigSection(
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
            hasRemoteModels = hasRemoteModels,
            modelsFetchedAtMs = modelsFetchedAtMs,
            configuredCount = configuredCount,
            modelFetchState = modelFetchState,
            checkState = checkState,
            onOpenProviderPicker = onOpenProviderPicker,
            onOpenKeyPortal = onOpenKeyPortal,
            onOpenModelPicker = onOpenModelPicker,
            onRefreshModels = onRefreshModels,
            onModelChange = onModelChange,
            onBaseUrlChange = onBaseUrlChange,
            onApiKeyChange = onApiKeyChange,
            onPasteApiKey = onPasteApiKey,
            onClearApiKey = onClearApiKey,
            onToggleShowApiKey = onToggleShowApiKey,
            onToggleAdvanced = onToggleAdvanced,
            onTimeoutChange = onTimeoutChange,
            onResetPresetDefaults = onResetPresetDefaults,
            onClearProviderCache = onClearProviderCache,
            onTestConnection = onTestConnection,
        )

        AppVersionCard(
            currentVersion = appVersionName,
            updateState = updateState,
            onCheckUpdate = onCheckUpdate,
            onOpenUpdateSheet = onOpenUpdateSheet,
            onOpenReleasesWeb = onOpenReleasesWeb,
        )

        Text(
            text = "API Key 仅本机 Keystore 加密保存 · 分析留档可在记录页管理删除",
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
        )
    }
}

@Composable
internal fun ModelConfigSection(
    activePreset: ProviderPreset,
    baseUrl: String,
    model: String,
    currentModelInfo: RemoteModelInfo?,
    apiKey: String,
    apiKeyDecryptFailed: Boolean = false,
    keySaveError: String? = null,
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
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        autoCorrectEnabled = false,
                    ),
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
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { password() },
                    value = apiKey,
                    onValueChange = onApiKeyChange,
                    placeholder = { Text(activePreset.keyHint) },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                    ),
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

                if (apiKeyDecryptFailed && apiKey.isBlank()) {
                    Surface(
                        color = warnColor.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "⚠ 密钥读取失败，已保留原密文未被清空。可重启应用重试，或直接重新填写并保存新 Key。",
                                style = MaterialTheme.typography.bodySmall,
                                color = warnColor,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                TextButton(
                                    onClick = onClearApiKey,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                ) {
                                    Text(
                                        text = "清除旧密文",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = errorColor,
                                    )
                                }
                            }
                        }
                    }
                }

                if (!keySaveError.isNullOrBlank()) {
                    Surface(
                        color = errorColor.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "✕ $keySaveError",
                            style = MaterialTheme.typography.bodySmall,
                            color = errorColor,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                }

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

            // Step 3: Vision Model Picker + Refresh Models Action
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

            // Step 4: Collapsible Advanced Section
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
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                autoCorrectEnabled = false,
                            ),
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
internal fun ModelPickerSheetContent(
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
internal fun ProviderPickerSheetContent(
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
internal fun VisionSupportBadge(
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

@Composable
internal fun AppVersionCard(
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
internal fun UpdateReleaseSheetContent(
    currentVersion: String,
    release: AppReleaseInfo,
    downloadState: ApkDownloadState,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onInstallFile: (File, String?) -> Unit,
    onOpenInstallPermission: () -> Unit,
    onOpenBrowser: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val warnColor = if (dark) Color(0xFFFBBF24) else Color(0xFFB45309)
    val errorColor = if (dark) Color(0xFFF87171) else Color(0xFFCC3B3B)
    val sizeText = formatFileSize(release.apkSizeBytes)
    val hasValidSha256 = AppUpdateChecker.isValidSha256(release.expectedSha256)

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
                    if (hasValidSha256) {
                        append(" · 含 SHA-256 校验")
                    } else {
                        append(" · 缺 SHA-256 校验（仅浏览器查看）")
                    }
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
                        enabled = release.apkDownloadUrl.isNotBlank() && hasValidSha256,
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
                        onClick = { onInstallFile(downloadState.apkFile, downloadState.expectedSha256) },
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
                    onClick = { onInstallFile(downloadState.apkFile, downloadState.expectedSha256) },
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

@Composable
internal fun FlatCard(
    borderColor: Color = MaterialTheme.colorScheme.outline,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = colors.surface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, borderColor),
    ) {
        Box(modifier = Modifier.padding(contentPadding)) {
            content()
        }
    }
}

@Composable
internal fun RegionChip(tag: String) {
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

internal fun formatRelativeSyncTime(fetchedAtMs: Long): String {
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

internal fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format(Locale.US, "%.1f MB", mb)
    } else {
        "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    }
}

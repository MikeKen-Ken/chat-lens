package com.chatlens.app

import android.Manifest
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.chatlens.app.overlay.FloatingAssistantService
import com.chatlens.app.storage.AppSettings
import com.chatlens.app.storage.SettingsStore
import com.chatlens.core.ai.ChatPresets
import com.chatlens.core.ai.ImageDetailMode
import com.chatlens.core.ai.OpenAiVisionClient
import com.chatlens.core.ai.ProviderPreset
import com.chatlens.core.ai.ProviderPresets
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private enum class HomeTab(val label: String) {
    MODEL("模型配置"),
    CAPTURE("采屏与人设"),
}

private sealed interface ConnectionCheckState {
    data object Idle : ConnectionCheckState
    data object Testing : ConnectionCheckState
    data class Success(val message: String) : ConnectionCheckState
    data class Error(val message: String) : ConnectionCheckState
}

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
    val initial = remember { store.load() }

    var activeTab by remember { mutableStateOf(HomeTab.MODEL) }
    var presetId by remember { mutableStateOf(initial.presetId) }
    var baseUrl by remember { mutableStateOf(initial.baseUrl) }
    var apiKey by remember { mutableStateOf(initial.apiKey) }
    var model by remember { mutableStateOf(initial.model) }
    var personaHint by remember { mutableStateOf(initial.personaHint) }
    var maxFrames by remember { mutableIntStateOf(initial.maxFrames) }
    var imageDetailMode by remember { mutableStateOf(initial.imageDetailMode) }

    var showApiKey by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(ProviderPresets.byId(initial.presetId).requiresManualSetup) }
    var showProviderSheet by remember { mutableStateOf(false) }
    var configuredProviders by remember { mutableStateOf(store.configuredProviderIds()) }
    var checkState by remember { mutableStateOf<ConnectionCheckState>(ConnectionCheckState.Idle) }
    var testJob by remember { mutableStateOf<Job?>(null) }

    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlayPermission = Settings.canDrawOverlays(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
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

    fun currentSettings(): AppSettings = AppSettings(
        presetId = presetId,
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model,
        personaHint = personaHint,
        maxFrames = maxFrames,
        imageDetailMode = imageDetailMode,
    )

    fun persistSettings(): AppSettings {
        val current = currentSettings()
        store.save(current)
        configuredProviders = store.configuredProviderIds()
        return current
    }

    fun cancelConnectionTest() {
        testJob?.cancel()
        testJob = null
        checkState = ConnectionCheckState.Idle
    }

    fun selectProvider(newPreset: ProviderPreset) {
        cancelConnectionTest()
        // Save current provider edits before switching so user never loses typed keys.
        persistSettings()
        val profile = store.loadProviderProfile(newPreset.id)
        presetId = newPreset.id
        baseUrl = profile.baseUrl
        model = profile.model
        apiKey = profile.apiKey
        showAdvanced = newPreset.requiresManualSetup
        persistSettings()
    }

    val activePreset = ProviderPresets.byId(presetId)
    val isReady = hasOverlayPermission && apiKey.isNotBlank() && baseUrl.isNotBlank() && model.isNotBlank()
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
            // 1. Clean Top Brand Header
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
                    ) {
                        Text(
                            text = "ChatLens",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onPrimaryContainer,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }

                StatusBadge(
                    ready = isReady,
                    label = if (isReady) "配置就绪" else "待完善",
                )
            }

            // 2. Hero Launch Card (Always uncluttered & 1-tap ready)
            FlatCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "当前：${activePreset.shortName} · ${model.ifBlank { "未设模型" }} · 最多 $maxFrames 屏",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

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
                            Text("开启悬浮球", fontWeight = FontWeight.SemiBold)
                        }
                        OutlinedButton(
                            modifier = Modifier.height(48.dp),
                            shape = RoundedCornerShape(12.dp),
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

            // 3. Clean 2-Tab Segmented Switcher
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
                        apiKey = apiKey,
                        showApiKey = showApiKey,
                        showAdvanced = showAdvanced,
                        checkState = checkState,
                        onOpenProviderPicker = { showProviderSheet = true },
                        onModelChange = {
                            model = it
                            cancelConnectionTest()
                        },
                        onBaseUrlChange = {
                            baseUrl = it
                            cancelConnectionTest()
                        },
                        onApiKeyChange = {
                            apiKey = it
                            cancelConnectionTest()
                        },
                        onToggleShowApiKey = { showApiKey = !showApiKey },
                        onToggleAdvanced = { showAdvanced = !showAdvanced },
                        onResetPresetDefaults = {
                            if (activePreset.baseUrl.isNotBlank()) baseUrl = activePreset.baseUrl
                            if (activePreset.defaultModel.isNotBlank()) model = activePreset.defaultModel
                            cancelConnectionTest()
                        },
                        onTestConnection = {
                            cancelConnectionTest()
                            val saved = persistSettings()
                            checkState = ConnectionCheckState.Testing
                            testJob = scope.launch {
                                val res = aiClient.testConnection(saved.toAiProviderConfig())
                                checkState = res.fold(
                                    onSuccess = {
                                        ConnectionCheckState.Success(
                                            "连接成功 · ${it.latencyMs}ms · ${it.modelEcho}",
                                        )
                                    },
                                    onFailure = {
                                        ConnectionCheckState.Error(it.message ?: "连接失败，请核对配置")
                                    },
                                )
                            }
                        },
                        onSave = {
                            persistSettings()
                            Toast.makeText(context, "配置已加密保存", Toast.LENGTH_SHORT).show()
                        },
                    )
                }

                HomeTab.CAPTURE -> {
                    CaptureAndPersonaSection(
                        personaHint = personaHint,
                        imageDetailMode = imageDetailMode,
                        maxFrames = maxFrames,
                        onPersonaChange = {
                            personaHint = it
                            store.savePersonaHint(it)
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

            // Subtle Privacy Footer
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
}

@Composable
private fun ModelConfigSection(
    activePreset: ProviderPreset,
    baseUrl: String,
    model: String,
    apiKey: String,
    showApiKey: Boolean,
    showAdvanced: Boolean,
    checkState: ConnectionCheckState,
    onOpenProviderPicker: () -> Unit,
    onModelChange: (String) -> Unit,
    onBaseUrlChange: (String) -> Unit,
    onApiKeyChange: (String) -> Unit,
    onToggleShowApiKey: () -> Unit,
    onToggleAdvanced: () -> Unit,
    onResetPresetDefaults: () -> Unit,
    onTestConnection: () -> Unit,
    onSave: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme

    FlatCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Provider Picker Trigger Row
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

            // Single-row scrollable recommended models for active provider
            if (activePreset.recommendedModels.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "推荐视觉模型",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(activePreset.recommendedModels) { candidate ->
                            FilterChip(
                                selected = model.trim() == candidate,
                                onClick = { onModelChange(candidate) },
                                label = { Text(candidate, style = MaterialTheme.typography.labelMedium) },
                            )
                        }
                    }
                }
            }

            // API Key input with Show/Hide toggle
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth(),
                value = apiKey,
                onValueChange = onApiKeyChange,
                label = { Text("API Key（本机 Keystore 加密保存）") },
                placeholder = { Text("粘贴 ${activePreset.shortName} 的 API Key") },
                visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(
                        onClick = onToggleShowApiKey,
                        contentPadding = PaddingValues(horizontal = 10.dp),
                    ) {
                        Text(if (showApiKey) "隐藏" else "显示", style = MaterialTheme.typography.labelMedium)
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
            )

            // Collapsible Advanced Section (Base URL & Custom Model Name)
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
                            "高级设置（接口地址 / 模型名）"
                        } else {
                            "高级设置 · ${model.ifBlank { "未填模型" }}"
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
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(),
                        value = baseUrl,
                        onValueChange = onBaseUrlChange,
                        label = { Text("Base URL（OpenAI 兼容地址）") },
                        placeholder = { Text("https://api.openai.com/v1") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                    )
                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(),
                        value = model,
                        onValueChange = onModelChange,
                        label = { Text("视觉模型名 / 接入点 ID") },
                        placeholder = { Text("例如 gpt-4.1-mini / qwen-vl-max") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                    )
                    if (!activePreset.requiresManualSetup) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(onClick = onResetPresetDefaults) {
                                Text("恢复 ${activePreset.shortName} 默认地址与模型")
                            }
                        }
                    }
                }
            }

            // Connection Test Result Banner
            val dark = isSystemInDarkTheme()
            val successColor = if (dark) Color(0xFF34D399) else Color(0xFF13865B)
            val errorColor = if (dark) Color(0xFFF87171) else Color(0xFFCC3B3B)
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

            // Action Buttons Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                    enabled = checkState !is ConnectionCheckState.Testing,
                    border = BorderStroke(1.dp, colors.outline),
                    onClick = onTestConnection,
                ) {
                    if (checkState is ConnectionCheckState.Testing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("测试中…")
                    } else {
                        Text("测试连接")
                    }
                }

                Button(
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                    onClick = onSave,
                ) {
                    Text("保存配置", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun CaptureAndPersonaSection(
    personaHint: String,
    imageDetailMode: ImageDetailMode,
    maxFrames: Int,
    onPersonaChange: (String) -> Unit,
    onDetailModeChange: (ImageDetailMode) -> Unit,
    onMaxFramesChange: (Int) -> Unit,
    onMaxFramesFinished: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Persona Card
        FlatCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "回复风格与身份人设（可选）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(ChatPresets.personaStarters) { (label, prompt) ->
                        FilterChip(
                            selected = personaHint.trim() == prompt,
                            onClick = { onPersonaChange(prompt) },
                            label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                        )
                    }
                }
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = personaHint,
                    onValueChange = onPersonaChange,
                    placeholder = { Text("例如：我是项目负责人，语气礼貌干练，不轻易承诺死时间") },
                    maxLines = 3,
                    shape = RoundedCornerShape(12.dp),
                )
            }
        }

        // Image Quality & Max Frames Card
        FlatCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                    text = "手动滑屏停顿约 0.4 秒自动抓帧并轻震提示，回滑已读画面自动去重。",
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
            text = "各服务商的 API Key 独立加密保存，可随时切换",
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

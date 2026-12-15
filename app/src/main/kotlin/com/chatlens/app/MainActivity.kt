package com.chatlens.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.chatlens.app.overlay.FloatingAssistantService
import com.chatlens.app.storage.AppSettings
import com.chatlens.app.storage.SettingsStore
import com.chatlens.core.ai.ProviderPresets

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = SettingsStore(this)
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF4F5BD5),
                    background = Color(0xFFF5F6FA),
                    surface = Color.White,
                    onBackground = Color(0xFF1E2235),
                    onSurface = Color(0xFF1E2235),
                ),
            ) {
                ChatLensHomeScreen(store = store)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatLensHomeScreen(store: SettingsStore) {
    val context = LocalContext.current
    val initial = remember { store.load() }

    var presetId by remember { mutableStateOf(initial.presetId) }
    var baseUrl by remember { mutableStateOf(initial.baseUrl) }
    var apiKey by remember { mutableStateOf(initial.apiKey) }
    var model by remember { mutableStateOf(initial.model) }
    var personaHint by remember { mutableStateOf(initial.personaHint) }
    var maxFrames by remember { mutableIntStateOf(initial.maxFrames) }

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

    fun persistSettings(): AppSettings {
        val current = AppSettings(
            presetId = presetId,
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
            personaHint = personaHint,
            maxFrames = maxFrames,
        )
        store.save(current)
        return current
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF5F6FA))
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "屏语 · ChatLens",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = Color(0xFF1E2235),
        )
        Text(
            text = "悬浮球手动滚屏读聊天：停顿自动抓帧、自动去重、AI 总结并给出一键复制的回复建议（不注入微信、不自动发送）。",
            style = MaterialTheme.typography.bodyMedium,
            color = Color(0xFF646B80),
        )

        // Launch & Permissions Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("1. 悬浮球与权限", fontWeight = FontWeight.SemiBold)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (hasOverlayPermission) "悬浮窗权限：已开启" else "悬浮窗权限：未开启",
                        color = if (hasOverlayPermission) Color(0xFF22B07D) else Color(0xFFD9534F),
                    )
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}"),
                            )
                            context.startActivity(intent)
                            hasOverlayPermission = Settings.canDrawOverlays(context)
                        },
                    ) {
                        Text(if (hasOverlayPermission) "查看" else "去开启")
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("通知栏状态提醒（Android 13+）")
                        OutlinedButton(
                            onClick = { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                        ) {
                            Text("授权")
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4F5BD5)),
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
                            Toast.makeText(context, "悬浮球已开启，可切到聊天软件点击「屏语」", Toast.LENGTH_SHORT).show()
                        },
                    ) {
                        Text("开启悬浮球")
                    }
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(context, FloatingAssistantService::class.java).apply {
                                action = FloatingAssistantService.ACTION_STOP
                            }
                            context.startService(intent)
                        },
                    ) {
                        Text("关闭")
                    }
                }
            }
        }

        // AI Provider Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("2. 视觉大模型配置（OpenAI 兼容）", fontWeight = FontWeight.SemiBold)

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (preset in ProviderPresets.all) {
                        FilterChip(
                            selected = presetId == preset.id,
                            onClick = {
                                presetId = preset.id
                                if (preset.baseUrl.isNotBlank()) baseUrl = preset.baseUrl
                                if (preset.defaultModel.isNotBlank()) model = preset.defaultModel
                            },
                            label = { Text(preset.id.uppercase()) },
                        )
                    }
                }

                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Base URL") },
                    singleLine = true,
                )
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("多模态视觉模型名（如 qwen-vl-max / gemini-2.5-flash）") },
                    singleLine = true,
                )
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key（使用 Android Keystore 加密保存在本机）") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = personaHint,
                    onValueChange = { personaHint = it },
                    label = { Text("沟通人设 / 风格偏好（可选）") },
                    placeholder = { Text("例如：我是项目负责人，语气礼貌干练，不轻易承诺死时间") },
                    maxLines = 2,
                )

                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        persistSettings()
                        Toast.makeText(context, "配置已加密保存", Toast.LENGTH_SHORT).show()
                    },
                ) {
                    Text("保存配置")
                }
            }
        }

        // Scroll sampling card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("3. 手动滑屏采样策略", fontWeight = FontWeight.SemiBold)
                Text(
                    text = "每 250ms 轻量检测一次画面变动；快速滑动时自动跳过拖影，手指停顿 ~0.4 秒且出现 12% 以上新内容时自动落帧并轻震提示，回滑已读内容自动去重。",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF646B80),
                )
                Text("单次会话最多采集：$maxFrames 屏", fontWeight = FontWeight.Medium)
                Slider(
                    value = maxFrames.toFloat(),
                    onValueChange = { maxFrames = it.toInt() },
                    valueRange = 4f..20f,
                    steps = 15,
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

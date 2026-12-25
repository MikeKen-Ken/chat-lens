package com.chatlens.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.util.Base64
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.chatlens.core.ai.CapturedFrame
import com.chatlens.core.ai.ChatAnalysisResult
import com.chatlens.core.ai.ChatPresets
import com.chatlens.core.ai.ImageDetailMode
import com.chatlens.core.ai.RequestCostEstimator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface ImportAnalyzePhase {
    data object LoadingImages : ImportAnalyzePhase
    data object PreSend : ImportAnalyzePhase
    data class Analyzing(
        val statusText: String,
        val partial: ChatAnalysisResult? = null,
    ) : ImportAnalyzePhase
    data class Result(val analysis: ChatAnalysisResult) : ImportAnalyzePhase
    data class Error(val message: String) : ImportAnalyzePhase
}

private val IMPORT_URL_PATTERN = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
private val IMPORT_VERIFY_CODE_PATTERN = Regex("""验证码|校验码|动态码""")
private val IMPORT_MONEY_RISK_PATTERN = Regex("""转账|汇款|银行卡|安全账户|打款|刷单""")

private fun detectImportLocalRiskHints(result: ChatAnalysisResult): List<String> {
    val combined = buildString {
        append(result.summary)
        append('\n')
        for (reply in result.replies) {
            append(reply.text)
            append('\n')
        }
    }
    val hints = mutableListOf<String>()
    if (IMPORT_URL_PATTERN.containsMatchIn(combined)) {
        hints += "外部链接"
    }
    if (IMPORT_VERIFY_CODE_PATTERN.containsMatchIn(combined)) {
        hints += "验证码"
    }
    if (IMPORT_MONEY_RISK_PATTERN.containsMatchIn(combined)) {
        hints += "转账/汇款/银行卡"
    }
    return hints
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ImportAnalyzeScreenContent(
    state: ImportUiState,
    cropSensitiveBars: Boolean,
    textOnlyRefine: Boolean,
    imageDetailMode: ImageDetailMode,
    activeModelId: String,
    relationId: String,
    goalId: String,
    selectedReplyStyleIds: List<String>,
    repliesPerStyle: Int,
    personaHint: String,
    onBack: () -> Unit,
    onPickImages: () -> Unit,
    onRemoveFrame: (Long) -> Unit,
    onApplyMaskRects: (Long, List<RectF>) -> Unit,
    onMaskTopHeaderAll: () -> Unit,
    onToggleCropSensitiveBars: (Boolean) -> Unit,
    onToggleTextOnlyRefine: (Boolean) -> Unit,
    onRelationChange: (String) -> Unit,
    onGoalChange: (String) -> Unit,
    onOpenReplyStyleSheet: () -> Unit,
    onOpenPersonaSheet: () -> Unit,
    onExtraInstructionChange: (String) -> Unit,
    onConsumeExpandSettings: () -> Unit,
    onStartAnalyze: () -> Unit,
    onRetryAnalyze: () -> Unit,
    onReturnToResult: () -> Unit,
    onCancelAnalyze: () -> Unit,
    onQuickRefine: (label: String, prompt: String) -> Unit,
    onCustomRefine: (instruction: String) -> Unit,
    onEditSettingsFromResult: () -> Unit,
    onOpenArchive: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onCopyText: (label: String, text: String, isSensitive: Boolean) -> Unit,
    onCopyAndReturn: (text: String) -> Unit,
    onReturnToSourceApp: () -> Unit,
    onRequestDeleteOriginalImages: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val successColor = if (dark) Color(0xFF34D399) else Color(0xFF13865B)
    val warnColor = if (dark) Color(0xFFFBBF24) else Color(0xFFB45309)
    val errorColor = if (dark) Color(0xFFF87171) else Color(0xFFCC3B3B)

    val phase = state.phase
    val frames = state.frames
    val thumbCache = remember(state.generationId) { LruCache<String, ImageBitmap>(24) }

    var previewUid by remember(state.generationId) { mutableStateOf<Long?>(null) }
    var expandSettings by remember { mutableStateOf(false) }
    var customRefineText by remember { mutableStateOf("") }
    var lastCopiedText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(state.expandSettingsOnPreSend) {
        if (state.expandSettingsOnPreSend) {
            expandSettings = true
            onConsumeExpandSettings()
        }
    }

    LaunchedEffect(frames.size) {
        val activeUid = previewUid
        if (activeUid != null && frames.none { it.uid == activeUid }) {
            previewUid = null
        }
    }

    val canDeleteGalleryOriginals = state.deletableMediaStoreUris.isNotEmpty()

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Top bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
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
                    text = when (phase) {
                        is ImportAnalyzePhase.Result -> "分析结果 · ${frames.size} 屏"
                        else -> "截图分析"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = colors.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (phase is ImportAnalyzePhase.Result && !state.lastArchiveRecordId.isNullOrBlank()) {
                    TextButton(
                        onClick = { onOpenArchive(state.lastArchiveRecordId) },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("留档", style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (phase !is ImportAnalyzePhase.LoadingImages && phase !is ImportAnalyzePhase.Analyzing) {
                    TextButton(
                        onClick = onPickImages,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("重选", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (phase) {
                ImportAnalyzePhase.LoadingImages -> {
                    FlatCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 28.dp)) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(30.dp))
                            Text(
                                text = "正在解析并智能切分截图…",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                            )
                            Text(
                                text = "长截图会自动按屏高均匀带重叠切分，避免文字过小",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }

                is ImportAnalyzePhase.Analyzing -> {
                    FlatCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 28.dp)) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(30.dp))
                            Text(
                                text = phase.statusText,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                            )
                            OutlinedButton(
                                onClick = onCancelAnalyze,
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text("取消分析")
                            }
                        }
                    }
                    val partial = phase.partial
                    if (partial != null && (partial.summary.isNotBlank() || partial.replies.isNotEmpty())) {
                        if (partial.summary.isNotBlank()) {
                            FlatCard(contentPadding = PaddingValues(12.dp)) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = "对话脉络（生成中…）",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.primary,
                                    )
                                    Text(
                                        text = partial.summary,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.onSurface,
                                    )
                                }
                            }
                        }
                        for (reply in partial.replies) {
                            FlatCard(contentPadding = PaddingValues(12.dp)) {
                                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        text = reply.style.ifBlank { "候选回复" },
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.primary,
                                    )
                                    Text(
                                        text = reply.text,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.onSurface,
                                    )
                                }
                            }
                        }
                    }
                }

                is ImportAnalyzePhase.Error -> {
                    FlatCard(
                        borderColor = errorColor.copy(alpha = 0.5f),
                        contentPadding = PaddingValues(14.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Warning,
                                    contentDescription = null,
                                    tint = errorColor,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    text = "分析失败",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = errorColor,
                                )
                            }
                            Text(
                                text = phase.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurface,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (frames.isNotEmpty()) {
                                    Button(
                                        onClick = onRetryAnalyze,
                                        shape = RoundedCornerShape(10.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Refresh,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("重试分析")
                                    }
                                }
                                if (state.session != null) {
                                    OutlinedButton(
                                        onClick = onReturnToResult,
                                        shape = RoundedCornerShape(10.dp),
                                    ) {
                                        Text("返回结果")
                                    }
                                }
                                OutlinedButton(
                                    onClick = onOpenSettings,
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Settings,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("去设置")
                                }
                            }
                        }
                    }
                }

                ImportAnalyzePhase.PreSend -> {
                    if (frames.isEmpty()) {
                        FlatCard(contentPadding = PaddingValues(18.dp)) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = "还没有可分析的截图",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                Text(
                                    text = "可选择相册中的聊天截图，或在微信长截图后直接点「分享 → 屏语」",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                                Button(
                                    onClick = onPickImages,
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Add,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("选择截图")
                                }
                            }
                        }
                    } else {
                        val summaryLine = if (state.longScreenshotCount > 0) {
                            "已将 ${state.sourceImageCount} 张图（含 ${state.longScreenshotCount} 张长截图）切分为 ${frames.size} 屏"
                        } else {
                            "已准备 ${frames.size} 张聊天截图，点击缩略图可放大检查"
                        }
                        Surface(
                            color = colors.primaryContainer.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = summaryLine,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.onPrimaryContainer,
                                )
                                if (state.wasAutoSortedByTime) {
                                    Text(
                                        text = "已按截图时间从早到晚自动排序，防止聊天顺序倒置",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onPrimaryContainer.copy(alpha = 0.85f),
                                    )
                                }
                                if (state.droppedTopSlicesCount > 0) {
                                    Text(
                                        text = "截图超过单次屏数上限，已自动保留最新（底部）${frames.size} 屏（跳过前面 ${state.droppedTopSlicesCount} 屏）",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = warnColor,
                                    )
                                }
                                if (state.failedSlicesCount > 0) {
                                    Text(
                                        text = "有 ${state.failedSlicesCount} 屏解码失败已跳过",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = errorColor,
                                    )
                                }
                                if (state.skippedCount > 0) {
                                    Text(
                                        text = "已忽略 ${state.skippedCount} 个不支持或无法读取的项目",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        val blankFrameNumbers = frames.mapIndexedNotNull { idx, item ->
                            if (item.uid in state.lowEntropyFrameUids) idx + 1 else null
                        }
                        if (blankFrameNumbers.isNotEmpty()) {
                            Surface(
                                color = warnColor.copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, warnColor.copy(alpha = 0.45f)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "⚠ 检测到第 ${blankFrameNumbers.joinToString("、")} 屏疑似黑屏/纯色空白（可能受隐私防截屏保护），建议删除后再分析以节省费用。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = warnColor,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                )
                            }
                        }

                        // Thumbnail strip with stable uid keys
                        FlatCard(contentPadding = PaddingValues(12.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = "待发送截图（${frames.size} 屏 · 点图预览 · × 删除）",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    itemsIndexed(frames, key = { _, item -> item.uid }) { idx, item ->
                                        ImportFrameThumbnailCard(
                                            displayIndex = idx,
                                            item = item,
                                            isLikelyBlank = item.uid in state.lowEntropyFrameUids,
                                            cache = thumbCache,
                                            onClick = { previewUid = item.uid },
                                            onRemove = { onRemoveFrame(item.uid) },
                                        )
                                    }
                                }
                            }
                        }

                        // Privacy crop switch + one-tap top contact header mask
                        FlatCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 10.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = "隐私裁剪：遮蔽状态栏与底栏",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.onSurface,
                                        )
                                        Text(
                                            text = "长图按宽度比例仅裁顶底窄边；点大图可手动涂抹打码",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = cropSensitiveBars,
                                        onCheckedChange = onToggleCropSensitiveBars,
                                    )
                                }
                                OutlinedButton(
                                    onClick = onMaskTopHeaderAll,
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = "一键遮挡顶部联系人栏（隐藏备注名/群名）",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }

                        // Collapsible reply settings
                        FlatCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { expandSettings = !expandSettings }
                                        .padding(vertical = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = "回复风格与设定",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.onSurface,
                                        )
                                        Text(
                                            text = ChatPresets.formatPreSendSettingsSummary(
                                                relationId = relationId,
                                                goalId = goalId,
                                                selectedStyleIds = selectedReplyStyleIds,
                                                repliesPerStyle = repliesPerStyle,
                                                personaHint = personaHint,
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Icon(
                                        imageVector = if (expandSettings) {
                                            Icons.Rounded.KeyboardArrowUp
                                        } else {
                                            Icons.Rounded.KeyboardArrowDown
                                        },
                                        contentDescription = null,
                                        tint = colors.onSurfaceVariant,
                                    )
                                }
                                AnimatedVisibility(visible = expandSettings) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        HorizontalDivider(color = colors.outline.copy(alpha = 0.55f))
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            CompactDropdownField(
                                                modifier = Modifier.weight(1f),
                                                caption = "对方关系",
                                                selectedId = relationId,
                                                defaultId = ChatPresets.defaultRelationId,
                                                options = ChatPresets.relationOptions.map { it.id to it.label },
                                                onSelect = onRelationChange,
                                            )
                                            CompactDropdownField(
                                                modifier = Modifier.weight(1f),
                                                caption = "沟通目的",
                                                selectedId = goalId,
                                                defaultId = ChatPresets.defaultGoalId,
                                                options = ChatPresets.goalOptions.map { it.id to it.label },
                                                onSelect = onGoalChange,
                                            )
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            OutlinedButton(
                                                modifier = Modifier.weight(1f),
                                                onClick = onOpenReplyStyleSheet,
                                                shape = RoundedCornerShape(10.dp),
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                            ) {
                                                Text(
                                                    text = "表达语气 (${if (selectedReplyStyleIds.isEmpty()) "自动" else "${selectedReplyStyleIds.size}种"})",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            OutlinedButton(
                                                modifier = Modifier.weight(1f),
                                                onClick = onOpenPersonaSheet,
                                                shape = RoundedCornerShape(10.dp),
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                            ) {
                                                Text(
                                                    text = if (personaHint.isBlank()) "身份偏好" else "身份偏好 · 已填",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = state.extraInstruction,
                            onValueChange = onExtraInstructionChange,
                            label = { Text("额外要求（可选）") },
                            placeholder = { Text("例如：帮我委婉拒绝 / 约明天下午 3 点") },
                            maxLines = 3,
                            shape = RoundedCornerShape(12.dp),
                        )
                    }
                }

                is ImportAnalyzePhase.Result -> {
                    val result = phase.analysis
                    val warningLines = buildList {
                        if (result.riskWarning.isNotBlank()) {
                            add("⚠ 风险提示：${result.riskWarning.trim()}")
                        }
                        val localHints = detectImportLocalRiskHints(result)
                        if (localHints.isNotEmpty()) {
                            add("⚠ 安全提醒：检测到${localHints.joinToString("；")}，请核实对方身份后再操作（不限制正常复制）。")
                        }
                    }
                    if (warningLines.isNotEmpty()) {
                        Surface(
                            color = warnColor.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, warnColor.copy(alpha = 0.45f)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = warningLines.joinToString("\n"),
                                style = MaterialTheme.typography.bodySmall,
                                color = warnColor,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            )
                        }
                    }

                    // Convenient privacy/navigation row for shared screenshots
                    if (state.launchedFromShare || canDeleteGalleryOriginals) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (state.launchedFromShare) {
                                OutlinedButton(
                                    onClick = onReturnToSourceApp,
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = "返回原应用",
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                    )
                                }
                            }
                            if (canDeleteGalleryOriginals) {
                                OutlinedButton(
                                    onClick = onRequestDeleteOriginalImages,
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Delete,
                                        contentDescription = null,
                                        tint = errorColor,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "删相册原图",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = errorColor,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }

                    if (result.summary.isNotBlank()) {
                        CollapsibleResultSection(
                            title = "对话脉络",
                            initiallyExpanded = result.replies.isEmpty(),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                SelectionContainer {
                                    Text(
                                        text = result.summary,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.onSurface,
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    TextButton(
                                        onClick = { onCopyText("对话脉络", result.summary, true) },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    ) {
                                        Text("复制脉络", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                    if (result.keyPoints.isNotEmpty()) {
                        CollapsibleResultSection(
                            title = "关键信息 · ${result.keyPoints.size} 条",
                            initiallyExpanded = false,
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                for (kp in result.keyPoints) {
                                    Text(
                                        text = "• $kp",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    if (result.openQuestions.isNotEmpty()) {
                        CollapsibleResultSection(
                            title = "待确认点 · ${result.openQuestions.size} 条",
                            titleColor = warnColor,
                            initiallyExpanded = false,
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                for (oq in result.openQuestions) {
                                    Text(
                                        text = "• $oq",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = warnColor,
                                    )
                                }
                            }
                        }
                    }

                    if (result.replies.isNotEmpty()) {
                        Text(
                            text = "建议回复（点卡片复制，或点「复制并返回」）",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        val grouped = result.replies.groupBy { it.style.ifBlank { "回复" } }
                        for ((styleName, list) in grouped) {
                            Text(
                                text = "$styleName · ${list.size} 条",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = colors.primary,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                            for (reply in list) {
                                val copied = lastCopiedText == reply.text
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable {
                                            lastCopiedText = reply.text
                                            onCopyText("回复", reply.text, false)
                                        },
                                    color = if (copied) successColor.copy(alpha = 0.12f) else colors.surface,
                                    border = BorderStroke(
                                        width = 1.dp,
                                        color = if (copied) successColor.copy(alpha = 0.6f) else colors.outline,
                                    ),
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = reply.intent.ifBlank { "候选回复" },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.onSurfaceVariant,
                                                modifier = Modifier.weight(1f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Surface(
                                                    color = if (copied) successColor.copy(alpha = 0.18f) else colors.surfaceVariant,
                                                    shape = RoundedCornerShape(8.dp),
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                                                    ) {
                                                        if (copied) {
                                                            Icon(
                                                                imageVector = Icons.Rounded.Check,
                                                                contentDescription = null,
                                                                tint = successColor,
                                                                modifier = Modifier.size(12.dp),
                                                            )
                                                        }
                                                        Text(
                                                            text = if (copied) "已复制" else "复制",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            fontWeight = FontWeight.SemiBold,
                                                            color = if (copied) successColor else colors.onSurfaceVariant,
                                                            maxLines = 1,
                                                        )
                                                    }
                                                }
                                                Surface(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .clickable {
                                                            lastCopiedText = reply.text
                                                            if (state.launchedFromShare) {
                                                                onCopyAndReturn(reply.text)
                                                            } else {
                                                                onCopyText("回复", reply.text, false)
                                                            }
                                                        },
                                                    color = colors.primaryContainer,
                                                    shape = RoundedCornerShape(8.dp),
                                                ) {
                                                    Text(
                                                        text = if (state.launchedFromShare) "复制并返回" else "复制",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = colors.onPrimaryContainer,
                                                        maxLines = 1,
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = reply.text,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = colors.onSurface,
                                        )
                                    }
                                }
                            }
                        }
                    } else if (result.rawText.isNotBlank()) {
                        FlatCard(contentPadding = PaddingValues(12.dp)) {
                            SelectionContainer {
                                Text(
                                    text = result.rawText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurface,
                                )
                            }
                        }
                    }

                    FlatCard(contentPadding = PaddingValues(12.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "换个语气或继续追问",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                QuickTogglePill(
                                    label = if (textOnlyRefine) "省流微调 ✓" else "省流微调",
                                    highlighted = textOnlyRefine,
                                    onClick = { onToggleTextOnlyRefine(!textOnlyRefine) },
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                QuickTogglePill(
                                    label = "换设定",
                                    highlighted = true,
                                    onClick = onEditSettingsFromResult,
                                )
                                for ((label, prompt) in ChatPresets.quickRefineOptions) {
                                    QuickTogglePill(
                                        label = label,
                                        highlighted = false,
                                        onClick = { onQuickRefine(label, prompt) },
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    modifier = Modifier.weight(1f),
                                    value = customRefineText,
                                    onValueChange = { customRefineText = it },
                                    placeholder = { Text("自定义要求，如：约明天下午 3 点") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(10.dp),
                                )
                                Button(
                                    onClick = {
                                        val trimmed = customRefineText.trim()
                                        if (trimmed.isNotEmpty()) {
                                            onCustomRefine(trimmed)
                                            customRefineText = ""
                                        }
                                    },
                                    enabled = customRefineText.isNotBlank(),
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                ) {
                                    Text("重写")
                                }
                            }
                        }
                    }
                }
            }
        }

        // Fixed bottom bar in PreSend state with token/payload budget estimator
        if (phase is ImportAnalyzePhase.PreSend && frames.isNotEmpty()) {
            val continueFromResult = state.canReturnToResult && state.session != null && !state.framesChangedSinceSession
            val budget = remember(frames, imageDetailMode, activeModelId, state.extraInstruction) {
                RequestCostEstimator.estimate(
                    frames = frames.map { it.frame },
                    imageDetailMode = imageDetailMode,
                    modelId = activeModelId,
                    extraTextChars = state.extraInstruction.length,
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = budget.warningMessage ?: "预计 ${RequestCostEstimator.formatTokens(budget.estimatedInputTokens)} tokens · ${RequestCostEstimator.formatPayloadSize(budget.estimatedPayloadBytes)}（${imageDetailMode.label}）",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (budget.isOverBudgetWarning) warnColor else colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = if (continueFromResult) onReturnToResult else onPickImages,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.height(46.dp),
                    ) {
                        Text(if (continueFromResult) "返回结果" else "重选")
                    }
                    Button(
                        onClick = onStartAnalyze,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp),
                    ) {
                        Text(
                            text = if (continueFromResult) {
                                "按新设定续写（${frames.size} 屏）"
                            } else {
                                "开始分析（${frames.size} 屏）"
                            },
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }

    val previewIndex = previewUid?.let { uid -> frames.indexOfFirst { it.uid == uid } } ?: -1
    if (previewIndex in frames.indices) {
        ImportFramePreviewDialog(
            frames = frames,
            index = previewIndex,
            onChangeIndex = { nextIdx ->
                if (nextIdx in frames.indices) {
                    previewUid = frames[nextIdx].uid
                }
            },
            onApplyMaskRects = { targetUid, rects ->
                onApplyMaskRects(targetUid, rects)
            },
            onDismiss = { previewUid = null },
            onDelete = {
                val targetUid = frames[previewIndex].uid
                val nextUid = when {
                    previewIndex + 1 < frames.size -> frames[previewIndex + 1].uid
                    previewIndex - 1 >= 0 -> frames[previewIndex - 1].uid
                    else -> null
                }
                previewUid = nextUid
                onRemoveFrame(targetUid)
            },
        )
    }
}

@Composable
private fun CollapsibleResultSection(
    title: String,
    initiallyExpanded: Boolean,
    titleColor: Color = MaterialTheme.colorScheme.primary,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    FlatCard(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { expanded = !expanded }
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = titleColor,
                )
                Icon(
                    imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    HorizontalDivider(color = colors.outline.copy(alpha = 0.5f))
                    content()
                }
            }
        }
    }
}

@Composable
private fun ImportFrameThumbnailCard(
    displayIndex: Int,
    item: ImportFrameItem,
    isLikelyBlank: Boolean,
    cache: LruCache<String, ImageBitmap>,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val cacheKey = "${item.uid}|${item.frame.jpegBase64.hashCode()}"
    val bitmap by produceState<ImageBitmap?>(initialValue = cache.get(cacheKey), cacheKey) {
        val cached = cache.get(cacheKey)
        if (cached != null) {
            value = cached
        } else {
            val decoded = withContext(Dispatchers.Default) {
                decodeBase64Thumbnail(item.frame.jpegBase64, sampleSize = 4, useRgb565 = true)
            }
            if (decoded != null) {
                cache.put(cacheKey, decoded)
            }
            value = decoded
        }
    }
    Box(modifier = Modifier.width(86.dp)) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onClick),
            color = colors.surfaceVariant.copy(alpha = 0.55f),
            border = BorderStroke(1.dp, colors.outline),
            shape = RoundedCornerShape(10.dp),
        ) {
            Column(
                modifier = Modifier.padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val img = bitmap
                if (img != null) {
                    Image(
                        bitmap = img,
                        contentDescription = "第 ${displayIndex + 1} 屏",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(132.dp)
                            .clip(RoundedCornerShape(6.dp)),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(132.dp)
                            .background(colors.surfaceVariant, RoundedCornerShape(6.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                }
                Text(
                    text = if (isLikelyBlank) "第 ${displayIndex + 1} 屏 · 疑空" else "第 ${displayIndex + 1} 屏",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isLikelyBlank) Color(0xFFD97706) else colors.onSurfaceVariant,
                    fontWeight = if (isLikelyBlank) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(36.dp)
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.TopEnd,
        ) {
            Surface(
                modifier = Modifier
                    .padding(2.dp)
                    .size(22.dp),
                color = Color(0xCC111827),
                shape = CircleShape,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "删除第 ${displayIndex + 1} 屏",
                        tint = Color.White,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ImportFramePreviewDialog(
    frames: List<ImportFrameItem>,
    index: Int,
    onChangeIndex: (Int) -> Unit,
    onApplyMaskRects: (Long, List<RectF>) -> Unit,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
) {
    val item = frames[index]
    val frame = item.frame
    val total = frames.size
    var maskMode by remember(item.uid) { mutableStateOf(false) }
    var draftRects by remember(item.uid) { mutableStateOf<List<RectF>>(emptyList()) }
    var dragStart by remember(item.uid) { mutableStateOf<Offset?>(null) }
    var dragEnd by remember(item.uid) { mutableStateOf<Offset?>(null) }

    val bitmap by produceState<ImageBitmap?>(initialValue = null, frame.jpegBase64) {
        value = withContext(Dispatchers.Default) {
            decodeBase64Thumbnail(frame.jpegBase64, sampleSize = 1, useRgb565 = true)
        }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            securePolicy = SecureFlagPolicy.SecureOn,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF00B0E14))
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "第 ${index + 1} / $total 屏 · ${frame.width}×${frame.height}",
                    style = MaterialTheme.typography.titleSmall,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { maskMode = !maskMode }) {
                        Text(
                            if (maskMode) "退出打码" else "涂抹打码",
                            color = if (maskMode) Color(0xFFFBBF24) else Color(0xFF93C5FD),
                        )
                    }
                    TextButton(onClick = onDelete) {
                        Text("删除", color = Color(0xFFF87171))
                    }
                    TextButton(onClick = onDismiss) {
                        Text("关闭", color = Color.White)
                    }
                }
            }
            if (maskMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (draftRects.isEmpty()) "在图上拖动框选要遮挡的姓名/账号/敏感消息" else "已框选 ${draftRects.size} 处",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFFDE68A),
                        modifier = Modifier.weight(1f),
                    )
                    if (draftRects.isNotEmpty()) {
                        TextButton(onClick = { draftRects = draftRects.dropLast(1) }) {
                            Text("撤销", color = Color.White)
                        }
                        TextButton(
                            onClick = {
                                val toApply = draftRects
                                draftRects = emptyList()
                                maskMode = false
                                onApplyMaskRects(item.uid, toApply)
                            },
                        ) {
                            Text("应用打码", color = Color(0xFF34D399), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .let { base -> if (maskMode) base else base.verticalScroll(rememberScrollState()) },
                contentAlignment = Alignment.Center,
            ) {
                val img = bitmap
                if (img != null) {
                    val imgRatio = (img.width.toFloat() / img.height.coerceAtLeast(1).toFloat()).coerceIn(0.2f, 5f)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(imgRatio),
                    ) {
                        Image(
                            bitmap = img,
                            contentDescription = "截图放大预览",
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier.fillMaxSize(),
                        )
                        if (maskMode) {
                            Canvas(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .pointerInput(item.uid, maskMode) {
                                        detectDragGestures(
                                            onDragStart = { offset ->
                                                dragStart = offset
                                                dragEnd = offset
                                            },
                                            onDrag = { change, _ ->
                                                change.consume()
                                                dragEnd = change.position
                                            },
                                            onDragEnd = {
                                                val s = dragStart
                                                val e = dragEnd
                                                if (s != null && e != null && size.width > 0 && size.height > 0) {
                                                    val left = (minOf(s.x, e.x) / size.width).coerceIn(0f, 1f)
                                                    val top = (minOf(s.y, e.y) / size.height).coerceIn(0f, 1f)
                                                    val right = (maxOf(s.x, e.x) / size.width).coerceIn(0f, 1f)
                                                    val bottom = (maxOf(s.y, e.y) / size.height).coerceIn(0f, 1f)
                                                    if (right - left >= 0.02f && bottom - top >= 0.01f) {
                                                        draftRects = draftRects + RectF(left, top, right, bottom)
                                                    }
                                                }
                                                dragStart = null
                                                dragEnd = null
                                            },
                                            onDragCancel = {
                                                dragStart = null
                                                dragEnd = null
                                            },
                                        )
                                    },
                            ) {
                                for (r in draftRects) {
                                    drawRect(
                                        color = Color(0xE6181C28),
                                        topLeft = Offset(r.left * size.width, r.top * size.height),
                                        size = Size((r.right - r.left) * size.width, (r.bottom - r.top) * size.height),
                                    )
                                }
                                val s = dragStart
                                val e = dragEnd
                                if (s != null && e != null) {
                                    val l = minOf(s.x, e.x)
                                    val t = minOf(s.y, e.y)
                                    drawRect(
                                        color = Color(0xAA181C28),
                                        topLeft = Offset(l, t),
                                        size = Size(kotlin.math.abs(e.x - s.x), kotlin.math.abs(e.y - s.y)),
                                    )
                                }
                            }
                        }
                    }
                } else {
                    CircularProgressIndicator(color = Color.White)
                }
            }
            if (total > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(
                        onClick = { if (index > 0) onChangeIndex(index - 1) },
                        enabled = index > 0,
                    ) {
                        Text(
                            "上一屏",
                            color = if (index > 0) Color.White else Color.White.copy(alpha = 0.35f),
                        )
                    }
                    TextButton(
                        onClick = { if (index < frames.lastIndex) onChangeIndex(index + 1) },
                        enabled = index < frames.lastIndex,
                    ) {
                        Text(
                            "下一屏",
                            color = if (index < frames.lastIndex) Color.White else Color.White.copy(alpha = 0.35f),
                        )
                    }
                }
            }
        }
    }
}

private fun decodeBase64Thumbnail(
    jpegBase64: String,
    sampleSize: Int,
    useRgb565: Boolean,
): ImageBitmap? {
    if (jpegBase64.isBlank()) return null
    val bytes = runCatching { Base64.decode(jpegBase64, Base64.DEFAULT) }.getOrNull() ?: return null
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sampleSize.coerceAtLeast(1)
        if (useRgb565) {
            inPreferredConfig = Bitmap.Config.RGB_565
        }
    }
    return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap() }.getOrNull()
}

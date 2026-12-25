package com.chatlens.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.chatlens.core.ai.ChatPresets
import com.chatlens.core.ai.ImageDetailMode
import com.chatlens.core.capture.CaptureMode
import com.chatlens.core.capture.ScrollDirection

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReplyStyleSheetContent(
    selectedReplyStyleIds: List<String>,
    repliesPerStyle: Int,
    onRepliesPerStyleChange: (Int) -> Unit,
    onToggleReplyStyle: (String) -> Unit,
    onClearReplyStyles: () -> Unit,
    onResetReplyStyles: () -> Unit,
    onDone: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
            .padding(bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "表达语气",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = colors.onSurface,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selectedReplyStyleIds.isNotEmpty()) {
                    TextButton(
                        onClick = onClearReplyStyles,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text("清空", style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (selectedReplyStyleIds != ChatPresets.defaultReplyStyleIds) {
                    TextButton(
                        onClick = onResetReplyStyles,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text("恢复默认", style = MaterialTheme.typography.labelMedium)
                    }
                }
                TextButton(
                    onClick = onDone,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text(
                        text = "完成",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        val n = selectedReplyStyleIds.size
        val total = n * repliesPerStyle
        Text(
            text = when {
                n == 0 -> "未选时由 AI 结合关系与目的挑 2 种语气，每种 $repliesPerStyle 条"
                total > 15 -> "已选 $n 种 × 每种 $repliesPerStyle 条 = 共 $total 条，条数多生成会慢一些"
                else -> "可与上方「对方关系」「沟通目的」自由组合（已选 $n 种 × $repliesPerStyle = 共 $total 条）"
            },
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "每种语气生成",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (optionCount in ChatPresets.repliesPerStyleOptions) {
                    OptionPill(
                        modifier = Modifier.weight(1f),
                        label = "$optionCount 条",
                        selected = repliesPerStyle == optionCount,
                        onClick = { onRepliesPerStyleChange(optionCount) },
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "表达语气（可多选）",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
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
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PersonaSheetContent(
    personaHint: String,
    onPersonaChange: (String) -> Unit,
    onDone: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
            .padding(bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "我的身份与额外偏好",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = colors.onSurface,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (personaHint.isNotBlank()) {
                    TextButton(
                        onClick = { onPersonaChange("") },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text("清空", style = MaterialTheme.typography.labelMedium)
                    }
                }
                TextButton(
                    onClick = onDone,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text(
                        text = "完成",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        Text(
            text = "对方关系已在首页和弹窗顶部独立选择，这里仅补充自身身份或说话习惯（多选叠加）",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )

        for (group in ChatPresets.personaChipGroups) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = group.title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurfaceVariant,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for ((label, prompt) in group.chips) {
                        val contained = hasPersonaSnippet(personaHint, prompt)
                        FilterChip(
                            selected = contained,
                            onClick = { onPersonaChange(togglePersonaSnippet(personaHint, prompt)) },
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
            }
        }

        OutlinedTextField(
            modifier = Modifier.fillMaxWidth(),
            value = personaHint,
            onValueChange = onPersonaChange,
            placeholder = { Text("例如：我是项目负责人，对方是甲方客户，不要轻易承诺死时间") },
            maxLines = 6,
            shape = RoundedCornerShape(12.dp),
        )
    }
}

@Composable
internal fun CapturePrefsSheetContent(
    captureMode: CaptureMode,
    autoScrollDirection: ScrollDirection,
    imageDetailMode: ImageDetailMode,
    maxFrames: Int,
    cropSensitiveBars: Boolean,
    autoStopBubbleOnScreenOff: Boolean,
    autoStopBubbleIdleMinutes: Int,
    onCaptureModeChange: (CaptureMode) -> Unit,
    onAutoScrollDirectionChange: (ScrollDirection) -> Unit,
    onDetailModeChange: (ImageDetailMode) -> Unit,
    onMaxFramesChange: (Int) -> Unit,
    onMaxFramesFinished: () -> Unit,
    onCropSensitiveBarsChange: (Boolean) -> Unit,
    onAutoStopBubbleOnScreenOffChange: (Boolean) -> Unit,
    onAutoStopBubbleIdleMinutesChange: (Int) -> Unit,
    onDone: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
            .padding(bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "采屏详细设置",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = colors.onSurface,
            )
            TextButton(
                onClick = onDone,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) {
                Text(
                    text = "完成",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "采集模式",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OptionPill(
                    modifier = Modifier.weight(1f),
                    label = "手动滑动（推荐）",
                    selected = captureMode == CaptureMode.MANUAL,
                    onClick = { onCaptureModeChange(CaptureMode.MANUAL) },
                )
                OptionPill(
                    modifier = Modifier.weight(1f),
                    label = "自动长截图",
                    selected = captureMode == CaptureMode.AUTO_SCROLL,
                    onClick = { onCaptureModeChange(CaptureMode.AUTO_SCROLL) },
                )
            }
            Text(
                text = if (captureMode == CaptureMode.AUTO_SCROLL) {
                    "需开启无障碍自动模拟滑屏（部分银行/支付 App 转账可能触发风控）"
                } else {
                    "免无障碍、防银行/支付风控，自己上下滑屏停顿约 0.4 秒自动去重抓帧"
                },
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }

        if (captureMode == CaptureMode.AUTO_SCROLL) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "自动滚动方向",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OptionPill(
                        modifier = Modifier.weight(1f),
                        label = "从上往下 · 最新",
                        selected = autoScrollDirection == ScrollDirection.DOWN,
                        onClick = { onAutoScrollDirectionChange(ScrollDirection.DOWN) },
                    )
                    OptionPill(
                        modifier = Modifier.weight(1f),
                        label = "从下往上 · 历史",
                        selected = autoScrollDirection == ScrollDirection.UP,
                        onClick = { onAutoScrollDirectionChange(ScrollDirection.UP) },
                    )
                }
                Text(
                    text = if (autoScrollDirection == ScrollDirection.DOWN) {
                        "从当前位置往下截到最新消息（默认推荐）"
                    } else {
                        "从当前位置往上翻历史消息，发送前自动按从旧到新排序"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }

        HorizontalDivider(color = colors.outline.copy(alpha = 0.6f))

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "识图清晰度",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (mode in ImageDetailMode.entries) {
                    OptionPill(
                        modifier = Modifier.weight(1f),
                        label = mode.label,
                        selected = imageDetailMode == mode,
                        onClick = { onDetailModeChange(mode) },
                    )
                }
            }
            Text(
                text = imageDetailMode.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }

        HorizontalDivider(color = colors.outline.copy(alpha = 0.6f))

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
                onValueChange = { onMaxFramesChange(it.roundToInt()) },
                onValueChangeFinished = onMaxFramesFinished,
                valueRange = 4f..20f,
                steps = 15,
            )
        }

        HorizontalDivider(color = colors.outline.copy(alpha = 0.6f))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "隐私裁剪：自动遮蔽状态栏与底栏",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                Text(
                    text = "默认裁掉顶部通知/验证码栏与底部输入草稿区，减少敏感信息误发",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            Switch(
                checked = cropSensitiveBars,
                onCheckedChange = onCropSensitiveBarsChange,
            )
        }

        HorizontalDivider(color = colors.outline.copy(alpha = 0.6f))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "防遗忘：息屏自动关闭悬浮球",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                Text(
                    text = "默认开启，锁屏或息屏时自动收起并退出悬浮球，避免忘记关闭触发风控",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            Switch(
                checked = autoStopBubbleOnScreenOff,
                onCheckedChange = onAutoStopBubbleOnScreenOffChange,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "悬浮球空闲自动关闭",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val options = listOf(
                    3 to "3分钟",
                    5 to "5分钟",
                    10 to "10分钟",
                    0 to "不自动",
                )
                for ((minutes, label) in options) {
                    OptionPill(
                        modifier = Modifier.weight(1f),
                        label = label,
                        selected = autoStopBubbleIdleMinutes == minutes,
                        onClick = { onAutoStopBubbleIdleMinutesChange(minutes) },
                    )
                }
            }
        }
    }
}

@Composable
private fun OptionPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        color = if (selected) colors.primaryContainer else colors.surfaceVariant.copy(alpha = 0.55f),
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) colors.primary else colors.outline,
        ),
        shape = RoundedCornerShape(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) colors.onPrimaryContainer else colors.onSurface,
            )
        }
    }
}

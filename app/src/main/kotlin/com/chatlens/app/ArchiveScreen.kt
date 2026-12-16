package com.chatlens.app

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.chatlens.core.ai.ImageDetailMode
import com.chatlens.core.ai.RecognitionMode
import com.chatlens.core.archive.AnalysisArchiveRecord
import com.chatlens.core.capture.CaptureMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun ArchiveScreenContent(
    records: List<AnalysisArchiveRecord>,
    selectedRecord: AnalysisArchiveRecord?,
    totalBytes: Long,
    autoSaveArchive: Boolean,
    resolveFrameFile: (recordId: String, fileName: String) -> File?,
    onToggleAutoSave: (Boolean) -> Unit,
    onSelectRecord: (AnalysisArchiveRecord?) -> Unit,
    onDeleteRecord: (String) -> Unit,
    onDeleteRecords: (Set<String>) -> Unit,
    onClearAll: () -> Unit,
    onCopyText: (label: String, text: String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (selectedRecord != null) {
        ArchiveDetailView(
            record = selectedRecord,
            resolveFrameFile = resolveFrameFile,
            onBack = { onSelectRecord(null) },
            onDelete = {
                onDeleteRecord(selectedRecord.id)
                onSelectRecord(null)
            },
            onCopyText = onCopyText,
            modifier = modifier,
        )
    } else {
        ArchiveListView(
            records = records,
            totalBytes = totalBytes,
            autoSaveArchive = autoSaveArchive,
            resolveFrameFile = resolveFrameFile,
            onToggleAutoSave = onToggleAutoSave,
            onSelectRecord = { onSelectRecord(it) },
            onDeleteRecord = onDeleteRecord,
            onDeleteRecords = onDeleteRecords,
            onClearAll = onClearAll,
            onBack = onBack,
            modifier = modifier,
        )
    }
}

@Composable
private fun ArchiveListView(
    records: List<AnalysisArchiveRecord>,
    totalBytes: Long,
    autoSaveArchive: Boolean,
    resolveFrameFile: (recordId: String, fileName: String) -> File?,
    onToggleAutoSave: (Boolean) -> Unit,
    onSelectRecord: (AnalysisArchiveRecord) -> Unit,
    onDeleteRecord: (String) -> Unit,
    onDeleteRecords: (Set<String>) -> Unit,
    onClearAll: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val successColor = if (dark) Color(0xFF34D399) else Color(0xFF13865B)
    val errorColor = if (dark) Color(0xFFF87171) else Color(0xFFCC3B3B)

    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var pendingDeleteSingleId by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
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
                Column {
                    Text(
                        text = "分析记录",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = colors.onBackground,
                    )
                    val sizeText = formatFileSize(totalBytes).ifBlank { "0 KB" }
                    Text(
                        text = "共 ${records.size} 条 · 占用 $sizeText",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }

            if (records.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = {
                            selectionMode = !selectionMode
                            selectedIds = emptySet()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text(if (selectionMode) "取消" else "管理", style = MaterialTheme.typography.labelMedium)
                    }
                    if (!selectionMode) {
                        TextButton(
                            onClick = { showClearConfirm = true },
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) {
                            Text(
                                text = "清空",
                                style = MaterialTheme.typography.labelMedium,
                                color = errorColor,
                            )
                        }
                    }
                }
            }
        }

        if (selectionMode && records.isNotEmpty()) {
            Surface(
                color = colors.surfaceVariant.copy(alpha = 0.7f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val allSelected = selectedIds.size == records.size
                    TextButton(
                        onClick = {
                            selectedIds = if (allSelected) emptySet() else records.map { it.id }.toSet()
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) {
                        Text(if (allSelected) "取消全选" else "全选 (${records.size})")
                    }
                    Button(
                        onClick = {
                            onDeleteRecords(selectedIds)
                            selectedIds = emptySet()
                            selectionMode = false
                        },
                        enabled = selectedIds.isNotEmpty(),
                        colors = ButtonDefaults.buttonColors(containerColor = errorColor),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp),
                    ) {
                        Text("删除已选 (${selectedIds.size})", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        FlatCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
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
                        text = "自动留档每次分析",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    Text(
                        text = "保存发出截图、OCR 文字与 AI 返回（上限 50 条）",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Switch(
                    checked = autoSaveArchive,
                    onCheckedChange = onToggleAutoSave,
                )
            }
        }

        if (records.isEmpty()) {
            FlatCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "暂无分析记录",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    Text(
                        text = "每次点「总结」后会自动保存在本机私有目录，方便核对发给 AI 的截图清晰度、OCR 文字与完整回复。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 12.dp),
            ) {
                items(records, key = { it.id }) { record ->
                    val isSelected = record.id in selectedIds
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable {
                                if (selectionMode) {
                                    selectedIds = if (isSelected) selectedIds - record.id else selectedIds + record.id
                                } else {
                                    onSelectRecord(record)
                                }
                            },
                        color = if (isSelected) colors.primaryContainer.copy(alpha = 0.45f) else colors.surface,
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) colors.primary else colors.outline,
                        ),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    if (selectionMode) {
                                        Checkbox(
                                            checked = isSelected,
                                            onCheckedChange = { checked ->
                                                selectedIds = if (checked) selectedIds + record.id else selectedIds - record.id
                                            },
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    StatusBadge(
                                        succeeded = record.succeeded,
                                        successColor = successColor,
                                        errorColor = errorColor,
                                    )
                                    Text(
                                        text = formatArchiveTime(record.createdAtMs),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.onSurface,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    if (record.latencyMs > 0L) {
                                        Text(
                                            text = "· ${String.format(Locale.US, "%.1fs", record.latencyMs / 1000f)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }

                                if (!selectionMode) {
                                    IconButton(
                                        onClick = { pendingDeleteSingleId = record.id },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Delete,
                                            contentDescription = "删除记录",
                                            tint = colors.onSurfaceVariant,
                                            modifier = Modifier.size(17.dp),
                                        )
                                    }
                                }
                            }

                            val recModeLabel = RecognitionMode.byId(record.recognitionModeId).label
                            Text(
                                text = "${record.providerName} · ${record.model} · $recModeLabel · 采 ${record.capturedFramesCount} 屏 / 发 ${record.sentImagesCount} 图",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )

                            val previewText = if (record.succeeded) {
                                record.analysis?.let { it.summary.ifBlank { it.rawText } }.orEmpty()
                            } else {
                                "报错：${record.errorMessage}"
                            }
                            if (previewText.isNotBlank()) {
                                Text(
                                    text = previewText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (record.succeeded) colors.onSurface else errorColor,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }

                            if (record.frames.isNotEmpty()) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(record.frames.take(4), key = { it.fileName }) { meta ->
                                        val file = remember(record.id, meta.fileName) {
                                            resolveFrameFile(record.id, meta.fileName)
                                        }
                                        if (file != null) {
                                            ArchiveThumbnail(
                                                file = file,
                                                sampleSize = 4,
                                                modifier = Modifier
                                                    .width(46.dp)
                                                    .height(82.dp)
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .background(colors.surfaceVariant),
                                            )
                                        }
                                    }
                                    if (record.frames.size > 4) {
                                        item(key = "__more__") {
                                            Box(
                                                modifier = Modifier
                                                    .width(46.dp)
                                                    .height(82.dp)
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .background(colors.surfaceVariant),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    text = "+${record.frames.size - 4}",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    color = colors.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空全部记录？") },
            text = { Text("将删除本机保存的所有 ${records.size} 条分析记录及留档截图，无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        onClearAll()
                    },
                ) {
                    Text("确认清空", color = errorColor)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("取消")
                }
            },
        )
    }

    val deleteTargetId = pendingDeleteSingleId
    if (deleteTargetId != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteSingleId = null },
            title = { Text("删除该条记录？") },
            text = { Text("将一并删除该次分析留档的截图与返回记录。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteSingleId = null
                        onDeleteRecord(deleteTargetId)
                    },
                ) {
                    Text("删除", color = errorColor)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteSingleId = null }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun ArchiveDetailView(
    record: AnalysisArchiveRecord,
    resolveFrameFile: (recordId: String, fileName: String) -> File?,
    onBack: () -> Unit,
    onDelete: () -> Unit,
    onCopyText: (label: String, text: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val successColor = if (dark) Color(0xFF34D399) else Color(0xFF13865B)
    val errorColor = if (dark) Color(0xFFF87171) else Color(0xFFCC3B3B)

    var previewIndex by remember { mutableIntStateOf(-1) }
    var showSummary by remember(record.id) { mutableStateOf(record.analysis?.replies.isNullOrEmpty()) }
    var showKeyPoints by remember(record.id) { mutableStateOf(false) }
    var showOpenQuestions by remember(record.id) { mutableStateOf(false) }
    var showRawResponse by remember { mutableStateOf(false) }
    var showPrompt by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "返回记录列表",
                        tint = colors.onBackground,
                    )
                }
                Text(
                    text = "记录详情",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = colors.onBackground,
                )
            }
            IconButton(
                onClick = { showDeleteConfirm = true },
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Delete,
                    contentDescription = "删除记录",
                    tint = errorColor,
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. Metadata summary
            FlatCard(contentPadding = PaddingValues(14.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StatusBadge(
                            succeeded = record.succeeded,
                            successColor = successColor,
                            errorColor = errorColor,
                        )
                        Text(
                            text = formatArchiveTime(record.createdAtMs),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = "${record.providerName} · ${record.model}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    val captureLabel = if (CaptureMode.byId(record.captureModeId) == CaptureMode.AUTO_SCROLL) {
                        "自动长截图"
                    } else {
                        "手动滑动"
                    }
                    val recLabel = RecognitionMode.byId(record.recognitionModeId).label
                    val detailLabel = ImageDetailMode.byId(record.imageDetailModeId).label
                    Text(
                        text = "$captureLabel · $recLabel · $detailLabel · 采 ${record.capturedFramesCount} 屏 · 实发 ${record.sentImagesCount} 图 · 耗时 ${String.format(Locale.US, "%.1fs", record.latencyMs / 1000f)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    if (record.extraInstruction.isNotBlank()) {
                        Text(
                            text = "追加要求：${record.extraInstruction}",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.primary,
                        )
                    }
                }
            }

            // 2. Captured / Sent Screenshots
            FlatCard(contentPadding = PaddingValues(14.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "留档截图（共 ${record.frames.size} 屏 · 实发 AI ${record.sentImagesCount} 张，点图放大）",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    if (record.sentImagesCount == 0 && record.frames.isNotEmpty()) {
                        val noImageHint = if (record.recognitionModeId == RecognitionMode.OCR_TEXT_ONLY.id) {
                            "本次使用「仅本地 OCR」，未上传图片到 AI（此处保留原图方便对照）。"
                        } else {
                            "本次为二次润色续写，直接复用上下文未重传截图（此处保留原图方便对照）。"
                        }
                        Text(
                            text = noImageHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    if (record.frames.isEmpty()) {
                        Text(
                            text = "该条记录没有截图文件。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    } else {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(record.frames, key = { _, f -> f.fileName }) { index, meta ->
                                val file = remember(record.id, meta.fileName) {
                                    resolveFrameFile(record.id, meta.fileName)
                                }
                                Surface(
                                    modifier = Modifier
                                        .width(108.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable(enabled = file != null) { previewIndex = index },
                                    color = colors.surfaceVariant.copy(alpha = 0.5f),
                                    border = BorderStroke(1.dp, colors.outline),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Column(modifier = Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (file != null) {
                                            ArchiveThumbnail(
                                                file = file,
                                                sampleSize = 3,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(176.dp)
                                                    .clip(RoundedCornerShape(6.dp)),
                                            )
                                        }
                                        Text(
                                            text = "第 ${meta.index} 屏 · ${meta.width}×${meta.height}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val kbText = formatFileSize(meta.sizeBytes)
                                        if (kbText.isNotBlank()) {
                                            Text(
                                                text = kbText,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 3. Local OCR Transcript
            FlatCard(contentPadding = PaddingValues(14.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "本机离线 OCR 整理文本",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface,
                        )
                        if (record.ocrTranscript.isNotBlank()) {
                            TextButton(
                                onClick = { onCopyText("OCR 文本", record.ocrTranscript) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Text("复制 OCR", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                    if (record.ocrTranscript.isBlank()) {
                        Text(
                            text = "未启用 OCR 或本次画面未识别到文字。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    } else {
                        SelectionContainer {
                            Surface(
                                color = colors.surfaceVariant.copy(alpha = 0.55f),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = record.ocrTranscript,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurface,
                                    modifier = Modifier.padding(10.dp),
                                )
                            }
                        }
                    }
                }
            }

            // 4. AI Output / Error
            FlatCard(contentPadding = PaddingValues(14.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "AI 返回结果",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    if (!record.succeeded || record.errorMessage.isNotBlank()) {
                        Surface(
                            color = errorColor.copy(alpha = 0.12f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = record.errorMessage.ifBlank { "请求失败" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = errorColor,
                                )
                                TextButton(
                                    onClick = { onCopyText("错误信息", record.errorMessage) },
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                ) {
                                    Text("复制报错", style = MaterialTheme.typography.labelSmall, color = errorColor)
                                }
                            }
                        }
                    }

                    val analysis = record.analysis
                    if (analysis != null) {
                        if (analysis.summary.isNotBlank()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { showSummary = !showSummary }
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "对话脉络",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.primary,
                                )
                                Icon(
                                    imageVector = if (showSummary) {
                                        Icons.Rounded.KeyboardArrowUp
                                    } else {
                                        Icons.Rounded.KeyboardArrowDown
                                    },
                                    contentDescription = null,
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            AnimatedVisibility(visible = showSummary) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                    ) {
                                        TextButton(
                                            onClick = { onCopyText("总结", analysis.summary) },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        ) {
                                            Text("复制总结", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    SelectionContainer {
                                        Text(
                                            text = analysis.summary,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = colors.onSurface,
                                        )
                                    }
                                }
                            }
                        }

                        if (analysis.keyPoints.isNotEmpty()) {
                            HorizontalDivider(color = colors.outline.copy(alpha = 0.5f))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { showKeyPoints = !showKeyPoints }
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "关键信息（${analysis.keyPoints.size} 条）",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.primary,
                                )
                                Icon(
                                    imageVector = if (showKeyPoints) {
                                        Icons.Rounded.KeyboardArrowUp
                                    } else {
                                        Icons.Rounded.KeyboardArrowDown
                                    },
                                    contentDescription = null,
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            AnimatedVisibility(visible = showKeyPoints) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    for (kp in analysis.keyPoints) {
                                        Text("• $kp", style = MaterialTheme.typography.bodySmall, color = colors.onSurface)
                                    }
                                }
                            }
                        }

                        if (analysis.openQuestions.isNotEmpty()) {
                            HorizontalDivider(color = colors.outline.copy(alpha = 0.5f))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { showOpenQuestions = !showOpenQuestions }
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "待确认点（${analysis.openQuestions.size} 条）",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.primary,
                                )
                                Icon(
                                    imageVector = if (showOpenQuestions) {
                                        Icons.Rounded.KeyboardArrowUp
                                    } else {
                                        Icons.Rounded.KeyboardArrowDown
                                    },
                                    contentDescription = null,
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            AnimatedVisibility(visible = showOpenQuestions) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    for (oq in analysis.openQuestions) {
                                        Text("• $oq", style = MaterialTheme.typography.bodySmall, color = colors.onSurface)
                                    }
                                }
                            }
                        }

                        if (analysis.replies.isNotEmpty()) {
                            HorizontalDivider(color = colors.outline.copy(alpha = 0.5f))
                            Text(
                                text = "建议回复（点复制）",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.primary,
                            )
                            for (reply in analysis.replies) {
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onCopyText(reply.style, reply.text) },
                                    color = colors.surfaceVariant.copy(alpha = 0.55f),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp),
                                    ) {
                                        val intentPart = if (reply.intent.isNotBlank()) " · ${reply.intent}" else ""
                                        Text(
                                            text = "${reply.style}$intentPart",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.primary,
                                        )
                                        Text(
                                            text = reply.text,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurface,
                                        )
                                    }
                                }
                            }
                        }

                        if (analysis.rawText.isNotBlank()) {
                            HorizontalDivider(color = colors.outline.copy(alpha = 0.5f))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { showRawResponse = !showRawResponse }
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "查看 AI 原始返回（Raw JSON/Text）",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.onSurfaceVariant,
                                )
                                Icon(
                                    imageVector = if (showRawResponse) {
                                        Icons.Rounded.KeyboardArrowUp
                                    } else {
                                        Icons.Rounded.KeyboardArrowDown
                                    },
                                    contentDescription = null,
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            AnimatedVisibility(visible = showRawResponse) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                    ) {
                                        TextButton(
                                            onClick = { onCopyText("AI 原文", analysis.rawText) },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                        ) {
                                            Text("复制原文", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    SelectionContainer {
                                        Surface(
                                            color = colors.surfaceVariant.copy(alpha = 0.6f),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text(
                                                text = analysis.rawText,
                                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                                color = colors.onSurface,
                                                modifier = Modifier.padding(10.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 5. Sent Prompt (collapsible)
            if (record.sentUserPrompt.isNotBlank()) {
                FlatCard(contentPadding = PaddingValues(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { showPrompt = !showPrompt }
                                .padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "发送给 AI 的完整指令（Prompt）",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                            )
                            Icon(
                                imageVector = if (showPrompt) {
                                    Icons.Rounded.KeyboardArrowUp
                                } else {
                                    Icons.Rounded.KeyboardArrowDown
                                },
                                contentDescription = null,
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        AnimatedVisibility(visible = showPrompt) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    TextButton(
                                        onClick = { onCopyText("发送指令", record.sentUserPrompt) },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    ) {
                                        Text("复制指令", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                                SelectionContainer {
                                    Surface(
                                        color = colors.surfaceVariant.copy(alpha = 0.55f),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = record.sentUserPrompt,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurface,
                                            modifier = Modifier.padding(10.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
        }
    }

    // Full-screen Image Preview Dialog
    if (previewIndex in record.frames.indices) {
        val currentMeta = record.frames[previewIndex]
        val currentFile = remember(record.id, currentMeta.fileName) {
            resolveFrameFile(record.id, currentMeta.fileName)
        }
        Dialog(
            onDismissRequest = { previewIndex = -1 },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = Color.Black.copy(alpha = 0.96f),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "第 ${currentMeta.index}/${record.frames.size} 屏 · ${currentMeta.width}×${currentMeta.height} · ${formatFileSize(currentMeta.sizeBytes)}",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color.White,
                        )
                        IconButton(onClick = { previewIndex = -1 }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "关闭预览",
                                tint = Color.White,
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (currentFile != null) {
                            ArchiveThumbnail(
                                file = currentFile,
                                sampleSize = 1,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        OutlinedButton(
                            onClick = { if (previewIndex > 0) previewIndex -= 1 },
                            enabled = previewIndex > 0,
                        ) {
                            Text("上一张", color = Color.White)
                        }
                        OutlinedButton(
                            onClick = { if (previewIndex < record.frames.lastIndex) previewIndex += 1 },
                            enabled = previewIndex < record.frames.lastIndex,
                        ) {
                            Text("下一张", color = Color.White)
                        }
                    }
                }
            }
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("删除该条记录？") },
            text = { Text("将删除该条留档的截图、OCR 文本与 AI 返回记录。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        onDelete()
                    },
                ) {
                    Text("删除", color = errorColor)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun StatusBadge(
    succeeded: Boolean,
    successColor: Color,
    errorColor: Color,
) {
    val tint = if (succeeded) successColor else errorColor
    Surface(
        color = tint.copy(alpha = 0.14f),
        shape = RoundedCornerShape(6.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = if (succeeded) Icons.Rounded.Check else Icons.Rounded.Close,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(12.dp),
            )
            Text(
                text = if (succeeded) "成功" else "失败",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = tint,
            )
        }
    }
}

@Composable
private fun ArchiveThumbnail(
    file: File,
    sampleSize: Int,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
) {
    val imageBitmap by produceState<ImageBitmap?>(initialValue = null, key1 = file.absolutePath, key2 = sampleSize) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize.coerceAtLeast(1)
                }
                BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
            }.getOrNull()
        }
    }
    val bmp = imageBitmap
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = file.name,
            contentScale = contentScale,
            modifier = modifier,
        )
    } else {
        Box(modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant))
    }
}

private fun formatArchiveTime(timestampMs: Long): String =
    SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timestampMs))

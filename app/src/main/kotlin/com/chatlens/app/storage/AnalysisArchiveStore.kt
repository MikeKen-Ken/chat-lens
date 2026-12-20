package com.chatlens.app.storage

import android.content.Context
import android.util.Base64
import com.chatlens.core.ai.CapturedFrame
import com.chatlens.core.ai.ChatAnalysisResult
import com.chatlens.core.archive.AnalysisArchiveCodec
import com.chatlens.core.archive.AnalysisArchiveRecord
import com.chatlens.core.archive.ArchivedFrameMeta
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Local private-storage archive of sent screenshots, prompts,
 * and AI responses (including failures) for user inspection and deletion.
 */
class AnalysisArchiveStore(context: Context) {

    private val rootDir = File(context.applicationContext.filesDir, ARCHIVE_DIR_NAME)

    fun saveRecord(
        providerName: String,
        model: String,
        captureModeId: String,
        imageDetailModeId: String,
        sentImagesCount: Int,
        frames: List<CapturedFrame>,
        sentUserPrompt: String,
        extraInstruction: String,
        latencyMs: Long,
        succeeded: Boolean,
        errorMessage: String,
        analysis: ChatAnalysisResult?,
    ): AnalysisArchiveRecord {
        synchronized(storeLock) {
            if (!rootDir.exists()) {
                rootDir.mkdirs()
            }
            val now = System.currentTimeMillis()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
            var recordId: String
            var recordDir: File
            do {
                val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
                recordId = "${stamp}_$suffix"
                recordDir = File(rootDir, recordId)
            } while (recordDir.exists())

            if (!recordDir.mkdirs() && !recordDir.isDirectory) {
                throw IllegalStateException("无法创建分析记录目录")
            }

            var committed = false
            try {
                val frameMetas = mutableListOf<ArchivedFrameMeta>()
                for ((idx, frame) in frames.withIndex()) {
                    val frameNum = idx + 1
                    val fileName = String.format(Locale.US, "frame_%02d.jpg", frameNum)
                    val outFile = File(recordDir, fileName)
                    val bytes = runCatching { Base64.decode(frame.jpegBase64, Base64.DEFAULT) }
                        .getOrDefault(ByteArray(0))
                    if (bytes.isNotEmpty()) {
                        outFile.writeBytes(bytes)
                    }
                    frameMetas.add(
                        ArchivedFrameMeta(
                            index = frameNum,
                            fileName = fileName,
                            width = frame.width,
                            height = frame.height,
                            sizeBytes = outFile.length(),
                        ),
                    )
                }

                val record = AnalysisArchiveRecord(
                    id = recordId,
                    createdAtMs = now,
                    providerName = providerName,
                    model = model,
                    captureModeId = captureModeId,
                    imageDetailModeId = imageDetailModeId,
                    sentImagesCount = sentImagesCount,
                    capturedFramesCount = frames.size,
                    frames = frameMetas,
                    sentUserPrompt = sentUserPrompt,
                    extraInstruction = extraInstruction,
                    latencyMs = latencyMs,
                    succeeded = succeeded,
                    errorMessage = errorMessage,
                    analysis = analysis,
                )

                val jsonFile = File(recordDir, RECORD_FILE_NAME)
                val tmpFile = File(recordDir, "${RECORD_FILE_NAME}.tmp")
                try {
                    tmpFile.writeText(AnalysisArchiveCodec.encode(record), Charsets.UTF_8)
                    if (!tmpFile.renameTo(jsonFile)) {
                        jsonFile.writeText(tmpFile.readText(Charsets.UTF_8), Charsets.UTF_8)
                    }
                } finally {
                    if (tmpFile.exists()) {
                        runCatching { tmpFile.delete() }
                    }
                }

                committed = true
                pruneExcessLocked()
                bumpVersion()
                return record
            } finally {
                if (!committed) {
                    runCatching { recordDir.deleteRecursively() }
                }
            }
        }
    }

    fun listRecords(): List<AnalysisArchiveRecord> = synchronized(storeLock) {
        listRecordEntriesInternal()
            .map { it.second }
            .sortedByDescending { it.createdAtMs }
    }

    fun loadRecord(recordId: String): AnalysisArchiveRecord? = synchronized(storeLock) {
        val dir = safeRecordDir(recordId) ?: return null
        val file = File(dir, RECORD_FILE_NAME)
        if (!file.isFile) return null
        runCatching { AnalysisArchiveCodec.decode(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun resolveFrameFile(recordId: String, fileName: String): File? = synchronized(storeLock) {
        if (!isSafeSegment(recordId) || !isSafeSegment(fileName)) return null
        val dir = safeRecordDir(recordId) ?: return null
        val file = File(dir, fileName)
        if (!file.isFile) return null
        val dirCanonical = runCatching { dir.canonicalPath }.getOrNull() ?: return null
        val fileCanonical = runCatching { file.canonicalPath }.getOrNull() ?: return null
        if (!fileCanonical.startsWith(dirCanonical + File.separator)) return null
        file
    }

    fun deleteRecord(recordId: String): Boolean = synchronized(storeLock) {
        val dir = safeRecordDir(recordId) ?: return false
        val deleted = dir.deleteRecursively()
        if (deleted) bumpVersion()
        deleted
    }

    fun deleteRecords(recordIds: Collection<String>): Int = synchronized(storeLock) {
        var count = 0
        for (id in recordIds) {
            val dir = safeRecordDir(id) ?: continue
            if (dir.deleteRecursively()) count += 1
        }
        if (count > 0) bumpVersion()
        count
    }

    fun clearAll(): Boolean = synchronized(storeLock) {
        if (!rootDir.exists()) return true
        val ok = rootDir.deleteRecursively()
        if (ok) bumpVersion()
        ok
    }

    fun totalStorageBytes(): Long = synchronized(storeLock) {
        if (!rootDir.exists()) return 0L
        rootDir.walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length() }
    }

    private fun pruneExcessLocked() {
        if (!rootDir.exists()) return
        val rootCanonical = runCatching { rootDir.canonicalPath }.getOrNull() ?: return
        val entries = rootDir.listFiles() ?: return
        val validEntries = mutableListOf<Pair<String, AnalysisArchiveRecord>>()

        for (entry in entries) {
            if (!isSafeSegment(entry.name)) continue
            val entryCanonical = runCatching { entry.canonicalPath }.getOrNull() ?: continue
            if (!entryCanonical.startsWith(rootCanonical + File.separator)) continue

            if (entry.isFile) {
                if (entry.name.endsWith(".tmp", ignoreCase = true)) {
                    runCatching { entry.delete() }
                }
                continue
            }

            if (!entry.isDirectory) continue

            // Remove leftover .tmp files inside record directories.
            entry.listFiles()?.forEach { child ->
                if (child.isFile && child.name.endsWith(".tmp", ignoreCase = true)) {
                    runCatching { child.delete() }
                }
            }

            val recordFile = File(entry, RECORD_FILE_NAME)
            val decoded = if (recordFile.isFile) {
                runCatching { AnalysisArchiveCodec.decode(recordFile.readText(Charsets.UTF_8)) }.getOrNull()
            } else {
                null
            }

            if (decoded == null) {
                // Orphan or corrupt record directory with no valid record.json.
                runCatching { entry.deleteRecursively() }
            } else {
                validEntries.add(entry.name to decoded)
            }
        }

        if (validEntries.size <= MAX_ARCHIVE_RECORDS) return
        val dirNamesToKeep = validEntries
            .sortedByDescending { it.second.createdAtMs }
            .take(MAX_ARCHIVE_RECORDS)
            .map { it.first }
            .toSet()

        for ((dirName, _) in validEntries) {
            if (dirName !in dirNamesToKeep) {
                safeRecordDir(dirName)?.let { runCatching { it.deleteRecursively() } }
            }
        }
    }

    private fun listRecordEntriesInternal(): List<Pair<String, AnalysisArchiveRecord>> {
        if (!rootDir.exists()) return emptyList()
        val dirs = rootDir.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val safeDir = safeRecordDir(dir.name) ?: return@mapNotNull null
            val file = File(safeDir, RECORD_FILE_NAME)
            if (!file.isFile) return@mapNotNull null
            val decoded = runCatching { AnalysisArchiveCodec.decode(file.readText(Charsets.UTF_8)) }.getOrNull()
                ?: return@mapNotNull null
            safeDir.name to decoded
        }
    }

    private fun safeRecordDir(recordId: String): File? {
        if (!isSafeSegment(recordId)) return null
        val dir = File(rootDir, recordId)
        if (!dir.isDirectory) return null
        val rootCanonical = runCatching { rootDir.canonicalPath }.getOrNull() ?: return null
        val dirCanonical = runCatching { dir.canonicalPath }.getOrNull() ?: return null
        if (!dirCanonical.startsWith(rootCanonical + File.separator)) return null
        return dir
    }

    private fun isSafeSegment(segment: String): Boolean {
        if (segment.isEmpty() || segment != segment.trim()) return false
        if (segment == "." || segment == "..") return false
        if (segment.contains('/') || segment.contains('\\') || segment.contains("..")) return false
        return segment.none { ch -> ch.code < 0x20 || ch.code == 0x7F }
    }

    private fun bumpVersion() {
        _archiveVersion.value = _archiveVersion.value + 1L
    }

    companion object {
        private const val ARCHIVE_DIR_NAME = "analysis_archive"
        private const val RECORD_FILE_NAME = "record.json"
        private const val MAX_ARCHIVE_RECORDS = 50
        private val storeLock = Any()

        private val _archiveVersion = MutableStateFlow(0L)
        val archiveVersion: StateFlow<Long> = _archiveVersion.asStateFlow()
    }
}

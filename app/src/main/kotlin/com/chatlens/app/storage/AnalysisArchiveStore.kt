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
 * Local private-storage archive of sent screenshots, OCR transcripts, prompts,
 * and AI responses (including failures) for user inspection and deletion.
 */
class AnalysisArchiveStore(context: Context) {

    private val rootDir = File(context.applicationContext.filesDir, ARCHIVE_DIR_NAME)

    fun saveRecord(
        providerName: String,
        model: String,
        captureModeId: String,
        recognitionModeId: String,
        imageDetailModeId: String,
        sentImagesCount: Int,
        frames: List<CapturedFrame>,
        ocrTranscript: String,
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
            val suffix = UUID.randomUUID().toString().take(6)
            val recordId = "${stamp}_$suffix"
            val recordDir = File(rootDir, recordId).apply { mkdirs() }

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
                recognitionModeId = recognitionModeId,
                imageDetailModeId = imageDetailModeId,
                sentImagesCount = sentImagesCount,
                capturedFramesCount = frames.size,
                frames = frameMetas,
                ocrTranscript = ocrTranscript,
                sentUserPrompt = sentUserPrompt,
                extraInstruction = extraInstruction,
                latencyMs = latencyMs,
                succeeded = succeeded,
                errorMessage = errorMessage,
                analysis = analysis,
            )

            val jsonFile = File(recordDir, RECORD_FILE_NAME)
            val tmpFile = File(recordDir, "${RECORD_FILE_NAME}.tmp")
            tmpFile.writeText(AnalysisArchiveCodec.encode(record), Charsets.UTF_8)
            if (!tmpFile.renameTo(jsonFile)) {
                jsonFile.writeText(tmpFile.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmpFile.delete()
            }

            pruneExcessLocked()
            bumpVersion()
            return record
        }
    }

    fun listRecords(): List<AnalysisArchiveRecord> = synchronized(storeLock) {
        if (!rootDir.exists()) return emptyList()
        val dirs = rootDir.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        dirs.mapNotNull { dir ->
            val file = File(dir, RECORD_FILE_NAME)
            if (!file.isFile) return@mapNotNull null
            runCatching { AnalysisArchiveCodec.decode(file.readText(Charsets.UTF_8)) }.getOrNull()
        }.sortedByDescending { it.createdAtMs }
    }

    fun loadRecord(recordId: String): AnalysisArchiveRecord? = synchronized(storeLock) {
        val dir = safeRecordDir(recordId) ?: return null
        val file = File(dir, RECORD_FILE_NAME)
        if (!file.isFile) return null
        runCatching { AnalysisArchiveCodec.decode(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun resolveFrameFile(recordId: String, fileName: String): File? {
        if (!isSafeSegment(recordId) || !isSafeSegment(fileName)) return null
        val dir = safeRecordDir(recordId) ?: return null
        val file = File(dir, fileName)
        if (!file.isFile) return null
        val rootCanonical = runCatching { rootDir.canonicalPath }.getOrNull() ?: return null
        val fileCanonical = runCatching { file.canonicalPath }.getOrNull() ?: return null
        if (!fileCanonical.startsWith(rootCanonical + File.separator)) return null
        return file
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
        bumpVersion()
        ok
    }

    fun totalStorageBytes(): Long = synchronized(storeLock) {
        if (!rootDir.exists()) return 0L
        rootDir.walkTopDown()
            .filter { it.isFile }
            .sumOf { it.length() }
    }

    private fun pruneExcessLocked() {
        val all = listRecordsInternal()
        val toPrune = AnalysisArchiveCodec.selectIdsToPrune(all, maxKeep = MAX_ARCHIVE_RECORDS)
        for (id in toPrune) {
            safeRecordDir(id)?.deleteRecursively()
        }
    }

    private fun listRecordsInternal(): List<AnalysisArchiveRecord> {
        if (!rootDir.exists()) return emptyList()
        val dirs = rootDir.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val file = File(dir, RECORD_FILE_NAME)
            if (!file.isFile) return@mapNotNull null
            runCatching { AnalysisArchiveCodec.decode(file.readText(Charsets.UTF_8)) }.getOrNull()
        }
    }

    private fun safeRecordDir(recordId: String): File? {
        if (!isSafeSegment(recordId)) return null
        val dir = File(rootDir, recordId)
        return if (dir.isDirectory) dir else null
    }

    private fun isSafeSegment(segment: String): Boolean =
        segment.isNotBlank() &&
            !segment.contains('/') &&
            !segment.contains('\\') &&
            !segment.contains("..")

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

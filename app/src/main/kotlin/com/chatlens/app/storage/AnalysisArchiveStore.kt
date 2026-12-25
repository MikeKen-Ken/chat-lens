package com.chatlens.app.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.chatlens.core.ai.CapturedFrame
import com.chatlens.core.ai.ChatAnalysisResult
import com.chatlens.core.archive.AnalysisArchiveCodec
import com.chatlens.core.archive.AnalysisArchiveRecord
import com.chatlens.core.archive.ArchiveEncryptionEnvelope
import com.chatlens.core.archive.ArchivedFrameMeta
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.locks.ReentrantReadWriteLock
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Local private-storage archive of sent screenshots, prompts,
 * and AI responses (including failures) for user inspection and deletion.
 * Payloads and frames are encrypted at rest with a dedicated Android Keystore
 * AES-256-GCM key (`CLE1` envelope with recordId/fileName AAD), while remaining
 * backward-compatible when reading legacy plaintext records.
 */
class AnalysisArchiveStore(context: Context) {

    private sealed interface ReadRecordResult {
        data class Success(val record: AnalysisArchiveRecord) : ReadRecordResult
        data object DecryptFailed : ReadRecordResult
        data object CorruptOrMissing : ReadRecordResult
    }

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
        storeLock.write {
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
                // Fail fast before writing any frame if Android Keystore is unavailable.
                val archiveKey = getOrCreateArchiveKey()
                val frameMetas = mutableListOf<ArchivedFrameMeta>()
                for ((idx, frame) in frames.withIndex()) {
                    val frameNum = idx + 1
                    val fileName = String.format(Locale.US, "frame_%02d.jpg", frameNum)
                    val bytes = runCatching { Base64.decode(frame.jpegBase64, Base64.DEFAULT) }
                        .getOrDefault(ByteArray(0))
                    var writtenSizeBytes = 0L
                    if (bytes.isNotEmpty()) {
                        val encryptedFrame = ArchiveEncryptionEnvelope.encryptBytes(
                            plain = bytes,
                            key = archiveKey,
                            aad = ArchiveEncryptionEnvelope.buildArchiveAad(recordId, fileName),
                        )
                        val outFile = writeBytesAtomically(recordDir, fileName, encryptedFrame)
                        writtenSizeBytes = outFile.length()
                    }
                    frameMetas.add(
                        ArchivedFrameMeta(
                            index = frameNum,
                            fileName = fileName,
                            width = frame.width,
                            height = frame.height,
                            sizeBytes = writtenSizeBytes,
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

                val jsonBytes = AnalysisArchiveCodec.encode(record).toByteArray(Charsets.UTF_8)
                val encryptedJson = ArchiveEncryptionEnvelope.encryptBytes(
                    plain = jsonBytes,
                    key = archiveKey,
                    aad = ArchiveEncryptionEnvelope.buildArchiveAad(recordId, RECORD_FILE_NAME),
                )
                writeBytesAtomically(recordDir, RECORD_FILE_NAME, encryptedJson)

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

    fun listRecords(): List<AnalysisArchiveRecord> = storeLock.read {
        listRecordEntriesInternal()
            .map { it.second }
            .sortedByDescending { it.createdAtMs }
    }

    fun loadRecord(recordId: String): AnalysisArchiveRecord? = storeLock.read {
        val dir = safeRecordDir(recordId) ?: return null
        (readRecordInternal(dir, dir.name) as? ReadRecordResult.Success)?.record
    }

    /**
     * Reads and decrypts an archived frame (or returns legacy plaintext JPEG bytes directly).
     * Returns `null` if path validation, size limits, Keystore access, or GCM authentication fails.
     */
    fun readFrameBytes(recordId: String, fileName: String): ByteArray? = storeLock.read {
        val file = resolveFrameFileInternal(recordId, fileName) ?: return null
        val length = file.length()
        if (length !in 1L..MAX_FRAME_FILE_BYTES) return null
        val raw = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (raw.isEmpty() || raw.size.toLong() > MAX_FRAME_FILE_BYTES) return null
        if (ArchiveEncryptionEnvelope.isEncryptedEnvelope(raw)) {
            val key = runCatching { getOrCreateArchiveKey() }.getOrNull() ?: return null
            ArchiveEncryptionEnvelope.decryptBytesOrNull(
                raw = raw,
                key = key,
                aad = ArchiveEncryptionEnvelope.buildArchiveAad(recordId, fileName),
            )
        } else {
            raw
        }
    }

    /**
     * Returns the raw on-disk frame file after path-traversal checks.
     * Newly saved frames are AES-256-GCM encrypted (`CLE1`); prefer [readFrameBytes] for display.
     */
    fun resolveFrameFile(recordId: String, fileName: String): File? = storeLock.read {
        resolveFrameFileInternal(recordId, fileName)
    }

    private fun resolveFrameFileInternal(recordId: String, fileName: String): File? {
        if (!isSafeSegment(recordId) || !isSafeSegment(fileName)) return null
        val dir = safeRecordDir(recordId) ?: return null
        val file = File(dir, fileName)
        if (!file.isFile) return null
        val dirCanonical = runCatching { dir.canonicalPath }.getOrNull() ?: return null
        val fileCanonical = runCatching { file.canonicalPath }.getOrNull() ?: return null
        if (!fileCanonical.startsWith(dirCanonical + File.separator)) return null
        return file
    }

    fun deleteRecord(recordId: String): Boolean = storeLock.write {
        val dir = safeRecordDir(recordId) ?: return false
        val deleted = dir.deleteRecursively()
        if (deleted) bumpVersion()
        deleted
    }

    fun deleteRecords(recordIds: Collection<String>): Int = storeLock.write {
        var count = 0
        for (id in recordIds) {
            val dir = safeRecordDir(id) ?: continue
            if (dir.deleteRecursively()) count += 1
        }
        if (count > 0) bumpVersion()
        count
    }

    fun clearAll(): Boolean = storeLock.write {
        if (!rootDir.exists()) return true
        val ok = rootDir.deleteRecursively()
        if (ok) bumpVersion()
        ok
    }

    fun totalStorageBytes(): Long = storeLock.read {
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
        val keyProvider = createScopedArchiveKeyProvider()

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

            when (val result = readRecordInternal(entry, entry.name, keyProvider)) {
                is ReadRecordResult.Success -> {
                    validEntries.add(entry.name to result.record)
                }
                ReadRecordResult.DecryptFailed -> {
                    // Never delete encrypted records when Keystore is unavailable or decryption fails.
                    continue
                }
                ReadRecordResult.CorruptOrMissing -> {
                    // Orphan or corrupt record directory with no valid record.json.
                    runCatching { entry.deleteRecursively() }
                }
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
        val keyProvider = createScopedArchiveKeyProvider()
        return dirs.mapNotNull { dir ->
            val safeDir = safeRecordDir(dir.name) ?: return@mapNotNull null
            val success = readRecordInternal(safeDir, safeDir.name, keyProvider) as? ReadRecordResult.Success
                ?: return@mapNotNull null
            safeDir.name to success.record
        }
    }

    private fun readRecordInternal(
        dir: File,
        dirName: String,
        keyProvider: () -> SecretKey? = { runCatching { getOrCreateArchiveKey() }.getOrNull() },
    ): ReadRecordResult {
        val file = File(dir, RECORD_FILE_NAME)
        if (!file.isFile) return ReadRecordResult.CorruptOrMissing
        val length = file.length()
        if (length !in 1L..MAX_RECORD_FILE_BYTES) return ReadRecordResult.CorruptOrMissing
        val raw = runCatching { file.readBytes() }.getOrNull() ?: return ReadRecordResult.CorruptOrMissing
        if (raw.isEmpty() || raw.size.toLong() > MAX_RECORD_FILE_BYTES) {
            return ReadRecordResult.CorruptOrMissing
        }
        val plainBytes = if (ArchiveEncryptionEnvelope.isEncryptedEnvelope(raw)) {
            val key = keyProvider() ?: return ReadRecordResult.DecryptFailed
            ArchiveEncryptionEnvelope.decryptBytesOrNull(
                raw = raw,
                key = key,
                aad = ArchiveEncryptionEnvelope.buildArchiveAad(dirName, RECORD_FILE_NAME),
            ) ?: return ReadRecordResult.DecryptFailed
        } else {
            raw
        }
        val decoded = runCatching {
            AnalysisArchiveCodec.decode(String(plainBytes, Charsets.UTF_8))
        }.getOrNull() ?: return ReadRecordResult.CorruptOrMissing
        return ReadRecordResult.Success(decoded)
    }

    private fun writeBytesAtomically(dir: File, fileName: String, data: ByteArray): File {
        val target = File(dir, fileName)
        val tmpFile = File(dir, "$fileName.tmp")
        try {
            tmpFile.writeBytes(data)
            if (!tmpFile.renameTo(target)) {
                // Fall back to direct write of the exact encrypted payload (never plaintext).
                target.writeBytes(data)
            }
            return target
        } finally {
            if (tmpFile.exists()) {
                runCatching { tmpFile.delete() }
            }
        }
    }

    private fun createScopedArchiveKeyProvider(): () -> SecretKey? {
        var loaded = false
        var cachedKey: SecretKey? = null
        return {
            if (!loaded) {
                loaded = true
                cachedKey = runCatching { getOrCreateArchiveKey() }.getOrNull()
            }
            cachedKey
        }
    }

    private fun getOrCreateArchiveKey(): SecretKey = synchronized(archiveKeystoreLock) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(ARCHIVE_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            ARCHIVE_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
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
        private const val MAX_RECORD_FILE_BYTES = 1L * 1024L * 1024L
        private const val MAX_FRAME_FILE_BYTES = 12L * 1024L * 1024L
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val ARCHIVE_KEY_ALIAS = "chatlens_archive_aes"
        private val storeLock = ReentrantReadWriteLock()
        private val archiveKeystoreLock = Any()

        private val _archiveVersion = MutableStateFlow(0L)
        val archiveVersion: StateFlow<Long> = _archiveVersion.asStateFlow()
    }
}

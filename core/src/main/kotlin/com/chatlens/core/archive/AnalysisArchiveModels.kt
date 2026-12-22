package com.chatlens.core.archive

import com.chatlens.core.ai.ChatAnalysisResult
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class ArchivedFrameMeta(
    val index: Int,
    val fileName: String,
    val width: Int,
    val height: Int,
    val sizeBytes: Long = 0L,
)

@Serializable
data class AnalysisArchiveRecord(
    val id: String,
    val createdAtMs: Long,
    val providerName: String,
    val model: String,
    val captureModeId: String,
    val imageDetailModeId: String,
    val sentImagesCount: Int,
    val capturedFramesCount: Int,
    val frames: List<ArchivedFrameMeta> = emptyList(),
    val sentUserPrompt: String = "",
    val extraInstruction: String = "",
    val latencyMs: Long = 0L,
    val succeeded: Boolean = true,
    val errorMessage: String = "",
    val analysis: ChatAnalysisResult? = null,
) {
    companion object {
        const val CAPTURE_MODE_SHARED = "shared"
    }
}

object AnalysisArchiveCodec {
    private const val MAX_ARCHIVE_JSON_CHARS = 512 * 1024

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun encode(record: AnalysisArchiveRecord): String = json.encodeToString(record)

    fun decode(raw: String): AnalysisArchiveRecord? {
        if (raw.isBlank() || raw.length > MAX_ARCHIVE_JSON_CHARS) return null
        return runCatching {
            json.decodeFromString<AnalysisArchiveRecord>(raw)
        }.getOrNull()
    }

    /**
     * Returns record IDs exceeding [maxKeep] (keeping the newest records by [AnalysisArchiveRecord.createdAtMs]).
     */
    fun selectIdsToPrune(records: List<AnalysisArchiveRecord>, maxKeep: Int = 50): List<String> {
        if (maxKeep < 0) return records.map { it.id }
        if (records.size <= maxKeep) return emptyList()
        return records
            .sortedByDescending { it.createdAtMs }
            .drop(maxKeep)
            .map { it.id }
    }
}

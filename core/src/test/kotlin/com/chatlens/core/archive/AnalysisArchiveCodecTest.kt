package com.chatlens.core.archive

import com.chatlens.core.ai.ChatAnalysisResult
import com.chatlens.core.ai.ReplySuggestion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AnalysisArchiveCodecTest {

    @Test
    fun roundTripsSucceededAndFailedArchiveRecords() {
        val successRecord = AnalysisArchiveRecord(
            id = "rec_001",
            createdAtMs = 1730000000000L,
            providerName = "OpenAI 官方",
            model = "gpt-4.1-mini",
            captureModeId = "auto",
            imageDetailModeId = "standard",
            sentImagesCount = 2,
            capturedFramesCount = 2,
            frames = listOf(
                ArchivedFrameMeta(1, "frame_01.jpg", 1080, 2400, 120_000L),
                ArchivedFrameMeta(2, "frame_02.jpg", 1080, 2400, 118_000L),
            ),
            sentUserPrompt = "prompt text",
            extraInstruction = "短一点",
            latencyMs = 1450L,
            succeeded = true,
            errorMessage = "",
            analysis = ChatAnalysisResult(
                summary = "对方确认消息",
                keyPoints = listOf("时间：明天"),
                openQuestions = emptyList(),
                replies = listOf(ReplySuggestion("稳妥礼貌", "打招呼", "在的，请说")),
                rawText = """{"summary":"对方确认消息"}""",
            ),
        )

        val decodedSuccess = AnalysisArchiveCodec.decode(AnalysisArchiveCodec.encode(successRecord))
        assertEquals(successRecord, decodedSuccess)

        val failedRecord = successRecord.copy(
            id = "rec_002",
            succeeded = false,
            errorMessage = "HTTP 401: invalid key",
            analysis = null,
        )
        val decodedFail = AnalysisArchiveCodec.decode(AnalysisArchiveCodec.encode(failedRecord))
        assertNotNull(decodedFail)
        assertEquals(failedRecord, decodedFail)
        assertNull(AnalysisArchiveCodec.decode("{invalid json"))
    }

    @Test
    fun selectsOldestRecordIdsWhenExceedingMaxKeep() {
        val records = (1..5).map { idx ->
            AnalysisArchiveRecord(
                id = "rec_$idx",
                createdAtMs = idx * 1000L,
                providerName = "OpenAI",
                model = "gpt-4.1-mini",
                captureModeId = "auto",
                imageDetailModeId = "standard",
                sentImagesCount = 1,
                capturedFramesCount = 1,
            )
        }

        assertEquals(emptyList<String>(), AnalysisArchiveCodec.selectIdsToPrune(records, maxKeep = 5))
        assertEquals(listOf("rec_2", "rec_1"), AnalysisArchiveCodec.selectIdsToPrune(records, maxKeep = 3))
    }

    @Test
    fun decodesLegacyArchiveJsonWithOcrFieldsGracefully() {
        val legacyJson = """
            {
              "id": "rec_legacy",
              "createdAtMs": 1730000000000,
              "providerName": "OpenAI 官方",
              "model": "gpt-4.1-mini",
              "captureModeId": "auto",
              "recognitionModeId": "ocr_vision",
              "imageDetailModeId": "standard",
              "sentImagesCount": 2,
              "capturedFramesCount": 2,
              "ocrTranscript": "[左] 旧记录",
              "analysis": {
                "summary": "旧记录摘要"
              }
            }
        """.trimIndent()
        val decoded = AnalysisArchiveCodec.decode(legacyJson)
        assertNotNull(decoded)
        assertEquals("rec_legacy", decoded!!.id)
        assertEquals(2, decoded.sentImagesCount)
        assertEquals("旧记录摘要", decoded.analysis?.summary)
        assertEquals("", decoded.analysis?.riskWarning)
    }

    @Test
    fun rejectsOversizedArchiveJson() {
        assertNull(AnalysisArchiveCodec.decode("a".repeat(512 * 1024 + 1)))
    }

    @Test
    fun roundTripsSharedCaptureModeRecord() {
        val sharedRecord = AnalysisArchiveRecord(
            id = "rec_shared",
            createdAtMs = 1730000001000L,
            providerName = "OpenAI 官方",
            model = "gpt-4.1-mini",
            captureModeId = AnalysisArchiveRecord.CAPTURE_MODE_SHARED,
            imageDetailModeId = "high",
            sentImagesCount = 3,
            capturedFramesCount = 3,
        )
        val decoded = AnalysisArchiveCodec.decode(AnalysisArchiveCodec.encode(sharedRecord))
        assertEquals(AnalysisArchiveRecord.CAPTURE_MODE_SHARED, decoded?.captureModeId)
        assertEquals(sharedRecord, decoded)
    }
}

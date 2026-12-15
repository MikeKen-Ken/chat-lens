package com.chatlens.core.ai

import kotlinx.serialization.json.Json

object ResponseParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun parse(rawContent: String): ChatAnalysisResult {
        val cleaned = extractJsonObject(rawContent)
        if (cleaned != null) {
            runCatching {
                val parsed = json.decodeFromString<ChatAnalysisResult>(cleaned)
                return parsed.copy(
                    summary = parsed.summary.trim(),
                    keyPoints = parsed.keyPoints.map { it.trim() }.filter { it.isNotEmpty() },
                    openQuestions = parsed.openQuestions.map { it.trim() }.filter { it.isNotEmpty() },
                    replies = parsed.replies
                        .map { it.copy(style = it.style.trim(), intent = it.intent.trim(), text = it.text.trim()) }
                        .filter { it.text.isNotEmpty() },
                    rawText = rawContent,
                )
            }
        }
        return ChatAnalysisResult(
            summary = rawContent.trim().ifEmpty { "模型未返回有效文本。" },
            rawText = rawContent,
        )
    }

    internal fun extractJsonObject(raw: String): String? {
        val trimmed = raw.trim()
        val unfenced = if (trimmed.startsWith("```")) {
            trimmed
                .removePrefix("```json")
                .removePrefix("```JSON")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
        } else {
            trimmed
        }

        val start = unfenced.indexOf('{')
        val end = unfenced.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return unfenced.substring(start, end + 1)
    }
}

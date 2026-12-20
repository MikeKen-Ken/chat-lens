package com.chatlens.core.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

object ResponseParser {
    private const val MAX_RAW_RESPONSE_CHARS = 2 * 1024 * 1024
    private const val MAX_RAW_TEXT_LENGTH = 64_000
    private const val MAX_SUMMARY_LENGTH = 1_500
    private const val MAX_RISK_WARNING_LENGTH = 300
    private const val MAX_LIST_ITEMS = 20
    private const val MAX_LIST_ITEM_LENGTH = 400
    private const val MAX_REPLIES = 65
    private const val MAX_REPLY_STYLE_LENGTH = 60
    private const val MAX_REPLY_INTENT_LENGTH = 300
    private const val MAX_REPLY_TEXT_LENGTH = 1_000
    private const val MAX_JSON_NESTING_DEPTH = 64
    private const val MAX_JSON_CANDIDATES = 8
    private val KNOWN_RESULT_KEYS = setOf("summary", "keyPoints", "openQuestions", "replies", "riskWarning")

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun parse(rawContent: String): ChatAnalysisResult {
        if (rawContent.length > MAX_RAW_RESPONSE_CHARS) {
            return ChatAnalysisResult(
                summary = "模型返回内容过长，已出于安全考虑截断。",
                rawText = sanitizeTextControlAndBidi(rawContent, MAX_RAW_TEXT_LENGTH, preserveNewlines = true),
            )
        }
        val cappedRawText = sanitizeTextControlAndBidi(rawContent, MAX_RAW_TEXT_LENGTH, preserveNewlines = true)
        val candidates = extractJsonObjectCandidates(rawContent)
        for (candidate in candidates) {
            val obj = runCatching { json.parseToJsonElement(candidate) as? JsonObject }.getOrNull()
                ?: continue
            if (KNOWN_RESULT_KEYS.none { it in obj }) continue
            val parsed = runCatching { json.decodeFromString<ChatAnalysisResult>(candidate) }.getOrNull()
                ?: continue
            return ChatAnalysisResult(
                summary = sanitizeTextControlAndBidi(parsed.summary, MAX_SUMMARY_LENGTH, preserveNewlines = true),
                keyPoints = parsed.keyPoints
                    .asSequence()
                    .map { sanitizeTextControlAndBidi(it, MAX_LIST_ITEM_LENGTH) }
                    .filter { it.isNotEmpty() }
                    .take(MAX_LIST_ITEMS)
                    .toList(),
                openQuestions = parsed.openQuestions
                    .asSequence()
                    .map { sanitizeTextControlAndBidi(it, MAX_LIST_ITEM_LENGTH) }
                    .filter { it.isNotEmpty() }
                    .take(MAX_LIST_ITEMS)
                    .toList(),
                replies = parsed.replies
                    .asSequence()
                    .map {
                        ReplySuggestion(
                            style = sanitizeTextControlAndBidi(it.style, MAX_REPLY_STYLE_LENGTH),
                            intent = sanitizeTextControlAndBidi(it.intent, MAX_REPLY_INTENT_LENGTH),
                            text = sanitizeTextControlAndBidi(it.text, MAX_REPLY_TEXT_LENGTH, preserveNewlines = true),
                        )
                    }
                    .filter { it.text.isNotEmpty() }
                    .take(MAX_REPLIES)
                    .toList(),
                rawText = cappedRawText,
                riskWarning = sanitizeTextControlAndBidi(parsed.riskWarning, MAX_RISK_WARNING_LENGTH),
            )
        }
        val fallbackSummary = sanitizeTextControlAndBidi(rawContent, MAX_SUMMARY_LENGTH, preserveNewlines = true)
        return ChatAnalysisResult(
            summary = fallbackSummary.ifEmpty { "模型未返回有效文本。" },
            rawText = cappedRawText,
        )
    }

    fun parseFollowUp(
        rawContent: String,
        previousResult: ChatAnalysisResult,
        repliesOnly: Boolean,
    ): ChatAnalysisResult {
        val parsed = parse(rawContent)
        val mergedRiskWarning = parsed.riskWarning.ifBlank { previousResult.riskWarning }
        return if (repliesOnly) {
            if (parsed.replies.isNotEmpty()) {
                previousResult.copy(
                    replies = parsed.replies,
                    rawText = parsed.rawText,
                    riskWarning = mergedRiskWarning,
                )
            } else {
                previousResult.copy(
                    summary = parsed.summary.ifBlank { previousResult.summary },
                    replies = emptyList(),
                    rawText = parsed.rawText,
                    riskWarning = mergedRiskWarning,
                )
            }
        } else if (parsed.summary.isBlank() && parsed.replies.isNotEmpty()) {
            previousResult.copy(
                replies = parsed.replies,
                rawText = parsed.rawText,
                riskWarning = mergedRiskWarning,
            )
        } else {
            parsed.copy(riskWarning = mergedRiskWarning)
        }
    }

    internal fun extractJsonObject(raw: String): String? =
        extractJsonObjectCandidates(raw).firstOrNull()

    private fun extractJsonObjectCandidates(raw: String): List<String> {
        if (raw.isBlank() || raw.length > MAX_RAW_RESPONSE_CHARS) return emptyList()
        val searchAreas = buildList {
            extractFencedBlock(raw)?.let { add(it) }
            add(raw.trim())
        }
        val seen = LinkedHashSet<String>()
        val results = mutableListOf<String>()
        for (area in searchAreas) {
            for (obj in scanBalancedJsonObjects(area)) {
                if (seen.add(obj)) {
                    results.add(obj)
                    if (results.size >= MAX_JSON_CANDIDATES) return results
                }
            }
        }
        return results
    }

    private fun extractFencedBlock(raw: String): String? {
        val openIdx = raw.indexOf("```")
        if (openIdx < 0) return null
        val contentStart = raw.indexOf('\n', startIndex = openIdx + 3)
        if (contentStart < 0) return null
        val closeIdx = raw.indexOf("```", startIndex = contentStart + 1)
        if (closeIdx <= contentStart) return null
        return raw.substring(contentStart + 1, closeIdx).trim().takeIf { it.isNotEmpty() }
    }

    private fun scanBalancedJsonObjects(text: String): List<String> {
        val results = mutableListOf<String>()
        var i = 0
        val len = text.length
        while (i < len && results.size < MAX_JSON_CANDIDATES) {
            if (text[i] != '{') {
                i++
                continue
            }
            val start = i
            var depth = 0
            var inString = false
            var escaped = false
            var aborted = false
            var j = start
            while (j < len) {
                val ch = text[j]
                if (inString) {
                    when {
                        escaped -> escaped = false
                        ch == '\\' -> escaped = true
                        ch == '"' -> inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '{' -> {
                            depth++
                            if (depth > MAX_JSON_NESTING_DEPTH) {
                                aborted = true
                                break
                            }
                        }
                        '}' -> {
                            depth--
                            if (depth == 0) {
                                results.add(text.substring(start, j + 1))
                                i = j + 1
                                break
                            }
                        }
                    }
                }
                j++
            }
            if (aborted || depth != 0) {
                i = start + 1
            }
        }
        return results
    }
}

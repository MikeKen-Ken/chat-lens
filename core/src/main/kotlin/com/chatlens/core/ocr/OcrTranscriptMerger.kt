package com.chatlens.core.ocr

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

@Serializable
data class OcrTextLine(
    val text: String,
    val leftRatio: Float,
    val topRatio: Float,
    val rightRatio: Float,
    val bottomRatio: Float,
)

@Serializable
data class FrameOcrResult(
    val frameIndex: Int,
    val lines: List<OcrTextLine>,
)

enum class OcrSpeakerSide(val label: String) {
    LEFT("[左]"),
    RIGHT("[右]"),
    SYSTEM("[系统]"),
    UNKNOWN("[消息]"),
}

data class MergedChatMessage(
    val side: OcrSpeakerSide,
    val text: String,
)

data class MergedOcrTranscript(
    val chatTitle: String,
    val messages: List<MergedChatMessage>,
    val formattedText: String,
    val hasLongGapSplit: Boolean = false,
)

/**
 * Cleans per-frame OCR text lines, classifies left/right chat bubbles vs centered timestamps,
 * merges wrapped lines within each bubble, and deduplicates overlapping messages across frames.
 */
object OcrTranscriptMerger {

    private val TIME_ONLY_REGEX = Regex("""^\d{1,2}:\d{2}(:\d{2})?$""")
    private val BATTERY_OR_SIGNAL_REGEX = Regex("""^(\d{1,3}%|[45]G|Wi-?Fi|HD\d?|KB/s|MB/s|\d+(\.\d+)?\s*[KM]B/s)$""", RegexOption.IGNORE_CASE)
    private val PUNCT_OR_SPACE_REGEX = Regex("""[\s，。！？、,.!?:;"'“”‘’()（）\[\]【】·\-_~…]+""")

    private val OVERLAY_NOISE_PHRASES = listOf(
        "准备自动长截图",
        "正在自动下翻",
        "正在自动上翻",
        "已翻到底",
        "已翻到顶",
        "屏语总结",
        "收起并清空",
        "等待画面稳定",
        "停顿即自动抓帧",
        "滑动中，停顿即自动抓帧",
        "已读过该屏",
        "请上下滑动聊天记录",
        "正在整理画面",
        "自动采屏已停止",
    )

    fun merge(
        frames: List<FrameOcrResult>,
        excludeTopRatio: Float = 0.045f,
        excludeBottomRatio: Float = 0.89f,
    ): MergedOcrTranscript {
        if (frames.isEmpty()) {
            return MergedOcrTranscript(chatTitle = "", messages = emptyList(), formattedText = "")
        }

        val sortedFrames = frames.sortedBy { it.frameIndex }
        var detectedTitle = ""
        val perFrameMessages = mutableListOf<List<MergedChatMessage>>()

        for (frame in sortedFrames) {
            val cleanedLines = frame.lines
                .mapNotNull { line ->
                    val trimmed = line.text.trim()
                    if (trimmed.isEmpty()) return@mapNotNull null
                    if (line.bottomRatio <= excludeTopRatio || line.topRatio >= excludeBottomRatio) {
                        return@mapNotNull null
                    }
                    if (isOverlayNoise(trimmed)) return@mapNotNull null
                    line.copy(text = trimmed)
                }
                .sortedWith(compareBy<OcrTextLine> { (it.topRatio * 80f).toInt() }.thenBy { it.leftRatio })

            if (detectedTitle.isBlank()) {
                detectedTitle = extractHeaderTitle(cleanedLines, excludeTopRatio)
            }

            // Exclude top navigation bar (< Name ...) so header is not repeated on every screen.
            val bodyLines = cleanedLines.filter { line ->
                val inHeaderBar = line.topRatio < 0.105f && line.bottomRatio <= 0.118f
                !inHeaderBar
            }

            val frameMsgs = buildFrameMessages(bodyLines)
            if (frameMsgs.isNotEmpty()) {
                perFrameMessages.add(frameMsgs)
            }
        }

        val merged = mutableListOf<MergedChatMessage>()
        for (frameMsgs in perFrameMessages) {
            if (merged.isEmpty()) {
                merged.addAll(frameMsgs)
                continue
            }

            val maxOverlap = min(merged.size, frameMsgs.size)
            var matchedK = 0
            for (k in maxOverlap downTo 1) {
                var allMatch = true
                for (i in 0 until k) {
                    val prevMsg = merged[merged.size - k + i]
                    val nextMsg = frameMsgs[i]
                    if (!areMessagesEquivalent(prevMsg, nextMsg)) {
                        allMatch = false
                        break
                    }
                }
                if (allMatch) {
                    matchedK = k
                    break
                }
            }

            for (i in 0 until matchedK) {
                val idx = merged.size - matchedK + i
                merged[idx] = pickMoreCompleteMessage(merged[idx], frameMsgs[i])
            }

            for (i in matchedK until frameMsgs.size) {
                val candidate = frameMsgs[i]
                val prev = merged.lastOrNull()
                if (prev != null && areMessagesEquivalent(prev, candidate)) {
                    merged[merged.lastIndex] = pickMoreCompleteMessage(prev, candidate)
                } else {
                    merged.add(candidate)
                }
            }
        }

        val segmented = ChatSessionSegmenter.segment(merged)
        val formatted = formatTranscript(detectedTitle, segmented)
        return MergedOcrTranscript(
            chatTitle = detectedTitle,
            messages = merged,
            formattedText = formatted,
            hasLongGapSplit = segmented.hasLongGapSplit,
        )
    }

    private fun extractHeaderTitle(lines: List<OcrTextLine>, excludeTopRatio: Float): String {
        val headerCandidates = lines.filter { line ->
            line.topRatio >= excludeTopRatio &&
                line.topRatio < 0.105f &&
                line.bottomRatio <= 0.118f
        }
        return headerCandidates
            .filter { line ->
                val centerX = (line.leftRatio + line.rightRatio) * 0.5f
                val text = line.text
                centerX in 0.25f..0.75f &&
                    text.length in 1..32 &&
                    !TIME_ONLY_REGEX.matches(text) &&
                    !BATTERY_OR_SIGNAL_REGEX.matches(text) &&
                    text !in setOf("<", "‹", "×", "...", "···", "•••")
            }
            .sortedBy { abs(((it.leftRatio + it.rightRatio) * 0.5f) - 0.5f) }
            .firstOrNull()
            ?.text
            .orEmpty()
    }

    private fun buildFrameMessages(lines: List<OcrTextLine>): List<MergedChatMessage> {
        if (lines.isEmpty()) return emptyList()

        data class Block(
            var side: OcrSpeakerSide,
            var startLeft: Float,
            var lastBottom: Float,
            val textParts: MutableList<String>,
        )

        val blocks = mutableListOf<Block>()
        for (line in lines) {
            val classified = classifySide(line)
            val prev = blocks.lastOrNull()
            val gap = if (prev != null) line.topRatio - prev.lastBottom else Float.MAX_VALUE
            val canMerge = prev != null &&
                prev.side != OcrSpeakerSide.SYSTEM &&
                classified != OcrSpeakerSide.SYSTEM &&
                gap <= 0.024f &&
                (
                    classified == prev.side ||
                        classified == OcrSpeakerSide.UNKNOWN ||
                        abs(line.leftRatio - prev.startLeft) <= 0.045f
                    )

            if (canMerge) {
                prev!!.textParts.add(line.text)
                prev.lastBottom = max(prev.lastBottom, line.bottomRatio)
                if (prev.side == OcrSpeakerSide.UNKNOWN && classified != OcrSpeakerSide.UNKNOWN) {
                    prev.side = classified
                }
            } else {
                blocks.add(
                    Block(
                        side = classified,
                        startLeft = line.leftRatio,
                        lastBottom = line.bottomRatio,
                        textParts = mutableListOf(line.text),
                    ),
                )
            }
        }

        return blocks.mapNotNull { block ->
            val joined = joinWrappedLines(block.textParts).trim()
            if (joined.isEmpty()) null else MergedChatMessage(block.side, joined)
        }
    }

    internal fun classifySide(line: OcrTextLine): OcrSpeakerSide {
        val text = line.text.trim()
        val width = (line.rightRatio - line.leftRatio).coerceAtLeast(0f)
        val centerX = (line.leftRatio + line.rightRatio) * 0.5f

        if (ChatSessionSegmenter.isNewSessionDividerText(text) ||
            text.contains("撤回了一条消息") ||
            (ChatSessionSegmenter.isTimestampText(text) && centerX in 0.22f..0.78f) ||
            (centerX in 0.35f..0.65f && width < 0.45f && line.leftRatio > 0.25f && line.rightRatio < 0.75f)
        ) {
            return OcrSpeakerSide.SYSTEM
        }

        val leftMargin = line.leftRatio.coerceAtLeast(0f)
        val rightMargin = (1f - line.rightRatio).coerceAtLeast(0f)

        return when {
            line.rightRatio >= 0.72f && line.leftRatio >= 0.24f -> OcrSpeakerSide.RIGHT
            line.leftRatio > 0.20f && rightMargin < leftMargin - 0.05f -> OcrSpeakerSide.RIGHT
            line.leftRatio <= 0.24f && line.rightRatio <= 0.86f -> OcrSpeakerSide.LEFT
            else -> OcrSpeakerSide.UNKNOWN
        }
    }

    private fun joinWrappedLines(parts: List<String>): String {
        if (parts.isEmpty()) return ""
        val sb = StringBuilder(parts.first())
        for (i in 1 until parts.size) {
            val prevLast = sb.lastOrNull()
            val next = parts[i]
            val nextFirst = next.firstOrNull()
            val needsSpace = prevLast != null &&
                nextFirst != null &&
                prevLast.isAsciiWordChar() &&
                nextFirst.isAsciiWordChar()
            if (needsSpace) sb.append(' ')
            sb.append(next)
        }
        return sb.toString()
    }

    private fun Char.isAsciiWordChar(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    private fun isOverlayNoise(text: String): Boolean {
        if (OVERLAY_NOISE_PHRASES.any { text.contains(it) }) return true
        if (text.contains("已采") && text.contains("屏")) return true
        if (text.contains("自动截第") && text.contains("屏")) return true
        if (text.contains("自动") && text.contains("总结") && text.length <= 16) return true
        return false
    }

    internal fun areMessagesEquivalent(a: MergedChatMessage, b: MergedChatMessage): Boolean {
        val sideCompatible = a.side == b.side ||
            a.side == OcrSpeakerSide.UNKNOWN ||
            b.side == OcrSpeakerSide.UNKNOWN
        if (!sideCompatible) return false

        val na = normalizeForCompare(a.text)
        val nb = normalizeForCompare(b.text)
        if (na.isEmpty() && nb.isEmpty()) return true
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true

        val minLen = min(na.length, nb.length)
        if (minLen >= 4 && (na.contains(nb) || nb.contains(na))) return true

        val maxLen = max(na.length, nb.length)
        if (maxLen >= 4) {
            val dist = levenshtein(na, nb)
            val similarity = 1f - dist.toFloat() / maxLen.toFloat()
            if (similarity >= 0.82f) return true
        }
        return false
    }

    private fun pickMoreCompleteMessage(a: MergedChatMessage, b: MergedChatMessage): MergedChatMessage {
        val naLen = normalizeForCompare(a.text).length
        val nbLen = normalizeForCompare(b.text).length
        val bestText = if (nbLen > naLen) b.text else a.text
        val bestSide = if (a.side != OcrSpeakerSide.UNKNOWN) a.side else b.side
        return MergedChatMessage(bestSide, bestText)
    }

    private fun normalizeForCompare(text: String): String =
        PUNCT_OR_SPACE_REGEX.replace(text, "").lowercase()

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length

        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            val ca = a[i - 1]
            for (j in 1..b.length) {
                val cost = if (ca == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost,
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

    private fun formatTranscript(title: String, segmented: SegmentedChatTranscript): String {
        val hasMessages = segmented.earlierMessages.isNotEmpty() || segmented.latestMessages.isNotEmpty()
        if (!hasMessages && title.isBlank()) return ""
        val lines = mutableListOf<String>()
        if (title.isNotBlank()) {
            lines.add("对话对象/群名：$title")
            if (hasMessages) lines.add("---")
        }
        if (segmented.hasLongGapSplit) {
            lines.add("【较早的历史对话（时间间隔较久，默认忽略；仅当下方最新消息明确回指或延续其中事项时才参考）】")
            for (msg in segmented.earlierMessages) {
                lines.add("${msg.side.label} ${msg.text}")
            }
            lines.add("")
            lines.add("【当前最新对话（请默认只针对此段做总结、提取要点并生成回复）】")
            for (msg in segmented.latestMessages) {
                lines.add("${msg.side.label} ${msg.text}")
            }
        } else {
            for (msg in segmented.latestMessages) {
                lines.add("${msg.side.label} ${msg.text}")
            }
        }
        return lines.joinToString("\n")
    }
}

package com.chatlens.core.ocr

internal enum class DateQualifierKind {
    TIME_ONLY,
    TODAY,
    YESTERDAY,
    DAY_BEFORE_YEST,
    WEEKDAY,
    MONTH_DAY,
    FULL_DATE,
}

internal data class ParsedChatTimestamp(
    val kind: DateQualifierKind,
    val dateKey: Int?,
    val minutesOfDay: Int?,
    val rawText: String,
)

data class SegmentedChatTranscript(
    val earlierMessages: List<MergedChatMessage>,
    val latestMessages: List<MergedChatMessage>,
    val splitDividerText: String = "",
) {
    val hasLongGapSplit: Boolean
        get() = earlierMessages.isNotEmpty() && latestMessages.isNotEmpty()
}

/**
 * Splits merged chat messages into an earlier historical segment and the latest active session
 * when separated by an explicit new-message divider or a long time/date gap.
 */
object ChatSessionSegmenter {

    const val DEFAULT_LONG_GAP_MINUTES: Int = 120

    private val TIME_PART_REGEX = Regex(
        """^(?:(凌晨|早上|上午|中午|下午|傍晚|晚上|深夜)\s*)?(\d{1,2}):(\d{2})(?::\d{2})?(?:\s*(AM|PM))?$""",
        RegexOption.IGNORE_CASE,
    )
    private val FULL_DATE_PREFIX_REGEX = Regex(
        """^(\d{4})[-/年](\d{1,2})[-/月](\d{1,2})日?(?:\s+(.+))?$""",
    )
    private val MONTH_DAY_PREFIX_REGEX = Regex(
        """^(\d{1,2})[-/月](\d{1,2})日?(?:\s+(.+))?$""",
    )
    private val ENGLISH_MONTH_PREFIX_REGEX = Regex(
        """^(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\.?\s+(\d{1,2})(?:,\s*(\d{4}))?(?:\s+(.+))?$""",
        RegexOption.IGNORE_CASE,
    )
    private val TODAY_PREFIX_REGEX = Regex(
        """^(今天|Today)(?:\s+(.+))?$""",
        RegexOption.IGNORE_CASE,
    )
    private val YESTERDAY_PREFIX_REGEX = Regex(
        """^(昨天|Yesterday)(?:\s+(.+))?$""",
        RegexOption.IGNORE_CASE,
    )
    private val DAY_BEFORE_YEST_PREFIX_REGEX = Regex(
        """^前天(?:\s+(.+))?$""",
    )
    private val WEEKDAY_CN_PREFIX_REGEX = Regex(
        """^(?:星期|周)([一二三四五六日天])(?:\s+(.+))?$""",
    )
    private val WEEKDAY_EN_PREFIX_REGEX = Regex(
        """^(Mon(?:day)?|Tue(?:sday)?|Wed(?:nesday)?|Thu(?:rsday)?|Fri(?:day)?|Sat(?:urday)?|Sun(?:day)?)(?:,?\s+(.+))?$""",
        RegexOption.IGNORE_CASE,
    )

    private val COLON_SPACE_REGEX = Regex("""\s*:\s*""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")
    private val CN_DATE_SPACE_REGEX = Regex("""\s*([年月日])\s*""")

    private val ENGLISH_MONTHS = mapOf(
        "jan" to 1,
        "feb" to 2,
        "mar" to 3,
        "apr" to 4,
        "may" to 5,
        "jun" to 6,
        "jul" to 7,
        "aug" to 8,
        "sep" to 9,
        "oct" to 10,
        "nov" to 11,
        "dec" to 12,
    )

    private val CN_WEEKDAYS = mapOf(
        '一' to 1,
        '二' to 2,
        '三' to 3,
        '四' to 4,
        '五' to 5,
        '六' to 6,
        '日' to 7,
        '天' to 7,
    )

    private val EN_WEEKDAYS = mapOf(
        "mon" to 1,
        "tue" to 2,
        "wed" to 3,
        "thu" to 4,
        "fri" to 5,
        "sat" to 6,
        "sun" to 7,
    )

    fun isNewSessionDividerText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        return trimmed.contains("以下为新消息") ||
            trimmed.contains("以上是历史消息") ||
            trimmed == "新消息" ||
            trimmed.contains("unread messages", ignoreCase = true)
    }

    fun isTimestampText(text: String): Boolean = parseTimestamp(text) != null

    internal fun parseTimestamp(text: String): ParsedChatTimestamp? {
        val normalized = normalizeTimestampText(text)
        if (normalized.isEmpty()) return null

        FULL_DATE_PREFIX_REGEX.matchEntire(normalized)?.let { match ->
            val year = match.groupValues[1].toIntOrNull() ?: return null
            val month = match.groupValues[2].toIntOrNull() ?: return null
            val day = match.groupValues[3].toIntOrNull() ?: return null
            if (month !in 1..12 || day !in 1..31) return null
            val trailing = match.groupValues[4].trim()
            val minutes = if (trailing.isEmpty()) null else parseTimeOfDayMinutes(trailing) ?: return null
            return ParsedChatTimestamp(
                kind = DateQualifierKind.FULL_DATE,
                dateKey = year * 10000 + month * 100 + day,
                minutesOfDay = minutes,
                rawText = text.trim(),
            )
        }

        MONTH_DAY_PREFIX_REGEX.matchEntire(normalized)?.let { match ->
            val month = match.groupValues[1].toIntOrNull() ?: return null
            val day = match.groupValues[2].toIntOrNull() ?: return null
            if (month !in 1..12 || day !in 1..31) return null
            val trailing = match.groupValues[3].trim()
            val minutes = if (trailing.isEmpty()) null else parseTimeOfDayMinutes(trailing) ?: return null
            return ParsedChatTimestamp(
                kind = DateQualifierKind.MONTH_DAY,
                dateKey = month * 100 + day,
                minutesOfDay = minutes,
                rawText = text.trim(),
            )
        }

        ENGLISH_MONTH_PREFIX_REGEX.matchEntire(normalized)?.let { match ->
            val monthStr = match.groupValues[1].lowercase().take(3)
            val month = ENGLISH_MONTHS[monthStr] ?: return null
            val day = match.groupValues[2].toIntOrNull() ?: return null
            if (day !in 1..31) return null
            val year = match.groupValues[3].toIntOrNull()
            val trailing = match.groupValues[4].trim()
            val minutes = if (trailing.isEmpty()) null else parseTimeOfDayMinutes(trailing) ?: return null
            return if (year != null) {
                ParsedChatTimestamp(
                    kind = DateQualifierKind.FULL_DATE,
                    dateKey = year * 10000 + month * 100 + day,
                    minutesOfDay = minutes,
                    rawText = text.trim(),
                )
            } else {
                ParsedChatTimestamp(
                    kind = DateQualifierKind.MONTH_DAY,
                    dateKey = month * 100 + day,
                    minutesOfDay = minutes,
                    rawText = text.trim(),
                )
            }
        }

        TODAY_PREFIX_REGEX.matchEntire(normalized)?.let { match ->
            val trailing = match.groupValues[2].trim()
            val minutes = if (trailing.isEmpty()) null else parseTimeOfDayMinutes(trailing) ?: return null
            return ParsedChatTimestamp(
                kind = DateQualifierKind.TODAY,
                dateKey = null,
                minutesOfDay = minutes,
                rawText = text.trim(),
            )
        }

        YESTERDAY_PREFIX_REGEX.matchEntire(normalized)?.let { match ->
            val trailing = match.groupValues[2].trim()
            val minutes = if (trailing.isEmpty()) null else parseTimeOfDayMinutes(trailing) ?: return null
            return ParsedChatTimestamp(
                kind = DateQualifierKind.YESTERDAY,
                dateKey = null,
                minutesOfDay = minutes,
                rawText = text.trim(),
            )
        }

        DAY_BEFORE_YEST_PREFIX_REGEX.matchEntire(normalized)?.let { match ->
            val trailing = match.groupValues[1].trim()
            val minutes = if (trailing.isEmpty()) null else parseTimeOfDayMinutes(trailing) ?: return null
            return ParsedChatTimestamp(
                kind = DateQualifierKind.DAY_BEFORE_YEST,
                dateKey = null,
                minutesOfDay = minutes,
                rawText = text.trim(),
            )
        }

        WEEKDAY_CN_PREFIX_REGEX.matchEntire(normalized)?.let { match ->
            val weekdayChar = match.groupValues[1].firstOrNull() ?: return null
            val weekdayNum = CN_WEEKDAYS[weekdayChar] ?: return null
            val trailing = match.groupValues[2].trim()
            val minutes = if (trailing.isEmpty()) null else parseTimeOfDayMinutes(trailing) ?: return null
            return ParsedChatTimestamp(
                kind = DateQualifierKind.WEEKDAY,
                dateKey = weekdayNum,
                minutesOfDay = minutes,
                rawText = text.trim(),
            )
        }

        WEEKDAY_EN_PREFIX_REGEX.matchEntire(normalized)?.let { match ->
            val key = match.groupValues[1].lowercase().take(3)
            val weekdayNum = EN_WEEKDAYS[key] ?: return null
            val trailing = match.groupValues[2].trim()
            val minutes = if (trailing.isEmpty()) null else parseTimeOfDayMinutes(trailing) ?: return null
            return ParsedChatTimestamp(
                kind = DateQualifierKind.WEEKDAY,
                dateKey = weekdayNum,
                minutesOfDay = minutes,
                rawText = text.trim(),
            )
        }

        parseTimeOfDayMinutes(normalized)?.let { minutes ->
            return ParsedChatTimestamp(
                kind = DateQualifierKind.TIME_ONLY,
                dateKey = null,
                minutesOfDay = minutes,
                rawText = text.trim(),
            )
        }

        return null
    }

    internal fun isLongGap(
        prev: ParsedChatTimestamp,
        next: ParsedChatTimestamp,
        thresholdMinutes: Int = DEFAULT_LONG_GAP_MINUTES,
    ): Boolean {
        // Case 1: Explicit date-only header followed by message time (e.g., Telegram/WhatsApp "11月20日" -> "14:20").
        if (prev.kind != DateQualifierKind.TIME_ONLY &&
            prev.minutesOfDay == null &&
            next.kind == DateQualifierKind.TIME_ONLY
        ) {
            return false
        }

        // Case 2: Same-day equivalent pairs (TIME_ONLY / TODAY).
        if (isTodayOrTimeOnly(prev.kind) && isTodayOrTimeOnly(next.kind)) {
            val m1 = prev.minutesOfDay
            val m2 = next.minutesOfDay
            if (m1 != null && m2 != null) {
                val delta = if (m2 >= m1) m2 - m1 else (1440 - m1) + m2
                return delta >= thresholdMinutes
            }
            return false
        }

        // Case 3: Same explicit past date qualifier (e.g., 昨天 10:00 -> 昨天 15:00).
        if (prev.kind == next.kind && prev.dateKey == next.dateKey) {
            val m1 = prev.minutesOfDay
            val m2 = next.minutesOfDay
            if (m1 != null && m2 != null && m2 >= m1) {
                return (m2 - m1) >= thresholdMinutes
            }
            return false
        }

        // Case 4: Consecutive days that may represent a continuous late-night chat crossing midnight.
        val isConsecutiveDayPair = when {
            prev.kind == DateQualifierKind.YESTERDAY && next.kind == DateQualifierKind.TODAY -> true
            prev.kind == DateQualifierKind.YESTERDAY &&
                next.kind == DateQualifierKind.TIME_ONLY &&
                prev.minutesOfDay != null -> true
            prev.kind == DateQualifierKind.DAY_BEFORE_YEST && next.kind == DateQualifierKind.YESTERDAY -> true
            prev.kind == DateQualifierKind.WEEKDAY && next.kind == DateQualifierKind.WEEKDAY -> {
                val d1 = prev.dateKey
                val d2 = next.dateKey
                d1 != null && d2 != null && d2 == (if (d1 == 7) 1 else d1 + 1)
            }
            else -> false
        }
        if (isConsecutiveDayPair) {
            val m1 = prev.minutesOfDay
            val m2 = next.minutesOfDay
            if (m1 != null && m2 != null && m1 >= 21 * 60 && m2 <= 3 * 60) {
                val delta = (1440 - m1) + m2
                return delta >= thresholdMinutes
            }
            return true
        }

        // Case 5: Any other distinct date qualifiers (cross-day / cross-week / cross-month).
        return true
    }

    fun segment(
        messages: List<MergedChatMessage>,
        thresholdMinutes: Int = DEFAULT_LONG_GAP_MINUTES,
    ): SegmentedChatTranscript {
        if (messages.isEmpty()) {
            return SegmentedChatTranscript(
                earlierMessages = emptyList(),
                latestMessages = emptyList(),
                splitDividerText = "",
            )
        }

        var lastTimestamp: ParsedChatTimestamp? = null
        var seenNonSystem = false
        val splitCandidates = mutableListOf<Pair<Int, String>>()

        for ((idx, msg) in messages.withIndex()) {
            if (msg.side == OcrSpeakerSide.SYSTEM) {
                if (isNewSessionDividerText(msg.text)) {
                    if (seenNonSystem) {
                        splitCandidates.add(idx to msg.text)
                    }
                    continue
                }
                val ts = parseTimestamp(msg.text)
                if (ts != null) {
                    if (seenNonSystem) {
                        val prevTs = lastTimestamp
                        if (prevTs != null && isLongGap(prevTs, ts, thresholdMinutes)) {
                            splitCandidates.add(idx to msg.text)
                        } else if (prevTs == null && ts.kind == DateQualifierKind.TODAY) {
                            splitCandidates.add(idx to msg.text)
                        }
                    }
                    lastTimestamp = ts
                }
            } else {
                seenNonSystem = true
            }
        }

        for (i in splitCandidates.lastIndex downTo 0) {
            val (splitIdx, dividerText) = splitCandidates[i]
            val earlier = messages.subList(0, splitIdx)
            val latest = messages.subList(splitIdx, messages.size)
            val earlierHasChat = earlier.any { it.side != OcrSpeakerSide.SYSTEM }
            val latestHasChat = latest.any { it.side != OcrSpeakerSide.SYSTEM }
            if (earlierHasChat && latestHasChat) {
                return SegmentedChatTranscript(
                    earlierMessages = earlier.toList(),
                    latestMessages = latest.toList(),
                    splitDividerText = dividerText,
                )
            }
        }

        return SegmentedChatTranscript(
            earlierMessages = emptyList(),
            latestMessages = messages,
            splitDividerText = "",
        )
    }

    private fun isTodayOrTimeOnly(kind: DateQualifierKind): Boolean =
        kind == DateQualifierKind.TIME_ONLY || kind == DateQualifierKind.TODAY

    private fun normalizeTimestampText(raw: String): String {
        val trimmed = raw.trim().replace('：', ':')
        if (trimmed.isEmpty()) return ""
        val collapsedSpaces = MULTI_SPACE_REGEX.replace(trimmed, " ")
        val fixedColons = COLON_SPACE_REGEX.replace(collapsedSpaces, ":")
        return CN_DATE_SPACE_REGEX.replace(fixedColons) { match ->
            val unit = match.groupValues[1]
            if (unit == "日") "日 " else unit
        }.trim()
    }

    private fun parseTimeOfDayMinutes(text: String): Int? {
        val match = TIME_PART_REGEX.matchEntire(text.trim()) ?: return null
        val period = match.groupValues[1]
        var hour = match.groupValues[2].toIntOrNull() ?: return null
        val minute = match.groupValues[3].toIntOrNull() ?: return null
        val amPm = match.groupValues[4].uppercase()

        if (minute !in 0..59) return null

        if (amPm.isNotEmpty()) {
            if (hour !in 1..12) return null
            if (amPm == "PM" && hour in 1..11) {
                hour += 12
            } else if (amPm == "AM" && hour == 12) {
                hour = 0
            }
        } else if (period.isNotEmpty()) {
            when (period) {
                "下午", "傍晚", "晚上", "深夜" -> {
                    if (hour !in 0..23) return null
                    if (hour in 1..11) hour += 12
                }
                "中午" -> {
                    if (hour !in 0..23) return null
                    if (hour in 1..5) hour += 12
                }
                "凌晨" -> {
                    if (hour !in 0..23) return null
                    if (hour == 12) hour = 0
                }
                "早上", "上午" -> {
                    if (hour !in 0..23) return null
                    if (hour == 12) hour = 0
                }
            }
        }

        if (hour !in 0..23) return null
        return hour * 60 + minute
    }
}

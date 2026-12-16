package com.chatlens.core.ocr

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChatSessionSegmenterTest {

    private fun line(
        text: String,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ) = OcrTextLine(text = text, leftRatio = left, topRatio = top, rightRatio = right, bottomRatio = bottom)

    @Test
    fun splitsCrossDayAndCrossDateConversationsWithStructuredSections() {
        val frame = FrameOcrResult(
            frameIndex = 1,
            lines = listOf(
                line("张三", 0.44f, 0.06f, 0.56f, 0.09f),
                line("11月20日 14:20", 0.36f, 0.14f, 0.64f, 0.165f),
                line("上个月那个报销单审批过了", 0.16f, 0.19f, 0.72f, 0.23f),
                line("收到，辛苦了", 0.46f, 0.25f, 0.84f, 0.29f),
                line("19:30", 0.44f, 0.34f, 0.56f, 0.365f),
                line("今晚有空一起吃个饭吗？", 0.16f, 0.39f, 0.70f, 0.43f),
            ),
        )

        val merged = OcrTranscriptMerger.merge(listOf(frame))
        assertTrue(merged.hasLongGapSplit)
        assertTrue(merged.formattedText.contains("【较早的历史对话"))
        assertTrue(merged.formattedText.contains("【当前最新对话"))

        val earlierIdx = merged.formattedText.indexOf("上个月那个报销单审批过了")
        val splitIdx = merged.formattedText.indexOf("【当前最新对话")
        val latestIdx = merged.formattedText.indexOf("今晚有空一起吃个饭吗？")
        assertTrue(earlierIdx in 0 until splitIdx)
        assertTrue(latestIdx > splitIdx)

        // Additional cross-day variants
        val fullDateToToday = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "2025年10月1日 下午3:15"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "国庆去哪里玩"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "今天 09:20"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "周末帮我看个合同"),
            ),
        )
        assertTrue(fullDateToToday.hasLongGapSplit)
        assertEquals(2, fullDateToToday.earlierMessages.size)
        assertEquals(2, fullDateToToday.latestMessages.size)

        val yesterdayToTodayTimeOnly = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "昨天 15:00"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "资料发你邮箱了"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "09:10"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "中午一起点奶茶吗"),
            ),
        )
        assertTrue(yesterdayToTodayTimeOnly.hasLongGapSplit)
        assertEquals("09:10", yesterdayToTodayTimeOnly.splitDividerText)

        val weekdayGap = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "星期一 10:00"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "周一开会"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "星期三 14:00"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "周三下午茶吗"),
            ),
        )
        assertTrue(weekdayGap.hasLongGapSplit)
    }

    @Test
    fun splitsSameDayGapsAtOrAboveThresholdIncludingEnglishAndFullwidthColon() {
        val sameDay24h = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "09:30"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "早安，文件先看下"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "14:20"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "下午茶喝什么"),
            ),
        )
        assertTrue(sameDay24h.hasLongGapSplit)

        val cnPeriodsAndFullwidth = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "上午 10：00"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "早上的需求确认好了"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "下午 3:15"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "晚上去打球吗"),
            ),
        )
        assertTrue(cnPeriodsAndFullwidth.hasLongGapSplit)

        val englishAmPm = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "Yesterday 3:15 PM"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "Sent the deck"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "Today 10:00 AM"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "Lunch today?"),
            ),
        )
        assertTrue(englishAmPm.hasLongGapSplit)
    }

    @Test
    fun doesNotSplitShortGapsOrContinuousActiveChat() {
        val shortGap = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "14:20"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "美术不加不行"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "15:10"),
                MergedChatMessage(OcrSpeakerSide.RIGHT, "那我再去协调下"),
            ),
        )
        assertFalse(shortGap.hasLongGapSplit)

        val continuousChat = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "10:00"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "第一段"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "10:40"),
                MergedChatMessage(OcrSpeakerSide.RIGHT, "第二段"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "11:20"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "第三段"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "12:00"),
                MergedChatMessage(OcrSpeakerSide.RIGHT, "第四段"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "12:40"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "第五段"),
            ),
        )
        assertFalse(continuousChat.hasLongGapSplit)
    }

    @Test
    fun handlesMidnightCrossingAccurately() {
        val yesterdayNightToMidnight = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "昨天 23:50"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "睡了吗"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "00:10"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "刚忘发你截图了"),
            ),
        )
        assertFalse(yesterdayNightToMidnight.hasLongGapSplit)

        val timeOnlyMidnightWrap = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "23:45"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "还在忙吗"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "00:15"),
                MergedChatMessage(OcrSpeakerSide.RIGHT, "刚下线"),
            ),
        )
        assertFalse(timeOnlyMidnightWrap.hasLongGapSplit)

        val longMidnightGap = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "昨天 21:00"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "晚点聊"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "02:00"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "失眠了"),
            ),
        )
        assertTrue(longMidnightGap.hasLongGapSplit)
    }

    @Test
    fun splitsAtLastLongGapWhenMultipleGapsExist() {
        val messages = listOf(
            MergedChatMessage(OcrSpeakerSide.SYSTEM, "10月5日"),
            MergedChatMessage(OcrSpeakerSide.LEFT, "假期愉快"),
            MergedChatMessage(OcrSpeakerSide.SYSTEM, "昨天 15:00"),
            MergedChatMessage(OcrSpeakerSide.RIGHT, "项目文档发你了"),
            MergedChatMessage(OcrSpeakerSide.SYSTEM, "19:20"),
            MergedChatMessage(OcrSpeakerSide.LEFT, "今晚吃啥"),
            MergedChatMessage(OcrSpeakerSide.SYSTEM, "19:25"),
            MergedChatMessage(OcrSpeakerSide.RIGHT, "都可以呀"),
        )

        val segmented = ChatSessionSegmenter.segment(messages)
        assertTrue(segmented.hasLongGapSplit)
        assertEquals("19:20", segmented.splitDividerText)
        assertEquals(4, segmented.earlierMessages.size)
        assertEquals(4, segmented.latestMessages.size)
        assertTrue(segmented.latestMessages.any { it.text == "今晚吃啥" })
        assertTrue(segmented.latestMessages.any { it.text == "都可以呀" })
    }

    @Test
    fun splitsOnExplicitDividersAndTodayHeaderWithoutEarlierTimestamp() {
        val unreadDivider = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.LEFT, "上周的截图在这"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "以下为新消息"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "在吗，急事"),
            ),
        )
        assertTrue(unreadDivider.hasLongGapSplit)
        assertEquals("以下为新消息", unreadDivider.splitDividerText)

        val todayWithoutEarlierTs = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.LEFT, "上面被滑出屏幕的旧话题"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "今天 19:20"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "刚才新发的消息"),
            ),
        )
        assertTrue(todayWithoutEarlierTs.hasLongGapSplit)
        assertEquals("今天 19:20", todayWithoutEarlierTs.splitDividerText)
    }

    @Test
    fun doesNotSplitDateOnlyHeaderFromItsOwnMessageTime() {
        val telegramStyle = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "11月20日"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "14:20"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "合同看完了吗"),
            ),
        )
        assertFalse(telegramStyle.hasLongGapSplit)
    }

    @Test
    fun fallsBackToEarlierSplitWhenTrailingTimestampHasNoFollowingMessages() {
        val trailingTimestamp = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "昨天 10:00"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "昨天的话题"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "14:00"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "今天刚发的消息"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "18:30"),
            ),
        )
        assertTrue(trailingTimestamp.hasLongGapSplit)
        assertEquals("14:00", trailingTimestamp.splitDividerText)
        assertTrue(trailingTimestamp.latestMessages.any { it.text == "今天刚发的消息" })

        val onlyTrailingTimestamp = ChatSessionSegmenter.segment(
            listOf(
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "10:00"),
                MergedChatMessage(OcrSpeakerSide.LEFT, "上午的话题"),
                MergedChatMessage(OcrSpeakerSide.SYSTEM, "15:00"),
            ),
        )
        assertFalse(onlyTrailingTimestamp.hasLongGapSplit)
    }

    @Test
    fun classifiesOffCenterTimeMessageAsChatBubbleNotSystem() {
        val leftTimeBubble = line("14:20", left = 0.14f, top = 0.30f, right = 0.25f, bottom = 0.33f)
        assertEquals(OcrSpeakerSide.LEFT, OcrTranscriptMerger.classifySide(leftTimeBubble))

        val centeredTimeDivider = line("14:20", left = 0.43f, top = 0.30f, right = 0.57f, bottom = 0.33f)
        assertEquals(OcrSpeakerSide.SYSTEM, OcrTranscriptMerger.classifySide(centeredTimeDivider))
    }
}

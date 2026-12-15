package com.chatlens.core.ocr

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OcrTranscriptMergerTest {

    private fun line(
        text: String,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ) = OcrTextLine(text = text, leftRatio = left, topRatio = top, rightRatio = right, bottomRatio = bottom)

    @Test
    fun filtersSystemBarsAndOverlayPillAndExtractsChatTitleOnce() {
        val frame1 = FrameOcrResult(
            frameIndex = 1,
            lines = listOf(
                line("00:16", 0.04f, 0.01f, 0.14f, 0.03f), // status bar
                line("95", 0.91f, 0.01f, 0.96f, 0.03f), // battery
                line("<", 0.03f, 0.06f, 0.08f, 0.09f),
                line("李明嵩", 0.43f, 0.06f, 0.57f, 0.09f),
                line("已采 1/12 屏 正在自动下翻…", 0.20f, 0.11f, 0.80f, 0.14f), // overlay pill
                line("有新项目应该会好点吧", 0.35f, 0.22f, 0.84f, 0.26f),
                line("美术不加不行，东西太多了，", 0.18f, 0.31f, 0.81f, 0.34f),
                line("不然说做不完美术还不加班", 0.18f, 0.345f, 0.80f, 0.375f),
                line("按住说话", 0.25f, 0.93f, 0.75f, 0.97f), // bottom input bar
            ),
        )
        val frame2 = FrameOcrResult(
            frameIndex = 2,
            lines = listOf(
                line("李明嵩", 0.43f, 0.06f, 0.57f, 0.09f),
                line("美术不加不行，东西太多了，", 0.18f, 0.18f, 0.81f, 0.21f),
                line("不然说做不完美术还不加班", 0.18f, 0.215f, 0.80f, 0.245f),
                line("00:18", 0.45f, 0.28f, 0.55f, 0.305f),
                line("明天下午三点碰一下吧", 0.36f, 0.34f, 0.84f, 0.38f),
            ),
        )

        val merged = OcrTranscriptMerger.merge(listOf(frame1, frame2))
        assertEquals("李明嵩", merged.chatTitle)
        assertEquals(4, merged.messages.size)
        assertEquals(OcrSpeakerSide.RIGHT, merged.messages[0].side)
        assertEquals("有新项目应该会好点吧", merged.messages[0].text)

        assertEquals(OcrSpeakerSide.LEFT, merged.messages[1].side)
        assertEquals("美术不加不行，东西太多了，不然说做不完美术还不加班", merged.messages[1].text)

        assertEquals(OcrSpeakerSide.SYSTEM, merged.messages[2].side)
        assertEquals("00:18", merged.messages[2].text)

        assertEquals(OcrSpeakerSide.RIGHT, merged.messages[3].side)
        assertEquals("明天下午三点碰一下吧", merged.messages[3].text)

        assertFalse(merged.formattedText.contains("按住说话"))
        assertFalse(merged.formattedText.contains("正在自动下翻"))
        assertTrue(merged.formattedText.contains("对话对象/群名：李明嵩"))
    }

    @Test
    fun keepsLongerVersionWhenMessageIsClippedAcrossFrames() {
        val frame1 = FrameOcrResult(
            frameIndex = 1,
            lines = listOf(
                line("我方先确认报价", 0.36f, 0.20f, 0.84f, 0.24f),
                line("昨天就要我们加班，我们明", 0.18f, 0.82f, 0.80f, 0.86f),
            ),
        )
        val frame2 = FrameOcrResult(
            frameIndex = 2,
            lines = listOf(
                line("昨天就要我们加班，我们明天不加，最近真的排不过来。", 0.18f, 0.16f, 0.81f, 0.20f),
                line("收到，辛苦了", 0.42f, 0.25f, 0.84f, 0.29f),
            ),
        )

        val merged = OcrTranscriptMerger.merge(listOf(frame1, frame2))
        assertEquals(3, merged.messages.size)
        assertEquals("我方先确认报价", merged.messages[0].text)
        assertEquals("昨天就要我们加班，我们明天不加，最近真的排不过来。", merged.messages[1].text)
        assertEquals("收到，辛苦了", merged.messages[2].text)
    }

    @Test
    fun keepsShortTrailingLineInMultiLineRightBubbleGroupedCorrectly() {
        val frame = FrameOcrResult(
            frameIndex = 1,
            lines = listOf(
                line("好的没问题，周五下午三点我把最终方案发您", 0.23f, 0.30f, 0.84f, 0.335f),
                line("确认一下", 0.23f, 0.34f, 0.42f, 0.37f),
            ),
        )

        val merged = OcrTranscriptMerger.merge(listOf(frame))
        assertEquals(1, merged.messages.size)
        assertEquals(OcrSpeakerSide.RIGHT, merged.messages.first().side)
        assertEquals("好的没问题，周五下午三点我把最终方案发您确认一下", merged.messages.first().text)
    }
}

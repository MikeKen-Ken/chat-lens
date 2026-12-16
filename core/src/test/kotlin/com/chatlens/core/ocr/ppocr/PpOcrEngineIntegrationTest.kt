package com.chatlens.core.ocr.ppocr

import com.chatlens.core.ocr.FrameOcrResult
import com.chatlens.core.ocr.OcrSpeakerSide
import com.chatlens.core.ocr.OcrTextLine
import com.chatlens.core.ocr.OcrTranscriptMerger
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PpOcrEngineIntegrationTest {

    private data class ChatEntry(
        val isRight: Boolean,
        val lines: List<String>,
    )

    @Test
    fun `ppocrv6 small recognizes synthetic 1080x2400 chat screenshot and merges sides`() {
        assumeTrue(System.getProperty("chatlens.ocrIt") == "true")

        val assetsDir = File(System.getProperty("chatlens.ocrAssetsDir").orEmpty())
        val detFile = File(assetsDir, "ppocrv6_small_det.onnx")
        val recFile = File(assetsDir, "ppocrv6_small_rec.onnx")
        val dictFile = File(assetsDir, "ppocrv6_dict.txt")
        assumeTrue(detFile.isFile && recFile.isFile && dictFile.isFile)

        val bodyFont = Font("Microsoft YaHei", Font.PLAIN, 36)
        assumeTrue(bodyFont.canDisplayUpTo("测试中文") == -1)

        val w = 1080
        val h = 2400
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)

        // Background
        g.color = Color(0xED, 0xED, 0xED)
        g.fillRect(0, 0, w, h)

        // Top navigation bar (0..230px)
        g.color = Color(0xF7, 0xF7, 0xF7)
        g.fillRect(0, 0, w, 230)
        g.color = Color(0xDC, 0xDC, 0xDC)
        g.fillRect(0, 229, w, 2)

        val titleText = "产品讨论群"
        val titleFont = Font("Microsoft YaHei", Font.BOLD, 48)
        g.font = titleFont
        g.color = Color(0x18, 0x18, 0x18)
        val titleFm = g.fontMetrics
        val titleW = titleFm.stringWidth(titleText)
        g.drawString(titleText, (w - titleW) / 2, 150)

        // Chat bubbles (kept within realistic 170..850 left and 230..910 right bubble widths)
        val entries = listOf(
            ChatEntry(false, listOf("早上好，需求评审几点开始？")),
            ChatEntry(true, listOf("上午10点在302会议室。")),
            ChatEntry(false, listOf("收到，v0.10.0的OCR测试跑完了吗？")),
            ChatEntry(
                true,
                listOf(
                    "刚跑完本地基准测试，",
                    "中文和数字识别准确率提升明显。",
                ),
            ),
            ChatEntry(false, listOf("太好了，安装包大概增加多少？")),
            ChatEntry(true, listOf("大约30MB左右，不压缩直接读取。")),
            ChatEntry(false, listOf("OK，记得把SHA256一起核对一下。")),
            ChatEntry(true, listOf("没问题，下午3点前发测试群。")),
            ChatEntry(false, listOf("好嘞，辛苦啦，会议室见！")),
            ChatEntry(true, listOf("一会儿见，10点准时开始。")),
        )

        g.font = bodyFont
        val fm = g.fontMetrics
        val lineHeight = fm.height + 10
        val padX = 28
        val padY = 20
        var curY = 290

        val expectedLines = mutableListOf<String>()
        expectedLines.add(titleText)

        for (entry in entries) {
            expectedLines.addAll(entry.lines)
            val textW = entry.lines.maxOf { fm.stringWidth(it) }
            val bubbleW = textW + padX * 2
            val bubbleH = entry.lines.size * lineHeight + padY * 2 - 10

            if (!entry.isRight) {
                // Left gray avatar (30..140)
                g.color = Color(0x9E, 0xA4, 0xB0)
                g.fillRoundRect(30, curY, 110, 110, 18, 18)

                // White bubble starting at x=170
                val bubbleX = 170
                g.color = Color.WHITE
                g.fillRoundRect(bubbleX, curY, bubbleW, bubbleH, 20, 20)

                g.color = Color(0x19, 0x19, 0x19)
                for ((li, line) in entry.lines.withIndex()) {
                    val baseY = curY + padY + fm.ascent + li * lineHeight
                    g.drawString(line, bubbleX + padX, baseY)
                }
            } else {
                // Right avatar (940..1050)
                g.color = Color(0x4B, 0x57, 0xD1)
                g.fillRoundRect(940, curY, 110, 110, 18, 18)

                // Green bubble (#95EC69) ending at x=910
                val bubbleX = 910 - bubbleW
                g.color = Color(0x95, 0xEC, 0x69)
                g.fillRoundRect(bubbleX, curY, bubbleW, bubbleH, 20, 20)

                g.color = Color(0x19, 0x19, 0x19)
                for ((li, line) in entry.lines.withIndex()) {
                    val baseY = curY + padY + fm.ascent + li * lineHeight
                    g.drawString(line, bubbleX + padX, baseY)
                }
            }
            curY += maxOf(bubbleH, 110) + 38
        }
        g.dispose()

        val argb = IntArray(w * h)
        img.getRGB(0, 0, w, h, argb, 0, w)

        val dictLines = dictFile.readLines(Charsets.UTF_8).map { it.trimEnd('\r') }
        val engine = PpOcrEngine(
            detModel = detFile.readBytes(),
            recModel = recFile.readBytes(),
            dictLines = dictLines,
        )
        try {
            val warmStart = System.nanoTime()
            engine.warmUp()
            val warmMs = (System.nanoTime() - warmStart) / 1_000_000L

            val recStart = System.nanoTime()
            val recognized = engine.recognize(argb, w, h)
            val recMs = (System.nanoTime() - recStart) / 1_000_000L

            println("PpOcrEngineIntegrationTest: warmUp=${warmMs}ms, recognize=${recMs}ms, lines=${recognized.size}")
            for (line in recognized) {
                println(
                    "  [${"%.3f".format(line.score)}] (${line.box.left},${line.box.top},${line.box.right},${line.box.bottom}) ${line.text}",
                )
            }

            var matched = 0
            for (expected in expectedLines) {
                val bestSim = recognized.maxOfOrNull { similarity(expected, it.text) } ?: 0f
                if (bestSim >= 0.90f) {
                    matched += 1
                } else {
                    println("  MISS (bestSim=${"%.3f".format(bestSim)}): $expected")
                }
            }
            val matchRatio = matched.toFloat() / expectedLines.size.toFloat()
            println("Matched $matched / ${expectedLines.size} (${"%.1f".format(matchRatio * 100f)}%)")
            assertTrue(
                matchRatio >= 0.90f,
                "Expected >=90% line similarity match, got $matched/${expectedLines.size}",
            )

            val ocrLines = recognized.map { line ->
                OcrTextLine(
                    text = line.text,
                    leftRatio = (line.box.left / w.toFloat()).coerceIn(0f, 1f),
                    topRatio = (line.box.top / h.toFloat()).coerceIn(0f, 1f),
                    rightRatio = (line.box.right / w.toFloat()).coerceIn(0f, 1f),
                    bottomRatio = (line.box.bottom / h.toFloat()).coerceIn(0f, 1f),
                )
            }

            val leftSample1 = ocrLines.first { similarity("早上好，需求评审几点开始？", it.text) >= 0.85f }
            val leftSample2 = ocrLines.first { similarity("好嘞，辛苦啦，会议室见！", it.text) >= 0.85f }
            val rightSample1 = ocrLines.first { similarity("大约30MB左右，不压缩直接读取。", it.text) >= 0.85f }
            val rightSample2 = ocrLines.first { similarity("一会儿见，10点准时开始。", it.text) >= 0.85f }

            assertEquals(OcrSpeakerSide.LEFT, OcrTranscriptMerger.classifySide(leftSample1))
            assertEquals(OcrSpeakerSide.LEFT, OcrTranscriptMerger.classifySide(leftSample2))
            assertEquals(OcrSpeakerSide.RIGHT, OcrTranscriptMerger.classifySide(rightSample1))
            assertEquals(OcrSpeakerSide.RIGHT, OcrTranscriptMerger.classifySide(rightSample2))

            val merged = OcrTranscriptMerger.merge(listOf(FrameOcrResult(1, ocrLines)))
            assertTrue(merged.formattedText.isNotBlank())
            println("Merged transcript:\n${merged.formattedText}")
        } finally {
            engine.close()
        }
    }

    private fun similarity(a: String, b: String): Float {
        if (a == b) return 1f
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1f
        val dist = levenshtein(a, b)
        return 1f - dist.toFloat() / maxLen.toFloat()
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        var prev = IntArray(n + 1) { it }
        var cur = IntArray(n + 1)
        for (i in 1..m) {
            cur[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[n]
    }
}

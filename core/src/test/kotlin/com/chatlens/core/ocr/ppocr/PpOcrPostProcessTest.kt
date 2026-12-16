package com.chatlens.core.ocr.ppocr

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PpOcrPostProcessTest {

    @Test
    fun `detInputSize scales down 1080x2400 to multiples of 32 without exceeding maxSide`() {
        val (w, h) = PpOcrImageOps.detInputSize(1080, 2400, maxSide = 1280)
        assertEquals(0, w % 32)
        assertEquals(0, h % 32)
        assertTrue(maxOf(w, h) <= 1280)
        assertEquals(576, w)
        assertEquals(1280, h)
    }

    @Test
    fun `detInputSize never upscales small images and clamps minimum to 32`() {
        val (w1, h1) = PpOcrImageOps.detInputSize(100, 200, maxSide = 1280)
        assertEquals(0, w1 % 32)
        assertEquals(0, h1 % 32)
        assertEquals(96, w1)
        assertEquals(192, h1)

        val (w2, h2) = PpOcrImageOps.detInputSize(12, 18, maxSide = 1280)
        assertEquals(32, w2)
        assertEquals(32, h2)
    }

    @Test
    fun `dbPostProcessor extracts sorted unclipped boxes and filters low-score regions`() {
        val mapW = 160
        val mapH = 160
        val srcW = 320
        val srcH = 320
        val prob = FloatArray(mapW * mapH) { 0f }

        fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int, value: Float) {
            for (y in y0..y1) {
                for (x in x0..x1) {
                    prob[y * mapW + x] = value
                }
            }
        }

        // Top row right block (slightly higher y=20, but within 10px line tolerance of left block at y=22)
        fillRect(90, 20, 130, 29, 0.90f)
        // Top row left block
        fillRect(15, 22, 55, 31, 0.90f)
        // Bottom row block
        fillRect(30, 80, 90, 90, 0.88f)
        // Low score block (> detThresh=0.20, < detBoxThresh=0.45) -> should be filtered
        fillRect(30, 120, 90, 130, 0.30f)

        val boxes = DbPostProcessor.extractBoxes(prob, mapW, mapH, srcW, srcH, PpOcrConfig())
        assertEquals(3, boxes.size)

        // Sorted top-to-bottom, left-to-right within 10px top difference
        val topLeft = boxes[0]
        val topRight = boxes[1]
        val bottom = boxes[2]

        assertTrue(topLeft.left < topRight.left)
        assertTrue(bottom.top > topLeft.bottom)

        // Unclip expansion check: mapped raw left of topLeft would be 15 * 2 = 30, unclip pushes left < 30 and right > 112
        assertTrue(topLeft.left < 30)
        assertTrue(topLeft.right > 112)
        assertTrue(topLeft.top < 44)
        assertTrue(topLeft.bottom > 64)
    }

    @Test
    fun `ctcDecoder collapses repeats handles blanks and computes mean score`() {
        val decoder = CtcDecoder(listOf("a", "b", " "))
        val numClasses = 4 // 0=blank, 1='a', 2='b', 3=' '
        // Sequence: [a(0.8), a(0.9), blank(0.99), a(0.6), ' '(0.7), b(0.9)] -> "aa b"
        val steps = 6
        val probs = FloatArray(steps * numClasses)
        fun setStep(t: Int, idx: Int, p: Float) {
            probs[t * numClasses + idx] = p
        }
        setStep(0, 1, 0.8f)
        setStep(1, 1, 0.9f)
        setStep(2, 0, 0.99f)
        setStep(3, 1, 0.6f)
        setStep(4, 3, 0.7f)
        setStep(5, 2, 0.9f)

        val (text, score) = decoder.decode(probs, offset = 0, timeSteps = steps, numClasses = numClasses)
        assertEquals("aa b", text)
        val expectedScore = (0.8f + 0.6f + 0.7f + 0.9f) / 4f
        assertTrue(abs(score - expectedScore) < 1e-5f)

        // All-blank input returns empty string and 0f score
        val allBlank = FloatArray(4 * numClasses)
        for (t in 0 until 4) allBlank[t * numClasses] = 0.95f
        val (blankText, blankScore) = decoder.decode(allBlank, 0, 4, numClasses)
        assertEquals("", blankText)
        assertEquals(0f, blankScore)
    }

    @Test
    fun `resizeAreaToTensor outputs normalized CHW BGR and zeros padding`() {
        val srcW = 8
        val srcH = 8
        val color = (0xFF shl 24) or (100 shl 16) or (150 shl 8) or 200 // R=100, G=150, B=200
        val argb = IntArray(srcW * srcH) { color }

        val detOut = FloatArray(3 * 4 * 4) { -99f }
        PpOcrImageOps.resizeAreaToTensor(
            argb = argb,
            srcW = srcW,
            srcH = srcH,
            crop = null,
            dstW = 4,
            dstH = 4,
            out = detOut,
            outOffset = 0,
            tensorW = 4,
            mode = TensorNormMode.DET,
        )
        val expB = (200f / 255f - 0.485f) / 0.229f
        val expG = (150f / 255f - 0.456f) / 0.224f
        val expR = (100f / 255f - 0.406f) / 0.225f
        assertTrue(abs(detOut[0] - expB) < 1e-4f)
        assertTrue(abs(detOut[16] - expG) < 1e-4f)
        assertTrue(abs(detOut[32] - expR) < 1e-4f)

        val dstW = 4
        val dstH = 2
        val tensorW = 6
        val recOut = FloatArray(3 * dstH * tensorW) { -99f }
        PpOcrImageOps.resizeAreaToTensor(
            argb = argb,
            srcW = srcW,
            srcH = srcH,
            crop = null,
            dstW = dstW,
            dstH = dstH,
            out = recOut,
            outOffset = 0,
            tensorW = tensorW,
            mode = TensorNormMode.REC,
        )
        val expRecB = (200f / 255f - 0.5f) / 0.5f
        val expRecG = (150f / 255f - 0.5f) / 0.5f
        val expRecR = (100f / 255f - 0.5f) / 0.5f
        val plane = dstH * tensorW
        assertTrue(abs(recOut[0] - expRecB) < 1e-4f)
        assertTrue(abs(recOut[plane] - expRecG) < 1e-4f)
        assertTrue(abs(recOut[plane * 2] - expRecR) < 1e-4f)
        // Padding columns [dstW, tensorW) must be 0f across all 3 channels
        for (c in 0 until 3) {
            for (y in 0 until dstH) {
                for (x in dstW until tensorW) {
                    assertEquals(0f, recOut[c * plane + y * tensorW + x])
                }
            }
        }
    }
}

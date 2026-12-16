package com.chatlens.core.ocr.ppocr

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Differentiable Binarization (DB) post-processor for screenshot OCR.
 *
 * Screenshot chat lines are strictly horizontal, so this implementation extracts axis-aligned
 * bounding boxes via iterative 8-connected BFS without rotated polygon fitting or text-angle
 * classification.
 */
object DbPostProcessor {

    private val DX = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
    private val DY = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)

    fun extractBoxes(
        prob: FloatArray,
        mapW: Int,
        mapH: Int,
        srcW: Int,
        srcH: Int,
        cfg: PpOcrConfig = PpOcrConfig(),
    ): List<PpOcrBox> {
        if (mapW <= 0 || mapH <= 0 || srcW <= 0 || srcH <= 0) return emptyList()
        val total = mapW * mapH
        if (prob.size < total) return emptyList()

        val binary = BooleanArray(total)
        for (i in 0 until total) {
            binary[i] = prob[i] > cfg.detThresh
        }

        val visited = BooleanArray(total)
        val queue = IntArray(total)
        val boxes = mutableListOf<PpOcrBox>()
        val scaleX = srcW.toFloat() / mapW.toFloat()
        val scaleY = srcH.toFloat() / mapH.toFloat()

        for (startY in 0 until mapH) {
            val rowOff = startY * mapW
            for (startX in 0 until mapW) {
                val startIdx = rowOff + startX
                if (!binary[startIdx] || visited[startIdx]) continue

                var head = 0
                var tail = 0
                queue[tail++] = startIdx
                visited[startIdx] = true

                var minX = startX
                var maxX = startX
                var minY = startY
                var maxY = startY

                while (head < tail) {
                    val cur = queue[head++]
                    val cx = cur % mapW
                    val cy = cur / mapW

                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    for (k in 0 until 8) {
                        val nx = cx + DX[k]
                        val ny = cy + DY[k]
                        if (nx in 0 until mapW && ny in 0 until mapH) {
                            val nIdx = ny * mapW + nx
                            if (binary[nIdx] && !visited[nIdx]) {
                                visited[nIdx] = true
                                queue[tail++] = nIdx
                            }
                        }
                    }
                }

                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (min(bw, bh) < cfg.detMinBoxSide) continue

                var sumProb = 0f
                for (y in minY..maxY) {
                    val off = y * mapW
                    for (x in minX..maxX) {
                        sumProb += prob[off + x]
                    }
                }
                val meanScore = sumProb / (bw * bh).toFloat()
                if (meanScore < cfg.detBoxThresh) continue

                val d = (bw.toFloat() * bh.toFloat() * cfg.detUnclipRatio) / (2f * (bw + bh).toFloat())
                val uLeft = minX.toFloat() - d
                val uTop = minY.toFloat() - d
                val uRight = (maxX + 1).toFloat() + d
                val uBottom = (maxY + 1).toFloat() + d

                val expandedW = uRight - uLeft
                val expandedH = uBottom - uTop
                if (min(expandedW, expandedH) < cfg.detMinBoxSide + 2) continue

                val srcLeft = (uLeft * scaleX).roundToInt().coerceIn(0, srcW - 1)
                val srcTop = (uTop * scaleY).roundToInt().coerceIn(0, srcH - 1)
                val srcRight = (uRight * scaleX).roundToInt().coerceIn(srcLeft + 1, srcW)
                val srcBottom = (uBottom * scaleY).roundToInt().coerceIn(srcTop + 1, srcH)

                if (srcRight <= srcLeft || srcBottom <= srcTop) continue
                boxes.add(PpOcrBox(left = srcLeft, top = srcTop, right = srcRight, bottom = srcBottom))
                if (boxes.size >= cfg.maxCandidates) break
            }
            if (boxes.size >= cfg.maxCandidates) break
        }

        if (boxes.size <= 1) return boxes

        boxes.sortWith(compareBy<PpOcrBox> { it.top }.thenBy { it.left })
        for (i in 0 until boxes.size - 1) {
            for (j in i downTo 0) {
                if (abs(boxes[j + 1].top - boxes[j].top) < 10 && boxes[j + 1].left < boxes[j].left) {
                    val tmp = boxes[j]
                    boxes[j] = boxes[j + 1]
                    boxes[j + 1] = tmp
                } else {
                    break
                }
            }
        }
        return boxes
    }
}

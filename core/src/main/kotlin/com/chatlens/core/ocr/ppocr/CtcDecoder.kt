package com.chatlens.core.ocr.ppocr

/**
 * Greedy CTC decoder where index 0 is the CTC blank token and indices `1..chars.size`
 * map to `chars[idx - 1]`.
 */
class CtcDecoder(
    private val chars: List<String>,
) {
    fun decode(
        probs: FloatArray,
        offset: Int,
        timeSteps: Int,
        numClasses: Int,
    ): Pair<String, Float> {
        if (timeSteps <= 0 || numClasses <= 1 || probs.size < offset + timeSteps * numClasses) {
            return "" to 0f
        }

        val sb = StringBuilder()
        var prevIdx = -1
        var scoreSum = 0f
        var charCount = 0

        for (t in 0 until timeSteps) {
            val base = offset + t * numClasses
            var bestIdx = 0
            var bestProb = probs[base]
            for (c in 1 until numClasses) {
                val p = probs[base + c]
                if (p > bestProb) {
                    bestProb = p
                    bestIdx = c
                }
            }

            if (bestIdx != 0 && bestIdx != prevIdx) {
                val charIdx = bestIdx - 1
                if (charIdx in chars.indices) {
                    sb.append(chars[charIdx])
                    scoreSum += bestProb
                    charCount += 1
                }
            }
            prevIdx = bestIdx
        }

        val meanScore = if (charCount > 0) scoreSum / charCount.toFloat() else 0f
        return sb.toString() to meanScore
    }
}

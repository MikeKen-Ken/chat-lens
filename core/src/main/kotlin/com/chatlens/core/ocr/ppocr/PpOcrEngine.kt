package com.chatlens.core.ocr.ppocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.max

/**
 * Offline PaddleOCR PP-OCRv6 inference engine backed by ONNX Runtime.
 * Assumes horizontal screenshot lines (no rotated-box or text-orientation stage).
 */
class PpOcrEngine(
    detModel: ByteArray,
    recModel: ByteArray,
    private val dictLines: List<String>,
    private val cfg: PpOcrConfig = PpOcrConfig(),
) : AutoCloseable {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val sessionOptions: OrtSession.SessionOptions
    private val detSession: OrtSession
    private val recSession: OrtSession
    private val detInputName: String
    private val recInputName: String

    private var cachedNumClasses: Int = -1
    private var cachedDecoder: CtcDecoder? = null

    init {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(cfg.intraOpThreads)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        var createdDet: OrtSession? = null
        var createdRec: OrtSession? = null
        try {
            createdDet = env.createSession(detModel, opts)
            createdRec = env.createSession(recModel, opts)
        } catch (t: Throwable) {
            runCatching { createdRec?.close() }
            runCatching { createdDet?.close() }
            runCatching { opts.close() }
            throw t
        }
        sessionOptions = opts
        detSession = createdDet
        recSession = createdRec
        detInputName = detSession.inputNames.first()
        recInputName = recSession.inputNames.first()
    }

    @Synchronized
    fun warmUp() {
        val detData = FloatArray(3 * 64 * 64) { 1f }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(detData), longArrayOf(1L, 3L, 64L, 64L)).use { tensor ->
            detSession.run(mapOf(detInputName to tensor)).use { }
        }
        val recData = FloatArray(3 * cfg.recImageHeight * cfg.recMinWidth)
        OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(recData),
            longArrayOf(1L, 3L, cfg.recImageHeight.toLong(), cfg.recMinWidth.toLong()),
        ).use { tensor ->
            recSession.run(mapOf(recInputName to tensor)).use { }
        }
    }

    @Synchronized
    fun recognize(argb: IntArray, w: Int, h: Int): List<PpOcrLine> {
        if (w <= 0 || h <= 0 || argb.size < w * h) return emptyList()

        val (detW, detH) = PpOcrImageOps.detInputSize(w, h, cfg.detMaxSideLen)
        val detInput = FloatArray(3 * detH * detW)
        PpOcrImageOps.resizeAreaToTensor(
            argb = argb,
            srcW = w,
            srcH = h,
            crop = null,
            dstW = detW,
            dstH = detH,
            out = detInput,
            outOffset = 0,
            tensorW = detW,
            mode = TensorNormMode.DET,
        )

        val probMap: FloatArray
        val mapH: Int
        val mapW: Int
        OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(detInput),
            longArrayOf(1L, 3L, detH.toLong(), detW.toLong()),
        ).use { detTensor ->
            detSession.run(mapOf(detInputName to detTensor)).use { result ->
                val outTensor = result.get(0) as OnnxTensor
                val shape = outTensor.info.shape
                check(shape.size == 4 && shape[0] == 1L && shape[1] == 1L) {
                    "Unexpected det output shape: ${shape.contentToString()}"
                }
                mapH = shape[2].toInt()
                mapW = shape[3].toInt()
                val buf = outTensor.floatBuffer
                probMap = FloatArray(buf.remaining())
                buf.get(probMap)
            }
        }

        val boxes = DbPostProcessor.extractBoxes(probMap, mapW, mapH, w, h, cfg)
        if (boxes.isEmpty()) return emptyList()

        data class IndexedBox(val origIdx: Int, val box: PpOcrBox, val ratio: Float)

        val indexed = boxes.mapIndexedNotNull { idx, box ->
            val bw = box.width
            val bh = box.height
            if (bw <= 0 || bh <= 0) null
            else IndexedBox(idx, box, bw.toFloat() / bh.toFloat())
        }.sortedBy { it.ratio }

        if (indexed.isEmpty()) return emptyList()

        val minRatio = cfg.recMinWidth.toFloat() / cfg.recImageHeight.toFloat()
        val recResults = mutableListOf<Pair<Int, PpOcrLine>>()

        for (batch in indexed.chunked(cfg.recBatchSize)) {
            val batchN = batch.size
            val maxRatio = max(minRatio, batch.maxOf { it.ratio })
            val batchW = ceil(cfg.recImageHeight * maxRatio)
                .toInt()
                .coerceIn(cfg.recMinWidth, cfg.recMaxWidth)
            val stridePerSample = 3 * cfg.recImageHeight * batchW
            val recInput = FloatArray(batchN * stridePerSample)

            for ((bi, item) in batch.withIndex()) {
                val contentW = ceil(cfg.recImageHeight * item.ratio)
                    .toInt()
                    .coerceIn(1, batchW)
                PpOcrImageOps.resizeAreaToTensor(
                    argb = argb,
                    srcW = w,
                    srcH = h,
                    crop = item.box,
                    dstW = contentW,
                    dstH = cfg.recImageHeight,
                    out = recInput,
                    outOffset = bi * stridePerSample,
                    tensorW = batchW,
                    mode = TensorNormMode.REC,
                )
            }

            val recOut: FloatArray
            val timeSteps: Int
            val numClasses: Int
            OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(recInput),
                longArrayOf(batchN.toLong(), 3L, cfg.recImageHeight.toLong(), batchW.toLong()),
            ).use { recTensor ->
                recSession.run(mapOf(recInputName to recTensor)).use { result ->
                    val outTensor = result.get(0) as OnnxTensor
                    val shape = outTensor.info.shape
                    check(shape.size == 3 && shape[0].toInt() == batchN) {
                        "Unexpected rec output shape: ${shape.contentToString()} for batchN=$batchN"
                    }
                    timeSteps = shape[1].toInt()
                    numClasses = shape[2].toInt()
                    val buf = outTensor.floatBuffer
                    recOut = FloatArray(buf.remaining())
                    buf.get(recOut)
                }
            }

            val decoder = resolveDecoder(numClasses)
            val sampleStride = timeSteps * numClasses
            for ((bi, item) in batch.withIndex()) {
                val (rawText, score) = decoder.decode(
                    probs = recOut,
                    offset = bi * sampleStride,
                    timeSteps = timeSteps,
                    numClasses = numClasses,
                )
                val trimmed = rawText.trim()
                if (trimmed.isNotEmpty() && score >= cfg.recMinScore) {
                    recResults.add(item.origIdx to PpOcrLine(text = trimmed, score = score, box = item.box))
                }
            }
        }

        recResults.sortBy { it.first }
        return recResults.map { it.second }
    }

    private fun resolveDecoder(numClasses: Int): CtcDecoder {
        val existing = cachedDecoder
        if (existing != null && cachedNumClasses == numClasses) return existing

        val chars = when (numClasses) {
            dictLines.size + 2 -> dictLines + " "
            dictLines.size + 1 -> dictLines
            else -> throw IllegalStateException(
                "dict/model class mismatch: C=$numClasses, dict=${dictLines.size}",
            )
        }
        return CtcDecoder(chars).also {
            cachedNumClasses = numClasses
            cachedDecoder = it
        }
    }

    @Synchronized
    override fun close() {
        runCatching { recSession.close() }
        runCatching { detSession.close() }
        runCatching { sessionOptions.close() }
    }
}

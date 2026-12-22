package com.chatlens.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.chatlens.core.ai.CapturedFrame
import com.chatlens.core.ai.ImageDetailMode
import com.chatlens.core.capture.LongScreenshotSlicer
import com.chatlens.core.capture.SliceRect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class ImportedImagesResult(
    val frames: List<CapturedFrame>,
    val sourceImageCount: Int,
    val longScreenshotCount: Int,
    val droppedTopSlicesCount: Int,
    val skippedCount: Int,
)

/**
 * Safely imports shared or picked chat screenshots (including ultra-tall scrolling screenshots)
 * from `content://` URIs using [LongScreenshotSlicer] and low-memory [BitmapRegionDecoder] decoding.
 */
object SharedImageImporter {
    const val MAX_IMPORT_URIS = 20
    private const val MAX_RAW_WIDTH = 10_000
    private const val MAX_RAW_HEIGHT = 65_536
    private const val MAX_FALLBACK_PIXELS = 16_000_000.0

    suspend fun importImageUris(
        context: Context,
        uris: List<Uri>,
        maxFrames: Int,
        imageDetailMode: ImageDetailMode,
        cropSensitiveBars: Boolean,
    ): ImportedImagesResult = withContext(Dispatchers.IO) {
        val resolver = context.applicationContext.contentResolver
        val candidates = uris
            .filter { it.scheme.equals("content", ignoreCase = true) }
            .take(MAX_IMPORT_URIS)
        var skippedCount = uris.size - candidates.size
        val probed = mutableListOf<ProbedImage>()

        for (uri in candidates) {
            val info = probeImage(resolver, uri)
            if (info == null) {
                skippedCount += 1
            } else {
                probed.add(info)
            }
        }

        if (probed.isEmpty()) {
            return@withContext ImportedImagesResult(
                frames = emptyList(),
                sourceImageCount = 0,
                longScreenshotCount = 0,
                droppedTopSlicesCount = 0,
                skippedCount = skippedCount,
            )
        }

        val plan = LongScreenshotSlicer.planMultiImageAllocation(
            imageSizes = probed.map { it.logicalWidth to it.logicalHeight },
            maxFrames = maxFrames.coerceIn(1, 20),
            cropSensitiveBars = cropSensitiveBars,
        )

        val grouped = plan.items.withIndex().groupBy { it.value.imageIndex }
        val outputByOrder = mutableMapOf<Int, CapturedFrame>()

        for ((imageIndex, indexedSlices) in grouped) {
            val info = probed[imageIndex]
            val slices = indexedSlices.map { it.value.rect }
            val decodedBitmaps = if (info.needsRotation) {
                decodeWithFallbackAndCrop(resolver, info, slices, imageDetailMode)
            } else {
                decodeWithRegionDecoderOrFallback(resolver, info, slices, imageDetailMode)
            }
            for ((slotIdx, bmp) in decodedBitmaps.withIndex()) {
                val targetOrder = indexedSlices[slotIdx].index
                if (bmp == null) continue
                try {
                    val (b64, size) = bmp.encodeForVisionModel(
                        maxLongEdge = imageDetailMode.maxLongEdge,
                        jpegQuality = imageDetailMode.jpegQuality,
                        cropSensitiveBars = false,
                    )
                    outputByOrder[targetOrder] = CapturedFrame(
                        index = targetOrder + 1,
                        timestampMs = SystemClock.elapsedRealtime(),
                        jpegBase64 = b64,
                        width = size.first,
                        height = size.second,
                    )
                } finally {
                    if (!bmp.isRecycled) {
                        bmp.recycle()
                    }
                }
            }
        }

        val finalFrames = outputByOrder.entries
            .sortedBy { it.key }
            .mapIndexed { idx, entry -> entry.value.copy(index = idx + 1) }

        ImportedImagesResult(
            frames = finalFrames,
            sourceImageCount = probed.size,
            longScreenshotCount = plan.longScreenshotCount,
            droppedTopSlicesCount = plan.droppedTopSlicesCount,
            skippedCount = skippedCount,
        )
    }

    private data class ProbedImage(
        val uri: Uri,
        val rawWidth: Int,
        val rawHeight: Int,
        val orientation: Int,
    ) {
        val swapsDimensions: Boolean
            get() = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                orientation == ExifInterface.ORIENTATION_TRANSVERSE

        val needsRotation: Boolean
            get() = orientation != ExifInterface.ORIENTATION_NORMAL &&
                orientation != ExifInterface.ORIENTATION_UNDEFINED

        val logicalWidth: Int
            get() = if (swapsDimensions) rawHeight else rawWidth

        val logicalHeight: Int
            get() = if (swapsDimensions) rawWidth else rawHeight
    }

    private fun probeImage(
        resolver: android.content.ContentResolver,
        uri: Uri,
    ): ProbedImage? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val decodedBounds = runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
                true
            } ?: false
        }.getOrDefault(false)
        if (!decodedBounds) return null

        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW !in 1..MAX_RAW_WIDTH || rawH !in 1..MAX_RAW_HEIGHT) return null

        val orientation = runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        return ProbedImage(
            uri = uri,
            rawWidth = rawW,
            rawHeight = rawH,
            orientation = orientation,
        )
    }

    private fun decodeWithRegionDecoderOrFallback(
        resolver: android.content.ContentResolver,
        info: ProbedImage,
        slices: List<SliceRect>,
        imageDetailMode: ImageDetailMode,
    ): List<Bitmap?> {
        var decoder: BitmapRegionDecoder? = null
        val regionResults = runCatching {
            resolver.openInputStream(info.uri)?.use { stream ->
                decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    BitmapRegionDecoder.newInstance(stream)
                } else {
                    @Suppress("DEPRECATION")
                    BitmapRegionDecoder.newInstance(stream, false)
                }
                val activeDecoder = decoder ?: return@runCatching null
                slices.map { slice ->
                    val top = slice.topPx.coerceIn(0, info.rawHeight - 1)
                    val bottom = slice.bottomPx.coerceIn(top + 1, info.rawHeight)
                    val regionRect = Rect(0, top, info.rawWidth, bottom)
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = computeRegionSampleSize(
                            regionW = info.rawWidth,
                            regionH = bottom - top,
                            targetMaxLongEdge = imageDetailMode.maxLongEdge,
                        )
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    runCatching { activeDecoder.decodeRegion(regionRect, opts) }.getOrNull()
                }
            }
        }.getOrNull()
            .also {
                runCatching { decoder?.recycle() }
            }

        if (regionResults != null && regionResults.any { it != null }) {
            return regionResults
        }
        return decodeWithFallbackAndCrop(resolver, info, slices, imageDetailMode)
    }

    private fun decodeWithFallbackAndCrop(
        resolver: android.content.ContentResolver,
        info: ProbedImage,
        slices: List<SliceRect>,
        imageDetailMode: ImageDetailMode,
    ): List<Bitmap?> {
        val sampleSize = computeFallbackSampleSize(info.rawWidth, info.rawHeight)
        val rawFull = runCatching {
            resolver.openInputStream(info.uri)?.use { stream ->
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }.getOrNull() ?: return List(slices.size) { null }

        val orientedFull = applyExifOrientation(rawFull, info.orientation)
        if (orientedFull !== rawFull && !rawFull.isRecycled) {
            rawFull.recycle()
        }

        return try {
            val scaleY = orientedFull.height.toFloat() / info.logicalHeight.toFloat()
            slices.map { slice ->
                val top = (slice.topPx * scaleY).roundToInt().coerceIn(0, orientedFull.height - 1)
                val bottom = (slice.bottomPx * scaleY).roundToInt().coerceIn(top + 1, orientedFull.height)
                val h = (bottom - top).coerceAtLeast(1)
                runCatching {
                    val region = Bitmap.createBitmap(orientedFull, 0, top, orientedFull.width, h)
                    if (region === orientedFull) {
                        orientedFull.copy(Bitmap.Config.ARGB_8888, false)
                    } else {
                        region
                    }
                }.getOrNull()
            }
        } finally {
            if (!orientedFull.isRecycled) {
                orientedFull.recycle()
            }
        }
    }

    private fun applyExifOrientation(source: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return source
        }
        return runCatching {
            Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        }.getOrDefault(source)
    }

    private fun computeRegionSampleSize(regionW: Int, regionH: Int, targetMaxLongEdge: Int): Int {
        val longest = max(regionW, regionH)
        var sample = 1
        while (longest / (sample * 2) >= targetMaxLongEdge) {
            sample *= 2
        }
        return sample
    }

    private fun computeFallbackSampleSize(rawW: Int, rawH: Int): Int {
        val pixels = rawW.toDouble() * rawH.toDouble()
        if (pixels <= MAX_FALLBACK_PIXELS) return 1
        val minFactor = ceil(sqrt(pixels / MAX_FALLBACK_PIXELS)).toInt().coerceAtLeast(1)
        var sample = 1
        while (sample < minFactor) {
            sample *= 2
        }
        return sample
    }
}

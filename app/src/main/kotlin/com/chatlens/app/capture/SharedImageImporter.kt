package com.chatlens.app.capture

import android.content.ContentResolver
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
import android.provider.MediaStore
import com.chatlens.core.ai.CapturedFrame
import com.chatlens.core.ai.ImageDetailMode
import com.chatlens.core.capture.LongScreenshotSlicer
import com.chatlens.core.capture.SliceRect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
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
    val failedSlicesCount: Int = 0,
    val wasAutoSortedByTime: Boolean = false,
)

/**
 * Safely imports shared or picked chat screenshots (including ultra-tall scrolling screenshots)
 * from external `content://` URIs using strict authority validation, bounded streams,
 * chronological ordering, [LongScreenshotSlicer], and streaming single-slice decoding
 * to keep peak memory low.
 */
object SharedImageImporter {
    const val MAX_IMPORT_URIS = 20
    private const val MAX_RAW_WIDTH = 10_000
    private const val MAX_RAW_HEIGHT = 65_536
    private const val MAX_IMAGE_STREAM_BYTES = 35L * 1024L * 1024L
    private const val MAX_FALLBACK_PIXELS = 20_000_000.0

    /**
     * Only permits external `content://` URIs and blocks any authority belonging to this app's own
     * package (including `userInfo@` authority spoofing forms).
     */
    fun isSafeExternalContentUri(context: Context, uri: Uri): Boolean {
        if (!uri.scheme.equals("content", ignoreCase = true)) return false
        val rawAuthority = uri.authority?.trim().orEmpty()
        if (rawAuthority.isEmpty()) return false
        val hostAuthority = rawAuthority.substringAfterLast('@').trim()
        if (hostAuthority.isEmpty()) return false
        val authorityWithoutPort = hostAuthority.substringBefore(':').lowercase()
        val ownPkg = context.packageName.lowercase()
        if (authorityWithoutPort == ownPkg || authorityWithoutPort.startsWith("$ownPkg.")) {
            return false
        }
        return true
    }

    suspend fun importImageUris(
        context: Context,
        uris: List<Uri>,
        maxFrames: Int,
        imageDetailMode: ImageDetailMode,
        cropSensitiveBars: Boolean,
    ): ImportedImagesResult = withContext(Dispatchers.IO) {
        val resolver = context.applicationContext.contentResolver
        val candidates = uris
            .filter { isSafeExternalContentUri(context, it) }
            .take(MAX_IMPORT_URIS)
        var skippedCount = uris.size - candidates.size
        val probedRaw = mutableListOf<ProbedImage>()

        for ((origIdx, uri) in candidates.withIndex()) {
            currentCoroutineContext().ensureActive()
            val info = probeImage(resolver, uri, origIdx)
            if (info == null) {
                skippedCount += 1
            } else {
                probedRaw.add(info)
            }
        }

        if (probedRaw.isEmpty()) {
            return@withContext ImportedImagesResult(
                frames = emptyList(),
                sourceImageCount = 0,
                longScreenshotCount = 0,
                droppedTopSlicesCount = 0,
                skippedCount = skippedCount,
            )
        }

        val (probed, wasAutoSorted) = sortChronologicallyIfPossible(probedRaw)

        val plan = LongScreenshotSlicer.planMultiImageAllocation(
            imageSizes = probed.map { it.logicalWidth to it.logicalHeight },
            maxFrames = maxFrames.coerceIn(1, 20),
            cropSensitiveBars = cropSensitiveBars,
        )

        val grouped = plan.items.withIndex().groupBy { it.value.imageIndex }
        val outputByOrder = mutableMapOf<Int, CapturedFrame>()
        var failedSlicesCount = 0

        for ((imageIndex, indexedSlices) in grouped) {
            currentCoroutineContext().ensureActive()
            val info = probed[imageIndex]
            val slices = indexedSlices.map { it.value.rect }
            val missingIndices = mutableListOf<Int>()

            if (!info.needsRotation) {
                streamDecodeWithRegionDecoder(
                    resolver = resolver,
                    info = info,
                    slices = slices,
                    imageDetailMode = imageDetailMode,
                    onSliceBitmap = { slotIdx, bmp ->
                        val targetOrder = indexedSlices[slotIdx].index
                        val frame = encodeAndRecycle(bmp, targetOrder + 1, imageDetailMode)
                        if (frame != null) {
                            outputByOrder[targetOrder] = frame
                        } else {
                            missingIndices.add(slotIdx)
                        }
                    },
                    onSliceMissing = { slotIdx ->
                        missingIndices.add(slotIdx)
                    },
                )
            } else {
                missingIndices.addAll(slices.indices)
            }

            if (missingIndices.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val missingSlices = missingIndices.map { slices[it] }
                val recovered = BooleanArray(missingIndices.size)
                streamDecodeWithFallback(
                    resolver = resolver,
                    info = info,
                    slices = missingSlices,
                    imageDetailMode = imageDetailMode,
                    onSliceDecoded = { missingPos, bmp ->
                        val slotIdx = missingIndices[missingPos]
                        val targetOrder = indexedSlices[slotIdx].index
                        val frame = encodeAndRecycle(bmp, targetOrder + 1, imageDetailMode)
                        if (frame != null) {
                            outputByOrder[targetOrder] = frame
                            recovered[missingPos] = true
                        }
                    },
                )
                for (ok in recovered) {
                    if (!ok) failedSlicesCount += 1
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
            failedSlicesCount = failedSlicesCount,
            wasAutoSortedByTime = wasAutoSorted,
        )
    }

    private fun sortChronologicallyIfPossible(probed: List<ProbedImage>): Pair<List<ProbedImage>, Boolean> {
        if (probed.size <= 1) return probed to false
        val validTimestamps = probed.mapNotNull { it.timestampMs.takeIf { ts -> ts > 0L } }
        if (validTimestamps.size < 2 || validTimestamps.toSet().size < 2) {
            return probed to false
        }
        val sorted = probed.sortedWith(
            compareBy<ProbedImage> { if (it.timestampMs > 0L) 0 else 1 }
                .thenBy { it.timestampMs }
                .thenBy { it.originalIndex },
        )
        val orderChanged = sorted.map { it.originalIndex } != probed.map { it.originalIndex }
        return sorted to orderChanged
    }

    private data class ProbedImage(
        val uri: Uri,
        val originalIndex: Int,
        val rawWidth: Int,
        val rawHeight: Int,
        val orientation: Int,
        val timestampMs: Long,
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

    private class BoundedInputStream(
        delegate: InputStream,
        private val maxBytes: Long,
    ) : FilterInputStream(delegate) {
        private var bytesRead = 0L

        override fun read(): Int {
            if (bytesRead >= maxBytes) throw IOException("Image stream exceeds maximum allowed size")
            val b = super.read()
            if (b != -1) bytesRead += 1L
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val remaining = maxBytes - bytesRead
            if (remaining <= 0L) throw IOException("Image stream exceeds maximum allowed size")
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = super.read(b, off, toRead)
            if (n > 0) bytesRead += n.toLong()
            return n
        }
    }

    private fun openBoundedStream(resolver: ContentResolver, uri: Uri): InputStream? {
        val declaredLen = runCatching {
            resolver.openAssetFileDescriptor(uri, "r")?.use { afd -> afd.length } ?: -1L
        }.getOrDefault(-1L)
        if (declaredLen > MAX_IMAGE_STREAM_BYTES) {
            return null
        }
        val raw = runCatching { resolver.openInputStream(uri) }.getOrNull() ?: return null
        return BoundedInputStream(raw, MAX_IMAGE_STREAM_BYTES)
    }

    private fun probeImage(
        resolver: ContentResolver,
        uri: Uri,
        originalIndex: Int,
    ): ProbedImage? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val decodedBounds = runCatching {
            openBoundedStream(resolver, uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
                true
            } ?: false
        }.getOrDefault(false)
        if (!decodedBounds) return null

        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW !in 1..MAX_RAW_WIDTH || rawH !in 1..MAX_RAW_HEIGHT) return null

        val orientation = runCatching {
            openBoundedStream(resolver, uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val timestampMs = queryMediaTimestampMs(resolver, uri)

        return ProbedImage(
            uri = uri,
            originalIndex = originalIndex,
            rawWidth = rawW,
            rawHeight = rawH,
            orientation = orientation,
            timestampMs = timestampMs,
        )
    }

    private fun queryMediaTimestampMs(resolver: ContentResolver, uri: Uri): Long {
        val projection = arrayOf(
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        return runCatching {
            resolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use 0L
                val takenIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
                val addedIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)

                val taken = if (takenIdx >= 0 && !cursor.isNull(takenIdx)) cursor.getLong(takenIdx) else 0L
                if (taken > 0L) return@use taken
                val addedSec = if (addedIdx >= 0 && !cursor.isNull(addedIdx)) cursor.getLong(addedIdx) else 0L
                if (addedSec > 0L) return@use addedSec * 1000L
                val modSec = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                if (modSec > 0L) modSec * 1000L else 0L
            } ?: 0L
        }.getOrDefault(0L)
    }

    private fun encodeAndRecycle(
        bitmap: Bitmap,
        index: Int,
        imageDetailMode: ImageDetailMode,
    ): CapturedFrame? = try {
        val (b64, size) = bitmap.encodeForVisionModel(
            maxLongEdge = imageDetailMode.maxLongEdge,
            jpegQuality = imageDetailMode.jpegQuality,
            cropSensitiveBars = false,
        )
        CapturedFrame(
            index = index,
            timestampMs = SystemClock.elapsedRealtime(),
            jpegBase64 = b64,
            width = size.first,
            height = size.second,
        )
    } catch (_: Throwable) {
        null
    } finally {
        if (!bitmap.isRecycled) {
            bitmap.recycle()
        }
    }

    private suspend fun streamDecodeWithRegionDecoder(
        resolver: ContentResolver,
        info: ProbedImage,
        slices: List<SliceRect>,
        imageDetailMode: ImageDetailMode,
        onSliceBitmap: (slotIdx: Int, bitmap: Bitmap) -> Unit,
        onSliceMissing: (slotIdx: Int) -> Unit,
    ) {
        var decoder: BitmapRegionDecoder? = null
        val decoderOpened = runCatching {
            openBoundedStream(resolver, info.uri)?.use { stream ->
                decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    BitmapRegionDecoder.newInstance(stream)
                } else {
                    @Suppress("DEPRECATION")
                    BitmapRegionDecoder.newInstance(stream, false)
                }
                val activeDecoder = decoder ?: return@use false
                for ((slotIdx, slice) in slices.withIndex()) {
                    currentCoroutineContext().ensureActive()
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
                    val bmp = runCatching { activeDecoder.decodeRegion(regionRect, opts) }.getOrNull()
                    if (bmp != null) {
                        onSliceBitmap(slotIdx, bmp)
                    } else {
                        onSliceMissing(slotIdx)
                    }
                }
                true
            } ?: false
        }.getOrDefault(false)
        runCatching { decoder?.recycle() }

        if (!decoderOpened) {
            for (slotIdx in slices.indices) {
                onSliceMissing(slotIdx)
            }
        }
    }

    private suspend fun streamDecodeWithFallback(
        resolver: ContentResolver,
        info: ProbedImage,
        slices: List<SliceRect>,
        imageDetailMode: ImageDetailMode,
        onSliceDecoded: (missingPos: Int, bitmap: Bitmap) -> Unit,
    ) {
        val sampleSize = computeFallbackSampleSize(info.rawWidth, info.rawHeight)
        val rawFull = runCatching {
            openBoundedStream(resolver, info.uri)?.use { stream ->
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }.getOrNull() ?: return

        val orientedFull = applyExifOrientationOrNull(rawFull, info.orientation)
        if (orientedFull == null) {
            if (!rawFull.isRecycled) rawFull.recycle()
            return
        }
        if (orientedFull !== rawFull && !rawFull.isRecycled) {
            rawFull.recycle()
        }

        try {
            val scaleY = orientedFull.height.toFloat() / info.logicalHeight.toFloat()
            for ((missingPos, slice) in slices.withIndex()) {
                currentCoroutineContext().ensureActive()
                val top = (slice.topPx * scaleY).roundToInt().coerceIn(0, orientedFull.height - 1)
                val bottom = (slice.bottomPx * scaleY).roundToInt().coerceIn(top + 1, orientedFull.height)
                val h = (bottom - top).coerceAtLeast(1)
                val region = runCatching {
                    val created = Bitmap.createBitmap(orientedFull, 0, top, orientedFull.width, h)
                    if (created === orientedFull) {
                        orientedFull.copy(Bitmap.Config.ARGB_8888, false)
                    } else {
                        created
                    }
                }.getOrNull()
                if (region != null) {
                    onSliceDecoded(missingPos, region)
                }
            }
        } finally {
            if (!orientedFull.isRecycled) {
                orientedFull.recycle()
            }
        }
    }

    private fun applyExifOrientationOrNull(source: Bitmap, orientation: Int): Bitmap? {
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
        }.getOrNull()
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

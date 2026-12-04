package com.example.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.Size
import coil.ImageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Scale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Disk-backed thumbnail cache for favorites whose source is a SAF `content://` URI.
 *
 * Coil's disk cache only covers network requests, so every `content://` load (including
 * cloud-backed Google Drive/OneDrive documents) re-opens and re-decodes the full image.
 * Grid cards would therefore re-download large originals on every scroll.
 *
 * Thumbnails are pre-cropped to the grid card's aspect ratio and horizontal offset, so
 * the cached file is exactly the portrait crop the card needs. This keeps landscape
 * originals sharp (instead of being squeezed into a portrait card at display time) and
 * lets each card show the same alignment as the Now Playing preview.
 */
class ThumbnailCache(
    private val context: Context,
    private val imageLoader: ImageLoader,
    private val maxWidthPx: Int = 640,
    private val maxHeightPx: Int = 1280,
    private val decodeLongEdgePx: Int = 1600,
    private val minProviderCropWidthPx: Int = 384,
    private val maxCacheBytes: Long = 96L * 1024L * 1024L
) {
    private val directory = File(context.cacheDir, DIR_NAME).apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<File?>>()
    private val generationLimiter = Semaphore(MAX_PARALLEL_GENERATIONS)
    private val writeCounter = AtomicInteger()

    /** Returns the cached thumbnail if it is already on disk. Never blocks on generation. */
    fun cachedFile(
        id: String,
        source: String,
        aspectRatio: Float,
        horizontalOffset: Float
    ): File? = fileFor(id, source, aspectRatio, horizontalOffset)
        ?.takeIf { it.isFile && it.length() > 0L }

    /**
     * Returns a cached portrait thumbnail for [source], generating and persisting it on
     * first use. [aspectRatio] is width / height of the card, and [horizontalOffset]
     * (0 = left, 1 = right) selects the visible crop window.
     *
     * Concurrent calls for the same inputs share a single generation job.
     */
    suspend fun get(
        id: String,
        source: String,
        aspectRatio: Float,
        horizontalOffset: Float
    ): File? {
        if (id.isBlank() || source.isBlank()) return null
        cachedFile(id, source, aspectRatio, horizontalOffset)?.let { return it }

        val cacheKey = cacheKey(id, source, aspectRatio, horizontalOffset)
        val deferred = inFlight.computeIfAbsent(cacheKey) { key ->
            scope.async {
                try {
                    cachedFile(id, source, aspectRatio, horizontalOffset)
                        ?: generate(source, key, aspectRatio, horizontalOffset)
                } finally {
                    inFlight.remove(key)
                }
            }
        }

        return try {
            deferred.await()
        } catch (e: CancellationException) {
            // The generation job lives in [scope], so cancelling this caller
            // does not cancel work that other cards may be waiting on.
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Thumbnail generation failed for $source", e)
            null
        }
    }

    private suspend fun generate(
        source: String,
        cacheKey: String,
        aspectRatio: Float,
        horizontalOffset: Float
    ): File? {
        val target = File(directory, "$cacheKey.webp")
        if (target.isFile && target.length() > 0L) return target

        generationLimiter.withPermit {
            if (target.isFile && target.length() > 0L) return target

            val aspect = normalizeAspect(aspectRatio)
            val offset = horizontalOffset.coerceIn(0f, 1f)
            val (outWidth, outHeight) = outputSize(aspect)

            val loaded = loadProviderThumbnail(source, aspect) ?: decodeWithCoil(source)
            ?: return null
            val bitmap = prepareBitmap(loaded, aspect, offset, outWidth, outHeight)

            return try {
                val temp = File(directory, "$cacheKey.tmp")
                FileOutputStream(temp).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.WEBP, WEBP_QUALITY, out)
                }
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
                maybeTrim()
                target.takeIf { it.isFile && it.length() > 0L }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write thumbnail for $source", e)
                null
            }
        }
    }

    /**
     * Asks the document provider for a thumbnail. For cloud providers this can avoid
     * downloading the full-resolution document entirely, but only if the provider
     * returned enough pixels for the cropped portrait card.
     */
    private fun loadProviderThumbnail(source: String, targetAspect: Float): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        if (!source.startsWith("content://")) return null
        return try {
            val bitmap = context.contentResolver.loadThumbnail(
                Uri.parse(source),
                Size(decodeLongEdgePx, decodeLongEdgePx),
                null
            )
            if (croppedWidth(bitmap, targetAspect) >= minProviderCropWidthPx) bitmap else null
        } catch (e: Exception) {
            // Not all providers implement thumbnails; fall back to decoding the source.
            null
        }
    }

    private suspend fun decodeWithCoil(source: String): Bitmap? {
        return try {
            val request = ImageRequest.Builder(context)
                .data(source)
                .size(decodeLongEdgePx, decodeLongEdgePx)
                .scale(Scale.FIT)
                .allowHardware(false)
                // This is a one-off decode used only to fill the file cache; keep it
                // out of Coil's memory cache so grid cards don't inherit a stale entry.
                .memoryCachePolicy(CachePolicy.DISABLED)
                .diskCachePolicy(CachePolicy.DISABLED)
                .build()
            val drawable = (imageLoader.execute(request) as? SuccessResult)?.drawable
            (drawable as? BitmapDrawable)?.bitmap
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decode thumbnail source for $source", e)
            null
        }
    }

    private fun prepareBitmap(
        bitmap: Bitmap,
        targetAspect: Float,
        horizontalOffset: Float,
        outWidth: Int,
        outHeight: Int
    ): Bitmap {
        // Document providers may return hardware bitmaps, which cannot be
        // compressed to WebP. Copy those to software memory first.
        val software = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            bitmap.config == Bitmap.Config.HARDWARE
        ) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap
        } else {
            bitmap
        }
        val cropped = cropToAspect(software, targetAspect, horizontalOffset)
        if (cropped.width == outWidth && cropped.height == outHeight) return cropped
        return Bitmap.createScaledBitmap(cropped, outWidth, outHeight, true)
    }

    private fun cropToAspect(
        bitmap: Bitmap,
        targetAspect: Float,
        horizontalOffset: Float
    ): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return bitmap

        val sourceAspect = width.toFloat() / height.toFloat()
        val cropWidth: Int
        val cropHeight: Int
        if (sourceAspect > targetAspect) {
            // Wider than the card: keep full height and crop horizontally.
            cropHeight = height
            cropWidth = (height * targetAspect).roundToInt().coerceIn(1, width)
        } else {
            // Taller/narrower than the card: keep full width and center vertically.
            cropWidth = width
            cropHeight = (width / targetAspect).roundToInt().coerceIn(1, height)
        }

        if (cropWidth == width && cropHeight == height) return bitmap

        val left = ((width - cropWidth) * horizontalOffset.coerceIn(0f, 1f))
            .roundToInt()
            .coerceIn(0, width - cropWidth)
        val top = ((height - cropHeight) / 2f)
            .roundToInt()
            .coerceIn(0, height - cropHeight)
        return Bitmap.createBitmap(bitmap, left, top, cropWidth, cropHeight)
    }

    /** Width of the crop window that [bitmap] would supply for [targetAspect]. */
    private fun croppedWidth(bitmap: Bitmap, targetAspect: Float): Int {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return 0
        return if (width.toFloat() / height.toFloat() > targetAspect) {
            (height * targetAspect).roundToInt().coerceIn(1, width)
        } else {
            width
        }
    }

    private fun outputSize(aspect: Float): Pair<Int, Int> {
        var width = maxWidthPx
        var height = (width / aspect).roundToInt().coerceAtLeast(1)
        if (height > maxHeightPx) {
            height = maxHeightPx
            width = (height * aspect).roundToInt().coerceAtLeast(1)
        }
        return width.coerceIn(1, maxWidthPx) to height.coerceIn(1, maxHeightPx)
    }

    private fun normalizeAspect(aspectRatio: Float): Float =
        if (aspectRatio.isFinite() && aspectRatio > 0f) {
            aspectRatio.coerceIn(0.15f, 5f)
        } else {
            DEFAULT_ASPECT
        }

    private fun fileFor(
        id: String,
        source: String,
        aspectRatio: Float,
        horizontalOffset: Float
    ): File? {
        if (id.isBlank() || source.isBlank()) return null
        return File(directory, "${cacheKey(id, source, aspectRatio, horizontalOffset)}.webp")
    }

    private fun cacheKey(
        id: String,
        source: String,
        aspectRatio: Float,
        horizontalOffset: Float
    ): String {
        val aspectKey = (normalizeAspect(aspectRatio) * 10_000f).roundToInt()
        val offsetKey = (horizontalOffset.coerceIn(0f, 1f) * 1_000f).roundToInt()
        val digest = MessageDigest.getInstance("SHA-1")
            .digest("$id\n$source\n$aspectKey\n$offsetKey".toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            hex.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return hex.toString()
    }

    private fun maybeTrim() {
        if (writeCounter.incrementAndGet() % TRIM_CHECK_INTERVAL != 0) return
        val files = directory.listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxCacheBytes) return
        files.sortedBy { it.lastModified() }.forEach { file ->
            if (total <= maxCacheBytes) return
            val length = file.length()
            if (file.delete()) total -= length
        }
    }

    private companion object {
        const val TAG = "ThumbnailCache"
        const val DIR_NAME = "favorite_thumbs"
        const val WEBP_QUALITY = 85
        const val MAX_PARALLEL_GENERATIONS = 3
        const val TRIM_CHECK_INTERVAL = 32
        const val DEFAULT_ASPECT = 9f / 20f
        val HEX = "0123456789abcdef".toCharArray()
    }
}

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
 * This cache asks the document provider for a thumbnail when it can
 * ([android.content.ContentResolver.loadThumbnail]), otherwise decodes a small
 * version through Coil once, and stores the result as a WebP file. Subsequent card
 * loads read the tiny local file instead of touching the provider.
 */
class ThumbnailCache(
    private val context: Context,
    private val imageLoader: ImageLoader,
    private val maxWidthPx: Int = 640,
    private val maxHeightPx: Int = 1280,
    private val maxCacheBytes: Long = 96L * 1024L * 1024L
) {
    private val directory = File(context.cacheDir, DIR_NAME).apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<File?>>()
    private val generationLimiter = Semaphore(MAX_PARALLEL_GENERATIONS)
    private val writeCounter = AtomicInteger()

    /** Returns the cached thumbnail if it is already on disk. Never blocks on generation. */
    fun cachedFile(id: String, source: String): File? =
        fileFor(id, source)?.takeIf { it.isFile && it.length() > 0L }

    /**
     * Returns a cached thumbnail for [source], generating and persisting it on first use.
     * Concurrent calls for the same [id]/[source] share a single generation job.
     */
    suspend fun get(id: String, source: String): File? {
        if (id.isBlank() || source.isBlank()) return null
        cachedFile(id, source)?.let { return it }

        val cacheKey = cacheKey(id, source)
        val deferred = inFlight.computeIfAbsent(cacheKey) { key ->
            scope.async {
                try {
                    cachedFile(id, source) ?: generate(source, key)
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

    private suspend fun generate(source: String, cacheKey: String): File? {
        val target = File(directory, "$cacheKey.webp")
        if (target.isFile && target.length() > 0L) return target

        generationLimiter.withPermit {
            if (target.isFile && target.length() > 0L) return target

            val loaded = loadProviderThumbnail(source) ?: decodeWithCoil(source)
            ?: return null
            val bitmap = constrainSize(loaded)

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
     * downloading the full-resolution document entirely.
     */
    private fun loadProviderThumbnail(source: String): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        if (!source.startsWith("content://")) return null
        return try {
            context.contentResolver.loadThumbnail(
                Uri.parse(source),
                Size(maxWidthPx, maxHeightPx),
                null
            )
        } catch (e: Exception) {
            // Not all providers implement thumbnails; fall back to decoding the source.
            null
        }
    }

    private suspend fun decodeWithCoil(source: String): Bitmap? {
        return try {
            val request = ImageRequest.Builder(context)
                .data(source)
                .size(maxWidthPx, maxHeightPx)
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

    private fun constrainSize(bitmap: Bitmap): Bitmap {
        // Document providers may return hardware bitmaps, which cannot be
        // compressed to WebP. Copy those to software memory first.
        val source = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            bitmap.config == Bitmap.Config.HARDWARE
        ) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap
        } else {
            bitmap
        }
        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0) return source
        val scale = minOf(
            maxWidthPx.toFloat() / width,
            maxHeightPx.toFloat() / height,
            1f
        )
        if (scale >= 1f) return source
        val targetWidth = (width * scale).roundToInt().coerceAtLeast(1)
        val targetHeight = (height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true)
    }

    private fun fileFor(id: String, source: String): File? {
        if (id.isBlank() || source.isBlank()) return null
        return File(directory, "${cacheKey(id, source)}.webp")
    }

    private fun cacheKey(id: String, source: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest("$id\n$source".toByteArray(Charsets.UTF_8))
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
        val HEX = "0123456789abcdef".toCharArray()
    }
}

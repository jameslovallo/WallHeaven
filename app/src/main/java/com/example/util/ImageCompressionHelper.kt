package com.example.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

object ImageCompressionHelper {
    private const val TAG = "ImageCompressionHelper"
    private const val MAX_LONG_SIDE = 3840
    private const val MAX_SHORT_SIDE = 2160

    /**
     * Decodes [sourceBytes] with power-of-two sampling, scales to fit within 4K
     * bounds (3840x2160), and encodes to lossy WebP bytes in memory so callers
     * write a single `.webp` file directly to SAF without intermediate rewrites.
     */
    fun encodeToWebpBytes(sourceBytes: ByteArray): ByteArray? {
        if (sourceBytes.isEmpty()) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size, bounds)
            val origWidth = bounds.outWidth
            val origHeight = bounds.outHeight
            if (origWidth <= 0 || origHeight <= 0) return null

            val isPortrait = origHeight > origWidth
            val allowedW = if (isPortrait) MAX_SHORT_SIDE else MAX_LONG_SIDE
            val allowedH = if (isPortrait) MAX_LONG_SIDE else MAX_SHORT_SIDE

            var inSampleSize = 1
            while (origWidth / (inSampleSize * 2) >= allowedW ||
                origHeight / (inSampleSize * 2) >= allowedH
            ) {
                inSampleSize *= 2
            }

            val decodeOptions = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size, decodeOptions)
                ?: return null

            var finalBitmap = decoded
            val scaleRatio = minOf(
                allowedW.toFloat() / decoded.width.toFloat(),
                allowedH.toFloat() / decoded.height.toFloat(),
                1.0f
            )
            if (scaleRatio < 0.98f) {
                val targetW = (decoded.width * scaleRatio).roundToInt().coerceAtLeast(1)
                val targetH = (decoded.height * scaleRatio).roundToInt().coerceAtLeast(1)
                finalBitmap = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                if (finalBitmap != decoded) decoded.recycle()
            }

            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            val bos = ByteArrayOutputStream()
            val ok = finalBitmap.compress(format, 85, bos)
            finalBitmap.recycle()
            val out = bos.toByteArray()
            if (ok && out.isNotEmpty()) out else null
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "OOM encoding WebP", e)
            null
        } catch (e: Throwable) {
            Log.e(TAG, "Error encoding WebP", e)
            null
        }
    }
}

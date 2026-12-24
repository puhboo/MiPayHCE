package com.puhboo.mipayhce.data.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import com.puhboo.mipayhce.data.constants.SharedConstants

object CoverImageUtils {
    private const val TAG = "MiPayHCE-Cover"

    fun decodeContentCover(
        context: Context,
        coverUri: String?,
        targetW: Int = SharedConstants.COVER_WIDTH,
        targetH: Int = SharedConstants.COVER_HEIGHT
    ): Bitmap? {
        if (coverUri.isNullOrBlank()) return null
        val uri = try {
            Uri.parse(coverUri)
        } catch (_: Throwable) {
            return null
        }
        if (!"content".equals(uri.scheme, ignoreCase = true)) {
            return null
        }
        return decodeAndCenterCrop(context, uri, targetW, targetH)
    }

    fun decodeAndCenterCrop(
        context: Context,
        uri: Uri,
        targetW: Int = SharedConstants.COVER_WIDTH,
        targetH: Int = SharedConstants.COVER_HEIGHT
    ): Bitmap? {
        return try {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            while (bounds.outWidth / (sampleSize * 2) >= targetW &&
                bounds.outHeight / (sampleSize * 2) >= targetH
            ) {
                sampleSize *= 2
            }

            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            } ?: return null

            val srcW = decoded.width
            val srcH = decoded.height
            val targetRatio = targetW.toFloat() / targetH.toFloat()
            val srcRatio = srcW.toFloat() / srcH.toFloat()

            val srcRect = if (srcRatio > targetRatio) {
                val cropW = (srcH * targetRatio).toInt().coerceAtLeast(1)
                val left = (srcW - cropW) / 2
                Rect(left, 0, left + cropW, srcH)
            } else {
                val cropH = (srcW / targetRatio).toInt().coerceAtLeast(1)
                val top = (srcH - cropH) / 2
                Rect(0, top, srcW, top + cropH)
            }

            val output = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            canvas.drawBitmap(decoded, srcRect, Rect(0, 0, targetW, targetH), null)
            if (decoded !== output) {
                decoded.recycle()
            }
            output
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to decode cover from $uri", t)
            null
        }
    }
}

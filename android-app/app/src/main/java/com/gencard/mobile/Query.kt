package com.gencard.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Small content-resolver helpers. */
object Query {

    fun nameOf(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    fun sizeOf(ctx: Context, uri: Uri): Long = try {
        ctx.contentResolver.query(
            uri, arrayOf(OpenableColumns.SIZE), null, null, null
        )?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
    } catch (_: Exception) {
        -1L
    }
}

/** Image loading helpers (always returns a software ARGB_8888 bitmap — required by Tesseract). */
object Images {

    fun loadScaled(ctx: Context, uri: Uri, maxDim: Int = 2400): Bitmap {
        if (Build.VERSION.SDK_INT >= 28) {
            val source = ImageDecoder.createSource(ctx.contentResolver, uri)
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                // Tesseract needs a software (non-HARDWARE) bitmap; mutableRequired
                // forces ARGB_8888 in memory instead of a GPU-backed one.
                decoder.setMutableRequired(true)
                val largest = max(info.size.width, info.size.height)
                if (largest > maxDim) {
                    decoder.setTargetSampleSize(ceil(largest.toFloat() / maxDim).toInt())
                }
            }
        }
        // API 26–27 path
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        var sample = 1
        val largest = max(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        while (largest / sample > maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: throw IllegalStateException("Cannot decode image $uri")
        return if (bmp.config == Bitmap.Config.HARDWARE) {
            bmp.copy(Bitmap.Config.ARGB_8888, false) ?: bmp
        } else bmp
    }

    fun fit(bmp: Bitmap, maxDim: Int = 2400): Bitmap {
        val largest = max(bmp.width, bmp.height)
        if (largest <= maxDim) return bmp
        val scale = min(1f, maxDim.toFloat() / largest)
        return Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * scale).toInt().coerceAtLeast(1),
            (bmp.height * scale).toInt().coerceAtLeast(1),
            true
        )
    }
}

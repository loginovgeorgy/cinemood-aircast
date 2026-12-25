package com.cinemood.aircast.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

object PhotoHelper {

    private const val MAX_DIM = 1280

    /**
     * Reads the image stream ONCE into memory (safe for one-shot providers like Google Photos)
     * and applies EXIF orientation + optional user clockwise rotation.
     */
    fun loadAsJpeg(context: Context, uri: Uri, extraRotationDeg: Int = 0): ByteArray {
        val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IOException("Cannot read image: $uri")
        if (raw.isEmpty()) throw IOException("Empty image: $uri")

        val orientation = try {
            ExifInterface(ByteArrayInputStream(raw)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        return decodeAndEncode(raw, orientation, extraRotationDeg)
    }

    fun bytesToJpeg(rawBytes: ByteArray, extraRotationDeg: Int = 0): ByteArray {
        val orientation = try {
            ExifInterface(ByteArrayInputStream(rawBytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        return decodeAndEncode(rawBytes, orientation, extraRotationDeg)
    }

    private fun decodeAndEncode(
        rawBytes: ByteArray,
        exifOrientation: Int,
        extraRotationDeg: Int
    ): ByteArray {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts)
        val maxSide = maxOf(opts.outWidth, opts.outHeight)
        var sample = 1
        while (maxSide / sample > MAX_DIM * 2) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
            ?: throw IOException("Failed to decode image")

        return encodeResizedJpeg(decoded, exifOrientation, extraRotationDeg)
    }

    private fun encodeResizedJpeg(
        src: Bitmap,
        exifOrientation: Int,
        extraRotationDeg: Int
    ): ByteArray {
        val matrix = Matrix()
        when (exifOrientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        }

        val normExtra = ((extraRotationDeg % 360) + 360) % 360
        if (normExtra != 0) {
            matrix.postRotate(normExtra.toFloat())
        }

        val maxSide = maxOf(src.width, src.height)
        if (maxSide > MAX_DIM) {
            val scale = MAX_DIM.toFloat() / maxSide.toFloat()
            matrix.postScale(scale, scale)
        }

        val finalBmp = if (!matrix.isIdentity) {
            val transformed = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
            if (transformed !== src) src.recycle()
            transformed
        } else {
            src
        }

        return try {
            val out = ByteArrayOutputStream()
            finalBmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
            out.toByteArray()
        } finally {
            finalBmp.recycle()
        }
    }
}

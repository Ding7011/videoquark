package com.quarkmedia.player.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class CropRectPx(
    val left: Int,
    val top: Int,
    val size: Int
)

internal data class AvatarCropBounds(
    val baseScale: Float,
    val maxOffsetX: Float,
    val maxOffsetY: Float
)

internal fun computeAvatarCropBounds(
    srcWidth: Int,
    srcHeight: Int,
    viewportPx: Float,
    scale: Float
): AvatarCropBounds {
    require(srcWidth > 0 && srcHeight > 0 && viewportPx > 0f)
    val clampedScale = scale.coerceIn(1f, 4f)
    val baseScale = max(viewportPx / srcWidth.toFloat(), viewportPx / srcHeight.toFloat())
    val dispW = srcWidth * baseScale * clampedScale
    val dispH = srcHeight * baseScale * clampedScale
    return AvatarCropBounds(
        baseScale = baseScale,
        maxOffsetX = ((dispW - viewportPx) / 2f).coerceAtLeast(0f),
        maxOffsetY = ((dispH - viewportPx) / 2f).coerceAtLeast(0f)
    )
}

internal fun computeCropRect(
    srcWidth: Int,
    srcHeight: Int,
    viewportPx: Float,
    scale: Float,
    offsetX: Float,
    offsetY: Float
): CropRectPx {
    val clampedScale = scale.coerceIn(1f, 4f)
    val bounds = computeAvatarCropBounds(srcWidth, srcHeight, viewportPx, clampedScale)
    val clampedX = offsetX.coerceIn(-bounds.maxOffsetX, bounds.maxOffsetX)
    val clampedY = offsetY.coerceIn(-bounds.maxOffsetY, bounds.maxOffsetY)
    val totalScale = bounds.baseScale * clampedScale
    val cropSide = (viewportPx / totalScale).roundToInt().coerceIn(1, min(srcWidth, srcHeight))
    val centerX = srcWidth / 2f - clampedX / totalScale
    val centerY = srcHeight / 2f - clampedY / totalScale
    val left = (centerX - cropSide / 2f).roundToInt().coerceIn(0, (srcWidth - cropSide).coerceAtLeast(0))
    val top = (centerY - cropSide / 2f).roundToInt().coerceIn(0, (srcHeight - cropSide).coerceAtLeast(0))
    return CropRectPx(left = left, top = top, size = cropSide)
}

internal fun computeInSampleSize(width: Int, height: Int, maxSide: Int): Int {
    var sample = 1
    var w = width
    var h = height
    while (max(w, h) > maxSide * 2) {
        sample *= 2
        w /= 2
        h /= 2
    }
    return sample
}

internal suspend fun decodeSampledAvatarSource(
    context: Context,
    uri: Uri,
    maxSidePx: Int = 1080
): Bitmap? = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { stream ->
        BitmapFactory.decodeStream(stream, null, bounds)
    } ?: return@withContext null
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null

    val orientation = try {
        resolver.openInputStream(uri)?.use { stream ->
            ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } ?: ExifInterface.ORIENTATION_NORMAL
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxSidePx)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val raw = try {
        resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        }
    } catch (_: OutOfMemoryError) {
        null
    } catch (_: Exception) {
        null
    } ?: return@withContext null

    applyExifOrientation(raw, orientation)
}

private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            matrix.postRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.postRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        else -> return bitmap
    }
    return try {
        val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (transformed !== bitmap) bitmap.recycle()
        transformed
    } catch (_: OutOfMemoryError) {
        bitmap
    }
}

internal suspend fun renderCroppedAvatarJpeg(
    source: Bitmap,
    viewportPx: Float,
    scale: Float,
    offsetX: Float,
    offsetY: Float,
    outputSize: Int = 512
): ByteArray? = withContext(Dispatchers.Default) {
    if (source.isRecycled || source.width <= 0 || source.height <= 0 || viewportPx <= 0f) return@withContext null
    val crop = computeCropRect(source.width, source.height, viewportPx, scale, offsetX, offsetY)
    val output = try {
        Bitmap.createBitmap(outputSize, outputSize, Bitmap.Config.ARGB_8888)
    } catch (_: OutOfMemoryError) {
        return@withContext null
    }
    try {
        val canvas = Canvas(output)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val srcRect = Rect(crop.left, crop.top, crop.left + crop.size, crop.top + crop.size)
        val dstRect = Rect(0, 0, outputSize, outputSize)
        canvas.drawBitmap(source, srcRect, dstRect, paint)
        val bytes = ByteArrayOutputStream()
        if (!output.compress(Bitmap.CompressFormat.JPEG, 90, bytes)) return@withContext null
        bytes.toByteArray()
    } catch (_: Exception) {
        null
    } finally {
        output.recycle()
    }
}

package com.sven.cardesk.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import androidx.core.graphics.drawable.toBitmap
import kotlin.math.max

object IconUtils {

    private const val ICON_SIZE = 192
    private const val DEFAULT_CORNER_RATIO = 0.22f
    private const val OPAQUE_ALPHA = 160
    private const val CONTENT_ALPHA = 40
    private const val CONTENT_PADDING_RATIO = 0.06f

    /**
     * Renders app icons into a rounded bitmap. Used for every app list / launcher surface.
     */
    fun rounded(context: Context, drawable: Drawable): Drawable {
        val bitmap = roundedBitmap(drawable)
        return BitmapDrawable(context.resources, bitmap)
    }

    fun rounded(
        context: Context,
        drawable: Drawable,
        cornerRadius: Float = ICON_SIZE * DEFAULT_CORNER_RATIO
    ): Drawable {
        val bitmap = toBitmap(drawable)
        return RoundedBitmapDrawableFactory.create(context.resources, bitmap).apply {
            this.cornerRadius = cornerRadius
        }
    }

    /**
     * Produces a rounded icon bitmap with the white background removed. The cached copy is
     * persisted by AppRepository, so the expensive drawable -> bitmap conversion only runs
     * when an app is installed or updated.
     */
    fun roundedBitmap(drawable: Drawable): Bitmap {
        val source = toBitmap(drawable)
        val size = source.width
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val radius = size * DEFAULT_CORNER_RATIO
        canvas.drawRoundRect(
            RectF(0f, 0f, size.toFloat(), size.toFloat()),
            radius,
            radius,
            paint
        )
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(source, 0f, 0f, paint)
        return output
    }

    private fun toBitmap(drawable: Drawable): Bitmap {
        val source = drawable.toBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
        val bitmap = source.copy(Bitmap.Config.ARGB_8888, true) ?: source
        if (stripWhiteBackground(bitmap)) {
            return fitContentToSquare(bitmap)
        }
        return bitmap
    }

    /**
     * Some launchers / ROM builds return an app icon whose bitmap already contains an opaque
     * white background (often an adaptive icon with a white background layer). Removing that
     * background keeps the app's own logo but leaves it small, so we later scale the remaining
     * content up to a normal launcher icon size.
     */
    private fun stripWhiteBackground(bitmap: Bitmap): Boolean {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 2 || height <= 2) return false
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val bounds = opaqueBounds(pixels, width, height) ?: return false
        if (!hasWhiteBorder(pixels, width, bounds)) return false
        if (!hasNonWhiteContent(pixels, width, bounds)) return false

        val visited = BooleanArray(pixels.size)
        val queue = IntArray(pixels.size)
        var head = 0
        var tail = 0

        fun tryEnqueue(index: Int) {
            if (visited[index] || !isWhiteish(pixels[index])) return
            visited[index] = true
            queue[tail++] = index
        }

        val left = bounds[0]
        val top = bounds[1]
        val right = bounds[2]
        val bottom = bounds[3]
        for (x in left..right) {
            tryEnqueue(top * width + x)
            tryEnqueue(bottom * width + x)
        }
        for (y in top..bottom) {
            tryEnqueue(y * width + left)
            tryEnqueue(y * width + right)
        }

        while (head < tail) {
            val index = queue[head++]
            pixels[index] = pixels[index] and 0x00FFFFFF
            val x = index % width
            val y = index / width
            if (x > 0) tryEnqueue(index - 1)
            if (x < width - 1) tryEnqueue(index + 1)
            if (y > 0) tryEnqueue(index - width)
            if (y < height - 1) tryEnqueue(index + width)
        }

        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return true
    }

    /**
     * After the background is removed, crop the transparent margins and scale the logo up so
     * it fills the tile like a normal launcher icon instead of a small logo floating in the
     * middle of the old white square.
     */
    private fun fitContentToSquare(bitmap: Bitmap): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val bounds = opaqueBounds(pixels, width, height) ?: return bitmap
        val contentWidth = bounds[2] - bounds[0] + 1
        val contentHeight = bounds[3] - bounds[1] + 1
        val maxSide = max(contentWidth, contentHeight)
        if (maxSide <= 0) return bitmap

        val target = width * (1f - CONTENT_PADDING_RATIO * 2f)
        val scale = target / maxSide
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(
                (width - contentWidth * scale) / 2f - bounds[0] * scale,
                (height - contentHeight * scale) / 2f - bounds[1] * scale
            )
        }
        canvas.drawBitmap(bitmap, matrix, paint)
        return output
    }

    private fun opaqueBounds(pixels: IntArray, width: Int, height: Int): IntArray? {
        var left = width
        var top = height
        var right = -1
        var bottom = -1
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                if (Color.alpha(pixels[rowOffset + x]) < CONTENT_ALPHA) continue
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                if (y > bottom) bottom = y
            }
        }
        if (right < left || bottom < top) return null
        return intArrayOf(left, top, right, bottom)
    }

    private fun hasWhiteBorder(pixels: IntArray, width: Int, bounds: IntArray): Boolean {
        var considered = 0
        var white = 0

        fun check(x: Int, y: Int) {
            val color = pixels[y * width + x]
            if (Color.alpha(color) < OPAQUE_ALPHA) return
            considered++
            if (isWhiteish(color)) white++
        }

        val left = bounds[0]
        val top = bounds[1]
        val right = bounds[2]
        val bottom = bounds[3]
        for (x in left..right) {
            check(x, top)
            check(x, bottom)
        }
        for (y in top..bottom) {
            check(left, y)
            check(right, y)
        }
        return considered > 0 && white * 100 >= considered * 60
    }

    /**
     * A white glyph on a transparent background also has a white border; do not erase it.
     * Real white-background icons contain a significant amount of non-white logo content.
     */
    private fun hasNonWhiteContent(pixels: IntArray, width: Int, bounds: IntArray): Boolean {
        var opaque = 0
        var nonWhite = 0
        val left = bounds[0]
        val top = bounds[1]
        val right = bounds[2]
        val bottom = bounds[3]
        for (y in top..bottom) {
            val rowOffset = y * width
            for (x in left..right) {
                val color = pixels[rowOffset + x]
                if (Color.alpha(color) < OPAQUE_ALPHA) continue
                opaque++
                if (!isWhiteish(color)) nonWhite++
            }
        }
        return opaque > 0 && nonWhite * 100 >= opaque * 5
    }

    private fun isWhiteish(color: Int): Boolean {
        if (Color.alpha(color) < OPAQUE_ALPHA) return false
        val red = Color.red(color)
        val green = Color.green(color)
        val blue = Color.blue(color)
        return red >= 225 &&
                green >= 225 &&
                blue >= 225 &&
                maxOf(red, green, blue) - minOf(red, green, blue) <= 30
    }
}

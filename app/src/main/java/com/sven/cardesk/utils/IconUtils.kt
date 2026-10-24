package com.sven.cardesk.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import androidx.core.graphics.drawable.toBitmap

object IconUtils {

    private const val ICON_SIZE = 192

    /**
     * Rasterizes the icon exactly as the system returns it. Used by the app-list cache so the
     * stored logo keeps its original artwork, background and proportions.
     */
    fun originalBitmap(drawable: Drawable): Bitmap {
        val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: ICON_SIZE
        val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: ICON_SIZE
        return drawable.toBitmap(width, height, Bitmap.Config.ARGB_8888)
    }

    /**
     * Renders a drawable into a rounded bitmap. Only used by surfaces that explicitly need a
     * rounded mask (e.g. the dock logo); installed-app icons keep their original artwork.
     */
    fun rounded(context: Context, drawable: Drawable): Drawable {
        val bitmap = drawable.toBitmap(ICON_SIZE, ICON_SIZE)
        return RoundedBitmapDrawableFactory.create(context.resources, bitmap).apply {
            cornerRadius = ICON_SIZE * 0.22f
        }
    }

    fun rounded(
        context: Context,
        drawable: Drawable,
        cornerRadius: Float = ICON_SIZE * 0.22f
    ): Drawable {
        val bitmap = drawable.toBitmap(ICON_SIZE, ICON_SIZE)
        return RoundedBitmapDrawableFactory.create(context.resources, bitmap).apply {
            this.cornerRadius = cornerRadius
        }
    }
}

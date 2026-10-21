package com.sven.cardesk.utils

import android.content.Context
import android.graphics.drawable.Drawable
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import androidx.core.graphics.drawable.toBitmap

object IconUtils {

    private const val ICON_SIZE = 192

    /**
     * Renders app icons into a rounded bitmap. Used for every app list / launcher surface.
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

package com.sven.cardesk.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.core.graphics.drawable.RoundedBitmapDrawable
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import androidx.core.graphics.drawable.toBitmap
import kotlin.math.min

object IconUtils {

    private const val ICON_SIZE = 192

    /**
     * 按系统返回的原始尺寸栅格化图标。应用列表缓存使用该方法，
     * 使保存的图标保留原始图案、背景与比例。
     */
    fun originalBitmap(drawable: Drawable): Bitmap {
        val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: ICON_SIZE
        val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: ICON_SIZE
        return drawable.toBitmap(width, height, Bitmap.Config.ARGB_8888)
    }

    /**
     * 在显示时应用圆角遮罩，且不修改已缓存的原始图标。应用列表在绑定数据时调用，
     * 使所有已安装应用图标呈现一致的圆角，同时缓存中仍保留未经处理的原始图像。
     */
    fun roundedForDisplay(context: Context, drawable: Drawable): Drawable {
        if (drawable is RoundedBitmapDrawable) return drawable
        val bitmap = (drawable as? BitmapDrawable)?.bitmap ?: run {
            val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: ICON_SIZE
            val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: ICON_SIZE
            drawable.toBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
        return RoundedBitmapDrawableFactory.create(context.resources, bitmap).apply {
            cornerRadius = min(bitmap.width, bitmap.height) * 0.22f
        }
    }

    /**
     * 将 Drawable 渲染为圆角位图。仅用于明确需要圆角遮罩的界面
     * （例如 Dock 栏图标）；已安装应用图标保留原始图案。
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

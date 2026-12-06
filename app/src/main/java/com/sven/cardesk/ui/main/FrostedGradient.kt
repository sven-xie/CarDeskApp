package com.sven.cardesk.ui.main

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import androidx.core.graphics.ColorUtils

/**
 * 状态栏 / 操作栏的轻量“磨砂渐变”背景。
 *
 * 不再对桌面图片或视频做实时模糊截图，只根据用户设置的颜色生成
 * 带轻微明暗变化的半透明渐变，成本更低且不会随视频背景持续刷新。
 */
object FrostedGradient {

    fun create(
        color: Int,
        alpha: Int,
        orientation: GradientDrawable.Orientation
    ): GradientDrawable? {
        if (Color.alpha(color) == 0 || alpha <= 0) return null
        val base = ColorUtils.setAlphaComponent(color, alpha)
        val light = blend(color, Color.WHITE, LIGHTEN_RATIO, alpha)
        val dark = blend(color, Color.BLACK, DARKEN_RATIO, alpha)
        return GradientDrawable(
            orientation,
            intArrayOf(light, base, dark)
        )
    }

    private fun blend(color: Int, target: Int, ratio: Float, alpha: Int): Int {
        val mixed = ColorUtils.blendARGB(color, target, ratio)
        return ColorUtils.setAlphaComponent(mixed, alpha)
    }

    private const val LIGHTEN_RATIO = 0.12f
    private const val DARKEN_RATIO = 0.10f
}

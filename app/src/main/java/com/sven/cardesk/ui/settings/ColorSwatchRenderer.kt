package com.sven.cardesk.ui.settings

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.ui.SettingsActivity
import com.sven.cardesk.utils.DisplayUtils
import java.util.Locale

/**
 * 顶栏 / Dock 配色选择器共用的色块渲染工具。
 *
 * 色块本身没有独立的布局文件，因为数量与颜色由业务常量决定，
 * 这里集中处理尺寸、选中描边与无障碍描述，避免各 Helper 重复实现。
 */
class ColorSwatchRenderer(private val activity: SettingsActivity) {

    fun render(
        container: LinearLayout,
        colors: IntArray,
        selectedColor: Int,
        onSelect: (Int) -> Unit
    ) {
        container.removeAllViews()
        val size = dp(32)
        val margin = dp(10)
        colors.forEach { color ->
            val selected = color == selectedColor
            val swatch = TextView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = margin
                }
                gravity = Gravity.CENTER
                text = if (color == Color.TRANSPARENT) {
                    activity.getString(R.string.settings_top_bar_background_none)
                } else {
                    ""
                }
                textSize = 11f
                setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(color)
                    setStroke(
                        dp(if (selected) 2 else 1),
                        ContextCompat.getColor(
                            activity,
                            if (selected) R.color.common_main_btn_bg else R.color.card_stroke
                        )
                    )
                }
                contentDescription = if (color == Color.TRANSPARENT) {
                    activity.getString(R.string.settings_top_bar_background_none)
                } else {
                    String.format(Locale.getDefault(), "#%06X", 0xFFFFFF and color)
                }
                setOnClickListener { onSelect(color) }
            }
            container.addView(swatch)
        }
    }

    private fun dp(value: Int): Int = DisplayUtils.dip2px(value.toFloat())
}

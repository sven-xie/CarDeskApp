package com.sven.cardesk.ui.settings

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.sven.cardesk.R
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.ui.SettingsActivity
import com.sven.cardesk.utils.DisplayUtils
import java.util.Locale

/**
 * 顶栏 / Dock 配色选择器共用的色块渲染工具。
 *
 * 色块本身没有独立的布局文件，因为数量与颜色由业务常量决定，
 * 这里集中处理尺寸、选中描边与无障碍描述，避免各 Helper 重复实现。
 *
 * 选中态使用「主题色外圈 + 色块 + 对比色对勾」的组合，
 * 既能在浅色 / 深色主题下明显区分，也不会破坏整体配色的协调感。
 */
class ColorSwatchRenderer(private val activity: SettingsActivity) {

    fun render(
        container: LinearLayout,
        colors: IntArray,
        selectedColor: Int,
        defaultFillColor: Int? = null,
        onSelect: (Int) -> Unit
    ) {
        container.removeAllViews()
        val size = dp(35)
        val margin = dp(10)
        val ringWidth = dp(2)
        val fillInset = dp(4)
        val accent = ContextCompat.getColor(activity, R.color.common_main_btn_bg)
        val border = ContextCompat.getColor(activity, R.color.card_stroke)
        colors.forEach { color ->
            val isDefault = color == DesktopPreferences.COLOR_DEFAULT
            val isNone = !isDefault && color == Color.TRANSPARENT
            val displayColor = if (isDefault) {
                defaultFillColor ?: Color.TRANSPARENT
            } else {
                color
            }
            val selected = color == selectedColor

            val item = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = margin
                }
                isClickable = true
                isFocusable = true
                background = GradientDrawable().apply {
                    cornerRadius = dp(11).toFloat()
                    setColor(Color.TRANSPARENT)
                    setStroke(ringWidth, if (selected) accent else Color.TRANSPARENT)
                }
                contentDescription = when {
                    isDefault -> activity.getString(R.string.settings_color_default)
                    isNone -> activity.getString(R.string.settings_top_bar_background_none)
                    else -> String.format(Locale.getDefault(), "#%06X", 0xFFFFFF and color)
                }
                setOnClickListener { onSelect(color) }
            }

            val fill = View(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    size - fillInset * 2,
                    size - fillInset * 2,
                    Gravity.CENTER
                )
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(displayColor)
                    setStroke(dp(1), border)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            item.addView(fill)

            if (isDefault) {
                // 默认项用“默”字标识；实际填充颜色由各业务映射为黑 / 主题蓝 / 白。
                item.addView(TextView(activity).apply {
                    text = activity.getString(R.string.settings_color_default)
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(contrastColorFor(displayColor))
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER
                    )
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
            } else if (isNone) {
                item.addView(TextView(activity).apply {
                    text = activity.getString(R.string.settings_top_bar_background_none)
                    textSize = 10f
                    gravity = Gravity.CENTER
                    setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER
                    )
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
            } else if (selected) {
                item.addView(TextView(activity).apply {
                    text = "✓"
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(contrastColorFor(displayColor))
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER
                    )
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
            }
            container.addView(item)
        }
    }

    /** 浅色背景用黑色对勾，深色背景用白色对勾，保证一眼可见。 */
    private fun contrastColorFor(color: Int): Int =
        if (ColorUtils.calculateLuminance(color) > 0.5) Color.BLACK else Color.WHITE

    private fun dp(value: Int): Int = DisplayUtils.dip2px(value.toFloat())
}

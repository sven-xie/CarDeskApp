package com.sven.cardesk.ui.settings

import android.graphics.Color
import android.widget.SeekBar
import com.sven.cardesk.R
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.SettingsSectionDockBinding
import com.sven.cardesk.ui.SettingsActivity
import kotlin.math.roundToInt

/**
 * Dock（左侧操作栏）设置分组：栏宽、背景透明度与图标 / 背景配色。
 */
class DockSettingsHelper(
    activity: SettingsActivity,
    private val binding: SettingsSectionDockBinding
) : SettingsSectionHelper(activity) {

    private val swatchRenderer = ColorSwatchRenderer(activity)

    /**
     * 操作栏配色统一使用一组常用色：
     * 黑白灰基础色 + 蓝 / 青 / 绿 / 黄 / 橙 / 红 / 粉 / 紫等常用强调色。
     */
    private val dockColorPalette = intArrayOf(
        Color.BLACK,
        Color.WHITE,
        0xFF1B1C21.toInt(),
        0xFF2C2C2E.toInt(),
        0xFF3A3A3D.toInt(),
        0xFF5A5A5E.toInt(),
        0xFF8E8E93.toInt(),
        0xFFC7C7CC.toInt(),
        0xFFE5E5EA.toInt(),
        0xFF6C5CE7.toInt(),
        0xFF7B61FF.toInt(),
        0xFF3D9BFF.toInt(),
        0xFF0A84FF.toInt(),
        0xFF14A89C.toInt(),
        0xFF00C7B7.toInt(),
        0xFF34C759.toInt(),
        0xFF4CAF50.toInt(),
        0xFFFFD60A.toInt(),
        0xFFFF9F0A.toInt(),
        0xFFFF7A1A.toInt(),
        0xFFFF3B30.toInt(),
        0xFFFF2D78.toInt(),
        0xFF1E3A8A.toInt()
    )

    /** 三组色板完全一致：第一个为“默认/无颜色”项，后面是常用颜色。 */
    private val dockSwatchColors =
        intArrayOf(DesktopPreferences.COLOR_DEFAULT) + dockColorPalette

    fun setup() {
        setupBottomBarWidth()
        setupDockStyle()
    }

    private fun setupBottomBarWidth() {
        val width = preferences.bottomBarWidthDp
        binding.bottomBarWidthSeek.min = DesktopPreferences.MIN_BOTTOM_BAR_WIDTH
        binding.bottomBarWidthSeek.max = DesktopPreferences.MAX_BOTTOM_BAR_WIDTH
        binding.bottomBarWidthSeek.progress = width
        updateBottomBarWidthLabel(width)
        binding.bottomBarWidthSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    updateBottomBarWidthLabel(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    preferences.bottomBarWidthDp = seekBar.progress
                }
            }
        )
    }

    private fun setupDockStyle() {
        val alpha = preferences.dockBackgroundAlpha
        binding.dockBackgroundAlphaSeek.progress = alpha
        updateDockAlphaLabel(alpha)
        binding.dockBackgroundAlphaSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    updateDockAlphaLabel(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    preferences.dockBackgroundAlpha = seekBar.progress
                }
            }
        )
        renderDockColorSwatches()
    }

    private fun renderDockColorSwatches() {
        swatchRenderer.render(
            binding.dockBackgroundColorSwatches,
            dockSwatchColors,
            preferences.dockBackgroundColorChoice,
            defaultFillColor = DesktopPreferences.DEFAULT_DOCK_BACKGROUND_COLOR
        ) {
            preferences.dockBackgroundColorChoice = it
            renderDockColorSwatches()
        }
        swatchRenderer.render(
            binding.dockIconBackgroundColorSwatches,
            dockSwatchColors,
            preferences.dockIconBackgroundColorChoice,
            defaultFillColor = DesktopPreferences.DEFAULT_DOCK_ICON_BACKGROUND_COLOR
        ) {
            preferences.dockIconBackgroundColorChoice = it
            renderDockColorSwatches()
        }
        swatchRenderer.render(
            binding.dockIconColorSwatches,
            dockSwatchColors,
            preferences.dockIconColorChoice,
            defaultFillColor = DesktopPreferences.DEFAULT_DOCK_ICON_COLOR
        ) {
            preferences.dockIconColorChoice = it
            renderDockColorSwatches()
        }
    }

    private fun updateDockAlphaLabel(alpha: Int) {
        val percent = (alpha * 100f / 255f).roundToInt()
        binding.dockBackgroundAlphaValue.text =
            activity.getString(R.string.settings_dock_background_alpha_value, percent)
    }

    private fun updateBottomBarWidthLabel(width: Int) {
        binding.bottomBarWidthValue.text =
            activity.getString(R.string.settings_bottom_bar_width_value, width)
    }
}

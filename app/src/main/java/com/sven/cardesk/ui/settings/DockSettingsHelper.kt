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

    private val dockBackgroundSwatchColors = intArrayOf(
        0xFF1B1C21.toInt(),
        Color.BLACK,
        0xFF3A3A3D.toInt(),
        Color.WHITE,
        0xFF6C5CE7.toInt(),
        0xFF3D9BFF.toInt(),
        0xFF14A89C.toInt(),
        0xFFFF7A1A.toInt()
    )

    private val dockIconBackgroundSwatchColors = intArrayOf(
        0xFF6C5CE7.toInt(),
        Color.BLACK,
        Color.WHITE,
        0xFF8E8E93.toInt(),
        0xFF3D9BFF.toInt(),
        0xFF14A89C.toInt(),
        0xFFFF7A1A.toInt()
    )

    private val dockIconColorSwatchColors = intArrayOf(
        Color.WHITE,
        Color.BLACK,
        0xFF8E8E93.toInt(),
        0xFF6C5CE7.toInt(),
        0xFF3D9BFF.toInt(),
        0xFF14A89C.toInt(),
        0xFFFF7A1A.toInt()
    )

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
            dockBackgroundSwatchColors,
            preferences.dockBackgroundColor
        ) {
            preferences.dockBackgroundColor = it
            renderDockColorSwatches()
        }
        swatchRenderer.render(
            binding.dockIconBackgroundColorSwatches,
            dockIconBackgroundSwatchColors,
            preferences.dockIconBackgroundColor
        ) {
            preferences.dockIconBackgroundColor = it
            renderDockColorSwatches()
        }
        swatchRenderer.render(
            binding.dockIconColorSwatches,
            dockIconColorSwatchColors,
            preferences.dockIconColor
        ) {
            preferences.dockIconColor = it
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

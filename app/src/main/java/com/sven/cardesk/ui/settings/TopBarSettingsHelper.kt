package com.sven.cardesk.ui.settings

import android.graphics.Color
import android.widget.SeekBar
import com.google.android.material.switchmaterial.SwitchMaterial
import com.sven.cardesk.R
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.SettingsSectionTopBarBinding
import com.sven.cardesk.ui.SettingsActivity
import kotlin.math.roundToInt

/**
 * 顶栏设置分组：显示开关、高度、配色风格与背景色 / 透明度。
 */
class TopBarSettingsHelper(
    activity: SettingsActivity,
    private val binding: SettingsSectionTopBarBinding
) : SettingsSectionHelper(activity) {

    private val swatchRenderer = ColorSwatchRenderer(activity)

    private val swatchColors = intArrayOf(
        Color.TRANSPARENT,
        Color.BLACK,
        Color.WHITE,
        0xFF8E8E93.toInt(),
        0xFF6C5CE7.toInt(),
        0xFF3D9BFF.toInt(),
        0xFF14A89C.toInt(),
        0xFFFF7A1A.toInt()
    )

    fun setup() {
        val visible = preferences.topBarVisible
        binding.topBarVisibleSwitch.isChecked = visible
        binding.topBarVisibleSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.topBarVisible = checked
            updateControlsEnabled(checked)
        }
        setupElementSwitches()
        setupHeight()
        setupColorStyle()
        setupBackground()
        updateControlsEnabled(visible)
    }

    /** 可选显示内容开关：日期、天气、总距离、当前时速、红绿灯、CPU、内存、温度。 */
    private fun setupElementSwitches() {
        bindSwitch(
            binding.topBarDateSwitch,
            preferences.topBarShowDate
        ) { preferences.topBarShowDate = it }
        bindSwitch(
            binding.topBarWeatherSwitch,
            preferences.topBarShowWeather
        ) { preferences.topBarShowWeather = it }
        bindSwitch(
            binding.topBarDistanceSwitch,
            preferences.topBarShowDistance
        ) { preferences.topBarShowDistance = it }
        bindSwitch(
            binding.topBarSpeedSwitch,
            preferences.topBarShowSpeed
        ) { preferences.topBarShowSpeed = it }
        bindSwitch(
            binding.topBarTrafficLightSwitch,
            preferences.topBarShowTrafficLight
        ) { preferences.topBarShowTrafficLight = it }
        bindSwitch(
            binding.topBarCpuSwitch,
            preferences.topBarShowCpu
        ) { preferences.topBarShowCpu = it }
        bindSwitch(
            binding.topBarMemorySwitch,
            preferences.topBarShowMemory
        ) { preferences.topBarShowMemory = it }
        bindSwitch(
            binding.topBarTemperatureSwitch,
            preferences.topBarShowTemperature
        ) { preferences.topBarShowTemperature = it }
    }

    private fun bindSwitch(
        switch: SwitchMaterial,
        checked: Boolean,
        onChanged: (Boolean) -> Unit
    ) {
        switch.isChecked = checked
        switch.setOnCheckedChangeListener { _, value -> onChanged(value) }
    }

    private fun setupHeight() {
        val height = preferences.topBarHeightDp
        binding.topBarHeightSeek.min = DesktopPreferences.MIN_TOP_BAR_HEIGHT
        binding.topBarHeightSeek.max = DesktopPreferences.MAX_TOP_BAR_HEIGHT
        binding.topBarHeightSeek.progress = height
        updateHeightLabel(height)
        binding.topBarHeightSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    updateHeightLabel(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    preferences.topBarHeightDp = seekBar.progress
                }
            }
        )
    }

    private fun setupColorStyle() {
        when (preferences.topBarColorStyle) {
            DesktopPreferences.TOP_BAR_STYLE_DARK -> binding.topBarStyleDark.isChecked = true
            DesktopPreferences.TOP_BAR_STYLE_LIGHT -> binding.topBarStyleLight.isChecked = true
            else -> binding.topBarStyleAuto.isChecked = true
        }
        binding.topBarColorStyleGroup.setOnCheckedChangeListener { _, checkedId ->
            preferences.topBarColorStyle = when (checkedId) {
                R.id.topBarStyleDark -> DesktopPreferences.TOP_BAR_STYLE_DARK
                R.id.topBarStyleLight -> DesktopPreferences.TOP_BAR_STYLE_LIGHT
                else -> DesktopPreferences.TOP_BAR_STYLE_AUTO
            }
        }
    }

    private fun setupBackground() {
        val alpha = preferences.topBarBackgroundAlpha
        binding.topBarBackgroundAlphaSeek.progress = alpha
        updateBackgroundAlphaLabel(alpha)
        binding.topBarBackgroundAlphaSeek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    updateBackgroundAlphaLabel(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    preferences.topBarBackgroundAlpha = seekBar.progress
                }
            }
        )
        renderSwatches()
        updateBackgroundControls()
    }

    private fun renderSwatches() {
        swatchRenderer.render(
            binding.topBarColorSwatches,
            swatchColors,
            preferences.topBarBackgroundColor
        ) { selectBackgroundColor(it) }
    }

    private fun selectBackgroundColor(color: Int) {
        preferences.topBarBackgroundColor = color
        if (color != Color.TRANSPARENT && preferences.topBarBackgroundAlpha == 0) {
            preferences.topBarBackgroundAlpha =
                DesktopPreferences.DEFAULT_TOP_BAR_BACKGROUND_ALPHA
        }
        val alpha = preferences.topBarBackgroundAlpha
        binding.topBarBackgroundAlphaSeek.progress = alpha
        updateBackgroundAlphaLabel(alpha)
        updateBackgroundControls()
        renderSwatches()
    }

    private fun updateBackgroundAlphaLabel(alpha: Int) {
        val percent = (alpha * 100f / 255f).roundToInt()
        binding.topBarBackgroundAlphaValue.text =
            activity.getString(R.string.settings_top_bar_background_alpha_value, percent)
    }

    private fun updateBackgroundControls() {
        val enabled = preferences.topBarBackgroundColor != Color.TRANSPARENT
        binding.topBarBackgroundAlphaSeek.isEnabled = enabled
        binding.topBarBackgroundAlphaSeek.alpha = if (enabled) 1f else 0.45f
        binding.topBarBackgroundAlphaValue.alpha = if (enabled) 1f else 0.45f
    }

    private fun updateHeightLabel(height: Int) {
        binding.topBarHeightValue.text =
            activity.getString(R.string.settings_top_bar_height_value, height)
    }

    private fun updateControlsEnabled(enabled: Boolean) {
        binding.topBarHeightSeek.isEnabled = enabled
        binding.topBarHeightSeek.alpha = if (enabled) 1f else 0.45f
        binding.topBarHeightValue.alpha = if (enabled) 1f else 0.45f
    }
}

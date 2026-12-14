package com.sven.cardesk.ui.main

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.sven.cardesk.R
import com.sven.cardesk.core.trafficlight.TrafficLightSignal
import com.sven.cardesk.core.trafficlight.TrafficLightUiState
import com.sven.cardesk.core.weather.WeatherInfo
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ActivityMainBinding
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.ToastUtils
import com.sven.cardesk.widget.StrokeTextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 顶部标题栏 UI 管理类：负责标题栏的配置、缩放、配色与所有状态渲染。
 */
class TopBarUiManager(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val preferences: DesktopPreferences
) {

    var onLayoutChanged: (() -> Unit)? = null

    private var topBarLeftLightBackground = false
    private var topBarRightLightBackground = false
    private var topBarPaletteApplied = false
    private var lastAppliedHeightPx = -1

    private var lastConnectivity = ConnectivityStatus()
    private var lastGps = GpsStatus()
    private var lastPerformance = PerformanceStatus()
    private var lastWeather: WeatherInfo? = null
    private var lastTrafficState = TrafficLightUiState()
    private var lastSpeedKmh = 0f
    private var lastDistanceKm = 0.0
    private val dateFormat = SimpleDateFormat("M月d日", Locale.CHINA)

    fun setup() {
        renderInitialDate()
        binding.topBar.topWifi.setOnClickListener { openSettings(Settings.ACTION_WIFI_SETTINGS) }
        binding.topBar.topBluetooth.setOnClickListener {
            openSettings(Settings.ACTION_BLUETOOTH_SETTINGS)
        }
        binding.topBar.topGps.setOnClickListener {
            openSettings(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        }
        binding.topBar.topCellular.setOnClickListener {
            openSettings(Settings.ACTION_WIRELESS_SETTINGS)
        }
    }

    fun applyConfig() {
        val visible = preferences.topBarVisible
        val heightDp = preferences.topBarHeightDp
        val root = binding.topBar.root
        val targetHeight = dp(heightDp)
        val targetVisibility = if (visible) View.VISIBLE else View.GONE
        val layoutChanged = root.layoutParams?.height != targetHeight ||
                root.visibility != targetVisibility
        if (root.layoutParams?.height != targetHeight) {
            root.layoutParams = (root.layoutParams ?: return).apply {
                height = targetHeight
            }
        }
        root.visibility = targetVisibility
        binding.contentColumn.setPadding(0, if (visible) 0 else dp(8), 0, 0)
        applyBackground()
        if (visible) {
            applyScale(heightDp)
        }
        applyElementVisibility()
        applyStylePalette()
        if (layoutChanged) {
            onLayoutChanged?.invoke()
        }
    }

    /**
     * 按设置显示 / 隐藏状态栏内的可选内容。
     * 时间、电量、WiFi、蓝牙、GPS、移动网络固定显示，不在此处处理。
     */
    private fun applyElementVisibility() {
        val portrait = activity.resources.configuration.orientation ==
                Configuration.ORIENTATION_PORTRAIT
        // 竖屏宽度有限，天气与 CPU / 内存 / 温度仪表让位给时间、导航和媒体信息。
        val showDate = preferences.topBarShowDate
        val showWeather = preferences.topBarShowWeather && !portrait
        val showDistance = preferences.topBarShowDistance
        val showSpeed = preferences.topBarShowSpeed
        val showTraffic = preferences.topBarShowTrafficLight

        binding.topBar.topDate.visibility = visibleIf(showDate)
        binding.topBar.topWeatherIconBg.visibility = visibleIf(showWeather)
        binding.topBar.topWeatherTemp.visibility = visibleIf(showWeather)

        binding.topBar.topCruiseIcon.visibility = visibleIf(showDistance)
        binding.topBar.topCruiseDistance.visibility = visibleIf(showDistance)
        binding.topBar.topCruiseDistanceUnit.visibility = visibleIf(showDistance)

        binding.topBar.topSpeedIcon.visibility = visibleIf(showSpeed)
        binding.topBar.topSpeedValue.visibility = visibleIf(showSpeed)
        binding.topBar.topSpeedUnit.visibility = visibleIf(showSpeed)

        binding.topBar.topTrafficDistance.visibility = visibleIf(showTraffic)
        binding.topBar.topTrafficLeftBg.visibility = visibleIf(showTraffic)
        binding.topBar.topTrafficLeftCountdown.visibility = visibleIf(showTraffic)
        binding.topBar.topTrafficStraightBg.visibility = visibleIf(showTraffic)
        binding.topBar.topTrafficStraightCountdown.visibility = visibleIf(showTraffic)
        binding.topBar.topTrafficRightBg.visibility = visibleIf(showTraffic)
        binding.topBar.topTrafficRightCountdown.visibility = visibleIf(showTraffic)

        binding.topBar.cpuGauge.visibility =
            visibleIf(preferences.topBarShowCpu && !portrait)
        binding.topBar.memGauge.visibility =
            visibleIf(preferences.topBarShowMemory && !portrait)
        binding.topBar.tempGauge.visibility =
            visibleIf(preferences.topBarShowTemperature && !portrait)

        // 分隔线只在前后都有内容时显示，避免出现孤立的分隔线。
        binding.topBar.topDistanceDivider.visibility =
            visibleIf(showDistance && showWeather)
        binding.topBar.topSpeedDivider.visibility =
            visibleIf(showSpeed && showDistance)
        binding.topBar.topTrafficDivider.visibility =
            visibleIf(showTraffic && (showSpeed || showDistance))
    }

    private fun visibleIf(visible: Boolean): Int =
        if (visible) View.VISIBLE else View.GONE

    fun renderDate(date: String) {
        if (!preferences.topBarShowDate) return
        if (binding.topBar.topDate.text?.toString() == date) return
        binding.topBar.topDate.text = date
    }

    private fun renderInitialDate() {
        renderDate(dateFormat.format(Date()))
    }

    fun renderConnectivity(status: ConnectivityStatus) {
        lastConnectivity = status
        renderWifi(status)
        updateConnection(
            binding.topBar.topBluetooth,
            status.bluetoothConnected,
            status.bluetoothAvailable,
            R.string.dock_bt_on,
            R.string.dock_bt_off,
            R.string.dock_bt_unavailable
        )
        renderCellular(status)
    }

    fun renderGps(status: GpsStatus) {
        lastGps = status
        val safeLevel = status.level.coerceIn(0, 5)
        val color = if (status.normal) {
            primaryColor()
        } else {
            inactiveColor()
        }
        binding.topBar.topGpsLabel.setTextColor(color)
        binding.topBar.topGpsBars.setLevel(safeLevel, color)
        binding.topBar.topGps.contentDescription = when {
            status.normal -> activity.getString(R.string.top_gps_signal, safeLevel)
            safeLevel > 0 -> activity.getString(R.string.top_gps_weak)
            else -> activity.getString(R.string.top_gps_unavailable)
        }
    }

    fun renderPerformance(status: PerformanceStatus) {
        lastPerformance = status
        // 三个仪表都隐藏时无需刷新任何视图。
        if (!preferences.topBarShowCpu && !preferences.topBarShowMemory &&
            !preferences.topBarShowTemperature
        ) {
            return
        }
        val cpu = status.cpuPercent
        binding.topBar.cpuGauge.setValue(cpu ?: 0, cpu?.let { "$it%" } ?: "--")
        val memory = status.memoryPercent
        binding.topBar.memGauge.setValue(memory ?: 0, memory?.let { "$it%" } ?: "--")
        val temperature = status.temperatureC
        binding.topBar.tempGauge.setValue(
            temperature ?: 0,
            temperature?.let { "$it°C" } ?: "--°C"
        )
    }

    @SuppressLint("SetTextI18n")
    fun renderWeather(weather: WeatherInfo?) {
        if (!preferences.topBarShowWeather) return
        if (weather == null) {
            if (lastWeather == null) {
                binding.topBar.topWeatherTemp.text =
                    activity.getString(R.string.weather_unavailable)
            }
            return
        }
        lastWeather = weather
        val isSunny = weather.iconRes == R.drawable.ic_sun
        binding.topBar.topWeatherTemp.text =
            weather.description + activity.getString(
                R.string.weather_temperature,
                weather.temperatureC
            )
        binding.topBar.topWeatherIcon.setImageResource(weather.iconRes)
        binding.topBar.topWeatherIcon.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(activity, if (isSunny) R.color.black else R.color.white)
        )
        val background = when (weather.iconRes) {
            R.drawable.ic_sun -> R.color.accent_yellow
            R.drawable.ic_weather_thunder -> R.color.accent_purple
            R.drawable.ic_weather_rain -> R.color.accent_blue
            R.drawable.ic_weather_snow -> R.color.accent_cyan
            else -> R.color.accent_gray
        }
        binding.topBar.topWeatherIconBg.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(activity, background)
        )
        binding.topBar.topWeatherIcon.contentDescription = activity.getString(
            R.string.weather_description_city,
            activity.getString(R.string.weather_temperature, weather.temperatureC),
            weather.description
        )
    }

    fun renderTrafficLight(state: TrafficLightUiState) {
        lastTrafficState = state
        lastDistanceKm = state.distanceKm
        if (preferences.topBarShowDistance) {
            renderDistance(state.distanceKm)
        }
        if (!preferences.topBarShowTrafficLight) return
        renderTrafficLightSignal(
            binding.topBar.topTrafficLeftBg,
            binding.topBar.topTrafficLeftCountdown,
            state.left,
            R.string.top_traffic_left
        )
        renderTrafficLightSignal(
            binding.topBar.topTrafficStraightBg,
            binding.topBar.topTrafficStraightCountdown,
            state.straight,
            R.string.top_traffic_straight
        )
        renderTrafficLightSignal(
            binding.topBar.topTrafficRightBg,
            binding.topBar.topTrafficRightCountdown,
            state.right,
            R.string.top_traffic_right
        )
        renderTrafficLightDistance(state.distanceMeters)
    }

    fun renderSpeed(speedKmh: Float, distanceKm: Double) {
        lastSpeedKmh = speedKmh
        lastDistanceKm = distanceKm
        if (preferences.topBarShowSpeed) {
            val speed = speedKmh.roundToInt().coerceAtLeast(0)
            binding.topBar.topSpeedValue.text = speed.toString()
            // 跟随状态栏字体配色：浅色背景（深色字体）时速度也使用深色。
            binding.topBar.topSpeedValue.setTextColor(primaryColor())
            binding.topBar.topSpeedUnit.setTextColor(inactiveColor())
            binding.topBar.topSpeedIcon.imageTintList =
                ColorStateList.valueOf(inactiveColor())
            binding.topBar.topSpeedIcon.contentDescription = activity.getString(
                R.string.top_speed_description,
                speed
            )
        }
        if (preferences.topBarShowDistance) {
            renderDistance(distanceKm)
        }
    }

    private fun renderCellular(status: ConnectivityStatus) {
        val primary = primaryColor()
        val barLevel = if (status.cellularLevel <= 0) 0 else {
            ((status.cellularLevel * 5f) / 4f).roundToInt().coerceIn(1, 5)
        }
        val barColor = if (status.cellularActive) primary else inactiveColor()
        binding.topBar.topCellBars.setLevel(barLevel, barColor)
        binding.topBar.topNetworkLabel.setTextColor(
            if (status.cellularActive) primary else inactiveColor()
        )
        binding.topBar.topCellular.contentDescription = if (status.cellularActive) {
            activity.getString(R.string.top_cellular_signal, barLevel)
        } else {
            activity.getString(R.string.top_cellular_unavailable)
        }
    }

    private fun renderWifi(status: ConnectivityStatus) {
        binding.topBar.topWifi.setState(
            level = status.wifiLevel,
            color = if (status.wifiConnected) primaryColor() else inactiveColor(),
            connected = status.wifiConnected
        )
        binding.topBar.topWifi.contentDescription = activity.getString(
            when {
                !status.wifiAvailable -> R.string.dock_wifi_unavailable
                status.wifiConnected -> R.string.dock_wifi_on
                else -> R.string.dock_wifi_off
            }
        )
    }

    private fun renderDistance(distanceKm: Double) {
        val distance = String.format(java.util.Locale.US, "%.2f", distanceKm)
        binding.topBar.topCruiseDistance.text = distance
        // 跟随状态栏字体配色，深色字体模式下总公里数也使用深色。
        binding.topBar.topCruiseDistance.setTextColor(primaryColor())
        binding.topBar.topCruiseDistanceUnit.setTextColor(inactiveColor())
        binding.topBar.topCruiseIcon.imageTintList =
            ColorStateList.valueOf(inactiveColor())
        binding.topBar.topCruiseIcon.contentDescription =
            activity.getString(R.string.top_traffic_cruise) + " " + distance
    }

    private fun renderTrafficLightDistance(distanceMeters: Int) {
        val hasDistance = distanceMeters >= 0
        val text = if (hasDistance) {
            activity.getString(R.string.top_traffic_light_distance_value, distanceMeters)
        } else {
            activity.getString(R.string.top_traffic_light_distance_no_data)
        }
        binding.topBar.topTrafficDistance.text = text
        if (topBarUsesDarkText()) {
            binding.topBar.topTrafficDistance.fillColor = primaryColor()
            binding.topBar.topTrafficDistance.strokeColor = inactiveColor()
        } else {
            binding.topBar.topTrafficDistance.strokeColor = primaryColor()
            binding.topBar.topTrafficDistance.fillColor = inactiveColor()
        }
        binding.topBar.topTrafficDistance.contentDescription = if (hasDistance) {
            activity.getString(R.string.top_traffic_light_distance_desc, distanceMeters)
        } else {
            activity.getString(R.string.top_traffic_light_distance_desc_no_data)
        }
    }

    private fun renderTrafficLightSignal(
        background: FrameLayout,
        countdown: StrokeTextView,
        signal: TrafficLightSignal,
        labelRes: Int
    ) {
        val hasData = signal.state in 1..4
        val stateColorRes = when (signal.state) {
            1 -> R.color.accent_red
            2 -> R.color.order_status_green
            3, 4 -> R.color.accent_yellow
            else -> null
        }
        val backgroundColor = if (stateColorRes != null) {
            ContextCompat.getColor(activity, stateColorRes)
        } else {
            ColorUtils.setAlphaComponent(
                ContextCompat.getColor(activity, R.color.text_tertiary),
                0x66
            )
        }
        background.backgroundTintList = ColorStateList.valueOf(backgroundColor)

        val seconds = signal.remainingSeconds
        countdown.text = if (hasData && seconds >= 0) {
            seconds.toString()
        } else {
            activity.getString(R.string.top_traffic_no_data)
        }
        // 状态栏使用深色字体时，倒计时也跟随深色，避免红/绿/黄在浅色背景上不协调。
        if (topBarUsesDarkText()) {
            countdown.fillColor = primaryColor()
            countdown.strokeColor =
                stateColorRes?.let { ContextCompat.getColor(activity, it) } ?: inactiveColor()
        } else {
            countdown.strokeColor = primaryColor()
            countdown.fillColor =
                stateColorRes?.let { ContextCompat.getColor(activity, it) } ?: inactiveColor()
        }

        val stateName = activity.getString(
            when (signal.state) {
                1 -> R.string.top_traffic_state_red
                2 -> R.string.top_traffic_state_green
                3 -> R.string.top_traffic_state_yellow
                4 -> R.string.top_traffic_state_flash_yellow
                else -> R.string.top_traffic_state_unknown
            }
        )
        background.contentDescription = if (hasData && seconds >= 0) {
            activity.getString(
                R.string.top_traffic_signal_desc,
                activity.getString(labelRes),
                stateName,
                seconds
            )
        } else {
            activity.getString(
                R.string.top_traffic_signal_desc_no_data,
                activity.getString(labelRes)
            )
        }
    }

    private fun updateConnection(
        button: ImageView,
        connected: Boolean,
        available: Boolean,
        connectedRes: Int,
        disconnectedRes: Int,
        unavailableRes: Int
    ) {
        button.imageTintList = ColorStateList.valueOf(
            if (connected) primaryColor() else inactiveColor()
        )
        button.contentDescription = activity.getString(
            when {
                !available -> unavailableRes
                connected -> connectedRes
                else -> disconnectedRes
            }
        )
    }

    private fun applyBackground() {
        val color = preferences.topBarBackgroundColor
        val alpha = preferences.topBarBackgroundAlpha
        // 磨砂玻璃保留，颜色渐变作为玻璃上方的轻量着色层。
        binding.topBar.topBarScrim.background = FrostedGradient.create(
            color = color,
            alpha = alpha,
            orientation = GradientDrawable.Orientation.LEFT_RIGHT
        )
    }

    private fun applyStylePalette(force: Boolean = false) {
        when (preferences.topBarColorStyle) {
            DesktopPreferences.TOP_BAR_STYLE_DARK ->
                applyPalette(true, true, force = force)

            DesktopPreferences.TOP_BAR_STYLE_LIGHT ->
                applyPalette(false, false, force = force)

            else -> {
                val isNight = (activity.resources.configuration.uiMode and
                        Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                val themeLuminance = if (isNight) 0.05 else 0.95
                val color = preferences.topBarBackgroundColor
                val alpha = preferences.topBarBackgroundAlpha
                val luminance = if (color == Color.TRANSPARENT || alpha <= 0) {
                    themeLuminance
                } else {
                    val overlayAlpha = alpha / 255.0
                    ColorUtils.calculateLuminance(color) * overlayAlpha +
                            themeLuminance * (1.0 - overlayAlpha)
                }
                val lightBackground = luminance > 0.5
                applyPalette(lightBackground, lightBackground, force = force)
            }
        }
    }

    private fun applyPalette(
        lightLeftBackground: Boolean,
        lightRightBackground: Boolean,
        force: Boolean = false
    ) {
        if (!force && topBarPaletteApplied &&
            topBarLeftLightBackground == lightLeftBackground &&
            topBarRightLightBackground == lightRightBackground
        ) {
            return
        }
        topBarLeftLightBackground = lightLeftBackground
        topBarRightLightBackground = lightRightBackground
        topBarPaletteApplied = true

        val leftPrimary = primaryColor()
        val leftSecondary = inactiveColor()

        binding.topBar.topWeatherTemp.setTextColor(leftPrimary)
        binding.topBar.topDate.setTextColor(leftSecondary)
        binding.topBar.topMedia.dockMediaText.setTextColor(leftPrimary)

        renderConnectivity(lastConnectivity)
        renderGps(lastGps)

        val gaugePrimary = primaryColor()
        val gaugeSecondary = inactiveColor()
        binding.topBar.cpuGauge.setTextColors(gaugePrimary, gaugeSecondary)
        binding.topBar.memGauge.setTextColors(gaugePrimary, gaugeSecondary)
        binding.topBar.tempGauge.setTextColors(gaugePrimary, gaugeSecondary)
        binding.topBar.topDistanceDivider.setBackgroundColor(gaugeSecondary)
        binding.topBar.topTrafficDivider.setBackgroundColor(gaugeSecondary)
        binding.topBar.topSpeedDivider.setBackgroundColor(gaugeSecondary)
        binding.topBar.topMediaDivider.setBackgroundColor(gaugeSecondary)
        // 红绿灯圆形背景里的箭头跟随状态栏字体颜色：深色字体时用深色箭头。
        val trafficArrowColor = ColorStateList.valueOf(primaryColor())
        binding.topBar.topTrafficLeftIcon.imageTintList = trafficArrowColor
        binding.topBar.topTrafficStraightIcon.imageTintList = trafficArrowColor
        binding.topBar.topTrafficRightIcon.imageTintList = trafficArrowColor
        renderTrafficLight(lastTrafficState)
        renderSpeed(lastSpeedKmh, lastDistanceKm)
    }

    private fun applyScale(heightDp: Int) {
        val heightPx = dp(heightDp)
        if (heightPx == lastAppliedHeightPx) return
        lastAppliedHeightPx = heightPx
        val ratio = heightDp / 40f
        // 状态栏高度最低 20dp 时按 0.5 缩放；此前下限 0.75/0.9 会导致高度调小后
        // 图标和文字几乎不缩小，挤在状态栏里。
        val iconScale = ratio.coerceIn(0.6f, 1.6f)
        val textScale = ratio.coerceIn(0.8f, 1.6f)

        val startPadding = dp(4)
        val endPadding = dp((12f * iconScale).roundToInt())
        binding.topBar.topBarContent.setPadding(startPadding, 0, endPadding, 0)

        resizeView(binding.topBar.topWeatherIconBg, 20f, 20f, iconScale)
        resizeView(binding.topBar.topWeatherIcon, 12f, 12f, iconScale)
        resizeHeight(binding.topBar.topDistanceDivider, 12f, iconScale)
        resizeView(binding.topBar.topCruiseIcon, 18f, 18f, iconScale)
        resizeHeight(binding.topBar.topTrafficDivider, 12f, iconScale)
        resizeView(binding.topBar.topTrafficLeftBg, 33f, 33f, iconScale)
        resizeView(binding.topBar.topTrafficDistance, 32f, 28f, iconScale)
        resizeView(binding.topBar.topTrafficLeftIcon, 18f, 18f, iconScale)
        resizeView(binding.topBar.topTrafficLeftCountdown, 30f, 18f, iconScale)
        resizeView(binding.topBar.topTrafficStraightBg, 33f, 33f, iconScale)
        resizeView(binding.topBar.topTrafficStraightIcon, 18f, 18f, iconScale)
        resizeView(binding.topBar.topTrafficStraightCountdown, 30f, 18f, iconScale)
        resizeView(binding.topBar.topTrafficRightBg, 33f, 33f, iconScale)
        resizeView(binding.topBar.topTrafficRightIcon, 18f, 18f, iconScale)
        resizeView(binding.topBar.topTrafficRightCountdown, 30f, 18f, iconScale)
        resizeHeight(binding.topBar.topSpeedDivider, 12f, iconScale)
        resizeView(binding.topBar.topSpeedIcon, 20f, 20f, iconScale)

        resizeView(binding.topBar.cpuGauge, 44f, 26f, iconScale)
        resizeView(binding.topBar.memGauge, 44f, 26f, iconScale)
        resizeView(binding.topBar.tempGauge, 44f, 26f, iconScale)

        resizeView(binding.topBar.topWifi, 24f, 24f, iconScale)
        resizeView(binding.topBar.topBluetooth, 32f, 32f, iconScale)

        resizeView(binding.topBar.topGps, 36f, 32f, iconScale)
        resizeView(binding.topBar.topGpsBars, 20f, 20f, iconScale)
        resizeHeight(binding.topBar.topGpsLabel, 20f, iconScale)
        resizeView(binding.topBar.topCellular, 36f, 32f, iconScale)
        resizeView(binding.topBar.topCellBars, 20f, 20f, iconScale)
        resizeHeight(binding.topBar.topNetworkLabel, 20f, iconScale)
        setLabelTopMargin(binding.topBar.topGpsLabel, 4f, iconScale)
        setLabelTopMargin(binding.topBar.topNetworkLabel, 4f, iconScale)

        resizeView(binding.topBar.topMedia.dockAlbumArt, 28f, 28f, iconScale)
        setTextSize(binding.topBar.topMedia.dockMediaText, 12f, textScale)

        val iconPadding = dp((3.5f * iconScale).roundToInt())
        binding.topBar.topWifi.setPadding(iconPadding, iconPadding, iconPadding, iconPadding)
        binding.topBar.topBluetooth.setPadding(
            iconPadding,
            iconPadding,
            iconPadding,
            iconPadding
        )

        val signalPadding = dp((4f * iconScale).roundToInt())
        binding.topBar.topGps.setPadding(signalPadding, 0, signalPadding, 0)
        binding.topBar.topCellular.setPadding(signalPadding, 0, signalPadding, 0)

        setTextSize(binding.topBar.topDate, 12f, textScale)
        setTextSize(binding.topBar.topWeatherTemp, 11f, textScale)
        setTextSize(binding.topBar.topCruiseDistance, 14f, textScale)
        setTextSize(binding.topBar.topCruiseDistanceUnit, 12f, textScale)
//        setTextSize(binding.topBar.topTrafficDistance, 16f, textScale)
//        setTextSize(binding.topBar.topTrafficLeftCountdown, 15f, textScale)
//        setTextSize(binding.topBar.topTrafficStraightCountdown, 15f, textScale)
//        setTextSize(binding.topBar.topTrafficRightCountdown, 15f, textScale)
        setTextSize(binding.topBar.topSpeedValue, 14f, textScale)
        setTextSize(binding.topBar.topSpeedUnit, 12f, textScale)

        setTextSize(binding.topBar.topGpsLabel, 12f, iconScale)
        setTextSize(binding.topBar.topNetworkLabel, 12f, iconScale)
    }

    private fun resizeView(view: View, widthDp: Float, heightDp: Float, scale: Float) {
        val params = view.layoutParams ?: return
        params.width = dp((widthDp * scale).roundToInt())
        params.height = dp((heightDp * scale).roundToInt())
        view.layoutParams = params
    }

    private fun resizeHeight(view: View, heightDp: Float, scale: Float) {
        val params = view.layoutParams ?: return
        params.height = dp((heightDp * scale).roundToInt())
        view.layoutParams = params
    }

    private fun setLabelTopMargin(view: View, marginDp: Float, scale: Float) {
        val params = view.layoutParams as? FrameLayout.LayoutParams ?: return
        params.topMargin = dp((marginDp * scale).roundToInt())
        view.layoutParams = params
    }

    private fun setTextSize(view: TextView, baseSp: Float, scale: Float) {
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, baseSp * scale)
    }

    /** 显式选择“深色字体”时，即使调色板状态尚未刷新也按深色处理。 */
    private fun topBarUsesDarkText(): Boolean =
        topBarRightLightBackground ||
                preferences.topBarColorStyle == DesktopPreferences.TOP_BAR_STYLE_DARK

    private fun primaryColor(): Int = ContextCompat.getColor(
        activity,
        if (topBarUsesDarkText()) R.color.top_bar_black else R.color.top_bar_white
    )

    private fun inactiveColor(): Int = ContextCompat.getColor(
        activity,
        if (topBarUsesDarkText()) R.color.top_bar_black_seconde
        else R.color.top_bar_white_seconde
    )

    private fun openSettings(action: String) {
        runCatching { activity.startActivity(Intent(action)) }
            .onFailure {
                ToastUtils.show(
                    activity,
                    activity.getString(R.string.dock_toggle_failed)
                )
            }
    }

    private fun dp(value: Int): Int = DisplayUtils.dip2px(value.toFloat())
}

package com.sven.cardesk.ui.main

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.telephony.ServiceState
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.sven.cardesk.core.location.LocationProvider
import com.sven.cardesk.core.location.MySpeedMonitor
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.PerformanceMonitor
import com.sven.cardesk.core.trafficlight.TrafficLightManager
import com.sven.cardesk.core.trafficlight.TrafficLightUiState
import com.sven.cardesk.core.weather.WeatherInfo
import com.sven.cardesk.core.weather.WeatherRepository
import com.sven.cardesk.data.DesktopPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 桌面所有定时检测与刷新任务的总调度器。
 *
 * 所有周期任务（时间、连接状态、性能、电量、GPS、天气、红绿灯、车速、
 * 歌词轮播、视频背景磨砂刷新）都在同一个 HandlerThread 上执行，
 * 采样结果统一通过 [Listener] 回到主线程交给 Activity 刷新 UI。
 */
class DesktopMonitorManager(
    context: Context,
    private val listener: Listener
) {

    interface Listener {
        fun onClockChanged(time: String, date: String) = Unit
        fun onConnectivityChanged(status: ConnectivityStatus) = Unit
        fun onGpsChanged(status: GpsStatus) = Unit
        fun onPerformanceChanged(status: PerformanceStatus) = Unit
        fun onBatteryChanged(status: BatteryStatus) = Unit
        fun onWeatherChanged(weather: WeatherInfo?) = Unit
        fun onTrafficLightChanged(state: TrafficLightUiState) = Unit
        fun onSpeedChanged(speedKmh: Float, distanceKm: Double) = Unit
        fun onLyricTick() = Unit
        fun onVideoBackgroundTick() = Unit

        /** 定时检查护眼模式的日出 / 日落边界。 */
        fun onEyeCareTick() = Unit

        /** 没有播放中的媒体时无需每 250ms 唤醒主线程刷新歌词。 */
        fun shouldTickLyrics(): Boolean = true
    }

    private val appContext = context.applicationContext
    private val preferences = DesktopPreferences(appContext)
    private val performanceMonitor = PerformanceMonitor(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerThread = HandlerThread("DesktopMonitor").apply { start() }
    private val workerHandler = Handler(workerThread.looper)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("M月d日", Locale.CHINA)

    private val batteryManager by lazy {
        appContext.getSystemService(BatteryManager::class.java)
    }
    private val wifiManager by lazy {
        appContext.getSystemService(WifiManager::class.java)
    }
    private val bluetoothManager by lazy {
        appContext.getSystemService(BluetoothManager::class.java)
    }
    private val connectivityManager by lazy {
        appContext.getSystemService(ConnectivityManager::class.java)
    }
    private val locationManager by lazy {
        appContext.getSystemService(LocationManager::class.java)
    }
    private val telephonyManager by lazy {
        appContext.getSystemService(TelephonyManager::class.java)
    }

    @Volatile
    private var running = false

    private var currentCoordinates = LocationProvider.defaultLocation()
    private var lastWeather: WeatherInfo? = null
    private var weatherLoading = false
    private var lastGps: GpsStatus? = null
    private var lastClock: Pair<String, String>? = null
    private var lastConnectivity: ConnectivityStatus? = null
    private var lastPerformanceStatus: PerformanceStatus? = null
    private var lastBattery: BatteryStatus? = null
    private var gnssCallback: GnssStatus.Callback? = null
    private var weatherTask: Runnable? = null
    private var trafficPauseRunnable: Runnable? = null
    private var lastSpeedKmh = Float.NaN
    private var lastSpeedDistanceKm = Double.NaN
    private var trafficLightStarted = false

    private val speedListener = object : MySpeedMonitor.Listener {
        override fun onSpeedChanged(speedKmh: Float) {
            // 车速 / 总距离 / 红绿灯全部隐藏时不需要向界面推送数据。
            if (!shouldRefreshDrivingData) return
            val distance = TrafficLightManager.getDistanceKm()
            if (speedKmh == lastSpeedKmh && distance == lastSpeedDistanceKm) {
                return
            }
            lastSpeedKmh = speedKmh
            lastSpeedDistanceKm = distance
            if (needTrafficLightManager) {
                updateTrafficPolling(speedKmh)
            }
            workerHandler.post {
                notifyListener {
                    onSpeedChanged(speedKmh, distance)
                }
            }
        }
    }

    /** CPU / 内存 / 温度是否至少有一项需要显示。 */
    private val shouldRefreshPerformance: Boolean
        get() = preferences.topBarShowCpu || preferences.topBarShowMemory ||
                preferences.topBarShowTemperature

    /** 天气是否显示。 */
    private val shouldRefreshWeather: Boolean
        get() = preferences.topBarShowWeather

    /** 当前时速 / 总距离 / 红绿灯是否至少有一项需要显示。 */
    private val shouldRefreshDrivingData: Boolean
        get() = preferences.topBarShowSpeed || preferences.topBarShowDistance ||
                preferences.topBarShowTrafficLight

    /** 总距离来自红绿灯管理器，红绿灯或总距离显示时才需要启动它。 */
    private val needTrafficLightManager: Boolean
        get() = preferences.topBarShowDistance || preferences.topBarShowTrafficLight

    private val statusTask = object : Runnable {
        override fun run() {
            if (!running) return
            refreshStatus()
            reconcileOptionalTasks()
            val delay = if (preferences.topBarVisible) {
                STATUS_REFRESH_MS
            } else {
                STATUS_IDLE_REFRESH_MS
            }
            workerHandler.postDelayed(this, delay)
        }
    }

    private val lyricTask = object : Runnable {
        override fun run() {
            if (!running) return
            val active = listener.shouldTickLyrics()
            if (active) {
                notifyListener { onLyricTick() }
            }
            workerHandler.postDelayed(
                this,
                if (active) LYRIC_SYNC_INTERVAL_MS else LYRIC_IDLE_INTERVAL_MS
            )
        }
    }

    private val videoBackgroundTask = object : Runnable {
        override fun run() {
            if (!running) return
            if (preferences.backgroundType == DesktopPreferences.BackgroundType.VIDEO) {
                notifyListener { onVideoBackgroundTick() }
            }
            workerHandler.postDelayed(this, VIDEO_BACKGROUND_REFRESH_MS)
        }
    }

    /** 护眼模式按时段自动开关：每 30 秒检查一次日出 / 日落边界即可。 */
    private val eyeCareTask = object : Runnable {
        override fun run() {
            if (!running) return
            notifyListener { onEyeCareTick() }
            workerHandler.postDelayed(this, EYE_CARE_REFRESH_MS)
        }
    }

    /**
     * 按当前设置启停可选的周期任务。
     * 正常情况下页面恢复时 start() 会重新评估；这里兜底处理运行期间设置变化的情况。
     */
    private fun reconcileOptionalTasks() {
        if (shouldRefreshWeather) {
            if (weatherTask == null) scheduleWeather(0L)
        } else {
            weatherTask?.let { workerHandler.removeCallbacks(it) }
            weatherTask = null
        }

        if (needTrafficLightManager) {
            TrafficLightManager.setLightPollingEnabled(preferences.topBarShowTrafficLight)
            if (!trafficLightStarted) {
                startTrafficLightUpdates()
            }
        } else if (trafficLightStarted) {
            trafficPauseRunnable?.let { workerHandler.removeCallbacks(it) }
            trafficPauseRunnable = null
            TrafficLightManager.stop()
            trafficLightStarted = false
        }
    }

    /** 车辆停车 60 秒后暂停红绿灯轮询；行驶时立即恢复。红灯短停不会暂停。 */
    private fun updateTrafficPolling(speedKmh: Float) {
        if (speedKmh > TRAFFIC_MOVING_SPEED_KMH) {
            trafficPauseRunnable?.let { workerHandler.removeCallbacks(it) }
            trafficPauseRunnable = null
            TrafficLightManager.setVehicleMoving(true)
            return
        }
        if (trafficPauseRunnable != null) return
        val runnable = Runnable {
            trafficPauseRunnable = null
            TrafficLightManager.setVehicleMoving(false)
        }
        trafficPauseRunnable = runnable
        workerHandler.postDelayed(runnable, TRAFFIC_POLL_PAUSE_DELAY_MS)
    }

    fun start() {
        workerHandler.post {
            if (running) return@post
            running = true
            AppLog.logI("DesktopMonitorManager 启动统一定时任务线程")

            refreshStatus()
            workerHandler.postDelayed(statusTask, STATUS_REFRESH_MS)

            startGnssUpdates()
            if (needTrafficLightManager) {
                TrafficLightManager.setLightPollingEnabled(preferences.topBarShowTrafficLight)
                startTrafficLightUpdates()
            }
            MySpeedMonitor.start(appContext)
            MySpeedMonitor.addListener(speedListener)
            if (needTrafficLightManager) {
                updateTrafficPolling(MySpeedMonitor.currentSpeedKmh)
            }
            if (shouldRefreshDrivingData) {
                notifyListener {
                    onSpeedChanged(
                        MySpeedMonitor.currentSpeedKmh,
                        TrafficLightManager.getDistanceKm()
                    )
                }
            }

            workerHandler.postDelayed(lyricTask, LYRIC_SYNC_INTERVAL_MS)
            workerHandler.postDelayed(videoBackgroundTask, VIDEO_BACKGROUND_REFRESH_MS)
            workerHandler.postDelayed(eyeCareTask, EYE_CARE_REFRESH_MS)
            if (shouldRefreshWeather) {
                requestCurrentLocation()
                scheduleWeather(0L)
            }
        }
    }

    fun stop() {
        workerHandler.post {
            if (!running) return@post
            running = false
            AppLog.logI("DesktopMonitorManager 停止统一定时任务线程")
            weatherTask?.let { workerHandler.removeCallbacks(it) }
            weatherTask = null
            trafficPauseRunnable?.let { workerHandler.removeCallbacks(it) }
            trafficPauseRunnable = null
            weatherLoading = false
            workerHandler.removeCallbacks(statusTask)
            workerHandler.removeCallbacks(lyricTask)
            workerHandler.removeCallbacks(videoBackgroundTask)
            workerHandler.removeCallbacks(eyeCareTask)
            stopGnssUpdates()
            MySpeedMonitor.removeListener(speedListener)
            TrafficLightManager.stop()
            trafficLightStarted = false
        }
    }

    fun release() {
        stop()
        ioScope.cancel()
        workerHandler.post {
            TrafficLightManager.release()
            workerThread.quitSafely()
        }
    }

    /** 权限授予 / 页面恢复后立即刷新所有数据。 */
    fun refreshAll() {
        workerHandler.post {
            if (!running) return@post
            refreshStatus()
            startGnssUpdates()
            if (needTrafficLightManager) {
                TrafficLightManager.setLightPollingEnabled(preferences.topBarShowTrafficLight)
                startTrafficLightUpdates()
            }
            MySpeedMonitor.start(appContext)
            if (shouldRefreshWeather) {
                requestCurrentLocation()
                scheduleWeather(0L)
            }
        }
    }

    // ------------------------------------------------------------ 状态 / 性能 / 电量

    private fun refreshStatus() {
        // 标题栏隐藏时这些数据没有展示位置，停止采样可减少 CPU 与系统服务调用。
        if (!preferences.topBarVisible) return
        val now = Date()
        val time = clockFormat.format(now)
        // 日期默认不显示，隐藏时不做格式化。
        val date = if (preferences.topBarShowDate) dateFormat.format(now) else ""
        val connectivity = readConnectivity()
        val performanceEnabled = shouldRefreshPerformance
        val performanceStatus = if (performanceEnabled) {
            val performance = performanceMonitor.sample()
            PerformanceStatus(
                cpuPercent = performance.cpuPercent,
                memoryPercent = performance.memoryPercent,
                temperatureC = performance.temperatureC?.roundToInt()?.coerceIn(0, 100)
            )
        } else {
            lastPerformanceStatus
        }
        val battery = readBattery()

        val clock = time to date
        val clockChanged = clock != lastClock
        val connectivityChanged = connectivity != lastConnectivity
        val performanceChanged =
            performanceEnabled && performanceStatus != lastPerformanceStatus
        val batteryChanged = battery != lastBattery
        if (!clockChanged && !connectivityChanged &&
            !performanceChanged && !batteryChanged
        ) {
            return
        }
        lastClock = clock
        lastConnectivity = connectivity
        if (performanceEnabled) {
            lastPerformanceStatus = performanceStatus
        }
        lastBattery = battery

        notifyListener {
            if (clockChanged) onClockChanged(time, date)
            if (connectivityChanged) onConnectivityChanged(connectivity)
            if (performanceChanged) onPerformanceChanged(performanceStatus ?: PerformanceStatus())
            if (batteryChanged) onBatteryChanged(battery)
        }
    }

    private fun readConnectivity(): ConnectivityStatus {
        val wifi = wifiManager
        val wifiEnabled = runCatching { wifi?.isWifiEnabled == true }.getOrDefault(false)
        val wifiInfo = runCatching { wifi?.connectionInfo }.getOrNull()
        val wifiLinkConnected = wifiEnabled && wifiInfo != null &&
                (wifiInfo.networkId != -1 ||
                        wifiInfo.supplicantState == SupplicantState.COMPLETED) &&
                wifiInfo.rssi < 0
        val wifiConnected = isWifiConnected(wifiEnabled) || wifiLinkConnected
        val wifiLevel = if (wifiConnected) readWifiLevel(wifi, wifiInfo) else 0

        val adapter = runCatching { bluetoothManager?.adapter }.getOrNull()
        val bluetoothEnabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
        val bluetoothConnected = isBluetoothConnected(adapter, bluetoothEnabled)

        val manager = telephonyManager
        val permissionGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        val serviceState = if (manager != null && permissionGranted) {
            runCatching { manager.serviceState }.getOrNull()
        } else {
            null
        }
        val inService = serviceState?.state == ServiceState.STATE_IN_SERVICE
        val cellularLevel = if (inService) {
            runCatching { manager?.signalStrength?.level ?: 0 }.getOrDefault(0)
        } else {
            0
        }
        val cellularAvailable = manager != null && permissionGranted

        return ConnectivityStatus(
            wifiAvailable = wifi != null,
            wifiConnected = wifiConnected,
            wifiLevel = wifiLevel,
            bluetoothAvailable = adapter != null,
            bluetoothConnected = bluetoothConnected,
            cellularAvailable = cellularAvailable,
            cellularActive = cellularAvailable && inService && cellularLevel > 0,
            cellularLevel = cellularLevel.coerceIn(0, 4)
        )
    }

    private fun isWifiConnected(wifiEnabled: Boolean): Boolean {
        if (!wifiEnabled) return false
        val manager = connectivityManager ?: return true
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    @Suppress("DEPRECATION")
    private fun readWifiLevel(
        wifi: WifiManager?,
        wifiInfo: android.net.wifi.WifiInfo? = null
    ): Int {
        val manager = wifi ?: return 0
        val info = wifiInfo ?: runCatching { manager.connectionInfo }.getOrNull() ?: return 0
        val rssi = info.rssi
        if (rssi >= 0 || rssi <= -127) return 0
        return runCatching {
            WifiManager.calculateSignalLevel(rssi, WIFI_LEVEL_COUNT) + 1
        }.getOrDefault(1).coerceIn(1, WIFI_LEVEL_COUNT)
    }

    private fun isBluetoothConnected(adapter: BluetoothAdapter?, enabled: Boolean): Boolean {
        if (!enabled) return false
        val target = adapter ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        val profiles = intArrayOf(
            BluetoothProfile.HEADSET,
            BluetoothProfile.A2DP,
            BluetoothProfile.GATT,
            BluetoothProfile.GATT_SERVER
        )
        return runCatching {
            profiles.any { profile ->
                runCatching { target.getProfileConnectionState(profile) }.getOrNull() ==
                        BluetoothProfile.STATE_CONNECTED
            }
        }.getOrDefault(true)
    }

    private fun readBattery(): BatteryStatus {
        var level = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (level !in 0..100) {
            val batteryIntent = runCatching {
                appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull()
            val rawLevel = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            level = if (rawLevel >= 0 && scale > 0) rawLevel * 100 / scale else 0
        }
        val status = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL ||
                (status < 0 && batteryManager?.isCharging == true)
        return BatteryStatus(level.coerceIn(0, 100), charging)
    }

    // ------------------------------------------------------------ GPS

    private fun startGnssUpdates() {
        if (gnssCallback != null) return
        val manager = locationManager
        if (manager == null || ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            publishGps(GpsStatus())
            return
        }
        val callback = object : GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(status: GnssStatus) {
                updateGpsFromStatus(status)
            }

            override fun onStopped() {
                publishGps(GpsStatus())
            }
        }
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                manager.registerGnssStatusCallback(callback, workerHandler)
            } else {
                manager.registerGnssStatusCallback(callback)
            }
        }.onFailure {
            AppLog.logW("DesktopMonitorManager 注册 GPS 状态监听失败：${it.message}")
        }.isSuccess
        if (!registered) {
            publishGps(GpsStatus())
            return
        }
        gnssCallback = callback
        publishGps(GpsStatus())
    }

    private fun stopGnssUpdates() {
        val callback = gnssCallback ?: return
        gnssCallback = null
        runCatching { locationManager?.unregisterGnssStatusCallback(callback) }
    }

    private fun updateGpsFromStatus(status: GnssStatus) {
        var usedInFix = 0
        var cn0Sum = 0f
        for (index in 0 until status.satelliteCount) {
            if (status.usedInFix(index)) {
                usedInFix++
                cn0Sum += status.getCn0DbHz(index)
            }
        }
        val averageCn0 = if (usedInFix > 0) cn0Sum / usedInFix else 0f
        val level = when {
            usedInFix >= 8 && averageCn0 >= 30f -> 5
            usedInFix >= 6 && averageCn0 >= 26f -> 4
            usedInFix >= 5 && averageCn0 >= 22f -> 3
            usedInFix >= 4 && averageCn0 >= 18f -> 2
            usedInFix >= 2 -> 1
            else -> 0
        }
        val providerEnabled = runCatching {
            locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true
        }.getOrDefault(false)
        val normal = providerEnabled && usedInFix >= 4 && averageCn0 >= 18f
        publishGps(GpsStatus(level.coerceIn(0, 5), normal))
    }

    private fun publishGps(status: GpsStatus) {
        if (status == lastGps) return
        lastGps = status
        notifyListener { onGpsChanged(status) }
    }
    // ------------------------------------------------------------ 天气

    private fun requestCurrentLocation() {
        LocationProvider.requestCurrent(appContext) { coordinates ->
            if (coordinates != null) {
                workerHandler.post {
                    currentCoordinates = coordinates
                    scheduleWeather(0L)
                }
            } else {
                AppLog.logW("DesktopMonitorManager 未能获取当前位置，使用默认位置")
            }
        }
    }

    private fun scheduleWeather(delayMs: Long) {
        if (!running || !shouldRefreshWeather) return
        weatherTask?.let { workerHandler.removeCallbacks(it) }
        val task = Runnable { fetchWeather() }
        weatherTask = task
        workerHandler.postDelayed(task, delayMs)
    }

    private fun fetchWeather() {
        if (!running || weatherLoading || !shouldRefreshWeather) return
        weatherLoading = true
        LocationProvider.getLastKnown(appContext)?.let { currentCoordinates = it }
        val latitude = currentCoordinates.latitude
        val longitude = currentCoordinates.longitude
        ioScope.launch {
            val weather = WeatherRepository.fetchCurrent(appContext, latitude, longitude)
            workerHandler.post {
                weatherLoading = false
                if (!running || !shouldRefreshWeather) return@post
                if (weather != null) {
                    lastWeather = weather
                    notifyListener { onWeatherChanged(weather) }
                    scheduleWeather(WEATHER_REFRESH_MS)
                } else {
                    if (lastWeather == null) {
                        notifyListener { onWeatherChanged(null) }
                    }
                    scheduleWeather(WEATHER_RETRY_MS)
                }
            }
        }
    }

    // ------------------------------------------------------------ 红绿灯

    private fun startTrafficLightUpdates() {
        trafficLightStarted = true
        TrafficLightManager.start(appContext, workerHandler) { state ->
            workerHandler.post {
                notifyListener { onTrafficLightChanged(state) }
            }
        }
    }

    // ------------------------------------------------------------ 回调

    private fun notifyListener(block: Listener.() -> Unit) {
        mainHandler.post {
            if (running) listener.block()
        }
    }

    private companion object {
        const val STATUS_REFRESH_MS = 5_000L
        const val STATUS_IDLE_REFRESH_MS = 10_000L
        const val WEATHER_REFRESH_MS = 10 * 60 * 1000L
        const val WEATHER_RETRY_MS = 60_000L
        const val LYRIC_SYNC_INTERVAL_MS = 250L
        const val LYRIC_IDLE_INTERVAL_MS = 1_500L
        const val VIDEO_BACKGROUND_REFRESH_MS = 5_000L
        const val EYE_CARE_REFRESH_MS = 30_000L
        const val WIFI_LEVEL_COUNT = 4
        const val TRAFFIC_MOVING_SPEED_KMH = 3f
        const val TRAFFIC_POLL_PAUSE_DELAY_MS = 180_000L
    }
}

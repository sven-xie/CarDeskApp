package com.sven.cardesk.core.trafficlight

import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.os.Handler
import android.os.Looper
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.utils.DeviceIdUtil
import com.xlsyn.light.LightHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.pow

/**
 * 红绿灯领航管理器。
 *
 * 功能参考 CarPhoneExtention 的 trafficlight 模块：
 * 1. 从服务端配置读取 native SDK 授权 key；
 * 2. 调用 activeTraffic 获取/续期 deviceId；
 * 3. 初始化 native SDK，持续上报 GPS 位置；
 * 4. 每 500ms 读取红绿灯灯态，交给首页顶部标题栏展示。
 */
object TrafficLightManager {

    private const val POLL_INTERVAL_MS = 1_000L
    private const val LOCATION_INTERVAL_MS = 1_000L
    private const val TRAFFIC_LIGHT_APP_KEY = "tnQGjhr6EmPD51ufPZmt4iqa"
    private const val ACTIVATE_AHEAD_MS = 29L * 24L * 60L * 60L * 1000L
    private const val MIN_LOCATION_UPDATE_COUNT = 4

    private val mainHandler = Handler(Looper.getMainLooper())
    private val distanceCalculator = DistanceCalculator()

    @Volatile
    private var started = false

    @Volatile
    private var initialized = false

    /** 车辆是否在行驶；停车时暂停 500/1000ms 轮询，降低驻车功耗。 */
    @Volatile
    private var vehicleMoving = true

    /**
     * 是否轮询红绿灯灯态。
     * 顶部状态栏隐藏红绿灯后仍可能需要累计巡航里程，此时只保留定位与里程计算，
     * 关闭 native 灯态轮询以降低功耗。
     */
    @Volatile
    private var lightPollingEnabled = true

    @Volatile
    private var locationUpdateCount = 0

    @Volatile
    private var lastState = TrafficLightUiState()

    private var appContext: Context? = null

    @Volatile
    private var listener: ((TrafficLightUiState) -> Unit)? = null

    /** 上一次已分发到 UI 的状态，用于过滤 500ms 轮询产生的重复回调。 */
    @Volatile
    private var lastPublishedState: TrafficLightUiState? = null

    private var sessionJob: Job? = null
    private var pollThread: Thread? = null
    private var pollHandler: Handler? = null
    private var pollRunnable: Runnable? = null
    private var locationListener: LocationListener? = null

    @Synchronized
    fun start(
        context: Context,
        pollHandler: Handler? = null,
        onState: (TrafficLightUiState) -> Unit
    ) {
        appContext = context.applicationContext
        listener = onState
        this.pollHandler = pollHandler
        started = true
        lastPublishedState = null
        publish(lastState)

        if (initialized) {
            // 驻车状态下不恢复轮询，等车辆行驶后由 setVehicleMoving(true) 恢复。
            if (vehicleMoving && lightPollingEnabled) startPolling()
            return
        }
        if (sessionJob?.isActive == true) return

        sessionJob = CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            prepareAndStart()
        }
    }

    @Synchronized
    fun stop() {
        started = false
        listener = null
        lastPublishedState = null
        sessionJob?.cancel()
        sessionJob = null
        stopPolling()
        pollHandler = null
//        stopLocationUpdates()
    }

    /**
     * 车辆行驶状态变化：停车时停止 1 秒轮询，行驶后恢复。
     * 由 DesktopMonitorManager 根据车速调用；停车超过 60 秒才暂停，避免红灯时冻结倒计时。
     */
    @Synchronized
    fun setVehicleMoving(moving: Boolean) {
        if (vehicleMoving == moving) return
        vehicleMoving = moving
        if (!started || !initialized) return
        if (moving) {
            if (lightPollingEnabled) startPolling()
        } else {
            stopPolling()
        }
        AppLog.logI("TrafficLightManager 车辆状态 moving=$moving")
    }

    /** 是否轮询红绿灯灯态；关闭后仍可通过定位累计巡航里程。 */
    @Synchronized
    fun setLightPollingEnabled(enabled: Boolean) {
        if (lightPollingEnabled == enabled) return
        lightPollingEnabled = enabled
        if (!started || !initialized) return
        if (enabled && vehicleMoving) {
            startPolling()
        } else {
            stopPolling()
        }
        AppLog.logI("TrafficLightManager 灯态轮询 enabled=$enabled")
    }

    /**
     * 进程内真正释放 native 资源。Activity 销毁时调用。
     */
    @Synchronized
    fun release() {
        stop()
        if (initialized) {
            runCatching { LightHandler.getInstance().nativeDestroy() }
                .onFailure { AppLog.logW("TrafficLightManager 释放 native 失败：${it.message}") }
            initialized = false
        }
        distanceCalculator.reset()
        locationUpdateCount = 0
        lastState = TrafficLightUiState()
    }

    private suspend fun prepareAndStart() {
        val context = appContext ?: return
        val preferences = DesktopPreferences(context)

        val trafficLightKey = TRAFFIC_LIGHT_APP_KEY
        var deviceId = preferences.trafficLightDeviceId
        var expireTime = preferences.trafficLightExpireTime

        val now = System.currentTimeMillis()
        if (deviceId <= 0L || expireTime - now < ACTIVATE_AHEAD_MS) {
            val deviceUUID = DeviceIdUtil.getAndroidId()
            val activeData = TrafficLightRepository.activate(deviceUUID)
            if (activeData != null) {
                deviceId = activeData.deviceId
                expireTime = activeData.expireTime
                preferences.trafficLightDeviceId = deviceId
                preferences.trafficLightExpireTime = expireTime
            }
        }

        if (trafficLightKey.isBlank() || deviceId <= 0L) {
            AppLog.logW(
                "TrafficLightManager 红绿灯服务不可用：" +
                        "keyEmpty=${trafficLightKey.isBlank()} deviceId=$deviceId"
            )
            resetToUnavailable()
            return
        }

        if (!started) return
        initializeNative(trafficLightKey, deviceId)
    }

    @Synchronized
    private fun initializeNative(trafficLightKey: String, deviceId: Long) {
        if (initialized) return
        val result = runCatching {
            AppLog.logI(
                "TrafficLightManager native 版本：" +
                        LightHandler.getInstance().nativeGetVersion()
            )
            LightHandler.getInstance().nativeInit(trafficLightKey, deviceId, 1, 2000, "")
        }.onFailure {
            AppLog.logE("TrafficLightManager nativeInit 异常", it)
        }.getOrDefault(false)

        AppLog.logI("TrafficLightManager nativeInit 结果：$result")
        if (!result) {
            resetToUnavailable()
            return
        }

        runCatching { LightHandler.getInstance().nativeSetTTSLevel(2) }
        initialized = true
        if (started && vehicleMoving && lightPollingEnabled) {
//            startLocationUpdates()
            startPolling()
            lastState = lastState.copy(active = true)
            publish(lastState)
        }
    }

    private fun resetToUnavailable() {
        lastState = TrafficLightUiState(active = false)
        publish(lastState)
    }

//    @Synchronized
//    private fun startLocationUpdates() {
//        if (locationListener != null) return
//        val context = appContext ?: return
//        if (!LocationProvider.hasPermission(context)) {
//            AppLog.w("TrafficLightManager 缺少定位权限，暂停红绿灯位置上报")
//            return
//        }
//        val manager = context.getSystemService(LocationManager::class.java) ?: return
//        val provider = when {
//            runCatching { manager.isProviderEnabled(LocationManager.GPS_PROVIDER) }
//                .getOrDefault(false) -> LocationManager.GPS_PROVIDER
//
//            runCatching { manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }
//                .getOrDefault(false) -> LocationManager.NETWORK_PROVIDER
//
//            else -> {
//                AppLog.w("TrafficLightManager 没有可用的定位提供者")
//                return
//            }
//        }
//
//        val callback = object : LocationListener {
//            override fun onLocationChanged(location: Location) {
//                onLocationChangedInternal(location)
//            }
//
//            override fun onProviderEnabled(provider: String) = Unit
//
//            override fun onProviderDisabled(provider: String) = Unit
//
//            @Deprecated("Deprecated in Java")
//            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
//        }
//
//        val registered = runCatching {
//            manager.requestLocationUpdates(
//                provider,
//                LOCATION_INTERVAL_MS,
//                0f,
//                callback,
//                Looper.getMainLooper()
//            )
//        }.onFailure {
//            AppLog.w("TrafficLightManager 注册定位失败：${it.message}")
//        }.isSuccess
//        if (registered) {
//            locationListener = callback
//            AppLog.i("TrafficLightManager 开始上报定位：$provider")
//        }
//    }

//    @Synchronized
//    private fun stopLocationUpdates() {
//        val callback = locationListener ?: return
//        locationListener = null
//        runCatching {
//            appContext?.getSystemService(LocationManager::class.java)
//                ?.removeUpdates(callback)
//        }
//    }

    fun onLocationChangedInternal(location: Location) {
        if (!initialized || !vehicleMoving) {
            return
        }
        locationUpdateCount++
        val longitude = (location.longitude * 10.0.pow(7.0)).toInt()
        val latitude = (location.latitude * 10.0.pow(7.0)).toInt()
        runCatching {
            LightHandler.getInstance().nativeUpdateGeoPos(
                location.time,
                longitude,
                latitude,
                location.bearing.toInt(),
                (location.speed * 3.6f).toInt(),
                location.accuracy.toInt(),
                location.altitude.toInt()
            )
        }.onFailure {
            AppLog.logW("TrafficLightManager 更新定位失败：${it.message}")
        }
        distanceCalculator.update(location)
    }

    @Synchronized
    private fun startPolling() {
        if (!started || !initialized || !lightPollingEnabled) return
        val handler = pollHandler
        if (handler != null) {
            if (pollRunnable != null) return
            val runnable = object : Runnable {
                override fun run() {
                    if (!started || !initialized) return
                    pollOnce()
                    handler.postDelayed(this, POLL_INTERVAL_MS)
                }
            }
            pollRunnable = runnable
            handler.post(runnable)
            AppLog.logW("TrafficLightManager startPolling on handler")
            return
        }
        if (pollThread != null) return
        val thread = Thread({ pollLoop() }, "TrafficLightPoller")
        pollThread = thread
        thread.start()
        AppLog.logW("TrafficLightManager startPolling start")
    }

    @Synchronized
    private fun stopPolling() {
        pollRunnable?.let { runnable ->
            pollHandler?.removeCallbacks(runnable)
        }
        pollRunnable = null
        pollThread?.interrupt()
        pollThread = null
    }

    private fun pollLoop() {
        while (started && initialized && !Thread.currentThread().isInterrupted) {
            pollOnce()
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (interrupted: InterruptedException) {
                break
            }
        }
    }

    private fun pollOnce() {
        val state = if (locationUpdateCount >= MIN_LOCATION_UPDATE_COUNT) {
            runCatching { readLightState() }
                .onFailure { AppLog.logW("TrafficLightManager 读取灯态失败：${it.message}") }
                .getOrNull()
        } else {
            null
        }
        val nextState = (state ?: lastState).copy(
            distanceKm = distanceCalculator.getDistanceKm()
        )
        lastState = nextState
        publish(nextState)
    }

    private fun readLightState(): TrafficLightUiState {
        val result = LightHandler.getInstance().nativeGetLightInfo()
            ?: return TrafficLightUiState(
                distanceKm = distanceCalculator.getDistanceKm(),
                active = false
            )
        val currentTimeMillis = System.currentTimeMillis()
        var distanceMeters = -1
        var left = TrafficLightSignal()
        var straight = TrafficLightSignal()
        var right = TrafficLightSignal()

        val crossTlis = result.crossTlis
        if (result.status == 0 && crossTlis != null) {
            for (crossTli in crossTlis) {
                val phases = crossTli.phases
                if ((crossTli.lon == 0 && crossTli.lat == 0) ||
                    crossTli.lightType <= 0 ||
                    phases.isNullOrEmpty()
                ) {
                    continue
                }
                distanceMeters = crossTli.dist
                for (phase in phases) {
                    val signal = TrafficLightSignal(
                        state = phase.curState,
                        remainingSeconds = ceil(
                            (phase.curEndTime - currentTimeMillis + 999) / 1000.0
                        ).toInt().coerceAtLeast(0)
                    )
                    when (phase.flowDir) {
                        1 -> left = signal
                        2 -> straight = signal
                        3 -> right = signal
                    }
                }
                break
            }
        }

        return TrafficLightUiState(
            distanceKm = distanceCalculator.getDistanceKm(),
            distanceMeters = distanceMeters,
            left = left,
            straight = straight,
            right = right,
            active = result.status == 0
        )
    }

    private fun publish(state: TrafficLightUiState) {
        if (state == lastPublishedState) return
        lastPublishedState = state
        mainHandler.post {
            if (!started) return@post
            listener?.invoke(state)
        }
    }

    fun getDistanceKm(): Double {
        return distanceCalculator.getDistanceKm()
    }

    /**
     * 与 CarPhoneExtention 一致的巡航里程计算：
     * 过滤 GPS 精度差、时间异常、跳点与低速漂移。
     */
    private class DistanceCalculator {

        private var lastLocation: Location? = null

        @Volatile
        private var totalDistance = 0.0

        fun update(location: Location) {
            val last = lastLocation
            if (last == null) {
                lastLocation = Location(location)
                return
            }
            if (location.accuracy > 30f) return

            val dt = location.time - last.time
            if (dt <= 0) return

            val distance = last.distanceTo(location).toDouble()
            val speed = location.speed.toDouble()
            val maxDistance = maxOf(speed * (dt / 1000.0) * 2.5, 100.0)
            if (distance > maxDistance) return

            if (speed < 1.0 && distance < 10.0) {
                lastLocation = Location(location)
                return
            }
            totalDistance += distance
            lastLocation = Location(location)
        }

        fun getDistanceKm(): Double = totalDistance / 1000.0

        fun reset() {
            lastLocation = null
            totalDistance = 0.0
        }
    }
}

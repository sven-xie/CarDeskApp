package com.sven.cardesk.core.trafficlight

import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.core.location.LocationProvider
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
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

    private const val POLL_INTERVAL_MS = 500L
    private const val LOCATION_INTERVAL_MS = 1_000L
    private const val ACTIVATE_AHEAD_MS = 29L * 24L * 60L * 60L * 1000L
    private const val MIN_LOCATION_UPDATE_COUNT = 4

    private val mainHandler = Handler(Looper.getMainLooper())
    private val distanceCalculator = DistanceCalculator()

    @Volatile
    private var started = false

    @Volatile
    private var initialized = false

    @Volatile
    private var locationUpdateCount = 0

    @Volatile
    private var lastState = TrafficLightUiState()

    private var appContext: Context? = null

    @Volatile
    private var listener: ((TrafficLightUiState) -> Unit)? = null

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
        publish(lastState)

        if (initialized) {
//            startLocationUpdates()
            startPolling()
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
        sessionJob?.cancel()
        sessionJob = null
        stopPolling()
//        stopLocationUpdates()
    }

    /**
     * 进程内真正释放 native 资源。Activity 销毁时调用。
     */
    @Synchronized
    fun release() {
        stop()
        if (initialized) {
            runCatching { LightHandler.getInstance().nativeDestroy() }
                .onFailure { AppLog.w("TrafficLightManager 释放 native 失败：${it.message}") }
            initialized = false
        }
        distanceCalculator.reset()
        locationUpdateCount = 0
        lastState = TrafficLightUiState()
    }

    private suspend fun prepareAndStart() {
        val context = appContext ?: return
        val preferences = DesktopPreferences(context)

        var trafficLightKey = preferences.trafficLightKey
        var deviceId = preferences.trafficLightDeviceId
        var expireTime = preferences.trafficLightExpireTime

        val config = runCatching { TrafficLightRepository.loadConfig() }.getOrNull()
        val remoteKey = config?.trafficLight?.trim().orEmpty()
        if (remoteKey.isNotEmpty()) {
            trafficLightKey = remoteKey
            preferences.trafficLightKey = remoteKey
        } else if (trafficLightKey.isBlank()) {
            AppLog.w("TrafficLightManager 服务端未配置红绿灯授权 key")
        }

        val now = System.currentTimeMillis()
        if (deviceId <= 0L || expireTime - now < ACTIVATE_AHEAD_MS) {
            val userName = LoginStore.userName(context)
            if (userName.isNullOrBlank()) {
                AppLog.w("TrafficLightManager 未登录，跳过红绿灯服务激活")
            } else {
                val activeData = TrafficLightRepository.activate(
                    userName,
                    LoginStore.token(context)
                )
                if (activeData != null) {
                    deviceId = activeData.deviceId
                    expireTime = activeData.expireTime
                    preferences.trafficLightDeviceId = deviceId
                    preferences.trafficLightExpireTime = expireTime
                }
            }
        }

        if (trafficLightKey.isBlank() || deviceId <= 0L) {
            AppLog.w(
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
            AppLog.i(
                "TrafficLightManager native 版本：" +
                        LightHandler.getInstance().nativeGetVersion()
            )
            LightHandler.getInstance().nativeInit(trafficLightKey, deviceId, 1, 2000, "")
        }.onFailure {
            AppLog.e("TrafficLightManager nativeInit 异常", it)
        }.getOrDefault(false)

        AppLog.i("TrafficLightManager nativeInit 结果：$result")
        if (!result) {
            resetToUnavailable()
            return
        }

        runCatching { LightHandler.getInstance().nativeSetTTSLevel(2) }
        initialized = true
        if (started) {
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
        if (!initialized) {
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
            AppLog.w("TrafficLightManager 更新定位失败：${it.message}")
        }
        distanceCalculator.update(location)
    }

    @Synchronized
    private fun startPolling() {
        if (!started || !initialized) return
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
            AppLog.w("TrafficLightManager startPolling on handler")
            return
        }
        if (pollThread != null) return
        val thread = Thread({ pollLoop() }, "TrafficLightPoller")
        pollThread = thread
        thread.start()
        AppLog.w("TrafficLightManager startPolling start")
    }

    @Synchronized
    private fun stopPolling() {
        pollRunnable?.let { runnable ->
            pollHandler?.removeCallbacks(runnable)
        }
        pollRunnable = null
        pollHandler = null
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
                .onFailure { AppLog.w("TrafficLightManager 读取灯态失败：${it.message}") }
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
            left = left,
            straight = straight,
            right = right,
            active = result.status == 0
        )
    }

    private fun publish(state: TrafficLightUiState) {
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

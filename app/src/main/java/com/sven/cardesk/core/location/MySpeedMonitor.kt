package com.sven.cardesk.core.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.privacy.PrivacyConsent
import com.sven.cardesk.core.trafficlight.TrafficLightManager
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.OrderAssistantNewOrderWarnEvent
import com.sven.cardesk.orderassistant.OrderAccessibilityHelper
import com.sven.cardesk.utils.Utils
import org.greenrobot.eventbus.EventBus
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 全局车速检测。
 *
 * 通过 GPS 实时获取车速，并维护停车状态：
 * - 车速持续为 0（≤ [PARKED_SPEED_THRESHOLD_KMH]）达到 [PARKED_DURATION_MS]
 *   后，自动打开 `orderAssistantNewOrderTts`，让司机休息时也不会错过来单语音；
 * - 每次停车只自动开启一次，车辆重新行驶后重置；
 * - 可在任意位置读取 [currentSpeedKmh] / [isParked] / [getParkedDurationMs]。
 *
 * 参考 CarPhoneExtention 的 MySpeedMonitor。
 */
object MySpeedMonitor : LocationListener {

    private const val TAG = "MySpeedMonitor"
    private const val UPDATE_INTERVAL_MS = 1_000L
    private const val PARKED_SPEED_THRESHOLD_KMH = 1.0f
    private const val MOVING_SPEED_THRESHOLD_KMH = 3.0f
    private const val PARKED_DURATION_MS = 5 * 60 * 1_000L

    /** 车速 / 停车状态监听。 */
    interface Listener {
        fun onSpeedChanged(speedKmh: Float, distanceKm: Double) = Unit

        /** 停车达到阈值并已自动开启来单语音提示。 */
        fun onParkedTimeout() = Unit
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val preferences by lazy { DesktopPreferences(Utils.getContext()) }

    private var appContext: Context? = null
    private var locationManager: LocationManager? = null
    private var activeProvider: String? = null

    @Volatile
    var currentSpeedKmh: Float = 0f
        private set

    /** 本次停车开始时间；0 表示正在行驶或尚未开始检测。 */
    @Volatile
    private var parkedSince = 0L

    @Volatile
    private var parkedNotified = false

    fun isParked(): Boolean = parkedSince > 0L

    /** 当前已停车时长（毫秒）；行驶中返回 0。 */
    fun getParkedDurationMs(): Long {
        val since = parkedSince
        if (since <= 0L) return 0L
        return (SystemClock.elapsedRealtime() - since).coerceAtLeast(0L)
    }

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /**
     * 开始监听车速；重复调用无副作用。
     * 如果没有定位权限或 GPS provider 不可用，会在日志中提示并等待下次调用重试。
     */
    @SuppressLint("MissingPermission")
    fun start(context: Context) {
        val application = context.applicationContext
        if (!PrivacyConsent.canInitialize(application, TAG)) return
        appContext = application
        if (locationManager != null) return
        if (!LocationProvider.hasPermission(application)) {
            AppLog.logW("$TAG 缺少定位权限，暂不启动车速检测")
            return
        }
        val manager = application.getSystemService(LocationManager::class.java)
        if (manager == null) {
            AppLog.logW("$TAG 定位服务不可用")
            return
        }
        if (!manager.allProviders.contains(LocationManager.GPS_PROVIDER)) {
            AppLog.logW("$TAG 设备没有 GPS_PROVIDER，无法检测车速")
            return
        }
        runCatching {
            manager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                UPDATE_INTERVAL_MS,
                0f,
                this,
                Looper.getMainLooper()
            )
            locationManager = manager
            activeProvider = LocationManager.GPS_PROVIDER
            AppLog.logI("$TAG 车速检测启动 interval=${UPDATE_INTERVAL_MS}ms")
        }.onFailure {
            AppLog.logW("$TAG 启动车速检测失败：$it")
        }
    }

    fun stop() {
        val manager = locationManager ?: return
        runCatching { manager.removeUpdates(this) }
        locationManager = null
        activeProvider = null
        resetParking()
        AppLog.logI("$TAG 车速检测停止")
    }

    // ---------------------------------------------------------------- LocationListener

    override fun onLocationChanged(location: Location) {
        // GPS 速度单位是 m/s，转换为 km/h。
        val speedKmh = (location.speed * 3.6f).coerceAtLeast(0f)
        TrafficLightManager.onLocationChangedInternal(location)
        val distanceKm = TrafficLightManager.getDistanceKm()
        handleSpeed(speedKmh, distanceKm)
    }

    @Deprecated("Deprecated in Java", ReplaceWith("Unit"))
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    override fun onProviderEnabled(provider: String) {
        AppLog.logI("$TAG provider 可用 provider=$provider")
    }

    override fun onProviderDisabled(provider: String) {
        AppLog.logI("$TAG provider 不可用 provider=$provider")
        if (provider == activeProvider) {
            resetParking()
        }
    }

    // ---------------------------------------------------------------- 停车检测

    private fun handleSpeed(speedKmh: Float, distanceKm: Double) {
        val now = SystemClock.elapsedRealtime()
        currentSpeedKmh = speedKmh
        listeners.forEach { it.onSpeedChanged(speedKmh, distanceKm) }

        if (parkedSince == 0L) {
            if (speedKmh <= PARKED_SPEED_THRESHOLD_KMH) {
                parkedSince = now
                parkedNotified = false
                AppLog.logI("$TAG 进入停车状态 speed=${"%.2f".format(speedKmh)}km/h")
            }
            return
        }

        // 已进入停车状态时使用更高的行驶阈值，避免 GPS 偶尔抖动导致 5 分钟计时被重置。
        if (speedKmh > MOVING_SPEED_THRESHOLD_KMH) {
            resetParking()
            AppLog.logI("$TAG 车辆开始行驶 speed=${"%.2f".format(speedKmh)}km/h")
            return
        }

        val parkTime = if (BuildConfig.DEBUG) {
            60 * 1000L
        } else {
            PARKED_DURATION_MS
        }
        if (!parkedNotified && now - parkedSince >= parkTime) {
            parkedNotified = true
            AppLog.logI("$TAG 停车已满 5 分钟，自动开启来单语音提示")
            enableNewOrderTts()
            listeners.forEach { it.onParkedTimeout() }
        }
    }

    private fun enableNewOrderTts() {
        val context = appContext ?: return
        mainHandler.post {
            if (OrderAccessibilityHelper.orderAssistantNewOrderWarnTips) {
                AppLog.logI("$TAG 来单语音提示已开启，无需重复开启")
                return@post
            }
            OrderAccessibilityHelper.orderAssistantNewOrderWarnTips = true
            EventBus.getDefault().post(OrderAssistantNewOrderWarnEvent(1))
            AppLog.logI("$TAG 已自动打开 orderAssistantNewOrderTts")
        }
    }

    private fun resetParking() {
        parkedSince = 0L
        parkedNotified = false
    }
}

package com.sven.cardesk.core.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.BaseBean

object LocationProvider {

    data class Coordinates(val latitude: Double, val longitude: Double) : BaseBean()

    private val defaultCoordinates = Coordinates(24.73, 118.17)

    fun defaultLocation(): Coordinates = defaultCoordinates

    fun hasPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    @SuppressLint("MissingPermission")
    fun getLastKnown(context: Context): Coordinates? {
        if (!hasPermission(context)) return null
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        val best: Location? = providers
            .mapNotNull { provider ->
                runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
            }
            .maxByOrNull { it.time }
        return best?.toCoordinates()
    }

    /**
     * 请求一次最新的定位结果，同时立即回调上一次已知位置。
     * 回调可能被多次触发。
     */
    @SuppressLint("MissingPermission")
    fun requestCurrent(context: Context, callback: (Coordinates?) -> Unit) {
        if (!hasPermission(context)) {
            AppLog.logW("LocationProvider 缺少定位权限，跳过定位请求")
            callback(null)
            return
        }
        val manager = context.getSystemService(LocationManager::class.java)
        if (manager == null) {
            AppLog.logW("LocationProvider 定位服务不可用")
            callback(null)
            return
        }

        getLastKnown(context)?.let { last ->
            AppLog.logI("LocationProvider 使用上一次已知位置")
            callback(last)
        }

        val provider = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER
        ).firstOrNull { candidate ->
            runCatching { manager.isProviderEnabled(candidate) }.getOrDefault(false)
        } ?: run {
            AppLog.logW("LocationProvider 没有可用的定位提供者")
            return
        }

        AppLog.logI("LocationProvider 开始请求最新定位：$provider")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val cancellationSignal = CancellationSignal()
            runCatching {
                manager.getCurrentLocation(
                    provider,
                    cancellationSignal,
                    ContextCompat.getMainExecutor(context)
                ) { location ->
                    if (location != null) {
                        AppLog.logI("LocationProvider 定位请求成功")
                        callback(location.toCoordinates())
                    } else {
                        AppLog.logW("LocationProvider 定位请求返回空结果")
                    }
                }
            }.onFailure {
                AppLog.logW("LocationProvider 定位请求失败：${it.message}")
            }
            Handler(Looper.getMainLooper()).postDelayed(
                { cancellationSignal.cancel() },
                10_000L
            )
        } else {
            @Suppress("DEPRECATION")
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    AppLog.logI("LocationProvider 定位更新成功")
                    location.toCoordinates().let(callback)
                }

                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

                override fun onProviderEnabled(provider: String) = Unit

                override fun onProviderDisabled(provider: String) = Unit
            }
            runCatching {
                manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
            }.onFailure {
                AppLog.logW("LocationProvider 单次定位注册失败：${it.message}")
            }
        }
    }

    private fun Location.toCoordinates(): Coordinates =
        Coordinates(latitude, longitude)
}

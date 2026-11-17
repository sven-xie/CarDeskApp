package com.sven.cardesk.core.location

import android.content.Context
import android.location.Geocoder
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * 通过当前定位反查城市名。
 *
 * 语音快捷指令里的“航班信息 / 列车信息”需要按用户所在城市查询；
 * 定位失败或反查失败时优先使用上一次成功解析的城市，最后回退到默认城市。
 */
object CityResolver {

    private const val DEFAULT_CITY = "厦门"

    suspend fun resolveCity(context: Context): String = withContext(Dispatchers.IO) {
        val preferences = DesktopPreferences(context)
        val coordinates = LocationProvider.getLastKnown(context)
            ?: LocationProvider.defaultLocation()
        val city = runCatching {
            val geocoder = Geocoder(context, Locale.CHINA)
            geocoder.getFromLocation(coordinates.latitude, coordinates.longitude, 1)
                ?.firstOrNull()
                ?.let { address ->
                    address.locality
                        ?: address.subAdminArea
                        ?: address.adminArea
                }
        }.onFailure {
            AppLog.logW("CityResolver 反查城市失败：${it.message}")
        }.getOrNull()?.trim()?.removeSuffix("市")

        if (!city.isNullOrBlank()) {
            preferences.lastKnownCity = city
            AppLog.logI("CityResolver 当前城市：$city")
            return@withContext city
        }
        preferences.lastKnownCity.ifBlank {
            AppLog.logW("CityResolver 使用默认城市：$DEFAULT_CITY")
            DEFAULT_CITY
        }
    }
}

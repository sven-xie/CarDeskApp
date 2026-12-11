package com.sven.cardesk.core.location

import android.content.Context
import android.content.SharedPreferences
import android.location.Address
import android.location.Geocoder
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import com.google.gson.JsonParser
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 通过当前定位反查城市名。
 *
 * 语音快捷指令里的“航班信息 / 列车信息”需要按用户所在城市查询。
 *
 * 反查策略（按优先级）：
 * 1. 缓存：同一片区域且未过期时直接返回，语音指令不再等待反查；
 * 2. 系统 [Geocoder]：正常设备（华为 / 国内 ROM 自带国内地理编码服务）最快；
 * 3. 网络反查：部分设备（例如只装了 Google Play 服务、但网络在国内）系统
 *    Geocoder 会一直等 Google 服务、15 秒后抛 `TimeoutException`，这里并行
 *    走一个无需 Key 的反查接口兜底；
 * 4. 上次成功解析的城市；
 * 5. 默认城市。
 *
 * 系统反查失败后会静默 30 分钟，期间只走网络反查，避免每条指令都白等超时。
 */
object CityResolver {

    private const val DEFAULT_CITY = "厦门"

    private const val PREFS_NAME = "city_resolver"
    private const val KEY_CITY = "city"
    private const val KEY_LAT = "lat"
    private const val KEY_LON = "lon"
    private const val KEY_AT = "at"
    private const val KEY_PLATFORM_FAILED_AT = "platform_failed_at"

    /** 城市缓存有效期。 */
    private const val CACHE_TTL_MS = 12 * 60 * 60 * 1000L

    /** 定位点偏离缓存点超过该距离才重新反查（车机跨城时自动更新）。 */
    private const val CACHE_RADIUS_KM = 25.0

    /** 系统 Geocoder 超时；Google 服务不可达时它内部会卡满 15 秒。 */
    private const val PLATFORM_TIMEOUT_MS = 2_000L

    /** 网络反查超时。 */
    private const val REMOTE_TIMEOUT_MS = 4_000L

    /** 系统反查失败后的静默期。 */
    private const val PLATFORM_BACKOFF_MS = 30 * 60 * 1000L

    private const val USER_AGENT = "MyCarDesk/1.0 (Android)"

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(REMOTE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(REMOTE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    suspend fun resolveCity(context: Context): String = withContext(Dispatchers.IO) {
        val coordinates = LocationProvider.getLastKnown(context)
            ?: LocationProvider.defaultLocation()
        val preferences = DesktopPreferences(context)
        val store = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        cachedCity(store, coordinates)?.let { city ->
            AppLog.logI("CityResolver 使用缓存城市：$city")
            return@withContext city
        }

        val startedAt = SystemClock.elapsedRealtime()
        val city = firstCity(
            platform = { platformGeocode(context, store, coordinates) },
            remote = { remoteGeocode(coordinates) }
        )
        val cost = SystemClock.elapsedRealtime() - startedAt

        if (!city.isNullOrBlank()) {
            saveCity(store, city, coordinates)
            preferences.lastKnownCity = city
            AppLog.logI("CityResolver 当前城市：$city cost=${cost}ms")
            return@withContext city
        }

        val fallback = preferences.lastKnownCity.ifBlank { DEFAULT_CITY }
        AppLog.logW("CityResolver 反查城市失败，沿用城市：$fallback cost=${cost}ms")
        fallback
    }

    /**
     * 预取城市（联网天气刷新时顺带调用），让后续语音查询直接命中缓存。
     */
    suspend fun prefetch(context: Context) {
        runCatching { resolveCity(context) }
    }

    // ---------------------------------------------------------------- 并行反查

    /**
     * 系统反查和网络反查并行执行，谁先拿到结果用谁；都失败时返回 null。
     */
    private suspend fun firstCity(
        platform: suspend () -> String?,
        remote: suspend () -> String?
    ): String? = coroutineScope {
        val result = CompletableDeferred<String?>()
        val remaining = AtomicInteger(2)
        fun report(city: String?) {
            if (!city.isNullOrBlank()) {
                result.complete(city)
            } else if (remaining.decrementAndGet() <= 0) {
                result.complete(null)
            }
        }
        val jobs = listOf(
            launch { report(runCatching { platform() }.getOrNull()) },
            launch { report(runCatching { remote() }.getOrNull()) }
        )
        val city = withTimeoutOrNull(REMOTE_TIMEOUT_MS + 1_000L) { result.await() }
        jobs.forEach { it.cancel() }
        city
    }

    // ---------------------------------------------------------------- 系统反查

    private suspend fun platformGeocode(
        context: Context,
        store: SharedPreferences,
        coordinates: LocationProvider.Coordinates
    ): String? {
        val failedAt = store.getLong(KEY_PLATFORM_FAILED_AT, 0L)
        if (failedAt > 0 && SystemClock.elapsedRealtime() - failedAt < PLATFORM_BACKOFF_MS) {
            return null
        }
        val city = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            withTimeoutOrNull(PLATFORM_TIMEOUT_MS) { geocodeAsync(context, coordinates) }
        } else {
            // 旧系统只能调用阻塞接口；超时后线程仍会卡到系统自身的 15 秒，但不会阻塞调用方。
            withTimeoutOrNull(PLATFORM_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        Geocoder(context, Locale.CHINA)
                            .getFromLocation(coordinates.latitude, coordinates.longitude, 1)
                            ?.firstOrNull()
                            ?.toCityName()
                    }.getOrNull()
                }
            }
        }
        if (city.isNullOrBlank()) {
            store.edit()
                .putLong(KEY_PLATFORM_FAILED_AT, SystemClock.elapsedRealtime())
                .apply()
            AppLog.logI("CityResolver 系统反查不可用，${PLATFORM_BACKOFF_MS / 60_000} 分钟内只用网络反查")
        } else {
            store.edit().remove(KEY_PLATFORM_FAILED_AT).apply()
        }
        return city
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun geocodeAsync(
        context: Context,
        coordinates: LocationProvider.Coordinates
    ): String? = suspendCancellableCoroutine { continuation ->
        val listener = object : Geocoder.GeocodeListener {
            override fun onGeocode(addresses: MutableList<Address>) {
                if (continuation.isActive) {
                    continuation.resume(addresses.firstOrNull()?.toCityName())
                }
            }

            override fun onError(errorMessage: String?) {
                if (continuation.isActive) {
                    continuation.resume(null)
                }
            }
        }
        runCatching {
            Geocoder(context, Locale.CHINA).getFromLocation(
                coordinates.latitude,
                coordinates.longitude,
                1,
                listener
            )
        }.onFailure {
            if (continuation.isActive) continuation.resume(null)
        }
    }

    private fun Address.toCityName(): String? = listOf(locality, subAdminArea, adminArea)
        .firstOrNull { !it.isNullOrBlank() }
        ?.let { normalizeCity(it) }

    // ---------------------------------------------------------------- 网络反查

    /**
     * 无需 Key 的反查接口，国内网络可直连；返回中文行政区名。
     */
    private suspend fun remoteGeocode(coordinates: LocationProvider.Coordinates): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "https://api.bigdatacloud.net/data/reverse-geocode-client" +
                        "?latitude=${coordinates.latitude}" +
                        "&longitude=${coordinates.longitude}" +
                        "&localityLanguage=zh"
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@runCatching null
                    val body = response.body()?.string().orEmpty()
                    parseCity(body)
                }
            }.onFailure {
                AppLog.logI("CityResolver 网络反查失败：${it.message}")
            }.getOrNull()
        }

    private fun parseCity(body: String): String? {
        if (body.isBlank()) return null
        val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        for (key in listOf("city", "locality", "principalSubdivision")) {
            val value = json.get(key)
                ?.takeIf { !it.isJsonNull }
                ?.asString
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (value != null) return normalizeCity(value)
        }
        return null
    }

    // ---------------------------------------------------------------- 缓存

    private fun cachedCity(
        store: SharedPreferences,
        coordinates: LocationProvider.Coordinates
    ): String? {
        val city = store.getString(KEY_CITY, null)?.trim().orEmpty()
        if (city.isEmpty()) return null
        val savedAt = store.getLong(KEY_AT, 0L)
        if (savedAt <= 0 || System.currentTimeMillis() - savedAt > CACHE_TTL_MS) return null
        val latitude = store.getFloat(KEY_LAT, Float.NaN)
        val longitude = store.getFloat(KEY_LON, Float.NaN)
        if (latitude.isNaN() || longitude.isNaN()) return city
        val distance = distanceKm(
            coordinates.latitude,
            coordinates.longitude,
            latitude.toDouble(),
            longitude.toDouble()
        )
        return if (distance <= CACHE_RADIUS_KM) city else null
    }

    private fun saveCity(
        store: SharedPreferences,
        city: String,
        coordinates: LocationProvider.Coordinates
    ) {
        store.edit()
            .putString(KEY_CITY, city)
            .putFloat(KEY_LAT, coordinates.latitude.toFloat())
            .putFloat(KEY_LON, coordinates.longitude.toFloat())
            .putLong(KEY_AT, System.currentTimeMillis())
            .apply()
    }

    private fun normalizeCity(value: String): String =
        value.trim().removeSuffix("市")

    private fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val earthRadiusKm = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2) * sin(dLon / 2)
        return 2 * earthRadiusKm * asin(sqrt(a))
    }
}

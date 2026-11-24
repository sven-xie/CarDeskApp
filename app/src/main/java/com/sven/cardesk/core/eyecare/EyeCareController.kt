package com.sven.cardesk.core.eyecare

import com.sven.cardesk.data.DesktopPreferences
import java.util.Calendar
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 护眼模式。
 *
 * 参考 CarPhoneExtention 的护眼模式实现：
 * - 开启后在主页面最上层叠加一层黑色遮罩，强度（透明度）可调；
 * - 可开启“定时自动切换”：日出至日落期间自动关闭，其余时间自动开启；
 * - 日出时间限制在 04:00~12:00，日落时间限制在 16:00~23:59。
 *
 * 该类只负责偏好读取、时段判断与状态变更通知；遮罩 View 的显示由
 * MainActivity 持有，避免把 UI 依赖带进核心层。
 */
object EyeCareController {

    const val DEFAULT_SUNRISE = DesktopPreferences.DEFAULT_EYE_CARE_SUNRISE_TIME
    const val DEFAULT_SUNSET = DesktopPreferences.DEFAULT_EYE_CARE_SUNSET_TIME

    private const val MIN_SUNRISE_MINUTES = 4 * 60
    private const val MAX_SUNRISE_MINUTES = 12 * 60
    private const val MIN_SUNSET_MINUTES = 16 * 60
    private const val MAX_SUNSET_MINUTES = 23 * 60 + 59

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** 护眼设置变化时通知主页面刷新遮罩；重复注册不会生效两次。 */
    fun addListener(listener: () -> Unit) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun notifyChanged() {
        listeners.forEach { listener ->
            runCatching { listener() }
        }
    }

    /**
     * 计算当前应该使用的遮罩透明度。
     *
     * 返回 0 表示不显示遮罩；范围为 0f~1f，直接作为 [android.view.View.setAlpha] 使用。
     */
    fun resolveAlpha(
        preferences: DesktopPreferences,
        nowMillis: Long = System.currentTimeMillis()
    ): Float {
        if (!preferences.eyeCareEnabled) return 0f
        if (preferences.eyeCareAutoTimeEnabled &&
            isDaytime(
                nowMillis = nowMillis,
                sunrise = preferences.eyeCareSunriseTime,
                sunset = preferences.eyeCareSunsetTime
            )
        ) {
            return 0f
        }
        return preferences.eyeCareIntensity.coerceIn(0, 100) / 100f
    }

    fun isActive(preferences: DesktopPreferences): Boolean =
        resolveAlpha(preferences) > 0f

    fun isDaytime(
        nowMillis: Long = System.currentTimeMillis(),
        sunrise: String = DEFAULT_SUNRISE,
        sunset: String = DEFAULT_SUNSET
    ): Boolean {
        val calendar = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val nowMinutes = calendar.get(Calendar.HOUR_OF_DAY) * 60 +
                calendar.get(Calendar.MINUTE)
        val startMinutes = parseMinutes(sunrise) ?: parseMinutes(DEFAULT_SUNRISE)
        val endMinutes = parseMinutes(sunset) ?: parseMinutes(DEFAULT_SUNSET)
        if (startMinutes == null || endMinutes == null) return false
        return nowMinutes >= startMinutes && nowMinutes < endMinutes
    }

    fun isSunriseTimeValid(time: String): Boolean {
        val minutes = parseMinutes(time) ?: return false
        return minutes in MIN_SUNRISE_MINUTES..MAX_SUNRISE_MINUTES
    }

    fun isSunsetTimeValid(time: String): Boolean {
        val minutes = parseMinutes(time) ?: return false
        return minutes in MIN_SUNSET_MINUTES..MAX_SUNSET_MINUTES
    }

    fun formatTime(hour: Int, minute: Int): String =
        String.format(java.util.Locale.US, "%02d:%02d", hour, minute)

    fun parseHour(time: String): Int = resolveMinutesOrSunrise(time) / 60

    fun parseMinute(time: String): Int = resolveMinutesOrSunrise(time) % 60

    private fun resolveMinutesOrSunrise(time: String): Int =
        parseMinutes(time) ?: parseMinutes(DEFAULT_SUNRISE) ?: 7 * 60

    private fun parseMinutes(time: String): Int? {
        val parts = time.split(":")
        if (parts.size != 2) return null
        val hour = parts[0].toIntOrNull() ?: return null
        val minute = parts[1].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour * 60 + minute
    }
}

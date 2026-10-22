package com.sven.cardesk.data

import android.content.Context
import android.content.SharedPreferences

class DesktopPreferences(context: Context) {

    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var isDarkTheme: Boolean
        get() = preferences.getBoolean(KEY_DARK_THEME, false)
        set(value) {
            preferences.edit().putBoolean(KEY_DARK_THEME, value).apply()
        }

    var backgroundUri: String?
        get() = preferences.getString(KEY_BACKGROUND_URI, null)
        set(value) {
            preferences.edit().putString(KEY_BACKGROUND_URI, value).apply()
        }

    var backgroundType: BackgroundType?
        get() = preferences.getString(KEY_BACKGROUND_TYPE, null)
            ?.let { runCatching { BackgroundType.valueOf(it) }.getOrNull() }
        set(value) {
            preferences.edit().putString(KEY_BACKGROUND_TYPE, value?.name).apply()
        }

    var windowCount: Int
        get() = preferences.getInt(KEY_WINDOW_COUNT, DEFAULT_WINDOW_COUNT)
            .coerceIn(MIN_WINDOW_COUNT, MAX_WINDOW_COUNT)
        set(value) {
            preferences.edit()
                .putInt(KEY_WINDOW_COUNT, value.coerceIn(MIN_WINDOW_COUNT, MAX_WINDOW_COUNT))
                .apply()
        }

    var windowRatiosCustomized: Boolean
        get() = preferences.getBoolean(KEY_WINDOW_RATIOS_CUSTOMIZED, false)
        set(value) {
            preferences.edit().putBoolean(KEY_WINDOW_RATIOS_CUSTOMIZED, value).apply()
        }

    var windowShrinkCount: Int
        get() = preferences.getInt(KEY_WINDOW_SHRINK_COUNT, 2)
            .coerceIn(1, 4)
        set(value) {
            preferences.edit()
                .putInt(KEY_WINDOW_SHRINK_COUNT, value.coerceIn(1, 4))
                .apply()
        }

    var cardRatios: FloatArray
        get() {
            val raw = preferences.getString(KEY_CARD_RATIOS, null)
            val values = raw?.split(',')?.mapNotNull { it.toFloatOrNull() }.orEmpty()
            return if (values.isNotEmpty() && values.all { it > 0f }) {
                normalize(values.toFloatArray(), values.size)
            } else {
                FloatArray(windowCount) { 1f / windowCount }
            }
        }
        set(value) {
            if (value.isEmpty()) return
            val normalized = normalize(value, value.size)
            preferences.edit()
                .putString(KEY_CARD_RATIOS, normalized.joinToString(","))
                .apply()
        }

    var secondaryWidthRatio: Float
        get() = preferences.getFloat(KEY_SECONDARY_WIDTH_RATIO, DEFAULT_RATIO)
            .coerceIn(MIN_RATIO, MAX_RATIO)
        set(value) {
            preferences.edit()
                .putFloat(KEY_SECONDARY_WIDTH_RATIO, value.coerceIn(MIN_RATIO, MAX_RATIO))
                .apply()
        }

    var bottomBarHeightDp: Int
        get() = preferences.getInt(KEY_BOTTOM_BAR_HEIGHT, DEFAULT_BOTTOM_BAR_HEIGHT)
            .coerceIn(MIN_BOTTOM_BAR_HEIGHT, MAX_BOTTOM_BAR_HEIGHT)
        set(value) {
            preferences.edit()
                .putInt(
                    KEY_BOTTOM_BAR_HEIGHT,
                    value.coerceIn(MIN_BOTTOM_BAR_HEIGHT, MAX_BOTTOM_BAR_HEIGHT)
                )
                .apply()
        }

    fun windowPackage(index: Int): String? =
        preferences.getString(KEY_WINDOW_PACKAGE_PREFIX + index, null)

    fun setWindowPackage(index: Int, packageName: String?) {
        preferences.edit()
            .putString(KEY_WINDOW_PACKAGE_PREFIX + index, packageName)
            .apply()
    }

    fun commonApp(index: Int): String? =
        preferences.getString(KEY_COMMON_APP_PREFIX + index, null)

    fun setCommonApp(index: Int, packageName: String?) {
        preferences.edit()
            .putString(KEY_COMMON_APP_PREFIX + index, packageName)
            .apply()
    }

    fun commonApps(): List<String> = (0 until COMMON_APP_COUNT).mapNotNull { commonApp(it) }

    fun recentApps(): List<String> {
        val raw = preferences.getString(KEY_RECENT_APPS, null) ?: return emptyList()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun pushRecentApp(packageName: String) {
        val updated = (listOf(packageName) + recentApps())
            .distinct()
            .take(MAX_RECENT_APPS)
        preferences.edit().putString(KEY_RECENT_APPS, updated.joinToString(",")).apply()
    }

    fun clearCommonApps() {
        val editor = preferences.edit()
        repeat(COMMON_APP_COUNT) { editor.remove(KEY_COMMON_APP_PREFIX + it) }
        editor.apply()
    }

    fun clearBackground() {
        preferences.edit()
            .remove(KEY_BACKGROUND_URI)
            .remove(KEY_BACKGROUND_TYPE)
            .apply()
    }

    private fun normalize(values: FloatArray, count: Int): FloatArray {
        val fallback = 1f / count.coerceAtLeast(1)
        val safe = FloatArray(count) { index ->
            values.getOrElse(index) { fallback }.coerceAtLeast(0.05f)
        }
        val sum = safe.sum()
        return if (sum > 1f) {
            FloatArray(count) { safe[it] / sum }
        } else {
            safe
        }
    }

    enum class BackgroundType {
        IMAGE,
        VIDEO
    }

    companion object {
        private const val PREFS_NAME = "my_car_desk"
        private const val KEY_DARK_THEME = "dark_theme"
        private const val KEY_BACKGROUND_URI = "background_uri"
        private const val KEY_BACKGROUND_TYPE = "background_type"
        private const val KEY_CARD_RATIOS = "card_ratios"
        private const val KEY_WINDOW_COUNT = "window_count"
        private const val KEY_WINDOW_SHRINK_COUNT = "window_shrink_count"
        private const val KEY_WINDOW_RATIOS_CUSTOMIZED = "window_ratios_customized"
        private const val KEY_SECONDARY_WIDTH_RATIO = "secondary_width_ratio"
        private const val KEY_BOTTOM_BAR_HEIGHT = "bottom_bar_height_dp"
        private const val KEY_WINDOW_PACKAGE_PREFIX = "window_package_"
        private const val KEY_COMMON_APP_PREFIX = "common_app_"
        private const val KEY_RECENT_APPS = "recent_apps"
        const val COMMON_APP_COUNT = 3
        private const val MAX_RECENT_APPS = 12

        private const val DEFAULT_RATIO = 1f / 3f
        const val DEFAULT_WINDOW_COUNT = 3
        const val MIN_WINDOW_COUNT = 3
        const val MAX_WINDOW_COUNT = 5
        const val MIN_RATIO = 0.2f
        const val MAX_RATIO = 0.8f
        const val MIN_BOTTOM_BAR_HEIGHT = 50
        const val MAX_BOTTOM_BAR_HEIGHT = 100
        const val DEFAULT_BOTTOM_BAR_HEIGHT = 75
    }
}

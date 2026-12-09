package com.sven.cardesk.orderassistant

import android.content.Context
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.BaseBean
import java.util.Locale

/**
 * 行程页可点击位置的持久化缓存。
 *
 * 坐标统一保存为占窗口宽高的百分比，并绑定 driver App 包名与窗口宽高比：
 * - 同一个 App 在不同宽高比下按不同布局处理；
 * - 窗口宽高比变化后旧坐标立即清除，重新由用户点击学习；
 * - 缓存写入 SharedPreferences，重启 APP 后仍可复用。
 */
class OrderPageCoordinateCache(context: Context) {

    data class PagePoint(
        val xRatio: Float,
        val yRatio: Float
    ) : BaseBean()

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    fun save(
        action: String,
        packageName: String?,
        width: Int,
        height: Int,
        x: Float,
        y: Float
    ) {
        if (packageName.isNullOrBlank() || width <= 0 || height <= 0) return
        val ratio = ratioKey(width, height)
        val xRatio = (x / width).coerceIn(0f, 1f)
        val yRatio = (y / height).coerceIn(0f, 1f)
        prefs.edit()
            .putString(key(packageName, ratio, action), "$xRatio,$yRatio")
            .apply()
        AppLog.logI(
            "OrderPageCoordinateCache save action=$action pkg=$packageName ratio=$ratio " +
                    "xRatio=$xRatio yRatio=$yRatio"
        )
    }

    fun get(
        action: String,
        packageName: String?,
        width: Int,
        height: Int
    ): PagePoint? {
        if (packageName.isNullOrBlank() || width <= 0 || height <= 0) return null
        val ratio = ratioKey(width, height)
        val value = prefs.getString(key(packageName, ratio, action), null) ?: return null
        val parts = value.split(',')
        if (parts.size != 2) return null
        val xRatio = parts[0].toFloatOrNull() ?: return null
        val yRatio = parts[1].toFloatOrNull() ?: return null
        return PagePoint(
            xRatio.coerceIn(0f, 1f),
            yRatio.coerceIn(0f, 1f)
        )
    }

    fun remove(action: String, packageName: String?, width: Int, height: Int) {
        if (packageName.isNullOrBlank() || width <= 0 || height <= 0) return
        val ratio = ratioKey(width, height)
        prefs.edit().remove(key(packageName, ratio, action)).apply()
    }

    /** 窗口宽高比变化后清除该包名 + 旧宽高比下的全部动作坐标。 */
    fun clear(packageName: String?, ratio: String) {
        if (packageName.isNullOrBlank() || ratio.isBlank()) return
        val prefix = "$packageName|$ratio|"
        val editor = prefs.edit()
        var removed = 0
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach { key ->
            editor.remove(key)
            removed++
        }
        editor.apply()
        if (removed > 0) {
            AppLog.logI(
                "OrderPageCoordinateCache clear pkg=$packageName ratio=$ratio count=$removed"
            )
        }
    }

    companion object {
        const val ACTION_CALL_BUTTON = "call_button"
        const val ACTION_RESUME_LISTEN = "resume_listen"

        private const val PREFS_NAME = "order_page_coordinates"

        fun ratioKey(width: Int, height: Int): String {
            if (width <= 0 || height <= 0) return "0"
            return String.format(Locale.US, "%.3f", width.toFloat() / height.toFloat())
        }

        private fun key(packageName: String, ratio: String, action: String): String =
            "$packageName|$ratio|$action"
    }
}

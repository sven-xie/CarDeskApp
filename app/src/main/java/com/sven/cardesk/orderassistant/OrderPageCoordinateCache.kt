package com.sven.cardesk.orderassistant

import android.content.Context
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.data.DesktopPreferences
import java.util.Locale

/**
 * 行程页可点击位置的持久化缓存。
 *
 * 坐标统一保存为占窗口宽高的百分比，并绑定 driver App 包名与包名缓存的窗口比例：
 * - 优先使用 `DesktopPreferences.windowWidthRatio(packageName)`，与窗口高度 / 虚拟屏尺寸微调无关；
 * - 同一个 App 在不同窗口比例下按不同布局处理；
 * - 包名窗口比例变化后旧坐标清除，重新由用户点击学习；
 * - 缓存写入 SharedPreferences，重启 APP 后仍可复用。
 */
class OrderPageCoordinateCache(context: Context) {

    data class PagePoint(
        val xRatio: Float,
        val yRatio: Float
    ) : BaseBean()

    private val preferences = DesktopPreferences(context)
    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    /**
     * 坐标缓存使用的窗口比例。
     *
     * 优先使用 APP 包名之前已经缓存的窗口宽度比例（`windowWidthRatio`），
     * 该比例只跟包名绑定、不受窗口高度 / 虚拟屏尺寸微调影响，作为坐标缓存更稳定；
     * 只有从未缓存过该 APP 宽度比例时才回退到窗口宽高比。
     */
    fun currentRatioKey(packageName: String?): String {
        val cached = packageName
            ?.takeIf { it.isNotBlank() }
            ?.let { preferences.windowWidthRatio(it) }
        return if (cached != null && cached > 0f && cached.isFinite()) {
            "w:" + String.format(Locale.US, "%.5f", cached)
        } else {
            // 该 APP 还没有包名窗口比例缓存时使用固定占位，绝不回退窗口宽高。
            "w:default"
        }
    }

    fun save(
        action: String,
        packageName: String?,
        width: Int,
        height: Int,
        x: Float,
        y: Float
    ) {
        if (packageName.isNullOrBlank() || width <= 0 || height <= 0) return
        val ratio = currentRatioKey(packageName)
        pruneOtherRatios(packageName, ratio)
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
        val ratio = currentRatioKey(packageName)
        pruneOtherRatios(packageName, ratio)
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
        val ratio = currentRatioKey(packageName)
        prefs.edit().remove(key(packageName, ratio, action)).apply()
    }

    /**
     * 同一包名只保留当前窗口比例下的缓存。
     *
     * 包名缓存的窗口比例变化后，旧比例下的坐标已经失效；下次读写时顺手清掉，
     * 避免窗口比例变化回调时机不稳定导致旧坐标残留。
     */
    private fun pruneOtherRatios(packageName: String, keepRatio: String) {
        val packagePrefix = "$packageName|"
        val keepPrefix = "$packageName|$keepRatio|"
        val editor = prefs.edit()
        var removed = 0
        prefs.all.keys
            .filter { it.startsWith(packagePrefix) && !it.startsWith(keepPrefix) }
            .forEach { key ->
                editor.remove(key)
                removed++
            }
        if (removed > 0) {
            editor.apply()
            AppLog.logI(
                "OrderPageCoordinateCache 清理旧比例 pkg=$packageName " +
                        "keepRatio=$keepRatio count=$removed"
            )
        }
    }

    /** 窗口比例变化后清除该包名 + 旧比例下的全部动作坐标。 */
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

        private fun key(packageName: String, ratio: String, action: String): String =
            "$packageName|$ratio|$action"
    }
}

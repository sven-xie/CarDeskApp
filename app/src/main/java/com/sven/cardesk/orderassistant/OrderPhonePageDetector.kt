package com.sven.cardesk.orderassistant

/**
 * 电话 / 拨号页面判定。
 *
 * 语音“打乘客电话”不再依赖 OCR，而是延迟后读取当前最上层获得焦点的 Activity：
 * - 系统拨号器（号码输入页、正在拨号页）；
 * - 系统通话界面（InCallUI）；
 * - 平台内自己的拨号 / 通话 Activity（类名包含 Dial / InCall / CallActivity 等）。
 */
object OrderPhonePageDetector {

    private val dialerPackages = setOf(
        "com.android.dialer",
        "com.google.android.dialer",
        "com.android.incallui",
        "com.android.phone",
        "com.samsung.android.dialer",
        "com.samsung.android.incallui",
        "com.sec.android.app.dialertab",
        "com.miui.dialer",
        "com.oplus.dialer",
        "com.vivo.dialer",
        "com.huawei.dialer",
        "com.oneplus.dialer"
    )

    /** 当前顶层 Activity 是否属于电话 / 拨号页面。 */
    fun isPhoneActivity(component: String?): Boolean {
        val (packageName, className) = split(component) ?: return false
        if (isDialerPackage(packageName)) return true
        val lowerPackage = packageName.lowercase()
        val lowerClass = className.lowercase()
        if (lowerPackage.contains("dialer") || lowerPackage.contains("incallui")) {
            return true
        }
        return lowerClass.contains("dial") ||
                lowerClass.contains("incall") ||
                lowerClass.contains("callactivity") ||
                lowerClass.contains("caller") ||
                lowerClass.contains("telecom")
    }

    /** 是否已经处于通话中界面（此时不能再点呼叫按钮）。 */
    fun isInCallActivity(component: String?): Boolean {
        val (packageName, className) = split(component) ?: return false
        val lowerPackage = packageName.lowercase()
        val lowerClass = className.lowercase()
        return lowerPackage.contains("incallui") ||
                lowerPackage.contains("telecom") ||
                lowerClass.contains("incall") ||
                lowerClass.contains("incallactivity")
    }

    fun packageNameOf(component: String?): String? = split(component)?.first

    fun isDialerPackage(packageName: String): Boolean {
        val lower = packageName.lowercase()
        if (dialerPackages.contains(lower)) return true
        return lower.contains("dialer") || lower.contains("incallui")
    }

    private fun split(component: String?): Pair<String, String>? {
        if (component.isNullOrBlank()) return null
        val separator = component.indexOf('/')
        if (separator < 0) {
            // 服务端有时只能拿到包名（没有 Activity 类名），按“包名 + 空类名”处理。
            return if (component.contains('.')) component to "" else null
        }
        if (separator <= 0 || separator >= component.length - 1) return null
        return component.substring(0, separator) to component.substring(separator + 1)
    }
}

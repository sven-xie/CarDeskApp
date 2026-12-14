package com.sven.cardesk.privileged

import android.app.AppOpsManager
import android.content.Context
import android.os.Process
import android.provider.Settings
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.HiddenApiAccess

/**
 * 系统签名模式下自动允许 APP 自身的特殊 AppOp。
 *
 * <p>“只有平台签名、不在 /system/priv-app”的交付形态里，`SYSTEM_ALERT_WINDOW`
 * 这类权限本身仍会由签名授予，但真正决定能否添加 `TYPE_APPLICATION_OVERLAY`
 * 窗口的是对应的 AppOp（默认需要用户到“显示在其他应用上层”里手动打开）。
 * 同样，`WRITE_SETTINGS` 的 AppOp 也影响 `Settings.System.canWrite()`。</p>
 *
 * <p>平台签名可以拿到 `MANAGE_APP_OPS_MODES`（signature），因此这里在启动时
 * 把自己的 AppOp 置为允许：</p>
 * <ul>
 *   <li>`SYSTEM_ALERT_WINDOW`：桌面悬浮球、窗口输入法兜底、语音灵动岛；</li>
 *   <li>`WRITE_SETTINGS`：升级后恢复系统自动旋转等一次性设置写入。</li>
 * </ul>
 *
 * <p>非系统签名构建没有该权限，只记录一条日志，保持原有“让用户手动授权”
 * 的降级路径；不修改其它包、不修改全局开关。</p>
 */
object SystemAppOps {

    private const val TAG = "SystemAppOps"

    private const val PERMISSION_MANAGE_APP_OPS_MODES =
        "android.permission.MANAGE_APP_OPS_MODES"

    /** AOSP 稳定的 AppOp 编号：OP_WRITE_SETTINGS = 23，OP_SYSTEM_ALERT_WINDOW = 24。 */
    private const val OP_WRITE_SETTINGS = 23
    private const val OP_SYSTEM_ALERT_WINDOW = 24

    private const val MODE_ALLOWED = 0

    @Volatile
    private var applied = false

    /**
     * 在 APP 进程启动早期调用；重复调用安全。
     *
     * <p>只处理自身 UID / 包名，不涉及用户数据，可以放在隐私同意之前。</p>
     */
    fun applySelfOps(context: Context) {
        if (applied) return
        HiddenApiAccess.allow()
        val application = context.applicationContext
        if (!SystemPrivilege.hasPermission(application, PERMISSION_MANAGE_APP_OPS_MODES)) {
            AppLog.logI("$TAG 无 MANAGE_APP_OPS_MODES，保留系统默认 AppOp 策略")
            return
        }
        val manager = application.getSystemService(AppOpsManager::class.java)
        if (manager == null) {
            AppLog.logW("$TAG AppOpsManager 不可用")
            return
        }
        applied = true
        val uid = Process.myUid()
        val packageName = application.packageName
        val overlay = allowOp(manager, OP_SYSTEM_ALERT_WINDOW, uid, packageName, "SYSTEM_ALERT_WINDOW")
        val writeSettings = allowOp(manager, OP_WRITE_SETTINGS, uid, packageName, "WRITE_SETTINGS")
        AppLog.logI(
            "$TAG 已申请自身 AppOp uid=$uid pkg=$packageName " +
                    "overlay=$overlay canDrawOverlays=${runCatching { Settings.canDrawOverlays(application) }.getOrDefault(false)} " +
                    "writeSettings=$writeSettings canWrite=${runCatching { Settings.System.canWrite(application) }.getOrDefault(false)}"
        )
    }

    private fun allowOp(
        manager: AppOpsManager,
        op: Int,
        uid: Int,
        packageName: String,
        name: String
    ): Boolean = runCatching {
        // setMode(int, int, String, int) 是 @SystemApi 隐藏方法，用一个兼容的
        // 反射入口调用，避免不同 compileSdk 的 stub 差异影响编译。
        AppOpsManager::class.java
            .getMethod(
                "setMode",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
                Int::class.javaPrimitiveType
            )
            .invoke(manager, op, uid, packageName, MODE_ALLOWED)
        true
    }.onFailure {
        AppLog.logW("$TAG 设置 $name 失败：${it.message}")
    }.getOrDefault(false)
}

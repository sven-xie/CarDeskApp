package com.sven.cardesk.privileged

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Process
import androidx.core.content.ContextCompat
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.core.log.AppLog

/**
 * 判断当前 APP 是否具备“系统应用 / 平台签名”能力。
 *
 * <p>系统构建（platform 签名 + /system/priv-app）下，APP 直接在自身进程内
 * 持有创建 trusted 虚拟屏、注入输入事件、查询任务栈等系统权限，不再需要
 * MySuperServer / UserService 进程代理。这里集中判断一次并缓存，所有特权
 * 能力按此切换为进程内实现；普通 APK / dev 构建继续走原有 SuperServer 路径。</p>
 *
 * <p>判断条件：</p>
 * <ul>
 *   <li>平台签名（与 android 包同签名）或安装在 system 分区；</li>
 *   <li>核心系统权限全部已授予：ADD_TRUSTED_DISPLAY、
 *       CAPTURE_SECURE_VIDEO_OUTPUT、INJECT_EVENTS、INTERNAL_SYSTEM_WINDOW、
 *       WRITE_SECURE_SETTINGS。</li>
 * </ul>
 *
 * <p>只满足签名但 privapp 白名单没配置时不会切到进程内模式，避免创建虚拟屏 /
 * 注入事件时才抛 SecurityException。</p>
 */
object SystemPrivilege {

    private const val TAG = "SystemPrivilege"

    private const val PERMISSION_ADD_TRUSTED_DISPLAY =
        "android.permission.ADD_TRUSTED_DISPLAY"
    private const val PERMISSION_CAPTURE_SECURE_VIDEO_OUTPUT =
        "android.permission.CAPTURE_SECURE_VIDEO_OUTPUT"
    private const val PERMISSION_INJECT_EVENTS =
        "android.permission.INJECT_EVENTS"
    private const val PERMISSION_INTERNAL_SYSTEM_WINDOW =
        "android.permission.INTERNAL_SYSTEM_WINDOW"
    private const val PERMISSION_WRITE_SECURE_SETTINGS =
        "android.permission.WRITE_SECURE_SETTINGS"
    private const val PERMISSION_MANAGE_ACTIVITY_TASKS =
        "android.permission.MANAGE_ACTIVITY_TASKS"
    private const val PERMISSION_SET_ACTIVITY_WATCHER =
        "android.permission.SET_ACTIVITY_WATCHER"
    private const val PERMISSION_START_ACTIVITIES_FROM_BACKGROUND =
        "android.permission.START_ACTIVITIES_FROM_BACKGROUND"
    private const val PERMISSION_REAL_GET_TASKS =
        "android.permission.REAL_GET_TASKS"
    private const val PERMISSION_SET_MEDIA_KEY_LISTENER =
        "android.permission.SET_MEDIA_KEY_LISTENER"
    private const val PERMISSION_MEDIA_CONTENT_CONTROL =
        "android.permission.MEDIA_CONTENT_CONTROL"

    /**
     * 进程内模式必须具备的核心权限。
     *
     * 全部具备才切换，任何一项缺失都继续使用原 SuperServer 路径，
     * 保证系统构建漏配 privapp 白名单时功能仍然完整。
     */
    private val CORE_PERMISSIONS = arrayOf(
        PERMISSION_ADD_TRUSTED_DISPLAY,
        PERMISSION_CAPTURE_SECURE_VIDEO_OUTPUT,
        PERMISSION_INJECT_EVENTS,
        PERMISSION_INTERNAL_SYSTEM_WINDOW,
        PERMISSION_WRITE_SECURE_SETTINGS,
        PERMISSION_MANAGE_ACTIVITY_TASKS,
        PERMISSION_SET_ACTIVITY_WATCHER,
        PERMISSION_START_ACTIVITIES_FROM_BACKGROUND,
        PERMISSION_REAL_GET_TASKS,
        PERMISSION_SET_MEDIA_KEY_LISTENER,
        PERMISSION_MEDIA_CONTENT_CONTROL
    )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var inProcessEnabled = false

    @Volatile
    private var initialized = false

    /** 进程启动时调用一次（MyApplication#onCreate）。 */
    fun init(context: Context) {
        val application = context.applicationContext
        appContext = application
        initialized = true
        // 这些类也会被加载到 MySuperServer / app_process 中执行 MyUserService。
        // 只有真正的 APP 进程（包名、uid 都对应自身）才允许切到进程内模式，
        // 避免 shell 进程误判成“系统签名 APP”。
        val isOwnProcess = application.packageName == BuildConfig.APPLICATION_ID &&
                Process.myUid() == application.applicationInfo.uid
        inProcessEnabled = isOwnProcess && detect(application)
        if (!isOwnProcess) {
            AppLog.logI(
                "$TAG 非 APP 进程（pkg=${application.packageName} uid=${Process.myUid()}），" +
                        "使用原有 SuperServer 路径"
            )
            return
        }
        AppLog.logI(
            "$TAG 初始化：inProcess=$inProcessEnabled " +
                    "platformSigned=${isPlatformSigned(application)} " +
                    "systemApp=${isSystemApp(application)} " +
                    "missing=${missingCorePermissions(application).joinToString(",")}"
        )
    }

    /** 当前进程是否使用 APP 内系统特权实现（不再依赖 MySuperServer）。 */
    fun isEnabled(): Boolean {
        if (!initialized) {
            // 未初始化时尝试从全局上下文补一次，兼容极早的调用。
            val context = runCatching { com.sven.cardesk.utils.Utils.getContext() }.getOrNull()
            if (context != null) init(context)
        }
        return inProcessEnabled
    }

    fun isEnabled(context: Context): Boolean {
        if (!initialized) init(context)
        return inProcessEnabled
    }

    /** 当前是否运行在 APP 自身进程（排除 MySuperServer / app_process）。 */
    fun isOwnProcess(context: Context): Boolean =
        context.applicationContext.packageName == BuildConfig.APPLICATION_ID &&
                Process.myUid() == context.applicationContext.applicationInfo.uid

    /** 是否平台签名（与 android 包同证书）。 */
    fun isPlatformSigned(context: Context): Boolean = runCatching {
        context.packageManager.checkSignatures(
            context.packageName,
            "android"
        ) == PackageManager.SIGNATURE_MATCH
    }.getOrDefault(false)

    /** 是否安装在 system 分区（system / system_ext / product / vendor 等）。 */
    fun isSystemApp(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0

    fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) ==
                PackageManager.PERMISSION_GRANTED

    fun canWriteSecureSettings(context: Context): Boolean =
        hasPermission(context, PERMISSION_WRITE_SECURE_SETTINGS)

    fun canSetMediaKeyListener(context: Context): Boolean =
        hasPermission(context, PERMISSION_SET_MEDIA_KEY_LISTENER)

    private fun detect(context: Context): Boolean {
        val privilegedInstall = isPlatformSigned(context) || isSystemApp(context)
        if (!privilegedInstall) return false
        return missingCorePermissions(context).isEmpty()
    }

    private fun missingCorePermissions(context: Context): List<String> =
        CORE_PERMISSIONS.filterNot { hasPermission(context, it) }
}

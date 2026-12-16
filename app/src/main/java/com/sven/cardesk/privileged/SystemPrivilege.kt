package com.sven.cardesk.privileged

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Process
import androidx.core.content.ContextCompat
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.superserver.SuperServerAppClient
import com.sven.cardesk.superserver.SuperServerConstants

/**
 * 判断当前 APP 是否可以直接在自身进程内使用系统能力。
 *
 * <p>重点兼容“只有系统签名、普通安装（不在 /system/priv-app）”的交付形态：</p>
 * <ul>
 *   <li>平台签名可以授予 manifest 中的 signature / signature|privileged 权限；</li>
 *   <li>但不同 ROM 的 privapp 白名单、role 权限、厂商定制会略有差异，
 *       因此不能再要求“所有权限一次性齐全”才启用，而是按能力逐项判断；</li>
 *   <li>缺少 SECURE / TRUSTED 时仍可创建普通虚拟屏（安全页面黑屏 / 输入法
 *       走主屏悬浮输入框兜底）；缺少任务栈监听时只影响窗口休眠 / 顶层 Activity
 *       事件，不影响窗口显示和触摸。</li>
 * </ul>
 *
 * <p>只有真正属于 APP 自身进程时才启用，MySuperServer / app_process 里的
 * MyUserService 继续走原 shell 路径。</p>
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
    private const val PERMISSION_ADD_ALWAYS_UNLOCKED_DISPLAY =
        "android.permission.ADD_ALWAYS_UNLOCKED_DISPLAY"
    private const val PERMISSION_MANAGE_ACTIVITY_TASKS =
        "android.permission.MANAGE_ACTIVITY_TASKS"
    private const val PERMISSION_SET_ACTIVITY_WATCHER =
        "android.permission.SET_ACTIVITY_WATCHER"
    private const val PERMISSION_START_ACTIVITIES_FROM_BACKGROUND =
        "android.permission.START_ACTIVITIES_FROM_BACKGROUND"
    private const val PERMISSION_REAL_GET_TASKS =
        "android.permission.REAL_GET_TASKS"
    private const val PERMISSION_GET_TASKS =
        "android.permission.GET_TASKS"
    private const val PERMISSION_SET_MEDIA_KEY_LISTENER =
        "android.permission.SET_MEDIA_KEY_LISTENER"
    private const val PERMISSION_MEDIA_CONTENT_CONTROL =
        "android.permission.MEDIA_CONTENT_CONTROL"
    private const val PERMISSION_MODIFY_PHONE_STATE =
        "android.permission.MODIFY_PHONE_STATE"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var ownProcess = false

    /** 是否运行在独立 SuperServer APP 进程（com.sven.cardesk.superserver）中。 */
    @Volatile
    private var superServerProcess = false

    /** 当前进程是否具备可直接执行特权系统 API 的系统签名身份。 */
    @Volatile
    private var inProcessEnabled = false

    @Synchronized
    fun init(context: Context) {
        // ContentProvider 的 Binder 线程可能在 Application.onCreate 之前进入，
        // 必须等 inProcessEnabled 计算完成后再置 initialized，避免别的线程读到
        // initialized=true 而 inProcessEnabled 仍是默认 false 并误走 SuperServer。
        if (initialized) return
        // app_process / MySuperServer 里的 shellContext 由 createPackageContextAsUser
        // 创建，没有加载 Application，applicationContext 可能为 null。
        // 这里必须回退到 context 本身，否则会 NPE 并导致 UserService 的
        // createVirtualDisplay / updateAppConfig 全部失败。
        val application = context.applicationContext ?: context
        appContext = application
        // 这些类也会被加载到 MySuperServer / app_process 中执行 MyUserService；
        // 只有真正的 APP 进程或独立 SuperServer APP 进程（包名、uid 都对应自身）
        // 才允许走进程内系统权限模式。
        val pkg = application.packageName
        val uid = Process.myUid()
        val sameUid = uid == application.applicationInfo.uid
        ownProcess = sameUid && pkg == BuildConfig.APPLICATION_ID
        superServerProcess = sameUid &&
                pkg == SuperServerConstants.SUPERSERVER_PACKAGE
        if (!ownProcess && !superServerProcess) {
            inProcessEnabled = false
            initialized = true
            AppLog.logI(
                "$TAG 非 APP 进程（pkg=${application.packageName} uid=$uid），" +
                        "使用原有 SuperServer 路径"
            )
            return
        }
        if (ownProcess && SuperServerAppClient.isAvailable(application)) {
            // 设备已预置系统签名的独立 SuperServer APP：即使业务 APP 自身也是
            // 平台签名，也统一把特权操作隔离到 SuperServer 进程内执行，
            // 保证只有一条 UserService 路径，避免 APP 升级 / 签名变化造成分叉。
            inProcessEnabled = false
            initialized = true
            AppLog.logI(
                "$TAG 检测到独立 SuperServer APP，APP 进程内特权模式关闭，" +
                        "所有特权能力通过 SuperServer 进程内 UserService 获取"
            )
            return
        }
        // 平台签名 + privapp 只是为了便于排查；实际能力以权限授予结果为准。
        // 独立 SuperServer APP 必须由厂商系统签名并预置 priv-app；业务 APP
        // 自身平台签名模式作为未预置 SuperServer APP 时的兼容路径保留，
        // 但必须真的拿到了 INJECT_EVENTS（否则特权 manifest 未生效，继续走
        // SuperServer / root / ADB 路径）。
        val platformSigned = isPlatformSigned(application)
        val systemApp = isSystemApp(application)
        val simulatedSystemApp = superServerProcess && systemApp && !platformSigned
        inProcessEnabled = if (superServerProcess) {
            // 生产环境：平台签名 + priv-app；调试 root 设备：Magisk 预置到
            // priv-app 但无法获取私有平台密钥时，降级为“系统APP”，各能力按
            // 实际获授的权限逐项检查（INJECT_EVENTS 等纯 signature 权限若
            // 未授予，相关能力会自动关闭）。
            simulatedSystemApp || (platformSigned &&
                    hasPermission(application, PERMISSION_INJECT_EVENTS))
        } else {
            platformSigned && hasPermission(application, PERMISSION_INJECT_EVENTS)
        }
        initialized = true
        AppLog.logI("$TAG ${describe(application)}" +
                if (simulatedSystemApp) "（模拟系统APP模式：非平台签名，按已授予权限降级）" else "")
        if (!inProcessEnabled && platformSigned) {
            AppLog.logW(
                "$TAG 平台签名已匹配但 INJECT_EVENTS 等 signature 权限未授予：" +
                        "Android 15+ 开启了 signature permission allowlist" +
                        "（device_config permissions android.permission.flags.signature_permission_allowlist_enabled）。" +
                        "推荐方案：预置系统签名 + priv-app 的 MySuperServer.apk，让特权权限集中在 " +
                        "SuperServer APP manifest 声明；业务 APP 独立签名，通过绑定 SuperServerService " +
                        "把 UserService 运行在 SuperServer 进程内。" +
                        "旧兼容方式：预置 system/signature-permissions-mycardesk.xml 或 /system/app，" +
                        "或设备允许 ADB 时回退 MySuperServer(shell) 路径。"
            )
        }
    }

    fun isEnabled(): Boolean {
        if (!initialized) {
            val context = appContext
                ?: runCatching { com.sven.cardesk.utils.Utils.getContext() }.getOrNull()
            if (context != null) init(context)
        }
        return inProcessEnabled
    }

    fun isEnabled(context: Context): Boolean {
        if (!initialized) init(context)
        return inProcessEnabled
    }

    fun isOwnProcess(context: Context): Boolean {
        // 同 init：shellContext 的 applicationContext 可能为 null。
        // 独立 SuperServer APP 进程也视为“自己的特权宿主进程”，
        // MyUserService 的权限降级 / 进程监听判断都以它为本地宿主。
        val application = context.applicationContext ?: context
        val pkg = application.packageName
        return Process.myUid() == application.applicationInfo.uid &&
                (pkg == BuildConfig.APPLICATION_ID ||
                        pkg == SuperServerConstants.SUPERSERVER_PACKAGE)
    }

    /** 当前是否运行在独立 SuperServer APP 进程中。 */
    fun isSuperServerProcess(): Boolean = superServerProcess

    fun isPlatformSigned(context: Context): Boolean = runCatching {
        context.packageManager.checkSignatures(
            context.packageName,
            "android"
        ) == PackageManager.SIGNATURE_MATCH
    }.getOrDefault(false)

    fun isSystemApp(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0

    fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) ==
                PackageManager.PERMISSION_GRANTED

    /** 能否在进程内注入触摸 / 按键。 */
    fun canInjectInput(context: Context): Boolean =
        hasPermission(context, PERMISSION_INJECT_EVENTS)

    /** 能否创建 trusted 虚拟屏（系统输入法进入窗口）。 */
    fun canCreateTrustedDisplay(context: Context): Boolean =
        hasPermission(context, PERMISSION_ADD_TRUSTED_DISPLAY) &&
                hasPermission(context, PERMISSION_INTERNAL_SYSTEM_WINDOW)

    /** 能否创建 secure 虚拟屏（FLAG_SECURE 页面不黑屏）。 */
    fun canCreateSecureDisplay(context: Context): Boolean =
        hasPermission(context, PERMISSION_CAPTURE_SECURE_VIDEO_OUTPUT)

    /** 是否能请求 ALWAYS_UNLOCKED（Android 13+ 的 root flags 包含）。 */
    fun canUseAlwaysUnlockedDisplay(context: Context): Boolean =
        hasPermission(context, PERMISSION_ADD_ALWAYS_UNLOCKED_DISPLAY)

    /** 是否能直接通过 ActivityOptions 在其它 display 启动 Activity。 */
    fun canStartActivity(context: Context): Boolean =
        hasPermission(context, PERMISSION_START_ACTIVITIES_FROM_BACKGROUND)

    /** 是否支持任务/进程栈监听（窗口休眠、顶层 Activity 事件）。 */
    fun canWatchActivities(context: Context): Boolean =
        hasPermission(context, PERMISSION_SET_ACTIVITY_WATCHER)

    /** 是否能查询任务栈（getTopActivity）。 */
    fun canQueryTasks(context: Context): Boolean =
        hasPermission(context, PERMISSION_REAL_GET_TASKS) ||
                hasPermission(context, PERMISSION_GET_TASKS)

    fun canWriteSecureSettings(context: Context): Boolean =
        hasPermission(context, PERMISSION_WRITE_SECURE_SETTINGS)

    /** 是否能在 APP 进程内注册方向盘媒体键。 */
    fun canUseMediaKeys(context: Context): Boolean =
        hasPermission(context, PERMISSION_SET_MEDIA_KEY_LISTENER) &&
                hasPermission(context, PERMISSION_MEDIA_CONTENT_CONTROL)

    /**
     * 没有 SET_MEDIA_KEY_LISTENER 时，是否可以通过全局优先 MediaSession 接管媒体键。
     *
     * <p>`MediaSession.setFlags(FLAG_EXCLUSIVE_GLOBAL_PRIORITY=0x10000)` 在系统侧
     * 要求 `MODIFY_PHONE_STATE`（sharedUserId=android.uid.systemui 的共享 UID 拥有），
     * 之后 `MediaSessionService` 会把媒体键优先派发给该会话，不再依赖
     * `SET_MEDIA_KEY_LISTENER` 单例监听。控制音乐仍需要 `MEDIA_CONTENT_CONTROL`
     * （同一共享 UID 也拥有）。</p>
     */
    fun canUseGlobalPriorityMediaKeys(context: Context): Boolean =
        hasPermission(context, PERMISSION_MODIFY_PHONE_STATE) &&
                hasPermission(context, PERMISSION_MEDIA_CONTENT_CONTROL)

    fun describe(context: Context): String = buildString {
        append("SystemPrivilege ownProcess=").append(ownProcess)
        append(" superServerProcess=").append(superServerProcess)
        append(" inProcess=").append(inProcessEnabled)
        append(" uid=").append(context.applicationInfo.uid)
        append(" sharedUid=").append(runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).sharedUserId
        }.getOrNull() ?: "")
        append(" platformSigned=").append(isPlatformSigned(context))
        append(" systemApp=").append(isSystemApp(context))
        append(" inject=").append(canInjectInput(context))
        append(" trustedDisplay=").append(canCreateTrustedDisplay(context))
        append(" secureDisplay=").append(canCreateSecureDisplay(context))
        append(" alwaysUnlocked=").append(canUseAlwaysUnlockedDisplay(context))
        append(" startActivity=").append(canStartActivity(context))
        append(" watchActivities=").append(canWatchActivities(context))
        append(" queryTasks=").append(canQueryTasks(context))
        append(" writeSecureSettings=").append(canWriteSecureSettings(context))
        append(" mediaKeys=").append(canUseMediaKeys(context))
        append(" globalMediaKeys=").append(canUseGlobalPriorityMediaKeys(context))
        append(" activityTasks=")
        .append(hasPermission(context, PERMISSION_MANAGE_ACTIVITY_TASKS))
    }
}

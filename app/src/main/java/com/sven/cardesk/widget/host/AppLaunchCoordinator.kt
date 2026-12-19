package com.sven.cardesk.widget.host

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Display
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.userservice.UserServiceClient
import java.util.concurrent.ExecutorService

/**
 * 应用启动流程层。
 *
 * <p>窗口打开 APP 的流程：</p>
 * <ol>
 *   <li>显示加载动画；</li>
 *   <li>先通过 UserService 创建 VirtualDisplay 并拿到 displayId；</li>
 *   <li>创建失败直接提示打开失败；</li>
 *   <li>创建成功则继续通过 UserService 在虚拟屏上 startActivity；</li>
 *   <li>启动失败直接提示打开失败，启动成功则隐藏加载动画。</li>
 * </ol>
 *
 * <p>不做定时重试 / 任务轮询，也不直接操作 View，只通过
 * [WindowContentUiHelper] 和 [WindowDisplayController] 完成具体动作。</p>
 */
class AppLaunchCoordinator(
    private val context: Context,
    private val packageManager: PackageManager,
    private val mainHandler: Handler,
    private val launchExecutor: ExecutorService,
    private val display: WindowDisplayController,
    private val content: WindowContentUiHelper,
    private val callbacks: Callbacks,
) {

    interface Callbacks {
        fun onAppChanged(label: String?)
        fun onLaunchSettled()
    }

    /** 本次启动已经完成（成功显示或失败），用于开机恢复时串行启动下一个窗口。 */
    private var launchSettled = false

    /** 启动代际：异步 UserService 回调只处理最新一次启动。 */
    private var launchGeneration = 0

    private var waitingFirstFrame = false
    private var firstFrameTimeout: Runnable? = null
    private var firstFrameRetryCount = 0
    private var displayCreateRetryCount = 0

    private var requestedPackage: String? = null
    private var requestedLabel: String? = null
    private var currentPackage: String? = null
    private var currentAppResizeable = true
    /** 本次启动使用的自定义 Intent（如语音“导航到某地”）；为空时使用应用默认启动 Intent。 */
    private var requestedLaunchIntent: Intent? = null

    private var pendingWindowRestore: String? = null
    private var pendingServerRestart = false

    /** 上一次“触摸卡死”恢复动作的时间，避免连续失败时反复拉起应用。 */
    private var lastRefocusAt = 0L

    /** 触摸卡死上报计数窗口，用于判断是否需要重建虚拟屏。 */
    private var touchStuckWindowStart = 0L
    private var touchStuckCount = 0

    val currentPackageName: String?
        get() = currentPackage ?: requestedPackage

    val currentLabel: String?
        get() = requestedLabel

    /** 当前真正已经启动成功的应用；启动中 / 空窗口时为 null。 */
    val runningPackage: String?
        get() = currentPackage

    val hasRequestedApp: Boolean
        get() = requestedPackage != null

    val isServerRestartPending: Boolean
        get() = pendingServerRestart

    // ------------------------------------------------------------------ 对外入口

    fun launchApp(
        packageName: String,
        label: String? = null,
        launchIntent: Intent? = null
    ) {
        requestedLaunchIntent = launchIntent?.let { Intent(it) }
        startLaunch(packageName, label)
    }

    /**
     * 向当前正在窗口中运行的应用投递一个新的 Intent（例如导航到指定目的地），
     * 复用现有虚拟屏和任务栈，不重新创建窗口 / 不重启应用进程。
     */
    fun openIntentInCurrentWindow(intent: Intent): Boolean {
        val packageName = currentPackage ?: return false
        val displayId = display.virtualDisplayDisplayId
        if (displayId <= 0) return false
        val target = Intent(intent).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        updateResizeableFlag(target)
        AppLog.logI(
            "AppWindowHostView 在当前窗口打开 Intent package=$packageName " +
                    "displayId=$displayId action=${target.action} data=${target.data}"
        )
        launchExecutor.execute {
            val started = UserServiceClient.startActivity(context, target, displayId)
            if (started) {
                AppLog.logI(
                    "AppWindowHostView 当前窗口 Intent 启动成功 package=$packageName " +
                            "displayId=$displayId"
                )
            } else {
                AppLog.logW(
                    "AppWindowHostView 当前窗口 Intent 启动失败 package=$packageName " +
                            "displayId=$displayId"
                )
            }
        }
        return true
    }

    /**
     * 从“窗口应用被系统回收”的提示中恢复：释放旧虚拟屏后重新创建并打开 APP，
     * 避免旧 display 状态残留导致只启动 Activity 却看不到画面。
     */
    fun restartApp(packageName: String, label: String? = null) {
        val resolvedLabel = label ?: requestedLabel
            ?.takeIf { requestedPackage == packageName }
        ?: resolveLabel(packageName)
        requestedLaunchIntent = null
        if (display.virtualDisplayDisplayId > 0) {
            stopCurrentApp()
            display.releaseVirtualDisplay()
        }
        startLaunch(packageName, resolvedLabel)
    }

    /** 窗口分辨率 / DPI 设置变化：释放旧虚拟屏并按新配置重新打开当前应用。 */
    fun refreshForDisplayConfigChange() {
        val packageName = currentPackage ?: requestedPackage ?: return
        AppLog.logI(
            "AppWindowHostView 分辨率配置变化，刷新窗口 package=$packageName " +
                    "displayId=${display.virtualDisplayDisplayId}"
        )
        restartApp(packageName, requestedLabel)
    }

    fun clearApp() {
        launchGeneration++
        cancelFirstFrameWait()
        pendingServerRestart = false
        AppLog.logI("AppWindowHostView 解绑应用 $currentPackageName")
        hideLaunchLoading()
        stopCurrentApp()
        requestedPackage = null
        requestedLabel = null
        requestedLaunchIntent = null
        pendingWindowRestore = null
        display.releaseVirtualDisplay()
        if (content.isQuickLaunchEnabled) {
            content.showQuickLaunch()
        } else {
            content.showEmptyWindowPlaceholder()
        }
        callbacks.onAppChanged(null)
    }

    fun openOnDefaultDisplay(): Boolean {
        val packageName = currentPackage ?: requestedPackage ?: return false
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        display.releaseVirtualDisplay()
        pendingWindowRestore = packageName
        val options = ActivityOptions.makeBasic()
            .setLaunchDisplayId(Display.DEFAULT_DISPLAY)
        return runCatching {
            context.startActivity(launchIntent, options.toBundle())
            true
        }.getOrElse {
            Log.w(TAG, "Unable to open $packageName on the default display", it)
            pendingWindowRestore = null
            startLaunch(packageName, null)
            false
        }
    }

    fun restoreInWindowIfNeeded() {
        val packageName = pendingWindowRestore ?: return
        pendingWindowRestore = null
        launchApp(packageName)
    }

    /**
     * 触摸注入卡死回调（主线程）。
     *
     * <p>先用轻量方式把当前应用重新带回虚拟屏前台；如果短时间内反复卡死，
     * 说明该虚拟屏的输入通道已经彻底失效（例如触摸状态卡在“有手指按下”），
     * 只能重建虚拟屏（关闭再打开应用）。</p>
     */
    fun onTouchInjectionStuck() {
        val packageName = currentPackage ?: return
        if (display.virtualDisplayDisplayId <= 0) return
        val now = SystemClock.uptimeMillis()
        if (now - touchStuckWindowStart > TOUCH_STUCK_WINDOW_MS) {
            touchStuckWindowStart = now
            touchStuckCount = 0
        }
        touchStuckCount++
        if (touchStuckCount >= TOUCH_STUCK_ESCALATE_COUNT) {
            touchStuckCount = 0
            touchStuckWindowStart = now
            AppLog.logW(
                "AppWindowHostView 触摸注入持续卡死，重建虚拟屏 package=$packageName"
            )
            restartApp(packageName)
            return
        }
        refocusCurrentApp()
    }

    /**
     * 触摸注入卡死时的轻量恢复：把当前应用重新带回虚拟屏前台。
     *
     * <p>只重新投递 launch intent，不释放虚拟屏。系统会把该应用已有的 Task
     * 提到前台，从而重建该 display 的输入焦点 / 触摸状态。注入通道卡死时
     * 这是唯一不需要重启应用的恢复手段，因此用力要轻、并且节流。</p>
     */
    private fun refocusCurrentApp() {
        val packageName = currentPackage ?: return
        val displayId = display.virtualDisplayDisplayId
        if (displayId <= 0) return
        val now = SystemClock.uptimeMillis()
        if (now - lastRefocusAt < REFOCUS_MIN_INTERVAL_MS) {
            AppLog.logW(
                "AppWindowHostView 触摸注入卡死，恢复动作节流中 package=$packageName"
            )
            return
        }
        lastRefocusAt = now
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        AppLog.logW(
            "AppWindowHostView 触摸注入卡死，重新把 $packageName 带回前台 displayId=$displayId"
        )
        launchExecutor.execute {
            runCatching { UserServiceClient.startActivity(context, launchIntent, displayId) }
                .onFailure {
                    AppLog.logW(
                        "AppWindowHostView 触摸注入恢复失败 package=$packageName: $it"
                    )
                }
        }
    }

    /**
     * MySuperServer Binder 断开：旧的 VirtualDisplay 已经随 UserService 进程
     * 销毁，这里只做本地状态复位并显示“系统服务重启中”，不能再用旧 binder。
     */
    fun onSuperServerDisconnected() {
        if (requestedPackage == null) {
            pendingServerRestart = false
            return
        }
        pendingServerRestart = true
        launchGeneration++
        cancelFirstFrameWait()
        AppLog.logW(
            "AppWindowHostView MySuperServer 断开，暂停窗口 " +
                    "${requestedLabel ?: requestedPackage}"
        )
        display.releaseForServerRestart()
        currentPackage = null
        stopCurrentApp()
        content.showWaitingForServer()
    }

    /** MySuperServer Binder 恢复：重新走创建虚拟屏 + 启动应用流程。 */
    fun onSuperServerConnected() {
        if (!pendingServerRestart) return
        pendingServerRestart = false
        if (pendingWindowRestore != null) {
            restoreInWindowIfNeeded()
            return
        }
        val packageName = requestedPackage ?: return
        AppLog.logI("AppWindowHostView MySuperServer 恢复，重新打开 $packageName")
        startLaunch(packageName, requestedLabel)
    }

    // ------------------------------------------------------------------ 虚拟屏回调

    fun onDisplayCreated() {
        displayCreateRetryCount = 0
        launchRequestedApp()
    }

    fun onDisplayCreateFailed() {
        val packageName = requestedPackage ?: return
        if (displayCreateRetryCount < MAX_DISPLAY_CREATE_RETRY) {
            displayCreateRetryCount++
            AppLog.logW(
                "AppWindowHostView 创建虚拟屏失败，自动重试 package=$packageName " +
                        "retry=$displayCreateRetryCount"
            )
            display.releaseVirtualDisplay()
            currentPackage = null
            mainHandler.postDelayed({
                if (requestedPackage == packageName && !pendingServerRestart) {
                    startLaunch(packageName, requestedLabel, isRetry = true)
                }
            }, DISPLAY_CREATE_RETRY_DELAY_MS)
            return
        }
        displayCreateRetryCount = 0
        AppLog.logW("AppWindowHostView 创建虚拟屏失败，直接提示打开失败 package=$packageName")
        failLaunch(packageName)
    }

    fun onDisplayReleased(displayId: Int) {
        if (displayId > 0) {
            launchExecutor.execute {
                UserServiceClient.unregisterWindowApp(displayId)
            }
        }
        currentPackage = null
    }

    fun onDisplayResized(displayId: Int, width: Int, height: Int) {

    }

    // ------------------------------------------------------------------ 启动流程

    private fun startLaunch(
        packageName: String,
        label: String?,
        isRetry: Boolean = false
    ) {
        cancelFirstFrameWait()
        if (!isRetry) {
            firstFrameRetryCount = 0
            displayCreateRetryCount = 0
            touchStuckCount = 0
            touchStuckWindowStart = 0L
        }
        pendingServerRestart = false
        launchGeneration++
        launchSettled = false
        requestedPackage = packageName
        requestedLabel = label ?: resolveLabel(packageName)
        AppLog.logI("AppWindowHostView 绑定应用 $packageName label=$requestedLabel")
        // 打开过程中不再展示“猜你喜欢 / 全部应用”占位，改为加载动画。
        // TextureView 仍需可见以获得 SurfaceTexture。
        showLaunchLoading()
        callbacks.onAppChanged(requestedLabel)
        if (currentPackage == packageName && display.virtualDisplayDisplayId > 0) {
            launchRequestedApp()
            return
        }
        // 新窗口 / 重建窗口时目标 APP 的旧进程可能仍在后台存活，并缓存了之前
        // 虚拟屏或平板主屏的 DisplayMetrics / dp 逻辑尺寸（React Native、Flutter、
        // WebView 等尤其明显）。先强制停止旧进程，保证新进程按当前虚拟屏分辨率
        // 与 DPI 重新初始化，避免页面按旧尺寸排版被截断。
        if (UserServiceClient.forceStopPackage(context, packageName)) {
            AppLog.logI("AppWindowHostView 启动前强制停止旧进程 $packageName " +
                    "displayId=${display.virtualDisplayDisplayId}")
        }
        if (display.virtualDisplayDisplayId > 0) {
            stopCurrentApp()
            display.releaseVirtualDisplay()
        }
        if (display.virtualDisplayDisplayId <= 0 && display.hasOutputSurface) {
            // 先创建虚拟屏；成功后由 onDisplayCreated 回调继续启动应用。
            display.createVirtualDisplay()
        } else if (display.virtualDisplayDisplayId > 0) {
            launchRequestedApp()
        }
        // 没有 display 且 Surface 尚未可用：等待 Surface 回调后由
        // WindowDisplayController 自动创建虚拟屏，再回到 onDisplayCreated。
    }

    /**
     * 虚拟屏已创建：通过 UserService 在 displayId 上启动应用。
     *
     * <p>启动结果直接决定成功 / 失败，不做兼容启动、重试或首帧检测。</p>
     */
    private fun launchRequestedApp() {
        val packageName = requestedPackage ?: return
        val label = requestedLabel ?: resolveLabel(packageName)
        val displayId = display.virtualDisplayDisplayId
        if (displayId <= 0) {
            failLaunch(packageName)
            return
        }
        val launchIntent = requestedLaunchIntent?.let { Intent(it) }
            ?: packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent == null) {
            Log.w(TAG, "No launch intent for $packageName")
            failLaunch(packageName)
            return
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        updateResizeableFlag(launchIntent)

        val generation = launchGeneration
        display.resetFrameSignal()
        launchExecutor.execute {
            // 系统签名模式在 APP 进程内直接启动；其它构建交给 UserService
            // 的 shell/root 进程，在指定 display 上启动 Activity。
            val started = UserServiceClient.startActivity(context, launchIntent, displayId)
            mainHandler.post {
                if (generation != launchGeneration) return@post
                if (requestedPackage != packageName ||
                    display.virtualDisplayDisplayId != displayId
                ) {
                    return@post
                }
                if (started) {
                    markLaunchSuccess(packageName, label, displayId)
                } else {
                    Log.w(TAG, "UserService startActivity failed for $packageName")
                    failLaunch(packageName)
                }
            }
        }
    }

    private fun updateResizeableFlag(launchIntent: Intent) {
        val resolved = packageManager.resolveActivity(launchIntent, 0)
        val activityInfo = resolved?.activityInfo
        val resizeableField = runCatching {
            ActivityInfo::class.java.getField("resizeableActivity")
        }.getOrNull()
        val declaresResizeable = resizeableField != null && activityInfo != null &&
                runCatching { resizeableField.getBoolean(activityInfo) }.getOrDefault(false)
        currentAppResizeable = activityInfo != null &&
                (declaresResizeable || (activityInfo.flags and FLAG_RESIZEABLE_FOR_SCREENS) != 0)
    }

    private fun markLaunchSuccess(packageName: String, label: String, displayId: Int) {
        currentPackage = packageName
        // 把窗口承载的第三方 APP 登记到服务端，供进程休眠检测使用。
        // Binder 调用放到启动线程，避免打开 APP 时阻塞主线程。
        launchExecutor.execute {
            UserServiceClient.registerWindowApp(packageName, displayId)
        }
        content.showAppContent()
        callbacks.onAppChanged(label)
        AppLog.logI(
            "AppWindowHostView UserService 启动成功 package=$packageName " +
                    "displayId=$displayId，等待首帧"
        )
        waitForFirstFrame(packageName, label, displayId)
    }

    /**
     * startActivity 返回成功只代表系统接受了启动请求，并不保证页面已经输出。
     * 首个输出帧到达后才算窗口真正可用；超时则自动释放虚拟屏并重新打开一次。
     */
    private fun waitForFirstFrame(
        packageName: String,
        label: String,
        displayId: Int
    ) {
        cancelFirstFrameWait()
        waitingFirstFrame = true
        val timeout = Runnable {
            if (!waitingFirstFrame) return@Runnable
            waitingFirstFrame = false
            firstFrameTimeout = null
            AppLog.logW(
                "AppWindowHostView 等待首帧超时 package=$packageName displayId=$displayId " +
                        "retry=$firstFrameRetryCount"
            )
            display.expectFirstFrame(null)
            if (firstFrameRetryCount < MAX_FIRST_FRAME_RETRY &&
                display.virtualDisplayDisplayId == displayId
            ) {
                firstFrameRetryCount++
                AppLog.logW("AppWindowHostView 自动关闭并重新打开窗口 package=$packageName")
                display.releaseVirtualDisplay()
                currentPackage = null
                content.showLaunchLoading(SystemClock.elapsedRealtime())
                startLaunch(packageName, label, isRetry = true)
            } else {
                failLaunch(packageName)
            }
        }
        firstFrameTimeout = timeout
        mainHandler.postDelayed(timeout, FIRST_FRAME_TIMEOUT_MS)
        display.expectFirstFrame {
            if (!waitingFirstFrame || display.virtualDisplayDisplayId != displayId) {
                return@expectFirstFrame
            }
            waitingFirstFrame = false
            firstFrameTimeout?.let { mainHandler.removeCallbacks(it) }
            firstFrameTimeout = null
            hideLaunchLoading()
            notifyLaunchSettled()
            AppLog.logI(
                "AppWindowHostView 首帧已显示 package=$packageName displayId=$displayId"
            )
        }
    }

    private fun cancelFirstFrameWait() {
        waitingFirstFrame = false
        firstFrameTimeout?.let { mainHandler.removeCallbacks(it) }
        firstFrameTimeout = null
        display.expectFirstFrame(null)
    }

    /** 虚拟屏创建失败 / startActivity 失败：直接显示打开失败，不再重试。 */
    private fun failLaunch(packageName: String?) {
        cancelFirstFrameWait()
        AppLog.logW("AppWindowHostView 打开 APP 失败 package=$packageName")
        val label = requestedLabel
        hideLaunchLoading()
        // 已经创建出来的虚拟屏需要释放，避免残留。
        if (display.virtualDisplayDisplayId > 0) {
            display.releaseVirtualDisplay()
        }
        content.showLaunchError(packageName, label, R.string.window_start_failed)
        // 清空请求，避免窗口尺寸变化 / Surface 重建时又自动创建虚拟屏并重试。
        requestedPackage = null
        requestedLabel = null
        requestedLaunchIntent = null
        callbacks.onAppChanged(null)
        notifyLaunchSettled()
    }

    // ------------------------------------------------------------------ 加载态

    private fun showLaunchLoading() {
        content.showLaunchLoading(SystemClock.elapsedRealtime())
    }

    private fun hideLaunchLoading() {
        content.hideLaunchLoading()
    }

    private fun notifyLaunchSettled() {
        if (launchSettled) return
        launchSettled = true
        callbacks.onLaunchSettled()
    }

    // ------------------------------------------------------------------ 工具

    private fun stopCurrentApp() {
        val packageName = currentPackage ?: requestedPackage ?: return
        // 主动停止前先注销窗口应用进程监听，避免 force-stop 触发进程死亡回调后
        // 把这次“正常重启 / 切换应用”误判成系统强制休眠推送给 APP。
        val activeDisplayId = display.virtualDisplayDisplayId
        if (activeDisplayId > 0) {
            UserServiceClient.unregisterWindowApp(activeDisplayId)
        }
        // 普通安装的 APP 进程没有 FORCE_STOP_PACKAGES 权限，之前反射调用会静默失败，
        // 导致切换分辨率 / DPI 后目标 APP 进程仍存活并缓存旧的 DisplayMetrics /
        // React Native 逻辑尺寸，重新打开页面时宽高仍是旧值而被截断。
        // 这里优先交给已连接的 UserService（shell / root / 系统签名进程）强制停止；
        // 失败时再保留原 APP 进程反射兜底。
        val stoppedByService = UserServiceClient.forceStopPackage(context, packageName)
        if (stoppedByService) {
            AppLog.logI("AppWindowHostView 已通过 UserService 强制停止 $packageName")
            return
        }
        val manager = context.getSystemService(ActivityManager::class.java) ?: return
        runCatching {
            manager.javaClass.methods.firstOrNull { method ->
                method.name == "forceStopPackage" &&
                        method.parameterTypes.size == 1 &&
                        method.parameterTypes[0] == String::class.java
            }?.invoke(manager, packageName)
        }
    }

    private fun resolveLabel(packageName: String): String = runCatching {
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(packageName)

    private companion object {
        const val TAG = "AppWindowHost"
        const val FLAG_RESIZEABLE_FOR_SCREENS = 0x00001000

        /** startActivity 成功后等待首个输出帧的上限。 */
        const val FIRST_FRAME_TIMEOUT_MS = 5_000L

        /** 首帧超时后自动“关闭再打开”的最大次数。 */
        const val MAX_FIRST_FRAME_RETRY = 1

        /** 虚拟屏创建失败后的自动重试次数与间隔。 */
        const val MAX_DISPLAY_CREATE_RETRY = 1
        const val DISPLAY_CREATE_RETRY_DELAY_MS = 500L

        /** 触摸注入卡死恢复的最小间隔，避免连续失败时反复拉起应用。 */
        const val REFOCUS_MIN_INTERVAL_MS = 5_000L

        /** 触摸卡死统计窗口：窗口内反复卡死才升级为重建虚拟屏。 */
        const val TOUCH_STUCK_WINDOW_MS = 30_000L

        /** 触摸卡死窗口内上报多少次后重建虚拟屏。 */
        const val TOUCH_STUCK_ESCALATE_COUNT = 3
    }
}

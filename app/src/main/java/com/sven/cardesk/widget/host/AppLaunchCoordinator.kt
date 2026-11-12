package com.sven.cardesk.widget.host

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.View
import com.sven.cardesk.R
import com.sven.cardesk.core.display.ScrcpyAppLauncher
import com.sven.cardesk.core.display.SecondaryDisplayManager
import com.sven.cardesk.core.log.AppLog
import java.util.concurrent.ExecutorService

/**
 * 应用启动流程层。
 *
 * <p>负责“把应用打开到窗口虚拟屏”的全过程：startActivity、兼容启动、
 * 首帧成功判定、启动校验、看门狗与自动恢复。它不直接操作 View，
 * 只通过 [WindowContentUiHelper] 和 [WindowDisplayController] 完成具体动作。</p>
 */
class AppLaunchCoordinator(
    private val context: Context,
    private val packageManager: PackageManager,
    private val mainHandler: Handler,
    private val launchCompatExecutor: ExecutorService,
    private val display: WindowDisplayController,
    private val content: WindowContentUiHelper,
    private val task: WindowTaskHelper,
    private val callbacks: Callbacks,
) {

    interface Callbacks {
        fun onAppChanged(label: String?)
        fun onLaunchSettled()
    }

    /** 本次启动已经完成（成功显示或失败），用于开机恢复时串行启动下一个窗口。 */
    private var launchSettled = false

    private var requestedPackage: String? = null
    private var requestedLabel: String? = null
    private var currentPackage: String? = null
    private var currentAppResizeable = true

    private var pendingWindowRestore: String? = null
    private var pendingServerRestart = false

    private var launchRecoveryAttempts = 0
    private var launchRecoveryPending = false
    private var displayCreateRetryCount = 0
    private var displayCreateRetryPending = false
    private var launchWatchdogStage = 0

    private var pendingLaunchVerify: Runnable? = null
    private var pendingLaunchWatchdog: Runnable? = null
    private var pendingLoadingTimeout: Runnable? = null
    private var pendingFirstFrameFallback: Runnable? = null

    private val contentReadyDetector = WindowContentReadyDetector()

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

    fun launchApp(packageName: String, label: String? = null) {
        startLaunch(packageName, label, isRecovery = false)
    }

    fun clearApp() {
        cancelLaunchVerification()
        launchRecoveryAttempts = 0
        launchRecoveryPending = false
        pendingServerRestart = false
        displayCreateRetryPending = false
        AppLog.logI("AppWindowHostView 解绑应用 $currentPackageName")
        hideLaunchLoading()
        stopCurrentApp()
        requestedPackage = null
        requestedLabel = null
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
        task.stopPinning()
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
            startLaunch(packageName, null, isRecovery = false)
            false
        }
    }

    fun restoreInWindowIfNeeded() {
        val packageName = pendingWindowRestore ?: return
        pendingWindowRestore = null
        launchApp(packageName)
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
        AppLog.logW(
            "AppWindowHostView MySuperServer 断开，暂停窗口 " +
                    "${requestedLabel ?: requestedPackage}"
        )
        cancelLaunchVerification()
        cancelLaunchWatchdog()
        cancelLoadingTimeout()
        cancelFirstFrameFallback()
        launchRecoveryPending = false
        launchRecoveryAttempts = 0
        displayCreateRetryPending = false
        display.releaseForServerRestart()
        task.cancelAll()
        contentReadyDetector.cancel()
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
        startLaunch(packageName, requestedLabel, isRecovery = false)
    }

    // ------------------------------------------------------------------ 虚拟屏回调

    fun onDisplayCreated() {
        launchRequestedApp()
    }

    fun onDisplayCreateFailed() {
        if (displayCreateRetryCount < MAX_DISPLAY_CREATE_RETRIES &&
            content.launchInProgress &&
            requestedPackage != null
        ) {
            displayCreateRetryCount++
            displayCreateRetryPending = true
            AppLog.logW("AppWindowHostView 第 $displayCreateRetryCount 次重试创建虚拟屏")
            mainHandler.postDelayed({
                displayCreateRetryPending = false
                if (content.launchInProgress &&
                    requestedPackage != null &&
                    !pendingServerRestart &&
                    display.virtualDisplayDisplayId <= 0 &&
                    display.hasOutputSurface
                ) {
                    display.createVirtualDisplay()
                }
            }, DISPLAY_CREATE_RETRY_DELAY_MS)
            return
        }
        recoverLaunch(
            reason = "create virtual display failed",
            titleRes = R.string.window_display_failed
        )
    }

    fun onDisplayReleased() {
        // 与原实现保持一致：虚拟屏释放后，本次启动校验必须同步作废。
        cancelLaunchVerification()
        cancelFirstFrameFallback()
        currentPackage = null
        contentReadyDetector.cancel()
        task.cancelAll()
    }

    fun onDisplayResized(displayId: Int, width: Int, height: Int) {
        if (currentAppResizeable) {
            task.scheduleResize(displayId, width, height)
        }
    }

    /**
     * TextureView 帧回调。
     *
     * <p>这是“画面是否真正打开”的主判定入口：只有帧回调持续到达，并且当前帧
     * 不是黑屏 / 空白时，才认为应用已经显示成功，隐藏加载动画并结束本次启动等待。</p>
     */
    fun onFrameUpdated() {
        if (!content.launchInProgress) return
        val packageName = requestedPackage ?: return
        val displayId = display.virtualDisplayDisplayId
        if (displayId <= 0) return
        if (!contentReadyDetector.matches(packageName, displayId)) return
        val elapsed = SystemClock.elapsedRealtime() - content.launchLoadingStartedAt
        val ready = contentReadyDetector.onFrame(elapsed) { isFrameUsable() }
        if (!ready) return
        handleContentReady(packageName, displayId, elapsed)
    }

    private fun handleContentReady(packageName: String, displayId: Int, elapsed: Long) {
        if (!content.launchInProgress) return
        if (requestedPackage != packageName || display.virtualDisplayDisplayId != displayId) {
            return
        }
        AppLog.logI(
            "AppWindowHostView 首帧画面已就绪 package=$packageName " +
                    "displayId=$displayId elapsed=${elapsed}ms"
        )
        hideLaunchLoading()
        cancelLaunchVerification()
        notifyLaunchSettled()
    }

    /**
     * 个别静态页面在“重新打开同一个应用”时不会再产生新的帧回调。
     * 首帧判定仍以 onSurfaceTextureUpdated 为主，这里只做一次延迟兜底，
     * 避免用户一直停留在加载动画上。
     */
    private fun scheduleFirstFrameFallback(packageName: String, displayId: Int) {
        cancelFirstFrameFallback()
        val runnable = Runnable {
            pendingFirstFrameFallback = null
            if (!content.launchInProgress) return@Runnable
            if (requestedPackage != packageName ||
                display.virtualDisplayDisplayId != displayId ||
                !contentReadyDetector.matches(packageName, displayId)
            ) {
                return@Runnable
            }
            if (!isFrameUsable()) return@Runnable
            handleContentReady(
                packageName,
                displayId,
                SystemClock.elapsedRealtime() - content.launchLoadingStartedAt
            )
        }
        pendingFirstFrameFallback = runnable
        mainHandler.postDelayed(runnable, FIRST_FRAME_FALLBACK_DELAY_MS)
    }

    // ------------------------------------------------------------------ 启动流程

    private fun startLaunch(packageName: String, label: String?, isRecovery: Boolean) {
        if (!isRecovery || requestedPackage != packageName) {
            launchRecoveryAttempts = 0
            launchRecoveryPending = false
        }
        if (!isRecovery) {
            pendingServerRestart = false
        }
        cancelLaunchVerification()
        displayCreateRetryCount = 0
        displayCreateRetryPending = false
        launchWatchdogStage = 0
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
        if (display.virtualDisplayDisplayId > 0) {
            stopCurrentApp()
            display.releaseVirtualDisplay()
        }
        if (display.virtualDisplayDisplayId <= 0 && display.hasOutputSurface) {
            // 虚拟屏在 superServer 进程中创建，完成后由回调继续启动应用。
            display.createVirtualDisplay()
        } else {
            launchRequestedApp()
        }
    }

    private fun launchRequestedApp() {
        val packageName = requestedPackage ?: return
        val label = requestedLabel ?: resolveLabel(packageName)
        val displayId = display.virtualDisplayDisplayId
        if (displayId <= 0) return
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent == null) {
            Log.w(TAG, "No launch intent for $packageName; trying scrcpy-style fallback")
            launchWithCompatibility(packageName, label, displayId)
            return
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolved = packageManager.resolveActivity(launchIntent, 0)
        val activityInfo = resolved?.activityInfo
        val resizeableField = runCatching {
            ActivityInfo::class.java.getField("resizeableActivity")
        }.getOrNull()
        val declaresResizeable = resizeableField != null && activityInfo != null &&
                runCatching { resizeableField.getBoolean(activityInfo) }.getOrDefault(false)
        currentAppResizeable = activityInfo != null &&
                (declaresResizeable || (activityInfo.flags and FLAG_RESIZEABLE_FOR_SCREENS) != 0)
        val options = ActivityOptions.makeBasic()
            .setLaunchDisplayId(displayId)
            .setLaunchBounds(Rect(0, 0, display.displayWidth, display.displayHeight))
        try {
            context.startActivity(launchIntent, options.toBundle())
            markLaunchSuccess(packageName, label, displayId)
            scheduleLaunchVerification(packageName, label, displayId)
        } catch (error: Exception) {
            Log.w(
                TAG,
                "Unable to launch $packageName in window; trying scrcpy-style fallback",
                error
            )
            launchWithCompatibility(packageName, label, displayId)
        }
    }

    private fun markLaunchSuccess(packageName: String, label: String, displayId: Int) {
        currentPackage = packageName
        launchRecoveryAttempts = 0
        launchRecoveryPending = false
        task.startPinning(packageName, displayId)
        content.showAppContent()
        callbacks.onAppChanged(label)
        if (content.launchInProgress) {
            // startActivity 返回不代表应用已经画出第一帧；继续显示加载动画，
            // 等 TextureView 的 onSurfaceTextureUpdated 回调确认画面后隐藏。
            contentReadyDetector.begin(packageName, displayId)
            scheduleFirstFrameFallback(packageName, displayId)
        } else {
            hideLaunchLoading()
        }
        AppLog.logI("AppWindowHostView 显示应用 $packageName 于虚拟屏 displayId=$displayId")
    }

    /**
     * 部分应用会静默忽略 launchDisplayId。如果没有任何任务出现（且任务固定
     * 看门狗也无法迁移已有任务），则改用 scrcpy 的 `am start --display` 机制。
     */
    private fun scheduleLaunchVerification(packageName: String, label: String, displayId: Int) {
        cancelLaunchVerification()
        val runnable = Runnable {
            if (requestedPackage != packageName ||
                display.virtualDisplayDisplayId != displayId
            ) {
                return@Runnable
            }
            // 出现可见画面即说明常规启动成功，即使在该 ROM 上
            // 无法枚举到任务。
            if (!isWindowContentBlank()) return@Runnable
            launchCompatExecutor.execute {
                if (requestedPackage != packageName) return@execute
                if (SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)) {
                    if (display.renderer != null) {
                        mainHandler.post { fallbackToDirectDisplay() }
                    }
                    return@execute
                }
                if (SecondaryDisplayManager.hasTaskForPackage(packageName)) {
                    SecondaryDisplayManager.pinTasksToDisplay(packageName, displayId)
                    return@execute
                }
                val outcome = ScrcpyAppLauncher.launch(context, packageName, displayId)
                mainHandler.post {
                    if (requestedPackage != packageName ||
                        display.virtualDisplayDisplayId != displayId
                    ) {
                        return@post
                    }
                    if (outcome.success) {
                        markLaunchSuccess(packageName, label, displayId)
                    } else {
                        task.stopPinning()
                        recoverLaunch(
                            reason = "launch verification failed: ${outcome.message}"
                        )
                    }
                }
            }
        }
        pendingLaunchVerify = runnable
        mainHandler.postDelayed(runnable, LAUNCH_VERIFY_DELAY_MS)
    }

    private fun launchWithCompatibility(packageName: String, label: String, displayId: Int) {
        cancelLaunchVerification()
        // 兼容启动阶段继续显示加载动画，不再显示应用占位 / 兼容启动文字。
        showLaunchLoading()
        launchCompatExecutor.execute {
            if (requestedPackage != packageName) return@execute
            val outcome = ScrcpyAppLauncher.launch(context, packageName, displayId)
            mainHandler.post {
                if (requestedPackage != packageName ||
                    display.virtualDisplayDisplayId != displayId
                ) {
                    return@post
                }
                if (outcome.success) {
                    markLaunchSuccess(packageName, label, displayId)
                } else {
                    Log.w(TAG, "Compatibility launch failed for $packageName: ${outcome.message}")
                    task.stopPinning()
                    recoverLaunch(
                        reason = "compatibility launch failed: ${outcome.message}"
                    )
                }
            }
        }
    }

    /**
     * 如果 GL 输出持续为黑屏（例如受保护内容无法被该
     * EGL 上下文采样），则把虚拟屏切回直接的 TextureView surface。
     */
    private fun fallbackToDirectDisplay() {
        try {
            if (display.fallbackToDirectOutput()) {
                Log.i(TAG, "Fell back to direct TextureView display output")
            }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to fall back to direct display output", error)
        }
    }

    // ------------------------------------------------------------------ 加载态 / 看门狗

    private fun showLaunchLoading() {
        cancelLoadingTimeout()
        cancelFirstFrameFallback()
        contentReadyDetector.cancel()
        content.showLaunchLoading(SystemClock.elapsedRealtime())
        scheduleLoadingTimeout()
        scheduleLaunchWatchdog()
    }

    private fun hideLaunchLoading() {
        cancelLoadingTimeout()
        cancelLaunchWatchdog()
        cancelFirstFrameFallback()
        contentReadyDetector.cancel()
        content.hideLaunchLoading()
    }

    /**
     * 加载动画最长展示时间。超过后仍没有首帧时，隐藏加载态并交给启动校验 /
     * 看门狗继续判断，避免用户永久停留在 loading。
     */
    private fun scheduleLoadingTimeout() {
        cancelLoadingTimeout()
        val startedAt = content.launchLoadingStartedAt
        val runnable = Runnable {
            pendingLoadingTimeout = null
            if (!content.launchInProgress) return@Runnable
            if (requestedPackage == null) return@Runnable
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            AppLog.logW(
                "AppWindowHostView 等待首帧超时，隐藏加载动画 " +
                        "package=$requestedPackage elapsed=${elapsed}ms"
            )
            hideLaunchLoading()
            notifyLaunchSettled()
        }
        pendingLoadingTimeout = runnable
        mainHandler.postDelayed(runnable, LOADING_MAX_SHOW_MS)
    }

    /**
     * 打开第三方应用的总兜底：
     * 1. 5 秒仍无画面时尝试一次兼容启动 / 重新创建虚拟屏；
     * 2. 10 秒仍无画面时显示失败提示，避免永久停在 loading。
     */
    private fun scheduleLaunchWatchdog() {
        cancelLaunchWatchdog()
        val runnable = object : Runnable {
            override fun run() {
                if (!content.launchInProgress) return
                val packageName = requestedPackage ?: return
                if (launchWatchdogStage == 0) {
                    launchWatchdogStage = 1
                    val displayId = display.virtualDisplayDisplayId
                    AppLog.logW(
                        "AppWindowHostView 启动 5s 仍未显示画面，尝试恢复 " +
                                "package=$packageName displayId=$displayId " +
                                "creating=${display.virtualDisplayDisplayId <= 0} " +
                                "current=$currentPackage"
                    )
                    if (displayId > 0) {
                        // 虚拟屏已存在但没有完成 startActivity 标记，重新发起一次启动；
                        // 已标记成功时只需等待首帧 / loading 的 5 秒上限。
                        if (currentPackage == null) {
                            launchRequestedApp()
                        }
                    } else if (!display.isCreatingDisplay &&
                        !displayCreateRetryPending &&
                        !pendingServerRestart &&
                        display.hasOutputSurface
                    ) {
                        displayCreateRetryCount = 0
                        displayCreateRetryPending = false
                        display.createVirtualDisplay()
                    }
                    mainHandler.postDelayed(this, LAUNCH_WATCHDOG_SECOND_MS)
                    return
                }

                val elapsed = SystemClock.elapsedRealtime() - content.launchLoadingStartedAt
                // 虚拟屏首次创建 / 自动重试仍在进行时不要提前恢复，
                // 否则会和新任务并发，反而把一次瞬时慢启动变成真正失败。
                if (isDisplayCreateBusy() && elapsed < LAUNCH_HARD_TIMEOUT_MS) {
                    mainHandler.postDelayed(this, LAUNCH_WATCHDOG_POLL_MS)
                    return
                }
                AppLog.logW(
                    "AppWindowHostView 启动超时，尝试自动恢复 " +
                            "package=$packageName elapsed=${elapsed}ms"
                )
                recoverLaunch("launch timeout elapsed=${elapsed}ms")
            }
        }
        pendingLaunchWatchdog = runnable
        mainHandler.postDelayed(runnable, LAUNCH_WATCHDOG_FIRST_MS)
    }

    private fun isDisplayCreateBusy(): Boolean =
        display.isCreatingDisplay || displayCreateRetryPending

    /**
     * 自动执行一次用户“关闭窗口再重新打开”的恢复流程。
     *
     * <p>虚拟屏创建 / 兼容启动偶尔会受 MySuperServer 重建、UserService 初始化、
     * 任务迁移等瞬时状态影响。直接报错会让用户以为应用无法打开，实际上释放
     * 虚拟屏、force-stop 目标应用后重新走一遍启动流程通常就能成功。</p>
     */
    private fun recoverLaunch(reason: String, titleRes: Int = R.string.window_start_failed) {
        val packageName = requestedPackage ?: return
        if (launchRecoveryPending) return
        if (launchRecoveryAttempts >= MAX_LAUNCH_RECOVERY_ATTEMPTS) {
            AppLog.logW(
                "AppWindowHostView 自动恢复失败，显示错误 package=$packageName reason=$reason"
            )
            showLaunchError(packageName, titleRes)
            callbacks.onAppChanged(null)
            return
        }
        launchRecoveryAttempts++
        launchRecoveryPending = true
        AppLog.logW(
            "AppWindowHostView 第 $launchRecoveryAttempts 次自动恢复 " +
                    "package=$packageName reason=$reason"
        )
        cancelLaunchVerification()
        cancelLaunchWatchdog()
        cancelLoadingTimeout()
        contentReadyDetector.cancel()
        hideLaunchLoading()
        // 模拟用户关闭窗口：先停掉目标应用，再释放虚拟屏，最后延迟重开。
        stopCurrentApp()
        display.releaseVirtualDisplay()
        mainHandler.postDelayed({
            launchRecoveryPending = false
            if (requestedPackage != packageName) return@postDelayed
            AppLog.logI("AppWindowHostView 自动恢复重新打开 $packageName")
            startLaunch(packageName, requestedLabel, isRecovery = true)
        }, LAUNCH_RECOVERY_DELAY_MS)
    }

    private fun showLaunchError(packageName: String?, titleRes: Int) {
        hideLaunchLoading()
        content.showLaunchError(packageName, requestedLabel, titleRes)
        notifyLaunchSettled()
    }

    private fun notifyLaunchSettled() {
        if (launchSettled) return
        launchSettled = true
        callbacks.onLaunchSettled()
    }

    private fun cancelLaunchVerification() {
        pendingLaunchVerify?.let { mainHandler.removeCallbacks(it) }
        pendingLaunchVerify = null
    }

    private fun cancelLaunchWatchdog() {
        pendingLaunchWatchdog?.let { mainHandler.removeCallbacks(it) }
        pendingLaunchWatchdog = null
    }

    private fun cancelLoadingTimeout() {
        pendingLoadingTimeout?.let { mainHandler.removeCallbacks(it) }
        pendingLoadingTimeout = null
    }

    private fun cancelFirstFrameFallback() {
        pendingFirstFrameFallback?.let { mainHandler.removeCallbacks(it) }
        pendingFirstFrameFallback = null
    }

    // ------------------------------------------------------------------ 画面判定

    /**
     * 当前帧是否可以作为“应用画面已打开”的证据。
     * GL 路径直接复用渲染器已计算出的黑屏状态；直接 Surface 路径采样一次位图。
     */
    private fun isFrameUsable(): Boolean {
        // GL 路径已计算黑屏状态时优先使用，避免不必要的位图读回；
        // 最终仍以 TextureView 的实际输出为准，兼容没有接单助手监听的场景。
        val renderer = display.renderer
        if (renderer != null && renderer.isRunning() &&
            renderer.hasContentState() && renderer.isContentBlack()
        ) {
            return false
        }
        return !isWindowContentBlank(LOADING_SAMPLE_SIZE, LOADING_SAMPLE_SIZE)
    }

    private fun isWindowContentBlank(
        targetWidth: Int = 0,
        targetHeight: Int = 0
    ): Boolean {
        val bitmap = captureWindowBitmap(targetWidth, targetHeight) ?: return true
        return try {
            val stepX = maxOf(1, bitmap.width / BLANK_CHECK_SAMPLE)
            val stepY = maxOf(1, bitmap.height / BLANK_CHECK_SAMPLE)
            var bright = 0
            var total = 0
            var y = stepY / 2
            while (y < bitmap.height) {
                var x = stepX / 2
                while (x < bitmap.width) {
                    val pixel = bitmap.getPixel(x, y)
                    val r = pixel shr 16 and 0xFF
                    val g = pixel shr 8 and 0xFF
                    val b = pixel and 0xFF
                    if (r + g + b > 36) bright++
                    total++
                    x += stepX
                }
                y += stepY
            }
            total == 0 || bright.toFloat() / total < 0.01f
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun captureWindowBitmap(targetWidth: Int, targetHeight: Int): Bitmap? {
        val texture = content.textureView
        if (!texture.isAttachedToWindow) return null
        if (display.virtualDisplayDisplayId <= 0) return null
        if (currentPackage == null) return null
        if (!texture.isAvailable || texture.visibility != View.VISIBLE) return null
        val width = if (targetWidth > 0) {
            targetWidth
        } else {
            display.displayWidth.takeIf { it > 0 } ?: texture.width
        }
        val height = if (targetHeight > 0) {
            targetHeight
        } else {
            display.displayHeight.takeIf { it > 0 } ?: texture.height
        }
        if (width <= 0 || height <= 0) return null
        return runCatching { texture.getBitmap(width, height) }.getOrNull()
    }

    // ------------------------------------------------------------------ 工具

    private fun stopCurrentApp() {
        val packageName = currentPackage ?: requestedPackage ?: return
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
        const val LAUNCH_VERIFY_DELAY_MS = 4_000L
        const val LOADING_MAX_SHOW_MS = 5_000L
        const val LOADING_SAMPLE_SIZE = 96
        const val FIRST_FRAME_FALLBACK_DELAY_MS = 400L
        const val LAUNCH_WATCHDOG_FIRST_MS = 5_000L
        const val LAUNCH_WATCHDOG_SECOND_MS = 5_000L
        const val LAUNCH_WATCHDOG_POLL_MS = 2_000L
        const val LAUNCH_HARD_TIMEOUT_MS = 20_000L
        const val MAX_DISPLAY_CREATE_RETRIES = 2
        const val DISPLAY_CREATE_RETRY_DELAY_MS = 1_200L
        const val LAUNCH_RECOVERY_DELAY_MS = 600L
        const val MAX_LAUNCH_RECOVERY_ATTEMPTS = 1
        const val BLANK_CHECK_SAMPLE = 20
        const val FLAG_RESIZEABLE_FOR_SCREENS = 0x00001000
    }
}

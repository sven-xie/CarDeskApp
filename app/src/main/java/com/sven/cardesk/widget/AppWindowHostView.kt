package com.sven.cardesk.widget

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.ui.SettingsActivity
import com.sven.cardesk.core.display.ScrcpyAppLauncher
import com.sven.cardesk.core.display.SecondaryDisplayManager
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ViewAppWindowContentBinding
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.orderassistant.OrderAssistantWindow
import com.sven.cardesk.orderassistant.OcrFrame
import com.sven.cardesk.orderassistant.OrderOcrHelper
import com.sven.cardesk.orderassistant.RobotOrderBridge
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.IconUtils
import androidx.core.content.ContextCompat
import com.sven.cardesk.order.RemoteAdbManager
import com.sven.cardesk.orderassistant.OrderTypes
import com.sven.cardesk.superserver.DisplayFlagHelper
import com.sven.cardesk.superserver.ShizukuApiHelper
import com.sven.cardesk.userservice.UserServiceClient
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * 在桌面的单个窗口中承载第三方应用。
 *
 * 应用会被启动到应用自有的虚拟屏中。虚拟屏输出渲染到
 * TextureView，触摸事件则转发给虚拟屏。这样该应用的每个
 * Activity 都被限制在此窗口内。
 */
class AppWindowHostView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr), OrderAssistantWindow {

    var onQuickLaunchApp: ((AppInfo) -> Unit)? = null
    var onAllAppsClick: (() -> Unit)? = null
    var onAppChanged: ((String?) -> Unit)? = null

    /** 本次启动已经完成（成功显示或失败），用于开机恢复时串行启动下一个窗口。 */
    var onLaunchSettled: (() -> Unit)? = null
    var onWindowOrientationChanged: ((Boolean) -> Unit)? = null
    private var launchSettled = false

    private val content = ViewAppWindowContentBinding.inflate(
        LayoutInflater.from(context),
        this,
        true
    )
    private val packageManager = context.packageManager

    private var virtualDisplayDisplayId: Int = -1
    private var creatingVirtualDisplay = false
    private var displayCreateGeneration = 0
    private var outputSurface: Surface? = null
    private var glRenderer: OrderWindowRenderer? = null
    private var virtualDisplaySurface: Surface? = null

    @Volatile
    private var orderHashListener: ((OrderOcrHelper.RoiHashResult) -> Unit)? = null

    @Volatile
    private var hashRoiLeft = 0f

    @Volatile
    private var hashRoiTop = 0.8f

    @Volatile
    private var hashRoiRight = 1f

    @Volatile
    private var hashRoiBottom = 1f
    private var requestedPackage: String? = null
    private var requestedLabel: String? = null
    private var currentPackage: String? = null
    private var displayWidth = 0
    private var displayHeight = 0
    private var hostWidth = 0
    private var hostHeight = 0
    private var textureScale = 1f
    private var textureOffsetX = 0f
    private var textureOffsetY = 0f
    private var virtualDisplayDensity = 0
    private var currentAppResizeable = true
    private var resizeDeferred = false
    private var quickLaunchApps: List<AppInfo> = emptyList()
    private var appLaunchFailed = false
    private var launchInProgress = false
    private var launchRecoveryAttempts = 0
    private var launchRecoveryPending = false
    private var quickLaunchEnabled = true
    private var windowLandscape = false
    private var pendingWindowRestore: String? = null
    private var pendingServerRestart = false
    private val quickLaunchAdapter = QuickLaunchAdapter { app ->
        onQuickLaunchApp?.invoke(app)
    }
    private val taskPinHandler = Handler(Looper.getMainLooper())
    private var taskPinRunnable: Runnable? = null

    val currentPackageName: String?
        get() = currentPackage ?: requestedPackage

    val currentLabel: String?
        get() = requestedLabel

    private val inputSendExecutor = Executors.newSingleThreadExecutor()
    private val resizeTaskHandler = Handler(Looper.getMainLooper())
    private var pendingTaskResize: Runnable? = null
    private var lastTaskResizeAt = 0L
    private var latestResizeDisplayId = -1
    private var latestResizeWidth = 0
    private var latestResizeHeight = 0
    private val launchCompatExecutor = Executors.newSingleThreadExecutor()

    // 虚拟屏创建与“兼容启动”分开：兼容启动可能等待任务扫描/迁移数秒，
    // 不能阻塞下一个窗口的显示创建。
    private val displayCreateExecutor = Executors.newSingleThreadExecutor()
    private var pendingLaunchVerify: Runnable? = null
    private var pendingLoadingHide: Runnable? = null
    private var pendingLaunchWatchdog: Runnable? = null
    private var launchLoadingStartedAt = 0L
    private var displayCreateRetryCount = 0
    private var displayCreateRetryPending = false
    private var launchWatchdogStage = 0
    // 用户触摸与接单助手的自动点击共用同一个单线程队列：
    // 两路注入如果并发执行，InputDispatcher 会收到交错的手势流（DOWN 还没 UP
    // 又来了 DOWN），表现就是“日志注入成功但点击没反应”。
    private val orderGestureExecutor = inputSendExecutor
    private val displayManager =
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private var displayListenerRegistered = false
    private var orientationCheckRunnable: Runnable? = null
    private var lastOrientationChangeAt = 0L
    private val tipHandler = Handler(Looper.getMainLooper())
    private val launchTaskHandler = Handler(Looper.getMainLooper())
    private var tipHideRunnable: Runnable? = null
    private val desktopPreferences by lazy { DesktopPreferences(context) }

    init {
        isClickable = true
        isFocusable = true
        defaultFocusHighlightEnabled = false
        content.allAppsRow.defaultFocusHighlightEnabled = false
        content.quickLaunchList.defaultFocusHighlightEnabled = false
        content.appPlaceholder.defaultFocusHighlightEnabled = false
        content.allAppsRow.setOnClickListener { onAllAppsClick?.invoke() }
        content.orderAssistantStatusBar.setOnClickListener {
            runCatching {
                context.startActivity(
                    Intent(context, SettingsActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
        content.quickLaunchList.layoutManager = LinearLayoutManager(
            context,
            RecyclerView.HORIZONTAL,
            false
        )
        content.quickLaunchList.adapter = quickLaunchAdapter
        content.quickLaunchList.itemAnimator = null
        content.quickLaunchList.isNestedScrollingEnabled = false
        content.appTexture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                surfaceTexture: SurfaceTexture,
                width: Int,
                height: Int
            ) {
                hostWidth = width
                hostHeight = height
                val newSurface = Surface(surfaceTexture)
                val activeDisplayId = virtualDisplayDisplayId
                if (activeDisplayId > 0) {
                    // TextureView 的 Surface 被系统重建时，旧 VirtualDisplay
                    // 仍指向已经释放的 Surface，会表现为黑屏 / 启动校验失败。
                    // 这里优先把新 Surface 重新绑定到现有虚拟屏，避免必须
                    // 关闭窗口再重新打开才能恢复。
                    val display = displayManager.getDisplay(activeDisplayId)
                    if (display == null || !display.isValid) {
                        AppLog.logW(
                            "AppWindowHostView 虚拟屏已失效 displayId=$activeDisplayId，重建"
                        )
                        val oldSurface = outputSurface
                        outputSurface = newSurface
                        if (oldSurface !== newSurface) oldSurface?.release()
                        updateSurfaceBufferSize()
                        releaseVirtualDisplay()
                        if (requestedPackage != null &&
                            !resizeDeferred &&
                            !pendingServerRestart
                        ) {
                            createVirtualDisplay()
                        }
                        return
                    }
                    rebindOutputSurface(newSurface, activeDisplayId)
                    return
                }
                updateSurfaceBufferSize()
                glRenderer?.stop()
                glRenderer = null
                virtualDisplaySurface = null
                outputSurface?.release()
                outputSurface = newSurface
                if (requestedPackage != null &&
                    !resizeDeferred &&
                    !pendingServerRestart
                ) {
                    createVirtualDisplay()
                    launchRequestedApp()
                }
            }

            override fun onSurfaceTextureSizeChanged(
                surfaceTexture: SurfaceTexture,
                width: Int,
                height: Int
            ) {
                hostWidth = width
                hostHeight = height
                if (resizeDeferred) {
                    return
                }
                updateSurfaceBufferSize()
                resizeVirtualDisplay(width, height)
            }

            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                releaseVirtualDisplay()
                outputSurface?.release()
                outputSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
        }
    }

    fun launchApp(packageName: String, label: String? = null) {
        startLaunch(packageName, label, isRecovery = false)
    }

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
        onAppChanged?.invoke(requestedLabel)
        if (currentPackage == packageName && virtualDisplayDisplayId > 0) {
            launchRequestedApp()
            return
        }
        if (virtualDisplayDisplayId > 0) {
            stopCurrentApp()
            releaseVirtualDisplay()
        }
        if (virtualDisplayDisplayId <= 0 && outputSurface != null) {
            // 虚拟屏在 superServer 进程中创建，完成后由回调继续启动应用。
            createVirtualDisplay()
        } else {
            launchRequestedApp()
        }
    }

    fun clearApp() {
        cancelLaunchVerification()
        launchRecoveryAttempts = 0
        launchRecoveryPending = false
        pendingServerRestart = false
        displayCreateRetryPending = false
        AppLog.logI("AppWindowHostView 解绑应用 ${currentPackageName}")
        hideLaunchLoading()
        stopCurrentApp()
        requestedPackage = null
        requestedLabel = null
        pendingWindowRestore = null
        releaseVirtualDisplay()
        if (quickLaunchEnabled) showQuickLaunch() else showEmptyWindowPlaceholder()
        onAppChanged?.invoke(null)
    }

    fun openOnDefaultDisplay(): Boolean {
        val packageName = currentPackage ?: requestedPackage ?: return false
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        stopTaskPinning()
        releaseVirtualDisplay()
        pendingWindowRestore = packageName
        val options = ActivityOptions.makeBasic()
            .setLaunchDisplayId(Display.DEFAULT_DISPLAY)
        return runCatching {
            context.startActivity(launchIntent, options.toBundle())
            true
        }.getOrElse {
            Log.w(TAG, "Unable to open $packageName on the default display", it)
            pendingWindowRestore = null
            launchApp(packageName)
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
        pendingLaunchWatchdog?.let { launchTaskHandler.removeCallbacks(it) }
        pendingLaunchWatchdog = null
        pendingLoadingHide?.let { launchTaskHandler.removeCallbacks(it) }
        pendingLoadingHide = null
        launchRecoveryPending = false
        launchRecoveryAttempts = 0
        displayCreateRetryPending = false
        displayCreateGeneration++
        creatingVirtualDisplay = false
        virtualDisplayDisplayId = -1
        stopTaskPinning()
        glRenderer?.stop()
        glRenderer = null
        virtualDisplaySurface = null
        displayWidth = 0
        displayHeight = 0
        virtualDisplayDensity = 0
        currentPackage = null
        appLaunchFailed = false
        stopCurrentApp()
        showWaitingForServer()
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

    private fun showWaitingForServer() {
        content.appTexture.visibility = View.VISIBLE
        content.appPlaceholder.visibility = View.GONE
        content.placeholderStatus.visibility = View.GONE
        content.placeholderAppIcon.visibility = View.GONE
        content.launchLoadingText.text = context.getString(R.string.window_waiting_server)
        content.launchLoading.visibility = View.VISIBLE
        launchInProgress = true
    }

    fun setResizeDeferred(deferred: Boolean) {
        resizeDeferred = deferred
        if (deferred) {
            if (virtualDisplayDisplayId > 0) {
                content.appTexture.visibility = View.INVISIBLE
            }
            return
        }
        content.quickLaunchList.post {
            updateQuickLaunchLayout()
            if (virtualDisplayDisplayId <= 0 &&
                outputSurface != null &&
                requestedPackage != null &&
                !pendingServerRestart &&
                width > 0 &&
                height > 0
            ) {
                createVirtualDisplay()
            } else {
                resizeVirtualDisplay(width, height)
                if (virtualDisplayDisplayId > 0 && currentPackage != null) {
                    content.appTexture.visibility = View.VISIBLE
                }
                AppLog.logI(
                    "AppWindowHostView resize 完成 ${width}x$height 包名=$currentPackage"
                )
            }
        }
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        hostWidth = width
        hostHeight = height
        if (resizeDeferred) {
            return
        }
        updateSurfaceBufferSize()
        content.quickLaunchList.post {
            updateQuickLaunchLayout()
            if (virtualDisplayDisplayId <= 0 &&
                outputSurface != null &&
                requestedPackage != null &&
                !pendingServerRestart &&
                width > 0 &&
                height > 0
            ) {
                createVirtualDisplay()
            } else {
                resizeVirtualDisplay(width, height)
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        registerDisplayListener()
        scheduleDisplayOrientationCheck()
        if (content.appTexture.isAvailable && outputSurface == null && width > 0 && height > 0) {
            val surfaceTexture = content.appTexture.surfaceTexture ?: return
            hostWidth = width
            hostHeight = height
            updateSurfaceBufferSize()
            glRenderer?.stop()
            glRenderer = null
            virtualDisplaySurface = null
            outputSurface = Surface(surfaceTexture)
            if (requestedPackage != null && !resizeDeferred && !pendingServerRestart) {
                createVirtualDisplay()
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        unregisterDisplayListener()
        // releaseVirtualDisplay() 内部会先补发 CANCEL，清掉残留的按下状态。
        releaseVirtualDisplay()
        outputSurface?.release()
        outputSurface = null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (currentPackage == null || virtualDisplayDisplayId <= 0) {
            return super.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestFocus()
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        forwardTouch(event)
        return true
    }

    private fun createRenderer(): OrderWindowRenderer {
        if (!desktopPreferences.orderAssistantEnabled) {
            return WindowGlRenderer()
        }
        // 使用复制而来的 CarPhoneExtention 管线（OpenGLRunner + RemoteRobotOrderHelper）。
        RobotOrderBridge.syncSettings(
            enabled = true,
            disabledPackages = desktopPreferences.orderAssistantDisabledPackages()
        )
        return WindowGlRenderer()
    }

    private fun createVirtualDisplay() {
        if (creatingVirtualDisplay || virtualDisplayDisplayId > 0) return
        val displaySurface = outputSurface ?: return
        val targetWidth = if (hostWidth > 0) hostWidth else width
        val targetHeight = if (hostHeight > 0) hostHeight else height
        if (targetWidth <= 0 || targetHeight <= 0) return
        val oldWidth = displayWidth
        val oldHeight = displayHeight
        displayWidth = targetWidth
        displayHeight = targetHeight
        updateSurfaceBufferSize()
        virtualDisplayDensity = displayDensityDpi(targetWidth, targetHeight)
        val width = targetWidth
        val height = targetHeight
        val density = virtualDisplayDensity
        val name = "${SecondaryDisplayManager.WINDOW_DISPLAY_PREFIX}${hashCode()}"

        // 每个窗口一个 GL 渲染器：superServer 创建的虚拟屏写入渲染器的
        // SurfaceTexture，GL 线程将其渲染到 TextureView 并计算 roiHash。
        val renderer = glRenderer ?: createRenderer().also { glRenderer = it }
        renderer.setRoi(hashRoiLeft, hashRoiTop, hashRoiRight, hashRoiBottom)
        val currentListener = orderHashListener
        val glInputSurface = renderer.start(
            displaySurface,
            width,
            height,
            currentListener?.let { callback ->
                WindowGlRenderer.Listener { hash, left, right, center, isBlack ->
                    callback(
                        OrderOcrHelper.RoiHashResult(hash, left, right, center, isBlack)
                    )
                }
            }
        )
        val surface: Surface
        if (glInputSurface != null) {
            virtualDisplaySurface = glInputSurface
            surface = glInputSurface
        } else {
            // 该 ROM 上 GL 不可用；保留旧的直接 TextureView 路径。
            glRenderer = null
            virtualDisplaySurface = null
            surface = displaySurface
        }

        creatingVirtualDisplay = true
        val generation = ++displayCreateGeneration
        displayCreateExecutor.execute {
            // 排队期间窗口可能已经关闭 / 重建，旧任务直接放弃，
            // 避免浪费一次最长 8 秒的 Binder 等待并阻塞新任务。
            if (generation != displayCreateGeneration) {
                return@execute
            }
            // 唯一创建入口：superServer 进程中的 UserService。
            var createdDisplayId = -1
            val displayId = runCatching {
                UserServiceClient.createVirtualDisplay(
                    context,
                    name, width, height, density, surface,
                    // root 环境下 MySuperServer 使用 SECURE + TRUSTED 虚拟屏，
                    // 让第三方应用带 FLAG_SECURE 的页面也能正常合成到窗口。
                    DisplayFlagHelper.getDisplayFlagForRoot()
                )
            }.onFailure {
                Log.w(
                    TAG,
                    "UserService createVirtualDisplay failed ",
                    it
                )
            }.getOrDefault(-1)
            if (displayId > 0) {
                createdDisplayId = displayId
                Log.i(
                    TAG,
                    "Created virtual display via superServer displayId=$displayId"
                )
            }

            launchTaskHandler.post {
                // 必须先判断 generation：旧任务的回调不能把新任务刚设置的
                // creatingVirtualDisplay 清成 false，否则看门狗会误判为“没有
                // 在创建”并提前报错，用户只能关闭窗口再重新打开。
                if (generation != displayCreateGeneration) {
                    if (createdDisplayId > 0) {
                        UserServiceClient.releaseVirtualDisplay(createdDisplayId)
                    }
                    return@post
                }
                creatingVirtualDisplay = false
                if (createdDisplayId <= 0) {
                    glRenderer?.stop()
                    glRenderer = null
                    virtualDisplaySurface = null
                    AppLog.logW(
                        "AppWindowHostView 创建虚拟屏失败 name=$name ${width}x$height " +
                                "retry=$displayCreateRetryCount"
                    )
                    // 服务端 / UserService 可能正在启动，短暂等待后重试，
                    // 避免一次瞬时失败就直接停在错误页。
                    if (displayCreateRetryCount < MAX_DISPLAY_CREATE_RETRIES &&
                        launchInProgress &&
                        requestedPackage != null
                    ) {
                        displayCreateRetryCount++
                        displayCreateRetryPending = true
                        AppLog.logW("AppWindowHostView 第 $displayCreateRetryCount 次重试创建虚拟屏")
                        launchTaskHandler.postDelayed({
                            displayCreateRetryPending = false
                            if (launchInProgress &&
                                requestedPackage != null &&
                                !pendingServerRestart &&
                                virtualDisplayDisplayId <= 0 &&
                                outputSurface != null
                            ) {
                                createVirtualDisplay()
                            }
                        }, DISPLAY_CREATE_RETRY_DELAY_MS)
                        return@post
                    }
                    recoverLaunch(
                        reason = "create virtual display failed",
                        titleRes = R.string.window_display_failed
                    )
                    return@post
                }

                // 创建期间窗口可能已经 detach / 重新绑定，释放服务端刚创建的分屏。
                if (!isAttachedToWindow || outputSurface !== displaySurface) {
                    UserServiceClient.releaseVirtualDisplay(createdDisplayId)
                    return@post
                }

                virtualDisplayDisplayId = createdDisplayId
                updateSurfaceBufferSize()
                val currentWidth = if (hostWidth > 0) hostWidth else this.width
                val currentHeight = if (hostHeight > 0) hostHeight else this.height
                if (currentWidth > 0 && currentHeight > 0 &&
                    (currentWidth != width || currentHeight != height)
                ) {
                    resizeVirtualDisplay(currentWidth, currentHeight)
                }
                AppLog.logI(
                    "AppWindowHostView 创建虚拟屏成功 name=$name ${width}x$height " +
                            "displayId=$createdDisplayId"
                )
                scheduleDisplayOrientationCheck()
                notifyOrderAssistantSizeChanged(oldWidth, oldHeight, width, height)

                val phonePushVideoInfo =
                    RemoteAdbManager.getInstance().getPhonePushVideoInfo(currentPackageName)
                phonePushVideoInfo?.displayId = createdDisplayId

                launchRequestedApp()
            }
        }
    }

    /**
     * TextureView Surface 被系统重建，但虚拟屏仍然有效时：
     * 重启 GL 渲染器并把新的输入 Surface 重新挂到虚拟屏上。
     *
     * 不能只释放旧 Surface 而不更新 VirtualDisplay，否则虚拟屏会继续向
     * 已销毁的 Surface 合成，窗口表现为黑屏，最后被启动校验误判为失败。
     */
    private fun rebindOutputSurface(newSurface: Surface, displayId: Int) {
        val width = if (displayWidth > 0) displayWidth else hostWidth
        val height = if (displayHeight > 0) displayHeight else hostHeight
        val oldSurface = outputSurface
        glRenderer?.stop()
        glRenderer = null
        virtualDisplaySurface = null
        outputSurface = newSurface
        updateSurfaceBufferSize()
        if (oldSurface !== newSurface) oldSurface?.release()

        if (width <= 0 || height <= 0) {
            UserServiceClient.setVirtualDisplaySurface(displayId, newSurface)
            return
        }

        val listener = orderHashListener?.let { callback ->
            WindowGlRenderer.Listener { hash, left, right, center, isBlack ->
                callback(OrderOcrHelper.RoiHashResult(hash, left, right, center, isBlack))
            }
        }
        val renderer = createRenderer()
        renderer.setRoi(hashRoiLeft, hashRoiTop, hashRoiRight, hashRoiBottom)
        val glInputSurface = runCatching {
            renderer.start(newSurface, width, height, listener)
        }.onFailure {
            Log.w(TAG, "Unable to restart GL renderer for new surface", it)
        }.getOrNull()
        if (glInputSurface != null) {
            glRenderer = renderer
            virtualDisplaySurface = glInputSurface
            UserServiceClient.setVirtualDisplaySurface(displayId, glInputSurface)
        } else {
            runCatching { renderer.stop() }
            glRenderer = null
            virtualDisplaySurface = null
            UserServiceClient.setVirtualDisplaySurface(displayId, newSurface)
        }
        AppLog.logI(
            "AppWindowHostView 已重新绑定 TextureView Surface displayId=$displayId " +
                    "${width}x$height gl=${glInputSurface != null}"
        )
    }

    private fun displayDensityDpi(widthPx: Int, heightPx: Int): Int {
        val shortSide = minOf(widthPx, heightPx)
        if (shortSide <= 0) return resources.displayMetrics.densityDpi
        return (shortSide * 160f / TARGET_WINDOW_WIDTH_DP)
            .roundToInt()
            .coerceIn(MIN_WINDOW_DENSITY_DPI, MAX_WINDOW_DENSITY_DPI)
    }


    private fun resizeVirtualDisplay(width: Int, height: Int) {
        if (resizeDeferred || width <= 0 || height <= 0) return
        val displayId = virtualDisplayDisplayId
        if (displayId <= 0) return
        val oldWidth = displayWidth
        val oldHeight = displayHeight
        displayWidth = width
        displayHeight = height
        updateSurfaceBufferSize()
        glRenderer?.resize(width, height)
        if (virtualDisplayDensity <= 0) virtualDisplayDensity = displayDensityDpi(width, height)
        UserServiceClient.resizeVirtualDisplay(displayId, width, height, virtualDisplayDensity)
        if (currentAppResizeable) {
            scheduleTaskResize(displayId, width, height)
        }
        notifyOrderAssistantSizeChanged(oldWidth, oldHeight, width, height)
    }

    /** 虚拟屏尺寸真正变化后，通知接单助手重置该窗口的识别逻辑。 */
    private fun notifyOrderAssistantSizeChanged(
        oldWidth: Int,
        oldHeight: Int,
        width: Int,
        height: Int
    ) {
        if (oldWidth <= 0 || oldHeight <= 0) return
        if (oldWidth == width && oldHeight == height) return
        OrderAssistantEngine.onWindowSizeChanged(this)
    }

    private fun updateSurfaceBufferSize() {
        val width = if (virtualDisplayDisplayId > 0) displayWidth else hostWidth
        val height = if (virtualDisplayDisplayId > 0) displayHeight else hostHeight
        if (width > 0 && height > 0) {
            content.appTexture.surfaceTexture?.setDefaultBufferSize(width, height)
        }
        updateTextureTransform()
    }

    private fun updateTextureTransform() {
        if (displayWidth <= 0 || displayHeight <= 0 || hostWidth <= 0 || hostHeight <= 0) {
            textureScale = 1f
            textureOffsetX = 0f
            textureOffsetY = 0f
            content.appTexture.setTransform(Matrix())
            return
        }
        val pixelScale = maxOf(
            hostWidth.toFloat() / displayWidth.toFloat(),
            hostHeight.toFloat() / displayHeight.toFloat()
        )
        val dx = (hostWidth - displayWidth * pixelScale) / 2f
        val dy = (hostHeight - displayHeight * pixelScale) / 2f
        textureScale = pixelScale
        textureOffsetX = dx
        textureOffsetY = dy
        // 默认情况下 TextureView 会把整个 surface 映射到 View，因此
        // 该矩阵需要先抵消这种非等比拉伸，再应用
        // 等比适配缩放。
        val xScale = pixelScale * displayWidth.toFloat() / hostWidth.toFloat()
        val yScale = pixelScale * displayHeight.toFloat() / hostHeight.toFloat()
        content.appTexture.setTransform(
            Matrix().apply {
                setScale(xScale, yScale)
                postTranslate(dx, dy)
            }
        )
    }

    private fun transformToDisplay(event: MotionEvent): MotionEvent {
        val copy = MotionEvent.obtain(event)
        if (textureScale != 1f || textureOffsetX != 0f || textureOffsetY != 0f) {
            val matrix = Matrix().apply {
                setScale(1f / textureScale, 1f / textureScale)
                postTranslate(-textureOffsetX / textureScale, -textureOffsetY / textureScale)
            }
            copy.transform(matrix)
        }
        return copy
    }

    private fun scheduleTaskResize(displayId: Int, width: Int, height: Int) {
        latestResizeDisplayId = displayId
        latestResizeWidth = width
        latestResizeHeight = height
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastTaskResizeAt
        if (elapsed >= TASK_RESIZE_INTERVAL_MS) {
            lastTaskResizeAt = now
            performTaskResize(displayId, width, height)
        }
        if (pendingTaskResize != null) return
        val delay = if (elapsed >= TASK_RESIZE_INTERVAL_MS) {
            TASK_RESIZE_INTERVAL_MS
        } else {
            TASK_RESIZE_INTERVAL_MS - elapsed
        }
        val runnable = Runnable {
            pendingTaskResize = null
            lastTaskResizeAt = SystemClock.elapsedRealtime()
            performTaskResize(
                latestResizeDisplayId,
                latestResizeWidth,
                latestResizeHeight
            )
        }
        pendingTaskResize = runnable
        resizeTaskHandler.postDelayed(runnable, delay)
    }

    private fun performTaskResize(displayId: Int, width: Int, height: Int) {
        if (context.checkSelfPermission("android.permission.MANAGE_ACTIVITY_TASKS") ==
            PackageManager.PERMISSION_GRANTED
        ) {
            SecondaryDisplayManager.resizeTaskOnDisplay(displayId, width, height)
        }
    }

    private fun launchRequestedApp() {
        val packageName = requestedPackage ?: return
        val label = requestedLabel ?: resolveLabel(packageName)
        val displayId = virtualDisplayDisplayId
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
            .setLaunchBounds(Rect(0, 0, displayWidth, displayHeight))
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
        startTaskPinning(packageName, displayId)
        appLaunchFailed = false
        content.appTexture.visibility = VISIBLE
        content.appPlaceholder.visibility = GONE
        content.placeholderStatus.visibility = View.GONE
        content.placeholderAppIcon.visibility = View.GONE
        onAppChanged?.invoke(label)
        if (launchInProgress) {
            // startActivity 返回不代表应用已经画出第一帧；继续显示加载动画，
            // 等内容不再为黑屏（或超时）后再隐藏。
            hideLaunchLoadingWhenContentReady(packageName, displayId)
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
                virtualDisplayDisplayId != displayId
            ) {
                return@Runnable
            }
            // 出现可见画面即说明常规启动成功，即使在该 ROM 上
            // 无法枚举到任务。
            if (!isWindowContentBlank()) return@Runnable
            launchCompatExecutor.execute {
                if (requestedPackage != packageName) return@execute
                if (SecondaryDisplayManager.hasTaskOnDisplay(packageName, displayId)) {
                    if (glRenderer != null) {
                        launchTaskHandler.post { fallbackToDirectDisplay() }
                    }
                    return@execute
                }
                if (SecondaryDisplayManager.hasTaskForPackage(packageName)) {
                    SecondaryDisplayManager.pinTasksToDisplay(packageName, displayId)
                    return@execute
                }
                val outcome = ScrcpyAppLauncher.launch(context, packageName, displayId)
                launchTaskHandler.post {
                    if (requestedPackage != packageName ||
                        virtualDisplayDisplayId != displayId
                    ) {
                        return@post
                    }
                    if (outcome.success) {
                        markLaunchSuccess(packageName, label, displayId)
                    } else {
                        stopTaskPinning()
                        recoverLaunch(
                            reason = "launch verification failed: ${outcome.message}"
                        )
                    }
                }
            }
        }
        pendingLaunchVerify = runnable
        launchTaskHandler.postDelayed(runnable, LAUNCH_VERIFY_DELAY_MS)
    }

    private fun launchWithCompatibility(packageName: String, label: String, displayId: Int) {
        cancelLaunchVerification()
        // 兼容启动阶段继续显示加载动画，不再显示应用占位 / 兼容启动文字。
        showLaunchLoading()
        launchCompatExecutor.execute {
            if (requestedPackage != packageName) return@execute
            val outcome = ScrcpyAppLauncher.launch(context, packageName, displayId)
            launchTaskHandler.post {
                if (requestedPackage != packageName ||
                    virtualDisplayDisplayId != displayId
                ) {
                    return@post
                }
                if (outcome.success) {
                    markLaunchSuccess(packageName, label, displayId)
                } else {
                    Log.w(TAG, "Compatibility launch failed for $packageName: ${outcome.message}")
                    stopTaskPinning()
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
        val displayId = virtualDisplayDisplayId
        val direct = outputSurface ?: return
        if (displayId <= 0 || virtualDisplaySurface == null) return
        runCatching {
            glRenderer?.stop()
            glRenderer = null
            virtualDisplaySurface = null
            UserServiceClient.setVirtualDisplaySurface(displayId, direct)
            updateSurfaceBufferSize()
            Log.i(TAG, "Fell back to direct TextureView display output")
        }.onFailure {
            Log.w(TAG, "Unable to fall back to direct display output", it)
        }
    }

    private fun cancelLaunchVerification() {
        pendingLaunchVerify?.let { launchTaskHandler.removeCallbacks(it) }
        pendingLaunchVerify = null
    }

    private fun isWindowContentBlank(
        targetWidth: Int = 0,
        targetHeight: Int = 0
    ): Boolean {
        val bitmap = orderCaptureBitmap(targetWidth, targetHeight) ?: return true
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

    private fun releaseVirtualDisplay() {
        cancelLaunchVerification()
        stopTaskPinning()
        if (windowLandscape) {
            windowLandscape = false
            AppLog.logI("AppWindowHostView 释放虚拟屏前恢复竖屏")
            onWindowOrientationChanged?.invoke(false)
        }
        val releaseDisplayId = virtualDisplayDisplayId
        if (releaseDisplayId > 0) {
            // 手势进行到一半时窗口被切换 / 移除：目标应用会一直停留在“按下”
            // 状态，后续第一次点击会被忽略，这里主动补一个 CANCEL。
            ShizukuApiHelper.cancelTouch(releaseDisplayId)
            SecondaryDisplayManager.finishTasksOnDisplay(releaseDisplayId)
            // 唯一销毁入口：superServer 进程中的 UserService。
            UserServiceClient.releaseVirtualDisplay(releaseDisplayId)
        }
        pendingTaskResize?.let { resizeTaskHandler.removeCallbacks(it) }
        pendingTaskResize = null
        displayCreateGeneration++
        virtualDisplayDisplayId = -1
        creatingVirtualDisplay = false
        displayCreateRetryPending = false
        glRenderer?.stop()
        glRenderer = null
        virtualDisplaySurface = null
        virtualDisplayDensity = 0
        displayWidth = 0
        displayHeight = 0
        orientationCheckRunnable?.let { launchTaskHandler.removeCallbacks(it) }
        orientationCheckRunnable = null
        updateSurfaceBufferSize()
        currentPackage = null
        AppLog.logI("AppWindowHostView 释放虚拟屏 displayId=$releaseDisplayId")
    }

    private fun startTaskPinning(packageName: String, displayId: Int) {
        stopTaskPinning()
        val runnable = object : Runnable {
            override fun run() {
                if (taskPinRunnable !== this) return
                SecondaryDisplayManager.pinTasksToDisplay(packageName, displayId)
                taskPinHandler.postDelayed(this, TASK_PIN_INTERVAL_MS)
            }
        }
        taskPinRunnable = runnable
        taskPinHandler.post(runnable)
    }

    private fun stopTaskPinning() {
        taskPinRunnable?.let { taskPinHandler.removeCallbacks(it) }
        taskPinRunnable = null
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        displayManager.registerDisplayListener(displayListener, launchTaskHandler)
        displayListenerRegistered = true
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        displayManager.unregisterDisplayListener(displayListener)
        displayListenerRegistered = false
        orientationCheckRunnable?.let { launchTaskHandler.removeCallbacks(it) }
        orientationCheckRunnable = null
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == virtualDisplayDisplayId) {
                scheduleDisplayOrientationCheck()
            }
        }

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != virtualDisplayDisplayId) return
            scheduleDisplayOrientationCheck()
        }
    }

    /**
     * DisplayManager 可能连续回调多次（rotation、mode、HDR 等），
     * 这里做一次短延迟合并，再读取当前 display 的逻辑宽高。
     */
    private fun scheduleDisplayOrientationCheck() {
        orientationCheckRunnable?.let { launchTaskHandler.removeCallbacks(it) }
        val runnable = Runnable {
            orientationCheckRunnable = null
            checkDisplayOrientation()
        }
        orientationCheckRunnable = runnable
        launchTaskHandler.postDelayed(runnable, DISPLAY_ORIENTATION_DEBOUNCE_MS)
    }

    private fun checkDisplayOrientation() {
        val displayId = virtualDisplayDisplayId
        if (displayId <= 0) return
        if (currentPackage == null || creatingVirtualDisplay || resizeDeferred) return
        val display = displayManager.getDisplay(displayId) ?: return
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return
        if (metrics.widthPixels == metrics.heightPixels) return
        val landscape = metrics.widthPixels > metrics.heightPixels
        if (landscape == windowLandscape) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastOrientationChangeAt < ORIENTATION_CHANGE_COOLDOWN_MS) return
        lastOrientationChangeAt = now
        windowLandscape = landscape
        AppLog.logI(
            "AppWindowHostView DisplayManager 方向变化 landscape=$landscape " +
                    "displayId=$displayId size=${metrics.widthPixels}x${metrics.heightPixels}"
        )
        onWindowOrientationChanged?.invoke(landscape)
    }

    fun setQuickLaunchApps(apps: List<AppInfo>) {
        content.quickLaunchList.post {
            quickLaunchApps = apps.take(3)
            quickLaunchAdapter.submit(quickLaunchApps)
            updateQuickLaunchLayout()
        }
    }

    /**
     * 是否允许在空窗口中展示“猜你喜欢”。窗口板只对最后一个固定窗口开启，
     * 其余新开的空窗口只显示选择应用提示。
     */
    fun setQuickLaunchEnabled(enabled: Boolean) {
        if (quickLaunchEnabled == enabled) return
        quickLaunchEnabled = enabled
        if (!launchInProgress && currentPackage == null && !appLaunchFailed) {
            if (enabled) showQuickLaunch() else showEmptyWindowPlaceholder()
        }
    }

    /** 当前窗口是否以横屏比例展示。 */
    val isWindowLandscape: Boolean
        get() = windowLandscape

    fun setWindowLandscape(landscape: Boolean) {
        if (windowLandscape == landscape) return
        windowLandscape = landscape
        // 窗口比例刚变化时先观察一段时间，避免把 resize 引发的
        // 瞬时显示变化误判为应用再次切换方向。
        lastOrientationChangeAt = SystemClock.elapsedRealtime()
    }

    private fun updateQuickLaunchLayout() {
        // 应用正在打开时保持加载动画，尺寸变化 / 快捷应用刷新不得切回占位。
        if (launchInProgress) return
        if (currentPackage == null && !quickLaunchEnabled && !appLaunchFailed) {
            showEmptyWindowPlaceholder()
            return
        }
        val compact = height < DisplayUtils.dip2px(210f) ||
                width < DisplayUtils.dip2px(260f)
        val horizontalPadding = DisplayUtils.dip2px(if (compact) 8f else 24f)
        content.appPlaceholder.setPadding(
            horizontalPadding,
            DisplayUtils.dip2px(if (compact) 6f else 24f),
            horizontalPadding,
            DisplayUtils.dip2px(if (compact) 6f else 24f)
        )
//        content.quickLaunchTitle.visibility = if (compact) View.GONE else View.VISIBLE
        (content.quickLaunchList.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            params.topMargin = DisplayUtils.dip2px(if (compact) 4f else 14f)
            content.quickLaunchList.layoutParams = params
        }
        (content.allAppsRow.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            params.topMargin = DisplayUtils.dip2px(if (compact) 16f else 30f)
            params.height = DisplayUtils.dip2px(if (compact) 38f else 44f)
            content.allAppsRow.setPadding(
                DisplayUtils.dip2px(if (compact) 16f else 26f),
                0,
                DisplayUtils.dip2px(if (compact) 16f else 26f),
                0
            )
            content.allAppsRow.layoutParams = params
        }

        if (appLaunchFailed) {
            content.quickLaunchTitle.visibility = View.GONE
            content.quickLaunchList.visibility = View.GONE
            content.quickLaunchEmpty.visibility = View.GONE
            content.allAppsRow.visibility = View.GONE
            return
        }
        content.allAppsRow.visibility = View.GONE
        content.placeholderAppIcon.visibility = View.GONE
        val empty = quickLaunchApps.isEmpty()
        if (empty) {
            content.quickLaunchTitle.visibility = View.GONE
            content.quickLaunchList.visibility = View.GONE
        } else {
            content.quickLaunchTitle.visibility = View.VISIBLE
            content.quickLaunchList.visibility = View.VISIBLE
        }
        if (empty) return

        // 按“猜你喜欢”容器实际可用宽度分配 item，保证所有应用完整显示。
        val containerWidth = content.llLikeMaybeContainer.width
        val availableWidth = (if (containerWidth > 0) {
            containerWidth
        } else {
            measuredWidth - horizontalPadding * 2
        }).coerceAtLeast(DisplayUtils.dip2px(20f))
        val count = quickLaunchApps.size.coerceAtLeast(1)
        val gap = DisplayUtils.dip2px(if (compact) 6f else 10f)
        val itemPadding = DisplayUtils.dip2px(if (compact) 4f else 6f)
        val itemWidth = ((availableWidth - gap * (count - 1)) / count)
            .coerceAtLeast(DisplayUtils.dip2px(24f))
        val iconByWidth = (itemWidth - itemPadding * 2).coerceAtLeast(DisplayUtils.dip2px(20f))
        // 垂直方向预留标题、间距等空间，避免列表超出窗口。
        val iconByHeight = (height * 0.22f).toInt()
            .coerceAtLeast(DisplayUtils.dip2px(24f))
        val iconSize = minOf(iconByWidth, iconByHeight)
        quickLaunchAdapter.updateMetrics(iconSize, itemWidth, itemPadding, gap)
    }

    /**
     * 显示“正在打开中”加载态。
     *
     * <p>打开第三方应用期间隐藏“猜你喜欢 / 全部应用”占位，只保留
     * TextureView 与加载动画，避免用户看到错误的应用选择占位。</p>
     */
    private fun notifyLaunchSettled() {
        if (launchSettled) return
        launchSettled = true
        onLaunchSettled?.invoke()
    }

    private fun showLaunchLoading() {
        pendingLoadingHide?.let { launchTaskHandler.removeCallbacks(it) }
        pendingLoadingHide = null
        launchLoadingStartedAt = SystemClock.elapsedRealtime()
        launchInProgress = true
        appLaunchFailed = false
        content.appTexture.visibility = View.VISIBLE
        content.appPlaceholder.visibility = View.GONE
        content.placeholderStatus.visibility = View.GONE
        content.placeholderAppIcon.visibility = View.GONE
        content.launchLoadingText.text = context.getString(R.string.window_opening)
        content.launchLoading.visibility = View.VISIBLE
        scheduleLaunchWatchdog()
    }

    private fun hideLaunchLoading() {
        pendingLoadingHide?.let { launchTaskHandler.removeCallbacks(it) }
        pendingLoadingHide = null
        pendingLaunchWatchdog?.let { launchTaskHandler.removeCallbacks(it) }
        pendingLaunchWatchdog = null
        launchInProgress = false
        content.launchLoading.visibility = View.GONE
    }

    /**
     * 打开第三方应用的总兜底：
     * 1. 5 秒仍无画面时尝试一次兼容启动 / 重新创建虚拟屏；
     * 2. 10 秒仍无画面时显示失败提示，避免永久停在 loading。
     */
    private fun scheduleLaunchWatchdog() {
        pendingLaunchWatchdog?.let { launchTaskHandler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                if (!launchInProgress) return
                val packageName = requestedPackage ?: return
                if (launchWatchdogStage == 0) {
                    launchWatchdogStage = 1
                    val displayId = virtualDisplayDisplayId
                    AppLog.logW(
                        "AppWindowHostView 启动 5s 仍未显示画面，尝试恢复 " +
                                "package=$packageName displayId=$displayId " +
                                "creating=$creatingVirtualDisplay current=$currentPackage"
                    )
                    if (displayId > 0) {
                        // 虚拟屏已存在但没有完成 startActivity 标记，重新发起一次启动；
                        // 已标记成功时只需等待首帧 / loading 的 5 秒上限。
                        if (currentPackage == null) {
                            launchRequestedApp()
                        }
                    } else if (!creatingVirtualDisplay &&
                        !displayCreateRetryPending &&
                        !pendingServerRestart &&
                        outputSurface != null
                    ) {
                        displayCreateRetryCount = 0
                        displayCreateRetryPending = false
                        createVirtualDisplay()
                    }
                    launchTaskHandler.postDelayed(this, LAUNCH_WATCHDOG_SECOND_MS)
                    return
                }

                val elapsed = SystemClock.elapsedRealtime() - launchLoadingStartedAt
                // 虚拟屏首次创建 / 自动重试仍在进行时不要提前恢复，
                // 否则会和新任务并发，反而把一次瞬时慢启动变成真正失败。
                if ((creatingVirtualDisplay || displayCreateRetryPending) &&
                    elapsed < LAUNCH_HARD_TIMEOUT_MS
                ) {
                    launchTaskHandler.postDelayed(this, LAUNCH_WATCHDOG_POLL_MS)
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
        launchTaskHandler.postDelayed(runnable, LAUNCH_WATCHDOG_FIRST_MS)
    }

    /**
     * 应用启动成功但首帧可能还没画出。短轮询 TextureView：
     * 有内容后隐藏加载动画；超过上限（应用黑屏 / 启动失败）也隐藏，
     * 交给 launch verification 显示错误提示。
     */
    private fun hideLaunchLoadingWhenContentReady(packageName: String, displayId: Int) {
        pendingLoadingHide?.let { launchTaskHandler.removeCallbacks(it) }
        val startedAt = launchLoadingStartedAt
        val runnable = object : Runnable {
            override fun run() {
                if (!launchInProgress) return
                if (requestedPackage != packageName) return
                if (virtualDisplayDisplayId != displayId) {
                    // 虚拟屏在打开过程中被重建：隐藏当前加载态，
                    // 由新的创建回调重新走一次启动流程，避免永久 loading。
                    hideLaunchLoading()
                    notifyLaunchSettled()
                    return
                }
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val contentReady = content.appTexture.isAvailable &&
                        !isWindowContentBlank(
                            LOADING_SAMPLE_SIZE,
                            LOADING_SAMPLE_SIZE
                        )
                if ((contentReady && elapsed >= LOADING_MIN_SHOW_MS) ||
                    elapsed >= LOADING_MAX_SHOW_MS
                ) {
                    hideLaunchLoading()
                    // 首帧已出现（或等待到上限），串行恢复可以启动下一个窗口。
                    notifyLaunchSettled()
                    return
                }
                launchTaskHandler.postDelayed(this, LOADING_CHECK_INTERVAL_MS)
            }
        }
        pendingLoadingHide = runnable
        launchTaskHandler.postDelayed(runnable, LOADING_CHECK_INTERVAL_MS)
    }

    private fun showQuickLaunch() {
        hideLaunchLoading()
        appLaunchFailed = false
        content.appTexture.visibility = View.GONE
        content.appPlaceholder.visibility = View.VISIBLE
        content.appPlaceholder.isClickable = false
        content.appPlaceholder.setOnClickListener(null)
        content.placeholderStatus.visibility = View.GONE
        content.placeholderAppIcon.visibility = View.GONE
        content.allAppsRow.visibility = View.GONE
        content.quickLaunchEmpty.visibility = View.GONE
        updateQuickLaunchLayout()
    }

    /**
     * 非最后一个窗口的空白状态：不展示“猜你喜欢”，只提示点击选择应用。
     */
    private fun showEmptyWindowPlaceholder() {
        hideLaunchLoading()
        appLaunchFailed = false
        content.appTexture.visibility = View.GONE
        content.appPlaceholder.visibility = View.VISIBLE
        content.placeholderStatus.visibility = View.GONE
        content.quickLaunchTitle.visibility = View.GONE
        content.quickLaunchList.visibility = View.GONE
        content.allAppsRow.visibility = View.GONE
        content.appPlaceholder.isClickable = true
        content.appPlaceholder.setOnClickListener { onAllAppsClick?.invoke() }
    }

    /**
     * 自动执行一次用户“关闭窗口再重新打开”的恢复流程。
     *
     * 虚拟屏创建 / 兼容启动偶尔会受 MySuperServer 重建、UserService 初始化、
     * 任务迁移等瞬时状态影响。直接报错会让用户以为应用无法打开，实际上释放
     * 虚拟屏、force-stop 目标应用后重新走一遍启动流程通常就能成功。
     */
    private fun recoverLaunch(reason: String, titleRes: Int = R.string.window_start_failed) {
        val packageName = requestedPackage ?: return
        if (launchRecoveryPending) return
        if (launchRecoveryAttempts >= MAX_LAUNCH_RECOVERY_ATTEMPTS) {
            AppLog.logW(
                "AppWindowHostView 自动恢复失败，显示错误 package=$packageName reason=$reason"
            )
            showLaunchError(packageName, titleRes)
            onAppChanged?.invoke(null)
            return
        }
        launchRecoveryAttempts++
        launchRecoveryPending = true
        AppLog.logW(
            "AppWindowHostView 第 $launchRecoveryAttempts 次自动恢复 " +
                    "package=$packageName reason=$reason"
        )
        cancelLaunchVerification()
        pendingLaunchWatchdog?.let { launchTaskHandler.removeCallbacks(it) }
        pendingLaunchWatchdog = null
        pendingLoadingHide?.let { launchTaskHandler.removeCallbacks(it) }
        pendingLoadingHide = null
        hideLaunchLoading()
        // 模拟用户关闭窗口：先停掉目标应用，再释放虚拟屏，最后延迟重开。
        stopCurrentApp()
        releaseVirtualDisplay()
        launchTaskHandler.postDelayed({
            launchRecoveryPending = false
            if (requestedPackage != packageName) return@postDelayed
            AppLog.logI("AppWindowHostView 自动恢复重新打开 $packageName")
            startLaunch(packageName, requestedLabel, isRecovery = true)
        }, LAUNCH_RECOVERY_DELAY_MS)
    }

    private fun showLaunchError(packageName: String?, titleRes: Int) {
        hideLaunchLoading()
        appLaunchFailed = true
        content.appTexture.visibility = View.GONE
        content.appPlaceholder.visibility = View.VISIBLE
        content.quickLaunchTitle.visibility = View.GONE
        content.quickLaunchList.visibility = View.GONE
        content.quickLaunchEmpty.visibility = View.GONE
        content.allAppsRow.visibility = View.GONE
        val label = requestedLabel ?: packageName?.let { resolveLabel(it) }
        ?: context.getString(R.string.window_empty_title)
        val icon = packageName?.let { pkg ->
            runCatching {
                IconUtils.roundedForDisplay(
                    context,
                    packageManager.getApplicationIcon(pkg)
                )
            }.getOrNull()
        }
        content.placeholderAppIcon.setImageDrawable(icon)
        content.placeholderAppIcon.imageTintList = null
        content.placeholderAppIcon.visibility = if (icon != null) View.VISIBLE else View.GONE
        content.placeholderStatus.text = context.getString(titleRes) + " · " + label
        content.placeholderStatus.visibility = View.VISIBLE
        notifyLaunchSettled()
    }

    // ------------------------------------------------------------------ 接单助手

    override val orderPackageName: String?
        get() = currentPackageName

    override val orderDisplayId: Int
        get() = virtualDisplayDisplayId

    override val orderWidth: Int
        get() = displayWidth

    override val orderHeight: Int
        get() = displayHeight

    override fun orderSetRoiHashListener(
        listener: ((OrderOcrHelper.RoiHashResult) -> Unit)?
    ) {
        orderHashListener = listener
        glRenderer?.setListener(
            listener?.let { callback ->
                WindowGlRenderer.Listener { hash, left, right, center, isBlack ->
                    callback(
                        OrderOcrHelper.RoiHashResult(hash, left, right, center, isBlack)
                    )
                }
            }
        )
    }

    override fun orderSetRoiHashRegion(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        hashRoiLeft = left
        hashRoiTop = top
        hashRoiRight = right
        hashRoiBottom = bottom
        glRenderer?.setRoi(left, top, right, bottom)
    }

    override fun orderHasGlHash(): Boolean = glRenderer?.isRunning() == true

    override fun orderCaptureOcrFrame(fullPage: Boolean): OcrFrame? {
        val renderer = glRenderer
        if (renderer != null && renderer.isRunning()) {
            return renderer.captureOcrFrame(fullPage)
        }
        return null
    }

    override fun orderCaptureBitmap(targetWidth: Int, targetHeight: Int): Bitmap? {
        if (!isAttachedToWindow) return null
        if (virtualDisplayDisplayId <= 0) return null
        if (currentPackage == null) return null
        val texture = content.appTexture
        if (!texture.isAvailable || texture.visibility != View.VISIBLE) return null
        val width = if (targetWidth > 0) targetWidth else {
            displayWidth.takeIf { it > 0 } ?: texture.width
        }
        val height = if (targetHeight > 0) targetHeight else {
            displayHeight.takeIf { it > 0 } ?: texture.height
        }
        if (width <= 0 || height <= 0) return null
        return runCatching { texture.getBitmap(width, height) }.getOrNull()
    }

    override fun orderTap(x: Float, y: Float): Boolean {
        val displayId = orderDisplayId
        if (displayId < 0 || displayWidth <= 0 || displayHeight <= 0) return false
        orderGestureExecutor.execute {
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
            val up = MotionEvent.obtain(now, now + TAP_DURATION_MS, MotionEvent.ACTION_UP, x, y, 0)
            try {
                ShizukuApiHelper.touch(down, displayId)
                Thread.sleep(TAP_DURATION_MS)
                ShizukuApiHelper.touch(up, displayId)
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return true
    }

    override fun orderSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        val displayId = orderDisplayId
        if (displayId < 0 || displayWidth <= 0 || displayHeight <= 0) return false
        val duration = durationMs.coerceIn(120L, 1_500L)
        orderGestureExecutor.execute {
            val steps = 10
            val gap = (duration / steps).coerceAtLeast(16L)
            val downTime = SystemClock.uptimeMillis()
            try {
                for (index in 0 until steps) {
                    val fraction = index / (steps - 1f)
                    val x = startX + (endX - startX) * fraction
                    val y = startY + (endY - startY) * fraction
                    val action = when (index) {
                        0 -> MotionEvent.ACTION_DOWN
                        steps - 1 -> MotionEvent.ACTION_UP
                        else -> MotionEvent.ACTION_MOVE
                    }
                    val event = MotionEvent.obtain(
                        downTime,
                        SystemClock.uptimeMillis(),
                        action,
                        x,
                        y,
                        0
                    )
                    ShizukuApiHelper.touch(event, displayId)
                    if (index < steps - 1) Thread.sleep(gap)
                }
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return true
    }

    override fun orderKeyTap(keyCode: Int): Boolean {
        val displayId = orderDisplayId
        if (displayId < 0) return false
        orderGestureExecutor.execute {
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
            val up = KeyEvent(now, now + 20, KeyEvent.ACTION_UP, keyCode, 0)
            try {
                ShizukuApiHelper.injectKey(down, displayId)
                Thread.sleep(20)
                ShizukuApiHelper.injectKey(up, displayId)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return true
    }

    override fun showOrderAssistantStatus(type: Int, disabled: Boolean, enabled: Boolean) {
        tipHandler.post {
            val style = desktopPreferences.orderAssistantTopTipStyle
            val bar = content.orderAssistantStatusBar
            val icon = content.orderAssistantStatusIcon
            val textView = content.orderAssistantStatusText
            val label: String
            val background: Int
            when {
                !enabled -> {
                    bar.visibility = View.GONE
                    return@post
                }

                disabled -> {
                    label = "接单助手-已暂停，手动管理中"
                    background = R.drawable.bg_order_status_black
                }

                type == OrderTypes.TYPE_START_NEW_ORDER -> {
                    label = "接单助手-开始新的行程"
                    background = R.drawable.bg_order_status_green
                }

                type == OrderTypes.TYPE_PHONE_NUMBER ||
                        type == OrderTypes.TYPE_ARRIVE_END -> {
                    label = "接单助手-行程进行中"
                    background = R.drawable.bg_order_status_green
                }

                type == OrderTypes.TYPE_LISTENING -> {
                    label = "接单助手-正在听单中"
                    background = R.drawable.bg_order_status_blue
                }

                type == OrderTypes.TYPE_NEED_START_LISTEN -> {
                    label = "接单助手-未开启听单"
                    background = R.drawable.bg_order_status_red
                }

                else -> {
                    return@post
                }
            }

            if (style == 2) {
                bar.visibility = View.GONE
                return@post
            }
            val detailed = style == 0
            val params = bar.layoutParams
            params.height = DisplayUtils.dip2px(if (detailed) 22f else 8f)
            bar.layoutParams = params
            bar.setBackgroundResource(background)
            icon.visibility = if (detailed) View.VISIBLE else View.GONE
            textView.visibility = if (detailed) View.VISIBLE else View.GONE
            textView.text = label
            bar.visibility = View.VISIBLE
        }
    }

    override fun showOrderAssistantTip(text: String?, highlight: Boolean) {
        tipHandler.post {
            val view = content.orderAssistantTip
            tipHideRunnable?.let { tipHandler.removeCallbacks(it) }
            tipHideRunnable = null
            if (text.isNullOrBlank()) {
                view.visibility = View.GONE
                view.alpha = 1f
                return@post
            }
            view.animate().cancel()
            view.alpha = 1f
            view.text = text
            view.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    context,
                    if (highlight) R.color.accent_red else R.color.accent_black
                )
            )
            view.visibility = View.VISIBLE
            val hide = Runnable {
                view.animate().alpha(0f).setDuration(220L).withEndAction {
                    view.visibility = View.GONE
                    view.alpha = 1f
                }.start()
            }
            tipHideRunnable = hide
            tipHandler.postDelayed(hide, if (highlight) 6_500L else 4_500L)
        }
    }

    private fun forwardTouch(event: MotionEvent) {
        val displayId = virtualDisplayDisplayId
        if (displayId <= 0) return
        if (displayWidth <= 0 || displayHeight <= 0 || width <= 0 || height <= 0) return

        // 统一通过 ShizukuApiHelper.touch 注入：ShizukuBinderWrapper 把
        // IInputManager.injectInputEvent 转发到 MySuperServer 的 shell 进程执行。
        val copy = transformToDisplay(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // 记录“手指在宿主 View 上的坐标”和“换算后注入到虚拟屏的坐标”，
            // 用于确认窗口 / 虚拟屏尺寸不一致时坐标是否仍然正确。
            AppLog.logI(
                "forwardTouch displayId=$displayId view=${width}x$height " +
                        "display=${displayWidth}x$displayHeight " +
                        "viewPoint=(${event.x},${event.y}) " +
                        "injectPoint=(${copy.x},${copy.y})"
            )
        }
        inputSendExecutor.execute {
            ShizukuApiHelper.touch(copy, displayId)
        }
    }

    private fun resolveLabel(packageName: String): String = runCatching {
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(packageName)

    private companion object {
        const val TAG = "AppWindowHost"
        const val TASK_PIN_INTERVAL_MS = 700L
        const val DISPLAY_ORIENTATION_DEBOUNCE_MS = 120L
        const val ORIENTATION_CHANGE_COOLDOWN_MS = 800L
        const val TAP_DURATION_MS = 35L
        const val TASK_RESIZE_INTERVAL_MS = 50L
        const val LAUNCH_VERIFY_DELAY_MS = 4_000L
        const val LOADING_MIN_SHOW_MS = 200L
        const val LOADING_MAX_SHOW_MS = 5_000L
        const val LOADING_CHECK_INTERVAL_MS = 50L
        const val LOADING_SAMPLE_SIZE = 96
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
        const val TARGET_WINDOW_WIDTH_DP = 360f
        const val MIN_WINDOW_DENSITY_DPI = 160
        const val MAX_WINDOW_DENSITY_DPI = 420
        const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        const val FLAG_TRUSTED = 1 shl 10
        const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
        const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
        const val FLAG_OWN_FOCUS = 1 shl 14
        const val FLAG_DEVICE_DISPLAY_GROUP = 1 shl 15
    }
}

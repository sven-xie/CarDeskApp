package com.sven.cardesk.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ViewAppWindowContentBinding
import com.sven.cardesk.order.RemoteAdbManager
import com.sven.cardesk.orderassistant.OcrFrame
import com.sven.cardesk.orderassistant.OrderAccessibilityService
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.orderassistant.OrderAssistantWindow
import com.sven.cardesk.orderassistant.OrderOcrHelper
import com.sven.cardesk.widget.host.AppLaunchCoordinator
import com.sven.cardesk.widget.host.OrderAssistantOverlayHelper
import com.sven.cardesk.widget.host.WindowContentUiHelper
import com.sven.cardesk.widget.host.WindowDisplayController
import com.sven.cardesk.widget.host.WindowInputHelper
import java.util.concurrent.Executors
import androidx.core.view.isVisible

/**
 * 在桌面的单个窗口中承载第三方应用。
 *
 * 应用会被启动到应用自有的虚拟屏中。虚拟屏输出渲染到
 * TextureView，触摸事件则转发给虚拟屏。这样该应用的每个
 * Activity 都被限制在此窗口内。
 *
 * <p>本类只做“窗口外壳 + 各层协调”，具体职责拆分为：</p>
 * <ul>
 *   <li>[WindowContentUiHelper]：加载态 / 空窗口 / 猜你喜欢等 UI 状态；</li>
 *   <li>[WindowDisplayController]：TextureView、虚拟屏、GL 渲染与方向；</li>
 *   <li>[AppLaunchCoordinator]：UserService 创建虚拟屏、启动应用与失败提示；</li>
 *   <li>[WindowInputHelper]：用户触摸与接单助手注入；</li>
 *   <li>[OrderAssistantOverlayHelper]：接单助手状态条 / 提示气泡；</li>
 * </ul>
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

    private val content = ViewAppWindowContentBinding.inflate(
        android.view.LayoutInflater.from(context),
        this,
        true
    )
    private val desktopPreferences by lazy { DesktopPreferences(context) }
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 当前这一轮手势是否已经归属虚拟屏（由 [dispatchTouchEvent] 独占转发）。
     *
     * <p>按“DOWN 时决策一次、UP / CANCEL 时结束”的粒度维护，保证同一条手势
     * 不会在宿主 View 与虚拟屏之间被拆分。</p>
     */
    private var forwardingTouchGesture = false

    /** RecyclerView 旋转重排会短暂 detach / attach 窗口；延迟释放虚拟屏，避免 APP 重载。 */
    private var pendingDetachRelease: Runnable? = null

    private val contentHelper = WindowContentUiHelper(
        context = context,
        hostView = this,
        binding = content,
        onQuickLaunchApp = { app -> onQuickLaunchApp?.invoke(app) },
        onAllAppsClick = { onAllAppsClick?.invoke() },
    )
    private val overlayHelper = OrderAssistantOverlayHelper(
        context = context,
        binding = content,
        preferences = desktopPreferences,
    )

    private lateinit var displayController: WindowDisplayController
    private lateinit var launchCoordinator: AppLaunchCoordinator
    private lateinit var inputHelper: WindowInputHelper

    val currentPackageName: String?
        get() = launchCoordinator.currentPackageName

    val currentLabel: String?
        get() = launchCoordinator.currentLabel

    /** 当前窗口是否以横屏比例展示。 */
    val isWindowLandscape: Boolean
        get() = displayController.isWindowLandscape

    init {
        isClickable = true
        isFocusable = true
        defaultFocusHighlightEnabled = false

        displayController = WindowDisplayController(
            context = context,
            hostView = this,
            binding = content,
            preferences = desktopPreferences,
            mainHandler = mainHandler,
            isAppRequested = { launchCoordinator.hasRequestedApp },
            isServerRestartPending = { launchCoordinator.isServerRestartPending },
            isAppRunning = { launchCoordinator.runningPackage != null },
            callbacks = object : WindowDisplayController.Callbacks {
                override fun onDisplayCreated(displayId: Int, width: Int, height: Int) {
                    RemoteAdbManager.getInstance()
                        .getPhonePushVideoInfo(launchCoordinator.currentPackageName)
                        ?.displayId = displayId
                    launchCoordinator.onDisplayCreated()
                }

                override fun onDisplayCreateFailed() {
                    launchCoordinator.onDisplayCreateFailed()
                }

                override fun onDisplaySizeChanged(
                    oldWidth: Int,
                    oldHeight: Int,
                    width: Int,
                    height: Int
                ) {
                    // 虚拟屏尺寸真正变化后，通知接单助手重置该窗口的识别逻辑。
                    OrderAssistantEngine.onWindowSizeChanged(this@AppWindowHostView)
                }

                override fun onDisplayReleased(displayId: Int) {
                    launchCoordinator.onDisplayReleased(displayId)
                }

                override fun onDisplayResized(displayId: Int, width: Int, height: Int) {
                    launchCoordinator.onDisplayResized(displayId, width, height)
                }

                override fun onWindowOrientationChanged(landscape: Boolean) {
                    onWindowOrientationChanged?.invoke(landscape)
                }
            }
        )

        launchCoordinator = AppLaunchCoordinator(
            context = context,
            packageManager = context.packageManager,
            mainHandler = mainHandler,
            launchExecutor = Executors.newSingleThreadExecutor(),
            display = displayController,
            content = contentHelper,
            callbacks = object : AppLaunchCoordinator.Callbacks {
                override fun onAppChanged(label: String?) {
                    onAppChanged?.invoke(label)
                }

                override fun onLaunchSettled() {
                    onLaunchSettled?.invoke()
                }
            }
        )

        inputHelper = WindowInputHelper(displayController)
        // 接单助手学习“用户点击打电话 → 跳到拨号页”的位置；只统计用户真实点击，
        // 自动注入的 orderTap / orderSwipe 不会触发。
        inputHelper.onUserTap = { x, y ->
            OrderAssistantEngine.onUserTap(this@AppWindowHostView, x, y)
            // 非 root 的 untrusted 虚拟屏系统键盘进不来：点击输入框后弹出
            // 主屏悬浮输入条（按点击点严格判断是否落在焦点输入框内）。
            OrderAccessibilityService.onWindowTapped(orderDisplayId, x, y)
        }

        // 触摸注入被系统连续丢弃（典型场景：双指手势的 UP 被丢弃后该
        // display 一直停留在“有手指按下”）时，把当前应用重新带回前台，
        // 让系统重建输入焦点，避免窗口触摸永久失效。
        displayController.onTouchInjectionStuck = {
            launchCoordinator.onTouchInjectionStuck()
        }
    }

    // ------------------------------------------------------------------ 窗口 API

    fun launchApp(
        packageName: String,
        label: String? = null,
        launchIntent: Intent? = null
    ) {
        launchCoordinator.launchApp(packageName, label, launchIntent)
    }

    /** 向当前窗口内正在运行的应用投递新 Intent（如导航到指定地点）。 */
    fun openIntentInCurrentWindow(intent: Intent): Boolean =
        launchCoordinator.openIntentInCurrentWindow(intent)

    /** 向当前窗口内的应用发送一次返回键。 */
    fun sendBackKey(): Boolean {
        val packageName = currentPackageName?.takeIf { it.isNotBlank() } ?: return false
        AppLog.logI("AppWindowHostView 窗口返回 packageName=$packageName")
        return inputHelper.keyTap(KeyEvent.KEYCODE_BACK)
    }

    fun clearApp() {
        launchCoordinator.clearApp()
    }

    /** 窗口分辨率设置变化后重建虚拟屏并刷新当前应用。 */
    fun refreshForDisplayConfigChange() {
        launchCoordinator.refreshForDisplayConfigChange()
    }

    fun openOnDefaultDisplay(): Boolean = launchCoordinator.openOnDefaultDisplay()

    fun restoreInWindowIfNeeded() {
        launchCoordinator.restoreInWindowIfNeeded()
    }

    /** MySuperServer Binder 断开：暂停当前窗口，等待服务恢复。 */
    fun onSuperServerDisconnected() {
        launchCoordinator.onSuperServerDisconnected()
    }

    /** MySuperServer Binder 恢复：重新打开该窗口的应用。 */
    fun onSuperServerConnected() {
        launchCoordinator.onSuperServerConnected()
    }

    fun setResizeDeferred(deferred: Boolean) {
        displayController.setResizeDeferred(deferred)
        if (deferred) return
        content.quickLaunchList.post {
            contentHelper.updateQuickLaunchLayout()
            displayController.onResizeDeferredEnded(this.width, this.height)
        }
    }

    fun setQuickLaunchApps(apps: List<AppInfo>) {
        contentHelper.setQuickLaunchApps(apps)
    }

    /**
     * 是否允许在空窗口中展示“猜你喜欢”。窗口板只对最后一个固定窗口开启，
     * 其余新开的空窗口只显示选择应用提示。
     */
    fun setQuickLaunchEnabled(enabled: Boolean) {
        contentHelper.setQuickLaunchEnabled(enabled)
    }

    fun setWindowLandscape(landscape: Boolean) {
        displayController.setWindowLandscape(landscape)
    }

    /**
     * 展示“窗口应用被系统强制休眠”的提示和恢复按钮。
     * 点击恢复后重新走打开 APP 流程。
     */
    fun showAppSleepingPrompt(
        packageName: String? = currentPackageName,
        label: String? = currentLabel
    ) {
        val target = packageName?.takeIf { it.isNotBlank() } ?: return
        contentHelper.showWindowSleeping(target, label) {
            launchCoordinator.restartApp(target)
        }
    }

    // ------------------------------------------------------------------ View 生命周期

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        displayController.onHostSizeChanged(width, height)
        if (displayController.isResizeDeferred) return
        content.quickLaunchList.post {
            contentHelper.updateQuickLaunchLayout()
            displayController.onHostLayoutSettled(width, height)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // 旋转 / 布局重排后快速重新 attach：取消待释放，保留原虚拟屏和 APP。
        pendingDetachRelease?.let { mainHandler.removeCallbacks(it) }
        pendingDetachRelease = null
        displayController.onAttachedToWindow()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        // 手势进行到一半时窗口被移除 / 重建：复位转发状态，避免下一条手势
        // 误以为仍属于虚拟屏。
        forwardingTouchGesture = false
        pendingDetachRelease?.let { mainHandler.removeCallbacks(it) }
        val release = Runnable {
            pendingDetachRelease = null
            displayController.onDetachedFromWindow()
        }
        pendingDetachRelease = release
        mainHandler.postDelayed(release, DETACH_RELEASE_DELAY_MS)
    }

    /**
     * 触摸事件只在 [dispatchTouchEvent] 里决策与转发，不再走 [onTouchEvent]。
     *
     * <p>为什么不用 onTouchEvent：onTouchEvent 只有在“没有任何子 View 消费这次
     * ACTION_DOWN”时才会被调用，宿主 View 树里任何可点击控件（占位页按钮、接单
     * 助手状态条等）都可能把整条手势抢走；而且一旦宿主 View 自己成为触摸目标，
     * 就会参与按压态 / 长按 / 点击 / 触摸取焦点等一整套 View 逻辑，和虚拟屏里的
     * 应用形成“两个接收方”。这里改为在事件进入宿主时就决定归属：应用画面接管
     * 窗口时，整条手势（DOWN / MOVE / UP / CANCEL）独占转发给虚拟屏，同一帧
     * 不再分发给宿主里的子 View。</p>
     *
     * <p>注意：display 级别的焦点 / 输入法策略仍由 WindowManager 决定（宿主窗口
     * 的 FLAG_NOT_FOCUSABLE、虚拟屏的 DISPLAY_IME_POLICY_LOCAL），本方法只负责
     * 让触摸链路保持单一、连续，不会改变窗口焦点归属。</p>
     */
    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev == null) return false

        // 每条手势只在 DOWN 时决策一次：中途不再改归属，避免宿主 View 与虚拟屏
        // 各拿到半条手势（例如 DOWN 被占位页消费、后续 MOVE 又注入到应用）。
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            forwardingTouchGesture = canForwardTouchToApp()
            if (forwardingTouchGesture) {
                WindowDisplayController.updateCurrentTouchDisplayId(
                    displayController.virtualDisplayDisplayId
                )
            }
        }
        if (!forwardingTouchGesture) {
            return super.dispatchTouchEvent(ev)
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 应用独占手势：禁止窗口板 / RecyclerView 把拖动过程当成翻页或
                // 窗口拖拽拦截；同时宿主窗口里其它已聚焦控件不会因为这次触摸
                // 失焦，InputMethodManager 也就不会顺带收起键盘。
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }

        inputHelper.forwardTouch(ev)

        if (ev.actionMasked == MotionEvent.ACTION_UP ||
            ev.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            forwardingTouchGesture = false
        }
        // 不调用 super：这条手势已经属于虚拟屏，宿主里的加载态 / 占位 / 提示条
        // 不应再对同一次触摸产生点击、长按或焦点变化。
        return true
    }

    /**
     * 当前是否应该把触摸独占转发给虚拟屏里的应用。
     *
     * <p>只有“应用画面已经接管窗口”时成立。占位页（猜你喜欢 / 全部应用 /
     * 应用休眠恢复按钮）与启动失败页仍按原样交给宿主 View 树处理，不能被吞掉。
     * 启动过程中 [launchCoordinator.runningPackage] 为 null，同样交给宿主。</p>
     */
    private fun canForwardTouchToApp(): Boolean {
        if (launchCoordinator.runningPackage == null) return false
        if (displayController.virtualDisplayDisplayId <= 0) return false
        if (displayController.displayWidth <= 0 || displayController.displayHeight <= 0) {
            return false
        }
        if (content.appTexture.visibility != View.VISIBLE) return false
        if (content.appPlaceholder.isVisible) return false
        return true
    }

    // ------------------------------------------------------------------ 接单助手窗口

    override val orderPackageName: String?
        get() = launchCoordinator.currentPackageName

    override val orderDisplayId: Int
        get() = displayController.virtualDisplayDisplayId

    override val orderWidth: Int
        get() = displayController.displayWidth

    override val orderHeight: Int
        get() = displayController.displayHeight

    override fun orderSetRoiHashListener(
        listener: ((OrderOcrHelper.RoiHashResult) -> Unit)?
    ) {
        displayController.setRoiHashListener(listener)
    }

    override fun orderSetRoiHashRegion(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        displayController.setRoiHashRegion(left, top, right, bottom)
    }

    override fun orderHasGlHash(): Boolean = displayController.hasGlHash()

    override fun orderCaptureOcrFrame(fullPage: Boolean, expandRatio: Float): OcrFrame? =
        displayController.captureOcrFrame(fullPage, expandRatio)

    override fun orderGlRioHash(): OrderOcrHelper.RoiHashResult? {
        return displayController.orderGlRioHash()
    }

    override fun orderCaptureBitmap(targetWidth: Int, targetHeight: Int): Bitmap? {
        if (!isAttachedToWindow) return null
        if (displayController.virtualDisplayDisplayId <= 0) return null
        if (launchCoordinator.runningPackage == null) return null
        val texture = content.appTexture
        if (!texture.isAvailable || texture.visibility != View.VISIBLE) return null
        val width = if (targetWidth > 0) targetWidth else {
            displayController.displayWidth.takeIf { it > 0 } ?: texture.width
        }
        val height = if (targetHeight > 0) targetHeight else {
            displayController.displayHeight.takeIf { it > 0 } ?: texture.height
        }
        if (width <= 0 || height <= 0) return null
        return runCatching { texture.getBitmap(width, height) }.getOrNull()
    }

    override fun orderTap(x: Float, y: Float): Boolean = inputHelper.tap(x, y)

    override fun orderSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean = inputHelper.swipe(startX, startY, endX, endY, durationMs)

    override fun orderKeyTap(keyCode: Int): Boolean = inputHelper.keyTap(keyCode)

    override fun showOrderAssistantStatus(type: Int, disabled: Boolean, enabled: Boolean) {
        overlayHelper.showStatus(type, disabled, enabled)
    }

    override fun showOrderAssistantTip(text: String?, highlight: Boolean) {
        overlayHelper.showTip(text, highlight)
    }

    private companion object {
        /** detach 后等待重新 attach 的时间；旋转重排 / RecyclerView 复用可能跨多帧。 */
        const val DETACH_RELEASE_DELAY_MS = 2_000L
    }
}

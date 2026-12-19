package com.sven.cardesk.ui.main

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.account.LoginActivity
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.WindowAppSleepEvent
import com.sven.cardesk.databinding.ActivityMainBinding
import com.sven.cardesk.databinding.WindowAppBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.superserver.MySuperServerClient
import com.sven.cardesk.utils.IconUtils
import com.sven.cardesk.utils.ToastUtils
import com.sven.cardesk.widget.WindowAction
import com.sven.cardesk.widget.WindowActionPopup
import com.sven.cardesk.widget.WindowHeightPopup
import com.sven.cardesk.widget.WindowImeInputOverlay
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode

/**
 * 窗口区域 UI 管理类：负责窗口板配置、应用恢复 / 启动、窗口菜单、
 * 窗口状态持久化以及窗口玻璃底图登记。
 */
class WindowUiManager(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val preferences: DesktopPreferences,
    private val glass: GlassBackdropController
) {

    var onRequestAllApps: ((Int) -> Unit)? = null
    var onWindowStateChanged: (() -> Unit)? = null
    var quickLaunchAppsProvider: (() -> List<AppInfo>)? = null

    private val board get() = binding.windowBoard
    val windowBindings: List<WindowAppBinding>
        get() = board.windowBindings

    private var targetWindowIndex = 0
    private var restoringWindows = false
    private var fullscreenWindowIndex: Int? = null
    private val restoreHandler = Handler(Looper.getMainLooper())
    private var restoreGeneration = 0
    private var pendingRestoreStep: Runnable? = null

    private var binderConnected = false
    private var binderRestartPending = false
    private var pendingInitialRestore = false
    private var pendingLaunch: Pair<Int, AppInfo>? = null
    private var pendingLaunchIntent: Intent? = null
    private var heightPopup: WindowHeightPopup? = null

    /** 当前记录的登录状态；用于从登录页返回后恢复窗口或退出时关闭窗口。 */
    private var loggedInState = false

    /** 未登录时被拦截的启动请求；登录成功后自动继续打开。 */
    private var pendingLoginLaunch: Pair<Int, AppInfo>? = null
    private var pendingLoginLaunchIntent: Intent? = null

    /** 登录提示是否已点击“去登录”；避免弹窗 dismiss 时清掉待启动请求。 */
    private var loginPromptConfirmed = false

    /** 当前虚拟屏实际使用的分辨率签名；从设置页返回后对比发现变化则刷新窗口。 */
    private var activeResolutionSignature = ""

    private val binderListener = object : MySuperServerClient.ConnectionListener {
        override fun onConnected() {
            restoreHandler.post { onBinderConnected() }
        }

        override fun onDisconnected() {
            restoreHandler.post { onBinderDisconnected() }
        }
    }

    fun setup() {
        board.onAllAppsClick = { index -> onRequestAllApps?.invoke(index) }
        board.onQuickLaunchApp = { index, app -> launchAppToWindow(index, app) }
        board.onWindowClick = { index, window -> showWindowMenu(index, window) }
        board.onAppChanged = { index, window ->
            setWindowIcon(window, window.appWindowHost.currentPackageName)
            preferences.setWindowPackage(index, window.appWindowHost.currentPackageName)
            OrderAssistantEngine.onWindowAppChanged(window.appWindowHost)
            onWindowStateChanged?.invoke()
        }
        board.onOrderChanged = { packages ->
            packages.forEachIndexed { index, packageName ->
                preferences.setWindowPackage(index, packageName)
            }
            persistState()
        }
        board.onRatiosChanged = { ratios, isFinal ->
            val hasExplicitRatios = board.hasExplicitRatios()
            preferences.cardRatios = ratios
            preferences.windowRatiosCustomized = true
            val referenceHeight = board.ratioReferenceHeight
            if (referenceHeight > 0) {
                preferences.cardRatiosReferenceHeight = referenceHeight
                preferences.cardRatiosLayoutVersion =
                    DesktopPreferences.CARD_RATIOS_LAYOUT_VERSION
            }
            if (isFinal) {
                if (hasExplicitRatios) cacheWindowWidths(ratios)
                quickLaunchAppsProvider?.invoke()?.let { updateQuickLaunchForEmptyWindows(it) }
            }
        }
        board.onAspectRatiosChanged = { ratios ->
            // 横竖屏切换 / 窗口板高度变化只更新布局比例，不覆盖按 APP 包名缓存的宽度；
            // 旧版本没有可信的 ratios 基准高度时缓存比例同样过期，直接清空等待当前布局重建。
            val hadTrustedReference =
                preferences.cardRatiosLayoutVersion >= DesktopPreferences.CARD_RATIOS_LAYOUT_VERSION &&
                        preferences.cardRatiosReferenceHeight > 0
            if (!hadTrustedReference) {
                preferences.clearWindowWidthRatios()
            }
            val referenceHeight = board.ratioReferenceHeight
            preferences.cardRatios = ratios
            preferences.cardRatiosReferenceHeight = referenceHeight
            preferences.windowRatiosCustomized = board.ratiosCustomizedFlag
            preferences.cardRatiosLayoutVersion = if (referenceHeight > 0) {
                DesktopPreferences.CARD_RATIOS_LAYOUT_VERSION
            } else {
                0
            }
        }
        board.onWindowWidthRatiosRescaled = { factor ->
            preferences.scaleWindowWidthRatios(factor)
        }
        board.onWindowsChanged = {
            if (!restoringWindows) {
                persistState()
                OrderAssistantEngine.syncWindows(
                    windowBindings.map { it.appWindowHost }
                )
            }
        }
        board.onWindowPartiallyVisible = { showWindowScrollGuide() }
        board.onThreeFingerScrollUsed = { onThreeFingerScrollUsed() }
        board.onScrollRoomChanged = { hasRoom ->
            if (!hasRoom) dismissWindowScrollGuide()
        }
        binding.windowScrollGuideReplay.setOnClickListener {
            AppLog.logI("WindowUiManager 重播三指滑动演示")
            board.playThreeFingerSwipeDemo()
        }

        binderConnected = MySuperServerClient.isConnected()
        activeResolutionSignature = windowResolutionSignature()
        loggedInState = LoginStore.isLoggedIn(activity)
        board.setBaseAspectRatio(windowResolutionAspect())
        val trustedReferenceHeight =
            if (preferences.cardRatiosLayoutVersion >=
                DesktopPreferences.CARD_RATIOS_LAYOUT_VERSION
            ) {
                preferences.cardRatiosReferenceHeight
            } else {
                0
            }
        board.setRatioReferenceHeight(trustedReferenceHeight)
        restoringWindows = true
        board.setWindowHeightRatios(
            preferences.windowHeightRatio,
            preferences.portraitWindowHeightRatio
        )
        board.configure(
            preferences.windowCount,
            preferences.cardRatios,
            storedWindowPackages(),
            preferences.windowRatiosCustomized
        )
        if (!loggedInState) {
            pendingInitialRestore = false
            AppLog.logI("WindowUiManager 未登录，跳过窗口应用自动恢复")
        } else if (binderConnected) {
            restoreWindowApps()
        } else {
            // 先不打开窗口：等 MySuperServer Binder 到达后再恢复，
            // 避免首次启动时窗口创建和 UserService 初始化互相抢跑。
            pendingInitialRestore = true
            AppLog.logI("WindowUiManager 等待 MySuperServer Binder 后再恢复窗口")
        }
        board.normalizeEmptyWindows()
        restoringWindows = false
        persistState()
        if (!preferences.threeFingerScrollGuideDone) {
            board.post { board.requestWindowVisibilityGuideCheck() }
        }
        registerOrderAssistantWindows()

        if (!EventBus.getDefault().isRegistered(this)) {
            EventBus.getDefault().register(this)
        }
        MySuperServerClient.addConnectionListener(binderListener)
        MySuperServerClient.startAsync(activity)
    }

    fun onResume() {
        syncLoginWindowState()
        applyConfiguration()
        applyWindowResolutionChangeIfNeeded()
        registerOrderAssistantWindows()
        refreshQuickLaunchForEmptyWindows()
        board.post {
            if (MySuperServerClient.isConnected()) {
                windowBindings.forEach { it.appWindowHost.restoreInWindowIfNeeded() }
            }
        }
    }

    fun release() {
        cancelRestoreSequence()
        heightPopup?.dismiss()
        heightPopup = null
        if (EventBus.getDefault().isRegistered(this)) {
            EventBus.getDefault().unregister(this)
        }
        MySuperServerClient.removeConnectionListener(binderListener)
        windowBindings.forEach { OrderAssistantEngine.unregisterWindow(it.appWindowHost) }
    }

    /** 未登录时提示并引导用户前往登录；返回 true 表示已登录。 */
    fun requireLoginForWindow(): Boolean {
        if (LoginStore.isLoggedIn(activity)) {
            loggedInState = true
            return true
        }
        AppLog.logI("WindowUiManager 未登录，拦截打开窗口")
        showLoginRequiredDialog()
        return false
    }

    private fun showLoginRequiredDialog() {
        loginPromptConfirmed = false
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.window_login_required_title),
                message = activity.getString(R.string.window_login_required_message),
                cancelText = activity.getString(R.string.window_login_required_cancel),
                confirmText = activity.getString(R.string.window_login_required_login),
                token = LOGIN_REQUIRED_DIALOG_TOKEN
            ),
            onCancel = {
                if (!LoginStore.isLoggedIn(activity)) {
                    pendingLoginLaunch = null
                    pendingLoginLaunchIntent = null
                }
            },
            onConfirm = {
                loginPromptConfirmed = true
                AppLog.logI("WindowUiManager 引导用户前往登录页")
                activity.startActivity(Intent(activity, LoginActivity::class.java))
            },
            onDismiss = {
                if (!LoginStore.isLoggedIn(activity) && !loginPromptConfirmed) {
                    // 用户取消或点击外部关闭弹窗时清理待启动请求；
                    // 点击“去登录”后的 dismiss 不清，登录成功后还要继续打开应用。
                    pendingLoginLaunch = null
                    pendingLoginLaunchIntent = null
                }
                loginPromptConfirmed = false
            }
        )
    }

    /** 从登录页 / 设置页返回后同步登录状态；已退出时关闭所有窗口应用。 */
    private fun syncLoginWindowState() {
        val loggedIn = LoginStore.isLoggedIn(activity)
        if (loggedIn == loggedInState) {
            if (!loggedIn) {
                pendingLoginLaunch = null
                pendingLoginLaunchIntent = null
            }
            return
        }
        loggedInState = loggedIn
        if (loggedIn) {
            AppLog.logI("WindowUiManager 登录成功，恢复窗口并继续待打开应用")
            if (!LoginStore.isLoggedIn(activity)) {
                pendingInitialRestore = false
            } else if (MySuperServerClient.isConnected()) {
                restoreWindowApps()
            } else {
                pendingInitialRestore = true
            }
        } else {
            AppLog.logI("WindowUiManager 登录态失效，关闭所有窗口应用")
            pendingLoginLaunch = null
            pendingLoginLaunchIntent = null
            pendingInitialRestore = false
            cancelRestoreSequence()
            windowBindings.forEach { window ->
                if (window.appWindowHost.currentPackageName != null) {
                    window.appWindowHost.clearApp()
                }
            }
            refreshQuickLaunchForEmptyWindows()
        }
    }

    private fun launchPendingLoginApp() {
        val pending = pendingLoginLaunch ?: return
        val launchIntent = pendingLoginLaunchIntent
        pendingLoginLaunch = null
        pendingLoginLaunchIntent = null
        if (!LoginStore.isLoggedIn(activity)) return
        AppLog.logI(
            "WindowUiManager 登录后继续打开待启动应用 " +
                    "${pending.second.label}(${pending.second.packageName}) " +
                    "窗口=${pending.first + 1}"
        )
        restoreHandler.post {
            launchAppToWindow(pending.first, pending.second, launchIntent)
        }
    }

    private fun windowResolutionSignature(): String =
        "${preferences.windowResolutionWidth}x${preferences.windowResolutionHeight}" +
                "@${preferences.windowResolutionDpi}"

    /** 窗口卡片宽高比与虚拟屏分辨率保持一致，避免画面上下 / 左右出现黑边。 */
    private fun windowResolutionAspect(): Float =
        preferences.windowResolutionWidth.toFloat() /
                preferences.windowResolutionHeight.coerceAtLeast(1).toFloat()

    private fun applyWindowResolutionChangeIfNeeded() {
        val signature = windowResolutionSignature()
        if (activeResolutionSignature.isEmpty()) {
            activeResolutionSignature = signature
            return
        }
        if (signature == activeResolutionSignature) return
        activeResolutionSignature = signature
        AppLog.logI("WindowUiManager 窗口分辨率变化，刷新全部窗口：$signature")
        // 旧的自定义窗口宽度按旧分辨率比例保存，分辨率变化后继续沿用会产生黑边；
        // 这里清空按 APP 缓存的比例并统一重置为与新分辨率一致的标准宽高比。
        windowBindings.forEachIndexed { index, window ->
            val packageName = window.appWindowHost.currentPackageName
                ?: board.packageHintAt(index)
            if (!packageName.isNullOrBlank()) {
                preferences.setWindowWidthRatio(packageName, null)
            }
        }
        board.setBaseAspectRatio(windowResolutionAspect(), resetCustomRatios = true)
        preferences.windowRatiosCustomized = false
        persistState()
        windowBindings.forEach { it.appWindowHost.refreshForDisplayConfigChange() }
    }

    private fun onBinderConnected() {
        val wasConnected = binderConnected
        binderConnected = true
        if (!wasConnected) {
            AppLog.logI("WindowUiManager MySuperServer Binder 已就绪，开始窗口流程")
        }
        val hadRestart = binderRestartPending
        binderRestartPending = false
        if (pendingInitialRestore) {
            pendingInitialRestore = false
            restoreWindowApps()
        }
        if (hadRestart) {
            // Binder 重启后旧的 VirtualDisplay 已经随 UserService 进程销毁，
            // 让每个窗口重新走一遍创建虚拟屏 + 启动应用流程。
            windowBindings.forEach { it.appWindowHost.onSuperServerConnected() }
        }
        pendingLaunch?.let { (index, app) ->
            val launchIntent = pendingLaunchIntent
            pendingLaunch = null
            pendingLaunchIntent = null
            launchAppToWindow(index, app, launchIntent)
        }
    }

    /**
     * 系统回收窗口中承载的第三方 APP 后，服务端通过 IMyAppService.sendMsg
     * 通知 APP；这里把提示投递到对应窗口。
     */
    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onWindowAppSleep(event: WindowAppSleepEvent) {
        AppLog.logI(
            "WindowUiManager 收到窗口应用休眠通知 " +
                    "package=${event.packageName} displayId=${event.displayId}"
        )
        // 只接受仍与当前窗口 displayId + 包名匹配的休眠通知；窗口重启 / 切换后
        // 旧 display 的延迟通知直接丢弃，避免新窗口误弹“强制休眠”提示。
        val target = windowBindings.firstOrNull {
            event.displayId > 0 &&
                    it.appWindowHost.orderDisplayId == event.displayId &&
                    it.appWindowHost.currentPackageName == event.packageName
        } ?: if (event.displayId <= 0) {
            windowBindings.firstOrNull {
                it.appWindowHost.currentPackageName == event.packageName
            }
        } else {
            null
        }
        if (target == null) {
            AppLog.logI(
                "WindowUiManager 忽略过期休眠通知 package=${event.packageName} " +
                        "displayId=${event.displayId}"
            )
            return
        }
        target.appWindowHost.showAppSleepingPrompt(event.packageName)
    }

    private fun onBinderDisconnected() {
        if (!binderConnected) return
        binderConnected = false
        binderRestartPending = true
        AppLog.logW("WindowUiManager MySuperServer Binder 断开，暂停窗口并等待重启")
        val restoreWasRunning = pendingRestoreStep != null
        cancelRestoreSequence()
        if (restoreWasRunning) {
            pendingInitialRestore = true
        }
        windowBindings.forEach { it.appWindowHost.onSuperServerDisconnected() }
    }

    fun applyConfiguration() {
        board.setBaseAspectRatio(windowResolutionAspect())
        board.setWindowHeightRatios(
            preferences.windowHeightRatio,
            preferences.portraitWindowHeightRatio
        )
        val count = preferences.windowCount
        // 只在配置数量与当前窗口数、窗口板容量都不一致时才重建窗口板。
        // 关闭窗口后 maxWindowCount 可能暂时大于实际窗口数，而 windowCount 又
        // 会被 MIN_WINDOW_COUNT 兜底；若只看 maxWindowCount，就会在返回桌面时
        // 误触发 configure() → clearApp() → 把所有应用重新打开一遍。
        if (board.windowCount != count && board.maxWindowCount != count) {
            restoringWindows = true
            board.configure(
                count,
                preferences.cardRatios,
                storedWindowPackages(),
                preferences.windowRatiosCustomized
            )
            if (MySuperServerClient.isConnected()) {
                restoreWindowApps()
            } else {
                pendingInitialRestore = true
            }
            board.normalizeEmptyWindows()
            restoringWindows = false
            persistState()
            if (!preferences.threeFingerScrollGuideDone) {
                board.post { board.requestWindowVisibilityGuideCheck() }
            }
        } else {
            board.setRatios(preferences.cardRatios)
            if (targetWindowIndex >= board.windowCount) targetWindowIndex = 0
        }
    }

    /**
     * 显示左侧竖向滑杆，实时调节所有窗口高度。
     * 调节期间窗口只显示白色背景 + 应用图标，虚拟屏不跟随缩放；
     * 只有点击“确认”才保存比例并恢复应用画面，点击“取消”恢复原高度。
     */
    fun showWindowHeightAdjust() {
        if (heightPopup != null) return
        board.cancelThreeFingerSwipeDemo(restore = true)
        val portrait = activity.resources.configuration.orientation ==
                Configuration.ORIENTATION_PORTRAIT
        val originalRatio = board.currentEffectiveWindowHeightRatio
        val popup = WindowHeightPopup(
            context = activity,
            initialRatio = originalRatio,
            onPreview = { ratio -> board.setCurrentWindowHeightRatio(ratio) },
            onConfirm = { ratio ->
                board.setCurrentWindowHeightRatio(ratio)
                if (portrait) {
                    preferences.portraitWindowHeightRatio = ratio
                } else {
                    preferences.windowHeightRatio = ratio
                }
                AppLog.logI(
                    "WindowUiManager 确认${if (portrait) "竖屏" else "横屏"}" +
                            "窗口高度=${(ratio * 100f).toInt()}%"
                )
            },
            onCancel = {
                board.setWindowHeightRatios(
                    preferences.windowHeightRatio,
                    preferences.portraitWindowHeightRatio
                )
                AppLog.logI(
                    "WindowUiManager 取消窗口高度调节，恢复=${(originalRatio * 100f).toInt()}%"
                )
            },
            onDismissed = { heightPopup = null }
        )
        heightPopup = popup
        popup.show()
    }

    fun dismissWindowHeightAdjust() {
        heightPopup?.dismiss()
        heightPopup = null
    }

    /** 新增窗口未完整显示时，提示用户使用三指左右滑动移动窗口板。 */
    private fun showWindowScrollGuide() {
        if (preferences.threeFingerScrollGuideDone) return
        if (board.currentFullscreenIndex != null) return
        if (!board.hasScrollRoom) return
        val guide = binding.windowScrollGuide
        if (guide.visibility != View.VISIBLE) {
            guide.animate().cancel()
            guide.alpha = 0f
            guide.visibility = View.VISIBLE
            guide.animate().alpha(1f).setDuration(200L).start()
        }
        // 同时播放三指滑动 + 窗口真实移动的演示，让用户直接看到效果。
        board.playThreeFingerSwipeDemo()
        AppLog.logI("WindowUiManager 显示三指滑动窗口引导")
    }

    /**
     * 三指滑动真正改变了窗口板位置后才算“生效”，
     * 此时永久记录并隐藏引导，后续不再重复展示。
     */
    private fun onThreeFingerScrollUsed() {
        if (!preferences.threeFingerScrollGuideDone) {
            preferences.threeFingerScrollGuideDone = true
        }
        board.cancelThreeFingerSwipeDemo(restore = false)
        fadeOutWindowScrollGuide()
        AppLog.logI("WindowUiManager 三指滑动已生效，隐藏引导")
    }

    /**
     * 窗口板已经不需要滚动（例如关闭窗口后已能全部显示）时收起引导，
     * 但不写入“已学会”标记，之后新增窗口仍可再次引导。
     */
    private fun dismissWindowScrollGuide() {
        if (preferences.threeFingerScrollGuideDone) return
        if (binding.windowScrollGuide.visibility != View.VISIBLE) return
        board.cancelThreeFingerSwipeDemo(restore = true)
        fadeOutWindowScrollGuide()
        AppLog.logI("WindowUiManager 窗口板已无滚动空间，隐藏三指滑动引导")
    }

    private fun fadeOutWindowScrollGuide() {
        val guide = binding.windowScrollGuide
        if (guide.visibility != View.VISIBLE) return
        guide.animate().cancel()
        guide.animate().alpha(0f).setDuration(150L).withEndAction {
            guide.visibility = View.GONE
            guide.alpha = 1f
        }.start()
    }

    fun registerOrderAssistantWindows() {
        windowBindings.forEach { window ->
            OrderAssistantEngine.registerWindow(window.appWindowHost)
        }
    }

    fun persistState() {
        preferences.windowCount = board.windowCount
        // 串行恢复时后续窗口还没有调用 launchApp，currentPackageName 为空；
        // 此时使用 WindowBoardView 保存的 packageHint，避免被 persistState 清空。
        val packages = windowBindings.mapIndexed { index, window ->
            window.appWindowHost.currentPackageName ?: board.packageHintAt(index)
        }
        repeat(preferences.windowCount) { index ->
            preferences.setWindowPackage(index, packages.getOrNull(index))
        }
        preferences.cardRatios = board.currentRatios
        val referenceHeight = board.ratioReferenceHeight
        preferences.cardRatiosReferenceHeight = referenceHeight
        preferences.cardRatiosLayoutVersion = if (referenceHeight > 0) {
            DesktopPreferences.CARD_RATIOS_LAYOUT_VERSION
        } else {
            0
        }
        // 窗口新增 / 关闭后，最后一个空窗口可能是在“快捷应用列表未变化”时创建的，
        // 此时不会有 onCommonAppsChanged 回调。这里主动补一次，保证滑动到该窗口时
        // “猜你想要”内容已经就绪。
        refreshQuickLaunchForEmptyWindows()
        onWindowStateChanged?.invoke()
        updateGlassViews()
    }

    private fun updateGlassViews() {
        val glasses = windowBindings.map { it.windowGlass }
        if (glass.setWindowGlasses(glasses)) {
            glass.refresh()
        }
    }

    fun isAppOpen(packageName: String): Boolean = findOpenWindow(packageName) >= 0

    fun launchAppToWindow(
        index: Int,
        app: AppInfo,
        launchIntent: Intent? = null
    ): Boolean {
        val windowIndex = index.coerceIn(0, board.windowCount - 1)
        if (!LoginStore.isLoggedIn(activity)) {
            pendingLoginLaunch = windowIndex to app
            pendingLoginLaunchIntent = launchIntent
            AppLog.logI(
                "WindowUiManager 未登录，拦截打开窗口 ${app.packageName} " +
                        "窗口=${windowIndex + 1}"
            )
            showLoginRequiredDialog()
            return false
        }
        loggedInState = true
        // 用户手动选择应用时停止自动恢复，避免后台继续串行拉起旧窗口。
        cancelRestoreSequence()
        if (!MySuperServerClient.isConnected()) {
            pendingLaunch = windowIndex to app
            pendingLaunchIntent = launchIntent
            AppLog.logI(
                "WindowUiManager MySuperServer Binder 未就绪，暂缓启动 ${app.packageName} " +
                        "到窗口 ${windowIndex + 1}"
            )
            toast(activity.getString(R.string.window_waiting_server))
            return true
        }
        val existingWindow = findOpenWindow(app.packageName)
        if (existingWindow >= 0) {
            if (launchIntent != null &&
                windowBindings[existingWindow].appWindowHost.openIntentInCurrentWindow(launchIntent)
            ) {
                board.scrollToWindow(existingWindow)
                AppLog.logI(
                    "WindowUiManager 复用已打开窗口发送 Intent ${app.packageName} " +
                            "窗口=${existingWindow + 1}"
                )
                return true
            }
            showAlreadyOpen(existingWindow, app)
            return false
        }
        AnalyticsTracker.track(
            "app_launch",
            mapOf("package" to app.packageName, "window" to windowIndex)
        )
        if (windowIndex == board.windowCount - 1) {
            board.reserveQuickWindowSlot()
        }
        cacheWindowWidth(windowIndex)
        prepareWindowWidth(windowIndex, app.packageName)
        windowBindings[windowIndex].appWindowHost.launchApp(
            app.packageName,
            app.label,
            launchIntent
        )
        board.ensureEmptyWindow()
        preferences.setWindowPackage(windowIndex, app.packageName)
        preferences.pushRecentApp(app.packageName)
        val targetWindow = windowBindings[windowIndex]
        targetWindow.root.post {
            setWindowIcon(targetWindow, app.packageName, app.icon)
        }
        persistState()
        board.scrollToWindow(windowIndex)
        AppLog.logI("WindowUiManager 启动应用 ${app.packageName} 到窗口 ${windowIndex + 1}")
//        toast(activity.getString(R.string.apps_launched_window, windowIndex + 1, app.label))
        return true
    }

    fun launchApp(app: AppInfo, launchIntent: Intent? = null): Boolean {
        // 从 Dock 快捷启动 / 应用抽屉直接点击应用时，优先使用空闲窗口，
        // 不能复用当前已有其他应用的窗口，否则会把原来窗口内的 APP 顶掉。
        val existingWindow = findOpenWindow(app.packageName)
        if (existingWindow >= 0) {
            if (launchIntent != null &&
                windowBindings[existingWindow].appWindowHost.openIntentInCurrentWindow(launchIntent)
            ) {
                board.scrollToWindow(existingWindow)
                AppLog.logI(
                    "WindowUiManager 复用已打开窗口发送 Intent ${app.packageName} " +
                            "窗口=${existingWindow + 1}"
                )
                return true
            }
            showAlreadyOpen(existingWindow, app)
            return false
        }
        return launchAppToWindow(requestNextWindowIndex(), app, launchIntent)
    }

    /** 语音快捷指令：按包名关闭正在窗口中运行的 APP。 */
    fun closeAppByPackage(packageName: String): Boolean {
        val index = findOpenWindow(packageName)
        if (index < 0) return false
        clearWindow(index)
        AppLog.logI("WindowUiManager 关闭应用窗口 pkg=$packageName index=$index")
        return true
    }

    fun requestNextWindowIndex(): Int {
        var emptyWindow = (0 until board.windowCount).firstOrNull {
            windowPackageAt(it).isNullOrBlank()
        }
        if (emptyWindow == null) {
            emptyWindow = growWindowForNewApp()
        }
        return emptyWindow ?: targetWindowIndex
    }

    private fun windowPackageAt(index: Int): String? =
        windowBindings.getOrNull(index)?.appWindowHost?.currentPackageName
            ?: board.packageHintAt(index)
            ?: preferences.windowPackage(index)

    private fun findOpenWindow(packageName: String): Int =
        windowBindings.indexOfFirst {
            it.appWindowHost.currentPackageName == packageName
        }

    private fun showAlreadyOpen(windowIndex: Int, app: AppInfo) {
        AppLog.logI("WindowUiManager 应用已在窗口 ${windowIndex + 1} 打开：${app.packageName}")
        board.scrollToWindow(windowIndex)
        toast(activity.getString(R.string.apps_already_open, windowIndex + 1, app.label))
    }

    /**
     * 窗口宽度缓存只和 APP 包名绑定：窗口位置变化、关闭后重新打开、
     * 甚至换到另一个窗口，都继续使用该 APP 上次的宽度。
     */
    private fun cacheWindowWidth(index: Int) {
        if (!board.hasExplicitRatios()) return
        val window = windowBindings.getOrNull(index) ?: return
        val packageName = window.appWindowHost.currentPackageName ?: return
        val ratio = board.windowRatioAt(index) ?: return
        preferences.setWindowWidthRatio(packageName, ratio)
    }

    private fun prepareWindowWidth(index: Int, packageName: String) {
        preferences.windowWidthRatio(packageName)?.let { ratio ->
            board.setWindowRatio(index, ratio)
            AppLog.logI(
                "WindowUiManager 恢复应用窗口宽度 package=$packageName " +
                        "window=${index + 1} ratio=$ratio"
            )
        }
        if (board.hasExplicitRatios()) {
            board.windowRatioAt(index)?.let { ratio ->
                preferences.setWindowWidthRatio(packageName, ratio)
            }
        }
    }

    private fun cacheWindowWidths(ratios: FloatArray) {
        windowBindings.forEachIndexed { index, window ->
            val packageName = window.appWindowHost.currentPackageName
            if (packageName.isNullOrBlank()) return@forEachIndexed
            val ratio = ratios.getOrNull(index) ?: return@forEachIndexed
            preferences.setWindowWidthRatio(packageName, ratio)
        }
    }

    fun updateQuickLaunchForEmptyWindows(apps: List<AppInfo>) {
        // 只有最后一个固定窗口展示“猜你喜欢”，但所有空窗口都缓存一份快捷应用，
        // 避免窗口顺序变化后“猜你喜欢”变成空白。
        windowBindings.forEach { window ->
            if (window.appWindowHost.currentPackageName == null) {
                window.appWindowHost.setQuickLaunchApps(apps)
            }
        }
    }

    private fun refreshQuickLaunchForEmptyWindows() {
        quickLaunchAppsProvider?.invoke()?.let { updateQuickLaunchForEmptyWindows(it) }
    }

    private fun storedWindowPackages(): List<String?> =
        (0 until preferences.windowCount).map { preferences.windowPackage(it) }

    /**
     * 恢复上次打开的窗口。窗口按从左到右的顺序串行启动：
     * 前一个窗口完成虚拟屏创建 / startActivity 后，才启动下一个，
     * 避免首次打开 APP 时多个窗口同时创建虚拟屏造成偶发失败。
     */
    private fun restoreWindowApps() {
        if (!LoginStore.isLoggedIn(activity)) {
            AppLog.logI("WindowUiManager 未登录，跳过恢复窗口应用")
            pendingInitialRestore = false
            return
        }
        cancelRestoreSequence()
        val generation = restoreGeneration
        val pending = mutableListOf<Pair<Int, String>>()

        windowBindings.forEachIndexed { index, window ->
            if (index == board.windowCount - 1) {
                window.appWindowHost.clearApp()
                setWindowIcon(window, null)
                return@forEachIndexed
            }
            val packageName = window.appWindowHost.currentPackageName
                ?: board.packageHintAt(index)
                ?: preferences.windowPackage(index)
            if (window.appWindowHost.currentPackageName != packageName) {
                if (packageName.isNullOrBlank()) {
                    window.appWindowHost.clearApp()
                    setWindowIcon(window, null)
                } else {
                    pending += index to packageName
                    setWindowIcon(window, packageName)
                }
            } else {
                setWindowIcon(window, packageName)
            }
        }

        if (pending.isEmpty()) {
            launchPendingLoginApp()
            return
        }
        AppLog.logI(
            "WindowUiManager 依次恢复窗口：" +
                    pending.joinToString { "${it.first + 1}:${it.second}" }
        )
        launchNextRestoreWindow(generation, pending, 0)
    }

    private fun launchNextRestoreWindow(
        generation: Int,
        pending: List<Pair<Int, String>>,
        position: Int
    ) {
        if (generation != restoreGeneration) return
        if (position >= pending.size) {
            pendingRestoreStep = null
            launchPendingLoginApp()
            return
        }
        val window = windowBindings.getOrNull(pending[position].first)
        if (window == null) {
            launchNextRestoreWindow(generation, pending, position + 1)
            return
        }
        val (index, packageName) = pending[position]
        val host = window.appWindowHost

        pendingRestoreStep?.let { restoreHandler.removeCallbacks(it) }
        pendingRestoreStep = null

        val timeout = Runnable {
            if (generation != restoreGeneration) return@Runnable
            host.onLaunchSettled = null
            AppLog.logW(
                "WindowUiManager 恢复窗口等待超时，继续下一个 " +
                        "index=$index package=$packageName"
            )
            launchNextRestoreWindow(generation, pending, position + 1)
        }

        host.onLaunchSettled = {
            host.onLaunchSettled = null
            if (generation == restoreGeneration && pendingRestoreStep === timeout) {
                pendingRestoreStep = null
                restoreHandler.removeCallbacks(timeout)
                // 用 post 避免在 launchApp 的同步回调里递归启动下一个窗口。
                restoreHandler.post {
                    launchNextRestoreWindow(generation, pending, position + 1)
                }
            }
        }
        pendingRestoreStep = timeout
        restoreHandler.postDelayed(timeout, RESTORE_STEP_TIMEOUT_MS)

        AppLog.logI(
            "WindowUiManager 依次恢复窗口 ${position + 1}/${pending.size} " +
                    "index=$index package=$packageName"
        )
        prepareWindowWidth(index, packageName)
        host.launchApp(packageName)
        setWindowIcon(window, packageName)
    }

    private fun cancelRestoreSequence() {
        restoreGeneration++
        pendingRestoreStep?.let { restoreHandler.removeCallbacks(it) }
        pendingRestoreStep = null
        windowBindings.forEach { it.appWindowHost.onLaunchSettled = null }
    }

    private fun setWindowIcon(
        window: WindowAppBinding,
        packageName: String?,
        icon: Drawable? = null
    ) {
        if (packageName.isNullOrBlank()) {
            window.resizeAppIcon.setImageResource(R.drawable.ic_apps)
            window.resizeAppIcon.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.text_secondary)
            )
            return
        }
        if (icon != null) {
            // 用户点击快捷启动时直接复用已经加载好的应用图标，避免主线程
            // 再去 PackageManager 查询和栅格化图标。
            window.resizeAppIcon.setImageDrawable(
                IconUtils.roundedForDisplay(activity, icon)
            )
            window.resizeAppIcon.imageTintList = null
            return
        }
        runCatching {
            val appIcon = IconUtils.roundedForDisplay(
                activity,
                activity.packageManager.getApplicationIcon(packageName)
            )
            window.resizeAppIcon.setImageDrawable(appIcon)
            window.resizeAppIcon.imageTintList = null
        }.onFailure {
            window.resizeAppIcon.setImageResource(R.drawable.ic_apps)
        }
    }

    private fun showWindowMenu(index: Int, window: WindowAppBinding) {
        val packageName = window.appWindowHost.currentPackageName?.takeIf { it.isNotBlank() }
        val icon = packageName?.let { pkg ->
            runCatching {
                val raw = activity.packageManager.getApplicationIcon(pkg)
                IconUtils.roundedForDisplay(activity, raw)
            }.getOrNull()
        }
        val label = window.appWindowHost.currentLabel ?: packageName?.let { pkg ->
            runCatching {
                activity.packageManager.getApplicationLabel(
                    activity.packageManager.getApplicationInfo(pkg, 0)
                ).toString()
            }.getOrNull()
        }
        val portrait = activity.resources.configuration.orientation ==
                Configuration.ORIENTATION_PORTRAIT
        val actions = mutableListOf<WindowAction>()
        if (!portrait && packageName != null) {
            actions += WindowAction(
                label = activity.getString(R.string.window_height_title),
                iconRes = R.drawable.ic_window_height,
                iconColorRes = R.color.accent_cyan
            ) { showWindowHeightAdjust() }
        }
        // 系统输入法没有进入虚拟屏（untrusted 屏，或系统签名模式下
        // setDisplayImePolicy 未生效）时，保留手动“键盘输入”入口，
        // 避免窗口里的输入框完全无法输入。
        val displayId = window.appWindowHost.orderDisplayId
        if (packageName != null && displayId > 0 &&
            WindowImeInputOverlay.shouldUseOverlay(activity, displayId)
        ) {
            actions += WindowAction(
                label = activity.getString(R.string.window_ime_input),
                iconRes = R.drawable.ic_keyboard,
                iconColorRes = R.color.accent_cyan
            ) {
                WindowImeInputOverlay.showManual(activity, displayId, packageName)
            }
        }
        actions += WindowAction(
            label = activity.getString(R.string.window_close),
            iconRes = R.drawable.ic_close,
            iconColorRes = R.color.accent_red
        ) { clearWindow(index) }
        WindowActionPopup(
            context = activity,
            anchor = window.windowDragHandle,
            windowWidthPx = (window.root.width * 0.6).toInt(),
            appIcon = icon,
            appLabel = label,
            actions = actions
        ).show()
    }

    private fun openWindowOnDefaultDisplay(index: Int) {
        val window = board.windowAt(index) ?: return
        AnalyticsTracker.track("window_fullscreen_click", mapOf("index" to index))
        if (!window.appWindowHost.openOnDefaultDisplay()) {
            AppLog.logW("WindowUiManager 窗口 ${index + 1} 投屏到主屏失败")
            toast(activity.getString(R.string.window_start_failed))
        } else {
            AppLog.logI("WindowUiManager 窗口 ${index + 1} 已投屏到主屏")
        }
    }

    private fun toggleFullscreen(index: Int) {
        beginWindowResizeTransition()
        val target = if (board.currentFullscreenIndex == index) null else index
        fullscreenWindowIndex = target
        if (target != null) dismissWindowScrollGuide()
        board.setFullscreen(target)
        finishWindowResizeTransition()
    }

    private fun beginWindowResizeTransition(hint: String? = null) {
        windowBindings.forEach { it.appWindowHost.setResizeDeferred(true) }
        setResizeOverlaysVisible(true, hint)
    }

    private fun finishWindowResizeTransition() {
        board.post {
            windowBindings.forEach { it.appWindowHost.setResizeDeferred(false) }
            setResizeOverlaysVisible(false)
        }
    }

    private fun setResizeOverlaysVisible(visible: Boolean, hint: String? = null) {
        windowBindings.forEach { window ->
            window.resizeOverlay.visibility = if (visible) View.VISIBLE else View.GONE
            if (visible) window.resizeOverlayHint.text = hint.orEmpty()
        }
    }

    private fun clearWindow(index: Int) {
        AnalyticsTracker.track("window_close_click", mapOf("index" to index))
        if (fullscreenWindowIndex == index) {
            toggleFullscreen(index)
        }
        board.closeWindow(index)
        persistState()
    }

    private fun growWindowForNewApp(): Int? {
        if (board.windowCount < board.maxWindowCount) {
            board.ensureEmptyWindow()
            persistState()
            return board.windowCount - 1
        }
        board.reserveQuickWindowSlot()
        persistState()
        return (0 until board.windowCount).firstOrNull {
            windowPackageAt(it).isNullOrBlank()
        }
    }

    private fun toast(message: String) {
        ToastUtils.show(activity, message)
    }

    private companion object {
        const val LOGIN_REQUIRED_DIALOG_TOKEN = "window_login_required"
        /**
         * 单个窗口恢复等待上限；正常情况下由 onLaunchSettled 提前触发。
         * 该兜底时间大于启动 watchdog 的 12 秒，保证严格串行、不会重叠启动。
         */
        // 单窗口失败时会自动执行一次“关闭再打开”恢复（约 20s），
        // 串行恢复必须等到恢复结束，避免多个虚拟屏同时创建互相加剧失败。
        const val RESTORE_STEP_TIMEOUT_MS = 24_000L
    }
}

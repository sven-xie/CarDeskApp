package com.sven.cardesk.ui

import android.Manifest
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.core.background.DesktopBackgroundController
import com.sven.cardesk.core.eyecare.EyeCareController
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.AppExit
import com.sven.cardesk.core.system.LandscapeLock
import com.sven.cardesk.core.trafficlight.TrafficLightUiState
import com.sven.cardesk.core.weather.WeatherInfo
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.AppRepository
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ActivityMainBinding
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.ui.helper.AppFloatingBubble
import com.sven.cardesk.ui.helper.MainEventHelper
import com.sven.cardesk.ui.main.ActionBarUiManager
import com.sven.cardesk.ui.main.AppDrawerController
import com.sven.cardesk.ui.main.BatteryStatus
import com.sven.cardesk.ui.main.ConnectivityStatus
import com.sven.cardesk.ui.main.DesktopMonitorManager
import com.sven.cardesk.ui.main.GlassBackdropController
import com.sven.cardesk.ui.main.GpsStatus
import com.sven.cardesk.ui.main.PerformanceStatus
import com.sven.cardesk.ui.main.TopBarUiManager
import com.sven.cardesk.ui.main.WindowUiManager
import com.sven.cardesk.ui.permission.PermissionGuideController
import com.sven.cardesk.ui.settings.OrderAssistantQuickSettingsDialog
import com.sven.cardesk.ui.settings.VoiceAssistantQuickSettingsDialog
import com.sven.cardesk.update.AppUpdatePrompt
import com.sven.cardesk.voice.VoiceAssistantService
import com.sven.cardesk.voice.VoiceQuickCommandUiBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 桌面主界面。
 *
 * 只负责生命周期、权限、模块装配与定时任务回调分发；
 * 具体 UI 逻辑分别由标题栏 / 窗口 / 操作栏三个管理类处理，
 * 所有定时检测统一由 [DesktopMonitorManager] 在单一线程中调度。
 */
class MainActivity : AppCompatActivity(), DesktopMonitorManager.Listener,
    VoiceQuickCommandUiBridge.Handler {

    private var privacyReady = false
    private lateinit var binding: ActivityMainBinding
    private lateinit var preferences: DesktopPreferences
    private lateinit var backgroundController: DesktopBackgroundController
    private lateinit var glassController: GlassBackdropController
    private lateinit var topBarUi: TopBarUiManager
    private lateinit var windowUi: WindowUiManager
    private lateinit var actionBarUi: ActionBarUiManager
    private lateinit var appDrawerUi: AppDrawerController
    private lateinit var monitorManager: DesktopMonitorManager
    private lateinit var permissionGuide: PermissionGuideController
    private lateinit var orderAssistantQuickSettings: OrderAssistantQuickSettingsDialog
    private lateinit var voiceAssistantQuickSettings: VoiceAssistantQuickSettingsDialog

    private val mainEventHelper by lazy { MainEventHelper() }

    /** 内部页面 / 系统设置跳转时允许 MainActivity 暂时离开前台。 */
    private var allowTemporaryLeave = false

    /** 上次应用背景的标识，用于避免每次返回首页都重建全屏磨砂底图。 */
    private var lastBackgroundKey: String? = null

    /** 上次护眼遮罩透明度，避免定时任务重复设置 View。 */
    private var lastEyeCareAlpha = -1f

    private val eyeCareListener: () -> Unit = { refreshEyeCareOverlay() }

    private val inputFocusHandler = Handler(Looper.getMainLooper())
    private var lastNotFocusable = false

    /**
     * 定期检查窗口里的输入法键盘。
     *
     * 本机 ROM 同一时间只有一个 display 能持有 focused window：窗口里的键盘弹出后，
     * 触摸宿主窗口（即使只是点键盘）会让宿主窗口重新抢到焦点，系统随之把输入法
     * 切回主屏并销毁键盘，表现就是“一点键盘键盘就消失、之后也无法再输入”。
     * 键盘可见期间把宿主窗口设为不可获取焦点（触摸仍然正常），键盘隐藏后恢复，
     * 这样宿主窗口既不影响窗口内输入，也不影响自身的应用抽屉搜索。
     */
    private val inputFocusRunnable = object : Runnable {
        override fun run() {
            updateWindowInputFocusMode()
            inputFocusHandler.postDelayed(this, INPUT_FOCUS_POLL_MS)
        }
    }

    private fun updateWindowInputFocusMode() {
        if (!privacyReady) return
        val windowImeVisible = OrderAssistantEngine.hasVisibleImeOnAnyWindow()
        // 应用抽屉打开时宿主需要自己的输入法（搜索框），此时必须可获焦。
        val hostNeedsIme = appDrawerUi.isOpen
        val notFocusable = windowImeVisible && !hostNeedsIme
        if (notFocusable == lastNotFocusable) return
        val flags = window.attributes.flags
        val current = (flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0
        if (current == notFocusable) {
            lastNotFocusable = notFocusable
            return
        }
        lastNotFocusable = notFocusable
        if (notFocusable) {
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
        AppLog.logI(
            "MainActivity 宿主窗口焦点模式 notFocusable=$notFocusable " +
                    "(窗口键盘可见=$windowImeVisible 抽屉打开=$hostNeedsIme)"
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 全局准则：所有插件初始化都必须在隐私协议同意后进行。
        // MainActivity 被直接拉起（adb / 最近任务）时，先回到隐私确认页。
        if (!PrivacyGuard.ensureAgreed(this)) return
        privacyReady = true
        AppLog.logI("MainActivity onCreate")
        LandscapeLock.applyToActivity(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        preferences = DesktopPreferences(this)
        EyeCareController.addListener(eyeCareListener)
        refreshEyeCareOverlay()
        orderAssistantQuickSettings = OrderAssistantQuickSettingsDialog(this, preferences)
        voiceAssistantQuickSettings = VoiceAssistantQuickSettingsDialog(this, preferences)
        backgroundController = DesktopBackgroundController(
            this,
            binding.backgroundImage,
            binding.backgroundVideo,
            binding.backgroundScrim
        )
        glassController = GlassBackdropController(binding)

        topBarUi = TopBarUiManager(this, binding, preferences)
        windowUi = WindowUiManager(this, binding, preferences, glassController)
        actionBarUi = ActionBarUiManager(this, binding, preferences, glassController)
        appDrawerUi = AppDrawerController(this, binding, windowUi)
        monitorManager = DesktopMonitorManager(this, this)
        permissionGuide = PermissionGuideController(this, preferences) {
            onPermissionsChanged()
        }

        wireModules()
        setupBackNavigation()

        windowUi.setup()
        actionBarUi.setup()
        appDrawerUi.setup()
        topBarUi.setup()

        mainEventHelper.start(this)

        topBarUi.applyConfig()
        actionBarUi.applyHeight()
        topBarUi.renderTrafficLight(TrafficLightUiState())
        appDrawerUi.loadAppsIfNeeded()
        actionBarUi.updateCommonApps()
        binding.mainRoot.post { permissionGuide.startIfNeeded() }
        AppLog.logI("MainActivity 界面初始化完成，窗口数=${preferences.windowCount}")

        // 启动检查更新：通过 cardesk/car/getConfigByKey 读取 my_car_config.update。
        lifecycleScope.launch {
            runCatching { AppUpdatePrompt.checkAndPrompt(this@MainActivity) }
                .onFailure { AppLog.logW("MainActivity 启动检查更新失败：${it.message}") }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!privacyReady) return
        allowTemporaryLeave = false
        AppLog.logI("MainActivity onResume 恢复前台")
        // 用户可能在系统设置里重新打开自动旋转，回到桌面时再次锁定横屏。
        LandscapeLock.applyToActivity(this)
        permissionGuide.onResume()
        val backgroundKey = "${preferences.backgroundUri}|${preferences.backgroundType}"
        val backgroundChanged = backgroundKey != lastBackgroundKey
        lastBackgroundKey = backgroundKey
        backgroundController.apply(preferences)
        updateBackgroundPlayback()
        refreshEyeCareOverlay()
        topBarUi.applyConfig()
        // 背景与布局未变化时复用现有磨砂底图，避免每次返回首页都创建全屏 Bitmap；
        // 视频背景会周期性变化，仍需立即刷新一次。
        if (backgroundChanged || binding.backgroundVideo.visibility == View.VISIBLE) {
            binding.mainRoot.post { glassController.refresh() }
        }
        binding.windowBoard.postDelayed({ binding.windowBoard.enableWindowShadows() }, 250L)

        windowUi.onResume()
        orderAssistantQuickSettings.onResume()
        voiceAssistantQuickSettings.onResume()
        actionBarUi.applyHeight()
        appDrawerUi.loadAppsIfNeeded()
        actionBarUi.updateCommonApps()
        if (permissionGuide.hasAllRequiredPermissions()) {
            startFunctionalModules()
        } else {
            AppLog.logI("MainActivity 权限引导未完成，暂不启动功能模块")
        }
        inputFocusHandler.removeCallbacks(inputFocusRunnable)
        inputFocusHandler.post(inputFocusRunnable)

        // Android 10 可能在 onCreate 之后才派发初始状态栏可见性事件，
        // 因此在窗口稳定后再重新应用一次沉浸模式。
        window.decorView.postDelayed({
            WindowInsetsControllerCompat(window, window.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }, 800L)

        // 从“安装未知应用”设置页返回后，权限已开启则自动继续安装。
        AppUpdatePrompt.onActivityResumed(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // singleTask 复用已有实例：只恢复前台，不重建窗口和虚拟屏。
        AppLog.logI("MainActivity onNewIntent 复用已有页面")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            WindowInsetsControllerCompat(window, window.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    override fun startActivity(intent: Intent) {
        allowTemporaryLeave = true
        try {
            super.startActivity(intent)
        } catch (error: Exception) {
            allowTemporaryLeave = false
            throw error
        }
    }

    override fun startActivity(intent: Intent, options: Bundle?) {
        if (!isVirtualDisplayLaunch(options)) {
            allowTemporaryLeave = true
        }
        try {
            super.startActivity(intent, options)
        } catch (error: Exception) {
            allowTemporaryLeave = false
            throw error
        }
    }

    private fun isVirtualDisplayLaunch(options: Bundle?): Boolean {
        val displayId = options?.getInt(LAUNCH_DISPLAY_ID_KEY, Display.DEFAULT_DISPLAY)
            ?: Display.DEFAULT_DISPLAY
        return displayId != Display.DEFAULT_DISPLAY
    }

    /**
     * 用户按 Home / 最近任务离开桌面时，将自身任务拉回前台。
     * 从桌面主动打开设置页等页面时由 [startActivity] 放行，不做拦截。
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!privacyReady || allowTemporaryLeave || isFinishing) return
        AppLog.logI("MainActivity 拦截 Home 离开，保持桌面在前台")
//        window.decorView.postDelayed({ bringTaskToFront() }, HOME_BLOCK_DELAY_MS)
    }

    private fun bringTaskToFront() {
        if (!privacyReady || allowTemporaryLeave || isFinishing) return
        val manager = getSystemService(ActivityManager::class.java) ?: return
        runCatching { manager.moveTaskToFront(taskId, 0) }
            .onFailure { AppLog.logW("MainActivity 拉回任务失败：${it.message}") }
    }

    override fun onPause() {
        super.onPause()
        if (!privacyReady) return
        actionBarUi.dockLogoCenterOnScreen()?.let {
            AppFloatingBubble.updateAnchor(it.x, it.y)
        }
        AppLog.logI("MainActivity onPause 退到后台，暂停定时检测与媒体监听")
        inputFocusHandler.removeCallbacks(inputFocusRunnable)
        // 退到后台时恢复窗口可获焦，避免下次启动 / 其它流程拿不到输入焦点。
        if (lastNotFocusable) {
            lastNotFocusable = false
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
        windowUi.dismissWindowHeightAdjust()
        OrderAssistantEngine.stop()
        actionBarUi.stop()
        monitorManager.stop()
        backgroundController.release()
    }

    override fun onDestroy() {
        super.onDestroy()
        AppUpdatePrompt.onActivityDestroyed(this)
        EyeCareController.removeListener(eyeCareListener)
        if (VoiceQuickCommandUiBridge.handler === this) {
            VoiceQuickCommandUiBridge.handler = null
        }
        if (!privacyReady) return
        OrderAssistantEngine.stop()
        windowUi.release()
        monitorManager.release()
        actionBarUi.release()
        glassController.release()
        backgroundController.release()
        mainEventHelper.stop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_HOME) {
            AppLog.logI("MainActivity 屏蔽 Home 键")
            return true
        }
//        if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
//            if (OrderAssistantEngine.handleMediaKeyEvent(event.keyCode, event.action)) {
//                return true
//            }
//        }
        return super.dispatchKeyEvent(event)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        binding.dock.root.post {
            actionBarUi.applyHeight()
            topBarUi.applyConfig()
        }
        binding.windowBoard.refreshSizes()
        binding.mainRoot.post { glassController.refresh() }
    }

    // ------------------------------------------------------------ 定时任务回调

    override fun onClockChanged(time: String, date: String) {
        topBarUi.renderClock(time, date)
        refreshEyeCareOverlay()
    }

    /** 定时检查日出 / 日落边界，自动开关护眼遮罩。 */
    override fun onEyeCareTick() {
        refreshEyeCareOverlay()
    }

    /**
     * 按当前设置刷新主页面最上层的护眼遮罩。
     *
     * 透明度直接使用 View.alpha：0 表示不显示，1 表示纯黑。
     * 这里缓存上次的值，避免定时任务重复触发 View 重绘。
     */
    private fun refreshEyeCareOverlay() {
        if (!privacyReady || !::binding.isInitialized || !::preferences.isInitialized) return
        val alpha = EyeCareController.resolveAlpha(preferences)
        if (alpha == lastEyeCareAlpha) return
        lastEyeCareAlpha = alpha
        binding.eyeCareOverlay.apply {
            visibility = if (alpha > 0f) View.VISIBLE else View.GONE
            this.alpha = alpha
        }
    }

    override fun onConnectivityChanged(status: ConnectivityStatus) {
        topBarUi.renderConnectivity(status)
    }

    override fun onGpsChanged(status: GpsStatus) {
        topBarUi.renderGps(status)
    }

    override fun onPerformanceChanged(status: PerformanceStatus) {
        topBarUi.renderPerformance(status)
    }

    override fun onBatteryChanged(status: BatteryStatus) {
        topBarUi.renderBattery(status)
    }

    override fun onWeatherChanged(weather: WeatherInfo?) {
        topBarUi.renderWeather(weather)
    }

    override fun onTrafficLightChanged(state: TrafficLightUiState) {
        topBarUi.renderTrafficLight(state)
    }

    override fun onSpeedChanged(speedKmh: Float, distanceKm: Double) {
        topBarUi.renderSpeed(speedKmh, distanceKm)
    }

    override fun onLyricTick() {
        actionBarUi.onLyricTick()
    }

    override fun shouldTickLyrics(): Boolean = actionBarUi.isMediaPlaying()

    override fun onVideoBackgroundTick() {
        // 视频背景被应用窗口覆盖时已暂停，不需要再做全屏截图 / 模糊。
        if (backgroundController.isAnimating()) {
            glassController.refresh()
        }
    }

    /**
     * 应用窗口打开时桌面背景会被完全覆盖：暂停视频 / GIF 背景解码，
     * 关闭所有窗口后再恢复，显著降低持续渲染与磨砂底图刷新功耗。
     */
    private fun updateBackgroundPlayback() {
        val anyWindowOpen = windowUi.windowBindings.any {
            !it.appWindowHost.currentPackageName.isNullOrBlank()
        }
        backgroundController.setPlaybackPaused(anyWindowOpen)
        if (!anyWindowOpen) {
            binding.mainRoot.post { glassController.refresh() }
        }
    }

    // ------------------------------------------------------------ 装配

    private fun wireModules() {
        topBarUi.onLayoutChanged = {
            binding.mainRoot.post { glassController.refresh() }
        }

        windowUi.onRequestAllApps = { index -> appDrawerUi.showAllAppsPicker(index) }
        windowUi.onWindowStateChanged = {
            actionBarUi.updateCommonApps()
            updateBackgroundPlayback()
        }
        windowUi.quickLaunchAppsProvider = { actionBarUi.commonApps }

        actionBarUi.allAppsProvider = { appDrawerUi.apps }
        actionBarUi.openPackagesProvider = {
            windowUi.windowBindings
                .mapNotNull { it.appWindowHost.currentPackageName }
                .filter { it.isNotBlank() }
                .toSet()
        }
        actionBarUi.onCommonAppsChanged = { apps ->
            windowUi.updateQuickLaunchForEmptyWindows(apps)
        }
        actionBarUi.onRequestAppDrawer = { appDrawerUi.openForNextWindow() }
        actionBarUi.onLaunchApp = { app -> appDrawerUi.launchApp(app) }
        actionBarUi.onReturnHome = { openSystemHome() }
        actionBarUi.onOrderAssistantSettings = { orderAssistantQuickSettings.show() }
        actionBarUi.onVoiceAssistantSettings = { voiceAssistantQuickSettings.show() }

        appDrawerUi.onAppsChanged = { actionBarUi.updateCommonApps() }

        VoiceQuickCommandUiBridge.handler = this
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 返回键只用于关闭应用抽屉，不退出桌面。
                if (appDrawerUi.isOpen) {
                    appDrawerUi.close()
                } else {
                    AppLog.logI("MainActivity 屏蔽返回键")
                }
            }
        })
    }

    private fun openSystemHome() {
        val homeIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(homeIntent) }
            .onFailure { AppLog.logW("MainActivity 打开平板桌面失败：${it.message}") }
    }

    private fun onPermissionsChanged() {
        if (!permissionGuide.hasAllRequiredPermissions()) {
            AppLog.logI("MainActivity 权限未全部开启，继续拦截功能启动")
            return
        }
        AppLog.logI("MainActivity 必要权限已全部开启，启动功能模块")
        startFunctionalModules()
        monitorManager.refreshAll()
    }

    /** 权限门禁通过后才允许启动接单、语音、媒体和定时检测等常驻能力。 */
    private fun startFunctionalModules() {
        OrderAssistantEngine.start(this)
        if (preferences.voiceAssistantEnabled &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            VoiceAssistantService.start(this)
        }
        actionBarUi.start()
        monitorManager.start()
    }

    // ------------------------------------------------------------ 语音快捷指令桥

    override suspend fun openApp(query: String): String {
        val app = resolveVoiceApp(query) ?: return "没有找到${query}应用"
        return withContext(Dispatchers.Main.immediate) {
            if (windowUi.launchApp(app)) {
                "正在打开${app.label}"
            } else {
                "${app.label}已经在窗口中打开"
            }
        }
    }

    override suspend fun closeApp(query: String): String {
        val app = resolveVoiceApp(query) ?: return "没有找到${query}应用"
        return withContext(Dispatchers.Main.immediate) {
            if (windowUi.closeAppByPackage(app.packageName)) {
                "已关闭${app.label}"
            } else {
                "${app.label}当前没有打开"
            }
        }
    }

    override suspend fun exitApp(): String = withContext(Dispatchers.Main.immediate) {
        AppLog.logI("语音快捷指令退出车小伴")
        AppExit.exit(this@MainActivity)
        "正在退出车小伴"
    }

    private suspend fun resolveVoiceApp(query: String): AppInfo? = withContext(Dispatchers.IO) {
        val cached = appDrawerUi.apps
        val apps = if (cached.isNotEmpty()) {
            cached
        } else {
            AppRepository.get(this@MainActivity).loadCachedApps()
        }
        apps.firstOrNull {
            it.label.equals(query, ignoreCase = true) ||
                    it.packageName.equals(query, ignoreCase = true)
        } ?: apps.firstOrNull {
            it.label.contains(query, ignoreCase = true) ||
                    it.packageName.contains(query, ignoreCase = true)
        } ?: apps.firstOrNull {
            query.contains(it.label, ignoreCase = true)
        }
    }

    private companion object {
        const val HOME_BLOCK_DELAY_MS = 150L
        const val LAUNCH_DISPLAY_ID_KEY = "android.activity.launchDisplayId"

        /** 窗口键盘可见性轮询间隔 */
        const val INPUT_FOCUS_POLL_MS = 300L
    }
}

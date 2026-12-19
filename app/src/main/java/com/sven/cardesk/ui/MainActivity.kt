package com.sven.cardesk.ui

import android.Manifest
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
import com.sven.cardesk.R
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.core.background.DesktopBackgroundController
import com.sven.cardesk.core.eyecare.EyeCareController
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.AppExit
import com.sven.cardesk.core.system.ScreenRotationSupport
import com.sven.cardesk.core.trafficlight.TrafficLightUiState
import com.sven.cardesk.core.weather.WeatherInfo
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.AppRepository
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ActivityMainBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.media.MediaKeyRouter
import com.sven.cardesk.member.MemberAccess
import com.sven.cardesk.member.MemberRepository
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.ui.helper.AppFloatingBubble
import com.sven.cardesk.ui.helper.MainEventHelper
import com.sven.cardesk.ui.main.ActionBarUiManager
import com.sven.cardesk.ui.main.AppDrawerController
import com.sven.cardesk.ui.main.BatteryStatus
import com.sven.cardesk.ui.main.ConnectivityStatus
import com.sven.cardesk.ui.main.DesktopMonitorManager
import com.sven.cardesk.ui.main.GpsStatus
import com.sven.cardesk.ui.main.PerformanceStatus
import com.sven.cardesk.ui.main.GlassBackdropController
import com.sven.cardesk.ui.main.TopBarUiManager
import com.sven.cardesk.ui.main.WindowUiManager
import com.sven.cardesk.ui.permission.PermissionGuideController
import com.sven.cardesk.ui.settings.OrderAssistantQuickSettingsDialog
import com.sven.cardesk.ui.settings.VoiceAssistantQuickSettingsDialog
import com.sven.cardesk.ui.settings.AppearanceQuickSettingsDialog
import com.sven.cardesk.update.AppUpdatePrompt
import com.sven.cardesk.utils.ToastUtils
import com.sven.cardesk.voice.MusicCommandSupport
import com.sven.cardesk.voice.NavigationCommandSupport
import com.sven.cardesk.voice.VoiceAssistantService
import com.sven.cardesk.widget.WindowImeInputOverlay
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
    private lateinit var appearanceQuickSettings: AppearanceQuickSettingsDialog

    private val mainEventHelper by lazy { MainEventHelper() }

    /** 内部页面 / 系统设置跳转时允许 MainActivity 暂时离开前台。 */
    private var allowTemporaryLeave = false

    /** 上次护眼遮罩透明度，避免定时任务重复设置 View。 */
    private var lastEyeCareAlpha = -1f

    /** 本次启动是否已经做过蓝牙连接引导。 */
    private var bluetoothGuideChecked = false
    private var bluetoothGuideWasDisconnected = false

    private val eyeCareListener: () -> Unit = { refreshEyeCareOverlay() }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 全局准则：所有插件初始化都必须在隐私协议同意后进行。
        // MainActivity 被直接拉起（adb / 最近任务）时，先回到隐私确认页。
        if (!PrivacyGuard.ensureAgreed(this)) return
        privacyReady = true
        AppLog.logI("MainActivity onCreate")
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
        appearanceQuickSettings = AppearanceQuickSettingsDialog(this, preferences)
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
        actionBarUi.applyWidth()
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
        // 用户可能在系统设置里调整自动旋转，回到桌面时按系统当前方向重新布局。
        permissionGuide.onResume()
        ScreenRotationSupport.restoreAutoRotation(this)
        checkDeviceBindingOnResume()
        backgroundController.apply(preferences)
        updateBackgroundPlayback()
        refreshEyeCareOverlay()
        topBarUi.applyConfig()
        binding.mainRoot.post { glassController.refresh() }

        windowUi.onResume()
        orderAssistantQuickSettings.onResume()
        voiceAssistantQuickSettings.onResume()
        appearanceQuickSettings.onResume()
        val portrait = resources.configuration.orientation ==
                Configuration.ORIENTATION_PORTRAIT
        actionBarUi.applyOrientationLayout(portrait)
        actionBarUi.applyOrientationDockState(portrait)
        actionBarUi.applyWidth()
        appDrawerUi.loadAppsIfNeeded()
        actionBarUi.updateCommonApps()
        if (permissionGuide.hasAllRequiredPermissions()) {
            startFunctionalModules()
        } else {
            AppLog.logI("MainActivity 权限引导未完成，暂不启动功能模块")
        }
        // 桌面宿主窗口必须保持可获焦：之前直接设置 FLAG_NOT_FOCUSABLE 会让系统
        // 找不到 focused window，任何按键 / 输入事件到来都可能触发
        // “Input dispatching timed out (Application does not have a focused window)”
        // 的 ANR。改用 FLAG_ALT_FOCUSABLE_IM：窗口仍可获得焦点和按键，但不会成为
        // 输入法目标，避免抢走窗口虚拟屏里应用的键盘。应用抽屉搜索框获得焦点时
        // 由 AppDrawerController 临时清除该 flag。
        window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        if (!appDrawerUi.isOpen) {
            window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        }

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
        WindowImeInputOverlay.dismissNow()
        if (!privacyReady) return
        actionBarUi.dockLogoCenterOnScreen()?.let {
            AppFloatingBubble.updateAnchor(it.x, it.y)
        }
        AppLog.logI("MainActivity onPause 退到后台，暂停定时检测与媒体监听")
        // 退到后台时恢复窗口可获焦，避免下次启动 / 其它流程拿不到输入焦点。
        windowUi.dismissWindowHeightAdjust()
        OrderAssistantEngine.stop()
        actionBarUi.stop()
        monitorManager.stop()
        appearanceQuickSettings.onPause()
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
        MediaKeyRouter.stop()
        OrderAssistantEngine.stop()
        windowUi.release()
        monitorManager.release()
        actionBarUi.release()
        backgroundController.release()
        glassController.release()
        mainEventHelper.stop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_HOME) {
            AppLog.logI("MainActivity 屏蔽 Home 键")
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        actionBarUi.applyOrientationLayout(
            newConfig.orientation == Configuration.ORIENTATION_PORTRAIT
        )
        actionBarUi.applyOrientationDockState(
            newConfig.orientation == Configuration.ORIENTATION_PORTRAIT
        )
        binding.dock.root.post {
            actionBarUi.applyWidth()
            topBarUi.applyConfig()
        }
        binding.windowBoard.refreshSizes()
        appDrawerUi.applyGridColumns()
        binding.mainRoot.post { glassController.refresh() }
    }

    // ------------------------------------------------------------ 定时任务回调

    override fun onClockChanged(time: String, date: String) {
        actionBarUi.renderClock(time)
        topBarUi.renderDate(date)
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
        actionBarUi.renderBattery(status)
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
        actionBarUi.onOrderAssistantSettings = { orderAssistantQuickSettings.show() }
        actionBarUi.onVoiceAssistantSettings = { voiceAssistantQuickSettings.show() }
        actionBarUi.onAppearanceSettings = { appearanceQuickSettings.show() }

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
        // 语音助手为会员专属功能时，非会员不自动启动。
        if (preferences.voiceAssistantEnabled && !MemberAccess.canUseVoiceAssistant(this)) {
            preferences.voiceAssistantEnabled = false
            VoiceAssistantService.stop(this)
        }
        if (preferences.voiceAssistantEnabled &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            VoiceAssistantService.start(this)
        }
        // 方向盘上下一曲按键：双击下一曲唤醒语音、双击上一曲确认订单，单击正常切歌。
        // 放在会员校验 / 语音助手启动之后，确保首次同步给 UserService 的开关是最终状态。
        MediaKeyRouter.start(this)
        checkBluetoothForMediaKeys()
        actionBarUi.start()
        monitorManager.start()
    }

    /**
     * 每次启动 APP 检查一次车机蓝牙连接。
     *
     * 未连接时引导用户前往蓝牙设置；从设置返回后再次检查，连接成功时给一次提示。
     * 当前启动已经提示过就不再重复弹窗。
     */
    private fun checkBluetoothForMediaKeys() {
        val connected = MediaKeyRouter.isBluetoothConnected(this)
        if (connected) {
            AppLog.logI("MainActivity 蓝牙已连接，方向盘媒体键双击功能可用")
            if (bluetoothGuideWasDisconnected) {
                ToastUtils.show(
                    this,
                    getString(R.string.media_key_bluetooth_connected_toast)
                )
            }
            bluetoothGuideChecked = true
            bluetoothGuideWasDisconnected = false
            return
        }

        // 两个媒体键快捷功能都关闭时不做蓝牙引导。
        if (!preferences.voiceAssistantEnabled &&
            !OrderAssistantEngine.isAssistantEnabled()
        ) {
            return
        }

        if (!bluetoothGuideChecked) {
            bluetoothGuideChecked = true
            bluetoothGuideWasDisconnected = true
            AppLog.logI("MainActivity 蓝牙未连接，弹窗引导用户连接车机与平板")
            AppDialogManager.showConfirm(
                this,
                AppDialogConfig(
                    title = getString(R.string.media_key_bluetooth_guide_title),
                    message = getString(R.string.media_key_bluetooth_guide_message),
                    cancelText = getString(R.string.media_key_bluetooth_guide_cancel),
                    confirmText = getString(R.string.media_key_bluetooth_guide_confirm)
                ),
                onConfirm = { openBluetoothSettings() }
            )
        }
    }

    private fun openBluetoothSettings() {
        AppLog.logI("MainActivity 引导用户前往蓝牙设置连接车机")
        runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            .onFailure {
                AppLog.logW("MainActivity 打开蓝牙设置失败：${it.message}")
                ToastUtils.show(this, getString(R.string.dock_toggle_failed))
            }
    }

    // ------------------------------------------------------------ 语音快捷指令桥

    override suspend fun openApp(query: String): String {
        val app = resolveVoiceApp(query) ?: return "没有找到${query}应用"
        return withContext(Dispatchers.Main.immediate) {
            if (!windowUi.requireLoginForWindow()) {
                "请先登录账号后再打开${app.label}"
            } else if (windowUi.launchApp(app)) {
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

    override suspend fun openNavigation(destination: String?): String {
        val dest = destination?.trim().orEmpty()
        val apps = loadVoiceApps()
        return withContext(Dispatchers.Main.immediate) {
            val openNavigationPackage = windowUi.windowBindings.firstNotNullOfOrNull { window ->
                window.appWindowHost.currentPackageName?.takeIf {
                    NavigationCommandSupport.isNavigationPackage(it)
                }
            }
            val app = NavigationCommandSupport.selectNavigationApp(
                apps,
                openNavigationPackage
            ) ?: installedNavigationAppInfo()
            ?: return@withContext "没有找到已安装的导航应用"
            if (!windowUi.requireLoginForWindow()) {
                return@withContext "请先登录账号后再打开导航"
            }
            if (dest.isBlank()) {
                val opened = windowUi.launchApp(app)
                if (opened) {
                    "正在打开${app.label}"
                } else {
                    "${app.label}已经在窗口中打开"
                }
            } else {
                val navigationIntent = NavigationCommandSupport.buildNavigationIntent(
                    this@MainActivity,
                    app.packageName,
                    dest
                )
                AppLog.logI(
                    "语音快捷指令导航到${dest} app=${app.label}(${app.packageName}) " +
                            "uri=${navigationIntent.data}"
                )
                val alreadyOpen = windowUi.isAppOpen(app.packageName)
                val launched = windowUi.launchApp(app, navigationIntent)
                when {
                    launched && alreadyOpen -> "正在导航到$dest"
                    launched -> "正在打开${app.label}并导航到$dest"
                    else -> "${app.label}已经在窗口中打开"
                }
            }
        }
    }

    override suspend fun openMusic(query: String?, artistOnly: Boolean): String {
        val target = query?.trim().orEmpty()
        val apps = loadVoiceApps()
        return withContext(Dispatchers.Main.immediate) {
            val openMusicPackage = windowUi.windowBindings.firstNotNullOfOrNull { window ->
                val pkg = window.appWindowHost.currentPackageName
                    ?: return@firstNotNullOfOrNull null
                val app = apps.firstOrNull { it.packageName == pkg }
                val isMusic = if (app != null) {
                    MusicCommandSupport.isMusicApp(app)
                } else {
                    MusicCommandSupport.isMusicPackage(pkg)
                }
                pkg.takeIf { isMusic }
            }
            val app = MusicCommandSupport.selectMusicApp(apps, openMusicPackage)
                ?: installedMusicAppInfo()
                ?: return@withContext "没有找到已安装的音乐应用"
            if (!windowUi.requireLoginForWindow()) {
                return@withContext "请先登录账号后再打开音乐"
            }
            if (target.isBlank()) {
                val opened = windowUi.launchApp(app)
                if (opened) {
                    "正在打开${app.label}"
                } else {
                    "${app.label}已经在窗口中打开"
                }
            } else {
                val plan = withContext(Dispatchers.IO) {
                    MusicCommandSupport.buildMusicLaunchPlan(
                        this@MainActivity,
                        app.packageName,
                        target,
                        artistOnly
                    )
                }
                AppLog.logI(
                    "语音快捷指令播放音乐 query=$target artistOnly=$artistOnly " +
                            "app=${app.label}(${app.packageName}) canPlay=${plan.canPlayQuery} " +
                            "intent=${plan.intent}"
                )
                val alreadyOpen = windowUi.isAppOpen(app.packageName)
                val launched = windowUi.launchApp(app, plan.intent)
                when {
                    !launched -> "${app.label}已经在窗口中打开"
                    plan.canPlayQuery && alreadyOpen -> "正在播放$target"
                    plan.canPlayQuery -> "正在打开${app.label}并播放$target"
                    alreadyOpen -> "已打开${app.label}，请在应用内搜索$target"
                    else -> "正在打开${app.label}，请在应用内搜索$target"
                }
            }
        }
    }

    /**
     * 应用缓存里没有音乐应用时，直接从 PackageManager 兜底构造已知音乐应用的 AppInfo。
     */
    private fun installedMusicAppInfo(): AppInfo? {
        val known = listOf(
            "com.netease.cloudmusic",
            "com.tencent.qqmusic",
            "com.kugou.android",
            "cn.kuwo.player",
            "com.luna.music",
            "cmccwm.mobilemusic",
            "com.google.android.apps.youtube.music",
            "com.spotify.music",
            "com.ximalaya.ting.android"
        )
        for (packageName in known) {
            val info = runCatching {
                packageManager.getApplicationInfo(packageName, 0)
            }.getOrNull() ?: continue
            if (runCatching { packageManager.getLaunchIntentForPackage(packageName) }
                    .getOrNull() == null
            ) {
                continue
            }
            val label = runCatching {
                packageManager.getApplicationLabel(info).toString()
            }.getOrDefault(packageName)
            val icon = runCatching {
                com.sven.cardesk.utils.IconUtils.roundedForDisplay(
                    this,
                    packageManager.getApplicationIcon(info)
                )
            }.getOrNull() ?: android.graphics.drawable.ColorDrawable(0)
            return AppInfo(packageName = packageName, label = label, icon = icon)
        }
        val launcherIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val candidates = runCatching {
            packageManager.queryIntentActivities(launcherIntent, 0)
        }.getOrDefault(emptyList()).mapNotNull { resolved ->
            val info = resolved.activityInfo ?: return@mapNotNull null
            val label = runCatching {
                resolved.loadLabel(packageManager).toString()
            }.getOrDefault(info.packageName)
            val icon = runCatching {
                com.sven.cardesk.utils.IconUtils.roundedForDisplay(
                    this,
                    resolved.loadIcon(packageManager)
                )
            }.getOrNull() ?: android.graphics.drawable.ColorDrawable(0)
            AppInfo(packageName = info.packageName, label = label, icon = icon)
        }
        return MusicCommandSupport.selectMusicApp(candidates)
    }

    /**
     * 应用缓存里没有导航应用时，直接从 PackageManager 兜底构造已知地图应用的 AppInfo。
     */
    private fun installedNavigationAppInfo(): AppInfo? {
        val known = listOf(
            "com.autonavi.minimap",
            "com.autonavi.amapauto",
            "com.baidu.BaiduMap",
            "com.baidu.BaiduMap.auto",
            "com.tencent.map",
            "com.tencent.map.auto",
            "com.google.android.apps.maps",
            "com.sogou.map.android"
        )
        for (packageName in known) {
            val info = runCatching {
                packageManager.getApplicationInfo(packageName, 0)
            }.getOrNull() ?: continue
            if (runCatching { packageManager.getLaunchIntentForPackage(packageName) }
                    .getOrNull() == null
            ) {
                continue
            }
            val label = runCatching {
                packageManager.getApplicationLabel(info).toString()
            }.getOrDefault(packageName)
            val icon = runCatching {
                com.sven.cardesk.utils.IconUtils.roundedForDisplay(
                    this,
                    packageManager.getApplicationIcon(info)
                )
            }.getOrNull() ?: android.graphics.drawable.ColorDrawable(0)
            return AppInfo(packageName = packageName, label = label, icon = icon)
        }
        // 未知包名的导航应用：按已安装启动器应用的名称 / 包名兜底筛选。
        val launcherIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val candidates = runCatching {
            packageManager.queryIntentActivities(launcherIntent, 0)
        }.getOrDefault(emptyList()).mapNotNull { resolved ->
            val info = resolved.activityInfo ?: return@mapNotNull null
            val label = runCatching {
                resolved.loadLabel(packageManager).toString()
            }.getOrDefault(info.packageName)
            val icon = runCatching {
                com.sven.cardesk.utils.IconUtils.roundedForDisplay(
                    this,
                    resolved.loadIcon(packageManager)
                )
            }.getOrNull() ?: android.graphics.drawable.ColorDrawable(0)
            AppInfo(packageName = info.packageName, label = label, icon = icon)
        }
        return NavigationCommandSupport.selectNavigationApp(candidates)
    }

    private suspend fun loadVoiceApps(): List<AppInfo> = withContext(Dispatchers.IO) {
        val cached = appDrawerUi.apps
        if (cached.isNotEmpty()) {
            cached
        } else {
            AppRepository.get(this@MainActivity).loadCachedApps()
        }
    }

    override suspend fun exitApp(): String = withContext(Dispatchers.Main.immediate) {
        AppLog.logI("语音快捷指令退出车小伴")
        AppExit.exit(this@MainActivity)
        "正在退出车小伴"
    }

    private suspend fun resolveVoiceApp(query: String): AppInfo? = withContext(Dispatchers.IO) {
        val apps = loadVoiceApps()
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

    /**
     * 回到桌面时校验一次设备绑定状态。
     *
     * 同一账号在新设备登录后，旧设备的 phoneId 会与服务端不一致，
     * getMemberInfo 返回 bindStatus=1，随后由 MemberRepository 退出登录。
     */
    private fun checkDeviceBindingOnResume() {
        if (!LoginStore.isLoggedIn(this)) return
        lifecycleScope.launch {
            MemberRepository.refresh(this@MainActivity)
        }
    }

    private companion object {
        const val HOME_BLOCK_DELAY_MS = 150L

        const val LAUNCH_DISPLAY_ID_KEY = "android.activity.launchDisplayId"

        /** 窗口键盘可见性轮询间隔 */
        const val INPUT_FOCUS_POLL_MS = 300L
    }
}

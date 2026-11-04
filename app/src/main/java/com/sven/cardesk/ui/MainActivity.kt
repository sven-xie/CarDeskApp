package com.sven.cardesk.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.location.GnssStatus
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telephony.ServiceState
import android.telephony.TelephonyManager
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.children
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.core.background.DesktopBackgroundController
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.location.LocationProvider
import com.sven.cardesk.core.location.MySpeedMonitor
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.PerformanceMonitor
import com.sven.cardesk.core.trafficlight.TrafficLightManager
import com.sven.cardesk.core.trafficlight.TrafficLightSignal
import com.sven.cardesk.core.trafficlight.TrafficLightUiState
import com.sven.cardesk.core.weather.WeatherInfo
import com.sven.cardesk.core.weather.WeatherRepository
import com.sven.cardesk.data.AppAdapter
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.AppRepository
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ActivityMainBinding
import com.sven.cardesk.databinding.DockModuleActionsBinding
import com.sven.cardesk.databinding.DockModuleControlsBinding
import com.sven.cardesk.databinding.DockModuleMediaBinding
import com.sven.cardesk.databinding.DockModuleTrafficBinding
import com.sven.cardesk.databinding.WindowAppBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.media.MediaNotificationAccess
import com.sven.cardesk.media.MediaSessionMonitor
import com.sven.cardesk.media.LyricsRepository
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.ui.helper.MainEventHelper
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.IconUtils
import com.sven.cardesk.utils.ToastUtils
import com.sven.cardesk.widget.AppPickerDialog
import com.sven.cardesk.widget.GlassView
import com.sven.cardesk.widget.QuickLaunchAdapter
import com.sven.cardesk.widget.WindowAction
import com.sven.cardesk.widget.WindowActionPopup
import com.sven.cardesk.data.BaseBean
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private var privacyReady = false
    private lateinit var binding: ActivityMainBinding
    private lateinit var preferences: DesktopPreferences
    private lateinit var backgroundController: DesktopBackgroundController
    private lateinit var appAdapter: AppAdapter
    private val appRepository by lazy { AppRepository.get(this) }

    private val windowBindings: List<WindowAppBinding>
        get() = binding.windowBoard.windowBindings
    private lateinit var dockBindings: DockBindings
    private lateinit var dockCommonApps: RecyclerView
    private lateinit var dockQuickLaunchAdapter: QuickLaunchAdapter
    private val dockDividerList by lazy { mutableListOf<View>() }
    private var dockScale = 1f
    private var dockTextPrimaryColor = Color.WHITE
    private var dockTextSecondaryColor = Color.WHITE
    private lateinit var mediaSessionMonitor: MediaSessionMonitor
    private var targetWindowIndex = 0
    private var allApps: List<AppInfo> = emptyList()
    private var appsLoadJob: Job? = null
    private var appsRefreshJob: Job? = null
    private var isDrawerOpen = false
    private var fullscreenWindowIndex: Int? = null
    private var weatherJob: Job? = null
    private var lastWeather: WeatherInfo? = null
    private var lastTrafficState = TrafficLightUiState()
    private var lastSpeedKmh = 0f
    private val speedListener = object : MySpeedMonitor.Listener {
        override fun onSpeedChanged(speedKmh: Float, distanceKm: Double) {
            renderCurrentSpeed(speedKmh)
        }
    }
    private var currentCoordinates = LocationProvider.defaultLocation()
    private var mediaState: MediaSessionMonitor.MediaState? = null
    private var lyricIndex = 0
    private var lyricSongKey: String? = null
    private var dockLyrics: List<String> = emptyList()
    private var lyricFetchJob: Job? = null
    private val lyricRunnable = object : Runnable {
        override fun run() {
            updateDockLyric()
            handler.postDelayed(this, LYRIC_SWITCH_MS)
        }
    }
    private var restoringWindows = false
    private val glassViews = mutableListOf<GlassView>()
    private var glassBackdrop: Bitmap? = null
    private val glassBitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val mainEventHelper by lazy { MainEventHelper() }

    private val glassRefreshRunnable = object : Runnable {
        override fun run() {
            refreshGlassBackdrop()
            if (preferences.backgroundType == DesktopPreferences.BackgroundType.VIDEO) {
                handler.postDelayed(this, GLASS_VIDEO_REFRESH_MS)
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("M月d日 EEEE", Locale.CHINA)
    private val performanceMonitor by lazy { PerformanceMonitor(this) }
    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val batteryManager by lazy { applicationContext.getSystemService(BatteryManager::class.java) }

    private val wifiManager: WifiManager? by lazy {
        applicationContext.getSystemService(WifiManager::class.java)
    }
    private val bluetoothManager: BluetoothManager? by lazy {
        applicationContext.getSystemService(BluetoothManager::class.java)
    }
    private val connectivityManager: ConnectivityManager? by lazy {
        applicationContext.getSystemService(ConnectivityManager::class.java)
    }
    private val locationManager: LocationManager? by lazy {
        applicationContext.getSystemService(LocationManager::class.java)
    }
    private val telephonyManager: TelephonyManager? by lazy {
        applicationContext.getSystemService(TelephonyManager::class.java)
    }
    private var gnssCallback: GnssStatus.Callback? = null
    private var topBarLeftLightBackground = false
    private var topBarRightLightBackground = false
    private var topBarPaletteApplied = false
    private var lastGpsLevel = 0
    private var lastGpsNormal = false

    private val statusRunnable = object : Runnable {
        override fun run() {
            updateClockAndDate()
            updateConnectivityStatus()
            updatePerformance()
            updateBatteryStatus()
            handler.postDelayed(this, 2_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 全局准则：所有插件初始化都必须在隐私协议同意后进行。
        // MainActivity 被直接拉起（adb / 最近任务）时，先回到隐私确认页。
        if (!PrivacyGuard.ensureAgreed(this)) return
        privacyReady = true
        AppLog.i("MainActivity onCreate")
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
        backgroundController = DesktopBackgroundController(
            this,
            binding.backgroundImage,
            binding.backgroundVideo,
            binding.backgroundScrim
        )
        glassViews.add(binding.dock.dockGlass)
        mediaSessionMonitor = MediaSessionMonitor(this) { state ->
            mediaState = state
            renderMediaState()
        }

        mainEventHelper.start(this)

        setupWindowBoard()
        registerOrderAssistantWindows()
        setupDockModules()
        setupDock()
        setupTopBar()
        setupAppDrawer()
        setupBackNavigation()
        loadAppsIfNeeded()
        applyBottomBarHeight()
        applyTopBarConfig()
        updateClockAndDate()
        renderMediaState()
        requestRuntimePermissions()
        binding.dock.root.post { applyDockScale() }
        AppLog.i("MainActivity 界面初始化完成，窗口数=${preferences.windowCount}")
    }

    override fun onResume() {
        super.onResume()
        if (!privacyReady) return
        AppLog.i("MainActivity onResume 恢复前台")
        backgroundController.apply(preferences)
        applyTopBarConfig()
        refreshGlassBackdrop()
        handler.removeCallbacks(glassRefreshRunnable)
        binding.mainRoot.post {
            refreshGlassBackdrop()
            if (preferences.backgroundType == DesktopPreferences.BackgroundType.VIDEO) {
                handler.postDelayed(glassRefreshRunnable, GLASS_VIDEO_REFRESH_MS)
            }
        }
        binding.windowBoard.postDelayed({ binding.windowBoard.enableWindowShadows() }, 250L)
        applyWindowBoardConfiguration()
        registerOrderAssistantWindows()
        OrderAssistantEngine.start(this)
        applyBottomBarHeight()
        mediaSessionMonitor.start()
        renderMediaState()
        updateClockAndDate()
        updateConnectivityStatus()
        updatePerformance()
        updateBatteryStatus()
        updateCommonApps()
        loadAppsIfNeeded()
        binding.windowBoard.post {
            windowBindings.forEach { it.appWindowHost.restoreInWindowIfNeeded() }
        }
        requestCurrentLocation()
        startWeatherUpdates()
        startTrafficLightUpdates()
        startGnssUpdates()
        MySpeedMonitor.start(this)
        MySpeedMonitor.addListener(speedListener)
        renderCurrentSpeed(MySpeedMonitor.currentSpeedKmh)
        handler.removeCallbacks(statusRunnable)
        handler.post(statusRunnable)
        handler.removeCallbacks(lyricRunnable)
        handler.postDelayed(lyricRunnable, LYRIC_SWITCH_MS)
        binding.dock.root.post { applyDockScale() }
        // Android 10 可能在 onCreate 之后才派发初始状态栏可见性事件，
        // 因此在窗口稳定后再重新应用一次沉浸模式。
        window.decorView.postDelayed({
            WindowInsetsControllerCompat(window, window.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }, 800L)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // singleTask 复用已有实例：只恢复前台，不重建窗口和虚拟屏。
        AppLog.i("MainActivity onNewIntent 复用已有页面")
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

    override fun onPause() {
        super.onPause()
        if (!privacyReady) return
        AppLog.i("MainActivity onPause 退到后台，暂停媒体与天气监听")
        OrderAssistantEngine.stop()
        mediaSessionMonitor.stop()
        stopGnssUpdates()
        weatherJob?.cancel()
        weatherJob = null
        TrafficLightManager.stop()
        MySpeedMonitor.removeListener(speedListener)
        handler.removeCallbacks(statusRunnable)
        handler.removeCallbacks(lyricRunnable)
        handler.removeCallbacks(glassRefreshRunnable)
        backgroundController.release()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!privacyReady) return
        OrderAssistantEngine.stop()
        windowBindings.forEach { OrderAssistantEngine.unregisterWindow(it.appWindowHost) }
        stopGnssUpdates()
        weatherJob?.cancel()
        TrafficLightManager.release()
        MySpeedMonitor.removeListener(speedListener)
        mediaSessionMonitor.stop()
        handler.removeCallbacksAndMessages(null)
        glassBackdrop = null
        backgroundController.release()
        mainEventHelper.stop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
            if (OrderAssistantEngine.handleMediaKeyEvent(event.keyCode, event.action)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        binding.dock.root.post {
            applyBottomBarHeight()
            applyTopBarConfig()
            applyDockScale()
        }
        binding.windowBoard.refreshSizes()
        binding.mainRoot.post { refreshGlassBackdrop() }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_RUNTIME_PERMISSIONS) {
            val granted = grantResults.count { it == PackageManager.PERMISSION_GRANTED }
            AppLog.i("MainActivity 权限请求完成：通过 $granted/${grantResults.size}")
            updateConnectivityStatus()
            requestCurrentLocation()
            startWeatherUpdates()
            startTrafficLightUpdates()
            startGnssUpdates()
            MySpeedMonitor.start(this)
        }
    }

    private fun setupWindowBoard() {
        val board = binding.windowBoard
        board.onAllAppsClick = { index -> showAllAppsPicker(index) }
        board.onQuickLaunchApp = { index, app -> launchAppToWindow(index, app) }
        board.onWindowClick = { index, window -> showWindowMenu(index, window) }
        board.onAppChanged = { index, window ->
            setWindowIcon(window, window.appWindowHost.currentPackageName)
            preferences.setWindowPackage(index, window.appWindowHost.currentPackageName)
            OrderAssistantEngine.onWindowAppChanged(window.appWindowHost)
        }
        board.onOrderChanged = { packages ->
            packages.forEachIndexed { index, packageName ->
                preferences.setWindowPackage(index, packageName)
            }
            updateCommonApps()
            updateWindowGlassViews()
            persistWindowState()
        }
        board.onRatiosChanged = { ratios, isFinal ->
            preferences.cardRatios = ratios
            preferences.windowRatiosCustomized = true
            if (isFinal) {
                updateQuickLaunchForEmptyWindows()
            }
        }
        board.onWindowsChanged = {
            updateWindowGlassViews()
            if (!restoringWindows) persistWindowState()
        }
        restoringWindows = true
        board.configure(
            preferences.windowCount,
            preferences.cardRatios,
            storedWindowPackages(),
            preferences.windowRatiosCustomized
        )
        restoreWindowApps()
        board.normalizeEmptyWindows()
        restoringWindows = false
        persistWindowState()
    }

    private fun registerOrderAssistantWindows() {
        windowBindings.forEach { binding ->
            OrderAssistantEngine.registerWindow(binding.appWindowHost)
        }
    }

    private fun storedWindowPackages(): List<String?> =
        (0 until preferences.windowCount).map { preferences.windowPackage(it) }

    private fun persistWindowState() {
        preferences.windowCount = binding.windowBoard.windowCount
        val packages = windowBindings.map { it.appWindowHost.currentPackageName }
        repeat(preferences.windowCount) { index ->
            preferences.setWindowPackage(index, packages.getOrNull(index))
        }
        preferences.cardRatios = binding.windowBoard.currentRatios
        updateCommonApps()
    }

    private fun applyWindowBoardConfiguration() {
        val board = binding.windowBoard
        val count = preferences.windowCount
        if (board.maxWindowCount != count) {
            restoringWindows = true
            board.configure(
                count,
                preferences.cardRatios,
                storedWindowPackages(),
                preferences.windowRatiosCustomized
            )
            restoreWindowApps()
            board.normalizeEmptyWindows()
            restoringWindows = false
            persistWindowState()
        } else {
            board.setRatios(preferences.cardRatios)
            if (targetWindowIndex >= board.windowCount) targetWindowIndex = 0
        }
        updateWindowGlassViews()
    }

    private fun restoreWindowApps() {
        windowBindings.forEachIndexed { index, window ->
            if (index == binding.windowBoard.windowCount - 1) {
                window.appWindowHost.clearApp()
                setWindowIcon(window, null)
                return@forEachIndexed
            }
            val packageName = window.appWindowHost.currentPackageName
                ?: binding.windowBoard.packageHintAt(index)
                ?: preferences.windowPackage(index)
            if (window.appWindowHost.currentPackageName != packageName) {
                if (packageName.isNullOrBlank()) {
                    window.appWindowHost.clearApp()
                    setWindowIcon(window, null)
                } else {
                    window.appWindowHost.launchApp(packageName)
                    setWindowIcon(window, packageName)
                }
            } else {
                setWindowIcon(window, packageName)
            }
        }
    }

    private fun updateWindowGlassViews() {
        glassViews.clear()
        glassViews.addAll(windowBindings.map { it.windowGlass })
        glassViews.add(binding.dock.dockGlass)
        refreshGlassBackdrop()
    }

    private fun setWindowIcon(window: WindowAppBinding, packageName: String?) {
        if (packageName.isNullOrBlank()) {
            window.resizeAppIcon.setImageResource(R.drawable.ic_apps)
            window.resizeAppIcon.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.text_secondary)
            )
            return
        }
        runCatching {
            val icon = IconUtils.roundedForDisplay(
                this,
                packageManager.getApplicationIcon(packageName)
            )
            window.resizeAppIcon.setImageDrawable(icon)
            window.resizeAppIcon.imageTintList = null
        }.onFailure {
            window.resizeAppIcon.setImageResource(R.drawable.ic_apps)
        }
    }

    private fun showWindowMenu(index: Int, window: WindowAppBinding) {
        val packageName = window.appWindowHost.currentPackageName
        if (packageName.isNullOrBlank()) return
        val icon = runCatching {
            val raw = packageManager.getApplicationIcon(packageName)
            IconUtils.roundedForDisplay(this, raw)
        }.getOrNull()
        val label = window.appWindowHost.currentLabel ?: runCatching {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(packageName, 0)
            ).toString()
        }.getOrNull()
        val actions = listOf(
            WindowAction(
                label = getString(R.string.window_fullscreen),
                iconRes = R.drawable.ic_fullscreen,
                iconColorRes = R.color.accent_cyan
            ) { openWindowOnDefaultDisplay(index) },
            WindowAction(
                label = getString(R.string.window_close),
                iconRes = R.drawable.ic_close,
                iconColorRes = R.color.accent_red
            ) { clearWindow(index) }
        )
        WindowActionPopup(
            context = this,
            anchor = window.windowDragHandle,
            windowWidthPx = (window.root.width * 0.6).toInt(),
            appIcon = icon,
            appLabel = label,
            actions = actions
        ).show()
    }

    private fun openWindowOnDefaultDisplay(index: Int) {
        val window = binding.windowBoard.windowAt(index) ?: return
        AnalyticsTracker.track("window_fullscreen_click", mapOf("index" to index))
        if (!window.appWindowHost.openOnDefaultDisplay()) {
            AppLog.w("MainActivity 窗口 ${index + 1} 投屏到主屏失败")
            toast(getString(R.string.window_start_failed))
        } else {
            AppLog.i("MainActivity 窗口 ${index + 1} 已投屏到主屏")
        }
    }

    private fun toggleFullscreen(index: Int) {
        beginWindowResizeTransition()
        val board = binding.windowBoard
        val target = if (board.currentFullscreenIndex == index) null else index
        fullscreenWindowIndex = target
        board.setFullscreen(target)
        finishWindowResizeTransition()
    }

    private fun beginWindowResizeTransition() {
        windowBindings.forEach { it.appWindowHost.setResizeDeferred(true) }
        setResizeOverlaysVisible(true)
    }

    private fun finishWindowResizeTransition() {
        binding.windowBoard.post {
            windowBindings.forEach { it.appWindowHost.setResizeDeferred(false) }
            setResizeOverlaysVisible(false)
        }
    }

    private fun clearWindow(index: Int) {
        AnalyticsTracker.track("window_close_click", mapOf("index" to index))
        if (fullscreenWindowIndex == index) {
            toggleFullscreen(index)
        }
        binding.windowBoard.closeWindow(index)
        updateCommonApps()
        persistWindowState()
    }

    private data class DockBindings(
        val actions: DockModuleActionsBinding,
        val controls: DockModuleControlsBinding,
        val media: DockModuleMediaBinding,
        val traffic: DockModuleTrafficBinding
    ) : BaseBean()

    private fun setupDockModules() {
        val bar = binding.dock.dockBar
        bar.removeAllViews()

        val actions = DockModuleActionsBinding.inflate(layoutInflater, bar, false)
        val controls = DockModuleControlsBinding.inflate(layoutInflater, bar, false)
        val media = DockModuleMediaBinding.inflate(layoutInflater, bar, false)
        val traffic = DockModuleTrafficBinding.inflate(layoutInflater, bar, false)
        dockQuickLaunchAdapter = QuickLaunchAdapter { app -> launchApp(app) }
        dockCommonApps = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(
                this@MainActivity,
                LinearLayoutManager.HORIZONTAL,
                false
            )
            adapter = dockQuickLaunchAdapter
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            isNestedScrollingEnabled = false
            clipToPadding = false
        }
        addDockModule(bar, actions.root, marginStart = 6, marginEnd = 10)
        addDockModule(bar, View(this).apply {
            setBackgroundColor(dockTextSecondaryColor)
        }.apply {
            dockDividerList.add(this)
        }, width = dp(2), height = dp(28), marginStart = 10, marginEnd = 10)
        addDockModule(bar, controls.root, marginStart = 12, marginEnd = 12)
        addDockModule(bar, dockCommonApps, marginStart = 5, marginEnd = 10)

        addDockModule(bar, View(this).apply {
            setBackgroundColor(dockTextSecondaryColor)
        }.apply {
            dockDividerList.add(this)
        }, width = dp(2), height = dp(28), marginStart = 10, marginEnd = 10)
        addDockModule(bar, media.root, width = 0, weight = 2F, marginStart = 10, marginEnd = 10)

        addDockModule(bar, View(this).apply {
            setBackgroundColor(dockTextSecondaryColor)
        }.apply {
            dockDividerList.add(this)
        }, width = dp(2), height = dp(28), marginStart = 10, marginEnd = 10)

        addDockModule(bar, traffic.root, marginStart = 10, marginEnd = 12)

        dockBindings = DockBindings(
            actions = actions,
            controls = controls,
            media = media,
            traffic = traffic
        )
    }

    private fun addDockModule(
        parent: LinearLayout,
        view: View,
        width: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        height: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        weight: Float = 0F,
        marginStart: Int = 0,
        marginEnd: Int = 0,
    ) {
        val params = LinearLayout.LayoutParams(
            width,
            height,
            weight
        )
        AppLog.i("setTag marginStart = ${marginStart};marginEnd=${marginEnd}")
        view.setTag(R.id.TAG_DOCKER_ACTION_MARGIN_START, marginStart)
        view.setTag(R.id.TAG_DOCKER_ACTION_MARGIN_END, marginEnd)
        parent.addView(view, params)
    }

    private fun setResizeOverlaysVisible(visible: Boolean) {
        windowBindings.forEach { window ->
            window.resizeOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        }
    }

    private fun setupTopBar() {
        binding.topBar.topWifi.setOnClickListener { openWifiSettings() }
        binding.topBar.topBluetooth.setOnClickListener { openBluetoothSettings() }
        binding.topBar.topGps.setOnClickListener { openLocationSettings() }
        binding.topBar.topCellular.setOnClickListener { openWirelessSettings() }
    }

    private fun applyTopBarConfig() {
        val visible = preferences.topBarVisible
        val heightDp = preferences.topBarHeightDp
        val root = binding.topBar.root
        root.layoutParams = (root.layoutParams ?: return).apply {
            height = dp(heightDp)
        }
        root.visibility = if (visible) View.VISIBLE else View.GONE
        binding.mainContent.setPadding(0, if (visible) 0 else dp(8), 0, 0)
        applyTopBarBackground()
        if (visible) {
            applyTopBarScale(heightDp)
        }
        applyTopBarStylePalette()
        binding.mainRoot.post { refreshGlassBackdrop() }
    }

    private fun applyTopBarBackground() {
        val color = preferences.topBarBackgroundColor
        val alpha = preferences.topBarBackgroundAlpha
        if (color == Color.TRANSPARENT || alpha <= 0) {
            binding.topBar.root.background = null
        } else {
            binding.topBar.root.setBackgroundColor(
                ColorUtils.setAlphaComponent(color, alpha)
            )
        }
    }

    private fun applyTopBarStylePalette(force: Boolean = false) {
        when (preferences.topBarColorStyle) {
            DesktopPreferences.TOP_BAR_STYLE_DARK ->
                applyTopBarPalette(true, true, force = force)

            DesktopPreferences.TOP_BAR_STYLE_LIGHT ->
                applyTopBarPalette(false, false, force = force)

            else -> {
                val isNight = (resources.configuration.uiMode and
                        Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                val themeLuminance = if (isNight) 0.05 else 0.95
                val color = preferences.topBarBackgroundColor
                val alpha = preferences.topBarBackgroundAlpha
                val luminance = if (color == Color.TRANSPARENT || alpha <= 0) {
                    themeLuminance
                } else {
                    val overlayAlpha = alpha / 255.0
                    ColorUtils.calculateLuminance(color) * overlayAlpha +
                            themeLuminance * (1.0 - overlayAlpha)
                }
                val lightBackground = luminance > 0.5
                applyTopBarPalette(lightBackground, lightBackground, force = force)
            }
        }
    }

    private fun applyTopBarScale(heightDp: Int) {
        val ratio = heightDp / 40.toFloat()
        val iconScale = ratio.coerceIn(0.75f, 1.6f)
        val textScale = ratio.coerceIn(0.9f, 1.6f)

        val horizontalPadding = dp((12f * iconScale).roundToInt())
        binding.topBar.topBarContent.setPadding(horizontalPadding, 0, horizontalPadding, 0)

        resizeTopBarView(binding.topBar.topCharging, 20f, 20f, iconScale)
        resizeTopBarView(binding.topBar.topWeatherIconBg, 22f, 22f, iconScale)
        resizeTopBarView(binding.topBar.topWeatherIcon, 12f, 12f, iconScale)
        resizeTopBarHeight(binding.topBar.topDistanceDivider, 12f, iconScale)
        resizeTopBarView(binding.topBar.topCruiseIcon, 18f, 18f, iconScale)
        resizeTopBarHeight(binding.topBar.topSpeedDivider, 12f, iconScale)
        resizeTopBarView(binding.topBar.topSpeedIcon, 20f, 20f, iconScale)

        resizeTopBarView(binding.topBar.cpuGauge, 48f, 26f, iconScale)
        resizeTopBarView(binding.topBar.memGauge, 48f, 26f, iconScale)
        resizeTopBarView(binding.topBar.tempGauge, 48f, 26f, iconScale)

        resizeTopBarView(binding.topBar.topWifi, 32f, 32f, iconScale)
        resizeTopBarView(binding.topBar.topBluetooth, 32f, 32f, iconScale)

        resizeTopBarView(binding.topBar.topGps, 36f, 32f, iconScale)
        resizeTopBarView(binding.topBar.topGpsBars, 20f, 20f, iconScale)
        resizeTopBarHeight(binding.topBar.topGpsLabel, 20f, iconScale)
        resizeTopBarView(binding.topBar.topCellular, 36f, 32f, iconScale)
        resizeTopBarView(binding.topBar.topCellBars, 20f, 20f, iconScale)
        resizeTopBarHeight(binding.topBar.topNetworkLabel, 20f, iconScale)
        resizeTopBarView(binding.topBar.topBattery, 40f, 18f, iconScale)
        setTopBarLabelTopMargin(binding.topBar.topGpsLabel, 4f, iconScale)
        setTopBarLabelTopMargin(binding.topBar.topNetworkLabel, 4f, iconScale)

        val iconPadding = dp((3.5f * iconScale).roundToInt())
        binding.topBar.topWifi.setPadding(iconPadding, iconPadding, iconPadding, iconPadding)
        binding.topBar.topBluetooth.setPadding(
            iconPadding,
            iconPadding,
            iconPadding,
            iconPadding
        )

        val signalPadding = dp((4f * iconScale).roundToInt())
        binding.topBar.topGps.setPadding(signalPadding, 0, signalPadding, 0)
        binding.topBar.topCellular.setPadding(signalPadding, 0, signalPadding, 0)

        setTextSize(binding.topBar.topClock, 18f, textScale)
        setTextSize(binding.topBar.topDate, 13f, textScale)
        setTextSize(binding.topBar.topWeatherTemp, 13f, textScale)
        setTextSize(binding.topBar.topWeatherDesc, 12f, textScale)
        setTextSize(binding.topBar.topCruiseDistance, 14f, textScale)
        setTextSize(binding.topBar.topSpeedValue, 16f, textScale)
        setTextSize(binding.topBar.topSpeedUnit, 11f, textScale)

        setTextSize(binding.topBar.topGpsLabel, 13f, iconScale)
        setTextSize(binding.topBar.topNetworkLabel, 13f, iconScale)
    }

    private fun resizeTopBarView(view: View, widthDp: Float, heightDp: Float, scale: Float) {
        val params = view.layoutParams ?: return
        params.width = dp((widthDp * scale).roundToInt())
        params.height = dp((heightDp * scale).roundToInt())
        view.layoutParams = params
    }

    private fun resizeTopBarHeight(view: View, heightDp: Float, scale: Float) {
        val params = view.layoutParams ?: return
        params.height = dp((heightDp * scale).roundToInt())
        view.layoutParams = params
    }

    private fun setTopBarLabelTopMargin(view: View, marginDp: Float, scale: Float) {
        val params = view.layoutParams as? FrameLayout.LayoutParams ?: return
        params.topMargin = dp((marginDp * scale).roundToInt())
        view.layoutParams = params
    }

    private fun applyTopBarPalette(
        lightLeftBackground: Boolean,
        lightRightBackground: Boolean,
        force: Boolean = false
    ) {
        if (!force && topBarPaletteApplied &&
            topBarLeftLightBackground == lightLeftBackground &&
            topBarRightLightBackground == lightRightBackground
        ) {
            return
        }
        topBarLeftLightBackground = lightLeftBackground
        topBarRightLightBackground = lightRightBackground
        topBarPaletteApplied = true

        val leftPrimary = topBarPrimaryColor()
        val leftSecondary = topBarInactiveColor()

        binding.topBar.topClock.setTextColor(leftPrimary)
        binding.topBar.topWeatherTemp.setTextColor(leftPrimary)
        binding.topBar.topDate.setTextColor(leftSecondary)
        binding.topBar.topWeatherDesc.setTextColor(leftSecondary)
        val batteryColor = ContextCompat.getColor(
            this,
            if (lightRightBackground) R.color.top_bar_black else R.color.top_bar_white
        )
        val batteryTextColor = ContextCompat.getColor(
            this,
            if (lightRightBackground) R.color.top_bar_white_seconde else R.color.top_bar_black_seconde
        )
        binding.topBar.topBattery.setColors(
            outline = batteryColor,
            progress = batteryColor,
            text = batteryTextColor
        )
        binding.topBar.topCharging.imageTintList = ColorStateList.valueOf(
            batteryColor
        )
        updateConnectivityStatus()
        updateGpsState(lastGpsLevel, lastGpsNormal)
        updateBatteryStatus()
        val gaugePrimary = topBarPrimaryColor()
        val gaugeSecondary = topBarInactiveColor()
        binding.topBar.cpuGauge.setTextColors(gaugePrimary, gaugeSecondary)
        binding.topBar.memGauge.setTextColors(gaugePrimary, gaugeSecondary)
        binding.topBar.tempGauge.setTextColors(gaugePrimary, gaugeSecondary)
        binding.topBar.topDistanceDivider.setBackgroundColor(gaugeSecondary)
        binding.topBar.topSpeedDivider.setBackgroundColor(gaugeSecondary)
        renderTrafficLight(lastTrafficState)
        renderCurrentSpeed(lastSpeedKmh)
    }

    private fun topBarPrimaryColor(): Int = ContextCompat.getColor(
        this,
        if (topBarRightLightBackground) {
            R.color.top_bar_black
        } else {
            R.color.top_bar_white
        }
    )

    private fun topBarInactiveColor(): Int = ContextCompat.getColor(
        this,
        if (topBarRightLightBackground) {
            R.color.top_bar_black_seconde
        } else {
            R.color.top_bar_white_seconde
        }
    )

    private fun setupDock() {
        dockBindings.actions.dockLogo.setOnClickListener {
            AnalyticsTracker.track("settings_click")
            AppLog.i("MainActivity 点击 Dock Logo 打开设置页")
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        dockBindings.controls.dockMenu.setOnClickListener { openAppDrawerForNextWindow() }
        dockBindings.media.dockPrevious.setOnClickListener {
            AppLog.i("MainActivity 媒体控制：上一首")
            mediaSessionMonitor.skipToPrevious()
        }
        dockBindings.media.dockNext.setOnClickListener {
            AppLog.i("MainActivity 媒体控制：下一首")
            mediaSessionMonitor.skipToNext()
        }
        dockBindings.media.dockPlayPause.setOnClickListener {
            if (!MediaNotificationAccess.isEnabled(this)) {
                AppLog.w("MainActivity 未开启通知使用权，提示授权后可控制媒体")
                showMediaAccessDialog()
                return@setOnClickListener
            }
            AppLog.i("MainActivity 媒体控制：播放/暂停")
            if (mediaState == null) {
                dispatchMediaPlayKey()
            } else {
                mediaSessionMonitor.togglePlayPause()
            }
        }
        renderMediaState()
    }

    private fun applyBottomBarHeight() {
        val targetHeight = dp(preferences.bottomBarHeightDp)
        val root = binding.dock.root
        val params = root.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                targetHeight
            )
        params.width = ViewGroup.LayoutParams.MATCH_PARENT
        params.height = targetHeight
        root.layoutParams = params
        root.requestLayout()
        binding.dock.root.post { applyDockScale() }
    }

    private fun applyDockScale() {
        val dock = binding.dock
        val heightPx = dp(preferences.bottomBarHeightDp)
        val scale = (heightPx / dpFloat(70f)).coerceIn(0.4f, 2.0f)
        dockScale = scale

        resizeView(dockBindings.actions.dockLogo, 52, 52, scale)
        resizeView(dockBindings.media.dockAlbumArt, 40, 40, scale)
        resizeView(dockBindings.media.dockPrevious, 40, 40, scale)
        resizeView(dockBindings.media.dockPlayPause, 42, 42, scale)
        resizeView(dockBindings.media.dockNext, 40, 40, scale)
        resizeView(dockBindings.controls.dockMenu, 44, 44, scale)
        resizeView(dockBindings.traffic.dockTrafficLeftBg, 40, 40, scale)
        resizeView(dockBindings.traffic.dockTrafficLeftIcon, 30, 30, scale)
        resizeView(dockBindings.traffic.dockTrafficStraightBg, 40, 40, scale)
        resizeView(dockBindings.traffic.dockTrafficStraightIcon, 30, 30, scale)
        resizeView(dockBindings.traffic.dockTrafficRightBg, 40, 40, scale)
        resizeView(dockBindings.traffic.dockTrafficRightIcon, 30, 30, scale)

        dockDividerList.forEach { divider ->
            (divider.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                params.height = dp((20f * scale).roundToInt())
                divider.layoutParams = params
            }
        }

        for (child in binding.dock.dockBar.children) {
            val params = child.layoutParams
            if (params is LinearLayout.LayoutParams) {
                child.getTag(R.id.TAG_DOCKER_ACTION_MARGIN_START) ?: return
                val marginStart = child.getTag(R.id.TAG_DOCKER_ACTION_MARGIN_START) as Int
                val marginEnd = child.getTag(R.id.TAG_DOCKER_ACTION_MARGIN_END) as Int
                params.marginStart = dp((marginStart * scale).roundToInt())
                params.marginEnd = dp((marginEnd * scale).roundToInt())
                AppLog.i("params.marginStart = ${params.marginStart};params.marginEnd=${params.marginEnd}")
                child.layoutParams = params
            }
        }



        setTextSize(dockBindings.media.dockMediaTitle, 13f, scale)
        setTextSize(dockBindings.media.dockMediaArtist, 10f, scale)
        setTextSize(dockBindings.traffic.dockTrafficLeftCountdown, 22f, scale)
        setTextSize(dockBindings.traffic.dockTrafficStraightCountdown, 22f, scale)
        setTextSize(dockBindings.traffic.dockTrafficRightCountdown, 22f, scale)
        resizeView(dockBindings.traffic.dockTrafficLeftCountdown, 24, 24, scale)
        resizeView(dockBindings.traffic.dockTrafficStraightCountdown, 24, 24, scale)
        resizeView(dockBindings.traffic.dockTrafficRightCountdown, 24, 24, scale)

        applyDockStyle()
        val horizontalPadding = dp(10f * scale)
        dock.dockBar.setPadding(horizontalPadding, 0, horizontalPadding, 0)
        dockCommonApps.post { renderDockCommonApps() }
    }

    private fun applyDockStyle() {
        val background = preferences.dockBackgroundColor
        val alpha = preferences.dockBackgroundAlpha
        binding.dock.dockScrim.setBackgroundColor(
            ColorUtils.setAlphaComponent(background, alpha)
        )

        val themeLuminance = if (isNightMode()) 0.05 else 0.95
        val overlayAlpha = alpha / 255.0
        val effectiveLuminance =
            ColorUtils.calculateLuminance(background) * overlayAlpha +
                    themeLuminance * (1.0 - overlayAlpha)
        val lightBackground = effectiveLuminance > 0.5
        dockTextPrimaryColor = if (lightBackground) Color.BLACK else Color.WHITE
        dockTextSecondaryColor = if (lightBackground) {
            ColorUtils.setAlphaComponent(Color.BLACK, SECONDARY_ALPHA)
        } else {
            ColorUtils.setAlphaComponent(Color.WHITE, SECONDARY_ALPHA)
        }

        val iconBackground = preferences.dockIconBackgroundColor
        val iconColor = preferences.dockIconColor

        dockBindings.media.dockMediaTitle.setTextColor(dockTextPrimaryColor)
        dockBindings.media.dockMediaArtist.setTextColor(dockTextSecondaryColor)
        dockBindings.media.dockPrevious.imageTintList =
            ColorStateList.valueOf(iconColor)
        dockBindings.media.dockNext.imageTintList =
            ColorStateList.valueOf(iconColor)

        dockBindings.media.dockPlayPause.backgroundTintList =
            ColorStateList.valueOf(iconBackground)
        dockBindings.media.dockPlayPause.imageTintList = ColorStateList.valueOf(iconColor)
        dockBindings.controls.dockMenu.backgroundTintList =
            ColorStateList.valueOf(iconBackground)
        dockBindings.controls.dockMenu.imageTintList = ColorStateList.valueOf(iconColor)
        renderTrafficLight(lastTrafficState)
    }

    private fun isNightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES

    private fun resizeView(
        view: View,
        widthDp: Int,
        heightDp: Int,
        scale: Float
    ) {
        val params = view.layoutParams ?: return
        params.width = dp(widthDp * scale)
        params.height = dp(heightDp * scale)
        view.layoutParams = params
        if (view is ImageView) {
            if (view == dockBindings.actions.dockLogo) {
                view.drawable?.let {
                    val iconSize = min(params.width, params.height) / 4F
                    val context = view.context
                    val drawable = IconUtils.rounded(
                        context,
                        it,
                        iconSize
                    )
                    view.setImageDrawable(drawable)
                    view.setPadding(0, 0, 0, 0)
                    view.scaleType = ImageView.ScaleType.FIT_XY
                }
                return
            }
            if (view == dockBindings.traffic.dockTrafficLeftIcon
                || view == dockBindings.traffic.dockTrafficStraightIcon
                || view == dockBindings.traffic.dockTrafficRightIcon
            ) {
                return
            }
            if (view == dockBindings.controls.dockMenu) {
                view.background?.let {
                    val iconSize = min(params.width, params.height) / 4F
                    val context = view.context
                    val drawable = IconUtils.rounded(
                        context,
                        it,
                        iconSize
                    )
                    view.background = drawable
                    view.setPadding(0, 0, 0, 0)
                    view.scaleType = ImageView.ScaleType.FIT_XY
                }
            }
            val iconSize = min(params.width, params.height) / 2
            val paddingX = (params.width - iconSize) / 2
            val paddingY = (params.height - iconSize) / 2
            view.setPadding(paddingX, paddingY, paddingX, paddingY)
            view.scaleType = ImageView.ScaleType.FIT_CENTER
        }
    }

    private fun resizeHeight(view: View, heightDp: Int, scale: Float) {
        val params = view.layoutParams ?: return
        params.height = dp(heightDp * scale)
        view.layoutParams = params
    }

    private fun setTextSize(view: TextView, baseSp: Float, scale: Float) {
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, baseSp * scale)
    }

    private fun adjustVolume(direction: Int) {
        val manager = audioManager ?: return
        manager.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (direction > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI
        )
    }

    private fun requestRuntimePermissions() {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (!LocationProvider.hasPermission(this)) {
            permissions += Manifest.permission.ACCESS_FINE_LOCATION
            permissions += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_PHONE_STATE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permissions += Manifest.permission.READ_PHONE_STATE
        }
        if (preferences.orderAssistantEnabled && preferences.orderAssistantVoiceInput &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permissions += Manifest.permission.RECORD_AUDIO
        }
        if (permissions.isNotEmpty()) {
            requestPermissions(
                permissions.toTypedArray(),
                REQUEST_RUNTIME_PERMISSIONS
            )
        }
    }

    private fun requestCurrentLocation() {
        LocationProvider.requestCurrent(this) { coordinates ->
            if (coordinates != null) {
                AppLog.i("MainActivity 已获取当前位置，开始刷新天气")
                currentCoordinates = coordinates
                lifecycleScope.launch { fetchWeatherOnce() }
            } else {
                AppLog.w("MainActivity 未能获取当前位置，使用默认位置")
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun toggleBluetooth() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            AppLog.w("MainActivity 缺少蓝牙权限，跳转系统设置")
            toast(getString(R.string.dock_bt_unavailable))
            openBluetoothSettings()
            return
        }
        val adapter = runCatching { bluetoothManager?.adapter }.getOrNull()
        if (adapter == null) {
            AppLog.w("MainActivity 蓝牙适配器不可用")
            toast(getString(R.string.dock_bt_unavailable))
            return
        }
        val enable = runCatching { !adapter.isEnabled }.getOrDefault(true)
        val changed = runCatching {
            if (enable) adapter.enable() else adapter.disable()
        }.getOrDefault(false)
        if (!changed) {
            AppLog.w("MainActivity 切换蓝牙状态失败")
            toast(getString(R.string.dock_toggle_failed))
            openBluetoothSettings()
        } else {
            AppLog.i("MainActivity 蓝牙状态切换成功：${if (enable) "开启" else "关闭"}")
            handler.postDelayed({ updateConnectivityStatus() }, 500L)
        }
    }

    @Suppress("DEPRECATION")
    private fun toggleWifi() {
        val wifi = wifiManager
        if (wifi == null) {
            AppLog.w("MainActivity Wi-Fi 服务不可用")
            toast(getString(R.string.dock_wifi_unavailable))
            return
        }
        val enable = runCatching { !wifi.isWifiEnabled }.getOrDefault(true)
        val changed = runCatching { wifi.setWifiEnabled(enable) }.getOrDefault(false)
        if (!changed) {
            AppLog.w("MainActivity 切换 Wi-Fi 状态失败")
            toast(getString(R.string.dock_toggle_failed))
            openWifiSettings()
        } else {
            AppLog.i("MainActivity Wi-Fi 状态切换成功：${if (enable) "开启" else "关闭"}")
            handler.postDelayed({ updateConnectivityStatus() }, 500L)
        }
    }

    private fun startTrafficLightUpdates() {
        TrafficLightManager.start(this) { state ->
            lastTrafficState = state
            renderTrafficLight(state)
        }
    }

    private fun renderTrafficLight(state: TrafficLightUiState) {
        val distance = String.format(Locale.US, "%.2f", state.distanceKm)
        binding.topBar.topCruiseDistance.text =
            getString(R.string.top_traffic_distance_value, distance)
        binding.topBar.topCruiseDistance.setTextColor(topBarPrimaryColor())
        binding.topBar.topCruiseIcon.imageTintList =
            ColorStateList.valueOf(topBarInactiveColor())
        binding.topBar.topCruiseIcon.contentDescription = getString(
            R.string.top_traffic_cruise
        ) + " " + getString(R.string.top_traffic_distance_value, distance)

        renderTrafficLightSignal(
            dockBindings.traffic.dockTrafficLeftBg,
            dockBindings.traffic.dockTrafficLeftIcon,
            dockBindings.traffic.dockTrafficLeftCountdown,
            state.left,
            R.string.top_traffic_left
        )
        renderTrafficLightSignal(
            dockBindings.traffic.dockTrafficStraightBg,
            dockBindings.traffic.dockTrafficStraightIcon,
            dockBindings.traffic.dockTrafficStraightCountdown,
            state.straight,
            R.string.top_traffic_straight
        )
        renderTrafficLightSignal(
            dockBindings.traffic.dockTrafficRightBg,
            dockBindings.traffic.dockTrafficRightIcon,
            dockBindings.traffic.dockTrafficRightCountdown,
            state.right,
            R.string.top_traffic_right
        )
    }

    private fun renderTrafficLightSignal(
        background: FrameLayout,
        arrow: ImageView,
        countdown: TextView,
        signal: TrafficLightSignal,
        labelRes: Int
    ) {
        val hasData = signal.state in 1..4
        val stateColorRes = when (signal.state) {
            1 -> R.color.accent_red
            2 -> R.color.order_status_green
            3, 4 -> R.color.accent_yellow
            else -> null
        }
        val backgroundColor = if (stateColorRes != null) {
            ContextCompat.getColor(this, stateColorRes)
        } else {
            ColorUtils.setAlphaComponent(
                ContextCompat.getColor(this, R.color.text_tertiary),
                0x66
            )
        }
        background.backgroundTintList = ColorStateList.valueOf(backgroundColor)
//        arrow.imageTintList = ColorStateList.valueOf(
//            ContextCompat.getColor(
//                this,
//                if (signal.state == 3 || signal.state == 4) R.color.black else R.color.white
//            )
//        )

        val seconds = signal.remainingSeconds
        countdown.text = if (hasData && seconds >= 0) {
            seconds.toString()
        } else {
            getString(R.string.top_traffic_no_data)
        }
        countdown.setTextColor(
            if (stateColorRes != null) {
                ContextCompat.getColor(this, stateColorRes)
            } else {
                dockTextSecondaryColor
            }
        )

        val stateName = getString(
            when (signal.state) {
                1 -> R.string.top_traffic_state_red
                2 -> R.string.top_traffic_state_green
                3 -> R.string.top_traffic_state_yellow
                4 -> R.string.top_traffic_state_flash_yellow
                else -> R.string.top_traffic_state_unknown
            }
        )
        background.contentDescription = if (hasData && seconds >= 0) {
            getString(
                R.string.top_traffic_signal_desc,
                getString(labelRes),
                stateName,
                seconds
            )
        } else {
            getString(R.string.top_traffic_signal_desc_no_data, getString(labelRes))
        }
    }

    private fun renderCurrentSpeed(speedKmh: Float) {
        lastSpeedKmh = speedKmh
        val speed = speedKmh.roundToInt().coerceAtLeast(0)
        binding.topBar.topSpeedValue.text = speed.toString()
        binding.topBar.topSpeedValue.setTextColor(topBarPrimaryColor())
        binding.topBar.topSpeedUnit.setTextColor(topBarInactiveColor())
        binding.topBar.topSpeedIcon.imageTintList =
            ColorStateList.valueOf(topBarInactiveColor())
        binding.topBar.topSpeedIcon.contentDescription = getString(
            R.string.top_speed_description,
            speed
        )

        val distanceKm = TrafficLightManager.getDistanceKm()
        val distance = String.format(Locale.US, "%.2f", distanceKm)
        binding.topBar.topCruiseDistance.text =
            getString(R.string.top_traffic_distance_value, distance)
        binding.topBar.topCruiseDistance.setTextColor(topBarPrimaryColor())
    }

    private fun startWeatherUpdates() {
        weatherJob?.cancel()
        AppLog.i("MainActivity 启动天气定时刷新")
        weatherJob = lifecycleScope.launch {
            while (isActive) {
                LocationProvider.getLastKnown(this@MainActivity)?.let {
                    currentCoordinates = it
                }
                fetchWeatherOnce()
                delay(if (lastWeather == null) 60_000L else WEATHER_REFRESH_MS)
            }
        }
    }

    private suspend fun fetchWeatherOnce() {
        val weather = WeatherRepository.fetchCurrent(
            this,
            currentCoordinates.latitude,
            currentCoordinates.longitude
        )
        if (weather != null) {
            lastWeather = weather
            AppLog.i("MainActivity 天气刷新成功：${weather.temperatureC}℃ ${weather.description}")
            updateWeatherUi(weather)
        } else if (lastWeather == null) {
            AppLog.w("MainActivity 天气刷新失败，界面显示暂不可用")
            binding.topBar.topWeatherTemp.text = getString(R.string.weather_unavailable)
            binding.topBar.topWeatherDesc.text = ""
        }
    }

    private fun updateWeatherUi(weather: WeatherInfo) {
        val isSunny = weather.iconRes == R.drawable.ic_sun
        binding.topBar.topWeatherTemp.text =
            getString(R.string.weather_temperature, weather.temperatureC)
        binding.topBar.topWeatherDesc.text = weather.description
        binding.topBar.topWeatherIcon.setImageResource(weather.iconRes)
        binding.topBar.topWeatherIcon.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (isSunny) R.color.black else R.color.white)
        )
        val background = when (weather.iconRes) {
            R.drawable.ic_sun -> R.color.accent_yellow
            R.drawable.ic_weather_thunder -> R.color.accent_purple
            R.drawable.ic_weather_rain -> R.color.accent_blue
            R.drawable.ic_weather_snow -> R.color.accent_cyan
            else -> R.color.accent_gray
        }
        binding.topBar.topWeatherIconBg.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, background)
        )
        binding.topBar.topWeatherIcon.contentDescription = getString(
            R.string.weather_description_city,
            getString(R.string.weather_temperature, weather.temperatureC),
            weather.description
        )
    }

    private fun openWifiSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        }.onFailure {
            toast(getString(R.string.dock_wifi_unavailable))
        }
    }

    private fun openBluetoothSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }.onFailure {
            toast(getString(R.string.dock_bt_unavailable))
        }
    }

    private fun openLocationSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }.onFailure {
            toast(getString(R.string.dock_toggle_failed))
        }
    }

    private fun openWirelessSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
        }.onFailure {
            toast(getString(R.string.dock_toggle_failed))
        }
    }

    private fun setupAppDrawer() {
        appAdapter = AppAdapter { app -> launchApp(app) }
        val spanCount = (resources.configuration.screenWidthDp / 130).coerceIn(4, 8)
        binding.appGrid.layoutManager = GridLayoutManager(this, spanCount)
        binding.appGrid.adapter = appAdapter

        binding.appDrawerClose.setOnClickListener { closeAppDrawer() }
        binding.appDrawer.setOnClickListener { closeAppDrawer() }
        binding.appSearch.doAfterTextChanged { filterApps(it?.toString().orEmpty()) }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isDrawerOpen) {
                    closeAppDrawer()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun showAllAppsPicker(index: Int) {
        val windowIndex = index.coerceIn(0, binding.windowBoard.windowCount - 1)
        AppLog.i("MainActivity 打开应用选择器，目标窗口=${windowIndex + 1}")
        lifecycleScope.launch {
            var apps = allApps
            if (apps.isEmpty()) {
                apps = appRepository.loadCachedApps()
                if (apps.isNotEmpty()) applyApps(apps)
            }
            val dialog = if (apps.isNotEmpty()) {
                AppPickerDialog(this@MainActivity, apps) { app ->
                    launchAppToWindow(windowIndex, app)
                }.also { it.show() }
            } else {
                null
            }

            // 打开完整应用列表时总是强制执行刷新并更新缓存，
            // 这样桌面运行期间新安装的应用无需重启即可被选中。
            val refreshed = appRepository.refreshApps()
            if (refreshed.isEmpty()) {
                AppLog.w("MainActivity 应用列表刷新结果为空")
                if (dialog == null) toast(getString(R.string.apps_empty))
                return@launch
            }
            applyApps(refreshed)
            if (dialog == null) {
                AppPickerDialog(this@MainActivity, refreshed) { app ->
                    launchAppToWindow(windowIndex, app)
                }.show()
            } else if (dialog.isShowing) {
                dialog.submitApps(refreshed)
            }
        }
    }

    private fun openAppDrawerForNextWindow() {
        var emptyWindow = (0 until binding.windowBoard.windowCount).firstOrNull {
            preferences.windowPackage(it).isNullOrBlank()
        }
        if (emptyWindow == null) {
            emptyWindow = growWindowForNewApp()
        }
        showAllAppsPicker(emptyWindow ?: targetWindowIndex)
    }

    private fun growWindowForNewApp(): Int? {
        val board = binding.windowBoard
        if (board.windowCount < board.maxWindowCount) {
            board.ensureEmptyWindow()
            persistWindowState()
            return board.windowCount - 1
        }
        board.reserveQuickWindowSlot()
        persistWindowState()
        return (0 until board.windowCount).firstOrNull {
            preferences.windowPackage(it).isNullOrBlank()
        }
    }

    private fun openAppDrawer() {
        if (isDrawerOpen) return
        AnalyticsTracker.track("app_drawer_open")
        AppLog.i("MainActivity 打开应用抽屉")
        isDrawerOpen = true
        binding.appDrawer.animate().cancel()
        binding.appDrawer.visibility = View.VISIBLE
        binding.appDrawer.alpha = 0f
        binding.appDrawer.animate().alpha(1f).setDuration(180L).start()
        binding.appSearch.setText("")
        refreshAppsInBackground()
        updateCommonApps()
    }

    private fun closeAppDrawer() {
        if (!isDrawerOpen) return
        isDrawerOpen = false
        hideKeyboard()
        binding.appDrawer.animate().cancel()
        binding.appDrawer.animate()
            .alpha(0f)
            .setDuration(150L)
            .withEndAction { binding.appDrawer.visibility = View.GONE }
            .start()
    }

    private fun loadAppsIfNeeded() {
        if (appsLoadJob?.isActive == true) return
        appsLoadJob = lifecycleScope.launch {
            val cached = allApps.ifEmpty { appRepository.loadCachedApps() }
            if (cached.isNotEmpty()) applyApps(cached)
            val refreshed = appRepository.refreshIfStale()
            AppLog.i("MainActivity 首屏应用加载完成：缓存 ${cached.size} 个，刷新后 ${refreshed.size} 个")
            applyApps(refreshed)
        }
    }

    /**
     * 用户打开完整应用列表时强制扫描并更新缓存，
     * 让桌面运行期间新安装的应用立即出现。
     */
    private fun refreshAppsInBackground() {
        if (appsRefreshJob?.isActive == true) return
        appsRefreshJob = lifecycleScope.launch {
            val cached = allApps.ifEmpty { appRepository.loadCachedApps() }
            if (cached.isNotEmpty()) applyApps(cached)
            val refreshed = appRepository.refreshApps()
            AppLog.i("MainActivity 应用抽屉刷新完成：${refreshed.size} 个应用")
            applyApps(refreshed)
        }
    }

    private fun applyApps(apps: List<AppInfo>) {
        if (apps.isEmpty() || sameApps(allApps, apps)) return
        allApps = apps
        filterApps(binding.appSearch.text?.toString().orEmpty())
        updateCommonApps()
    }

    private fun sameApps(oldApps: List<AppInfo>, newApps: List<AppInfo>): Boolean {
        if (oldApps.size != newApps.size) return false
        return oldApps.indices.all { index ->
            val old = oldApps[index]
            val new = newApps[index]
            old.packageName == new.packageName &&
                    old.label == new.label &&
                    old.isSystem == new.isSystem
        }
    }

    private fun filterApps(query: String) {
        val filtered = if (query.isBlank()) {
            allApps
        } else {
            allApps.filter { it.label.contains(query, ignoreCase = true) }
        }
        appAdapter.submitList(filtered)
        binding.appsEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun launchApp(app: AppInfo) {
        launchAppToWindow(targetWindowIndex.coerceIn(0, binding.windowBoard.windowCount - 1), app)
    }

    private fun launchAppToWindow(index: Int, app: AppInfo): Boolean {
        val board = binding.windowBoard
        val windowIndex = index.coerceIn(0, board.windowCount - 1)
        val existingWindow = windowBindings.indexOfFirst {
            it.appWindowHost.currentPackageName == app.packageName
        }
        if (existingWindow >= 0) {
            closeAppDrawer()
            AppLog.i("MainActivity 应用已在窗口 ${existingWindow + 1} 打开：${app.packageName}")
            toast(getString(R.string.apps_already_open, existingWindow + 1, app.label))
            return false
        }
        AnalyticsTracker.track(
            "app_launch",
            mapOf("package" to app.packageName, "window" to windowIndex)
        )
        if (windowIndex == board.windowCount - 1) {
            board.reserveQuickWindowSlot()
        }
        windowBindings[windowIndex].appWindowHost.launchApp(app.packageName, app.label)
        board.ensureEmptyWindow()
        preferences.setWindowPackage(windowIndex, app.packageName)
        preferences.pushRecentApp(app.packageName)
        setWindowIcon(windowBindings[windowIndex], app.packageName)
        updateCommonApps()
        persistWindowState()
        board.scrollToWindow(windowIndex)
        closeAppDrawer()
        AppLog.i("MainActivity 启动应用 ${app.packageName} 到窗口 ${windowIndex + 1}")
        toast(getString(R.string.apps_launched_window, windowIndex + 1, app.label))
        return true
    }

    private fun updateClockAndDate() {
        val now = Date()
        binding.topBar.topClock.text = clockFormat.format(now)
        binding.topBar.topDate.text = dateFormat.format(now)
    }

    private fun updatePerformance() {
        val snapshot = performanceMonitor.sample()
        val cpu = snapshot.cpuPercent
        binding.topBar.cpuGauge.setValue(cpu ?: 0, cpu?.let { "$it%" } ?: "--")
        val memory = snapshot.memoryPercent
        binding.topBar.memGauge.setValue(memory ?: 0, memory?.let { "$it%" } ?: "--")
        val temperature = snapshot.temperatureC?.roundToInt()?.coerceIn(0, 100)
        binding.topBar.tempGauge.setValue(
            temperature ?: 0,
            temperature?.let { "$it°C" } ?: "--°C"
        )
    }

    private fun updateBatteryStatus() {
        val batteryIntent = runCatching {
            registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        var level = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (level !in 0..100) {
            val rawLevel = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            level = if (rawLevel >= 0 && scale > 0) rawLevel * 100 / scale else 0
        }
        val safeLevel = level.coerceIn(0, 100)
        binding.topBar.topBattery.setLevel(safeLevel, 100)
        binding.topBar.topBattery.contentDescription =
            getString(R.string.top_battery_level, safeLevel)

        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging = batteryManager?.isCharging == true ||
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL ||
                plugged != 0
        binding.topBar.topCharging.visibility =
            if (charging) View.VISIBLE else View.GONE
    }

    private fun updateConnectivityStatus() {
        val wifi = wifiManager
        val wifiEnabled = runCatching { wifi?.isWifiEnabled == true }.getOrDefault(false)
        val wifiConnected = isWifiConnected(wifiEnabled)
        updateTopBarConnection(
            binding.topBar.topWifi,
            wifiConnected,
            wifi != null,
            R.string.dock_wifi_on,
            R.string.dock_wifi_off,
            R.string.dock_wifi_unavailable
        )

        val adapter = runCatching { bluetoothManager?.adapter }.getOrNull()
        val bluetoothEnabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
        val bluetoothConnected = isBluetoothConnected(adapter, bluetoothEnabled)
        updateTopBarConnection(
            binding.topBar.topBluetooth,
            bluetoothConnected,
            adapter != null,
            R.string.dock_bt_on,
            R.string.dock_bt_off,
            R.string.dock_bt_unavailable
        )

        updateCellularSignal()
    }

    private fun updateTopBarConnection(
        button: ImageView,
        connected: Boolean,
        available: Boolean,
        connectedRes: Int,
        disconnectedRes: Int,
        unavailableRes: Int
    ) {
        button.imageTintList = ColorStateList.valueOf(
            if (connected) {
                topBarPrimaryColor()
            } else {
                topBarInactiveColor()
            }
        )
        button.contentDescription = getString(
            when {
                !available -> unavailableRes
                connected -> connectedRes
                else -> disconnectedRes
            }
        )
    }

    private fun isWifiConnected(wifiEnabled: Boolean): Boolean {
        if (!wifiEnabled) return false
        val manager = connectivityManager ?: return true
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun isBluetoothConnected(adapter: BluetoothAdapter?, enabled: Boolean): Boolean {
        if (!enabled) return false
        val target = adapter ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        val profiles = intArrayOf(
            BluetoothProfile.HEADSET,
            BluetoothProfile.A2DP,
            BluetoothProfile.GATT,
            BluetoothProfile.GATT_SERVER
        )
        return runCatching {
            profiles.any { profile ->
                runCatching { target.getProfileConnectionState(profile) }.getOrNull() ==
                        BluetoothProfile.STATE_CONNECTED
            }
        }.getOrDefault(true)
    }

    private fun updateCellularSignal() {
        val manager = telephonyManager
        val permissionGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (manager == null || !permissionGranted) {
            setCellularSignal(0, false, false)
            return
        }
        val serviceState = runCatching { manager.serviceState }.getOrNull()
        val inService = serviceState?.state == ServiceState.STATE_IN_SERVICE
        val level = if (inService) {
            runCatching { manager.signalStrength?.level ?: 0 }.getOrDefault(0)
        } else {
            0
        }
        setCellularSignal(level, inService, true)
    }

    private fun setCellularSignal(level: Int, inService: Boolean, available: Boolean) {
        val safeLevel = level.coerceIn(0, 4)
        val active = available && inService && safeLevel > 0
        val primary = topBarPrimaryColor()
        val barLevel = if (safeLevel <= 0) 0 else {
            ((safeLevel * 5f) / 4f).roundToInt().coerceIn(1, 5)
        }
        binding.topBar.topCellBars.setLevel(barLevel, primary)
        binding.topBar.topNetworkLabel.setTextColor(
            if (active) primary else topBarInactiveColor()
        )
        binding.topBar.topCellular.contentDescription = if (active) {
            getString(R.string.top_cellular_signal, barLevel)
        } else {
            getString(R.string.top_cellular_unavailable)
        }
    }

    private fun startGnssUpdates() {
        if (gnssCallback != null) return
        val manager = locationManager
        if (manager == null || ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            updateGpsState(0, false)
            return
        }
        val callback = object : GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(status: GnssStatus) {
                updateGpsFromStatus(status)
            }

            override fun onStopped() {
                updateGpsState(0, false)
            }
        }
        val registered = runCatching {
            manager.registerGnssStatusCallback(callback, handler)
        }.onFailure {
            AppLog.w("MainActivity 注册 GPS 状态监听失败：${it.message}")
        }.isSuccess
        if (!registered) {
            updateGpsState(0, false)
            return
        }
        gnssCallback = callback
        updateGpsState(0, false)
    }

    private fun stopGnssUpdates() {
        val callback = gnssCallback ?: return
        gnssCallback = null
        runCatching { locationManager?.unregisterGnssStatusCallback(callback) }
    }

    private fun updateGpsFromStatus(status: GnssStatus) {
        var usedInFix = 0
        var cn0Sum = 0f
        for (index in 0 until status.satelliteCount) {
            if (status.usedInFix(index)) {
                usedInFix++
                cn0Sum += status.getCn0DbHz(index)
            }
        }
        val averageCn0 = if (usedInFix > 0) cn0Sum / usedInFix else 0f
        val level = when {
            usedInFix >= 8 && averageCn0 >= 30f -> 5
            usedInFix >= 6 && averageCn0 >= 26f -> 4
            usedInFix >= 5 && averageCn0 >= 22f -> 3
            usedInFix >= 4 && averageCn0 >= 18f -> 2
            usedInFix >= 2 -> 1
            else -> 0
        }
        val providerEnabled = runCatching {
            locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true
        }.getOrDefault(false)
        val normal = providerEnabled && usedInFix >= 4 && averageCn0 >= 18f
        updateGpsState(level, normal)
    }

    private fun updateGpsState(level: Int, normal: Boolean) {
        val safeLevel = level.coerceIn(0, 5)
        lastGpsLevel = safeLevel
        lastGpsNormal = normal
        val color = if (normal) {
            topBarPrimaryColor()
        } else {
            topBarInactiveColor()
        }
        binding.topBar.topGpsLabel.setTextColor(color)
        binding.topBar.topGpsBars.setLevel(safeLevel, color)
        binding.topBar.topGps.contentDescription = when {
            normal -> getString(R.string.top_gps_signal, safeLevel)
            safeLevel > 0 -> getString(R.string.top_gps_weak)
            else -> getString(R.string.top_gps_unavailable)
        }
    }

    private fun commonAppCandidates(): List<AppInfo> {
        val openPackages = windowBindings
            .mapNotNull { it.appWindowHost.currentPackageName }
            .filter { it.isNotBlank() }
            .toSet()
        val configured = preferences.commonApps().filterNot { it in openPackages }
        if (configured.isEmpty()) {
            return defaultCommonApps(openPackages)
        }
        val recent = preferences.recentApps()
            .filterNot { it in openPackages || it in configured }
        val packages = (configured + recent)
            .distinct()
            .take(DesktopPreferences.COMMON_APP_COUNT)
        return packages.mapNotNull { packageName ->
            allApps.firstOrNull { it.packageName == packageName }
        }
    }

    private fun defaultCommonApps(excludePackages: Set<String>): List<AppInfo> =
        allApps.asSequence()
            .filterNot { it.packageName in excludePackages }
            .sortedWith(
                compareBy<AppInfo> { it.isSystem }
                    .thenByDescending { it.popularity }
                    .thenBy { it.label }
            )
            .take(DesktopPreferences.COMMON_APP_COUNT)
            .toList()

    private fun dockQuickLaunchApps(): List<AppInfo?> {
        val configured = preferences.commonApps()
        val result = MutableList<AppInfo?>(DesktopPreferences.COMMON_APP_COUNT) { null }
        val usedPackages = mutableSetOf<String>()
        configured.forEachIndexed { index, packageName ->
            if (packageName.isNullOrBlank()) return@forEachIndexed
            val app = allApps.firstOrNull { it.packageName == packageName }
            if (app != null) {
                result[index] = app
                usedPackages += app.packageName
            }
        }
        val fallback = allApps.asSequence()
            .filterNot { it.isSystem || it.packageName in usedPackages }
            .sortedWith(
                compareByDescending<AppInfo> { it.popularity }
                    .thenBy { it.label }
            )
            .iterator()
        result.indices.forEach { index ->
            if (result[index] == null && fallback.hasNext()) {
                val app = fallback.next()
                result[index] = app
                usedPackages += app.packageName
            }
        }
        return result
    }

    private fun renderDockCommonApps() {
        if (!::dockCommonApps.isInitialized) return
        val scale = dockScale
        val iconSize = dp((44f * scale).roundToInt())
        val itemPadding = dp((3f * scale).roundToInt())
        val itemWidth = iconSize + itemPadding * 2
        val gap = dp((12f * scale).roundToInt())
        // 常用 APP 区域固定展示 5 个，宽度按图标、内边距和间距实时计算。
        dockCommonApps.minimumWidth =
            itemWidth * DesktopPreferences.COMMON_APP_COUNT +
                    gap * (DesktopPreferences.COMMON_APP_COUNT - 1)
        dockQuickLaunchAdapter.updateMetrics(
            iconSizePx = iconSize,
            itemWidthPx = itemWidth,
            itemPaddingPx = itemPadding,
            gapPx = gap
        )
        dockQuickLaunchAdapter.submit(dockQuickLaunchApps().filterNotNull())
    }

    private fun updateCommonApps() {
        val apps = commonAppCandidates()
        binding.commonAppsContainer.removeAllViews()
        binding.commonAppsSection.visibility = if (apps.isEmpty()) View.GONE else View.VISIBLE
        val gap = dp(8)
        apps.forEachIndexed { index, app ->
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_preview)
                isClickable = true
                isFocusable = true
                setPadding(dp(8), dp(6), dp(8), dp(6))
            }
            val icon = ImageView(this).apply {
                setImageDrawable(IconUtils.roundedForDisplay(context, app.icon))
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            }
            val label = TextView(this).apply {
                text = app.label
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dp(6) }
            }
            chip.addView(icon)
            chip.addView(label)
            chip.setOnClickListener { launchApp(app) }
            val params = LinearLayout.LayoutParams(0, dp(54), 1f)
            if (index < apps.lastIndex) params.marginEnd = gap
            binding.commonAppsContainer.addView(chip, params)
        }
        updateQuickLaunchForEmptyWindows(apps)
        if (::dockCommonApps.isInitialized) {
            dockCommonApps.post { renderDockCommonApps() }
        }
    }

    private fun refreshGlassBackdrop() {
        if (glassViews.isEmpty()) return
        val root = binding.mainRoot
        val width = root.width
        val height = root.height
        if (width <= 0 || height <= 0) return
        val bitmap = runCatching {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return
        val canvas = Canvas(bitmap)
        root.background?.let { background ->
            background.setBounds(0, 0, width, height)
            background.draw(canvas)
        }
        if (binding.backgroundImage.visibility == View.VISIBLE) {
            binding.backgroundImage.draw(canvas)
        }
        if (binding.backgroundVideo.visibility == View.VISIBLE) {
            binding.backgroundVideo.snapshot()?.let { frame ->
                drawCover(canvas, frame, width, height)
            }
        }
        binding.backgroundScrim.draw(canvas)
        glassViews.forEach { it.setBackdrop(bitmap) }
        binding.windowBoard.enableWindowShadows()
        val previous = glassBackdrop
        glassBackdrop = bitmap
        if (previous != null && previous !== bitmap) {
            handler.postDelayed({ previous.recycle() }, 1000L)
        }
    }

    private fun drawCover(canvas: Canvas, bitmap: Bitmap, width: Int, height: Int) {
        if (bitmap.width <= 0 || bitmap.height <= 0) return
        val scale = max(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
        val dx = (width - bitmap.width * scale) / 2f
        val dy = (height - bitmap.height * scale) / 2f
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        canvas.drawBitmap(bitmap, matrix, glassBitmapPaint)
    }

    private fun updateQuickLaunchForEmptyWindows(apps: List<AppInfo> = commonAppCandidates()) {
        windowBindings.forEachIndexed { index, window ->
            if (preferences.windowPackage(index).isNullOrBlank()) {
                window.appWindowHost.setQuickLaunchApps(apps)
            }
        }
    }

    private fun renderMediaState() {
        val state = mediaState
        val title = state?.title?.takeIf { it.isNotBlank() }
            ?: getString(R.string.media_none_title)
        val artist = state?.artist?.takeIf { it.isNotBlank() }
            ?: getString(R.string.media_none_artist)

        if (state == null) {
            lyricFetchJob?.cancel()
            lyricSongKey = null
            dockLyrics = emptyList()
            lyricIndex = 0
            dockBindings.media.dockMediaArtist.text = artist
        } else {
            val songKey = "${state.title}|${state.artist.orEmpty()}"
            if (songKey != lyricSongKey) {
                lyricSongKey = songKey
                dockLyrics = state.lyrics
                lyricIndex = 0
                dockBindings.media.dockMediaArtist.text = artist
                if (dockLyrics.isEmpty()) {
                    fetchLyrics(state, songKey)
                }
            } else if (dockLyrics.isEmpty() && state.lyrics.isNotEmpty()) {
                dockLyrics = state.lyrics
            }
        }

        dockBindings.media.dockMediaTitle.text = title
        dockBindings.media.dockAlbumArtImage.contentDescription = title

        val artwork = state?.artwork
        if (artwork != null) {
            dockBindings.media.dockAlbumArtImage.apply {
                setImageBitmap(artwork)
                imageTintList = null
                scaleType = ImageView.ScaleType.CENTER_CROP
                setPadding(0, 0, 0, 0)
            }
        } else {
            dockBindings.media.dockAlbumArtImage.apply {
                setImageResource(R.drawable.ic_music)
                imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this@MainActivity, R.color.white)
                )
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                val padding = (dp(10f) * dockScale).toInt()
                setPadding(padding, padding, padding, padding)
            }
        }

        val playing = state?.isPlaying == true
        dockBindings.media.dockPlayPause.setImageResource(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play
        )
        dockBindings.media.dockPlayPause.contentDescription = getString(
            if (playing) R.string.media_pause else R.string.media_play
        )
        val hasSession = state != null
        listOf(dockBindings.media.dockPrevious, dockBindings.media.dockNext).forEach { control ->
            control.isEnabled = hasSession
            control.alpha = if (hasSession) 1f else 0.4f
        }
        dockBindings.media.dockPlayPause.isEnabled = true
        dockBindings.media.dockPlayPause.alpha = 1f
    }

    private fun fetchLyrics(state: MediaSessionMonitor.MediaState, songKey: String) {
        val title = state.title.trim()
        if (title.isEmpty()) return
        lyricFetchJob?.cancel()
        lyricFetchJob = lifecycleScope.launch {
            val lines = LyricsRepository.fetch(title, state.artist)
            if (lyricSongKey != songKey) return@launch
            dockLyrics = lines
            lyricIndex = 0
            AppLog.i("MainActivity 歌词加载完成：${lines.size} 行")
        }
    }

    private fun updateDockLyric() {
        val state = mediaState
        val artist = state?.artist?.takeIf { it.isNotBlank() }
            ?: getString(R.string.media_none_artist)
        val lyrics = state?.lyrics.orEmpty().ifEmpty { dockLyrics }
        if (lyrics.isEmpty() || state?.isPlaying != true) {
            lyricIndex = 0
            dockBindings.media.dockMediaArtist.text = artist
            return
        }
        when {
            lyricIndex <= 0 -> {
                lyricIndex = 1
                dockBindings.media.dockMediaArtist.text = lyrics.first()
            }

            lyricIndex >= lyrics.size -> {
                lyricIndex = 0
                dockBindings.media.dockMediaArtist.text = artist
            }

            else -> {
                dockBindings.media.dockMediaArtist.text = lyrics[lyricIndex]
                lyricIndex++
            }
        }
    }

    private fun showMediaAccessDialog() {
        AppDialogManager.showConfirm(
            this,
            AppDialogConfig(
                title = getString(R.string.media_access_dialog_title),
                message = getString(R.string.media_access_dialog_message),
                cancelText = getString(R.string.media_access_dialog_later),
                confirmText = getString(R.string.media_access_dialog_open),
                dismissOnTouchOutside = false
            ),
            onConfirm = { MediaNotificationAccess.openSettings(this) }
        )
    }

    private fun dispatchMediaPlayKey() {
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)
        )
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)
        )
        // 部分播放器会在媒体按键之后才创建 MediaSession，
        // 因此短暂轮询刷新，确保即使会话监听延迟，界面也能及时更新。
        listOf(400L, 1000L, 2000L, 3500L).forEach { delayMs ->
            handler.postDelayed({ mediaSessionMonitor.refresh() }, delayMs)
        }
    }

    private fun showPowerDialog() {
        AppDialogManager.showConfirm(
            this,
            AppDialogConfig(
                title = getString(R.string.power_dialog_title),
                message = getString(R.string.power_dialog_message),
                confirmText = getString(R.string.power_dialog_ok)
            )
        )
    }

    private fun showComingSoon() {
        toast(getString(R.string.feature_coming_soon))
    }

    private fun hideKeyboard() {
        val inputMethodManager = getSystemService(InputMethodManager::class.java) ?: return
        inputMethodManager.hideSoftInputFromWindow(binding.appSearch.windowToken, 0)
    }

    private fun toast(message: String) {
        ToastUtils.show(this, message)
    }

    private fun dp(value: Int): Int = DisplayUtils.dip2px(value.toFloat())

    private fun dp(value: Float): Int = DisplayUtils.dip2px(value)

    private fun dpFloat(value: Float): Float = DisplayUtils.dip2pxF(value)

    private companion object {
        const val REQUEST_RUNTIME_PERMISSIONS = 1001
        const val WEATHER_REFRESH_MS = 10 * 60 * 1000L
        const val GLASS_VIDEO_REFRESH_MS = 1500L
        const val SECONDARY_ALPHA = 153
        const val LYRIC_SWITCH_MS = 4_000L
    }
}

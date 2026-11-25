package com.sven.cardesk.ui.main

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Point
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.children
import androidx.core.view.doOnLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ActivityMainBinding
import com.sven.cardesk.databinding.DockModuleActionsBinding
import com.sven.cardesk.databinding.DockModuleControlsBinding
import com.sven.cardesk.databinding.DockModuleMediaBinding
import com.sven.cardesk.databinding.DockModuleRightActionsBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.media.LyricLine
import com.sven.cardesk.media.LyricsRepository
import com.sven.cardesk.media.MediaNotificationAccess
import com.sven.cardesk.media.MediaSessionMonitor
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.IconUtils
import com.sven.cardesk.widget.QuickLaunchAdapter
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 底部操作栏 UI 管理类：负责 Dock 模块装配、缩放、配色、快捷启动以及媒体播放 / 歌词轮播。
 */
class ActionBarUiManager(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val preferences: DesktopPreferences,
    private val glass: GlassBackdropController
) {

    private data class DockBindings(
        val actions: DockModuleActionsBinding,
        val controls: DockModuleControlsBinding,
        val media: DockModuleMediaBinding,
        val rightActions: DockModuleRightActionsBinding,
    ) : BaseBean()

    var allAppsProvider: (() -> List<AppInfo>)? = null
    var openPackagesProvider: (() -> Set<String>)? = null
    var onCommonAppsChanged: ((List<AppInfo>) -> Unit)? = null
    var onRequestAppDrawer: (() -> Unit)? = null
    var onLaunchApp: ((AppInfo) -> Unit)? = null
    var onReturnHome: (() -> Unit)? = null
    var onOrderAssistantSettings: (() -> Unit)? = null
    var onVoiceAssistantSettings: (() -> Unit)? = null

    private lateinit var dockBindings: DockBindings
    private lateinit var dockCommonApps: RecyclerView
    private lateinit var quickLaunchAdapter: QuickLaunchAdapter
    private val dockDividerList = mutableListOf<View>()
    private var dockScale = 1f
    private var lastAppliedScale = -1f

    /** 高度换算出的缩放可能让底部栏超出屏幕宽度，这里保存按宽度收敛后的上限。 */
    private var widthFitScale = 1f
    private var quickLaunchHiddenForWidth = false
    private var dockTextPrimaryColor = Color.WHITE
    private var dockTextSecondaryColor = Color.WHITE
    private var lastDockApps: List<AppInfo>? = null
    var commonApps: List<AppInfo> = emptyList()
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mediaSessionMonitor = MediaSessionMonitor(activity) { state ->
        mediaState = state
        renderMediaState()
    }

    @Volatile
    private var mediaState: MediaSessionMonitor.MediaState? = null
    private var lyricLineIndex = -1
    private var lyricSongKey: String? = null
    private var dockLyrics: List<LyricLine> = emptyList()
    private var lyricFetchJob: Job? = null

    fun setup() {
        setupModules()
        setupListeners()
        setupMediaResponsiveLayout()
        glass.setDockGlass(binding.dock.dockGlass)
        renderMediaState()
    }

    fun start() {
        mediaSessionMonitor.start()
        renderMediaState()
    }

    fun stop() {
        mediaSessionMonitor.stop()
        lyricFetchJob?.cancel()
        lyricFetchJob = null
    }

    fun release() {
        stop()
        mediaState = null
        dockLyrics = emptyList()
        lyricSongKey = null
    }

    // ------------------------------------------------------------ 尺寸 / 样式

    fun applyHeight() {
        val targetHeight = dp(preferences.bottomBarHeightDp)
        val root = binding.dock.root
        val params = root.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                targetHeight
            )
        if (params.width != ViewGroup.LayoutParams.MATCH_PARENT ||
            params.height != targetHeight
        ) {
            params.width = ViewGroup.LayoutParams.MATCH_PARENT
            params.height = targetHeight
            root.layoutParams = params
            root.requestLayout()
        }
        // 高度或屏幕宽度变化时重新评估宽度适配上限。
        widthFitScale = 1f
        if (quickLaunchHiddenForWidth && ::dockCommonApps.isInitialized) {
            quickLaunchHiddenForWidth = false
            dockCommonApps.visibility = View.VISIBLE
        }
        root.post { applyScale() }
    }

    fun applyScale() {
        if (!::dockBindings.isInitialized) return
        val heightPx = dp(preferences.bottomBarHeightDp)
        val heightScale = (heightPx / dpFloat(70f)).coerceIn(MIN_DOCK_SCALE, MAX_DOCK_SCALE)
        val scale = minOf(heightScale, widthFitScale)
        dockScale = scale
        val scaleChanged = abs(scale - lastAppliedScale) > 0.001f
        lastAppliedScale = scale

        if (scaleChanged) {
            resizeView(dockBindings.actions.dockLogo, 52, 52, scale)
            resizeView(dockBindings.media.dockAlbumArt, 40, 40, scale)
            resizeView(dockBindings.media.dockPrevious, 40, 40, scale)
            resizeView(dockBindings.media.dockPlayPause, 42, 42, scale)
            resizeView(dockBindings.media.dockNext, 40, 40, scale)
            resizeView(dockBindings.controls.dockMenu, 48, 48, scale)
            resizeView(dockBindings.rightActions.dockOrderAssistant, 44, 44, scale)
            resizeView(dockBindings.rightActions.dockVoiceAssistant, 44, 44, scale)
            resizeView(dockBindings.rightActions.dockSettings, 44, 44, scale)

            marginView(dockBindings.rightActions.dockOrderAssistant, 0, 10, scale)
            marginView(dockBindings.rightActions.dockVoiceAssistant, 0, 10, scale)

            dockDividerList.forEach { divider ->
                (divider.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                    params.height = dp((20f * scale).roundToInt())
                    divider.layoutParams = params
                }
            }

            for (child in binding.dock.dockBar.children) {
                val params = child.layoutParams
                if (params is LinearLayout.LayoutParams) {
                    val marginStart = child.getTag(R.id.TAG_DOCKER_ACTION_MARGIN_START) as? Int
                        ?: continue
                    val marginEnd = child.getTag(R.id.TAG_DOCKER_ACTION_MARGIN_END) as? Int
                        ?: continue
                    params.marginStart = dp((marginStart * scale).roundToInt())
                    params.marginEnd = dp((marginEnd * scale).roundToInt())
                    child.layoutParams = params
                }
            }

            setTextSize(dockBindings.media.dockMediaTitle, 13f, scale)
            setTextSize(dockBindings.media.dockMediaArtist, 10f, scale)
            // 同步更新快捷启动区宽度，保证媒体模块位置不随异步数据加载跳动。
            applyQuickLaunchMetrics()
            val horizontalPadding = dp(10f * scale)
            binding.dock.dockBar.setPadding(horizontalPadding, 0, horizontalPadding, 0)
        }

        applyStyle()
        if (scaleChanged && ::dockCommonApps.isInitialized) {
            dockCommonApps.post { renderDockCommonApps(allAppsProvider?.invoke().orEmpty()) }
        }
        dockBindings.media.root.post {
            if (::dockBindings.isInitialized) {
                updateMediaContentVisibility(dockBindings.media.root.width)
            }
        }
        // 高度过高时内容可能超出屏幕宽度，导致右侧按钮被裁掉；
        // 布局完成后检查并按需缩小整体缩放，优先保证右侧按钮可见、可点击。
        binding.dock.dockBar.doOnLayout { ensureRightActionsVisible() }
    }

    private fun ensureRightActionsVisible() {
        if (!::dockBindings.isInitialized) return
        val bar = binding.dock.dockBar
        val rightActions = dockBindings.rightActions.root
        val barWidth = bar.width
        if (barWidth <= 0 || rightActions.width <= 0) return
        val contentLeft = bar.paddingLeft
        val contentRight = barWidth - bar.paddingRight
        val rightEdge = rightActions.right
        // 留 1dp 容差，避免亚像素测量误差触发不必要的缩放。
        if (rightEdge <= contentRight + dp(1)) return

        val used = (rightEdge - contentLeft).coerceAtLeast(1)
        val available = (contentRight - contentLeft).coerceAtLeast(1)
        val ratio = available.toFloat() / used.toFloat()
        // 留一点余量，避免测量误差导致刚好贴边被裁切。
        val target = (dockScale * ratio * 0.98f)
            .coerceAtLeast(MIN_DOCK_SCALE)
            .coerceAtMost(MAX_DOCK_SCALE)
        if (target < widthFitScale - 0.002f) {
            AppLog.logI(
                "ActionBarUiManager 底部栏宽度不足，缩放 %.2f → %.2f 保证右侧按钮可见"
                    .format(dockScale, target)
            )
            widthFitScale = target
            applyScale()
            return
        }

        // 已缩到下限仍放不下时，隐藏中间的快捷启动，确保右侧按钮完整显示。
        if (dockScale <= MIN_DOCK_SCALE + 0.001f &&
            !quickLaunchHiddenForWidth &&
            ::dockCommonApps.isInitialized
        ) {
            AppLog.logI("ActionBarUiManager 底部栏仍超宽，隐藏快捷启动以保证右侧按钮可见")
            quickLaunchHiddenForWidth = true
            dockCommonApps.visibility = View.GONE
            applyScale()
        }
    }

    /** Dock 最左侧 APP Logo 的屏幕中心坐标，作为后台悬浮球的默认位置。 */
    fun dockLogoCenterOnScreen(): Point? {
        if (!::dockBindings.isInitialized) return null
        val logo = dockBindings.actions.dockLogo
        if (logo.width <= 0 || logo.height <= 0 || !logo.isShown) return null
        val location = IntArray(2)
        logo.getLocationOnScreen(location)
        return Point(location[0] + logo.width / 2, location[1] + logo.height / 2)
    }

    private fun applyStyle() {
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
        dockBindings.rightActions.dockSettings.backgroundTintList =
            ColorStateList.valueOf(iconBackground)
        dockBindings.rightActions.dockSettings.imageTintList =
            ColorStateList.valueOf(iconColor)
        dockBindings.rightActions.dockOrderAssistant.backgroundTintList =
            ColorStateList.valueOf(iconBackground)
        dockBindings.rightActions.dockOrderAssistant.imageTintList =
            ColorStateList.valueOf(iconColor)
        dockBindings.rightActions.dockVoiceAssistant.backgroundTintList =
            ColorStateList.valueOf(iconBackground)
        dockBindings.rightActions.dockVoiceAssistant.imageTintList =
            ColorStateList.valueOf(iconColor)
    }

    // ------------------------------------------------------------ Dock 模块

    private fun setupModules() {
        val bar = binding.dock.dockBar
        bar.removeAllViews()

        val actions = DockModuleActionsBinding.inflate(activity.layoutInflater, bar, false)
        val controls = DockModuleControlsBinding.inflate(activity.layoutInflater, bar, false)
        val media = DockModuleMediaBinding.inflate(activity.layoutInflater, bar, false)
        val rightActions =
            DockModuleRightActionsBinding.inflate(activity.layoutInflater, bar, false)
        quickLaunchAdapter = QuickLaunchAdapter { app -> launchAppToTarget(app) }
        dockCommonApps = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(
                activity,
                LinearLayoutManager.HORIZONTAL,
                false
            )
            adapter = quickLaunchAdapter
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            isNestedScrollingEnabled = false
            clipToPadding = false
        }
        // 首帧就为快捷启动预留宽度，避免应用图标尚未加载时媒体模块向左滑动。
        applyQuickLaunchMetrics()
        addModule(bar, actions.root, marginStart = 6, marginEnd = 10)
        addModule(bar, divider(), width = dp(2), height = dp(28), marginStart = 10, marginEnd = 10)
        addModule(bar, controls.root, marginStart = 12, marginEnd = 12)
        addModule(bar, dockCommonApps, marginStart = 5, marginEnd = 10)
        addModule(bar, divider(), width = dp(2), height = dp(28), marginStart = 10, marginEnd = 10)
        addModule(bar, media.root, width = 0, weight = 2F, marginStart = 10, marginEnd = 5)
        addModule(bar, divider(), width = dp(2), height = dp(28), marginStart = 10, marginEnd = 10)
        addModule(bar, rightActions.root, marginStart = 10, marginEnd = 12)

        dockBindings = DockBindings(
            actions = actions,
            controls = controls,
            media = media,
            rightActions = rightActions,
        )
    }

    private fun divider(): View = View(activity).apply {
        setBackgroundColor(dockTextSecondaryColor)
        dockDividerList.add(this)
    }

    private fun addModule(
        parent: LinearLayout,
        view: View,
        width: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        height: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        weight: Float = 0F,
        marginStart: Int = 0,
        marginEnd: Int = 0
    ) {
        val params = LinearLayout.LayoutParams(width, height, weight)
        view.setTag(R.id.TAG_DOCKER_ACTION_MARGIN_START, marginStart)
        view.setTag(R.id.TAG_DOCKER_ACTION_MARGIN_END, marginEnd)
        parent.addView(view, params)
    }

    private fun setupListeners() {
        dockBindings.actions.dockLogo.setOnClickListener {
            AnalyticsTracker.track("dock_home_click")
            AppLog.logI("ActionBarUiManager 点击 Dock Logo 返回平板桌面")
            onReturnHome?.invoke()
        }
        dockBindings.controls.dockMenu.setOnClickListener {
            onRequestAppDrawer?.invoke()
        }
        dockBindings.rightActions.dockOrderAssistant.setOnClickListener {
            AnalyticsTracker.track("order_assistant_settings_click")
            AppLog.logI("ActionBarUiManager 点击接单助手设置按钮")
            onOrderAssistantSettings?.invoke()
        }
        dockBindings.rightActions.dockVoiceAssistant.setOnClickListener {
            AnalyticsTracker.track("voice_assistant_settings_click")
            AppLog.logI("ActionBarUiManager 点击语音助手设置按钮")
            onVoiceAssistantSettings?.invoke()
        }
        dockBindings.rightActions.dockSettings.setOnClickListener {
            AnalyticsTracker.track("settings_click")
            AppLog.logI("ActionBarUiManager 点击设置按钮打开设置页")
            activity.startActivity(
                android.content.Intent(
                    activity,
                    com.sven.cardesk.ui.SettingsActivity::class.java
                )
            )
        }
        dockBindings.media.dockPrevious.setOnClickListener {
            AppLog.logI("ActionBarUiManager 媒体控制：上一首")
            mediaSessionMonitor.skipToPrevious()
        }
        dockBindings.media.dockNext.setOnClickListener {
            AppLog.logI("ActionBarUiManager 媒体控制：下一首")
            mediaSessionMonitor.skipToNext()
        }
        dockBindings.media.dockPlayPause.setOnClickListener {
            if (!MediaNotificationAccess.isEnabled(activity)) {
                AppLog.logW("ActionBarUiManager 未开启通知使用权，提示授权后可控制媒体")
                showMediaAccessDialog()
                return@setOnClickListener
            }
            AppLog.logI("ActionBarUiManager 媒体控制：播放/暂停")
            if (mediaState == null) {
                dispatchMediaPlayKey()
            } else {
                mediaSessionMonitor.togglePlayPause()
            }
        }
    }

    private fun launchAppToTarget(app: AppInfo) {
        onLaunchApp?.invoke(app)
    }

    // ------------------------------------------------------------ 快捷启动 / 常用应用

    fun updateCommonApps() {
        val allApps = allAppsProvider?.invoke().orEmpty()
        val openPackages = openPackagesProvider?.invoke().orEmpty()
        val apps = commonAppCandidates(allApps, openPackages)
        val packages = apps.map { it.packageName }
        val appsChanged = packages != commonApps.map { it.packageName } ||
                binding.commonAppsContainer.childCount != apps.size
        commonApps = apps
        if (appsChanged) {
            renderCommonAppChips(apps)
            onCommonAppsChanged?.invoke(apps)
        }
        if (::dockCommonApps.isInitialized) {
            val allAppsChanged = allApps !== lastDockApps
            lastDockApps = allApps
            if (appsChanged || allAppsChanged) {
                dockCommonApps.post { renderDockCommonApps(allApps) }
            }
        }
    }

    private fun commonAppCandidates(
        allApps: List<AppInfo>,
        openPackages: Set<String>
    ): List<AppInfo> {
        val configured = preferences.commonApps().filterNot { it in openPackages }
        if (configured.isEmpty()) {
            return defaultCommonApps(allApps, openPackages)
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

    private fun defaultCommonApps(
        allApps: List<AppInfo>,
        excludePackages: Set<String>
    ): List<AppInfo> = allApps.asSequence()
        .filterNot { it.packageName in excludePackages }
        .sortedWith(
            compareBy<AppInfo> { it.isSystem }
                .thenByDescending { it.popularity }
                .thenBy { it.label }
        )
        .take(DesktopPreferences.COMMON_APP_COUNT)
        .toList()

    private fun dockQuickLaunchApps(allApps: List<AppInfo>): List<AppInfo?> {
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

        // 1. 优先用第三方应用补齐空槽位。
        fillDockSlots(
            result,
            usedPackages,
            allApps.asSequence()
                .filterNot { it.isSystem || it.packageName in usedPackages }
                .sortedWith(
                    compareByDescending<AppInfo> { it.popularity }
                        .thenBy { it.label }
                )
                .iterator()
        )

        // 2. 第三方应用数量不足时，用系统应用补齐：
        //    优先电话、短信、浏览器、图库、系统设置，再补其他系统应用。
        if (result.any { it == null }) {
            fillDockSlots(
                result,
                usedPackages,
                systemFallbackApps(allApps, usedPackages).iterator()
            )
        }
        return result
    }

    private fun fillDockSlots(
        result: MutableList<AppInfo?>,
        usedPackages: MutableSet<String>,
        candidates: Iterator<AppInfo>
    ) {
        result.indices.forEach { index ->
            if (result[index] == null && candidates.hasNext()) {
                val app = candidates.next()
                result[index] = app
                usedPackages += app.packageName
            }
        }
    }

    /**
     * 系统应用兜底顺序：电话、短信、浏览器、图库、系统设置，
     * 其余系统应用按热度 / 名称排序。
     */
    private fun systemFallbackApps(
        allApps: List<AppInfo>,
        usedPackages: Set<String>
    ): List<AppInfo> {
        val byPackage = allApps.associateBy { it.packageName }
        val preferred = systemAppRoles().mapNotNull { role ->
            val fromIntent = role.intents.asSequence()
                .mapNotNull { intent ->
                    runCatching {
                        activity.packageManager
                            .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                            ?.activityInfo?.packageName
                    }.getOrNull()
                }
                .firstOrNull { byPackage[it]?.isSystem == true }
            fromIntent ?: role.fallbackPackages
                .firstOrNull { byPackage[it]?.isSystem == true }
        }.distinct()
        val preferredSet = preferred.toSet()
        val preferredApps = preferred.mapNotNull { byPackage[it] }
            .filterNot { it.packageName in usedPackages }
        val others = allApps.asSequence()
            .filter {
                it.isSystem &&
                        it.packageName !in usedPackages &&
                        it.packageName !in preferredSet
            }
            .sortedWith(
                compareByDescending<AppInfo> { it.popularity }
                    .thenBy { it.label }
            )
            .toList()
        return preferredApps + others
    }

    private fun systemAppRoles(): List<SystemAppRole> = listOf(
        SystemAppRole(
            intents = listOf(Intent(Intent.ACTION_DIAL), Intent(Intent.ACTION_CALL)),
            fallbackPackages = listOf(
                "com.android.dialer",
                "com.google.android.dialer",
                "com.huawei.contacts",
                "com.android.contacts",
                "com.android.phone",
                "com.hihonor.contacts"
            )
        ),
        SystemAppRole(
            intents = listOf(
                Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")),
                Intent(Intent.ACTION_VIEW, Uri.parse("sms:"))
            ),
            fallbackPackages = listOf(
                "com.android.mms",
                "com.google.android.apps.messaging",
                "com.huawei.message",
                "com.android.messaging",
                "com.samsung.android.messaging"
            )
        ),
        SystemAppRole(
            intents = listOf(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://www.example.com")),
                Intent(Intent.ACTION_VIEW, Uri.parse("http://www.example.com"))
            ),
            fallbackPackages = listOf(
                "com.huawei.browser",
                "com.android.browser",
                "com.android.chrome",
                "com.google.android.browser"
            )
        ),
        SystemAppRole(
            intents = listOf(
                Intent(Intent.ACTION_VIEW).setType("image/*"),
                Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            ),
            fallbackPackages = listOf(
                "com.huawei.photos",
                "com.android.gallery3d",
                "com.google.android.apps.photos",
                "com.oneplus.gallery",
                "com.miui.gallery",
                "com.coloros.gallery3d"
            )
        ),
        SystemAppRole(
            intents = listOf(Intent(Settings.ACTION_SETTINGS)),
            fallbackPackages = listOf(
                "com.android.settings",
                "com.huawei.settings",
                "com.hihonor.settings"
            )
        )
    )

    private class SystemAppRole(
        val intents: List<Intent>,
        val fallbackPackages: List<String>
    )

    private fun renderDockCommonApps(allApps: List<AppInfo>) {
        if (!::dockCommonApps.isInitialized) return
        applyQuickLaunchMetrics()
        quickLaunchAdapter.submit(dockQuickLaunchApps(allApps).filterNotNull())
    }

    /**
     * 提前计算并应用快捷启动区的最小宽度。
     * 必须同步执行：首帧应用列表还没加载时也要占住位置，
     * 否则右侧媒体控制按钮会先出现在快捷启动左侧，加载完成后再跳回右侧。
     */
    private fun applyQuickLaunchMetrics() {
        if (!::dockCommonApps.isInitialized) return
        val scale = dockScale
        val iconSize = dp((44f * scale).roundToInt())
        val itemPadding = dp((3f * scale).roundToInt())
        val itemWidth = iconSize + itemPadding * 2
        val gap = dp((12f * scale).roundToInt())
        dockCommonApps.minimumWidth =
            itemWidth * DesktopPreferences.COMMON_APP_COUNT +
                    gap * (DesktopPreferences.COMMON_APP_COUNT - 1)
        quickLaunchAdapter.updateMetrics(
            iconSizePx = iconSize,
            itemWidthPx = itemWidth,
            itemPaddingPx = itemPadding,
            gapPx = gap
        )
    }

    private fun renderCommonAppChips(apps: List<AppInfo>) {
        binding.commonAppsContainer.removeAllViews()
        binding.commonAppsSection.visibility = if (apps.isEmpty()) View.GONE else View.VISIBLE
        val gap = dp(8)
        apps.forEachIndexed { index, app ->
            val chip = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ContextCompat.getDrawable(activity, R.drawable.bg_preview)
                isClickable = true
                isFocusable = true
                setPadding(dp(8), dp(6), dp(8), dp(6))
            }
            val icon = ImageView(activity).apply {
                setImageDrawable(IconUtils.roundedForDisplay(context, app.icon))
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            }
            val label = TextView(activity).apply {
                text = app.label
                setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply { marginStart = dp(6) }
            }
            chip.addView(icon)
            chip.addView(label)
            chip.setOnClickListener { launchAppToTarget(app) }
            val params = LinearLayout.LayoutParams(0, dp(54), 1f)
            if (index < apps.lastIndex) params.marginEnd = gap
            binding.commonAppsContainer.addView(chip, params)
        }
    }

    // ------------------------------------------------------------ 媒体 / 歌词

    /**
     * 监听媒体模块宽度变化，按可用空间动态隐藏标题 / 封面：
     * 1. 标题可用宽度不足 8 个字时隐藏标题；
     * 2. 连封面都放不下时隐藏封面；
     * 3. 播放 / 暂停、上一曲、下一曲按钮始终显示。
     */
    private fun setupMediaResponsiveLayout() {
        dockBindings.media.root.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            updateMediaContentVisibility(right - left)
        }
    }

    private fun updateMediaContentVisibility(totalWidth: Int) {
        if (!::dockBindings.isInitialized) return
        val width = if (totalWidth > 0) totalWidth else dockBindings.media.root.width
        if (width <= 0) return
        val media = dockBindings.media

        // 三个播放控制按钮始终保留（包含播放按钮左右外边距）。
        val controlsWidth = layoutWidth(media.dockPrevious, 40) +
                layoutWidth(media.dockPlayPause, 42) +
                layoutWidth(media.dockNext, 40) +
                horizontalMargins(media.dockPlayPause)
        val albumSize = layoutWidth(media.dockAlbumArt, 40)
        val textMargin = dp(8)
        val remaining = (width - controlsWidth).coerceAtLeast(0)

        val artworkFits = remaining >= albumSize + textMargin
        media.dockAlbumArt.visibility = if (artworkFits) View.VISIBLE else View.GONE

        val textWidth = (remaining - textMargin -
                if (artworkFits) albumSize else 0).coerceAtLeast(0)
        val titleFits = textWidth >= measureTextWidth(media.dockMediaTitle, MIN_TITLE_CHARS)
        media.dockMediaTitle.visibility = if (titleFits) View.VISIBLE else View.GONE
        val artistFits = textWidth >= measureTextWidth(media.dockMediaArtist, MIN_ARTIST_CHARS)
        media.dockMediaArtist.visibility = if (artistFits) View.VISIBLE else View.GONE
    }

    private fun layoutWidth(view: View, fallbackDp: Int): Int {
        val params = view.layoutParams
        if (params != null && params.width > 0) return params.width
        return view.width.takeIf { it > 0 } ?: dp((fallbackDp * dockScale).roundToInt())
    }

    private fun horizontalMargins(view: View): Int {
        val params = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return 0
        return params.marginStart + params.marginEnd
    }

    /** 按当前字号测量指定数量的汉字宽度，用于判断文字能否完整显示。 */
    private fun measureTextWidth(view: TextView, charCount: Int): Int {
        if (charCount <= 0) return 0
        return ceil(view.paint.measureText("测") * charCount).toInt()
    }

    private fun renderMediaState() {
        if (!::dockBindings.isInitialized) return
        val state = mediaState
        val title = state?.title?.takeIf { it.isNotBlank() }
            ?: activity.getString(R.string.media_none_title)
        val artist = state?.artist?.takeIf { it.isNotBlank() }
            ?: activity.getString(R.string.media_none_artist)

        if (state == null) {
            lyricFetchJob?.cancel()
            lyricSongKey = null
            dockLyrics = emptyList()
            lyricLineIndex = -1
            dockBindings.media.dockMediaArtist.text = artist
        } else {
            val songKey = "${state.title}|${state.artist.orEmpty()}"
            if (songKey != lyricSongKey) {
                lyricSongKey = songKey
                dockLyrics = state.lyrics
                lyricLineIndex = -1
                dockBindings.media.dockMediaArtist.text = artist
                if (dockLyrics.isEmpty() || dockLyrics.none { it.synced }) {
                    fetchLyrics(state, songKey)
                }
            } else if (dockLyrics.isEmpty() && state.lyrics.isNotEmpty()) {
                dockLyrics = state.lyrics
                lyricLineIndex = -1
            } else if (dockLyrics.none { it.synced } && state.lyrics.any { it.synced }) {
                dockLyrics = state.lyrics
                lyricLineIndex = -1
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
                    ContextCompat.getColor(activity, R.color.white)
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
        dockBindings.media.dockPlayPause.contentDescription = activity.getString(
            if (playing) R.string.media_pause else R.string.media_play
        )
        val hasSession = state != null
        listOf(dockBindings.media.dockPrevious, dockBindings.media.dockNext).forEach { control ->
            control.isEnabled = hasSession
            control.alpha = if (hasSession) 1f else 0.4f
        }
        dockBindings.media.dockPlayPause.isEnabled = true
        dockBindings.media.dockPlayPause.alpha = 1f

        updateLyricLine()
    }

    private fun fetchLyrics(state: MediaSessionMonitor.MediaState, songKey: String) {
        val title = state.title.trim()
        if (title.isEmpty()) return
        lyricFetchJob?.cancel()
        lyricFetchJob = activity.lifecycleScope.launch {
            val lines = LyricsRepository.fetch(title, state.artist)
            if (lyricSongKey != songKey) return@launch
            if (lines.isNotEmpty()) {
                dockLyrics = lines
                lyricLineIndex = -1
                AppLog.logI("ActionBarUiManager 歌词加载完成：${lines.size} 行")
                updateLyricLine()
            }
        }
    }

    fun onLyricTick() {
        updateLyricLine()
    }

    /** 是否有正在播放的媒体；用于避免暂停时仍每 250ms 刷新歌词。 */
    fun isMediaPlaying(): Boolean = mediaState?.isPlaying == true

    /**
     * 根据媒体会话的播放进度定位歌词行，暂停时停留在当前行，
     * 拖动进度或切歌后下一次回调会立即刷新到正确位置。
     */
    private fun updateLyricLine() {
        if (!::dockBindings.isInitialized) return
        val state = mediaState
        val artist = state?.artist?.takeIf { it.isNotBlank() }
            ?: activity.getString(R.string.media_none_artist)
        val stateLyrics = state?.lyrics.orEmpty()
        val lyrics = when {
            dockLyrics.any { it.synced } -> dockLyrics
            stateLyrics.any { it.synced } -> stateLyrics
            dockLyrics.isNotEmpty() -> dockLyrics
            else -> stateLyrics
        }
        if (state == null || lyrics.isEmpty()) {
            lyricLineIndex = -1
            dockBindings.media.dockMediaArtist.text = artist
            return
        }
        val positionMs = currentPositionMs(state)
        val index = findLyricIndex(lyrics, positionMs)
        if (index < 0) {
            lyricLineIndex = -1
            dockBindings.media.dockMediaArtist.text = artist
            return
        }
        if (index != lyricLineIndex) {
            lyricLineIndex = index
            dockBindings.media.dockMediaArtist.text = lyrics[index].text
        }
    }

    private fun currentPositionMs(state: MediaSessionMonitor.MediaState): Long {
        var positionMs = state.positionMs
        if (state.isPlaying) {
            val elapsed = SystemClock.elapsedRealtime() - state.positionSampledAtElapsedMs
            if (elapsed > 0L) {
                val speed = state.playbackSpeed.takeIf { it > 0f } ?: 1f
                positionMs += (elapsed * speed).toLong()
            }
        }
        if (state.durationMs > 0L) {
            positionMs = positionMs.coerceAtMost(state.durationMs)
        }
        return positionMs.coerceAtLeast(0L)
    }

    private fun findLyricIndex(lines: List<LyricLine>, positionMs: Long): Int {
        var low = 0
        var high = lines.lastIndex
        var result = -1
        while (low <= high) {
            val middle = (low + high) ushr 1
            if (lines[middle].timeMs <= positionMs) {
                result = middle
                low = middle + 1
            } else {
                high = middle - 1
            }
        }
        return result
    }

    private fun showMediaAccessDialog() {
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.media_access_dialog_title),
                message = activity.getString(R.string.media_access_dialog_message),
                cancelText = activity.getString(R.string.media_access_dialog_later),
                confirmText = activity.getString(R.string.media_access_dialog_open),
                dismissOnTouchOutside = false
            ),
            onConfirm = { MediaNotificationAccess.openSettings(activity) }
        )
    }

    private fun dispatchMediaPlayKey() {
        val audioManager =
            activity.getSystemService(android.media.AudioManager::class.java) ?: return
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)
        )
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)
        )
        listOf(400L, 1000L, 2000L, 3500L).forEach { delayMs ->
            mainHandler.postDelayed({ mediaSessionMonitor.refresh() }, delayMs)
        }
    }

    // ------------------------------------------------------------ 工具

    private fun isNightMode(): Boolean =
        (activity.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun resizeView(view: View, widthDp: Int, heightDp: Int, scale: Float) {
        val params = view.layoutParams ?: return
        params.width = dp(widthDp * scale)
        params.height = dp(heightDp * scale)
        view.layoutParams = params
        if (view is ImageView) {
            if (view == dockBindings.actions.dockLogo) {
                view.drawable?.let {
                    val iconSize = min(params.width, params.height) / 4F
                    val drawable = IconUtils.rounded(activity, it, iconSize)
                    view.setImageDrawable(drawable)
                    view.setPadding(0, 0, 0, 0)
                    view.scaleType = ImageView.ScaleType.FIT_XY
                }
                return
            }
            if (view == dockBindings.controls.dockMenu
                || view == dockBindings.rightActions.dockSettings
                || view == dockBindings.rightActions.dockOrderAssistant
                || view == dockBindings.rightActions.dockVoiceAssistant
            ) {
                view.background?.let {
                    val iconSize = min(params.width, params.height) / 4F
                    val drawable = IconUtils.rounded(activity, it, iconSize)
                    view.background = drawable
                    view.setPadding(0, 0, 0, 0)
                    view.scaleType = ImageView.ScaleType.FIT_XY
                }
            }
            val iconSize = min(params.width, params.height) / 2
            val paddingX = (params.width - iconSize) / 3
            val paddingY = (params.height - iconSize) / 3
            view.setPadding(paddingX, paddingY, paddingX, paddingY)
            view.scaleType = ImageView.ScaleType.FIT_CENTER
        }
    }

    private fun setTextSize(view: TextView, baseSp: Float, scale: Float) {
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, baseSp * scale)
    }

    private fun marginView(view: View, start: Int, end: Int, scale: Float) {
        val startMargin = dp((start * scale).roundToInt())
        val endMargin = dp((end * scale).roundToInt())
        val params = view.layoutParams
        when (params) {
            is LinearLayout.LayoutParams -> {
                if (startMargin > 0) {
                    params.marginStart = startMargin
                }
                if (endMargin > 0) {
                    params.marginEnd = endMargin
                }
            }

            is FrameLayout.LayoutParams -> {
                if (startMargin > 0) {
                    params.marginStart = startMargin
                }
                if (endMargin > 0) {
                    params.marginEnd = endMargin
                }
            }

            else -> {}
        }
        dockBindings.rightActions.dockOrderAssistant.layoutParams = params
    }

    private fun dp(value: Int): Int = DisplayUtils.dip2px(value.toFloat())
    private fun dp(value: Float): Int = DisplayUtils.dip2px(value)
    private fun dpFloat(value: Float): Float = DisplayUtils.dip2pxF(value)

    private companion object {
        const val SECONDARY_ALPHA = 153

        const val MIN_DOCK_SCALE = 0.4f
        const val MAX_DOCK_SCALE = 2.0f

        /** 媒体标题至少能显示 8 个字时才展示标题。 */
        const val MIN_TITLE_CHARS = 5

        /** 隐藏标题后，副标题（歌手 / 歌词）至少能显示 2 个字。 */
        const val MIN_ARTIST_CHARS = 5
    }
}

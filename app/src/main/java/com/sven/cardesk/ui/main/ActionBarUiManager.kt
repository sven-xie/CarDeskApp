package com.sven.cardesk.ui.main

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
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
import com.sven.cardesk.media.LyricLine
import com.sven.cardesk.media.LyricsRepository
import com.sven.cardesk.media.MediaSessionMonitor
import com.sven.cardesk.ui.settings.SettingsAppListHelper
import com.sven.cardesk.ui.settings.ShortcutAppsPicker
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.IconUtils
import com.sven.cardesk.widget.QuickLaunchAdapter
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 左侧操作栏 UI 管理类：负责竖向 Dock 模块装配、缩放、快捷启动以及媒体信息 / 歌词渲染。
 * 媒体信息展示在顶部状态栏内，由本类继续维护媒体会话与歌词。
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
        val rightActions: DockModuleRightActionsBinding,
    ) : BaseBean()

    var allAppsProvider: (() -> List<AppInfo>)? = null
    var openPackagesProvider: (() -> Set<String>)? = null
    var onCommonAppsChanged: ((List<AppInfo>) -> Unit)? = null
    var onRequestAppDrawer: (() -> Unit)? = null
    var onLaunchApp: ((AppInfo) -> Unit)? = null
    var onOrderAssistantSettings: (() -> Unit)? = null
    var onVoiceAssistantSettings: (() -> Unit)? = null
    var onAppearanceSettings: (() -> Unit)? = null

    private lateinit var dockBindings: DockBindings
    private lateinit var dockCommonApps: RecyclerView
    private lateinit var quickLaunchAdapter: QuickLaunchAdapter
    private var dockScale = 1f
    private var lastAppliedScale = -1f

    /** 宽度换算出的缩放可能让左侧栏超出屏幕高度，这里保存按高度收敛后的上限。 */
    private var heightFitScale = MAX_DOCK_SCALE
    private var quickLaunchHiddenForHeight = false
    private var dockTextPrimaryColor = Color.WHITE
    private var lastDockApps: List<AppInfo>? = null
    private var lastQuickLaunchPackages: List<String>? = null
    private var dockQuickLaunchCandidates: List<AppInfo> = emptyList()
    private var dockDivider: View? = null
    private var lastBattery = BatteryStatus()
    private var dockHidden = false
    /** 当前是否竖屏底部操作栏布局。 */
    private var portraitDock = false
    private var lastDockLayoutPortrait: Boolean? = null
    private var clockBatteryGroup: LinearLayout? = null
    /** 上一次应用过的方向；null 表示尚未按方向设置过操作栏默认状态。 */
    private var lastOrientationPortrait: Boolean? = null
    /** 横屏 / 竖屏各自记住操作栏是否隐藏，来回旋转时恢复该方向的状态。 */
    private val dockHiddenByOrientation = mutableMapOf(
        false to false,
        true to true
    )
    private val shortcutAppList by lazy { SettingsAppListHelper(activity) }
    private val shortcutAppsPicker by lazy {
        ShortcutAppsPicker(activity, preferences, shortcutAppList) {
            refreshQuickLaunchApps()
        }
    }
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    /** 顶部状态栏里的媒体模块（封面 + 标题 / 歌词）。 */
    private val mediaBinding: DockModuleMediaBinding
        get() = binding.topBar.topMedia
    var commonApps: List<AppInfo> = emptyList()
        private set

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
    private var mediaTitle: String = ""
    private var mediaLyric: String = ""

    fun setup() {
        setupModules()
        setupListeners()
        applyOrientationLayout(
            activity.resources.configuration.orientation ==
                    Configuration.ORIENTATION_PORTRAIT
        )
        glass.setDockGlass(binding.dock.dockGlass)
        renderClock(clockFormat.format(Date()))
        renderMediaState()
        shortcutAppList.load()
        applyOrientationDockState(
            activity.resources.configuration.orientation ==
                    Configuration.ORIENTATION_PORTRAIT
        )
    }

    /**
     * 竖屏把操作栏移到底部并改为横向排列；横屏恢复左侧竖栏。
     * 由 MainActivity 在 onCreate / onConfigurationChanged / onResume 调用。
     */
    fun applyOrientationLayout(portrait: Boolean) {
        portraitDock = portrait
        if (lastDockLayoutPortrait == portrait) return
        lastDockLayoutPortrait = portrait
        layoutMainContent(portrait)
        layoutDockModules(portrait)
        if (::quickLaunchAdapter.isInitialized) {
            quickLaunchAdapter.setVertical(!portrait)
        }
        if (::dockCommonApps.isInitialized) {
            dockCommonApps.layoutManager = LinearLayoutManager(
                activity,
                if (portrait) LinearLayoutManager.HORIZONTAL else LinearLayoutManager.VERTICAL,
                false
            )
        }
        applyQuickLaunchMetrics()
        applyWidth()
        binding.dock.root.post {
            val apps = allAppsProvider?.invoke().orEmpty()
            if (apps.isNotEmpty()) {
                renderDockCommonApps(apps)
            } else {
                updateCommonApps()
            }
        }
        AppLog.logI("ActionBarUiManager 操作栏方向布局 portrait=$portrait")
    }

    private fun layoutMainContent(portrait: Boolean) {
        val main = binding.mainContent
        val dock = binding.dock.root
        val content = binding.contentColumn
        main.removeAllViews()
        if (portrait) {
            main.orientation = LinearLayout.VERTICAL
            main.addView(
                content,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
            main.addView(
                dock,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(preferences.bottomBarWidthDp)
                )
            )
        } else {
            main.orientation = LinearLayout.HORIZONTAL
            main.addView(
                dock,
                LinearLayout.LayoutParams(
                    dp(preferences.bottomBarWidthDp),
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
            )
            main.addView(
                content,
                LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    1f
                )
            )
        }
        (binding.dockRestore.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
            params.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            params.bottomMargin = 0
            binding.dockRestore.layoutParams = params
        }
        binding.dockRestore.visibility = View.GONE
        binding.dockRestoreBottom.visibility = View.GONE
        updateRestoreButtons()
    }

    /** 竖屏使用贴底的 dockRestoreBottom，横屏使用左侧 dockRestore。 */
    private fun updateRestoreButtons() {
        val hidden = dockHidden
        binding.dockRestore.visibility =
            if (hidden && !portraitDock) View.VISIBLE else View.GONE
        binding.dockRestoreBottom.visibility =
            if (hidden && portraitDock) View.VISIBLE else View.GONE
    }

    private fun layoutDockModules(portrait: Boolean) {
        if (!::dockBindings.isInitialized) return
        val bar = binding.dock.dockBar
        bar.removeAllViews()
        bar.orientation =
            if (portrait) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        bar.gravity =
            if (portrait) Gravity.CENTER_VERTICAL else Gravity.TOP or Gravity.CENTER_HORIZONTAL
        bar.setPadding(dp(4), dp(4), dp(4), dp(4))

        // 时间 + 电量合并为一个完整 item，横竖屏都上下排列。
        val info = clockBatteryGroup ?: LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }.also { clockBatteryGroup = it }
        (info.parent as? ViewGroup)?.removeView(info)
        info.removeAllViews()
        (binding.dock.dockClock.parent as? ViewGroup)?.removeView(binding.dock.dockClock)
        (binding.dock.dockBatteryRow.parent as? ViewGroup)?.removeView(binding.dock.dockBatteryRow)
        info.addView(
            binding.dock.dockClock,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        info.addView(
            binding.dock.dockBatteryRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        binding.dock.dockClock.gravity = Gravity.CENTER

        dockBindings.controls.root.orientation = LinearLayout.HORIZONTAL
        dockBindings.actions.root.orientation = LinearLayout.HORIZONTAL
        dockBindings.rightActions.root.orientation =
            if (portrait) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val rightButtons = listOf(
            dockBindings.rightActions.dockEyeCare,
            dockBindings.rightActions.dockOrderAssistant,
            dockBindings.rightActions.dockVoiceAssistant,
            dockBindings.rightActions.dockHide
        )
        dockBindings.rightActions.root.removeAllViews()
        (if (portrait) rightButtons.reversed() else rightButtons)
            .forEachIndexed { index, button ->
                val params = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                if (portrait) {
                    params.marginStart = if (index == 0) 0 else dp(10)
                } else {
                    params.topMargin = if (index == 0) 0 else dp(10)
                }
                dockBindings.rightActions.root.addView(button, params)
            }
        dockBindings.rightActions.dockHide.rotation = if (portrait) -90f else 0f

        if (::quickLaunchAdapter.isInitialized) {
            quickLaunchAdapter.setVertical(!portrait)
        }
        if (::dockCommonApps.isInitialized) {
            dockCommonApps.layoutManager = LinearLayoutManager(
                activity,
                if (portrait) LinearLayoutManager.HORIZONTAL else LinearLayoutManager.VERTICAL,
                false
            )
        }

        if (portrait) {
            // 从左到右：Logo → 隐藏/语音/接单/护眼 → 分隔号 → 菜单 → 快捷应用 → 时间电量。
            // 横向间距统一使用横屏竖向模块间距 10dp，所有按钮垂直居中。
            addDockModuleHorizontal(bar, dockBindings.actions.root, startMargin = 10)
            addDockModuleHorizontal(
                bar,
                dockBindings.rightActions.root,
                startMargin = 10,
                endMargin = 10
            )
            dockDivider?.let {
                addDockModuleHorizontal(
                    bar,
                    it,
                    width = dp(1),
                    height = dp(24),
                    startMargin = 10,
                    endMargin = 10
                )
            }
            addDockModuleHorizontal(bar, dockBindings.controls.root, startMargin = 10)
            addDockModuleHorizontal(
                bar,
                dockCommonApps,
                width = 0,
                height = LinearLayout.LayoutParams.MATCH_PARENT,
                weight = 1f,
                startMargin = 10,
                endMargin = 10
            )
            addDockModuleHorizontal(bar, info, startMargin = 10, endMargin = 10)
        } else {
            // 从上到下：时间电量 → 快捷应用 → 菜单 → 分隔号 → 右侧操作 → Logo。
            addDockModule(bar, info, bottomMargin = 10)
            addDockModule(
                bar,
                dockCommonApps,
                width = ViewGroup.LayoutParams.MATCH_PARENT,
                height = 0,
                weight = 1f,
                bottomMargin = 6
            )
            addDockModule(bar, dockBindings.controls.root, topMargin = 4, bottomMargin = 4)
            dockDivider?.let {
                addDockModule(bar, it, topMargin = 10, bottomMargin = 10)
            }
            addDockModule(bar, dockBindings.rightActions.root, topMargin = 4, bottomMargin = 8)
            addDockModule(bar, dockBindings.actions.root, topMargin = 2, bottomMargin = 0)
        }
        applyVisibleQuickLaunchApps()
    }

    private fun addDockModuleHorizontal(
        parent: LinearLayout,
        view: View,
        width: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        height: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        weight: Float = 0f,
        startMargin: Int = 0,
        endMargin: Int = 0
    ) {
        val params = LinearLayout.LayoutParams(width, height, weight)
        params.gravity = Gravity.CENTER_VERTICAL
        params.marginStart = dp(startMargin)
        params.marginEnd = dp(endMargin)
        parent.addView(view, params)
    }


    /**
     * 横屏 / 竖屏各自记忆最后一次隐藏状态：横屏隐藏后切竖屏、再切回横屏，
     * 仍保持横屏隐藏；用户在某个方向手动展开后也按该方向记忆。
     */
    fun applyOrientationDockState(portrait: Boolean) {
        val previous = lastOrientationPortrait
        if (previous == portrait) return
        if (previous != null) {
            dockHiddenByOrientation[previous] = dockHidden
        }
        lastOrientationPortrait = portrait
        // 横屏切到竖屏时操作栏默认显示；横屏恢复该方向上次的状态。
        val target = if (portrait) {
            false
        } else {
            dockHiddenByOrientation.getOrPut(false) { false }
        }
        setDockHidden(target)
        AppLog.logI(
            "ActionBarUiManager 按方向恢复操作栏 portrait=$portrait hidden=$target"
        )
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

    fun renderClock(time: String) {
        if (binding.dock.dockClock.text?.toString() == time) return
        binding.dock.dockClock.text = time
    }

    fun renderBattery(status: BatteryStatus) {
        lastBattery = status
        val battery = binding.dock.dockBattery
        battery.setLevel(status.level, 100)
        battery.contentDescription = activity.getString(
            R.string.top_battery_level,
            status.level
        )
        binding.dock.dockCharging.visibility =
            if (status.charging) View.VISIBLE else View.GONE
    }

    fun applyWidth() {
        val targetWidth = if (portraitDock) {
            ViewGroup.LayoutParams.MATCH_PARENT
        } else {
            dp(preferences.bottomBarWidthDp)
        }
        val targetHeight = if (portraitDock) {
            dp(preferences.bottomBarWidthDp)
        } else {
            ViewGroup.LayoutParams.MATCH_PARENT
        }
        val root = binding.dock.root
        val params = root.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(targetWidth, targetHeight)
        if (params.width != targetWidth || params.height != targetHeight) {
            params.width = targetWidth
            params.height = targetHeight
            root.layoutParams = params
            root.requestLayout()
        }
        // 宽度或屏幕高度变化时重新评估高度适配上限。
        heightFitScale = MAX_DOCK_SCALE
        if (dockHidden && !portraitDock) {
            binding.windowBoard.applySidebarInset(true, dp(preferences.bottomBarWidthDp))
        }
        if (quickLaunchHiddenForHeight && ::dockCommonApps.isInitialized) {
            quickLaunchHiddenForHeight = false
            dockCommonApps.visibility = View.VISIBLE
        }
        root.post { applyScale() }
    }

    fun applyScale() {
        if (!::dockBindings.isInitialized) return
        val widthPx = dp(preferences.bottomBarWidthDp)
        val widthScale = (widthPx / dpFloat(BASE_DOCK_WIDTH_DP))
            .coerceIn(MIN_DOCK_SCALE, MAX_DOCK_SCALE)
        val scale = if (portraitDock) {
            PORTRAIT_DOCK_SCALE
        } else {
            minOf(widthScale, heightFitScale)
        }
        dockScale = scale
        val scaleChanged = abs(scale - lastAppliedScale) > 0.001f
        lastAppliedScale = scale

        if (scaleChanged) {
            resizeView(dockBindings.actions.dockLogo, 48, 48, scale)
            resizeView(dockBindings.controls.dockMenu, 42, 42, scale)
            resizeView(dockBindings.rightActions.dockHide, 42, 42, scale)
            resizeView(dockBindings.rightActions.dockEyeCare, 42, 42, scale)
            resizeView(dockBindings.rightActions.dockOrderAssistant, 42, 42, scale)
            resizeView(dockBindings.rightActions.dockVoiceAssistant, 42, 42, scale)
            dockBindings.rightActions.dockHide.rotation =
                if (portraitDock) -90f else 0f
            resizeView(binding.dock.dockBattery, 30, 14, scale)
            resizeView(binding.dock.dockCharging, 16, 16, scale)
            resizeDivider(24, 1, scale)

            if (!portraitDock) {
                for (child in binding.dock.dockBar.children) {
                    val params = child.layoutParams
                    if (params is LinearLayout.LayoutParams) {
                        val marginTop = child.getTag(R.id.TAG_DOCKER_ACTION_MARGIN_TOP) as? Int
                            ?: continue
                        val marginBottom =
                            child.getTag(R.id.TAG_DOCKER_ACTION_MARGIN_BOTTOM) as? Int
                                ?: continue
                        params.topMargin = dp((marginTop * scale).roundToInt())
                        params.bottomMargin = dp((marginBottom * scale).roundToInt())
                        child.layoutParams = params
                    }
                }
            }

            setTextSize(binding.dock.dockClock, 16f, scale)
            // 同步更新快捷启动区尺寸，保证模块位置不随异步数据加载跳动。
            applyVisibleQuickLaunchApps()
            val horizontalPadding = dp(4f * scale)
            val verticalPadding = dp(4f * scale)
            binding.dock.dockBar.setPadding(
                horizontalPadding,
                verticalPadding,
                horizontalPadding,
                verticalPadding
            )
        }

        applyStyle()
        if (scaleChanged && ::dockCommonApps.isInitialized) {
            dockCommonApps.post { renderDockCommonApps(allAppsProvider?.invoke().orEmpty()) }
        }
        // 宽度过大时内容可能超出屏幕高度，导致底部 Logo 被裁掉；
        // 布局完成后检查并按需缩小整体缩放，优先保证所有按钮可见、可点击。
        // 竖屏是横向底部栏，不需要按高度裁剪快捷启动。
        if (!portraitDock) {
            binding.dock.dockBar.doOnLayout { ensureModulesVisible() }
        }
    }

    private fun ensureModulesVisible() {
        if (!::dockBindings.isInitialized) return
        // 竖屏是横向底部栏，内容超宽时由快捷列表自身处理，不按高度裁剪模块。
        if (portraitDock) return
        val bar = binding.dock.dockBar
        val barHeight = bar.height
        if (barHeight <= 0) return
        val logo = dockBindings.actions.dockLogo
        if (logo.height <= 0) return
        val contentTop = bar.paddingTop
        val contentBottom = barHeight - bar.paddingBottom
        // 留 1dp 容差，避免亚像素测量误差触发不必要的缩放。
        if (logo.bottom <= contentBottom + dp(1)) return

        val used = (logo.bottom - contentTop).coerceAtLeast(1)
        val available = (contentBottom - contentTop).coerceAtLeast(1)
        val ratio = available.toFloat() / used.toFloat()
        // 留一点余量，避免测量误差导致刚好贴边被裁切。
        val target = (dockScale * ratio * 0.98f)
            .coerceAtLeast(MIN_DOCK_SCALE)
            .coerceAtMost(MAX_DOCK_SCALE)
        if (target < heightFitScale - 0.002f) {
            AppLog.logI(
                "ActionBarUiManager 左侧栏高度不足，缩放 %.2f → %.2f 保证底部按钮可见"
                    .format(dockScale, target)
            )
            heightFitScale = target
            applyScale()
            return
        }

        // 已缩到下限仍放不下时，隐藏中间的快捷启动，确保底部按钮完整显示。
        if (dockScale <= MIN_DOCK_SCALE + 0.001f &&
            !quickLaunchHiddenForHeight &&
            ::dockCommonApps.isInitialized
        ) {
            AppLog.logI("ActionBarUiManager 左侧栏仍超高，隐藏快捷启动以保证底部按钮可见")
            quickLaunchHiddenForHeight = true
            dockCommonApps.visibility = View.GONE
            applyScale()
        }
    }

    /** Dock 底部 APP Logo 的屏幕中心坐标，作为后台悬浮球的默认位置。 */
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
        // 不再对桌面图片 / 视频做实时模糊，只根据设置颜色生成轻量渐变。
        binding.dock.dockScrim.background = FrostedGradient.create(
            color = background,
            alpha = alpha,
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
        )

        val themeLuminance = if (isNightMode()) 0.05 else 0.95
        val overlayAlpha = alpha / 255.0
        val effectiveLuminance =
            ColorUtils.calculateLuminance(background) * overlayAlpha +
                    themeLuminance * (1.0 - overlayAlpha)
        val lightBackground = effectiveLuminance > 0.5
        dockTextPrimaryColor = if (lightBackground) Color.BLACK else Color.WHITE

        val iconBackground = preferences.dockIconBackgroundColor
        val iconColor = preferences.dockIconColor

        binding.dock.dockClock.setFillColor(dockTextPrimaryColor)
        // 电池使用固定的浅色高对比配色：无论操作栏背景深浅，
        // 电量数字都能一眼看清，同时保留电池轮廓和绿色进度条。
//        binding.dock.dockBattery.setColors(
//            outline = Color.parseColor("#37474F"),
//            progress = Color.parseColor("#4CAF50"),
//            background = Color.parseColor("#F2F4F7"),
//            text = Color.parseColor("#111827")
//        )
//        binding.dock.dockCharging.imageTintList = ColorStateList.valueOf(iconColor)
        dockDivider?.setBackgroundColor(dockTextPrimaryColor)

        dockBindings.controls.dockMenu.backgroundTintList =
            ColorStateList.valueOf(iconBackground)
        dockBindings.controls.dockMenu.imageTintList = ColorStateList.valueOf(iconColor)
        dockBindings.rightActions.dockHide.backgroundTintList =
            ColorStateList.valueOf(iconBackground)
        dockBindings.rightActions.dockHide.imageTintList =
            ColorStateList.valueOf(iconColor)
        dockBindings.rightActions.dockEyeCare.backgroundTintList =
            ColorStateList.valueOf(iconBackground)
        dockBindings.rightActions.dockEyeCare.imageTintList =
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
        val clock = binding.dock.dockClock
        val batteryRow = binding.dock.dockBatteryRow
        bar.removeAllViews()

        val actions = DockModuleActionsBinding.inflate(activity.layoutInflater, bar, false)
        val controls = DockModuleControlsBinding.inflate(activity.layoutInflater, bar, false)
        val rightActions =
            DockModuleRightActionsBinding.inflate(activity.layoutInflater, bar, false)
        quickLaunchAdapter = QuickLaunchAdapter(
            onClick = { app -> launchAppToTarget(app) },
            vertical = true,
            onLongClick = { shortcutAppsPicker.show() }
        )
        dockCommonApps = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(
                activity,
                LinearLayoutManager.VERTICAL,
                false
            )
            adapter = quickLaunchAdapter
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            isNestedScrollingEnabled = false
            clipToPadding = false
        }
        // 快捷启动区占据中间剩余高度，高度变化后重新按行均分 APP 尺寸。
        dockCommonApps.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) {
                applyVisibleQuickLaunchApps()
            }
        }

        val divider = View(activity).apply {
            setBackgroundColor(dockTextPrimaryColor)
        }
        dockDivider = divider

        // 首页就为快捷启动预留尺寸，避免应用图标尚未加载时下方按钮跳动。
        applyQuickLaunchMetrics()
        // 自上而下：时间 → 电池 → 快捷应用列表（占满剩余高度）→ 应用选择
        // → 分隔线 → 接单助手 → 语音助手 → 底部居中 Logo。
        addDockModule(bar, clock, width = ViewGroup.LayoutParams.MATCH_PARENT, bottomMargin = 1)
        addDockModule(bar, batteryRow, bottomMargin = 10)
        addDockModule(
            bar,
            dockCommonApps,
            width = ViewGroup.LayoutParams.MATCH_PARENT,
            height = 0,
            weight = 1f,
            bottomMargin = 6
        )
        addDockModule(bar, controls.root, topMargin = 4, bottomMargin = 4)
        addDockModule(bar, divider, topMargin = 10, bottomMargin = 10)
        addDockModule(bar, rightActions.root, topMargin = 4, bottomMargin = 8)
        addDockModule(
            bar,
            actions.root,
            topMargin = 2,
            bottomMargin = 0
        )

        dockBindings = DockBindings(
            actions = actions,
            controls = controls,
            rightActions = rightActions,
        )
    }

    private fun addDockModule(
        parent: LinearLayout,
        view: View,
        width: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        height: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        weight: Float = 0f,
        topMargin: Int = 0,
        bottomMargin: Int = 0,
        gravity: Int = Gravity.CENTER_HORIZONTAL
    ) {
        val params = LinearLayout.LayoutParams(width, height, weight)
        params.gravity = gravity
        view.setTag(R.id.TAG_DOCKER_ACTION_MARGIN_TOP, topMargin)
        view.setTag(R.id.TAG_DOCKER_ACTION_MARGIN_BOTTOM, bottomMargin)
        parent.addView(view, params)
    }

    private fun setupListeners() {
        dockBindings.actions.dockLogo.setOnClickListener {
            AnalyticsTracker.track("settings_click")
            AppLog.logI("ActionBarUiManager 点击 Dock Logo 打开设置页")
            activity.startActivity(
                Intent(
                    activity,
                    com.sven.cardesk.ui.SettingsActivity::class.java
                )
            )
        }
        dockBindings.controls.dockMenu.setOnClickListener {
            onRequestAppDrawer?.invoke()
        }
        dockBindings.rightActions.dockHide.setOnClickListener {
            AnalyticsTracker.track("dock_hide_click")
            setDockHidden(true)
        }
        dockBindings.rightActions.dockEyeCare.setOnClickListener {
            AnalyticsTracker.track("appearance_quick_settings_click")
            onAppearanceSettings?.invoke()
        }
        binding.dockRestore.setOnClickListener {
            AnalyticsTracker.track("dock_restore_click")
            setDockHidden(false)
        }
        binding.dockRestoreBottom.setOnClickListener {
            AnalyticsTracker.track("dock_restore_click")
            setDockHidden(false)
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
    }

    private fun launchAppToTarget(app: AppInfo) {
        onLaunchApp?.invoke(app)
    }

    /** 快捷启动 APP 设置变更后，立即刷新操作栏中的应用列表。 */
    private fun refreshQuickLaunchApps() {
        updateCommonApps()
        if (::dockCommonApps.isInitialized) {
            dockCommonApps.post {
                val allApps = allAppsProvider?.invoke().orEmpty()
                    .ifEmpty { shortcutAppList.apps }
                renderDockCommonApps(allApps)
            }
        }
    }

    /**
     * 隐藏操作栏后内容区自动占满宽度，窗口左移；
     * 左侧中部显示半透明恢复按钮，点击后恢复操作栏。
     */
    private fun setDockHidden(hidden: Boolean) {
        if (dockHidden == hidden) return
        val dockWidth = binding.dock.root.width
            .takeIf { it > 0 } ?: dp(preferences.bottomBarWidthDp)
        // 先补齐窗口板右侧内边距，再切换操作栏可见性，保证同一次布局中
        // 窗口尺寸不变、只发生整体左移，避免虚拟屏 resize 引起闪动。
        // 竖屏操作栏在底部：隐藏时只让内容区变高，不需要补左右内边距。
        if (!portraitDock) {
            binding.windowBoard.applySidebarInset(hidden, dockWidth)
        }
        dockHidden = hidden
        lastOrientationPortrait?.let { dockHiddenByOrientation[it] = hidden }
        binding.dock.root.visibility = if (hidden) View.GONE else View.VISIBLE
        updateRestoreButtons()
        if (!hidden) {
            binding.dock.root.post { applyWidth() }
        }
        AppLog.logI("ActionBarUiManager ${if (hidden) "隐藏" else "显示"}操作栏")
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
            // 快捷启动可选 10 个，后 5 个发生变化时也要刷新左侧列表。
            val quickLaunchPackages = preferences.quickLaunchApps()
            val quickLaunchChanged = quickLaunchPackages != lastQuickLaunchPackages
            lastQuickLaunchPackages = quickLaunchPackages
            if (appsChanged || allAppsChanged || quickLaunchChanged) {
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
        val configured = preferences.quickLaunchApps()
        val result = MutableList<AppInfo?>(DesktopPreferences.QUICK_LAUNCH_APP_COUNT) { null }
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
        dockQuickLaunchCandidates = dockQuickLaunchApps(allApps).filterNotNull()
        applyVisibleQuickLaunchApps()
    }

    /**
     * 根据快捷启动区当前可用高度，只展示能完整放下的前若干个 APP。
     *
     * <p>候选列表最多 10 个，用户配置的顺序优先；高度变化时重新计算可见数量，
     * 多出来的应用不会挤压当前布局。</p>
     */
    private fun applyVisibleQuickLaunchApps() {
        if (!::dockCommonApps.isInitialized) return
        val candidates = dockQuickLaunchCandidates
        val visibleCount = calculateVisibleQuickLaunchCount(candidates.size)
        val visibleApps = candidates.take(visibleCount)
        quickLaunchAdapter.submit(visibleApps)
        applyQuickLaunchMetrics(visibleApps.size)
    }

    /**
     * 计算当前剩余高度可以放下的快捷启动数量。
     *
     * <p>以操作栏宽度推导出的图标高度为基准，加上适中间距，
     * 再按实际可用高度向下取整；横竖屏 / 操作栏宽度变化后会自动重算。</p>
     */
    private fun calculateVisibleQuickLaunchCount(total: Int): Int {
        if (total <= 0) return 0
        val maxCount = min(total, DesktopPreferences.QUICK_LAUNCH_APP_COUNT)
        val scale = dockScale
        if (portraitDock) {
            val availableWidth = dockCommonApps.width.takeIf { it > 0 }
                ?: (activity.resources.displayMetrics.widthPixels - dp(240))
                    .coerceAtLeast(dp(80))
            val gap = dp((QUICK_LAUNCH_GAP_DP * scale).roundToInt())
            val itemMinWidth = dp((44f * scale).roundToInt()).coerceAtLeast(dp(24))
            return min(
                ((availableWidth + gap) / (itemMinWidth + gap).coerceAtLeast(1))
                    .coerceAtLeast(1),
                maxCount
            )
        }
        val availableHeight = dockCommonApps.height.takeIf { it > 0 } ?: return maxCount
        val itemWidth = dockCommonApps.width.takeIf { it > 0 }
            ?: (dp(preferences.bottomBarWidthDp) - dp(8f * scale)).coerceAtLeast(dp(20))
        val itemPadding = dp((2f * scale).roundToInt())
        val gap = dp((QUICK_LAUNCH_GAP_DP * scale).roundToInt())
        val iconByWidth = ((itemWidth - itemPadding * 2).coerceAtLeast(dp(16))
                * QUICK_LAUNCH_ICON_RATIO).roundToInt()
        // 每个 item 上下各留 2dp，避免图标紧贴上一项。
        val minRowHeight = iconByWidth + dp((4f * scale).roundToInt())
        val fitCount = ((availableHeight + gap) / (minRowHeight + gap).coerceAtLeast(1))
            .coerceAtLeast(1)
        return min(fitCount, maxCount)
    }

    /**
     * 按快捷启动区剩余空间均分每一项，再取宽度 / 高度允许的较小值作为 APP 图标尺寸。
     * 列表大小变化时由 OnLayoutChangeListener 重新计算，保证图标始终均分且不溢出。
     */
    private fun applyQuickLaunchMetrics(countOverride: Int? = null) {
        if (!::dockCommonApps.isInitialized) return
        val scale = dockScale
        val itemPadding = dp((2f * scale).roundToInt())
        val gap = dp((QUICK_LAUNCH_GAP_DP * scale).roundToInt())
        val count = (countOverride ?: quickLaunchAdapter.itemCount)
            .takeIf { it > 0 } ?: DesktopPreferences.QUICK_LAUNCH_APP_COUNT
        if (portraitDock) {
            val availableWidth = dockCommonApps.width.takeIf { it > 0 }
                ?: (activity.resources.displayMetrics.widthPixels - dp(240))
                    .coerceAtLeast(dp(80))
            val availableHeight = dockCommonApps.height.takeIf { it > 0 }
                ?: dp(preferences.bottomBarWidthDp - 8)
            val itemWidth = ((availableWidth - gap * (count - 1)) / count)
                .coerceAtLeast(dp(24))
            val iconByWidth = (itemWidth - itemPadding * 2).coerceAtLeast(dp(16))
            val iconByHeight = (availableHeight - itemPadding * 2).coerceAtLeast(dp(16))
            val iconSize = (min(iconByWidth, iconByHeight) * QUICK_LAUNCH_ICON_RATIO)
                .roundToInt()
                .coerceAtMost(itemWidth)
                .coerceAtLeast(dp(16))
            dockCommonApps.minimumWidth = 0
            quickLaunchAdapter.updateMetrics(
                iconSizePx = iconSize,
                itemWidthPx = itemWidth,
                itemPaddingPx = itemPadding,
                gapPx = gap,
                itemHeightPx = availableHeight
            )
            dockCommonApps.requestLayout()
            dockCommonApps.post {
                quickLaunchAdapter.notifyDataSetChanged()
                dockCommonApps.scrollToPosition(0)
            }
            return
        }
        val itemWidth = dockCommonApps.width.takeIf { it > 0 }
            ?: (dp(preferences.bottomBarWidthDp) - dp(8f * scale)).coerceAtLeast(dp(20))
        val availableHeight = dockCommonApps.height.takeIf { it > 0 }
        val rowHeight = if (availableHeight != null) {
            ((availableHeight - gap * (count - 1)) / count).coerceAtLeast(dp(18))
        } else {
            ViewGroup.LayoutParams.WRAP_CONTENT
        }
        val iconByWidth = (itemWidth - itemPadding * 2).coerceAtLeast(dp(16))
        val iconByHeight = if (availableHeight != null) {
            (rowHeight - itemPadding * 2).coerceAtLeast(dp(16))
        } else {
            iconByWidth
        }
        // 图标比快捷启动格子略小，四周留出空隙，避免图标贴边显得过大。
        val iconSize = (min(iconByWidth, iconByHeight) * QUICK_LAUNCH_ICON_RATIO)
            .roundToInt()
            .coerceAtMost(itemWidth)
            .coerceAtLeast(dp(16))
        dockCommonApps.minimumWidth = 0
        quickLaunchAdapter.updateMetrics(
            iconSizePx = iconSize,
            itemWidthPx = itemWidth,
            itemPaddingPx = itemPadding,
            gapPx = gap,
            itemHeightPx = rowHeight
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

    private fun renderMediaState() {
        if (!::dockBindings.isInitialized) return
        val state = mediaState
        val title = state?.title?.takeIf { it.isNotBlank() }
            ?: activity.getString(R.string.media_none_title)

        if (state == null) {
            lyricFetchJob?.cancel()
            lyricSongKey = null
            dockLyrics = emptyList()
            lyricLineIndex = -1
            mediaLyric = ""
        } else {
            val songKey = "${state.title}|${state.artist.orEmpty()}"
            if (songKey != lyricSongKey) {
                lyricSongKey = songKey
                dockLyrics = state.lyrics
                lyricLineIndex = -1
                mediaLyric = ""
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

        mediaTitle = title
        mediaBinding.dockAlbumArtImage.contentDescription = title

        val artwork = state?.artwork
        if (artwork != null) {
            mediaBinding.dockAlbumArtImage.apply {
                setImageBitmap(artwork)
                imageTintList = null
                scaleType = ImageView.ScaleType.CENTER_CROP
                setPadding(0, 0, 0, 0)
            }
        } else {
            mediaBinding.dockAlbumArtImage.apply {
                setImageResource(R.drawable.ic_music)
                imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(activity, R.color.white)
                )
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                val artSize = mediaBinding.dockAlbumArt.width.takeIf { it > 0 } ?: dp(32)
                val padding = artSize / 4
                setPadding(padding, padding, padding, padding)
            }
        }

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
        val stateLyrics = state?.lyrics.orEmpty()
        val lyrics = when {
            dockLyrics.any { it.synced } -> dockLyrics
            stateLyrics.any { it.synced } -> stateLyrics
            dockLyrics.isNotEmpty() -> dockLyrics
            else -> stateLyrics
        }
        if (state == null || lyrics.isEmpty()) {
            lyricLineIndex = -1
            mediaLyric = ""
            updateMediaLine()
            return
        }
        val positionMs = currentPositionMs(state)
        val index = findLyricIndex(lyrics, positionMs)
        if (index < 0) {
            lyricLineIndex = -1
            mediaLyric = ""
            updateMediaLine()
            return
        }
        if (index != lyricLineIndex) {
            lyricLineIndex = index
            mediaLyric = lyrics[index].text
        }
        updateMediaLine()
    }

    /** 单行展示：先标题，再拼接当前歌词。 */
    private fun updateMediaLine() {
        val text = if (mediaLyric.isBlank()) {
            mediaTitle
        } else {
            "$mediaTitle · $mediaLyric"
        }
        // 歌词轮询较频繁，文本未变化时跳过 setText / 布局。
        if (mediaBinding.dockMediaText.text?.toString() == text) return
        mediaBinding.dockMediaText.text = text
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
                || view == dockBindings.rightActions.dockHide
                || view == dockBindings.rightActions.dockEyeCare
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

    private fun resizeDivider(widthDp: Int, heightDp: Int, scale: Float) {
        val divider = dockDivider ?: return
        val params = divider.layoutParams ?: return
        if (portraitDock) {
            // 竖屏是横向底部栏，分隔号改为竖向短线。
            params.width = dp(1f * scale)
            params.height = dp(24f * scale)
        } else {
            params.width = dp(widthDp * scale)
            params.height = dp(heightDp * scale)
        }
        divider.layoutParams = params
    }

    private fun setTextSize(view: TextView, baseSp: Float, scale: Float) {
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, baseSp * scale)
    }

    private fun dp(value: Int): Int = DisplayUtils.dip2px(value.toFloat())
    private fun dp(value: Float): Int = DisplayUtils.dip2px(value)
    private fun dpFloat(value: Float): Float = DisplayUtils.dip2pxF(value)

    private companion object {
        /** 操作栏在 60dp 宽时内部元素按 1.0 倍缩放。 */
        const val BASE_DOCK_WIDTH_DP = 60f

        const val MIN_DOCK_SCALE = 0.4f
        const val MAX_DOCK_SCALE = 2.0f

        /** 快捷启动 APP 图标占可用格子的比例，调小后图标更轻量、不贴边。 */
        const val QUICK_LAUNCH_ICON_RATIO = 0.92f

        /** 快捷启动 APP 之间的垂直间距。 */
        const val QUICK_LAUNCH_GAP_DP = 6f

        /** 竖屏底部操作栏内部元素缩放。 */
        const val PORTRAIT_DOCK_SCALE = 0.86f
    }
}

package com.sven.cardesk.ui.main

import android.content.res.ColorStateList
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ActivityMainBinding
import com.sven.cardesk.databinding.WindowAppBinding
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.utils.IconUtils
import com.sven.cardesk.utils.ToastUtils
import com.sven.cardesk.widget.WindowAction
import com.sven.cardesk.widget.WindowActionPopup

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
            preferences.cardRatios = ratios
            preferences.windowRatiosCustomized = true
            if (isFinal) {
                quickLaunchAppsProvider?.invoke()?.let { updateQuickLaunchForEmptyWindows(it) }
            }
        }
        board.onWindowsChanged = {
            if (!restoringWindows) persistState()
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
        persistState()
        registerOrderAssistantWindows()
    }

    fun onResume() {
        applyConfiguration()
        registerOrderAssistantWindows()
        board.post {
            windowBindings.forEach { it.appWindowHost.restoreInWindowIfNeeded() }
        }
    }

    fun release() {
        windowBindings.forEach { OrderAssistantEngine.unregisterWindow(it.appWindowHost) }
    }

    fun applyConfiguration() {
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
            persistState()
        } else {
            board.setRatios(preferences.cardRatios)
            if (targetWindowIndex >= board.windowCount) targetWindowIndex = 0
        }
        updateGlassViews()
    }

    fun registerOrderAssistantWindows() {
        windowBindings.forEach { window ->
            OrderAssistantEngine.registerWindow(window.appWindowHost)
        }
    }

    fun persistState() {
        preferences.windowCount = board.windowCount
        val packages = windowBindings.map { it.appWindowHost.currentPackageName }
        repeat(preferences.windowCount) { index ->
            preferences.setWindowPackage(index, packages.getOrNull(index))
        }
        preferences.cardRatios = board.currentRatios
        updateGlassViews()
        onWindowStateChanged?.invoke()
    }

    fun launchAppToWindow(index: Int, app: AppInfo): Boolean {
        val windowIndex = index.coerceIn(0, board.windowCount - 1)
        val existingWindow = windowBindings.indexOfFirst {
            it.appWindowHost.currentPackageName == app.packageName
        }
        if (existingWindow >= 0) {
            AppLog.i("WindowUiManager 应用已在窗口 ${existingWindow + 1} 打开：${app.packageName}")
            toast(activity.getString(R.string.apps_already_open, existingWindow + 1, app.label))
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
        persistState()
        board.scrollToWindow(windowIndex)
        AppLog.i("WindowUiManager 启动应用 ${app.packageName} 到窗口 ${windowIndex + 1}")
        toast(activity.getString(R.string.apps_launched_window, windowIndex + 1, app.label))
        return true
    }

    fun launchApp(app: AppInfo): Boolean {
        val windowIndex = targetWindowIndex.coerceIn(0, board.windowCount - 1)
        return launchAppToWindow(windowIndex, app)
    }

    fun requestNextWindowIndex(): Int {
        var emptyWindow = (0 until board.windowCount).firstOrNull {
            preferences.windowPackage(it).isNullOrBlank()
        }
        if (emptyWindow == null) {
            emptyWindow = growWindowForNewApp()
        }
        return emptyWindow ?: targetWindowIndex
    }

    fun updateQuickLaunchForEmptyWindows(apps: List<AppInfo>) {
        // 只有最后一个固定窗口展示“猜你喜欢”。
        val lastIndex = board.windowCount - 1
        if (lastIndex < 0) return
        val window = windowBindings.getOrNull(lastIndex) ?: return
        if (window.appWindowHost.currentPackageName == null) {
            window.appWindowHost.setQuickLaunchApps(apps)
        }
    }

    private fun storedWindowPackages(): List<String?> =
        (0 until preferences.windowCount).map { preferences.windowPackage(it) }

    private fun updateGlassViews() {
        glass.setWindowGlasses(windowBindings.map { it.windowGlass })
        glass.refresh()
    }

    private fun restoreWindowApps() {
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
                    window.appWindowHost.launchApp(packageName)
                    setWindowIcon(window, packageName)
                }
            } else {
                setWindowIcon(window, packageName)
            }
        }
    }

    private fun setWindowIcon(window: WindowAppBinding, packageName: String?) {
        if (packageName.isNullOrBlank()) {
            window.resizeAppIcon.setImageResource(R.drawable.ic_apps)
            window.resizeAppIcon.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.text_secondary)
            )
            return
        }
        runCatching {
            val icon = IconUtils.roundedForDisplay(
                activity,
                activity.packageManager.getApplicationIcon(packageName)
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
            val raw = activity.packageManager.getApplicationIcon(packageName)
            IconUtils.roundedForDisplay(activity, raw)
        }.getOrNull()
        val label = window.appWindowHost.currentLabel ?: runCatching {
            activity.packageManager.getApplicationLabel(
                activity.packageManager.getApplicationInfo(packageName, 0)
            ).toString()
        }.getOrNull()
        val actions = listOf(
            WindowAction(
                label = activity.getString(R.string.window_fullscreen),
                iconRes = R.drawable.ic_fullscreen,
                iconColorRes = R.color.accent_cyan
            ) { openWindowOnDefaultDisplay(index) },
            WindowAction(
                label = activity.getString(R.string.window_close),
                iconRes = R.drawable.ic_close,
                iconColorRes = R.color.accent_red
            ) { clearWindow(index) }
        )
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
            AppLog.w("WindowUiManager 窗口 ${index + 1} 投屏到主屏失败")
            toast(activity.getString(R.string.window_start_failed))
        } else {
            AppLog.i("WindowUiManager 窗口 ${index + 1} 已投屏到主屏")
        }
    }

    private fun toggleFullscreen(index: Int) {
        beginWindowResizeTransition()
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
        board.post {
            windowBindings.forEach { it.appWindowHost.setResizeDeferred(false) }
            setResizeOverlaysVisible(false)
        }
    }

    private fun setResizeOverlaysVisible(visible: Boolean) {
        windowBindings.forEach { window ->
            window.resizeOverlay.visibility = if (visible) View.VISIBLE else View.GONE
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
            preferences.windowPackage(it).isNullOrBlank()
        }
    }

    private fun toast(message: String) {
        ToastUtils.show(activity, message)
    }
}

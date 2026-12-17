package com.sven.cardesk.ui.main

import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.AppAdapter
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.AppRepository
import com.sven.cardesk.databinding.ActivityMainBinding
import com.sven.cardesk.utils.ToastUtils
import com.sven.cardesk.widget.AppPickerDialog
import androidx.core.widget.doAfterTextChanged
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 应用抽屉 UI 管理类：负责应用列表加载 / 刷新、搜索、抽屉动画以及应用选择弹窗。
 */
class AppDrawerController(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val windowUi: WindowUiManager
) {
    var onAppsChanged: ((List<AppInfo>) -> Unit)? = null

    private val appRepository by lazy { AppRepository.get(activity) }
    private lateinit var appAdapter: AppAdapter
    private var allApps: List<AppInfo> = emptyList()
    private var appsLoadJob: Job? = null
    private var appsRefreshJob: Job? = null
    private var lastAppsLoadAt = 0L

    val apps: List<AppInfo>
        get() = allApps

    var isOpen = false
        private set

    fun setup() {
        appAdapter = AppAdapter { app -> launchApp(app) }
        applyGridColumns()
        binding.appGrid.adapter = appAdapter

        binding.appDrawerClose.setOnClickListener { close() }
        binding.appDrawer.setOnClickListener { close() }
        binding.appSearch.doAfterTextChanged { filterApps(it?.toString().orEmpty()) }
        // 桌面宿主默认使用 FLAG_ALT_FOCUSABLE_IM（不成为输入法目标）。
        // 抽屉搜索框真正获得焦点时才允许宿主接收输入法，失焦后恢复。
        binding.appSearch.setOnFocusChangeListener { _, hasFocus ->
            val flags = activity.window.attributes.flags
            val altFocusableIm =
                flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM != 0
            if (hasFocus && altFocusableIm) {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            } else if (!hasFocus && !altFocusableIm) {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            }
        }
    }

    /** 横竖屏切换后按新的可用宽度重新计算应用网格列数。 */
    fun applyGridColumns() {
        val spanCount = (activity.resources.configuration.screenWidthDp / 130).coerceIn(4, 8)
        val manager = binding.appGrid.layoutManager as? GridLayoutManager
        if (manager?.spanCount == spanCount) return
        binding.appGrid.layoutManager = GridLayoutManager(activity, spanCount)
    }

    fun open() {
        if (isOpen) return
        AnalyticsTracker.track("app_drawer_open")
        AppLog.logI("AppDrawerController 打开应用抽屉")
        isOpen = true
        binding.appDrawer.animate().cancel()
        binding.appDrawer.visibility = View.VISIBLE
        binding.appDrawer.alpha = 0f
        binding.appDrawer.animate().alpha(1f).setDuration(180L).start()
        binding.appSearch.setText("")
        refreshAppsInBackground()
        onAppsChanged?.invoke(allApps)
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        releaseSearchFocus()
        binding.appDrawer.animate().cancel()
        binding.appDrawer.animate()
            .alpha(0f)
            .setDuration(150L)
            .withEndAction { binding.appDrawer.visibility = View.GONE }
            .start()
    }

    fun openForNextWindow() {
        showAllAppsPicker(windowUi.requestNextWindowIndex())
    }

    fun showAllAppsPicker(index: Int) {
        if (!windowUi.requireLoginForWindow()) return
        val windowIndex = index.coerceIn(0, windowUi.windowBindings.size - 1)
        AppLog.logI("AppDrawerController 打开应用选择器，目标窗口=${windowIndex + 1}")
        activity.lifecycleScope.launch {
            var apps = allApps
            if (apps.isEmpty()) {
                apps = appRepository.loadCachedApps()
                if (apps.isNotEmpty()) applyApps(apps)
            }
            val dialog = if (apps.isNotEmpty()) {
                AppPickerDialog(activity, apps) { app ->
                    launchAppToWindow(windowIndex, app)
                }.also { it.show() }
            } else {
                null
            }

            // 打开完整应用列表时总是强制刷新并更新缓存，
            // 这样桌面运行期间新安装的应用无需重启即可被选中。
            val refreshed = appRepository.refreshApps()
            if (refreshed.isEmpty()) {
                AppLog.logW("AppDrawerController 应用列表刷新结果为空")
                if (dialog == null) toast(activity.getString(R.string.apps_empty))
                return@launch
            }
            applyApps(refreshed)
            if (dialog == null) {
                AppPickerDialog(activity, refreshed) { app ->
                    launchAppToWindow(windowIndex, app)
                }.show()
            } else if (dialog.isShowing) {
                dialog.submitApps(refreshed)
            }
        }
    }

    fun loadAppsIfNeeded() {
        if (appsLoadJob?.isActive == true) return
        if (allApps.isNotEmpty() &&
            SystemClock.elapsedRealtime() - lastAppsLoadAt < APP_REFRESH_INTERVAL_MS
        ) {
            return
        }
        appsLoadJob = activity.lifecycleScope.launch {
            val cached = allApps.ifEmpty { appRepository.loadCachedApps() }
            if (cached.isNotEmpty()) applyApps(cached)
            val refreshed = appRepository.refreshIfStale()
            AppLog.logI("AppDrawerController 首屏应用加载完成：缓存 ${cached.size} 个，刷新后 ${refreshed.size} 个")
            applyApps(refreshed)
            lastAppsLoadAt = SystemClock.elapsedRealtime()
        }
    }

    /**
     * 用户打开完整应用列表时强制扫描并更新缓存，
     * 让桌面运行期间新安装的应用立即出现。
     */
    private fun refreshAppsInBackground() {
        if (appsRefreshJob?.isActive == true) return
        appsRefreshJob = activity.lifecycleScope.launch {
            val cached = allApps.ifEmpty { appRepository.loadCachedApps() }
            if (cached.isNotEmpty()) applyApps(cached)
            val refreshed = appRepository.refreshApps()
            AppLog.logI("AppDrawerController 应用抽屉刷新完成：${refreshed.size} 个应用")
            applyApps(refreshed)
        }
    }

    fun launchApp(app: AppInfo) {
        closeForLaunch()
        windowUi.launchApp(app)
    }

    private fun launchAppToWindow(index: Int, app: AppInfo): Boolean {
        closeForLaunch()
        return windowUi.launchAppToWindow(index, app)
    }

    /** 启动 APP 前立即移除全屏抽屉，避免启动期间的加载遮罩拦截其他窗口触摸。 */
    private fun closeForLaunch() {
        isOpen = false
        releaseSearchFocus()
        binding.appDrawer.animate().cancel()
        binding.appDrawer.visibility = View.GONE
    }

    private fun applyApps(apps: List<AppInfo>) {
        if (apps.isEmpty() || sameApps(allApps, apps)) return
        allApps = apps
        filterApps(binding.appSearch.text?.toString().orEmpty())
        onAppsChanged?.invoke(apps)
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

    private fun hideKeyboard() {
        val inputMethodManager =
            activity.getSystemService(InputMethodManager::class.java) ?: return
        inputMethodManager.hideSoftInputFromWindow(binding.appSearch.windowToken, 0)
    }

    /** 抽屉关闭 / 启动应用时交还输入焦点，并恢复宿主默认的输入法隔离标记。 */
    private fun releaseSearchFocus() {
        hideKeyboard()
        binding.appSearch.clearFocus()
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
    }

    private fun toast(message: String) {
        ToastUtils.show(activity, message)
    }

    private companion object {
        const val APP_REFRESH_INTERVAL_MS = 30_000L
    }
}

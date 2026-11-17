package com.sven.cardesk.ui.settings

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.AppRepository
import kotlinx.coroutines.launch

/**
 * 设置页共享的应用列表数据源。
 *
 * 快捷应用与订单助手都需要完整的应用列表，这里统一负责缓存加载、
 * 过期刷新以及刷新后的 UI 通知，避免两个 Helper 各自维护一份状态。
 * 该 Helper 也用于桌面上的接单助手快捷设置弹窗，因此只依赖通用 Activity。
 */
class SettingsAppListHelper(private val activity: AppCompatActivity) {

    private val repository by lazy { AppRepository.get(activity) }
    private val listeners = mutableListOf<() -> Unit>()

    var apps: List<AppInfo> = emptyList()
        private set

    /** 注册列表变化监听，注册时会立即回调一次当前数据。 */
    fun observe(listener: () -> Unit) {
        listeners += listener
        listener()
    }

    /** 首次进入设置页：先展示缓存，再在数据过期时后台刷新。 */
    fun load() {
        activity.lifecycleScope.launch {
            val cached = repository.loadCachedApps()
            if (cached.isNotEmpty()) {
                update(cached)
            }
            val refreshed = repository.refreshIfStale()
            if (refreshed.isNotEmpty()) {
                update(refreshed)
            }
        }
    }

    /** 打开选择器 / 列表为空时强制刷新，返回最新列表。 */
    suspend fun refresh(): List<AppInfo> {
        val refreshed = repository.refreshApps()
        if (refreshed.isNotEmpty()) {
            update(refreshed)
        }
        return refreshed
    }

    fun labelOf(packageName: String): String =
        apps.firstOrNull { it.packageName == packageName }?.label ?: packageName

    private fun update(newApps: List<AppInfo>) {
        apps = newApps
        listeners.toList().forEach { it() }
    }
}

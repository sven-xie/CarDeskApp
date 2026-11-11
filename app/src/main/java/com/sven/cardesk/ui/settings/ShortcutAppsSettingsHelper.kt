package com.sven.cardesk.ui.settings

import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.ShortcutAppsAdapter
import com.sven.cardesk.databinding.SettingsSectionDockBinding
import com.sven.cardesk.ui.SettingsActivity
import com.sven.cardesk.widget.MultiAppPickerDialog
import kotlinx.coroutines.launch

/**
 * 快捷应用（公共应用）设置分组。
 *
 * 作为“底部操作栏”设置的子项展示，负责宫格展示、拖拽排序、
 * 应用选择器以及持久化。
 */
class ShortcutAppsSettingsHelper(
    activity: SettingsActivity,
    private val binding: SettingsSectionDockBinding,
    private val appList: SettingsAppListHelper
) : SettingsSectionHelper(activity) {

    private lateinit var adapter: ShortcutAppsAdapter

    fun setup() {
        adapter = ShortcutAppsAdapter { showPicker() }
        binding.shortcutAppsList.layoutManager = GridLayoutManager(activity, GRID_COLUMN_COUNT)
        binding.shortcutAppsList.adapter = adapter
        ItemTouchHelper(createReorderCallback()).attachToRecyclerView(binding.shortcutAppsList)

        binding.chooseShortcutApps.setOnClickListener { showPicker() }
        binding.clearCommonApps.setOnClickListener {
            preferences.clearCommonApps()
            updateApps()
        }
        appList.observe { updateApps() }
    }

    private fun createReorderCallback() = object : ItemTouchHelper.SimpleCallback(
        ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
        0
    ) {
        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder
        ): Boolean {
            adapter.moveItem(
                viewHolder.bindingAdapterPosition,
                target.bindingAdapterPosition
            )
            return true
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

        override fun clearView(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder
        ) {
            super.clearView(recyclerView, viewHolder)
            persistOrder()
            updateApps()
        }
    }

    private fun showPicker() {
        val existing = appList.apps
        val dialog = if (existing.isNotEmpty()) {
            createPicker(existing).also { it.show() }
        } else {
            toast(activity.getString(R.string.apps_loading))
            null
        }

        // 每次打开都刷新，确保新安装的应用能出现在选择器中。
        activity.lifecycleScope.launch {
            val refreshed = appList.refresh()
            if (refreshed.isEmpty()) return@launch
            if (dialog == null) {
                createPicker(refreshed).show()
            } else if (dialog.isShowing) {
                dialog.submitApps(refreshed)
            }
        }
    }

    private fun createPicker(apps: List<AppInfo>): MultiAppPickerDialog =
        MultiAppPickerDialog(
            activity,
            apps,
            preferences.commonApps()
        ) { selectedPackages ->
            repeat(DesktopPreferences.COMMON_APP_COUNT) { index ->
                preferences.setCommonApp(index, selectedPackages.getOrNull(index))
            }
            updateApps()
        }

    private fun updateApps() {
        val slots = (0 until DesktopPreferences.COMMON_APP_COUNT).map { index ->
            preferences.commonApp(index)?.let { packageName ->
                appList.apps.firstOrNull { it.packageName == packageName }
            }
        }
        adapter.submit(slots)
        binding.clearCommonApps.isEnabled = slots.any { it != null }
    }

    private fun persistOrder() {
        val ordered = adapter.currentItems()
            .filterNotNull()
            .map { it.packageName }
        repeat(DesktopPreferences.COMMON_APP_COUNT) { index ->
            preferences.setCommonApp(index, ordered.getOrNull(index))
        }
    }

    private companion object {
        const val GRID_COLUMN_COUNT = 5
    }
}

package com.sven.cardesk.ui.settings

import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.ShortcutAppsAdapter
import com.sven.cardesk.databinding.SettingsSectionDockBinding
import com.sven.cardesk.ui.SettingsActivity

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
    private val picker by lazy {
        ShortcutAppsPicker(activity, preferences, appList) { updateApps() }
    }

    fun setup() {
        adapter = ShortcutAppsAdapter { showPicker() }
        // 单行横向展示，屏幕上能放几个就显示几个，其余横向滑动查看。
        binding.shortcutAppsList.layoutManager = LinearLayoutManager(
            activity,
            LinearLayoutManager.HORIZONTAL,
            false
        )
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
        ItemTouchHelper.UP or ItemTouchHelper.DOWN or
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
        picker.show()
    }

    private fun updateApps() {
        val slots = (0 until DesktopPreferences.QUICK_LAUNCH_APP_COUNT).map { index ->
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
        repeat(DesktopPreferences.QUICK_LAUNCH_APP_COUNT) { index ->
            preferences.setCommonApp(index, ordered.getOrNull(index))
        }
    }


}

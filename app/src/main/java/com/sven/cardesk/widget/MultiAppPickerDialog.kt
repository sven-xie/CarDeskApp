package com.sven.cardesk.widget

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.MultiAppAdapter
import com.sven.cardesk.data.SelectedQuickAppsAdapter
import com.sven.cardesk.databinding.DialogMultiAppPickerBinding
import com.sven.cardesk.utils.ToastUtils

class MultiAppPickerDialog(
    context: Context,
    private val initialApps: List<AppInfo>,
    private val initialSelected: List<String>,
    private val maxSelection: Int = DesktopPreferences.COMMON_APP_COUNT,
    private val title: CharSequence? = null,
    private val summaryPrefix: CharSequence? = null,
    private val onConfirm: (List<String>) -> Unit
) : Dialog(context) {

    private val binding = DialogMultiAppPickerBinding.inflate(LayoutInflater.from(context))
    private lateinit var adapter: MultiAppAdapter
    private lateinit var selectedAdapter: SelectedQuickAppsAdapter

    /** 只有快捷启动选择器需要显示 "x/10" 和拖动排序提示。 */
    private val quickLaunchMode: Boolean =
        maxSelection <= DesktopPreferences.QUICK_LAUNCH_APP_COUNT

    /**
     * 后台刷新后替换列表，同时保留当前的搜索条件与
     * 已选中的应用包名。
     */
    fun submitApps(newApps: List<AppInfo>) {
        if (newApps.isEmpty() || !::adapter.isInitialized) return
        adapter.updateApps(newApps)
        updateSelectedApps(adapter.selectedApps())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.45f)
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            )
            val metrics = context.resources.displayMetrics
            // 已选应用横排 + 图标后需要更大的展示区域。
            setLayout(
                (metrics.widthPixels * 0.9f).toInt(),
                (metrics.heightPixels * 0.9f).toInt()
            )
        }
        setCanceledOnTouchOutside(true)

        binding.multiPickerTitle.text = title
            ?: context.getString(R.string.settings_choose_shortcut_apps)

        adapter = MultiAppAdapter(
            initialApps = initialApps,
            initialSelected = initialSelected,
            onMaxReached = {
                ToastUtils.show(
                    context,
                    context.getString(R.string.shortcut_max_reached, maxSelection)
                )
            },
            onSelectionChanged = { updateSelectedApps(it) },
            maxSelection = maxSelection
        )
        val columns = ((context.resources.configuration.screenWidthDp * 0.9f) / 100f)
            .toInt()
            .coerceIn(4, 10)
        binding.multiPickerGrid.layoutManager = GridLayoutManager(context, columns)
        binding.multiPickerGrid.adapter = adapter

        // 已选应用单独一行展示；快捷启动场景支持长按拖动调整顺序。
        selectedAdapter = SelectedQuickAppsAdapter()
        binding.multiPickerSelectedList.layoutManager = LinearLayoutManager(
            context,
            LinearLayoutManager.HORIZONTAL,
            false
        )
        binding.multiPickerSelectedList.adapter = selectedAdapter
        binding.multiPickerDragHint.visibility =
            if (quickLaunchMode) View.VISIBLE else View.GONE
        if (quickLaunchMode) {
            ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
                ItemTouchHelper.UP or ItemTouchHelper.DOWN or
                        ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
                0
            ) {
                override fun onMove(
                    recyclerView: RecyclerView,
                    viewHolder: RecyclerView.ViewHolder,
                    target: RecyclerView.ViewHolder
                ): Boolean {
                    val from = viewHolder.bindingAdapterPosition
                    val to = target.bindingAdapterPosition
                    if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) {
                        return false
                    }
                    selectedAdapter.moveItem(from, to)
                    adapter.moveSelected(from, to)
                    return true
                }

                override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit
            }).attachToRecyclerView(binding.multiPickerSelectedList)
        }

        updateSelectedApps(adapter.selectedApps())

        binding.multiPickerClose.setOnClickListener { dismiss() }
        binding.multiPickerSearchToggle.setOnClickListener { showSearch() }
        binding.multiPickerGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    binding.multiPickerSearch.clearFocus()
                    hideKeyboard()
                }
            }
        })
        binding.multiPickerCancel.setOnClickListener { dismiss() }
        binding.multiPickerClear.setOnClickListener { adapter.clear() }
        binding.multiPickerConfirm.setOnClickListener {
            val selectedPackages = adapter.selectedApps().map { it.packageName }
            AppLog.logI("MultiAppPickerDialog 用户确认选择 ${selectedPackages.size} 个应用：$selectedPackages")
            onConfirm(selectedPackages)
            dismiss()
        }
        binding.multiPickerSearch.doAfterTextChanged { query ->
            adapter.filter(query?.toString().orEmpty())
        }
        setOnDismissListener { hideKeyboard() }
    }

    private fun showSearch() {
        val titleParams = binding.multiPickerTitle.layoutParams as LinearLayout.LayoutParams
        titleParams.width = LinearLayout.LayoutParams.WRAP_CONTENT
        titleParams.weight = 0f
        binding.multiPickerTitle.layoutParams = titleParams
        binding.multiPickerSearchToggle.visibility = View.GONE
        binding.multiPickerSearch.visibility = View.VISIBLE
        binding.multiPickerSearch.requestFocus()
        binding.multiPickerSearch.post {
            val inputMethodManager =
                context.getSystemService(InputMethodManager::class.java) ?: return@post
            inputMethodManager.showSoftInput(
                binding.multiPickerSearch,
                InputMethodManager.SHOW_IMPLICIT
            )
        }
    }

    private fun hideKeyboard() {
        val inputMethodManager =
            context.getSystemService(InputMethodManager::class.java) ?: return
        inputMethodManager.hideSoftInputFromWindow(binding.multiPickerSearch.windowToken, 0)
    }

    private fun updateSelectedApps(selected: List<AppInfo>) {
        val countText = if (quickLaunchMode) {
            context.getString(
                R.string.shortcut_selected_count,
                selected.size,
                maxSelection
            )
        } else {
            context.getString(R.string.shortcut_selected_count_plain, selected.size)
        }
        val prefix = if (quickLaunchMode) summaryPrefix else null
        binding.multiPickerSelectedCount.text = if (prefix.isNullOrEmpty()) {
            countText
        } else {
            "$prefix · $countText"
        }
        selectedAdapter.submit(selected)
        val empty = selected.isEmpty()
        binding.multiPickerSelectedList.visibility = if (empty) View.GONE else View.VISIBLE
        binding.multiPickerSelectedEmpty.visibility = if (empty) View.VISIBLE else View.GONE
    }
}

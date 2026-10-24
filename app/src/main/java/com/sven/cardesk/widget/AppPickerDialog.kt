package com.sven.cardesk.widget

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.data.AppAdapter
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.databinding.DialogAppPickerBinding

/**
 * Searchable, alphabetically sorted app picker shared by the window and dock entries.
 * It reuses the same AppAdapter / item layout as the full app drawer.
 */
class AppPickerDialog(
    context: Context,
    initialApps: List<AppInfo>,
    private val onSelected: (AppInfo) -> Boolean
) : Dialog(context) {

    private var apps: List<AppInfo> = initialApps
    private val binding = DialogAppPickerBinding.inflate(LayoutInflater.from(context))
    private val adapter = AppAdapter { app ->
        if (onSelected(app)) dismiss()
    }

    /**
     * Replaces the list after a background refresh so apps installed while the dialog is open
     * become selectable without closing / reopening it.
     */
    fun submitApps(newApps: List<AppInfo>) {
        if (newApps.isEmpty()) return
        apps = newApps
        applyFilter(binding.appPickerSearch.text?.toString().orEmpty())
    }

    private fun applyFilter(query: String) {
        val filtered = if (query.isBlank()) {
            apps
        } else {
            apps.filter { it.label.contains(query, ignoreCase = true) }
        }
        adapter.submitList(filtered)
        binding.appPickerEmpty.visibility =
            if (filtered.isEmpty()) View.VISIBLE else View.GONE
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
            setLayout(
                (metrics.widthPixels * 0.72f).toInt(),
                (metrics.heightPixels * 0.75f).toInt()
            )
        }
        setCanceledOnTouchOutside(true)
        binding.root.setOnClickListener { }

        val columns = ((context.resources.configuration.screenWidthDp * 0.72f) / 100f)
            .toInt()
            .coerceIn(4, 8)
        binding.appPickerGrid.layoutManager = GridLayoutManager(context, columns)
        binding.appPickerGrid.adapter = adapter
        applyFilter("")

        binding.appPickerClose.setOnClickListener { dismiss() }
        binding.appPickerSearchToggle.setOnClickListener { showSearch() }
        binding.appPickerGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    binding.appPickerSearch.clearFocus()
                    hideKeyboard()
                    collapseSearchIfEmpty()
                }
            }
        })
        binding.appPickerSearch.doAfterTextChanged { query ->
            applyFilter(query?.toString().orEmpty())
        }
        binding.appPickerSearch.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                hideKeyboard()
                collapseSearchIfEmpty()
            }
        }
        setOnDismissListener { hideKeyboard() }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN &&
            binding.appPickerSearch.visibility == View.VISIBLE &&
            !isTouchInsideSearch(event)
        ) {
            binding.appPickerSearch.clearFocus()
            hideKeyboard()
            collapseSearchIfEmpty()
        }
        return super.dispatchTouchEvent(event)
    }

    private fun isTouchInsideSearch(event: MotionEvent): Boolean {
        val location = IntArray(2)
        binding.appPickerSearch.getLocationOnScreen(location)
        val left = location[0]
        val top = location[1]
        return event.rawX >= left &&
                event.rawX <= left + binding.appPickerSearch.width &&
                event.rawY >= top &&
                event.rawY <= top + binding.appPickerSearch.height
    }

    private fun collapseSearchIfEmpty() {
        if (!binding.appPickerSearch.text.isNullOrBlank()) return
        binding.appPickerSearch.setText("")
        binding.appPickerSearch.visibility = View.GONE
        binding.appPickerSearchToggle.visibility = View.VISIBLE
        val titleParams = binding.appPickerTitle.layoutParams as LinearLayout.LayoutParams
        titleParams.width = 0
        titleParams.weight = 1f
        binding.appPickerTitle.layoutParams = titleParams
    }

    private fun showSearch() {
        val titleParams = binding.appPickerTitle.layoutParams as LinearLayout.LayoutParams
        titleParams.width = LinearLayout.LayoutParams.WRAP_CONTENT
        titleParams.weight = 0f
        binding.appPickerTitle.layoutParams = titleParams
        binding.appPickerSearchToggle.visibility = View.GONE
        binding.appPickerSearch.visibility = View.VISIBLE
        binding.appPickerSearch.requestFocus()
        binding.appPickerSearch.post {
            val inputMethodManager =
                context.getSystemService(InputMethodManager::class.java) ?: return@post
            inputMethodManager.showSoftInput(
                binding.appPickerSearch,
                InputMethodManager.SHOW_IMPLICIT
            )
        }
    }

    private fun hideKeyboard() {
        val inputMethodManager =
            context.getSystemService(InputMethodManager::class.java) ?: return
        inputMethodManager.hideSoftInputFromWindow(binding.appPickerSearch.windowToken, 0)
    }
}

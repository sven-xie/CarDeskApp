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
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.data.AppAdapter
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.databinding.DialogAppPickerBinding

/**
 * Searchable, alphabetically sorted app picker used by the shortcut-app settings.
 * It reuses the same AppAdapter / item layout as the full app drawer.
 */
class AppPickerDialog(
    context: Context,
    private val apps: List<AppInfo>,
    private val onSelected: (AppInfo) -> Unit
) : Dialog(context) {

    private val binding = DialogAppPickerBinding.inflate(LayoutInflater.from(context))
    private val adapter = AppAdapter { app ->
        onSelected(app)
        dismiss()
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

        val columns = ((context.resources.configuration.screenWidthDp * 0.72f) / 110f)
            .toInt()
            .coerceIn(4, 8)
        binding.appPickerGrid.layoutManager = GridLayoutManager(context, columns)
        binding.appPickerGrid.adapter = adapter
        adapter.submitList(apps)

        binding.appPickerClose.setOnClickListener { dismiss() }
        binding.appPickerSearchToggle.setOnClickListener { showSearch() }
        binding.appPickerGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    binding.appPickerSearch.clearFocus()
                    hideKeyboard()
                }
            }
        })
        binding.appPickerSearch.doAfterTextChanged { query ->
            val filtered = if (query.isNullOrBlank()) {
                apps
            } else {
                apps.filter { it.label.contains(query.toString(), ignoreCase = true) }
            }
            adapter.submitList(filtered)
            binding.appPickerEmpty.visibility =
                if (filtered.isEmpty()) View.VISIBLE else View.GONE
        }
        setOnDismissListener { hideKeyboard() }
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

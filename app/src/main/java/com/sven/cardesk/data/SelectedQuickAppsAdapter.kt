package com.sven.cardesk.data

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.databinding.ItemSelectedQuickAppBinding
import com.sven.cardesk.utils.IconUtils

/**
 * 快捷启动选择弹窗中“已选择应用”横向列表。
 * 只负责展示当前已选应用，顺序变化由外层 ItemTouchHelper 驱动。
 */
class SelectedQuickAppsAdapter : RecyclerView.Adapter<SelectedQuickAppsAdapter.ViewHolder>() {

    private val items = mutableListOf<AppInfo>()

    fun submit(apps: List<AppInfo>) {
        items.clear()
        items.addAll(apps)
        notifyDataSetChanged()
    }

    fun moveItem(from: Int, to: Int) {
        if (from !in items.indices || to !in items.indices) return
        val moved = items.removeAt(from)
        items.add(to, moved)
        notifyItemMoved(from, to)
    }

    fun currentItems(): List<AppInfo> = items.toList()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemSelectedQuickAppBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    inner class ViewHolder(
        private val binding: ItemSelectedQuickAppBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(app: AppInfo) {
            binding.selectedQuickAppIcon.setImageDrawable(
                IconUtils.roundedForDisplay(binding.selectedQuickAppIcon.context, app.icon)
            )
            binding.selectedQuickAppName.text = app.label
            binding.root.contentDescription = app.label
        }
    }
}

package com.sven.cardesk.data

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.databinding.ItemShortcutAppBinding
import com.sven.cardesk.utils.IconUtils

class ShortcutAppsAdapter(
    private val onChoose: () -> Unit
) : RecyclerView.Adapter<ShortcutAppsAdapter.ViewHolder>() {

    private val items = MutableList<AppInfo?>(DesktopPreferences.QUICK_LAUNCH_APP_COUNT) { null }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemShortcutAppBinding.inflate(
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

    fun submit(slots: List<AppInfo?>) {
        items.clear()
        items.addAll((0 until DesktopPreferences.QUICK_LAUNCH_APP_COUNT).map { slots.getOrNull(it) })
        notifyDataSetChanged()
    }

    fun moveItem(from: Int, to: Int) {
        if (from !in items.indices || to !in items.indices) return
        val moved = items.removeAt(from)
        items.add(to, moved)
        notifyItemMoved(from, to)
    }

    fun currentItems(): List<AppInfo?> = items.toList()

    inner class ViewHolder(
        private val binding: ItemShortcutAppBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(app: AppInfo?) {
            if (app != null) {
                binding.shortcutAppIcon.setImageDrawable(
                    IconUtils.roundedForDisplay(binding.shortcutAppIcon.context, app.icon)
                )
                binding.shortcutAppIcon.imageTintList = null
                binding.shortcutAppName.text = app.label
                binding.root.contentDescription = app.label
            } else {
                binding.shortcutAppIcon.setImageResource(R.drawable.ic_apps)
                binding.shortcutAppIcon.imageTintList =
                    ContextCompat.getColorStateList(binding.root.context, R.color.text_tertiary)
                binding.shortcutAppName.text =
                    binding.root.context.getString(R.string.shortcut_empty)
                binding.root.contentDescription =
                    binding.root.context.getString(R.string.shortcut_empty)
            }
            binding.root.setOnClickListener { onChoose() }
        }
    }
}

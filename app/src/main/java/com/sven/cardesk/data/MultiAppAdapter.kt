package com.sven.cardesk.data

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.databinding.ItemAppMultiBinding
import com.sven.cardesk.utils.IconUtils

class MultiAppAdapter(
    initialApps: List<AppInfo>,
    initialSelected: List<String>,
    private val onMaxReached: () -> Unit,
    private val onSelectionChanged: (List<AppInfo>) -> Unit,
    private val maxSelection: Int = 3
) : RecyclerView.Adapter<MultiAppAdapter.ViewHolder>() {

    private var apps: List<AppInfo> = initialApps
    private var filteredApps: List<AppInfo> = apps
    private var currentQuery = ""
    private val selectedPackages = initialSelected
        .filter { packageName -> apps.any { it.packageName == packageName } }
        .distinct()
        .take(maxSelection)
        .toMutableList()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemAppMultiBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun getItemCount(): Int = filteredApps.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(filteredApps[position])
    }

    fun filter(query: String) {
        currentQuery = query
        filteredApps = if (query.isBlank()) {
            apps
        } else {
            apps.filter { it.label.contains(query, ignoreCase = true) }
        }
        notifyDataSetChanged()
    }

    fun updateApps(newApps: List<AppInfo>) {
        apps = newApps
        selectedPackages.retainAll(newApps.mapTo(HashSet()) { it.packageName })
        filter(currentQuery)
        onSelectionChanged(selectedApps())
    }

    fun clear() {
        selectedPackages.clear()
        notifyDataSetChanged()
        onSelectionChanged(selectedApps())
    }

    fun selectedApps(): List<AppInfo> = selectedPackages.mapNotNull { packageName ->
        apps.firstOrNull { it.packageName == packageName }
    }

    inner class ViewHolder(
        private val binding: ItemAppMultiBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(app: AppInfo) {
            binding.multiAppIcon.setImageDrawable(IconUtils.roundedForDisplay(binding.multiAppIcon.context, app.icon))
            binding.multiAppName.text = app.label
            val selected = app.packageName in selectedPackages
            binding.root.isSelected = selected
            binding.root.contentDescription = app.label
            binding.root.setOnClickListener {
                val position = bindingAdapterPosition
                if (position == RecyclerView.NO_POSITION) return@setOnClickListener
                if (app.packageName in selectedPackages) {
                    selectedPackages.remove(app.packageName)
                } else if (selectedPackages.size >= maxSelection) {
                    onMaxReached()
                    return@setOnClickListener
                } else {
                    selectedPackages.add(app.packageName)
                }
                notifyItemChanged(position)
                onSelectionChanged(selectedApps())
            }
        }
    }
}

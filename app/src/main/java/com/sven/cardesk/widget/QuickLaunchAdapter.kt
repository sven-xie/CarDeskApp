package com.sven.cardesk.widget

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.databinding.ItemQuickLaunchBinding
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.IconUtils

class QuickLaunchAdapter(
    private val onClick: (AppInfo) -> Unit
) : RecyclerView.Adapter<QuickLaunchAdapter.ViewHolder>() {

    private var apps: List<AppInfo> = emptyList()
    private var iconSize = DisplayUtils.dip2px(40f)
    private var itemWidth = DisplayUtils.dip2px(52f)
    private var itemPadding = DisplayUtils.dip2px(6f)
    private var gap = DisplayUtils.dip2px(10f)

    fun submit(newApps: List<AppInfo>) {
        apps = newApps
        notifyDataSetChanged()
    }

    fun updateMetrics(iconSizePx: Int, itemWidthPx: Int, itemPaddingPx: Int, gapPx: Int) {
        if (iconSize == iconSizePx && itemWidth == itemWidthPx &&
            itemPadding == itemPaddingPx && gap == gapPx
        ) {
            return
        }
        iconSize = iconSizePx
        itemWidth = itemWidthPx
        itemPadding = itemPaddingPx
        gap = gapPx
        notifyItemRangeChanged(0, itemCount)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemQuickLaunchBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun getItemCount(): Int = apps.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val app = apps[position]
        val item = holder.binding
        item.quickLaunchIcon.setImageDrawable(
            IconUtils.roundedForDisplay(
                item.quickLaunchIcon.context,
                app.icon
            )
        )
        item.quickLaunchIcon.layoutParams = item.quickLaunchIcon.layoutParams.apply {
            width = iconSize
            height = iconSize
        }
        item.quickLaunchIcon.scaleType = ImageView.ScaleType.FIT_CENTER
        item.quickLaunchLabel.text = app.label
        item.root.setPadding(
            itemPadding,
            DisplayUtils.dip2px(2f),
            itemPadding,
            DisplayUtils.dip2px(2f)
        )
        item.root.layoutParams = (item.root.layoutParams as? RecyclerView.LayoutParams
            ?: RecyclerView.LayoutParams(itemWidth, ViewGroup.LayoutParams.WRAP_CONTENT)).apply {
            width = itemWidth
            height = ViewGroup.LayoutParams.WRAP_CONTENT
            marginStart = if (position == 0) 0 else gap
        }
        item.root.setOnClickListener { onClick(app) }
    }

    class ViewHolder(val binding: ItemQuickLaunchBinding) :
        RecyclerView.ViewHolder(binding.root)
}

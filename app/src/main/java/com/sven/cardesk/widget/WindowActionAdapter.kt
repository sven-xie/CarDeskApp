package com.sven.cardesk.widget

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.databinding.ItemWindowActionBinding

class WindowActionAdapter(
    private val actions: List<WindowAction>,
    private val onAction: (WindowAction) -> Unit
) : RecyclerView.Adapter<WindowActionAdapter.ViewHolder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemWindowActionBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(actions[position], onAction)
    }

    override fun getItemCount(): Int = actions.size

    class ViewHolder(private val binding: ItemWindowActionBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(action: WindowAction, onAction: (WindowAction) -> Unit) {
            val context = binding.root.context
            binding.windowActionCircle.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(context, action.iconColorRes)
            )
            binding.windowActionIcon.setImageResource(action.iconRes)
            binding.windowActionLabel.text = action.label
            binding.root.setOnClickListener { onAction(action) }
        }
    }
}

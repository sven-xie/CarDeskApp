package com.sven.cardesk.member

import android.graphics.Paint
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.R
import com.sven.cardesk.databinding.ItemMemberPriceBinding

class MemberPriceAdapter(
    private val prices: List<MemberPrice>,
    initialSelectedIndex: Int = 0,
    private val onSelect: (MemberPrice) -> Unit
) : RecyclerView.Adapter<MemberPriceAdapter.PriceViewHolder>() {

    private var selectedIndex: Int =
        initialSelectedIndex.coerceIn(0, (prices.size - 1).coerceAtLeast(0))

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PriceViewHolder {
        val binding = ItemMemberPriceBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return PriceViewHolder(binding)
    }

    override fun onBindViewHolder(holder: PriceViewHolder, position: Int) {
        holder.bind(prices[position], position == selectedIndex)
    }

    override fun getItemCount(): Int = prices.size

    inner class PriceViewHolder(
        private val binding: ItemMemberPriceBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(price: MemberPrice, selected: Boolean) {
            val context = binding.root.context
            val oldPrice = price.oldPrice.orEmpty()
            if (oldPrice.isBlank()) {
                binding.memberPriceOld.visibility = android.view.View.GONE
            } else {
                binding.memberPriceOld.visibility = android.view.View.VISIBLE
                binding.memberPriceOld.text = "¥$oldPrice"
                binding.memberPriceOld.paintFlags =
                    binding.memberPriceOld.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            }
            binding.memberPriceValue.text = "¥${price.price.orEmpty()}"
            binding.memberPriceTitle.text = MemberStore.priceTitle(context, price)

            binding.root.strokeColor = ContextCompat.getColor(
                context,
                if (selected) R.color.accent_blue else R.color.card_stroke
            )
            binding.root.strokeWidth =
                ((if (selected) 2 else 1) * context.resources.displayMetrics.density).toInt()
            binding.root.setCardBackgroundColor(
                ContextCompat.getColor(
                    context,
                    if (selected) R.color.member_price_selected_bg else R.color.card_surface
                )
            )

            binding.root.setOnClickListener {
                val position = bindingAdapterPosition
                if (position == RecyclerView.NO_POSITION || position == selectedIndex) {
                    return@setOnClickListener
                }
                val old = selectedIndex
                selectedIndex = position
                notifyItemChanged(old)
                notifyItemChanged(selectedIndex)
                onSelect(prices[selectedIndex])
            }
        }
    }
}

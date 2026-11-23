package com.sven.cardesk.member

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.RecyclerView
import com.sven.cardesk.databinding.ItemMemberBenefitBinding

/** 会员权益卡片数据。 */
data class MemberBenefit(
    val title: String,
    val description: String,
    val iconRes: Int,
    val tintRes: Int
)

/** 会员权益瀑布流适配器。 */
class MemberBenefitAdapter(
    private val benefits: List<MemberBenefit>
) : RecyclerView.Adapter<MemberBenefitAdapter.BenefitViewHolder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BenefitViewHolder {
        val binding = ItemMemberBenefitBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return BenefitViewHolder(binding)
    }

    override fun onBindViewHolder(holder: BenefitViewHolder, position: Int) {
        holder.bind(benefits[position])
    }

    override fun getItemCount(): Int = benefits.size

    class BenefitViewHolder(
        private val binding: ItemMemberBenefitBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(benefit: MemberBenefit) {
            val context = binding.root.context
            binding.memberBenefitIcon.setImageResource(benefit.iconRes)
            ImageViewCompat.setImageTintList(
                binding.memberBenefitIcon,
                ColorStateList.valueOf(ContextCompat.getColor(context, benefit.tintRes))
            )
            binding.memberBenefitTitle.text = benefit.title
            binding.memberBenefitDesc.text = benefit.description
        }
    }
}

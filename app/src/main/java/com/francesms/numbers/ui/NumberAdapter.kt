package com.francesms.numbers.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.francesms.numbers.R
import com.francesms.numbers.data.FrenchNumber
import com.francesms.numbers.databinding.ItemNumberBinding

class NumberAdapter(
    private val onOpenInbox: (FrenchNumber) -> Unit,
    private val onQuickCopy: (FrenchNumber) -> Unit
) : RecyclerView.Adapter<NumberAdapter.Holder>() {

    private var items: List<FrenchNumber> = emptyList()

    fun submit(newItems: List<FrenchNumber>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val b = ItemNumberBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(b)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(private val b: ItemNumberBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: FrenchNumber) {
            val ctx = b.root.context
            b.tvProviderBadge.text = item.provider
            b.tvSimType.text = "${item.flagEmoji} معتمد (${item.dialCode}) ✅"
            b.tvPhoneFormatted.text = item.formattedDisplay
            b.tvNumberHint.text = item.statusHint
            b.btnQuickCopy.text = "نسخ بدون ${item.dialCode}"

            b.cardNumber.strokeColor = ContextCompat.getColor(
                ctx,
                if (item.isRecentlyActive) R.color.emerald_accent else R.color.stroke_subtle
            )
            b.cardNumber.strokeWidth = if (item.isRecentlyActive) 3 else 2

            b.btnOpenInbox.setOnClickListener { onOpenInbox(item) }
            b.cardNumber.setOnClickListener { onOpenInbox(item) }
            b.btnQuickCopy.setOnClickListener { onQuickCopy(item) }
        }
    }
}

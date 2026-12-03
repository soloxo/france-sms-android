package com.francesms.numbers.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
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
            b.tvProviderBadge.text = item.provider
            b.tvSimType.text = if (item.isMobileRange) "🇫🇷 شريحة موبايل (+33)" else "🇫🇷 رقم فرنسي (+33)"
            b.tvPhoneFormatted.text = item.formattedDisplay
            b.tvNumberHint.text = item.statusHint

            b.btnOpenInbox.setOnClickListener { onOpenInbox(item) }
            b.cardNumber.setOnClickListener { onOpenInbox(item) }
            b.btnQuickCopy.setOnClickListener { onQuickCopy(item) }
        }
    }
}

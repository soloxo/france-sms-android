package com.francesms.numbers.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.francesms.numbers.R
import com.francesms.numbers.data.SmsMessageItem
import com.francesms.numbers.databinding.ItemSmsBinding

class SmsAdapter(
    private val onCopyCode: (String) -> Unit,
    private val onCopyMessage: (String) -> Unit
) : RecyclerView.Adapter<SmsAdapter.Holder>() {

    private var items: List<SmsMessageItem> = emptyList()

    fun submit(newItems: List<SmsMessageItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val b = ItemSmsBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(b)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(private val b: ItemSmsBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: SmsMessageItem) {
            val ctx = b.root.context
            b.tvSender.text = item.sender
            b.tvSmsTime.text = item.relativeTime
            b.tvSmsBody.text = item.body

            if (item.isNewArrival) {
                b.tvNewTag.visibility = View.VISIBLE
                b.cardSmsItem.setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.bg_new_sms))
                b.cardSmsItem.strokeColor = ContextCompat.getColor(ctx, R.color.emerald_accent)
                b.cardSmsItem.strokeWidth = 3
            } else {
                b.tvNewTag.visibility = View.GONE
                b.cardSmsItem.setCardBackgroundColor(ContextCompat.getColor(ctx, R.color.bg_card))
                b.cardSmsItem.strokeColor = ContextCompat.getColor(ctx, R.color.stroke_subtle)
                b.cardSmsItem.strokeWidth = 2
            }

            if (!item.extractedCode.isNullOrBlank()) {
                b.btnCopyOtp.visibility = View.VISIBLE
                b.btnCopyOtp.text = "نسخ الكود: ${item.extractedCode}"
                b.btnCopyOtp.setOnClickListener { onCopyCode(item.extractedCode) }
            } else {
                b.btnCopyOtp.visibility = View.GONE
            }

            b.cardSmsItem.setOnClickListener { onCopyMessage(item.body) }
        }
    }
}

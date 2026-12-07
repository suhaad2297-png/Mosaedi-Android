package com.mosaedi.assistant

import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

class MessageAdapter(
    private val onAssistantClick: (ChatMessage) -> Unit,
    private val onLongClick: (ChatMessage) -> Unit
) : RecyclerView.Adapter<MessageAdapter.VH>() {

    private val items = ArrayList<ChatMessage>()

    fun submit(list: List<ChatMessage>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun add(message: ChatMessage): Int {
        items.add(message)
        notifyItemInserted(items.size - 1)
        return items.size - 1
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_message, parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val m = items[position]
        val ctx = holder.itemView.context
        // في RTL: START = اليمين (رسائلك)، END = اليسار (رد المساعد)
        val gravity = if (m.isUser) Gravity.START else Gravity.END
        holder.caption.layoutParams = (holder.caption.layoutParams as LinearLayout.LayoutParams).apply { this.gravity = gravity }
        holder.bubble.layoutParams = (holder.bubble.layoutParams as LinearLayout.LayoutParams).apply { this.gravity = gravity }

        holder.bubble.text = m.content
        holder.caption.text = ctx.getString(
            when {
                m.isUser -> R.string.caption_user
                m.isLocal -> R.string.caption_local
                else -> R.string.caption_ai
            }
        )
        when {
            m.isUser -> {
                holder.bubble.setBackgroundResource(R.drawable.bg_bubble_user)
                holder.bubble.setTextColor(ContextCompat.getColor(ctx, R.color.bubble_user_text))
            }
            m.isLocal -> {
                holder.bubble.setBackgroundResource(R.drawable.bg_bubble_local)
                holder.bubble.setTextColor(ContextCompat.getColor(ctx, R.color.mosaedi_text))
            }
            else -> {
                holder.bubble.setBackgroundResource(R.drawable.bg_bubble_ai)
                holder.bubble.setTextColor(ContextCompat.getColor(ctx, R.color.mosaedi_text))
            }
        }
        holder.bubble.setOnClickListener(if (m.isUser) null else View.OnClickListener { onAssistantClick(m) })
        holder.bubble.isClickable = !m.isUser
        holder.bubble.setOnLongClickListener { onLongClick(m); true }
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val caption: TextView = view.findViewById(R.id.caption)
        val bubble: TextView = view.findViewById(R.id.bubble)
    }
}

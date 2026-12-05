package com.yk.browser.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.yk.browser.R

/** One row of the search page: a recent search, the typed text, or a live suggestion. */
data class SuggestionItem(
    val text: String,
    val isRecent: Boolean,
    val isTyped: Boolean = false
)

class SuggestionAdapter(
    private val onPick: (String) -> Unit,
    private val onFill: (String) -> Unit,
    private val onRemove: (String) -> Unit
) : RecyclerView.Adapter<SuggestionAdapter.VH>() {

    private var items: List<SuggestionItem> = emptyList()

    /** Incognito search page is always dark, so its rows use light text. */
    var incognito: Boolean = false

    fun submit(list: List<SuggestionItem>) {
        items = list
        notifyDataSetChanged()
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val icon: ImageView = v.findViewById(R.id.sugIcon)
        val text: TextView = v.findViewById(R.id.sugText)
        val fill: ImageButton = v.findViewById(R.id.sugFill)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_suggestion, parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.text.text = item.text
        val ctx = holder.itemView.context
        val main = if (incognito) Color.parseColor("#E8EAED")
        else ContextCompat.getColor(ctx, R.color.browser_text_primary)
        val sub = if (incognito) Color.parseColor("#9AA0A6")
        else ContextCompat.getColor(ctx, R.color.browser_text_secondary)
        holder.text.setTextColor(main)
        holder.icon.setColorFilter(sub)
        holder.fill.setColorFilter(sub)
        holder.icon.setImageResource(if (item.isRecent) R.drawable.ic_history else R.drawable.ic_search)
        holder.fill.visibility = if (item.isTyped) View.INVISIBLE else View.VISIBLE
        holder.fill.setOnClickListener { onFill(item.text) }
        holder.itemView.setOnClickListener { onPick(item.text) }
        if (item.isRecent) {
            holder.itemView.setOnLongClickListener { onRemove(item.text); true }
        } else {
            holder.itemView.setOnLongClickListener(null)
            holder.itemView.isLongClickable = false
        }
    }
}

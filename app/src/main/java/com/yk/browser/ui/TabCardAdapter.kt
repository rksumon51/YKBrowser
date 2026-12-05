package com.yk.browser.ui

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.yk.browser.R

/** One card in the full-screen tab switcher grid. */
data class TabCardData(
    val index: Int,
    val title: String,
    val url: String,
    val favicon: Bitmap?,
    val letter: String,
    val thumb: Bitmap?,
    val isCurrent: Boolean
)

class TabCardAdapter(
    private val onOpen: (Int) -> Unit,
    private val onClose: (Int) -> Unit
) : RecyclerView.Adapter<TabCardAdapter.Holder>() {

    private val items = mutableListOf<TabCardData>()

    fun submit(list: List<TabCardData>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val thumb: ImageView = view.findViewById(R.id.tabCardThumb)
        val favicon: ImageView = view.findViewById(R.id.tabCardFavicon)
        val letter: TextView = view.findViewById(R.id.tabCardLetter)
        val title: TextView = view.findViewById(R.id.tabCardTitle)
        val close: ImageButton = view.findViewById(R.id.tabCardClose)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_tab_card, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val data = items[position]
        holder.title.text = data.title
        // Current tab: 2dp primary border; others: 1dp divider border.
        holder.itemView.setBackgroundResource(
            if (data.isCurrent) R.drawable.bg_tab_card_active else R.drawable.bg_tab_card
        )
        if (data.favicon != null) {
            holder.favicon.setImageBitmap(data.favicon)
            holder.favicon.visibility = View.VISIBLE
            holder.letter.visibility = View.GONE
        } else {
            holder.letter.text = data.letter
            FaviconLoader.applyPlaceholder(holder.itemView.context, holder.letter, data.url)
            holder.letter.visibility = View.VISIBLE
            holder.favicon.visibility = View.GONE
        }
        if (data.thumb != null) {
            holder.thumb.setImageBitmap(data.thumb)
            holder.thumb.scaleType = ImageView.ScaleType.CENTER_CROP
        } else {
            holder.thumb.setImageDrawable(null)
            holder.thumb.scaleType = ImageView.ScaleType.CENTER_CROP
        }
        holder.close.setOnClickListener { onClose(data.index) }
        holder.itemView.setOnClickListener { onOpen(data.index) }
    }
}

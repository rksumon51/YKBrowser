package com.yk.browser.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.yk.browser.R
import com.yk.browser.data.Bookmark
import kotlinx.coroutines.CoroutineScope

class BookmarksAdapter(
    private val scope: CoroutineScope,
    private val onOpen: (Bookmark) -> Unit,
    private val onEdit: (Bookmark) -> Unit,
    private val onDelete: (Bookmark) -> Unit
) : RecyclerView.Adapter<BookmarksAdapter.Holder>() {

    private val items = mutableListOf<Bookmark>()
    private var allItems: List<Bookmark> = emptyList()
    private var query: String = ""

    fun submit(list: List<Bookmark>) {
        allItems = list
        rebuild()
    }

    fun filter(q: String) {
        query = q.trim()
        rebuild()
    }

    private fun rebuild() {
        val filtered = if (query.isEmpty()) allItems
        else allItems.filter {
            it.title.contains(query, ignoreCase = true) ||
                it.url.contains(query, ignoreCase = true)
        }
        items.clear()
        items.addAll(filtered)
        notifyDataSetChanged()
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val tvLetter: TextView = view.findViewById(R.id.tvLetter)
        val ivFavicon: ImageView = view.findViewById(R.id.ivFavicon)
        val tvTitle: TextView = view.findViewById(R.id.tvTitle)
        val tvUrl: TextView = view.findViewById(R.id.tvUrl)
        val btnMore: ImageButton = view.findViewById(R.id.btnMore)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_bookmark, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val bookmark = items[position]
        val host = FaviconLoader.hostOf(bookmark.url)
        holder.tvLetter.text = (bookmark.title.takeIf { it.isNotBlank() } ?: bookmark.url)
            .firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        FaviconLoader.applyPlaceholder(holder.itemView.context, holder.tvLetter, host)
        FaviconLoader.load(host, holder.ivFavicon, holder.tvLetter, scope)
        holder.tvTitle.text = bookmark.title.ifEmpty { bookmark.url }
        holder.tvUrl.text = host
        holder.itemView.setOnClickListener { onOpen(bookmark) }
        val showMenu = {
            PopupMenu(holder.itemView.context, holder.btnMore).apply {
                menu.add("সম্পাদনা")
                menu.add("মুছুন")
                setOnMenuItemClickListener { item ->
                    when (item.title) {
                        "সম্পাদনা" -> onEdit(bookmark)
                        "মুছুন" -> onDelete(bookmark)
                    }
                    true
                }
            }.show()
        }
        holder.btnMore.setOnClickListener { showMenu() }
        holder.itemView.setOnLongClickListener { showMenu(); true }
    }
}

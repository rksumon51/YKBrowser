package com.yk.browser.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.yk.browser.R
import com.yk.browser.data.HistoryEntry
import kotlinx.coroutines.CoroutineScope
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** History rows grouped under date headers ("আজ · শনিবার", "গতকাল", or a date). */
class HistoryAdapter(
    private val scope: CoroutineScope,
    private val onOpen: (HistoryEntry) -> Unit,
    private val onDelete: (HistoryEntry) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    sealed class Row {
        data class Header(val label: String) : Row()
        data class Entry(val entry: HistoryEntry) : Row()
    }

    private val rows = mutableListOf<Row>()
    private var allEntries: List<HistoryEntry> = emptyList()
    private var query: String = ""

    fun submit(list: List<HistoryEntry>) {
        allEntries = list
        rebuild()
    }

    fun filter(q: String) {
        query = q.trim()
        rebuild()
    }

    private fun rebuild() {
        val filtered = if (query.isEmpty()) allEntries
        else allEntries.filter {
            it.title.contains(query, ignoreCase = true) ||
                it.url.contains(query, ignoreCase = true)
        }
        rows.clear()
        var lastHeader: String? = null
        for (entry in filtered) {
            val header = dateHeader(entry.visitedAt)
            if (header != lastHeader) {
                rows.add(Row.Header(header))
                lastHeader = header
            }
            rows.add(Row.Entry(entry))
        }
        notifyDataSetChanged()
    }

    /** "আজ · শনিবার" / "গতকাল" / "৫ ডিসেম্বর ২০২৬" style header for a timestamp. */
    private fun dateHeader(time: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = time }
        val today = Calendar.getInstance()
        val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        fun sameDay(a: Calendar, b: Calendar): Boolean =
            a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
                a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        return when {
            sameDay(cal, today) -> {
                val day = SimpleDateFormat("EEEE", Locale("bn")).format(Date(time))
                "আজ · $day"
            }
            sameDay(cal, yesterday) -> "গতকাল"
            else -> SimpleDateFormat("d MMMM yyyy", Locale("bn")).format(Date(time))
        }
    }

    inner class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvHeader: TextView = view.findViewById(R.id.tvHeader)
    }

    inner class EntryHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvLetter: TextView = view.findViewById(R.id.tvLetter)
        val ivFavicon: ImageView = view.findViewById(R.id.ivFavicon)
        val tvTitle: TextView = view.findViewById(R.id.tvTitle)
        val tvUrl: TextView = view.findViewById(R.id.tvUrl)
        val btnDelete: ImageButton = view.findViewById(R.id.btnDelete)
    }

    override fun getItemViewType(position: Int): Int =
        if (rows[position] is Row.Header) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 0) {
            HeaderHolder(inflater.inflate(R.layout.item_history_header, parent, false))
        } else {
            EntryHolder(inflater.inflate(R.layout.item_history, parent, false))
        }
    }

    override fun getItemCount(): Int = rows.size

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.Header -> (holder as HeaderHolder).tvHeader.text = row.label
            is Row.Entry -> {
                val h = holder as EntryHolder
                val entry = row.entry
                val host = FaviconLoader.hostOf(entry.url)
                h.tvLetter.text = (entry.title.takeIf { it.isNotBlank() } ?: entry.url)
                    .firstOrNull()?.uppercaseChar()?.toString() ?: "?"
                FaviconLoader.applyPlaceholder(h.itemView.context, h.tvLetter, host)
                FaviconLoader.load(host, h.ivFavicon, h.tvLetter, scope)
                h.tvTitle.text = entry.title.ifEmpty { entry.url }
                h.tvUrl.text = host
                h.itemView.setOnClickListener { onOpen(entry) }
                h.btnDelete.setOnClickListener { onDelete(entry) }
            }
        }
    }
}

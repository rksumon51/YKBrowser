package com.yk.browser.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.yk.browser.R
import com.yk.browser.download.DownloadEngine
import com.yk.browser.download.DownloadEntity
import com.yk.browser.download.DownloadStatus

/** One row in the Downloads list (backed by the custom engine's Room DB). */
data class DownloadItem(
    val id: Long,
    val title: String,
    val status: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val mimeType: String,
    val url: String,
    val fileUri: String?,
    val filePath: String?,
    val error: String?,
    /** "FILE" or "HLS" (HLS totals are estimates — shown with ~). */
    val kind: String = "FILE",
    var liveSpeed: Long = 0,
    var liveEta: Long = -1
) {
    fun toEntity(): DownloadEntity = DownloadEntity(
        id = id, url = url, fileName = title, mimeType = mimeType,
        totalBytes = totalBytes, downloadedBytes = downloadedBytes,
        status = status, fileUri = fileUri, filePath = filePath, errorMessage = error,
        kind = kind
    )
}

class DownloadAdapter(
    private val onOpen: (DownloadItem) -> Unit,
    private val onPause: (DownloadItem) -> Unit,
    private val onResume: (DownloadItem) -> Unit,
    private val onRetry: (DownloadItem) -> Unit,
    private val onCancel: (DownloadItem) -> Unit,
    private val onShare: (DownloadItem) -> Unit,
    private val onDelete: (DownloadItem) -> Unit,
    private val onCopyLink: (DownloadItem) -> Unit
) : RecyclerView.Adapter<DownloadAdapter.Holder>() {

    private val items = mutableListOf<DownloadItem>()
    private var allItems: List<DownloadItem> = emptyList()
    private var query: String = ""

    fun submit(list: List<DownloadItem>) {
        // Preserve live stats of running rows across Room emissions.
        val live = items.filter { it.status == DownloadStatus.RUNNING }
            .associateBy { it.id }
        allItems = list.map { item ->
            val prev = live[item.id]
            if (prev != null && item.status == DownloadStatus.RUNNING) {
                item.copy(liveSpeed = prev.liveSpeed, liveEta = prev.liveEta)
            } else item
        }
        rebuild()
    }

    fun filter(q: String) {
        query = q.trim()
        rebuild()
    }

    /** Refresh only the visible running rows with live speed/ETA (every 500 ms). */
    fun refreshLive() {
        for (i in items.indices) {
            val item = items[i]
            if (item.status != DownloadStatus.RUNNING) continue
            val stats = DownloadEngine.getLive(item.id) ?: continue
            item.liveSpeed = stats.speedBytesPerSec
            item.liveEta = stats.etaSeconds
            notifyItemChanged(i)
        }
    }

    private fun rebuild() {
        val filtered = if (query.isEmpty()) allItems
        else allItems.filter { it.title.contains(query, ignoreCase = true) }
        items.clear()
        items.addAll(filtered)
        notifyDataSetChanged()
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val fileIconBg: View = view.findViewById(R.id.fileIconBg)
        val ivFileIcon: ImageView = view.findViewById(R.id.ivFileIcon)
        val tvFileName: TextView = view.findViewById(R.id.tvFileName)
        val tvFileInfo: TextView = view.findViewById(R.id.tvFileInfo)
        val downloadProgress: LinearProgressIndicator = view.findViewById(R.id.downloadProgress)
        val btnCancel: ImageButton = view.findViewById(R.id.btnCancel)
        val btnMore: ImageButton = view.findViewById(R.id.btnMore)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_download, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val (iconRes, bgRes) = fileStyle(item)
        holder.ivFileIcon.setImageResource(iconRes)
        holder.fileIconBg.setBackgroundResource(bgRes)
        holder.tvFileName.text = item.title
        holder.tvFileInfo.text = infoText(item)
        val running = item.status == DownloadStatus.RUNNING ||
            item.status == DownloadStatus.QUEUED
        val paused = item.status == DownloadStatus.PAUSED ||
            item.status == DownloadStatus.PAUSED_NO_NETWORK
        val failed = item.status == DownloadStatus.FAILED
        val completed = item.status == DownloadStatus.COMPLETED
        if (running && item.totalBytes > 0) {
            holder.downloadProgress.visibility = View.VISIBLE
            holder.downloadProgress.progress =
                ((item.downloadedBytes * 100) / item.totalBytes).toInt().coerceIn(0, 100)
        } else {
            holder.downloadProgress.visibility = View.GONE
        }
        // Action button: pause while running, resume while paused, retry when failed.
        holder.btnCancel.visibility = View.VISIBLE
        when {
            running -> {
                holder.btnCancel.setImageResource(R.drawable.ic_pause)
                holder.btnCancel.setOnClickListener { onPause(item) }
            }
            paused -> {
                holder.btnCancel.setImageResource(R.drawable.ic_play)
                holder.btnCancel.setOnClickListener { onResume(item) }
            }
            failed -> {
                holder.btnCancel.setImageResource(R.drawable.ic_replay)
                holder.btnCancel.setOnClickListener { onRetry(item) }
            }
            else -> holder.btnCancel.visibility = View.GONE
        }
        holder.btnMore.visibility = View.VISIBLE
        holder.btnMore.setOnClickListener {
            PopupMenu(holder.itemView.context, holder.btnMore).apply {
                if (running) {
                    menu.add("বাতিল")
                    menu.add("লিংক কপি")
                } else if (completed) {
                    menu.add("খুলুন")
                    menu.add("শেয়ার")
                    menu.add("লিংক কপি")
                    menu.add("মুছুন")
                } else {
                    menu.add("লিংক কপি")
                    menu.add("মুছুন")
                }
                setOnMenuItemClickListener { menuItem ->
                    when (menuItem.title) {
                        "খুলুন" -> onOpen(item)
                        "শেয়ার" -> onShare(item)
                        "বাতিল" -> onCancel(item)
                        "লিংক কপি" -> onCopyLink(item)
                        "মুছুন" -> onDelete(item)
                    }
                    true
                }
            }.show()
        }
        holder.itemView.setOnClickListener {
            if (completed) onOpen(item)
        }
    }

    /** Icon + tinted box by file type (video / document / image / archive). */
    private fun fileStyle(item: DownloadItem): Pair<Int, Int> {
        val mime = item.mimeType
        val name = item.title.lowercase()
        return when {
            mime.startsWith("video/") || name.endsWith(".mp4") || name.endsWith(".mkv") ||
                name.endsWith(".webm") || name.endsWith(".mov") ->
                R.drawable.ic_file_video to R.drawable.bg_file_video
            mime.startsWith("image/") || name.endsWith(".jpg") || name.endsWith(".jpeg") ||
                name.endsWith(".png") || name.endsWith(".webp") || name.endsWith(".gif") ->
                R.drawable.ic_file_image to R.drawable.bg_file_image
            mime.startsWith("application/pdf") || mime.contains("word") ||
                mime.contains("document") || mime.startsWith("text/") ||
                name.endsWith(".pdf") || name.endsWith(".doc") || name.endsWith(".docx") ||
                name.endsWith(".txt") ->
                R.drawable.ic_file_doc to R.drawable.bg_file_doc
            else -> R.drawable.ic_file_zip to R.drawable.bg_file_zip
        }
    }

    private fun infoText(item: DownloadItem): String {
        // HLS totals are estimates (bandwidth x duration) — mark them with ~.
        val total = (if (item.kind == "HLS") "~" else "") + formatSizeBn(item.totalBytes)
        return when (item.status) {
            DownloadStatus.COMPLETED -> "$total · সম্পন্ন"
            DownloadStatus.FAILED -> (item.error?.takeIf { it.isNotBlank() } ?: "ব্যর্থ") + " · $total"
            DownloadStatus.PAUSED -> "${formatSizeBn(item.downloadedBytes)} / $total · থেমে আছে"
            DownloadStatus.PAUSED_NO_NETWORK -> "${formatSizeBn(item.downloadedBytes)} / $total · নেটওয়ার্ক নেই"
            DownloadStatus.QUEUED -> "অপেক্ষা করছে"
            DownloadStatus.RUNNING -> {
                val pct = if (item.totalBytes > 0) {
                    ((item.downloadedBytes * 100) / item.totalBytes).toInt()
                } else 0
                buildString {
                    append("${toBn(pct.toString())}% · ")
                    append(formatSizeBn(item.downloadedBytes))
                    if (item.totalBytes > 0) append(" / $total")
                    if (item.liveSpeed > 0) append(" · ${formatSizeBn(item.liveSpeed)}/s")
                    if (item.liveEta > 0) {
                        append(" · ")
                        append(
                            if (item.liveEta >= 60) "${toBn((item.liveEta / 60).toString())} মিনিট বাকি"
                            else "${toBn(item.liveEta.toString())} সেকেন্ড বাকি"
                        )
                    }
                }
            }
            else -> total
        }
    }

    companion object {
        fun formatSizeBn(bytes: Long): String {
            val (value, unit) = when {
                bytes >= 1024L * 1024L -> String.format("%.1f", bytes / (1024.0 * 1024.0)) to "MB"
                bytes >= 1024L -> String.format("%.0f", bytes / 1024.0) to "KB"
                bytes > 0 -> bytes.toString() to "B"
                else -> "0" to "B"
            }
            return "${toBn(value)} $unit"
        }

        fun toBn(s: String): String = s.map { c ->
            if (c in '0'..'9') "০১২৩৪৫৬৭৮৯"[c - '0'] else c
        }.joinToString("")
    }
}

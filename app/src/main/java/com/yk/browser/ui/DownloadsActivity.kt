package com.yk.browser.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yk.browser.R
import com.yk.browser.download.DownloadDatabase
import com.yk.browser.download.DownloadEngine
import com.yk.browser.download.DownloadNotifier
import com.yk.browser.download.DownloadPrefs
import com.yk.browser.download.DownloadStatus
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Downloads list, driven by the custom engine's Room Flow (no polling).
 *  Running rows refresh their live speed/ETA every 500 ms via DownloadEngine.getLive(). */
class DownloadsActivity : AppCompatActivity() {

    private lateinit var adapter: DownloadAdapter
    private lateinit var emptyState: LinearLayout
    private val liveHandler = Handler(Looper.getMainLooper())
    private var hasRunning = false

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* optional */ }

    private val liveRunnable = object : Runnable {
        override fun run() {
            adapter.refreshLive()
            if (hasRunning) liveHandler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_downloads)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        val recycler: RecyclerView = findViewById(R.id.recycler)
        emptyState = findViewById(R.id.emptyState)
        val searchField: View = findViewById(R.id.searchField)
        val searchInput: EditText = findViewById(R.id.searchInput)

        adapter = DownloadAdapter(
            onOpen = { item -> openFile(item) },
            onPause = { item ->
                DownloadEngine.pause(this, item.id)
                Toast.makeText(this, "ডাউনলোড থেমে গেছে", Toast.LENGTH_SHORT).show()
            },
            onResume = { item -> DownloadEngine.resume(this, item.id) },
            onRetry = { item -> DownloadEngine.retry(this, item.id) },
            onCancel = { item ->
                DownloadEngine.cancel(this, item.id)
                Toast.makeText(this, "ডাউনলোড বাতিল হয়েছে", Toast.LENGTH_SHORT).show()
            },
            onShare = { item -> shareFile(item) },
            onDelete = { item -> askDelete(item) },
            onCopyLink = { item ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("link", item.url))
                Toast.makeText(this, "লিংক কপি হয়েছে", Toast.LENGTH_SHORT).show()
            }
        )
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        findViewById<ImageButton>(R.id.btnSearch).setOnClickListener {
            searchField.visibility = View.VISIBLE
            searchInput.requestFocus()
        }
        findViewById<ImageButton>(R.id.btnSearchClose).setOnClickListener {
            searchField.visibility = View.GONE
            searchInput.setText("")
            adapter.filter("")
        }
        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                adapter.filter(s?.toString() ?: "")
                updateEmptyState()
            }
        })

        findViewById<ImageButton>(R.id.btnMore)?.setOnClickListener { anchor ->
            PopupMenu(this, anchor).apply {
                menu.add("সর্বোচ্চ সংযোগ")
                setOnMenuItemClickListener {
                    showConnectionsDialog()
                    true
                }
            }.show()
        }

        findViewById<View>(R.id.btnClearAll).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("সব ডাউনলোড মুছুন")
                .setMessage("তালিকার সব ডাউনলোড মুছে যাবে।")
                .setPositiveButton("মুছুন") { _, _ ->
                    DownloadEngine.deleteAll(this)
                }
                .setNegativeButton("বাতিল", null)
                .show()
        }

        lifecycleScope.launch {
            DownloadDatabase.get(this@DownloadsActivity).downloadDao().getAll()
                .collectLatest { rows ->
                    val items = rows.map { e ->
                        DownloadItem(
                            id = e.id,
                            title = e.fileName,
                            status = e.status,
                            downloadedBytes = e.downloadedBytes,
                            totalBytes = e.totalBytes,
                            mimeType = e.mimeType,
                            url = e.url,
                            fileUri = e.fileUri,
                            filePath = e.filePath,
                            error = e.errorMessage,
                            kind = e.kind
                        )
                    }
                    hasRunning = items.any {
                        it.status == DownloadStatus.RUNNING ||
                            it.status == DownloadStatus.QUEUED
                    }
                    adapter.submit(items)
                    updateEmptyState()
                    if (hasRunning) {
                        liveHandler.removeCallbacks(liveRunnable)
                        liveHandler.post(liveRunnable)
                    } else {
                        liveHandler.removeCallbacks(liveRunnable)
                    }
                }
        }
    }

    private fun showConnectionsDialog() {
        val options = arrayOf("১", "৪", "৮", "১৬")
        val values = intArrayOf(1, 4, 8, 16)
        val current = DownloadPrefs.getMaxConnections(this)
        val checked = values.indexOf(current).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("সর্বোচ্চ সংযোগ")
            .setSingleChoiceItems(options, checked) { dialog, which ->
                DownloadPrefs.setMaxConnections(this, values[which])
                Toast.makeText(this, "সর্বোচ্চ সংযোগ: ${options[which]}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun updateEmptyState() {
        emptyState.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
    }

    private fun askDelete(item: DownloadItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle("মুছুন")
            .setMessage("${item.title} মুছে ফেলবেন?")
            .setPositiveButton("ফাইলসহ মুছুন") { _, _ ->
                DownloadEngine.delete(this, item.id, deleteFile = true)
            }
            .setNeutralButton("শুধু তালিকা থেকে") { _, _ ->
                DownloadEngine.delete(this, item.id, deleteFile = false)
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun openFile(item: DownloadItem) {
        val uri = DownloadNotifier.fileUri(this, item.toEntity())
        if (uri == null) {
            Toast.makeText(this, "ফাইলটি পাওয়া যায়নি", Toast.LENGTH_SHORT).show()
            return
        }
        val mime = item.mimeType?.takeIf { it.isNotBlank() } ?: mimeFor(item.title) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "এই ফাইল খোলার মতো অ্যাপ নেই", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareFile(item: DownloadItem) {
        val uri = DownloadNotifier.fileUri(this, item.toEntity())
        if (uri == null) {
            Toast.makeText(this, "ফাইলটি পাওয়া যায়নি", Toast.LENGTH_SHORT).show()
            return
        }
        val mime = item.mimeType?.takeIf { it.isNotBlank() } ?: mimeFor(item.title) ?: "*/*"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "শেয়ার"))
    }

    private fun mimeFor(filename: String): String? {
        val ext = filename.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return null
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    }
}

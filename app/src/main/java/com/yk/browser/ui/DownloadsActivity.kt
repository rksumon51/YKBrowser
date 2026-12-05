package com.yk.browser.ui

import android.app.DownloadManager
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yk.browser.R

class DownloadsActivity : AppCompatActivity() {

    private lateinit var adapter: DownloadAdapter
    private lateinit var emptyState: LinearLayout
    private lateinit var downloadManager: DownloadManager
    private val refreshHandler = Handler(Looper.getMainLooper())
    private var hasRunning = false

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* optional */ }

    private val refreshRunnable = object : Runnable {
        override fun run() {
            loadDownloads()
            if (hasRunning) refreshHandler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_downloads)

        downloadManager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager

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
            onCancel = { item ->
                downloadManager.remove(item.id)
                Toast.makeText(this, "ডাউনলোড বাতিল হয়েছে", Toast.LENGTH_SHORT).show()
                loadDownloads()
            },
            onShare = { item -> shareFile(item) },
            onDelete = { item ->
                downloadManager.remove(item.id)
                loadDownloads()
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

        findViewById<View>(R.id.btnClearAll).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("সব ডাউনলোড মুছুন")
                .setMessage("তালিকার সব ডাউনলোড মুছে যাবে।")
                .setPositiveButton("মুছুন") { _, _ ->
                    val cursor = downloadManager.query(DownloadManager.Query())
                    cursor?.use {
                        val idCol = it.getColumnIndex(DownloadManager.COLUMN_ID)
                        while (it.moveToNext()) {
                            downloadManager.remove(it.getLong(idCol))
                        }
                    }
                    loadDownloads()
                }
                .setNegativeButton("বাতিল", null)
                .show()
        }

        loadDownloads()
    }

    override fun onResume() {
        super.onResume()
        refreshHandler.post(refreshRunnable)
    }

    override fun onPause() {
        refreshHandler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    private fun loadDownloads() {
        val items = mutableListOf<DownloadItem>()
        val cursor: Cursor? = try {
            downloadManager.query(DownloadManager.Query())
        } catch (e: Exception) {
            null
        }
        cursor?.use {
            val idCol = it.getColumnIndex(DownloadManager.COLUMN_ID)
            val titleCol = it.getColumnIndex(DownloadManager.COLUMN_TITLE)
            val statusCol = it.getColumnIndex(DownloadManager.COLUMN_STATUS)
            val totalCol = it.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
            val doneCol = it.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
            val mimeCol = it.getColumnIndex(DownloadManager.COLUMN_MEDIA_TYPE)
            while (it.moveToNext()) {
                val title = it.getString(titleCol)?.takeIf { s -> s.isNotBlank() } ?: "ডাউনলোড"
                items += DownloadItem(
                    id = it.getLong(idCol),
                    title = title,
                    status = it.getInt(statusCol),
                    downloadedBytes = it.getLong(doneCol),
                    totalBytes = it.getLong(totalCol),
                    mimeType = it.getString(mimeCol)
                )
            }
        }
        items.sortByDescending { it.id }
        hasRunning = items.any {
            it.status == DownloadManager.STATUS_RUNNING ||
                it.status == DownloadManager.STATUS_PENDING ||
                it.status == DownloadManager.STATUS_PAUSED
        }
        adapter.submit(items)
        updateEmptyState()
    }

    private fun updateEmptyState() {
        emptyState.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
    }

    private fun openFile(item: DownloadItem) {
        val uri = try {
            downloadManager.getUriForDownloadedFile(item.id)
        } catch (e: Exception) {
            null
        }
        if (uri == null) {
            Toast.makeText(this, "ফাইলটি পাওয়া যায়নি", Toast.LENGTH_SHORT).show()
            return
        }
        val mime = item.mimeType ?: mimeFor(item.title) ?: "*/*"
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
        val uri = try {
            downloadManager.getUriForDownloadedFile(item.id)
        } catch (e: Exception) {
            null
        }
        if (uri == null) {
            Toast.makeText(this, "ফাইলটি পাওয়া যায়নি", Toast.LENGTH_SHORT).show()
            return
        }
        val mime = item.mimeType ?: mimeFor(item.title) ?: "*/*"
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

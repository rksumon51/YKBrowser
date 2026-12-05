package com.yk.browser.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yk.browser.MainActivity
import com.yk.browser.R
import com.yk.browser.data.AppDatabase
import com.yk.browser.data.Bookmark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BookmarksActivity : AppCompatActivity() {

    private lateinit var adapter: BookmarksAdapter
    private lateinit var emptyState: LinearLayout
    private val db by lazy { AppDatabase.get(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bookmarks)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        val recycler: RecyclerView = findViewById(R.id.recycler)
        emptyState = findViewById(R.id.emptyState)
        val searchField: View = findViewById(R.id.searchField)
        val searchInput: EditText = findViewById(R.id.searchInput)

        adapter = BookmarksAdapter(
            lifecycleScope,
            onOpen = { bookmark ->
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(bookmark.url), this, MainActivity::class.java)
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(intent)
                finish()
            },
            onEdit = { bookmark -> showEditDialog(bookmark) },
            onDelete = { bookmark ->
                lifecycleScope.launch(Dispatchers.IO) {
                    db.bookmarkDao().deleteByUrl(bookmark.url)
                    reload()
                }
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

        reload()
    }

    private fun showEditDialog(bookmark: Bookmark) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setText(bookmark.title)
            setSelection(bookmark.title.length)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("বুকমার্ক সম্পাদনা")
            .setView(container)
            .setPositiveButton("সংরক্ষণ করুন") { _, _ ->
                val newTitle = input.text.toString().trim()
                if (newTitle.isEmpty()) {
                    Toast.makeText(this, "শিরোনাম খালি রাখা যাবে না", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch(Dispatchers.IO) {
                    db.bookmarkDao().deleteByUrl(bookmark.url)
                    db.bookmarkDao().insert(
                        Bookmark(title = newTitle, url = bookmark.url))
                    reload()
                }
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun reload() {
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) { db.bookmarkDao().getAll() }
            adapter.submit(items)
            updateEmptyState()
        }
    }

    private fun updateEmptyState() {
        emptyState.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
    }
}

package com.yk.browser.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yk.browser.MainActivity
import com.yk.browser.R
import com.yk.browser.data.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HistoryActivity : AppCompatActivity() {

    private lateinit var adapter: HistoryAdapter
    private lateinit var emptyState: LinearLayout
    private lateinit var searchField: View
    private lateinit var searchInput: EditText
    private val db by lazy { AppDatabase.get(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        val recycler: RecyclerView = findViewById(R.id.recycler)
        emptyState = findViewById(R.id.emptyState)
        searchField = findViewById(R.id.searchField)
        searchInput = findViewById(R.id.searchInput)

        adapter = HistoryAdapter(lifecycleScope,
            onOpen = { entry ->
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(entry.url), this, MainActivity::class.java)
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(intent)
                finish()
            },
            onDelete = { entry ->
                lifecycleScope.launch(Dispatchers.IO) {
                    db.historyDao().delete(entry)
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

        findViewById<View>(R.id.btnClearData).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("ব্রাউজিং ডেটা মুছুন")
                .setMessage("সব হিস্ট্রি, কুকি ও সাইট ডেটা মুছে যাবে। সেভ করা লগইন ও বুকমার্ক থাকবে।")
                .setPositiveButton("মুছুন") { _, _ ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        db.historyDao().clear()
                        com.yk.browser.data.RecentSearches.clear(this@HistoryActivity)
                        withContext(Dispatchers.Main) {
                            CookieManager.getInstance().removeAllCookies(null)
                            CookieManager.getInstance().flush()
                            reload()
                        }
                    }
                }
                .setNegativeButton("বাতিল", null)
                .show()
        }

        reload()
    }

    private fun reload() {
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) { db.historyDao().getRecent() }
            adapter.submit(items)
            updateEmptyState()
        }
    }

    private fun updateEmptyState() {
        emptyState.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
    }
}

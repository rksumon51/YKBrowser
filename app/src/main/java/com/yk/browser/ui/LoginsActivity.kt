package com.yk.browser.ui

import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.switchmaterial.SwitchMaterial
import com.yk.browser.R
import com.yk.browser.data.AppDatabase
import com.yk.browser.data.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LoginsActivity : AppCompatActivity() {

    private lateinit var adapter: LoginAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_logins)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        val recycler: RecyclerView = findViewById(R.id.recycler)
        val emptyState: LinearLayout = findViewById(R.id.emptyState)
        val searchInput: EditText = findViewById(R.id.searchInput)
        val db = AppDatabase.get(this)

        adapter = LoginAdapter(
            this, lifecycleScope,
            onDelete = { login -> db.loginDao().delete(login) },
            onCountChanged = { count ->
                emptyState.visibility = if (count == 0) View.VISIBLE else View.GONE
            }
        )
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                adapter.filter(s?.toString() ?: "")
            }
        })

        // Login auto-save switch (bottom fixed row): writes the pref that
        // MainActivity checks before capturing/saving any login.
        val switchAutoSave: SwitchMaterial = findViewById(R.id.switchAutoSave)
        switchAutoSave.isChecked = Prefs.isLoginAutoSave(this)
        switchAutoSave.setOnCheckedChangeListener { _, checked ->
            Prefs.setLoginAutoSave(this, checked)
        }

        lifecycleScope.launch {
            val logins = withContext(Dispatchers.IO) { db.loginDao().getAll() }
            adapter.submit(logins)
        }
    }
}

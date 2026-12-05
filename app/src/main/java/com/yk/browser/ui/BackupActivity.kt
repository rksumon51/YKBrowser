package com.yk.browser.ui

import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.yk.browser.R
import com.yk.browser.auth.AuthManager
import com.yk.browser.backup.BackupManager
import com.yk.browser.backup.BackupPinHolder
import com.yk.browser.backup.BackupResult
import com.yk.browser.data.Prefs
import com.yk.browser.sync.SyncScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Backup & sync screen (split out of Settings). The backup button IDs and
 * click-handler logic are the same as the old SettingsActivity — only the
 * layout around them changed.
 */
class BackupActivity : AppCompatActivity() {

    private val backupManager by lazy { BackupManager(this) }

    private lateinit var statusCard: LinearLayout
    private lateinit var ivStatusIcon: ImageView
    private lateinit var tvStatusTitle: TextView
    private lateinit var tvStatusSub: TextView
    private lateinit var btnSetPin: View
    private lateinit var switchCloud: SwitchMaterial
    private lateinit var switchLocal: SwitchMaterial

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            if (uri == null) return@registerForActivityResult
            requirePin { pin ->
                lifecycleScope.launch {
                    val payload = withContext(Dispatchers.IO) { backupManager.buildPayloadJson() }
                    val result = withContext(Dispatchers.IO) { backupManager.local.exportTo(uri, payload, pin) }
                    toast(describe(result))
                }
            }
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            requirePin { pin ->
                lifecycleScope.launch {
                    try {
                        val json = withContext(Dispatchers.IO) { backupManager.local.importFrom(uri, pin) }
                        val result = withContext(Dispatchers.IO) { backupManager.restoreJson(json) }
                        toast(describe(result))
                    } catch (e: Exception) {
                        toast("Import failed: wrong PIN or bad file")
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_backup)
        SyncScheduler.schedule(this)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        statusCard = findViewById(R.id.statusCard)
        ivStatusIcon = findViewById(R.id.ivStatusIcon)
        tvStatusTitle = findViewById(R.id.tvStatusTitle)
        tvStatusSub = findViewById(R.id.tvStatusSub)
        btnSetPin = findViewById(R.id.btnSetPin)
        switchCloud = findViewById(R.id.switchCloud)
        switchLocal = findViewById(R.id.switchLocal)
        val btnBackupNow: View = findViewById(R.id.btnBackupNow)
        val btnRestoreCloud: View = findViewById(R.id.btnRestoreCloud)
        val btnRestoreLocal: View = findViewById(R.id.btnRestoreLocal)
        val btnExport: View = findViewById(R.id.btnExport)
        val btnImport: View = findViewById(R.id.btnImport)

        btnSetPin.setOnClickListener { askNewPin() }

        switchCloud.isChecked = Prefs.isCloudEnabled(this)
        switchCloud.setOnCheckedChangeListener { _, v ->
            Prefs.setCloudEnabled(this, v)
            refreshStatus()
        }
        switchLocal.isChecked = Prefs.isLocalAuto(this)
        switchLocal.setOnCheckedChangeListener { _, v -> Prefs.setLocalAuto(this, v) }

        btnBackupNow.setOnClickListener {
            requirePin { pin ->
                lifecycleScope.launch {
                    toast("Backing up…")
                    val results = withContext(Dispatchers.IO) { backupManager.backupNow(pin) }
                    if (results.any { it.second is BackupResult.Success }) {
                        Prefs.setLastSyncTime(this@BackupActivity, System.currentTimeMillis())
                    }
                    val msg = if (results.isEmpty()) "Nothing enabled to back up"
                    else results.joinToString("\n") { (n, r) -> "$n: ${describe(r)}" }
                    toast(msg)
                    refreshStatus()
                }
            }
        }
        btnRestoreCloud.setOnClickListener {
            if (!AuthManager.isFirebaseConfigured(this)) {
                toast("Firebase not configured yet — add google-services.json (see FIREBASE_SETUP.md) and rebuild")
                return@setOnClickListener
            }
            requirePin { pin ->
                lifecycleScope.launch {
                    toast("Restoring from cloud…")
                    val r = withContext(Dispatchers.IO) { backupManager.restoreFrom(pin, "cloud") }
                    toast(describe(r))
                }
            }
        }
        btnRestoreLocal.setOnClickListener {
            requirePin { pin ->
                lifecycleScope.launch {
                    toast("Restoring from local…")
                    val r = withContext(Dispatchers.IO) { backupManager.restoreFrom(pin, "local") }
                    toast(describe(r))
                }
            }
        }
        btnExport.setOnClickListener {
            val name = "ykbrowser-backup-" +
                SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".ykb"
            exportLauncher.launch(name)
        }
        btnImport.setOnClickListener { importLauncher.launch(arrayOf("*/*")) }

        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    /** Status card: green when the cloud vault is on, grey when it is off. */
    private fun refreshStatus() {
        val cloudOn = Prefs.isCloudEnabled(this) && AuthManager.isFirebaseConfigured(this)
        if (cloudOn) {
            statusCard.setBackgroundResource(R.drawable.bg_container_success)
            ivStatusIcon.setImageResource(R.drawable.ic_cloud_check)
            ivStatusIcon.setColorFilter(ContextCompat.getColor(this, R.color.browser_success))
            tvStatusTitle.text = "ক্লাউড ভল্ট চালু"
        } else {
            statusCard.setBackgroundResource(R.drawable.bg_container_grey)
            ivStatusIcon.setImageResource(R.drawable.ic_cloud)
            ivStatusIcon.setColorFilter(
                ContextCompat.getColor(this, R.color.browser_text_secondary))
            tvStatusTitle.text = "ক্লাউড ব্যাকআপ বন্ধ"
        }
        val last = Prefs.getLastSyncTime(this)
        tvStatusSub.text = if (last == 0L) "শেষ সিঙ্ক: এখনো হয়নি"
        else "শেষ সিঙ্ক: ${relativeTimeBn(last)}"
        switchCloud.isEnabled = AuthManager.isFirebaseConfigured(this)
    }

    /** "৩০ মিনিট আগে" / "২ ঘণ্টা আগে" / "৩ দিন আগে" style relative time. */
    private fun relativeTimeBn(time: Long): String {
        val mins = ((System.currentTimeMillis() - time) / 60_000).coerceAtLeast(0)
        val text = when {
            mins < 1 -> "এখনই"
            mins < 60 -> "$mins মিনিট আগে"
            mins < 60 * 24 -> "${mins / 60} ঘণ্টা আগে"
            else -> "${mins / (60 * 24)} দিন আগে"
        }
        return text.map { c ->
            if (c in '0'..'9') "০১২৩৪৫৬৭৮৯"[c - '0'] else c
        }.joinToString("")
    }

    /** Ensures a PIN is available (in RAM), asking the user when needed. */
    private fun requirePin(onPin: (String) -> Unit) {
        BackupPinHolder.pin?.let { onPin(it); return }
        if (!Prefs.isPinSet(this)) {
            toast("Set a backup PIN first")
            askNewPin()
            return
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Backup PIN"
        }
        val showPin = CheckBox(this).apply {
            text = "Show PIN"
            setOnCheckedChangeListener { _, checked ->
                input.inputType = if (checked) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                input.setSelection(input.text.length)
            }
        }
        container.addView(input)
        container.addView(showPin)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Enter backup PIN")
            .setView(container)
            .setPositiveButton("OK", null)
            .setNegativeButton("Cancel", null)
            .show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pin = input.text.toString()
            if (pin.isEmpty()) {
                input.error = "Enter your PIN"
            } else {
                BackupPinHolder.pin = pin
                onPin(pin)
                dialog.dismiss()
            }
        }
    }

    private fun askNewPin() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "New PIN (min 4 chars)"
        }
        val showPin = CheckBox(this).apply {
            text = "Show PIN"
            setOnCheckedChangeListener { _, checked ->
                input.inputType = if (checked) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                input.setSelection(input.text.length)
            }
        }
        container.addView(input)
        container.addView(showPin)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Set backup PIN")
            .setMessage("This PIN encrypts your vault. Without it nobody — not even the cloud — can read your backup.")
            .setView(container)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pin = input.text.toString()
            if (pin.length < 4) {
                input.error = "PIN must be at least 4 characters"
            } else {
                Prefs.setPinSet(this, true)
                BackupPinHolder.pin = pin
                refreshStatus()
                toast("Backup PIN set")
                dialog.dismiss()
            }
        }
    }

    private fun describe(r: BackupResult): String =
        if (r is BackupResult.Success) "OK" else (r as BackupResult.Error).message

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}

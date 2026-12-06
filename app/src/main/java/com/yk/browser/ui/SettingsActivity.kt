package com.yk.browser.ui

import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.common.api.ApiException
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import com.yk.browser.R
import com.yk.browser.auth.AuthManager
import com.yk.browser.backup.BackupPinHolder
import com.yk.browser.data.AppDatabase
import com.yk.browser.data.Prefs
import com.yk.browser.sync.SyncScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var tvAccount: TextView
    private lateinit var tvAccountSub: TextView
    private lateinit var tvVersion: TextView
    private lateinit var tvFirebaseNotice: LinearLayout
    private lateinit var tvLoginsSub: TextView
    private lateinit var btnSignIn: MaterialButton
    private lateinit var switchDarkMode: SwitchMaterial
    private lateinit var avatarLetter: TextView
    private lateinit var ivAccountCheck: ImageView

    private val googleSignInLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            try {
                val account = GoogleSignIn.getSignedInAccountFromIntent(result.data)
                    .getResult(ApiException::class.java)
                val idToken = account?.idToken
                if (idToken == null) {
                    toast("Google sign-in unavailable (Firebase not configured)")
                    return@registerForActivityResult
                }
                AuthManager.signInWithGoogle(idToken).addOnCompleteListener { task ->
                    toast(if (task.isSuccessful) "Signed in" else "Sign-in failed: ${task.exception?.message}")
                    refreshAccount()
                }
            } catch (e: ApiException) {
                toast("Google sign-in failed: ${e.statusCode}")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        SyncScheduler.schedule(this)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        tvAccount = findViewById(R.id.tvAccount)
        tvAccountSub = findViewById(R.id.tvAccountSub)
        tvVersion = findViewById(R.id.tvVersion)
        tvFirebaseNotice = findViewById(R.id.tvFirebaseNotice)
        tvLoginsSub = findViewById(R.id.tvLoginsSub)
        btnSignIn = findViewById(R.id.btnSignIn)
        switchDarkMode = findViewById(R.id.switchDarkMode)
        val adblockSub = findViewById<TextView>(R.id.tvAdblockSub)
        fun refreshAdblockSub() {
            val n = com.yk.browser.web.AdBlocker.blockedCount.get()
            adblockSub.text = if (n > 0) "এই সেশনে $n টি বিজ্ঞাপন/ট্র্যাকার আটকানো হয়েছে"
            else "বিজ্ঞাপন ও ট্র্যাকার আটকায়"
        }
        refreshAdblockSub()
        findViewById<SwitchMaterial>(R.id.switchAdblock).apply {
            isChecked = com.yk.browser.data.AdBlockPrefs.isEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, on ->
                com.yk.browser.data.AdBlockPrefs.setEnabled(this@SettingsActivity, on)
                com.yk.browser.web.AdBlocker.refreshEnabled(this@SettingsActivity)
            }
        }
        findViewById<SwitchMaterial>(R.id.switchYkPlayer).apply {
            isChecked = com.yk.browser.data.YkPlayerPrefs.isEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, on ->
                com.yk.browser.data.YkPlayerPrefs.setEnabled(this@SettingsActivity, on)
            }
        }
        findViewById<SwitchMaterial>(R.id.switchPlayerDebug).apply {
            isChecked = com.yk.browser.data.YkPlayerPrefs.isDebug(this@SettingsActivity)
            setOnCheckedChangeListener { _, on ->
                com.yk.browser.data.YkPlayerPrefs.setDebug(this@SettingsActivity, on)
            }
        }
        avatarLetter = findViewById(R.id.avatarLetter)
        ivAccountCheck = findViewById(R.id.ivAccountCheck)

        // App version is read from the package — never hardcoded.
        val versionName = try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageInfo(
                    packageName, PackageManager.PackageInfoFlags.of(0)
                ).versionName
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0).versionName
            }
        } catch (e: Exception) {
            null
        }
        tvVersion.text = if (versionName != null) "সংস্করণ $versionName" else "YKBrowser"

        findViewById<View>(R.id.rowAccount).setOnClickListener {
            val email = AuthManager.currentEmail()
            if (email == null) {
                signIn()
            } else {
                MaterialAlertDialogBuilder(this)
                    .setTitle(email)
                    .setMessage("এই অ্যাকাউন্ট থেকে সাইন আউট করবেন?")
                    .setPositiveButton("সাইন আউট") { _, _ ->
                        AuthManager.signOut(this)
                        BackupPinHolder.pin = null
                        refreshAccount()
                        toast("Signed out")
                    }
                    .setNegativeButton("বাতিল", null)
                    .show()
            }
        }
        btnSignIn.setOnClickListener { signIn() }

        findViewById<View>(R.id.rowLogins).setOnClickListener {
            startActivity(android.content.Intent(this, LoginsActivity::class.java))
        }
        findViewById<View>(R.id.rowBackup).setOnClickListener {
            startActivity(android.content.Intent(this, BackupActivity::class.java))
        }
        findViewById<View>(R.id.rowDownloads).setOnClickListener {
            startActivity(android.content.Intent(this, DownloadsActivity::class.java))
        }
        val maxConnSub = findViewById<TextView>(R.id.tvMaxConnectionsSub)
        fun refreshMaxConnSub() {
            val n = com.yk.browser.download.DownloadPrefs.getMaxConnections(this)
            maxConnSub.text = "একসাথে ${com.yk.browser.download.DownloadNotifier.toBn(n.toString())}টি সংযোগ"
        }
        refreshMaxConnSub()
        findViewById<View>(R.id.rowMaxConnections).setOnClickListener {
            val options = arrayOf("১", "৪", "৮", "১৬")
            val values = intArrayOf(1, 4, 8, 16)
            val current = com.yk.browser.download.DownloadPrefs.getMaxConnections(this)
            val checked = values.indexOf(current).coerceAtLeast(0)
            MaterialAlertDialogBuilder(this)
                .setTitle("সর্বোচ্চ সংযোগ")
                .setSingleChoiceItems(options, checked) { dialog, which ->
                    com.yk.browser.download.DownloadPrefs.setMaxConnections(this, values[which])
                    refreshMaxConnSub()
                    dialog.dismiss()
                }
                .setNegativeButton("বাতিল", null)
                .show()
        }
        findViewById<View>(R.id.rowPrivacy).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("কুকি ও ডেটা মুছুন")
                .setMessage("ব্রাউজিং হিস্ট্রি, কুকি ও সাইট ডেটা মুছে যাবে। সেভ করা লগইন ও বুকমার্ক থাকবে।")
                .setPositiveButton("মুছুন") { _, _ ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        AppDatabase.get(this@SettingsActivity).historyDao().clear()
                        withContext(Dispatchers.Main) {
                            CookieManager.getInstance().removeAllCookies(null)
                            CookieManager.getInstance().flush()
                            toast("ব্রাউজিং ডেটা মোছা হয়েছে")
                        }
                    }
                }
                .setNegativeButton("বাতিল", null)
                .show()
        }

        // Dark mode: until the user toggles, the switch mirrors the system theme.
        switchDarkMode.isChecked = if (Prefs.isDarkModeSet(this)) Prefs.isDarkMode(this) else isSystemDark()
        switchDarkMode.setOnCheckedChangeListener { _, checked ->
            Prefs.setDarkMode(this, checked)
            AppCompatDelegate.setDefaultNightMode(
                if (checked) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            )
            recreate()
        }

        refreshAccount()
    }

    override fun onResume() {
        super.onResume()
        refreshAccount()
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) {
                AppDatabase.get(this@SettingsActivity).loginDao().getAll().size
            }
            tvLoginsSub.text = "$count টি সেভ করা"
        }
    }

    private fun signIn() {
        if (!AuthManager.isFirebaseConfigured(this)) {
            toast("Firebase not configured yet — add google-services.json (see FIREBASE_SETUP.md) and rebuild")
            return
        }
        val client = GoogleSignIn.getClient(this, AuthManager.googleSignInOptions(this))
        googleSignInLauncher.launch(client.signInIntent)
    }

    /** Current system theme (used only until the user picks Dark mode explicitly). */
    private fun isSystemDark(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun refreshAccount() {
        val email = AuthManager.currentEmail()
        val configured = AuthManager.isFirebaseConfigured(this)
        if (email != null) {
            tvAccount.text = email
            tvAccountSub.text = "সিঙ্ক চালু"
            avatarLetter.text = email.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            avatarLetter.visibility = View.VISIBLE
            ivAccountCheck.visibility = View.VISIBLE
            btnSignIn.visibility = View.GONE
        } else {
            tvAccount.text = "সাইন ইন করুন"
            tvAccountSub.text = "Google অ্যাকাউন্ট দিয়ে সিঙ্ক করুন"
            avatarLetter.visibility = View.GONE
            ivAccountCheck.visibility = View.GONE
            btnSignIn.visibility = View.VISIBLE
        }
        tvFirebaseNotice.visibility = if (configured) View.GONE else View.VISIBLE
        btnSignIn.isEnabled = email == null && configured
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}

package com.yk.browser.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Encrypted app preferences (backup toggles, PIN-set flag). */
object Prefs {
    private const val FILE = "yk_prefs"
    const val KEY_PIN_SET = "pin_set"
    const val KEY_CLOUD_ENABLED = "cloud_enabled"
    const val KEY_LOCAL_AUTO = "local_auto"
    const val KEY_DARK_MODE = "dark_mode"
    const val KEY_LOGIN_AUTO_SAVE = "login_auto_save"
    const val KEY_LAST_SYNC_TIME = "last_sync_time"

    private fun prefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context, FILE, masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun isPinSet(c: Context): Boolean = prefs(c).getBoolean(KEY_PIN_SET, false)
    fun setPinSet(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_PIN_SET, v).apply()

    fun isCloudEnabled(c: Context): Boolean = prefs(c).getBoolean(KEY_CLOUD_ENABLED, true)
    fun setCloudEnabled(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_CLOUD_ENABLED, v).apply()

    fun isLocalAuto(c: Context): Boolean = prefs(c).getBoolean(KEY_LOCAL_AUTO, true)
    fun setLocalAuto(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_LOCAL_AUTO, v).apply()

    // Dark mode override: unset = follow the system theme. Once the user
    // toggles the switch in Settings, the choice is stored and wins.
    fun isDarkModeSet(c: Context): Boolean = prefs(c).contains(KEY_DARK_MODE)
    fun isDarkMode(c: Context): Boolean = prefs(c).getBoolean(KEY_DARK_MODE, false)
    fun setDarkMode(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_DARK_MODE, v).apply()

    // Login auto-save: when off, no login is captured or saved anywhere
    // (checked in MainActivity.saveLogin and before injecting the capture JS).
    // Default true — the behaviour users already have.
    fun isLoginAutoSave(c: Context): Boolean = prefs(c).getBoolean(KEY_LOGIN_AUTO_SAVE, true)
    fun setLoginAutoSave(c: Context, v: Boolean) = prefs(c).edit().putBoolean(KEY_LOGIN_AUTO_SAVE, v).apply()

    // Last successful vault backup/sync (epoch ms, 0 = never). Recorded by the
    // backup UI and the background sync worker's caller after a success.
    fun getLastSyncTime(c: Context): Long = prefs(c).getLong(KEY_LAST_SYNC_TIME, 0L)
    fun setLastSyncTime(c: Context, time: Long) = prefs(c).edit().putLong(KEY_LAST_SYNC_TIME, time).apply()

    // Open tabs (plain prefs — tab URLs are not secrets)
    private const val TABS_FILE = "yk_tabs"
    fun saveOpenTabs(c: Context, urls: List<String>, current: Int) {
        c.getSharedPreferences(TABS_FILE, Context.MODE_PRIVATE).edit()
            .putString("urls", urls.joinToString("\n"))
            .putInt("current", current).apply()
    }
    fun loadOpenTabs(c: Context): Pair<List<String>, Int>? {
        val sp = c.getSharedPreferences(TABS_FILE, Context.MODE_PRIVATE)
        val raw = sp.getString("urls", null) ?: return null
        val urls = raw.split("\n").filter { it.isNotBlank() }
        if (urls.isEmpty()) return null
        return urls to sp.getInt("current", 0).coerceIn(0, urls.size - 1)
    }

    // Custom home-page shortcuts the user adds with "+ যোগ" (plain prefs —
    // shortcuts are not secrets). Stored as a JSON array of {name, url}.
    // Shown before the top-sites shortcuts on the home page.
    private const val SHORTCUTS_FILE = "yk_shortcuts"
    fun getCustomShortcuts(c: Context): List<Pair<String, String>> {
        val raw = c.getSharedPreferences(SHORTCUTS_FILE, Context.MODE_PRIVATE)
            .getString("shortcuts", null) ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val url = o.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                name to url
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun addCustomShortcut(c: Context, name: String, url: String) {
        val current = getCustomShortcuts(c).toMutableList()
        current.removeAll { it.second == url }
        current.add(0, name to url)
        saveCustomShortcuts(c, current)
    }

    fun removeCustomShortcut(c: Context, url: String) {
        saveCustomShortcuts(c, getCustomShortcuts(c).filter { it.second != url })
    }

    private fun saveCustomShortcuts(c: Context, list: List<Pair<String, String>>) {
        val arr = org.json.JSONArray()
        for ((name, url) in list) {
            arr.put(org.json.JSONObject().put("name", name).put("url", url))
        }
        c.getSharedPreferences(SHORTCUTS_FILE, Context.MODE_PRIVATE).edit()
            .putString("shortcuts", arr.toString()).apply()
    }
}

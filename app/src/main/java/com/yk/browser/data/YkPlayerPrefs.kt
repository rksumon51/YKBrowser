package com.yk.browser.data

import android.content.Context

/** On/off switch for the YKBrowser video player (default on). */
object YkPlayerPrefs {
    private const val FILE = "yk_player"
    private const val KEY_ENABLED = "enabled"

    fun isEnabled(c: Context): Boolean =
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(c: Context, on: Boolean) {
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
    }
}

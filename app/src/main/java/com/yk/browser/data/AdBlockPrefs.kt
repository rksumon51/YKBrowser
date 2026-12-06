package com.yk.browser.data

import android.content.Context

/** On/off switch for the built-in ad blocker (default on). */
object AdBlockPrefs {
    private const val FILE = "yk_adblock"
    private const val KEY_ENABLED = "enabled"

    fun isEnabled(c: Context): Boolean =
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(c: Context, on: Boolean) {
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
    }
}

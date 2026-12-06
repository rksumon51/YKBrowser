package com.yk.browser.download

import android.content.Context

/** Max parallel connections for the fast download engine (default 8). */
object DownloadPrefs {
    private const val FILE = "yk_downloads"
    private const val KEY_MAX_CONNECTIONS = "max_connections"

    val CONNECTION_CHOICES = intArrayOf(1, 4, 8, 16)

    fun getMaxConnections(c: Context): Int =
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getInt(KEY_MAX_CONNECTIONS, 8).coerceIn(1, 16)

    fun setMaxConnections(c: Context, n: Int) {
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_MAX_CONNECTIONS, n.coerceIn(1, 16)).apply()
    }
}

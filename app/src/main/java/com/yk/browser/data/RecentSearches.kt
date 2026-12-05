package com.yk.browser.data

import android.content.Context
import org.json.JSONArray

/** Recent search queries for the Chrome-style search page (plain prefs, max 30, newest first). */
object RecentSearches {
    private const val FILE = "yk_recent_searches"
    private const val KEY = "list"
    private const val MAX = 30

    fun get(c: Context): List<String> {
        val raw = c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.getString(it) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun add(c: Context, query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        val list = get(c).toMutableList()
        list.removeAll { it.equals(q, ignoreCase = true) }
        list.add(0, q)
        save(c, list.take(MAX))
    }

    fun remove(c: Context, query: String) {
        save(c, get(c).filterNot { it.equals(query, ignoreCase = true) })
    }

    fun clear(c: Context) = save(c, emptyList())

    private fun save(c: Context, list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }
}

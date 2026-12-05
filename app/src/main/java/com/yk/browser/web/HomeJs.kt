package com.yk.browser.web

import android.content.Context
import android.net.Uri
import android.webkit.JavascriptInterface
import com.yk.browser.data.AppDatabase
import com.yk.browser.data.Prefs
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * JS bridge for the built-in Chrome-style home page (android_asset/home.html).
 * Exposes the user's most-visited sites as shortcuts, plus the custom
 * shortcuts the user adds with "+ যোগ". At most 7 shortcuts are returned —
 * the 8th grid cell is always the "+ যোগ" add cell.
 */
class HomeJs(
    private val db: AppDatabase,
    private val context: Context? = null,
    private val onVoiceSearch: (() -> Unit)? = null,
    private val onAction: ((String) -> Unit)? = null,
    private val incognitoSupported: () -> Boolean = { false }
) {

    @JavascriptInterface
    fun getShortcuts(): String {
        return try {
            runBlocking {
                val arr = JSONArray()
                val seenHosts = LinkedHashSet<String>()
                // 1. User-added custom shortcuts first.
                if (context != null) {
                    for ((name, url) in Prefs.getCustomShortcuts(context)) {
                        if (arr.length() >= 7) break
                        val host = try { Uri.parse(url).host ?: continue } catch (e: Exception) { continue }
                        seenHosts.add(host.removePrefix("www.").removePrefix("m."))
                        arr.put(JSONObject()
                            .put("title", name)
                            .put("label", name)
                            .put("url", url)
                            .put("host", host)
                            .put("custom", true))
                    }
                }
                // 2. Fill the rest with the most-visited sites.
                val urls = db.historyDao().getTopUrls()
                for (url in urls) {
                    if (arr.length() >= 7) break
                    val host = try { Uri.parse(url).host ?: continue } catch (e: Exception) { continue }
                    // Prefer a short readable label; also the key for "one shortcut per site".
                    val label = host.removePrefix("www.").removePrefix("m.")
                    if (!seenHosts.add(label)) continue
                    val title = db.historyDao().getTitleFor(url)?.takeIf { it.isNotBlank() } ?: host
                    arr.put(JSONObject()
                        .put("title", title)
                        .put("label", label)
                        .put("url", url)
                        .put("host", host)
                        .put("custom", false))
                }
                arr.toString()
            }
        } catch (e: Exception) {
            "[]"
        }
    }

    /** Adds a custom shortcut from the home page "+ যোগ" dialog. */
    @JavascriptInterface
    fun addShortcut(name: String, url: String) {
        val ctx = context ?: return
        val cleanName = name.trim().takeIf { it.isNotEmpty() } ?: return
        var cleanUrl = url.trim()
        if (cleanUrl.isEmpty()) return
        if (!cleanUrl.contains("://")) cleanUrl = "https://$cleanUrl"
        Prefs.addCustomShortcut(ctx, cleanName, cleanUrl)
    }

    /** Removes a custom shortcut (long-press on the home page). */
    @JavascriptInterface
    fun removeShortcut(url: String) {
        val ctx = context ?: return
        Prefs.removeCustomShortcut(ctx, url.trim())
    }

    /** Tap on the home page search box: native search page takes over (see MainActivity). */
    @JavascriptInterface
    fun openSearch() {
        onAction?.invoke("search")
    }

    /** Chips on the home page: "incognito", "bookmarks", "history". */
    @JavascriptInterface
    fun doAction(action: String) {
        onAction?.invoke(action)
    }

    @JavascriptInterface
    fun isIncognitoSupported(): Boolean = incognitoSupported()

    /** Mic button on the home page search box — opens Android voice search. */
    @JavascriptInterface
    fun startVoiceSearch() {
        onVoiceSearch?.invoke()
    }
}

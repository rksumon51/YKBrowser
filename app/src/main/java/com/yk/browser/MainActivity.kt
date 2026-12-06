package com.yk.browser

import android.annotation.SuppressLint
import com.yk.browser.download.DownloadEngine
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import kotlin.math.roundToInt
import java.util.concurrent.ConcurrentHashMap
import com.yk.browser.web.YK_PLAYER_JS
import com.yk.browser.web.YkPlayerJs
import com.yk.browser.ui.YkPlayerView
import com.yk.browser.data.YkPlayerPrefs
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowCompat
import android.webkit.WebResourceResponse
import android.webkit.MimeTypeMap
import android.util.Rational
import android.net.NetworkCapabilities
import android.net.ConnectivityManager
import android.content.pm.ActivityInfo
import android.app.PictureInPictureParams
import org.json.JSONArray
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import java.net.URL
import java.net.HttpURLConnection
import java.util.WeakHashMap
import com.yk.browser.download.HlsDownloader
import com.yk.browser.ui.SuggestionItem
import com.yk.browser.ui.SuggestionAdapter
import com.yk.browser.data.RecentSearches
import androidx.recyclerview.widget.LinearLayoutManager
import android.view.animation.DecelerateInterpolator
import android.view.ViewGroup
import android.transition.TransitionManager
import android.text.TextWatcher
import android.text.Editable
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Button
import android.widget.ScrollView
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.webkit.ProfileStore
import com.yk.browser.web.ADSHIELD_JS
import com.yk.browser.web.AdBlocker
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.yk.browser.auth.AuthManager
import com.yk.browser.backup.BackupManager
import com.yk.browser.backup.BackupPinHolder
import com.yk.browser.backup.BackupResult
import com.yk.browser.crypto.CryptoManager
import com.yk.browser.data.AppDatabase
import com.yk.browser.data.Bookmark
import com.yk.browser.data.HistoryEntry
import com.yk.browser.data.Prefs
import com.yk.browser.data.SavedLogin
import com.yk.browser.data.SessionCookie
import com.yk.browser.sync.SyncScheduler
import com.yk.browser.ui.BookmarksActivity
import com.yk.browser.ui.DownloadsActivity
import com.yk.browser.ui.HistoryActivity
import com.yk.browser.ui.LoginsActivity
import com.yk.browser.ui.SettingsActivity
import com.yk.browser.ui.TabCardAdapter
import com.yk.browser.ui.TabCardData
import com.yk.browser.web.CookieBackupHelper
import com.yk.browser.web.LOGIN_CAPTURE_JS
import com.yk.browser.web.LoginCaptureJs
import com.yk.browser.web.buildAutofillJs
import com.yk.browser.web.HomeJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder

class MainActivity : AppCompatActivity() {

    private lateinit var webview: WebView
    private lateinit var tabCountView: TextView
    private lateinit var addressBar: EditText
    private lateinit var progress: LinearProgressIndicator
    private lateinit var lockIcon: ImageView
    private lateinit var keyIcon: ImageView
    private lateinit var avatarLetter: TextView
    private lateinit var avatarPerson: ImageView
    private lateinit var toolbar: View
    private lateinit var omnibox: View
    private lateinit var tabButtonBadge: View
    private val db by lazy { AppDatabase.get(this) }

    /** Per-tab favicons captured from the WebViews (real site icons for the tab switcher). */
    private val faviconMap = mutableMapOf<WebView, Bitmap>()

    /** Tab thumbnails: 1/3-scale captures, normal tabs only (never incognito). */
    private val thumbMap = mutableMapOf<WebView, Bitmap>()

    /** Unlimited tabs: every tab is its own WebView; no cap on the count. */
    private val tabs = mutableListOf<WebView>()
    private var currentTabIndex = 0
    private lateinit var tabContainer: FrameLayout

    /** Opener tab for each popup tab (window.open): Back on a popup returns here. */
    private val openerOf = WeakHashMap<WebView, WebView>()

    /** Last user tap (uptime ms) per WebView — a window.open up to 8 s after a tap is allowed. */
    private val lastTapTime = WeakHashMap<WebView, Long>()

    /** window.open timestamps per opener page — at most 3 new windows per 10 s. */
    private val popupTimes = WeakHashMap<WebView, MutableList<Long>>()

    /** WebViews that are incognito tabs (separate profile, never saved/restored). */
    private val incognitoTabs = mutableSetOf<WebView>()

    /** Tabs with Desktop-site mode on (per-tab User-Agent switch). */
    private val desktopTabs = mutableSetOf<WebView>()

    /** The stock mobile User-Agent, captured before any desktop switch. */
    private var defaultUserAgent: String? = null

    /** True when this device's WebView supports true multi-profile incognito. */
    private var incognitoSupported = false

    /** Find-in-page bar + tab-switcher overlay views. */
    private lateinit var findBar: View
    private lateinit var findInput: EditText
    private lateinit var findCount: TextView
    private lateinit var tabSwitcherOverlay: View
    private lateinit var tabGrid: RecyclerView
    private lateinit var switcherTabCount: TextView
    private lateinit var switcherNormalUnderline: View
    private lateinit var switcherIncognitoUnderline: View
    private lateinit var switcherIncognitoToggle: View
    private var showingIncognitoList = false
    private lateinit var tabCardAdapter: TabCardAdapter

    private var menuPopup: PopupWindow? = null

    /** Chrome-style search page (recent searches + live suggestions). */
    private lateinit var searchOverlay: View
    private lateinit var searchList: RecyclerView
    private lateinit var clearIcon: ImageView
    private lateinit var suggestionAdapter: SuggestionAdapter
    private var searchOpen = false
    private var suggestJob: Job? = null
    private var accountPopup: PopupWindow? = null

    /** Login attempt waiting for success confirmation. No popup — auto-saves only if login succeeds. */
    private var pendingLogin: PendingLogin? = null

    companion object {
        const val HOME_URL = "file:///android_asset/home.html"
        const val INCOGNITO_URL = "file:///android_asset/incognito.html"
        const val INCOGNITO_PROFILE = "incognito"
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        const val INCOGNITO_BG = "#202124"
        const val INCOGNITO_OMNIBOX = "#3C4043"
        const val INCOGNITO_TEXT = "#E8EAED"
    }

    private data class PendingLogin(
        val host: String,
        val username: String,
        val password: String,
        val pageUrl: String,
        val time: Long
    )

    /** Home page URL with the current theme (?theme=dark|light) so home.html matches the app theme. */
    private fun homeUrl(): String = HOME_URL + if (isDarkMode()) "?theme=dark" else "?theme=light"

    private fun isDarkMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** Strips the ?theme= param so stored tab URLs stay clean. */
    private fun stripThemeParam(url: String): String =
        if (url.startsWith(HOME_URL)) HOME_URL else url

    /** Resolves a theme attribute (?attr/...) to a concrete color int. */
    private fun resolveColor(attr: Int): Int = when (attr) {
        // Use the app's own day/night tokens. (TypedValue.data of android:textColorPrimary is a
        // ColorStateList reference, not a colour, which made the address bar text invisible.)
        android.R.attr.textColorPrimary ->
            ContextCompat.getColor(this, R.color.browser_text_primary)
        android.R.attr.textColorSecondary ->
            ContextCompat.getColor(this, R.color.browser_text_secondary)
        else -> {
            val tv = TypedValue()
            theme.resolveAttribute(attr, tv, true)
            tv.data
        }
    }

    private fun isIncognito(web: WebView): Boolean = incognitoTabs.contains(web)
    private fun isCurrentIncognito(): Boolean = isIncognito(webview)

    private val voiceSearchLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim().takeIf { !it.isNullOrEmpty() } ?: return@registerForActivityResult
            // Only the home page has the search box (id "q" + doSearch()).
            val escaped = spoken.replace("\\", "\\\\").replace("'", "\\'")
            webview.evaluateJavascript(
                "(function(){var i=document.getElementById('q');" +
                    "if(i){i.value='$escaped';doSearch();}})();",
                null
            )
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* download works either way */ }

    private data class PendingDownloadArgs(
        val url: String, val userAgent: String,
        val contentDisposition: String?, val mimeType: String, val incognito: Boolean,
        val fileName: String? = null
    )

    private var pendingDownloadArgs: PendingDownloadArgs? = null

    private val storagePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val args = pendingDownloadArgs
            pendingDownloadArgs = null
            if (granted && args != null) {
                startDownload(args.url, args.userAgent, args.contentDisposition, args.mimeType, args.incognito, args.fileName)
            } else if (args != null) {
                Toast.makeText(this, "স্টোরেজ অনুমতি ছাড়া ডাউনলোড হবে না", Toast.LENGTH_LONG).show()
            }
        }

    /** Account sheet: shows sign-in state; opens Settings to manage the account. */
    private fun showAccountMenu(anchor: View) {
        accountPopup?.dismiss()
        val email = AuthManager.currentEmail()
        val root = LayoutInflater.from(this).inflate(R.layout.popup_account_menu, null)
        root.findViewById<TextView>(R.id.accountEmail).text =
            if (email != null) "Signed in as $email" else "Not signed in"
        root.findViewById<View>(R.id.accountManage).setOnClickListener {
            accountPopup?.dismiss()
            startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
        }
        val popup = PopupWindow(
            root,
            dp(280),
            LinearLayout.LayoutParams.WRAP_CONTENT,
            true
        )
        popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        popup.isOutsideTouchable = true
        accountPopup = popup
        popup.showAsDropDown(anchor, 0, 8, Gravity.END)
    }

    /** Updates the profile avatar: first letter of the signed-in email, or a person icon. */
    private fun updateAvatar() {
        val email = AuthManager.currentEmail()
        if (email != null) {
            avatarLetter.text = email.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            avatarLetter.backgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.browser_primary_container))
            avatarLetter.visibility = View.VISIBLE
            avatarPerson.visibility = View.GONE
        } else {
            avatarLetter.visibility = View.GONE
            avatarPerson.visibility = View.VISIBLE
        }
    }

    /** Toggles a bookmark for the current page (adds it, or removes it if already saved). */
    private fun toggleBookmark() {
        val url = webview.url ?: return
        val title = webview.title?.takeIf { it.isNotBlank() } ?: url
        if (url.startsWith("file:///android_asset/") || url.isBlank()) {
            Toast.makeText(this, "Cannot bookmark this page", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val existing = db.bookmarkDao().findByUrl(url)
            if (existing != null) {
                db.bookmarkDao().deleteByUrl(url)
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Bookmark removed", Toast.LENGTH_SHORT).show()
                }
            } else {
                db.bookmarkDao().insert(Bookmark(title = title, url = url))
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Bookmarked", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        // Apply the user's saved Dark mode choice before the UI is created.
        if (Prefs.isDarkModeSet(this)) {
            AppCompatDelegate.setDefaultNightMode(
                if (Prefs.isDarkMode(this)) AppCompatDelegate.MODE_NIGHT_YES
                else AppCompatDelegate.MODE_NIGHT_NO
            )
        }
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        incognitoSupported = try {
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        } catch (e: Exception) {
            false
        }

        webview = findViewById(R.id.webview)
        addressBar = findViewById(R.id.addressBar)
        progress = findViewById(R.id.progress)
        tabCountView = findViewById(R.id.tabCount)
        lockIcon = findViewById(R.id.lockIcon)
        keyIcon = findViewById(R.id.keyIcon)
        avatarLetter = findViewById(R.id.avatarLetter)
        avatarPerson = findViewById(R.id.avatarPerson)
        toolbar = findViewById(R.id.toolbar)
        omnibox = findViewById(R.id.omnibox)
        tabButtonBadge = findViewById(R.id.tabButtonBadge)
        findBar = findViewById(R.id.findBar)
        findInput = findViewById(R.id.findInput)
        findCount = findViewById(R.id.findCount)
        tabSwitcherOverlay = findViewById(R.id.tabSwitcherOverlay)
        tabGrid = findViewById(R.id.tabGrid)
        switcherTabCount = findViewById(R.id.switcherTabCount)
        switcherNormalUnderline = findViewById(R.id.switcherNormalUnderline)
        switcherIncognitoUnderline = findViewById(R.id.switcherIncognitoUnderline)
        switcherIncognitoToggle = findViewById(R.id.switcherIncognitoToggle)
        initSearchOverlay()
        AdBlocker.init(applicationContext)

        val menuButton: ImageButton = findViewById(R.id.menuButton)
        val tabButton: FrameLayout = findViewById(R.id.tabButton)
        val profileAvatar: FrameLayout = findViewById(R.id.profileAvatar)

        tabContainer = findViewById(R.id.tabContainer)
        setupDebugOverlay()

        // Tab switcher grid (2 columns, full-screen overlay).
        tabGrid.layoutManager = GridLayoutManager(this, 2)
        tabCardAdapter = TabCardAdapter(
            onOpen = { index -> switchToTab(index); hideTabSwitcher() },
            onClose = { index -> closeTab(index); refreshTabSwitcher() }
        )
        tabGrid.adapter = tabCardAdapter
        findViewById<View>(R.id.switcherNormalToggle).setOnClickListener {
            showingIncognitoList = false
            refreshTabSwitcher()
        }
        switcherIncognitoToggle.setOnClickListener {
            showingIncognitoList = true
            refreshTabSwitcher()
        }
        switcherIncognitoToggle.visibility = if (incognitoSupported) View.VISIBLE else View.GONE
        if (!incognitoSupported) {
            // The toggle sits in a wrapper row with its underline: hide the
            // whole wrapper so no blank half-row remains.
            (switcherIncognitoToggle.parent as? View)?.visibility = View.GONE
        }
        findViewById<View>(R.id.fabNewTab).setOnClickListener {
            createNewTab(showingIncognitoList)
            hideTabSwitcher()
        }

        // Find-in-page bar.
        findInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val q = s?.toString() ?: ""
                if (q.isEmpty()) {
                    webview.clearMatches()
                    findCount.text = "0/0"
                } else {
                    webview.findAllAsync(q)
                }
            }
        })
        findViewById<ImageButton>(R.id.findPrev).setOnClickListener { webview.findNext(false) }
        findViewById<ImageButton>(R.id.findNext).setOnClickListener { webview.findNext(true) }
        findViewById<ImageButton>(R.id.findClose).setOnClickListener { hideFindBar() }

        // Initialize first tab
        val initialWebView = findViewById<WebView>(R.id.webview)
        tabs.add(initialWebView)
        setupWebView(initialWebView, incognito = false)

        // Restore previously open tabs (unlimited tabs survive app restarts);
        // only the active tab loads immediately, the rest load on first switch.
        val savedTabs = if (savedInstanceState == null) Prefs.loadOpenTabs(this) else null
        if (savedTabs != null && savedTabs.first.isNotEmpty()) {
            val (urls, current) = savedTabs
            initialWebView.tag = urls[0]
            for (i in 1 until urls.size) {
                val wv = WebView(this)
                wv.layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                setupWebView(wv, incognito = false)
                wv.tag = urls[i]
                tabs.add(wv)
                tabContainer.addView(wv)
            }
            switchToTab(current)
        } else {
            if (savedInstanceState == null) webview.loadUrl(homeUrl())
            updateTabCount()
        }

        tabButton.setOnClickListener { showTabSwitcher() }
        profileAvatar.setOnClickListener { showAccountMenu(profileAvatar) }

        addressBar.setOnEditorActionListener { _, _, _ -> loadFromBar(); true }
        menuButton.setOnClickListener { showMenu(menuButton) }

        SyncScheduler.schedule(this)
        maybeAskPin()

        // Open a URL passed by History/Bookmarks (ACTION_VIEW) in the current tab.
        intent?.data?.toString()?.takeIf { it.isNotBlank() }?.let { webview.loadUrl(it) }
    }

    override fun onResume() {
        AdBlocker.refreshEnabled(this)
        tabs.forEach { syncAdShield(it); syncYkPlayerScript(it) }
        debugOverlay?.visibility = if (YkPlayerPrefs.isDebug(this)) View.VISIBLE else View.GONE
        super.onResume()
        updateAvatar()
        updateToolbarForCurrentTab()
    }

    override fun onStop() {
        ykPlayer?.pause()
        super.onStop()
    }

    override fun onDestroy() {
        releaseYkPlayer()
        menuPopup?.dismiss()
        accountPopup?.dismiss()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.data?.toString()?.takeIf { it.isNotBlank() }?.let { webview.loadUrl(it) }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun setupWebView(web: WebView, incognito: Boolean) {
        if (incognito && incognitoSupported) {
            // True incognito: its own profile (own cookies/storage). Must be set
            // before the WebView loads anything.
            try {
                WebViewCompat.setProfile(web, INCOGNITO_PROFILE)
            } catch (e: Exception) {
                // Fall through with a plain WebView; the tab is still gated
                // (no history/login/cookie capture) by the isIncognito checks.
            }
        }
        if (defaultUserAgent == null) {
            defaultUserAgent = web.settings.userAgentString
        }
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.useWideViewPort = true
        web.settings.loadWithOverviewMode = true
        // window.open() opens a real new tab (UC-style) instead of replacing this page.
        web.settings.setSupportMultipleWindows(true)
        web.settings.javaScriptCanOpenWindowsAutomatically = true
        // Remember only WHEN the user last tapped this tab (for delayed window.open);
        // the listener returns false so the touch still reaches the page.
        web.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                lastTapTime[web] = SystemClock.uptimeMillis()
            }
            false
        }
        CookieManager.getInstance().setAcceptCookie(true)

        // Login capture runs only on normal tabs, and only while auto-save is on.
        if (!incognito && Prefs.isLoginAutoSave(this)) {
            web.addJavascriptInterface(
                LoginCaptureJs(
                    onCapture = { host, user, pass -> runOnUiThread { onLoginAttempt(host, user, pass) } },
                    onSuccess = { host, user, pass -> runOnUiThread { onLoginSucceeded(host, user, pass) } }
                ),
                "AndroidLoginCapture"
            )
        }
        if (!incognito) {
            web.addJavascriptInterface(
                HomeJs(
                    db, this,
                    onVoiceSearch = { runOnUiThread { startVoiceSearch() } },
                    onAction = { action -> runOnUiThread { handleHomeAction(action) } },
                    incognitoSupported = { incognitoSupported }
                ),
                "AndroidHome"
            )
        }

        web.addJavascriptInterface(
            YkPlayerJs(
                resolve = { src -> resolveYkMedia(web, src) },
                onPlay = { url, startSec, title, l, t, w, h, dpr ->
                    runOnUiThread { showYkPlayer(web, url, startSec, title, l, t, w, h, dpr) }
                },
                onRect = { l, t, w, h, dpr -> runOnUiThread { updateYkRect(web, l, t, w, h, dpr) } },
                onStop = { runOnUiThread { if (web == ykPlayerWeb) releaseYkPlayer() } },
                onMedia = { url, kind, pageUrl -> recordMedia(web, url, kind, pageUrl) },
                onLog = { msg -> ykDebug(msg) }
            ),
            "YKPlayer"
        )
        syncAdShield(web)
        syncYkPlayerScript(web)

        web.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            startDownload(url, userAgent, contentDisposition, mimeType, incognito)
        }

        web.setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
            if (web == webview) {
                findCount.text = if (numberOfMatches > 0) {
                    "${activeMatchOrdinal + 1}/$numberOfMatches"
                } else {
                    "0/0"
                }
            }
        }

        web.webViewClient = object : WebViewClient() {
            // Remember the latest video stream URL the page requests (m3u8 / mpd / mp4 ...),
            // for sites whose <video> uses a blob: source. Never blocks anything.
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                AdBlocker.check(request)?.let { return it }
                val u = request.url.toString()
                val path = u.substringBefore('?').lowercase()
                val isMediaExt = path.endsWith(".m3u8") || path.endsWith(".mpd") ||
                    path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".mkv") ||
                    path.endsWith(".mov") || path.endsWith(".m4v") || path.endsWith(".flv") ||
                    path.endsWith(".mp3") || path.endsWith(".m4a")
                if (isMediaExt) {
                    val kind = when {
                        path.endsWith(".m3u8") -> "hls_media"
                        path.endsWith(".mpd") -> "dash"
                        else -> "file"
                    }
                    recordMedia(view, u, kind, view.url ?: "")
                } else {
                    // Extension-less stream: a ranged request for video/audio.
                    val headers = request.requestHeaders
                    val accept = headers["Accept"] ?: ""
                    if (headers.containsKey("Range") &&
                        (accept.contains("video") || accept.contains("audio") ||
                            accept.contains("*/*"))
                    ) {
                        recordMedia(view, u, "file", view.url ?: "")
                    }
                }
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                val scheme = request.url.scheme?.lowercase() ?: return false
                return when {
                    // Normal web navigation: let WebView load it itself so server
                    // redirects collapse into one history entry (no back-loop).
                    scheme == "http" || scheme == "https" || scheme == "about" ||
                        scheme == "javascript" || scheme == "data" -> false
                    scheme == "file" && url.startsWith("file:///android_asset/") -> false
                    scheme == "intent" -> handleIntentUrl(view, request, url)
                    // A web page must not open local files.
                    scheme == "file" || scheme == "content" -> true
                    else -> handleExternalScheme(request, url)
                }
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                mediaByTab.remove(view)
                if (view == ykPlayerWeb) releaseYkPlayer()
                if (AdBlocker.enabled && !adShieldHandlers.containsKey(view) &&
                    !url.startsWith("file:///android_asset/")
                ) {
                    view.evaluateJavascript(ADSHIELD_JS, null)
                }
                // Document-start script unsupported on this WebView: fallback injection.
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
                    !url.startsWith("file:///android_asset/")
                ) {
                    view.evaluateJavascript(YK_PLAYER_JS, null)
                }
                favicon?.let { faviconMap[view] = it }
                if (view == webview) updateToolbarForCurrentTab()
            }

            override fun onPageFinished(view: WebView, url: String) {
                val isHome = url.startsWith("file:///android_asset/")
                // Fallback injection only when document-start scripts are unsupported
                // (the script itself guards against double-install).
                if (!isHome && !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    view.evaluateJavascript(YK_PLAYER_JS, null)
                }
                if (view == webview) {
                    if (isHome) addressBar.setText("") else addressBar.setText(url)
                    updateToolbarForCurrentTab()
                }
                if (!isHome && !isIncognito(view)) {
                    if (Prefs.isLoginAutoSave(this@MainActivity)) {
                        view.evaluateJavascript(LOGIN_CAPTURE_JS, null)
                    }
                    lifecycleScope.launch { recordVisit(view.title ?: url, url) }
                    checkPendingLoginAfterNavigation(view, url)
                    // Auto-fill saved login for this host
                    lifecycleScope.launch {
                        try {
                            val host = Uri.parse(url).host ?: return@launch
                            val saved = withContext(Dispatchers.IO) { db.loginDao().findByHost(host) }
                            if (saved != null) {
                                val password = withContext(Dispatchers.IO) {
                                    CryptoManager.decrypt(saved.passwordEncrypted)
                                }
                                view.evaluateJavascript(
                                    buildAutofillJs(saved.username, password), null)
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(this@MainActivity,
                                        "Login auto-filled for $host", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } catch (e: Exception) { /* skip */ }
                    }
                }
                if (!isIncognito(view)) captureThumbnail(view)
                view.favicon?.let { faviconMap[view] = it }
                updateTabCount()
                saveTabs()
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
                if (icon != null) {
                    faviconMap[view] = icon
                    if (tabSwitcherOverlay.visibility == View.VISIBLE) refreshTabSwitcher()
                }
            }

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                // Only update progress for current tab
                if (view == webview) {
                    progress.progress = newProgress
                    progress.visibility = if (newProgress == 100) View.GONE else View.VISIBLE
                }
            }

            override fun onCreateWindow(
                view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message
            ): Boolean {
                val now = SystemClock.uptimeMillis()
                // A tap up to 8 s ago still counts (countdown buttons open late).
                val tappedRecently = now - (lastTapTime[view] ?: 0L) <= 8000
                if (!isUserGesture && !tappedRecently) return false
                // Spam guard: at most 3 new windows per 10 s from one page.
                val times = popupTimes.getOrPut(view) { mutableListOf() }
                times.removeAll { now - it > 10_000 }
                if (times.size >= 3) return false
                times.add(now)
                val newTab = createWindowTab(view, isIncognito(view))
                (resultMsg.obj as WebView.WebViewTransport).webView = newTab
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView) {
                val idx = tabs.indexOf(window)
                if (idx >= 0) closeTab(idx)
            }
        }
    }

    /** intent:// links: fallback URL (on a real tap only), else the target app. */
    private fun handleIntentUrl(view: WebView, request: WebResourceRequest, url: String): Boolean {
        val intent = try {
            Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
        } catch (e: Exception) {
            return true
        }
        if (!request.hasGesture()) return true
        val fallback = intent.getStringExtra("browser_fallback_url")
        if (fallback != null &&
            (fallback.startsWith("http://") || fallback.startsWith("https://"))
        ) {
            view.loadUrl(fallback)
            return true
        }
        // Drop the selector/component so a page cannot force a specific component.
        intent.selector = null
        intent.component = null
        return try {
            if (intent.resolveActivity(packageManager) != null) startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            true
        }
    }

    /** fb://, whatsapp://, tel:, mailto: ... — only on a real tap, never silently. */
    private fun handleExternalScheme(request: WebResourceRequest, url: String): Boolean {
        if (!request.hasGesture()) return true
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            true
        } catch (e: ActivityNotFoundException) {
            true
        }
    }

    /** 1/3-scale thumbnail of a normal tab for the tab switcher grid. */
    private fun captureThumbnail(web: WebView) {
        try {
            val w = (web.width / 3).coerceAtLeast(1)
            val h = (web.height / 3).coerceAtLeast(1)
            if (w < 10 || h < 10) return
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
            val canvas = Canvas(bmp)
            canvas.scale(1f / 3f, 1f / 3f)
            web.draw(canvas)
            thumbMap[web] = bmp
        } catch (e: Exception) { /* skip */ }
    }

    /** Toolbar state for the current tab: lock/eye icon, green saved-login key, incognito chrome. */
    private fun updateToolbarForCurrentTab() {
        val incognito = isCurrentIncognito()
        val url = webview.url ?: ""
        val isHome = url.startsWith("file:///android_asset/")
        // Incognito chrome: whole window goes dark.
        if (incognito) {
            toolbar.setBackgroundColor(Color.parseColor(INCOGNITO_BG))
            omnibox.setBackgroundResource(R.drawable.bg_omnibox_incognito)
            tabButtonBadge.setBackgroundResource(R.drawable.bg_tab_badge_incognito)
            addressBar.setTextColor(Color.parseColor(INCOGNITO_TEXT))
            addressBar.setHintTextColor(Color.parseColor("#9AA0A6"))
            lockIcon.setColorFilter(Color.parseColor(INCOGNITO_TEXT))
            window.statusBarColor = Color.parseColor(INCOGNITO_BG)
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            toolbar.setBackgroundColor(
                ContextCompat.getColor(this, R.color.browser_bg))
            omnibox.setBackgroundResource(R.drawable.bg_omnibox)
            tabButtonBadge.setBackgroundResource(R.drawable.bg_tab_badge)
            addressBar.setTextColor(resolveColor(android.R.attr.textColorPrimary))
            addressBar.setHintTextColor(resolveColor(android.R.attr.textColorSecondary))
            lockIcon.setColorFilter(resolveColor(android.R.attr.textColorSecondary))
            window.statusBarColor = ContextCompat.getColor(this, R.color.browser_bg)
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        // Left icon: eye-off in incognito, lock on https, search otherwise.
        lockIcon.setImageResource(
            when {
                incognito -> R.drawable.ic_eye_off
                url.startsWith("https://") -> R.drawable.ic_lock
                else -> R.drawable.ic_search
            }
        )
        // Green key: silent mark that this site has a saved login (normal tabs only).
        if (incognito || isHome || url.isBlank()) {
            keyIcon.visibility = View.GONE
        } else {
            val host = try { Uri.parse(url).host } catch (e: Exception) { null }
            val checkUrl = url
            if (host != null) {
                lifecycleScope.launch(Dispatchers.IO) {
                    val hasLogin = db.loginDao().findByHost(host) != null
                    withContext(Dispatchers.Main) {
                        if (webview.url == checkUrl) {
                            keyIcon.visibility = if (hasLogin) View.VISIBLE else View.GONE
                        }
                    }
                }
            } else {
                keyIcon.visibility = View.GONE
            }
        }
    }

    private fun createNewTab(incognito: Boolean = false) {
        if (incognito && !incognitoSupported) {
            Toast.makeText(this, "এই ডিভাইসে ইনকগনিটো সমর্থিত নয়", Toast.LENGTH_SHORT).show()
            return
        }
        val newWebView = WebView(this)
        newWebView.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        if (incognito) incognitoTabs.add(newWebView)
        setupWebView(newWebView, incognito)
        tabs.add(newWebView)
        tabContainer.addView(newWebView)
        switchToTab(tabs.size - 1)
        newWebView.loadUrl(if (incognito) INCOGNITO_URL else homeUrl())
    }

    /** A popup tab opened by window.open: created right after its opener, no URL
     *  loaded here — WebView loads the URL itself through the transport. */
    private fun createWindowTab(opener: WebView, incognito: Boolean): WebView {
        val wv = WebView(this)
        wv.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        if (incognito) incognitoTabs.add(wv)
        setupWebView(wv, incognito)
        val insertAt = (tabs.indexOf(opener) + 1).coerceIn(0, tabs.size)
        tabs.add(insertAt, wv)
        tabContainer.addView(wv)
        openerOf[wv] = opener
        switchToTab(insertAt)
        return wv
    }

    private fun switchToTab(index: Int) {
        if (index < 0 || index >= tabs.size) return
        releaseYkPlayer()
        // Capture the outgoing tab's thumbnail before hiding it.
        if (!isIncognito(webview)) captureThumbnail(webview)
        currentTabIndex = index
        webview = tabs[index]
        for (i in tabs.indices) {
            tabs[i].visibility = if (i == index) View.VISIBLE else View.GONE
        }
        // Lazily load a restored tab the first time it is opened.
        val pending = webview.tag as? String
        if (webview.url == null && pending != null) {
            webview.tag = null
            webview.loadUrl(if (pending == HOME_URL) homeUrl() else pending)
        }
        val url = webview.url
        if (url != null && !url.startsWith("file:///android_asset/")) {
            addressBar.setText(url)
        } else {
            addressBar.setText("")
        }
        progress.visibility = View.GONE
        hideFindBar()
        updateToolbarForCurrentTab()
        updateTabCount()
        saveTabs()
    }

    private fun closeTab(index: Int) {
        if (index < 0 || index >= tabs.size) return
        val wasIncognito = isIncognito(tabs[index])
        if (tabs.size <= 1) {
            // Don't close last tab, just load home
            webview.loadUrl(if (wasIncognito) INCOGNITO_URL else homeUrl())
            saveTabs()
            return
        }
        val wv = tabs[index]
        val opener = openerOf[wv]
        if (wv == ykPlayerWeb) releaseYkPlayer()
        mediaByTab.remove(wv)
        adShieldHandlers.remove(wv)?.remove()
        ykPlayerHandlers.remove(wv)?.remove()
        openerOf.remove(wv)
        openerOf.entries.removeAll { it.value == wv }
        lastTapTime.remove(wv)
        popupTimes.remove(wv)
        tabContainer.removeView(wv)
        wv.stopLoading()
        wv.destroy()
        tabs.removeAt(index)
        incognitoTabs.remove(wv)
        desktopTabs.remove(wv)
        thumbMap.remove(wv)
        faviconMap.remove(wv)
        if (index < currentTabIndex) currentTabIndex--
        if (currentTabIndex >= tabs.size) currentTabIndex = tabs.size - 1
        // A popup tab closes back to the tab that opened it.
        val openerIndex = if (opener != null) tabs.indexOf(opener) else -1
        if (openerIndex >= 0) switchToTab(openerIndex) else switchToTab(currentTabIndex)
        // Last incognito tab closed: wipe the whole incognito profile.
        // webkit 1.9.0: deleteProfile(name) only (the executor+callback
        // overload arrived in a later webkit version).
        if (wasIncognito && incognitoTabs.isEmpty() && incognitoSupported) {
            try {
                ProfileStore.getInstance().deleteProfile(INCOGNITO_PROFILE)
            } catch (e: Exception) { /* skip */ }
        }
    }

    /** Toolbar badge = number of NORMAL tabs (Chrome behaviour). */
    private fun updateTabCount() {
        val normalCount = tabs.count { !isIncognito(it) }
        tabCountView.text = normalCount.toString()
        if (::switcherTabCount.isInitialized) {
            switcherTabCount.text = normalCount.toString()
        }
    }

    // ---- Tab switcher (full-screen overlay) ----

    private fun showTabSwitcher() {
        closeSearchOverlay()
        showingIncognitoList = isCurrentIncognito()
        tabSwitcherOverlay.visibility = View.VISIBLE
        refreshTabSwitcher()
    }

    private fun hideTabSwitcher() {
        tabSwitcherOverlay.visibility = View.GONE
    }

    private fun refreshTabSwitcher() {
        if (tabSwitcherOverlay.visibility != View.VISIBLE) return
        switcherNormalUnderline.visibility =
            if (showingIncognitoList) View.INVISIBLE else View.VISIBLE
        switcherIncognitoUnderline.visibility =
            if (showingIncognitoList) View.VISIBLE else View.INVISIBLE
        val indices = tabs.indices.filter { isIncognito(tabs[it]) == showingIncognitoList }
        val data = indices.map { i ->
            val wv = tabs[i]
            val rawTitle = wv.title?.takeIf { it.isNotBlank() }
                ?: wv.url?.takeIf { it.isNotBlank() }
                ?: (wv.tag as? String)?.takeIf { it.isNotBlank() }
                ?: "New tab"
            TabCardData(
                index = i,
                title = rawTitle,
                url = wv.url ?: (wv.tag as? String) ?: "",
                favicon = faviconMap[wv],
                letter = (rawTitle.firstOrNull()?.uppercaseChar()?.toString() ?: "N"),
                thumb = thumbMap[wv],
                isCurrent = i == currentTabIndex
            )
        }
        tabCardAdapter.submit(data)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** Persists open-tab URLs so unlimited tabs survive an app restart (normal tabs only). */
    private fun saveTabs() {
        val normalTabs = tabs.filter { !isIncognito(it) }
        val urls = normalTabs.map { stripThemeParam(it.url ?: (it.tag as? String) ?: HOME_URL) }
        val current = if (isCurrentIncognito()) 0
        else normalTabs.indexOf(webview).coerceIn(0, (urls.size - 1).coerceAtLeast(0))
        Prefs.saveOpenTabs(this, urls, current)
    }

    override fun onBackPressed() {
        when {
            playerFullscreen -> setYkFullscreen(false)
            searchOpen -> closeSearchOverlay()
            tabSwitcherOverlay.visibility == View.VISIBLE -> hideTabSwitcher()
            findBar.visibility == View.VISIBLE -> hideFindBar()
            webview.canGoBack() -> webview.goBack()
            // A popup tab with no history left closes back to its opener.
            openerOf[webview]?.let { tabs.contains(it) } == true -> closeTab(currentTabIndex)
            else -> super.onBackPressed()
        }
    }

    private fun loadFromBar() {
        var input = addressBar.text.toString().trim()
        if (input.isEmpty()) return
        val isUrl = input.contains("://") || (input.contains(".") && !input.contains(" "))
        if (!isUrl && !isCurrentIncognito()) RecentSearches.add(this, input)
        if (!input.contains("://")) {
            input = if (isUrl) "https://$input"
            else "https://www.google.com/search?q=" + URLEncoder.encode(input, "UTF-8")
        }
        closeSearchOverlay(restoreText = false)
        webview.loadUrl(input)
    }

    // ---- YKBrowser video player (takes over the website's player) ----

    /** One detected video URL on a tab: kind is hls_master / hls_media / dash / file. */
    private data class MediaInfo(
        val url: String,
        val kind: String,
        val pageUrl: String,
        val seenAt: Long = System.currentTimeMillis()
    )

    /** Per-tab media list (newest first when read), max 20 URLs per tab, deduped. */
    private val mediaByTab = ConcurrentHashMap<WebView, LinkedHashMap<String, MediaInfo>>()
    private val adShieldHandlers = HashMap<WebView, ScriptHandler>()
    private val ykPlayerHandlers = HashMap<WebView, ScriptHandler>()

    /** Installs / removes the document-start ad shield script on a tab to match the setting. */
    private fun syncAdShield(web: WebView) {
        val want = AdBlocker.enabled
        val has = adShieldHandlers.containsKey(web)
        if (want && !has) {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                try {
                    adShieldHandlers[web] =
                        WebViewCompat.addDocumentStartJavaScript(web, ADSHIELD_JS, setOf("*"))
                } catch (e: Exception) { /* older WebView: onPageStarted fallback below */ }
            }
        } else if (!want && has) {
            adShieldHandlers.remove(web)?.remove()
        }
    }

    /** Installs / removes the document-start YK player script, like syncAdShield. */
    private fun syncYkPlayerScript(web: WebView) {
        val want = YkPlayerPrefs.isEnabled(this)
        val has = ykPlayerHandlers.containsKey(web)
        if (want && !has) {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                try {
                    ykPlayerHandlers[web] =
                        WebViewCompat.addDocumentStartJavaScript(web, YK_PLAYER_JS, setOf("*"))
                } catch (e: Exception) { /* older WebView: onPageStarted fallback */ }
            }
        } else if (!want && has) {
            ykPlayerHandlers.remove(web)?.remove()
        }
    }

    /** Records a detected video URL for a tab (JS bridge + shouldInterceptRequest). */
    private fun recordMedia(web: WebView, url: String, kind: String, pageUrl: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        try {
            val host = Uri.parse(url).host ?: return
            if (AdBlocker.isBlocked(host)) return
        } catch (e: Exception) {
            return
        }
        // Segments / keys / subtitles / images are not videos.
        val path = url.substringBefore('?').lowercase()
        if (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".aac") ||
            path.endsWith(".vtt") || path.endsWith(".webvtt") || path.endsWith(".key") ||
            path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") ||
            path.endsWith(".gif") || path.endsWith(".webp")
        ) return
        val map = mediaByTab.getOrPut(web) { LinkedHashMap() }
        synchronized(map) {
            map.remove(url)
            map[url] = MediaInfo(url, kind, pageUrl)
            while (map.size > 20) {
                val oldest = map.keys.firstOrNull() ?: break
                map.remove(oldest)
            }
        }
    }

    /** This tab's media list, newest first. */
    private fun mediaList(web: WebView): List<MediaInfo> {
        val map = mediaByTab[web] ?: return emptyList()
        synchronized(map) { return map.values.reversed() }
    }

    private fun kindOfUrl(url: String): String {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".m3u8") -> "hls_media"
            path.endsWith(".mpd") -> "dash"
            else -> "file"
        }
    }

    /** Best URL for a tab: hls_master > dash > hls_media > file, same-page first. */
    private fun pickBestMedia(list: List<MediaInfo>, pageUrl: String): MediaInfo? {
        for (kind in listOf("hls_master", "dash", "hls_media", "file")) {
            list.firstOrNull { it.kind == kind && it.pageUrl == pageUrl }?.let { return it }
            list.firstOrNull { it.kind == kind }?.let { return it }
        }
        return null
    }

    /** Player debug: Log.d always; on-screen overlay only when the switch is on. */
    private var debugOverlay: TextView? = null
    private fun setupDebugOverlay() {
        val tv = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#CC000000"))
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(dp(8), dp(4), dp(8), dp(4))
            visibility = if (YkPlayerPrefs.isDebug(this@MainActivity)) View.VISIBLE else View.GONE
        }
        tabContainer.addView(
            tv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
            )
        )
        debugOverlay = tv
    }

    private fun ykDebug(msg: String) {
        Log.d("YKPlayer", msg)
        if (!YkPlayerPrefs.isDebug(this)) return
        runOnUiThread {
            debugOverlay?.let {
                it.visibility = View.VISIBLE
                it.text = msg.take(200)
            }
        }
    }

    private var ykPlayer: YkPlayerView? = null
    private var ykPlayerWeb: WebView? = null
    private var playerFullscreen = false
    private var playerRect = FloatArray(5)
    /** The media the open player is playing (kind decides the download path). */
    private var currentMedia: MediaInfo? = null
    private var currentMediaTitle: String = ""
    private var foundDialog: AlertDialog? = null

    /** Called from the page (binder thread): a playable URL for this <video>, or null to leave the site's player alone. */
    private fun resolveYkMedia(web: WebView, src: String): String? {
        if (!YkPlayerPrefs.isEnabled(this)) return null
        if (web != webview || ykPlayer != null) return null
        val pageUrl = web.url ?: ""
        if (src.startsWith("http://") || src.startsWith("https://")) {
            val path = src.substringBefore('?').lowercase()
            val notVideo = path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                path.endsWith(".png") || path.endsWith(".gif") || path.endsWith(".webp") ||
                path.endsWith(".js") || path.endsWith(".css") || path.endsWith(".svg")
            if (!notVideo) {
                recordMedia(web, src, kindOfUrl(src), pageUrl)
                return src
            }
        }
        // blob: / empty source -> best of this tab's detected media.
        val pick = pickBestMedia(mediaList(web), pageUrl)
        if (pick == null) {
            ykDebug("no_source: " + src.take(80))
            return null
        }
        return pick.url
    }

    private fun showYkPlayer(
        web: WebView, url: String, startSec: Double, title: String,
        l: Double, t: Double, w: Double, h: Double, dpr: Double
    ) {
        if (web != webview) return
        releaseYkPlayer()
        playerRect = floatArrayOf(l.toFloat(), t.toFloat(), w.toFloat(), h.toFloat(), dpr.toFloat())
        val kind = mediaList(web).firstOrNull { it.url == url }?.kind ?: kindOfUrl(url)
        currentMedia = MediaInfo(url, kind, web.url ?: "")
        currentMediaTitle = title
        ykDebug("source: $kind " + (try { Uri.parse(url).host } catch (e: Exception) { url }))
        val v = YkPlayerView(this)
        ykPlayer = v
        ykPlayerWeb = web
        v.canDownload = true
        v.onFullscreenClick = { setYkFullscreen(!playerFullscreen) }
        v.onPipClick = { enterYkPip() }
        v.onDownloadClick = {
            currentMedia?.let { downloadMediaInfo(it, currentMediaTitle) }
                ?: Toast.makeText(this, "ডাউনলোডের লিংক পাওয়া যায়নি", Toast.LENGTH_SHORT).show()
        }
        v.onQualityClick = { ykPlayer?.showQualityDialog() }
        v.onOtherLinkClick = { showOtherVideoLinks() }
        v.onFatalError = { msg ->
            v.post {
                if (ykPlayer === v) {
                    ykDebug("exoplayer error: $msg")
                    if (YkPlayerPrefs.isDebug(this)) {
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, "এই ভিডিও YKBrowser প্লেয়ারে চলছে না, সাইটের প্লেয়ারে চলবে",
                            Toast.LENGTH_SHORT).show()
                    }
                    releaseYkPlayer(failed = true)
                }
            }
        }
        tabContainer.addView(v, FrameLayout.LayoutParams(1, 1))
        placeYkPlayer()
        v.start(url, (startSec * 1000).toLong(), web.settings.userAgentString,
            web.url ?: "", web.url ?: "", isIncognito(web))
        if (isOnMobileData()) {
            Toast.makeText(this, "আপনি মোবাইল ডেটায় ভিডিও দেখছেন", Toast.LENGTH_SHORT).show()
        }
    }

    /** "অন্য ভিডিও লিংক": this tab's detected media; picking one plays it in YK Player. */
    private fun showOtherVideoLinks() {
        val web = ykPlayerWeb ?: webview
        val list = mediaList(web)
        if (list.isEmpty()) {
            Toast.makeText(this, "এই পেজে আর কোনো ভিডিও লিংক পাওয়া যায়নি", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = list.map { info ->
            val host = try { Uri.parse(info.url).host ?: info.url } catch (e: Exception) { info.url }
            val kindLabel = when (info.kind) {
                "hls_master" -> "HLS মাস্টার"
                "hls_media" -> "HLS"
                "dash" -> "DASH"
                else -> "ফাইল"
            }
            "$kindLabel · $host"
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("অন্য ভিডিও লিংক")
            .setItems(labels) { _, which ->
                playMediaDirect(web, list[which])
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    /** Plays a detected media URL in YK Player (fullscreen, from the current position). */
    private fun playMediaDirect(web: WebView, info: MediaInfo) {
        val posSec = (ykPlayer?.currentPositionMs() ?: 0L) / 1000.0
        val rect = playerRect
        showYkPlayer(web, info.url, posSec, currentMediaTitle,
            rect[0].toDouble(), rect[1].toDouble(), rect[2].toDouble(),
            rect[3].toDouble(), rect[4].toDouble())
    }

    /** Browser ⋮ menu → "ভিডিও পাওয়া গেছে (N)": Play / Download per detected video. */
    private fun showFoundVideosSheet(list: List<MediaInfo>) {
        val ctx = this
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(ctx).apply { addView(container) }
        for (info in list) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val padV = dp(8)
                setPadding(0, padV, 0, padV)
            }
            val host = try { Uri.parse(info.url).host ?: info.url } catch (e: Exception) { info.url }
            val kindLabel = when (info.kind) {
                "hls_master" -> "HLS"
                "hls_media" -> "HLS"
                "dash" -> "DASH"
                else -> "ফাইল"
            }
            val tv = TextView(ctx).apply {
                text = "$kindLabel · $host"
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val playBtn = Button(ctx).apply {
                text = "চালান"
                setOnClickListener { foundDialog?.dismiss(); playMediaDirect(webview, info) }
            }
            val dlBtn = Button(ctx).apply {
                text = "ডাউনলোড"
                setOnClickListener {
                    foundDialog?.dismiss()
                    downloadMediaInfo(info, webview.title ?: "video")
                }
            }
            row.addView(tv)
            row.addView(playBtn)
            row.addView(dlBtn)
            container.addView(row)
        }
        foundDialog = MaterialAlertDialogBuilder(this)
            .setTitle("ভিডিও পাওয়া গেছে")
            .setView(scroll)
            .setNegativeButton("বন্ধ", null)
            .show()
    }

    // ---- Player / found-video downloads ----

    private fun mimeFor(url: String): String {
        val ext = MimeTypeMap.getFileExtensionFromUrl(url)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "video/mp4"
    }

    /** File name from the page title (bad chars stripped, max 100 chars) + real extension. */
    private fun playerFileName(title: String, url: String): String {
        val clean = title.replace(Regex("[/\\\\:*?\"<>|\\p{Cntrl}]"), " ")
            .trim().take(100).ifEmpty { "video" }
        val ext = MimeTypeMap.getFileExtensionFromUrl(url).takeIf { it.isNotEmpty() } ?: "mp4"
        return "$clean.$ext"
    }

    private fun cookieFor(web: WebView, url: String): String? =
        if (isIncognito(web)) null else CookieManager.getInstance().getCookie(url)

    /** One download path for a detected video, by kind (player button + found sheet). */
    private fun downloadMediaInfo(info: MediaInfo, title: String) {
        val web = webview
        when (info.kind) {
            "dash" -> Toast.makeText(
                this, "এই ধরনের ভিডিও ডাউনলোড এখনো সমর্থিত নয়", Toast.LENGTH_LONG
            ).show()
            "file" -> {
                startDownload(
                    info.url, web.settings.userAgentString, null, mimeFor(info.url),
                    isIncognito(web), fileName = playerFileName(title, info.url)
                )
            }
            else -> {
                lifecycleScope.launch {
                    try {
                        val inspect = withContext(Dispatchers.IO) {
                            HlsDownloader.inspect(
                                info.url, web.url, web.settings.userAgentString,
                                cookieFor(web, info.url), isIncognito(web)
                            )
                        }
                        if (inspect.isLive) {
                            Toast.makeText(this@MainActivity,
                                "লাইভ স্ট্রিম ডাউনলোড হয় না", Toast.LENGTH_LONG).show()
                            return@launch
                        }
                        if (inspect.isMaster && inspect.variants.isNotEmpty()) {
                            showHlsQualityDialog(info, inspect, title)
                        } else {
                            startHlsDownload(info, null, title)
                        }
                    } catch (e: Exception) {
                        Toast.makeText(this@MainActivity,
                            "ডাউনলোড শুরু করা যায়নি: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    /** HLS master: quality dialog (resolution + estimated size, then HLS downloader). */
    private fun showHlsQualityDialog(
        info: MediaInfo, inspect: HlsDownloader.InspectResult, title: String
    ) {
        val sorted = inspect.variants.sortedByDescending { it.bandwidth }
        val labels = ArrayList<String>()
        labels.add("সেরা কোয়ালিটি (অটো)")
        sorted.forEach { v ->
            val res = if (v.height > 0) "${v.height}p" else "${v.bandwidth / 1000} kbps"
            val size = if (inspect.durationSec > 0) {
                " · আনুমানিক ${formatApproxSize((v.bandwidth * inspect.durationSec / 8).toLong())}"
            } else ""
            labels.add("$res$size")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("কোয়ালিটি বেছে নিন")
            .setItems(labels.toTypedArray()) { _, which ->
                val variant = if (which == 0) sorted.firstOrNull()?.url
                else sorted.getOrNull(which - 1)?.url
                startHlsDownload(info, variant, title)
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun formatApproxSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        if (bytes < 1024 * 1024) return "${bytes / 1024} KB"
        if (bytes < 1024 * 1024 * 1024) return "${bytes / (1024 * 1024)} MB"
        return String.format("%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }

    private fun startHlsDownload(info: MediaInfo, variantUrl: String?, title: String) {
        val web = webview
        val name = playerFileName(title, info.url)
            .substringBeforeLast('.', "video") + ".ts"
        HlsDownloader.start(
            this, info.url, name, "video/mp2t", web.url,
            web.settings.userAgentString, cookieFor(web, info.url),
            isIncognito(web), variantUrl
        )
        Toast.makeText(this, "ডাউনলোড শুরু হয়েছে", Toast.LENGTH_SHORT).show()
    }

    private fun updateYkRect(web: WebView, l: Double, t: Double, w: Double, h: Double, dpr: Double) {
        if (web != ykPlayerWeb) return
        playerRect = floatArrayOf(l.toFloat(), t.toFloat(), w.toFloat(), h.toFloat(), dpr.toFloat())
        placeYkPlayer()
    }

    /** Keeps the native player exactly over the page's <video> (CSS px * devicePixelRatio). */
    private fun placeYkPlayer() {
        val v = ykPlayer ?: return
        if (playerFullscreen) return
        val dpr = playerRect[4]
        val lp = (v.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(1, 1)
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = (playerRect[0] * dpr).roundToInt()
        lp.topMargin = (playerRect[1] * dpr).roundToInt()
        lp.width = (playerRect[2] * dpr).roundToInt().coerceAtLeast(1)
        lp.height = (playerRect[3] * dpr).roundToInt().coerceAtLeast(1)
        v.layoutParams = lp
    }

    private fun setYkFullscreen(on: Boolean) {
        val v = ykPlayer ?: return
        if (playerFullscreen == on) return
        playerFullscreen = on
        (v.parent as? ViewGroup)?.removeView(v)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            findViewById<ViewGroup>(android.R.id.content).addView(
                v, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            tabContainer.addView(v, FrameLayout.LayoutParams(1, 1))
            placeYkPlayer()
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        v.setFullscreenState(on)
    }

    private fun enterYkPip() {
        if (Build.VERSION.SDK_INT < 26) {
            Toast.makeText(this, "এই ফোনে মিনি উইন্ডো সমর্থিত নয়", Toast.LENGTH_SHORT).show()
            return
        }
        setYkFullscreen(true)
        try {
            enterPictureInPictureMode(
                PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build())
        } catch (e: Exception) { /* skip */ }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.O)
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        ykPlayer?.setPipMode(isInPictureInPictureMode)
    }

    private fun releaseYkPlayer(failed: Boolean = false) {
        val v = ykPlayer ?: return
        val web = ykPlayerWeb
        if (playerFullscreen) {
            playerFullscreen = false
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            WindowCompat.getInsetsController(window, window.decorView)
                .show(WindowInsetsCompat.Type.systemBars())
        }
        (v.parent as? ViewGroup)?.removeView(v)
        // The site's video resumes paused at the same time (seconds, fractional).
        val posSec = v.currentPositionMs() / 1000.0
        v.release()
        ykPlayer = null
        ykPlayerWeb = null
        currentMedia = null
        web?.evaluateJavascript(
            if (failed) "window.__ykFail&&window.__ykFail()" else "window.__ykRelease&&window.__ykRelease($posSec)",
            null)
    }

    private fun isOnMobileData(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    // ---- Chrome-style search page ----

    private fun initSearchOverlay() {
        searchOverlay = findViewById(R.id.searchOverlay)
        searchList = findViewById(R.id.searchList)
        clearIcon = findViewById(R.id.clearIcon)

        suggestionAdapter = SuggestionAdapter(
            onPick = { text ->
                addressBar.setText(text)
                addressBar.setSelection(text.length)
                loadFromBar()
            },
            onFill = { text ->
                addressBar.setText(text)
                addressBar.setSelection(text.length)
            },
            onRemove = { text ->
                RecentSearches.remove(this, text)
                refreshSuggestions(addressBar.text.toString())
            }
        )
        searchList.layoutManager = LinearLayoutManager(this)
        searchList.adapter = suggestionAdapter
        // Dragging the list hides the keyboard, like Chrome.
        searchList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) hideKeyboard()
            }
        })

        // Keep the first-focus (app start) away from the address bar so the search page
        // only opens when the person actually taps it.
        toolbar.isFocusable = true
        toolbar.isFocusableInTouchMode = true
        toolbar.requestFocus()

        addressBar.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) openSearchOverlay() else if (searchOpen) closeSearchOverlay()
        }
        addressBar.setOnClickListener { openSearchOverlay() }
        addressBar.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!searchOpen) return
                updateClearIcon()
                refreshSuggestions(s?.toString() ?: "")
            }
        })
        clearIcon.setOnClickListener {
            addressBar.setText("")
            addressBar.requestFocus()
        }
    }

    private fun handleHomeAction(action: String) {
        when (action) {
            "search" -> openSearchOverlay()
            "incognito" -> if (incognitoSupported) createNewTab(true)
            "history" -> startActivity(Intent(this, HistoryActivity::class.java))
            "bookmarks" -> startActivity(Intent(this, BookmarksActivity::class.java))
        }
    }

    private fun setToolbarButtonsVisible(visible: Boolean) {
        TransitionManager.beginDelayedTransition(toolbar as ViewGroup)
        val v = if (visible) View.VISIBLE else View.GONE
        findViewById<View>(R.id.profileAvatar).visibility = v
        findViewById<View>(R.id.tabButton).visibility = v
        findViewById<View>(R.id.menuButton).visibility = v
    }

    private fun updateClearIcon() {
        clearIcon.visibility =
            if (searchOpen && addressBar.text.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(addressBar.windowToken, 0)
    }

    /** Omnibox grows to full width, the search page rises in, keyboard opens. */
    private fun openSearchOverlay() {
        if (searchOpen) return
        searchOpen = true
        val lp = searchOverlay.layoutParams as FrameLayout.LayoutParams
        lp.topMargin = toolbar.bottom
        searchOverlay.layoutParams = lp

        val incognitoNow = isCurrentIncognito()
        suggestionAdapter.incognito = incognitoNow
        searchOverlay.setBackgroundColor(
            if (incognitoNow) Color.parseColor(INCOGNITO_BG)
            else ContextCompat.getColor(this, R.color.browser_bg))
        setToolbarButtonsVisible(false)
        updateClearIcon()

        searchOverlay.alpha = 0f
        searchOverlay.translationY = dp(24).toFloat()
        searchOverlay.visibility = View.VISIBLE
        searchOverlay.animate().alpha(1f).translationY(0f).setDuration(220)
            .setInterpolator(DecelerateInterpolator()).start()

        addressBar.requestFocus()
        addressBar.post {
            addressBar.selectAll()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(addressBar, InputMethodManager.SHOW_IMPLICIT)
        }
        refreshSuggestions(addressBar.text.toString())
    }

    private fun closeSearchOverlay(restoreText: Boolean = true) {
        if (!searchOpen) return
        searchOpen = false
        suggestJob?.cancel()
        setToolbarButtonsVisible(true)
        clearIcon.visibility = View.GONE
        searchOverlay.animate().alpha(0f).translationY(dp(12).toFloat()).setDuration(150)
            .withEndAction { if (!searchOpen) searchOverlay.visibility = View.GONE }.start()
        toolbar.requestFocus()   // takes focus off the address bar (listener sees hasFocus=false)
        hideKeyboard()
        if (restoreText) {
            val u = webview.url ?: ""
            addressBar.setText(if (u.startsWith("file:///android_asset/")) "" else u)
        }
    }

    /** Recent searches when empty; typed text + matching recents + live Google suggestions otherwise. */
    private fun refreshSuggestions(raw: String) {
        val q = raw.trim()
        val incognito = isCurrentIncognito()
        suggestJob?.cancel()
        val recents = if (incognito) emptyList() else RecentSearches.get(this)
        if (q.isEmpty() || q == (webview.url ?: "")) {
            suggestionAdapter.submit(recents.take(12).map { SuggestionItem(it, true) })
            return
        }
        val local = recents.filter { it.contains(q, ignoreCase = true) && !it.equals(q, true) }.take(3)
        val head = listOf(SuggestionItem(q, isRecent = false, isTyped = true)) +
            local.map { SuggestionItem(it, true) }
        suggestionAdapter.submit(head)
        if (incognito) return   // incognito: nothing is sent anywhere while typing
        suggestJob = lifecycleScope.launch {
            delay(250)
            val net = withContext(Dispatchers.IO) { fetchSuggestions(q) }
            if (!searchOpen) return@launch
            val extra = net.filter { n ->
                !n.equals(q, true) && local.none { it.equals(n, true) }
            }.take(8)
            suggestionAdapter.submit(head + extra.map { SuggestionItem(it, false) })
        }
    }

    private fun fetchSuggestions(q: String): List<String> = try {
        val url = URL("https://suggestqueries.google.com/complete/search?client=firefox&q=" +
            URLEncoder.encode(q, "UTF-8"))
        val c = url.openConnection() as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 3000
        val body = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        c.disconnect()
        val arr = JSONArray(body).getJSONArray(1)
        (0 until arr.length()).map { arr.getString(it) }
    } catch (e: Exception) {
        emptyList()
    }

    // ---- ⋮ menu (PopupWindow) ----

    /** Browser menu: top icon row + 9 items, every action real. */
    private fun showMenu(anchor: View) {
        menuPopup?.dismiss()
        val root = LayoutInflater.from(this).inflate(R.layout.popup_main_menu, null)
        val url = webview.url ?: ""
        val isHome = url.startsWith("file:///android_asset/")

        // Top icon row.
        val forwardBtn = root.findViewById<ImageButton>(R.id.menuForward)
        forwardBtn.isEnabled = webview.canGoForward()
        forwardBtn.alpha = if (webview.canGoForward()) 1f else 0.38f
        forwardBtn.setOnClickListener {
            menuPopup?.dismiss()
            if (webview.canGoForward()) webview.goForward()
        }
        val bookmarkBtn = root.findViewById<ImageButton>(R.id.menuBookmark)
        if (!isHome && url.isNotBlank()) {
            lifecycleScope.launch(Dispatchers.IO) {
                val saved = db.bookmarkDao().findByUrl(url) != null
                withContext(Dispatchers.Main) {
                    bookmarkBtn.setImageResource(
                        if (saved) R.drawable.ic_bookmark else R.drawable.ic_bookmark_border)
                    bookmarkBtn.setColorFilter(
                        if (saved) ContextCompat.getColor(this@MainActivity, R.color.browser_primary)
                        else resolveColor(android.R.attr.textColorSecondary))
                }
            }
        }
        bookmarkBtn.setOnClickListener { menuPopup?.dismiss(); toggleBookmark() }
        root.findViewById<ImageButton>(R.id.menuDownloads).setOnClickListener {
            menuPopup?.dismiss()
            startActivity(Intent(this@MainActivity, DownloadsActivity::class.java))
        }
        root.findViewById<ImageButton>(R.id.menuRefresh).setOnClickListener {
            menuPopup?.dismiss()
            webview.reload()
        }

        fun item(id: Int, action: () -> Unit) {
            root.findViewById<View>(id).setOnClickListener { menuPopup?.dismiss(); action() }
        }
        item(R.id.menuNewTab) { createNewTab(false) }
        // "ভিডিও পাওয়া গেছে (N)": only when this tab has detected videos.
        val foundRow = root.findViewById<View>(R.id.menuFoundVideos)
        val foundList = mediaList(webview)
        if (foundList.isNotEmpty()) {
            foundRow.visibility = View.VISIBLE
            root.findViewById<TextView>(R.id.menuFoundVideosText).text =
                "ভিডিও পাওয়া গেছে (${foundList.size})"
            foundRow.setOnClickListener {
                menuPopup?.dismiss()
                showFoundVideosSheet(foundList)
            }
        } else {
            foundRow.visibility = View.GONE
        }
        val incognitoRow = root.findViewById<View>(R.id.menuIncognitoTab)
        if (incognitoSupported) {
            incognitoRow.setOnClickListener { menuPopup?.dismiss(); createNewTab(true) }
        } else {
            // No true incognito on this device: hide it rather than faking it.
            incognitoRow.visibility = View.GONE
        }
        item(R.id.menuHistory) { startActivity(Intent(this, HistoryActivity::class.java)) }
        item(R.id.menuDownloadsItem) { startActivity(Intent(this, DownloadsActivity::class.java)) }
        item(R.id.menuBookmarks) { startActivity(Intent(this, BookmarksActivity::class.java)) }
        item(R.id.menuFindInPage) { showFindBar() }
        val desktopCheck = root.findViewById<ImageView>(R.id.menuDesktopCheck)
        desktopCheck.visibility =
            if (desktopTabs.contains(webview)) View.VISIBLE else View.GONE
        item(R.id.menuDesktopSite) { toggleDesktopSite() }
        item(R.id.menuAddToHome) { addToHomeShortcut() }
        item(R.id.menuSettings) { startActivity(Intent(this, SettingsActivity::class.java)) }

        val popup = PopupWindow(
            root,
            dp(280),
            LinearLayout.LayoutParams.WRAP_CONTENT,
            true
        )
        popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        popup.isOutsideTouchable = true
        menuPopup = popup
        popup.showAsDropDown(anchor, 0, 8, Gravity.END)
    }

    // ---- Find in page ----

    private fun showFindBar() {
        findBar.visibility = View.VISIBLE
        findInput.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(findInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideFindBar() {
        if (findBar.visibility != View.VISIBLE) return
        findBar.visibility = View.GONE
        webview.clearMatches()
        findInput.setText("")
        findCount.text = "0/0"
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(findInput.windowToken, 0)
    }

    // ---- Desktop site (per-tab User-Agent switch) ----

    private fun toggleDesktopSite() {
        if (desktopTabs.contains(webview)) {
            desktopTabs.remove(webview)
            defaultUserAgent?.let { webview.settings.userAgentString = it }
            Toast.makeText(this, "মোবাইল সাইট", Toast.LENGTH_SHORT).show()
        } else {
            desktopTabs.add(webview)
            webview.settings.userAgentString = DESKTOP_USER_AGENT
            Toast.makeText(this, "ডেস্কটপ সাইট", Toast.LENGTH_SHORT).show()
        }
        webview.settings.useWideViewPort = true
        webview.settings.loadWithOverviewMode = true
        webview.reload()
    }

    // ---- Add to home screen ----

    private fun addToHomeShortcut() {
        val url = webview.url ?: return
        if (url.startsWith("file:///android_asset/") || url.isBlank()) {
            Toast.makeText(this, "এই পেজের শর্টকাট যোগ করা যাবে না", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(this)) {
            Toast.makeText(this, "এই ডিভাইসে হোম স্ক্রিন শর্টকাট সমর্থিত নয়", Toast.LENGTH_LONG).show()
            return
        }
        val title = (webview.title?.takeIf { it.isNotBlank() } ?: url).take(30)
        val iconBitmap = faviconMap[webview] ?: letterIconBitmap(
            title.firstOrNull()?.uppercaseChar()?.toString() ?: "Y")
        val info = ShortcutInfoCompat.Builder(this, "yk_" + url.hashCode())
            .setShortLabel(title)
            .setIcon(IconCompat.createWithBitmap(iconBitmap))
            .setIntent(
                Intent(Intent.ACTION_VIEW, Uri.parse(url), this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
            .build()
        ShortcutManagerCompat.requestPinShortcut(this, info, null)
    }

    /** 96px letter icon (primary-container circle) for home shortcuts without a favicon. */
    private fun letterIconBitmap(letter: String): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.color = ContextCompat.getColor(this, R.color.browser_primary_container)
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.color = ContextCompat.getColor(this, R.color.browser_on_primary_container)
        paint.textSize = 44f
        paint.textAlign = android.graphics.Paint.Align.CENTER
        val bounds = android.graphics.Rect()
        paint.getTextBounds(letter, 0, letter.length, bounds)
        canvas.drawText(letter, size / 2f, size / 2f - bounds.exactCenterY(), paint)
        return bmp
    }

    // ---- Downloads ----

    private fun startDownload(
        url: String,
        userAgent: String,
        contentDisposition: String?,
        mimeType: String,
        incognito: Boolean,
        fileName: String? = null
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        // API 24-28 writes into public Downloads via RandomAccessFile: needs
        // WRITE_EXTERNAL_STORAGE at runtime. Stash the args and retry after grant.
        if (Build.VERSION.SDK_INT <= 28 &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownloadArgs = PendingDownloadArgs(url, userAgent, contentDisposition, mimeType, incognito, fileName)
            storagePermissionLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        val filename = fileName ?: URLUtil.guessFileName(url, contentDisposition, mimeType)
        // Logged-in downloads need the site's cookies + UA — but never the
        // default profile's cookies for an incognito download.
        val referer = tabs.getOrNull(currentTabIndex)?.url
        val cookie = if (!incognito) {
            CookieManager.getInstance().getCookie(url)
        } else {
            null
        }
        DownloadEngine.start(
            this, url, userAgent, contentDisposition, mimeType, referer, incognito, cookie, fileName
        )
        Toast.makeText(this, "ডাউনলোড শুরু: $filename", Toast.LENGTH_SHORT).show()
    }

    private fun startVoiceSearch() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "বলুন")
        }
        try {
            voiceSearchLauncher.launch(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "ভয়েস সার্চ সমর্থিত নয়", Toast.LENGTH_SHORT).show()
        }
    }

    private suspend fun backupNow() {
        val pin = BackupPinHolder.pin
        if (pin == null) {
            Toast.makeText(this, "Set/unlock your backup PIN in Settings first", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        Toast.makeText(this, "Backing up…", Toast.LENGTH_SHORT).show()
        val results = withContext(Dispatchers.IO) { BackupManager(this@MainActivity).backupNow(pin) }
        val msg = if (results.isEmpty()) "Nothing enabled to back up"
        else results.joinToString("\n") { (name, r) ->
            "$name: ${if (r is BackupResult.Success) "OK" else (r as BackupResult.Error).message}"
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private suspend fun recordVisit(title: String, url: String) = withContext(Dispatchers.IO) {
        db.historyDao().insert(HistoryEntry(title = title, url = url))
        val cookies = withContext(Dispatchers.Main) { CookieBackupHelper.collectCookies(listOf(url)) }
        val dao = db.cookieDao()
        for ((domain, name, value) in cookies) {
            try {
                dao.upsert(SessionCookie(domain = domain, name = name,
                    valueEncrypted = CryptoManager.encrypt(value)))
            } catch (e: Exception) { /* skip */ }
        }
    }

    /**
     * Called when the page's JS detects a login attempt (button click / form submit
     * with a filled password field). Does NOT show a popup. Instead it stores the
     * attempt as pending and only saves it if the login actually succeeds:
     *  - the page navigates to a different URL (same host), or
     *  - the password field disappears from the page (SPA login).
     * If neither happens within 30s the attempt is discarded (login failed).
     */
    private fun onLoginAttempt(host: String, username: String, password: String) {
        if (isCurrentIncognito()) return
        val now = System.currentTimeMillis()
        val current = pendingLogin
        // Dedupe: JS may report the same attempt twice (click + delayed check)
        if (current != null && current.host == host &&
            current.username == username && current.password == password &&
            now - current.time < 10_000) return

        val pageUrl = webview.url ?: return
        pendingLogin = PendingLogin(host, username, password, pageUrl, now)

        // Verify after a few seconds (covers SPA logins without navigation)
        lifecycleScope.launch {
            kotlinx.coroutines.delay(4000)
            verifyPendingLogin()
        }
        // Final timeout: discard if login never succeeded
        lifecycleScope.launch {
            kotlinx.coroutines.delay(30_000)
            val cur = pendingLogin
            if (cur != null && System.currentTimeMillis() - cur.time >= 30_000) {
                pendingLogin = null
            }
        }
    }

    /** Page-side confirmation that the login actually succeeded -> save it. */
    private fun onLoginSucceeded(host: String, username: String, password: String) {
        if (isCurrentIncognito()) return
        pendingLogin = null
        saveLogin(PendingLogin(host, username, password, webview.url ?: "", System.currentTimeMillis()))
    }

    /** Called from onPageFinished: navigation away from the login page = success. */
    private fun checkPendingLoginAfterNavigation(view: WebView, newUrl: String) {
        if (isIncognito(view)) return
        val p = pendingLogin ?: return
        if (System.currentTimeMillis() - p.time > 30_000) { pendingLogin = null; return }
        try {
            val newHost = Uri.parse(newUrl).host ?: return
            if (newHost == p.host && newUrl != p.pageUrl) {
                // Left the login page on the same site -> login succeeded
                pendingLogin = null
                saveLogin(p)
            }
        } catch (e: Exception) { /* skip */ }
    }

    /** For SPA logins: if the password field is gone or hidden, the login form is done -> success. */
    private fun verifyPendingLogin() {
        if (isCurrentIncognito()) return
        val p = pendingLogin ?: return
        if (System.currentTimeMillis() - p.time > 30_000) { pendingLogin = null; return }
        try {
            webview.evaluateJavascript(
                "(function(){var f=document.querySelector('input[type=\"password\"]');" +
                "if(!f) return '1'; try{return f.offsetParent===null?'1':'0';}catch(e){return '0';}})();"
            ) { result ->
                val goneOrHidden = result?.trim('"') == "1"
                if (goneOrHidden && pendingLogin?.host == p.host) {
                    pendingLogin = null
                    saveLogin(p)
                }
            }
        } catch (e: Exception) { /* skip */ }
    }

    /** Saves (or updates) the login silently, then shows a small confirmation toast.
     *  Multiple accounts per website are supported: entries are keyed by (host, username). */
    private fun saveLogin(p: PendingLogin) {
        // Login auto-save switch (Logins screen): off means nothing is saved.
        if (!Prefs.isLoginAutoSave(this)) return
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val existing = db.loginDao().findByHostAndUsername(p.host, p.username)
                if (existing != null) {
                    val oldPass = try { CryptoManager.decrypt(existing.passwordEncrypted) } catch (e: Exception) { "" }
                    if (oldPass == p.password) return@launch // identical, skip
                }
                // Remove any stale/duplicate rows for this account, then insert fresh
                db.loginDao().deleteByHostAndUsername(p.host, p.username)
                db.loginDao().upsert(
                    SavedLogin(host = p.host, username = p.username,
                        passwordEncrypted = CryptoManager.encrypt(p.password))
                )
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity,
                        "🔐 Login saved for ${p.host}", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) { /* skip */ }
        }
    }

    /** Unlocks background sync for this session if a backup PIN exists. */
    private fun maybeAskPin() {
        if (!Prefs.isPinSet(this) || BackupPinHolder.pin != null) return
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(24)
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
            .setTitle("Unlock backup")
            .setMessage("Enter your backup PIN to enable auto backup this session.")
            .setView(container)
            .setPositiveButton("Unlock", null)
            .setNegativeButton("Later", null)
            .show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pin = input.text.toString()
            if (pin.isEmpty()) {
                input.error = "Enter your PIN"
            } else {
                BackupPinHolder.pin = pin
                dialog.dismiss()
            }
        }
    }
}

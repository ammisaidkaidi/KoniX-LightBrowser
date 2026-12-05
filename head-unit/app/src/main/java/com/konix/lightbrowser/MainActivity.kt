package com.konix.lightbrowser

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import android.speech.RecognizerIntent
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.MotionEvent
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.*
import android.widget.*
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * KoniX Light Browser v1.3 - essentials only, for 2GB RAM arm64 head units (1920x720)
 * Engine: system Android WebView = Chromium (open source). App itself is <2MB because
 * it does NOT bundle a second Chromium copy (a bundled build would be ~130MB + ~400MB RAM).
 * One tab only, no extensions/sync/accounts - by design.
 * v1.2: multi-connection segmented downloads with pause/resume (Downloader.kt),
 * downloads screen, third-party cookies, WebView state restore.
 * v1.3 (user-selected feature set): universal build (no orientation lock),
 * WebView version check at startup, session restore (last page), editable
 * quick bar, bookmarks, history (+clear on exit), find in page, desktop/mobile
 * UA toggle, forced dark mode (WebView API 29+), Lite mode (block images),
 * ad/tracker blocking, voice search, share/copy link, cache cap, downloads
 * kept alive by a foreground service (DownloadService.kt).
 */
class MainActivity : Activity() {
    private lateinit var web: WebView

    private lateinit var sharedWeb: WebView
    private lateinit var tabStack: FrameLayout

    // The two clients are SHARED by every tab view (v1.8.41): their
    // callbacks receive the view that fired them, and anything that
    // belongs to the visible page is gated on `v == web` (the active
    // tab's view) inside the bodies.
    private val mainWebClient = object : WebViewClient() {
        override fun onPageStarted(v: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
            super.onPageStarted(v, url, favicon)
            // Cache the UA on the UI thread for the image queue
            // (v1.8.10) — the intercept thread must not touch
            // WebView settings.
            try { cachedUA = v?.settings?.userAgentString } catch (e: Exception) { }
            if (url != null) {
                if (v != null) applyLiteFor(v, url)
                if (v != null && ::web.isInitialized && v == web) maybeLockSite(url)
                if (v == web) updateBridgeFor(url)
                // Shim early too (v1.7.3) so "start" scripts can use
                // the kx.* promise API, not just raw window.KoniX.
                if (bridgeRegistered) { try { v?.evaluateJavascript(KoniXBridge.SHIM, null) } catch (e: Exception) { } }
                if (locBridgeOn) { try { v?.evaluateJavascript(LocHub.SHIM_JS, null) } catch (e: Exception) { } }
                // Background YouTube (v1.8.54, layer A of the
                // analysis): with background audio ON, YouTube
                // pages are told they stay visible, so the mobile
                // player never fires its background pause.
                if (prefs.getBoolean("bg_audio", false) && isYouTubeHost(url)) {
                    try { v?.evaluateJavascript(VIS_SPOOF_JS, null) } catch (e: Exception) { }
                }
                v?.let { runEarlyScripts(it, url) }
            }
        }
        override fun onPageFinished(v: WebView?, url: String?) {
            super.onPageFinished(v, url)
            if (url != null) {
                if (v == web) updateBridgeFor(url)
                if (v == web) updateUrlDisplay(url)
                if (v == web && !prefs.getBoolean("private_mode", false)) {
                    prefs.edit().putString("last_url", url).apply()
                }
                recordHistory(url, v?.title)
                // Tabs (v1.8.41): keep the owning tab's url/title fresh.
                tabForView(v)?.let { t -> t.url = url; val tt = v?.title; if (!tt.isNullOrBlank()) t.title = tt; if (t == activeTab) saveTabs() }
                // v1.8.36 (Achour): save the site's icon in
                // the cache at VISIT time, so the editor grid
                // already has it — never in private mode.
                if (!prefs.getBoolean("private_mode", false)) {
                    try {
                        val h = android.net.Uri.parse(url).host?.lowercase()
                        if (h != null) FavIcons.warm(this@MainActivity, h)
                    } catch (e: Exception) { }
                }
                if (bridgeRegistered) {
                    try { v?.evaluateJavascript(KoniXBridge.SHIM, null) } catch (e: Exception) { }
                }
                if (v != null) runUserScripts(v, url)
                if (v == web) scheduleHide()
            }
        }
        override fun shouldOverrideUrlLoading(v: WebView?, r: WebResourceRequest?): Boolean {
            val url = r?.url?.toString() ?: return false
            // Per-site desktop/mobile memory (v1.6.0): apply the UA for
            // the target host before the main-frame load commits.
            if (r.isForMainFrame) {
                val h = r.url?.host
                if (h != null && v != null) {
                    val want = if (effectiveDesktop(h)) DESKTOP_UA else origUA
                    if (v.settings.userAgentString != want) v.settings.userAgentString = want
                }
            }
            return handleExternalLink(url)
        }
        override fun shouldInterceptRequest(v: WebView?, r: WebResourceRequest?): WebResourceResponse? =
            this@MainActivity.interceptFor(v, r)
    }

    private val mainChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(v: WebView?, p: Int) { this@MainActivity.progBar.progress = p; this@MainActivity.progBar.visibility = if (p >= 100) View.GONE else View.VISIBLE }
        // Popup windows (v1.5.0)
        override fun onCreateWindow(v: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
            if (resultMsg == null) return false
            this@MainActivity.openPopup(resultMsg)
            return true
        }
        // Geolocation (v1.5.0)
        override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
            this@MainActivity.onGeoPrompt(origin, callback)
        }
        // In-page camera/microphone (v1.7.0 — sites using getUserMedia)
        override fun onPermissionRequest(request: PermissionRequest?) {
            if (request == null) return
            this@MainActivity.onMediaPermRequest(request)
        }
        // Script error capture (v1.7.2): wrapped scripts report
        // failures as KONIXERR::<tag>::<message> console errors.
        override fun onConsoleMessage(cm: ConsoleMessage?): Boolean =
            this@MainActivity.onScriptConsole(cm)
        // File upload (v1.5.0)
        override fun onShowFileChooser(wv: WebView?, cb: ValueCallback<Array<android.net.Uri>>?, params: FileChooserParams?): Boolean {
            this@MainActivity.openFileChooser(cb, params)
            return true
        }
        override fun onShowCustomView(view: View?, cb: CustomViewCallback?) { // HTML5 fullscreen video
            if (view == null || customView != null) { cb?.onCustomViewHidden(); return }
            customView = view; customCallback = cb
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val frame = FrameLayout(this@MainActivity); frame.addView(view)
            setContentView(frame)
        }
        override fun onHideCustomView() {
            if (customView == null) return
            setContentView(rootLayout)
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            customCallback?.onCustomViewHidden()
            customView = null; customCallback = null
            this@MainActivity.showBars()
        }
    }

    /** Wires one WebView with the browser's settings, listeners and
     *  the shared clients (v1.8.41, tabs): used for the shared view
     *  and for every keep-alive tab's own view, so all views behave
     *  identically. */
    private fun wireWebView(wv: WebView) {
        if (Build.VERSION.SDK_INT >= 26) {
            wv.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_YES)
        }
        wv.apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = prefs.getBoolean("click_play", false) // v1.6.0: click-to-play toggle (default: autoplay, as before)
                loadWithOverviewMode = true
                useWideViewPort = true
                builtInZoomControls = true
                displayZoomControls = false
                cacheMode = WebSettings.LOAD_DEFAULT
                setSupportZoom(true)
                setSupportMultipleWindows(true)              // v1.5.0: popup windows
                javaScriptCanOpenWindowsAutomatically = true // v1.5.0
                setGeolocationEnabled(true)                  // v1.5.0: site location
                if (prefs.getBoolean("desktop_ua", false)) userAgentString = DESKTOP_UA
                if (prefs.getBoolean("lite_mode", false)) { blockNetworkImage = true; loadsImagesAutomatically = false }
                if (Build.VERSION.SDK_INT >= 29) {
                    val dark = if (prefs.getBoolean("autonight", false)) isNightNow() else prefs.getBoolean("dark_mode", false)
                    @Suppress("DEPRECATION") forceDark = if (dark) WebSettings.FORCE_DARK_ON else WebSettings.FORCE_DARK_OFF
                }
            }
            if (origUA.isEmpty()) origUA = settings.userAgentString ?: ""
            webViewClient = mainWebClient
            webChromeClient = mainChromeClient
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                val cookie = CookieManager.getInstance().getCookie(url)
                DownloadManager.enqueue(this@MainActivity, url, name, cookie, userAgent)
                DownloadService.ensure(this@MainActivity)
                Toast.makeText(this@MainActivity, "Downloading $name — multi-connection", Toast.LENGTH_LONG).show()
            }
            setFindListener { _, numberOfMatches, isDoneCounting ->
                if (isDoneCounting && numberOfMatches > 0)
                    Toast.makeText(this@MainActivity, "$numberOfMatches matches", Toast.LENGTH_SHORT).show()
            }
        }
        wv.setOnLongClickListener {
            val hr = wv.hitTestResult
            val extra = hr.extra
            when (hr.type) {
                WebView.HitTestResult.IMAGE_TYPE, WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE ->
                    if (extra != null) { showImageMenu(extra); true } else false
                WebView.HitTestResult.SRC_ANCHOR_TYPE ->
                    if (extra != null) { showLinkMenu(extra); true } else false
                else -> false
            }
        }
    }

    // ---------- Tabs (v1.8.41, Achour's spec) ----------
    // Default mode B: ONE live WebView (sharedWeb) serves every tab;
    // a tab is saved state (url/title + a saveState bundle), so extra
    // tabs cost kilobytes, not renderers. Settings can switch to
    // mode C: every tab gets its own live WebView, suspended
    // LRU-first under memory pressure. Selective C: up to 3 tabs
    // marked keep-alive get their own live WebView even in mode B.
    // The `web` field always points at the ACTIVE tab's view, so
    // every existing feature keeps working unchanged.

    private class KxTab(val id: Long, var url: String, var title: String,
                        var keepAlive: Boolean = false) {
        var bundle: android.os.Bundle? = null
        var view: WebView? = null
        var lastUsed: Long = 0L
        var groupId: Long = 0L
        var pinned: Boolean = false
    }

    // Recursive tab groups (v1.8.42, Achour's spec): a group holds
    // tabs and other groups to any depth. The root — the "Global
    // Group", id 0 — is implicit and always exists.
    private class KxGroup(val id: Long, var name: String, var parentId: Long)

    private val tabGroups = ArrayList<KxGroup>()
    private var nextGroupId = 1L
    private var currentGroupId: Long = 0L

    private val tabs = ArrayList<KxTab>()
    private var activeTab: KxTab? = null
    private var sharedTab: KxTab? = null
    private var nextTabId = 1L

    private fun modeC(): Boolean = prefs.getBoolean("tabs_mode_c", false)

    private fun saveTabs() {
        val sb = StringBuilder()
        for (t in tabs) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(t.id).append('\t')
                .append(t.url.replace('\t', ' ').replace('\n', ' ')).append('\t')
                .append(t.title.replace('\t', ' ').replace('\n', ' ')).append('\t')
                .append(if (t.keepAlive) '1' else '0').append('\t').append(t.groupId)
                .append('\t').append(if (t.pinned) '1' else '0')
        }
        prefs.edit().putString("tabs_data", sb.toString())
            .putLong("tabs_active_id", activeTab?.id ?: -1L).apply()
        val gb = StringBuilder()
        for (g in tabGroups) {
            if (gb.isNotEmpty()) gb.append('\n')
            gb.append(g.id).append('\t')
                .append(g.name.replace('\t', ' ').replace('\n', ' ')).append('\t')
                .append(g.parentId)
        }
        prefs.edit().putString("tab_groups", gb.toString()).apply()
    }

    private fun loadTabsData() {
        tabs.clear()
        val raw = prefs.getString("tabs_data", null) ?: return
        for (line in raw.split('\n')) {
            val parts = line.split('\t')
            if (parts.size < 4) continue
            val id = parts[0].toLongOrNull() ?: continue
            val t = KxTab(id, parts[1], parts[2], parts[3] == "1")
            if (parts.size >= 5) t.groupId = parts[4].toLongOrNull() ?: 0L
            if (parts.size >= 6) t.pinned = parts[5] == "1"
            tabs.add(t)
            if (id >= nextTabId) nextTabId = id + 1
        }
    }

    // ---- Tab state persistence (v1.8.44) ----
    // A tab's WebView state — its back/forward history with each
    // page's scroll position and form contents — is parcelled to a
    // small file per tab, so an app restart restores the PREVIOUS
    // STATE instead of reloading the last URL. This is what makes a
    // keep-alive tab truly survive a restart. Checkpointed from
    // onPause/onDestroy; never written in private mode.
    private fun tabStateFile(id: Long) = java.io.File(filesDir, "tabstate_$id.bin")

    private fun writeTabState(id: Long, b: android.os.Bundle) {
        try {
            val p = android.os.Parcel.obtain()
            b.writeToParcel(p, 0)
            val bytes = p.marshall()
            p.recycle()
            tabStateFile(id).writeBytes(bytes)
        } catch (e: Exception) { }
    }

    private fun loadTabState(id: Long): android.os.Bundle? {
        val f = tabStateFile(id)
        if (!f.exists()) return null
        return try {
            val bytes = f.readBytes()
            val p = android.os.Parcel.obtain()
            p.unmarshall(bytes, 0, bytes.size)
            p.setDataPosition(0)
            val b = android.os.Bundle.CREATOR.createFromParcel(p)
            p.recycle()
            b
        } catch (e: Exception) { null }
    }

    private fun checkpointTabStates() {
        if (prefs.getBoolean("private_mode", false)) return
        for (t in tabs) {
            try {
                val live = t.view ?: if (t == activeTab && t == sharedTab) sharedWeb else null
                if (live != null) {
                    live.url?.let { t.url = it }
                    val b = android.os.Bundle()
                    live.saveState(b)
                    writeTabState(t.id, b)
                } else {
                    t.bundle?.let { writeTabState(t.id, it) }
                }
            } catch (e: Exception) { }
        }
        saveTabs()
    }

    private fun loadGroups() {
        tabGroups.clear()
        val raw = prefs.getString("tab_groups", null) ?: return
        for (line in raw.split('\n')) {
            val parts = line.split('\t')
            if (parts.size < 3) continue
            val id = parts[0].toLongOrNull() ?: continue
            if (id == 0L) continue
            tabGroups.add(KxGroup(id, parts[1], parts[2].toLongOrNull() ?: 0L))
            if (id >= nextGroupId) nextGroupId = id + 1
        }
    }

    private fun tabForView(v: WebView?): KxTab? {
        if (v == null) return null
        if (::sharedWeb.isInitialized && v === sharedWeb) return sharedTab
        return tabs.firstOrNull { it.view === v }
    }

    /** Startup: rebuild the tab list and load the active tab. A
     *  fresh external link (firstUrl) always opens as a new tab.
     *  With restored=true the shared view already holds the page
     *  (activity state restore) and nothing is reloaded. */
    private fun initTabs(firstUrl: String?, restored: Boolean = false) {
        loadTabsData()
        loadGroups()
        if (firstUrl != null) {
            val t = KxTab(nextTabId++, firstUrl, "")
            tabs.add(t)
            activeTab = t
        }
        if (tabs.isEmpty()) {
            val u = prefs.getString("last_url", null) ?: startPage()
            val t = KxTab(nextTabId++, u, "")
            tabs.add(t)
            activeTab = t
        }
        if (activeTab == null) {
            val savedId = prefs.getLong("tabs_active_id", -1L)
            activeTab = tabs.firstOrNull { it.id == savedId } ?: tabs.last()
        }
        val act = activeTab!!
        act.lastUsed = System.currentTimeMillis()
        if (restored) {
            web = sharedWeb
            sharedTab = act
        } else {
            activateView(act, freshLoad = true)
        }
        saveTabs()
    }

    /** Points `web` at [tab]'s view and shows only it. With
     *  freshLoad, a mode-B tab's page is restored into the shared
     *  view from its bundle (or loaded from its URL). */
    private fun activateView(tab: KxTab, freshLoad: Boolean) {
        val target: WebView = when {
            tab.view != null -> tab.view!!
            tab.keepAlive || modeC() -> ensureLiveView(tab)
            else -> sharedWeb
        }
        web = target
        for (i in 0 until tabStack.childCount) {
            val child = tabStack.getChildAt(i)
            child.visibility = if (child === target) View.VISIBLE else View.GONE
        }
        if (freshLoad && tab.view == null && target === sharedWeb) {
            sharedTab = tab
            val b = tab.bundle ?: loadTabState(tab.id)
            if (b != null) {
                try { if (sharedWeb.restoreState(b) == null) sharedWeb.loadUrl(tab.url) }
                catch (e: Exception) { sharedWeb.loadUrl(tab.url) }
            } else sharedWeb.loadUrl(tab.url)
        }
        try { updateUrlDisplay(target.url ?: tab.url) } catch (e: Exception) { }
        try { updateBridgeFor(target.url ?: tab.url) } catch (e: Exception) { }
    }

    private fun switchTab(target: KxTab) {
        val cur = activeTab
        if (cur == target) return
        if (cur != null && cur.view == null && ::sharedWeb.isInitialized) {
            // Leaving a mode-B tab: snapshot it into its bundle.
            try {
                val b = android.os.Bundle()
                sharedWeb.saveState(b)
                cur.bundle = b
            } catch (e: Exception) { /* keep the URL-only state */ }
            cur.url = sharedWeb.url ?: cur.url
            cur.title = sharedWeb.title ?: cur.title
        }
        activeTab = target
        target.lastUsed = System.currentTimeMillis()
        activateView(target, freshLoad = true)
        applyLocBridge()
        saveTabs()
        maybeLockSite(target.url)
    }

    private fun ensureLiveView(tab: KxTab): WebView {
        tab.view?.let { return it }
        val wv = try { WebView(this) } catch (e: Exception) { return sharedWeb }
        wireWebView(wv)
        wv.layoutParams = FrameLayout.LayoutParams(-1, -1)
        tabStack.addView(wv)
        tab.view = wv
        val b = tab.bundle ?: loadTabState(tab.id)
        if (b != null) {
            try { if (wv.restoreState(b) == null) wv.loadUrl(tab.url) }
            catch (e: Exception) { wv.loadUrl(tab.url) }
        } else wv.loadUrl(tab.url)
        return wv
    }

    /** Suspends a tab's live view back into a saved-state bundle. */
    private fun suspendTab(tab: KxTab) {
        val v = tab.view ?: return
        try {
            val b = android.os.Bundle()
            v.saveState(b)
            tab.bundle = b
        } catch (e: Exception) { }
        tab.url = v.url ?: tab.url
        tab.title = v.title ?: tab.title
        tabStack.removeView(v)
        try { v.destroy() } catch (e: Exception) { }
        tab.view = null
    }

    private fun newTab() {
        if (tabs.size >= 12) {
            Toast.makeText(this, "12 tabs maximum", Toast.LENGTH_SHORT).show()
            return
        }
        val t = KxTab(nextTabId++, startPage(), "")
        t.groupId = currentGroupId
        tabs.add(t)
        switchTab(t)
        saveTabs()
    }

    private fun closeTab(tab: KxTab) {
        val wasActive = tab == activeTab
        try { tabStateFile(tab.id).delete() } catch (e: Exception) { }
        if (tab.view != null) suspendTab(tab)
        if (tab == sharedTab) sharedTab = null
        tabs.remove(tab)
        if (tabs.isEmpty()) {
            val t = KxTab(nextTabId++, startPage(), "")
            tabs.add(t)
            activeTab = null
            switchTab(t)
        } else if (wasActive) {
            activeTab = null
            switchTab(tabs.maxByOrNull { it.lastUsed } ?: tabs.last())
        }
        saveTabs()
    }

    /** Pin / unpin (v1.8.53, Achour's pick 6): a pinned tab cannot
     *  be closed from the panel (unpin first), sorts first in its
     *  group, and is keep-alive — pinning turns keep-alive on
     *  through the normal path, so the mode-B cap of 3 still
     *  applies (when the cap refuses, the pin is not applied).
     *  Unpinning leaves keep-alive as it is. */
    private fun pinTab(tab: KxTab) {
        if (tab.pinned) {
            tab.pinned = false
            saveTabs()
            return
        }
        if (!tab.keepAlive) {
            toggleKeepAlive(tab)
            if (!tab.keepAlive) return
        }
        tab.pinned = true
        saveTabs()
    }

    private fun toggleKeepAlive(tab: KxTab) {
        if (tab.keepAlive) {
            tab.keepAlive = false
            if (tab.view != null) {
                val wasActive = tab == activeTab
                suspendTab(tab)
                if (wasActive) {
                    activateView(tab, freshLoad = true)
                    applyLocBridge()
                }
            }
        } else {
            if (!modeC() && tabs.count { it.keepAlive } >= 3) {
                Toast.makeText(this, "3 keep-alive tabs maximum — free one first", Toast.LENGTH_LONG).show()
                return
            }
            if (tab == sharedTab && tab != activeTab) {
                // Its page still lives in the shared view: snapshot it
                // before the tab gets a view of its own.
                try {
                    val b = android.os.Bundle()
                    sharedWeb.saveState(b)
                    tab.bundle = b
                } catch (e: Exception) { }
            }
            tab.keepAlive = true
            if (tab == activeTab && tab.view == null) {
                // Give the active tab its own view, carrying the page.
                try {
                    val b = android.os.Bundle()
                    sharedWeb.saveState(b)
                    tab.bundle = b
                } catch (e: Exception) { }
                if (sharedTab == tab) sharedTab = null
                val wv = ensureLiveView(tab)
                web = wv
                for (i in 0 until tabStack.childCount) {
                    val child = tabStack.getChildAt(i)
                    child.visibility = if (child === wv) View.VISIBLE else View.GONE
                }
                applyLocBridge()
            }
        }
        saveTabs()
    }

    /** Mode C on/off (Tools): turning C off suspends every live view
     *  that isn't keep-alive marked. Turning it on is lazy — views
     *  are created as tabs are visited. */
    private fun applyTabsMode() {
        if (!modeC()) {
            for (t in ArrayList(tabs)) {
                if (t.view != null && !t.keepAlive) {
                    val wasActive = t == activeTab
                    suspendTab(t)
                    if (wasActive) activateView(t, freshLoad = true)
                }
            }
            applyLocBridge()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Mode C's safety valve (architecture C): when RAM runs low,
        // suspend live tabs LRU-first — never the active one. In mode
        // B the keep-alive tabs are Achour's explicit choice and are
        // left alone.
        if (modeC() && level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            val victims = tabs.filter { it.view != null && it != activeTab }
                .sortedBy { it.lastUsed }
            for (t in victims) suspendTab(t)
            if (victims.isNotEmpty()) saveTabs()
        }
    }
    private lateinit var urlBar: TextView
    private lateinit var progBar: ProgressBar
    private lateinit var prefs: SharedPreferences
    private lateinit var rootLayout: FrameLayout
    private var semiBtn: ImageButton? = null
    // Handle drag (v1.8.60): the handle slides along the bottom
    // edge; its centre position is saved as a fraction of the
    // screen width (pref handle_pos, default centred).
    private var handleDownX = 0f
    private var handleDownY = 0f
    private var handleStartLeft = 0
    private var handleDragging = false
    private var handleMoved = false
    private var overlayCol: LinearLayout? = null
    private var handleTapRunnable: Runnable? = null
    private var activityResumed: Boolean = false
    private lateinit var contentRoot: LinearLayout
    private lateinit var barView: LinearLayout
    private var popupField: EditText? = null
    private var origUA: String = ""
    private var lastFind: String = ""
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private val HOME = "https://duckduckgo.com/html/"
    private val DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private val REQ_VOICE = 4242
    private val REQ_FILE = 4243
    private val REQ_LOCATION = 4244
    private val REQ_IMPORT = 4245
    private val REQ_APPLOCK = 4261
    private val REQ_DEFBROWSER = 4262
    private val REQ_STORAGE = 4246
    private val uiHandler = Handler(Looper.getMainLooper())
    private var barsHidden = false
    @Volatile private var cachedUA: String? = null
    private val hideRunnable = Runnable { hideBars() }
    private var fileUploadCallback: ValueCallback<Array<android.net.Uri>>? = null
    private var popupWeb: WebView? = null
    private var popupBridgeRegistered = false
    private var popupContainer: View? = null
    private var geoCallback: GeolocationPermissions.Callback? = null
    private var geoOrigin: String? = null
    // KoniX Bridge (v1.7.0): JS <-> native bridge, registered per page only
    // on sites with an enabled user script.
    private lateinit var bridge: KoniXBridge
    private var bridgeRegistered = false
    private var mediaPermRequest: PermissionRequest? = null

    private val quickIcons = arrayOf(Icons.Kind.HOME, Icons.Kind.MAPS, Icons.Kind.MUSIC, Icons.Kind.VIDEO, Icons.Kind.RADIO)
    private val quickDefaults = arrayOf(
        "Home" to "https://duckduckgo.com/html/",
        "Maps" to "https://www.google.com/maps",
        "Music" to "https://music.youtube.com/",
        "Video" to "https://m.youtube.com/",
        "Radio" to "https://radio.garden/"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashCatcher()
        prefs = getSharedPreferences("lb_prefs", MODE_PRIVATE)
        applySecureFlag()
        ImageQueue.setLimit(prefs.getInt("imgq_limit", ImageQueue.DEFAULT_LIMIT))
        // v1.6.0 migration: v1.4.0's ScriptsActivity mistakenly wrote scripts
        // to a "lb" prefs file while the browser reads "lb_prefs" — rescue any
        // scripts the user created there so they actually run.
        try {
            val legacy = getSharedPreferences("lb", MODE_PRIVATE)
            val oldScripts = legacy.getString("scripts", null)
            if (oldScripts != null && prefs.getString("scripts", null) == null) {
                prefs.edit().putString("scripts", oldScripts).apply()
                legacy.edit().remove("scripts").apply()
            }
        } catch (e: Exception) { /* migration is best-effort */ }
        // KoniX Bridge (v1.7.0): instantiate now; it is registered on the
        // WebView per navigation, only for sites with an enabled user script.
        bridge = KoniXBridge(this)
        setupServiceWorkerBlock()
        DownloadManager.eventListener = { type, task ->
            if (type == "done") maybeOfferApkInstall(task)
            if (bridgeRegistered) {
                val detail = JSONObject()
                    .put("name", task.fileName)
                    .put("path", task.doneFile?.absolutePath ?: "")
                if (type == "error") detail.put("error", task.error ?: "")
                bridge.fireEvent(if (type == "done") "downloadfinished" else "downloadfailed", detail)
            }
        }
        // BtSync (v1.8.19): a link received over Bluetooth opens here.
        BtSync.onLinkReceived = { url ->
            try {
                web.loadUrl(url)
                Toast.makeText(this, "Link received — opening", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) { }
        }
        prefs.getString("bt_pending_link", null)?.let { pending ->
            prefs.edit().remove("bt_pending_link").apply()
            uiHandler.postDelayed({
                if (::web.isInitialized) try { web.loadUrl(pending) } catch (e: Exception) { }
            }, 800)
        }
        // Profile over Bluetooth (v1.8.57, his item 3): the receiver
        // lands in the normal import confirmation — nothing applies
        // without the user's Import tap there.
        BtSync.onProfileReceived = { json -> applyImport(json) }
        prefs.getString("bt_pending_profile", null)?.let { pending ->
            prefs.edit().remove("bt_pending_profile").apply()
            uiHandler.postDelayed({ try { applyImport(pending) } catch (e: Exception) { } }, 900)
        }
        // Location hub (v1.8.23): providers register here (device,
        // bluetooth; future live APIs slot into LocHub). Watch events
        // reach the page only when a watch is active and a new fix
        // lands on the ACTIVE source — the pull design Achour chose.
        LocHub.init(this)
        LocHub.onWatchFix = { f ->
            try {
                web.post {
                    try {
                        web.evaluateJavascript(
                            "window.__kxLocEvent && window.__kxLocEvent(" + f.toJson().toString() + ")",
                            null)
                    } catch (e: Exception) { }
                }
            } catch (e: Exception) { }
        }
        LocHub.onWatchError = { code ->
            try {
                web.post {
                    try {
                        web.evaluateJavascript(
                            "window.__kxLocError && window.__kxLocError(" + code + ")",
                            null)
                    } catch (e: Exception) { }
                }
            } catch (e: Exception) { }
        }
        CookieManager.getInstance().setAcceptCookie(true)
        if (Build.VERSION.SDK_INT >= 33) {
            try { requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 77) } catch (e: Exception) {}
        }

        // --- WebView sanity check: the engine is the device's, warn instead of crashing ---
        try {
            val pkg = WebView.getCurrentWebViewPackage()
            if (pkg == null) {
                Toast.makeText(this, "No WebView provider on this device — browsing may not work", Toast.LENGTH_LONG).show()
            } else {
                val major = pkg.versionName?.substringBefore('.')?.toIntOrNull() ?: 0
                if (major in 1..79) Toast.makeText(this, "Old WebView (${pkg.versionName}) — some sites may fail. Update Android System WebView or Chrome.", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) { /* check is best-effort */ }

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B0B0D")) }

        progBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; layoutParams = LinearLayout.LayoutParams(-1, kxDp(4))
            try { progressDrawable?.setTint(Color.parseColor("#0A84FF")) } catch (e: Exception) {}
        }

        // --- Top bar (v1.3.5 style: near-black, bare line icons, pill address bar,
        // blue circular Go button — modelled on the reference Achour sent) ---
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(kxPad(12),kxPad(10),kxPad(12),kxPad(6)) }
        fun navBtn(txt: String, w: Int = 110, action: () -> Unit) = Button(this).apply {
            text = txt; textSize = 20f; layoutParams = LinearLayout.LayoutParams(kxDp(w), kxDp(72)).apply { marginEnd = kxPad(6) }
            konixBtn(this)
            setOnClickListener { action() }
        }
        fun imgBtn(kind: Icons.Kind, w: Int = 64, action: () -> Unit) = ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(kxDp(w), kxDp(64))
            setBackgroundColor(Color.TRANSPARENT)
            // v1.8.2: nav icons rolled back to the pre-x2 size at Achour's
            // request — 22dp bitmaps shown at natural size (CENTER).
            setImageDrawable(Icons.get(this@MainActivity, kind, 22))
            scaleType = ImageView.ScaleType.CENTER
            // UI audit G2 (v1.8.30): icon-only buttons need a spoken
            // label for accessibility.
            contentDescription = when (kind) {
                Icons.Kind.BACK -> "Back"
                Icons.Kind.FWD -> "Forward"
                else -> kind.name
            }
            setOnClickListener { action() }
        }
        urlBar = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, kxDp(64), 1f).apply { marginStart = kxPad(6); marginEnd = kxPad(6) }
            textSize = 17f; isSingleLine = true
            background = GradientDrawable().apply { setColor(Color.parseColor("#26262B")); cornerRadius = 100f }
            // v1.8.33 (Achour): 4dp bottom padding in the URL pill.
            setPadding(kxPad(28), 0, kxPad(28), kxPad(4))
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.parseColor("#8E8E93"))
            text = "Search or address..."
            setOnClickListener { showUrlOverlay() }
        }
        bar.addView(imgBtn(Icons.Kind.BACK) { if (web.canGoBack()) web.goBack() })
        bar.addView(imgBtn(Icons.Kind.FWD) { if (web.canGoForward()) web.goForward() })
        bar.addView(urlBar)
        // v1.8.20 (Achour): the Download and Menu buttons and the blue Go
        // circle left the bar — Downloads lives in the menu now, the
        // menu itself opens from the half-circle handle, and the pill
        // tap still opens the URL editor. Refresh moved to the right
        // end as a blue circle with a white reload icon.
        bar.addView(ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(kxDp(64), kxDp(64)).apply { marginStart = kxPad(8) }
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#0A84FF")) }
            setImageDrawable(Icons.get(this@MainActivity, Icons.Kind.RELOAD, 22))
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "Refresh"
            setOnClickListener { web.reload() }
        })

        // The quick bar is GONE (v1.8.31, Achour's word): the 5 quick
        // sites live in the Orbit wheel now (level 2). Their data —
        // quickDefaults / quickLabel / quickUrl / editQuick — stays.

        // --- WebView (creation can throw on units with a broken provider) ---
        try {
            web = WebView(this)
        } catch (e: Exception) {
            setContentView(TextView(this).apply {
                text = "WebView is not available on this device.\nUpdate or enable Android System WebView / Chrome, then reopen the app."
                textSize = 20f; setTextColor(Color.WHITE); setPadding(kxPad(32), kxPad(32), kxPad(32), kxPad(32))
            })
            return
        }
        tabStack = FrameLayout(this)
        sharedWeb = web
        wireWebView(web)
        web.layoutParams = FrameLayout.LayoutParams(-1, -1)
        tabStack.addView(web)

        contentRoot = root; barView = bar
        // Renderer importance (v1.8.12): keep the page process bound so
        // Android's memory killer doesn't evict it on the 2 GB unit —
        // an evicted renderer means the page reloads from zero.
        try { web.setRendererPriorityPolicy(android.webkit.WebView.RENDERER_PRIORITY_BOUND, false) } catch (e: Exception) { }
        arrangeLayout()
        // FrameLayout wrapper so the URL overlay can float above everything
        val frame = FrameLayout(this)
        frame.addView(root)
        rootLayout = frame
        setContentView(frame)

        // Summon handle (v1.8.7, unified in both orientations in
        // v1.8.14 at Achour's request): a blue half-circle at the
        // bottom-centre edge with three white dots. One tap toggles
        // the bars; two fast taps toggle auto-hide mode (which also
        // decides floating vs docked bars); long-press opens the
        // menu. The old round bulb is gone — the handle replaces it.
        semiBtn = ImageButton(this).apply {
            layoutParams = FrameLayout.LayoutParams(kxDp(96), kxDp(48),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0A84FF"))
                cornerRadii = floatArrayOf(kxDp(48).toFloat(), kxDp(48).toFloat(), kxDp(48).toFloat(), kxDp(48).toFloat(), 0f, 0f, 0f, 0f)
            }
            setImageBitmap(threeDotsBitmap(false))
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "Tap: wheel. Long-press: show or hide bars"
            visibility = View.VISIBLE
            setOnClickListener { onHandleTap() }
            setOnLongClickListener {
                // v1.8.29 (Achour's flip): long-press took over the
                // old tap action — show/hide the bars. The wheel moved
                // to the tap (see onHandleTap).
                if (handleDragging || handleMoved) return@setOnLongClickListener true
                if (barsHidden) showBars() else hideBars()
                true
            }
            // v1.8.60 (Achour): the handle is movable — drag it
            // along the bottom edge and the position is saved.
            // A drag consumes the release so no tap fires after it.
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        handleDownX = e.rawX; handleDownY = e.rawY
                        handleDragging = false
                        handleStartLeft = (v.layoutParams as? FrameLayout.LayoutParams)?.leftMargin ?: 0
                        false
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - handleDownX
                        val dy = e.rawY - handleDownY
                        if (!handleDragging && (kotlin.math.abs(dx) > 12f || kotlin.math.abs(dy) > 12f)) handleDragging = true
                        if (handleDragging) {
                            val pw = (v.parent as? View)?.width ?: resources.displayMetrics.widthPixels
                            val nl = (handleStartLeft + dx).toInt().coerceIn(0, (pw - v.width).coerceAtLeast(0))
                            val lp = v.layoutParams as? FrameLayout.LayoutParams
                            if (lp != null && lp.leftMargin != nl) { lp.leftMargin = nl; v.layoutParams = lp }
                            true
                        } else false
                    }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                        if (handleDragging) {
                            handleDragging = false
                            handleMoved = true
                            val pw = (v.parent as? View)?.width ?: resources.displayMetrics.widthPixels
                            val lp = v.layoutParams as? FrameLayout.LayoutParams
                            if (lp != null && pw > 0) {
                                val frac = ((lp.leftMargin + v.width / 2f) / pw).coerceIn(0f, 1f)
                                prefs.edit().putFloat("handle_pos", frac).apply()
                            }
                            true
                        } else false
                    }
                    else -> false
                }
            }
        }
        frame.addView(semiBtn)
        updateHandleTint()
        // Second pass now that the frame (and the handle) exist:
        // arranges the bars docked or floating per the mode.
        arrangeLayout()

        // v1.8.4: ask once for the battery-optimization exemption so the
        // app (and its downloads) can keep running in the background.
        if (!prefs.getBoolean("perm_battery_asked", false)) {
            prefs.edit().putBoolean("perm_battery_asked", true).apply()
            askBattery()
        }

        showCrashIfAny()
        checkStorageWatch()
        maybePromptDefaultBrowser()

        // --- First load: restored state > incoming link > last session page > home ---
        when {
            savedInstanceState != null -> { web.restoreState(savedInstanceState); initTabs(null, restored = true) }
            intent?.data != null -> initTabs(intent.data.toString())
            else -> initTabs(null)
        }

        maybeUpdateAdBlock()

        // Cache cap: keep the app cache under ~60MB on small-storage units
        Thread { trimCache() }.start()
        applyBrightness()
        scheduleHide()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        val d = intent?.data
        if (d != null && ::web.isInitialized) web.loadUrl(d.toString())
    }

    // ---------- orientation layouts (v1.3.8) ----------
    // Portrait: bar on top. Landscape: bar moves to the BOTTOM,
    // WebView fills the rest (the quick rail is gone since v1.8.31).
    // The same views are simply re-parented, so the page never
    // reloads on rotation.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::web.isInitialized && ::contentRoot.isInitialized) arrangeLayout()
    }

    /** Crash catcher (v1.8.10, diagnostic): records the stack trace of
     *  any uncaught exception to konix_crash.txt in the download folder
     *  before the process dies, so a crash on the head unit — where no
     *  logcat is reachable — still tells us exactly where it happened.
     *  The next launch shows the trace in a dialog. */
    private fun crashFile(): java.io.File =
        java.io.File(DownloadManager.downloadDir(this), "konix_crash.txt")

    private fun installCrashCatcher() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = java.io.StringWriter()
                e.printStackTrace(java.io.PrintWriter(sw))
                crashFile().writeText(
                    "KoniX Light Browser crash\n" +
                    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                        .format(java.util.Date()) +
                    "\nThread: ${t.name}\n\n$sw")
            } catch (ignored: Exception) { }
            if (prev != null) prev.uncaughtException(t, e)
            else kotlin.system.exitProcess(1)
        }
    }

    // ---------- v1.8.16 batch (his picks, built on his word) ----------

    /** APK install prompt (his request): when a download finishes and
     *  the file is an APK, ask whether to install it. A Toast cannot
     *  take an answer, so the ask is a dialog. Only while this activity
     *  is in front — the Downloads screen has its own Open button. */
    private fun maybeOfferApkInstall(task: DownloadManager.Task) {
        if (!prefs.getBoolean("ask_apk_install", true)) return
        val name = task.fileName ?: return
        if (!name.lowercase().endsWith(".apk")) return
        val file = task.doneFile ?: return
        runOnUiThread {
            if (!activityResumed || isFinishing) return@runOnUiThread
            if (Build.VERSION.SDK_INT >= 17 && isDestroyed) return@runOnUiThread
            AlertDialog.Builder(this)
                .setTitle("Download finished")
                .setMessage("$name\nInstall this APK now?")
                .setPositiveButton("Install") { _, _ -> installApkFile(file) }
                .setNegativeButton("Not now", null)
                .show()
        }
    }

    private fun installApkFile(f: java.io.File) {
        if (!f.exists()) {
            Toast.makeText(this, "File not found: ${f.name}", Toast.LENGTH_SHORT).show(); return
        }
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(android.net.Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) { /* some units lack that settings page */ }
            Toast.makeText(this, "Allow 'install unknown apps' for KoniX first, then install again", Toast.LENGTH_LONG).show()
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(FilesProvider.uriFor(f), "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(this, "Could not open the installer: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /** Font request test for the web-font block: by file extension or
     *  by the Accept header the browser sends for font loads. */
    private fun isFontRequest(r: WebResourceRequest, u: String): Boolean {
        val p = try { android.net.Uri.parse(u).path ?: "" } catch (e: Exception) { "" }
        val lp = p.lowercase()
        if (lp.endsWith(".woff2") || lp.endsWith(".woff") || lp.endsWith(".ttf") ||
            lp.endsWith(".otf") || lp.endsWith(".eot")) return true
        val accept = r.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value ?: ""
        return accept.contains("font", ignoreCase = true)
    }

    // ----- default-browser prompt: launch 1 and every 5th launch -----
    private fun isDefaultBrowser(): Boolean {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val rm = getSystemService(android.app.role.RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(android.app.role.RoleManager.ROLE_BROWSER)) {
                    return rm.isRoleHeld(android.app.role.RoleManager.ROLE_BROWSER)
                }
            }
            val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("http://www.example.com"))
            val resolved = packageManager.resolveActivity(intent,
                android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            return resolved?.activityInfo?.packageName == packageName
        } catch (e: Exception) { return true } // cannot tell -> never nag
    }

    private fun maybePromptDefaultBrowser() {
        val count = prefs.getInt("launch_count", 0) + 1
        prefs.edit().putInt("launch_count", count).apply()
        if (count != 1 && count % 5 != 0) return
        if (isFinishing || isDefaultBrowser()) return
        // Never stack over the crash report dialog.
        try {
            if (java.io.File(DownloadManager.downloadDir(this), "konix_crash.txt").exists()) return
        } catch (e: Exception) { }
        AlertDialog.Builder(this)
            .setTitle("Default browser")
            .setMessage("Make KoniX Light Browser your default browser? Links from other apps will open here.")
            .setPositiveButton("Set as default") { _, _ -> requestDefaultBrowser() }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun requestDefaultBrowser() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val rm = getSystemService(android.app.role.RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(android.app.role.RoleManager.ROLE_BROWSER) &&
                    !rm.isRoleHeld(android.app.role.RoleManager.ROLE_BROWSER)) {
                    @Suppress("DEPRECATION")
                    startActivityForResult(
                        rm.createRequestRoleIntent(android.app.role.RoleManager.ROLE_BROWSER), 4247)
                    return
                }
            }
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        } catch (e: Exception) {
            Toast.makeText(this, "Open system Settings, Apps, Default apps, Browser app", Toast.LENGTH_LONG).show()
        }
    }

    // ----- per-site lists (storage picks 2 and 3) -----
    private fun siteList(key: String): MutableList<String> =
        (prefs.getString(key, "") ?: "").split("\n")
            .map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()

    private fun hostMatchesList(host: String?, list: List<String>): Boolean {
        if (host == null) return false
        val h = host.lowercase()
        return list.any { val e = it.lowercase(); h == e || h.endsWith(".$e") }
    }

    private fun showSiteListManager(title: String, key: String) {
        val list = siteList(key)
        val curHost = try { android.net.Uri.parse(web.url ?: "").host } catch (e: Exception) { null }
        val b = AlertDialog.Builder(this).setTitle(title)
        if (list.isEmpty()) b.setMessage("No sites yet. Use the button below on a site you want in this list.")
        else b.setItems(list.toTypedArray()) { _, which ->
            val removed = list[which]
            list.removeAt(which)
            prefs.edit().putString(key, list.joinToString("\n")).apply()
            Toast.makeText(this, "Removed $removed", Toast.LENGTH_SHORT).show()
        }
        if (curHost != null && !list.contains(curHost)) {
            b.setNeutralButton("Add $curHost") { _, _ ->
                list.add(curHost)
                prefs.edit().putString(key, list.joinToString("\n")).apply()
                Toast.makeText(this, "Added $curHost", Toast.LENGTH_SHORT).show()
            }
        }
        b.setNegativeButton("Close", null).show()
    }

    /** Storage pick 2: at exit, wipe the stored data of the listed
     *  sites only. Best-effort like the other exit wipes (onDestroy is
     *  not guaranteed on a process kill). */
    private fun applyAutoClearSites() {
        val list = siteList("autoclear_sites")
        if (list.isEmpty()) return
        try {
            WebStorage.getInstance().getOrigins { map ->
                map?.forEach { (k, _) ->
                    val origin = k as? String ?: return@forEach
                    val host = try { android.net.Uri.parse(origin).host } catch (e: Exception) { null }
                    if (hostMatchesList(host, list)) {
                        try { WebStorage.getInstance().deleteOrigin(origin) } catch (e: Exception) { }
                    }
                }
            }
        } catch (e: Exception) { }
    }

    /** Storage pick 3: service workers of listed sites get empty
     *  replies to every network load, so they cannot build or refresh
     *  an offline cache. The worker may still register; it just starves. */
    private fun setupServiceWorkerBlock() {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                android.webkit.ServiceWorkerController.getInstance().setServiceWorkerClient(
                    object : android.webkit.ServiceWorkerClient() {
                        override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse? {
                            val host = request?.url?.host ?: return null
                            return if (hostMatchesList(host, siteList("nosw_sites"))) {
                                WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            } else null
                        }
                    })
            }
        } catch (e: Exception) { /* some WebView providers lack SW support */ }
    }

    /** Storage pick 4: warn once at startup when any single site holds
     *  more than 50 MB of stored data; the Site data screen flags the
     *  same sites as LARGE with one-tap clear. */
    private fun checkStorageWatch() {
        try {
            WebStorage.getInstance().getOrigins { map ->
                var worst: String? = null; var worstUsage = 0L; var count = 0
                map?.forEach { (k, v) ->
                    val origin = k as? String ?: return@forEach
                    val o = v as? WebStorage.Origin ?: return@forEach
                    val usage = try { o.usage } catch (e: Exception) { 0L }
                    if (usage >= 50L * 1024 * 1024) {
                        count++
                        if (usage > worstUsage) { worstUsage = usage; worst = origin }
                    }
                }
                if (count > 0) runOnUiThread {
                    Toast.makeText(this@MainActivity,
                        "Storage warning: $count site(s) over 50 MB (biggest: $worst, ${fmtSize(worstUsage)}). See Site data & cache.",
                        Toast.LENGTH_LONG).show()
                }
            }
        } catch (e: Exception) { }
    }

    private fun showCrashIfAny() {
        try {
            val f = crashFile()
            if (!f.exists()) return
            val text = f.readText().take(6000)
            if (text.isBlank()) return
            val tv = TextView(this).apply {
                setText(text); textSize = 12f; setTextColor(Color.WHITE)
                setPadding(kxPad(24), kxPad(16), kxPad(24), kxPad(16))
                movementMethod = android.text.method.ScrollingMovementMethod.getInstance()
            }
            val sv = android.widget.ScrollView(this).apply { addView(tv) }
            AlertDialog.Builder(this)
                .setTitle("Last crash — please tell Koda")
                .setView(sv)
                .setPositiveButton("Copy") { _, _ ->
                    (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                        .setPrimaryClip(android.content.ClipData.newPlainText("crash", text))
                    Toast.makeText(this, "Crash report copied", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Delete & close") { _, _ -> try { f.delete() } catch (e: Exception) { } }
                .show()
        } catch (e: Exception) { /* the reporter must never crash the app */ }
    }

    // Half-circle handle gestures: a tap is held for 300 ms so a
    // second fast tap can turn it into a double-tap (auto-hide mode).
    // v1.8.29 (Achour's flip): single tap opens the Orbit wheel,
    // long-press shows/hides the bars — swapped from v1.8.14/v1.8.28.
    private fun onHandleTap() {
        if (handleMoved) { handleMoved = false; return }
        val pending = handleTapRunnable
        if (pending != null) {
            uiHandler.removeCallbacks(pending)
            handleTapRunnable = null
            toggleAutoHideMode()
            return
        }
        val r = Runnable {
            handleTapRunnable = null
            showWheel()
        }
        handleTapRunnable = r
        uiHandler.postDelayed(r, 300)
    }

    /** Auto-hide mode IS the floating/docked switch (v1.8.14): on =
     *  bars float over the page and hide themselves; off = bars are
     *  docked in the layout and stay where the user put them. */
    private fun toggleAutoHideMode() {
        val on = !prefs.getBoolean("autohide", true)
        prefs.edit().putBoolean("autohide", on).apply()
        arrangeLayout()
        if (on && !barsHidden) scheduleHide()
        Toast.makeText(this,
            if (on) "Auto-hide ON: bars float" else "Auto-hide OFF: bars docked",
            Toast.LENGTH_SHORT).show()
    }

    /** Three white dots for the half-circle handle, drawn as a bitmap
     *  (the head unit's font cannot be trusted with bullet glyphs). */
    // ---------- location bridge (v1.8.23) ----------
    private var locBridgeOn = false

    // App lock (v1.8.57, his item 1 — optional, default OFF)
    private var lockView: View? = null
    private var lockPausedAt = 0L
    private var lockPrompting = false
    private var lockColdChecked = false
    private var fpCancel: android.os.CancellationSignal? = null
    // Per-website lock (v1.8.58 — what Achour meant by "sites
    // individually"): lockForSite != null while the cover is up
    // for one site; unlockedHosts remembers this session's site
    // unlocks; appUnlocked gates site locks behind the app lock.
    private var lockForSite: String? = null
    private val unlockedHosts = mutableSetOf<String>()
    private var appUnlocked = false
    private val kxLoc = KxLocBridge()

    /** The KxLoc pull bridge exists only while a non-device location
     *  source is active; with the device source the WebView's native
     *  geolocation works untouched and no shim is injected. */
    private fun applyLocBridge() {
        if (!::web.isInitialized) return
        val want = LocHub.source(prefs) != "device"
        if (want && !locBridgeOn) {
            try { web.addJavascriptInterface(kxLoc, "KxLoc") } catch (e: Exception) { }
            locBridgeOn = true
        } else if (!want && locBridgeOn) {
            try { web.removeJavascriptInterface("KxLoc") } catch (e: Exception) { }
            locBridgeOn = false
        }
    }

    /** Debug borders (v1.8.20, Achour's inspection tool): coloured
     *  outlines showing each view's real box — PADDING lives inside the
     *  border, MARGINS are the gaps between borders. Bars are outlined
     *  red, their children teal, the half-circle handle yellow. Applied
     *  from arrangeLayout so it survives rotation and float/dock
     *  switches; toggled in Tools (pref debug_borders). */
    private fun applyDebugBorders() {
        val on = prefs.getBoolean("debug_borders", false)
        fun stroke(color: Int): GradientDrawable? =
            if (!on) null else GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(kxDp(1).coerceAtLeast(2), color)
            }
        try {
            val container = Color.parseColor("#FF3B30")
            val child = Color.parseColor("#30D5C8")
            barView.foreground = stroke(container)
            for (i in 0 until barView.childCount) barView.getChildAt(i).foreground = stroke(child)
            semiBtn?.foreground = stroke(Color.parseColor("#FFD60A"))
            overlayCol?.foreground = stroke(container)
        } catch (e: Exception) { }
    }

    /** Physical size (Achour's formula, v1.8.59): centimetres to
     *  pixels via the panel's real X dpi. A physical target is the
     *  same size on every screen — dp sizing never gave the handle
     *  that, which is why it came out small on the head unit. */
    private fun cmToPx(cm: Float): Float {
        val dm = resources.displayMetrics
        return cm * dm.xdpi / 2.54f
    }

    /** The three dots at a pixel scale: same proportions as the
     *  dp design (a 76x24-unit dots bitmap, factor 0.6, against a
     *  29-unit-tall button), driven by the button's real height. */
    private fun threeDotsBitmapPx(btnHeightPx: Int): android.graphics.Bitmap {
        val s = btnHeightPx * 0.6f / 29f
        val bmp = android.graphics.Bitmap.createBitmap((76 * s).toInt().coerceAtLeast(1), (24 * s).toInt().coerceAtLeast(1), android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        for (cx in listOf(14f, 38f, 62f)) c.drawCircle(cx * s, 12f * s, 7f * s, p)
        return bmp
    }

    private fun threeDotsBitmap(big: Boolean): android.graphics.Bitmap {
        // v1.8.18: the dots scale with density (and the portrait x2
        // factor), matching the handle's dp-based size.
        val s = (if (big) 2f else 1f) * resources.displayMetrics.density * uiScale(false) * 0.6f
        val bmp = android.graphics.Bitmap.createBitmap((76 * s).toInt(), (24 * s).toInt(), android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        for (cx in listOf(14f, 38f, 62f)) c.drawCircle(cx * s, 12f * s, 7f * s, p)
        return bmp
    }

    private fun arrangeLayout() {
        val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        // v1.8.14 (Achour's unified logic): auto-hide mode decides the
        // bars' nature in BOTH orientations — auto-hide ON = the bars
        // FLOAT over the page (show/hide costs no reflow); OFF = the
        // bars are DOCKED in the layout and stay put.
        val floating = prefs.getBoolean("autohide", true)
        listOf(barView, progBar, tabStack).forEach { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        contentRoot.removeAllViews()
        if (::rootLayout.isInitialized) overlayCol?.let { rootLayout.removeView(it) }
        barView.layoutParams = LinearLayout.LayoutParams(-1, -2)
        progBar.layoutParams = LinearLayout.LayoutParams(-1, kxDp(4))
        tabStack.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        // Backing: floating bars carry the solid black themselves;
        // docked bars sit on the root's own black, so theirs is off.
        val back = if (floating) Color.parseColor("#0B0B0D") else Color.TRANSPARENT
        barView.setBackgroundColor(back)
        if (land) {
            if (floating && ::rootLayout.isInitialized) {
                contentRoot.addView(progBar)
                contentRoot.addView(tabStack)
                barView.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
                rootLayout.addView(barView)
            } else {
                // Docked landscape (also the first-pass parking layout
                // during onCreate, before the frame exists).
                contentRoot.addView(progBar)
                contentRoot.addView(tabStack)
                contentRoot.addView(barView)
            }
        } else {
            if (floating && ::rootLayout.isInitialized) {
                contentRoot.addView(progBar)
                contentRoot.addView(tabStack)
                val col = overlayCol ?: LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                }.also { overlayCol = it }
                col.removeAllViews()
                col.addView(barView)
                col.layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.TOP)
                rootLayout.addView(col)
            } else {
                contentRoot.addView(barView)
                contentRoot.addView(progBar)
                contentRoot.addView(tabStack)
            }
        }
        // The half-circle handle rules both orientations now; it must
        // stay above the bars it summons. Size (v1.8.60, Achour):
        // a true half-circle whose radius is a PHYSICAL size from
        // settings — pref handle_r_land / handle_r_port in
        // millimetres, default 6 mm, via cmToPx/xdpi; height =
        // radius, width = diameter. Position: the saved fraction
        // of the screen width (pref handle_pos, default centred),
        // applied as a left margin from the bottom-start corner.
        if (::rootLayout.isInitialized) {
            val rMm = prefs.getFloat(if (land) "handle_r_land" else "handle_r_port", 6f)
            val bh = cmToPx(rMm / 10f).toInt().coerceAtLeast(1)
            val bw = bh * 2
            val screenW = resources.displayMetrics.widthPixels
            val frac = prefs.getFloat("handle_pos", 0.5f).coerceIn(0f, 1f)
            val left = (frac * screenW - bw / 2f).toInt().coerceIn(0, (screenW - bw).coerceAtLeast(0))
            semiBtn?.layoutParams = FrameLayout.LayoutParams(bw, bh,
                Gravity.BOTTOM or Gravity.LEFT).apply { leftMargin = left }
            (semiBtn?.background as? GradientDrawable)?.cornerRadii =
                floatArrayOf(bh.toFloat(), bh.toFloat(), bh.toFloat(), bh.toFloat(), 0f, 0f, 0f, 0f)
            semiBtn?.setImageBitmap(threeDotsBitmapPx(bh))
            semiBtn?.visibility = View.VISIBLE
            semiBtn?.bringToFront()
        }
        applyDebugBorders()
    }

    // ---------- quick bar ----------
    private fun quickLabel(i: Int): String = prefs.getString("q_label_$i", null) ?: quickDefaults[i].first
    private fun quickUrl(i: Int): String {
        prefs.getString("q_url_$i", null)?.let { return it }
        if (i == 0) prefs.getString("start_page", null)?.takeIf { it.isNotBlank() }?.let { return it }
        return quickDefaults[i].second
    }

    private fun editQuick(i: Int) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(kxPad(24), kxPad(12), kxPad(24), kxPad(4)) }
        val labelIn = EditText(this).apply { setText(quickLabel(i)); hint = "Label" }
        val urlIn = EditText(this).apply { setText(quickUrl(i)); hint = "https://…" }
        box.addView(labelIn); box.addView(urlIn)
        AlertDialog.Builder(this)
            .setTitle("Edit shortcut ${i + 1} (long-press again to change)")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val u = urlIn.text.toString().trim()
                prefs.edit()
                    .putString("q_label_$i", labelIn.text.toString().trim().ifEmpty { quickDefaults[i].first })
                    .putString("q_url_$i", if (u.startsWith("http")) u else "https://$u")
                    .apply()
            }
            .setNeutralButton("Reset") { _, _ ->
                prefs.edit().remove("q_label_$i").remove("q_url_$i").apply()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- bookmarks & history (stored as title<TAB>url lines) ----------
    private fun loadEntries(key: String): MutableList<Pair<String, String>> {
        val raw = prefs.getString(key, "") ?: ""
        val out = mutableListOf<Pair<String, String>>()
        for (line in raw.split("\n")) {
            if (line.isBlank()) continue
            val t = line.substringBefore('\t'); val u = line.substringAfter('\t', "")
            if (u.isNotEmpty()) out.add(t to u)
        }
        return out
    }

    private fun saveEntries(key: String, list: List<Pair<String, String>>) {
        prefs.edit().putString(key, list.joinToString("\n") { "${it.first.replace('\t', ' ')}\t${it.second}" }).apply()
    }

    private fun recordHistory(url: String, title: String?) {
        if (prefs.getBoolean("private_mode", false)) return // v1.6.0: private mode records nothing
        if (url.startsWith("about:") || url == HOME) return
        // v1.8.34: count FIRST — the dedupe return below used to skip
        // counting entirely for the current page (e.g. the restored
        // session page), which left the most-visited grid empty.
        countVisit(url, title)
        val list = loadEntries("history")
        if (list.firstOrNull()?.second == url) return
        list.removeAll { it.second == url }
        list.add(0, (title?.takeIf { it.isNotBlank() } ?: url) to url)
        while (list.size > 100) list.removeAt(list.size - 1)
        saveEntries("history", list)
    }

    // ---------- most-visited sites (v1.8.32, for the URL editor grid) ----------

    private data class Visit(val host: String, val count: Int, val title: String, val url: String)

    private fun loadVisits(): MutableList<Visit> {
        val raw = prefs.getString("visits", "") ?: ""
        val out = mutableListOf<Visit>()
        for (line in raw.split("\n")) {
            if (line.isBlank()) continue
            val parts = line.split("\t")
            if (parts.size < 4) continue
            out.add(Visit(parts[0], parts[1].toIntOrNull() ?: 1,
                parts[2].replace(' ', ' '), parts.subList(3, parts.size).joinToString("\t")))
        }
        return out
    }

    private fun saveVisits(list: List<Visit>) {
        prefs.edit().putString("visits",
            list.joinToString("\n") { "${it.host}\t${it.count}\t${it.title.replace('\t', ' ')}\t${it.url}" }).apply()
    }

    /** One count per recorded page visit, per site (host). The list
     *  stays in recency order; the grid's stable sort by count then
     *  breaks ties toward the most recently visited. Capped at 60
     *  sites. Counts accumulate from v1.8.32 onward. */
    private fun countVisit(url: String, title: String?) {
        if (prefs.getString("visits_last_url", null) == url) return
        prefs.edit().putString("visits_last_url", url).apply()
        val host = try { android.net.Uri.parse(url).host?.lowercase() } catch (e: Exception) { null } ?: return
        val list = loadVisits()
        val old = list.firstOrNull { it.host == host }
        list.removeAll { it.host == host }
        list.add(0, Visit(host, (old?.count ?: 0) + 1,
            title?.takeIf { it.isNotBlank() } ?: old?.title ?: host, url))
        while (list.size > 60) list.removeAt(list.size - 1)
        saveVisits(list)
    }

    /** Top sites by visit count, most visited first. */
    private fun mostVisited(): List<Visit> {
        var list = loadVisits()
        if (list.isEmpty()) {
            // One-time seed (v1.8.34): counting only exists since
            // v1.8.33, so on first use the grid is seeded from the
            // history Achour already has — grouped by site, count =
            // history entries per site, newest entry gives the
            // title and URL. Real counting takes over from there.
            val hist = loadEntries("history")
            if (hist.isNotEmpty()) {
                val byHost = LinkedHashMap<String, Visit>()
                val counts = HashMap<String, Int>()
                for ((t, u) in hist) {
                    val h = try { android.net.Uri.parse(u).host?.lowercase() } catch (e: Exception) { null } ?: continue
                    counts[h] = (counts[h] ?: 0) + 1
                    if (!byHost.containsKey(h)) byHost[h] = Visit(h, 0, t, u)
                }
                list = byHost.values.map { it.copy(count = counts[it.host] ?: 1) }.toMutableList()
                saveVisits(list)
            }
        }
        return list.sortedByDescending { it.count }.take(12)
    }

    private fun showBookmarks() {
        val list = loadEntries("bookmarks")
        if (list.isEmpty()) { Toast.makeText(this, "No bookmarks yet — menu → Add bookmark", Toast.LENGTH_SHORT).show(); return }
        AlertDialog.Builder(this)
            .setTitle("Bookmarks")
            .setItems(list.map { it.first }.toTypedArray()) { _, which -> web.loadUrl(list[which].second) }
            .setNeutralButton("Delete…") { _, _ ->
                AlertDialog.Builder(this).setTitle("Tap a bookmark to delete it")
                    .setItems(list.map { it.first }.toTypedArray()) { _, which ->
                        list.removeAt(which); saveEntries("bookmarks", list)
                        Toast.makeText(this, "Bookmark deleted", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showHistory() {
        val list = loadEntries("history")
        if (list.isEmpty()) { Toast.makeText(this, "No history yet", Toast.LENGTH_SHORT).show(); return }
        originsByHost { usage ->
            val labels = list.map { (title, url) ->
                val host = try { android.net.Uri.parse(url).host } catch (e: Exception) { null }
                val u = host?.let { usage[it] } ?: 0
                if (u > 0) "$title  ·  storage ${fmtSize(u)}" else title
            }
            AlertDialog.Builder(this)
                .setTitle("History — total cache ${fmtSize(totalCacheBytes())}")
                .setItems(labels.toTypedArray()) { _, which -> web.loadUrl(list[which].second) }
                .setNeutralButton("Clear all") { _, _ ->
                    prefs.edit().remove("history").remove("visits").remove("visits_last_url").apply()
                    Toast.makeText(this, "History cleared", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    /** Per-site AdBlock switch (v1.8.4): pref adblock_off_<host>, set
     *  from the menu's "AdBlock for this site" item. */
    private fun adBlockOffFor(wv: WebView?): Boolean {
        val h = try { android.net.Uri.parse(wv?.url ?: "").host } catch (e: Exception) { null }
            ?: return false
        return prefs.getBoolean("adblock_off_$h", false)
    }

    /** Per-site font exception (v1.8.17): pref fonts_ok_<host>, set from
     *  the menu's "Fonts for this site" item. Font blocking is ON by
     *  default since v1.8.17; this is the per-site unblock. */
    private fun fontsAllowedFor(wv: WebView?): Boolean {
        val h = try { android.net.Uri.parse(wv?.url ?: "").host } catch (e: Exception) { null }
            ?: return false
        return prefs.getBoolean("fonts_ok_$h", false)
    }

    /** Shared request interception (main window + popups): script plugin
     *  filter/cache rules first, then the built-in ad blocklist (unless
     *  the user switched AdBlock off for this page's site). */
    private fun interceptFor(wv: WebView?, r: WebResourceRequest?): WebResourceResponse? {
        if (r != null && !r.isForMainFrame) {
            val host = r.url?.host
            val u = r.url?.toString()
            if (u != null) {
                if (KxPlugins.isBlocked(prefs, u, host)) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                KxPlugins.intercept(this, prefs, r)?.let { return it }
                // Web-font block (v1.8.16, his speed pick 3): font files
                // are heavy and hold up text rendering. Blocked font
                // requests get an empty reply and the page falls back to
                // the system fonts. v1.8.17: blocking is ON by default,
                // with a per-site unblock (fonts_ok_<host>).
                if (prefs.getBoolean("block_fonts", true) && !fontsAllowedFor(wv) && isFontRequest(r, u)) {
                    return WebResourceResponse("application/octet-stream", null, ByteArrayInputStream(ByteArray(0)))
                }
                // Image queue (v1.8.9, plug-in module): at most 4
                // image downloads at a time; the rest wait their turn
                // instead of slamming the unit all at once. Hardened in
                // v1.8.10: the UA comes from a UI-thread-cached field
                // (never wv.settings on this background thread) and the
                // call is wrapped so nothing here can escape into the
                // WebView's callback machinery.
                if (ImageQueue.enabled(prefs)) {
                    try {
                        ImageQueue.fetch(this, r, cachedUA)?.let { return it }
                    } catch (e: Exception) { /* fall through to normal loading */ }
                }
            }
            if (host != null && AdBlock.isBlocked(host) && !adBlockOffFor(wv)) {
                AdBlock.blocked++
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
        }
        return null
    }

    /** Shared console handler: stores wrapped scripts' KONIXERR reports. */
    private fun onScriptConsole(cm: ConsoleMessage?): Boolean {
        val m = cm?.message() ?: return false
        if (!m.startsWith("KONIXERR::")) return false
        try {
            val rest = m.removePrefix("KONIXERR::")
            val tag = rest.substringBefore("::")
            val msg = rest.substringAfter("::", "")
            val s = Scripts.load(prefs).firstOrNull {
                it.name.replace(Regex("[^A-Za-z0-9_.-]"), "_") == tag
            }
            if (s != null) prefs.edit().putString("scripterr_" + s.name, msg.take(300)).apply()
        } catch (e: Exception) { /* reporting is best-effort */ }
        return true
    }

    // ---------- user scripts (v1.4.0; triggers v1.7.1) ----------
    private fun evalScript(wv: WebView, code: String) {
        try { wv.evaluateJavascript(code, null) }
        catch (e: Exception) { /* a bad script must never break the page */ }
    }

    /** Error reporting (v1.7.2): script code runs inside a try/catch that
     *  reports failures through console.error with a KONIXERR tag, which
     *  onConsoleMessage stores per script for the manager to display. */
    private fun errTag(s: UserScript): String =
        s.name.replace(Regex("[^A-Za-z0-9_.-]"), "_")

    private fun errCatch(s: UserScript): String =
        "catch(e){ console.error('KONIXERR::" + errTag(s) + "::' + (e && e.message ? e.message : e)); }"

    /** Scripts run as FUNCTIONS (v1.7.3): (function(arg){ code })(data).
     *  arg carries the trigger's event data:
     *   - end/start/first/runnow: {trigger, url, host}
     *   - click/clickall: + {x, y, target:{tag,id,cls,text,href,src}}
     *   - error: + {message, file, line, col}
     *   - fetch: + {url (the request), method, page} */
    private fun baseArg(s: UserScript, url: String): String {
        val host = try { android.net.Uri.parse(url).host } catch (e: Exception) { null }
        return JSONObject()
            .put("trigger", s.trigger)
            .put("url", url)
            .put("host", host ?: "")
            .toString()
    }

    private fun fnOf(s: UserScript): String = "(function(arg){\n" + s.code + "\n})"

    private fun wrapped(s: UserScript, url: String): String =
        "try {\n" + fnOf(s) + "(" + baseArg(s, url) + ");\n} " + errCatch(s)

    private fun runUserScripts(wv: WebView, url: String) {
        if (prefs.getBoolean("scripts_global_off", false)) return
        val host = try { android.net.Uri.parse(url).host } catch (e: Exception) { null }
        for (s in Scripts.load(prefs)) {
            if (!s.enabled || s.code.isBlank()) continue
            if (!Scripts.matches(s.pattern, url, host)) continue
            when (s.trigger) {
                "end" -> evalScript(wv, wrapped(s, url))
                "first" -> {
                    // Once per site, ever (persisted flag per script + host).
                    val key = "scriptonce_" + s.name + "_" + (host ?: "")
                    if (!prefs.getBoolean(key, false)) {
                        prefs.edit().putBoolean(key, true).apply()
                        evalScript(wv, wrapped(s, url))
                    }
                }
                "click" -> evalScript(wv, clickHook(s, once = true))
                "clickall" -> evalScript(wv, clickHook(s, once = false))
                "fetch" -> evalScript(wv, fetchHook(s))
                // "start" and "error" are installed from onPageStarted.
                else -> evalScript(wv, wrapped(s, url))
            }
        }
    }

    /** Arm a click listener; the script function receives the click data
     *  (coordinates + target element summary) as its arg. */
    private fun clickHook(s: UserScript, once: Boolean): String {
        val opts = if (once) ", { once: true }" else ""
        return "document.addEventListener('click', function(ev){ try { " +
            "var t = ev.target || {}; " +
            "var a = {trigger: '" + (if (once) "click" else "clickall") + "', url: location.href, host: location.host, " +
            "x: ev.clientX, y: ev.clientY, target: {tag: t.tagName || '', id: t.id || '', " +
            "cls: String(t.className || ''), text: (t.innerText || t.textContent || '').slice(0, 80), " +
            "href: t.href || '', src: t.src || ''}}; " +
            fnOf(s) + "(a); } " + errCatch(s) + " }" + opts + ");"
    }

    /** Wrap the code so it runs on the page's first fetch/XHR after load;
     *  arg carries the request URL and method. */
    private fun fetchHook(s: UserScript): String {
        val flag = "__kxF_" + Integer.toHexString(s.code.hashCode())
        return "(function(){\n" +
            "  if (window['$flag']) return; window['$flag'] = true;\n" +
            "  var fired = false;\n" +
            "  var fire = function(a){ try {\n" + fnOf(s) + "(a);\n} " + errCatch(s) + " };\n" +
            "  var once = function(u, m){ if (fired) return; fired = true; " +
            "fire({trigger: 'fetch', url: u || location.href, host: location.host, method: m || 'GET', page: location.href}); };\n" +
            "  if (window.fetch) { var of = window.fetch; window.fetch = function(input, init){ " +
            "var u = (typeof input === 'string') ? input : ((input && input.url) || ''); " +
            "var m = (init && init.method) || (input && input.method) || 'GET'; once(u, m); " +
            "return of.apply(this, arguments); }; }\n" +
            "  var oo = XMLHttpRequest.prototype.open;\n" +
            "  XMLHttpRequest.prototype.open = function(m, u){ once(u, m); return oo.apply(this, arguments); };\n" +
            "})();"
    }

    /** Scripts that must be in place before the page renders or errors:
     *  "start" runs immediately, "error" arms an error listener. Called
     *  from onPageStarted. */
    private fun runEarlyScripts(wv: WebView, url: String) {
        if (prefs.getBoolean("scripts_global_off", false)) return
        val host = try { android.net.Uri.parse(url).host } catch (e: Exception) { null }
        for (s in Scripts.load(prefs)) {
            if (!s.enabled || s.code.isBlank()) continue
            if (!Scripts.matches(s.pattern, url, host)) continue
            when (s.trigger) {
                "start" -> evalScript(wv, wrapped(s, url))
                "error" -> evalScript(wv,
                    "window.addEventListener('error', function(ev){ try { " +
                        "var a = {trigger: 'error', url: location.href, host: location.host, " +
                        "message: ev.message || '', file: ev.filename || '', line: ev.lineno || 0, col: ev.colno || 0}; " +
                        fnOf(s) + "(a); } " + errCatch(s) + " }, { once: true, capture: true });")
            }
        }
    }

    // ---------- KoniX Bridge plumbing (v1.7.0; popup support v1.7.4) ----------
    /** The bridge exists ONLY on pages whose site has an enabled user
     *  script; everywhere else window.KoniX is removed and never appears. */
    private fun bridgeActiveFor(url: String): Boolean {
        val host = try { android.net.Uri.parse(url).host } catch (e: Exception) { null }
        bridge.pageHost = host
        bridge.currentUrl = url
        return try {
            !prefs.getBoolean("scripts_global_off", false) &&
                Scripts.load(prefs).any { it.enabled && it.code.isNotBlank() && Scripts.matches(it.pattern, url, host) }
        } catch (e: Exception) { false }
    }

    private fun updateBridgeFor(url: String) {
        if (!::bridge.isInitialized || !::web.isInitialized) return
        val active = bridgeActiveFor(url)
        try {
            if (active && !bridgeRegistered) { web.addJavascriptInterface(bridge, "KoniX"); bridgeRegistered = true }
            else if (!active && bridgeRegistered) { web.removeJavascriptInterface("KoniX"); bridgeRegistered = false }
        } catch (e: Exception) { /* bridge registration is best-effort */ }
    }

    private fun updatePopupBridgeFor(url: String) {
        if (!::bridge.isInitialized) return
        val popup = popupWeb ?: return
        val active = bridgeActiveFor(url)
        try {
            if (active && !popupBridgeRegistered) { popup.addJavascriptInterface(bridge, "KoniX"); popupBridgeRegistered = true }
            else if (!active && popupBridgeRegistered) { popup.removeJavascriptInterface("KoniX"); popupBridgeRegistered = false }
        } catch (e: Exception) { /* best-effort */ }
    }

    /** Bridge calls and events always target the VISIBLE WebView: the
     *  popup while one is open, otherwise the main window. */
    fun kxEval(js: String) {
        val w = kxWeb() ?: return
        try { w.evaluateJavascript(js, null) } catch (e: Exception) { }
    }

    fun kxWeb(): WebView? = popupWeb ?: if (::web.isInitialized) web else null

    fun kxIsDark(): Boolean =
        if (prefs.getBoolean("autonight", false)) isNightNow() else prefs.getBoolean("dark_mode", false)

    /** In-page camera/mic requests (getUserMedia): granted only when the
     *  matching Android permission is granted to the app itself. */
    private fun onMediaPermRequest(request: PermissionRequest) {
        val needed = mutableListOf<String>()
        for (r in request.resources) {
            when (r) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                    if (checkSelfPermission(android.Manifest.permission.CAMERA) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED)
                        needed.add(android.Manifest.permission.CAMERA)
                PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                    if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED)
                        needed.add(android.Manifest.permission.RECORD_AUDIO)
                else -> { request.deny(); return }
            }
        }
        if (needed.isEmpty()) { request.grant(request.resources); return }
        mediaPermRequest = request
        try { requestPermissions(needed.toTypedArray(), KoniXBridge.REQ_MEDIA_PERM) }
        catch (e: Exception) { mediaPermRequest = null; request.deny() }
    }

    // ---------- site storage & cache sizes (v1.4.0) ----------
    // WebView exposes per-origin WEB STORAGE usage (WebStorage.Origin), but
    // its HTTP cache is ONE shared pool — per-site cache sizes do not exist in
    // any public API, so these views show real per-site storage plus the
    // TOTAL cache of the whole app.
    private fun fmtSize(n: Long): String = when {
        n < 1024 -> "$n B"
        n < 1024 * 1024 -> "${n / 1024} KB"
        else -> String.format("%.1f MB", n / 1048576.0)
    }

    private fun dirSizeOf(f: File): Long = when {
        !f.exists() -> 0
        f.isFile -> f.length()
        else -> f.listFiles()?.sumOf { dirSizeOf(it) } ?: 0
    }

    private fun totalCacheBytes(): Long =
        dirSizeOf(cacheDir) + dirSizeOf(codeCacheDir) + dirSizeOf(File(applicationInfo.dataDir, "app_webview"))

    private fun originsByHost(cb: (Map<String, Long>) -> Unit) {
        // NOTE: this SDK's android.jar declares getOrigins with a raw Map, so
        // keys/values arrive as Any? and are cast defensively.
        WebStorage.getInstance().getOrigins { map ->
            val out = mutableMapOf<String, Long>()
            map?.forEach { (k, v) ->
                val origin = k as? String ?: return@forEach
                val o = v as? WebStorage.Origin ?: return@forEach
                val host = try { android.net.Uri.parse(origin).host } catch (e: Exception) { null }
                if (host != null) {
                    val u = try { o.usage } catch (e: Exception) { 0L }
                    if (u > 0) out[host] = (out[host] ?: 0) + u
                }
            }
            runOnUiThread { cb(out) }
        }
    }

    private fun showSiteData() {
        WebStorage.getInstance().getOrigins { map ->
            val entries = mutableListOf<Pair<String, WebStorage.Origin>>()
            map?.forEach { (k, v) ->
                val origin = k as? String ?: return@forEach
                val o = v as? WebStorage.Origin ?: return@forEach
                entries.add(origin to o)
            }
            entries.sortByDescending { try { it.second.usage } catch (e: Exception) { 0L } }
            runOnUiThread {
                    if (entries.isEmpty()) {
                        Toast.makeText(this@MainActivity, "No site storage yet — total cache ${fmtSize(totalCacheBytes())}", Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }
                    val labels = entries.map { (origin, o) ->
                        val usage = try { o.usage } catch (e: Exception) { 0L }
                        "$origin — ${fmtSize(usage)}" +
                            if (usage >= 50L * 1024 * 1024) " — LARGE (over 50 MB)" else ""
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Site storage — total cache ${fmtSize(totalCacheBytes())}")
                        .setItems(labels.toTypedArray()) { _, which ->
                            val origin = entries[which].first
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("Delete storage for $origin?")
                                .setMessage("Local storage and databases of this site will be removed. It may log you out of the site.")
                                .setPositiveButton("Delete") { _, _ ->
                                    WebStorage.getInstance().deleteOrigin(origin)
                                    Toast.makeText(this@MainActivity, "Storage deleted for $origin", Toast.LENGTH_SHORT).show()
                                }
                                .setNegativeButton("Cancel", null).show()
                        }
                        .setNeutralButton("Clear cache") { _, _ ->
                            web.clearCache(true)
                            Toast.makeText(this@MainActivity, "Cache cleared", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("Close", null)
                        .show()
                }
        }
    }

    // ---------- per-site cookie backup / restore (v1.3.2) ----------
    // Our own WebView cookies only — Chrome's store is sandboxed + encrypted
    // and unreachable for any normal app. Saved per host in prefs; restore
    // re-sets them as session cookies (the public CookieManager API does not
    // expose expiry/attributes), then flushes them to disk.
    private fun cookieHosts(): List<String> =
        prefs.all.keys.filter { it.startsWith("cookies_") }.map { it.removePrefix("cookies_") }.sorted()

    private fun saveCookies() {
        val url = web.url
        val host = url?.let { android.net.Uri.parse(it).host }
        if (url == null || host == null) {
            Toast.makeText(this, "Open the site first, then save its cookies", Toast.LENGTH_SHORT).show(); return
        }
        val raw = CookieManager.getInstance().getCookie(url)
        if (raw.isNullOrBlank()) {
            Toast.makeText(this, "No cookies on $host yet — log in first", Toast.LENGTH_SHORT).show(); return
        }
        prefs.edit().putString("cookies_$host", raw).apply()
        Toast.makeText(this, "Cookies saved for $host (${raw.split(';').size} cookies)", Toast.LENGTH_LONG).show()
    }

    private fun applyCookies(host: String, raw: String) {
        val cm = CookieManager.getInstance()
        val base = "https://$host/"
        for (pair in raw.split(';')) {
            val p = pair.trim()
            if (p.isNotEmpty()) cm.setCookie(base, "$p; path=/")
        }
        cm.flush()
    }

    private fun restoreCookies() {
        val host = web.url?.let { android.net.Uri.parse(it).host }
        val savedHere = host?.let { prefs.getString("cookies_$it", null) }
        if (host != null && savedHere != null) {
            applyCookies(host, savedHere)
            Toast.makeText(this, "Cookies restored for $host — reloading", Toast.LENGTH_SHORT).show()
            web.reload()
            return
        }
        val hosts = cookieHosts()
        if (hosts.isEmpty()) {
            Toast.makeText(this, "No saved cookies yet — open a site and use Save cookies first", Toast.LENGTH_LONG).show(); return
        }
        AlertDialog.Builder(this)
            .setTitle("Restore cookies for which site?")
            .setItems(hosts.toTypedArray()) { _, which ->
                val h = hosts[which]
                applyCookies(h, prefs.getString("cookies_$h", "") ?: "")
                Toast.makeText(this, "Cookies restored for $h", Toast.LENGTH_SHORT).show()
                web.loadUrl("https://$h/")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- menu ----------
    private fun onOff(k: String) = if (prefs.getBoolean(k, false)) "ON" else "OFF"

    /** Screen-capture protection (v1.8.57, his item 1): FLAG_SECURE
     *  on the window — no screenshots, no screen recording, black
     *  recents thumbnail. Default ON. The app's own Screenshot tool
     *  goes blank while it is on: the system blocks everyone,
     *  including us (disclosed in the task list). */
    private fun applySecureFlag() {
        try {
            if (prefs.getBoolean("secure_screen", true))
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            else
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        } catch (e: Exception) { }
    }

    /** An unlock method = a secure device credential (PIN/pattern/
     *  password) or an enrolled fingerprint on a present sensor.
     *  The app lock refuses to arm without one — the no-lockout
     *  rule: never let the user arm a lock the device cannot open. */
    private fun hasUnlockMethod(): Boolean {
        try {
            val km = getSystemService(android.app.KeyguardManager::class.java)
            if (km?.isKeyguardSecure == true) return true
        } catch (e: Exception) { }
        try {
            @Suppress("DEPRECATION")
            val fm = getSystemService(android.hardware.fingerprint.FingerprintManager::class.java)
            @Suppress("DEPRECATION")
            if (fm != null && fm.isHardwareDetected && fm.hasEnrolledFingerprints()) return true
        } catch (e: Exception) { }
        return false
    }

    private fun showLock(forSite: String? = null) {
        if (lockView != null) return
        lockForSite = forSite
        val frame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B0B0D"))
            isClickable = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
        }
        col.addView(TextView(this).apply {
            text = if (forSite != null) "Site locked" else "KoniX is locked"
            textSize = 20f; setTextColor(Color.WHITE)
            gravity = android.view.Gravity.CENTER
        })
        col.addView(TextView(this).apply {
            text = if (forSite != null) "$forSite asks for unlock" else "Unlock to continue"
            textSize = 14f
            setTextColor(Color.parseColor("#9A9AA0")); gravity = android.view.Gravity.CENTER
            setPadding(0, kxPad(8), 0, kxPad(24))
        })
        val btn = Button(this).apply {
            text = "Unlock"
            setOnClickListener { promptUnlock() }
        }
        konixBtn(btn)
        col.addView(btn, LinearLayout.LayoutParams(kxDp(200), LinearLayout.LayoutParams.WRAP_CONTENT))
        if (forSite != null) {
            // A site lock always has an exit: leave the site
            // without unlocking. The app lock has none.
            val leave = Button(this).apply {
                text = "Leave site"
                setOnClickListener { leaveLockedSite() }
            }
            konixBtn(leave)
            col.addView(leave, LinearLayout.LayoutParams(kxDp(200), LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = kxPad(12) })
        }
        frame.addView(col, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
            .apply { gravity = android.view.Gravity.CENTER })
        (window.decorView as? android.view.ViewGroup)?.addView(frame, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        lockView = frame
    }

    private fun promptUnlock() {
        if (lockView == null || lockPrompting) return
        // Fingerprint first when the hardware and an enrolled
        // finger exist; any hard error (including the system's
        // lockout after repeated failures) falls back to the
        // device credential.
        try {
            @Suppress("DEPRECATION")
            val fm = getSystemService(android.hardware.fingerprint.FingerprintManager::class.java)
            @Suppress("DEPRECATION")
            if (fm != null && fm.isHardwareDetected && fm.hasEnrolledFingerprints()) {
                lockPrompting = true
                val cancel = android.os.CancellationSignal()
                fpCancel = cancel
                @Suppress("DEPRECATION")
                fm.authenticate(null, cancel, 0,
                    object : android.hardware.fingerprint.FingerprintManager.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(
                            result: android.hardware.fingerprint.FingerprintManager.AuthenticationResult?) {
                            lockPrompting = false; unlockApp()
                        }
                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            lockPrompting = false
                            if (errorCode != android.hardware.fingerprint.FingerprintManager.FINGERPRINT_ERROR_CANCELED)
                                promptDeviceCredential()
                        }
                        override fun onAuthenticationFailed() { }
                    },
                    android.os.Handler(android.os.Looper.getMainLooper()))
                return
            }
        } catch (e: Exception) { lockPrompting = false }
        promptDeviceCredential()
    }

    private fun promptDeviceCredential() {
        if (lockView == null || lockPrompting) return
        try {
            val km = getSystemService(android.app.KeyguardManager::class.java)
            val intent = km?.createConfirmDeviceCredentialIntent("KoniX Light Browser", "Unlock to continue")
            if (intent != null) {
                lockPrompting = true
                startActivityForResult(intent, REQ_APPLOCK)
            } else {
                // The device lost its credential after the lock was
                // armed — never trap the user: disarm and open.
                prefs.edit().putBoolean("app_lock", false).apply()
                Toast.makeText(this, "App lock turned OFF — this device has no unlock method", Toast.LENGTH_LONG).show()
                unlockApp()
            }
        } catch (e: Exception) { lockPrompting = false }
    }

    private fun unlockApp() {
        try { fpCancel?.cancel() } catch (e: Exception) { }
        fpCancel = null
        lockPrompting = false
        lockPausedAt = 0L
        val v = lockView ?: return
        lockView = null
        try { (v.parent as? android.view.ViewGroup)?.removeView(v) } catch (e: Exception) { }
        val site = lockForSite
        lockForSite = null
        if (site != null) {
            unlockedHosts.add(site)
        } else {
            appUnlocked = true
            // An app unlock may reveal a locked site underneath.
            if (::web.isInitialized) maybeLockSite(web.url)
        }
    }

    /** Per-website lock (v1.8.58): when a page whose host is in
     *  the locked_sites list starts on the active view, cover it
     *  until it is unlocked once for this session. The app lock
     *  takes precedence — a site lock never stacks under it; it
     *  chains after the app unlock instead (see unlockApp). */
    private fun maybeLockSite(url: String?) {
        if (url.isNullOrBlank() || lockView != null) return
        val host = try { android.net.Uri.parse(url).host?.lowercase() } catch (e: Exception) { null } ?: return
        if (host in unlockedHosts) return
        if (!siteList("locked_sites").contains(host)) return
        if (prefs.getBoolean("app_lock", false) && !appUnlocked) return
        showLock(host)
        promptUnlock()
    }

    /** The site lock's exit: drop the cover WITHOUT unlocking and
     *  navigate away from the locked page. */
    private fun leaveLockedSite() {
        try { fpCancel?.cancel() } catch (e: Exception) { }
        fpCancel = null
        lockPrompting = false
        lockForSite = null
        val v = lockView ?: return
        lockView = null
        try { (v.parent as? android.view.ViewGroup)?.removeView(v) } catch (e: Exception) { }
        try {
            if (::web.isInitialized) {
                if (web.canGoBack()) web.goBack() else web.loadUrl(startPage())
            }
        } catch (e: Exception) { }
    }
    private fun onOffDefault(k: String) = if (prefs.getBoolean(k, true)) "ON" else "OFF"

    /** Grouped menu renderer (v1.8.4): sections separated by divider
     *  lines — AlertDialog.setItems cannot draw separators, so the menu
     *  is a custom view. Tapping an item closes the dialog, then runs it. */
    private fun showGroupedMenu(title: String, groups: List<List<Pair<String, () -> Unit>>>) {
        val dlg = AlertDialog.Builder(this).create()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#141416"))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#141416"))
            setPadding(kxPad(8), kxPad(8), kxPad(8), kxPad(8))
        }
        fun renderGroups(gs: List<List<Pair<String, () -> Unit>>>) {
            col.removeAllViews()
            gs.forEachIndexed { gi, group ->
                if (gi > 0) col.addView(View(this).apply {
                    setBackgroundColor(Color.parseColor("#3A3A3E"))
                    layoutParams = LinearLayout.LayoutParams(-1, kxDp(2)).apply { topMargin = kxPad(8); bottomMargin = kxPad(8) }
                })
                for ((label, action) in group) {
                    col.addView(TextView(this).apply {
                        text = label; textSize = 17f
                        setTextColor(Color.parseColor("#EDEDF2"))
                        setPadding(kxPad(20), kxPad(16), kxPad(20), kxPad(16))
                        setOnClickListener { dlg.dismiss(); action() }
                    })
                }
            }
        }
        // Menu search (v1.8.48, Achour): one search box at the top
        // that searches this menu AND the sub-menus (the main Menu
        // and Tools & settings). Tapping a result runs it directly.
        val searchIndex = lazy {
            val out = ArrayList<Triple<String, String, () -> Unit>>()
            for (g in menuGroups()) for ((label, action) in g) out.add(Triple(label, "Menu", action))
            for (g in toolsGroups()) for ((label, action) in g) out.add(Triple(label, "Tools & settings", action))
            out
        }
        fun renderResults(q: String) {
            col.removeAllViews()
            val needle = q.lowercase()
            val hits = searchIndex.value.filter { it.first.lowercase().contains(needle) }
            if (hits.isEmpty()) {
                col.addView(TextView(this).apply {
                    text = "No menu item matches \"$q\""
                    textSize = 15f; setTextColor(Color.parseColor("#8E8E93"))
                    setPadding(kxPad(20), kxPad(16), kxPad(20), kxPad(16))
                })
            }
            for ((label, parent, action) in hits) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(kxPad(20), kxPad(12), kxPad(20), kxPad(12))
                }
                row.addView(TextView(this).apply {
                    text = label; textSize = 17f; setTextColor(Color.parseColor("#EDEDF2"))
                })
                row.addView(TextView(this).apply {
                    text = "in $parent"; textSize = 12f; setTextColor(Color.parseColor("#8E8E93"))
                })
                row.setOnClickListener { dlg.dismiss(); action() }
                col.addView(row)
            }
        }
        val search = EditText(this).apply {
            hint = "Search menu and Tools & settings..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8E8E93"))
            setBackgroundColor(Color.parseColor("#26262B"))
            setPadding(kxPad(20), kxPad(14), kxPad(20), kxPad(14))
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                leftMargin = kxPad(16); rightMargin = kxPad(16)
                topMargin = kxPad(12); bottomMargin = kxPad(4)
            }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { }
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { }
                override fun afterTextChanged(e: android.text.Editable?) {
                    val q = e?.toString()?.trim().orEmpty()
                    if (q.isEmpty()) renderGroups(groups) else renderResults(q)
                }
            })
        }
        root.addView(search)
        root.addView(ScrollView(this).apply { addView(col) })
        renderGroups(groups)
        dlg.setTitle(title)
        dlg.setView(root)
        dlg.setButton(AlertDialog.BUTTON_NEGATIVE, "Close") { _, _ -> }
        dlg.show()
    }

    /** Navigate (v1.8.27, from the Maps URLs documentation Achour
     *  supplied): the official Directions URL with NO origin, so Maps
     *  starts from the browser's current location source — device,
     *  Bluetooth stream, or simulator. */
    private fun showNavigate() {
        val field = EditText(this).apply {
            hint = "Destination (city, address, place)"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8E8E93"))
            setBackgroundColor(Color.parseColor("#26262B"))
            setPadding(kxPad(20), kxPad(14), kxPad(20), kxPad(14))
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0B0D"))
            setPadding(kxPad(20), kxPad(16), kxPad(20), kxPad(8))
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Navigate to")
            .setView(box)
            .setPositiveButton("Navigate") { _, _ ->
                val dest = field.text?.toString()?.trim().orEmpty()
                if (dest.isNotEmpty()) {
                    val url = "https://www.google.com/maps/dir/?api=1&destination=" +
                        java.net.URLEncoder.encode(dest, "UTF-8") +
                        "&travelmode=driving&dir_action=navigate"
                    if (::web.isInitialized) web.loadUrl(url)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
        field.requestFocus()
    }

    // ---------- the Orbit wheel (v1.8.28, plug-in: built only when opened) ----------

    private var wheelView: KxWheelView? = null

    private fun closeWheel() {
        wheelView?.let { rootLayout?.removeView(it) }
        wheelView = null
    }

    /** Level 1: Menu, Bookmarks, Downloads, History, Scripts
     *  (Achour's order). Centre tap: level 2 — the 5 quick sites,
     *  which live only here since the bar was removed (v1.8.31, the
     *  same build that flipped the levels at his word). Long-press
     *  a site slice edits it. */
    private fun showWheel(level: Int = 1) {
        closeWheel()
        val frame = rootLayout ?: return
        val w = frame.width; val h = frame.height
        if (w == 0 || h == 0) return
        val labels: Array<String>
        val icons: Array<android.graphics.Bitmap?>
        val center: android.graphics.Bitmap?
        if (level == 1) {
            labels = arrayOf("Menu", "Bookmarks", "Downloads", "History", "Share")
            icons = arrayOf(
                Icons.get(this, Icons.Kind.MENU, 64).bitmap,
                Icons.get(this, Icons.Kind.BOOKMARK, 64).bitmap,
                Icons.get(this, Icons.Kind.DOWN, 64).bitmap,
                Icons.get(this, Icons.Kind.HISTORY, 64).bitmap,
                Icons.get(this, Icons.Kind.SHARE, 64).bitmap)
            center = Icons.get(this, Icons.Kind.HOME, 64).bitmap
        } else {
            labels = Array(5) { quickLabel(it) }
            icons = Array(5) { Icons.get(this, quickIcons[it], 64).bitmap }
            center = Icons.get(this, Icons.Kind.MENU, 64).bitmap
        }
        val wheel = KxWheelView(this, w / 2f, h / 2f, kotlin.math.min(w, h) * 0.46f, 0, labels, icons, center)
        wheel.listener = object : KxWheelView.Listener {
            override fun onSliceTap(slice: Int) {
                closeWheel()
                if (level == 2) {
                    if (::web.isInitialized) web.loadUrl(quickUrl(slice))
                } else when (slice) {
                    0 -> showMenu()
                    1 -> showBookmarks()
                    2 -> startActivity(Intent(this@MainActivity, DownloadsActivity::class.java))
                    3 -> showHistory()
                    4 -> showShareMenu()
                }
            }
            override fun onSliceLongPress(slice: Int) {
                if (level == 2) { closeWheel(); editQuick(slice) }
            }
            override fun onCenterTap() { showWheel(if (level == 1) 2 else 1) }
            override fun onCenterLongPress() { }
            override fun onOutsideTap() { closeWheel() }
        }
        frame.addView(wheel, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        wheelView = wheel
    }

    /** The wheel's Share slice (v1.8.63, Achour's picks 1/2/3/6/7
     *  from the share-menu list): every way the current page
     *  leaves the app, in one menu. Scripts, which held this
     *  wheel slice until now, stays in the main menu. */
    private fun showShareMenu() {
        val url = if (::web.isInitialized) web.url else null
        if (url.isNullOrBlank()) { Toast.makeText(this, "No page loaded", Toast.LENGTH_SHORT).show(); return }
        val host = try { android.net.Uri.parse(url).host } catch (e: Exception) { null } ?: ""
        val items = arrayOf(
            "Share via apps...",
            "Send link via Bluetooth",
            "Send link + cookies via Bluetooth",
            "Copy link",
            "Show QR code")
        AlertDialog.Builder(this)
            .setTitle("Share — $host")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, url)
                        }
                        startActivity(Intent.createChooser(send, "Share page"))
                    }
                    1 -> BtSync.sendLink(this, prefs, url, web.title)
                    2 -> BtSync.sendLinkWithCookies(this, prefs, url, web.title)
                    3 -> {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("link", url))
                        Toast.makeText(this, "Link copied", Toast.LENGTH_SHORT).show()
                    }
                    4 -> showQrCode(url)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /** QR for the current link (v1.8.63, his pick 7): the code
     *  image comes from api.qrserver.com, fetched on a plain
     *  background thread — needs internet at that moment (the
     *  caveat he accepted); a failure shows the URL as text. */
    private fun showQrCode(url: String) {
        val status = TextView(this).apply {
            text = "Loading QR code..."; textSize = 14f; setTextColor(Color.WHITE)
            setPadding(kxPad(20), kxPad(16), kxPad(20), kxPad(8))
        }
        val iv = ImageView(this).apply {
            setPadding(kxPad(24), kxPad(4), kxPad(24), kxPad(16))
            minimumWidth = kxDp(280); minimumHeight = kxDp(280)
            adjustViewBounds = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status); addView(iv)
        }
        AlertDialog.Builder(this)
            .setTitle("Scan to open")
            .setView(col)
            .setPositiveButton("Close", null)
            .show()
        Thread {
            var bmp: android.graphics.Bitmap? = null
            try {
                val api = "https://api.qrserver.com/v1/create-qr-code/?size=320x320&data=" +
                    java.net.URLEncoder.encode(url, "UTF-8")
                val conn = java.net.URL(api).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 6000; conn.readTimeout = 6000
                conn.inputStream.use { bmp = android.graphics.BitmapFactory.decodeStream(it) }
            } catch (e: Exception) { bmp = null }
            runOnUiThread {
                if (bmp != null) {
                    iv.setImageBitmap(bmp)
                    status.text = url
                } else {
                    status.text = "Could not load the QR code (needs internet).\n\n" + url
                }
            }
        }.start()
    }

    private fun showMenu() {
        showGroupedMenu("Menu \u2014 ${AdBlock.blocked} ads/trackers blocked", menuGroups())
    }

    /** The main menu's groups — shared by the dialog menu and the
     *  left-edge swipe panel (v1.8.36). */
    private fun menuGroups(): List<List<Pair<String, () -> Unit>>> {
        val host = try { android.net.Uri.parse(web.url ?: "").host } catch (e: Exception) { null }
        val adOff = host != null && prefs.getBoolean("adblock_off_$host", false)
        val fontsOk = host != null && prefs.getBoolean("fonts_ok_$host", false)
        return listOf(
            listOf(
                "Add bookmark" to {
                    val url = web.url
                    if (url != null) {
                        val list = loadEntries("bookmarks")
                        list.removeAll { it.second == url }
                        list.add(0, (web.title?.takeIf { it.isNotBlank() } ?: url) to url)
                        saveEntries("bookmarks", list)
                        Toast.makeText(this, "Bookmarked", Toast.LENGTH_SHORT).show()
                    }
                },
                "Bookmarks" to { showBookmarks() },
                "History" to { showHistory() },
                "Find in page" to { showFind() },
                if (inTranslatedView()) "Show original" to { showOriginalPage() }
                else "Translate page" to { translatePage() },
                "Share page" to {
                    val url = web.url
                    if (url != null) {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, url)
                        }
                        startActivity(Intent.createChooser(send, "Share page"))
                    }
                },
                "Navigate to..." to { showNavigate() },
                "Send link via Bluetooth" to {
                    BtSync.sendLink(this, prefs, web.url, web.title)
                },
                "Copy link" to {
                    val url = web.url
                    if (url != null) {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("link", url))
                        Toast.makeText(this, "Link copied", Toast.LENGTH_SHORT).show()
                    }
                }
            ),
            listOf(
                "Desktop site: ${onOff("desktop_ua")}" to {
                    val on = !prefs.getBoolean("desktop_ua", false)
                    prefs.edit().putBoolean("desktop_ua", on).apply()
                    web.settings.userAgentString = if (on) DESKTOP_UA else origUA
                    web.reload()
                },
                "Dark mode: ${onOff("dark_mode")}" to {
                    if (Build.VERSION.SDK_INT < 29) {
                        Toast.makeText(this, "Dark mode needs a newer WebView (Android 10+) on this device", Toast.LENGTH_LONG).show()
                    } else {
                        val on = !prefs.getBoolean("dark_mode", false)
                        prefs.edit().putBoolean("dark_mode", on).apply()
                        applyDarkMode()
                    }
                },
                "Lite mode (no images): ${onOff("lite_mode")}" to {
                    val on = !prefs.getBoolean("lite_mode", false)
                    prefs.edit().putBoolean("lite_mode", on).apply()
                    web.settings.blockNetworkImage = on
                    web.settings.loadsImagesAutomatically = !on
                    web.reload()
                },
                "AdBlock for this site: ${if (adOff) "OFF" else "ON"}" to {
                    if (host != null) {
                        prefs.edit().putBoolean("adblock_off_$host", !adOff).apply()
                        Toast.makeText(this, "AdBlock ${if (adOff) "ON" else "OFF"} for $host", Toast.LENGTH_SHORT).show()
                        web.reload()
                    } else Toast.makeText(this, "No page loaded", Toast.LENGTH_SHORT).show()
                },
                "Fonts for this site: ${if (fontsOk) "Allowed" else "Blocked"}" to {
                    if (host != null) {
                        prefs.edit().putBoolean("fonts_ok_$host", !fontsOk).apply()
                        Toast.makeText(this, "Fonts ${if (fontsOk) "blocked" else "allowed"} for $host", Toast.LENGTH_SHORT).show()
                        web.reload()
                    } else Toast.makeText(this, "No page loaded", Toast.LENGTH_SHORT).show()
                },
                "Save cookies for this site" to { saveCookies() },
                "Restore cookies..." to { restoreCookies() },
                "Scripts on this site..." to { showSiteScripts() },
                "Site settings..." to { showSiteSettings() }
            ),
            listOf(
                "Downloads" to { startActivity(Intent(this@MainActivity, DownloadsActivity::class.java)) },
                "Site data & cache" to { showSiteData() },
                "Voice search" to { voiceSearch() },
                "Scripts" to { startActivity(Intent(this@MainActivity, ScriptsActivity::class.java)) },
                "Clear history on exit: ${onOff("clear_hist_exit")}" to {
                    val on = !prefs.getBoolean("clear_hist_exit", false)
                    prefs.edit().putBoolean("clear_hist_exit", on).apply()
                    Toast.makeText(this, "Clear history on exit: ${if (on) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
                },
                "Permissions..." to { showPermissions() },
                "Tools & settings..." to { showTools() }
            )
        )
    }

    private fun setSiteListMembership(key: String, host: String, member: Boolean) {
        val list = siteList(key)
        if (member) { if (!list.contains(host)) list.add(host) } else list.remove(host)
        prefs.edit().putString(key, list.joinToString("\n")).apply()
    }

    /** Site settings (v1.8.52, Achour's pick 4): every per-site
     *  switch for the CURRENT host in one panel, over the same prefs
     *  the individual menu items already use — adblock_off_<host>,
     *  fonts_ok_<host>, ua_site_<host>, autoclear_sites, nosw_sites.
     *  Nothing is migrated; this is one door to the same rooms.
     *  Changes that only take effect on a fresh load reload the
     *  page when the panel closes. */
    /** Default handler for YouTube links (v1.8.61, Achour):
     *  Android never lets an app grant ITSELF default status, so
     *  this opens the system's per-app "Open by default" page for
     *  KoniX — the best available intent wins, with fallbacks for
     *  ROMs that strip pages. The manifest's YouTube host filter
     *  is what the system offers/remembers there. */
    private fun openYouTubeDefaultSettings() {
        val candidates = listOf(
            Intent(android.provider.Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
                android.net.Uri.parse("package:$packageName")),
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:$packageName")),
            Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                Toast.makeText(this,
                    "On the system page: turn ON 'Open supported links' and check youtube.com + youtu.be. " +
                    "On older systems: tap a YouTube link in any app, choose KoniX, then 'Always'.",
                    Toast.LENGTH_LONG).show()
                return
            } catch (e: Exception) { }
        }
        Toast.makeText(this,
            "No settings page found — open Settings > Apps > KoniX Light Browser > Open by default and enable youtube.com + youtu.be",
            Toast.LENGTH_LONG).show()
    }

    /** Default-browser shortcut (v1.8.62, Achour): on his unit
     *  the per-app "Open supported links" toggle is disabled
     *  (YouTube links can only ever be VERIFIED for Google's own
     *  app), so the working route is the browser role — every
     *  unverified web link, YouTube included, goes to the default
     *  browser. Best path first: the system's role-request dialog
     *  (API 29+); its result, or older systems, fall back to the
     *  Default apps settings page. */
    private fun openDefaultBrowserSettings() {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                val rm = getSystemService(android.app.role.RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(android.app.role.RoleManager.ROLE_BROWSER)) {
                    if (rm.isRoleHeld(android.app.role.RoleManager.ROLE_BROWSER)) {
                        Toast.makeText(this, "KoniX is already your default browser — YouTube links open here", Toast.LENGTH_LONG).show()
                        return
                    }
                    startActivityForResult(
                        rm.createRequestRoleIntent(android.app.role.RoleManager.ROLE_BROWSER), REQ_DEFBROWSER)
                    return
                }
            } catch (e: Exception) { }
        }
        openDefaultAppsPage()
    }

    private fun openDefaultAppsPage() {
        val candidates = listOf(
            Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:$packageName"))
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                Toast.makeText(this, "Choose KoniX Light Browser as the Browser app", Toast.LENGTH_LONG).show()
                return
            } catch (e: Exception) { }
        }
        Toast.makeText(this, "No settings page found — open Settings > Apps > Default apps > Browser and choose KoniX", Toast.LENGTH_LONG).show()
    }

    /** Handle radius settings (v1.8.60, Achour): one slider per
     *  orientation, 3–15 mm in half-millimetre steps, default
     *  6 mm. Changes apply live (arrangeLayout re-runs behind the
     *  dialog) and persist as millimetre floats. The neutral
     *  button re-centres the movable handle. */
    private fun showHandleRadius() {
        val landMm = prefs.getFloat("handle_r_land", 6f)
        val portMm = prefs.getFloat("handle_r_port", 6f)
        fun mmToProgress(mm: Float) = ((mm - 3f) / 0.5f).toInt().coerceIn(0, 24)
        fun progressToMm(pr: Int) = 3f + 0.5f * pr
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kxPad(20), kxPad(16), kxPad(20), kxPad(8))
        }
        fun row(label: String, mm: Float, onChange: (Float) -> Unit): LinearLayout {
            val r = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val tv = TextView(this).apply {
                text = "$label: ${"%.1f".format(mm)} mm"; textSize = 15f; setTextColor(Color.WHITE)
            }
            val sb = android.widget.SeekBar(this).apply {
                max = 24; progress = mmToProgress(mm)
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb2: android.widget.SeekBar?, pr: Int, fromUser: Boolean) {
                        val v = progressToMm(pr)
                        tv.text = "$label: ${"%.1f".format(v)} mm"
                        onChange(v)
                    }
                    override fun onStartTrackingTouch(sb2: android.widget.SeekBar?) { }
                    override fun onStopTrackingTouch(sb2: android.widget.SeekBar?) { }
                })
            }
            r.addView(tv)
            r.addView(sb, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            return r
        }
        col.addView(row("Landscape radius", landMm) { v ->
            prefs.edit().putFloat("handle_r_land", v).apply(); arrangeLayout()
        })
        col.addView(row("Portrait radius", portMm) { v ->
            prefs.edit().putFloat("handle_r_port", v).apply(); arrangeLayout()
        })
        AlertDialog.Builder(this)
            .setTitle("Handle radius (default 6.0 mm)")
            .setView(col)
            .setNeutralButton("Centre the handle") { _, _ ->
                prefs.edit().putFloat("handle_pos", 0.5f).apply(); arrangeLayout()
            }
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showSiteSettings() {
        val host = try { android.net.Uri.parse(web.url ?: "").host } catch (e: Exception) { null }
        if (host == null) { Toast.makeText(this, "No page loaded", Toast.LENGTH_SHORT).show(); return }
        var reloadNeeded = false
        var lockCheck = false
        val labels = arrayOf(
            "AdBlock for this site",
            "Allow web fonts for this site",
            "Desktop site for this site",
            "Auto-clear this site's data at exit",
            "No service worker for this site",
            "Lite for this site (no images)",
            "Locked site (unlock to open)"
        )
        val state = booleanArrayOf(
            !prefs.getBoolean("adblock_off_$host", false),
            prefs.getBoolean("fonts_ok_$host", false),
            effectiveDesktop(host),
            siteList("autoclear_sites").contains(host),
            siteList("nosw_sites").contains(host),
            prefs.getBoolean("lite_site_$host", false),
            siteList("locked_sites").contains(host)
        )
        val dlg = AlertDialog.Builder(this)
            .setTitle("Site settings \u2014 $host")
            .setMultiChoiceItems(labels, state) { _, which, isChecked ->
                when (which) {
                    0 -> { prefs.edit().putBoolean("adblock_off_$host", !isChecked).apply(); reloadNeeded = true }
                    1 -> { prefs.edit().putBoolean("fonts_ok_$host", isChecked).apply(); reloadNeeded = true }
                    2 -> { prefs.edit().putBoolean("ua_site_$host", isChecked).apply(); reloadNeeded = true }
                    3 -> setSiteListMembership("autoclear_sites", host, isChecked)
                    4 -> setSiteListMembership("nosw_sites", host, isChecked)
                    5 -> { prefs.edit().putBoolean("lite_site_$host", isChecked).apply(); reloadNeeded = true }
                    6 -> { setSiteListMembership("locked_sites", host, isChecked); if (isChecked) lockCheck = true }
                }
            }
            .setNeutralButton("Back up cookies") { _, _ -> showCookieBackups() }
            .setPositiveButton("Close", null)
            .create()
        dlg.setOnDismissListener {
            if (reloadNeeded) try { web.reload() } catch (e: Exception) { }
            // Locking the site you are standing on applies at once.
            if (lockCheck) try { maybeLockSite(web.url) } catch (e: Exception) { }
        }
        dlg.show()
    }

    /** Scripts on this site (v1.7.2): toggle the scripts matching the
     *  current page without opening the script manager. */
    private fun showSiteScripts() {
        val url = web.url
        if (url == null) { Toast.makeText(this, "No page loaded", Toast.LENGTH_SHORT).show(); return }
        val host = try { android.net.Uri.parse(url).host } catch (e: Exception) { null }
        val all = Scripts.load(prefs)
        val matching = all.withIndex().filter { (_, s) -> Scripts.matches(s.pattern, url, host) }
        if (matching.isEmpty()) {
            Toast.makeText(this, "No scripts match this site", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = matching.map { (_, s) -> "${s.name}  —  ${if (s.enabled) "ON" else "OFF"}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Scripts on ${host ?: "this site"} — tap to toggle")
            .setItems(labels) { _, which ->
                val idx = matching[which].index
                val l = Scripts.load(prefs)
                l[idx] = l[idx].copy(enabled = !l[idx].enabled)
                Scripts.save(prefs, l)
                showSiteScripts()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showFind() {
        val input = EditText(this).apply { setText(lastFind); hint = "Find in page…"; setPadding(kxPad(24), kxPad(8), kxPad(24), kxPad(8)) }
        AlertDialog.Builder(this)
            .setTitle("Find in page (repeat with same text = next)")
            .setView(input)
            .setPositiveButton("Find") { _, _ ->
                val q = input.text.toString()
                if (q.isEmpty()) return@setPositiveButton
                if (q == lastFind) web.findNext(true) else { lastFind = q; web.findAllAsync(q) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun voiceSearch() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak a site or search…")
            }
            startActivityForResult(intent, REQ_VOICE)
        } catch (e: Exception) {
            Toast.makeText(this, "Voice search is not available on this device", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == KoniXBridge.REQ_CAPTURE || requestCode == KoniXBridge.REQ_PICK ||
            requestCode == KoniXBridge.REQ_BT_ENABLE) {
            if (::bridge.isInitialized) bridge.onActivityResult(requestCode, resultCode, data)
            return
        }
        if (requestCode == REQ_DEFBROWSER) {
            // The role dialog's answer: granted → done; refused →
            // the manual Default apps page is the remaining route.
            if (resultCode == RESULT_OK)
                Toast.makeText(this, "KoniX is now your default browser — YouTube links will open here", Toast.LENGTH_LONG).show()
            else openDefaultAppsPage()
            return
        }
        if (requestCode == REQ_APPLOCK) {
            lockPrompting = false
            if (resultCode == RESULT_OK) unlockApp()
            return
        }
        if (requestCode == REQ_IMPORT && resultCode == RESULT_OK && data?.data != null) {
            try {
                val text = contentResolver.openInputStream(data.data!!)?.bufferedReader()?.readText()
                if (text != null) applyImport(text)
                else Toast.makeText(this, "Import failed — cannot read the file", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Import failed — invalid backup file", Toast.LENGTH_SHORT).show()
            }
        }
        if (requestCode == REQ_FILE) {
            val cb = fileUploadCallback; fileUploadCallback = null
            if (cb != null) {
                var uris: Array<android.net.Uri>? = null
                if (resultCode == RESULT_OK && data != null) {
                    val clip = data.clipData
                    if (clip != null && clip.itemCount > 0) {
                        uris = Array(clip.itemCount) { clip.getItemAt(it).uri }
                    } else if (data.data != null) {
                        uris = arrayOf(data.data!!)
                    }
                }
                cb.onReceiveValue(uris)
            }
        }
        if (requestCode == REQ_VOICE && resultCode == RESULT_OK) {
            val text = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!text.isNullOrBlank()) {
                val pf = popupField
                if (pf != null) { pf.setText(text); pf.setSelection(pf.text.length) }
                else loadFromQuery(text)
            }
        }
    }

    // ---------- external links (v1.5.0) ----------
    /** true = handled here (do NOT load in WebView). http/https and internal
     *  schemes load normally; tel:/mailto:/sms:/geo:/market:/intent: go to
     *  their apps instead of ending on a scheme error page. */
    private fun handleExternalLink(url: String): Boolean {
        val scheme = try { android.net.Uri.parse(url).scheme?.lowercase() } catch (e: Exception) { null } ?: return false
        if (scheme == "http" || scheme == "https" || scheme == "about" || scheme == "data" ||
            scheme == "blob" || scheme == "file" || scheme == "javascript") return false
        return try {
            val intent = if (scheme == "intent") Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                         else Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
            // Keep Google Maps in the browser (v1.8.26, his setting —
            // Tools > "Prevent Maps app opening", default ON): an
            // intent:// aimed at the Maps app, or at a Maps web URL,
            // loads its web target right here instead of switching
            // apps mid-browse.
            if (scheme == "intent" && prefs.getBoolean("block_maps_app", true) && isMapsIntent(intent)) {
                val target = intent.getStringExtra("browser_fallback_url")
                    ?: intent.data?.toString()
                if (target != null && ::web.isInitialized &&
                    (target.startsWith("http://") || target.startsWith("https://"))) {
                    web.loadUrl(target)
                }
                return true
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (e: Exception) {
            Toast.makeText(this, "No app found for this link", Toast.LENGTH_SHORT).show()
            true // handled: never dump the user on a scheme error page
        }
    }

    /** True when an intent points at Google Maps: the Maps app
     *  package, maps.google.com, or google.com/maps. */
    private fun isMapsIntent(intent: Intent): Boolean {
        try {
            if (intent.`package` == "com.google.android.apps.maps") return true
            val u = intent.data ?: return false
            val host = u.host?.lowercase() ?: return false
            if (host == "maps.google.com") return true
            if ((host == "www.google.com" || host == "google.com") &&
                u.path?.startsWith("/maps") == true) return true
        } catch (e: Exception) { }
        return false
    }

    // ---------- popup windows (v1.5.0) ----------
    private fun openPopup(resultMsg: android.os.Message) {
        try {
            closePopup()
            val popup = WebView(this)
            if (Build.VERSION.SDK_INT >= 26) {
                popup.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_YES)
            }
            popup.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true)
            popup.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView?, r: WebResourceRequest?): Boolean {
                    val url = r?.url?.toString() ?: return false
                    return handleExternalLink(url)
                }
                // Scripts + bridge inside popups too (v1.7.4).
                override fun onPageStarted(v: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(v, url, favicon)
                    if (url != null) {
                        updatePopupBridgeFor(url)
                        if (popupBridgeRegistered) { try { v?.evaluateJavascript(KoniXBridge.SHIM, null) } catch (e: Exception) { } }
                        runEarlyScripts(popup, url)
                    }
                }
                override fun onPageFinished(v: WebView?, url: String?) {
                    super.onPageFinished(v, url)
                    if (url != null) {
                        updatePopupBridgeFor(url)
                        if (popupBridgeRegistered) { try { v?.evaluateJavascript(KoniXBridge.SHIM, null) } catch (e: Exception) { } }
                        runUserScripts(popup, url)
                    }
                }
                override fun shouldInterceptRequest(v: WebView?, r: WebResourceRequest?): WebResourceResponse? =
                    this@MainActivity.interceptFor(v, r)
            }
            popup.webChromeClient = object : WebChromeClient() {
                override fun onCloseWindow(w: WebView?) { closePopup() }
                override fun onCreateWindow(v: WebView?, d: Boolean, g: Boolean, m: android.os.Message?): Boolean {
                    // a popup opening another popup reuses this same popup
                    if (m == null) return false
                    val t = m.obj as? WebView.WebViewTransport ?: return false
                    t.webView = popup
                    m.sendToTarget()
                    return true
                }
                override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
                    this@MainActivity.onGeoPrompt(origin, callback)
                }
                override fun onPermissionRequest(request: PermissionRequest?) {
                    if (request == null) return
                    this@MainActivity.onMediaPermRequest(request)
                }
                override fun onConsoleMessage(cm: ConsoleMessage?): Boolean =
                    this@MainActivity.onScriptConsole(cm)
                override fun onShowFileChooser(wv: WebView?, cb: ValueCallback<Array<android.net.Uri>>?, params: FileChooserParams?): Boolean {
                    this@MainActivity.openFileChooser(cb, params)
                    return true
                }
            }
            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(Color.parseColor("#0B0B0D"))
                setPadding(kxPad(8), kxPad(8), kxPad(8), kxPad(8))
            }
            bar.addView(Button(this).apply {
                text = "Close"; konixBtn(this)
                layoutParams = LinearLayout.LayoutParams(-2, -2)
                setOnClickListener { closePopup() }
            })
            bar.addView(TextView(this).apply {
                text = "Popup window"
                setTextColor(Color.parseColor("#C7C7CC")); textSize = 15f
                setPadding(kxPad(16), 0, 0, 0)
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, -1)
            })
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.BLACK)
                addView(bar)
                addView(popup, LinearLayout.LayoutParams(-1, 0, 1f))
            }
            popupContainer = box
            popupWeb = popup
            rootLayout.addView(box, FrameLayout.LayoutParams(-1, -1))
            val transport = resultMsg.obj as WebView.WebViewTransport
            transport.webView = popup
            resultMsg.sendToTarget()
        } catch (e: Exception) { /* popup is best-effort; the page keeps working */ }
    }

    private fun closePopup() {
        popupContainer?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        popupContainer = null
        if (popupBridgeRegistered) {
            try { popupWeb?.removeJavascriptInterface("KoniX") } catch (e: Exception) { }
            popupBridgeRegistered = false
        }
        try { popupWeb?.destroy() } catch (e: Exception) { }
        popupWeb = null
        // Bridge focus returns to the main window's current page.
        if (::bridge.isInitialized) {
            val u = if (::web.isInitialized) web.url else null
            if (u != null) updateBridgeFor(u)
        }
    }

    // ---------- geolocation (v1.5.0) ----------
    private fun onGeoPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
        if (callback == null || origin == null) return
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            callback.invoke(origin, true, false)
            return
        }
        geoOrigin = origin; geoCallback = callback
        try {
            requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOCATION)
        } catch (e: Exception) {
            callback.invoke(origin, false, false)
            geoCallback = null; geoOrigin = null
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == KoniXBridge.REQ_PERM) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (::bridge.isInitialized) bridge.onPermResult(granted)
            return
        }
        if (requestCode == KoniXBridge.REQ_MEDIA_PERM) {
            val req = mediaPermRequest; mediaPermRequest = null
            if (req != null) {
                val granted = grantResults.isNotEmpty() && grantResults.all {
                    it == android.content.pm.PackageManager.PERMISSION_GRANTED }
                if (granted) req.grant(req.resources) else req.deny()
            }
            return
        }
        if (requestCode == REQ_LOCATION) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            val cb = geoCallback; val origin = geoOrigin
            geoCallback = null; geoOrigin = null
            if (cb != null && origin != null) cb.invoke(origin, granted, false)
            if (!granted) Toast.makeText(this, "Location permission denied — sites cannot use your location", Toast.LENGTH_SHORT).show()
        }
        if (requestCode == BtSync.REQ_BT) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) Toast.makeText(this, "Bluetooth permission denied — cookie sync cannot run", Toast.LENGTH_SHORT).show()
            return
        }
        if (requestCode == REQ_STORAGE) {
            if (hasStoragePerm()) Toast.makeText(this, "Storage permission granted", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- file upload (v1.5.0) ----------
    private fun openFileChooser(cb: ValueCallback<Array<android.net.Uri>>?, params: WebChromeClient.FileChooserParams?) {
        fileUploadCallback?.onReceiveValue(null)
        fileUploadCallback = cb
        val accept = params?.acceptTypes?.firstOrNull { it.isNotBlank() } ?: "*/*"
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = accept
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE,
                params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE)
        }
        try {
            startActivityForResult(Intent.createChooser(intent, "Choose a file"), REQ_FILE)
        } catch (e: Exception) {
            fileUploadCallback?.onReceiveValue(null)
            fileUploadCallback = null
        }
    }

    // ---------- auto-hide bars (v1.6.0) ----------
    private fun scheduleHide() {
        uiHandler.removeCallbacks(hideRunnable)
        if (prefs.getBoolean("autohide", true) && !barsHidden && customView == null) {
            uiHandler.postDelayed(hideRunnable, 4000)
        }
    }

    private fun hideBars() {
        if (customView != null || !::barView.isInitialized) return
        barsHidden = true
        barView.visibility = View.GONE
    }

    private fun showBars() {
        if (!::barView.isInitialized) return
        barsHidden = false
        barView.visibility = View.VISIBLE
        scheduleHide()
    }

    // ---------- auto night mode + brightness (v1.6.0) ----------
    private fun isNightNow(): Boolean {
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return h >= 19 || h < 7
    }

    private fun applyDarkMode() {
        if (Build.VERSION.SDK_INT < 29 || !::web.isInitialized) return
        val dark = if (prefs.getBoolean("autonight", false)) isNightNow() else prefs.getBoolean("dark_mode", false)
        @Suppress("DEPRECATION")
        web.settings.forceDark = if (dark) WebSettings.FORCE_DARK_ON else WebSettings.FORCE_DARK_OFF
    }

    private fun applyBrightness() {
        val pct = prefs.getInt("bright_pct", -1)
        val lp = window.attributes
        lp.screenBrightness = if (pct < 0) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else pct / 100f
        window.attributes = lp
    }

    private fun showBrightness() {
        val cur = prefs.getInt("bright_pct", -1)
        val seek = SeekBar(this).apply {
            max = 100
            progress = if (cur < 0) 60 else cur
            setPadding(kxPad(32), kxPad(16), kxPad(32), kxPad(8))
        }
        AlertDialog.Builder(this)
            .setTitle("App brightness (10–100%)")
            .setView(seek)
            .setPositiveButton("Save") { _, _ ->
                val v = seek.progress.coerceIn(10, 100)
                prefs.edit().putInt("bright_pct", v).apply()
                applyBrightness()
            }
            .setNeutralButton("System default") { _, _ ->
                prefs.edit().putInt("bright_pct", -1).apply()
                applyBrightness()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- private mode (v1.6.0) ----------
    // WebView has ONE shared cookie/storage store, so private mode here means:
    // nothing is recorded while it is ON (no history, no session restore), and
    // cookies + site storage + cache are WIPED when it is turned OFF or the
    // app closes — which also logs you out of sites. The half-circle
    // handle turns purple while private mode is on.
    private fun wipeTraces() {
        try {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
            if (::web.isInitialized) web.clearCache(true)
        } catch (e: Exception) { /* best-effort */ }
    }

    private fun updateHandleTint() {
        val priv = prefs.getBoolean("private_mode", false)
        (semiBtn?.background as? GradientDrawable)?.setColor(
            if (priv) Color.rgb(88, 40, 110) else Color.parseColor("#0A84FF")
        )
    }

    private fun togglePrivate() {
        val on = !prefs.getBoolean("private_mode", false)
        prefs.edit().putBoolean("private_mode", on).apply()
        updateHandleTint()
        if (on) {
            Toast.makeText(this, "Private mode ON: nothing is recorded. Cookies and site data will be wiped when you leave it (sites will log you out).", Toast.LENGTH_LONG).show()
        } else {
            wipeTraces()
            Toast.makeText(this, "Private mode OFF: cookies and site data wiped", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- per-site desktop/mobile memory (v1.6.0) ----------
    /** Lite for a host (v1.8.53, his pick 12): the global Lite
     *  mode, or the site's own switch (pref lite_site_<host>, set
     *  in Site settings). */
    private fun effectiveLite(host: String): Boolean =
        prefs.getBoolean("lite_mode", false) || prefs.getBoolean("lite_site_$host", false)

    private fun applyLiteFor(v: WebView, url: String) {
        val h = try { android.net.Uri.parse(url).host } catch (e: Exception) { null } ?: return
        val want = effectiveLite(h)
        try {
            if (v.settings.blockNetworkImage != want) {
                v.settings.blockNetworkImage = want
                v.settings.loadsImagesAutomatically = !want
            }
        } catch (e: Exception) { }
    }

    private fun isYouTubeHost(url: String): Boolean {
        val h = try { android.net.Uri.parse(url).host?.lowercase() } catch (e: Exception) { null } ?: return false
        return h == "youtube.com" || h.endsWith(".youtube.com") ||
            h == "youtu.be" || h.endsWith(".youtu.be")
    }

    private fun effectiveDesktop(host: String): Boolean =
        if (prefs.contains("ua_site_$host")) prefs.getBoolean("ua_site_$host", false)
        else prefs.getBoolean("desktop_ua", false)

    private fun applyUAFor(url: String) {
        val h = try { android.net.Uri.parse(url).host } catch (e: Exception) { null } ?: return
        val want = if (effectiveDesktop(h)) DESKTOP_UA else origUA
        if (web.settings.userAgentString != want) web.settings.userAgentString = want
    }

    private fun toggleSiteDesktop() {
        val url = web.url
        val host = url?.let { try { android.net.Uri.parse(it).host } catch (e: Exception) { null } }
        if (host == null) { Toast.makeText(this, "Open a site first", Toast.LENGTH_SHORT).show(); return }
        val on = !effectiveDesktop(host)
        prefs.edit().putBoolean("ua_site_$host", on).apply()
        applyUAFor(url)
        web.reload()
        Toast.makeText(this, "Desktop mode for $host: ${if (on) "ON" else "OFF"} (remembered)", Toast.LENGTH_SHORT).show()
    }

    // ---------- search engine + start page (v1.6.0) ----------
    private fun searchUrl(q: String): String {
        val enc = android.net.Uri.encode(q)
        return when (prefs.getString("search_engine", "duckduckgo")) {
            "google" -> "https://www.google.com/search?q=$enc"
            "bing" -> "https://www.bing.com/search?q=$enc"
            "startpage" -> "https://www.startpage.com/sp/search?query=$enc"
            "custom" -> (prefs.getString("search_custom", "") ?: "").let { t ->
                if (t.contains("%s")) t.replace("%s", enc) else t + enc
            }
            else -> "https://duckduckgo.com/html/?q=$enc"
        }
    }

    private fun showSearchEngines() {
        val ids = arrayOf("duckduckgo", "google", "bing", "startpage", "custom")
        val names = arrayOf("DuckDuckGo", "Google", "Bing", "Startpage", "Custom...")
        val cur = ids.indexOf(prefs.getString("search_engine", "duckduckgo")).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Search engine")
            .setSingleChoiceItems(names, cur) { dlg, which ->
                if (ids[which] == "custom") {
                    val input = EditText(this).apply {
                        setText(prefs.getString("search_custom", "") ?: "")
                        hint = "https://example.com/search?q=%s"
                        setPadding(kxPad(24), kxPad(8), kxPad(24), kxPad(8))
                    }
                    AlertDialog.Builder(this).setTitle("Custom search URL")
                        .setView(input)
                        .setPositiveButton("Save") { _, _ ->
                            prefs.edit().putString("search_engine", "custom")
                                .putString("search_custom", input.text.toString().trim()).apply()
                        }
                        .setNegativeButton("Cancel", null).show()
                } else {
                    prefs.edit().putString("search_engine", ids[which]).apply()
                    Toast.makeText(this, "Search engine: ${names[which]}", Toast.LENGTH_SHORT).show()
                }
                dlg.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startPage(): String =
        prefs.getString("start_page", null)?.takeIf { it.isNotBlank() } ?: HOME

    private fun showStartPage() {
        val input = EditText(this).apply {
            setText(prefs.getString("start_page", "") ?: "")
            hint = "Leave empty to reset to the default home"
            setPadding(kxPad(24), kxPad(8), kxPad(24), kxPad(8))
        }
        AlertDialog.Builder(this)
            .setTitle("Start page")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                var v = input.text.toString().trim()
                if (v.isEmpty()) {
                    prefs.edit().remove("start_page").apply()
                } else {
                    if (!v.startsWith("http://") && !v.startsWith("https://")) v = "https://$v"
                    prefs.edit().putString("start_page", v).apply()
                }
                Toast.makeText(this, "Start page saved", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Use current page") { _, _ ->
                val u = web.url
                if (u != null) {
                    prefs.edit().putString("start_page", u).apply()
                    Toast.makeText(this, "Start page = current page", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- translate (v1.6.0) ----------
    /** Translate page (upgraded v1.8.52, Achour's pick 2): pick the
     *  target language — remembered in pref translate_lang — and the
     *  page reopens through Google Translate's web proxy. While a
     *  translated page is showing, the menu item becomes
     *  "Show original" (the pre-translate URL is kept in pref
     *  translate_orig). Honest limit: pages behind a login can lose
     *  their session inside the proxy view. Zero idle cost: this is
     *  just a menu action and a URL load, no module stays loaded. */
    private fun translatePage() {
        val url = web.url
        if (url == null) { Toast.makeText(this, "Open a page first", Toast.LENGTH_SHORT).show(); return }
        val langs = listOf("ar" to "\u0627\u0644\u0639\u0631\u0628\u064a\u0629", "fr" to "Fran\u00e7ais", "en" to "English")
        val cur = prefs.getString("translate_lang", null)
            ?: java.util.Locale.getDefault().language.ifBlank { "ar" }
        val checked = langs.indexOfFirst { it.first == cur }.takeIf { it >= 0 } ?: 0
        AlertDialog.Builder(this)
            .setTitle("Translate page to...")
            .setSingleChoiceItems(langs.map { it.second }.toTypedArray(), checked) { d, which ->
                val lang = langs[which].first
                prefs.edit().putString("translate_lang", lang)
                    .putString("translate_orig", url).apply()
                d.dismiss()
                web.loadUrl("https://translate.google.com/translate?sl=auto&tl=$lang&u=" + android.net.Uri.encode(url))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun inTranslatedView(): Boolean {
        val h = try { android.net.Uri.parse(web.url ?: "").host } catch (e: Exception) { null } ?: return false
        return h == "translate.google.com" || h.endsWith("-translate.goog") ||
            h.endsWith("translate.googleusercontent.com")
    }

    private fun showOriginalPage() {
        val orig = prefs.getString("translate_orig", null)
        if (orig.isNullOrBlank()) {
            Toast.makeText(this, "Original page not known — use Back", Toast.LENGTH_SHORT).show(); return
        }
        web.loadUrl(orig)
    }

    // ---------- long-press menus (v1.6.0) ----------
    /** Media type for direct media-file links (v1.7.1 — external player). */
    private fun mediaTypeFor(url: String): String? {
        val u = url.lowercase().substringBefore('?').substringBefore('#')
        return when {
            u.endsWith(".mp4") || u.endsWith(".mkv") || u.endsWith(".webm") || u.endsWith(".avi") ||
                u.endsWith(".mov") || u.endsWith(".m3u8") || u.endsWith(".mpd") || u.endsWith(".ts") -> "video/*"
            u.endsWith(".mp3") || u.endsWith(".aac") || u.endsWith(".ogg") || u.endsWith(".m4a") ||
                u.endsWith(".flac") || u.endsWith(".wav") -> "audio/*"
            else -> null
        }
    }

    /** Opens [url] in a new tab inside [groupId] and switches to it. */
    private fun openLinkInNewTab(url: String, groupId: Long) {
        if (tabs.size >= 12) {
            Toast.makeText(this, "12 tabs maximum", Toast.LENGTH_SHORT).show()
            return
        }
        val t = KxTab(nextTabId++, url, "")
        t.groupId = groupId
        tabs.add(t)
        switchTab(t)
        saveTabs()
    }

    /** "Open in new Group" (v1.8.49): pick the group the new tab
     *  is born in — or create a fresh group for it. */
    private fun showOpenInGroup(url: String) {
        val all = ArrayList<Pair<Long, String>>()
        fun walk(gid: Long, prefix: String) {
            val label = if (gid == 0L) "Global Group" else prefix + groupName(gid)
            all.add(gid to label)
            for (sub in childGroups(gid)) walk(sub.id, label + " / ")
        }
        walk(0L, "")
        val names = (all.map { it.second } + "+ New group..." +
            "+ New group with current tab").toTypedArray()
        AlertDialog.Builder(this).setTitle("Open in group...").setItems(names) { _, which ->
            when {
                which < all.size -> openLinkInNewTab(url, all[which].first)
                which == all.size -> {
                    promptGroupName("New group", "") { name ->
                        val g = KxGroup(nextGroupId++, name, 0L)
                        tabGroups.add(g)
                        saveTabs()
                        openLinkInNewTab(url, g.id)
                    }
                }
                else -> {
                    // v1.8.51 (Achour): a fresh group that takes the
                    // CURRENT tab in with the new one.
                    val cur = activeTab
                    if (cur == null) {
                        openLinkInNewTab(url, 0L)
                    } else if (tabs.size >= 12) {
                        Toast.makeText(this, "12 tabs maximum", Toast.LENGTH_SHORT).show()
                    } else {
                        promptGroupName("New group", "") { name ->
                            val g = KxGroup(nextGroupId++, name, 0L)
                            tabGroups.add(g)
                            cur.groupId = g.id
                            openLinkInNewTab(url, g.id)
                        }
                    }
                }
            }
        }.show()
    }

    private fun showLinkMenu(url: String) {
        val mediaType = mediaTypeFor(url)
        val items = mutableListOf("Copy link", "Open link", "Share link",
            "Open in new tab", "Open in new Group", "Share link via Bluetooth")
        if (mediaType != null) items.add("Play in external player")
        AlertDialog.Builder(this)
            .setTitle(url)
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    "Copy link" -> {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("link", url))
                        Toast.makeText(this, "Link copied", Toast.LENGTH_SHORT).show()
                    }
                    "Open link" -> web.loadUrl(url)
                    "Share link" -> {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, url)
                        }
                        startActivity(Intent.createChooser(send, "Share link"))
                    }
                    "Open in new tab" -> openLinkInNewTab(url, activeTab?.groupId ?: 0L)
                    "Open in new Group" -> showOpenInGroup(url)
                    "Share link via Bluetooth" -> BtSync.sendLink(this, prefs, url, url)
                    "Play in external player" -> {
                        // External player (selected in v1.6.0, delivered v1.7.1):
                        // stream the media URL straight to a player app.
                        try {
                            val play = Intent(Intent.ACTION_VIEW)
                                .setDataAndType(android.net.Uri.parse(url), mediaType)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(play)
                        } catch (e: Exception) {
                            Toast.makeText(this, "No player app found for this media", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showImageMenu(url: String) {
        AlertDialog.Builder(this)
            .setTitle("Image")
            .setItems(arrayOf("Save image", "Open image", "Copy image link")) { _, which ->
                when (which) {
                    0 -> {
                        val name = URLUtil.guessFileName(url, null, null)
                        val cookie = CookieManager.getInstance().getCookie(url)
                        DownloadManager.enqueue(this, url, name, cookie, web.settings.userAgentString)
                        DownloadService.ensure(this)
                        Toast.makeText(this, "Downloading $name", Toast.LENGTH_SHORT).show()
                    }
                    1 -> web.loadUrl(url)
                    2 -> {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("image", url))
                        Toast.makeText(this, "Image link copied", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- backup export / import (v1.6.0) ----------
    /** Restores the tab structure from a profile backup (v1.8.52):
     *  groups and tabs REPLACE the current ones (the import dialog
     *  says so). Runs through the normal tab machinery — every old
     *  tab is closed properly, the imported ones are created fresh
     *  and the saved active one is shown; pages load from their
     *  URLs. Returns how many tabs were restored (0 = none). */
    private fun restoreTabsFromBackup(tObj: JSONObject): Int {
        val tArr = tObj.optJSONArray("tabs") ?: return 0
        val gArr = tObj.optJSONArray("groups")
        val newGroups = ArrayList<KxGroup>()
        if (gArr != null) for (i in 0 until gArr.length()) {
            val gp = gArr.optJSONArray(i) ?: continue
            val gid = gp.optLong(0)
            if (gid == 0L) continue
            newGroups.add(KxGroup(gid, gp.optString(1, "Group"), gp.optLong(2)))
        }
        val gIds = newGroups.map { it.id }.toHashSet()
        for (g in newGroups) if (g.parentId != 0L && g.parentId !in gIds) g.parentId = 0L
        class Imp(val url: String, val title: String, val keep: Boolean, val gid: Long)
        val imps = ArrayList<Imp>()
        for (i in 0 until minOf(tArr.length(), 12)) {
            val tp = tArr.optJSONArray(i) ?: continue
            val u = tp.optString(0)
            if (u.isEmpty()) continue
            val gid = tp.optLong(3)
            imps.add(Imp(u, tp.optString(1), tp.optInt(2) == 1, if (gid in gIds) gid else 0L))
        }
        if (imps.isEmpty()) return 0
        // Close every current tab; closing the last one spawns a
        // fresh start tab, which is removed again at the end.
        for (t in ArrayList(tabs)) closeTab(t)
        val leftover = tabs.firstOrNull()
        tabGroups.clear(); tabGroups.addAll(newGroups)
        nextGroupId = (newGroups.maxOfOrNull { it.id } ?: 0L) + 1
        val created = ArrayList<KxTab>()
        var keepCount = 0
        for (imp in imps) {
            val t = KxTab(nextTabId++, imp.url, imp.title)
            t.groupId = imp.gid
            if (imp.keep && keepCount < 3) { t.keepAlive = true; keepCount++ }
            tabs.add(t); created.add(t)
        }
        val target = created[tObj.optInt("active", 0).coerceIn(0, created.size - 1)]
        switchTab(target)
        if (leftover != null && leftover != target) closeTab(leftover)
        currentGroupId = target.groupId
        saveTabs()
        return created.size
    }

    /** The full-profile backup as JSON (v1.8.52; site filtering
     *  added v1.8.57 for the Bluetooth send, his item 3): hosts in
     *  [exclude] lose their cookies, their per-site settings and
     *  their cookie-vault entries; everything else is not
     *  site-scoped and is always included whole. */
    private fun buildBackupJson(exclude: Set<String>): JSONObject {
        val root = JSONObject()
            val bm = JSONArray()
            for ((t, u) in loadEntries("bookmarks")) bm.put(JSONArray().put(t).put(u))
            root.put("bookmarks", bm)
            val sc = JSONArray()
            for (s in Scripts.load(prefs)) {
                sc.put(JSONObject().put("name", s.name).put("pattern", s.pattern)
                    .put("enabled", s.enabled).put("code", s.code).put("trigger", s.trigger)
                    .put("source", s.source))
            }
            root.put("scripts", sc)
            val qk = JSONArray()
            for (i in quickDefaults.indices) qk.put(JSONArray().put(quickLabel(i)).put(quickUrl(i)))
            root.put("quick", qk)
            root.put("search_engine", prefs.getString("search_engine", "duckduckgo") ?: "duckduckgo")
            prefs.getString("start_page", null)?.let { root.put("start_page", it) }
            // Complete backup (v1.7.4): saved site cookies, bridge grants,
            // plugin rules and per-site script storage — a reinstall used
            // to lose all of these (and with the cookies, every login).
            val ck = JSONObject()
            for ((k, v) in prefs.all) if (k.startsWith("cookies_") && v is String && k.removePrefix("cookies_") !in exclude) ck.put(k.removePrefix("cookies_"), v)
            if (ck.length() > 0) root.put("cookies", ck)
            val grants = JSONArray()
            for (k in prefs.all.keys) if (k.startsWith("kxgrant_")) grants.put(k)
            if (grants.length() > 0) root.put("bridge_grants", grants)
            prefs.getString("kxfilter", null)?.let { root.put("filter_rules", it) }
            prefs.getString("kxcache", null)?.let { root.put("cache_rules", it) }
            prefs.getString("kxexec_allow", null)?.let { root.put("exec_allow", it) }
            val store = JSONObject()
            for ((k, v) in prefs.all) if (k.startsWith("kxstore_") && v is String) store.put(k.removePrefix("kxstore_"), v)
            if (store.length() > 0) root.put("script_storage", store)
            // Full profile (v1.8.52, Achour's pick 6): settings, tab
            // groups + tabs and the cookie-vault backups join the
            // backup. History stays out (privacy + size); the
            // per-device UI scales stay out (each device keeps its
            // own, by design); binary tab states stay out (tabs
            // restore from their URLs).
            val setB = JSONObject(); val setI = JSONObject(); val setS = JSONObject()
            for (k in listOf("desktop_ua", "dark_mode", "lite_mode", "block_maps_app", "bt_listen",
                "debug_borders", "tabs_mode_c", "autohide", "autonight", "click_play", "imgq_on",
                "ask_apk_install", "block_fonts", "clear_hist_exit", "clear_data_exit", "loc_debug"))
                if (prefs.contains(k)) setB.put(k, prefs.getBoolean(k, false))
            for (k in listOf("imgq_limit", "loc_interval_sec"))
                if (prefs.contains(k)) setI.put(k, prefs.getInt(k, 0))
            for (k in listOf("loc_source", "translate_lang"))
                prefs.getString(k, null)?.let { setS.put(k, it) }
            for (k in listOf("autoclear_sites", "nosw_sites", "locked_sites")) {
                val rawList = prefs.getString(k, null) ?: continue
                val kept = rawList.split("\n").map { it.trim() }.filter { it.isNotEmpty() && it !in exclude }
                if (kept.isNotEmpty()) setS.put(k, kept.joinToString("\n"))
            }
            for ((k, v) in prefs.all) {
                if (v !is Boolean) continue
                val pfx = listOf("adblock_off_", "fonts_ok_", "ua_site_", "lite_site_")
                    .firstOrNull { k.startsWith(it) } ?: continue
                if (k.removePrefix(pfx) in exclude) continue
                setB.put(k, v)
            }
            root.put("settings", JSONObject().put("b", setB).put("i", setI).put("s", setS))
            val tGroups = JSONArray()
            for (g in tabGroups) tGroups.put(JSONArray().put(g.id).put(g.name).put(g.parentId))
            val tTabs = JSONArray()
            for (t in tabs) tTabs.put(JSONArray().put(t.url).put(t.title)
                .put(if (t.keepAlive) 1 else 0).put(t.groupId))
            root.put("tabs", JSONObject().put("groups", tGroups).put("tabs", tTabs)
                .put("active", tabs.indexOf(activeTab).coerceAtLeast(0)))
            try {
                val vaultFile = File(filesDir, "cookie_backups.json")
                if (vaultFile.exists()) {
                    val arr = JSONObject(vaultFile.readText()).optJSONArray("backups")
                    if (arr != null && arr.length() > 0) {
                        if (exclude.isEmpty()) root.put("cookie_vault", arr)
                        else {
                            val keptArr = JSONArray()
                            for (i in 0 until arr.length()) {
                                val b = arr.optJSONObject(i) ?: continue
                                val bSites = b.optJSONObject("sites") ?: continue
                                val ns = JSONObject()
                                val kit = bSites.keys()
                                while (kit.hasNext()) { val h = kit.next(); if (h !in exclude) ns.put(h, bSites.opt(h)) }
                                if (ns.length() > 0) keptArr.put(JSONObject()
                                    .put("name", b.optString("name")).put("at", b.optLong("at"))
                                    .put("global", b.optBoolean("global")).put("sites", ns))
                            }
                            if (keptArr.length() > 0) root.put("cookie_vault", keptArr)
                        }
                    }
                }
            } catch (e: Exception) { }
        return root
    }

    private fun exportBackup() {
        try {
            val f = File(DownloadManager.downloadDir(this), "konix_browser_backup.json")
            f.writeText(buildBackupJson(emptySet()).toString(2))
            Toast.makeText(this, "Backup saved: ${f.absolutePath}", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Export failed", Toast.LENGTH_SHORT).show()
        }
    }

    /** Send the profile over Bluetooth (v1.8.57, his item 3 + his
     *  condition): sites are chosen individually — a multi-choice
     *  list, everything ON by default, decides which sites'
     *  cookies and per-site settings travel. */
    private fun sendProfileViaBluetooth() {
        val hosts = knownHosts()
        if (hosts.isEmpty()) {
            BtSync.sendProfile(this, prefs, buildBackupJson(emptySet()).toString(), 0)
            return
        }
        val checked = BooleanArray(hosts.size) { true }
        AlertDialog.Builder(this)
            .setTitle("Sites to include")
            .setMultiChoiceItems(hosts.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Choose device") { _, _ ->
                val excluded = hosts.filterIndexed { i, _ -> !checked[i] }.toSet()
                val json = buildBackupJson(excluded).toString()
                if (json.toByteArray(Charsets.UTF_8).size > 3_500_000) {
                    Toast.makeText(this, "Profile too large to send — export it to a file instead", Toast.LENGTH_LONG).show()
                } else {
                    BtSync.sendProfile(this, prefs, json, hosts.size - excluded.size)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun importBackupPicker() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try { startActivityForResult(Intent.createChooser(intent, "Choose the backup file"), REQ_IMPORT) }
        catch (e: Exception) { Toast.makeText(this, "No file manager available", Toast.LENGTH_SHORT).show() }
    }

    private fun applyImport(json: String) {
        try {
            val root = JSONObject(json)
            AlertDialog.Builder(this)
                .setTitle("Import this backup?")
                .setMessage("Bookmarks and scripts will be MERGED with yours — existing items are kept and duplicates are skipped. Quick shortcuts come from the backup. Browser settings, cookie backups, saved cookies, bridge permissions, plugin rules and script storage are restored as well. If the backup contains tabs, your current tabs and groups are REPLACED by the backup's.")
                .setPositiveButton("Import") { _, _ ->
                    try {
                        var addedBm = 0
                        var addedSc = 0
                        var restoredCk = 0
                        var restoredGr = 0
                        val bmArr = root.optJSONArray("bookmarks")
                        if (bmArr != null) {
                            // MERGE (v1.7.0): keep existing, append only new URLs.
                            val list = loadEntries("bookmarks")
                            val seen = list.map { it.second }.toHashSet()
                            for (i in 0 until bmArr.length()) {
                                val p = bmArr.optJSONArray(i) ?: continue
                                val u = p.optString(1)
                                if (u.isNotEmpty() && seen.add(u)) { list.add(p.optString(0) to u); addedBm++ }
                            }
                            saveEntries("bookmarks", list)
                        }
                        val scArr = root.optJSONArray("scripts")
                        if (scArr != null) {
                            // MERGE (v1.7.0): keep existing, append only new names.
                            val list = Scripts.load(prefs)
                            val seen = list.map { it.name.lowercase() }.toHashSet()
                            for (i in 0 until scArr.length()) {
                                val o = scArr.optJSONObject(i) ?: continue
                                val s = UserScript(o.optString("name", "Script"), o.optString("pattern", "*"),
                                    o.optBoolean("enabled", true), o.optString("code", ""),
                                    Scripts.validTrigger(o.optString("trigger")), o.optString("source", ""))
                                if (seen.add(s.name.lowercase())) { list.add(s); addedSc++ }
                            }
                            Scripts.save(prefs, list)
                        }
                        val qkArr = root.optJSONArray("quick")
                        if (qkArr != null) {
                            val e = prefs.edit()
                            for (i in 0 until minOf(qkArr.length(), quickDefaults.size)) {
                                val p = qkArr.optJSONArray(i) ?: continue
                                e.putString("q_label_$i", p.optString(0))
                                e.putString("q_url_$i", p.optString(1))
                            }
                            e.apply()
                        }
                        root.optString("search_engine").takeIf { it.isNotEmpty() }
                            ?.let { prefs.edit().putString("search_engine", it).apply() }
                        root.optString("start_page").takeIf { it.isNotEmpty() }
                            ?.let { prefs.edit().putString("start_page", it).apply() }
                        // v1.7.4: restore cookies / grants / rules / storage.
                        root.optJSONObject("cookies")?.let { ckObj ->
                            val e = prefs.edit()
                            val keys = ckObj.keys()
                            while (keys.hasNext()) {
                                val h = keys.next()
                                e.putString("cookies_" + h, ckObj.optString(h)); restoredCk++
                            }
                            e.apply()
                        }
                        root.optJSONArray("bridge_grants")?.let { grArr ->
                            val e = prefs.edit()
                            for (i in 0 until grArr.length()) {
                                val k = grArr.optString(i)
                                if (k.startsWith("kxgrant_")) { e.putBoolean(k, true); restoredGr++ }
                            }
                            e.apply()
                        }
                        root.optString("filter_rules").takeIf { it.isNotEmpty() }
                            ?.let { prefs.edit().putString("kxfilter", it).apply() }
                        root.optString("cache_rules").takeIf { it.isNotEmpty() }
                            ?.let { prefs.edit().putString("kxcache", it).apply() }
                        root.optString("exec_allow").takeIf { it.isNotEmpty() }
                            ?.let { prefs.edit().putString("kxexec_allow", it).apply() }
                        root.optJSONObject("script_storage")?.let { stObj ->
                            val e = prefs.edit()
                            val keys = stObj.keys()
                            while (keys.hasNext()) {
                                val h = keys.next()
                                e.putString("kxstore_" + h, stObj.optString(h))
                            }
                            e.apply()
                        }
                        // Full profile (v1.8.52): settings, cookie
                        // vault (merged by name), tab structure
                        // (replaced, via the normal tab machinery).
                        var restoredSet = 0
                        root.optJSONObject("settings")?.let { st ->
                            val e = prefs.edit()
                            val bb = st.optJSONObject("b"); val ii = st.optJSONObject("i"); val ss = st.optJSONObject("s")
                            if (bb != null) { val ks = bb.keys(); while (ks.hasNext()) { val k = ks.next(); e.putBoolean(k, bb.optBoolean(k)); restoredSet++ } }
                            if (ii != null) { val ks = ii.keys(); while (ks.hasNext()) { val k = ks.next(); e.putInt(k, ii.optInt(k)); restoredSet++ } }
                            if (ss != null) { val ks = ss.keys(); while (ks.hasNext()) { val k = ks.next(); e.putString(k, ss.optString(k)); restoredSet++ } }
                            e.apply()
                        }
                        var restoredVault = 0
                        root.optJSONArray("cookie_vault")?.let { vArr ->
                            for (i in 0 until vArr.length()) {
                                val o = vArr.optJSONObject(i) ?: continue
                                val sitesObj = o.optJSONObject("sites") ?: continue
                                val sites = LinkedHashMap<String, String>()
                                val ks = sitesObj.keys()
                                while (ks.hasNext()) { val k = ks.next(); sites[k] = sitesObj.optString(k, "") }
                                CookieVault.add(this@MainActivity, CookieVault.Backup(
                                    o.optString("name", "?"), o.optLong("at", 0),
                                    o.optBoolean("global", false), sites))
                                restoredVault++
                            }
                        }
                        var restoredTabs = 0
                        root.optJSONObject("tabs")?.let { tObj ->
                            restoredTabs = restoreTabsFromBackup(tObj)
                        }
                        val prof = ArrayList<String>()
                        if (restoredSet > 0) prof.add("$restoredSet settings")
                        if (restoredVault > 0) prof.add("$restoredVault cookie backups")
                        if (restoredTabs > 0) prof.add("$restoredTabs tabs")
                        val profTxt = if (prof.isEmpty()) "" else " \u00b7 profile: " + prof.joinToString(", ")
                        val extra = if (restoredCk > 0 || restoredGr > 0)
                            " · cookies for $restoredCk sites, $restoredGr bridge grants" else ""
                        Toast.makeText(this, "Backup merged: +$addedSc scripts, +$addedBm bookmarks$extra$profTxt", Toast.LENGTH_LONG).show()
                    } catch (e2: Exception) {
                        Toast.makeText(this, "Import failed — invalid backup file", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        } catch (e: Exception) {
            Toast.makeText(this, "Import failed — invalid backup file", Toast.LENGTH_SHORT).show()
        }
    }

    /** Ad-block list (v1.8.52, Achour's pick 5): the built-in list
     *  is always on; a downloaded hosts-format list (someonewhocares,
     *  ~14k curated ad/tracker domains — small enough for this unit)
     *  is stored locally, merged in AdBlock.isBlocked, refreshed
     *  silently once a week and on demand here. A failed update
     *  keeps the current list. */
    private fun showAdBlockList() {
        val at = prefs.getLong("adblock_list_at", 0L)
        val whenTxt = if (at == 0L) "never updated"
            else "updated " + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                .format(java.util.Date(at))
        AlertDialog.Builder(this).setTitle("Ad-block list")
            .setMessage("Built-in list: always on.\nDownloaded list: ${AdBlock.extraCount()} domains, $whenTxt.\nIt refreshes itself weekly — or update it now.")
            .setPositiveButton("Update now") { _, _ ->
                Toast.makeText(this, "Updating ad-block list...", Toast.LENGTH_SHORT).show()
                AdBlock.update(this) { n ->
                    if (n > 0) {
                        prefs.edit().putLong("adblock_list_at", System.currentTimeMillis()).apply()
                        Toast.makeText(this, "Ad-block list updated: $n domains", Toast.LENGTH_LONG).show()
                    } else Toast.makeText(this, "Update failed \u2014 keeping the current list", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Close", null).show()
    }

    private fun maybeUpdateAdBlock() {
        AdBlock.ensureLoaded(this)
        val last = prefs.getLong("adblock_list_at", 0L)
        if (System.currentTimeMillis() - last > 7L * 24 * 3600 * 1000) {
            AdBlock.update(this) { n ->
                if (n > 0) prefs.edit().putLong("adblock_list_at", System.currentTimeMillis()).apply()
            }
        }
    }

    // ---------- tools & settings submenu (v1.6.0) ----------
    /** Image queue size picker (v1.8.12): the queue limit is
     *  parametric — 2 / 4 / 6 / 8 images at a time. */
    private fun showImgqSize() {
        val opts = intArrayOf(2, 4, 6, 8)
        val cur = prefs.getInt("imgq_limit", 4)
        val checked = opts.indexOf(cur).takeIf { it >= 0 } ?: 1
        AlertDialog.Builder(this)
            .setTitle("Image queue size (images at a time)")
            .setSingleChoiceItems(opts.map { it.toString() }.toTypedArray(), checked) { d, which ->
                val n = opts[which]
                prefs.edit().putInt("imgq_limit", n).apply()
                ImageQueue.setLimit(n)
                Toast.makeText(this, "Image queue size: $n", Toast.LENGTH_SHORT).show()
                d.dismiss()
                showTools()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toolsGroups(): List<List<Pair<String, () -> Unit>>> {
        return listOf(
            listOf(
                "Save page as PDF" to { PdfModule.print(this, web) },
                "Screenshot" to { ScreenshotModule.capture(this, web) }
            ),
            listOf(
                "Interface size..." to { showUiSize() },
                "Handle radius..." to { showHandleRadius() },
                "Prevent Maps app opening: ${onOffDefault("block_maps_app")}" to {
                    val on = !prefs.getBoolean("block_maps_app", true)
                    prefs.edit().putBoolean("block_maps_app", on).apply()
                    showTools()
                },
                "Share my location: ${onOff("loc_share")}" to {
                    if (prefs.getBoolean("loc_share", false)) BtSync.stopLocShare(prefs)
                    else BtSync.startLocShare(this, prefs)
                    showTools()
                },
                "Location stream interval: ${prefs.getInt("loc_interval_sec", 2)}s" to {
                    val opts = listOf(1, 2, 5, 10, 30)
                    val cur = prefs.getInt("loc_interval_sec", 2)
                    val next = opts[(opts.indexOf(cur) + 1).coerceAtLeast(0) % opts.size]
                    prefs.edit().putInt("loc_interval_sec", next).apply()
                    showTools()
                },
                "Location debug toast: ${onOffDefault("loc_debug")}" to {
                    val on = !prefs.getBoolean("loc_debug", true)
                    prefs.edit().putBoolean("loc_debug", on).apply()
                    showTools()
                },
                "Location source: ${LocHub.sourceLabel(prefs)}" to {
                    val ids = LocHub.ids()
                    val idx = ids.indexOf(LocHub.source(prefs))
                    val next = ids[if (idx < 0) 0 else (idx + 1) % ids.size]
                    prefs.edit().putString("loc_source", next).apply()
                    LocHub.activeSource = next
                    LocHub.syncProviderState(this@MainActivity)
                    applyLocBridge()
                    if (::web.isInitialized) try { web.reload() } catch (e: Exception) { }
                    showTools()
                },
                "Bluetooth receiving: ${onOffDefault("bt_listen")}" to {
                    val on = !prefs.getBoolean("bt_listen", true)
                    prefs.edit().putBoolean("bt_listen", on).apply()
                    BtListenService.sync(this)
                    showTools()
                },
                "Debug borders: ${onOff("debug_borders")}" to {
                    val on = !prefs.getBoolean("debug_borders", false)
                    prefs.edit().putBoolean("debug_borders", on).apply()
                    applyDebugBorders()
                    showTools()
                },
                "Tabs mode: ${if (prefs.getBoolean("tabs_mode_c", false)) "C (live)" else "B (light)"}" to {
                    val on = !prefs.getBoolean("tabs_mode_c", false)
                    prefs.edit().putBoolean("tabs_mode_c", on).apply()
                    applyTabsMode()
                    Toast.makeText(this, "Tabs mode: ${if (on) "C — tabs stay live" else "B — tabs suspended (light)"}", Toast.LENGTH_SHORT).show()
                    showTools()
                },
                "Cookie backups..." to { showCookieBackups() },
                "Send APK to a device..." to { showApkDevicePicker() },
                "Private mode: ${onOff("private_mode")}" to { togglePrivate(); showTools() },
                "Auto-hide bars: ${if (prefs.getBoolean("autohide", true)) "ON" else "OFF"}" to {
                    val on = !prefs.getBoolean("autohide", true)
                    prefs.edit().putBoolean("autohide", on).apply()
                    arrangeLayout()
                    if (on && !barsHidden) scheduleHide()
                    if (on) scheduleHide() else { uiHandler.removeCallbacks(hideRunnable); showBars() }
                    showTools()
                },
                "Auto night mode: ${onOff("autonight")}" to {
                    val on = !prefs.getBoolean("autonight", false)
                    prefs.edit().putBoolean("autonight", on).apply()
                    applyDarkMode()
                    showTools()
                },
                "Night brightness..." to { showBrightness() },
                "Click-to-play media: ${onOff("click_play")}" to {
                    val on = !prefs.getBoolean("click_play", false)
                    prefs.edit().putBoolean("click_play", on).apply()
                    web.settings.mediaPlaybackRequiresUserGesture = on
                    showTools()
                },
                "Background audio: ${onOff("bg_audio")}" to {
                    val on = !prefs.getBoolean("bg_audio", false)
                    prefs.edit().putBoolean("bg_audio", on).apply()
                    // v1.8.56: the keeper starts NOW, while the app
                    // is foreground — starting it at backgrounding
                    // time crashed this unit (see BgAudioService).
                    if (on) {
                        try { BgAudioService.start(this, if (::web.isInitialized) web.url else null) } catch (e: Exception) { }
                        try { BgAudioService.releaseLocks(this) } catch (e: Exception) { }
                    } else {
                        try { BgAudioService.stop(this) } catch (e: Exception) { }
                    }
                    Toast.makeText(this, "Background audio " + if (on) "ON" else "OFF", Toast.LENGTH_SHORT).show()
                    showTools()
                },
                "Open YouTube links in KoniX..." to { openYouTubeDefaultSettings() },
                "Set KoniX as default browser..." to { openDefaultBrowserSettings() },
                "Block screenshots & recording: ${if (prefs.getBoolean("secure_screen", true)) "ON" else "OFF"}" to {
                    val on = !prefs.getBoolean("secure_screen", true)
                    prefs.edit().putBoolean("secure_screen", on).apply()
                    applySecureFlag()
                    Toast.makeText(this, "Screen capture " + if (on) "blocked" else "allowed", Toast.LENGTH_SHORT).show()
                    showTools()
                },
                "App lock: ${onOff("app_lock")}" to {
                    val on = !prefs.getBoolean("app_lock", false)
                    if (on && !hasUnlockMethod()) {
                        // No-lockout rule (v1.8.57): refuse to arm.
                        Toast.makeText(this, "No unlock method on this device — set a device PIN/pattern or enroll a fingerprint first", Toast.LENGTH_LONG).show()
                    } else {
                        prefs.edit().putBoolean("app_lock", on).apply()
                        if (!on) unlockApp()
                        Toast.makeText(this, "App lock " + if (on) "ON" else "OFF", Toast.LENGTH_SHORT).show()
                    }
                    showTools()
                },
                "Image queue (max ${prefs.getInt("imgq_limit", 4)} at a time): ${onOffDefault("imgq_on")} — ${ImageQueue.status()}" to {
                    val on = !prefs.getBoolean("imgq_on", true)
                    prefs.edit().putBoolean("imgq_on", on).apply()
                    Toast.makeText(this, "Image queue " + if (on) "ON" else "OFF", Toast.LENGTH_SHORT).show()
                    showTools()
                },
                "Image queue size..." to { showImgqSize() },
                "Ask to install APK downloads: ${onOffDefault("ask_apk_install")}" to {
                    val on = !prefs.getBoolean("ask_apk_install", true)
                    prefs.edit().putBoolean("ask_apk_install", on).apply()
                    Toast.makeText(this, "APK install prompt " + if (on) "ON" else "OFF", Toast.LENGTH_SHORT).show()
                    showTools()
                },
                "Block web fonts: ${onOffDefault("block_fonts")}" to {
                    val on = !prefs.getBoolean("block_fonts", true)
                    prefs.edit().putBoolean("block_fonts", on).apply()
                    Toast.makeText(this, "Web fonts " + if (on) "blocked" else "allowed", Toast.LENGTH_SHORT).show()
                    showTools()
                }
            ),
            listOf(
                "Search engine..." to { showSearchEngines() },
                "Start page..." to { showStartPage() },
                "Desktop for this site: ${web.url?.let { u -> try { android.net.Uri.parse(u).host } catch (e: Exception) { null } }?.let { if (effectiveDesktop(it)) "ON" else "OFF" } ?: "\u2014"}" to { toggleSiteDesktop() },
                "Clear cache & cookies on exit: ${onOff("clear_data_exit")}" to {
                    val on = !prefs.getBoolean("clear_data_exit", false)
                    prefs.edit().putBoolean("clear_data_exit", on).apply()
                    showTools()
                }
            ),
            listOf(
                "Auto-clear sites..." to { showSiteListManager("Auto-clear sites (data wiped at exit)", "autoclear_sites") },
                "No service worker sites..." to { showSiteListManager("Sites that may not use a service worker", "nosw_sites") },
                "Sync cookies via Bluetooth..." to { BtSync.showSync(this@MainActivity, prefs) },
                "Ad-block list..." to { showAdBlockList() },
                "Export backup" to { exportBackup() },
                "Import backup" to { importBackupPicker() },
                "Send profile via Bluetooth..." to { sendProfileViaBluetooth() }
            )
        )
    }

    private fun showTools() {
        showGroupedMenu("Tools & settings", toolsGroups())
    }

    // ---------- interface size simulator (v1.8.19) ----------
    /** Achour asked for an in-app simulator instead of a fixed scale:
     *  two sliders (element size, padding) with a live miniature preview
     *  of the bar. Apply saves ui_scale / ui_pad_scale and
     *  recreates the activity so every screen picks the values up. Each
     *  device keeps its own values. */
    private fun showUiSize() {
        val density = resources.displayMetrics.density
        var sizePct = (prefs.getFloat("ui_scale", 0.5f) * 100).toInt()
        var padPct = (prefs.getFloat("ui_pad_scale", 0.5f) * 100).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0B0D"))
            setPadding(kxPad(20), kxPad(16), kxPad(20), kxPad(8))
        }
        val sizeLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f }
        val sizeBar = SeekBar(this).apply { max = 70 }
        val padLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f }
        val padBar = SeekBar(this).apply { max = 100 }
        val preview = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1E1E22"))
        }
        val pBarRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val pBack = ImageButton(this).apply { setBackgroundColor(Color.TRANSPARENT); scaleType = ImageView.ScaleType.CENTER }
        val pPill = TextView(this).apply {
            setTextColor(Color.parseColor("#8E8E93")); text = "youtube"; gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { setColor(Color.parseColor("#26262B")); cornerRadius = 100f }
        }
        val pGo = ImageButton(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#0A84FF")) }
            scaleType = ImageView.ScaleType.CENTER
        }
        pBarRow.addView(pBack); pBarRow.addView(pPill); pBarRow.addView(pGo)
        val pQuick = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pKinds = listOf(Icons.Kind.HOME, Icons.Kind.MAPS, Icons.Kind.MUSIC, Icons.Kind.VIDEO, Icons.Kind.RADIO)
        val pQuickBtns = pKinds.map {
            ImageButton(this).apply { setBackgroundColor(Color.TRANSPARENT); scaleType = ImageView.ScaleType.CENTER }
        }
        for (b in pQuickBtns) pQuick.addView(b)
        preview.addView(pBarRow); preview.addView(pQuick)

        fun render() {
            val sf = sizePct / 100f; val pf = padPct / 100f
            fun sz(v: Int) = (v * density * sf).toInt()
            fun pd(v: Int) = (v * density * pf).toInt()
            sizeLabel.text = "Size: $sizePct%"
            padLabel.text = "Padding: $padPct%"
            preview.setPadding(pd(8), pd(8), pd(8), pd(8))
            pBack.layoutParams = LinearLayout.LayoutParams(sz(64), sz(64))
            pBack.setImageDrawable(Icons.get(this@MainActivity, Icons.Kind.BACK, (22 * sf).toInt().coerceAtLeast(8), raw = true))
            pPill.layoutParams = LinearLayout.LayoutParams(0, sz(64), 1f).apply { marginStart = pd(6); marginEnd = pd(6) }
            pPill.setPadding(pd(28), 0, pd(28), 0)
            pGo.layoutParams = LinearLayout.LayoutParams(sz(64), sz(64))
            pGo.setImageDrawable(Icons.get(this@MainActivity, Icons.Kind.ARROW, (22 * sf).toInt().coerceAtLeast(8), raw = true))
            pQuickBtns.forEachIndexed { i, b ->
                b.layoutParams = LinearLayout.LayoutParams(0, sz(64), 1f).apply { marginEnd = pd(6) }
                b.setPadding(pd(6), pd(16), pd(6), pd(16))
                b.setImageDrawable(Icons.get(this@MainActivity, pKinds[i], (35 * sf).toInt().coerceAtLeast(8), raw = true))
            }
        }
        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (sb === sizeBar) sizePct = progress + 50 else padPct = progress + 50
                render()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { }
            override fun onStopTrackingTouch(sb: SeekBar?) { }
        }
        sizeBar.setOnSeekBarChangeListener(listener)
        padBar.setOnSeekBarChangeListener(listener)
        col.addView(sizeLabel); col.addView(sizeBar)
        col.addView(padLabel); col.addView(padBar)
        col.addView(preview, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kxPad(12) })
        sizeBar.progress = sizePct - 50
        padBar.progress = padPct - 50
        render()
        AlertDialog.Builder(this)
            .setTitle("Interface size")
            .setView(col)
            .setPositiveButton("Apply") { _, _ ->
                prefs.edit()
                    .putFloat("ui_scale", sizePct / 100f)
                    .putFloat("ui_pad_scale", padPct / 100f)
                    .apply()
                recreate()
            }
            .setNeutralButton("Reset") { _, _ ->
                prefs.edit().putFloat("ui_scale", 0.5f).putFloat("ui_pad_scale", 0.5f).apply()
                recreate()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- permissions (v1.8.4) ----------
    private fun hasStoragePerm(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            listOf(android.Manifest.permission.READ_MEDIA_IMAGES,
                android.Manifest.permission.READ_MEDIA_VIDEO,
                android.Manifest.permission.READ_MEDIA_AUDIO)
                .any { checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
        } else {
            checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    private fun askBattery() {
        try {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "Battery optimization is already ignored for this app", Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:$packageName")))
            }
        } catch (e: Exception) {
            try { startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            catch (e2: Exception) { Toast.makeText(this, "Could not open battery settings", Toast.LENGTH_SHORT).show() }
        }
    }

    private fun askStoragePerms() {
        val perms = when {
            Build.VERSION.SDK_INT >= 33 -> arrayOf(
                android.Manifest.permission.READ_MEDIA_IMAGES,
                android.Manifest.permission.READ_MEDIA_VIDEO,
                android.Manifest.permission.READ_MEDIA_AUDIO)
            Build.VERSION.SDK_INT >= 29 -> arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            else -> arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        try { requestPermissions(perms, REQ_STORAGE) } catch (e: Exception) { }
    }

    private fun showPermissions() {
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        val batt = pm.isIgnoringBatteryOptimizations(packageName)
        val overlay = android.provider.Settings.canDrawOverlays(this)
        val writeSet = android.provider.Settings.System.canWrite(this)
        val storage = hasStoragePerm()
        val allFiles = Build.VERSION.SDK_INT < 30 || android.os.Environment.isExternalStorageManager()
        fun st(b: Boolean) = if (b) "allowed" else "NOT allowed \u2014 tap to fix"
        showGroupedMenu("Permissions", listOf(listOf(
            "Ignore battery optimization (run in background) \u2014 ${st(batt)}" to { askBattery() },
            "App settings (set Battery to Unrestricted there)" to {
                try { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:$packageName"))) } catch (e: Exception) { }
            },
            "Display over other apps \u2014 ${st(overlay)}" to {
                try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName"))) } catch (e: Exception) { }
            },
            "Modify system settings \u2014 ${st(writeSet)}" to {
                try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    android.net.Uri.parse("package:$packageName"))) } catch (e: Exception) { }
            },
            "Storage (photos, media, files) \u2014 ${st(storage)}" to { askStoragePerms() },
            "All files access \u2014 ${st(allFiles)}" to {
                if (Build.VERSION.SDK_INT >= 30) try {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:$packageName")))
                } catch (e: Exception) { }
            }
        )))
    }

    // ---------- helpers ----------
    private fun trimCache() {
        try {
            fun sizeOf(f: File): Long = when {
                !f.exists() -> 0
                f.isFile -> f.length()
                else -> f.listFiles()?.sumOf { sizeOf(it) } ?: 0
            }
            val cap = 60L * 1024 * 1024
            for (dir in listOf(cacheDir, codeCacheDir)) {
                if (sizeOf(dir) > cap) dir.listFiles()?.forEach { it.deleteRecursively() }
            }
        } catch (e: Exception) { /* best-effort */ }
    }

    private fun loadFromQuery(q0: String) {
        val q = q0.trim(); if (q.isEmpty()) return
        val url = when {
            q.startsWith("http://") || q.startsWith("https://") -> q
            q.contains(".") && !q.contains(" ") -> "https://$q"
            else -> searchUrl(q)
        }
        applyUAFor(url)
        web.loadUrl(url)
    }

    // ---------- address pill: site name only; tap opens the full-URL popup ----------
    private fun updateUrlDisplay(url: String?) {
        val name = siteName(url)
        if (name == null) {
            urlBar.text = "Search or address..."
            urlBar.setTextColor(Color.parseColor("#8E8E93"))
        } else {
            urlBar.text = name
            urlBar.setTextColor(Color.WHITE)
        }
    }

    /** youtube.com -> "youtube", en.wikipedia.org -> "wikipedia", bbc.co.uk -> "bbc". */
    private fun siteName(url: String?): String? {
        if (url.isNullOrBlank()) return null
        var host = try { android.net.Uri.parse(url).host } catch (e: Exception) { null } ?: return null
        host = host.lowercase()
        for (p in listOf("www.", "m.", "mobile.")) if (host.startsWith(p)) { host = host.removePrefix(p); break }
        val parts = host.split('.').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val compound = setOf("co.uk", "com.au", "co.jp", "com.br", "co.za", "co.in", "com.cn", "com.tw", "co.kr", "com.dz", "com.eg", "com.ma")
        return when {
            parts.size >= 3 && compound.contains(parts.takeLast(2).joinToString(".")) -> parts[parts.size - 3]
            parts.size >= 2 -> parts[parts.size - 2]
            else -> parts[0]
        }
    }

    /** "www.{site}.{tld}" — the grid label (v1.8.36, Achour's
     *  format): the registrable domain with a www. prefix, using the
     *  same compound-suffix list as siteName. */
    private fun domainLabel(host: String): String {
        val parts = host.lowercase().split('.').filter { it.isNotEmpty() }
        if (parts.size < 2) return host
        val compound = setOf("co.uk", "com.au", "co.jp", "com.br", "co.za", "co.in", "com.cn", "com.tw", "co.kr", "com.dz", "com.eg", "com.ma")
        return if (parts.size >= 3 && compound.contains(parts.takeLast(2).joinToString(".")))
            "www." + parts.subList(parts.size - 3, parts.size).joinToString(".")
        else "www." + parts.takeLast(2).joinToString(".")
    }

    /** Full-URL editor overlay, modelled 1:1 on Achour's reference photo:
     *  pure-black screen, one floating dark pill — a "+" (clear, for a new
     *  address) at the left inside it, the editable full URL, a microphone
     *  (voice input) and the blue circular Go button at the right inside it —
     *  with round icon actions (Copy/Paste/Clear/Close) and the
     *  most-visited sites grid underneath. Built as an in-activity
     *  overlay view, not a PopupWindow, so vendor window themes can't restyle
     *  it and the keyboard behaves like the main screen's. */
    private fun showUrlOverlay() {
        if (popupField != null) return
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.94).toInt(),
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { setColor(Color.parseColor("#26262B")); cornerRadius = 100f }
            setPadding(kxPad(14), kxPad(10), kxPad(10), kxPad(10))
        }
        fun bareIcon(kind: Icons.Kind, action: () -> Unit) = ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(kxDp(64), kxDp(64))
            setBackgroundColor(Color.TRANSPARENT)
            setImageDrawable(Icons.get(this@MainActivity, kind, 44))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener { action() }
        }
        // Autocomplete (v1.8.5): suggestions are the bare domains from
        // history — host only (xxx.yyy.ddd), never paths or parameters.
        val historyHosts = loadEntries("history").mapNotNull { (_, u) ->
            try { android.net.Uri.parse(u).host } catch (e: Exception) { null }
        }.map { it.lowercase() }.distinct().take(60)
        val hostAdapter = object : ArrayAdapter<String>(this, 0, historyHosts) {
            override fun getView(pos: Int, convertView: View?, parent: android.view.ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                    textSize = 17f
                    setTextColor(Color.WHITE)
                    setPadding(kxPad(24), kxPad(16), kxPad(24), kxPad(16))
                    setBackgroundColor(Color.parseColor("#26262B"))
                }
                tv.text = getItem(pos)
                return tv
            }
            override fun getFilter(): android.widget.Filter = object : android.widget.Filter() {
                override fun performFiltering(c: CharSequence?): FilterResults {
                    val q = c?.toString()?.lowercase()?.trim().orEmpty()
                    val list = if (q.isEmpty()) historyHosts
                        else historyHosts.filter { it.contains(q) }
                    return FilterResults().apply { values = list; count = list.size }
                }
                @Suppress("UNCHECKED_CAST")
                override fun publishResults(c: CharSequence?, r: FilterResults?) {
                    clear()
                    val list = r?.values as? List<String>
                    if (!list.isNullOrEmpty()) addAll(list)
                    notifyDataSetChanged()
                }
                override fun convertResultToString(r: Any?): CharSequence = r?.toString() ?: ""
            }
        }
        val field = AutoCompleteTextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, kxDp(72), 1f)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(kxPad(10), 0, kxPad(10), 0)
            textSize = 19f; isSingleLine = true
            setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#8E8E93"))
            hint = "Search or address..."
            setText(web.url ?: "")
            setSelection(text.length)
            imeOptions = EditorInfo.IME_ACTION_GO
            threshold = 1
            setAdapter(hostAdapter)
            setDropDownBackgroundDrawable(GradientDrawable().apply {
                setColor(Color.parseColor("#26262B")); cornerRadius = 16f
            })
            setOnItemClickListener { _, _, _, _ -> setSelection(text.length) }
        }
        popupField = field
        fun dismiss() { rootLayout.removeView(overlay); popupField = null }
        field.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_GO) { loadFromQuery(field.text.toString()); dismiss(); true } else false
        }
        pill.addView(bareIcon(Icons.Kind.PLUS) { field.setText(""); field.requestFocus() })
        pill.addView(field)
        pill.addView(bareIcon(Icons.Kind.MIC) { voiceSearch() })
        pill.addView(ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(kxDp(64), kxDp(64))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#0A84FF")) }
            setImageDrawable(Icons.get(this@MainActivity, Icons.Kind.ARROW, 44))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener { loadFromQuery(field.text.toString()); dismiss() }
        })
        col.addView(pill)
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = kxPad(26) }
        }
        // v1.8.32 (Achour): the four actions are round icon-only
        // buttons now; the words survive as content descriptions.
        fun roundBtn(kind: Icons.Kind, desc: String, action: () -> Unit) = ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(kxDp(72), kxDp(72)).apply {
                marginStart = kxPad(12); marginEnd = kxPad(12)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(Color.parseColor("#26262B"))
            }
            setImageDrawable(Icons.get(this@MainActivity, kind, 30))
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = desc
            setOnClickListener { action() }
        }
        actions.addView(roundBtn(Icons.Kind.COPY, "Copy") {
            val u = field.text.toString()
            if (u.isNotEmpty()) {
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("url", u))
                Toast.makeText(this, "URL copied", Toast.LENGTH_SHORT).show()
            }
        })
        actions.addView(roundBtn(Icons.Kind.PASTE, "Paste") {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val clip = try { cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() } catch (e: Exception) { null }
            if (!clip.isNullOrBlank()) { field.setText(clip); field.setSelection(field.text.length) }
            else Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
        })
        actions.addView(roundBtn(Icons.Kind.ERASE, "Clear") { field.setText(""); field.requestFocus() })
        actions.addView(roundBtn(Icons.Kind.CLOSE, "Close") { dismiss() })
        col.addView(actions)
        // Most-visited grid (v1.8.32, Achour): launcher-style, most
        // visited first — coloured initial-letter icon + site title.
        val topSites = mostVisited()
        if (topSites.isNotEmpty()) {
            val palette = intArrayOf(
                0xFF1E88E5.toInt(), 0xFF43A047.toInt(), 0xFFFB8C00.toInt(), 0xFF8E24AA.toInt(),
                0xFFE53935.toInt(), 0xFF00897B.toInt(), 0xFF5E35B1.toInt(), 0xFF6D4C41.toInt(),
                0xFF3949AB.toInt(), 0xFF7CB342.toInt(), 0xFFD81B60.toInt(), 0xFF00ACC1.toInt())
            val grid = android.widget.GridLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = kxPad(30) }
            }
            val colW = (resources.displayMetrics.widthPixels * 0.94).toInt()
            val cellW = kxDp(192)
            grid.columnCount = (colW / cellW).coerceIn(3, 8)
            val discPx = kxDp(144) // v1.8.35: icons doubled at Achour's word
            for (v in topSites) {
                val name = siteName(v.url) ?: v.host
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                    layoutParams = android.widget.GridLayout.LayoutParams().apply { width = cellW }
                    setPadding(kxPad(6), kxPad(10), kxPad(6), kxPad(10))
                }
                // Icon disc: the site's real favicon when we have it
                // (v1.8.35), over the first-letter fallback.
                val disc = FrameLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(discPx, discPx)
                }
                val letterTv = TextView(this).apply {
                    layoutParams = FrameLayout.LayoutParams(-1, -1)
                    gravity = Gravity.CENTER
                    text = name.firstOrNull()?.uppercase() ?: "?"
                    textSize = 34f; setTextColor(Color.WHITE)
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(palette[kotlin.math.abs(v.host.hashCode()) % palette.size])
                    }
                }
                disc.addView(letterTv)
                fun showFav(bmp: android.graphics.Bitmap) {
                    // v1.8.36 (Achour): a real logo REPLACES the letter
                    // — the letter disc is hidden, not just covered.
                    letterTv.visibility = View.GONE
                    disc.addView(ImageView(this).apply {
                        layoutParams = FrameLayout.LayoutParams(-1, -1)
                        setImageBitmap(bmp)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    })
                }
                val have = FavIcons.cached(this, v.host)
                if (have != null) showFav(have)
                else FavIcons.fetch(this, v.host) { bmp -> if (bmp != null) showFav(bmp) }
                cell.addView(disc)
                cell.addView(TextView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(cellW - kxPad(10), -2).apply { topMargin = kxPad(6) }
                    gravity = Gravity.CENTER
                    text = domainLabel(v.host)
                    textSize = 12f; setTextColor(Color.parseColor("#E5E5EA"))
                    maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                })
                cell.setOnClickListener { web.loadUrl(v.url); dismiss() }
                grid.addView(cell)
            }
            col.addView(grid)
        }
        overlay.addView(col)
        overlay.setOnClickListener { dismiss() }
        col.setOnClickListener { /* taps on the card must not dismiss */ }
        rootLayout.addView(overlay)
        field.requestFocus()
        field.postDelayed({
            try {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(field, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            } catch (e: Exception) { /* keyboard is best-effort */ }
        }, 150)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::web.isInitialized) web.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    // ---------- left menu + left-edge swipe (v1.8.36, Achour's spec) ----------

    private var leftMenuView: View? = null

    private fun closeLeftMenu() {
        leftMenuView?.let { rootLayout?.removeView(it) }
        leftMenuView = null
        leftTabsGrid = null
        leftTabsTitle = null
        leftCloseGroupBtn = null
        leftSearchField = null
        leftTabQuery = ""
    }

    /** A panel sliding in from the left edge, carrying the main
     *  menu's groups (same items, same actions as the dialog menu).
     *  Tap the scrim or any item to close it. */
    private var leftTabsGrid: GridLayout? = null
    private var leftTabsTitle: TextView? = null
    private var leftCloseGroupBtn: View? = null
    private var leftSearchField: EditText? = null
    private var leftTabQuery: String = ""
    private var leftPanelW: Int = 0

    private fun groupOf(id: Long): KxGroup? = tabGroups.firstOrNull { it.id == id }
    private fun groupName(id: Long): String =
        if (id == 0L) "Global Group" else groupOf(id)?.name ?: "Global Group"
    private fun groupParent(id: Long): Long =
        if (id == 0L) 0L else groupOf(id)?.parentId ?: 0L
    private fun childGroups(id: Long): List<KxGroup> =
        tabGroups.filter { it.parentId == id }.sortedBy { it.id }
    private fun childTabs(id: Long): List<KxTab> =
        tabs.filter { it.groupId == id }.sortedBy { it.id }

    /** The first tab created in a group, looking into subgroups in
     *  creation order — its site icon becomes the group's icon. */
    private fun firstTabOf(groupId: Long): KxTab? {
        childTabs(groupId).firstOrNull()?.let { return it }
        for (g in childGroups(groupId)) firstTabOf(g.id)?.let { return it }
        return null
    }

    private fun promptGroupName(title: String, initial: String, onOk: (String) -> Unit) {
        val field = EditText(this).apply {
            hint = "Group name"
            setText(initial)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8E8E93"))
            setBackgroundColor(Color.parseColor("#26262B"))
            setPadding(kxPad(20), kxPad(14), kxPad(20), kxPad(14))
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0B0D"))
            setPadding(kxPad(20), kxPad(16), kxPad(20), kxPad(8))
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("OK") { _, _ ->
                val name = field.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) onOk(name)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptText(title: String, hint: String, initial: String, onOk: (String) -> Unit) {
        val field = EditText(this).apply {
            this.hint = hint
            setText(initial)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8E8E93"))
            setBackgroundColor(Color.parseColor("#26262B"))
            setPadding(kxPad(20), kxPad(14), kxPad(20), kxPad(14))
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0B0D"))
            setPadding(kxPad(20), kxPad(16), kxPad(20), kxPad(8))
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("OK") { _, _ ->
                val name = field.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) onOk(name)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Every host the browser knows — the reach of a "global"
     *  cookie backup (history + bookmarks + most-visited). */
    private fun knownHosts(): List<String> {
        val hosts = LinkedHashSet<String>()
        fun add(url: String?) {
            val h = try { android.net.Uri.parse(url ?: "").host?.lowercase() } catch (e: Exception) { null }
            if (!h.isNullOrBlank()) hosts.add(h)
        }
        for ((_, u) in loadEntries("history")) add(u)
        for ((_, u) in loadEntries("bookmarks")) add(u)
        val raw = prefs.getString("visits", "") ?: ""
        for (line in raw.split('\n')) {
            val h = line.substringBefore('/')
            if (h.isNotBlank()) hosts.add(h)
        }
        return hosts.toList()
    }

    /** Cookie backups screen (v1.8.45): back up the current site
     *  or all sites under a name, restore by tapping a backup,
     *  delete by long-press. */
    private fun showCookieBackups() {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
        val shortFmt = java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US)
        var dlg: AlertDialog? = null
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0B0D"))
            setPadding(kxPad(16), kxPad(12), kxPad(16), kxPad(12))
        }
        fun actionRow(label: String, onClick: () -> Unit) {
            col.addView(TextView(this).apply {
                text = label; textSize = 17f; setTextColor(Color.parseColor("#0A84FF"))
                setPadding(kxPad(12), kxPad(14), kxPad(12), kxPad(14))
                setOnClickListener { onClick() }
            })
        }
        val curHost = if (::web.isInitialized) try {
            android.net.Uri.parse(web.url ?: "").host?.lowercase()
        } catch (e: Exception) { null } else null
        actionRow("Back up current site" + (curHost?.let { " ($it)" } ?: "")) {
            when {
                curHost == null -> Toast.makeText(this, "No site is open", Toast.LENGTH_SHORT).show()
                else -> {
                    val cookies = CookieVault.captureSite(curHost)
                    if (cookies == null) {
                        Toast.makeText(this, "No cookies found for $curHost", Toast.LENGTH_SHORT).show()
                    } else {
                        dlg?.dismiss()
                        promptText("Name this backup", "Backup name",
                            "$curHost — " + shortFmt.format(java.util.Date())) { name ->
                            val replaced = CookieVault.add(this, CookieVault.Backup(
                                name, System.currentTimeMillis(), false, mapOf(curHost to cookies)))
                            Toast.makeText(this, "Backup '$name' saved" +
                                if (replaced) " (replaced the old one)" else "",
                                Toast.LENGTH_SHORT).show()
                            showCookieBackups()
                        }
                    }
                }
            }
        }
        actionRow("Back up all sites (global)") {
            val sites = CookieVault.captureGlobal(knownHosts())
            if (sites.isEmpty()) {
                Toast.makeText(this, "No cookies found on any known site", Toast.LENGTH_SHORT).show()
            } else {
                dlg?.dismiss()
                promptText("Name this backup", "Backup name",
                    "Global — " + shortFmt.format(java.util.Date())) { name ->
                    val replaced = CookieVault.add(this, CookieVault.Backup(
                        name, System.currentTimeMillis(), true, sites))
                    Toast.makeText(this, "Backup '$name' saved — ${sites.size} sites" +
                        if (replaced) " (replaced the old one)" else "",
                        Toast.LENGTH_LONG).show()
                    showCookieBackups()
                }
            }
        }
        val backups = CookieVault.load(this).sortedByDescending { it.at }
        if (backups.isEmpty()) {
            col.addView(TextView(this).apply {
                text = "No backups yet"
                textSize = 14f; setTextColor(Color.parseColor("#8E8E93"))
                setPadding(kxPad(12), kxPad(16), kxPad(12), kxPad(8))
            })
        }
        for (b in backups) {
            val scope = if (b.global) "Global — ${b.sites.size} sites" else (b.sites.keys.firstOrNull() ?: "")
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(kxPad(12), kxPad(12), kxPad(12), kxPad(12))
            }
            row.addView(TextView(this).apply {
                text = b.name; textSize = 17f; setTextColor(Color.WHITE)
            })
            row.addView(TextView(this).apply {
                text = "$scope · ${fmt.format(java.util.Date(b.at))}"
                textSize = 13f; setTextColor(Color.parseColor("#8E8E93"))
            })
            row.setOnClickListener {
                dlg?.dismiss()
                AlertDialog.Builder(this)
                    .setTitle("Restore '${b.name}'?")
                    .setMessage("The current cookies of " +
                        (if (b.global) "every site in this backup" else scope) +
                        " will be replaced by the backup's.")
                    .setPositiveButton("Restore") { _, _ ->
                        CookieVault.restore(b) { n ->
                            Toast.makeText(this, "Restored $n cookies from '${b.name}'", Toast.LENGTH_LONG).show()
                            if (::web.isInitialized && (b.global || b.sites.containsKey(curHost))) {
                                try { web.reload() } catch (e: Exception) { }
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            row.setOnLongClickListener {
                dlg?.dismiss()
                AlertDialog.Builder(this)
                    .setTitle("Delete '${b.name}'?")
                    .setPositiveButton("Delete") { _, _ ->
                        CookieVault.delete(this, b.name)
                        showCookieBackups()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
                true
            }
            col.addView(row)
        }
        if (backups.isNotEmpty()) {
            col.addView(TextView(this).apply {
                text = "Tap a backup to restore it · long-press to delete"
                textSize = 13f; setTextColor(Color.parseColor("#8E8E93"))
                setPadding(kxPad(12), kxPad(14), kxPad(12), kxPad(4))
            })
        }
        dlg = AlertDialog.Builder(this)
            .setTitle("Cookie backups")
            .setView(ScrollView(this).apply { addView(col) })
            .setNegativeButton("Close", null)
            .show()
    }

    /** Manual APK send (v1.8.47): the Bluetooth device list —
     *  paired devices first, then a live search for the rest.
     *  Tapping a device sends it the app's own APK (OBEX push). */
    private fun showApkDevicePicker() {
        val adapter = ApkSharer.adapter(this)
        if (adapter == null) {
            Toast.makeText(this, "Bluetooth is not available on this device", Toast.LENGTH_SHORT).show()
            return
        }
        if (!adapter.isEnabled) {
            Toast.makeText(this, "Turn Bluetooth on first", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ApkSharer.hasPerms(this)) {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                requestPermissions(arrayOf(
                    android.Manifest.permission.BLUETOOTH_SCAN,
                    android.Manifest.permission.BLUETOOTH_CONNECT), 4260)
            } else {
                requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION), 4260)
            }
            Toast.makeText(this, "Allow the Bluetooth permission, then try again", Toast.LENGTH_LONG).show()
            return
        }
        var dlg: AlertDialog? = null
        var receiver: android.content.BroadcastReceiver? = null
        val shown = HashSet<String>()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0B0D"))
            setPadding(kxPad(16), kxPad(12), kxPad(16), kxPad(12))
        }
        val status = TextView(this).apply {
            textSize = 14f; setTextColor(Color.parseColor("#8E8E93"))
            setPadding(kxPad(12), kxPad(6), kxPad(12), kxPad(6))
        }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun stopDiscovery() {
            try { adapter.cancelDiscovery() } catch (e: Exception) { }
            receiver?.let { try { unregisterReceiver(it) } catch (e: Exception) { } }
            receiver = null
        }
        fun pick(d: android.bluetooth.BluetoothDevice) {
            stopDiscovery()
            dlg?.dismiss()
            val name = (try { d.name } catch (e: Exception) { null }) ?: d.address
            val prog = AlertDialog.Builder(this)
                .setTitle("Sending APK")
                .setMessage("Sending KoniX_LightBrowser.apk to $name...")
                .setCancelable(false)
                .show()
            ApkSharer.send(this, d) { ok ->
                try { prog.dismiss() } catch (e: Exception) { }
                Toast.makeText(this,
                    if (ok) "APK sent to $name"
                    else "Could not send to $name — it may have declined, be out of range, or not support file receiving",
                    Toast.LENGTH_LONG).show()
            }
        }
        fun addRow(d: android.bluetooth.BluetoothDevice) {
            val addr = try { d.address } catch (e: Exception) { null } ?: return
            if (!shown.add(addr)) return
            val paired = try { d.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED } catch (e: Exception) { false }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(kxPad(12), kxPad(12), kxPad(12), kxPad(12))
            }
            row.addView(TextView(this).apply {
                text = (try { d.name } catch (e: Exception) { null })?.takeIf { it.isNotBlank() } ?: addr
                textSize = 17f; setTextColor(Color.WHITE)
            })
            row.addView(TextView(this).apply {
                text = addr + if (paired) " · Paired" else ""
                textSize = 13f; setTextColor(Color.parseColor("#8E8E93"))
            })
            row.setOnClickListener { pick(d) }
            rows.addView(row)
        }
        for (d in ApkSharer.paired(this)) addRow(d)
        status.text = if (shown.isEmpty()) "No paired devices — search to find devices"
            else "Tap a device to send it the APK"
        col.addView(status)
        col.addView(TextView(this).apply {
            text = "Search for other devices"; textSize = 17f; setTextColor(Color.parseColor("#0A84FF"))
            setPadding(kxPad(12), kxPad(14), kxPad(12), kxPad(14))
            setOnClickListener {
                if (receiver != null) return@setOnClickListener
                receiver = object : android.content.BroadcastReceiver() {
                    override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                        when (intent?.action) {
                            android.bluetooth.BluetoothDevice.ACTION_FOUND -> {
                                val d = if (android.os.Build.VERSION.SDK_INT >= 33)
                                    intent.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, android.bluetooth.BluetoothDevice::class.java)
                                else @Suppress("DEPRECATION") intent.getParcelableExtra<android.bluetooth.BluetoothDevice>(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                                if (d != null) addRow(d)
                            }
                            android.bluetooth.BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                                status.text = "Search finished — tap a device to send it the APK"
                            }
                        }
                    }
                }
                val filter = android.content.IntentFilter().apply {
                    addAction(android.bluetooth.BluetoothDevice.ACTION_FOUND)
                    addAction(android.bluetooth.BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                }
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 33)
                        registerReceiver(receiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
                    else registerReceiver(receiver, filter)
                    if (adapter.startDiscovery()) status.text = "Searching..."
                    else { status.text = "Search could not start"; stopDiscovery() }
                } catch (e: Exception) {
                    status.text = "Search is not available"
                    stopDiscovery()
                }
            }
        })
        col.addView(rows)
        dlg = AlertDialog.Builder(this)
            .setTitle("Send APK to...")
            .setView(ScrollView(this).apply { addView(col) })
            .setNegativeButton("Close", null)
            .show()
        dlg.setOnDismissListener { stopDiscovery() }
    }

    /** Rebuilds the left panel's grid for the current group
     *  (v1.8.42): groups first, then tabs, each in creation order. */
    private fun renderLeftTabs() {
        val grid = leftTabsGrid ?: return
        grid.removeAllViews()
        leftTabsTitle?.text = groupName(currentGroupId)
        leftCloseGroupBtn?.let {
            val atRoot = currentGroupId == 0L
            it.alpha = if (atRoot) 0.35f else 1f
            it.isEnabled = !atRoot
        }
        val palette = intArrayOf(
            0xFF0A84FF.toInt(), 0xFF30D158.toInt(), 0xFFFF9F0A.toInt(), 0xFFBF5AF2.toInt(),
            0xFFFF375F.toInt(), 0xFF64D2FF.toInt(), 0xFFFFD60A.toInt(), 0xFF32ADE6.toInt(),
            0xFFAC8E68.toInt(), 0xFF66D4CF.toInt(), 0xFFFF6482.toInt(), 0xFF98989D.toInt())
        val cellW = kxDp(160)
        val discPx = kxDp(112)
        grid.columnCount = ((leftPanelW - kxPad(16)) / cellW).coerceIn(2, 6)

        fun cellBase(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = GridLayout.LayoutParams().apply { width = cellW }
            setPadding(kxPad(6), kxPad(10), kxPad(6), kxPad(10))
        }
        fun labelOf(cell: LinearLayout, txt: String, gold: Boolean) {
            cell.addView(TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(cellW - kxPad(10), -2).apply { topMargin = kxPad(6) }
                gravity = Gravity.CENTER
                text = txt
                textSize = 12f
                setTextColor(if (gold) Color.parseColor("#C9A35F") else Color.parseColor("#C7C7CC"))
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        // Icon disc: the site's favicon over a letter disc — the
        // letter hides when the icon exists (the v1.8.36 grid rule).
        // Groups get a rounded-square disc, tabs a round one.
        fun discWithIcon(host: String?, letter: String, color: Int, square: Boolean): FrameLayout {
            val disc = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(discPx, discPx)
            }
            val letterTv = TextView(this).apply {
                layoutParams = FrameLayout.LayoutParams(-1, -1)
                gravity = Gravity.CENTER
                text = letter
                textSize = 30f; setTextColor(Color.WHITE)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply {
                    if (square) { shape = GradientDrawable.RECTANGLE; cornerRadius = kxDp(22).toFloat() }
                    else shape = GradientDrawable.OVAL
                    setColor(color)
                }
            }
            disc.addView(letterTv)
            if (!host.isNullOrBlank()) {
                fun showFav(bmp: android.graphics.Bitmap) {
                    letterTv.visibility = View.GONE
                    disc.addView(ImageView(this).apply {
                        layoutParams = FrameLayout.LayoutParams(-1, -1)
                        setImageBitmap(bmp)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    })
                }
                val have = FavIcons.cached(this, host)
                if (have != null) showFav(have)
                else FavIcons.fetch(this, host) { bmp -> if (bmp != null) showFav(bmp) }
            }
            return disc
        }

        fun tabCell(t: KxTab): LinearLayout {
            val cell = cellBase()
            val host = try { android.net.Uri.parse(t.url).host?.lowercase() } catch (e: Exception) { null }
            val name = domainLabel(host ?: "")
            val disc = discWithIcon(host, name.removePrefix("www.").firstOrNull()?.uppercase() ?: "?",
                palette[kotlin.math.abs((host ?: t.url).hashCode()) % palette.size], square = false)
            if (t == activeTab) {
                disc.addView(View(this).apply {
                    layoutParams = FrameLayout.LayoutParams(-1, -1)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.TRANSPARENT)
                        setStroke(kxDp(4).coerceAtLeast(3), Color.parseColor("#C9A35F"))
                    }
                })
            }
            if (t.keepAlive) {
                // v1.8.43 (Achour): a live tab is marked with a
                // green dot on the corner of its disc.
                val dotPx = kxDp(26)
                disc.addView(View(this).apply {
                    layoutParams = FrameLayout.LayoutParams(dotPx, dotPx, Gravity.TOP or Gravity.RIGHT)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor("#30D158"))
                        setStroke(kxDp(3).coerceAtLeast(2), Color.parseColor("#141416"))
                    }
                })
            }
            if (t.pinned) {
                // v1.8.53 (Achour): a pinned tab is marked with a
                // gold dot on the other corner of its disc.
                val pinDotPx = kxDp(26)
                disc.addView(View(this).apply {
                    layoutParams = FrameLayout.LayoutParams(pinDotPx, pinDotPx, Gravity.TOP or Gravity.LEFT)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor("#C9A35F"))
                        setStroke(kxDp(3).coerceAtLeast(2), Color.parseColor("#141416"))
                    }
                })
            }
            cell.addView(disc)
            val label = t.title.takeIf { it.isNotBlank() } ?: name
            labelOf(cell, label, gold = t == activeTab)
            cell.setOnClickListener { closeLeftMenu(); switchTab(t) }
            cell.setOnLongClickListener {
                val opts = arrayOf("Close tab",
                    if (t.keepAlive) "Keep alive: ON (tap to turn off)" else "Keep alive: OFF (tap to turn on)",
                    if (t.pinned) "Unpin tab" else "Pin tab",
                    "Move to group...")
                AlertDialog.Builder(this).setTitle(label).setItems(opts) { _, which ->
                    when (which) {
                        0 -> if (t.pinned) {
                            Toast.makeText(this, "Tab is pinned \u2014 unpin it first", Toast.LENGTH_SHORT).show()
                        } else { closeLeftMenu(); closeTab(t) }
                        1 -> { toggleKeepAlive(t); renderLeftTabs() }
                        2 -> { pinTab(t); renderLeftTabs() }
                        else -> showMoveToGroup(t)
                    }
                }.show()
                true
            }
            return cell
        }

        // Tab search (v1.8.53): with a query, the grid shows the
        // matching tabs from ALL groups as a flat list.
        val query = leftTabQuery.trim()
        if (query.isNotEmpty()) {
            leftTabsTitle?.text = "Search: $query"
            leftCloseGroupBtn?.let { it.alpha = 0.35f; it.isEnabled = false }
            val matches = tabs.filter {
                it.title.contains(query, ignoreCase = true) || it.url.contains(query, ignoreCase = true)
            }
            for (t in matches) grid.addView(tabCell(t))
            if (matches.isEmpty()) {
                val cell = cellBase()
                grid.addView(cell)
                labelOf(cell, "No tab matches \"$query\"", gold = false)
            }
            return
        }

        for (g in childGroups(currentGroupId)) {
            val cell = cellBase()
            val first = firstTabOf(g.id)
            val fhost = first?.let { try { android.net.Uri.parse(it.url).host?.lowercase() } catch (e: Exception) { null } }
            cell.addView(discWithIcon(fhost, g.name.firstOrNull()?.uppercase() ?: "?",
                palette[kotlin.math.abs(g.name.hashCode()) % palette.size], square = true))
            val count = childTabs(g.id).size + childGroups(g.id).size
            labelOf(cell, g.name + if (count > 0) " ($count)" else "", gold = false)
            cell.setOnClickListener { currentGroupId = g.id; renderLeftTabs() }
            cell.setOnLongClickListener {
                val opts = arrayOf("Rename group", "Delete group (contents move to the parent)")
                AlertDialog.Builder(this).setTitle(g.name).setItems(opts) { _, which ->
                    if (which == 0) {
                        promptGroupName("Rename group", g.name) { newName ->
                            g.name = newName; saveTabs(); renderLeftTabs()
                        }
                    } else {
                        for (t in tabs) if (t.groupId == g.id) t.groupId = g.parentId
                        for (sub in tabGroups) if (sub.parentId == g.id) sub.parentId = g.parentId
                        tabGroups.remove(g)
                        saveTabs(); renderLeftTabs()
                        Toast.makeText(this, "Group deleted — its contents moved up", Toast.LENGTH_SHORT).show()
                    }
                }.show()
                true
            }
            grid.addView(cell)
        }
        for (t in childTabs(currentGroupId).sortedWith(compareByDescending { it.pinned })) grid.addView(tabCell(t))
        if (childGroups(currentGroupId).isEmpty() && childTabs(currentGroupId).isEmpty()) {
            val cell = cellBase()
            grid.addView(cell)
            labelOf(cell, "Empty group — use Add tab or Create group above", gold = false)
        }
    }

    /** Group picker for moving a tab: every group, shown by path. */
    private fun showMoveToGroup(t: KxTab) {
        val all = ArrayList<Pair<Long, String>>()
        fun walk(gid: Long, prefix: String) {
            val label = if (gid == 0L) "Global Group" else prefix + groupName(gid)
            all.add(gid to label)
            for (sub in childGroups(gid)) walk(sub.id, label + " / ")
        }
        walk(0L, "")
        val names = all.map { it.second }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Move tab to...").setItems(names) { _, which ->
            val dest = all[which].first
            if (dest != t.groupId) {
                t.groupId = dest
                saveTabs()
                Toast.makeText(this, "Moved to ${all[which].second}", Toast.LENGTH_SHORT).show()
            }
            renderLeftTabs()
        }.show()
    }

    /** The left panel (v1.8.42): TABS ONLY — a fixed top bar (group
     *  name + Add tab / Create group / Close group) over the tabs
     *  grid. Opened by the left-edge swipe. */
    private fun openLeftMenu() {
        if (leftMenuView != null) return
        closeWheel()
        val frame = rootLayout ?: return
        currentGroupId = activeTab?.groupId ?: 0L
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(0x99000000.toInt())
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }
        val panelW = kotlin.math.min(
            (resources.displayMetrics.widthPixels * 0.78).toInt(), kxDp(620))
        leftPanelW = panelW
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#141416"))
            layoutParams = FrameLayout.LayoutParams(panelW, -1, Gravity.LEFT)
            setPadding(kxPad(8), kxPad(12), kxPad(8), kxPad(12))
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kxPad(6), kxPad(2), kxPad(6), kxPad(8))
        }
        val title = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            textSize = 18f; setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        leftTabsTitle = title
        topBar.addView(title)
        // v1.8.43 (Achour): the bar buttons are ICONS, all
        // stretched — each takes an equal share of the bar.
        fun barBtn(kind: Icons.Kind, desc: String, onClick: () -> Unit): ImageView {
            val img = Icons.get(this, kind, 30)
            return ImageView(this).apply {
                setImageDrawable(img)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = desc
                setPadding(kxPad(10), kxPad(10), kxPad(10), kxPad(10))
                background = GradientDrawable().apply {
                    cornerRadius = kxDp(10).toFloat()
                    setColor(Color.parseColor("#26262B"))
                }
                layoutParams = LinearLayout.LayoutParams(0, kxDp(54), 1f).apply { leftMargin = kxPad(8) }
                setOnClickListener { onClick() }
            }
        }
        topBar.addView(barBtn(Icons.Kind.TAB_ADD, "Add tab") {
            closeLeftMenu(); newTab()
        })
        topBar.addView(barBtn(Icons.Kind.FOLDER_ADD, "Create group") {
            promptGroupName("Create group", "") { name ->
                tabGroups.add(KxGroup(nextGroupId++, name, currentGroupId))
                saveTabs(); renderLeftTabs()
            }
        })
        val closeBtn = barBtn(Icons.Kind.LEVEL_UP, "Close group") {
            currentGroupId = groupParent(currentGroupId)
            renderLeftTabs()
        }
        leftCloseGroupBtn = closeBtn
        topBar.addView(closeBtn)
        panel.addView(topBar)
        // Tab search (v1.8.53, his pick 5): a filter row under the
        // group bar. Typing switches the grid to the matching tabs
        // from ALL groups; clearing restores the group view.
        leftTabQuery = ""
        val searchBox = EditText(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                leftMargin = kxPad(6); rightMargin = kxPad(6); bottomMargin = kxPad(8)
            }
            hint = "Search tabs..."
            setHintTextColor(Color.parseColor("#8E8E93"))
            setTextColor(Color.WHITE)
            textSize = 15f
            setSingleLine(true)
            setPadding(kxPad(14), kxPad(10), kxPad(14), kxPad(10))
            background = GradientDrawable().apply {
                cornerRadius = kxDp(12).toFloat()
                setColor(Color.parseColor("#26262B"))
            }
        }
        searchBox.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) {
                leftTabQuery = e?.toString() ?: ""
                renderLeftTabs()
            }
            override fun beforeTextChanged(cs: CharSequence?, a: Int, b: Int, c: Int) { }
            override fun onTextChanged(cs: CharSequence?, a: Int, b: Int, c: Int) { }
        })
        leftSearchField = searchBox
        panel.addView(searchBox)
        val grid = GridLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        leftTabsGrid = grid
        panel.addView(ScrollView(this).apply { addView(grid) })
        overlay.addView(panel)
        overlay.setOnClickListener { closeLeftMenu() }
        panel.setOnClickListener { /* taps on the panel must not dismiss */ }
        frame.addView(overlay)
        leftMenuView = overlay
        renderLeftTabs()
        panel.translationX = -panelW.toFloat()
        panel.animate().translationX(0f).setDuration(220)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    private var edgeX0 = 0f
    private var edgeY0 = 0f
    private var edgeT0 = 0L
    private var edgeCandidate = false
    private var edgeFired = false

    /** Achour's smart left-edge swipe (zones as percentages of the
     *  CURRENT screen width, read per gesture — portable to any
     *  screen and rotation-safe, per his word): starts in the
     *  leftmost 30% (start zone), and fires when the finger reaches
     *  the 40% line (end zone), moving left-to-right, staying
     *  predominantly horizontal (|dx| > |dy|;
     *  the allowance was doubled in v1.8.38 at Achour's word — "Delta
     *  Y is too small, augment it"),
     *  and completes in under 500 ms. Every threshold is a percentage
     *  of the CURRENT screen size, read per gesture, so rotation is
     *  handled by construction. A gesture that turns vertical
     *  disqualifies itself, so page scrolling never triggers it; and
     *  ordinary page touches never begin inside the 3% strip. When it
     *  fires, the page receives a cancel so it doesn't also act on
     *  the same touch. Disabled while the URL editor or the wheel is
     *  open (their touches are not the page's). */
    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (popupField == null && wheelView == null && leftMenuView == null) {
            val w = resources.displayMetrics.widthPixels.toFloat()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    edgeCandidate = e.x < w * 0.30f
                    edgeFired = false
                    if (edgeCandidate) { edgeX0 = e.x; edgeY0 = e.y; edgeT0 = e.eventTime }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (edgeCandidate) {
                        val dx = e.x - edgeX0
                        val dy = e.y - edgeY0
                        val elapsed = e.eventTime - edgeT0
                        // v1.8.37 fix: NO early vertical disqualify.
                        // The old code killed the candidate on ANY
                        // early MOVE with |dy| > |dx| — and a real
                        // swipe's first millimetres are routinely
                        // more vertical than horizontal, so almost
                        // every genuine swipe died at birth. The
                        // trigger-moment tests are sufficient on
                        // their own: a vertical scroll can never
                        // reach the 40% end zone with |dx| > |dy|.
                        if (!edgeFired && e.x >= w * 0.40f &&
                            kotlin.math.abs(dx) > kotlin.math.abs(dy) && elapsed < 500) {
                            edgeFired = true
                            openLeftMenu()
                            try {
                                val cancel = MotionEvent.obtain(e.downTime, e.eventTime,
                                    MotionEvent.ACTION_CANCEL, e.x, e.y, 0)
                                super.dispatchTouchEvent(cancel)
                                cancel.recycle()
                            } catch (ex: Exception) { }
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> edgeCandidate = false
            }
        }
        return super.dispatchTouchEvent(e)
    }

    override fun onKeyDown(code: Int, e: KeyEvent?): Boolean {
        if (lockView != null) {
            // Site lock: Back is the same exit as "Leave site".
            // App lock: every key is swallowed, Back included.
            if (lockForSite != null && code == KeyEvent.KEYCODE_BACK) leaveLockedSite()
            return true
        }
        if (code == KeyEvent.KEYCODE_BACK && ::web.isInitialized && web.canGoBack()) { web.goBack(); return true }
        return super.onKeyDown(code, e)
    }
    override fun onPause() {
        super.onPause()
        if (BtSync.uiHost === this) BtSync.uiHost = null
        activityResumed = false
        if (prefs.getBoolean("app_lock", false)) lockPausedAt = System.currentTimeMillis()
        if (::web.isInitialized) {
            try { checkpointTabStates() } catch (e: Exception) { }
            // Background audio (v1.8.53, his pick 3): with the Tools
            // toggle ON, the active view is NOT paused and a
            // foreground service keeps the process alive, so the
            // page's audio keeps playing in the background.
            if (prefs.getBoolean("bg_audio", false)) {
                // v1.8.56: the keeper is already running (started
                // while foreground); onPause only arms its locks.
                // Starting a foreground service HERE is what
                // crashed — this unit never promoted it in time.
                if (BgAudioService.running) {
                    try { BgAudioService.holdLocks(this@MainActivity, web.url) } catch (e: Exception) { }
                }
            } else {
                web.onPause()
                // v1.8.16 (his speed pick 4): freeze the page's timers too,
                // so a hidden page stops eating CPU (e.g. while Android
                // Auto is in front on the same unit).
                try { web.pauseTimers() } catch (e: Exception) { }
            }
            try { popupWeb?.onPause(); popupWeb?.pauseTimers() } catch (e: Exception) { }
            if (bridgeRegistered) bridge.fireEvent("pause", null)
        }
    }
    override fun onResume() {
        super.onResume()
        activityResumed = true
        // App lock (v1.8.57): cover on cold start, relock after
        // 30 s away, and prompt whenever the cover is up.
        if (prefs.getBoolean("app_lock", false)) {
            if (!lockColdChecked) { lockColdChecked = true; showLock() }
            else if (lockView == null && lockPausedAt > 0L &&
                System.currentTimeMillis() - lockPausedAt > 30_000L) showLock()
            if (lockView != null) promptUnlock()
        }
        // v1.8.21: the Bluetooth receiver lives in BtListenService
        // (auto-start, listens with the browser closed). Here we only
        // register as its dialog host, make sure it is running, and
        // pick up anything that arrived while the browser was closed.
        // v1.8.56: the keeper runs whenever the toggle is ON. The
        // app is foreground here, so (re)starting it is always
        // safe; its locks are dropped while we browse.
        if (prefs.getBoolean("bg_audio", false)) {
            try { BgAudioService.start(this, if (::web.isInitialized) web.url else null) } catch (e: Exception) { }
            try { BgAudioService.releaseLocks(this) } catch (e: Exception) { }
        } else {
            try { BgAudioService.stop(this) } catch (e: Exception) { }
        }
        BtSync.uiHost = this
        try { BtListenService.sync(this) } catch (e: Exception) { }
        try { BtSync.takePending(this, prefs) } catch (e: Exception) { }
        applyLocBridge()
        LocHub.syncProviderState(this)
        if (::web.isInitialized) {
            web.onResume()
            try { web.resumeTimers() } catch (e: Exception) { }
            try { popupWeb?.onResume(); popupWeb?.resumeTimers() } catch (e: Exception) { }
            applyDarkMode(); applyBrightness()
            if (bridgeRegistered) bridge.fireEvent("resume", bridge.statusDetail())
            // Run-now from the script manager (v1.7.2): execute once, here.
            val rn = prefs.getString("runnow_b64", null)
            if (rn != null) {
                prefs.edit().remove("runnow_b64").apply()
                try {
                    val code = String(android.util.Base64.decode(rn, android.util.Base64.NO_WRAP), Charsets.UTF_8)
                    web.evaluateJavascript(
                        "(function(arg){\n" + code +
                            "\n})({trigger: 'runnow', url: location.href, host: location.host});", null)
                    Toast.makeText(this, "Script ran on this page", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) { /* a bad script must never break the page */ }
            }
        }
    }
    override fun onDestroy() {
        try { checkpointTabStates() } catch (e: Exception) { }
        applyAutoClearSites()
        if (prefs.getBoolean("clear_hist_exit", false)) prefs.edit().remove("history").remove("visits").remove("visits_last_url").apply()
        // v1.6.0: leaving private mode, or the clear-on-exit option, wipes traces
        if (prefs.getBoolean("private_mode", false) || prefs.getBoolean("clear_data_exit", false)) wipeTraces()
        DownloadManager.eventListener = null
        // v1.8.21: the listening service owns the BT server now — it
        // keeps listening after this activity is gone.
        BtSync.onLinkReceived = null
        BtSync.onProfileReceived = null
        uiHandler.removeCallbacks(hideRunnable)
        if (::tabStack.isInitialized) {
            for (i in 0 until tabStack.childCount) {
                (tabStack.getChildAt(i) as? WebView)?.let { try { it.destroy() } catch (e: Exception) { } }
            }
        }
        super.onDestroy()
    }
}

/**
 * v1.3.1: explicit button styling. Some head-unit frameworks render the stock
 * Material button with text the same colour as its background (invisible
 * labels), and their fonts lack most emoji/symbol glyphs — so every button
 * gets hard-coded colours here, and labels use words + basic arrows only.
 */
/**
 * v1.8.18: all layout geometry is written in dp and converted here, so
 * the interface keeps the same physical size on every screen density.
 * Before, sizes were raw pixels: on a lower-density screen the same
 * pixel counts spanned more millimetres, so buttons, bars and the
 * handle (and the icons framed by them) looked bigger; on the
 * high-density Honor they looked smaller. Numbers are unchanged from
 * the px era — only the unit changed.
 */
fun Context.uiScale(pad: Boolean): Float = try {
    getSharedPreferences("lb_prefs", Context.MODE_PRIVATE)
        .getFloat(if (pad) "ui_pad_scale" else "ui_scale", 0.5f)
} catch (e: Exception) { 0.5f }

fun Context.kxDp(v: Int): Int =
    (v * resources.displayMetrics.density * uiScale(false)).toInt().coerceAtLeast(0)

fun Context.kxPad(v: Int): Int =
    (v * resources.displayMetrics.density * uiScale(true)).toInt().coerceAtLeast(0)

fun konixBtn(b: Button) {
    b.setTextColor(Color.WHITE)
    b.background = GradientDrawable().apply {
        setColor(Color.parseColor("#2C2C2E"))
        cornerRadius = 14f
    }
    // UI audit G3 (v1.8.30): guarantee the 48dp touch-target minimum
    // explicitly instead of inheriting whatever height the head
    // unit's framework theme gives a stock button.
    val d = b.resources.displayMetrics.density
    b.minHeight = (48 * d).toInt()
    b.setPadding((16 * d).toInt(), (10 * d).toInt(), (16 * d).toInt(), (10 * d).toInt())
}

/** Visibility spoof for background YouTube (v1.8.54): freezes the
 *  page's visibility at "visible" and swallows visibilitychange in
 *  the capture phase, before the player's own listener sees it.
 *  Injected at page start (the same point as the other early
 *  scripts) on YouTube hosts only, and only while the background
 *  audio toggle is ON. */
private val VIS_SPOOF_JS = """
(function(){
  try {
    var vis = { get: function(){ return 'visible'; }, configurable: true };
    var hid = { get: function(){ return false; }, configurable: true };
    Object.defineProperty(document, 'visibilityState', vis);
    Object.defineProperty(document, 'webkitVisibilityState', vis);
    Object.defineProperty(document, 'hidden', hid);
    Object.defineProperty(document, 'webkitHidden', hid);
    var block = function(e){ e.stopImmediatePropagation(); };
    document.addEventListener('visibilitychange', block, true);
    document.addEventListener('webkitvisibilitychange', block, true);
  } catch(e) { }
})();
""".trimIndent()

/** Small built-in ad/tracker blocklist — suffix match on the request host. */
private object AdBlock {
    @Volatile var blocked: Long = 0
    private val domains = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "google-analytics.com", "googletagmanager.com", "googletagservices.com",
        "adservice.google.com", "ads.yahoo.com", "advertising.com", "adnxs.com",
        "adsrvr.org", "amazon-adsystem.com", "scorecardresearch.com", "quantserve.com",
        "moatads.com", "rubiconproject.com", "pubmatic.com", "openx.net",
        "casalemedia.com", "contextweb.com", "smartadserver.com", "taboola.com",
        "outbrain.com", "criteo.com", "ads-twitter.com", "analytics.twitter.com",
        "connect.facebook.net", "hotjar.com", "mixpanel.com", "segment.io",
        "amplitude.com", "nr-data.net", "smartadserver.com", "adform.net",
        "yieldmo.com", "sharethrough.com", "triplelift.com", "indexww.com",
        "bidswitch.net", "lijit.com", "sovrn.com", "33across.com", "emxdgt.com"
    )
    fun isBlocked(host: String): Boolean {
        val h = host.lowercase()
        if (domains.contains(h)) return true
        for (d in domains) if (h.endsWith(".$d")) return true
        // Downloaded list (v1.8.52): walk the host's suffixes, so the
        // check stays O(labels) even with ~14k entries.
        if (extra.isNotEmpty()) {
            var x = h
            while (true) {
                if (extra.contains(x)) return true
                val dot = x.indexOf('.')
                if (dot < 0) break
                x = x.substring(dot + 1)
            }
        }
        return false
    }

    // ---- downloaded list (v1.8.52) ----
    @Volatile private var extra: Set<String> = emptySet()
    @Volatile private var loaded = false

    fun extraCount(): Int = extra.size

    private fun listFile(ctx: android.content.Context) =
        File(ctx.filesDir, "adblock_extra.txt")

    /** Loads the downloaded list into memory (background, once). */
    fun ensureLoaded(ctx: android.content.Context) {
        if (loaded) return
        loaded = true
        Thread {
            try {
                val f = listFile(ctx)
                if (f.exists()) extra = f.readLines().map { it.trim() }
                    .filter { it.isNotEmpty() }.toHashSet()
            } catch (e: Exception) { }
        }.start()
    }

    /** Downloads a hosts-format list, parses its domains, stores
     *  them one per line and swaps them into memory. done receives
     *  the domain count, or -1 on failure (old list kept). */
    fun update(ctx: android.content.Context, done: (Int) -> Unit) {
        Thread {
            var count = -1
            try {
                val conn = URL("https://someonewhocares.org/hosts/zero/hosts")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 15000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13)")
                if (conn.responseCode in 200..299) {
                    val set = HashSet<String>()
                    conn.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            val t = line.trim()
                            if (t.isEmpty() || t.startsWith("#")) continue
                            val parts = t.split(Regex("\\s+"))
                            if (parts.size >= 2 && (parts[0] == "0.0.0.0" || parts[0] == "127.0.0.1")) {
                                val d = parts[1].lowercase()
                                if (d.contains('.') && d != "localhost" && !d.endsWith(".local")) set.add(d)
                            }
                        }
                    }
                    if (set.size > 500) {
                        listFile(ctx).writeText(set.joinToString("\n"))
                        extra = set
                        count = set.size
                    }
                }
                conn.disconnect()
            } catch (e: Exception) { count = -1 }
            val n = count
            Handler(Looper.getMainLooper()).post { done(n) }
        }.start()
    }
}

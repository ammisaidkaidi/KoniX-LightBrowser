package com.konix.lightbrowser

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * PLUG-IN MODULE (v1.7.0): KoniX Bridge — JavaScript <-> native bridge.
 *
 * Registered as `window.KoniX` ONLY on pages where the user has an enabled
 * user script (MainActivity adds/removes it per navigation) — the rest of
 * the web never sees it. A JS shim (SHIM below) is injected before the user
 * scripts and builds the friendly promise API `kx.*` on top of it:
 *
 *   kx.toast(msg)                      tier 0, sync
 *   kx.info()                          tier 0, sync -> {app, version, dark, online, battery, url, host}
 *   kx.store.get(k) / kx.store.set(k,v)  tier 0, sync, per-site storage
 *   kx.on('pause'|'resume'|'downloadfinished'|'downloadfailed', fn)
 *   kx.confirm(msg)                    -> Promise<boolean>   (native dialog)
 *   kx.download(url)                   -> Promise<true>      [grant: modules]
 *   kx.screenshot() / kx.pdf()         -> Promise<true>      [grant: modules]
 *   kx.listApps()                      -> Promise<[{name, pkg, system, launchable}]>  [grant: apps]
 *   kx.openApp(pkg) / kx.appSettings(pkg) / kx.installApp(apkName)   [grant: apps]
 *   kx.openUrl(url) / kx.share(text) / kx.dial(number)       [grant: intents]
 *   kx.notify(title, text)             [grant: notify]
 *   kx.copy(text)                      [grant: clipboard]
 *   kx.fileList() / kx.fileRead(name) / kx.fileWrite(name, text) / kx.pickFile()  [grant: files]
 *   kx.capturePhoto()                  -> Promise<{name, path}>  [grant: camera]
 *   kx.getLocation()                   -> Promise<{lat, lng, acc}>  (asks every time)
 *   kx.btInfo() / kx.btEnable() / kx.btSettings()            [grant: bluetooth]
 *   kx.wifiInfo() / kx.wifiPanel() / kx.wifiSuggest(ssid, pass)  [grant: wifi]
 *   kx.biometric(reason)               -> Promise<true>      (the prompt IS the consent)
 *   kx.keepScreenOn(true|false)        tier 0
 *   kx.exec(cmd)                       -> Promise<{code, out, err, timedOut}>  [grant: exec]
 *
 * Tier model: tier 0 = always allowed on scripted sites; tier 1 = one
 * remembered per-site grant (stored as kxgrant_<host>_<cap>, revocable in
 * the script manager); tier 2 = a fresh native confirm on every call.
 * NEVER exposed: raw intents, arbitrary file paths (files are confined to
 * the download folder, base names only), contacts/SMS.
 * exec (added v1.7.8 at the user's choice) is fenced by a command
 * ALLOWLIST the user edits in the script manager (pref kxexec_allow):
 * no shell is ever started (ProcessBuilder, tokenized argv), the first
 * token's base name must be allowlisted, executables resolve only from
 * the system bin dirs, 10 s timeout, 64 KB output cap, every run logged
 * to pref kxexec_log.
 */

/** Default kx.exec allowlist (base names only) until the user edits it. */
val DEFAULT_EXEC_ALLOW: List<String> = listOf(
    "getprop", "ping", "ls", "df", "ps", "uptime", "id", "uname",
    "date", "echo", "cat", "netstat"
)
class KoniXBridge(private val act: MainActivity) {

    companion object {
        const val REQ_CAPTURE = 4260
        const val REQ_PICK = 4261
        const val REQ_BT_ENABLE = 4262
        const val REQ_PERM = 4263
        const val REQ_MEDIA_PERM = 4264

        /** JS shim injected before user scripts on bridge-enabled pages.
         *  Builds window.kx (promise API) over the raw window.KoniX object. */
        const val SHIM = """
(function(){
  var N = window.KoniX; if (!N || window.__kxReady) return; window.__kxReady = true;
  var cbs = {}, seq = 0;
  function call(action, args){ return new Promise(function(res, rej){
    var id = ++seq; cbs[id] = {r: res, j: rej};
    try { N._async(id, action, JSON.stringify(args || {})); }
    catch(e){ delete cbs[id]; rej(e); }
  });}
  window.__kxDone = function(id, ok, payload){
    var c = cbs[id]; if (!c) return; delete cbs[id];
    var v = null; try { v = JSON.parse(payload); } catch(e) { v = payload; }
    if (ok) c.r(v); else c.j(new Error(typeof v === 'string' ? v : 'bridge error'));
  };
  var api = {
    call: call,
    toast: function(m){ N.toast(String(m)); },
    info: function(){ try { return JSON.parse(N.getInfo()); } catch(e){ return {}; } },
    store: {
      get: function(k){ var v = N.storageGet(String(k)); return (v === null || v === undefined) ? null : v; },
      set: function(k, v){ return N.storageSet(String(k), String(v)); }
    },
    on: function(name, fn){ window.addEventListener('konix:' + name, function(e){ fn(e.detail); }); },
    confirm: function(m){ return call('confirm', {message: String(m)}); },
    download: function(u){ return call('download', {url: String(u)}); },
    screenshot: function(){ return call('screenshot', {}); },
    pdf: function(){ return call('pdf', {}); },
    listApps: function(){ return call('listApps', {}); },
    openApp: function(p){ return call('openApp', {pkg: String(p)}); },
    appSettings: function(p){ return call('appSettings', {pkg: String(p)}); },
    installApp: function(n){ return call('installApp', {name: String(n)}); },
    openUrl: function(u){ return call('openUrl', {url: String(u)}); },
    share: function(t){ return call('shareText', {text: String(t)}); },
    dial: function(n){ return call('dial', {number: String(n)}); },
    notify: function(t, b){ return call('notify', {title: String(t), text: String(b)}); },
    copy: function(t){ return call('copyText', {text: String(t)}); },
    fileList: function(){ return call('fileList', {}); },
    fileRead: function(n){ return call('fileRead', {name: String(n)}); },
    fileWrite: function(n, t){ return call('fileWrite', {name: String(n), text: String(t)}); },
    pickFile: function(){ return call('pickFile', {}); },
    capturePhoto: function(){ return call('capturePhoto', {}); },
    getLocation: function(){ return call('getLocation', {}); },
    btInfo: function(){ return call('btInfo', {}); },
    btEnable: function(){ return call('btEnable', {}); },
    btSettings: function(){ return call('btSettings', {}); },
    wifiInfo: function(){ return call('wifiInfo', {}); },
    wifiPanel: function(){ return call('wifiPanel', {}); },
    wifiSuggest: function(s, p){ return call('wifiSuggest', {ssid: String(s), pass: String(p || '')}); },
    biometric: function(r){ return call('biometric', {reason: String(r || '')}); },
    keepScreenOn: function(on){ return call('keepScreenOn', {on: !!on}); },
    exec: function(c){ return call('exec', {cmd: String(c)}); },
    filter: {
      block: function(p){ return call('filterBlock', {pattern: String(p)}); },
      allow: function(p){ return call('filterAllow', {pattern: String(p)}); },
      clear: function(){ return call('filterClear', {}); },
      list: function(){ return call('filterList', {}); }
    },
    cache: {
      serve: function(p, ttl){ return call('cacheServe', {pattern: String(p), ttl: ttl || 3600}); },
      clear: function(){ return call('cacheClear', {}); },
      list: function(){ return call('cacheList', {}); }
    }
  };
  window.kx = api;
  try { for (var k in api) { if (!(k in N)) N[k] = api[k]; } } catch(e) {}
})();
"""
    }

    @Volatile var pageHost: String? = null
    @Volatile var currentUrl: String? = null

    private val prefs get() = act.getSharedPreferences("lb_prefs", Context.MODE_PRIVATE)
    private val uiHandler = Handler(Looper.getMainLooper())

    private var appsCache: String? = null
    private var pendingCaptureId = -1
    private var pendingCaptureFile: File? = null
    private var pendingPickId = -1
    private var pendingBtEnableId = -1
    private var pendingPermId = -1
    private var pendingPermAction: (() -> Unit)? = null

    // ---------------------------------------------------------------
    // Result plumbing
    // ---------------------------------------------------------------
    private fun resolve(id: Int, value: Any?) {
        val payload = when (value) {
            null -> "null"
            is JSONObject, is JSONArray -> value.toString()
            is Boolean, is Number -> value.toString()
            else -> JSONObject.quote(value.toString())
        }
        act.runOnUiThread {
            act.kxEval("window.__kxDone && window.__kxDone($id, true, ${JSONObject.quote(payload)})")
        }
    }

    private fun reject(id: Int, message: String) {
        act.runOnUiThread {
            act.kxEval("window.__kxDone && window.__kxDone($id, false, ${JSONObject.quote(message)})")
        }
    }

    /** Native -> page event: window.dispatchEvent(new CustomEvent('konix:<name>', {detail})). */
    fun fireEvent(name: String, detail: JSONObject?) {
        val d = detail?.toString() ?: "null"
        act.kxEval("window.dispatchEvent(new CustomEvent('konix:$name', {detail: $d}))")
    }

    fun statusDetail(): JSONObject = JSONObject()
        .put("dark", act.kxIsDark())
        .put("online", isOnline())

    private fun isOnline(): Boolean = try {
        val cm = act.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION") cm.activeNetworkInfo?.isConnected == true
    } catch (e: Exception) { false }

    // ---------------------------------------------------------------
    // Permission tiers
    // ---------------------------------------------------------------
    private fun hostKey(): String = pageHost?.takeIf { it.isNotBlank() } ?: "local"

    private fun hasGrant(cap: String): Boolean =
        prefs.getBoolean("kxgrant_${hostKey()}_$cap", false)

    private fun requireGrant(id: Int, cap: String, label: String, action: () -> Unit) {
        if (hasGrant(cap)) { action(); return }
        AlertDialog.Builder(act)
            .setTitle("Script permission")
            .setMessage("A user script on ${hostKey()} wants to use:\n$label\n\nAllow for this site? (You can revoke it later in the script manager.)")
            .setPositiveButton("Allow") { _, _ ->
                prefs.edit().putBoolean("kxgrant_${hostKey()}_$cap", true).apply()
                action()
            }
            .setNegativeButton("Deny") { _, _ -> reject(id, "permission denied by user") }
            .setOnCancelListener { reject(id, "permission dismissed") }
            .show()
    }

    /** Tier 2: ask every single time. */
    private fun confirmEachTime(id: Int, what: String, action: () -> Unit) {
        AlertDialog.Builder(act)
            .setTitle("Script request")
            .setMessage("A user script on ${hostKey()} wants:\n$what")
            .setPositiveButton("Allow once") { _, _ -> action() }
            .setNegativeButton("Deny") { _, _ -> reject(id, "denied by user") }
            .setOnCancelListener { reject(id, "dismissed") }
            .show()
    }

    /** Android runtime permission, then run [action] (or reject). */
    private fun withPerm(id: Int, perm: String, action: () -> Unit) {
        if (act.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) { action(); return }
        pendingPermId = id
        pendingPermAction = action
        try { act.requestPermissions(arrayOf(perm), REQ_PERM) }
        catch (e: Exception) { pendingPermAction = null; reject(id, "permission request failed") }
    }

    fun onPermResult(granted: Boolean) {
        val action = pendingPermAction; val id = pendingPermId
        pendingPermAction = null; pendingPermId = -1
        if (granted && action != null) action()
        else if (id >= 0) reject(id, "android permission denied")
    }

    // ---------------------------------------------------------------
    // Synchronous tier-0 surface
    // ---------------------------------------------------------------
    @JavascriptInterface
    fun toast(msg: String) {
        act.runOnUiThread { Toast.makeText(act, msg, Toast.LENGTH_SHORT).show() }
    }

    @JavascriptInterface
    fun getInfo(): String {
        val o = JSONObject()
        try {
            o.put("app", "KoniX Light Browser")
            o.put("version", "1.8.18")
            o.put("dark", act.kxIsDark())
            o.put("online", isOnline())
            o.put("url", currentUrl ?: JSONObject.NULL)
            o.put("host", pageHost ?: JSONObject.NULL)
            val bi = act.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            o.put("battery", if (level >= 0 && scale > 0) level * 100 / scale else JSONObject.NULL)
        } catch (e: Exception) { /* partial info is fine */ }
        return o.toString()
    }

    @JavascriptInterface
    fun storageGet(key: String): String? {
        val raw = prefs.getString("kxstore_${hostKey()}", null) ?: return null
        return try {
            val o = JSONObject(raw)
            if (o.has(key)) o.optString(key) else null
        } catch (e: Exception) { null }
    }

    @JavascriptInterface
    fun storageSet(key: String, value: String): Boolean {
        return try {
            val raw = prefs.getString("kxstore_${hostKey()}", null)
            val o = try { if (raw != null) JSONObject(raw) else JSONObject() } catch (e: Exception) { JSONObject() }
            o.put(key, value)
            prefs.edit().putString("kxstore_${hostKey()}", o.toString()).apply()
            true
        } catch (e: Exception) { false }
    }

    // ---------------------------------------------------------------
    // Async dispatcher (everything below runs on the UI thread)
    // ---------------------------------------------------------------
    @JavascriptInterface
    fun _async(id: Int, action: String, argsJson: String) {
        act.runOnUiThread {
            try {
                val args = try { JSONObject(argsJson) } catch (e: Exception) { JSONObject() }
                when (action) {
                    "confirm" -> doConfirm(id, args)
                    "download" -> requireGrant(id, "modules", "Downloads, screenshots and PDF") { doDownload(id, args) }
                    "screenshot" -> requireGrant(id, "modules", "Downloads, screenshots and PDF") { doScreenshot(id) }
                    "pdf" -> requireGrant(id, "modules", "Downloads, screenshots and PDF") { doPdf(id) }
                    "listApps" -> requireGrant(id, "apps", "Listing, opening and installing apps") { doListApps(id) }
                    "openApp" -> requireGrant(id, "apps", "Listing, opening and installing apps") { doOpenApp(id, args) }
                    "appSettings" -> requireGrant(id, "apps", "Listing, opening and installing apps") { doAppSettings(id, args) }
                    "installApp" -> requireGrant(id, "apps", "Listing, opening and installing apps") { doInstallApp(id, args) }
                    "openUrl" -> requireGrant(id, "intents", "Opening links and other apps") { doOpenUrl(id, args) }
                    "shareText" -> requireGrant(id, "intents", "Opening links and other apps") { doShare(id, args) }
                    "dial" -> requireGrant(id, "intents", "Opening links and other apps") { doDial(id, args) }
                    "notify" -> requireGrant(id, "notify", "Posting notifications") { doNotify(id, args) }
                    "copyText" -> requireGrant(id, "clipboard", "Copying text to the clipboard") { doCopy(id, args) }
                    "fileList" -> requireGrant(id, "files", "Reading and writing files in the download folder") { doFileList(id) }
                    "fileRead" -> requireGrant(id, "files", "Reading and writing files in the download folder") { doFileRead(id, args) }
                    "fileWrite" -> requireGrant(id, "files", "Reading and writing files in the download folder") { doFileWrite(id, args) }
                    "pickFile" -> requireGrant(id, "files", "Reading and writing files in the download folder") { doPickFile(id) }
                    "capturePhoto" -> requireGrant(id, "camera", "Taking a photo with the camera") { doCapture(id) }
                    "getLocation" -> confirmEachTime(id, "Your current location") { doLocation(id) }
                    "btInfo" -> requireGrant(id, "bluetooth", "Bluetooth information and control") { doBtInfo(id) }
                    "btEnable" -> requireGrant(id, "bluetooth", "Bluetooth information and control") { doBtEnable(id) }
                    "btSettings" -> requireGrant(id, "bluetooth", "Bluetooth information and control") { doBtSettings(id) }
                    "wifiInfo" -> requireGrant(id, "wifi", "WiFi information and control") { doWifiInfo(id) }
                    "wifiPanel" -> requireGrant(id, "wifi", "WiFi information and control") { doWifiPanel(id) }
                    "wifiSuggest" -> requireGrant(id, "wifi", "WiFi information and control") { doWifiSuggest(id, args) }
                    "biometric" -> doBiometric(id, args)
                    "keepScreenOn" -> doKeepScreenOn(id, args)
                    "filterBlock" -> requireGrant(id, "plugins", "URL filtering and caching rules") { doFilterAdd(id, args, "block") }
                    "filterAllow" -> requireGrant(id, "plugins", "URL filtering and caching rules") { doFilterAdd(id, args, "allow") }
                    "filterClear" -> requireGrant(id, "plugins", "URL filtering and caching rules") { doFilterClear(id) }
                    "filterList" -> resolve(id, KxPlugins.filterRules(prefs))
                    "cacheServe" -> requireGrant(id, "plugins", "URL filtering and caching rules") { doCacheServe(id, args) }
                    "cacheClear" -> requireGrant(id, "plugins", "URL filtering and caching rules") { doCacheClear(id) }
                    "cacheList" -> resolve(id, KxPlugins.cacheRules(prefs))
                    "exec" -> requireGrant(id, "exec", "Running approved shell commands") { doExec(id, args) }
                    else -> reject(id, "unknown bridge action: $action")
                }
            } catch (e: Exception) {
                reject(id, e.message ?: "bridge error")
            }
        }
    }

    // ---------- shell exec (v1.7.8, allowlist only) ----------
    // Runs as the APP's user id (not root, not system). No shell is ever
    // started: the command line is tokenized and passed to ProcessBuilder
    // as argv, so ; | && > $() in the input are inert literal arguments.
    private val EXEC_BIN_DIRS = listOf("/system/bin", "/system/xbin", "/vendor/bin", "/product/bin")
    private val EXEC_OUT_CAP = 65536

    private fun execAllowlist(): Set<String> {
        val raw = prefs.getString("kxexec_allow", null)
        val list = if (raw == null) DEFAULT_EXEC_ALLOW
            else raw.split('\n').map { it.trim().lowercase() }.filter { it.isNotBlank() }
        return list.toSet()
    }

    private fun tokenizeExec(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var started = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                quote != null -> {
                    if (c == quote) quote = null
                    else if (c == '\\' && quote == '"' && i + 1 < s.length) { cur.append(s[i + 1]); i++ }
                    else cur.append(c)
                }
                c == '"' || c == '\'' -> { quote = c; started = true }
                c == '\\' && i + 1 < s.length -> { cur.append(s[i + 1]); i++; started = true }
                c.isWhitespace() -> if (started || cur.isNotEmpty()) {
                    out.add(cur.toString()); cur.setLength(0); started = false
                }
                else -> { cur.append(c); started = true }
            }
            i++
        }
        if (started || cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    private fun drainExecStream(ins: java.io.InputStream, buf: StringBuilder) {
        try {
            val reader = ins.bufferedReader()
            val chunk = CharArray(4096)
            while (true) {
                val n = reader.read(chunk)
                if (n < 0) break
                synchronized(buf) {
                    if (buf.length < EXEC_OUT_CAP)
                        buf.append(chunk, 0, minOf(n, EXEC_OUT_CAP - buf.length))
                }
            }
        } catch (e: Exception) { }
    }

    private fun logExec(cmdLine: String, code: Int, timedOut: Boolean) {
        try {
            val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            val line = "$ts  ${hostKey()}  $cmdLine  -> " + (if (timedOut) "timeout" else code.toString())
            val old = prefs.getString("kxexec_log", "") ?: ""
            val lines = (old.split('\n').filter { it.isNotBlank() } + line).takeLast(50)
            prefs.edit().putString("kxexec_log", lines.joinToString("\n")).apply()
        } catch (e: Exception) { }
    }

    private fun doExec(id: Int, args: JSONObject) {
        val cmdLine = args.optString("cmd").trim()
        if (cmdLine.isBlank()) { reject(id, "empty command"); return }
        val tokens = tokenizeExec(cmdLine)
        if (tokens.isEmpty()) { reject(id, "empty command"); return }
        val first = tokens[0]
        val base = first.substringAfterLast('/').lowercase()
        if (base !in execAllowlist()) { reject(id, "command not in allowlist: $base"); return }
        val exe: String = if (first.contains('/')) {
            if (EXEC_BIN_DIRS.any { first.startsWith("$it/") }) first
            else { reject(id, "path not allowed: $first"); return }
        } else {
            val dir = EXEC_BIN_DIRS.firstOrNull { File(it, base).exists() }
            if (dir == null) { reject(id, "command not found: $base"); return }
            File(dir, base).absolutePath
        }
        val argv = ArrayList<String>()
        argv.add(exe); argv.addAll(tokens.drop(1))
        Thread {
            var code = -1
            var timedOut = false
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            try {
                val proc = ProcessBuilder(argv).start()
                val tOut = Thread { drainExecStream(proc.inputStream, outBuf) }
                val tErr = Thread { drainExecStream(proc.errorStream, errBuf) }
                tOut.start(); tErr.start()
                if (!proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    timedOut = true
                    proc.destroyForcibly()
                } else code = proc.exitValue()
                tOut.join(1500); tErr.join(1500)
            } catch (e: Exception) {
                errBuf.append(e.message ?: "exec failed")
            }
            logExec(cmdLine, code, timedOut)
            resolve(id, JSONObject()
                .put("code", code)
                .put("out", outBuf.toString())
                .put("err", errBuf.toString())
                .put("timedOut", timedOut))
        }.start()
    }

    // ---------- dialogs ----------
    private fun doConfirm(id: Int, args: JSONObject) {
        AlertDialog.Builder(act)
            .setMessage(args.optString("message", ""))
            .setPositiveButton("OK") { _, _ -> resolve(id, true) }
            .setNegativeButton("Cancel") { _, _ -> resolve(id, false) }
            .setOnCancelListener { resolve(id, false) }
            .show()
    }

    // ---------- our own modules ----------
    private fun doDownload(id: Int, args: JSONObject) {
        val url = args.optString("url")
        if (url.isBlank()) { reject(id, "empty url"); return }
        val name = try { Uri.parse(url).lastPathSegment } catch (e: Exception) { null }
            ?.takeIf { it.isNotBlank() } ?: "download.bin"
        val cookie = try { CookieManager.getInstance().getCookie(url) } catch (e: Exception) { null }
        val ua = act.kxWeb()?.settings?.userAgentString
        DownloadManager.enqueue(act, url, name, cookie, ua)
        DownloadService.ensure(act)
        resolve(id, true)
    }

    private fun doScreenshot(id: Int) {
        val w = act.kxWeb() ?: run { reject(id, "no page"); return }
        ScreenshotModule.capture(act, w)
        resolve(id, true)
    }

    private fun doPdf(id: Int) {
        val w = act.kxWeb() ?: run { reject(id, "no page"); return }
        PdfModule.print(act, w)
        resolve(id, true)
    }

    // ---------- plugins: URL filter + cache rules (v1.7.3) ----------
    private fun doFilterAdd(id: Int, args: JSONObject, type: String) {
        val p = args.optString("pattern").trim()
        if (p.isEmpty()) { reject(id, "empty pattern"); return }
        KxPlugins.addFilterRule(prefs, type, p)
        resolve(id, true)
    }

    private fun doFilterClear(id: Int) {
        prefs.edit().remove("kxfilter").apply()
        resolve(id, true)
    }

    private fun doCacheServe(id: Int, args: JSONObject) {
        val p = args.optString("pattern").trim()
        if (p.isEmpty()) { reject(id, "empty pattern"); return }
        KxPlugins.addCacheRule(prefs, p, args.optLong("ttl", 3600))
        resolve(id, true)
    }

    private fun doCacheClear(id: Int) {
        prefs.edit().remove("kxcache").apply()
        try { java.io.File(act.cacheDir, "kxcache").deleteRecursively() } catch (e: Exception) { }
        resolve(id, true)
    }

    // ---------- apps ----------
    private fun doListApps(id: Int) {
        appsCache?.let { resolve(id, JSONArray(it)); return }
        Thread {
            try {
                val pm = act.packageManager
                data class Row(val label: String, val pkg: String, val system: Boolean, val launchable: Boolean)
                val rows = ArrayList<Row>()
                for (p in pm.getInstalledPackages(0)) {
                    val ai = p.applicationInfo ?: continue
                    val label = try { pm.getApplicationLabel(ai).toString() } catch (e: Exception) { p.packageName }
                    val launchable = pm.getLaunchIntentForPackage(p.packageName) != null
                    val system = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                    rows.add(Row(label, p.packageName, system, launchable))
                }
                rows.sortBy { it.label.lowercase() }
                val arr = JSONArray()
                for (r in rows) arr.put(JSONObject()
                    .put("name", r.label).put("pkg", r.pkg)
                    .put("system", r.system).put("launchable", r.launchable))
                appsCache = arr.toString()
                resolve(id, arr)
            } catch (e: Exception) { reject(id, e.message ?: "cannot list apps") }
        }.start()
    }

    private fun doOpenApp(id: Int, args: JSONObject) {
        val pkg = args.optString("pkg")
        val intent = try { act.packageManager.getLaunchIntentForPackage(pkg) } catch (e: Exception) { null }
        if (intent == null) { reject(id, "app not found or not launchable: $pkg"); return }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { act.startActivity(intent); resolve(id, true) }
        catch (e: Exception) { reject(id, "cannot open app: ${e.message}") }
    }

    private fun doAppSettings(id: Int, args: JSONObject) {
        val pkg = args.optString("pkg")
        try {
            act.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            resolve(id, true)
        } catch (e: Exception) { reject(id, "cannot open settings: ${e.message}") }
    }

    private fun doInstallApp(id: Int, args: JSONObject) {
        val f = safeFile(args.optString("name")) ?: run { reject(id, "bad file name"); return }
        if (!f.exists()) { reject(id, "file not found: ${f.name}"); return }
        if (!f.name.lowercase().endsWith(".apk")) { reject(id, "not an .apk file"); return }
        if (!act.packageManager.canRequestPackageInstalls()) {
            try {
                act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:${act.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) { /* settings page may not exist on some units */ }
            reject(id, "allow 'install unknown apps' for KoniX first, then retry")
            return
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(FilesProvider.uriFor(f), "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            act.startActivity(intent)
            resolve(id, true)
        } catch (e: Exception) { reject(id, "installer failed: ${e.message}") }
    }

    // ---------- intents (allowlist only — the app builds every intent) ----------
    private fun doOpenUrl(id: Int, args: JSONObject) {
        val url = args.optString("url")
        val scheme = try { Uri.parse(url).scheme?.lowercase() } catch (e: Exception) { null }
        val allowed = setOf("http", "https", "geo", "market", "mailto", "sms", "smsto")
        if (scheme == null || scheme !in allowed) { reject(id, "scheme not allowed: $scheme"); return }
        try {
            act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            resolve(id, true)
        } catch (e: Exception) { reject(id, "no app found for this link") }
    }

    private fun doShare(id: Int, args: JSONObject) {
        try {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, args.optString("text"))
            act.startActivity(Intent.createChooser(send, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            resolve(id, true)
        } catch (e: Exception) { reject(id, "share failed: ${e.message}") }
    }

    private fun doDial(id: Int, args: JSONObject) {
        try {
            act.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${args.optString("number")}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            resolve(id, true)
        } catch (e: Exception) { reject(id, "no dialer found") }
    }

    // ---------- notifications & clipboard ----------
    private fun doNotify(id: Int, args: JSONObject) {
        try {
            val nm = act.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel("kx_bridge") == null) {
                nm.createNotificationChannel(
                    NotificationChannel("kx_bridge", "KoniX Bridge", NotificationManager.IMPORTANCE_DEFAULT))
            }
            val n = android.app.Notification.Builder(act, "kx_bridge")
                .setSmallIcon(act.applicationInfo.icon)
                .setContentTitle(args.optString("title", "KoniX"))
                .setContentText(args.optString("text"))
                .setAutoCancel(true)
                .build()
            nm.notify((System.currentTimeMillis() % 100000).toInt(), n)
            resolve(id, true)
        } catch (e: Exception) { reject(id, "notification failed: ${e.message}") }
    }

    private fun doCopy(id: Int, args: JSONObject) {
        try {
            val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("KoniX", args.optString("text")))
            resolve(id, true)
        } catch (e: Exception) { reject(id, "copy failed: ${e.message}") }
    }

    private fun doKeepScreenOn(id: Int, args: JSONObject) {
        if (args.optBoolean("on", false)) act.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else act.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        resolve(id, true)
    }

    // ---------- files (confined to the download folder, base names only) ----------
    private fun safeFile(name: String): File? {
        val clean = name.substringAfterLast('/').substringAfterLast('\\')
        if (clean.isBlank() || clean == "." || clean == "..") return null
        val dir = DownloadManager.downloadDir(act)
        val f = File(dir, clean)
        return try { if (f.canonicalPath.startsWith(dir.canonicalPath)) f else null }
        catch (e: Exception) { null }
    }

    private fun doFileList(id: Int) {
        val dir = DownloadManager.downloadDir(act)
        val arr = JSONArray()
        dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name.lowercase() }?.forEach { f ->
            arr.put(JSONObject().put("name", f.name).put("size", f.length()))
        }
        resolve(id, arr)
    }

    private fun doFileRead(id: Int, args: JSONObject) {
        val f = safeFile(args.optString("name")) ?: run { reject(id, "bad file name"); return }
        if (!f.exists()) { reject(id, "file not found: ${f.name}"); return }
        if (f.length() > 512 * 1024) { reject(id, "file too large to read as text (max 512 KB)"); return }
        try { resolve(id, f.readText(Charsets.UTF_8)) }
        catch (e: Exception) { reject(id, "read failed: ${e.message}") }
    }

    private fun doFileWrite(id: Int, args: JSONObject) {
        val f = safeFile(args.optString("name")) ?: run { reject(id, "bad file name"); return }
        val text = args.optString("text")
        if (text.length > 512 * 1024) { reject(id, "text too large (max 512 KB)"); return }
        try { f.writeText(text, Charsets.UTF_8); resolve(id, true) }
        catch (e: Exception) { reject(id, "write failed: ${e.message}") }
    }

    private fun doPickFile(id: Int) {
        pendingPickId = id
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
        }
        try { act.startActivityForResult(Intent.createChooser(intent, "Choose a file"), REQ_PICK) }
        catch (e: Exception) { pendingPickId = -1; reject(id, "no file manager available") }
    }

    // ---------- camera ----------
    private fun doCapture(id: Int) {
        val dir = DownloadManager.downloadDir(act)
        val name = "konix_photo_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val f = File(dir, name)
        pendingCaptureId = id
        pendingCaptureFile = f
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(MediaStore.EXTRA_OUTPUT, FilesProvider.uriFor(f))
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { act.startActivityForResult(intent, REQ_CAPTURE) }
        catch (e: Exception) { pendingCaptureId = -1; pendingCaptureFile = null; reject(id, "no camera app available") }
    }

    // ---------- location (tier 2 — confirmed in the dispatcher) ----------
    private fun doLocation(id: Int) {
        withPerm(id, android.Manifest.permission.ACCESS_FINE_LOCATION) {
            val lm = act.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            fun locJson(l: Location) = JSONObject()
                .put("lat", l.latitude).put("lng", l.longitude)
                .put("acc", if (l.hasAccuracy()) l.accuracy.toDouble() else JSONObject.NULL)
                .put("provider", l.provider ?: JSONObject.NULL)
            var best: Location? = null
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                try {
                    val l = lm.getLastKnownLocation(p)
                    if (l != null && (best == null || l.time > best!!.time)) best = l
                } catch (e: Exception) { /* provider off */ }
            }
            val b = best
            if (b != null && System.currentTimeMillis() - b.time < 5 * 60_000L) {
                resolve(id, locJson(b)); return@withPerm
            }
            var done = false
            val listener = object : LocationListener {
                override fun onLocationChanged(l: Location) {
                    if (done) return; done = true
                    try { lm.removeUpdates(this) } catch (e: Exception) { }
                    resolve(id, locJson(l))
                }
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) { }
                override fun onProviderEnabled(provider: String) { }
                override fun onProviderDisabled(provider: String) { }
            }
            val provider = when {
                try { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (e: Exception) { false } ->
                    LocationManager.GPS_PROVIDER
                try { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (e: Exception) { false } ->
                    LocationManager.NETWORK_PROVIDER
                else -> null
            }
            if (provider == null) {
                if (b != null) resolve(id, locJson(b)) else reject(id, "location is off on this device")
                return@withPerm
            }
            try {
                @Suppress("DEPRECATION")
                lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                uiHandler.postDelayed({
                    if (!done) {
                        done = true
                        try { lm.removeUpdates(listener) } catch (e: Exception) { }
                        if (b != null) resolve(id, locJson(b)) else reject(id, "location timed out")
                    }
                }, 8000)
            } catch (e: Exception) {
                if (b != null) resolve(id, locJson(b)) else reject(id, "location failed: ${e.message}")
            }
        }
    }

    // ---------- bluetooth ----------
    private fun btAdapter(): BluetoothAdapter? =
        (act.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun doBtInfo(id: Int) {
        val adapter = btAdapter() ?: run { resolve(id, JSONObject().put("supported", false)); return }
        if (Build.VERSION.SDK_INT >= 31 &&
            act.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            withPerm(id, android.Manifest.permission.BLUETOOTH_CONNECT) { doBtInfo(id) }
            return
        }
        val o = JSONObject().put("supported", true).put("enabled", adapter.isEnabled)
        o.put("name", try { adapter.name } catch (e: Exception) { null } ?: JSONObject.NULL)
        val paired = JSONArray()
        try {
            for (d in adapter.bondedDevices ?: emptySet()) {
                paired.put(JSONObject()
                    .put("name", try { d.name } catch (e: Exception) { null } ?: JSONObject.NULL)
                    .put("address", d.address))
            }
        } catch (e: Exception) { /* permission raced — return what we have */ }
        o.put("paired", paired)
        resolve(id, o)
    }

    private fun doBtEnable(id: Int) {
        val adapter = btAdapter() ?: run { reject(id, "no bluetooth on this device"); return }
        if (adapter.isEnabled) { resolve(id, true); return }
        pendingBtEnableId = id
        try { act.startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT_ENABLE) }
        catch (e: Exception) { pendingBtEnableId = -1; reject(id, "cannot request bluetooth: ${e.message}") }
    }

    private fun doBtSettings(id: Int) {
        try {
            act.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            resolve(id, true)
        } catch (e: Exception) { reject(id, "cannot open bluetooth settings") }
    }

    // ---------- wifi ----------
    private fun doWifiInfo(id: Int) {
        val wm = act.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val o = JSONObject()
        @Suppress("DEPRECATION") val info = try { wm.connectionInfo } catch (e: Exception) { null }
        if (info == null) { resolve(id, o.put("connected", false)); return }
        val rawSsid = try { info.ssid } catch (e: Exception) { null }
        val ssid = rawSsid?.removeSurrounding("\"")?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
        o.put("connected", info.networkId != -1)
        o.put("ssid", ssid ?: JSONObject.NULL)
        o.put("rssi", info.rssi)
        o.put("linkSpeed", info.linkSpeed)
        if (Build.VERSION.SDK_INT >= 21) o.put("frequency", info.frequency)
        val ip = info.ipAddress
        o.put("ip", if (ip != 0) listOf(ip and 0xff, ip shr 8 and 0xff, ip shr 16 and 0xff, ip shr 24 and 0xff)
            .joinToString(".") else JSONObject.NULL)
        resolve(id, o)
    }

    private fun doWifiPanel(id: Int) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                act.startActivity(Intent(Settings.Panel.ACTION_WIFI).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else {
                act.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            resolve(id, true)
        } catch (e: Exception) { reject(id, "cannot open wifi panel") }
    }

    private fun doWifiSuggest(id: Int, args: JSONObject) {
        if (Build.VERSION.SDK_INT < 29) { reject(id, "wifi suggestions need Android 10+"); return }
        val ssid = args.optString("ssid")
        if (ssid.isBlank()) { reject(id, "empty ssid"); return }
        val pass = args.optString("pass")
        try {
            val builder = WifiNetworkSuggestion.Builder().setSsid(ssid)
            if (pass.isNotEmpty()) builder.setWpa2Passphrase(pass)
            val wm = act.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val status = wm.addNetworkSuggestions(listOf(builder.build()))
            resolve(id, JSONObject().put("status", status)
                .put("ok", status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS))
        } catch (e: Exception) { reject(id, "suggestion failed: ${e.message}") }
    }

    // ---------- biometric (framework prompt, API 28+) ----------
    private fun doBiometric(id: Int, args: JSONObject) {
        if (Build.VERSION.SDK_INT < 28) { reject(id, "biometric not supported on this Android"); return }
        try {
            val executor = act.mainExecutor
            val prompt = android.hardware.biometrics.BiometricPrompt.Builder(act)
                .setTitle("KoniX Bridge")
                .setSubtitle(args.optString("reason").ifBlank { "Confirm it is you" })
                .setNegativeButton("Cancel", executor,
                    android.content.DialogInterface.OnClickListener { _, _ -> reject(id, "cancelled") })
                .build()
            prompt.authenticate(android.os.CancellationSignal(), executor,
                object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult?) {
                        resolve(id, true)
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        reject(id, errString?.toString() ?: "biometric error $errorCode")
                    }
                    override fun onAuthenticationFailed() { /* prompt stays open; not final */ }
                })
        } catch (e: Exception) { reject(id, "biometric failed: ${e.message}") }
    }

    // ---------- activity results forwarded from MainActivity ----------
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        when (requestCode) {
            REQ_CAPTURE -> {
                val id = pendingCaptureId; val f = pendingCaptureFile
                pendingCaptureId = -1; pendingCaptureFile = null
                if (id < 0) return
                if (resultCode == Activity.RESULT_OK && f != null && f.exists() && f.length() > 0) {
                    resolve(id, JSONObject().put("name", f.name).put("path", f.absolutePath).put("size", f.length()))
                } else {
                    try { f?.delete() } catch (e: Exception) { }
                    reject(id, "capture cancelled")
                }
            }
            REQ_PICK -> {
                val id = pendingPickId; pendingPickId = -1
                if (id < 0) return
                val uri = data?.data
                if (resultCode != Activity.RESULT_OK || uri == null) { reject(id, "pick cancelled"); return }
                Thread {
                    try {
                        var name = "picked_file"
                        act.contentResolver.query(uri, null, null, null, null)?.use { c ->
                            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (i >= 0 && c.moveToFirst()) c.getString(i)?.let { if (it.isNotBlank()) name = it }
                        }
                        var target = safeFile(name) ?: throw IllegalStateException("bad file name")
                        if (target.exists()) {
                            val base = target.nameWithoutExtension
                            val ext = target.extension
                            target = File(target.parentFile, base + "_" + System.currentTimeMillis() +
                                if (ext.isNotEmpty()) ".$ext" else "")
                        }
                        var copied = 0L
                        act.contentResolver.openInputStream(uri)?.use { input ->
                            target.outputStream().use { out ->
                                val buf = ByteArray(128 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    copied += n
                                    if (copied > 50L * 1024 * 1024) throw IllegalStateException("file too large (max 50 MB)")
                                    out.write(buf, 0, n)
                                }
                            }
                        } ?: throw IllegalStateException("cannot open the picked file")
                        resolve(id, JSONObject().put("name", target.name)
                            .put("path", target.absolutePath).put("size", target.length()))
                    } catch (e: Exception) { reject(id, e.message ?: "pick failed") }
                }.start()
            }
            REQ_BT_ENABLE -> {
                val id = pendingBtEnableId; pendingBtEnableId = -1
                if (id >= 0) resolve(id, resultCode == Activity.RESULT_OK)
            }
        }
    }
}

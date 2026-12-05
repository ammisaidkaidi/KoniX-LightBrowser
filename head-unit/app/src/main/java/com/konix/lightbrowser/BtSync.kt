package com.konix.lightbrowser

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.webkit.CookieManager
import android.widget.Toast
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * BtSync (v1.8.17, plug-in module per Achour's rule — a separate object,
 * loaded only when the user opens Tools > "Sync cookies via Bluetooth";
 * zero startup and idle cost).
 *
 * Two KoniX Light Browser installs identify each other over Bluetooth:
 * both sides listen/connect with one fixed RFCOMM service UUID, so only
 * a KoniX install can answer. Identification order:
 *   1. the already-paired (bonded) device list — his phone and head unit
 *      are already paired for Android Auto, so this is the fast path;
 *   2. classic Bluetooth discovery as the fallback.
 * The transfer rides the pairing bond, whose link layer is encrypted by
 * the Bluetooth stack itself. Before anything moves, the receiver shows
 * an accept dialog with a 4-digit code that the sender's screen shows
 * too — the human compares both before accepting.
 *
 * Payload: cookies only. Sender reads LIVE cookies per host through
 * CookieManager.getCookie (falling back to the saved per-site store),
 * receiver merges them into its own per-site store (cookies_<host>) and
 * applies them immediately (setCookie per pair + flush) — the same
 * mechanism as the v1.3.2 cookie restore, with the same honest limit:
 * cookie attributes (expiry/path) do not travel, so applied cookies land
 * as session cookies until the site re-issues its own.
 *
 * The WebView HTTP cache is NOT shared: it is one internal Chromium pool
 * with no export API, per site or whole (same limit as per-site cache
 * sizes). Nothing here pretends otherwise.
 */
object BtSync {
    const val REQ_BT = 4248

    private val SERVICE_UUID: UUID = UUID.fromString("0000b10b-0000-1000-8000-00805f9b34fb")
    private const val SERVICE_NAME = "KoniX Sync"
    private const val MAX_FRAME = 4_000_000  // 1 MB until v1.8.56; a full profile (item 3) can exceed it

    @Volatile private var serverSocket: BluetoothServerSocket? = null

    /** Set by MainActivity: a link received over Bluetooth opens here. */
    @Volatile var onLinkReceived: ((String) -> Unit)? = null

    /** Full profile received (v1.8.57, his item 3): MainActivity
     *  registers this and routes the JSON into its normal import
     *  confirmation — nothing is applied by the transport itself. */
    @Volatile var onProfileReceived: ((String) -> Unit)? = null

    // ---------------- entry ----------------

    /** Shared entry gate: adapter present, Bluetooth on, runtime
     *  permission granted. Returns null after explaining otherwise. */
    private fun gate(act: Activity): BluetoothAdapter? {
        val adapter = adapterOf(act)
        if (adapter == null) { toast(act, "This device has no Bluetooth"); return null }
        if (!adapter.isEnabled) {
            AlertDialog.Builder(act)
                .setTitle("Bluetooth is off")
                .setMessage("Turn Bluetooth on to reach your other KoniX device.")
                .setPositiveButton("Bluetooth settings") { _, _ ->
                    try { act.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                    catch (e: Exception) { toast(act, "Could not open Bluetooth settings") }
                }
                .setNegativeButton("Cancel", null)
                .show()
            return null
        }
        if (Build.VERSION.SDK_INT >= 31 &&
            act.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            try {
                act.requestPermissions(
                    arrayOf(Manifest.permission.BLUETOOTH_CONNECT,
                            Manifest.permission.BLUETOOTH_SCAN), REQ_BT)
            } catch (e: Exception) { }
            toast(act, "Grant the Bluetooth permission, then try again")
            return null
        }
        return adapter
    }

    fun showSync(act: Activity, prefs: SharedPreferences) {
        try {
            val adapter = gate(act) ?: return
            AlertDialog.Builder(act)
                .setTitle("Cookie sync (Bluetooth)")
                .setItems(arrayOf(
                    "Send cookies to my other device",
                    "Receive cookies (listen)",
                    "Stop listening")) { _, w ->
                    when (w) {
                        0 -> chooseSitesAndSend(act, prefs, adapter)
                        1 -> startServer(act, prefs, adapter)
                        2 -> { stopServer(); toast(act, "Stopped listening") }
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        } catch (e: Exception) {
            toast(act, "Bluetooth sync unavailable: ${e.message}")
        }
    }

    // ---------------- helpers ----------------

    private fun adapterOf(act: Activity): BluetoothAdapter? =
        try { (act.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter }
        catch (e: Exception) { null }

    private fun toast(act: Activity, msg: String) {
        act.runOnUiThread { Toast.makeText(act, msg, Toast.LENGTH_LONG).show() }
    }

    private fun deviceName(d: BluetoothDevice): String =
        try { d.name?.takeIf { it.isNotBlank() } ?: d.address } catch (e: Exception) { d.address }

    private fun localName(adapter: BluetoothAdapter): String =
        try { adapter.name?.takeIf { it.isNotBlank() } ?: (Build.MODEL ?: "KoniX device") }
        catch (e: Exception) { Build.MODEL ?: "KoniX device" }

    private fun writeFrame(out: DataOutputStream, payload: ByteArray) {
        out.writeInt(payload.size); out.write(payload); out.flush()
    }

    private fun readFrame(inp: DataInputStream): ByteArray {
        val n = inp.readInt()
        if (n < 0 || n > MAX_FRAME) throw IOException("bad frame size $n")
        val b = ByteArray(n); inp.readFully(b); return b
    }

    // ---------------- cookies ----------------

    /** Hosts we can offer: the saved per-site cookie store + every host
     *  in history (Android exposes no way to list the cookie database
     *  itself, so the candidate list comes from our own records). */
    private fun candidateHosts(prefs: SharedPreferences): List<String> {
        val set = sortedSetOf<String>()
        for (k in prefs.all.keys) if (k.startsWith("cookies_")) set.add(k.removePrefix("cookies_"))
        val hist = prefs.getString("history", "") ?: ""
        for (line in hist.split("\n")) {
            val u = line.substringAfter('\t', "")
            val h = try { android.net.Uri.parse(u).host } catch (e: Exception) { null }
            if (!h.isNullOrBlank()) set.add(h)
        }
        return set.toList()
    }

    /** Live cookies first (fresh from the WebView store), saved backup
     *  as fallback; hosts with neither are skipped. */
    private fun collectCookies(prefs: SharedPreferences, hosts: List<String>): JSONObject {
        val sites = JSONObject()
        val cm = CookieManager.getInstance()
        for (h in hosts) {
            val live = try { cm.getCookie("https://$h/") } catch (e: Exception) { null }
            val raw = if (!live.isNullOrBlank()) live else prefs.getString("cookies_$h", null)
            if (!raw.isNullOrBlank()) sites.put(h, raw)
        }
        return sites
    }

    /** Receiver side: merge into the per-site store AND apply live. */
    private fun applyReceived(prefs: SharedPreferences, sites: JSONObject): Int {
        val cm = CookieManager.getInstance()
        val ed = prefs.edit()
        var n = 0
        val keys = sites.keys()
        while (keys.hasNext()) {
            val h = keys.next()
            val raw = sites.optString(h)
            if (raw.isBlank()) continue
            ed.putString("cookies_$h", raw)
            for (pair in raw.split(';')) {
                val p = pair.trim()
                if (p.isNotEmpty()) try { cm.setCookie("https://$h/", "$p; path=/") } catch (e: Exception) { }
            }
            n++
        }
        ed.apply()
        try { cm.flush() } catch (e: Exception) { }
        return n
    }

    // ---------------- send flow ----------------

    private fun chooseSitesAndSend(act: Activity, prefs: SharedPreferences, adapter: BluetoothAdapter) {
        val hosts = candidateHosts(prefs)
        if (hosts.isEmpty()) {
            toast(act, "No cookies to send yet — open a site and log in first"); return
        }
        AlertDialog.Builder(act)
            .setTitle("Send cookies")
            .setItems(arrayOf("All sites (${hosts.size})", "Choose sites…")) { _, w ->
                if (w == 0) {
                    val sites = collectCookies(prefs, hosts)
                    if (sites.length() == 0) toast(act, "No live cookies found on any site")
                    else pickDevice(act, adapter) { dev -> doSend(act, adapter, dev, "cookies", JSONObject().put("cookies", sites)) }
                } else {
                    val checked = BooleanArray(hosts.size) { i -> prefs.contains("cookies_" + hosts[i]) }
                    AlertDialog.Builder(act)
                        .setTitle("Choose sites")
                        .setMultiChoiceItems(hosts.toTypedArray(), checked) { _, i, on -> checked[i] = on }
                        .setPositiveButton("Next") { _, _ ->
                            val sel = hosts.filterIndexed { i, _ -> checked[i] }
                            val sites = collectCookies(prefs, sel)
                            if (sites.length() == 0) toast(act, "Nothing to send for the chosen sites")
                            else pickDevice(act, adapter) { dev -> doSend(act, adapter, dev, "cookies", JSONObject().put("cookies", sites)) }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickDevice(act: Activity, adapter: BluetoothAdapter, send: (BluetoothDevice) -> Unit) {
        val bonded = try { adapter.bondedDevices?.toList() ?: emptyList() }
            catch (e: Exception) { emptyList() }
        if (bonded.isEmpty()) { discoverAndPick(act, adapter, send); return }
        val labels = bonded.map { deviceName(it) } + "Search for devices…"
        AlertDialog.Builder(act)
            .setTitle("Send to which device?")
            .setItems(labels.toTypedArray()) { _, w ->
                if (w < bonded.size) send(bonded[w])
                else discoverAndPick(act, adapter, send)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun discoverAndPick(act: Activity, adapter: BluetoothAdapter, send: (BluetoothDevice) -> Unit) {
        if (Build.VERSION.SDK_INT >= 31 &&
            act.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
            toast(act, "The Bluetooth scan permission is needed to search — grant it and try again"); return
        }
        val found = mutableListOf<BluetoothDevice>()
        var dlg: AlertDialog? = null
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                when (intent?.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        @Suppress("DEPRECATION")
                        val d: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        if (d != null && found.none { it.address == d.address }) found.add(d)
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        try { act.unregisterReceiver(this) } catch (e: Exception) { }
                        try { dlg?.dismiss() } catch (e: Exception) { }
                        if (found.isEmpty()) toast(act, "No Bluetooth devices found nearby")
                        else {
                            AlertDialog.Builder(act)
                                .setTitle("Send to which device?")
                                .setItems(found.map { deviceName(it) }.toTypedArray()) { _, w ->
                                    send(found[w])
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                        }
                    }
                }
            }
        }
        try {
            act.registerReceiver(receiver, IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            })
        } catch (e: Exception) { toast(act, "Search unavailable on this device"); return }
        val started = try { adapter.startDiscovery() } catch (e: Exception) { false }
        if (!started) {
            try { act.unregisterReceiver(receiver) } catch (e: Exception) { }
            toast(act, "Could not start the search — on older Android it needs the location permission")
            return
        }
        dlg = AlertDialog.Builder(act)
            .setTitle("Searching for devices…")
            .setMessage("About 10 seconds. Make sure the other device's Bluetooth is on.")
            .setNegativeButton("Cancel") { _, _ ->
                try { adapter.cancelDiscovery() } catch (e: Exception) { }
                try { act.unregisterReceiver(receiver) } catch (e: Exception) { }
            }
            .show()
    }

    private fun doSend(act: Activity, adapter: BluetoothAdapter, device: BluetoothDevice, kind: String, packet: JSONObject) {
        thread {
            var sock: BluetoothSocket? = null
            val statusRef = java.util.concurrent.atomic.AtomicReference<AlertDialog?>(null)
            fun dismissStatus() { act.runOnUiThread { try { statusRef.get()?.dismiss() } catch (e: Exception) { } } }
            try {
                try { adapter.cancelDiscovery() } catch (e: Exception) { }
                sock = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
                sock.connect()
                val out = DataOutputStream(sock.outputStream)
                val inp = DataInputStream(sock.inputStream)
                val code = (1000..9999).random()
                // Show the waiting dialog (with the code) BEFORE the hello
                // goes out, so the code is on this screen when the other
                // device asks its user to compare.
                val latch = CountDownLatch(1)
                act.runOnUiThread {
                    try {
                        statusRef.set(AlertDialog.Builder(act)
                            .setTitle(when (kind) { "link" -> "Sending link"; "profile" -> "Sending profile"; "linkcookies" -> "Sending link + cookies"; else -> "Sending cookies" })
                            .setMessage("Connected to ${deviceName(device)}.\n\nCode: $code\n\n" +
                                "Accept on the other device only if it shows the same code.")
                            .setNegativeButton("Cancel") { _, _ ->
                                try { sock?.close() } catch (e: Exception) { }
                            }
                            .show())
                    } catch (e: Exception) { }
                    latch.countDown()
                }
                latch.await(2, TimeUnit.SECONDS)
                val hello = JSONObject()
                    .put("hello", 1)
                    .put("kind", kind)
                    .put("name", localName(adapter))
                    .put("code", code)
                if (kind == "cookies") hello.put("count", packet.optJSONObject("cookies")?.length() ?: 0)
                if (kind == "link" || kind == "linkcookies") hello.put("title", packet.optString("title"))
                if (kind == "profile") hello.put("count", packet.optInt("sites"))
                writeFrame(out, hello.toString().toByteArray(Charsets.UTF_8))
                val resp = JSONObject(String(readFrame(inp), Charsets.UTF_8))
                if (!resp.optBoolean("accept", false)) {
                    dismissStatus()
                    toast(act, "The other device declined the transfer")
                    return@thread
                }
                writeFrame(out, packet.toString().toByteArray(Charsets.UTF_8))
                val ack = JSONObject(String(readFrame(inp), Charsets.UTF_8))
                dismissStatus()
                if (kind == "link") {
                    toast(act, "Link sent to ${deviceName(device)}")
                } else if (kind == "profile") {
                    toast(act, "Profile sent to ${deviceName(device)}")
                } else if (kind == "linkcookies") {
                    toast(act, "Link + cookies sent to ${deviceName(device)}")
                } else {
                    val n = ack.optInt("ack", -1)
                    toast(act, if (n >= 0) "Cookies sent — applied for $n sites on ${deviceName(device)}"
                               else "Cookies sent to ${deviceName(device)}")
                }
            } catch (e: Exception) {
                dismissStatus()
                toast(act, "Send failed: ${e.message} — is the other KoniX listening (Receive)?")
            } finally {
                try { sock?.close() } catch (e: Exception) { }
            }
        }
    }

    /** Share the current page's link with the other KoniX (v1.8.19):
     *  same channel and code-accept as cookies; the receiver opens it. */
    /** Full-profile send (v1.8.57, his item 3): same channel and
     *  code-accept as cookies; the packet carries the backup JSON
     *  built by MainActivity (already site-filtered there). */
    fun sendProfile(act: Activity, prefs: SharedPreferences, json: String, sites: Int) {
        val adapter = try { gate(act) } catch (e: Exception) { null } ?: return
        val packet = JSONObject().put("profile", json).put("sites", sites)
        pickDevice(act, adapter) { dev -> doSend(act, adapter, dev, "profile", packet) }
    }

    /** Link + this site's cookies in one transfer (v1.8.63, his
     *  pick 3): the receiver applies the cookies live, then opens
     *  the link — it arrives already logged in. Cookies are
     *  collected live for the page's host only; a site with none
     *  simply sends an empty set and behaves like a plain link. */
    fun sendLinkWithCookies(act: Activity, prefs: SharedPreferences, url: String?, title: String?) {
        if (url.isNullOrBlank()) { toast(act, "No page loaded"); return }
        val adapter = try { gate(act) } catch (e: Exception) { null } ?: return
        val host = try { android.net.Uri.parse(url).host } catch (e: Exception) { null }
        val sites = if (host != null) collectCookies(prefs, listOf(host)) else JSONObject()
        val packet = JSONObject().put("link", url).put("title", title ?: "").put("cookies", sites)
        pickDevice(act, adapter) { dev -> doSend(act, adapter, dev, "linkcookies", packet) }
    }

    fun sendLink(act: Activity, prefs: SharedPreferences, url: String?, title: String?) {
        if (url.isNullOrBlank()) { toast(act, "No page loaded"); return }
        val adapter = try { gate(act) } catch (e: Exception) { null } ?: return
        val packet = JSONObject().put("link", url).put("title", title ?: "")
        pickDevice(act, adapter) { dev -> doSend(act, adapter, dev, "link", packet) }
    }

    // ---------------- location stream (v1.8.23) ----------------

    private const val REQ_LOC = 4251

    @Volatile private var locSocket: BluetoothSocket? = null
    @Volatile private var locOut: DataOutputStream? = null
    @Volatile var locSharing: Boolean = false
        private set

    /** Start streaming this device's GPS to the other KoniX. The
     *  device pick is remembered (pref loc_peer), so later starts are
     *  one tap. Fixes come from LocHub's DeviceLocProvider — the hub
     *  is the extensible core; this stream is just one transport. */
    fun startLocShare(act: Activity, prefs: SharedPreferences) {
        LocHub.init(act)
        if (locSharing) { toast(act, "Already sharing location"); return }
        if (act.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            try {
                act.requestPermissions(
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION), REQ_LOC)
            } catch (e: Exception) { }
            toast(act, "Grant the location permission, then tap Share again")
            return
        }
        val adapter = gate(act) ?: return
        val peer = prefs.getString("loc_peer", null)
        val bonded = try { adapter.bondedDevices?.toList() ?: emptyList() }
            catch (e: Exception) { emptyList() }
        val known = bonded.firstOrNull { it.address == peer }
        if (known != null) connectLoc(act, prefs, adapter, known)
        else pickDevice(act, adapter) { dev ->
            prefs.edit().putString("loc_peer", dev.address).apply()
            connectLoc(act, prefs, adapter, dev)
        }
    }

    private fun connectLoc(act: Activity, prefs: SharedPreferences, adapter: BluetoothAdapter, device: BluetoothDevice) {
        thread {
            try {
                try { adapter.cancelDiscovery() } catch (e: Exception) { }
                val sock = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
                sock.connect()
                val out = DataOutputStream(sock.outputStream)
                val inp = DataInputStream(sock.inputStream)
                val code = (1000..9999).random()
                val hello = JSONObject().put("hello", 1).put("kind", "loc")
                    .put("name", localName(adapter)).put("code", code)
                writeFrame(out, hello.toString().toByteArray(Charsets.UTF_8))
                val resp = JSONObject(String(readFrame(inp), Charsets.UTF_8))
                if (!resp.optBoolean("accept", false)) {
                    try { sock.close() } catch (e: Exception) { }
                    toast(act, "The other device declined location sharing")
                    return@thread
                }
                locSocket = sock; locOut = out; locSharing = true
                prefs.edit().putBoolean("loc_share", true).apply()
                LocHub.device()?.start(act)
                toast(act, "Sharing location with ${deviceName(device)}")
                // Stream on a timer (v1.8.24, Achour's spec): the
                // latest fix goes out every loc_interval_sec seconds
                // (default 2, changeable in Tools) whether or not the
                // device moved — a stationary sender stays alive.
                thread {
                    while (locSharing) {
                        try { LocHub.device()?.latest()?.let { writeLocFix(it) } }
                        catch (e: Exception) { }
                        val sec = prefs.getInt("loc_interval_sec", 2).coerceIn(1, 60)
                        try { Thread.sleep(sec * 1000L) } catch (e: Exception) { break }
                    }
                }
            } catch (e: Exception) {
                toast(act, "Location sharing failed: ${e.message}")
                stopLocShare(prefs)
            }
        }
    }

    private fun writeLocFix(f: LocFix) {
        val out = locOut ?: return
        try {
            val bytes = JSONObject().put("fix", f.toJson()).toString().toByteArray(Charsets.UTF_8)
            synchronized(out) { writeFrame(out, bytes) }
        } catch (e: Exception) {
            try { locSocket?.close() } catch (e2: Exception) { }
            locSocket = null; locOut = null; locSharing = false
        }
    }

    fun stopLocShare(prefs: SharedPreferences) {
        locSharing = false
        try { LocHub.device()?.onProduce = null } catch (e: Exception) { }
        try { LocHub.device()?.stop() } catch (e: Exception) { }
        try { locSocket?.close() } catch (e: Exception) { }
        locSocket = null; locOut = null
        prefs.edit().putBoolean("loc_share", false).apply()
    }

    // ---------------- receive flow ----------------

    private fun startServer(act: Activity, prefs: SharedPreferences, adapter: BluetoothAdapter) {
        if (serverSocket != null) { toast(act, "Already listening"); return }
        thread {
            try {
                val ss = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
                serverSocket = ss
                toast(act, "Listening — now send from your other KoniX")
                while (true) {
                    val s = try { ss.accept() } catch (e: Exception) { break }
                    if (s != null) onAccepted(act, prefs, s)
                }
            } catch (e: Exception) {
                toast(act, "Could not listen: ${e.message}")
            } finally {
                serverSocket = null
            }
        }
    }

    /** The foreground browser, when one is showing (set by
     *  MainActivity.onResume) — dialogs can only run on it. */
    @Volatile var uiHost: Activity? = null

    @Volatile private var pendingSocket: BluetoothSocket? = null
    @Volatile private var pendingInput: DataInputStream? = null
    @Volatile private var pendingHello: JSONObject? = null

    /** The service-owned accept loop (v1.8.21): BtListenService runs
     *  this so receiving works with the browser closed — no more
     *  tapping "Receive" by hand. The manual Receive path above stays
     *  as a fallback and simply reports "Already listening". */
    fun startServer(ctx: Context) {
        if (serverSocket != null) return
        val adapter = try {
            (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (e: Exception) { null } ?: return
        val prefs = ctx.getSharedPreferences("lb_prefs", Context.MODE_PRIVATE)
        thread {
            try {
                val ss = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
                serverSocket = ss
                while (true) {
                    val s = try { ss.accept() } catch (e: Exception) { break }
                    if (s != null) onAccepted(ctx, prefs, s)
                }
            } catch (e: Exception) { }
            serverSocket = null
        }
    }

    /** Accept-loop entry: reads the hello, then hands the live socket
     *  to the foreground browser, or stashes it and brings the
     *  browser forward. */
    private fun onAccepted(ctx: Context, prefs: SharedPreferences, sock: BluetoothSocket) {
        thread {
            try {
                val inp = DataInputStream(sock.inputStream)
                val hello = JSONObject(String(readFrame(inp), Charsets.UTF_8))
                if (!hello.has("hello")) { try { sock.close() } catch (e: Exception) { }; return@thread }
                val host = uiHost
                if (host != null) {
                    continueIncoming(host, prefs, sock, inp, hello)
                } else {
                    pendingSocket = sock; pendingInput = inp; pendingHello = hello
                    try {
                        ctx.startActivity(Intent(ctx, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) {
                        pendingSocket = null; pendingInput = null; pendingHello = null
                        try { sock.close() } catch (e2: Exception) { }
                    }
                }
            } catch (e: Exception) {
                try { sock.close() } catch (e2: Exception) { }
            }
        }
    }

    /** MainActivity.onResume: pick up a transfer that arrived while
     *  the browser was closed. */
    fun takePending(act: Activity, prefs: SharedPreferences) {
        val sock = pendingSocket ?: return
        val inp = pendingInput ?: return
        val hello = pendingHello ?: return
        pendingSocket = null; pendingInput = null; pendingHello = null
        thread { continueIncoming(act, prefs, sock, inp, hello) }
    }

    fun stopServer() {
        try { serverSocket?.close() } catch (e: Exception) { }
        serverSocket = null
        try { pendingSocket?.close() } catch (e: Exception) { }
        pendingSocket = null; pendingInput = null; pendingHello = null
    }

    private fun continueIncoming(act: Activity, prefs: SharedPreferences, sock: BluetoothSocket, inp: DataInputStream, hello: JSONObject) {
        try {
            val out = DataOutputStream(sock.outputStream)
            val kind = hello.optString("kind", "cookies")
            val name = hello.optString("name", "Other device")
            val code = hello.optInt("code", 0)
            val count = hello.optInt("count", 0)
            val accepted = AtomicBoolean(false)
            val latch = CountDownLatch(1)
            act.runOnUiThread {
                try {
                    val b = AlertDialog.Builder(act)
                    if (kind == "loc") {
                        b.setTitle("Receive location stream?")
                            .setMessage("$name wants to stream its live location to this device.\n\nCode: $code\n\n" +
                                "Accept only if the same code shows on the sending device.\n\n" +
                                "While it streams, this browser can use that location (Tools > Location source: Bluetooth).")
                    } else if (kind == "linkcookies") {
                        b.setTitle("Open link from $name?")
                            .setMessage("${hello.optString("title")}\n\nThe sender included this site's cookies, so the page opens already logged in there.\n\nCode: $code\n\n" +
                                "Accept only if the same code shows on the sending device.")
                    } else if (kind == "profile") {
                        b.setTitle("Receive profile?")
                            .setMessage("$name wants to send a full browser profile (settings, bookmarks, scripts, tabs and cookies for $count sites).\n\nCode: $code\n\n" +
                                "Accept only if the same code shows on the sending device.\n\n" +
                                "You will get a separate Import confirmation before anything is applied.")
                    } else if (kind == "link") {
                        b.setTitle("Open link from $name?")
                            .setMessage("${hello.optString("title")}\n\nAccept to open this link here.\n\nCode: $code\n\n" +
                                "Accept only if the same code shows on the sending device.")
                    } else {
                        b.setTitle("Receive cookies?")
                            .setMessage("$name wants to send cookies for $count sites.\n\nCode: $code\n\n" +
                                "Accept only if the same code shows on the sending device.")
                    }
                    b
                        .setPositiveButton("Accept") { _, _ -> accepted.set(true); latch.countDown() }
                        .setNegativeButton("Decline") { _, _ -> latch.countDown() }
                        .setOnCancelListener { latch.countDown() }
                        .show()
                } catch (e: Exception) { latch.countDown() }
            }
            latch.await(60, TimeUnit.SECONDS)
            writeFrame(out, JSONObject().put("accept", accepted.get()).toString().toByteArray(Charsets.UTF_8))
            if (!accepted.get()) return
            if (kind == "loc") {
                LocHub.init(act)
                try {
                while (true) {
                    val pkt = JSONObject(String(readFrame(inp), Charsets.UTF_8))
                    val fo = pkt.optJSONObject("fix") ?: continue
                    val f = LocFix.fromJson(fo, "bluetooth") ?: continue
                    LocHub.bt()?.onStreamFix(f)
                    if (prefs.getBoolean("loc_debug", true)) toast(act, "Location updated")
                    try {
                        prefs.edit().putString("bt_fix", f.toJson().toString())
                            .putLong("bt_fix_at", System.currentTimeMillis()).apply()
                    } catch (e: Exception) { }
                }
                } finally {
                    LocHub.bt()?.onStreamEnd()
                }
            }
            val packet = JSONObject(String(readFrame(inp), Charsets.UTF_8))
            if (kind == "link") {
                val url = packet.optString("link")
                writeFrame(out, JSONObject().put("ack", 1).toString().toByteArray(Charsets.UTF_8))
                if (url.isNotBlank()) {
                    val cb = onLinkReceived
                    if (cb != null) act.runOnUiThread { try { cb(url) } catch (e: Exception) { } }
                    else {
                        prefs.edit().putString("bt_pending_link", url).apply()
                        toast(act, "Link received from $name — open the browser to view it")
                    }
                }
            } else if (kind == "linkcookies") {
                val lcUrl = packet.optString("link")
                val lcSites = packet.optJSONObject("cookies") ?: JSONObject()
                val lcApplied = applyReceived(prefs, lcSites)
                writeFrame(out, JSONObject().put("ack", lcApplied).toString().toByteArray(Charsets.UTF_8))
                if (lcUrl.isNotBlank()) {
                    val cb = onLinkReceived
                    if (cb != null) act.runOnUiThread { try { cb(lcUrl) } catch (e: Exception) { } }
                    else {
                        prefs.edit().putString("bt_pending_link", lcUrl).apply()
                        toast(act, "Link + cookies received from $name — open the browser to view it")
                    }
                }
            } else if (kind == "profile") {
                val json = packet.optString("profile")
                writeFrame(out, JSONObject().put("ack", 1).toString().toByteArray(Charsets.UTF_8))
                if (json.isNotBlank()) {
                    val cb = onProfileReceived
                    if (cb != null) act.runOnUiThread { try { cb(json) } catch (e: Exception) { } }
                    else {
                        prefs.edit().putString("bt_pending_profile", json).apply()
                        toast(act, "Profile received from $name — open the browser to import it")
                    }
                }
            } else {
                val sites = packet.optJSONObject("cookies") ?: JSONObject()
                val applied = applyReceived(prefs, sites)
                writeFrame(out, JSONObject().put("ack", applied).toString().toByteArray(Charsets.UTF_8))
                toast(act, "Received cookies for $applied sites from $name")
            }
        } catch (e: Exception) {
            // A failed or abandoned incoming transfer must never disturb
            // the app — the listener loop simply continues.
        } finally {
            try { sock.close() } catch (e: Exception) { }
        }
    }
}

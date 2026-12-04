package com.konix.lightbrowser

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.webkit.JavascriptInterface
import org.json.JSONObject

/** One location fix, whoever produced it. */
data class LocFix(
    val lat: Double, val lon: Double, val acc: Float,
    val speed: Float, val bearing: Float, val alt: Double,
    val time: Long, val provider: String
) {
    fun toJson(): JSONObject = JSONObject()
        .put("lat", lat).put("lon", lon).put("acc", acc.toDouble())
        .put("speed", speed.toDouble()).put("bearing", bearing.toDouble())
        .put("alt", alt).put("time", time).put("provider", provider)

    companion object {
        fun fromJson(o: JSONObject, provider: String): LocFix? = try {
            LocFix(
                o.getDouble("lat"), o.getDouble("lon"),
                o.optDouble("acc", 30.0).toFloat(),
                o.optDouble("speed", 0.0).toFloat(),
                o.optDouble("bearing", 0.0).toFloat(),
                o.optDouble("alt", 0.0),
                o.optLong("time", System.currentTimeMillis()), provider)
        } catch (e: Exception) { null }
    }
}

/** A source of location fixes (v1.8.23, built to be extended at
 *  Achour's request: live API sources — Supabase, Firebase, Wi-Fi
 *  positioning, ... — will implement this and register in [LocHub];
 *  the WebView shim, the bridge and the Tools UI only ever talk to
 *  the hub, never to a provider directly). */
interface LocProvider {
    val id: String
    fun latest(): LocFix?
    fun start(ctx: Context)
    fun stop()
}

/** Registry + active-source routing for location providers. */
object LocHub {
    private val providers = LinkedHashMap<String, LocProvider>()
    @Volatile var activeSource: String = "device"
    @Volatile var watchActive: Boolean = false
    /** Set by MainActivity: fired when the ACTIVE source gets a fix
     *  and a page watch is registered. */
    @Volatile var onWatchFix: ((LocFix) -> Unit)? = null
    /** Set by MainActivity: fired when the active streamed source
     *  dies, so page watches can be errored + migrated to native. */
    @Volatile var onWatchError: ((Int) -> Unit)? = null
    @Volatile private var initialized = false

    @Synchronized
    fun init(ctx: Context) {
        if (initialized) return
        initialized = true
        val prefs = ctx.getSharedPreferences("lb_prefs", Context.MODE_PRIVATE)
        register(DeviceLocProvider())
        register(BtLocProvider(prefs))
        register(SimLocProvider())
        activeSource = prefs.getString("loc_source", "device") ?: "device"
        if (!providers.containsKey(activeSource)) activeSource = "device"
    }

    fun register(p: LocProvider) { providers[p.id] = p }
    fun ids(): List<String> = providers.keys.toList()
    fun provider(id: String): LocProvider? = providers[id]
    fun device(): DeviceLocProvider? = providers["device"] as? DeviceLocProvider
    fun bt(): BtLocProvider? = providers["bluetooth"] as? BtLocProvider

    fun source(prefs: SharedPreferences): String =
        prefs.getString("loc_source", "device") ?: "device"

    fun sourceLabel(prefs: SharedPreferences): String = when (source(prefs)) {
        "device" -> "Device"
        "bluetooth" -> "Bluetooth"
        "simulator" -> "Simulator"
        else -> source(prefs)
    }

    fun sim(): SimLocProvider? = providers["simulator"] as? SimLocProvider

    /** The simulator ticks only while it is the active source. */
    fun syncProviderState(ctx: Context) {
        try {
            if (activeSource == "simulator") sim()?.start(ctx) else sim()?.stop()
        } catch (e: Exception) { }
    }

    /** The fix the WebView should report right now, or null. For the
     *  "device" source this returns null on purpose: the shim then
     *  falls through to the WebView's native geolocation. */
    fun activeFix(): LocFix? {
        if (activeSource == "device") return null
        return providers[activeSource]?.latest()
    }

    /** Providers call this with every new fix they produce/receive. */
    fun publish(fix: LocFix) {
        if (fix.provider == activeSource && watchActive) {
            try { onWatchFix?.invoke(fix) } catch (e: Exception) { }
        }
    }

    /** The injected geolocation override (Achour's pull design): the
     *  shim answers getCurrentPosition by ASKING the native bridge
     *  (KxLoc.getFix) at call time — nothing is pushed into the page
     *  on a timer. watchPosition registers with the bridge and is
     *  called back only when a new fix actually arrives. When the hub
     *  has no fresh fix, both fall through to the native functions. */
    const val SHIM_JS: String = """
(function(){
  if (window.__kxLocInstalled) return; window.__kxLocInstalled = true;
  if (!window.KxLoc || !navigator.geolocation) return;
  var geo = navigator.geolocation;
  var origGet = geo.getCurrentPosition.bind(geo);
  var origWatch = geo.watchPosition.bind(geo);
  var origClear = geo.clearWatch.bind(geo);
  var watches = {}; var nativeWatches = {}; var nextId = 1;
  // Permissions API (paper section 3): sites such as Maps query the
  // geolocation permission state BEFORE asking. If it never resolves
  // to granted, the site waits forever — so in Bluetooth/simulator
  // mode we answer it ourselves.
  try {
    if (navigator.permissions && navigator.permissions.query) {
      var origQuery = navigator.permissions.query.bind(navigator.permissions);
      navigator.permissions.query = function(desc){
        if (desc && desc.name === 'geolocation') {
          return Promise.resolve({ state: 'granted', name: 'geolocation',
            onchange: null,
            addEventListener: function(){}, removeEventListener: function(){},
            dispatchEvent: function(){ return false; } });
        }
        return origQuery(desc);
      };
    }
  } catch(e){}
  function toPos(f){
    return { coords: { latitude: f.lat, longitude: f.lon, accuracy: f.acc,
      altitude: f.alt ? f.alt : null, altitudeAccuracy: null,
      heading: f.bearing, speed: f.speed }, timestamp: f.time };
  }
  function freshFix(opt){
    try { var s = window.KxLoc.getFix(); if (!s) return null;
      var f = JSON.parse(s); if (!f) return null;
      // Respect maximumAge when the site sets one (paper section 1);
      // 0 means "always fresh" — the 2s stream is fresh by design.
      if (opt && opt.maximumAge && opt.maximumAge > 0) {
        if (Date.now() - f.time > opt.maximumAge) return null;
      }
      return f;
    } catch(e){ return null; }
  }
  geo.getCurrentPosition = function(ok, err, opt){
    var f = freshFix(opt);
    if (f) { if (ok) setTimeout(function(){ ok(toPos(f)); }, 0); }
    else origGet(ok, err, opt);
  };
  geo.watchPosition = function(ok, err, opt){
    var id = nextId++;
    var w = { ok: ok, err: err, opt: opt, nativeId: null, bt: false };
    watches[id] = w;
    // Always register with the bridge: if the stream starts after
    // the page asked, the first fix migrates this watch over.
    try { window.KxLoc.watch(true); } catch(e){}
    var f = freshFix(opt);
    if (f) {
      w.bt = true;
      if (ok) setTimeout(function(){ ok(toPos(f)); }, 0);
    } else {
      startNative(w);
    }
    return id;
  };
  function startNative(w){
    w.nativeId = origWatch(
      function(p){ if (!w.bt && w.ok) w.ok(p); },
      function(e){ if (!w.bt && w.err) w.err(e); }, w.opt);
  }
  geo.clearWatch = function(id){
    var w = watches[id];
    if (w) {
      if (w.nativeId !== null && w.nativeId !== undefined) { try { origClear(w.nativeId); } catch(e){} }
      delete watches[id];
      if (Object.keys(watches).length === 0) { try { window.KxLoc.watch(false); } catch(e){} }
    } else if (nativeWatches[id] !== undefined) {
      origClear(nativeWatches[id]); delete nativeWatches[id];
    }
  };
  window.__kxLocEvent = function(f){
    var p = toPos(f);
    for (var id in watches) {
      var w = watches[id];
      if (!w.bt) {
        w.bt = true;
        if (w.nativeId !== null && w.nativeId !== undefined) { try { origClear(w.nativeId); } catch(e){} w.nativeId = null; }
      }
      try { if (w.ok) w.ok(p); } catch(e){}
    }
  };
  // Stream/source died (native side fires this): BT watches get the
  // spec error and migrate back to native geolocation.
  window.__kxLocError = function(code){
    for (var id in watches) {
      var w = watches[id];
      if (w.bt) {
        w.bt = false;
        try { if (w.err) w.err({ code: code, message: 'streamed location unavailable',
          PERMISSION_DENIED: 1, POSITION_UNAVAILABLE: 2, TIMEOUT: 3 }); } catch(e){}
        try { startNative(w); } catch(e){}
      }
    }
  };
})();
"""
}

/** The page-facing bridge (registered as "KxLoc" only when the
 *  location source is not "device"). Synchronous pull: getFix()
 *  returns the hub's current fix as JSON, "" when none. */
class KxLocBridge {
    @JavascriptInterface
    fun getFix(): String {
        val f = LocHub.activeFix() ?: return ""
        return f.toJson().toString()
    }

    @JavascriptInterface
    fun watch(on: Boolean) {
        LocHub.watchActive = on
    }
}

/** This device's own GPS/network location. Used by the Bluetooth
 *  sender (its fixes are streamed to the other device). */
class DeviceLocProvider : LocProvider {
    override val id: String = "device"
    @Volatile private var fix: LocFix? = null
    private var lm: LocationManager? = null
    private var listener: LocationListener? = null
    /** The Bluetooth sender hooks this to stream every fix. */
    @Volatile var onProduce: ((LocFix) -> Unit)? = null

    override fun latest(): LocFix? = fix

    @SuppressLint("MissingPermission")
    override fun start(ctx: Context) {
        if (lm != null) return
        try {
            val app = ctx.applicationContext
            val m = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val l = object : LocationListener {
                override fun onLocationChanged(loc: Location) {
                    val f = LocFix(
                        loc.latitude, loc.longitude,
                        if (loc.hasAccuracy()) loc.accuracy else 30f,
                        if (loc.hasSpeed()) loc.speed else 0f,
                        if (loc.hasBearing()) loc.bearing else 0f,
                        if (loc.hasAltitude()) loc.altitude else 0.0,
                        loc.time, id)
                    fix = f
                    try { onProduce?.invoke(f) } catch (e: Exception) { }
                    LocHub.publish(f)
                }
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) { }
                override fun onProviderEnabled(provider: String) { }
                override fun onProviderDisabled(provider: String) { }
            }
            lm = m; listener = l
            for (prov in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                try { m.requestLocationUpdates(prov, 1000L, 0f, l) } catch (e: Exception) { }
                try { m.getLastKnownLocation(prov)?.let { l.onLocationChanged(it) } } catch (e: Exception) { }
            }
        } catch (e: Exception) { }
    }

    override fun stop() {
        try { listener?.let { lm?.removeUpdates(it) } } catch (e: Exception) { }
        lm = null; listener = null
    }
}

/** Fixes received over the Bluetooth location stream. Staleness is
 *  judged by RECEIPT time (the two devices' clocks may differ). The
 *  last fix is persisted by BtSync and reloaded here. */
class BtLocProvider(private val prefs: SharedPreferences) : LocProvider {
    override val id: String = "bluetooth"
    @Volatile private var fix: LocFix? = null
    @Volatile private var receivedAt: Long = 0

    override fun latest(): LocFix? {
        if (fix == null) {
            try {
                val raw = prefs.getString("bt_fix", null)
                val at = prefs.getLong("bt_fix_at", 0)
                if (raw != null) {
                    LocFix.fromJson(JSONObject(raw), id)?.let { fix = it; receivedAt = at }
                }
            } catch (e: Exception) { }
        }
        val f = fix ?: return null
        return if (System.currentTimeMillis() - receivedAt <= 30_000) f else null
    }

    fun onStreamFix(f: LocFix) {
        fix = f
        receivedAt = System.currentTimeMillis()
        LocHub.publish(f)
    }

    /** The stream socket closed: if Bluetooth is the active source,
     *  page watches must hear about it (spec error + fall back). */
    fun onStreamEnd() {
        if (LocHub.activeSource == "bluetooth" && LocHub.watchActive) {
            try { LocHub.onWatchError?.invoke(2) } catch (e: Exception) { }
        }
    }

    override fun start(ctx: Context) { /* the stream is driven by BtSync */ }
    override fun stop() { }
}

/** Location simulator (v1.8.25, Achour's debugging tool): while it is
 *  the active source it moves the position every 2 seconds by
 *  alternating 5 m / 10 m steps on a slowly rotating heading, so the
 *  whole injection chain (shim, bridge, Maps) can be exercised on one
 *  device with no GPS and no second device. It starts from the last
 *  Bluetooth fix when one exists, else from Algiers. */
class SimLocProvider : LocProvider {
    override val id: String = "simulator"
    @Volatile private var fix: LocFix? = null
    @Volatile private var running = false
    private var thread: Thread? = null
    private var headingDeg = 0.0
    private var bigStep = false

    override fun latest(): LocFix? = fix

    override fun start(ctx: Context) {
        if (running) return
        running = true
        var base: LocFix? = null
        try {
            val raw = ctx.getSharedPreferences("lb_prefs", Context.MODE_PRIVATE)
                .getString("bt_fix", null)
            if (raw != null) base = LocFix.fromJson(JSONObject(raw), id)
        } catch (e: Exception) { }
        if (base == null) base = LocFix(36.7538, 3.0588, 10f, 0f, 0f, 0.0,
            System.currentTimeMillis(), id)
        val startFix = base.copy(provider = id, acc = 8f,
            time = System.currentTimeMillis())
        fix = startFix
        LocHub.publish(startFix)
        thread = Thread {
            while (running) {
                try { Thread.sleep(2000) } catch (e: Exception) { break }
                if (!running) break
                bigStep = !bigStep
                val step = if (bigStep) 10.0 else 5.0
                headingDeg = (headingDeg + 20.0) % 360.0
                val cur = fix ?: break
                val rad = Math.toRadians(headingDeg)
                val dLat = step * Math.cos(rad) / 111320.0
                val dLon = step * Math.sin(rad) /
                    (111320.0 * Math.cos(Math.toRadians(cur.lat)))
                val nf = LocFix(cur.lat + dLat, cur.lon + dLon, 8f,
                    (step / 2.0).toFloat(), headingDeg.toFloat(), cur.alt,
                    System.currentTimeMillis(), id)
                fix = nf
                LocHub.publish(nf)
            }
        }
        thread?.start()
    }

    override fun stop() {
        running = false
        try { thread?.interrupt() } catch (e: Exception) { }
        thread = null
    }
}

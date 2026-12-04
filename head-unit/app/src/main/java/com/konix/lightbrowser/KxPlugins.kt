package com.konix.lightbrowser

import android.content.Context
import android.content.SharedPreferences
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Plug-in module (v1.7.3): script-registered URL filter rules and an
 * intercept cache, driven from user scripts through the bridge:
 *
 *   kx.filter.block(pattern) / kx.filter.allow(pattern)
 *   kx.cache.serve(pattern, ttlSeconds)
 *
 * Rules live in prefs ("kxfilter" / "kxcache") and are enforced natively
 * in WebViewClient.shouldInterceptRequest — a script can never decide a
 * request synchronously (the callback cannot call back into JS), so
 * scripts REGISTER rules and the native side applies them per request.
 *
 * Pattern matching: "*" matches everything; a pattern equal to a host
 * (or a parent domain of it) matches by host; anything else is a plain
 * substring match on the full URL (so ".png" works as an extension rule).
 *
 * The cache is fetch-through: on a miss the module downloads the file
 * itself (GET only, cookies from the CookieManager, max 2 MB per file,
 * 20 MB total, oldest evicted) and serves it while fresh. Only
 * subresources are intercepted — never the main frame, never POSTs.
 * Loaded on demand: with no rules it costs one prefs read per request.
 */
object KxPlugins {

    private const val MAX_FILE = 2 * 1024 * 1024
    private const val MAX_TOTAL = 20L * 1024 * 1024

    fun matches(pattern: String, url: String, host: String?): Boolean {
        val p = pattern.trim()
        if (p.isEmpty()) return false
        if (p == "*") return true
        if (host != null && (host == p || host.endsWith(".$p"))) return true
        return url.contains(p)
    }

    // ---------- rule storage ----------

    fun filterRules(prefs: SharedPreferences): JSONArray =
        try { JSONArray(prefs.getString("kxfilter", "[]")) } catch (e: Exception) { JSONArray() }

    fun cacheRules(prefs: SharedPreferences): JSONArray =
        try { JSONArray(prefs.getString("kxcache", "[]")) } catch (e: Exception) { JSONArray() }

    fun addFilterRule(prefs: SharedPreferences, type: String, pattern: String) {
        val p = pattern.trim()
        if (p.isEmpty()) return
        val arr = filterRules(prefs)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("t") == type && o.optString("p") == p) return
        }
        arr.put(JSONObject().put("t", type).put("p", p))
        prefs.edit().putString("kxfilter", arr.toString()).apply()
    }

    fun addCacheRule(prefs: SharedPreferences, pattern: String, ttlSec: Long) {
        val p = pattern.trim()
        if (p.isEmpty()) return
        val arr = cacheRules(prefs)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("p") != p) out.put(o)
        }
        out.put(JSONObject().put("p", p).put("ttl", if (ttlSec > 0) ttlSec else 3600))
        prefs.edit().putString("kxcache", out.toString()).apply()
    }

    fun removeFilterRule(prefs: SharedPreferences, index: Int) {
        val arr = filterRules(prefs)
        val out = JSONArray()
        for (i in 0 until arr.length()) if (i != index) out.put(arr.opt(i))
        prefs.edit().putString("kxfilter", out.toString()).apply()
    }

    fun removeCacheRule(prefs: SharedPreferences, index: Int) {
        val arr = cacheRules(prefs)
        val out = JSONArray()
        for (i in 0 until arr.length()) if (i != index) out.put(arr.opt(i))
        prefs.edit().putString("kxcache", out.toString()).apply()
    }

    fun clearAll(prefs: SharedPreferences, ctx: Context) {
        prefs.edit().remove("kxfilter").remove("kxcache").apply()
        try { File(ctx.cacheDir, "kxcache").deleteRecursively() } catch (e: Exception) { }
    }

    // ---------- enforcement (called from shouldInterceptRequest) ----------

    /** True when a block rule matches and no allow rule does. */
    fun isBlocked(prefs: SharedPreferences, url: String, host: String?): Boolean {
        val arr = filterRules(prefs)
        if (arr.length() == 0) return false
        var blocked = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (!matches(o.optString("p"), url, host)) continue
            when (o.optString("t")) {
                "allow" -> return false
                "block" -> blocked = true
            }
        }
        return blocked
    }

    /** Serve a cached (or freshly fetched-through) response for a GET
     *  subresource matching a cache rule, or null to load normally. */
    fun intercept(ctx: Context, prefs: SharedPreferences, r: WebResourceRequest): WebResourceResponse? {
        if (r.isForMainFrame) return null
        if (!"GET".equals(r.method, ignoreCase = true)) return null
        val url = r.url?.toString() ?: return null
        val host = r.url?.host
        val rules = cacheRules(prefs)
        if (rules.length() == 0) return null
        var ttl = -1L
        for (i in 0 until rules.length()) {
            val o = rules.optJSONObject(i) ?: continue
            if (matches(o.optString("p"), url, host)) { ttl = o.optLong("ttl", 3600); break }
        }
        if (ttl < 0) return null
        val dir = File(ctx.cacheDir, "kxcache")
        try { dir.mkdirs() } catch (e: Exception) { return null }
        val key = sha256(url)
        val body = File(dir, key)
        val meta = File(dir, "$key.meta")
        if (body.isFile && meta.isFile) {
            try {
                val lines = meta.readLines()
                val ts = lines.getOrNull(2)?.toLongOrNull() ?: 0L
                if (System.currentTimeMillis() - ts < ttl * 1000) {
                    return WebResourceResponse(
                        lines.getOrNull(0)?.ifBlank { null } ?: "application/octet-stream",
                        lines.getOrNull(1)?.ifBlank { null },
                        FileInputStream(body))
                }
            } catch (e: Exception) { /* fall through to a fresh fetch */ }
        }
        return fetchThrough(url, r, dir, body, meta)
    }

    private fun fetchThrough(url: String, r: WebResourceRequest, dir: File, body: File, meta: File): WebResourceResponse? {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.instanceFollowRedirects = true
            try {
                r.requestHeaders?.forEach { (k, v) ->
                    if (!k.equals("Cookie", ignoreCase = true)) {
                        try { conn.setRequestProperty(k, v) } catch (e: Exception) { }
                    }
                }
            } catch (e: Exception) { }
            try {
                CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
            } catch (e: Exception) { }
            if (conn.responseCode !in 200..299) return null
            val bytes = readCapped(conn) ?: return null
            val ct = conn.contentType ?: "application/octet-stream"
            val mime = ct.substringBefore(';').trim().ifBlank { "application/octet-stream" }
            val enc = if (mime.startsWith("text/") || mime.contains("javascript") ||
                mime.contains("json") || mime.contains("css") || mime.contains("svg")) "UTF-8" else ""
            try {
                body.writeBytes(bytes)
                meta.writeText(mime + "\n" + enc + "\n" + System.currentTimeMillis())
                trim(dir)
            } catch (e: Exception) { /* serving matters more than storing */ }
            WebResourceResponse(mime, enc.ifBlank { null }, ByteArrayInputStream(bytes))
        } catch (e: Exception) { null }
    }

    private fun readCapped(conn: HttpURLConnection): ByteArray? {
        conn.inputStream.use { input ->
            val buf = ByteArrayOutputStream()
            val b = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = input.read(b)
                if (n <= 0) break
                total += n
                if (total > MAX_FILE) return null
                buf.write(b, 0, n)
            }
            return buf.toByteArray()
        }
    }

    private fun trim(dir: File) {
        try {
            val files = dir.listFiles()?.filter { !it.name.endsWith(".meta") } ?: return
            var total = files.sumOf { it.length() }
            if (total <= MAX_TOTAL) return
            for (f in files.sortedBy { it.lastModified() }) {
                if (total <= MAX_TOTAL) break
                total -= f.length()
                f.delete()
                File(dir, f.name + ".meta").delete()
            }
        } catch (e: Exception) { }
    }

    private fun sha256(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in d) sb.append(String.format("%02x", b))
        return sb.toString()
    }
}

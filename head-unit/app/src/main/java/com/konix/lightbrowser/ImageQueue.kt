package com.konix.lightbrowser

import android.content.Context
import android.content.SharedPreferences
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Image loading queue (v1.8.9, Achour's pick — plug-in module).
 *
 *  A page that fires off dozens of photos at once slams the network,
 *  the decoder and the CPU of a 2 GB head unit simultaneously. This
 *  module funnels image sub-resources through a small gate: at most
 *  `limit` image downloads run concurrently; the rest wait their turn
 *  inside shouldInterceptRequest (a background thread — blocking it
 *  is safe) and proceed as earlier images finish. Bytes STREAM through
 *  (nothing is buffered in RAM), request headers and page cookies are
 *  forwarded, and any failure returns null so the WebView falls back
 *  to loading the image itself. Zero cost while disabled: the object
 *  is only touched when the pref is on. */
object ImageQueue {

    const val DEFAULT_LIMIT = 4
    private const val ACQUIRE_TIMEOUT_S = 30L
    private const val PAUSE_CAP_MS = 8000L

    @Volatile private var gate = Semaphore(DEFAULT_LIMIT, true)

    @Volatile var limit: Int = DEFAULT_LIMIT
        private set

    /** Change the concurrency limit (v1.8.12, parametric at Achour's
     *  request). In-flight downloads keep — and release — the gate
     *  they started with; new downloads use the new gate. */
    fun setLimit(n: Int) {
        val v = n.coerceIn(1, 16)
        synchronized(this) {
            if (v != limit) { limit = v; gate = Semaphore(v, true) }
        }
    }

    // Priority pause (v1.8.12, Achour's spec): while a page's HTML /
    // CSS / JS are still downloading, images wait. The WebView gives
    // no per-file completion events for resources it fetches itself,
    // so the signal is the page lifecycle itself — onPageStarted /
    // onPageFinished, which is the browser's own "the page and its
    // critical resources are done" marker. A hard cap releases the
    // images anyway if a page never finishes.
    private val pauseLock = Object()
    private val loadingPages = java.util.concurrent.atomic.AtomicInteger(0)

    fun pageStarted() { loadingPages.incrementAndGet() }

    fun pageFinished() {
        loadingPages.updateAndGet { if (it > 0) it - 1 else 0 }
        synchronized(pauseLock) { pauseLock.notifyAll() }
    }

    private fun awaitPageIdle() {
        if (loadingPages.get() <= 0) return
        val deadline = System.currentTimeMillis() + PAUSE_CAP_MS
        synchronized(pauseLock) {
            while (loadingPages.get() > 0) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                try { pauseLock.wait(left) } catch (e: InterruptedException) { break }
            }
        }
    }

    // Live counters (v1.8.11) so the user can SEE the queue working:
    // shown in the Tools menu item label.
    private val servedCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val waitingCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val peakCount = java.util.concurrent.atomic.AtomicInteger(0)

    fun status(): String =
        "${servedCount.get()} served · ${activeCount.get()} active · " +
        "${waitingCount.get()} waiting · peak ${peakCount.get()}"

    fun enabled(prefs: SharedPreferences): Boolean = prefs.getBoolean("imgq_on", true)

    private val IMAGE_EXT = listOf(
        ".jpg", ".jpeg", ".png", ".gif", ".webp", ".avif", ".bmp", ".svg", ".ico", ".jfif"
    )

    fun looksLikeImage(r: WebResourceRequest, url: String): Boolean {
        val accept = r.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value
        if (accept != null && accept.contains("image/")) return true
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return IMAGE_EXT.any { path.endsWith(it) }
    }

    /** Fetch the image through the queue, or null to let the WebView
     *  load it normally (not an image, queue full for too long, or any
     *  network failure — the fallback is always the safe path). */
    fun fetch(ctx: Context, r: WebResourceRequest, ua: String?): WebResourceResponse? {
        val url = r.url?.toString() ?: return null
        if (!url.startsWith("http")) return null
        if (r.method != null && r.method != "GET") return null
        if (!looksLikeImage(r, url)) return null
        var acquired = false
        var stream: FilterInputStream? = null
        val g = gate // the gate this download starts with (see setLimit)
        return try {
            awaitPageIdle()
            waitingCount.incrementAndGet()
            try {
                acquired = g.tryAcquire(ACQUIRE_TIMEOUT_S, TimeUnit.SECONDS)
            } finally {
                waitingCount.decrementAndGet()
            }
            if (!acquired) return null
            val now = activeCount.incrementAndGet()
            peakCount.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 20000
                instanceFollowRedirects = true
                r.requestHeaders?.forEach { (k, v) ->
                    // Cookie is re-set from the CookieManager below so
                    // the freshest page cookies are used.
                    if (!k.equals("Cookie", ignoreCase = true))
                        setRequestProperty(k, v)
                }
                if (getRequestProperty("User-Agent") == null && ua != null)
                    setRequestProperty("User-Agent", ua)
                CookieManager.getInstance().getCookie(url)
                    ?.let { setRequestProperty("Cookie", it) }
            }
            val code = conn.responseCode
            val rawType = conn.contentType ?: mimeFromUrl(url)
            val mime = rawType.substringBefore(';').trim().ifEmpty { "image/*" }
            val charset = rawType.substringAfter("charset=", "").trim()
                .takeIf { it.isNotEmpty() && !mime.startsWith("image/") }
            val headers = HashMap<String, String>()
            for ((k, v) in conn.headerFields) {
                if (k != null && v != null && v.isNotEmpty()) headers[k] = v[0]
            }
            val body: InputStream = if (code in 200..299) conn.inputStream else conn.errorStream
                ?: conn.inputStream
            val closedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
            val releasing = object : FilterInputStream(body) {
                override fun close() {
                    // Guarded: close() may be called more than once,
                    // but the permit and the active counter must be
                    // released exactly once.
                    if (!closedOnce.compareAndSet(false, true)) return
                    try { super.close() } catch (e: Exception) { }
                    try { conn.disconnect() } catch (e: Exception) { }
                    activeCount.decrementAndGet()
                    g.release()
                }
            }
            stream = releasing
            val resp = WebResourceResponse(mime, charset, releasing)
            val reason = conn.responseMessage?.takeIf {
                it.isNotBlank() && it.all { c -> c.code in 32..126 }
            } ?: reasonFor(code)
            resp.setStatusCodeAndReasonPhrase(code, reason)
            resp.setResponseHeaders(headers)
            acquired = false // the stream owns the permit from here
            servedCount.incrementAndGet()
            resp
        } catch (e: Exception) {
            // If the stream was created, closing it releases the permit
            // and the counter; otherwise release both directly. Never
            // both twice (a double release would inflate the gate).
            if (stream != null) {
                try { stream?.close() } catch (e2: Exception) { }
            } else if (acquired) {
                activeCount.decrementAndGet()
                g.release()
            }
            null
        }
    }

    private fun mimeFromUrl(url: String): String {
        val p = url.substringBefore('?').lowercase()
        return when {
            p.endsWith(".jpg") || p.endsWith(".jpeg") || p.endsWith(".jfif") -> "image/jpeg"
            p.endsWith(".png") -> "image/png"
            p.endsWith(".gif") -> "image/gif"
            p.endsWith(".webp") -> "image/webp"
            p.endsWith(".avif") -> "image/avif"
            p.endsWith(".svg") -> "image/svg+xml"
            p.endsWith(".bmp") -> "image/bmp"
            p.endsWith(".ico") -> "image/x-icon"
            else -> "image/*"
        }
    }

    private fun reasonFor(code: Int): String = when (code) {
        200 -> "OK"; 201 -> "Created"; 204 -> "No Content"
        301 -> "Moved Permanently"; 302 -> "Found"; 304 -> "Not Modified"
        307 -> "Temporary Redirect"; 308 -> "Permanent Redirect"
        400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"
        404 -> "Not Found"; 410 -> "Gone"; 500 -> "Internal Server Error"
        502 -> "Bad Gateway"; 503 -> "Service Unavailable"
        else -> "Status"
    }
}

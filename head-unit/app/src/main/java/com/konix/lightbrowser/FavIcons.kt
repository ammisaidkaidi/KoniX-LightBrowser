package com.konix.lightbrowser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Website icons for the most-visited grid (v1.8.35) — a plug-in:
 * nothing here runs until the URL editor opens.
 *
 * Source: Google's favicon service (www.google.com/s2/favicons),
 * which returns a PNG for a domain at a requested size. Results are
 * cached in memory and on disk (filesDir/favicons/<host>.png), so
 * each site is fetched at most once, ever. The service answers with
 * a tiny generic globe for domains it doesn't know — identified
 * by content hash and treated as "no icon", so the caller keeps
 * its first-letter fallback. A definitively-failed fetch is
 * remembered for the session so the grid never hammers the
 * network.
 */
object FavIcons {
    private val mem = HashMap<String, Bitmap>()
    private val failed = HashSet<String>()
    private val main = Handler(Looper.getMainLooper())

    private fun file(ctx: Context, host: String): File {
        val dir = File(ctx.filesDir, "favicons")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, host.replace(Regex("[^A-Za-z0-9.-]"), "_") + ".png")
    }

    /** Icon already in memory or on disk, or null. Never networks. */
    fun cached(ctx: Context, host: String): Bitmap? {
        mem[host]?.let { return it }
        val f = file(ctx, host)
        if (f.exists()) {
            try {
                val bmp = BitmapFactory.decodeFile(f.absolutePath)
                if (bmp != null) { mem[host] = bmp; return bmp }
            } catch (e: Exception) { /* a corrupt cache file just refetches */ }
        }
        return null
    }

    /** Cache a site's icon ahead of time (v1.8.36 visit-time
     *  warming): a no-op when the icon is already cached or known to
     *  be missing, so the grid finds icons ready-saved. */
    fun warm(ctx: Context, host: String) {
        if (mem.containsKey(host) || failed.contains(host)) return
        if (cached(ctx, host) != null) return
        fetch(ctx, host) { }
    }

    // Google's generic globe (returned for domains it doesn't
    // know), identified by content hash — measured from the live
    // service. A REAL favicon of the same 16px size must not be
    // rejected, which the old ">= 32px or nothing" rule did — one
    // of the two reasons grid logos never appeared (v1.8.50).
    private const val GLOBE_MD5 = "b8a0bf372c762e966cc99ede8682bc71"

    private fun md5(bytes: ByteArray): String = try {
        java.security.MessageDigest.getInstance("MD5").digest(bytes)
            .joinToString("") { "%02x".format(it) }
    } catch (e: Exception) { "" }

    /** Fetch in the background; the callback runs on the main thread
     *  with the icon, or null when the site has none we can use.
     *  Sources, in order: Google's favicon service (any real size,
     *  generic globe excluded), the site's apple-touch-icon, then
     *  its favicon.ico. A host is remembered as failed for the
     *  session only when a server actually answered — a dead
     *  network must not blacklist every site until the next launch. */
    fun fetch(ctx: Context, host: String, onReady: (Bitmap?) -> Unit) {
        if (failed.contains(host)) { onReady(null); return }
        val appCtx = ctx.applicationContext
        Thread {
            var responded = false
            fun grab(urlStr: String, minW: Int, rejectGlobe: Boolean): Bitmap? {
                try {
                    val conn = URL(urlStr).openConnection() as HttpURLConnection
                    conn.connectTimeout = 6000
                    conn.readTimeout = 6000
                    conn.instanceFollowRedirects = true
                    conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13)")
                    val code = conn.responseCode
                    responded = true
                    if (code in 200..299) {
                        conn.inputStream.use { input ->
                            val bytes = input.readBytes()
                            if (rejectGlobe && md5(bytes) == GLOBE_MD5) return null
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null && bmp.width >= minW) {
                                try { file(appCtx, host).writeBytes(bytes) } catch (e: Exception) { }
                                return bmp
                            }
                        }
                    }
                    conn.disconnect()
                } catch (e: Exception) { }
                return null
            }
            var result = grab("https://www.google.com/s2/favicons?domain=$host&sz=128", 16, rejectGlobe = true)
            if (result == null) result = grab("https://$host/apple-touch-icon.png", 32, rejectGlobe = false)
            if (result == null) result = grab("https://$host/favicon.ico", 16, rejectGlobe = false)
            if (result != null) mem[host] = result!! else if (responded) failed.add(host)
            val r = result
            main.post { onReady(r) }
        }.start()
    }

    /** The icon clipped to a circle at the requested pixel size. */
    fun circle(bmp: Bitmap, size: Int): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val clip = Path()
        clip.addCircle(size / 2f, size / 2f, size / 2f, Path.Direction.CW)
        c.clipPath(clip)
        c.drawBitmap(bmp, null, android.graphics.RectF(0f, 0f, size.toFloat(), size.toFloat()),
            android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or
                android.graphics.Paint.FILTER_BITMAP_FLAG))
        return out
    }
}

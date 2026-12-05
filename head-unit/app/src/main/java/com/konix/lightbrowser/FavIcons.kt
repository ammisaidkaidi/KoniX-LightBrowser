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
 * a tiny generic globe for domains it doesn't know — anything under
 * 32px wide is treated as "no icon" and the caller keeps its
 * first-letter fallback. A failed fetch is remembered for the
 * session so the grid never hammers the network.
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

    /** Fetch in the background; the callback runs on the main thread
     *  with the icon, or null when the site has none we can use. */
    fun fetch(ctx: Context, host: String, onReady: (Bitmap?) -> Unit) {
        if (failed.contains(host)) { onReady(null); return }
        val appCtx = ctx.applicationContext
        Thread {
            var result: Bitmap? = null
            try {
                val url = URL("https://www.google.com/s2/favicons?domain=$host&sz=128")
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13)")
                conn.inputStream.use { input ->
                    val bytes = input.readBytes()
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp != null && bmp.width >= 32) {
                        try { file(appCtx, host).writeBytes(bytes) } catch (e: Exception) { }
                        result = bmp
                    }
                }
                conn.disconnect()
            } catch (e: Exception) { result = null }
            if (result != null) mem[host] = result!! else failed.add(host)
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

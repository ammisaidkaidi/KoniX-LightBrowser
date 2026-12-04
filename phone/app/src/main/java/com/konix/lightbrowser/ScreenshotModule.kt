package com.konix.lightbrowser

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.webkit.WebView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * PLUG-IN MODULE (v1.6.0): page screenshot.
 * Kept out of the core on purpose: it allocates a full-screen bitmap
 * (~5 MB at 1920x720), so it is loaded and run ONLY when the user taps
 * "Screenshot"; the bitmap is recycled immediately after saving.
 * Zero cost at startup and while browsing.
 */
object ScreenshotModule {

    fun capture(activity: Activity, web: WebView) {
        var bmp: Bitmap? = null
        try {
            val w = web.width
            val h = web.height
            if (w <= 0 || h <= 0) {
                Toast.makeText(activity, "Page is not ready for a screenshot", Toast.LENGTH_SHORT).show()
                return
            }
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            web.draw(Canvas(bmp))
            val dir = DownloadManager.downloadDir(activity)
            val name = "konix_shot_" +
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".png"
            val f = File(dir, name)
            FileOutputStream(f).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
            Toast.makeText(activity, "Screenshot saved: ${f.absolutePath}", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(activity, "Screenshot failed", Toast.LENGTH_SHORT).show()
        } finally {
            try { bmp?.recycle() } catch (e: Exception) { }
        }
    }
}

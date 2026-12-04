package com.konix.lightbrowser

import android.app.Activity
import android.content.Context
import android.print.PrintManager
import android.webkit.WebView
import android.widget.Toast

/**
 * PLUG-IN MODULE (v1.6.0): save page as PDF.
 * Rendering is done by the system print spooler, not by this app, and the
 * module runs only when the user taps "Save page as PDF" — zero cost at
 * startup and while browsing.
 */
object PdfModule {

    fun print(activity: Activity, web: WebView) {
        try {
            val pm = activity.getSystemService(Context.PRINT_SERVICE) as PrintManager
            val job = web.title?.takeIf { it.isNotBlank() } ?: "KoniX page"
            pm.print(job, web.createPrintDocumentAdapter(job), null)
            Toast.makeText(activity, "Choose \"Save as PDF\" in the print dialog", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(activity, "Printing is not available on this device", Toast.LENGTH_SHORT).show()
        }
    }
}

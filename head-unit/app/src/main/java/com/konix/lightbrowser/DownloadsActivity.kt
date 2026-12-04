package com.konix.lightbrowser

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.*
import java.io.File

/**
 * Downloads screen (v1.2, extended in v1.3): live list of multi-connection
 * downloads with per-file progress, speed, pause/resume and cancel. Polls
 * the engine twice a second — cheap enough for a 2GB head unit.
 * v1.3 adds: download-folder chooser, Open button for finished files
 * (via FilesProvider), and keep-screen-on while anything is downloading.
 */
class DownloadsActivity : Activity() {
    private lateinit var list: LinearLayout
    private lateinit var emptyLabel: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val lastBytes = HashMap<String, Long>()
    private val speeds = HashMap<String, Double>()
    private var lastTick = System.currentTimeMillis()

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 700)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DownloadManager.restore(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0B0D"))
            setPadding(kxPad(16), kxPad(12), kxPad(16), kxPad(12))
        }
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(TextView(this).apply {
            text = "Downloads"; textSize = 24f; setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        titleRow.addView(Button(this).apply {
            text = "Close"; textSize = 18f
            konixBtn(this)
            layoutParams = LinearLayout.LayoutParams(kxDp(150), kxDp(64))
            setOnClickListener { finish() }
        })
        root.addView(titleRow)
        val folderRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        folderRow.addView(TextView(this).apply {
            text = "Saved to: ${DownloadManager.downloadDir(this@DownloadsActivity).absolutePath}"
            textSize = 14f; setTextColor(Color.GRAY)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        folderRow.addView(Button(this).apply {
            text = "Folder"; textSize = 15f
            konixBtn(this)
            layoutParams = LinearLayout.LayoutParams(kxDp(170), kxDp(56))
            setOnClickListener { chooseFolder() }
        })
        root.addView(folderRow)
        emptyLabel = TextView(this).apply {
            text = "No downloads yet. Long-press a link or tap a download link in a page."
            textSize = 18f; setTextColor(Color.LTGRAY); setPadding(0, kxPad(24), 0, 0)
        }
        root.addView(emptyLabel)
        val scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        root.addView(scroll)
        setContentView(root)
    }

    override fun onResume() { super.onResume(); handler.post(ticker) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(ticker) }

    private fun chooseFolder() {
        val cands = DownloadManager.folderCandidates(this)
        if (cands.isEmpty()) { Toast.makeText(this, "No writable folder found", Toast.LENGTH_SHORT).show(); return }
        val current = DownloadManager.downloadDir(this).absolutePath
        val labels = cands.map { it.absolutePath + if (it.absolutePath == current) "  (current)" else "" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Download folder")
            .setItems(labels) { _, which ->
                DownloadManager.setDownloadDir(this, cands[which])
                Toast.makeText(this, "New downloads go to: ${cands[which].absolutePath}", Toast.LENGTH_LONG).show()
                recreate()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openFile(f: File) {
        try {
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(FilesProvider.uriFor(f), mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(Intent.createChooser(intent, "Open ${f.name}"))
        } catch (e: Exception) {
            Toast.makeText(this, "No app can open this file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun fmtSize(b: Long): String = when {
        b < 0 -> "?"
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "%.0f KB".format(b / 1024.0)
        b < 1024 * 1024 * 1024 -> "%.1f MB".format(b / (1024.0 * 1024))
        else -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
    }

    private fun refresh() {
        val now = System.currentTimeMillis()
        val dt = (now - lastTick) / 1000.0
        lastTick = now
        val ts = DownloadManager.tasks
        // keep the screen on while anything is actively downloading
        val anyRunning = ts.any { it.state == DownloadManager.State.RUNNING }
        if (anyRunning) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        emptyLabel.visibility = if (ts.isEmpty()) TextView.VISIBLE else TextView.GONE
        list.removeAllViews()
        for (t in ts) {
            val done = t.downloaded.get()
            if (dt > 0) {
                val prev = lastBytes[t.fileName]
                if (prev != null) {
                    val inst = (done - prev) / dt
                    val old = speeds[t.fileName] ?: 0.0
                    speeds[t.fileName] = if (old == 0.0) inst else old * 0.6 + inst * 0.4
                }
                lastBytes[t.fileName] = done
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#1E1E22"))
                setPadding(kxPad(14), kxPad(10), kxPad(14), kxPad(10))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kxPad(10) }
            }
            card.addView(TextView(this).apply {
                text = t.fileName; textSize = 19f; setTextColor(Color.WHITE); isSingleLine = true
            })
            card.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = if (t.total > 0) (done * 1000 / t.total).toInt() else 0
                layoutParams = LinearLayout.LayoutParams(-1, kxDp(14)).apply { topMargin = kxPad(6); bottomMargin = kxPad(6) }
            })
            val status = when (t.state) {
                DownloadManager.State.RUNNING -> {
                    val sp = speeds[t.fileName] ?: 0.0
                    val eta = if (sp > 0 && t.total > 0) " · ~${((t.total - done) / sp).toInt()}s left" else ""
                    "Downloading · ${t.pct()}% · ${fmtSize(done)} / ${fmtSize(t.total)} · ${fmtSize(sp.toLong())}/s · ${t.connectionsUsed} connections$eta"
                }
                DownloadManager.State.QUEUED -> "Waiting…"
                DownloadManager.State.PAUSED -> "Paused · ${t.pct()}% · ${fmtSize(done)} / ${fmtSize(t.total)}"
                DownloadManager.State.DONE -> "Done · ${fmtSize(if (t.total > 0) t.total else done)}"
                DownloadManager.State.ERROR -> "Failed: ${t.error ?: ""} · ${t.pct()}% — tap Resume to retry"
                DownloadManager.State.CANCELED -> "Canceled"
            }
            card.addView(TextView(this).apply { text = status; textSize = 16f; setTextColor(Color.LTGRAY) })
            if (t.state != DownloadManager.State.DONE) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val toggle = Button(this).apply {
                    textSize = 17f
                    konixBtn(this)
                    layoutParams = LinearLayout.LayoutParams(0, kxDp(60), 1f).apply { marginEnd = kxPad(8) }
                    text = when (t.state) {
                        DownloadManager.State.RUNNING, DownloadManager.State.QUEUED -> "Pause"
                        else -> "Resume"
                    }
                    setOnClickListener {
                        if (t.state == DownloadManager.State.RUNNING || t.state == DownloadManager.State.QUEUED)
                            DownloadManager.pause(t) else { DownloadManager.resume(t); DownloadService.ensure(this@DownloadsActivity) }
                        refresh()
                    }
                }
                val cancel = Button(this).apply {
                    text = "Cancel"; textSize = 17f
                    konixBtn(this)
                    layoutParams = LinearLayout.LayoutParams(0, kxDp(60), 1f)
                    setOnClickListener { DownloadManager.cancel(t); refresh() }
                }
                row.addView(toggle); row.addView(cancel)
                card.addView(row)
            } else {
                val f = t.doneFile ?: t.finalFile.takeIf { it.exists() }
                if (f != null) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = kxPad(6) }
                    }
                    row.addView(Button(this).apply {
                        text = "Open file"; textSize = 17f
                        konixBtn(this)
                        layoutParams = LinearLayout.LayoutParams(0, kxDp(60), 1f).apply { marginEnd = kxPad(8) }
                        setOnClickListener { openFile(f) }
                    })
                    // External player for media files (v1.7.1).
                    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: ""
                    if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                        row.addView(Button(this).apply {
                            text = "Play externally"; textSize = 17f
                            konixBtn(this)
                            layoutParams = LinearLayout.LayoutParams(0, kxDp(60), 1f)
                            setOnClickListener { openFile(f) }
                        })
                    }
                    card.addView(row)
                }
            }
            list.addView(card)
        }
    }
}

package com.konix.lightbrowser

import android.app.ActivityManager
import android.content.Context
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Multi-connection download engine (v1.2) — built for slow links + weak head units.
 *
 * - Segmented downloads: one file is split into up to 8 byte ranges fetched in
 *   parallel (HTTP Range), the same trick that makes desktop download managers fast.
 * - Falls back to a single stream when the server does not support ranges.
 * - Pause / resume / crash-resume: segment progress is kept in a small state file
 *   next to the partial download, so an interrupted download continues where it
 *   stopped instead of starting over.
 * - At most 2 files download at once (queue) — more would thrash a 2GB unit's
 *   storage and RAM without making anything faster.
 * - No external libraries: plain HttpURLConnection, tiny memory footprint.
 */
object DownloadManager {
    enum class State { QUEUED, RUNNING, PAUSED, DONE, ERROR, CANCELED }

    private const val MAX_CONNECTIONS = 8
    private const val MIN_SEGMENT = 1024L * 1024L       // don't split below ~1MB slices
    private const val MAX_PARALLEL_FILES = 2
    private const val BUFFER = 128 * 1024

    // v1.3: connection count adapts to the device's memory class (weak units
    // get fewer parallel connections so they don't thrash), and the user can
    // pick a different download folder (public Download, SD/USB volume...).
    @Volatile var maxConnections: Int = MAX_CONNECTIONS
    @Volatile var customDir: File? = null
    /** v1.7.0: completion hook for the KoniX Bridge events ("done" / "error"). */
    @Volatile var eventListener: ((String, Task) -> Unit)? = null
    @Volatile private var configured = false

    fun configure(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            maxConnections = when {
                am.memoryClass >= 256 -> 8
                am.memoryClass >= 192 -> 6
                am.memoryClass >= 128 -> 5
                am.memoryClass >= 96 -> 4
                else -> 3
            }
        } catch (e: Exception) { /* keep default */ }
        try {
            val p = ctx.getSharedPreferences("lb_prefs", Context.MODE_PRIVATE).getString("dl_dir", null)
            if (p != null) {
                val f = File(p)
                if (f.exists() || f.mkdirs()) customDir = f
            }
        } catch (e: Exception) { /* default folder */ }
        configured = true
    }

    /** Real, File-writable folder choices (the engine writes with RandomAccessFile). */
    fun folderCandidates(ctx: Context): List<File> {
        if (!configured) configure(ctx)
        val out = LinkedHashSet<File>()
        out.add(downloadDir(ctx))
        try { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)?.let { out.add(it) } } catch (e: Exception) {}
        try {
            ctx.getExternalFilesDirs(null)?.forEach { d ->
                if (d != null) {
                    var root: File? = d
                    repeat(4) { root = root?.parentFile }
                    if (root != null) out.add(File(root, "Download"))
                }
            }
        } catch (e: Exception) {}
        return out.filter { it.exists() || it.mkdirs() || it.parentFile?.canWrite() == true }
    }

    fun setDownloadDir(ctx: Context, f: File) {
        try { f.mkdirs() } catch (e: Exception) {}
        customDir = f
        ctx.getSharedPreferences("lb_prefs", Context.MODE_PRIVATE).edit().putString("dl_dir", f.absolutePath).apply()
    }

    class Task(
        val url: String,
        val fileName: String,
        val dir: File,
        val cookie: String?,
        val userAgent: String?
    ) {
        @Volatile var state: State = State.QUEUED
        @Volatile var total: Long = -1
        @Volatile var error: String? = null
        @Volatile var connectionsUsed: Int = 1
        @Volatile var doneFile: File? = null
        // each segment: [start, endInclusive (-1 = to EOF), downloadedBytes]
        val segments = mutableListOf<LongArray>()
        val downloaded = AtomicLong(0)
        val partFile: File get() = File(dir, "$fileName.part")
        val stateFile: File get() = File(dir, "$fileName.konixdl")
        val finalFile: File get() = File(dir, fileName)
        fun pct(): Int = if (total > 0) (downloaded.get() * 100 / total).toInt() else 0
    }

    val tasks = CopyOnWriteArrayList<Task>()
    @Volatile private var restored = false

    fun downloadDir(ctx: Context): File {
        customDir?.let { if (!it.exists()) it.mkdirs(); return it }
        val d = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(ctx.filesDir, "Download")
        if (!d.exists()) d.mkdirs()
        return d
    }

    fun enqueue(ctx: Context, url: String, fileName: String, cookie: String?, userAgent: String?): Task {
        restore(ctx)
        val t = Task(url, sanitize(fileName), downloadDir(ctx), cookie, userAgent)
        tasks.add(t)
        pump()
        return t
    }

    /** Recreate paused tasks from leftover state files (app was killed mid-download). */
    fun restore(ctx: Context) {
        if (restored) return
        restored = true
        configure(ctx)
        val dir = downloadDir(ctx)
        dir.listFiles { f -> f.name.endsWith(".konixdl") }?.forEach { sf ->
            try {
                val j = JSONObject(sf.readText())
                val name = j.getString("file")
                if (tasks.any { it.fileName == name }) return@forEach
                val t = Task(j.getString("url"), name, dir, null, null)
                t.total = j.optLong("total", -1)
                val segs = j.getJSONArray("segs")
                var sum = 0L
                for (i in 0 until segs.length()) {
                    val a = segs.getJSONArray(i)
                    val s = longArrayOf(a.getLong(0), a.getLong(1), a.getLong(2))
                    t.segments.add(s); sum += s[2]
                }
                t.downloaded.set(sum)
                t.state = State.PAUSED
                tasks.add(t)
            } catch (e: Exception) { /* corrupt state file: ignore */ }
        }
    }

    fun pause(t: Task) {
        if (t.state == State.RUNNING || t.state == State.QUEUED) {
            t.state = State.PAUSED
            saveState(t)
        }
    }

    fun resume(t: Task) {
        if (t.state == State.PAUSED || t.state == State.ERROR) {
            t.state = State.QUEUED
            t.error = null
            pump()
        }
    }

    fun cancel(t: Task) {
        t.state = State.CANCELED
        Thread {
            Thread.sleep(300) // let workers notice and close their files
            try { t.partFile.delete() } catch (e: Exception) {}
            try { t.stateFile.delete() } catch (e: Exception) {}
            tasks.remove(t)
            pump()
        }.start()
    }

    private fun pump() {
        val running = tasks.count { it.state == State.RUNNING }
        if (running >= MAX_PARALLEL_FILES) return
        val next = tasks.firstOrNull { it.state == State.QUEUED } ?: return
        next.state = State.RUNNING
        Thread { runTask(next) }.start()
    }

    private fun openConn(t: Task): HttpURLConnection {
        val c = URL(t.url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        c.connectTimeout = 15000
        c.readTimeout = 30000
        if (t.userAgent != null) c.setRequestProperty("User-Agent", t.userAgent)
        if (t.cookie != null) c.setRequestProperty("Cookie", t.cookie)
        return c
    }

    private fun runTask(t: Task) {
        try {
            if (t.segments.isEmpty()) {
                if (!probe(t)) { fail(t, "cannot reach server"); return }
                buildSegments(t)
                // preallocate so segment writers can seek freely
                if (t.total > 0) {
                    val raf = RandomAccessFile(t.partFile, "rw"); raf.setLength(t.total); raf.close()
                }
            }
            t.connectionsUsed = t.segments.size
            saveState(t)
            // periodic state save while running (crash-resume)
            val saver = Thread {
                while (t.state == State.RUNNING) {
                    try { Thread.sleep(3000) } catch (e: Exception) { break }
                    if (t.state == State.RUNNING) saveState(t)
                }
            }
            saver.isDaemon = true; saver.start()
            val workers = t.segments.map { seg -> Thread { runSegment(t, seg) } }
            workers.forEach { it.start() }
            workers.forEach { it.join() }
            if (t.state == State.RUNNING) {
                val complete = t.segments.all { it[1] < 0 || it[2] >= it[1] - it[0] + 1 }
                if (complete) finish(t) else if (t.state == State.RUNNING) fail(t, "incomplete")
            }
            if (t.state == State.PAUSED || t.state == State.ERROR) saveState(t)
        } catch (e: Exception) {
            if (t.state == State.RUNNING) fail(t, e.message ?: "error")
        } finally {
            pump()
        }
    }

    /** Returns true if we know how to proceed; fills t.total and range support. */
    private fun probe(t: Task): Boolean {
        val conn = openConn(t)
        conn.setRequestProperty("Range", "bytes=0-0")
        val code = conn.responseCode
        var ok = false
        if (code == HttpURLConnection.HTTP_PARTIAL) {
            val cr = conn.getHeaderField("Content-Range") // bytes 0-0/12345
            val tot = cr?.substringAfter('/')?.toLongOrNull()
            if (tot != null && tot > 0) { t.total = tot; ok = true }
        } else if (code == HttpURLConnection.HTTP_OK) {
            t.total = conn.contentLengthLong
            ok = true // single-stream (server ignored Range)
            t.segments.add(longArrayOf(0, if (t.total > 0) t.total - 1 else -1, 0))
        }
        try { conn.inputStream.close() } catch (e: Exception) {}
        conn.disconnect()
        return ok
    }

    private fun buildSegments(t: Task) {
        if (t.segments.isNotEmpty()) return // probe already made the single segment
        val total = t.total
        if (total <= 0) { t.segments.add(longArrayOf(0, -1, 0)); return }
        val n = minOf(maxConnections.toLong(), maxOf(1L, total / MIN_SEGMENT)).toInt()
        if (n <= 1) { t.segments.add(longArrayOf(0, total - 1, 0)); return }
        val segSize = total / n
        for (i in 0 until n) {
            val start = i * segSize
            val end = if (i == n - 1) total - 1 else (i + 1) * segSize - 1
            t.segments.add(longArrayOf(start, end, 0))
        }
    }

    private fun runSegment(t: Task, seg: LongArray) {
        var attempt = 0
        while (t.state == State.RUNNING) {
            val segLen = if (seg[1] >= 0) seg[1] - seg[0] + 1 else -1L
            if (segLen >= 0 && seg[2] >= segLen) return
            try {
                val conn = openConn(t)
                val from = seg[0] + seg[2]
                if (seg[1] >= 0) conn.setRequestProperty("Range", "bytes=$from-${seg[1]}")
                else if (from > 0) conn.setRequestProperty("Range", "bytes=$from-")
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_PARTIAL && code != HttpURLConnection.HTTP_OK) {
                    conn.disconnect(); throw java.io.IOException("HTTP $code")
                }
                if (code == HttpURLConnection.HTTP_OK && seg[2] > 0) {
                    // server ignored our Range: restart this segment from its start
                    t.downloaded.addAndGet(-seg[2]); seg[2] = 0
                }
                val raf = RandomAccessFile(t.partFile, "rw")
                raf.seek(seg[0] + seg[2])
                val input = conn.inputStream
                val buf = ByteArray(BUFFER)
                while (t.state == State.RUNNING) {
                    val n = input.read(buf)
                    if (n == -1) break
                    raf.write(buf, 0, n)
                    seg[2] += n
                    t.downloaded.addAndGet(n.toLong())
                }
                try { raf.close() } catch (e: Exception) {}
                conn.disconnect()
                if (segLen < 0) return // unknown length: EOF = done
                if (seg[2] >= segLen) return
                if (t.state != State.RUNNING) return
                attempt++ // connection dropped mid-segment: retry the remainder
                if (attempt > 6) { fail(t, "connection lost"); return }
                Thread.sleep(500L * attempt)
            } catch (e: Exception) {
                if (t.state != State.RUNNING) return
                attempt++
                if (attempt > 6) { fail(t, e.message ?: "network error"); return }
                try { Thread.sleep(500L * attempt) } catch (ie: Exception) { return }
            }
        }
    }

    private fun finish(t: Task) {
        var target = t.finalFile
        if (target.exists()) {
            val base = t.fileName.substringBeforeLast('.', t.fileName)
            val ext = t.fileName.substringAfterLast('.', "")
            var i = 1
            while (target.exists()) {
                target = File(t.dir, if (ext.isEmpty()) "$base ($i)" else "$base ($i).$ext")
                i++
            }
        }
        try { t.stateFile.delete() } catch (e: Exception) {}
        if (!t.partFile.renameTo(target)) {
            t.partFile.copyTo(target, overwrite = true); t.partFile.delete()
        }
        t.doneFile = target
        t.state = State.DONE
        try { eventListener?.invoke("done", t) } catch (e: Exception) { }
    }

    private fun fail(t: Task, msg: String) {
        if (t.state == State.RUNNING) {
            t.state = State.ERROR
            t.error = msg
            saveState(t)
            try { eventListener?.invoke("error", t) } catch (e: Exception) { }
        }
    }

    private fun saveState(t: Task) {
        try {
            val j = JSONObject()
            j.put("url", t.url); j.put("file", t.fileName); j.put("total", t.total)
            val arr = JSONArray()
            synchronized(t.segments) {
                for (s in t.segments) arr.put(JSONArray().put(s[0]).put(s[1]).put(s[2]))
            }
            j.put("segs", arr)
            t.stateFile.writeText(j.toString())
        } catch (e: Exception) { /* state save is best-effort */ }
    }

    private fun sanitize(name: String): String {
        var n = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        if (n.isEmpty()) n = "download.bin"
        return n
    }
}

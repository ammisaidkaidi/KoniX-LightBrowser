package com.konix.lightbrowser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * v1.3 foreground service: keeps downloads alive after the user leaves the
 * browser (in v1.2 they died with the process). The engine itself is
 * unchanged — this service is only a lifecycle shell: it holds a wake lock
 * and a progress notification while any task is RUNNING/QUEUED, then stops
 * itself when the queue drains.
 */
class DownloadService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var alive = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm?.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        }
        startForeground(NOTIF_ID, buildNotification("Download starting…"))
        try {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "konix:downloads")
            wakeLock?.setReferenceCounted(false)
            wakeLock?.acquire(4 * 60 * 60 * 1000L) // hard cap 4h, released on stop
        } catch (e: Exception) { /* wake lock is best-effort */ }
        alive = true
        Thread {
            while (alive) {
                try { Thread.sleep(1000) } catch (e: Exception) { break }
                if (!alive) break
                val active = DownloadManager.tasks.filter {
                    it.state == DownloadManager.State.RUNNING || it.state == DownloadManager.State.QUEUED
                }
                if (active.isEmpty()) {
                    stopSelf()
                    break
                }
                val t = active.firstOrNull { it.state == DownloadManager.State.RUNNING }
                val text = if (t != null) "${t.fileName} · ${t.pct()}%" else "${active.size} queued"
                try { nm?.notify(NOTIF_ID, buildNotification(text)) } catch (e: Exception) {}
            }
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        alive = false
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) {}
        super.onDestroy()
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, DownloadsActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
                else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("KoniX Light Browser")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val NOTIF_ID = 42

        /** Start the service if any download is active. Safe to call often. */
        fun ensure(ctx: Context) {
            val active = DownloadManager.tasks.any {
                it.state == DownloadManager.State.RUNNING || it.state == DownloadManager.State.QUEUED
            }
            if (!active) return
            try {
                val i = Intent(ctx, DownloadService::class.java)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (e: Exception) { /* e.g. background-start limits: downloads still run in-process */ }
        }
    }
}

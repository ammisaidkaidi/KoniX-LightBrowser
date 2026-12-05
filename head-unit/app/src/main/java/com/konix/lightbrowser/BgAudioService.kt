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

/**
 * Background audio keeper (v1.8.53, Achour's pick 3): a minimal
 * foreground service whose only job is to keep the process alive
 * while the browser is in the background, so the active page's
 * audio keeps playing. Started from MainActivity.onPause when the
 * Tools toggle (pref bg_audio) is ON, stopped on resume. It plays
 * nothing itself and holds no player — the page in the WebView is
 * the player; this service is the reason Android doesn't kill it.
 *
 * v1.8.55 CRASH FIX: the first version built its notification
 * (channel, PendingIntent, host lookup) inside one big try/catch
 * in onStartCommand, with startForeground() at the END of it. When
 * anything in that block threw on the head unit, startForeground
 * was never reached, the exception was swallowed — and the system
 * killed the app with ForegroundServiceDidNotStartInTimeException
 * (his crash log, 2026-12-05 19:48). Now startForeground() runs
 * FIRST, in onCreate, with a minimal notification that cannot
 * fail; onStartCommand only upgrades the text and takes the
 * locks, each in its own try/catch.
 *
 * Honest limit: a page whose player checks page visibility can
 * still stop on its own — no app-side trick prevents that.
 */
class BgAudioService : Service() {

    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private fun makeNotification(text: String): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL, "Background audio", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
            else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder
            .setContentTitle("KoniX Light Browser")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_speakerphone)
            .setContentIntent(open)
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        // The startForegroundService contract: this call must happen
        // promptly and must not depend on anything that can throw.
        try {
            startForeground(4253, makeNotification("Background audio"))
        } catch (e: Exception) {
            // Last-resort: a bare notification, no channel work, no
            // PendingIntent — startForeground must still be reached.
            try {
                @Suppress("DEPRECATION")
                val bare = Notification.Builder(this)
                    .setContentTitle("KoniX Light Browser")
                    .setContentText("Background audio")
                    .setSmallIcon(android.R.drawable.stat_sys_speakerphone)
                    .build()
                startForeground(4253, bare)
            } catch (e2: Exception) { }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Upgrade the notification with the site's name (best effort;
        // the service is already foreground from onCreate).
        try {
            val host = intent?.getStringExtra("url")?.let {
                try { android.net.Uri.parse(it).host } catch (e: Exception) { null }
            }
            startForeground(4253, makeNotification(
                "Background audio" + if (host != null) " — $host" else ""))
        } catch (e: Exception) { }
        // Layer B (v1.8.54): with the screen off the CPU and the
        // Wi-Fi radio sleep — a partial wake lock and a wifi lock
        // are what keep the stream decoding and flowing. Both are
        // released when the service stops (on return to the app).
        try {
            if (wakeLock == null) {
                val pm = getSystemService(android.os.PowerManager::class.java)
                wakeLock = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "konix:bg-audio")
            }
            if (wakeLock?.isHeld != true) wakeLock?.acquire()
        } catch (e: Exception) { }
        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                @Suppress("DEPRECATION")
                wifiLock = wm?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL, "konix:bg-audio")
            }
            if (wifiLock?.isHeld != true) wifiLock?.acquire()
        } catch (e: Exception) { }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) { }
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (e: Exception) { }
        wakeLock = null
        wifiLock = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "konix_bg_audio"

        fun start(ctx: Context, url: String?) {
            val i = Intent(ctx, BgAudioService::class.java).putExtra("url", url)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, BgAudioService::class.java))
        }
    }
}

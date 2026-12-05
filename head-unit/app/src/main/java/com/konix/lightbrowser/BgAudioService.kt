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
 * audio keeps playing. It plays nothing itself and holds no
 * player — the page in the WebView is the player; this service
 * is the reason Android doesn't kill it.
 *
 * Lifecycle (v1.8.56 — read this before touching it):
 *  - v1.8.53 started the service from MainActivity.onPause. On
 *    Achour's head unit that crashed the app:
 *    ForegroundServiceDidNotStartInTimeException (his crash logs,
 *    2026-12-05 19:48 and 19:53) — the unit suspends/freezes the
 *    process at backgrounding faster than the service can promote
 *    itself, and the wake lock that would prevent the suspend is
 *    held by the very service that never got to run.
 *  - v1.8.55's fix (startForeground first in onCreate) was NOT
 *    enough — the same crash recurred, proving the promotion
 *    itself never happens in time when started at backgrounding.
 *  - v1.8.56: the service is started ONLY while the app is
 *    unambiguously foreground (when the toggle is turned ON, and
 *    from onResume while the toggle is ON) and then RUNS for as
 *    long as the toggle stays ON. onPause never starts it — it
 *    only sends ACTION_HOLD to the already-running service so it
 *    takes its wake/wifi locks; onResume sends ACTION_RELEASE.
 *    If the service is somehow not running at onPause, nothing is
 *    started — background audio just doesn't engage that once.
 *  Price, stated plainly: while the toggle is ON there is a
 *  small persistent notification. That is the cost of the keeper
 *  already running before the screen goes off.
 *
 * startForeground() still runs FIRST in onCreate (v1.8.55), with
 * a bare-notification fallback, so the promotion contract holds
 * even on the foreground starts.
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
        running = true
        // The startForegroundService contract: this call must happen
        // promptly and must not depend on anything that can throw.
        try {
            startForeground(4253, makeNotification("Background audio"))
        } catch (e: Exception) {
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

    private fun acquireLocks() {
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
    }

    private fun dropLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) { }
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (e: Exception) { }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RELEASE -> dropLocks()
            else -> {
                // A start (foreground) or ACTION_HOLD (backgrounding):
                // refresh the notification text and take the locks.
                // A foreground start is followed immediately by an
                // ACTION_RELEASE from MainActivity, so the locks are
                // only ever held while the app is actually away.
                try {
                    val host = intent?.getStringExtra("url")?.let {
                        try { android.net.Uri.parse(it).host } catch (e: Exception) { null }
                    }
                    startForeground(4253, makeNotification(
                        "Background audio" + if (host != null) " — $host" else ""))
                } catch (e: Exception) { }
                acquireLocks()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        dropLocks()
        wakeLock = null
        wifiLock = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "konix_bg_audio"
        private const val ACTION_HOLD = "com.konix.lightbrowser.bgaudio.HOLD"
        private const val ACTION_RELEASE = "com.konix.lightbrowser.bgaudio.RELEASE"

        /** True while the service instance exists. MainActivity
         *  checks this before sending HOLD — it never starts the
         *  service from a backgrounding path (v1.8.56). */
        @Volatile var running: Boolean = false
            private set

        /** Foreground-only start (toggle ON / onResume). */
        fun start(ctx: Context, url: String?) {
            val i = Intent(ctx, BgAudioService::class.java).putExtra("url", url)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        /** Sent from onPause: the running keeper takes its locks.
         *  Plain startService — delivering an intent to an already
         *  running foreground service is not a new service start. */
        fun holdLocks(ctx: Context, url: String?) {
            try {
                ctx.startService(Intent(ctx, BgAudioService::class.java)
                    .setAction(ACTION_HOLD).putExtra("url", url))
            } catch (e: Exception) { }
        }

        /** Sent from onResume / right after a foreground start:
         *  the keeper stays alive but drops its locks. */
        fun releaseLocks(ctx: Context) {
            try {
                ctx.startService(Intent(ctx, BgAudioService::class.java)
                    .setAction(ACTION_RELEASE))
            } catch (e: Exception) { }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, BgAudioService::class.java))
        }
    }
}

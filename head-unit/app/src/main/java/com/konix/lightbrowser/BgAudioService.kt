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
 * Honest limit: a page whose player checks page visibility can
 * still stop on its own — no app-side trick prevents that.
 */
class BgAudioService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(NotificationManager::class.java)
                nm?.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Background audio", NotificationManager.IMPORTANCE_LOW))
            }
            val open = PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val host = intent?.getStringExtra("url")?.let {
                try { android.net.Uri.parse(it).host } catch (e: Exception) { null }
            }
            val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
                else @Suppress("DEPRECATION") Notification.Builder(this)
            val notif = builder
                .setContentTitle("KoniX Light Browser")
                .setContentText("Background audio" + if (host != null) " — $host" else "")
                .setSmallIcon(android.R.drawable.stat_sys_speakerphone)
                .setContentIntent(open)
                .build()
            startForeground(4253, notif)
        } catch (e: Exception) { }
        return START_NOT_STICKY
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

package com.konix.lightbrowser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/** Always-on Bluetooth receiving (v1.8.21, Achour's request).
 *
 *  Until now the RFCOMM server only ran after tapping "Receive" in
 *  the sync dialog, so cookies and links could arrive only while
 *  someone had started it by hand. This foreground service owns the
 *  accept loop instead: it starts on app launch and after boot, and
 *  keeps listening with the browser closed. When a transfer arrives,
 *  BtSync either hands it to the foreground browser or brings the
 *  browser forward — the accept dialog with the 4-digit code still
 *  runs in the activity. Tools > "Bluetooth receiving" (pref
 *  bt_listen, default ON) stops it. */
class BtListenService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            val notif: Notification = if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(NotificationManager::class.java)
                nm?.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Bluetooth receiving", NotificationManager.IMPORTANCE_MIN))
                Notification.Builder(this, CHANNEL)
                    .setContentTitle("KoniX Light Browser")
                    .setContentText("Bluetooth receiving on")
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
                    .setContentTitle("KoniX Light Browser")
                    .setContentText("Bluetooth receiving on")
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .build()
            }
            startForeground(4249, notif)
        } catch (e: Exception) { }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        BtSync.startServer(this)
        return START_STICKY
    }

    override fun onDestroy() {
        BtSync.stopServer()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "kx_bt_listen"

        /** Start or stop the service to match the bt_listen pref. */
        fun sync(ctx: Context) {
            val on = ctx.getSharedPreferences("lb_prefs", Context.MODE_PRIVATE)
                .getBoolean("bt_listen", true)
            try {
                val i = Intent(ctx, BtListenService::class.java)
                if (on) {
                    if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i)
                    else ctx.startService(i)
                } else {
                    ctx.stopService(i)
                }
            } catch (e: Exception) { }
        }
    }
}

/** Starts the listening service after a reboot (the pref is honoured;
 *  app launch also re-syncs, so a missed boot start self-heals). */
class BtBootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) BtListenService.sync(ctx)
    }
}

package com.konix.lightbrowser

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.concurrent.thread

/**
 * "Send me to nearby devices" (v1.8.46, Achour's spec): when the
 * setting is ON, the app checks on launch and every 5 minutes for
 * nearby Bluetooth devices. A device whose address was NEVER seen
 * before gets sent the app's own APK — once, ever; the address is
 * marked seen before the attempt, so failures are not retried.
 *
 * Transport is the standard OBEX Object Push profile (the service
 * every Android phone offers) with a hand-rolled OBEX client over
 * RFCOMM, because the receiving device does not have KoniX yet and
 * cannot speak the app's own BtSync channel. The RECEIVING device
 * still shows its system "accept file" prompt — Android gives no
 * way around that; a decline simply fails the push.
 *
 * On-demand only: nothing runs unless the setting is ON.
 */
object ApkSharer {

    private val OPP_UUID = UUID.fromString("00001105-0000-1000-8000-00805F9B34FB")
    private const val PREF_ON = "share_apk_nearby"
    private const val PREF_SEEN = "apk_share_seen"

    @Volatile private var busy = false

    fun hasPerms(act: Activity): Boolean {
        return if (Build.VERSION.SDK_INT >= 31) {
            act.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                act.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            act.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                act.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    /** One check: paired devices first, then a discovery pass.
     *  No-op unless the setting is ON and Bluetooth is usable. */
    fun maybeShare(act: Activity, prefs: SharedPreferences) {
        if (busy) return
        if (!prefs.getBoolean(PREF_ON, false)) return
        val adapter = try {
            (act.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (e: Exception) { null } ?: return
        if (!adapter.isEnabled) return
        busy = true
        val appCtx = act.applicationContext
        thread(name = "ApkSharer") {
            try { runCheck(appCtx, prefs, adapter) } catch (e: Exception) { }
            busy = false
        }
    }

    private fun runCheck(ctx: Context, prefs: SharedPreferences, adapter: BluetoothAdapter) {
        val seen = (prefs.getStringSet(PREF_SEEN, emptySet()) ?: emptySet()).toHashSet()
        val targets = ArrayList<BluetoothDevice>()
        fun consider(d: BluetoothDevice?) {
            if (d == null) return
            val addr = try { d.address } catch (e: Exception) { null } ?: return
            if (addr !in seen && targets.none { it.address == addr }) targets.add(d)
        }
        // Paired devices (they may not be discoverable right now).
        try { adapter.bondedDevices?.forEach { consider(it) } } catch (e: Exception) { }
        // Unpaired devices: a discovery pass (~12 s).
        if (hasDiscoveryPerm(ctx)) {
            val found = ArrayList<BluetoothDevice>()
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    if (intent?.action == BluetoothDevice.ACTION_FOUND) {
                        val d = if (Build.VERSION.SDK_INT >= 33)
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        else @Suppress("DEPRECATION") intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                        synchronized(found) { if (d != null) found.add(d) }
                    }
                }
            }
            try {
                val filter = IntentFilter(BluetoothDevice.ACTION_FOUND)
                if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                else ctx.registerReceiver(receiver, filter)
                if (adapter.startDiscovery()) {
                    Thread.sleep(13_000)
                }
            } catch (e: Exception) { } finally {
                try { adapter.cancelDiscovery() } catch (e: Exception) { }
                try { ctx.unregisterReceiver(receiver) } catch (e: Exception) { }
            }
            synchronized(found) { found.forEach { consider(it) } }
        }
        // One attempt per new device, ever: mark seen BEFORE sending.
        for (d in targets) {
            seen.add(d.address)
            prefs.edit().putStringSet(PREF_SEEN, seen).apply()
            try { pushApk(ctx, d) } catch (e: Exception) { }
        }
    }

    private fun hasDiscoveryPerm(ctx: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= 31) {
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    // ---------------- OBEX Object Push client ----------------

    private fun pushApk(ctx: Context, device: BluetoothDevice): Boolean {
        val apk = File(ctx.applicationInfo.sourceDir)
        if (!apk.exists() || apk.length() == 0L) return false
        var socket: BluetoothSocket? = null
        try {
            socket = device.createRfcommSocketToServiceRecord(OPP_UUID)
            socket.connect()
            val out = socket.outputStream
            val inp = socket.inputStream
            val serverMax = obexConnect(out, inp) ?: return false
            val ok = obexPutFile(out, inp, apk, "KoniX_LightBrowser.apk",
                "application/vnd.android.package-archive", serverMax)
            try {
                writePacket(out, 0x81, ByteArray(0))
                readResponse(inp)
            } catch (e: Exception) { }
            return ok
        } catch (e: Exception) {
            return false
        } finally {
            try { socket?.close() } catch (e: Exception) { }
        }
    }

    private fun writePacket(out: OutputStream, opcode: Int, payload: ByteArray) {
        val len = payload.size + 3
        out.write(byteArrayOf(opcode.toByte(), (len shr 8).toByte(), len.toByte()))
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    /** Reads one OBEX response packet; returns (code, payload). */
    private fun readResponse(inp: InputStream): Pair<Int, ByteArray>? {
        val head = readFully(inp, 3) ?: return null
        val code = head[0].toInt() and 0xFF
        val len = ((head[1].toInt() and 0xFF) shl 8) or (head[2].toInt() and 0xFF)
        if (len < 3) return null
        val rest = if (len > 3) readFully(inp, len - 3) ?: return null else ByteArray(0)
        return code to rest
    }

    private fun readFully(inp: InputStream, n: Int): ByteArray? {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = inp.read(buf, off, n - off)
            if (r < 0) return null
            off += r
        }
        return buf
    }

    private fun obexConnect(out: OutputStream, inp: InputStream): Int? {
        // CONNECT: version 1.0, no flags, our max packet 8192.
        writePacket(out, 0x80, byteArrayOf(0x10, 0x00, 0x20, 0x00))
        val (code, payload) = readResponse(inp) ?: return null
        if (code != 0xA0 || payload.size < 4) return null
        val serverMax = ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
        return serverMax.coerceIn(1024, 65535)
    }

    private fun headerBytes(id: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 3
        val out = ByteArray(len)
        out[0] = id.toByte()
        out[1] = (len shr 8).toByte()
        out[2] = len.toByte()
        payload.copyInto(out, 3)
        return out
    }

    private fun obexPutFile(out: OutputStream, inp: InputStream, file: File,
                            name: String, type: String, serverMax: Int): Boolean {
        // Name header: UTF-16BE with a null terminator.
        val nameText = name.toByteArray(Charsets.UTF_16BE)
        val namePayload = ByteArray(nameText.size + 2)
        nameText.copyInto(namePayload, 0)
        val nameHeader = headerBytes(0x01, namePayload)
        // Type header: ASCII with a null terminator.
        val typeHeader = headerBytes(0x42, type.toByteArray(Charsets.US_ASCII) + byteArrayOf(0))
        // Length header: 4-byte total (id 0xC3 carries no length field).
        val total = file.length()
        val lengthHeader = byteArrayOf(0xC3.toByte(),
            (total shr 24).toByte(), (total shr 16).toByte(), (total shr 8).toByte(), total.toByte())

        val firstOverhead = 3 + nameHeader.size + typeHeader.size + lengthHeader.size + 3
        var first = true
        val input = file.inputStream()
        try {
            val buf = ByteArray(8192)
            while (true) {
                val capacity = if (first) serverMax - firstOverhead else serverMax - 3 - 3
                if (capacity <= 0) return false
                val chunkSize = minOf(buf.size, capacity)
                val n = input.read(buf, 0, chunkSize)
                if (n < 0) break
                val body = headerBytes(0x48, buf.copyOf(n))
                val payload = if (first) nameHeader + typeHeader + lengthHeader + body else body
                writePacket(out, 0x02, payload)
                first = false
                val (code, _) = readResponse(inp) ?: return false
                if (code != 0x90 && code != 0xA0) return false
                if (n == 0) break
            }
        } finally {
            try { input.close() } catch (e: Exception) { }
        }
        // Final PUT with an empty End-of-Body header.
        writePacket(out, 0x82, headerBytes(0x49, ByteArray(0)))
        val (code, _) = readResponse(inp) ?: return false
        return code == 0xA0
    }
}

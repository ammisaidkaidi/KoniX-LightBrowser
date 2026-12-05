package com.konix.lightbrowser

import android.content.Context
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Named cookie backups (v1.8.45, Achour's spec): snapshots of one
 * site's cookies — or of every known site at once ("global") —
 * saved under a name he chooses and restored by picking from the
 * list. On-demand only: nothing here runs at startup or idle.
 *
 * Android's CookieManager exposes cookies as name=value pairs only
 * (their original attributes are not readable) and cannot
 * enumerate the domains that hold cookies, so a global backup
 * covers every host the browser knows (history + bookmarks +
 * most-visited). Restored cookies are written with a long expiry
 * so they persist, and a restore REPLACES the site's current
 * cookies: names that exist now but not in the backup are expired.
 */
object CookieVault {

    class Backup(val name: String, val at: Long, val global: Boolean,
                 val sites: Map<String, String>)   // host -> "n=v; n=v"

    private fun file(ctx: Context) = File(ctx.filesDir, "cookie_backups.json")

    fun load(ctx: Context): ArrayList<Backup> {
        val out = ArrayList<Backup>()
        try {
            val f = file(ctx)
            if (!f.exists()) return out
            val arr = JSONObject(f.readText()).optJSONArray("backups") ?: return out
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val sitesObj = o.optJSONObject("sites") ?: continue
                val sites = LinkedHashMap<String, String>()
                val keys = sitesObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    sites[k] = sitesObj.optString(k, "")
                }
                out.add(Backup(o.optString("name", "?"), o.optLong("at", 0),
                    o.optBoolean("global", false), sites))
            }
        } catch (e: Exception) { }
        return out
    }

    private fun saveAll(ctx: Context, list: List<Backup>) {
        try {
            val arr = JSONArray()
            for (b in list) {
                val sitesObj = JSONObject()
                for ((h, c) in b.sites) sitesObj.put(h, c)
                arr.put(JSONObject()
                    .put("name", b.name)
                    .put("at", b.at)
                    .put("global", b.global)
                    .put("sites", sitesObj))
            }
            file(ctx).writeText(JSONObject().put("backups", arr).toString())
        } catch (e: Exception) { }
    }

    /** Adds a backup, replacing any existing one with the same
     *  name. Returns true when an old backup was replaced. */
    fun add(ctx: Context, b: Backup): Boolean {
        val list = load(ctx)
        val replaced = list.any { it.name == b.name }
        list.removeAll { it.name == b.name }
        list.add(b)
        saveAll(ctx, list)
        return replaced
    }

    fun delete(ctx: Context, name: String) {
        val list = load(ctx)
        list.removeAll { it.name == name }
        saveAll(ctx, list)
    }

    /** The site's current cookies as a "n=v; n=v" string, or null
     *  when the site has none. */
    fun captureSite(host: String): String? {
        val raw = try {
            CookieManager.getInstance().getCookie("https://$host/")
        } catch (e: Exception) { null }
        return raw?.takeIf { it.isNotBlank() }
    }

    /** Captures every listed host that currently has cookies. */
    fun captureGlobal(hosts: List<String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (h in hosts) captureSite(h)?.let { out[h] = it }
        return out
    }

    private fun parse(cookieStr: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (part in cookieStr.split(';')) {
            val p = part.trim()
            if (p.isEmpty()) continue
            val eq = p.indexOf('=')
            if (eq > 0) out.add(p.substring(0, eq).trim() to p.substring(eq + 1))
            else out.add(p to "")
        }
        return out
    }

    /** Restores a backup as a REPLACE per site; [done] receives
     *  the number of cookies written. */
    fun restore(b: Backup, done: (Int) -> Unit) {
        val cm = CookieManager.getInstance()
        var written = 0
        var pending = 0
        var finished = false
        fun maybeDone() {
            if (pending == 0 && !finished) {
                finished = true
                try { cm.flush() } catch (e: Exception) { }
                done(written)
            }
        }
        for ((host, cookieStr) in b.sites) {
            val url = "https://$host/"
            val backupPairs = parse(cookieStr)
            val backupNames = backupPairs.map { it.first }.toSet()
            val currentNames = parse(cm.getCookie(url) ?: "").map { it.first }.toSet()
            for (name in currentNames - backupNames) {
                pending++
                cm.setCookie(url, "$name=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/") {
                    pending--; maybeDone()
                }
            }
            for ((n, v) in backupPairs) {
                pending++
                cm.setCookie(url, "$n=$v; expires=Sat, 01 Jan 2039 00:00:00 GMT; path=/") { ok ->
                    if (ok == true) written++
                    pending--; maybeDone()
                }
            }
        }
        maybeDone()
    }
}

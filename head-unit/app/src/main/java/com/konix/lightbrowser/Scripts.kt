package com.konix.lightbrowser

import android.content.SharedPreferences
import android.util.Base64

/** One user script for the script manager (v1.4.0).
 *  v1.7.1 adds [trigger]: WHEN the script runs (see Scripts.TRIGGERS).
 *  v1.7.2 adds [source]: the URL the script was imported from (if any),
 *  used by the manager's per-script "Update" check. */
data class UserScript(val name: String, val pattern: String, val enabled: Boolean, val code: String, val trigger: String = "end", val source: String = "")

/**
 * User scripts stored in the "lb" prefs under key "scripts", one per line:
 * name <TAB> pattern <TAB> enabled(0/1) <TAB> Base64(code).
 * Scripts run via evaluateJavascript when a page finishes loading
 * (document-end semantics, like a basic userscript manager).
 */
object Scripts {
    private const val KEY = "scripts"

    /** When a script runs (v1.7.1). "start"/"error" are installed at page
     *  start; the rest are installed when the page finishes loading. */
    val TRIGGERS = listOf(
        "end" to "Document loaded",
        "start" to "Document start (early)",
        "first" to "First visit only (once per site)",
        "click" to "First click on the page",
        "clickall" to "Every click",
        "error" to "When a page error occurs",
        "fetch" to "When the page makes a request (fetch / XHR)"
    )

    fun triggerLabel(t: String): String =
        TRIGGERS.firstOrNull { it.first == t }?.second ?: "Document loaded"

    fun validTrigger(t: String?): String =
        t?.takeIf { v -> TRIGGERS.any { it.first == v } } ?: "end"

    fun load(prefs: SharedPreferences): MutableList<UserScript> {
        val out = mutableListOf<UserScript>()
        val raw = prefs.getString(KEY, "") ?: ""
        for (line in raw.split("\n")) {
            if (line.isBlank()) continue
            val p = line.split("\t")
            if (p.size < 4) continue
            val code = try { String(Base64.decode(p[3], Base64.NO_WRAP), Charsets.UTF_8) } catch (e: Exception) { "" }
            val trigger = p.getOrNull(4)?.takeIf { t -> TRIGGERS.any { it.first == t } } ?: "end"
            val source = p.getOrNull(5) ?: ""
            out.add(UserScript(p[0], p[1], p[2] == "1", code, trigger, source))
        }
        return out
    }

    fun save(prefs: SharedPreferences, list: List<UserScript>) {
        val raw = list.joinToString("\n") { s ->
            val b64 = Base64.encodeToString(s.code.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            "${s.name.replace('\t', ' ')}\t${s.pattern.replace('\t', ' ')}\t${if (s.enabled) "1" else "0"}\t$b64\t${s.trigger}\t${s.source.replace('\t', ' ').replace('\n', ' ')}"
        }
        prefs.edit().putString(KEY, raw).apply()
    }

    /** pattern "*" (or empty) = all sites; pattern containing "/" = substring
     *  of the URL; otherwise a host name, subdomains included. */
    fun matches(pattern: String, url: String, host: String?): Boolean {
        val p = pattern.trim()
        if (p.isEmpty() || p == "*") return true
        if (p.contains("/")) return url.contains(p)
        if (host == null) return false
        return host == p || host.endsWith(".$p")
    }
}

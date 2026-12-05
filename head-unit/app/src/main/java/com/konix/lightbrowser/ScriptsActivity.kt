package com.konix.lightbrowser

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Script manager (v1.4.0): add / edit / enable / delete user scripts.
 * A script has a name, a site pattern ("youtube.com", or "*" for all sites)
 * and JavaScript code, injected by MainActivity when a matching page
 * finishes loading.
 */
class ScriptsActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var listBox: LinearLayout
    private var globalBtn: Button? = null
    private var searchText: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("lb_prefs", MODE_PRIVATE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0B0D"))
            setPadding(kxPad(16), kxPad(16), kxPad(16), kxPad(16))
        }
        root.addView(TextView(this).apply {
            text = "Scripts run automatically when a page finishes loading."
            setTextColor(Color.parseColor("#C7C7CC")); textSize = 15f
        })
        globalBtn = Button(this).apply {
            konixBtn(this)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = kxPad(10); bottomMargin = kxPad(10) }
            setOnClickListener {
                val off = !prefs.getBoolean("scripts_global_off", false)
                prefs.edit().putBoolean("scripts_global_off", off).apply()
                refreshGlobalBtn()
                Toast.makeText(this@ScriptsActivity,
                    if (off) "All scripts OFF" else "All scripts ON", Toast.LENGTH_SHORT).show()
            }
        }
        refreshGlobalBtn()
        root.addView(globalBtn)
        root.addView(Button(this).apply {
            text = "Add script"; konixBtn(this)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kxPad(10) }
            setOnClickListener { editScript(-1) }
        })
        root.addView(Button(this).apply {
            text = "Templates (built-in scripts)"; konixBtn(this)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kxPad(10) }
            setOnClickListener { showTemplates() }
        })
        root.addView(Button(this).apply {
            text = "Bridge permissions"; konixBtn(this)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kxPad(10) }
            setOnClickListener { showBridgePerms() }
        })
        root.addView(Button(this).apply {
            text = "Plugin rules (filters & cache)"; konixBtn(this)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kxPad(10) }
            setOnClickListener { showPluginRules() }
        })
        root.addView(Button(this).apply {
            text = "Exec allowlist (kx.exec)"; konixBtn(this)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kxPad(10) }
            setOnClickListener { showExecAllowlist() }
        })
        root.addView(Button(this).apply {
            text = "Exec log"; konixBtn(this)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kxPad(10) }
            setOnClickListener { showExecLog() }
        })
        val ioRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kxPad(10) }
        }
        ioRow.addView(Button(this).apply {
            text = "Import scripts"; konixBtn(this)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = kxPad(8) }
            setOnClickListener { pickImportFile() }
        })
        ioRow.addView(Button(this).apply {
            text = "Export scripts"; konixBtn(this)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener { exportDialog() }
        })
        root.addView(ioRow)
        root.addView(Button(this).apply {
            text = "Import from URL"; konixBtn(this)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kxPad(10) }
            setOnClickListener { importFromUrl() }
        })
        root.addView(EditText(this).apply {
            hint = "Search scripts (name or site)"
            setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#8E8E93")); textSize = 15f
            setPadding(kxPad(14), kxPad(10), kxPad(14), kxPad(10))
            background = GradientDrawable().apply { setColor(Color.parseColor("#1E1E22")); cornerRadius = 14f }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kxPad(10) }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) {
                    searchText = s?.toString()?.trim()?.lowercase() ?: ""
                    render()
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { }
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { }
            })
        })
        val scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listBox)
        root.addView(scroll)
        setContentView(root)
        render()
    }

    private fun refreshGlobalBtn() {
        globalBtn?.text =
            if (prefs.getBoolean("scripts_global_off", false)) "All scripts: OFF (tap to enable)"
            else "All scripts: ON (tap to disable all)"
    }

    /** Save + auto-backup (v1.7.2): every manager change refreshes
     *  konix_scripts_autobackup.json in the download folder. */
    private fun saveScripts(list: List<UserScript>) {
        Scripts.save(prefs, list)
        try {
            val arr = JSONArray()
            for (s in list) arr.put(scriptJson(s))
            File(DownloadManager.downloadDir(this), "konix_scripts_autobackup.json")
                .writeText(JSONObject().put("scripts", arr).toString(2), Charsets.UTF_8)
        } catch (e: Exception) { /* backup is best-effort */ }
    }

    private fun render() {
        if (!::listBox.isInitialized) return
        listBox.removeAllViews()
        val list = Scripts.load(prefs)
        if (list.isEmpty()) {
            listBox.addView(TextView(this).apply {
                text = "No scripts yet.\n\nExample — hide Shorts shelves on YouTube:\nName: NoShorts\nSite: youtube.com\nCode:\ndocument.querySelectorAll('ytd-rich-shelf-renderer').forEach(e => e.remove())"
                setTextColor(Color.GRAY); setPadding(kxPad(8), kxPad(16), kxPad(8), kxPad(8))
            })
            return
        }
        val visible = list.withIndex().filter { (_, s) ->
            searchText.isEmpty() || s.name.lowercase().contains(searchText) ||
                s.pattern.lowercase().contains(searchText)
        }
        if (visible.isEmpty()) {
            listBox.addView(TextView(this).apply {
                text = "No scripts match \"$searchText\"."
                setTextColor(Color.GRAY); setPadding(kxPad(8), kxPad(16), kxPad(8), kxPad(8))
            })
            return
        }
        for ((idx, s) in visible) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply { setColor(Color.parseColor("#1E1E22")); cornerRadius = 14f }
                setPadding(kxPad(14), kxPad(10), kxPad(14), kxPad(10))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kxPad(10) }
            }
            card.addView(TextView(this).apply {
                text = "${s.name}  —  ${if (s.enabled) "ON" else "OFF"}"
                setTextColor(Color.WHITE); textSize = 16f
            })
            card.addView(TextView(this).apply {
                text = "Site: ${s.pattern}  ·  Run: ${Scripts.triggerLabel(s.trigger)}"
                setTextColor(Color.parseColor("#9A9AA0")); textSize = 14f
            })
            val err = prefs.getString("scripterr_" + s.name, null)
            if (!err.isNullOrBlank()) {
                card.addView(TextView(this).apply {
                    text = "Last error: $err"
                    setTextColor(Color.parseColor("#FF7A6B")); textSize = 13f
                    setPadding(0, kxPad(4), 0, 0)
                })
            }
            fun btnRow(): LinearLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = kxPad(8) }
            }
            fun LinearLayout.smallBtn(label: String, fn: () -> Unit) {
                addView(Button(this@ScriptsActivity).apply {
                    text = label; konixBtn(this); textSize = 13f
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = kxPad(6) }
                    setOnClickListener { fn() }
                })
            }
            val row = btnRow()
            row.smallBtn(if (s.enabled) "Disable" else "Enable") {
                val l = Scripts.load(prefs)
                l[idx] = l[idx].copy(enabled = !l[idx].enabled)
                saveScripts(l); render()
            }
            row.smallBtn("Edit") { editScript(idx) }
            row.smallBtn("Run now") { runNow(s) }
            row.smallBtn("Delete") {
                AlertDialog.Builder(this)
                    .setTitle("Delete \"${s.name}\"?")
                    .setPositiveButton("Delete") { _, _ ->
                        val l = Scripts.load(prefs); l.removeAt(idx); saveScripts(l); render()
                    }
                    .setNegativeButton("Cancel", null).show()
            }
            card.addView(row)
            val row2 = btnRow()
            row2.smallBtn("Up") {
                if (idx > 0) {
                    val l = Scripts.load(prefs)
                    val tmp = l[idx - 1]; l[idx - 1] = l[idx]; l[idx] = tmp
                    saveScripts(l); render()
                }
            }
            row2.smallBtn("Down") {
                val l = Scripts.load(prefs)
                if (idx < l.size - 1) {
                    val tmp = l[idx + 1]; l[idx + 1] = l[idx]; l[idx] = tmp
                    saveScripts(l); render()
                }
            }
            row2.smallBtn("Duplicate") {
                val l = Scripts.load(prefs)
                val names = l.map { it.name.lowercase() }.toHashSet()
                var newName = s.name + " copy"
                var n = 2
                while (!names.add(newName.lowercase())) { newName = s.name + " copy " + n; n++ }
                l.add(idx + 1, s.copy(name = newName))
                saveScripts(l); render()
            }
            row2.smallBtn("Share") { shareScript(s) }
            if (s.source.isNotBlank()) row2.smallBtn("Update") { updateScript(idx) }
            card.addView(row2)
            listBox.addView(card)
        }
    }

    /** Run-now (v1.7.2): MainActivity executes the code on the current page
     *  when the user returns to the browser. */
    private fun runNow(s: UserScript) {
        val b64 = android.util.Base64.encodeToString(s.code.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        prefs.edit().putString("runnow_b64", b64).apply()
        Toast.makeText(this, "Go back to the browser — \"${s.name}\" will run on the current page", Toast.LENGTH_LONG).show()
        finish()
    }

    private fun shareScript(s: UserScript) {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, scriptJs(s))
                putExtra(Intent.EXTRA_SUBJECT, s.name)
            }
            startActivity(Intent.createChooser(send, "Share script"))
        } catch (e: Exception) {
            Toast.makeText(this, "Share failed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showTemplates() {
        val existing = Scripts.load(prefs).map { it.name.lowercase() }.toHashSet()
        val labels = ScriptTemplates.ALL.map { t ->
            t.name + if (existing.contains(t.name.lowercase())) "  (already added)" else ""
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Built-in templates — tap to add")
            .setItems(labels) { _, which ->
                val t = ScriptTemplates.ALL[which]
                val l = Scripts.load(prefs)
                if (l.any { it.name.equals(t.name, ignoreCase = true) }) {
                    Toast.makeText(this, "Already in your scripts", Toast.LENGTH_SHORT).show()
                } else {
                    l.add(t); saveScripts(l); render()
                    Toast.makeText(this, "Added: ${t.name}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /** Download text on a worker thread (scripts are small; cap 1 MB). */
    private fun downloadText(url: String, done: (String?) -> Unit) {
        Thread {
            var text: String? = null
            try {
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 10000; conn.readTimeout = 10000
                conn.setRequestProperty("User-Agent", "KoniX Light Browser")
                conn.inputStream.use { input ->
                    val buf = java.io.ByteArrayOutputStream()
                    val b = ByteArray(64 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(b)
                        if (n <= 0) break
                        total += n
                        if (total > 1024 * 1024) throw IllegalStateException("file too large")
                        buf.write(b, 0, n)
                    }
                    text = buf.toString("UTF-8")
                }
            } catch (e: Exception) { text = null }
            runOnUiThread { done(text) }
        }.start()
    }

    private fun importFromUrl() {
        val input = EditText(this).apply {
            hint = "https://…/script.user.js  or  …/scripts.json"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Import from URL")
            .setView(input)
            .setPositiveButton("Import") { _, _ ->
                val url = input.text.toString().trim()
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    Toast.makeText(this, "That does not look like a URL", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                Toast.makeText(this, "Downloading…", Toast.LENGTH_SHORT).show()
                downloadText(url) { text ->
                    if (text == null) {
                        Toast.makeText(this, "Download failed", Toast.LENGTH_SHORT).show()
                        return@downloadText
                    }
                    val name = try { Uri.parse(url).lastPathSegment } catch (e: Exception) { null }
                        ?.takeIf { it.isNotBlank() } ?: "imported"
                    val added = importScripts(text, name, fromUrl = url)
                    render()
                    Toast.makeText(this,
                        if (added > 0) "Imported +$added scripts" else "Nothing new — already exists",
                        Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Update check (v1.7.2): re-download the script's source and replace
     *  its code/pattern/trigger in place. */
    private fun updateScript(idx: Int) {
        val list = Scripts.load(prefs)
        val cur = list.getOrNull(idx) ?: return
        if (cur.source.isBlank()) return
        Toast.makeText(this, "Checking ${cur.source} …", Toast.LENGTH_SHORT).show()
        downloadText(cur.source) { text ->
            if (text == null) {
                Toast.makeText(this, "Update failed — cannot download", Toast.LENGTH_SHORT).show()
                return@downloadText
            }
            val parsed = parseAnyScript(text, cur.name, cur.source)
            if (parsed == null) {
                Toast.makeText(this, "Update failed — unrecognized format", Toast.LENGTH_SHORT).show()
                return@downloadText
            }
            val l = Scripts.load(prefs)
            if (idx < l.size) {
                l[idx] = l[idx].copy(code = parsed.code, pattern = parsed.pattern,
                    trigger = parsed.trigger, source = cur.source)
                saveScripts(l); render()
                Toast.makeText(this, "Updated: ${cur.name}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun editScript(idx: Int) {
        val list = Scripts.load(prefs)
        val cur = if (idx >= 0) list[idx] else null
        val nameIn = EditText(this).apply { setText(cur?.name ?: ""); hint = "Name" }
        val patIn = EditText(this).apply { setText(cur?.pattern ?: ""); hint = "Site: youtube.com — or * for all sites" }
        var trigger = cur?.trigger ?: "end"
        val trigBtn = Button(this).apply {
            text = "Run: ${Scripts.triggerLabel(trigger)}"; konixBtn(this)
            setOnClickListener {
                val labels = Scripts.TRIGGERS.map { it.second }.toTypedArray()
                AlertDialog.Builder(this@ScriptsActivity)
                    .setTitle("Run this script…")
                    .setItems(labels) { _, w ->
                        trigger = Scripts.TRIGGERS[w].first
                        text = "Run: ${labels[w]}"
                    }
                    .show()
            }
        }
        val codeIn = EditText(this).apply {
            setText(cur?.code ?: ""); hint = "JavaScript code"
            minLines = 6; gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(kxPad(24), kxPad(8), kxPad(24), kxPad(8))
            addView(nameIn); addView(patIn); addView(trigBtn); addView(codeIn)
        }
        AlertDialog.Builder(this)
            .setTitle(if (cur == null) "Add script" else "Edit script")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val s = UserScript(
                    nameIn.text.toString().ifBlank { "Script" },
                    patIn.text.toString().ifBlank { "*" },
                    cur?.enabled ?: true,
                    codeIn.text.toString(),
                    trigger,
                    cur?.source ?: ""
                )
                if (idx >= 0) list[idx] = s else list.add(s)
                // A fresh save clears the stored error for this script.
                prefs.edit().remove("scripterr_" + s.name).apply()
                saveScripts(list); render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** KoniX Bridge (v1.7.0): per-site grants the user gave to scripts
     *  (prefs keys kxgrant_<host>_<capability>). Tap one to revoke it. */
    private fun showBridgePerms() {
        val keys = prefs.all.keys.filter { it.startsWith("kxgrant_") }.sorted()
        if (keys.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Bridge permissions")
                .setMessage("No bridge permissions granted yet.\n\nOn a site with a user script, the page can ask to use native features (downloads, apps, Bluetooth, WiFi, camera, files...). The first time, you grant it per site and per feature — and it is remembered here, where you can revoke it.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val labels = keys.map { it.removePrefix("kxgrant_").replace("_", "  ·  ") }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Bridge permissions — tap to revoke")
            .setItems(labels) { _, which ->
                val key = keys[which]
                AlertDialog.Builder(this)
                    .setTitle("Revoke this permission?")
                    .setMessage(labels[which])
                    .setPositiveButton("Revoke") { _, _ ->
                        prefs.edit().remove(key).apply()
                        showBridgePerms()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNeutralButton("Revoke all") { _, _ ->
                val e = prefs.edit()
                for (k in keys) e.remove(k)
                e.apply()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /** kx.exec allowlist (v1.7.8): the ONLY commands scripts may run via
     *  kx.exec. Stored as newline-joined base names in pref kxexec_allow;
     *  absent pref = DEFAULT_EXEC_ALLOW. Tap a command to remove it. */
    private fun showExecAllowlist() {
        val raw = prefs.getString("kxexec_allow", null)
        val list = (raw?.split('\n')?.map { it.trim() }?.filter { it.isNotBlank() }
            ?: DEFAULT_EXEC_ALLOW).toMutableList()
        fun save() { prefs.edit().putString("kxexec_allow", list.joinToString("\n")).apply() }
        AlertDialog.Builder(this)
            .setTitle("kx.exec allowlist — tap to remove")
            .setItems(list.toTypedArray()) { _, which ->
                val cmd = list[which]
                AlertDialog.Builder(this)
                    .setMessage("Remove '$cmd' from the allowlist?")
                    .setPositiveButton("Remove") { _, _ ->
                        list.removeAt(which); save(); showExecAllowlist()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setPositiveButton("Add") { _, _ ->
                val input = EditText(this).apply { hint = "command name, e.g. ping" }
                AlertDialog.Builder(this)
                    .setTitle("Add command")
                    .setView(input)
                    .setPositiveButton("Add") { _, _ ->
                        val name = input.text.toString().trim().lowercase().substringAfterLast('/')
                        if (name.isNotBlank() && name.all { it.isLetterOrDigit() || it in "_-.+" } && name !in list) {
                            list.add(name); save()
                        }
                        showExecAllowlist()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNeutralButton("Defaults") { _, _ ->
                prefs.edit().remove("kxexec_allow").apply()
                Toast.makeText(this, "Allowlist reset to defaults", Toast.LENGTH_SHORT).show()
                showExecAllowlist()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /** kx.exec audit log (v1.7.8): last 50 runs from pref kxexec_log. */
    private fun showExecLog() {
        val log = prefs.getString("kxexec_log", "") ?: ""
        AlertDialog.Builder(this)
            .setTitle("kx.exec log")
            .setMessage(if (log.isBlank()) "No commands run yet." else log)
            .setNeutralButton("Clear") { _, _ -> prefs.edit().remove("kxexec_log").apply() }
            .setPositiveButton("OK", null)
            .show()
    }

    /** Plugin rules (v1.7.3): the URL filter / cache rules scripts have
     *  registered through kx.filter / kx.cache. Tap one to delete it. */
    private fun showPluginRules() {
        val filters = KxPlugins.filterRules(prefs)
        val caches = KxPlugins.cacheRules(prefs)
        if (filters.length() == 0 && caches.length() == 0) {
            AlertDialog.Builder(this)
                .setTitle("Plugin rules")
                .setMessage("No filter or cache rules yet.\n\nA script can register them, e.g.:\nkx.filter.block('doubleclick.net')\nkx.cache.serve('.png', 86400)")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val labels = mutableListOf<String>()
        val kinds = mutableListOf<Int>() // 0 = filter, 1 = cache
        val idxs = mutableListOf<Int>()
        for (i in 0 until filters.length()) {
            val o = filters.optJSONObject(i) ?: continue
            labels.add((if (o.optString("t") == "allow") "ALLOW  " else "BLOCK  ") + o.optString("p"))
            kinds.add(0); idxs.add(i)
        }
        for (i in 0 until caches.length()) {
            val o = caches.optJSONObject(i) ?: continue
            labels.add("CACHE  " + o.optString("p") + "  (" + o.optLong("ttl", 3600) + "s)")
            kinds.add(1); idxs.add(i)
        }
        AlertDialog.Builder(this)
            .setTitle("Plugin rules — tap to delete")
            .setItems(labels.toTypedArray()) { _, which ->
                if (kinds[which] == 0) KxPlugins.removeFilterRule(prefs, idxs[which])
                else KxPlugins.removeCacheRule(prefs, idxs[which])
                showPluginRules()
            }
            .setNeutralButton("Clear all") { _, _ -> KxPlugins.clearAll(prefs, this) }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------- import / export (v1.7.1) ----------
    // Formats: JSON object {"scripts":[...]}, JSON array [...], and plain
    // .js files (with an optional ==UserScript== header). Import MERGES by
    // script name — existing scripts are never overwritten.
    private fun pickImportFile() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
        }
        try { startActivityForResult(Intent.createChooser(intent, "Choose a scripts file"), REQ_IMPORT) }
        catch (e: Exception) { Toast.makeText(this, "No file manager available", Toast.LENGTH_SHORT).show() }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        var displayName = "imported"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) c.getString(i)?.let { if (it.isNotBlank()) displayName = it }
            }
            val text = contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
            if (text == null) {
                Toast.makeText(this, "Import failed — cannot read the file", Toast.LENGTH_SHORT).show()
                return
            }
            val added = importScripts(text, displayName)
            render()
            Toast.makeText(this,
                if (added > 0) "Imported +$added scripts (duplicates skipped)" else "Nothing new — all scripts already exist",
                Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Import failed — unrecognized format", Toast.LENGTH_SHORT).show()
        }
    }

    /** Parse any supported format into scripts (no saving here). */
    private fun parseAnyScripts(text: String, fileName: String): List<UserScript> {
        val incoming = mutableListOf<UserScript>()
        val t = text.trim()
        fun fromObj(o: JSONObject, fallbackName: String) {
            incoming.add(UserScript(
                o.optString("name", fallbackName), o.optString("pattern", "*"),
                o.optBoolean("enabled", true), o.optString("code", ""),
                Scripts.validTrigger(o.optString("trigger")), o.optString("source", "")))
        }
        fun fromArray(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                fromObj(o, "Script")
            }
        }
        when {
            t.startsWith("[") -> fromArray(JSONArray(t))
            t.startsWith("{") -> {
                val o = JSONObject(t)
                when {
                    o.has("scripts") -> fromArray(o.getJSONArray("scripts"))
                    o.has("code") -> fromObj(o, "Script")
                    else -> { // name -> script map
                        val keys = o.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = o.optJSONObject(k) ?: continue
                            fromObj(v, k)
                        }
                    }
                }
            }
            else -> incoming.add(parseJsFile(text, fileName))
        }
        return incoming
    }

    /** Parse ONE script out of a downloaded file (for update checks):
     *  the entry matching [name], or the only/first one. */
    private fun parseAnyScript(text: String, name: String, sourceUrl: String): UserScript? {
        val all = try { parseAnyScripts(text, name) } catch (e: Exception) { return null }
        if (all.isEmpty()) return null
        return (all.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: all[0])
            .copy(source = sourceUrl)
    }

    private fun importScripts(text: String, fileName: String, fromUrl: String? = null): Int {
        var incoming = parseAnyScripts(text, fileName)
        if (fromUrl != null) {
            incoming = incoming.map { s -> if (s.source.isBlank()) s.copy(source = fromUrl) else s }
        }
        if (incoming.isEmpty()) return 0
        val list = Scripts.load(prefs)
        val seen = list.map { it.name.lowercase() }.toHashSet()
        var added = 0
        for (s in incoming) if (seen.add(s.name.lowercase())) { list.add(s); added++ }
        if (added > 0) saveScripts(list)
        return added
    }

    /** Parse a .js / .user.js file: an optional ==UserScript== header gives
     *  the name and site (@konix-pattern wins, then @match); the rest is code. */
    private fun parseJsFile(text: String, fileName: String): UserScript {
        var name = fileName.substringBeforeLast('.').ifBlank { "Script" }
        var pattern = "*"
        var enabled = true
        var trigger = "end"
        var source = ""
        var code = text
        val start = text.indexOf("==UserScript==")
        val end = text.indexOf("==/UserScript==")
        if (start >= 0 && end > start) {
            val header = text.substring(start, end)
            var konixPattern: String? = null
            var matchPattern: String? = null
            for (line in header.lines()) {
                val l = line.trim().removePrefix("//").trim()
                when {
                    l.startsWith("@name") -> name = l.removePrefix("@name").trim().ifBlank { name }
                    l.startsWith("@konix-pattern") -> konixPattern = l.removePrefix("@konix-pattern").trim()
                    l.startsWith("@konix-enabled") -> enabled = l.removePrefix("@konix-enabled").trim() != "0"
                    l.startsWith("@konix-run") -> trigger = Scripts.validTrigger(l.removePrefix("@konix-run").trim())
                    l.startsWith("@konix-source") -> source = l.removePrefix("@konix-source").trim()
                    l.startsWith("@updateURL") -> if (source.isEmpty()) source = l.removePrefix("@updateURL").trim()
                    l.startsWith("@downloadURL") -> if (source.isEmpty()) source = l.removePrefix("@downloadURL").trim()
                    l.startsWith("@match") -> matchPattern = l.removePrefix("@match").trim()
                }
            }
            pattern = konixPattern ?: matchPattern?.let { matchToPattern(it) } ?: "*"
            code = text.substring(end + "==/UserScript==".length).trimStart('\r', '\n')
        }
        return UserScript(name, pattern, enabled, code, trigger, source)
    }

    // Convert a userscript @match (scheme://host/path form) to our host
    // pattern: the youtube match becomes "youtube.com", the global one "*".
    private fun matchToPattern(m: String): String {
        var s = m.trim()
        if (s == "*") return "*"
        s = s.removePrefix("*://").removePrefix("http://").removePrefix("https://")
        s = s.removePrefix("*.")
        if (s.endsWith("/*")) s = s.dropLast(2)
        if (s == "*" || s.isEmpty()) return "*"
        return s
    }

    private fun exportDialog() {
        val list = Scripts.load(prefs)
        if (list.isEmpty()) {
            Toast.makeText(this, "No scripts to export", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Export ${list.size} scripts — format")
            .setItems(arrayOf(
                "JSON object  { \"scripts\": [...] }",
                "JSON array  [ ... ]",
                "JavaScript files  (.user.js, one per script)"
            )) { _, which -> doExport(which, list) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun doExport(format: Int, list: List<UserScript>) {
        try {
            val dir = DownloadManager.downloadDir(this)
            when (format) {
                0 -> {
                    val arr = JSONArray()
                    for (s in list) arr.put(scriptJson(s))
                    File(dir, "konix_scripts.json").writeText(
                        JSONObject().put("scripts", arr).toString(2), Charsets.UTF_8)
                    Toast.makeText(this, "Saved: ${File(dir, "konix_scripts.json").absolutePath}", Toast.LENGTH_LONG).show()
                }
                1 -> {
                    val arr = JSONArray()
                    for (s in list) arr.put(scriptJson(s))
                    File(dir, "konix_scripts_array.json").writeText(arr.toString(2), Charsets.UTF_8)
                    Toast.makeText(this, "Saved: ${File(dir, "konix_scripts_array.json").absolutePath}", Toast.LENGTH_LONG).show()
                }
                else -> {
                    var n = 0
                    for (s in list) {
                        val safe = s.name.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_')
                            .ifBlank { "script" }
                        File(dir, "$safe.user.js").writeText(scriptJs(s), Charsets.UTF_8)
                        n++
                    }
                    Toast.makeText(this, "Saved $n .user.js files in ${dir.absolutePath}", Toast.LENGTH_LONG).show()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Export failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun scriptJson(s: UserScript): JSONObject = JSONObject()
        .put("name", s.name).put("pattern", s.pattern)
        .put("enabled", s.enabled).put("code", s.code)
        .put("trigger", s.trigger).put("source", s.source)

    private fun scriptJs(s: UserScript): String {
        val match = when {
            s.pattern == "*" || s.pattern.isBlank() -> "*://*/*"
            s.pattern.contains("/") -> s.pattern
            else -> "*://*.${s.pattern}/*"
        }
        return buildString {
            append("// ==UserScript==\n")
            append("// @name           ${s.name}\n")
            append("// @match          $match\n")
            append("// @konix-pattern  ${s.pattern}\n")
            append("// @konix-enabled  ${if (s.enabled) "1" else "0"}\n")
            append("// @konix-run      ${s.trigger}\n")
            if (s.source.isNotBlank()) append("// @konix-source   ${s.source}\n")
            append("// ==/UserScript==\n\n")
            append(s.code)
        }
    }

    companion object { private const val REQ_IMPORT = 4301 }
}

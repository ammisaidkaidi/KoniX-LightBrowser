#!/usr/bin/env python3
"""Regenerate ScriptTemplates.kt from the backup JSONs.
scripts20 + selftest + argdemo keep their flags; the v1.8.6 full-scripts
pack enters the library DISABLED (enable per site in the manager)."""
import json, base64, os

base = os.path.expanduser("~/workspace/lightbrowser")
seen, out = set(), []

def add(path, force_enabled=None):
    data = json.load(open(path, encoding="utf-8"))
    for s in data.get("scripts", []):
        name = s["name"]
        if name in seen: continue
        seen.add(name)
        en = s.get("enabled", True) if force_enabled is None else force_enabled
        out.append((name, s.get("pattern", "*"), bool(en),
                    s.get("trigger", "end"), s["code"]))

add(f"{base}/konix_browser_backup_scripts20.json")
add(f"{base}/konix_browser_backup_selftest.json")
add(f"{base}/konix_browser_backup_argdemo.json")
add(f"{base}/konix_browser_backup_scripts31.json", force_enabled=False)

def esc(x): return x.replace("\\", "\\\\").replace('"', '\\"')
lines = [
    "package com.konix.lightbrowser", "",
    "import android.util.Base64", "",
    "/**",
    " * Built-in script templates: the 20 sample scripts, the bridge",
    " * self-test, the v1.7.3 arg/plugin demos, and the v1.8.6",
    " * full-scripts pack (31 scripts picked from the internet-ideas",
    " * list), offered in the script manager under \"Templates\".",
    " * Code is stored Base64-encoded so no source text can break",
    " * compilation.",
    " */",
    "object ScriptTemplates {",
    "    private fun s(name: String, pattern: String, enabled: Boolean, trigger: String, b64: String): UserScript =",
    "        UserScript(name, pattern, enabled, String(Base64.decode(b64, Base64.NO_WRAP), Charsets.UTF_8), trigger)",
    "    val ALL: List<UserScript> by lazy { listOf(",
]
rows = []
for name, pat, en, trig, code in out:
    b64 = base64.b64encode(code.encode("utf-8")).decode()
    rows.append(f'        s("{esc(name)}", "{esc(pat)}", {"true" if en else "false"}, "{esc(trig)}", "{b64}")')
lines.append(",\n".join(rows))
lines += ["    ) }", "}", ""]
dst = f"{base}/android-app/app/src/main/java/com/konix/lightbrowser/ScriptTemplates.kt"
open(dst, "w", encoding="utf-8").write("\n".join(lines))
print("templates:", len(out), "->", dst)

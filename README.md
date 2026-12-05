# KoniX Light Browser

A lightweight web browser for a 2 GB RAM Android car head unit (arm64, 1920×720),
built on the system Chromium WebView — no bundled engine, so the APK stays ~1.6 MB.
By Achour Brahim.

## Downloads (permanent links — the file name always keeps `.apk`)

- **Head unit — v1.8.36:**
  https://github.com/ammisaidkaidi/KoniX-LightBrowser/releases/download/v1.8.36/KoniX_LightBrowser.apk
- **Phone (Honor X9b, Android 15) — v1.8.13-android15:**
  https://github.com/ammisaidkaidi/KoniX-LightBrowser/releases/download/v1.8.13-android15/KoniX_LightBrowser_Android15.apk

## Highlights

- One tab, quick bar (Home / Maps / Music / Video / Radio), HTML5 fullscreen video
- Landscape overlay chrome: full-screen page, floating bottom bar + left rail,
  blue half-circle handle (tap = bars, long-press = menu) — the page never reflows
- Multi-connection download engine (segmented, pause/resume, crash-resume)
- Script manager: user scripts with triggers, import/export (JSON / .user.js),
  56 built-in templates, per-script error reporting
- KoniX Bridge: a curated `kx.*` JavaScript ↔ native API with tiered per-site
  permissions (apps, Bluetooth, WiFi, camera, files, biometric, allowlisted exec…)
- Image queue: at most 4 image downloads at a time, so heavy pages don't
  overload the unit
- Per-site cookies backup/restore, per-site AdBlock switch, complete
  backup/restore (bookmarks, scripts, cookies, bridge grants, filter rules)

## Layout of this repo

- `head-unit/` — the car build (package `com.konix.lightbrowser`, minSdk 26)
- `phone/` — the Android 15 phone edition (same package and signature,
  versionCode kept at 3 so it can never replace the car build)
- `scripts/` — importable user-script packs and the template generators
- `icon/` — launcher icon assets (shield = current, orbit-globe = previous)
- `docs/` — architecture notes

## Building

Each edition has its own `build.sh` (the head unit also has `build_nor8.sh`,
the no-R8 variant used for the shipped builds). They expect a local Android
toolchain (kotlinc, aapt2/d8, a JDK). Builds are signed with a dedicated
`lightbrowser.jks` keystore, which is **not** in this repo (see `.gitignore`);
the build script creates a fresh one if none is present — note that a fresh
keystore means a different signature, so such builds will not install as
updates over the release APKs above.

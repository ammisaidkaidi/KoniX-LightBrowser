# Architecture & Limits

## What works natively on ESP32-S3 (8MB PSRAM) / ESP32-P4
| Feature | Native | How |
|---|---|---|
| Maps | ✅ Yes | OSM tiles `tile.openstreetmap.org/{z}/{x}/{y}.png`, LVGL image, touch pan |
| Music / Radio | ✅ Yes | HTTP MP3/AAC stream -> ESP8266Audio / esp_codec -> I2S |
| Video (camera / MJPEG) | ✅ Yes | HTTP MJPEG, JPEG decode in HW (S3/P4) |
| Video (MP4/H.264 file) | ⚠️ P4 only | P4 has H.264 decoder; S3: max ~480p MJPEG |
| Simple web (news, wiki) | ✅ Yes | HTTP + lite HTML parser, extract text/links/images |
| YouTube / Google Maps *web* | ❌ No native | Needs full JS engine (100s MB). Use Proxy Mode |
| Spotify / Netflix web | ❌ No | DRM + JS. Use their APIs / proxy audio stream |

## Proxy Mode (solves the JS problem honestly)
ESP32 -> (WiFi) -> Proxy server (Pi / phone / PC running headless Chromium-Lite)
Proxy renders page, sends ESP32 a  JPEG screenshot (quality 60, ~30-80KB) + clickable zones.
ESP32 sends back tap x,y. Feels like browsing, ESP32 does almost no work.
Latency on local WiFi: 300-800ms per page. Video via proxy: proxy extracts direct stream URL when possible, else 5-10 fps screenshot stream — good for maps/news, not for movies. For movies, use direct stream URLs (HLS/MP4) in Video tab.

## Recommended hardware
- Best: **ESP32-P4** dev board + 7" 800x480 touch + I2S DAC — video actually works
- Good: **ESP32-S3** 16MB flash / 8MB PSRAM + 3.5" 480x320 touch — maps/music/radio perfect, video limited
- Avoid: original ESP32 (no PSRAM) — only text web + radio, screen too slow

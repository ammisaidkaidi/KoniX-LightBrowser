from PIL import Image, ImageDraw
import math

SS = 4                      # supersample
W = 1024 * SS
NAVY = (5, 9, 28, 255)
GOLD = (201, 163, 95, 255)

def X(v): return v * SS

img = Image.new("RGBA", (W, W), NAVY)
d = ImageDraw.Draw(img)
cx = cy = X(512)

# --- orbit ring (tilted ellipse on its own layer, rotated, composited) ---
orbit = Image.new("RGBA", (W, W), (0, 0, 0, 0))
od = ImageDraw.Draw(orbit)
a, b = X(445), X(168)
od.ellipse([cx - a, cy - b, cx + a, cy + b], outline=GOLD, width=X(17))
orbit = orbit.rotate(18, resample=Image.BICUBIC, center=(cx, cy))
img.alpha_composite(orbit)
d = ImageDraw.Draw(img)

# --- globe ---
r = X(285)
d.ellipse([cx - r, cy - r, cx + r, cy + r], outline=GOLD, width=X(30))
# meridian ellipse
mw = X(118)
d.ellipse([cx - mw, cy - r, cx + mw, cy + r], outline=GOLD, width=X(15))
# parallels (chords) + equator
for dy in (-128, 0, 128):
    half = math.sqrt(285**2 - dy**2)
    d.line([X(512 - half), X(512 + dy), X(512 + half), X(512 + dy)], fill=GOLD, width=X(15))

# --- satellite dot on the orbit (upper right) ---
t = -0.6
px, py = 512 + 445 * math.cos(t), 512 + 168 * math.sin(t)
ang = math.radians(-18)
dx, dy = px - 512, py - 512
sx = 512 + dx * math.cos(ang) - dy * math.sin(ang)
sy = 512 + dx * math.sin(ang) + dy * math.cos(ang)
sr = X(31)
d.ellipse([X(sx) - sr, X(sy) - sr, X(sx) + sr, X(sy) + sr], fill=GOLD, outline=NAVY, width=X(9))

master = img.resize((1024, 1024), Image.LANCZOS)
master.save("/home/hatch/workspace/lightbrowser/icon/ic_launcher_master.png")
master.resize((512, 512), Image.LANCZOS).save("/home/hatch/workspace/lightbrowser/icon/ic_launcher_preview.png")
for name, size in [("mipmap-mdpi", 48), ("mipmap-hdpi", 72), ("mipmap-xhdpi", 96),
                   ("mipmap-xxhdpi", 144), ("mipmap-xxxhdpi", 192)]:
    out = "/home/hatch/workspace/lightbrowser/android-app/app/src/main/res/%s" % name
    import os; os.makedirs(out, exist_ok=True)
    master.resize((size, size), Image.LANCZOS).save(out + "/ic_launcher.png")
print("icon done")

#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.11"
# dependencies = ["numpy", "pillow"]
# ///
"""Gera, para cada tema pronto (shared/themes.json):
- o fundo do ícone com a TEXTURA do acabamento (couro, tecido, metal escovado, cromo, vidro...) em PNG,
- o primeiro plano vetorial (cursor na cor principal, ondas na cor das teclas),
- o ícone adaptativo e o tema da tela de abertura (splash) com a cor do fundo.

Rode: scripts/gen_theme_icons.py  (usa uv; não instala nada no sistema)."""
import json
import pathlib

import numpy as np
from PIL import Image

root = pathlib.Path(__file__).resolve().parents[1]
res = root / "android/app/src/main/res"
data = json.loads((root / "shared/themes.json").read_text())
themes = data["presets"]
S = 432  # 108 dp em xxxhdpi
DP = S / 108.0


def rgb(h):
    h = h.lstrip("#")
    return np.array([int(h[i:i + 2], 16) for i in (0, 2, 4)], dtype=np.float32) / 255.0


def lum(c):
    def ch(v):
        return v / 12.92 if v <= 0.03928 else ((v + 0.055) / 1.055) ** 2.4
    r, g, b = (ch(float(x)) for x in c)
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


def lerp(a, b, t):
    return a + (b - a) * t


def hexc(c):
    c = np.clip(np.round(np.asarray(c) * 255), 0, 255).astype(int)
    return "#FF%02X%02X%02X" % tuple(c)


rng = np.random.default_rng(7)


def noise(scale_px, seed):
    """Ruído suave: grade aleatória ampliada com bicúbica."""
    r = np.random.default_rng(seed)
    n = max(2, int(S / scale_px) + 2)
    small = (r.random((n, n)) * 255).astype(np.uint8)
    img = Image.fromarray(small).resize((S, S), Image.BICUBIC)
    return np.asarray(img, dtype=np.float32) / 255.0


def fbm(scale_px, seed, octaves=4):
    v = np.zeros((S, S), np.float32)
    a, s, tot = 0.5, scale_px, 0.0
    for k in range(octaves):
        v += a * noise(max(1.5, s), seed + k * 31)
        tot += a
        a *= 0.5
        s /= 2.03
    return v / tot


yy, xx = np.mgrid[0:S, 0:S].astype(np.float32)
uvx, uvy = xx / S, yy / S
L = np.array([-0.7071, -0.7071], np.float32)  # luz de cima à esquerda (315°)


def spot(tight):
    dx = uvx - (0.5 + L[0] * 0.32)
    dy = (uvy - (0.5 + L[1] * 0.32)) * 1.25
    return np.exp(-(dx * dx + dy * dy) * tight)


def voronoi(cell_px, seed):
    r = np.random.default_rng(seed)
    n = int(S / cell_px) + 2
    pts = (np.stack(np.mgrid[0:n, 0:n], -1).reshape(-1, 2) + r.random((n * n, 2))) * cell_px - cell_px
    f1 = np.full((S, S), 1e9, np.float32)
    f2 = np.full((S, S), 1e9, np.float32)
    for (py, px) in pts:
        d = (yy - py) ** 2 + (xx - px) ** 2
        m = d < f1
        f2 = np.where(m, f1, np.minimum(f2, d))
        f1 = np.where(m, d, f1)
    return np.sqrt(f1) / cell_px, np.sqrt(f2) / cell_px


def texture(finish, base, dark):
    """Fundo do ícone no material. Escala maior que no teclado para a textura ler em 48 dp."""
    c = np.ones((S, S, 3), np.float32) * base
    shade = np.ones((S, S), np.float32)
    add = np.zeros((S, S), np.float32)
    if finish in ("LEATHER", "LEATHER_GLOSS"):
        v1, v2 = voronoi(5.5 * DP, 11)
        pebble = 1 - np.clip(v1 / 0.8, 0, 1)
        crease = np.clip((v2 - v1) / 0.3, 0, 1)
        shade = (0.78 + 0.22 * crease) * (0.90 + 0.16 * pebble) * (0.95 + 0.08 * fbm(3 * DP, 5))
        if finish == "LEATHER_GLOSS":
            add = spot(4.0) * (0.10 + 0.25 * pebble)
    elif finish == "FABRIC":
        p = 3.0 * DP
        cx, cy = np.floor(xx / p), np.floor(yy / p)
        fx, fy = (xx / p) % 1, (yy / p) % 1
        chk = (cx + cy) % 2
        h = np.where(chk > 0, np.sin(fx * np.pi), np.sin(fy * np.pi))
        shade = (0.74 + 0.30 * h) * (0.96 + 0.08 * fbm(30 * DP, 3))
    elif finish == "MATTE":
        shade = 0.93 + 0.11 * (1 - uvy) + (rng.random((S, S)) - 0.5) * 0.06
    elif finish == "ACRYLIC":
        shade = 0.84 + 0.30 * (1 - uvy)
        add = spot(3.0) * 0.20
    elif finish == "METAL_BRUSHED":
        g = float(base @ np.array([0.299, 0.587, 0.114]))
        c = np.ones((S, S, 3), np.float32) * (lerp(base, np.full(3, g), 0.35) * 1.05)
        # Riscos na horizontal: muita variação de cima para baixo, quase nenhuma da esquerda para a direita.
        streak = np.asarray(Image.fromarray((rng.random((S, 8)) * 255).astype(np.uint8)).resize((S, S), Image.BICUBIC), np.float32) / 255.0
        fine = np.asarray(Image.fromarray((rng.random((S, 40)) * 255).astype(np.uint8)).resize((S, S), Image.BICUBIC), np.float32) / 255.0
        s = 0.6 * streak + 0.4 * fine
        shade = 0.80 + 0.30 * s
        add = np.exp(-((uvx - (0.5 + L[0] * 0.42)) * 3.2) ** 2) * (0.22 + 0.12 * s)
    elif finish == "METAL_POLISHED":
        t = uvy + ((uvx - 0.5) * L[0] + (uvy - 0.5) * L[1]) * 0.45
        sky = lerp(0.85, 0.58, np.clip(t / 0.45, 0, 1))
        ground = lerp(0.28, 0.46, np.clip((t - 0.55) / 0.45, 0, 1))
        k = np.clip((t - 0.40) / 0.2, 0, 1)
        env = lerp(sky, ground, k)
        tint = lerp(np.ones(3), base * 1.8 + 0.1, 0.38)
        c = env[..., None] * tint
        shade = np.ones((S, S), np.float32)
    elif finish == "METAL_MATTE":
        shade = 0.90 + 0.14 * (1 - uvy) + (rng.random((S, S)) - 0.5) * 0.04
        add = spot(2.2) * 0.12
    elif finish in ("GLASS", "GLASS_FROSTED"):
        blobs = fbm(40 * DP, 9, 3)
        shade = 0.72 + 0.5 * blobs
        band = np.clip(1 - np.abs((uvx * 0.55 + uvy) - 0.5) / 0.07, 0, 1) * 0.12
        add = band + (1 - uvy) * 0.06
        if finish == "GLASS_FROSTED":
            add = add * 0.4 + (rng.random((S, S)) - 0.5) * 0.07 + 0.10
    else:  # FLAT: o degradê de sempre
        shade = lerp(1.10, 0.75, (uvx * 0.4 + uvy * 0.6))
    out = c * shade[..., None] + add[..., None]
    return np.clip(out, 0, 1)


FG = """<?xml version="1.0" encoding="utf-8"?>
<!-- Gerado por scripts/gen_theme_icons.py: tema {name}. Escala 0,92 dentro da zona segura. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
    <group android:pivotX="54" android:pivotY="54" android:scaleX="0.92" android:scaleY="0.92" android:translateX="1.5">
        <path android:fillColor="{cursor}" android:pathData="M34,36a4,4 0 0 1 4,-4a4,4 0 0 1 4,4v36a4,4 0 0 1 -4,4a4,4 0 0 1 -4,-4z" />
        <path android:strokeColor="{wave}" android:strokeWidth="7" android:strokeLineCap="round" android:pathData="M48.1,42.52A13,13 0 0 1 48.1,65.48" />
        <path android:strokeColor="{wave}" android:strokeWidth="7" android:strokeLineCap="round" android:pathData="M51.77,32.07A24,24 0 0 1 51.77,75.93" />
    </group>
</vector>
"""
ADAPTIVE = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_bg_{id}" />
    <foreground android:drawable="@drawable/ic_fg_{id}" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
"""

(res / "drawable-nodpi").mkdir(exist_ok=True)
splash_styles = []
for t in themes:
    base, accent = rgb(t["base"]), rgb(t["accent"])
    mode = t["mode"]
    dark = mode != "LIGHT"
    tid = t["id"]
    # Fundo do ícone = cor alternativa no material (claro: um pouco clareada, como as teclas).
    bg_color = base if dark else lerp(base, np.ones(3), 0.15)
    img = (texture(t["finish"], bg_color, dark) * 255).astype(np.uint8)
    Image.fromarray(img, "RGB").save(res / f"drawable-nodpi/ic_bg_{tid}.png", optimize=True)
    old = res / f"drawable/ic_bg_{tid}.xml"
    if old.exists():
        old.unlink()
    light_bg = lum(bg_color) > 0.45
    wave = rgb(t["key"]) if "key" in t else (np.array([0x14, 0x21, 0x3D]) / 255 if light_bg else np.ones(3))
    (res / f"drawable/ic_fg_{tid}.xml").write_text(FG.format(name=t["name"], cursor=hexc(accent), wave=hexc(wave)))
    (res / f"mipmap-anydpi/ic_launcher_{tid}.xml").write_text(ADAPTIVE.format(id=tid))
    # Splash: fundo = cor do fundo do teclado nesse tema (mesma derivação do app).
    board = lerp(np.zeros(3), base, 0.7) if dark else lerp(np.ones(3), base, 0.12)
    splash_styles.append(
        f'''    <style name="Theme.Dita.Splash.{tid}" parent="Theme.VoiceKeyboard">
        <item name="android:windowSplashScreenBackground">{hexc(board)}</item>
        <item name="android:windowSplashScreenAnimatedIcon">@mipmap/ic_launcher_{tid}</item>
    </style>'''
    )

(res / "values/splash_themes.xml").write_text(
    '<?xml version="1.0" encoding="utf-8"?>\n<!-- Gerado por scripts/gen_theme_icons.py: abertura no tema escolhido. -->\n<resources>\n'
    + "\n".join(splash_styles) + "\n</resources>\n"
)
print(len(themes), "ícones com textura + splash")

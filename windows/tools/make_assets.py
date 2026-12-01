"""Bake the Horizon home-screen assets for the Windows build.

Source of truth: android/app/src/main/res/drawable/{mk3_bg,horizon_landscape,
horizon_fade,ic_wave_line,jg_i_power}.xml and the fa locale strings.
Run:  python make_assets.py   (needs Pillow)
"""
import math
import re
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter

HERE = Path(__file__).resolve().parent
OUT = HERE.parent / "assets"
OUT.mkdir(exist_ok=True)

W, H = 460, 800          # logical window size
SS = 3                   # supersample factor

# ---------------------------------------------------------------- path engine
_TOKEN = re.compile(r"[MLHVCSQTAZmlhvcsqtaz]|-?\d+(?:\.\d+)?")

def parse_path(d):
    toks = _TOKEN.findall(d)
    i, cmd, subs = 0, None, []
    while i < len(toks):
        t = toks[i]
        if re.fullmatch(r"[A-Za-z]", t):
            cmd, i = t, i + 1
            continue
        if cmd is None:
            raise ValueError("path must start with a command")
        if cmd in "MZ":
            n = 0 if cmd == "Z" else 2
        elif cmd == "H" or cmd == "V":
            n = 1
        elif cmd in "L":
            n = 2
        elif cmd == "C":
            n = 6
        elif cmd in "S":
            n = 4
        elif cmd == "Q":
            n = 4
        elif cmd == "T":
            n = 2
        else:
            raise ValueError(f"unsupported command {cmd}")
        if cmd == "Z":
            subs.append(("Z", []))
            cmd = None
            continue
        args = [float(x) for x in toks[i:i + n]]
        subs.append((cmd, args))
        i += n
        if cmd == "M":
            cmd = "L"     # subsequent pairs are implicit lineto
    return subs


def flatten(subs, q_steps=14, c_steps=22):
    pts, cur, start = [], None, None
    prev_ctrl = None                    # for S
    prev_qctrl = None                   # for T
    prev_cmd = None
    for cmd, args in subs:
        if cmd == "M":
            cur = (args[0], args[1])
            start = cur
            pts.append(cur)
            prev_qctrl = prev_ctrl = None
        elif cmd == "L":
            cur = (args[0], args[1])
            pts.append(cur)
            prev_qctrl = prev_ctrl = None
        elif cmd == "H":
            cur = (args[0], cur[1]); pts.append(cur)
            prev_qctrl = prev_ctrl = None
        elif cmd == "V":
            cur = (cur[0], args[0]); pts.append(cur)
            prev_qctrl = prev_ctrl = None
        elif cmd == "C":
            c1, c2, end = (args[0], args[1]), (args[2], args[3]), (args[4], args[5])
            for k in range(1, c_steps + 1):
                t = k / c_steps
                mt = 1 - t
                x = mt**3 * cur[0] + 3 * mt**2 * t * c1[0] + 3 * mt * t**2 * c2[0] + t**3 * end[0]
                y = mt**3 * cur[1] + 3 * mt**2 * t * c1[1] + 3 * mt * t**2 * c2[1] + t**3 * end[1]
                pts.append((x, y))
            prev_ctrl = c2
            cur, prev_qctrl = end, None
        elif cmd == "S":
            if prev_ctrl is not None and prev_cmd in ("C", "S"):
                c1 = (2 * cur[0] - prev_ctrl[0], 2 * cur[1] - prev_ctrl[1])
            else:
                c1 = cur
            c2, end = (args[0], args[1]), (args[2], args[3])
            for k in range(1, c_steps + 1):
                t = k / c_steps
                mt = 1 - t
                x = mt**3 * cur[0] + 3 * mt**2 * t * c1[0] + 3 * mt * t**2 * c2[0] + t**3 * end[0]
                y = mt**3 * cur[1] + 3 * mt**2 * t * c1[1] + 3 * mt * t**2 * c2[1] + t**3 * end[1]
                pts.append((x, y))
            prev_ctrl = c2
            cur, prev_qctrl = end, None
        elif cmd == "Q":
            c1, end = (args[0], args[1]), (args[2], args[3])
            for k in range(1, q_steps + 1):
                t = k / q_steps
                mt = 1 - t
                x = mt**2 * cur[0] + 2 * mt * t * c1[0] + t**2 * end[0]
                y = mt**2 * cur[1] + 2 * mt * t * c1[1] + t**2 * end[1]
                pts.append((x, y))
            prev_qctrl = c1
            cur, prev_ctrl = end, None
        elif cmd == "T":
            if prev_qctrl is not None and prev_cmd in ("Q", "T"):
                c1 = (2 * cur[0] - prev_qctrl[0], 2 * cur[1] - prev_qctrl[1])
            else:
                c1 = cur
            end = (args[0], args[1])
            for k in range(1, q_steps + 1):
                t = k / q_steps
                mt = 1 - t
                x = mt**2 * cur[0] + 2 * mt * t * c1[0] + t**2 * end[0]
                y = mt**2 * cur[1] + 2 * mt * t * c1[1] + t**2 * end[1]
                pts.append((x, y))
            prev_qctrl = c1
            cur, prev_ctrl = end, None
        elif cmd == "Z":
            cur = start
            prev_qctrl = prev_ctrl = None
        prev_cmd = cmd
    return pts


def fill_path(layer, d, sx, sy, dx, dy, fill):
    pts = flatten(parse_path(d))
    ImageDraw.Draw(layer).polygon([(x * sx + dx, y * sy + dy) for x, y in pts], fill=fill)


# ------------------------------------------------------------- background
def make_bg():
    w, h = W * SS, H * SS
    img = Image.new("RGB", (w, h))
    d = ImageDraw.Draw(img)
    # mk3_bg: linear gradient #0C0E0F -> #0A0C0C -> #090B0D, top to bottom
    top, mid, bot = (0x0C, 0x0E, 0x0F), (0x0A, 0x0C, 0x0C), (0x09, 0x0B, 0x0D)
    for y in range(h):
        t = y / (h - 1)
        if t < 0.5:
            c = tuple(int(top[i] + (mid[i] - top[i]) * (t / 0.5)) for i in range(3))
        else:
            c = tuple(int(mid[i] + (bot[i] - mid[i]) * ((t - 0.5) / 0.5)) for i in range(3))
        d.line([(0, y), (w, y)], fill=c)

    # mk3_bg: sage radial glow, 600x240 around 47% height, gradientRadius ~300dp
    glow = Image.new("L", (w, h), 0)
    gd = ImageDraw.Draw(glow)
    gx, gy, grx, gry = w // 2, int(h * 0.34), int(300 * SS * 0.95), int(120 * SS)
    gd.ellipse([gx - grx, gy - gry, gx + grx, gy + gry], fill=52)
    glow = glow.filter(ImageFilter.GaussianBlur(80 * SS // 3))
    sage = Image.new("RGB", (w, h), (0x5F, 0x86, 0x36))
    img = Image.composite(sage, img, glow.point(lambda v: v * 0.30))

    # horizon_landscape (768x300 vector, alpha 0.78), strip right below header
    strip_top, strip_h = int(0.130 * h), int(0.235 * h)
    strip = Image.new("RGBA", (w, strip_h), (0, 0, 0, 0))
    sx, sy = w / 768, strip_h / 300
    ridge = "M0 105 Q45 82 90 103 T175 100 T260 101 T350 98 T440 104 T520 93 T610 103 T690 95 T768 101 V300 H0 Z"
    fill_path(strip, ridge, sx, sy, 0, 0, (0x0D, 0x16, 0x0F, int(255 * 0.8)))
    tree = "M-5 0L-4-44 -16-60 -30-67 -21-72 -37-74 -32-81 -20-82 -17-91 -4-86 3-98 12-88 27-90 24-84 38-80 31-74 40-69 23-66 13-58 5-43 6 0 Z"
    trees = [(8, 210, 1.5, 1.2), (80, 210, 1.35, 1.05), (154, 220, 1.5, 1.2),
             (235, 219, 1.2, 1.05), (327, 220, 1.45, 1.2), (410, 223, 1.3, 1.1),
             (500, 220, 1.4, 1.12), (587, 224, 1.3, 1.0), (682, 222, 1.7, 1.3),
             (760, 220, 1.4, 1.15)]
    for tx, ty, scx, scy in trees:
        fill_path(strip, tree, sx * scx, sy * scy, tx * sx, ty * sy,
                  (0x08, 0x0E, 0x0B, int(255 * 0.9)))
    strip = strip.point(lambda v: v)  # keep alpha
    img = Image.alpha_composite(img.convert("RGBA"), Image.new("RGBA", img.size, (0, 0, 0, 0)))
    layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
    layer.paste(strip, (0, strip_top))
    # overall 0.78 alpha like the ImageView
    layer.putalpha(layer.getchannel("A").point(lambda a: int(a * 0.78)))
    img = Image.alpha_composite(img, layer)

    # horizon_fade: bottom 62% of the strip fades to opaque #080B0C
    fade = Image.new("RGBA", img.size, (0, 0, 0, 0))
    fd = ImageDraw.Draw(fade)
    fade_top = strip_top + int(0.38 * strip_h)
    fade_bot = strip_top + strip_h
    for y in range(fade_top, fade_bot):
        t = (y - fade_top) / max(1, fade_bot - fade_top)
        a = int(255 * t)
        fd.line([(0, y), (w, y)], fill=(0x08, 0x0B, 0x0C, a))
    img = Image.alpha_composite(img, fade)

    # grain tile, alpha 0.13 over everything
    grain_path = HERO = Path("/home/user/myvpn/android/app/src/main/res/drawable-nodpi/grain_tile.png")
    if grain_path.exists():
        tile = Image.open(grain_path).convert("L")
        grain = Image.new("L", (w, h))
        for yy in range(0, h, tile.height):
            for xx in range(0, w, tile.width):
                grain.paste(tile, (xx, yy))
        noise = Image.new("RGBA", (w, h), (255, 255, 255, 0))
        noise.putalpha(grain.point(lambda v: int(v * 0.055)))
        img = Image.alpha_composite(img, noise)

    img = img.convert("RGB").resize((W, H), Image.LANCZOS)
    img.save(OUT / "bg_460.png", optimize=True)


# ------------------------------------------------------------------- wave
def make_wave():
    w, h, ss = 456 * SS, 44 * SS, SS
    img = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    sx, sy = w / 768, h / 64
    path = ("M0 32 H352 C357 32 357 20 361 20 C365 20 367 48 371 48 "
            "C376 48 379 2 384 2 C389 2 391 60 396 60 C400 60 402 20 407 20 "
            "C411 20 413 41 417 41 C420 41 421 32 425 32 H768")
    pts = flatten(parse_path(path))
    pts = [(x * sx, y * sy) for x, y in pts]
    d.line(pts, fill=(0x9B, 0xD6, 0x6E, 82), width=int(6.5 * ss), joint="curve")
    d.line(pts, fill=(0x9B, 0xD6, 0x6E, 255), width=int(2.3 * ss), joint="curve")
    img = img.resize((456, 44), Image.LANCZOS)
    img.save(OUT / "wave.png", optimize=True)


# ----------------------------------------------------------------- power
def make_power(on):
    size, ss = 58 * SS, SS
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    c = size // 2
    r = int(28.5 * ss)
    if on:
        # radial gradient #35472C (at 40% 30%) -> #202F20
        ox, oy = c - int(6 * ss), c - int(8 * ss)
        steps = 26
        for k in range(steps, 0, -1):
            t = k / steps
            rad = r * t
            col = tuple(int(0x35 + (0x20 - 0x35) * (1 - t)) for _ in range(3))  # placeholder
            col = tuple(int(a + (b - a) * (1 - t)) for a, b in zip((0x35, 0x47, 0x2C), (0x20, 0x2F, 0x20)))
            d.ellipse([ox - rad, oy - rad, ox + rad, oy + rad], fill=col)
    else:
        d.ellipse([c - r, c - r, c + r, c + r], fill=(0x22, 0x27, 0x24, 255))
    # jg_i_power glyph (64 viewport), stroke 4.8, tinted #E9DFBD
    ivory = (0xE9, 0xDF, 0xBD, 255)
    gs, gout = size / 64, 6 * ss
    stem = flatten(parse_path("M32 15 L32 32"))
    d.line([(x * gs, y * gs) for x, y in stem], fill=ivory, width=int(4.8 * gs))
    arc = flatten(parse_path(
        "M21.2 22.2 C18.2 25.1 16.4 28.9 16.4 33.2 C16.4 42 23.4 49.2 32 49.2 "
        "C40.6 49.2 47.6 42 47.6 33.2 C47.6 28.9 45.8 25.1 42.8 22.2"))
    d.line([(x * gs, y * gs) for x, y in arc], fill=ivory, width=int(4.8 * gs),
           joint="curve")
    img = img.resize((58, 58), Image.LANCZOS)
    img.save(OUT / ("power_on.png" if on else "power_off.png"), optimize=True)


make_bg()
make_wave()
make_power(False)
make_power(True)
print("assets baked:", sorted(p.name for p in OUT.iterdir()))

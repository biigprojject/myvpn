#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Turns one picture into every icon size the project needs.

  python tools/make_icons.py my-logo.png
  python tools/make_icons.py my-logo.png --fg-scale 0.62 --bg "#EDE5D9"

--bg     colour the square icon sits on (default: the most common colour of the
         picture's own border, ignoring transparent pixels).  The logo is
         composited on it, so the launcher icon never has see-through corners.
--fg-scale  how much of the 108dp adaptive canvas the picture fills.

Writes:
  android/app/src/main/res/mipmap-*/ic_launcher.png        (48 / 72 / 96 / 144 / 192)
  android/app/src/main/res/mipmap-*/ic_launcher_round.png
  android/app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml   (adaptive icon)
  android/app/src/main/res/drawable/ic_launcher_background.xml
  android/app/src/main/res/drawable/ic_launcher_foreground.png (576px)
  windows/app.ico
  preview-512.png

Needs Pillow:  python -m pip install pillow
"""
import sys
from pathlib import Path

from PIL import Image, ImageDraw

ANDROID_DENSITIES = {
    "mdpi": 48,
    "hdpi": 72,
    "xhdpi": 96,
    "xxhdpi": 144,
    "xxxhdpi": 192,
}
WINDOWS_ICO_SIZES = [16, 24, 32, 48, 64, 128, 256]


def flat(img, bg):
    """Puts the picture on a solid background (no transparent pixels left)."""
    base = Image.new("RGBA", img.size, bg)
    base.alpha_composite(img)
    return base


def rounded(img, radius_ratio=0.22):
    """Rounds the corners (Android launchers expect a squircle-ish shape)."""
    size = img.size[0]
    mask = Image.new("L", (size, size), 0)
    r = int(size * radius_ratio)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, size - 1, size - 1], radius=r, fill=255)
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(img, (0, 0), mask)
    return out


def circled(img):
    size = img.size[0]
    mask = Image.new("L", (size, size), 0)
    ImageDraw.Draw(mask).ellipse([0, 0, size - 1, size - 1], fill=255)
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(img, (0, 0), mask)
    return out


def parse_hex(text):
    t = text.strip().lstrip("#")
    if len(t) != 6:
        raise SystemExit(f"bad colour: {text}")
    return (int(t[0:2], 16), int(t[2:4], 16), int(t[4:6], 16), 255)


def main():
    argv = list(sys.argv[1:])
    fg_scale = 0.62
    bg = None
    for flag, setter in (("--fg-scale", "fg"), ("--bg", "bg")):
        if flag in argv:
            i = argv.index(flag)
            value = argv[i + 1]
            del argv[i:i + 2]
            if setter == "fg":
                fg_scale = float(value)
            else:
                bg = parse_hex(value)
    if not argv:
        print(__doc__)
        return 1
    src = Path(argv[0])
    if not src.exists():
        print(f"no such file: {src}")
        return 1

    root = Path(__file__).resolve().parents[1]
    res = root / "android" / "app" / "src" / "main" / "res"

    img = Image.open(src).convert("RGBA")
    side = min(img.size)
    img = img.crop(((img.width - side) // 2, (img.height - side) // 2,
                    (img.width + side) // 2, (img.height + side) // 2))
    master = img.resize((1024, 1024), Image.LANCZOS)

    # background colour: given, or the most common opaque colour on the border
    if bg is None:
        small = master.resize((64, 64))
        edge = ([small.getpixel((x, 0)) for x in range(64)] +
                [small.getpixel((x, 63)) for x in range(64)] +
                [small.getpixel((0, y)) for y in range(64)] +
                [small.getpixel((63, y)) for y in range(64)])
        edge = [p for p in edge if p[3] > 200]
        if edge:
            bg = max(set(edge), key=edge.count)
        else:  # fully transparent border -> average the picture itself
            px = [p for p in master.resize((64, 64)).getdata() if p[3] > 200]
            n = len(px) or 1
            bg = (sum(p[0] for p in px) // n, sum(p[1] for p in px) // n,
                  sum(p[2] for p in px) // n, 255)
    print(f"  background #{bg[0]:02X}{bg[1]:02X}{bg[2]:02X}")

    # ---- Android legacy icons (Android 7 and older launchers)
    for name, px in ANDROID_DENSITIES.items():
        d = res / f"mipmap-{name}"
        d.mkdir(parents=True, exist_ok=True)
        sized = master.resize((px, px), Image.LANCZOS)
        solid = flat(sized, bg)
        rounded(solid).save(d / "ic_launcher.png")
        circled(solid).save(d / "ic_launcher_round.png")
        print(f"  android {name:8s} {px}px")

    # ---- adaptive icon (Android 8+)
    anydpi = res / "mipmap-anydpi-v26"
    anydpi.mkdir(parents=True, exist_ok=True)
    for fname in ("ic_launcher.xml", "ic_launcher_round.xml"):
        (anydpi / fname).write_text(
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
            '    <background android:drawable="@drawable/ic_launcher_background" />\n'
            '    <foreground android:drawable="@drawable/ic_launcher_foreground" />\n'
            '</adaptive-icon>\n', encoding="utf-8")

    drawable = res / "drawable"
    drawable.mkdir(parents=True, exist_ok=True)
    (drawable / "ic_launcher_background.xml").write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<shape xmlns:android="http://schemas.android.com/apk/res/android" '
        'android:shape="rectangle">\n'
        f'    <solid android:color="#{bg[0]:02X}{bg[1]:02X}{bg[2]:02X}" />\n'
        '</shape>\n', encoding="utf-8")

    fg = Image.new("RGBA", (1080, 1080), (0, 0, 0, 0))
    inner_px = int(1080 * fg_scale)
    inner = master.resize((inner_px, inner_px), Image.LANCZOS)
    fg.alpha_composite(inner, ((1080 - inner_px) // 2, (1080 - inner_px) // 2))
    fg.resize((576, 576), Image.LANCZOS).save(drawable / "ic_launcher_foreground.png", optimize=True)
    print("  android adaptive icon")

    # ---- Windows .ico
    ico = root / "windows" / "app.ico"
    ico.parent.mkdir(parents=True, exist_ok=True)
    rounded(flat(master, bg)).resize((256, 256), Image.LANCZOS).save(
        ico, format="ICO", sizes=[(s, s) for s in WINDOWS_ICO_SIZES])
    print(f"  windows  {ico}")

    rounded(flat(master, bg)).resize((512, 512), Image.LANCZOS).save(root / "preview-512.png")
    print("  preview-512.png")
    print("\nDone. Rebuild the APK / re-run build_exe.bat to see the new icon.")
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Turns one square picture into every icon size the project needs.

  python tools/make_icons.py my-logo.png
  python tools/make_icons.py my-logo.png --fg-scale 0.95   # bigger logo in the adaptive icon

Writes:
  android/app/src/main/res/mipmap-*/ic_launcher.png   (48 / 72 / 96 / 144 / 192)
  android/app/src/main/res/mipmap-*/ic_launcher_round.png
  android/app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml   (adaptive icon)
  windows/app.ico                                     (Windows exe + window icon)
  preview-512.png                                     (just to look at)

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


def rounded(img, radius_ratio=0.22):
    """Rounds the corners (Android launchers expect a squircle-ish shape)."""
    size = img.size[0]
    mask = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(mask)
    r = int(size * radius_ratio)
    d.rounded_rectangle([0, 0, size - 1, size - 1], radius=r, fill=255)
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(img, (0, 0), mask)
    return out


def main():
    argv = [a for a in sys.argv[1:]]
    fg_scale = 0.62                      # how much of the 108dp canvas the picture fills
    if "--fg-scale" in argv:
        i = argv.index("--fg-scale")
        fg_scale = float(argv[i + 1])
        del argv[i:i + 2]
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

    # ---- Android
    for name, px in ANDROID_DENSITIES.items():
        d = res / f"mipmap-{name}"
        d.mkdir(parents=True, exist_ok=True)
        rounded(master.resize((px, px), Image.LANCZOS)).save(d / "ic_launcher.png")
        circle = Image.new("L", (px, px), 0)
        ImageDraw.Draw(circle).ellipse([0, 0, px - 1, px - 1], fill=255)
        r_out = Image.new("RGBA", (px, px), (0, 0, 0, 0))
        r_out.paste(master.resize((px, px), Image.LANCZOS), (0, 0), circle)
        r_out.save(d / "ic_launcher_round.png")
        print(f"  android {name:7s} {px}px")

    # ---- adaptive icon (Android 8+): needs a foreground and a background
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
    # background = the most common colour around the edges of the picture
    small = master.resize((32, 32))
    edge = [small.getpixel((x, 0)) for x in range(32)] + [small.getpixel((0, y)) for y in range(32)]
    bg = max(set(edge), key=edge.count)
    (drawable / "ic_launcher_background.xml").write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<shape xmlns:android="http://schemas.android.com/apk/res/android" '
        'android:shape="rectangle">\n'
        f'    <solid android:color="#{bg[0]:02X}{bg[1]:02X}{bg[2]:02X}" />\n'
        '</shape>\n', encoding="utf-8")

    # foreground: the picture, centred on a 108dp canvas.
    # The launcher only shows the middle ~72/108 of it, so a picture whose own
    # artwork already has a border (like a logo on black) wants a bigger scale.
    fg = Image.new("RGBA", (1080, 1080), (0, 0, 0, 0))
    inner_px = int(1080 * fg_scale)
    inner = master.resize((inner_px, inner_px), Image.LANCZOS)
    fg.paste(inner, ((1080 - inner_px) // 2, (1080 - inner_px) // 2), inner)
    # 108dp x xxxhdpi (4x) = 576px is the biggest the system ever needs
    fg = fg.resize((576, 576), Image.LANCZOS)
    fg.save(drawable / "ic_launcher_foreground.png", optimize=True)
    print("  android adaptive icon")

    # ---- Windows .ico
    ico = root / "windows" / "app.ico"
    ico.parent.mkdir(parents=True, exist_ok=True)
    master.resize((256, 256), Image.LANCZOS).save(
        ico, format="ICO", sizes=[(s, s) for s in WINDOWS_ICO_SIZES])
    print(f"  windows  {ico}")

    master.resize((512, 512), Image.LANCZOS).save(root / "preview-512.png")
    print("  preview-512.png")
    print("\nDone. Rebuild the app / re-run build_exe.bat to see the new icon.")
    return 0


if __name__ == "__main__":
    sys.exit(main())

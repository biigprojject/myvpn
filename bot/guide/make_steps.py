"""Builds the 5 picture-steps the Telegram bot sends, from the REAL app
screenshot (app-source.png, 576x1280). Each step highlights the exact place
the customer must tap; the Persian wording travels in the Telegram caption
(shaping Arabic inside PIL needs extra libs, and captions stay editable).

    python3 bot/guide/make_steps.py

Only numbers and neon borders are drawn — no text that could render wrong.
"""
from PIL import Image, ImageDraw, ImageEnhance, ImageFilter, ImageFont
import os

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "app-source.png")
SCALE = 2                      # crisper on phone screens
NEON = (174, 234, 90)          # the app's own lime
INK = (12, 30, 22)

# regions in the ORIGINAL 576x1280 coordinate space (verified against the photo)
HEADER = (14, 50, 562, 132)
PILL = (128, 155, 452, 210)
POWER = (158, 262, 418, 528)
STATS = (140, 575, 440, 635)
CODEBOX = (30, 700, 545, 785)
UPDATE = (16, 850, 282, 930)

STEPS = [
    # (file, [regions], dim strength outside the highlight)
    ("step1.jpg", [HEADER], 0.80),
    ("step2.jpg", [CODEBOX], 0.45),
    ("step3.jpg", [UPDATE], 0.45),
    ("step4.jpg", [POWER], 0.45),
    ("step5.jpg", [PILL, STATS], 0.55),
]


def font(size):
    for root in ("/usr/share/fonts/truetype/dejavu/", "/usr/share/fonts/dejavu/"):
        try:
            return ImageFont.truetype(root + "DejaVuSans-Bold.ttf", size)
        except Exception:
            pass
    return ImageFont.load_default()


def scaled(box):
    return tuple(int(v * SCALE) for v in box)


def build(src, regions, dim, number, out):
    w, h = src.size[0] * SCALE, src.size[1] * SCALE
    base = src.resize((w, h), Image.LANCZOS).convert("RGB")

    # dim everything outside the highlighted regions
    dark = ImageEnhance.Brightness(base).enhance(dim)
    mask = Image.new("L", (w, h), 255)
    md = ImageDraw.Draw(mask)
    for box in regions:
        l, t, r, b = scaled(box)
        md.rounded_rectangle([l - 6, t - 6, r + 6, b + 6], radius=26, fill=0)
    base = Image.composite(base, dark, mask)

    # neon glow + crisp border around each region
    glow = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    gd = ImageDraw.Draw(glow)
    for box in regions:
        l, t, r, b = scaled(box)
        gd.rounded_rectangle([l - 6, t - 6, r + 6, b + 6], radius=26,
                             outline=NEON + (255,), width=14)
    glow = glow.filter(ImageFilter.GaussianBlur(10))
    base = base.convert("RGBA")
    base.alpha_composite(glow)
    d = ImageDraw.Draw(base)
    for box in regions:
        l, t, r, b = scaled(box)
        d.rounded_rectangle([l - 6, t - 6, r + 6, b + 6], radius=26,
                            outline=NEON + (255,), width=6)

    # step number badge on the first region's top-left corner
    l, t, r, b = scaled(regions[0])
    rad = 40
    cx = max(rad + 8, l - 2)
    cy = max(rad + 8, t - 2)
    d.ellipse([cx - rad, cy - rad, cx + rad, cy + rad], fill=NEON + (255,),
              outline=INK + (255,), width=5)
    f = font(52)
    txt = str(number)
    tw = d.textlength(txt, font=f)
    d.text((cx - tw / 2, cy - 34), txt, font=f, fill=INK + (255,))

    base.convert("RGB").save(out, quality=88, subsampling=0, optimize=True)
    print("wrote", os.path.basename(out))


def main():
    src = Image.open(SRC)
    for i, (name, regions, dim) in enumerate(STEPS, 1):
        build(src, regions, dim, i, os.path.join(HERE, name))


if __name__ == "__main__":
    main()

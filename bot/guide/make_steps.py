"""Draws the 5 picture-steps the Telegram bot sends (no Persian text inside the
images on purpose: shaping Arabic in PIL needs extra libs, and Telegram captions
carry the wording). Latin words only, so they always render correctly."""
from PIL import Image, ImageDraw, ImageFilter, ImageFont
import math, os

W, H = 1080, 1350
BG_TOP, BG_BOT = (11, 33, 26), (18, 51, 40)
CREAM, INK, MINT, GOLD, PALE = (247, 242, 231), (16, 38, 30), (127, 209, 166), (232, 178, 74), (217, 232, 223)
OUT = os.path.dirname(os.path.abspath(__file__))


def font(size, bold=False):
    names = ["DejaVuSans-Bold.ttf", "DejaVuSans.ttf"] if bold else ["DejaVuSans.ttf"]
    roots = ["/usr/share/fonts/truetype/dejavu/", "/usr/share/fonts/dejavu/", "/usr/share/fonts/truetype/liberation/"]
    for r in roots:
        for n in names:
            try:
                return ImageFont.truetype(r + n, size)
            except Exception:
                pass
    return ImageFont.load_default()


def base():
    img = Image.new("RGB", (W, H), BG_TOP)
    d = ImageDraw.Draw(img)
    for y in range(H):
        t = y / H
        d.line([(0, y), (W, y)], fill=(
            int(BG_TOP[0] + (BG_BOT[0] - BG_TOP[0]) * t),
            int(BG_TOP[1] + (BG_BOT[1] - BG_TOP[1]) * t),
            int(BG_TOP[2] + (BG_BOT[2] - BG_TOP[2]) * t)))
    glow = Image.new("RGB", (W, H), (0, 0, 0))
    gd = ImageDraw.Draw(glow)
    gd.ellipse([int(W * 0.1), int(-H * 0.18), int(W * 0.9), int(H * 0.42)], fill=(46, 120, 90))
    glow = glow.filter(ImageFilter.GaussianBlur(160))
    img = Image.blend(img, glow, 0.28)
    d = ImageDraw.Draw(img)

    def leaf(cx, cy, r, ang, col):
        pts = []
        for i in range(60):
            t = i / 59 * math.pi * 2
            x = r * math.cos(t) * (0.55 + 0.45 * abs(math.sin(t)))
            y = r * math.sin(t) * 0.62
            pts.append((x * math.cos(ang) - y * math.sin(ang) + cx,
                        x * math.sin(ang) + y * math.cos(ang) + cy))
        d.polygon(pts, fill=col)

    leaf(70, 120, 250, -0.6, (24, 66, 50))
    leaf(W - 60, 210, 290, 2.4, (22, 62, 47))
    leaf(W - 110, H - 80, 330, 0.9, (16, 48, 37))
    return img, d


def header(d, step, label):
    d.ellipse([60, 60, 180, 180], fill=MINT)
    d.text((104, 82), str(step), fill=INK, font=font(64, True))
    d.text((210, 92), label, fill=PALE, font=font(56, True))
    d.text((62, H - 128), "%d / 5" % step, fill=(110, 154, 134), font=font(38))


def save(img, n):
    p = os.path.join(OUT, "step%d.png" % n)
    img.save(p, optimize=True)
    print("wrote", p, os.path.getsize(p) // 1024, "KB")


# 1 - install
img, d = base(); header(d, 1, "INSTALL")
d.rounded_rectangle([140, 300, W - 140, 940], radius=54, fill=CREAM)
d.rounded_rectangle([430, 380, 650, 850], radius=46, fill=(230, 222, 205), outline=(203, 190, 168), width=6)
d.rounded_rectangle([452, 412, 628, 760], radius=26, fill=(255, 253, 248))
d.rounded_rectangle([470, 610, 610, 700], radius=20, fill=(226, 240, 231))
d.text((490, 628), "APK", fill=INK, font=font(48, True))
d.line([(540, 250), (540, 400)], fill=MINT, width=24)
d.polygon([(540, 448), (492, 372), (588, 372)], fill=MINT)
save(img, 1)

# 2 - open
img, d = base(); header(d, 2, "OPEN")
d.rounded_rectangle([140, 300, W - 140, 940], radius=54, fill=CREAM)
d.rounded_rectangle([280, 350, 800, 900], radius=40, fill=(255, 253, 248))
d.rounded_rectangle([320, 400, 760, 500], radius=20, fill=(238, 245, 240), outline=MINT, width=6)
d.text((344, 424), "JUNGLEMAN", fill=(140, 158, 148), font=font(38, True))
d.ellipse([340, 600, 740, 860], fill=(232, 246, 238), outline=MINT, width=8)
d.text((410, 700), "CONNECT", fill=(22, 92, 62), font=font(40, True))
save(img, 2)

# 3 - paste the code
img, d = base(); header(d, 3, "CODE")
d.rounded_rectangle([140, 300, W - 140, 940], radius=54, fill=CREAM)
d.rounded_rectangle([200, 400, 880, 540], radius=26, fill=(255, 253, 248), outline=GOLD, width=8)
d.text((232, 440), "JM-ABCD-EFGH", fill=INK, font=font(52, True))
d.rounded_rectangle([200, 620, 880, 760], radius=26, fill=(246, 200, 107))
d.text((430, 660), "SAVE", fill=(58, 42, 18), font=font(54, True))
d.text((200, 800), "1) copy   2) paste   3) save", fill=(140, 158, 148), font=font(38))
save(img, 3)

# 4 - connect
img, d = base(); header(d, 4, "CONNECT")
d.rounded_rectangle([140, 300, W - 140, 940], radius=54, fill=CREAM)
d.ellipse([300, 380, 780, 860], fill=(232, 246, 238), outline=(217, 251, 231), width=10)
d.ellipse([352, 432, 728, 808], fill=(87, 200, 140), outline=(217, 251, 231), width=8)
d.text((392, 600), "CONNECT", fill=(10, 33, 26), font=font(46, True))
save(img, 4)

# 5 - online
img, d = base(); header(d, 5, "ONLINE")
d.rounded_rectangle([140, 300, W - 140, 940], radius=54, fill=CREAM)
d.ellipse([300, 360, 780, 840], fill=(87, 200, 140))
d.line([(430, 600), (520, 690)], fill=(255, 255, 255), width=34)
d.line([(520, 690), (680, 500)], fill=(255, 255, 255), width=34)
d.text((372, 860), "ONLINE", fill=INK, font=font(52, True))
save(img, 5)
print("done")

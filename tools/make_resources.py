#!/usr/bin/env python3
"""
Rebuilds the JungleMan 2.9.1 look:  dark-lime jungle, glow layer, lime accents.

Everything is generated so the files are always identical and parseable.
Run:  python3 tools/make_resources.py
"""
import io, os, xml.etree.ElementTree as ET
from PIL import Image, ImageDraw, ImageFilter
import random

RES = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..",
                   "android/app/src/main/res")
RES = os.path.normpath(RES)
DRAW = os.path.join(RES, "drawable")
NODPI = os.path.join(RES, "drawable-nodpi")
VALUES = os.path.join(RES, "values")
for d in (DRAW, NODPI, VALUES):
    os.makedirs(d, exist_ok=True)

wrote = []


def w(path, text):
    text = text.strip() + "\n"
    with io.open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    ET.fromstring(text)                             # fail fast on bad XML
    wrote.append(os.path.relpath(path, RES))


def oval(color, stroke=None, sw="1dp", dash=None):
    s = ""
    if stroke:
        s = '<stroke android:width="%s" android:color="%s"' % (sw, stroke)
        if dash:
            s += ' android:dashWidth="%s" android:dashGap="%s"' % (dash[0], dash[1])
        s += "/>"
    return ('<shape xmlns:android="http://schemas.android.com/apk/res/android" '
            'android:shape="oval"><solid android:color="%s"/>%s</shape>' % (color, s))


def round_rect(color, radius, stroke=None, sw="1dp", pressed=None, gradient=None):
    inner = ""
    if gradient:
        inner += ('<gradient android:type="linear" android:angle="%s" '
                  'android:startColor="%s" android:endColor="%s"/>' % gradient)
    else:
        inner += '<solid android:color="%s"/>' % color
    if stroke:
        inner += '<stroke android:width="%s" android:color="%s"/>' % (sw, stroke)
    inner += '<corners android:radius="%s"/>' % radius
    shape = ('<shape xmlns:android="http://schemas.android.com/apk/res/android" '
             'android:shape="rectangle">%s</shape>' % inner)
    if not pressed:
        return shape
    other = round_rect(pressed, radius, stroke, sw, gradient=None)
    other = other.replace('<shape ', '<shape ', 1)
    return ('<selector xmlns:android="http://schemas.android.com/apk/res/android">'
            '<item android:state_pressed="true">%s</item>'
            '<item android:state_enabled="false">%s</item>'
            '<item>%s</item></selector>' % (other, other, shape))


def vector(size, paths, wd="2"):
    out = []
    for p in paths:
        d = p[0]
        fill = p[1] if len(p) > 1 else ""
        sw = p[2] if len(p) > 2 else wd
        attrs = 'android:pathData="%s"' % d
        if fill:
            attrs += ' android:fillColor="%s"' % fill
        else:
            attrs += (' android:fillColor="#00000000" android:strokeColor="#FFFFFFFF"'
                      ' android:strokeWidth="%s" android:strokeLineCap="round"'
                      ' android:strokeLineJoin="round"' % sw)
        out.append("<path %s />" % attrs)
    return ('<vector xmlns:android="http://schemas.android.com/apk/res/android" '
            'android:width="%sdp" android:height="%sdp" '
            'android:viewportWidth="%s" android:viewportHeight="%s">%s</vector>'
            % (size, size, size, size, "".join(out)))


# ------------------------------------------------------------------ colours
colors_add = """
    <!-- ===== jungle 2.9.1 (lime) ===== -->
    <color name="lime">#8FD14F</color>
    <color name="lime2">#B1FF5C</color>
    <color name="jbg">#07130B</color>
    <color name="jbg_top">#0D2A14</color>
    <color name="jbg_bottom">#050D08</color>
    <color name="jdrawer">#0E2214</color>
    <color name="jwhite">#F2FBF5</color>
    <color name="jsoft">#B9D3C4</color>
    <color name="jdim">#70FFFFFF</color>
    <color name="jred">#FF3B30</color>
    <color name="jamber">#FFCC55</color>
    <color name="jink">#0B1D0E</color>
"""
p = os.path.join(VALUES, "colors.xml")
s = io.open(p, encoding="utf-8").read()
if "name=\"lime\"" not in s:
    s = s.replace("</resources>", colors_add + "</resources>")
    io.open(p, "w", encoding="utf-8").write(s)
    wrote.append("values/colors.xml")

# ------------------------------------------------------------------ drawables
w(os.path.join(DRAW, "jg_bg.xml"), """
<layer-list xmlns:android="http://schemas.android.com/apk/res/android">
    <item>
        <shape android:shape="rectangle">
            <gradient
                android:angle="270"
                android:startColor="#0D2A14"
                android:centerColor="#08130C"
                android:endColor="#050D08"
                android:type="linear" />
        </shape>
    </item>
</layer-list>
""")

w(os.path.join(DRAW, "jg_pill.xml"),
  round_rect("#4D000000", "999dp", "#14FFFFFF", "1dp"))

w(os.path.join(DRAW, "jg_dot_off.xml"), oval("#FF3B30"))
w(os.path.join(DRAW, "jg_dot_on.xml"), oval("#8FD14F"))
w(os.path.join(DRAW, "jg_dot_busy.xml"), oval("#FFCC55"))

w(os.path.join(DRAW, "jg_orbit.xml"), oval("#00000000", "#17FFFFFF", "1dp", ("5dp", "7dp")))
w(os.path.join(DRAW, "jg_orbit2.xml"), oval("#00000000", "#0DFFFFFF", "1dp"))
w(os.path.join(DRAW, "jg_ripple.xml"), oval("#00000000", "#248FD14F", "1dp"))

w(os.path.join(DRAW, "jg_platform.xml"), """
<shape xmlns:android="http://schemas.android.com/apk/res/android"
    android:shape="oval">
    <gradient
        android:type="radial"
        android:gradientRadius="60dp"
        android:startColor="#73000000"
        android:endColor="#00000000" />
</shape>
""")

POWER = """
<layer-list xmlns:android="http://schemas.android.com/apk/res/android">
    <item>
        <shape android:shape="oval">
            <gradient
                android:type="radial"
                android:gradientRadius="96dp"
                android:centerX="0.42"
                android:centerY="0.34"
                android:startColor="%s"
                android:centerColor="%s"
                android:endColor="%s" />
            <stroke android:width="1dp" android:color="%s" />
        </shape>
    </item>
    <item
        android:left="9dp"
        android:top="9dp"
        android:right="9dp"
        android:bottom="9dp">
        <shape android:shape="oval">
            <stroke android:width="1dp" android:color="#10FFFFFF" />
        </shape>
    </item>
</layer-list>
"""
w(os.path.join(DRAW, "jg_power_off.xml"),
  POWER % ("#FF3A6B39", "#FF1D3D20", "#FF0A1C10", "#22FFFFFF"))
w(os.path.join(DRAW, "jg_power_on.xml"),
  POWER % ("#FF62B23E", "#FF22491F", "#FF0B2410", "#4D8FD14F"))
w(os.path.join(DRAW, "jg_power_busy.xml"),
  POWER % ("#FF8A7A32", "#FF3B3520", "#FF171307", "#40FFCC55"))

w(os.path.join(DRAW, "jg_halo_on.xml"), """
<shape xmlns:android="http://schemas.android.com/apk/res/android"
    android:shape="oval">
    <gradient
        android:type="radial"
        android:gradientRadius="120dp"
        android:startColor="#338FD14F"
        android:centerColor="#148FD14F"
        android:endColor="#008FD14F" />
</shape>
""")
w(os.path.join(DRAW, "jg_halo_off.xml"), """
<shape xmlns:android="http://schemas.android.com/apk/res/android"
    android:shape="oval">
    <gradient
        android:type="radial"
        android:gradientRadius="120dp"
        android:startColor="#1F8FD14F"
        android:centerColor="#0A8FD14F"
        android:endColor="#008FD14F" />
</shape>
""")

# action buttons -------------------------------------------------------
w(os.path.join(DRAW, "jg_action.xml"),
  round_rect("#0DFFFFFF", "13dp", "#12FFFFFF", "1dp", pressed="#1AFFFFFF"))
w(os.path.join(DRAW, "jg_action_primary.xml"),
  round_rect(None, "13dp", "#00000000", "1dp", pressed="#D6F5A8",
             gradient=("45", "#B1FF5C", "#8FD14F")))
w(os.path.join(DRAW, "jg_paste.xml"),
  round_rect("#12FFFFFF", "12dp", "#16FFFFFF", "1dp", pressed="#26FFFFFF"))
w(os.path.join(DRAW, "jg_card.xml"),
  round_rect("#33000000", "16dp", "#0FFFFFFF", "1dp"))
w(os.path.join(DRAW, "jg_input_focused.xml"),
  round_rect("#12FFFFFF", "12dp", "#618FD14F", "1.4dp"))
w(os.path.join(DRAW, "jg_input.xml"), """
<selector xmlns:android="http://schemas.android.com/apk/res/android">
    <item android:state_focused="true" android:drawable="@drawable/jg_input_focused" />
    <item android:drawable="@drawable/jg_input_idle" />
</selector>
""")
w(os.path.join(DRAW, "jg_input_idle.xml"),
  round_rect("#0FFFFFFF", "12dp", "#12FFFFFF", "1.4dp"))
w(os.path.join(DRAW, "jg_input_err.xml"),
  round_rect("#1AFF3B30", "12dp", "#99FF6B60", "1.4dp"))
w(os.path.join(DRAW, "jg_pro.xml"),
  round_rect(None, "999dp", None, gradient=("45", "#B1FF5C", "#8FD14F")))
w(os.path.join(DRAW, "jg_chip.xml"),
  round_rect("#0DFFFFFF", "10dp", "#14FFFFFF", "1dp", pressed="#1AFFFFFF"))
w(os.path.join(DRAW, "jg_chip_on.xml"),
  round_rect("#248FD14F", "10dp", "#668FD14F", "1dp"))
w(os.path.join(DRAW, "jg_chip_danger.xml"),
  round_rect("#1FFF3B30", "10dp", "#66FF6B60", "1dp"))
w(os.path.join(DRAW, "jg_icon_chip.xml"),
  round_rect("#248FD14F", "7dp", "#298FD14F", "1dp"))
w(os.path.join(DRAW, "jg_logo_ring.xml"), """
<shape xmlns:android="http://schemas.android.com/apk/res/android"
    android:shape="oval">
    <solid android:color="#0A1A0F" />
    <stroke android:width="1.5dp" android:color="#618FD14F" />
</shape>
""")
w(os.path.join(DRAW, "jg_log.xml"),
  round_rect("#59000000", "12dp", "#0FFFFFFF", "1dp"))
w(os.path.join(DRAW, "jg_quote.xml"),
  round_rect("#128FD14F", "12dp", "#1F8FD14F", "1dp"))
w(os.path.join(DRAW, "jg_nav.xml"), """
<selector xmlns:android="http://schemas.android.com/apk/res/android">
    <item android:state_pressed="true">
        <shape xmlns:android="http://schemas.android.com/apk/res/android"
            android:shape="rectangle">
            <solid android:color="#1A8FD14F" />
            <corners android:radius="12dp" />
        </shape>
    </item>
    <item>
        <shape xmlns:android="http://schemas.android.com/apk/res/android"
            android:shape="rectangle">
            <solid android:color="#0AFFFFFF" />
            <corners android:radius="12dp" />
        </shape>
    </item>
</selector>
""")
w(os.path.join(DRAW, "jg_topline.xml"), """
<layer-list xmlns:android="http://schemas.android.com/apk/res/android">
    <item>
        <shape android:shape="rectangle">
            <solid android:color="#00000000" />
        </shape>
    </item>
    <item android:height="1dp" android:gravity="bottom">
        <shape android:shape="rectangle">
            <solid android:color="#0FFFFFFF" />
        </shape>
    </item>
</layer-list>
""")
w(os.path.join(DRAW, "jg_divider.xml"), """
<shape xmlns:android="http://schemas.android.com/apk/res/android"
    android:shape="rectangle">
    <solid android:color="#0FFFFFFF" />
</shape>
""")
w(os.path.join(DRAW, "jg_drawer.xml"), """
<layer-list xmlns:android="http://schemas.android.com/apk/res/android">
    <item>
        <shape android:shape="rectangle">
            <solid android:color="#0E2214" />
        </shape>
    </item>
    <item android:width="1dp" android:gravity="right">
        <shape android:shape="rectangle">
            <solid android:color="#248FD14F" />
        </shape>
    </item>
</layer-list>
""")
w(os.path.join(DRAW, "jg_btnlabel_off.xml"),
  round_rect("#0A140E", "999dp", "#1FFFFFFF", "1dp"))
w(os.path.join(DRAW, "jg_btnlabel_on.xml"),
  round_rect(None, "999dp", "#0FFFFFFF", "1dp",
             gradient=("45", "#B1FF5C", "#8FD14F")))
w(os.path.join(DRAW, "jg_btnlabel_busy.xml"),
  round_rect("#2B2410", "999dp", "#66FFCC55", "1dp"))
w(os.path.join(DRAW, "jg_grain.xml"), """
<bitmap xmlns:android="http://schemas.android.com/apk/res/android"
    android:src="@drawable/jg_grain_png"
    android:tileMode="repeat"
    android:alpha="0.55" />
""")

# ------------------------------------------------------------------ vectors
w(os.path.join(DRAW, "jg_i_power.xml"),
  vector(64, [("M32,15 L32,32", ""), ("M21.2,22.2 C18.2,25.1 16.4,28.9 16.4,33.2 "
                                     "C16.4,42 23.4,49.2 32,49.2 C40.6,49.2 47.6,42 "
                                     "47.6,33.2 C47.6,28.9 45.8,25.1 42.8,22.2", "")], "4.8"))
w(os.path.join(DRAW, "jg_i_refresh.xml"),
  vector(24, [("M21,12 a9,9 0 1 1 -2.6,-6.4", ""), ("M21,3 L21,9 L15,9", "")]))
w(os.path.join(DRAW, "jg_i_bolt.xml"),
  vector(24, [("M13,2 L3,14 L12,14 L11,22 L21,10 L12,10 L13,2 Z", "#FF0B1D0E")]))
w(os.path.join(DRAW, "jg_i_lock.xml"),
  vector(24, [("M5,11 L19,11 L19,21 L5,21 Z", ""),
              ("M8,11 L8,7.5 A4,4 0 0 1 16,7.5 L16,11", "")], "1.7"))
w(os.path.join(DRAW, "jg_i_link.xml"),
  vector(24, [("M10,13 a5,5 0 0 0 7.5,0.5 L20.5,10.5 a5,5 0 0 0 -7,-7 L11.8,5.2", ""),
              ("M14,11 a5,5 0 0 0 -7.5,-0.5 L3.5,13.5 a5,5 0 0 0 7,7 L12.2,18.8", "")]))
w(os.path.join(DRAW, "jg_i_menu.xml"),
  vector(24, [("M4,7 L20,7", ""), ("M4,12 L20,12", ""), ("M4,17 L20,17", "")]))
w(os.path.join(DRAW, "jg_i_close.xml"),
  vector(24, [("M6,6 L18,18", ""), ("M18,6 L6,18", "")]))
w(os.path.join(DRAW, "jg_i_check.xml"),
  vector(24, [("M5,12.5 L10,17.5 L19,7", "")], "2.2"))
w(os.path.join(DRAW, "jg_i_shield.xml"),
  vector(24, [("M12,22 C12,22 20,18 20,12 L20,5 L12,2 L4,5 L4,12 C4,18 12,22 12,22 Z", "")]))
w(os.path.join(DRAW, "jg_i_server.xml"),
  vector(24, [("M3,4 L21,4 L21,10 L3,10 Z", ""), ("M3,14 L21,14 L21,20 L3,20 Z", ""),
              ("M7,7 L7.1,7", ""), ("M7,17 L7.1,17", "")]))
w(os.path.join(DRAW, "jg_i_gear.xml"),
  vector(24, [("M12,9 A3,3 0 1 1 11.9,9", ""),
              ("M12,2 L12,5", ""), ("M12,19 L12,22", ""),
              ("M2,12 L5,12", ""), ("M19,12 L22,12", ""),
              ("M4.9,4.9 L7,7", ""), ("M17,17 L19.1,19.1", "")]))
w(os.path.join(DRAW, "jg_i_chat.xml"),
  vector(24, [("M21,11.5 a8.4,8.4 0 0 1 -1,4.2 a8,8 0 0 1 -6,4.2 "
              "a7.7,7.7 0 0 1 -3,-0.6 L7,20.3 L8,16.3 "
              "a7.7,7.7 0 0 1 -0.6,-3 C7.4,8.9 11,5.3 15.4,5.3 "
              "c2.2,0 4.2,0.9 5.6,2.4", "")]))
w(os.path.join(DRAW, "jg_i_key.xml"),
  vector(24, [("M14.5,9.5 L21,3", ""), ("M18,3 L21,3 L21,6", ""),
              ("M15.5,8.5 A5,5 0 1 0 9,14 L9,14.5 L7,16.5 L7,19 L4,19 L3,20.5", "")]))
w(os.path.join(DRAW, "jg_i_doc.xml"),
  vector(24, [("M6,3 L14,3 L19,8 L19,21 L6,21 Z", ""), ("M14,3 L14,8 L19,8", ""),
              ("M9,13 L16,13", ""), ("M9,17 L16,17", "")], "1.6"))
w(os.path.join(DRAW, "jg_i_test.xml"),
  vector(24, [("M4,20 L20,20", ""), ("M8,20 L8,12 A4,4 0 0 1 16,12 L16,20", "")]))
w(os.path.join(DRAW, "jg_i_download.xml"),
  vector(24, [("M12,3 L12,15", ""), ("M7,10.5 L12,15.5 L17,10.5", ""),
              ("M4,20 L20,20", "")]))
w(os.path.join(DRAW, "jg_i_leaf.xml"), """
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="24"
    android:viewportHeight="24">
    <path
        android:fillColor="#FF8FD14F"
        android:pathData="M20,3 C11,3 4,7 4,15 C4,17 5,19 6,20 C9,14 14,10 19,8 C15,11 11,15 9,21 C16,21 20,15 20,7 C20,5.5 20,4 20,3 Z" />
</vector>
""")

# ------------------------------------------------------------------ png layers
def glow():
    S = 512
    im = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    for i in range(46, 0, -1):
        r = int(S * 0.5 * i / 46)
        a = int(20 * (1 - i / 46) ** 1.7)
        d.ellipse([S // 2 - r, S // 2 - r, S // 2 + r, S // 2 + r],
                  fill=(143, 209, 79, a))
    im = im.filter(ImageFilter.GaussianBlur(26))
    im.save(os.path.join(NODPI, "jg_glow.png"))
    wrote.append("drawable-nodpi/jg_glow.png")


def grain():
    random.seed(7)
    S = 128
    im = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    px = im.load()
    for y in range(S):
        for x in range(S):
            v = random.randint(0, 255)
            a = random.randint(0, 26)
            px[x, y] = (v, v, v, a)
    im.save(os.path.join(NODPI, "jg_grain_png.png"))
    wrote.append("drawable-nodpi/jg_grain_png.png")


glow()
grain()

# rename: android needs jg_grain_png.png to be referenced as @drawable/jg_grain_png
print("layer-list drawables written:", len([x for x in wrote if "/" not in x]))
for x in sorted(wrote):
    print("  ", x)

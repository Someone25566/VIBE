import os
import re
import shutil
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
MAIN = os.path.join(ROOT, "app", "src", "main")
RES = os.path.join(MAIN, "res")
MANIFEST = os.path.join(MAIN, "AndroidManifest.xml")
HTML = os.path.join(MAIN, "assets", "index.html")

STYLES = ["glass", "spotify", "ios", "brutal", "editorial", "android", "discord", "github", "terminal", "fluent", "soft"]


def read_themes():
    src = open(HTML, encoding="utf-8").read()
    block = re.search(r"const THEMES=\[(.*?)\n\];", src, re.S).group(1)
    themes = []
    for m in re.finditer(r"\{id:'(\w+)',mode:'(\w+)',bg:'(#\w+)',c1:'(#\w+)',c2:'(#\w+)'", block):
        themes.append({"id": m.group(1), "mode": m.group(2), "bg": m.group(3), "c1": m.group(4), "c2": m.group(5)})
    return themes


def argb(hexcolor, alpha="FF"):
    return "#" + alpha + hexcolor.lstrip("#").upper()


def lum(hexcolor):
    h = hexcolor.lstrip("#")
    r, g, b = int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16)
    return (0.299 * r + 0.587 * g + 0.114 * b) / 255


def mix(a, b, t):
    a = a.lstrip("#")
    b = b.lstrip("#")
    out = ""
    for i in (0, 2, 4):
        x = int(a[i:i + 2], 16)
        y = int(b[i:i + 2], 16)
        out += "%02X" % round(x + (y - x) * t)
    return "#" + out


def on_color(bgcolor):
    return "#FFFFFF" if lum(bgcolor) < 0.6 else "#111111"


HEAD = (
    '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
    '    xmlns:aapt="http://schemas.android.com/aapt"\n'
    '    android:width="108dp"\n'
    '    android:height="108dp"\n'
    '    android:viewportWidth="108"\n'
    '    android:viewportHeight="108">\n'
)
TAIL = "</vector>\n"

BARS = [(32, 48, 60), (43, 40, 68), (54, 30, 78), (65, 40, 68), (76, 48, 60)]


def solid_bg(color):
    return HEAD + '    <path\n        android:pathData="M0,0h108v108h-108z"\n        android:fillColor="%s" />\n' % argb(color) + TAIL


def gradient_bg(c_a, c_b, c_c=None, angle=(0, 0, 108, 108)):
    items = '                <item android:color="%s" android:offset="0" />\n' % argb(c_a)
    if c_c:
        items += '                <item android:color="%s" android:offset="0.55" />\n' % argb(c_c)
    items += '                <item android:color="%s" android:offset="1" />\n' % argb(c_b)
    return (
        HEAD
        + '    <path android:pathData="M0,0h108v108h-108z">\n'
        + '        <aapt:attr name="android:fillColor">\n'
        + '            <gradient\n'
        + '                android:startX="%d"\n                android:startY="%d"\n                android:endX="%d"\n                android:endY="%d"\n                android:type="linear">\n' % angle
        + items
        + '            </gradient>\n        </aapt:attr>\n    </path>\n'
        + TAIL
    )


def radial_glow_bg(base, c1, c2):
    return (
        HEAD
        + '    <path\n        android:pathData="M0,0h108v108h-108z"\n        android:fillColor="%s" />\n' % argb(base)
        + '    <path android:pathData="M0,0h108v108h-108z">\n'
        + '        <aapt:attr name="android:fillColor">\n'
        + '            <gradient\n                android:centerX="24"\n                android:centerY="20"\n                android:gradientRadius="78"\n                android:type="radial">\n'
        + '                <item android:color="%s" android:offset="0" />\n' % argb(c1, "E6")
        + '                <item android:color="%s" android:offset="1" />\n' % argb(c1, "00")
        + '            </gradient>\n        </aapt:attr>\n    </path>\n'
        + '    <path android:pathData="M0,0h108v108h-108z">\n'
        + '        <aapt:attr name="android:fillColor">\n'
        + '            <gradient\n                android:centerX="88"\n                android:centerY="92"\n                android:gradientRadius="70"\n                android:type="radial">\n'
        + '                <item android:color="%s" android:offset="0" />\n' % argb(c2, "D9")
        + '                <item android:color="%s" android:offset="1" />\n' % argb(c2, "00")
        + '            </gradient>\n        </aapt:attr>\n    </path>\n'
        + TAIL
    )


def bars_fg(color, width=6.0, cap="round", alpha="FF", dx=0.0, dy=0.0):
    out = HEAD
    for x, y1, y2 in BARS:
        out += (
            '    <path\n        android:pathData="M%s,%sL%s,%s"\n        android:strokeColor="%s"\n        android:strokeWidth="%s"\n        android:strokeLineCap="%s" />\n'
            % (x + dx, y1 + dy, x + dx, y2 + dy, argb(color, alpha), width, cap)
        )
    return out


def bars_multi_fg(colors, width=6.0, cap="round", dx=0.0, dy=0.0):
    out = HEAD
    for i, (x, y1, y2) in enumerate(BARS):
        out += (
            '    <path\n        android:pathData="M%s,%sL%s,%s"\n        android:strokeColor="%s"\n        android:strokeWidth="%s"\n        android:strokeLineCap="%s" />\n'
            % (x + dx, y1 + dy, x + dx, y2 + dy, argb(colors[i % len(colors)]), width, cap)
        )
    return out


def brutal_fg(fill_a, fill_b, line):
    out = HEAD
    for i, (x, y1, y2) in enumerate(BARS):
        out += (
            '    <path\n        android:pathData="M%s,%sL%s,%s"\n        android:strokeColor="%s"\n        android:strokeWidth="9"\n        android:strokeLineCap="butt" />\n'
            % (x + 3, y1 + 3, x + 3, y2 + 3, argb(line))
        )
    for i, (x, y1, y2) in enumerate(BARS):
        out += (
            '    <path\n        android:pathData="M%s,%sL%s,%s"\n        android:strokeColor="%s"\n        android:strokeWidth="9"\n        android:strokeLineCap="butt" />\n'
            % (x, y1, x, y2, argb(line))
        )
        out += (
            '    <path\n        android:pathData="M%s,%sL%s,%s"\n        android:strokeColor="%s"\n        android:strokeWidth="5"\n        android:strokeLineCap="butt" />\n'
            % (x, y1 + 2, x, y2 - 2, argb(fill_a if i % 2 == 0 else fill_b))
        )
    return out


def squares_fg(c_hi, c_lo, c_mid):
    out = HEAD
    heights = [2, 3, 5, 3, 2]
    for i, (x, y1, y2) in enumerate(BARS):
        n = heights[i]
        for k in range(n):
            cy = 78 - k * 10.5 - 4
            col = c_hi if k == n - 1 else (c_mid if k >= n - 3 else c_lo)
            out += (
                '    <path\n        android:pathData="M%s,%sh8.5v8.5h-8.5z"\n        android:fillColor="%s" />\n'
                % (x - 4.25, cy - 4.25 + 4.25, argb(col))
            )
    return out


def mono_fg():
    return bars_fg("#FFFFFF", 6.0) + TAIL


def build(style, th):
    bg = th["bg"]
    c1 = th["c1"]
    c2 = th["c2"]
    dark = th["mode"] == "dark"
    if style == "glass":
        if dark:
            bgx = radial_glow_bg(bg, c1, c2)
            fg = bars_fg("#FFFFFF", 6.0, "round", "F2") + TAIL
        else:
            bgx = radial_glow_bg(mix(bg, c1, 0.35), mix(c1, "#000000", 0.25), mix(c2, "#000000", 0.2))
            fg = bars_fg("#FFFFFF", 6.0, "round", "F2") + TAIL
    elif style == "spotify":
        bgx = solid_bg(bg if dark else "#FFFFFF")
        fg = bars_fg(c1 if lum(c1) > 0.12 else c2, 7.0, "round") + TAIL
    elif style == "ios":
        bgx = gradient_bg(mix(c1, "#FFFFFF", 0.25), mix(c2, "#000000", 0.05), None, (54, 0, 54, 108))
        fg = bars_fg(on_color(mix(c1, c2, 0.5)), 5.0, "round") + TAIL
    elif style == "brutal":
        paper = bg if not dark else mix(bg, "#FFFFFF", 0.88)
        bgx = solid_bg(paper)
        fg = brutal_fg(c1, c2, "#111111") + TAIL
    elif style == "editorial":
        ink = "#F4F0E8" if dark else "#1A1816"
        bgx = solid_bg(bg)
        out = bars_multi_fg([ink, ink, c2, ink, ink], 3.0, "butt")
        out += '    <path\n        android:pathData="M26,84h56"\n        android:strokeColor="%s"\n        android:strokeWidth="1.6" />\n' % argb(ink)
        fg = out + TAIL
    elif style == "android":
        tone = mix(bg, c1, 0.22 if dark else 0.18)
        bgx = solid_bg(tone)
        fg = bars_fg(c1, 8.0, "round") + TAIL
    elif style == "discord":
        bgx = solid_bg(c1)
        fg = bars_fg(on_color(c1), 6.5, "round") + TAIL
    elif style == "terminal":
        bgx = solid_bg(bg if dark else mix(bg, "#000000", 0.04))
        fg = bars_fg(c1, 6.0, "butt") + TAIL
    elif style == "fluent":
        bgx = gradient_bg(mix(c1, "#FFFFFF", 0.15), mix(c2, "#000000", 0.1), None, (0, 0, 108, 108))
        fg = bars_fg(on_color(mix(c1, c2, 0.5)), 6.0, "round") + TAIL
    elif style == "soft":
        tone = mix(bg, "#FFFFFF", 0.07) if dark else mix(bg, "#FFFFFF", 0.5)
        bgx = solid_bg(tone)
        fg = bars_fg(c1, 7.0, "round", "F2") + TAIL
    else:
        bgx = solid_bg(bg if dark else "#F6F8FA")
        fg = squares_fg(c2, mix(bg, c2, 0.32) if dark else mix("#FFFFFF", c2, 0.3), mix(bg, c2, 0.62) if dark else mix("#FFFFFF", c2, 0.6)) + TAIL
    return bgx, fg


def alias_name(style, th):
    return "Icon_%s_%s" % (style, th["id"])


def adaptive(bg_ref, fg_ref):
    return (
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '    <background android:drawable="@drawable/%s" />\n'
        '    <foreground android:drawable="@drawable/%s" />\n'
        '    <monochrome android:drawable="@drawable/ic_launcher_mono" />\n'
        "</adaptive-icon>\n" % (bg_ref, fg_ref)
    )


def clean_generated():
    for d in ("drawable", "mipmap-anydpi-v26"):
        p = os.path.join(RES, d)
        if not os.path.isdir(p):
            continue
        for f in os.listdir(p):
            if f.startswith("icb_") or f.startswith("icf_") or f.startswith("ici_"):
                os.remove(os.path.join(p, f))


def main():
    themes = read_themes()
    if len(themes) < 20:
        sys.exit("themes parse failed")
    clean_generated()
    drawable = os.path.join(RES, "drawable")
    mipmap = os.path.join(RES, "mipmap-anydpi-v26")
    os.makedirs(drawable, exist_ok=True)
    os.makedirs(mipmap, exist_ok=True)
    with open(os.path.join(drawable, "ic_launcher_mono.xml"), "w", encoding="utf-8") as f:
        f.write(mono_fg())
    aliases = []
    for style in STYLES:
        for th in themes:
            key = "%s_%s" % (style, th["id"])
            bgx, fg = build(style, th)
            with open(os.path.join(drawable, "icb_%s.xml" % key), "w", encoding="utf-8") as f:
                f.write(bgx)
            with open(os.path.join(drawable, "icf_%s.xml" % key), "w", encoding="utf-8") as f:
                f.write(fg)
            with open(os.path.join(mipmap, "ici_%s.xml" % key), "w", encoding="utf-8") as f:
                f.write(adaptive("icb_%s" % key, "icf_%s" % key))
            aliases.append((alias_name(style, th), "ici_%s" % key))
    default = alias_name("glass", [t for t in themes if t["id"] == "aurora"][0])
    block = ""
    for name, icon in aliases:
        block += (
            '        <activity-alias\n'
            '            android:name=".%s"\n'
            '            android:enabled="%s"\n'
            '            android:exported="true"\n'
            '            android:icon="@mipmap/%s"\n'
            '            android:roundIcon="@mipmap/%s"\n'
            '            android:label="VIBE"\n'
            '            android:targetActivity=".MainActivity">\n'
            '            <intent-filter>\n'
            '                <action android:name="android.intent.action.MAIN" />\n'
            '                <category android:name="android.intent.category.LAUNCHER" />\n'
            '            </intent-filter>\n'
            '        </activity-alias>\n' % (name, "true" if name == default else "false", icon, icon)
        )
    src = open(MANIFEST, encoding="utf-8").read()
    src = re.sub(r"\n?\s*<!-- ICON-ALIASES-BEGIN -->.*?<!-- ICON-ALIASES-END -->\n?", "\n", src, flags=re.S)
    main_filter = (
        '            <intent-filter>\n'
        '                <action android:name="android.intent.action.MAIN" />\n'
        '                <category android:name="android.intent.category.LAUNCHER" />\n'
        '            </intent-filter>\n'
    )
    if main_filter in src:
        src = src.replace(main_filter, "", 1)
    marker = '        <service\n            android:name=".PlaybackService"'
    src = src.replace(marker, "        <!-- ICON-ALIASES-BEGIN -->\n" + block + "        <!-- ICON-ALIASES-END -->\n\n" + marker, 1)
    open(MANIFEST, "w", encoding="utf-8").write(src)
    print("themes", len(themes), "styles", len(STYLES), "aliases", len(aliases))


main()

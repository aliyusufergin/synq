#!/usr/bin/env python3
"""The repo's banner (README header and GitHub social preview, 1280×640): the icon's dotted rings
and "synq" spelled in dots on graphite, over a faint dot grid. Writes art/banner.svg; render it
with scripts/make-banner.sh. Reuses the ring geometry from art/icon.py."""
import math, os, runpy

here = os.path.dirname(os.path.abspath(__file__))
icon = runpy.run_path(os.path.join(here, "icon.py"), run_name="banner")  # also rewrites the icons, unchanged
W, H = 1280, 640
TOP, BOTTOM, WHITE, ORANGE = icon["TOP"], icon["BOTTOM"], icon["WHITE"], icon["ORANGE"]
FAINT, GREY = "#2c2c2c", "#8a8a8a"

# Lowercase dot glyphs: 5 wide, x-height rows 0-4, descender rows 5-6.
GLYPHS = {
    "s": [" ####", "#    ", " ### ", "    #", "#### "],
    "y": ["#   #", "#   #", "#   #", "#   #", " ####", "    #", " ### "],
    "n": ["#### ", "#   #", "#   #", "#   #", "#   #"],
    "q": [" ####", "#   #", "#   #", "#   #", " ####", "    #", "    #"],
}

dots = []
pitch = 20
for gy in range(pitch // 2, H, pitch):
    for gx in range(pitch // 2, W, pitch):
        dots.append((gx, gy, 2.2, FAINT))

# The rings, centred left; the icon's 824-unit square scaled down.
s, cx, cy = 0.62, 362, 265
for x, y, r, c in icon["ICON"]:
    dots.append((cx + x * s, cy + y * s, r * s, c))

# The wordmark, x-height centred on the rings.
p, r = 22, 8.5
left, top = cx + 172 + 70, cy - 2 * p
for i, ch in enumerate("synq"):
    for row, line in enumerate(GLYPHS[ch]):
        for col, cell in enumerate(line):
            if cell == "#":
                dots.append((left + (i * 6 + col) * p, top + row * p, r, ORANGE if ch == "q" else WHITE))

circles = "".join(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="{r:g}" fill="{c}"/>' for x, y, r, c in dots)
text = (f'<text x="{W / 2}" y="470" text-anchor="middle" font-family="Helvetica Neue, Helvetica, Arial" '
        f'font-size="32" fill="{GREY}">Android ↔ Mac, directly over your own network</text>')
with open(os.path.join(here, "banner.svg"), "w") as f:
    f.write(f'''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="{W}" height="{H}">
<defs><linearGradient id="bg" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="{TOP}"/><stop offset="1" stop-color="{BOTTOM}"/></linearGradient></defs>
<rect width="{W}" height="{H}" fill="url(#bg)"/>
{circles}
{text}
</svg>
''')
print("wrote art/banner.svg")

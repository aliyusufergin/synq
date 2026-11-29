#!/usr/bin/env python3
"""The .dmg window's background (600 × 380 pt): synq on the left, Applications on the right, a
dotted arrow between them on the phone screen's light palette. Writes art/dmg-background.svg;
scripts/make-dmg.sh renders it at 1× and 2×. Icon positions must match scripts/dmg-settings.py."""
import os
W, H = 600, 380
LEFT, RIGHT, Y = 160, 440, 170     # icon centres
BG, FAINT, ORANGE, TEXT = "#eeeeee", "#d6d6d6", "#ff4a1c", "#5f5f5f"
out = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="{W}" height="{H}">',
       f'<rect width="{W}" height="{H}" fill="{BG}"/>']
for y in range(10, H, 20):
    for x in range(10, W, 20):
        out.append(f'<circle cx="{x}" cy="{y}" r="1.6" fill="{FAINT}"/>')
# arrow: a row of dots growing towards Applications, then a dotted head
xs = list(range(LEFT + 82, RIGHT - 82 + 1, 16))
for i, x in enumerate(xs):
    out.append(f'<circle cx="{x}" cy="{Y}" r="{3 + 2.5 * i / (len(xs) - 1):.1f}" fill="{ORANGE}"/>')
tip = xs[-1]
for k in (1, 2):
    for s in (-1, 1):
        out.append(f'<circle cx="{tip - 14 * k}" cy="{Y + s * 14 * k}" r="5" fill="{ORANGE}"/>')
out.append(f'<text x="{W / 2}" y="{H - 58}" text-anchor="middle" font-family="-apple-system, Helvetica Neue, sans-serif" '
           f'font-size="15" fill="{TEXT}">Drag synq to Applications to install it</text>')
out.append('</svg>')
with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "dmg-background.svg"), "w") as f:
    f.write("".join(out))

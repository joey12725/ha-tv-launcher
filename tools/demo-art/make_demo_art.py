#!/usr/bin/env python3
"""Draws the launcher's demo artwork (invented titles, abstract scenes) as SVG and converts it to JPEG.

    python3 tools/demo-art/make_demo_art.py      # needs rsvg-convert and ImageMagick (magick)

Writes android/app/src/main/assets/demo/*.jpg. Everything is generated here from shapes and
gradients, so the images carry no third-party rights (they are covered by the repo's MIT licence).
"""
from __future__ import annotations

import math
import random
import subprocess
import tempfile
from pathlib import Path

OUT = Path(__file__).resolve().parents[2] / "android/app/src/main/assets/demo"
W, H = 1600, 900


def grad(gid: str, stops: list[tuple[float, str]], x2: str = "0", y2: str = "1") -> str:
    s = "".join(f'<stop offset="{o}" stop-color="{c}"/>' for o, c in stops)
    return f'<linearGradient id="{gid}" x1="0" y1="0" x2="{x2}" y2="{y2}">{s}</linearGradient>'


def ridge(rnd: random.Random, base: float, amp: float, color: str, w: int = W, h: int = H, step: int = 40) -> str:
    pts, phase = [], rnd.random() * 10
    for x in range(0, w + step, step):
        y = base - amp * (0.55 * math.sin(x / 210 + phase) + 0.3 * math.sin(x / 83 + phase * 2) + 0.15 * rnd.random())
        pts.append(f"{x},{y:.1f}")
    return f'<polygon points="0,{h} {" ".join(pts)} {w},{h}" fill="{color}"/>'


def stars(rnd: random.Random, n: int, ymax: float, w: int = W) -> str:
    return "".join(f'<circle cx="{rnd.random()*w:.0f}" cy="{rnd.random()*ymax:.0f}" r="{rnd.random()*1.8+.4:.1f}" '
                   f'fill="#fff" opacity="{rnd.random()*.7+.2:.2f}"/>' for _ in range(n))


def harbor(r):
    d = grad("sky", [(0, "#0b1030"), (.55, "#1d2b5c"), (1, "#3a3f6e")])
    body = f'<rect width="{W}" height="{H}" fill="url(#sky)"/>' + stars(r, 120, 420)
    body += '<circle cx="1180" cy="190" r="70" fill="#f4efd8"/><circle cx="1205" cy="175" r="68" fill="#1d2b5c" opacity=".25"/>'
    body += ridge(r, 560, 50, "#151b3d")
    body += f'<rect y="600" width="{W}" height="{H-600}" fill="#0d1330"/>'
    for x in range(80, W, 140):
        hgt = r.randint(90, 200)
        body += f'<rect x="{x}" y="{600-hgt}" width="{r.randint(50,90)}" height="{hgt}" fill="#10173a"/>'
        for _ in range(r.randint(2, 6)):
            lx, ly = x + r.randint(5, 45), 600 - r.randint(15, hgt - 10)
            body += f'<rect x="{lx}" y="{ly}" width="8" height="10" fill="#ffd27a" opacity=".9"/>'
            body += f'<rect x="{lx}" y="{1200-ly}" width="8" height="{r.randint(30,90)}" fill="#ffd27a" opacity=".18"/>'
    body += '<path d="M600 700 h260 l-30 40 h-200 z" fill="#05081a"/><rect x="700" y="640" width="10" height="60" fill="#05081a"/>'
    return d, body


def valley(r):
    d = grad("sky", [(0, "#f6c27a"), (.5, "#e07a3f"), (1, "#7a2e1c")])
    body = f'<rect width="{W}" height="{H}" fill="url(#sky)"/><circle cx="420" cy="330" r="120" fill="#ffe7b0" opacity=".9"/>'
    for base, amp, col in [(470, 120, "#b5532c"), (560, 110, "#8c3a22"), (660, 90, "#5e2516"), (770, 70, "#3a160d")]:
        body += ridge(r, base, amp, col)
    return d, body


def orbit(r):
    d = grad("sky", [(0, "#04040c"), (1, "#141432")]) + \
        '<radialGradient id="pl" cx=".35" cy=".35" r=".8"><stop offset="0" stop-color="#7fd1c7"/><stop offset=".6" stop-color="#2b6f8f"/><stop offset="1" stop-color="#0e2238"/></radialGradient>'
    body = f'<rect width="{W}" height="{H}" fill="url(#sky)"/>' + stars(r, 260, H)
    body += '<ellipse cx="980" cy="470" rx="430" ry="90" fill="none" stroke="#e9d8a6" stroke-width="10" opacity=".55" transform="rotate(-14 980 470)"/>'
    body += '<circle cx="980" cy="470" r="250" fill="url(#pl)"/>'
    body += '<path d="M 560 520 A 430 90 -14 0 0 1400 420" fill="none" stroke="#e9d8a6" stroke-width="10" opacity=".75" transform="rotate(-14 980 470)"/>'
    body += '<circle cx="330" cy="250" r="34" fill="#c9c4b8"/>'
    return d, body


def saltwater(r):
    d = grad("sky", [(0, "#bfe6f0"), (.5, "#8fcbdc"), (1, "#f2e5c9")])
    body = f'<rect width="{W}" height="{H}" fill="url(#sky)"/>'
    for base, amp, col in [(430, 18, "#3f9db5"), (520, 22, "#2c7f98"), (620, 26, "#1f6178"), (740, 30, "#154657")]:
        body += ridge(r, base, amp, col, step=20)
    body += '<circle cx="1250" cy="200" r="60" fill="#fff6dc" opacity=".9"/>'
    return d, body


def lanterns(r):
    d = grad("sky", [(0, "#1b0f2e"), (.6, "#4a2150"), (1, "#a1465a")]) + \
        '<radialGradient id="glow"><stop offset="0" stop-color="#ffd27a"/><stop offset=".45" stop-color="#ff9f4a" stop-opacity=".8"/><stop offset="1" stop-color="#ff9f4a" stop-opacity="0"/></radialGradient>'
    body = f'<rect width="{W}" height="{H}" fill="url(#sky)"/>' + stars(r, 60, 300)
    for _ in range(28):
        x, y, s = r.random() * W, r.random() * 700 + 50, r.random() * 30 + 14
        body += f'<circle cx="{x:.0f}" cy="{y:.0f}" r="{s*2.4:.0f}" fill="url(#glow)" opacity=".5"/>'
        body += f'<rect x="{x-s/2:.0f}" y="{y-s*.7:.0f}" width="{s:.0f}" height="{s*1.4:.0f}" rx="{s/4:.0f}" fill="#ffc46b"/>'
    body += ridge(r, 820, 40, "#120a1c")
    return d, body


def square(colors, shape):
    def f(r):
        d = grad("bg", [(0, colors[0]), (1, colors[1])], x2="1")
        body = f'<rect width="{W}" height="{H}" fill="url(#bg)"/>' + shape(r)
        return d, body
    return f


def rings(r):
    return "".join(f'<circle cx="800" cy="450" r="{60+i*55}" fill="none" stroke="#fff" stroke-width="6" opacity="{.5-i*.05:.2f}"/>' for i in range(9))


def bars(r):
    return "".join(f'<rect x="{220+i*100}" y="{450-(h:=r.randint(80,300))}" width="56" height="{2*h}" rx="28" fill="#fff" opacity=".75"/>' for i in range(12))


def dots(r):
    return "".join(f'<circle cx="{r.random()*W:.0f}" cy="{r.random()*H:.0f}" r="{r.random()*40+10:.0f}" fill="#fff" opacity="{r.random()*.5+.15:.2f}"/>' for _ in range(40))


SCENES = {
    "harbor": harbor, "valley": valley, "orbit": orbit, "saltwater": saltwater, "lanterns": lanterns,
    "playlist-sunday": square(("#f9a66c", "#f2d16b"), rings),
    "playlist-night": square(("#1e1b4b", "#7c3aed"), bars),
    "playlist-focus": square(("#065f46", "#34d399"), dots),
}


def main() -> None:
    OUT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        for i, (name, fn) in enumerate(SCENES.items()):
            defs, body = fn(random.Random(1000 + i))
            svg = Path(tmp, name + ".svg")
            svg.write_text(f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}"><defs>{defs}</defs>{body}</svg>')
            png = Path(tmp, name + ".png")
            subprocess.run(["rsvg-convert", "-o", str(png), str(svg)], check=True)
            size = "600x600^" if name.startswith("playlist") else f"{W}x{H}"
            subprocess.run(["magick", str(png), "-resize", size, "-gravity", "center", "-extent",
                            size.rstrip("^"), "-strip", "-quality", "82", str(OUT / f"{name}.jpg")], check=True)
            print("wrote", OUT / f"{name}.jpg")


if __name__ == "__main__":
    main()

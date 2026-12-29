#!/usr/bin/env python3
"""Generate legacy launcher PNG icons (mipmaps) for GeoGebra Classic wrapper.

The geometry mirrors res/drawable/ic_launcher_foreground.xml (108x108 viewport):
  - x axis: y=72, x in [27, 81]
  - y axis: x=54, y in [24, 86]
  - parabola: start (31,76), control (54,6), end (77,76)
  - vertex dot: (54,41), radius 3.6, amber
"""
from pathlib import Path

from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "app" / "src" / "main" / "res"

DENSITIES = {
    "mdpi": 48,
    "hdpi": 72,
    "xhdpi": 96,
    "xxhdpi": 144,
    "xxxhdpi": 192,
}

SS = 4  # supersampling factor
BASE = 1024  # design canvas in px (maps to 108 viewport units)


def lerp(a, b, t):
    return a + (b - a) * t


def quad_point(p0, p1, p2, t):
    """Quadratic Bezier point."""
    x = (1 - t) ** 2 * p0[0] + 2 * (1 - t) * t * p1[0] + t ** 2 * p2[0]
    y = (1 - t) ** 2 * p0[1] + 2 * (1 - t) * t * p1[1] + t ** 2 * p2[1]
    return x, y


def make_gradient(size, c0=(0x7C, 0x6D, 0xFF), c1=(0x4A, 0x3D, 0xD0)):
    """Diagonal linear gradient image."""
    w = h = size
    img = Image.new("RGB", (w, h))
    px = img.load()
    denom = float((w - 1) + (h - 1))
    for y in range(h):
        for x in range(w):
            t = (x + y) / denom
            px[x, y] = (
                int(lerp(c0[0], c1[0], t)),
                int(lerp(c0[1], c1[1], t)),
                int(lerp(c0[2], c1[2], t)),
            )
    return img


def draw_design(size, shape="square", scale_glyph=1.0):
    """Render the icon at `size` px with supersampling."""
    big = size * SS
    u = big / 108.0  # one viewport unit in px

    # --- background (gradient) ---
    bg = make_gradient(big).convert("RGBA")

    # --- glyph layer (transparent) ---
    glyph = Image.new("RGBA", (big, big), (0, 0, 0, 0))
    gd = ImageDraw.Draw(glyph)

    def P(x, y):
        """Viewport coordinate -> px, with optional glyph scale around center (54,54)."""
        cx, cy = 54.0, 54.0
        x = cx + (x - cx) * scale_glyph
        y = cy + (y - cy) * scale_glyph
        return x * u, y * u

    white = (255, 255, 255, 255)
    amber = (0xFF, 0xC9, 0x4D, 255)

    # axes (round caps drawn as line + end circles)
    def thick_line(p0, p1, width_u, color=white):
        x0, y0 = P(*p0)
        x1, y1 = P(*p1)
        w = max(2, int(round(width_u * u * scale_glyph)))
        gd.line([(x0, y0), (x1, y1)], fill=color, width=w)
        r = w / 2.0
        gd.ellipse([x0 - r, y0 - r, x0 + r, y0 + r], fill=color)
        gd.ellipse([x1 - r, y1 - r, x1 + r, y1 + r], fill=color)

    thick_line((27, 72), (81, 72), 2.4)
    thick_line((54, 86), (54, 24), 2.4)

    # arrow heads
    def arrow(points):
        gd.polygon([P(*p) for p in points], fill=white)

    arrow([(82.6, 72), (77.8, 69.4), (77.8, 74.6)])
    arrow([(54, 22.4), (51.4, 27.2), (56.6, 27.2)])

    # parabola: sampled polyline with round joints + round caps
    p0, p1, p2 = (31, 76), (54, 6), (77, 76)
    steps = 120
    pts = [P(*quad_point(p0, p1, p2, i / steps)) for i in range(steps + 1)]
    pw = max(2, int(round(4.4 * u * scale_glyph)))
    gd.line(pts, fill=white, width=pw, joint="curve")
    r = pw / 2.0
    # 每个采样点补圆，消除粗折线拐角处的缺口
    for (x, y) in pts:
        gd.ellipse([x - r, y - r, x + r, y + r], fill=white)

    # vertex dot (amber)
    vx, vy = P(54, 41)
    vr = 3.6 * u * scale_glyph
    gd.ellipse([vx - vr, vy - vr, vx + vr, vy + vr], fill=amber)

    # --- composite glyph over background ---
    bg.alpha_composite(glyph)

    # --- mask ---
    mask = Image.new("L", (big, big), 0)
    md = ImageDraw.Draw(mask)
    if shape == "circle":
        inset = int(big * 0.02)
        md.ellipse([inset, inset, big - inset, big - inset], fill=255)
    else:
        md.rounded_rectangle([0, 0, big - 1, big - 1], radius=int(big * 0.215), fill=255)

    out = Image.new("RGBA", (big, big), (0, 0, 0, 0))
    out.paste(bg, (0, 0), mask)
    return out.resize((size, size), Image.LANCZOS)


def main():
    for density, size in DENSITIES.items():
        folder = RES / f"mipmap-{density}"
        folder.mkdir(parents=True, exist_ok=True)
        draw_design(size, "square").save(folder / "ic_launcher.png")
        draw_design(size, "circle", scale_glyph=1.06).save(folder / "ic_launcher_round.png")
        print("wrote", folder)

    # 512px preview for README / store listing
    preview = ROOT / "tools" / "icon_preview_512.png"
    draw_design(512, "square").save(preview)
    print("wrote", preview)


if __name__ == "__main__":
    main()

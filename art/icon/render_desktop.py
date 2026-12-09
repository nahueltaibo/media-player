"""Renders the desktop icons from the geometry in media-player.svg (edit both together).

Usage: python art/icon/render_desktop.py   (from the repo root; needs Pillow)
"""
from pathlib import Path
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parents[2]
GROUND, AMBER, CREAM, GROOVE = (17, 19, 23), (245, 166, 35), (243, 240, 234), (26, 18, 6, 56)
SS = 8  # supersampling factor


def render(size: int) -> Image.Image:
    px = size * SS
    s = px / 72  # the launcher-visible 72 units of the 108 grid
    p = lambda x, y: ((x - 18) * s, (y - 18) * s)
    img = Image.new("RGBA", (px, px), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle((0, 0, px - 1, px - 1), radius=px * 0.22, fill=GROUND)

    def circle(cx, cy, r, **kw):
        (x0, y0), (x1, y1) = p(cx - r, cy - r), p(cx + r, cy + r)
        d.ellipse((x0, y0, x1, y1), **kw)

    circle(63, 54, 18, fill=AMBER)
    if size >= 48:  # the groove turns to mush below this
        overlay = Image.new("RGBA", img.size, (0, 0, 0, 0))
        (x0, y0), (x1, y1) = p(52, 43), p(74, 65)
        ImageDraw.Draw(overlay).ellipse((x0, y0, x1, y1), outline=GROOVE, width=max(1, round(s)))
        img.alpha_composite(overlay)
        d = ImageDraw.Draw(img)
    circle(63, 54, 3.5, fill=GROUND)
    d.rounded_rectangle((*p(27, 36), *p(63, 72)), radius=4 * s, fill=CREAM)
    tri = [p(41, 47), p(41, 61), p(52, 54)]
    w = 2.5 * s
    d.polygon(tri, fill=AMBER)
    d.line(tri + [tri[0]], fill=AMBER, width=round(w), joint="curve")
    for x, y in tri:
        d.ellipse((x - w / 2, y - w / 2, x + w / 2, y + w / 2), fill=AMBER)
    return img.resize((size, size), Image.LANCZOS)


if __name__ == "__main__":
    out = ROOT / "desktopApp"
    render(512).save(out / "icons/MediaPlayer.png")
    render(256).save(out / "src/main/resources/icon.png")
    sizes = [16, 24, 32, 48, 64, 128, 256]
    big = render(256)
    big.save(out / "icons/MediaPlayer.ico", sizes=[(n, n) for n in sizes],
             append_images=[render(n) for n in sizes[:-1]])

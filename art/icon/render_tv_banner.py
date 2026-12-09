"""Renders the Android TV home-screen banner: the icon and the app's name on the icon's ground.

Usage: python art/icon/render_tv_banner.py   (from the repo root; needs Pillow)
"""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont

from render_desktop import CREAM, GROUND, ROOT, SS, render

W, H = 320, 180  # Android TV's banner size, an xhdpi drawable
img = Image.new("RGBA", (W * SS, H * SS), GROUND + (255,))
icon = render(96 * SS)
img.alpha_composite(icon, (24 * SS, (H * SS - icon.height) // 2))
font = ImageFont.truetype(str(ROOT / "ui/design/src/commonMain/composeResources/font/space_grotesk.ttf"), 34 * SS)
font.set_variation_by_name("Bold")
d = ImageDraw.Draw(img)
x = 132 * SS
d.text((x, H * SS / 2), "Media", font=font, fill=CREAM, anchor="ls")
d.text((x, H * SS / 2 + 4 * SS), "Player", font=font, fill=CREAM, anchor="lt")
out = ROOT / "androidApp/src/main/res/drawable-xhdpi"
out.mkdir(parents=True, exist_ok=True)
img.convert("RGB").resize((W, H), Image.LANCZOS).save(out / "tv_banner.png", optimize=True)

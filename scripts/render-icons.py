#!/usr/bin/env python3
"""Writes the launcher icon mipmaps from the website repository's brand/ folder (needs Pillow).

    python3 scripts/render-icons.py <path to SKonstruct.github.io/brand>

The adaptive foreground and monochrome layers are the brand's 432 px files scaled to each density. The ground is not
baked in: values/ic_launcher_background.xml is white and values-night/ is black, so it follows the system theme. The
legacy ic_launcher and ic_launcher_round (shown only where an adaptive icon cannot be) are the black-ground icon.
"""
import sys
from pathlib import Path

from PIL import Image, ImageDraw

RES = Path(__file__).resolve().parent.parent / "launcher/app/src/main/res"
DENSITIES = {"mdpi": 1, "hdpi": 1.5, "xhdpi": 2, "xxhdpi": 3, "xxxhdpi": 4}
RADIUS = 0.225
SS = 4


def mask(n, round_):
    m = Image.new("L", (n * SS, n * SS), 0)
    box = [0, 0, n * SS - 1, n * SS - 1]
    d = ImageDraw.Draw(m)
    d.ellipse(box, fill=255) if round_ else d.rounded_rectangle(box, radius=n * SS * RADIUS, fill=255)
    return m.resize((n, n), Image.LANCZOS)


def main(brand):
    icon = Image.open(brand / "icon/icon-1024.png").convert("RGBA")
    for dpi, k in DENSITIES.items():
        out = RES / f"mipmap-{dpi}"
        layer = round(108 * k)
        for name in ("ic_launcher_foreground", "ic_launcher_monochrome"):
            Image.open(brand / f"icon/android/{name}.webp").convert("RGBA").resize((layer, layer), Image.LANCZOS).save(
                out / f"{name}.webp", lossless=True, exact=True, quality=100, method=6
            )
        n = round(48 * k)
        for name, round_ in (("ic_launcher", False), ("ic_launcher_round", True)):
            tile = icon.resize((n, n), Image.LANCZOS)
            tile.putalpha(mask(n, round_))
            tile.save(out / f"{name}.webp", lossless=True, exact=True, quality=100, method=6)
    print("wrote the mipmaps in", RES)


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    main(Path(sys.argv[1]))

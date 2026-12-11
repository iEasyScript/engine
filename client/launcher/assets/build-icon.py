"""Builds the launcher's icon assets from the owner's medallion artwork.

python build-icon.py [artwork.jpg]   (default: ../../../../icon-gold-x.jpg)

Writes projectx.ico, projectx-64.rgba (the window icon outside Windows) and the --crest data URI in ui/style.css.
"""

import base64
import io
import re
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter

HERE = Path(__file__).resolve().parent
DEFAULT_ARTWORK = HERE.parents[3] / "icon-gold-x.jpg"
ICO_SIZES = (16, 24, 32, 48, 64, 128, 256)
MASTER = 1024
MASK_SUPERSAMPLE = 4
BACKGROUND_THRESHOLD = 40
EDGE_INSET = 0.004
CREST_SIZE = 160
RGBA_ICON_SIZE = 64


def medallion_box(image):
    grey = image.convert("L").point(lambda v: 255 if v > BACKGROUND_THRESHOLD else 0)
    left, top, right, bottom = grey.getbbox()
    cx, cy = (left + right) / 2, (top + bottom) / 2
    radius = max(right - left, bottom - top) / 2
    return cx, cy, radius


def circular_mask(size):
    big = size * MASK_SUPERSAMPLE
    inset = big * EDGE_INSET
    mask = Image.new("L", (big, big), 0)
    ImageDraw.Draw(mask).ellipse((inset, inset, big - inset, big - inset), fill=255)
    return mask.resize((size, size), Image.LANCZOS)


def master_image(artwork):
    image = Image.open(artwork).convert("RGB")
    cx, cy, radius = medallion_box(image)
    square = image.crop((round(cx - radius), round(cy - radius), round(cx + radius), round(cy + radius)))
    square = square.resize((MASTER, MASTER), Image.LANCZOS).convert("RGBA")
    square.putalpha(circular_mask(MASTER))
    return square


def frame(master, size):
    image = master.resize((size, size), Image.LANCZOS)
    if size <= 48:
        alpha = image.getchannel("A")
        image = image.filter(ImageFilter.UnsharpMask(radius=1, percent=70, threshold=2))
        image.putalpha(alpha)
    return image


def write_ico(master, path):
    frames = [frame(master, size) for size in ICO_SIZES]
    largest = frames[-1]
    largest.save(path, format="ICO", sizes=[(s, s) for s in ICO_SIZES], append_images=frames[:-1])


def write_rgba(master, path):
    path.write_bytes(frame(master, RGBA_ICON_SIZE).tobytes())


def crest_uri(master):
    buffer = io.BytesIO()
    master.resize((CREST_SIZE, CREST_SIZE), Image.LANCZOS).save(buffer, format="PNG", optimize=True)
    return "data:image/png;base64," + base64.b64encode(buffer.getvalue()).decode("ascii")


def write_crest(master, stylesheet):
    css = stylesheet.read_text(encoding="utf-8")
    updated, count = re.subn(r'--crest: url\("[^"]*"\);', '--crest: url("' + crest_uri(master) + '");', css)
    if count != 1:
        raise SystemExit(f"expected one --crest declaration in {stylesheet}, found {count}")
    stylesheet.write_text(updated, encoding="utf-8", newline="\n")


def main():
    artwork = Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_ARTWORK
    master = master_image(artwork)
    write_ico(master, HERE / "projectx.ico")
    write_rgba(master, HERE / "projectx-64.rgba")
    write_crest(master, HERE.parent / "ui" / "style.css")
    print("wrote projectx.ico, projectx-64.rgba and the crest in ui/style.css")


if __name__ == "__main__":
    main()

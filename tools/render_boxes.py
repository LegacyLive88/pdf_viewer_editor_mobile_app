#!/usr/bin/env python3
"""
Draws parts of the box fixtures with PDFium and stores the pictures for the app's JVM tests.

The app finds boxes to tick by looking at the picture its renderer makes of a page
(app/.../render/BoxFinder.kt). Android's renderer is PDFium, which does not exist on the JVM,
so the tests of that code run on pictures made here, with the same engine on a desktop.

Each picture is a gzip file holding
    width, height    two 32-bit integers, big-endian
    left, top        where in the page the picture begins, in points as displayed (two floats)
    across, down     pixels per point, across the page and down it (two floats)
    width*height*3   bytes: red, green, blue of every pixel, row by row

The two scales are not quite the same, and not quite 6: PDFium draws a page into a whole
number of pixels, so a page that is 841.89 points high is drawn 5052 pixels high, a
hundredth of a per cent larger than asked. In the far corner of a page that is half a pixel.

Run from the repository root after changing the fixtures:   python3 tools/render_boxes.py
"""
import gzip
import os
import struct

import pypdfium2

HERE = os.path.dirname(os.path.abspath(__file__))
FIXTURES = os.path.join(HERE, "..", "pdfcore", "src", "test", "resources", "fixtures")
OUT = os.path.join(HERE, "..", "app", "src", "test", "resources", "pictures")
SCALE = 6

# name: (file, page, left, top, right, bottom) in points of the page as displayed
PICTURES = {
    # every box of the first page, and the paragraph below them
    "boxes-page1": ("boxes.pdf", 0, 20, 60, 190, 650),
    # the things in it that are no boxes
    "boxes-none": ("boxes.pdf", 0, 20, 400, 400, 500),
    # the box in the far corner of the page
    "boxes-corner": ("boxes.pdf", 0, 440, 730, 595.276, 841.89),
    # the page that is displayed turned
    "boxes-turned": ("boxes.pdf", 1, 40, 40, 300, 220),
    # the scan
    "boxes-scan": ("boxes.pdf", 2, 30, 60, 190, 250),
}


def render(name, file, page_index, left, top, right, bottom):
    pdf = pypdfium2.PdfDocument(os.path.join(FIXTURES, file))
    page = pdf[page_index]
    image = page.render(scale=SCALE).to_pil().convert("RGB")
    page_width, page_height = page.get_size()
    across, down = image.width / page_width, image.height / page_height
    x0, y0 = int(round(left * across)), int(round(top * down))
    x1, y1 = min(image.width, int(round(right * across))), min(image.height, int(round(bottom * down)))
    part = image.crop((x0, y0, x1, y1))
    data = struct.pack(">iiffff", part.width, part.height, x0 / across, y0 / down, across, down) + part.tobytes()
    path = os.path.join(OUT, name + ".px.gz")
    with open(path, "wb") as raw:
        # (no file name and no time in the header: the same picture gives the same bytes)
        with gzip.GzipFile(filename="", mode="wb", fileobj=raw, compresslevel=9, mtime=0) as packed:
            packed.write(data)
    print("%-14s %4d x %4d   %7d bytes" % (name, part.width, part.height, os.path.getsize(path)))
    return part


def main():
    os.makedirs(OUT, exist_ok=True)
    for name, spec in PICTURES.items():
        render(name, *spec)


if __name__ == "__main__":
    main()

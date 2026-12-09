#!/usr/bin/env python3
"""Checks every PDF written by the pdfcore tests with independent PDF implementations.

The unit tests prove that the engine can read back what it wrote. That is necessary but not
sufficient: the engine could be consistently wrong. This script re-examines the same files with
four implementations that share no code with it:

    PDFium   (pypdfium2)  - the engine behind Chrome and Android's PdfRenderer
    MuPDF    (pymupdf)
    qpdf     (pikepdf)    - strict structural checker
    Poppler  (pdftotext)

For each artifact `<name>.pdf` there is a `<name>.json` written by the test (see
PdfTestBase.publish) that states what must be true:

    pages              page count
    must_contain       text that has to be extractable per page
    must_not_contain   text that has to be gone per page
    text_gone          per page: text of which the page has one occurrence fewer than the same
                       page of the original (for text that repeats itself, where "gone" cannot
                       be asked)
    text_come          per page: text of which the page has one occurrence more than the same
                       page of the original - or just one, on a page named in new_pages
    highlights         expected highlight boxes, "page:left,top,right,bottom" in display space
    highlight_count    number of highlight annotations per page
    marked             boxes of marks that must lie on certain words:
                       "page|kind|left,top,right,bottom|words" (display space); kind is
                       Highlight, Underline, StrikeOut, Squiggly or Link
    original           file whose bytes the artifact must start with (incremental save)
    changed_areas      boxes "page:left,top,right,bottom" where an edit removed or put text
    moved_areas        boxes "page:left,top,right,bottom:down" (display space, as the page was):
                       what was in the box is now `down` points lower (higher when negative),
                       because the paragraph above it became longer or shorter
    carried_areas      boxes "page:left,top,right,bottom:to:dx,dy" (display space, as the page
                       was): what was in the box is now on page `to`, moved by dx, dy from
                       where it stood on its own page, because its page was full
    new_pages          pages of the artifact that an edit added: they show nothing but what
                       was carried to them and what changed_areas names
    unchanged_pages    pages that must look exactly like the original
    same_pages         page of the artifact -> page of the earlier document it must look like
                       (pages that moved because others were deleted or added)
    reference          the earlier document, when the artifact is a rewritten copy and not
                       that document with something appended
    pages_from         page of the artifact -> [file, page] it was copied from
    page_labels        the label every page must have ("ii", "7")
    page_sizes         "widthxheight" of every page as displayed
    bookmarks          "title>page" of every bookmark in order, one dot in front per level
                       below the first, page -1 when it does not lead to a page
    links              "page>target" of every link; target is a page or "uri"
    fields             full names of the form fields, sorted
    form_values        name of a tick box or option group -> the state it must be in: "Off",
                       or the name of what is ticked or chosen
    absent             words that must not be anywhere in the file, however one looks
    single_revision    the file was written in one go: nothing appended, no note of this app
    layers             name of every layer -> whether it is shown when the document is opened
    attachments        names of the files attached to the document, sorted
    tagged             whether the document has a structure for screen readers
    pictures           pictures put on pages since the original, in the order they were placed
                       and with nothing else done in between:
                       {"page", "box": [left, top, right, bottom] in display space, "file"};
                       the file holds width and height (two 32-bit numbers) and then red,
                       green, blue and opacity of every pixel, row by row from the top
    outlines           boxes drawn on a page whose inside was covered with a patch:
                       {"page", "box": the rectangle its lines run along, in display space,
                       "line": how wide those lines are, in points}

Checks per artifact:
  * qpdf opens it without recovery and reports no structural problems
  * the bytes of the original are an untouched prefix
  * PDFium, MuPDF and Poppler agree on page count and the text expectations
  * PDFium reports the expected highlight annotations at the expected place; the place is
    computed with PDFium's own page-to-device mapping, so page rotation and crop boxes are
    verified independently of the engine's geometry code
  * rendered with PDFium, each highlight box is actually tinted and the text in it is still dark
  * a mark that must lie on certain words (after the paragraph under it was edited): PDFium
    has an annotation of that kind with a box at that place, MuPDF has one whose rectangle
    holds it, and the characters each of the two reads inside the box - those whose middle
    is in it, placed with the program's own mapping of the page - spell exactly those words:
    no letter of a neighbouring word is in the box and none of its own is outside. Drawn
    with and without annotations by both, the box is tinted (a highlight) or has a line
    along it (an underline, a strike-out, a squiggly line) - also where the mark's own
    drawing was made by the engine and not left to the viewer
  * rendered with PDFium, an edited page is pixel-identical to the original everywhere outside
    the edited area, and pages listed as unchanged are identical altogether
  * rendered with PDFium, MuPDF and Poppler, what an edit moved looks at its new place exactly
    as it looked at its old one
  * pages that moved, or were copied from another file, look and read exactly like the page
    they came from (PDFium), and page labels, page sizes and bookmarks are what the test
    expects according to both PDFium and MuPDF
  * a picture that was put on a page: the file is cut back to what it was just before the
    picture was placed and to what it was just after (every edit is one addition to the file,
    so all its earlier states are in it). Inside the picture's box the later page must look
    like the earlier one with the picture laid over it - upright, fully opaque where the
    picture is, not cut off - and everywhere else exactly like the earlier one. This is asked
    of PDFium, MuPDF and Poppler, each compared with its own drawing of the earlier state, so
    it also holds on pages that are turned, cropped, or whose content left a coordinate
    system, a clipping area, transparency or a hidden layer in force, and for a picture placed
    on top of another. It is what the app's own check of a signature does with the renderer
    of the phone, down to the size the part of the page is drawn in and the way the drawings
    are compared (see check_picture and shows_picture), so that what is measured here says
    something about that check. One thing the app does besides is left out on purpose: it
    also looks where a renderer would draw the picture that fits a page into whole points,
    as Android's does in some versions. Here a picture is looked for where the file says
    and nowhere else - also on pages like A4, whose size is not whole points - so the
    engine's coordinates are held to the page's true size by three renderers
  * a box whose inside was covered keeps its lines: PDFium, MuPDF and Poppler each draw the
    box before and after - at the size of a phone's screen, where a line is a pixel or two
    wide, and zoomed in - and every side must still have most of its ink. A patch ends where
    a line begins, the two share a pixel, and what becomes of that pixel is up to the
    renderer; a patch written as a plain rectangle is drawn on whole pixels by some, a pixel
    larger than it is (see check_outline). The same files with their patches rewritten that
    way are measured as well, to show that the check would notice
  * words that must be gone are looked for in the bytes of the file, in every stream found by
    scanning those bytes (so also in what an earlier revision held and nothing refers to any
    more), in every object qpdf and MuPDF list, and in the text PDFium, MuPDF and Poppler
    extract from all pages

Usage:
    ./gradlew :pdfcore:testDebugUnitTest
    python3 tools/cross_validate.py [artifact-dir] [--render out-dir] [--pictures]

    --render out-dir   also writes a PNG of every page, for looking at
    --pictures         prints, for every placed picture and renderer, how far the drawing was
                       from what was expected, and for every covered box how much of its
                       lines is left (the figures behind the summary lines)

Requirements (dev machine only): pip install pypdfium2 pymupdf pikepdf numpy ; poppler-utils
"""
import base64
import ctypes
import json
import math
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import warnings
import zlib

warnings.filterwarnings("ignore")

args = [a for a in sys.argv[1:]]
render_dir = None
if "--render" in args:
    i = args.index("--render")
    render_dir = os.path.abspath(args[i + 1])
    del args[i:i + 2]
    os.makedirs(render_dir, exist_ok=True)
report_pictures = "--pictures" in args
if report_pictures:
    args.remove("--pictures")
ROOT = os.path.abspath(args[0] if args else os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", "pdfcore", "build", "test-artifacts"))

import numpy as np  # noqa: E402
import pikepdf  # noqa: E402
import pypdfium2 as pdfium  # noqa: E402
import pypdfium2.raw as raw  # noqa: E402

try:
    import pymupdf  # noqa: E402
except ImportError:  # older installs
    import fitz as pymupdf  # noqa: E402

PDFTOTEXT = shutil.which("pdftotext")
PDFTOPPM = shutil.which("pdftoppm")
SCALE = 2.0
failures = []
checked = 0
# How far the drawing of a placed picture was from what was expected, per renderer: the
# largest value seen where the picture was placed, as a share of what the picture adds to the
# page (see shows_picture), and how many pictures had to be looked for a pixel around.
picture_error = {}
pictures_looked_for = {}
pictures_checked = 0

# How a placed picture is looked at. The same figures as in the app's check of a signature
# (PlatformRasterizer and RenderComparison there): keep the two in step.
PICTURE_SIDE = 800.0   # pixels along the longer side of the part of the page that is drawn ...
PICTURE_FINEST = 8.0   # ... but no more than this many pixels to a point
PICTURE_MARGIN = 4.0   # points drawn around the picture
PICTURE_WINDOW = 16    # side of the squares whose sums are compared, in pixels
PICTURE_LIMIT = 0.3    # further off than this, a picture does not count as shown

# How the lines of a covered box are looked at (see check_outline).
OUTLINE_SCALES = (1.764, 3.0)  # pixels to a point: A4 across a phone's screen (1080 pixels less a margin), and zoomed in
OUTLINE_ENDS = 2.5             # points left out at both ends of a side: corners may be rounded, and marks reach into them
OUTLINE_INSIDE = 0.15          # points looked at on the inner side of a line: where a patch begins
OUTLINE_KEEPS = 0.75           # the share of its ink that every side of a box has to keep ...
OUTLINE_PIXEL = 0.85           # ... where its line is at least this many pixels wide; a finer one is measured and reported
# renderer -> [least share kept by any side, sum of shares, number of sides]: for the files as
# they are, for lines finer than a pixel in them, and for the same files with every patch
# rewritten as a plain rectangle
outline_kept = {}
outline_kept_fine = {}
outline_kept_as_rectangles = {}
outlines_checked = 0
moves_checked = 0
carries_checked = 0
texts_counted = 0
marks_checked = 0


def norm(s):
    """Whitespace-insensitive comparison: extractors differ in where they put spaces and breaks."""
    s = s.replace("\u00AD", "-").replace("\uFB01", "fi").replace("\uFB02", "fl").replace("\u00A0", " ")
    return re.sub(r"\s+", "", s)


def fail(artifact, msg):
    failures.append("%s: %s" % (artifact, msg))


def pdfium_text(doc, i):
    page = doc[i]
    tp = page.get_textpage()
    try:
        return tp.get_text_range()
    finally:
        tp.close()
        page.close()


def to_display(page, w, h, x, y):
    dx = ctypes.c_int()
    dy = ctypes.c_int()
    # Map through a large virtual device for sub-point precision.
    k = 100
    raw.FPDF_PageToDevice(page.raw, 0, 0, int(round(w * k)), int(round(h * k)), 0, x, y, ctypes.byref(dx), ctypes.byref(dy))
    return dx.value / k, dy.value / k


def pdfium_highlights(doc, i):
    """Returns [(left, top, right, bottom)] in display space for each quad of each highlight."""
    page = doc[i]
    w, h = page.get_size()
    boxes = []
    count = 0
    n = raw.FPDFPage_GetAnnotCount(page.raw)
    for a in range(n):
        annot = raw.FPDFPage_GetAnnot(page.raw, a)
        try:
            if raw.FPDFAnnot_GetSubtype(annot) != raw.FPDF_ANNOT_HIGHLIGHT:
                continue
            flags = raw.FPDFAnnot_GetFlags(annot)
            if flags & 2:
                continue
            count += 1
            for q in range(raw.FPDFAnnot_CountAttachmentPoints(annot)):
                qp = raw.FS_QUADPOINTSF()
                raw.FPDFAnnot_GetAttachmentPoints(annot, q, ctypes.byref(qp))
                pts = [to_display(page, w, h, qp.x1, qp.y1), to_display(page, w, h, qp.x2, qp.y2),
                       to_display(page, w, h, qp.x3, qp.y3), to_display(page, w, h, qp.x4, qp.y4)]
                xs = [p[0] for p in pts]
                ys = [p[1] for p in pts]
                boxes.append((min(xs), min(ys), max(xs), max(ys)))
        finally:
            raw.FPDFPage_CloseAnnot(annot)
    page.close()
    return count, boxes


MARK_KINDS = {
    "Highlight": raw.FPDF_ANNOT_HIGHLIGHT, "Underline": raw.FPDF_ANNOT_UNDERLINE,
    "StrikeOut": raw.FPDF_ANNOT_STRIKEOUT, "Squiggly": raw.FPDF_ANNOT_SQUIGGLY, "Link": raw.FPDF_ANNOT_LINK,
}


def pdfium_marks(doc, i, kind):
    """The boxes (left, top, right, bottom in display space) of every annotation of one kind on a
    page as PDFium has it: one for each line it marks, or its rectangle when it has only that."""
    page = doc[i]
    w, h = page.get_size()
    boxes = []
    for a in range(raw.FPDFPage_GetAnnotCount(page.raw)):
        annot = raw.FPDFPage_GetAnnot(page.raw, a)
        try:
            if raw.FPDFAnnot_GetSubtype(annot) != MARK_KINDS[kind]:
                continue
            corners = []
            n = raw.FPDFAnnot_CountAttachmentPoints(annot) if raw.FPDFAnnot_HasAttachmentPoints(annot) else 0
            for q in range(n):
                qp = raw.FS_QUADPOINTSF()
                raw.FPDFAnnot_GetAttachmentPoints(annot, q, ctypes.byref(qp))
                corners.append(((qp.x1, qp.y1), (qp.x2, qp.y2), (qp.x3, qp.y3), (qp.x4, qp.y4)))
            if not corners:
                rect = raw.FS_RECTF()
                raw.FPDFAnnot_GetRect(annot, ctypes.byref(rect))
                corners.append(((rect.left, rect.top), (rect.right, rect.bottom)))
            for points in corners:
                pts = [to_display(page, w, h, x, y) for x, y in points]
                boxes.append((min(p[0] for p in pts), min(p[1] for p in pts), max(p[0] for p in pts), max(p[1] for p in pts)))
        finally:
            raw.FPDFPage_CloseAnnot(annot)
    page.close()
    return boxes


def pdfium_chars_in(doc, i, box):
    """What PDFium reads inside a box (display space): the characters whose middle is in it."""
    page = doc[i]
    w, h = page.get_size()
    tp = page.get_textpage()
    out = []
    try:
        left, right, bottom, top = ctypes.c_double(), ctypes.c_double(), ctypes.c_double(), ctypes.c_double()
        for k in range(raw.FPDFText_CountChars(tp.raw)):
            ch = chr(raw.FPDFText_GetUnicode(tp.raw, k))
            if ch.isspace() or ord(ch) < 32 or ord(ch) == 0xFFFE:
                continue
            if not raw.FPDFText_GetCharBox(tp.raw, k, ctypes.byref(left), ctypes.byref(right), ctypes.byref(bottom), ctypes.byref(top)):
                continue
            x, y = to_display(page, w, h, (left.value + right.value) / 2, (bottom.value + top.value) / 2)
            if box[0] <= x <= box[2] and box[1] <= y <= box[3]:
                out.append(ch)
    finally:
        tp.close()
        page.close()
    return "".join(out)


def mupdf_chars_in(mu_page, box):
    """What MuPDF reads inside a box (display space): the characters whose middle is in it.
    (PyMuPDF gives places on the page as it is before it is turned; its own matrix turns them.)"""
    turn = mu_page.rotation_matrix
    out = []
    for block in mu_page.get_text("rawdict")["blocks"]:
        for line in block.get("lines", []):
            for span in line["spans"]:
                for c in span["chars"]:
                    if c["c"].isspace():
                        continue
                    x0, y0, x1, y1 = c["bbox"]
                    p = pymupdf.Point((x0 + x1) / 2, (y0 + y1) / 2) * turn
                    if box[0] <= p.x <= box[2] and box[1] <= p.y <= box[3]:
                        out.append(c["c"])
    return "".join(out)


def mupdf_marks(mu_page, kind):
    """The rectangle (display space) of every annotation of one kind on a page as MuPDF has it."""
    if kind == "Link":
        rects = [pymupdf.Rect(link["from"]) for link in mu_page.get_links()]
    else:
        rects = [a.rect for a in (mu_page.annots() or []) if a.type[1] == kind]
    out = []
    for r in rects:
        r = (r * mu_page.rotation_matrix).normalize()
        out.append((r.x0, r.y0, r.x1, r.y1))
    return out


def check_marked(name, items, doc, mu):
    """See "a mark that must lie on certain words" in the header."""
    global marks_checked
    drawn = {}

    def drawings(i):
        if i not in drawn:
            def mupdf(annots):
                pix = mu[i].get_pixmap(matrix=pymupdf.Matrix(SCALE, SCALE), alpha=False, annots=annots)
                return np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n)[:, :, :3].copy()
            drawn[i] = {"PDFium": (render(doc, i, True), render(doc, i, False)), "MuPDF": (mupdf(True), mupdf(False))}
        return drawn[i]

    for item in items:
        page_s, kind, box_s, words = item.split("|", 3)
        i = int(page_s)
        box = tuple(float(v) for v in box_s.split(","))
        where = "page %d: %s at %s" % (i, kind.lower(), box_s)
        marks_checked += 1
        # --- there is such a mark there
        found = pdfium_marks(doc, i, kind)
        if not any(all(abs(a[k] - box[k]) <= 0.6 for k in range(4)) for a in found):
            fail(name, "%s: PDFium has no such box (it has %s)" % (where, [tuple(round(v, 1) for v in a) for a in found]))
        held = mupdf_marks(mu[i], kind)
        if not any(a[0] - 0.6 <= box[0] and a[1] - 0.6 <= box[1] and a[2] + 0.6 >= box[2] and a[3] + 0.6 >= box[3] for a in held):
            fail(name, "%s: MuPDF has none whose rectangle holds it (it has %s)" % (where, [tuple(round(v, 1) for v in a) for a in held]))
        # --- and these words are in it, no letter more and none less
        for engine, read in (("PDFium", pdfium_chars_in(doc, i, box)), ("MuPDF", mupdf_chars_in(mu[i], box))):
            if norm(read) != norm(words):
                fail(name, "%s: %s reads %r in it, expected %r" % (where, engine, read, words))
        # --- and it is drawn there
        if kind == "Link":
            continue
        for engine, (with_annots, without) in drawings(i).items():
            l, t, r, b = [int(round(v * SCALE)) for v in box]
            l, t = max(l, 0), max(t, 0)
            r, b = min(r, with_annots.shape[1]), min(b, with_annots.shape[0])
            if r - l < 3 or b - t < 3:
                fail(name, "%s: the box is empty on the page %s draws" % (where, engine))
                continue
            region = with_annots[t:b, l:r, :3].astype(np.int32)
            plain = without[t:b, l:r, :3].astype(np.int32)
            changed = np.abs(region - plain).sum(axis=2) > 40
            if kind == "Highlight":
                background = plain.min(axis=2) > 235
                inner = np.zeros_like(background)
                inner[1:-1, 1:-1] = True
                ratio = (changed & background & inner).sum() / max((background & inner).sum(), 1)
                if ratio < 0.85:
                    fail(name, "%s: only %.0f%% of it is tinted as %s draws it" % (where, ratio * 100, engine))
            else:
                # a line along the box, whichever way its text runs: nearly every column
                # (or row) of the box has some of it
                along = max(changed.any(axis=0).mean(), changed.any(axis=1).mean())
                if along < 0.8:
                    fail(name, "%s: %s draws a line along only %.0f%% of it" % (where, engine, along * 100))


def render(doc, i, annots):
    page = doc[i]
    bitmap = page.render(scale=SCALE, may_draw_forms=False, draw_annots=annots)
    arr = bitmap.to_numpy().copy()
    page.close()
    # BGR(A/X) -> RGB
    if arr.shape[2] >= 3:
        arr = arr[:, :, [2, 1, 0]]
    return arr


def render_mupdf(mu_doc, i):
    pix = mu_doc[i].get_pixmap(matrix=pymupdf.Matrix(SCALE, SCALE), alpha=False, annots=False)
    return np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n)[:, :, :3].copy()


def render_poppler(path, i):
    with tempfile.TemporaryDirectory() as tmp:
        out = os.path.join(tmp, "page")
        # without annotations, like the other two: they lie on top of what the page itself shows
        subprocess.run([PDFTOPPM, "-r", str(72 * SCALE), "-f", str(i + 1), "-l", str(i + 1), "-cropbox", "-singlefile",
                        "-hide-annotations", "-png", path, out], check=True, capture_output=True)
        pix = pymupdf.Pixmap(out + ".png")
        a = np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n)
        return a[:, :, :3].copy() if pix.n >= 3 else np.repeat(a[:, :, :1], 3, axis=2)


def load_picture(path):
    data = open(path, "rb").read()
    w, h = struct.unpack(">II", data[:8])
    return np.frombuffer(data, dtype=np.uint8, count=w * h * 4, offset=8).reshape(h, w, 4).astype(np.float64)


def lay_over(base, picture, box):
    """
    The drawing `base` of a page (rows x columns x 3) with `picture` laid into `box` (left,
    top, right, bottom in pixels, fractions allowed): what a renderer should produce. Every
    pixel of the result takes the average of the part of the picture that falls on it, the
    way a careful renderer scales a picture down, and is mixed with what was there according
    to the picture's opacity.
    """
    out = base.astype(np.float64).copy()
    rows, columns = base.shape[:2]
    h, w = picture.shape[:2]
    left, top, right, bottom = box
    j0, j1 = max(int(np.floor(left)), 0), min(int(np.ceil(right)), columns)
    i0, i1 = max(int(np.floor(top)), 0), min(int(np.ceil(bottom)), rows)
    if j1 <= j0 or i1 <= i0:
        return out
    opacity = picture[:, :, 3:4] / 255.0
    # colour weighted by opacity, and opacity: these can be averaged; plain colour cannot
    weighted = np.concatenate([picture[:, :, :3] * opacity, opacity], axis=2)

    def average(a, edges, axis):
        n = a.shape[axis]
        first = np.zeros_like(np.take(a, [0], axis=axis))
        running = np.concatenate([first, np.cumsum(a, axis=axis)], axis=axis)
        e = np.clip(edges, 0, n)
        lo = np.minimum(np.floor(e).astype(int), n - 1)
        shape = [1] * a.ndim
        shape[axis] = -1
        at = np.take(running, lo, axis=axis) + (e - lo).reshape(shape) * (
            np.take(running, lo + 1, axis=axis) - np.take(running, lo, axis=axis))
        return np.diff(at, axis=axis) / np.diff(edges).reshape(shape)

    across = (np.arange(j0, j1 + 1) - left) / (right - left) * w
    down = (np.arange(i0, i1 + 1) - top) / (bottom - top) * h
    scaled = average(average(weighted, across, 1), down, 0)
    cover = scaled[:, :, 3:4]
    out[i0:i1, j0:j1, :] = scaled[:, :, :3] + (1 - cover) * out[i0:i1, j0:j1, :]
    return out


def window_sums(a, w=PICTURE_WINDOW):
    """The sums of `a` (rows x columns x channels) over every w x w square that reaches into it."""
    p = np.pad(a, ((w, w), (w, w), (0, 0)))
    c = np.cumsum(np.cumsum(p, axis=0), axis=1)
    c = np.pad(c, ((1, 0), (1, 0), (0, 0)))
    return c[w:, w:] - c[:-w, w:] - c[w:, :-w] + c[:-w, :-w]


def picture_off(before, after, expected, box):
    """
    How far `after` is from showing, inside `box` (pixels), what `expected` shows there, as a
    share of what the picture adds to the page: 0 when the drawing is exactly what was
    expected, 1 when the picture is not there at all, more when it is somewhere else or turned.

    Renderers differ in how they scale a picture, and they put it on whole pixels, which moves
    it by up to a pixel. So single pixels are not compared, and neither are the cells of a
    grid: a long thin line that lies on the border between two cells is in one of them for one
    renderer and in the other for the next. What is compared are the sums over every square
    of PICTURE_WINDOW pixels, wherever it lies.
    """
    rows, columns = before.shape[:2]
    left, top, right, bottom = box
    j0, j1 = max(int(np.floor(left)) - 2, 0), min(int(np.ceil(right)) + 2, columns)
    i0, i1 = max(int(np.floor(top)) - 2, 0), min(int(np.ceil(bottom)) + 2, rows)
    if j1 <= j0 or i1 <= i0:
        return 1.0
    wanted = expected[i0:i1, j0:j1] - before[i0:i1, j0:j1]
    wrong = after[i0:i1, j0:j1] - expected[i0:i1, j0:j1]
    signal = np.abs(window_sums(wanted)).sum()
    # a picture that adds next to nothing (all but transparent) cannot be told from none
    floor = float(wanted.size) * PICTURE_WINDOW * PICTURE_WINDOW
    return float(np.abs(window_sums(wrong)).sum() / max(signal, floor))


def shows_picture(before, after, expected_at, box):
    """
    Whether `after` shows the picture in `box`: (how far off it is where it was placed, the
    least found for it within a pixel of there). `expected_at(dx, dy)` is the drawing that is
    expected with the picture moved by that many pixels.

    A pixel around is only looked at when the picture is too far off where it was placed. A
    thin stroke beside a printed line in one place is on that line a pixel further down, where
    it adds nothing to the page; a picture that is a pixel off is where it was placed.
    """
    placed = picture_off(before, after, expected_at(0.0, 0.0), box)
    least = placed
    if placed > PICTURE_LIMIT:
        for dy in (-1.0, -0.5, 0.0, 0.5, 1.0):
            for dx in (-1.0, -0.5, 0.0, 0.5, 1.0):
                if dx or dy:
                    moved = [box[0] + dx, box[1] + dy, box[2] + dx, box[3] + dy]
                    least = min(least, picture_off(before, after, expected_at(dx, dy), moved))
    return placed, least


class Part:
    """A part of a page as one renderer draws it: its pixels, and where the page's points fall in them."""

    def __init__(self, pixels, sx, sy, ox, oy):
        self.pixels, self.sx, self.sy, self.ox, self.oy = pixels.astype(np.float64), sx, sy, ox, oy

    def box(self, b):
        return [b[0] * self.sx - self.ox, b[1] * self.sy - self.oy, b[2] * self.sx - self.ox, b[3] * self.sy - self.oy]


def part_pixels(area, s, width, height):
    """The whole pixels that `area` (points, as displayed) covers on a page drawn at `s` pixels to a point."""
    return (max(int(math.floor(area[0] * s)), 0), max(int(math.floor(area[1] * s)), 0),
            min(int(math.ceil(area[2] * s)), int(math.ceil(width * s))), min(int(math.ceil(area[3] * s)), int(math.ceil(height * s))))


def part_pdfium(doc, i, area, s):
    page = doc[i]
    width, height = page.get_width(), page.get_height()
    # PDFium is given the size of the whole page in pixels, and what to leave off on each side
    full_width, full_height = math.ceil(width * s), math.ceil(height * s)
    x0, y0, x1, y1 = part_pixels(area, s, width, height)
    crop = ((x0 - 0.25) / s, (full_height - y1 - 0.25) / s, (full_width - x1 - 0.25) / s, (y0 - 0.25) / s)
    arr = page.render(scale=s, crop=crop, may_draw_forms=False, draw_annots=False).to_numpy().copy()
    page.close()
    if arr.shape[0] != y1 - y0 or arr.shape[1] != x1 - x0:
        raise ValueError("PDFium drew %s for %s" % (arr.shape, (x0, y0, x1, y1)))
    return Part(arr[:, :, [2, 1, 0]], full_width / width, full_height / height, x0, y0)


def part_mupdf(mu_doc, i, area, s):
    page = mu_doc[i]
    x0, y0, x1, y1 = part_pixels(area, s, page.rect.width, page.rect.height)
    clip = pymupdf.Rect((x0 + 0.01) / s, (y0 + 0.01) / s, (x1 - 0.01) / s, (y1 - 0.01) / s)
    pix = page.get_pixmap(matrix=pymupdf.Matrix(s, s), clip=clip, alpha=False, annots=False)
    arr = np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n)[:, :, :3].copy()
    return Part(arr, s, s, pix.x, pix.y)


def part_poppler(path, i, area, s, width, height):
    x0, y0, x1, y1 = part_pixels(area, s, width, height)
    with tempfile.TemporaryDirectory() as tmp:
        out = os.path.join(tmp, "part")
        subprocess.run([PDFTOPPM, "-r", repr(72 * s), "-f", str(i + 1), "-l", str(i + 1), "-cropbox", "-singlefile",
                        "-x", str(x0), "-y", str(y0), "-W", str(x1 - x0), "-H", str(y1 - y0),
                        "-hide-annotations", "-png", path, out], check=True, capture_output=True)
        pix = pymupdf.Pixmap(out + ".png")
        a = np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n)
        arr = a[:, :, :3].copy() if pix.n >= 3 else np.repeat(a[:, :, :1], 3, axis=2)
    return Part(arr, s, s, x0, y0)


def additions(data, start):
    """
    Where every addition to a file ends. A file this app has edited is the document as it was
    (`start` bytes) and then one addition for every edit, each closed by an end-of-file mark;
    cut off after any of them, the file is the document as it was after that edit.
    """
    ends = []
    at = start
    while True:
        mark = data.find(b"%%EOF", at)
        if mark < 0:
            return ends
        at = mark + 5
        while data[at:at + 1] in (b"\r", b"\n"):
            at += 1
        ends.append(at)


def check_picture(name, item, picture, earlier_path, later_path):
    """
    One placed picture: `later_path` is the file with it, `earlier_path` the file as it was just
    before. The part of the page with the picture must show the picture laid over what was
    there, and the rest of the page must be what it was. That is asked of every renderer,
    compared with its own drawing of the earlier file - what the app asks of the phone's
    renderer before it keeps a signature.
    """
    global pictures_checked
    i, b = int(item["page"]), item["box"]
    docs = [pdfium.PdfDocument(earlier_path), pdfium.PdfDocument(later_path)]
    mus = [pymupdf.open(earlier_path), pymupdf.open(later_path)]
    try:
        page = docs[0][i]
        page_width, page_height = page.get_width(), page.get_height()
        page.close()
        area = [b[0] - PICTURE_MARGIN, b[1] - PICTURE_MARGIN, b[2] + PICTURE_MARGIN, b[3] + PICTURE_MARGIN]
        zoom = min(PICTURE_FINEST, PICTURE_SIDE / max(area[2] - area[0], area[3] - area[1]))
        parts = [("PDFium", part_pdfium(docs[0], i, area, zoom), part_pdfium(docs[1], i, area, zoom)),
                 ("MuPDF", part_mupdf(mus[0], i, area, zoom), part_mupdf(mus[1], i, area, zoom))]
        if PDFTOPPM:
            parts.append(("Poppler", part_poppler(earlier_path, i, area, zoom, page_width, page_height),
                          part_poppler(later_path, i, area, zoom, page_width, page_height)))
        for engine, before, after in parts:
            if before.pixels.shape != after.pixels.shape:
                fail(name, "page %d changed size according to %s" % (i, engine))
                continue
            box = before.box(b)

            def expected_at(dx, dy, before=before, box=box):
                return lay_over(before.pixels, picture, [box[0] + dx, box[1] + dy, box[2] + dx, box[3] + dy])

            where_placed, off = shows_picture(before.pixels, after.pixels, expected_at, box)
            picture_error[engine] = max(picture_error.get(engine, 0.0), where_placed)
            if off < where_placed:
                pictures_looked_for[engine] = pictures_looked_for.get(engine, 0) + 1
            if report_pictures:
                print("  %-8s %5.1f%%%s  %s page %d, %.0f x %.0f pt drawn at %.1f px/pt" % (
                    engine, where_placed * 100, "" if off == where_placed else " (%.1f%% a pixel beside)" % (off * 100),
                    name, i, b[2] - b[0], b[3] - b[1], zoom))
            if off > PICTURE_LIMIT:
                fail(name, "page %d: %s does not show the picture placed at (%.0f, %.0f)-(%.0f, %.0f) pt as it should "
                           "(off by %.0f%% of what the picture adds)" % (i, engine, b[0], b[1], b[2], b[3], off * 100))
        pictures_checked += 1
        # and outside the picture the page is what it was, for these renderers too
        drawings = [("PDFium", render(docs[0], i, False)[:, :, :3], render(docs[1], i, False)[:, :, :3]),
                    ("MuPDF", render_mupdf(mus[0], i), render_mupdf(mus[1], i))]
        if PDFTOPPM:
            drawings.append(("Poppler", render_poppler(earlier_path, i), render_poppler(later_path, i)))
        for engine, before, after in drawings:
            if before.shape != after.shape:
                fail(name, "page %d changed size according to %s" % (i, engine))
                continue
            different = np.abs(before.astype(np.int32) - after.astype(np.int32)).max(axis=2) > 40
            margin = 6 * SCALE
            different[max(int(b[1] * SCALE - margin), 0):int(b[3] * SCALE + margin) + 1,
                      max(int(b[0] * SCALE - margin), 0):int(b[2] * SCALE + margin) + 1] = False
            count = int(different.sum())
            if count > max(24, different.size // 4000):
                ys, xs = np.nonzero(different)
                fail(name, "page %d: according to %s, %d pixels differ outside the picture placed at (%.0f, %.0f)-(%.0f, %.0f) pt, "
                           "around (%.0f..%.0f, %.0f..%.0f) pt" % (
                               i, engine, count, b[0], b[1], b[2], b[3],
                               xs.min() / SCALE, xs.max() / SCALE, ys.min() / SCALE, ys.max() / SCALE))
    finally:
        for d in docs:
            d.close()
        for m in mus:
            m.close()


def outline_sides(b, line, s):
    """
    The four sides of a box whose lines run along `b`, as bands of the page (points): each
    holds the line - without its ends - a pixel of what is outside it and a little of what
    is inside, which is where a patch over the inside of the box begins.
    """
    out = line / 2.0 + 1.0 / s
    inn = line / 2.0 + OUTLINE_INSIDE
    e = OUTLINE_ENDS
    return (("top", [b[0] + e, b[1] - out, b[2] - e, b[1] + inn]), ("bottom", [b[0] + e, b[3] - inn, b[2] - e, b[3] + out]),
            ("left", [b[0] - out, b[1] + e, b[0] + inn, b[3] - e]), ("right", [b[2] - inn, b[1] + e, b[2] + out, b[3] - e]))


def ink_in(part, band):
    """How much ink a renderer drew in a band of a page: 1 for every pixel that is black, whole pixels only."""
    x0, y0, x1, y1 = part.box(band)
    x0, y0, x1, y1 = int(math.floor(x0 + 1e-6)), int(math.floor(y0 + 1e-6)), int(math.ceil(x1 - 1e-6)), int(math.ceil(y1 - 1e-6))
    cut = part.pixels[max(y0, 0):y1, max(x0, 0):x1]
    return float((255.0 - cut.mean(axis=2)).sum() / 255.0)


def outline_parts(earlier_path, later_path, i, area, s):
    docs = [pdfium.PdfDocument(earlier_path), pdfium.PdfDocument(later_path)]
    mus = [pymupdf.open(earlier_path), pymupdf.open(later_path)]
    try:
        page = docs[0][i]
        width, height = page.get_width(), page.get_height()
        page.close()
        parts = [("PDFium", part_pdfium(docs[0], i, area, s), part_pdfium(docs[1], i, area, s)),
                 ("MuPDF", part_mupdf(mus[0], i, area, s), part_mupdf(mus[1], i, area, s))]
        if PDFTOPPM:
            parts.append(("Poppler", part_poppler(earlier_path, i, area, s, width, height),
                          part_poppler(later_path, i, area, s, width, height)))
        return parts
    finally:
        for d in docs + mus:
            d.close()


def check_outlines(name, items, earlier_path, later_path, into, fine_into, judged):
    """
    The lines of boxes whose inside was covered: every side must have kept most of its ink.

    The patch that covers what was in a box ends where the lines of the box begin, a tenth of
    a point from them. On a screen that is the same pixel, and a renderer has to make one
    colour of a pixel that is part line and part patch. Renderers that give a shape a soft
    edge mix the two, and the line loses a little. But a shape with four straight sides is
    not a shape like any other to them: PDFium and Poppler draw a rectangle on whole pixels,
    and PDFium makes it up to a pixel larger on one side for that - the pixel with the inner
    edge of the line, which at this size is most of the line. That is why the patch is not
    written as a rectangle (BoxMark.cover), and this is the check that it helps.

    A line that is finer than a pixel at the size it is drawn in is measured and not judged.
    Such a line is a row of grey pixels to begin with, and Poppler moves it onto whole pixels,
    by up to half a pixel and so into the place of the patch, where no way of writing the
    patch saves it. At the next size up the same line is judged like any other.

    All boxes of a page are drawn in one go; `into` collects, per renderer, the least any
    side kept (`fine_into` the same for lines finer than a pixel), and - when `judged` - a
    side that kept too little is a failure.
    """
    pages = {}
    for item in items:
        pages.setdefault(int(item["page"]), []).append(item)
    for i, boxes in pages.items():
        area = [min(o["box"][0] for o in boxes) - 4, min(o["box"][1] for o in boxes) - 4,
                max(o["box"][2] for o in boxes) + 4, max(o["box"][3] for o in boxes) + 4]
        for s in OUTLINE_SCALES:
            for engine, before, after in outline_parts(earlier_path, later_path, i, area, s):
                if before.pixels.shape != after.pixels.shape:
                    fail(name, "page %d changed size according to %s" % (i, engine))
                    continue
                for o in boxes:
                    b, line = o["box"], float(o["line"])
                    for side, band in outline_sides(b, line, s):
                        was, now = ink_in(before, band), ink_in(after, band)
                        if was < 0.5 * line * s * max(b[2] - b[0], b[3] - b[1]) * 0.3:
                            if judged:
                                fail(name, "page %d: %s draws no line on the %s side of the box at (%.0f, %.0f) pt to begin with" % (
                                    i, engine, side, b[0], b[1]))
                            continue
                        kept = now / was
                        fine = line * s < OUTLINE_PIXEL
                        entry = (fine_into if fine else into).setdefault(engine, [kept, 0.0, 0])
                        entry[0] = min(entry[0], kept)
                        entry[1] += kept
                        entry[2] += 1
                        if judged and report_pictures:
                            print("  %-8s %5.1f%% of the %s line (%.2f pt) is left  %s page %d, box at (%.1f, %.1f) pt, %.2f px/pt%s" % (
                                engine, kept * 100, side, line, name, i, b[0], b[1], s, "  (finer than a pixel: not judged)" if fine else ""))
                        if judged and not fine and kept < OUTLINE_KEEPS:
                            fail(name, "page %d: in %s the %s line (%.2f pt) of the box at (%.1f, %.1f) pt keeps %.0f%% of its ink "
                                       "under the patch, at %.2f pixels to a point" % (i, engine, side, line, b[0], b[1], kept * 100, s))


COVER = re.compile(rb"/LSPCover BMC\s+q\s+([\d.]+ [\d.]+ [\d.]+ rg)\s+((?:[-\d.]+ [-\d.]+ [ml]\s+)+)h\s+f\s+Q\s+EMC\s*")


def patches_as_rectangles(path, target):
    """
    Writes the file at `path` again with every patch of this app that has straight sides
    turned into a plain rectangle - four corners and nothing in between. Returns how many
    were rewritten. (For the control of check_outlines: this is how a patch must not be
    written.)
    """
    count = 0
    with pikepdf.open(path) as pdf:
        for page in pdf.pages:
            contents = page.obj.get("/Contents")
            streams = list(contents) if isinstance(contents, pikepdf.Array) else [contents]
            for stream in streams:
                data = stream.read_bytes()
                found = COVER.fullmatch(data)
                if not found:
                    continue
                numbers = [float(v) for v in re.findall(rb"[-\d.]+", found.group(2))]
                xs, ys = numbers[0::2], numbers[1::2]
                stream.write(b"/LSPCover BMC\nq\n" + found.group(1) + ("\n%.4f %.4f m\n%.4f %.4f l\n%.4f %.4f l\n%.4f %.4f l\nh\nf\nQ\nEMC\n" % (
                    min(xs), max(ys), max(xs), max(ys), max(xs), min(ys), min(xs), min(ys))).encode())
                count += 1
        pdf.save(target)
    return count


def unpacked_streams(data):
    """
    Whatever follows each `stream` keyword in the bytes of a file, unpacked (Flate, ASCII85, or
    both), without asking the file's own table what is where. This reaches what an earlier
    revision of the file held and what a later one replaced or dropped.
    """
    found = []
    for m in re.finditer(rb"stream(\r\n|\n|\r)?", data):
        if data[max(m.start() - 3, 0):m.start()] == b"end":
            continue
        end = data.find(b"endstream", m.end())
        chunk = data[m.end():end if end >= 0 else len(data)]
        try:
            found.append(zlib.decompressobj().decompress(chunk))
            continue
        except zlib.error:
            pass
        close = chunk.find(b"~>")
        if close < 0:
            continue
        try:
            plain = base64.a85decode(chunk[:close])
        except ValueError:
            continue
        found.append(plain)
        try:
            found.append(zlib.decompressobj().decompress(plain))
        except zlib.error:
            pass
    return found


def everything_in(path, mu):
    """Returns (bytes, text): all that can be dug out of a file in three independent ways."""
    data = open(path, "rb").read()
    blobs = [data] + unpacked_streams(data)
    texts = []

    def walk(obj, depth):
        if depth > 40:
            return
        if isinstance(obj, pikepdf.Stream):
            try:
                blobs.append(obj.read_bytes())
            except Exception:  # noqa: BLE001
                blobs.append(obj.read_raw_bytes())
            for key, value in obj.stream_dict.items():
                texts.append(str(key))
                if not getattr(value, "is_indirect", False):
                    walk(value, depth + 1)
        elif isinstance(obj, pikepdf.Dictionary):
            for key, value in obj.items():
                texts.append(str(key))
                if not getattr(value, "is_indirect", False):
                    walk(value, depth + 1)
        elif isinstance(obj, pikepdf.Array):
            for value in obj:
                if not getattr(value, "is_indirect", False):
                    walk(value, depth + 1)
        elif isinstance(obj, pikepdf.String):
            blobs.append(bytes(obj))
            texts.append(str(obj))
        elif isinstance(obj, pikepdf.Name):
            texts.append(str(obj))

    # qpdf lists every object of the file's table, also those nothing refers to
    with pikepdf.open(path) as pdf:
        for obj in pdf.objects:
            walk(obj, 0)
        walk(pdf.trailer, 0)
    # and so does MuPDF
    for xref in range(1, mu.xref_length()):
        try:
            texts.append(mu.xref_object(xref, compressed=False))
            stream = mu.xref_stream(xref)
            if stream:
                blobs.append(stream)
        except Exception:  # noqa: BLE001
            pass
    return b"\n".join(blobs), "\n".join(texts)


def check(json_path):
    global checked
    spec = json.load(open(json_path, encoding="utf-8"))
    folder = os.path.dirname(json_path)
    path = os.path.join(folder, spec["file"])
    name = os.path.relpath(path, ROOT)
    checked += 1

    # --- structure (qpdf) -------------------------------------------------------------------
    try:
        with pikepdf.open(path, attempt_recovery=False) as pdf:
            problems = pdf.check_pdf_syntax() if hasattr(pdf, "check_pdf_syntax") else pdf.check()
            if problems:
                fail(name, "qpdf reports: " + "; ".join(problems[:3]))
            if len(pdf.pages) != spec["pages"]:
                fail(name, "qpdf sees %d pages, expected %d" % (len(pdf.pages), spec["pages"]))
            # every page's content must decode and tokenise
            for n, page in enumerate(pdf.pages):
                try:
                    pikepdf.parse_content_stream(page)
                except Exception as e:  # noqa: BLE001
                    fail(name, "qpdf cannot parse content of page %d: %s" % (n, e))
    except Exception as e:  # noqa: BLE001
        fail(name, "qpdf cannot open the file without recovery: %s" % e)

    # --- incremental save: original bytes untouched -----------------------------------------
    if "original" in spec:
        original = open(os.path.join(folder, spec["original"]), "rb").read()
        data = open(path, "rb").read()
        if not data.startswith(original):
            fail(name, "the original file is not an untouched prefix of the saved file")
        if len(data) <= len(original):
            fail(name, "nothing was appended")

    # --- PDFium -----------------------------------------------------------------------------
    doc = pdfium.PdfDocument(path)
    if len(doc) != spec["pages"]:
        fail(name, "PDFium sees %d pages, expected %d" % (len(doc), spec["pages"]))
    mu = pymupdf.open(path)
    if mu.page_count != spec["pages"]:
        fail(name, "MuPDF sees %d pages, expected %d" % (mu.page_count, spec["pages"]))

    def page_texts(pdfium_doc, mu_doc, file_path, i):
        texts = {"PDFium": pdfium_text(pdfium_doc, i), "MuPDF": mu_doc[i].get_text()}
        if PDFTOTEXT:
            r = subprocess.run([PDFTOTEXT, "-f", str(i + 1), "-l", str(i + 1), "-enc", "UTF-8", file_path, "-"],
                               capture_output=True)
            texts["Poppler"] = r.stdout.decode("utf-8", "replace")
        return texts

    pages_with_text = set(spec["must_contain"]) | set(spec["must_not_contain"])
    for key in sorted(pages_with_text, key=int):
        i = int(key)
        texts = page_texts(doc, mu, path, i)
        for engine, text in texts.items():
            n = norm(text)
            words = set(re.findall(r"\S+", text.replace("\u00a0", " ")))
            for needle in spec["must_contain"].get(key, []):
                if norm(needle) in n:
                    continue
                # Extractors order the lines of sideways or multi-column text differently (PDFium
                # lists the lines of a 90 degree page bottom-up, even in untouched files). Text
                # that wrapped may therefore not be contiguous; then every word must be there.
                missing = [w for w in needle.split() if w not in words]
                if missing:
                    fail(name, "%s does not find %r on page %d (missing %s)" % (engine, needle, i, missing[:4]))
            for needle in spec["must_not_contain"].get(key, []):
                if norm(needle) in n:
                    fail(name, "%s still finds %r on page %d" % (engine, needle, i))

    # --- text that left a page, and text that came to one -----------------------------------
    gone = spec.get("text_gone", {})
    come = spec.get("text_come", {})
    if (gone or come) and "original" not in spec:
        fail(name, "text_gone or text_come given without the document as it was")
    elif gone or come:
        global texts_counted
        earlier_path = os.path.join(folder, spec["original"])
        earlier_doc = pdfium.PdfDocument(earlier_path)
        earlier_mu = pymupdf.open(earlier_path)
        added = set(spec.get("new_pages", []))
        for table, change in ((gone, -1), (come, 1)):
            for key in sorted(table, key=int):
                i = int(key)
                now = page_texts(doc, mu, path, i)
                was = {engine: "" for engine in now} if i in added else page_texts(earlier_doc, earlier_mu, earlier_path, i)
                for engine in now:
                    for needle in table[key]:
                        before_n = norm(was[engine]).count(norm(needle))
                        after_n = norm(now[engine]).count(norm(needle))
                        if after_n - before_n != change:
                            fail(name, "%s finds %r %d times on page %d, and found it %d times before: expected one %s" % (
                                engine, needle, after_n, i, before_n, "fewer" if change < 0 else "more"))
                        texts_counted += 1
        earlier_doc.close()
        earlier_mu.close()

    # --- highlights -------------------------------------------------------------------------
    for key, expected in spec.get("highlight_count", {}).items():
        i = int(key)
        count, _ = pdfium_highlights(doc, i)
        if count != expected:
            fail(name, "PDFium sees %d highlights on page %d, expected %d" % (count, i, expected))
        mu_count = sum(1 for a in (mu[i].annots() or []) if a.type[1] == "Highlight" and not (a.flags & 2))
        if mu_count != expected:
            fail(name, "MuPDF sees %d highlights on page %d, expected %d" % (mu_count, i, expected))

    by_page = {}
    for item in spec.get("highlights", []):
        page_s, box_s = item.split(":")
        by_page.setdefault(int(page_s), []).append(tuple(float(v) for v in box_s.split(",")))
    for i, boxes in by_page.items():
        _, actual = pdfium_highlights(doc, i)
        with_annots = render(doc, i, True)
        without = render(doc, i, False)
        for box in boxes:
            # position, as PDFium maps it
            if not any(all(abs(a[k] - box[k]) <= 0.6 for k in range(4)) for a in actual):
                fail(name, "page %d: no PDFium highlight box at %s (found %s)" % (
                    i, box, [tuple(round(v, 1) for v in a) for a in actual]))
                continue
            # pixels: tinted with annotations, and the text underneath still dark
            l, t, r, b = [int(round(v * SCALE)) for v in box]
            l, t = max(l + 1, 0), max(t + 1, 0)
            r, b = min(r - 1, with_annots.shape[1]), min(b - 1, with_annots.shape[0])
            if r <= l or b <= t:
                fail(name, "page %d: highlight box %s is empty on the rendered page" % (i, box))
                continue
            region = with_annots[t:b, l:r, :3].astype(np.int32)
            plain = without[t:b, l:r, :3].astype(np.int32)
            # background pixels (white without annotations) must have changed colour
            background = plain.min(axis=2) > 235
            if background.sum() == 0:
                fail(name, "page %d: nothing but ink under highlight box %s" % (i, box))
                continue
            tinted = (np.abs(region - plain).sum(axis=2) > 40) & background
            ratio = tinted.sum() / background.sum()
            if ratio < 0.85:
                fail(name, "page %d: only %.0f%% of highlight box %s is tinted when rendered" % (i, ratio * 100, box))
            ink = plain.max(axis=2) < 90
            if ink.sum() == 0:
                fail(name, "page %d: highlight box %s does not cover any text" % (i, box))
            elif (region[ink].max(axis=1) < 140).mean() < 0.9:
                fail(name, "page %d: text under highlight box %s is no longer dark" % (i, box))

    if spec.get("marked"):
        check_marked(name, spec["marked"], doc, mu)

    # --- nothing else on the page changed -----------------------------------------------------
    areas = {}
    for item in spec.get("changed_areas", []):
        page_s, box_s = item.split(":")
        areas.setdefault(int(page_s), []).append(tuple(float(v) for v in box_s.split(",")))
    moved = {}
    for item in spec.get("moved_areas", []):
        page_s, box_s, down_s = item.split(":")
        moved.setdefault(int(page_s), []).append((tuple(float(v) for v in box_s.split(",")), float(down_s)))
    if moved and "original" not in spec:
        fail(name, "moved_areas given without the document as it was")
    carried = {}
    arriving = {}
    for item in spec.get("carried_areas", []):
        page_s, box_s, to_s, by_s = item.split(":")
        box = tuple(float(v) for v in box_s.split(","))
        dx, dy = (float(v) for v in by_s.split(","))
        carried.setdefault(int(page_s), []).append(box)
        arriving.setdefault(int(to_s), []).append((box, int(page_s), dx, dy))
    new_pages = set(spec.get("new_pages", []))
    if (carried or new_pages) and "original" not in spec:
        fail(name, "carried_areas or new_pages given without the document as it was")
    compare = sorted(set(areas) | set(moved) | set(spec.get("unchanged_pages", [])) | set(carried) | set(arriving) | new_pages)
    if compare and "original" in spec:
        global moves_checked, carries_checked
        original_path = os.path.join(folder, spec["original"])
        before_doc = pdfium.PdfDocument(original_path)
        before_mu = pymupdf.open(original_path) if moved or carried else None
        for i in compare:
            after = render(doc, i, False)[:, :, :3].astype(np.int32)
            if i in new_pages:
                # a page that was not there: nothing to compare it with but empty paper
                before = np.full(after.shape, 255, dtype=np.int32)
            else:
                before = render(before_doc, i, False)[:, :, :3].astype(np.int32)
            if before.shape != after.shape:
                fail(name, "page %d changed size" % i)
                continue
            different = np.abs(before - after).max(axis=2) > 40
            margin = 6 * SCALE
            edited = np.zeros(different.shape, dtype=bool)
            for (l, t, r, b) in areas.get(i, []):
                y0, y1 = max(int(t * SCALE - margin), 0), int(b * SCALE + margin) + 1
                x0, x1 = max(int(l * SCALE - margin), 0), int(r * SCALE + margin) + 1
                different[y0:y1, x0:x1] = False
                edited[y0:y1, x0:x1] = True
            # What moved: where it was and where it is now the page does not look as it did,
            # but what it shows there now has to be what it showed there before, by every
            # renderer's own account. Where the edited paragraph itself now stands is left out.
            if moved.get(i):
                views = [("PDFium", before, after), ("MuPDF", render_mupdf(before_mu, i).astype(np.int32), render_mupdf(mu, i).astype(np.int32))]
                if PDFTOPPM:
                    views.append(("Poppler", render_poppler(original_path, i).astype(np.int32), render_poppler(path, i).astype(np.int32)))
                height, width = different.shape
                for (l, t, r, b), down in moved[i]:
                    step = int(round(down * SCALE))
                    if abs(down * SCALE - step) > 0.01:
                        fail(name, "page %d: a move of %g points is not a whole number of pixels and cannot be compared" % (i, down))
                        continue
                    x0, x1 = max(int(math.floor(l * SCALE)), 0), min(int(math.ceil(r * SCALE)), width)
                    y0, y1 = max(int(math.floor(t * SCALE)), 0, -step), min(int(math.ceil(b * SCALE)), height, height - step)
                    if x1 <= x0 or y1 <= y0:
                        fail(name, "page %d: moved area %s is not on the page" % (i, (l, t, r, b)))
                        continue
                    for renderer, was, now in views:
                        if was.shape != now.shape or was.shape[:2] != (height, width):
                            fail(name, "page %d: %s draws the page in another size than PDFium" % (i, renderer))
                            continue
                        there = np.abs(was[y0:y1, x0:x1] - now[y0 + step:y1 + step, x0:x1]).max(axis=2) > 40
                        there &= ~edited[y0 + step:y1 + step, x0:x1]
                        ink = (was[y0:y1, x0:x1].min(axis=2) < 200).sum()
                        if ink == 0:
                            fail(name, "page %d: nothing is drawn in the moved area %s" % (i, (l, t, r, b)))
                        count = int(there.sum())
                        if count > max(24, there.size // 4000):
                            ys, xs = np.nonzero(there)
                            fail(name, "page %d: %s shows %d pixels of what moved by %g differently at its new place, around (%.0f..%.0f, %.0f..%.0f) pt" % (
                                i, renderer, count, down, (xs.min() + x0) / SCALE, (xs.max() + x0) / SCALE,
                                (ys.min() + y0 + step) / SCALE, (ys.max() + y0 + step) / SCALE))
                    different[y0:y1, x0:x1] = False
                    different[y0 + step:y1 + step, x0:x1] = False
                    moves_checked += 1
            height, width = different.shape
            # What went on to the next page: where it stood, this page need not look as it did.
            for (l, t, r, b) in carried.get(i, []):
                different[max(int(math.floor(t * SCALE)), 0):min(int(math.ceil(b * SCALE)), height),
                          max(int(math.floor(l * SCALE)), 0):min(int(math.ceil(r * SCALE)), width)] = False
            # What came from the page before: what this page shows of it has to be what that
            # page showed, by every renderer's own account.
            for (l, t, r, b), source, dx, dy in arriving.get(i, []):
                sx, sy = int(round(dx * SCALE)), int(round(dy * SCALE))
                if abs(dx * SCALE - sx) > 0.01 or abs(dy * SCALE - sy) > 0.01:
                    fail(name, "page %d: a move of %g, %g points is not a whole number of pixels and cannot be compared" % (i, dx, dy))
                    continue
                x0, x1 = max(int(math.floor(l * SCALE)), 0, -sx), min(int(math.ceil(r * SCALE)), width, width - sx)
                y0, y1 = max(int(math.floor(t * SCALE)), 0, -sy), min(int(math.ceil(b * SCALE)), height, height - sy)
                if x1 <= x0 or y1 <= y0:
                    fail(name, "page %d: carried area %s of page %d is not on the page" % (i, (l, t, r, b), source))
                    continue
                views = [("PDFium", render(before_doc, source, False)[:, :, :3].astype(np.int32), after),
                         ("MuPDF", render_mupdf(before_mu, source).astype(np.int32), render_mupdf(mu, i).astype(np.int32))]
                if PDFTOPPM:
                    views.append(("Poppler", render_poppler(original_path, source).astype(np.int32), render_poppler(path, i).astype(np.int32)))
                for renderer, was, now in views:
                    if was.shape != now.shape or was.shape[:2] != (height, width):
                        fail(name, "page %d: %s draws it in another size than page %d was, or than PDFium does" % (i, renderer, source))
                        continue
                    there = np.abs(was[y0:y1, x0:x1] - now[y0 + sy:y1 + sy, x0 + sx:x1 + sx]).max(axis=2) > 40
                    there &= ~edited[y0 + sy:y1 + sy, x0 + sx:x1 + sx]
                    if (was[y0:y1, x0:x1].min(axis=2) < 200).sum() == 0:
                        fail(name, "page %d: nothing was drawn in the carried area %s of page %d" % (i, (l, t, r, b), source))
                    count = int(there.sum())
                    if count > max(24, there.size // 4000):
                        ys, xs = np.nonzero(there)
                        fail(name, "page %d: %s shows %d pixels of what came from page %d differently, around (%.0f..%.0f, %.0f..%.0f) pt" % (
                            i, renderer, count, source, (xs.min() + x0 + sx) / SCALE, (xs.max() + x0 + sx) / SCALE,
                            (ys.min() + y0 + sy) / SCALE, (ys.max() + y0 + sy) / SCALE))
                different[y0 + sy:y1 + sy, x0 + sx:x1 + sx] = False
                carries_checked += 1
            count = int(different.sum())
            allowed = max(24, different.size // 4000)
            if count > allowed:
                ys, xs = np.nonzero(different)
                fail(name, "page %d: %d pixels differ from %s outside the edited area, around (%.0f..%.0f, %.0f..%.0f) pt" % (
                    i, count, "empty paper" if i in new_pages else "the original", xs.min() / SCALE, xs.max() / SCALE, ys.min() / SCALE, ys.max() / SCALE))
        before_doc.close()
        if before_mu is not None:
            before_mu.close()

    # --- pictures that were put on pages --------------------------------------------------------
    pictures = spec.get("pictures", [])
    if pictures and "original" not in spec:
        fail(name, "pictures given without the document as it was")
    elif pictures:
        # Every picture is looked at the way the app looks at one: the file as it was just
        # before the picture was placed against the file just after. Both are in the artifact,
        # which is the document as it was and then one addition for every edit.
        ends = additions(data, len(original))
        if not data.startswith(original) or len(ends) != len(pictures) or ends[-1] != len(data):
            fail(name, "%d pictures, but the file is the original and %d additions: every picture must be one addition, "
                       "and nothing else may have been done" % (len(pictures), len(ends)))
        else:
            loaded = {}
            with tempfile.TemporaryDirectory() as states:
                earlier = os.path.join(folder, spec["original"])
                for n, item in enumerate(pictures):
                    later = path
                    if n < len(pictures) - 1:
                        later = os.path.join(states, "%d.pdf" % n)
                        with open(later, "wb") as f:
                            f.write(data[:ends[n]])
                    if item["file"] not in loaded:
                        loaded[item["file"]] = load_picture(os.path.join(folder, item["file"]))
                    check_picture(name, item, loaded[item["file"]], earlier, later)
                    earlier = later

    # --- boxes whose inside was covered ---------------------------------------------------------
    outlines = spec.get("outlines", [])
    if outlines and "original" not in spec:
        fail(name, "outlines given without the document as it was")
    elif outlines:
        global outlines_checked
        earlier = os.path.join(folder, spec["original"])
        check_outlines(name, outlines, earlier, path, outline_kept, outline_kept_fine, True)
        outlines_checked += len(outlines)
        # The control: the same file, its patches written the way they must not be.
        with tempfile.TemporaryDirectory() as tmp:
            plain = os.path.join(tmp, "rectangles.pdf")
            if patches_as_rectangles(path, plain):
                check_outlines(name, outlines, earlier, plain, outline_kept_as_rectangles, {}, False)

    # --- pages that moved, and pages that came from another file ------------------------------
    def same_page(what, ours, theirs_doc, theirs):
        if ours >= len(doc) or theirs >= len(theirs_doc):
            fail(name, "page %d cannot be compared with %s: no such page" % (ours, what))
            return
        a = render(doc, ours, True)[:, :, :3].astype(np.int32)
        b = render(theirs_doc, theirs, True)[:, :, :3].astype(np.int32)
        if a.shape != b.shape:
            fail(name, "page %d does not have the size of %s" % (ours, what))
            return
        different = np.abs(a - b).max(axis=2) > 40
        count = int(different.sum())
        if count > max(24, different.size // 4000):
            ys, xs = np.nonzero(different)
            fail(name, "page %d: %d pixels differ from %s, around (%.0f..%.0f, %.0f..%.0f) pt" % (
                ours, count, what, xs.min() / SCALE, xs.max() / SCALE, ys.min() / SCALE, ys.max() / SCALE))
        if norm(pdfium_text(doc, ours)) != norm(pdfium_text(theirs_doc, theirs)):
            fail(name, "page %d does not have the text of %s" % (ours, what))

    same = spec.get("same_pages", {})
    earlier = spec.get("reference") or spec.get("original")
    if same and not earlier:
        fail(name, "same_pages given without a document to compare with")
    elif same:
        earlier_doc = pdfium.PdfDocument(os.path.join(folder, earlier))
        for key in sorted(same, key=int):
            same_page("page %d of the earlier document" % same[key], int(key), earlier_doc, same[key])
        earlier_doc.close()
    copied = spec.get("pages_from", {})
    opened = {}
    for key in sorted(copied, key=int):
        source, source_page = copied[key]
        if source not in opened:
            opened[source] = pdfium.PdfDocument(os.path.join(folder, source))
        same_page("page %d of the added document" % source_page, int(key), opened[source], source_page)
    for d in opened.values():
        d.close()

    # --- page sizes, page labels, bookmarks -----------------------------------------------------
    if "page_sizes" in spec:
        by_pdfium = ["%dx%d" % tuple(round(v) for v in doc[i].get_size()) for i in range(len(doc))]
        by_mupdf = ["%dx%d" % (round(p.rect.width), round(p.rect.height)) for p in mu]
        for engine, actual in (("PDFium", by_pdfium), ("MuPDF", by_mupdf)):
            if actual != spec["page_sizes"]:
                fail(name, "%s sees page sizes %s, expected %s" % (engine, actual, spec["page_sizes"]))
    if "page_labels" in spec:
        actual = [p.get_label() for p in mu]
        if actual != spec["page_labels"]:
            fail(name, "MuPDF sees page labels %s, expected %s" % (actual, spec["page_labels"]))
        by_pdfium = []
        buffer = ctypes.create_string_buffer(256)
        for i in range(len(doc)):
            n = raw.FPDF_GetPageLabel(doc.raw, i, buffer, 256)
            by_pdfium.append(buffer.raw[:max(n - 2, 0)].decode("utf-16-le"))
        if by_pdfium != spec["page_labels"]:
            fail(name, "PDFium sees page labels %s, expected %s" % (by_pdfium, spec["page_labels"]))
    if "bookmarks" in spec:
        by_mupdf = []
        for level, title, page, details in mu.get_toc(simple=False):
            index = page - 1 if page > 0 else -1
            # For a bookmark that names its place instead of giving a page, PyMuPDF looks the
            # name up in the details only.
            if index < 0 and details.get("kind") == pymupdf.LINK_NAMED and isinstance(details.get("page"), int):
                index = details["page"]
            by_mupdf.append("%s%s>%d" % ("." * (level - 1), title, index))
        by_pdfium = []
        for item in doc.get_toc():
            dest = raw.FPDFBookmark_GetDest(doc.raw, item.raw)
            if not dest:
                action = raw.FPDFBookmark_GetAction(item.raw)
                if action and raw.FPDFAction_GetType(action) == raw.PDFACTION_GOTO:
                    dest = raw.FPDFAction_GetDest(doc.raw, action)
            index = raw.FPDFDest_GetDestPageIndex(doc.raw, dest) if dest else -1
            by_pdfium.append("%s%s>%d" % ("." * item.level, item.get_title(), index))
        for engine, actual in (("PDFium", by_pdfium), ("MuPDF", by_mupdf)):
            if actual != spec["bookmarks"]:
                fail(name, "%s sees bookmarks %s, expected %s" % (engine, actual, spec["bookmarks"]))
    if "links" in spec:
        actual = []
        for p in mu:
            for link in p.get_links():
                if link["kind"] == pymupdf.LINK_URI:
                    actual.append("%d>uri" % p.number)
                elif link["kind"] in (pymupdf.LINK_GOTO, pymupdf.LINK_NAMED):
                    actual.append("%d>%d" % (p.number, link.get("page", -1)))
        if sorted(actual) != sorted(spec["links"]):
            fail(name, "MuPDF sees links %s, expected %s" % (sorted(actual), sorted(spec["links"])))
    if "fields" in spec:
        def names(field, prefix):
            title = str(field.get("/T", ""))
            full = (prefix + "." + title) if prefix and title else (prefix or title)
            kids = [k for k in field.get("/Kids", []) if "/T" in k]
            if not kids:
                return [full]
            return [n for k in kids for n in names(k, full)]
        with pikepdf.open(path) as pdf:
            form = pdf.Root.get("/AcroForm")
            actual = sorted(n for f in (form.get("/Fields", []) if form is not None else []) for n in names(f, ""))
            order = [str(f.get("/T", "")) for f in (form.get("/CO", []) if form is not None else [])]
        if actual != sorted(spec["fields"]):
            fail(name, "qpdf sees form fields %s, expected %s" % (actual, sorted(spec["fields"])))
        if any(n not in [a.split(".")[-1] for a in actual] for n in order):
            fail(name, "the calculation order still lists a removed field: %s" % order)
        shown = sorted(set(w.field_name for p in mu for w in p.widgets()))
        if shown != sorted(spec["fields"]):
            fail(name, "MuPDF shows form fields %s, expected %s" % (shown, sorted(spec["fields"])))

    if "form_values" in spec:
        # What the file says, and what a second program makes of it: a field's value, and for
        # each place it is shown whether that place is on. They have to agree with each other
        # too - a box whose field says "ticked" while its picture is the empty one is how a
        # half-done change looks.
        def button_fields(field):
            kids = list(field.get("/Kids", []))
            if "/T" in field and field.get("/FT") == "/Btn":
                yield field
            for k in kids:
                if "/T" in k:
                    yield from button_fields(k)
        with pikepdf.open(path) as pdf:
            form = pdf.Root.get("/AcroForm")
            found = {}
            for top in (form.get("/Fields", []) if form is not None else []):
                for f in button_fields(top):
                    widgets = [k for k in f.get("/Kids", []) if "/T" not in k] or [f]
                    found[str(f["/T"])] = (str(f.get("/V", "/Off"))[1:], [str(w.get("/AS", "/Off"))[1:] for w in widgets],
                                           [[k[1:] for k in w.get("/AP", {}).get("/N", {}).keys()] for w in widgets])
        for title, wanted in spec["form_values"].items():
            if title not in found:
                fail(name, "the form has no tick box or option group called %s" % title)
                continue
            value, states, looks = found[title]
            if value != wanted:
                fail(name, "qpdf reads the field %s as %s, expected %s" % (title, value, wanted))
            for state, look in zip(states, looks):
                on = wanted != "Off" and wanted in look
                if (state != "Off") != on or (on and state != wanted):
                    fail(name, "the field %s is %s but one of its places shows %s (it has pictures for %s)" % (
                        title, wanted, state, look))
            shown = [w for p in mu for w in p.widgets() if w.field_name == title]
            if not shown:
                fail(name, "MuPDF shows no field called %s" % title)
            else:
                any_on = any(w.field_value not in ("Off", False, "", None) for w in shown)
                if any_on != (wanted != "Off"):
                    fail(name, "MuPDF shows the field %s as %s, expected %s" % (
                        title, [w.field_value for w in shown], wanted))

    # --- what must not be in the file at all -----------------------------------------------------
    if spec.get("absent"):
        blob, text = everything_in(path, mu)
        shown = {"PDFium": "\n".join(pdfium_text(doc, i) for i in range(len(doc))),
                 "MuPDF": "\n".join(p.get_text() for p in mu)}
        if PDFTOTEXT:
            shown["Poppler"] = subprocess.run([PDFTOTEXT, "-enc", "UTF-8", path, "-"],
                                              capture_output=True).stdout.decode("utf-8", "replace")
        for word in spec["absent"]:
            if word.encode("latin-1", "replace") in blob or word.encode("utf-16-be") in blob:
                fail(name, "%r is still in the bytes or in a stream of the file" % word)
            elif word in text:
                fail(name, "%r is still in an object of the file" % word)
            for engine, extracted in shown.items():
                if word in extracted:
                    fail(name, "%s still shows %r on a page" % (engine, word))
    if spec.get("single_revision"):
        data = open(path, "rb").read()
        if data.count(b"%%EOF") != 1 or data.count(b"startxref") != 1:
            fail(name, "the file was not written in one go: %d end markers, %d tables" % (
                data.count(b"%%EOF"), data.count(b"startxref")))
        if b"XXLegacySimplePdfs" in data:
            fail(name, "the file carries the app's note about earlier edits")
        with pikepdf.open(path) as pdf:
            extra = sorted(k for k in pdf.trailer.keys() if k not in ("/Root", "/Info", "/ID", "/Size"))
            if extra:
                fail(name, "the trailer of a file written in one go holds %s" % extra)

    # --- layers, attachments, structure -----------------------------------------------------------
    if "layers" in spec:
        expected = {k: bool(v) for k, v in spec["layers"].items()}
        # what MuPDF would offer a reader to switch on and off, and how it starts out
        # (get_ocgs() reports every layer as shown unless it is tied to a kind of use)
        by_mupdf = sorted((c["text"], bool(c["on"])) for c in mu.layer_ui_configs())
        by_qpdf = []
        with pikepdf.open(path) as pdf:
            props = pdf.Root.get("/OCProperties")
            if props is not None:
                config = props.get("/D", pikepdf.Dictionary())
                base = str(config.get("/BaseState", "/ON")) != "/OFF"
                off = set(g.objgen for g in config.get("/OFF", []))
                on = set(g.objgen for g in config.get("/ON", []))
                for group in props.get("/OCGs", []):
                    state = base
                    if group.objgen in off:
                        state = False
                    if group.objgen in on:
                        state = True
                    by_qpdf.append((str(group.get("/Name", "")), state))
        for engine, actual in (("MuPDF", by_mupdf), ("qpdf", sorted(by_qpdf))):
            if sorted(set(actual)) != sorted(expected.items()):
                fail(name, "%s sees layers %s, expected %s" % (engine, actual, sorted(expected.items())))
    if "attachments" in spec:
        with pikepdf.open(path) as pdf:
            by_qpdf = sorted(pdf.attachments.keys())
        for engine, actual in (("MuPDF", sorted(mu.embfile_names())), ("qpdf", by_qpdf)):
            if actual != sorted(spec["attachments"]):
                fail(name, "%s sees attachments %s, expected %s" % (engine, actual, sorted(spec["attachments"])))
    if "tagged" in spec:
        with pikepdf.open(path) as pdf:
            by_qpdf = "/StructTreeRoot" in pdf.Root
        by_mupdf = mu.xref_get_key(mu.pdf_catalog(), "StructTreeRoot")[0] != "null"
        for engine, actual in (("MuPDF", by_mupdf), ("qpdf", by_qpdf)):
            if actual != bool(spec["tagged"]):
                fail(name, "%s says the document %s a structure for screen readers" % (engine, "has" if actual else "lacks"))

    # --- optional renders for looking at ------------------------------------------------------
    if render_dir:
        from PIL import Image
        base = name.replace(os.sep, "__").replace(".pdf", "")
        for i in range(min(len(doc), 8)):
            Image.fromarray(render(doc, i, True)[:, :, :3].astype(np.uint8)).save(
                os.path.join(render_dir, "%s-p%d.png" % (base, i)))
    doc.close()
    mu.close()


def check_probe():
    """
    The six-square PDF the app renders to find out which annotations a device's renderer draws
    (app: AnnotationProbe). Written by AnnotationProbeTest. It only tells the truth if every
    square is an annotation that other renderers do draw, and nothing is black without them.
    """
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "build", "probe", "annotation-probe.pdf")
    if not os.path.exists(path):
        return False
    name = "annotation-probe.pdf"
    try:
        with pikepdf.open(path, attempt_recovery=False) as pdf:
            problems = pdf.check_pdf_syntax()
            if problems:
                fail(name, "qpdf reports: %s" % problems)
    except Exception as e:  # noqa: BLE001
        fail(name, "qpdf cannot open it without recovery: %r" % e)
        return True

    def squares(image):
        a = np.asarray(image.convert("RGB")).astype(int)
        return [bool(a[5, 5 + 10 * k].sum() < 384) for k in range(6)]

    doc = pdfium.PdfDocument(path)
    expectations = [
        ("without annotations", dict(draw_annots=False, may_draw_forms=False), [False] * 6),
        ("with annotations", dict(draw_annots=True, may_draw_forms=False), [False] + [True] * 5),
    ]
    for label, options, expected in expectations:
        got = squares(doc[0].render(scale=1, **options).to_pil())
        if got != expected:
            fail(name, "PDFium %s draws squares %s, expected %s" % (label, got, expected))
    doc = pdfium.PdfDocument(path)
    doc.init_forms()
    for label, options, expected in [
        ("with the form module only", dict(draw_annots=False, may_draw_forms=True), [True] + [False] * 5),
        ("with annotations and the form module", dict(draw_annots=True, may_draw_forms=True), [True] * 6),
    ]:
        got = squares(doc[0].render(scale=1, **options).to_pil())
        if got != expected:
            fail(name, "PDFium %s draws squares %s, expected %s" % (label, got, expected))
    pix = pymupdf.open(path)[0].get_pixmap()
    a = np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n).astype(int)
    got = [bool(a[5, 5 + 10 * k, :3].sum() < 384) for k in range(6)]
    if got != [True] * 6:
        fail(name, "MuPDF draws squares %s, expected all six" % got)
    return True


def check_turned_probe():
    """
    The one-page PDF the app renders to find out whether a device's renderer forgets how a
    page is turned, and where it begins, once it is handed a transform (app: TurnedPages).
    Written by TurnedPagesTest. The page is 40 x 20 points beginning at (10, 10) and shown
    turned by a quarter, with a black square that belongs in the top left corner. The app
    takes a renderer that draws it there for one that needs no telling - so that is where
    every renderer here must draw it, and nowhere else.
    """
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "build", "probe", "turned-page-probe.pdf")
    if not os.path.exists(path):
        return False
    name = "turned-page-probe.pdf"
    try:
        with pikepdf.open(path, attempt_recovery=False) as pdf:
            problems = pdf.check_pdf_syntax()
            if problems:
                fail(name, "qpdf reports: %s" % problems)
    except Exception as e:  # noqa: BLE001
        fail(name, "qpdf cannot open it without recovery: %r" % e)
        return True

    def judge(renderer, a):
        a = a.astype(int)
        if a.shape[:2] != (40, 20):
            fail(name, "%s draws the page %d x %d, expected 20 x 40" % (renderer, a.shape[1], a.shape[0]))
            return
        dark = a[:, :, :3].sum(axis=2) < 384
        if not dark[1:9, 1:9].all():
            fail(name, "%s does not draw the square in the top left corner" % renderer)
        elsewhere = dark.copy()
        elsewhere[0:11, 0:11] = False
        if elsewhere.any():
            fail(name, "%s draws something outside the top left corner" % renderer)

    judge("PDFium", np.asarray(pdfium.PdfDocument(path)[0].render(scale=1).to_pil().convert("RGB")))
    pix = pymupdf.open(path)[0].get_pixmap()
    judge("MuPDF", np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n))
    if PDFTOPPM:
        with tempfile.TemporaryDirectory() as tmp:
            out = os.path.join(tmp, "probe")
            subprocess.run([PDFTOPPM, "-r", "72", "-cropbox", "-singlefile", "-png", path, out], check=True, capture_output=True)
            pix = pymupdf.Pixmap(out + ".png")
            a = np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n)
            judge("Poppler", a if pix.n >= 3 else np.repeat(a[:, :, :1], 3, axis=2))
    return True


def main():
    specs = []
    for dirpath, _, files in os.walk(ROOT):
        for f in sorted(files):
            if f.endswith(".json"):
                specs.append(os.path.join(dirpath, f))
    if not specs:
        print("No artifacts found under", ROOT, "- run the pdfcore unit tests first.")
        sys.exit(2)
    for s in sorted(specs):
        try:
            check(s)
        except Exception as e:  # noqa: BLE001
            fail(os.path.relpath(s, ROOT), "validator crashed: %r" % e)
    print("Cross-validated %d files with qpdf, PDFium, MuPDF%s." % (checked, " and Poppler" if PDFTOTEXT else ""))
    if moves_checked:
        print("Moved parts of pages compared with where they were: %d, each with PDFium, MuPDF%s."
              % (moves_checked, " and Poppler" if PDFTOPPM else ""))
    if carries_checked:
        print("Parts of pages that went on to the next page compared with where they were: %d, each with PDFium, MuPDF%s."
              % (carries_checked, " and Poppler" if PDFTOPPM else ""))
    if texts_counted:
        print("Text that left a page or came to one counted before and after: %d counts." % texts_counted)
    if marks_checked:
        print("Marks on edited paragraphs: %d boxes, each found, read (the words in it) and looked at as drawn with PDFium and MuPDF."
              % marks_checked)
    if pictures_checked:
        print("%d placed pictures looked at as the app looks at a signature (refused above %.0f%%); furthest off where placed: %s; "
              "looked for a pixel around: %s." % (
                  pictures_checked, PICTURE_LIMIT * 100,
                  ", ".join("%s %.1f%%" % (k, v * 100) for k, v in sorted(picture_error.items())),
                  ", ".join("%s %d" % (k, pictures_looked_for.get(k, 0)) for k in sorted(picture_error))))
    if outlines_checked:
        def kept(table):
            return ", ".join("%s %.0f%% (on average %.0f%%)" % (k, v[0] * 100, v[1] / v[2] * 100) for k, v in sorted(table.items()))
        print("%d covered boxes: the least any side of a box keeps of its line beside the patch (at least %.0f%% is asked): %s. "
              "Written as plain rectangles, the same patches would leave: %s. Lines finer than a pixel (not judged): %s." % (
                  outlines_checked, OUTLINE_KEEPS * 100, kept(outline_kept), kept(outline_kept_as_rectangles) or "(not measured)",
                  kept(outline_kept_fine) or "none"))
    if check_probe():
        print("The renderer self-test document behaves as designed in qpdf, PDFium and MuPDF.")
    else:
        print("(annotation-probe.pdf not found - run the app unit tests to check it too)")
    if check_turned_probe():
        print("The turned-page self-test document is drawn turned, from where it begins, by PDFium, MuPDF%s." % (
            " and Poppler" if PDFTOPPM else ""))
    else:
        print("(turned-page-probe.pdf not found - run the app unit tests to check it too)")
    if failures:
        print("%d PROBLEM(S):" % len(failures))
        for f in failures:
            print("  - " + f)
        sys.exit(1)
    print("All independent checks passed.")


if __name__ == "__main__":
    main()

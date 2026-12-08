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
    highlights         expected highlight boxes, "page:left,top,right,bottom" in display space
    highlight_count    number of highlight annotations per page
    original           file whose bytes the artifact must start with (incremental save)
    changed_areas      boxes "page:left,top,right,bottom" where an edit removed or put text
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
    absent             words that must not be anywhere in the file, however one looks
    single_revision    the file was written in one go: nothing appended, no note of this app
    layers             name of every layer -> whether it is shown when the document is opened
    attachments        names of the files attached to the document, sorted
    tagged             whether the document has a structure for screen readers

Checks per artifact:
  * qpdf opens it without recovery and reports no structural problems
  * the bytes of the original are an untouched prefix
  * PDFium, MuPDF and Poppler agree on page count and the text expectations
  * PDFium reports the expected highlight annotations at the expected place; the place is
    computed with PDFium's own page-to-device mapping, so page rotation and crop boxes are
    verified independently of the engine's geometry code
  * rendered with PDFium, each highlight box is actually tinted and the text in it is still dark
  * rendered with PDFium, an edited page is pixel-identical to the original everywhere outside
    the edited area, and pages listed as unchanged are identical altogether
  * pages that moved, or were copied from another file, look and read exactly like the page
    they came from (PDFium), and page labels, page sizes and bookmarks are what the test
    expects according to both PDFium and MuPDF
  * words that must be gone are looked for in the bytes of the file, in every stream found by
    scanning those bytes (so also in what an earlier revision held and nothing refers to any
    more), in every object qpdf and MuPDF list, and in the text PDFium, MuPDF and Poppler
    extract from all pages

Usage:
    ./gradlew :pdfcore:testDebugUnitTest
    python3 tools/cross_validate.py [artifact-dir] [--render out-dir]

Requirements (dev machine only): pip install pypdfium2 pymupdf pikepdf numpy ; poppler-utils
"""
import base64
import ctypes
import json
import os
import re
import shutil
import subprocess
import sys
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
SCALE = 2.0
failures = []
checked = 0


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


def render(doc, i, annots):
    page = doc[i]
    bitmap = page.render(scale=SCALE, may_draw_forms=False, draw_annots=annots)
    arr = bitmap.to_numpy().copy()
    page.close()
    # BGR(A/X) -> RGB
    if arr.shape[2] >= 3:
        arr = arr[:, :, [2, 1, 0]]
    return arr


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

    pages_with_text = set(spec["must_contain"]) | set(spec["must_not_contain"])
    for key in sorted(pages_with_text, key=int):
        i = int(key)
        texts = {"PDFium": pdfium_text(doc, i), "MuPDF": mu[i].get_text()}
        if PDFTOTEXT:
            r = subprocess.run([PDFTOTEXT, "-f", str(i + 1), "-l", str(i + 1), "-enc", "UTF-8", path, "-"],
                               capture_output=True)
            texts["Poppler"] = r.stdout.decode("utf-8", "replace")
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

    # --- nothing else on the page changed -----------------------------------------------------
    areas = {}
    for item in spec.get("changed_areas", []):
        page_s, box_s = item.split(":")
        areas.setdefault(int(page_s), []).append(tuple(float(v) for v in box_s.split(",")))
    compare = sorted(set(areas) | set(spec.get("unchanged_pages", [])))
    if compare and "original" in spec:
        before_doc = pdfium.PdfDocument(os.path.join(folder, spec["original"]))
        for i in compare:
            before = render(before_doc, i, False)[:, :, :3].astype(np.int32)
            after = render(doc, i, False)[:, :, :3].astype(np.int32)
            if before.shape != after.shape:
                fail(name, "page %d changed size" % i)
                continue
            different = np.abs(before - after).max(axis=2) > 40
            margin = 6 * SCALE
            for (l, t, r, b) in areas.get(i, []):
                y0, y1 = max(int(t * SCALE - margin), 0), int(b * SCALE + margin) + 1
                x0, x1 = max(int(l * SCALE - margin), 0), int(r * SCALE + margin) + 1
                different[y0:y1, x0:x1] = False
            count = int(different.sum())
            allowed = max(24, different.size // 4000)
            if count > allowed:
                ys, xs = np.nonzero(different)
                fail(name, "page %d: %d pixels differ from the original outside the edited area, around (%.0f..%.0f, %.0f..%.0f) pt" % (
                    i, count, xs.min() / SCALE, xs.max() / SCALE, ys.min() / SCALE, ys.max() / SCALE))
        before_doc.close()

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
    if check_probe():
        print("The renderer self-test document behaves as designed in qpdf, PDFium and MuPDF.")
    else:
        print("(annotation-probe.pdf not found - run the app unit tests to check it too)")
    if failures:
        print("%d PROBLEM(S):" % len(failures))
        for f in failures:
            print("  - " + f)
        sys.exit(1)
    print("All independent checks passed.")


if __name__ == "__main__":
    main()

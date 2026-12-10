#!/usr/bin/env python3
"""Generates the PDF fixtures used by the pdfcore tests.

The engine has to cope with PDFs written by many different programs, each with its own habits
(how text is positioned, which font types are used, how pages are structured). This script
builds a small corpus from several independent producers plus hand-written edge cases.

Usage:
    python3 tools/make_fixtures.py [output-dir [name ...]]

With names, only those are written: "flow" calls make_flow(), "boxes" make_boxes(), and so on.

Requirements (dev machine only, nothing here ships in the app):
    pip install reportlab pypdf pikepdf fpdf2 matplotlib playwright
    LibreOffice (soffice), poppler-utils (pdftocairo), a Chromium for Playwright

Fixtures are committed, so the tests do not need any of this. Producers that are missing are
skipped with a warning; the matching tests are skipped when their fixture is absent.
"""
import os
import shutil
import subprocess
import sys
import tempfile
import zlib

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", "pdfcore", "src", "test", "resources", "fixtures")
OUT = os.path.abspath(OUT)
os.makedirs(OUT, exist_ok=True)

PARA1 = [
    "The first paragraph of this document talks about revenue for the",
    "third quarter. Sales grew steadily in every region, and the team",
    "expects the trend to continue into the next financial year without",
    "any major surprises.",
]
PARA2 = [
    "A second paragraph follows after a blank line. It is shorter than",
    "the first one and mentions the well-known risks of forecasting.",
]
BULLETS = ["• Review the budget", "• Hire two engineers", "• Publish the roadmap"]


def out(name):
    return os.path.join(OUT, name)


def warn(msg):
    print("  [skipped] " + msg)


# --------------------------------------------------------------------------------------------
# Minimal raw PDF writer for hand-crafted content streams
# --------------------------------------------------------------------------------------------
class RawPdf:
    def __init__(self):
        self.objects = []  # bytes bodies, 1-based ids

    def add(self, body):
        if isinstance(body, str):
            body = body.encode("latin-1")
        self.objects.append(body)
        return len(self.objects)

    def reserve(self):
        self.objects.append(None)
        return len(self.objects)

    def set(self, obj_id, body):
        if isinstance(body, str):
            body = body.encode("latin-1")
        self.objects[obj_id - 1] = body

    def stream(self, data, extra="", compress=False):
        if isinstance(data, str):
            data = data.encode("latin-1")
        if compress:
            data = zlib.compress(data)
            extra += " /Filter /FlateDecode"
        return self.add(b"<< /Length %d%s >>\nstream\n" % (len(data), extra.encode("latin-1")) + data + b"\nendstream")

    def write(self, path, root_id, trailer_extra=""):
        buf = bytearray(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n")
        offsets = []
        for i, body in enumerate(self.objects, start=1):
            offsets.append(len(buf))
            buf += b"%d 0 obj\n" % i + body + b"\nendobj\n"
        xref = len(buf)
        buf += b"xref\n0 %d\n" % (len(self.objects) + 1)
        buf += b"0000000000 65535 f \n"
        for off in offsets:
            buf += b"%010d 00000 n \n" % off
        buf += b"trailer\n<< /Size %d /Root %d 0 R%s >>\nstartxref\n%d\n%%%%EOF\n" % (
            len(self.objects) + 1, root_id, trailer_extra.encode("latin-1"), xref)
        with open(path, "wb") as f:
            f.write(buf)


def raw_document(pages, path, fonts=None):
    """pages: list of dicts {content, mediabox, extra (page dict extras), resources (override)}"""
    pdf = RawPdf()
    catalog = pdf.reserve()
    pages_id = pdf.reserve()
    f1 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    f2 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>")
    f3 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Times-Roman /Encoding /WinAnsiEncoding >>")
    default_res = "<< /Font << /F1 %d 0 R /F2 %d 0 R /F3 %d 0 R >> >>" % (f1, f2, f3)
    kids = []
    for p in pages:
        res = p.get("resources_fn")
        res = res(pdf, f1, f2, f3) if res else default_res
        contents = p["content"]
        if isinstance(contents, (list, tuple)):
            ids = [pdf.stream(c, compress=p.get("compress", False)) for c in contents]
            contents_ref = "[" + " ".join("%d 0 R" % i for i in ids) + "]"
        else:
            contents_ref = "%d 0 R" % pdf.stream(contents, compress=p.get("compress", False))
        mb = p.get("mediabox", "[0 0 612 792]")
        page_id = pdf.add("<< /Type /Page /Parent %d 0 R /MediaBox %s /Resources %s /Contents %s %s >>" % (
            pages_id, mb, res, contents_ref, p.get("extra", "")))
        kids.append(page_id)
    pdf.set(pages_id, "<< /Type /Pages /Count %d /Kids [%s] >>" % (len(kids), " ".join("%d 0 R" % k for k in kids)))
    pdf.set(catalog, "<< /Type /Catalog /Pages %d 0 R >>" % pages_id)
    pdf.write(path, catalog)


def make_page_tree():
    """
    page_tree.pdf: six pages in a page tree with several levels, for the tests of deleting,
    adding and exporting pages.

      root  (fonts and the page size are inherited from here)
       +- A        -> page 1 "alpha", page 2 "bravo" (rotated by 90 degrees)
       +- B        (its list of children is an object of its own; smaller page size inherited)
       |   +- C    -> page 3 "charlie"   (the only page of its node)
       |   +- D    -> page 4 "delta"
       |   +- page 5 "echo" (its own page size)
       +- page 6 "foxtrot"

    Page labels: i, ii for the first two pages, then 1, 2, 3, 4.

    Bookmarks (the page each leads to in brackets):

      Front matter [1]               unfolded
        Alpha section [1]
        Bravo section [2]            through an action instead of a destination
      Chapter charlie [3]            folded; its destination is given by name
        Charlie details [3]
      Chapter delta [4]              unfolded
        Echo inside delta [5]
      Chapter foxtrot [6]
      Website                        opens a web address

    Links: on page 1 to page 3; on page 6 to page 4 (written into the annotation list itself,
    and that list is an object of its own), to a web address, and to the named destination
    "charlie". The document opens on page 3.
    """
    pdf = RawPdf()
    catalog = pdf.reserve()
    root = pdf.reserve()
    f1 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    node_a, node_b, node_c, node_d = pdf.reserve(), pdf.reserve(), pdf.reserve(), pdf.reserve()
    b_kids = pdf.reserve()
    words = ["alpha", "bravo", "charlie", "delta", "echo", "foxtrot"]
    parents = [node_a, node_a, node_c, node_d, node_b, root]
    extras = ["", "/Rotate 90", "", "", "/MediaBox [0 0 500 700]", ""]
    ys = [700, 700, 520, 520, 620, 700]
    pages = [pdf.reserve() for _ in words]
    link = pdf.add("<< /Type /Annot /Subtype /Link /Rect [72 640 300 660] /Border [0 0 0] /Dest [%d 0 R /Fit] >>" % pages[2])
    web_link = pdf.add("<< /Type /Annot /Subtype /Link /Rect [72 560 300 580] /Border [0 0 0] "
                       "/A << /S /URI /URI (https://example.org/) >> >>")
    named_link = pdf.add("<< /Type /Annot /Subtype /Link /Rect [72 520 300 540] /Border [0 0 0] /Dest (charlie) >>")
    last_annots = pdf.add("[ << /Type /Annot /Subtype /Link /Rect [72 600 300 620] /Border [0 0 0] "
                          "/A << /S /GoTo /D [%d 0 R /Fit] >> >> %d 0 R %d 0 R ]" % (pages[3], web_link, named_link))
    for i, word in enumerate(words):
        content = pdf.stream("BT /F1 16 Tf 72 %d Td (Tree page %d %s) Tj ET\n"
                             "BT /F1 11 Tf 72 %d Td (Only page %d says %s here.) Tj ET\n"
                             % (ys[i], i + 1, word, ys[i] - 30, i + 1, word.upper()))
        annots = " /Annots [%d 0 R]" % link if i == 0 else " /Annots %d 0 R" % last_annots if i == 5 else ""
        pdf.set(pages[i], "<< /Type /Page /Parent %d 0 R /Contents %d 0 R %s%s >>" % (parents[i], content, extras[i], annots))
    pdf.set(node_a, "<< /Type /Pages /Parent %d 0 R /Count 2 /Kids [%d 0 R %d 0 R] >>" % (root, pages[0], pages[1]))
    pdf.set(node_b, "<< /Type /Pages /Parent %d 0 R /Count 3 /Kids %d 0 R /MediaBox [0 0 400 600] >>" % (root, b_kids))
    pdf.set(b_kids, "[%d 0 R %d 0 R %d 0 R]" % (node_c, node_d, pages[4]))
    pdf.set(node_c, "<< /Type /Pages /Parent %d 0 R /Count 1 /Kids [%d 0 R] >>" % (node_b, pages[2]))
    pdf.set(node_d, "<< /Type /Pages /Parent %d 0 R /Count 1 /Kids [%d 0 R] >>" % (node_b, pages[3]))
    pdf.set(root, "<< /Type /Pages /Count 6 /Kids [%d 0 R %d 0 R %d 0 R] /MediaBox [0 0 612 792] "
                  "/Resources << /Font << /F1 %d 0 R >> >> >>" % (node_a, node_b, pages[5], f1))

    outlines = pdf.reserve()
    front, alpha, bravo, charlie, details, delta, echo, foxtrot, web = [pdf.reserve() for _ in range(9)]
    pdf.set(front, "<< /Title (Front matter) /Parent %d 0 R /Next %d 0 R /First %d 0 R /Last %d 0 R /Count 2 "
                   "/Dest [%d 0 R /Fit] >>" % (outlines, charlie, alpha, bravo, pages[0]))
    pdf.set(alpha, "<< /Title (Alpha section) /Parent %d 0 R /Next %d 0 R /Dest [%d 0 R /XYZ 72 700 0] >>" % (front, bravo, pages[0]))
    pdf.set(bravo, "<< /Title (Bravo section) /Parent %d 0 R /Prev %d 0 R /A << /S /GoTo /D [%d 0 R /Fit] >> >>" % (front, alpha, pages[1]))
    pdf.set(charlie, "<< /Title (Chapter charlie) /Parent %d 0 R /Prev %d 0 R /Next %d 0 R /First %d 0 R /Last %d 0 R "
                     "/Count -1 /Dest (charlie) >>" % (outlines, front, delta, details, details))
    pdf.set(details, "<< /Title (Charlie details) /Parent %d 0 R /Dest [%d 0 R /Fit] >>" % (charlie, pages[2]))
    pdf.set(delta, "<< /Title (Chapter delta) /Parent %d 0 R /Prev %d 0 R /Next %d 0 R /First %d 0 R /Last %d 0 R "
                   "/Count 1 /Dest [%d 0 R /Fit] >>" % (outlines, charlie, foxtrot, echo, echo, pages[3]))
    pdf.set(echo, "<< /Title (Echo inside delta) /Parent %d 0 R /Dest [%d 0 R /Fit] >>" % (delta, pages[4]))
    pdf.set(foxtrot, "<< /Title (Chapter foxtrot) /Parent %d 0 R /Prev %d 0 R /Next %d 0 R /Dest [%d 0 R /Fit] >>" % (
        outlines, delta, web, pages[5]))
    pdf.set(web, "<< /Title (Website) /Parent %d 0 R /Prev %d 0 R /A << /S /URI /URI (https://example.org/) >> >>" % (
        outlines, foxtrot))
    pdf.set(outlines, "<< /Type /Outlines /First %d 0 R /Last %d 0 R /Count 8 >>" % (front, web))
    pdf.set(catalog, "<< /Type /Catalog /Pages %d 0 R /Outlines %d 0 R /OpenAction [%d 0 R /Fit] "
                     "/Names << /Dests << /Names [(charlie) [%d 0 R /Fit]] >> >> "
                     "/PageLabels << /Nums [0 << /S /r >> 2 << /S /D /St 1 >>] >> >>" % (root, outlines, pages[2], pages[2]))
    pdf.write(out("page_tree.pdf"), catalog)


def make_form_pages():
    """
    form_pages.pdf: three pages of a form, for the tests of what happens to form fields when
    their page leaves the document.

      name          text field on page 1 (field and widget in one object)
      agree         check box shown twice: on page 1 and on page 2
      notes         text field on page 2, also listed in the calculation order
      group.child   text field on page 3   } two fields under one parent
      group.other   text field on page 1   }

    The list of fields is an object of its own, and so is the form.
    """
    pdf = RawPdf()
    catalog = pdf.reserve()
    root = pdf.reserve()
    f1 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    pages = [pdf.reserve() for _ in range(3)]
    form, fields = pdf.reserve(), pdf.reserve()
    name, agree, agree_1, agree_2, notes, group, child, other = [pdf.reserve() for _ in range(8)]

    def text_field(obj, title, value, page, rect, parent=None):
        pdf.set(obj, "<< /Type /Annot /Subtype /Widget /FT /Tx /T (%s) /V (%s) /Rect %s /P %d 0 R /F 4 "
                     "/DA (/Helv 12 Tf 0 g)%s >>" % (title, value, rect, page, " /Parent %d 0 R" % parent if parent else ""))

    text_field(name, "name", "Alice Example", pages[0], "[72 600 300 624]")
    text_field(notes, "notes", "A private note", pages[1], "[72 600 300 624]")
    text_field(child, "child", "Typed on page three", pages[2], "[72 600 300 624]", group)
    text_field(other, "other", "Typed on page one", pages[0], "[72 500 300 524]", group)
    pdf.set(group, "<< /T (group) /Kids [%d 0 R %d 0 R] >>" % (child, other))
    pdf.set(agree, "<< /FT /Btn /T (agree) /V /Off /Kids [%d 0 R %d 0 R] >>" % (agree_1, agree_2))
    for widget, page in ((agree_1, pages[0]), (agree_2, pages[1])):
        pdf.set(widget, "<< /Type /Annot /Subtype /Widget /Parent %d 0 R /Rect [72 550 86 564] /P %d 0 R /F 4 /AS /Off >>" % (agree, page))
    pdf.set(fields, "[%d 0 R %d 0 R %d 0 R %d 0 R]" % (name, agree, notes, group))
    pdf.set(form, "<< /Fields %d 0 R /CO [%d 0 R] /NeedAppearances true /DA (/Helv 12 Tf 0 g) "
                  "/DR << /Font << /Helv %d 0 R >> >> >>" % (fields, notes, f1))
    annots = ["[%d 0 R %d 0 R %d 0 R]" % (name, agree_1, other), "[%d 0 R %d 0 R]" % (agree_2, notes), "[%d 0 R]" % child]
    for i, page in enumerate(pages):
        content = pdf.stream("BT /F1 16 Tf 72 700 Td (Form page %d) Tj ET\n" % (i + 1))
        pdf.set(page, "<< /Type /Page /Parent %d 0 R /Contents %d 0 R /Annots %s >>" % (root, content, annots[i]))
    pdf.set(root, "<< /Type /Pages /Count 3 /Kids [%s] /MediaBox [0 0 612 792] /Resources << /Font << /F1 %d 0 R >> >> >>" % (
        " ".join("%d 0 R" % p for p in pages), f1))
    pdf.set(catalog, "<< /Type /Catalog /Pages %d 0 R /AcroForm %d 0 R >>" % (root, form))
    pdf.write(out("form_pages.pdf"), catalog)


def make_layers():
    """
    layers.pdf: two pages, for the tests of adding pages whose content is on layers.

      page 1   ordinary text, large text on the layer "Hidden draft" (switched off), and a
               line on the layer "Shown notes" (switched on)
      page 2   ordinary text only

    A page copied into another document must keep what is hidden hidden. The file says it is
    PDF 1.5 in its catalog only, as a file does that was updated by a newer program.
    """
    pdf = RawPdf()
    catalog = pdf.reserve()
    root = pdf.reserve()
    f1 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    hidden = pdf.add("<< /Type /OCG /Name (Hidden draft) >>")
    shown = pdf.add("<< /Type /OCG /Name (Shown notes) >>")
    c1 = pdf.stream("BT /F1 16 Tf 72 700 Td (Layers page 1 visible) Tj ET\n"
                    "/OC /MC0 BDC BT /F1 30 Tf 72 500 Td (HIDDEN DRAFT MARK) Tj ET EMC\n"
                    "/OC /MC1 BDC BT /F1 12 Tf 72 640 Td (Shown layer note) Tj ET EMC\n")
    c2 = pdf.stream("BT /F1 16 Tf 72 700 Td (Layers page 2 plain) Tj ET\n")
    p1 = pdf.add("<< /Type /Page /Parent %d 0 R /Contents %d 0 R /Resources << /Font << /F1 %d 0 R >> "
                 "/Properties << /MC0 %d 0 R /MC1 %d 0 R >> >> >>" % (root, c1, f1, hidden, shown))
    p2 = pdf.add("<< /Type /Page /Parent %d 0 R /Contents %d 0 R /Resources << /Font << /F1 %d 0 R >> >> >>" % (root, c2, f1))
    pdf.set(root, "<< /Type /Pages /Count 2 /Kids [%d 0 R %d 0 R] /MediaBox [0 0 612 792] >>" % (p1, p2))
    pdf.set(catalog, "<< /Type /Catalog /Version /1.5 /Pages %d 0 R /OCProperties << /OCGs [%d 0 R %d 0 R] "
                     "/D << /Name (Default) /OFF [%d 0 R] /Order [%d 0 R %d 0 R] "
                     "/AS [<< /Event /Print /Category [/Print] /OCGs [%d 0 R] >>] >> >> >>" % (
                         root, hidden, shown, hidden, hidden, shown, hidden))
    pdf.write(out("layers.pdf"), catalog)


def make_extras():
    """
    extras.pdf: three pages that the document refers to from every place a PDF can, for the
    tests of what a copy that leaves pages out must not contain, and of what comes along when
    pages are added to another document. Every piece carries a word that occurs nowhere else.

      page 1   text "amber", picture Im1 (its bytes read AMBERPIXELS!)
      page 2   text "birch", picture Im2 (BIRCHPIXELS!), and the drawing Fm2, which has no
               resources of its own and draws Fm3 ("formtext birchform")
      page 3   text "cedar", picture Im3 (CEDARPIXELS!)

    All pages draw from one pool of resources, inherited from the top of the page tree.

      bookmarks        Chapter amberbook [1, by name], Chapter birchbook [2], Chapter cedarbook [3]
      named places     amberplace [1], birchplace [2], cedarplace [3] in a name tree with two
                       levels; oldamberplace [1], oldcedarplace [3] in the catalog (the old way)
      links            page 1: to "cedarplace", and to "birchplace" through an action;
                       page 3: to "oldamberplace"
      structure tree   one element per page with a description: amberalt, birchalt, cedaralt
      article thread   over pages 1 and 3, called "threadtitle"
      attachment       note.txt, saying "attachment walnut"
      form             text field "remark" on page 2 holding "typed birchvalue"; a second
                       description of the form (XFA) saying "xfa maple"
      private data     of the program that made the file: "private teak"
      page labels      A-1, A-2, A-3
      title            "Extras fixture"; the document opens on page 3
    """
    pdf = RawPdf()
    catalog = pdf.reserve()
    root = pdf.reserve()
    f1 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    words = ["amber", "birch", "cedar"]
    pages = [pdf.reserve() for _ in words]
    images = [pdf.stream("%sPIXELS!" % w.upper(), " /Type /XObject /Subtype /Image /Width 2 /Height 2 "
                         "/ColorSpace /DeviceRGB /BitsPerComponent 8") for w in words]
    fm3 = pdf.stream("BT /F1 10 Tf 0 4 Td (formtext birchform) Tj ET\n",
                     " /Type /XObject /Subtype /Form /BBox [0 0 200 20] /Resources << /Font << /F1 %d 0 R >> >>" % f1)
    fm2 = pdf.stream("q /Fm3 Do Q\n", " /Type /XObject /Subtype /Form /BBox [0 0 200 20]")

    struct_root = pdf.reserve()
    elems = [pdf.add("<< /Type /StructElem /S /P /P %d 0 R /Pg %d 0 R /K 0 /Alt (alt %salt) >>" % (struct_root, pages[i], w))
             for i, w in enumerate(words)]
    pdf.set(struct_root, "<< /Type /StructTreeRoot /K [%s] /ParentTree << /Nums [0 [%d 0 R] 1 [%d 0 R] 2 [%d 0 R]] >> "
                         "/ParentTreeNextKey 3 >>" % (" ".join("%d 0 R" % e for e in elems), elems[0], elems[1], elems[2]))

    thread, bead1, bead3 = pdf.reserve(), pdf.reserve(), pdf.reserve()
    pdf.set(thread, "<< /Type /Thread /F %d 0 R /I << /Title (threadtitle) >> >>" % bead1)
    pdf.set(bead1, "<< /Type /Bead /T %d 0 R /N %d 0 R /V %d 0 R /P %d 0 R /R [72 690 400 720] >>" % (thread, bead3, bead3, pages[0]))
    pdf.set(bead3, "<< /Type /Bead /N %d 0 R /V %d 0 R /P %d 0 R /R [72 690 400 720] >>" % (bead1, bead1, pages[2]))

    attached = pdf.stream("attachment walnut\n", " /Type /EmbeddedFile")
    filespec = pdf.add("<< /Type /Filespec /F (note.txt) /UF (note.txt) /EF << /F %d 0 R >> >>" % attached)

    xfa = pdf.stream("<xdp><template>xfa maple</template></xdp>")
    field = pdf.add("<< /Type /Annot /Subtype /Widget /FT /Tx /T (remark) /V (typed birchvalue) /Rect [72 500 300 524] "
                    "/P %d 0 R /F 4 /DA (/Helv 12 Tf 0 g) >>" % pages[1])
    form = pdf.add("<< /Fields [%d 0 R] /XFA %d 0 R /DA (/Helv 12 Tf 0 g) /DR << /Font << /Helv %d 0 R >> >> "
                   "/NeedAppearances true >>" % (field, xfa, f1))

    link_cedar = pdf.add("<< /Type /Annot /Subtype /Link /Rect [72 640 300 660] /Border [0 0 0] /Dest (cedarplace) >>")
    link_birch = pdf.add("<< /Type /Annot /Subtype /Link /Rect [72 610 300 630] /Border [0 0 0] "
                         "/A << /S /GoTo /D (birchplace) >> >>")
    link_amber = pdf.add("<< /Type /Annot /Subtype /Link /Rect [72 640 300 660] /Border [0 0 0] /Dest /oldamberplace >>")

    outlines, b1, b2, b3 = pdf.reserve(), pdf.reserve(), pdf.reserve(), pdf.reserve()
    pdf.set(b1, "<< /Title (Chapter amberbook) /Parent %d 0 R /Next %d 0 R /Dest (amberplace) >>" % (outlines, b2))
    pdf.set(b2, "<< /Title (Chapter birchbook) /Parent %d 0 R /Prev %d 0 R /Next %d 0 R /Dest [%d 0 R /Fit] >>" % (
        outlines, b1, b3, pages[1]))
    pdf.set(b3, "<< /Title (Chapter cedarbook) /Parent %d 0 R /Prev %d 0 R /Dest [%d 0 R /Fit] >>" % (outlines, b2, pages[2]))
    pdf.set(outlines, "<< /Type /Outlines /First %d 0 R /Last %d 0 R /Count 3 >>" % (b1, b3))

    leaf1 = pdf.add("<< /Limits [(amberplace) (birchplace)] /Names [(amberplace) [%d 0 R /Fit] "
                    "(birchplace) << /D [%d 0 R /Fit] >>] >>" % (pages[0], pages[1]))
    leaf2 = pdf.add("<< /Limits [(cedarplace) (cedarplace)] /Names [(cedarplace) [%d 0 R /Fit]] >>" % pages[2])
    places = pdf.add("<< /Kids [%d 0 R %d 0 R] >>" % (leaf1, leaf2))
    info = pdf.add("<< /Title (Extras fixture) /Producer (tools/make_fixtures.py) >>")

    extras = ["/StructParents 0 /Annots [%d 0 R %d 0 R] /B [%d 0 R]" % (link_cedar, link_birch, bead1),
              "/StructParents 1 /Annots [%d 0 R]" % field,
              "/StructParents 2 /Annots [%d 0 R] /B [%d 0 R]" % (link_amber, bead3)]
    for i, w in enumerate(words):
        body = ("/P << /MCID 0 >> BDC BT /F1 16 Tf 72 700 Td (Extras page %d %s) Tj ET EMC\n" % (i + 1, w)
                + "q 40 0 0 40 72 560 cm /Im%d Do Q\n" % (i + 1))
        if i == 1:
            body += "q 1 0 0 1 72 460 cm /Fm2 Do Q\n"
        pdf.set(pages[i], "<< /Type /Page /Parent %d 0 R /Contents %d 0 R %s >>" % (root, pdf.stream(body), extras[i]))
    pdf.set(root, "<< /Type /Pages /Count 3 /Kids [%s] /MediaBox [0 0 612 792] /Resources << /Font << /F1 %d 0 R >> "
                  "/XObject << /Im1 %d 0 R /Im2 %d 0 R /Im3 %d 0 R /Fm2 %d 0 R /Fm3 %d 0 R >> >> >>" % (
                      " ".join("%d 0 R" % p for p in pages), f1, images[0], images[1], images[2], fm2, fm3))
    pdf.set(catalog, "<< /Type /Catalog /Pages %d 0 R /Outlines %d 0 R /OpenAction [%d 0 R /Fit] "
                     "/Names << /Dests %d 0 R /EmbeddedFiles << /Names [(note.txt) %d 0 R] >> >> "
                     "/Dests << /oldamberplace [%d 0 R /Fit] /oldcedarplace [%d 0 R /Fit] >> "
                     "/StructTreeRoot %d 0 R /MarkInfo << /Marked true >> /Threads [%d 0 R] /AcroForm %d 0 R "
                     "/PieceInfo << /Example << /LastModified (D:20240101000000Z) /Private (private teak) >> >> "
                     "/PageLabels << /Nums [0 << /P (A-) /S /D >>] >> >>" % (
                         root, outlines, pages[2], places, filespec, pages[0], pages[2], struct_root, thread, form))
    pdf.write(out("extras.pdf"), catalog, trailer_extra=" /Info %d 0 R" % info)


def make_pool():
    """
    pool.pdf: three pages that all name the same list of resources, an object of its own that
    holds every picture of the document. Programs that make invoices and reports often write
    their files this way. Nothing but the page tree refers to the pages: no bookmarks, no
    links, no structure. So when a page is deleted, nothing in the document shows that it was
    ever there, and its picture is still on the list of every other page.

      page 1   text "copper", picture Im1 (its bytes read COPPERPIXEL!)
      page 2   text "nickel", picture Im2 (NICKELPIXEL!)
      page 3   text "silver", picture Im3 (SILVERPIXEL!) and, once more, the picture of page 1
    """
    pdf = RawPdf()
    catalog = pdf.reserve()
    root = pdf.reserve()
    f1 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    words = ["copper", "nickel", "silver"]
    images = [pdf.stream("%sPIXEL!" % w.upper(), " /Type /XObject /Subtype /Image /Width 2 /Height 2 "
                         "/ColorSpace /DeviceRGB /BitsPerComponent 8") for w in words]
    pool = pdf.add("<< /Font << /F1 %d 0 R >> /XObject << /Im1 %d 0 R /Im2 %d 0 R /Im3 %d 0 R >> >>" % (
        f1, images[0], images[1], images[2]))
    pages = []
    for i, w in enumerate(words):
        body = ("BT /F1 16 Tf 72 700 Td (Pool page %d %s) Tj ET\n" % (i + 1, w)
                + "q 40 0 0 40 72 560 cm /Im%d Do Q\n" % (i + 1))
        if i == 2:
            body += "q 40 0 0 40 172 560 cm /Im1 Do Q\n"
        pages.append(pdf.add("<< /Type /Page /Parent %d 0 R /MediaBox [0 0 612 792] /Resources %d 0 R /Contents %d 0 R >>" % (
            root, pool, pdf.stream(body))))
    pdf.set(root, "<< /Type /Pages /Count 3 /Kids [%s] >>" % " ".join("%d 0 R" % p for p in pages))
    pdf.set(catalog, "<< /Type /Catalog /Pages %d 0 R >>" % root)
    pdf.write(out("pool.pdf"), catalog)


def make_signed():
    """
    signed.pdf: two pages, and on the first a signature field that holds a digital signature.

    The signature is not a real one and would not verify. It is built like one, which is what
    matters here: the app must leave it exactly alone when it copies the file, leave it out
    when it copies the pages into another document, and not be confused by it when it writes
    the document anew. The field shows "Signed by signame"; the signature itself names
    "Signer signame".
    """
    pdf = RawPdf()
    catalog = pdf.reserve()
    root = pdf.reserve()
    f1 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    pages = [pdf.reserve(), pdf.reserve()]
    signature = pdf.add("<< /Type /Sig /Filter /Adobe.PPKLite /SubFilter /adbe.pkcs7.detached /Name (Signer signame) "
                        "/M (D:20240101000000Z) /ByteRange [0 100 200 300] /Contents <" + "00" * 64 + "> >>")
    look = pdf.stream("BT /F1 9 Tf 2 8 Td (Signed by signame) Tj ET\n",
                      " /Type /XObject /Subtype /Form /BBox [0 0 200 24] /Resources << /Font << /F1 %d 0 R >> >>" % f1)
    widget = pdf.add("<< /Type /Annot /Subtype /Widget /FT /Sig /T (Signature1) /V %d 0 R /Rect [72 500 272 524] "
                     "/P %d 0 R /F 132 /AP << /N %d 0 R >> >>" % (signature, pages[0], look))
    for i, page in enumerate(pages):
        content = pdf.stream("BT /F1 16 Tf 72 700 Td (Signed page %d %s) Tj ET\n" % (i + 1, ["contract", "appendix"][i]))
        pdf.set(page, "<< /Type /Page /Parent %d 0 R /Contents %d 0 R%s >>" % (
            root, content, " /Annots [%d 0 R]" % widget if i == 0 else ""))
    pdf.set(root, "<< /Type /Pages /Count 2 /Kids [%d 0 R %d 0 R] /MediaBox [0 0 612 792] "
                  "/Resources << /Font << /F1 %d 0 R >> >> >>" % (pages[0], pages[1], f1))
    pdf.set(catalog, "<< /Type /Catalog /Pages %d 0 R /AcroForm << /Fields [%d 0 R] /SigFlags 3 >> >>" % (root, widget))
    pdf.write(out("signed.pdf"), catalog)


def esc(s):
    return s.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")


def para_stream(lines, x, y, size=12, leading=15, font="F1"):
    parts = ["BT", "/%s %g Tf" % (font, size), "%g TL" % leading, "1 0 0 1 %g %g Tm" % (x, y)]
    for i, line in enumerate(lines):
        if i:
            parts.append("T*")
        parts.append("(%s) Tj" % esc(line))
    parts.append("ET")
    return "\n".join(parts) + "\n"


# --------------------------------------------------------------------------------------------
# reportlab
# --------------------------------------------------------------------------------------------
def make_reportlab():
    try:
        from reportlab.lib.enums import TA_JUSTIFY
        from reportlab.lib.pagesizes import letter
        from reportlab.lib.styles import ParagraphStyle
        from reportlab.pdfgen import canvas
        from reportlab.platypus import Frame, PageTemplate, BaseDocTemplate, Paragraph, Spacer
    except ImportError:
        warn("reportlab not installed")
        return

    # basic.pdf ----------------------------------------------------------------------------
    c = canvas.Canvas(out("basic.pdf"), pagesize=letter, invariant=1)
    c.setTitle("Basic fixture")
    c.setFont("Helvetica-Bold", 20)
    c.drawCentredString(306, 720, "Quarterly Report")
    c.setFont("Helvetica", 11)
    c.drawRightString(540, 690, "26 November 2026")
    t = c.beginText(72, 640)
    t.setFont("Helvetica", 12)
    t.setLeading(15)
    for line in PARA1:
        t.textLine(line)
    t.textLine("")
    for line in PARA2:
        t.textLine(line)
    t.textLine("")
    for line in BULLETS:
        t.textLine(line)
    c.drawText(t)
    c.setFont("Helvetica", 9)
    c.drawString(72, 40, "Page 1 of 2")
    c.showPage()
    c.setFont("Helvetica", 12)
    c.drawString(72, 700, "The second page has a single line of text.")
    c.setFont("Helvetica", 9)
    c.drawString(72, 40, "Page 2 of 2")
    c.showPage()
    c.save()

    # justified.pdf ------------------------------------------------------------------------
    body = ParagraphStyle("body", fontName="Times-Roman", fontSize=11, leading=14,
                          alignment=TA_JUSTIFY, firstLineIndent=18, spaceAfter=0)
    head = ParagraphStyle("head", fontName="Times-Bold", fontSize=16, leading=20, spaceAfter=8)
    lorem = ("Justified text stretches the spaces between words so that every line ends at the "
             "same right margin. Editing such a paragraph must keep the neighbouring paragraphs "
             "exactly where they were, and the edited paragraph should be justified again when "
             "it is written back. This sentence makes the paragraph long enough to wrap several "
             "times at the chosen column width.")
    second = ("Paragraphs in this fixture are separated only by a first line indent, which is "
              "how most books are typeset. There is no blank line between them, so the analysis "
              "has to rely on the short last line and the indent to find the boundary.")
    third = "A short final paragraph closes the page."
    doc = BaseDocTemplate(out("justified.pdf"), pagesize=letter, invariant=1,
                          leftMargin=90, rightMargin=90, topMargin=80, bottomMargin=80)
    frame = Frame(90, 80, 432, 632, leftPadding=0, rightPadding=0, topPadding=0, bottomPadding=0)
    doc.addPageTemplates([PageTemplate(id="p", frames=[frame])])
    doc.build([Paragraph("A Justified Chapter", head), Paragraph(lorem, body), Paragraph(second, body),
               Paragraph(third, body)])

    # columns.pdf --------------------------------------------------------------------------
    col = ParagraphStyle("col", fontName="Helvetica", fontSize=10, leading=12, spaceAfter=8)
    left_text = ("The left column is written first. It talks about apples, which are grown in "
                 "orchards and picked in autumn. Apples keep well through the winter months.")
    left_text2 = "A second left paragraph mentions pears, plums and cherries as well."
    right_text = ("The right column is written second. It talks about boats, which sail on "
                  "rivers and seas. Boats need regular care to stay watertight and safe.")
    right_text2 = "A second right paragraph mentions ferries, tugs and barges too."
    doc = BaseDocTemplate(out("columns.pdf"), pagesize=letter, invariant=1)
    f_left = Frame(72, 400, 225, 320, leftPadding=0, rightPadding=0, topPadding=0, bottomPadding=0)
    f_right = Frame(315, 400, 225, 320, leftPadding=0, rightPadding=0, topPadding=0, bottomPadding=0)
    doc.addPageTemplates([PageTemplate(id="two", frames=[f_left, f_right])])
    from reportlab.platypus import FrameBreak
    doc.build([Paragraph(left_text, col), Paragraph(left_text2, col), FrameBreak(),
               Paragraph(right_text, col), Paragraph(right_text2, col)])

    # form_shared.pdf ----------------------------------------------------------------------
    c = canvas.Canvas(out("form_shared.pdf"), pagesize=letter, invariant=1)
    # The inner form's bounding box is 300 x 60; the last line lies below it and is therefore
    # clipped away: it is in the file but no viewer shows it.
    c.beginForm("inner", 0, 0, 300, 60)
    t = c.beginText(0, 40)
    t.setFont("Helvetica", 12)
    t.setLeading(15)
    for line in ["Text inside a nested form object that is", "drawn on more than one page.", "",
                 "", "Hidden line outside the form box."]:
        t.textLine(line)
    c.drawText(t)
    c.endForm()
    c.beginForm("outer")
    c.saveState()
    c.translate(72, 560)
    c.doForm("inner")
    c.restoreState()
    c.setFont("Helvetica", 12)
    c.drawString(72, 520, "Outer form text stays untouched.")
    c.endForm()
    for n in (1, 2):
        c.doForm("outer")
        c.setFont("Helvetica", 12)
        c.drawString(72, 700, "Direct page text on page %d." % n)
        c.showPage()
    c.save()

    # big.pdf ------------------------------------------------------------------------------
    c = canvas.Canvas(out("big.pdf"), pagesize=letter, invariant=1)
    for n in range(1, 301):
        c.setFont("Helvetica-Bold", 14)
        c.drawString(72, 720, "Section %d" % n)
        t = c.beginText(72, 690)
        t.setFont("Helvetica", 11)
        t.setLeading(14)
        for k in range(30):
            t.textLine("Line %d of page %d carries some filler text to make the page realistic." % (k + 1, n))
        c.drawText(t)
        c.showPage()
    c.save()


# --------------------------------------------------------------------------------------------
# Hand-written content streams
# --------------------------------------------------------------------------------------------
def make_a4():
    # a4_turned.pdf: pages whose size is not a whole number of points. A4 is 595.276 x 841.89;
    # here it is upright, turned each way and cropped, and there is a page whose media box
    # starts somewhere else. Android's renderer counts in whole points - it calls A4
    # 595 x 841 - and some of its versions draw the page fitted into that, a fraction of a
    # percent smaller than it is. Whatever is checked against a drawing by its coordinates
    # has to allow for that, and nowhere more than in the far corner of a page.
    a4 = "[0 0 595.276 841.89]"
    frame = "0.6 G 0.75 w 12.5 12.5 570.276 816.89 re S\n"
    content = (para_stream(["A4 page text line one", "and a second line below it."], 72, 740)
               + para_stream(["Bottom marker"], 72, 100) + frame)
    raw_document([
        {"content": content, "mediabox": a4},
        {"content": content, "mediabox": a4, "extra": "/Rotate 90"},
        {"content": content, "mediabox": a4, "extra": "/Rotate 180"},
        {"content": content, "mediabox": a4, "extra": "/Rotate 270"},
        {"content": content, "mediabox": a4, "extra": "/Rotate 90 /CropBox [20.4 30.7 570.15 811.6]"},
        {"content": para_stream(["Offset media box text", "second offset line"], 60, 560)
         + para_stream(["Bottom marker"], 60, 80) + "0.6 G 0.75 w 22.5 32.25 395.9 571.7 re S\n",
         "mediabox": "[10.5 20.25 430.4 615.95]"},
    ], out("a4_turned.pdf"))


def make_hyphen():
    # hyphen.pdf: a paragraph in which words are parted at the ends of lines, as books and
    # newspapers set them: the hyphen is on the page and not in the word ("reno-" / "vation"
    # is "renovation"). The third line ends with a hyphen that does belong to its word: a
    # capital letter follows ("Anglo-" / "Saxon").
    lines = ["The committee was glad to see that the reno-",
             "vation of the boathouse had gone well, and con-",
             "gratulated the builders on their work. The Anglo-",
             "Saxon rowing week will be held there next year."]
    raw_document([{"content": para_stream(lines, 72, 720) + para_stream(["A line below the paragraph."], 72, 630)}],
                 out("hyphen.pdf"))


def make_room():
    """
    room.pdf: paragraphs with something under them, around them or beside them that is not
    text. A paragraph that is changed where it stands - nothing on the page being moved - has
    to stop at these. Every paragraph begins with a word of its own, by which the tests find
    it. Helvetica 11 on 14 throughout; the paragraphs have two lines unless it says otherwise.

      page 1   under the paragraph: a rule (Ruled), a picture (Pictured), a rule that is a thin
               filled box (Barred) - each with room for one more line above it; the underline
               of its own last line (Underlined) and a tint behind some of its words (Marked),
               which end no room
      page 2   around the paragraph: a tinted panel (Panelled, room for one more line), a tight
               frame (Framed, none), a table whose grid is one single path (Celled, one more
               line; Neighbour beside it has three), an oval of curves (Ballooned, two more
               lines), lines down the page (Lined, which end no room)
      page 3   what lies on the page: a field of the form (Fielded, one more line), a stamp
               (Stamped, one more line), the icon of a note (Noted) and a link (Linked), which
               end no room; a field beside a label of one line (Applicant name); a heading
               of one line on a tight tint (Shaded heading)
      page 4   a paragraph that reads up the page with a rule beside it (Sideways, one more
               line), a paragraph on a picture (Photographed, room for nine lines in all), a
               picture that begins within the last line of a paragraph (Signed, no room)
      page 5   shapes for the reading of their sides: two boxes of three sides each in one
               path, filled (which closes them) and the same again drawn as lines (which does
               not); three lines of which a clip leaves parts of two; a path of 6400 short
               lines, more than are kept
    """
    from reportlab.pdfbase.pdfmetrics import stringWidth
    size, lead = 11, 14
    body = ("is a paragraph that has something under it or around it which is not text and it must "
            "not run over that when it is made longer because nothing on this page is moved for it").split()

    def wrapped(marker, width, lines=2, fill=0.6):
        words = [marker]
        for w in body * 4:
            trial = flow_wrap(" ".join(words + [w]), width, size=size)
            if len(trial) > lines:
                break
            words.append(w)
            if len(trial) == lines and stringWidth(trial[-1], "Helvetica", size) >= fill * width:
                break
        return flow_wrap(" ".join(words), width, size=size)

    def para(marker, x, y, width=468, lines=2):
        return para_stream(wrapped(marker, width, lines), x, y, size=size, leading=lead)

    def line(x, y, s):
        return para_stream([s], x, y, size=size, leading=lead)

    def oval(cx, cy, rx, ry):
        kx, ky = 0.5523 * rx, 0.5523 * ry
        return ("%.3f %.3f m %.3f %.3f %.3f %.3f %.3f %.3f c %.3f %.3f %.3f %.3f %.3f %.3f c "
                "%.3f %.3f %.3f %.3f %.3f %.3f c %.3f %.3f %.3f %.3f %.3f %.3f c h" % (
                    cx + rx, cy, cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry,
                    cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy,
                    cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry,
                    cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy))

    pdf = RawPdf()
    catalog = pdf.reserve()
    root = pdf.reserve()
    f1 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    image = flow_image(pdf)
    pages = [pdf.reserve() for _ in range(5)]

    # --- page 1: what is under the paragraph ---------------------------------------------------
    p1 = (
        para("Ruled", 72, 720) + "0.4 G 0.75 w 72 684 m 540 684 l S\n"
        + para("Pictured", 72, 600) + "q 120 0 0 40 72 524 cm /Im1 Do Q\n"
        + para("Barred", 72, 480) + "0.4 g 72 443.25 468 0.75 re f\n0 g\n"
        + para("Underlined", 72, 380) + "0 G 0.6 w 72 364.5 m 272 364.5 l S\n"
        + "1 0.92 0.4 rg 100 262 120 13 re f\n0 g\n" + para("Marked", 72, 280)
    )

    # --- page 2: what is around the paragraph --------------------------------------------------
    p2 = (
        "0.92 g 72 684 468 52 re f\n0 g\n" + para("Panelled", 82, 720, 448)
        + line(72, 640, "A line under the panel.")
        + "0 G 0.75 w 72 566 468 40 re S\n" + para("Framed", 82, 590, 448)
        + line(72, 500, "A line under the frame.")
        + "0 G 0.5 w 72 460 m 540 460 l 72 404 m 540 404 l 72 362 m 540 362 l "
          "72 460 m 72 362 l 306 460 m 306 362 l 540 460 m 540 362 l S\n"
        + para("Celled", 80, 444, 218) + para("Neighbour", 314, 444, 218, lines=3)
        + line(80, 378, "Second row, left") + line(314, 378, "Second row, right")
        + "0 G 0.75 w " + oval(306, 290, 200, 40) + " S\n" + para("Ballooned", 176, 300, 260)
        + line(72, 180, "A line under the balloon.")
        + "0 G 0.5 w 72 150 m 72 40 l 540 150 m 540 40 l S\n" + para("Lined", 82, 130, 448)
    )

    # --- page 3: what lies on the page ---------------------------------------------------------
    p3 = (
        para("Fielded", 72, 720)
        + para("Stamped", 72, 600)
        + para("Noted", 72, 480)
        + line(72, 380, "Applicant name")
        + para("Linked", 72, 300)
        + "0.85 g 72 150 228 26 re f\n0 g\n" + line(82, 160, "Shaded heading")
    )
    box_look = pdf.stream("1 g 0 0 228 24 re f\n0 G 0.5 w 0.25 0.25 227.5 23.5 re S\n",
                          extra=" /Type /XObject /Subtype /Form /BBox [0 0 228 24]")
    wide_look = pdf.stream("1 g 0 0 220 20 re f\n0 G 0.5 w 0.25 0.25 219.5 19.5 re S\n",
                           extra=" /Type /XObject /Subtype /Form /BBox [0 0 220 20]")
    stamp_look = pdf.stream("0.8 0.1 0.1 RG 2 w 1 1 118 38 re S\n1 1 m 119 39 l S\n",
                            extra=" /Type /XObject /Subtype /Form /BBox [0 0 120 40]")
    answer = pdf.add("<< /Type /Annot /Subtype /Widget /FT /Tx /T (answer) /Rect [72 660 300 684] /P %d 0 R /F 4 "
                     "/DA (/Helv 11 Tf 0 g) /AP << /N %d 0 R >> >>" % (pages[2], box_look))
    stamp = pdf.add("<< /Type /Annot /Subtype /Stamp /Name /Approved /Rect [72 524 192 564] /P %d 0 R /F 4 "
                    "/AP << /N %d 0 R >> >>" % (pages[2], stamp_look))
    note = pdf.add("<< /Type /Annot /Subtype /Text /Name /Comment /Contents (A note under the paragraph) "
                   "/Rect [72 440 92 460] /P %d 0 R /F 4 >>" % pages[2])
    applicant = pdf.add("<< /Type /Annot /Subtype /Widget /FT /Tx /T (applicant) /Rect [180 372 400 392] /P %d 0 R /F 4 "
                        "/DA (/Helv 11 Tf 0 g) /AP << /N %d 0 R >> >>" % (pages[2], wide_look))
    link = pdf.add("<< /Type /Annot /Subtype /Link /Rect [72 240 300 270] /Border [0 0 0] /P %d 0 R /F 4 "
                   "/A << /S /URI /URI (https://example.org/room) >> >>" % pages[2])
    form = pdf.add("<< /Fields [%d 0 R %d 0 R] /DA (/Helv 11 Tf 0 g) /DR << /Font << /Helv %d 0 R >> >> >>" % (
        answer, applicant, f1))

    # --- page 4: sideways, and pictures under and over the text ----------------------------------
    sideways = wrapped("Sideways", 300)
    p4 = (
        "BT /F1 %g Tf %g TL 0 1 -1 0 100 200 Tm " % (size, lead)
        + " T* ".join("(%s) Tj" % esc(l) for l in sideways) + " ET\n"
        + "0 G 0.75 w 136 200 m 136 500 l S\n"
        + "q 290 0 0 140 250 600 cm /Im1 Do Q\n" + para("Photographed", 260, 720, 270)
        + para("Signed", 300, 480, 240) + "q 120 0 0 40 320 430 cm /Im1 Do Q\n"
    )

    # --- page 5: shapes --------------------------------------------------------------------------
    open_boxes = "100 700 m 200 700 l 200 650 l 100 650 l 300 700 m 400 700 l 400 650 l 300 650 l"
    steps = []
    for row in range(16):
        y = 300 - 8 * row
        steps.append("100 %d m" % y)
        for k in range(100):
            x = 100 + 4 * k
            steps.append("%d %d l %d %d l %d %d l %d %d l" % (x + 2, y, x + 2, y + 2, x + 4, y + 2, x + 4, y))
    p5 = (
        line(72, 740, "Shapes for the reading of sides.")
        + "0.8 g " + open_boxes + " f\n"
        + "1 0 0 1 0 -100 cm 0 G 1 w " + open_boxes + " S\n1 0 0 1 0 100 cm\n"
        + "q 100 400 100 60 re W n 0 G 1 w 50 430 m 400 430 l 150 300 m 150 500 l 300 420 m 300 460 l S Q\n"
        + "0 G 0.2 w " + " ".join(steps) + " S\n"
    )

    annots = {2: "[%d 0 R %d 0 R %d 0 R %d 0 R %d 0 R]" % (answer, stamp, note, applicant, link)}
    for i, content in enumerate((p1, p2, p3, p4, p5)):
        stream = pdf.stream(content, compress=(i == 4))
        pdf.set(pages[i], "<< /Type /Page /Parent %d 0 R /Contents %d 0 R%s >>" % (
            root, stream, " /Annots " + annots[i] if i in annots else ""))
    pdf.set(root, "<< /Type /Pages /Count 5 /Kids [%s] /MediaBox [0 0 612 792] "
                  "/Resources << /Font << /F1 %d 0 R >> /XObject << /Im1 %d 0 R >> >> >>" % (
                      " ".join("%d 0 R" % p for p in pages), f1, image))
    pdf.set(catalog, "<< /Type /Catalog /Pages %d 0 R /AcroForm %d 0 R >>" % (root, form))
    pdf.write(out("room.pdf"), catalog)


def make_raw():
    # rotated.pdf: same content on pages rotated 0/90/180/270, plus crop box and media box offsets
    content = (para_stream(["Rotated page text line one", "and a second line below it."], 72, 700)
               + para_stream(["Bottom marker"], 72, 100))
    raw_document([
        {"content": content},
        {"content": content, "extra": "/Rotate 90"},
        {"content": content, "extra": "/Rotate 180"},
        {"content": content, "extra": "/Rotate 270"},
        {"content": content, "extra": "/Rotate 90 /CropBox [36 60 500 760]"},
        {"content": para_stream(["Offset media box text", "second offset line"], 172, 800),
         "mediabox": "[100 100 712 892]"},
        {"content": content, "extra": "/Rotate -90"},
    ], out("rotated.pdf"))

    make_a4()
    make_hyphen()
    make_room()

    # operators.pdf: the less common ways of showing text
    p1 = "\n".join([
        "BT /F1 12 Tf 14 TL 1 0 0 1 72 720 Tm",
        "(Quote operator first line) Tj",
        "(moves to the next line itself) '",
        "2 0.5 (word and char spacing set here) \"",
        "0 Tw 0 Tc",
        "[(Ker) -30 (ned ) 20 (ar) -15 (ray) -250 (text)] TJ",
        "ET",
        "BT /F1 12 Tf 1 0 0 1 72 640 Tm (Stretched) Tj 150 Tz ( wide text) Tj 100 Tz ET",
        "BT /F1 12 Tf 1 0 0 1 72 610 Tm (Energy is mc) Tj 5 Ts /F1 8 Tf (2) Tj 0 Ts /F1 12 Tf ( in this line.) Tj ET",
        # fake bold: the same string twice, 0.3pt apart
        "BT /F1 12 Tf 1 0 0 1 72 580 Tm (Fake bold heading) Tj ET",
        "BT /F1 12 Tf 1 0 0 1 72.3 580 Tm (Fake bold heading) Tj ET",
        # invisible text (as produced by OCR)
        "BT 3 Tr /F1 12 Tf 1 0 0 1 72 550 Tm (Invisible OCR text layer) Tj 0 Tr ET",
        # one string that contains two words very far apart (tab-like)
        "BT /F1 12 Tf 1 0 0 1 72 520 Tm [(Name:) -6000 (Alice)] TJ ET",
        # coloured text
        "BT 0.8 0.1 0.1 rg /F2 12 Tf 1 0 0 1 72 490 Tm (Red bold paragraph line one) Tj",
        "0 -15 Td (red bold line two.) Tj 0 g ET",
        "",
    ])
    # page 2: content drawn through a flipped coordinate system that is never restored
    p2 = "\n".join([
        "1 0 0 -1 0 792 cm",
        "q",
        "BT /F1 12 Tf 1 0 0 -1 72 92 Tm (Flipped coordinate system line one) Tj",
        "1 0 0 -1 72 107 Tm (flipped line two continues here.) Tj ET",
        "q 0.5 0.5 0.5 rg 72 150 200 20 re f",
        "BT /F1 12 Tf 1 0 0 -1 72 200 Tm (Second block inside unbalanced save) Tj ET",
        "",
    ])
    # page 3: several content streams, split in the middle of a text object
    p3a = "BT /F1 12 Tf 15 TL 1 0 0 1 72 720 Tm (Content split across) Tj T* "
    p3b = "(two separate streams.) Tj ET\n" + para_stream(["Another paragraph further", "down the page."], 72, 600)
    # page 4: scaled text matrix and font size 1 (common in some exporters)
    p4 = "\n".join([
        "BT /F3 1 Tf 12 0 0 12 72 720 Tm (Font size one scaled by the matrix) Tj",
        "0 -1.25 TD (continues on a second line here.) Tj ET",
        "q 0.75 0 0 0.75 0 0 cm BT /F1 16 Tf 1 0 0 1 96 800 Tm (Scaled by the CTM to twelve points) Tj ET Q",
        "",
    ])
    raw_document([{"content": p1}, {"content": p2}, {"content": [p3a, p3b]}, {"content": p4, "compress": True}],
                 out("operators.pdf"))

    # scan.pdf: a page with no text at all, and one that only has an invisible text layer
    blank = "0.9 g 72 72 468 648 re f\n"
    ocr = blank + "BT 3 Tr /F1 12 Tf 15 TL 1 0 0 1 90 680 Tm (Scanned letter recognised by OCR) Tj T* (with a second recognised line.) Tj ET\n"
    raw_document([{"content": blank}, {"content": ocr}], out("scan.pdf"))

    # tight.pdf: table-like rows and a centred multi-line block
    rows = []
    y = 700
    for label, value in [("Invoice number", "2026-0042"), ("Customer", "Legacy Trading"), ("Total due", "R 1 250.00")]:
        rows.append("BT /F1 11 Tf 1 0 0 1 72 %d Tm (%s) Tj ET" % (y, esc(label)))
        rows.append("BT /F1 11 Tf 1 0 0 1 300 %d Tm (%s) Tj ET" % (y, esc(value)))
        y -= 18
    centred = []
    for i, (line, x) in enumerate([("A centred block of text", 232.6), ("that has three lines", 244.6), ("of different widths.", 247.3)]):
        centred.append("BT /F1 12 Tf 1 0 0 1 %g %d Tm (%s) Tj ET" % (x, 560 - 15 * i, esc(line)))
    raw_document([{"content": "\n".join(rows + centred) + "\n"}], out("tight.pdf"))


# --------------------------------------------------------------------------------------------
# LibreOffice, Chromium, Cairo
# --------------------------------------------------------------------------------------------
HTML = """<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>Fixture</title>
<style>
 body { font-family: 'Liberation Serif', 'Times New Roman', serif; font-size: 12pt; margin: 0; }
 h1 { font-family: 'Liberation Sans', Arial, sans-serif; font-size: 20pt; }
 p { text-align: justify; margin: 0 0 10pt 0; line-height: 1.3; }
 p.left { text-align: left; }
 td { border: 1px solid #888; padding: 3pt 6pt; font-size: 11pt; }
</style></head><body>
<h1>Annual Members Meeting</h1>
<p>The annual meeting of members was held in the main hall and was attended by more than
two hundred people. The chairperson opened the meeting with a short welcome and then
<b>presented the financial statements</b> for the year, which were adopted without changes.</p>
<p>After the break the discussion turned to the <i>building project</i>. Several members asked
about the timeline and the budget, and the committee promised to publish a detailed plan
before the end of the month so that everybody can comment on it.</p>
<p class="left">Café prices, naïve questions and the résumé of the treasurer were also discussed.</p>
<ul><li>Approve the minutes</li><li>Elect two new trustees</li><li>Set the date of the next meeting</li></ul>
<table><tr><td>Item</td><td>Amount</td></tr><tr><td>Hall hire</td><td>4 500</td></tr><tr><td>Catering</td><td>12 250</td></tr></table>
<p style="page-break-before: always">The second page starts with this paragraph, which is long enough to wrap onto a
second line at normal page width so that it counts as a real paragraph.</p>
</body></html>
"""


def make_libreoffice():
    soffice = shutil.which("soffice") or shutil.which("libreoffice")
    if not soffice:
        warn("LibreOffice not installed")
        return False
    with tempfile.TemporaryDirectory() as tmp:
        src = os.path.join(tmp, "lo_letter.html")
        with open(src, "w", encoding="utf-8") as f:
            f.write(HTML)
        profile = os.path.join(tmp, "profile")
        cmd = [soffice, "-env:UserInstallation=file://" + profile, "--headless", "--convert-to",
               "pdf:writer_web_pdf_Export", "--outdir", tmp, src]
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=240)
        produced = os.path.join(tmp, "lo_letter.pdf")
        if not os.path.exists(produced):
            warn("LibreOffice conversion failed: " + (r.stderr or r.stdout)[-300:])
            return False
        shutil.copy(produced, out("lo_letter.pdf"))
    return True


def make_chromium():
    try:
        from playwright.sync_api import sync_playwright
    except ImportError:
        warn("playwright (python) not installed, trying node")
        return make_chromium_node()
    with sync_playwright() as p:
        browser = p.chromium.launch()
        page = browser.new_page()
        page.set_content(HTML)
        page.pdf(path=out("chrome_article.pdf"), format="A4",
                 margin={"top": "25mm", "bottom": "25mm", "left": "25mm", "right": "25mm"})
        browser.close()
    return True


def make_chromium_node():
    node = shutil.which("node")
    if not node:
        warn("node not installed")
        return False
    with tempfile.TemporaryDirectory() as tmp:
        html = os.path.join(tmp, "page.html")
        with open(html, "w", encoding="utf-8") as f:
            f.write(HTML)
        script = os.path.join(tmp, "print.js")
        with open(script, "w") as f:
            f.write("""
const { chromium } = require('playwright');
(async () => {
  const browser = await chromium.launch();
  const page = await browser.newPage();
  await page.goto('file://' + process.argv[2]);
  await page.pdf({ path: process.argv[3], format: 'A4',
    margin: { top: '25mm', bottom: '25mm', left: '25mm', right: '25mm' } });
  await browser.close();
})().catch(e => { console.error(e); process.exit(1); });
""")
        r = subprocess.run([node, script, html, out("chrome_article.pdf")], capture_output=True, text=True, timeout=180)
        if r.returncode != 0:
            warn("Chromium print failed: " + r.stderr[-300:])
            return False
    return True


def make_cairo():
    tool = shutil.which("pdftocairo")
    src = out("lo_letter.pdf")
    if not tool or not os.path.exists(src):
        warn("pdftocairo or its input not available")
        return
    subprocess.run([tool, "-pdf", src, out("cairo.pdf")], check=False, timeout=120)


# --------------------------------------------------------------------------------------------
# fpdf2 (embedded TrueType, Identity-H) and matplotlib (Type 3 fonts)
# --------------------------------------------------------------------------------------------
def find_font(name):
    for root in ("/usr/share/fonts", os.path.expanduser("~/.fonts")):
        for dirpath, _, files in os.walk(root):
            if name in files:
                return os.path.join(dirpath, name)
    return None


def make_fpdf():
    try:
        from fpdf import FPDF
    except ImportError:
        warn("fpdf2 not installed")
        return
    font = find_font("DejaVuSans.ttf")
    if not font:
        warn("DejaVuSans.ttf not found")
        return
    pdf = FPDF(format="A4")
    pdf.set_compression(True)
    pdf.add_page()
    pdf.add_font("DejaVu", "", font)
    pdf.set_font("DejaVu", size=12)
    pdf.set_xy(25, 30)
    pdf.multi_cell(160, 6, "Unicode text: élève, über, Łódź and ñandú are written with an embedded "
                           "TrueType font, so every glyph has a proper Unicode mapping in the file.")
    pdf.set_xy(25, 60)
    pdf.multi_cell(160, 6, "Греческий и кириллица: αβγδ – привет мир.")
    pdf.output(out("fpdf_unicode.pdf"))


def make_matplotlib():
    try:
        import matplotlib
        matplotlib.use("pdf")
        import matplotlib.pyplot as plt
    except ImportError:
        warn("matplotlib not installed")
        return
    matplotlib.rcParams["pdf.fonttype"] = 3  # Type 3 fonts: glyphs are little drawing procedures
    matplotlib.rcParams["svg.hashsalt"] = "fixture"
    fig = plt.figure(figsize=(8.5, 11))
    fig.text(0.1, 0.9, "Chart title in a Type 3 font", fontsize=16)
    fig.text(0.1, 0.85, "A caption line drawn with glyph procedures.", fontsize=11)
    ax = fig.add_axes([0.15, 0.4, 0.7, 0.35])
    ax.plot([1, 2, 3, 4], [1, 4, 2, 5])
    ax.set_xlabel("Quarter")
    ax.set_ylabel("Revenue")
    fig.savefig(out("matplotlib_type3.pdf"), metadata={"CreationDate": None, "ModDate": None})
    plt.close(fig)


# --------------------------------------------------------------------------------------------
# Structural variants made from basic.pdf with qpdf (pikepdf)
# --------------------------------------------------------------------------------------------
def make_variants():
    try:
        import pikepdf
    except ImportError:
        warn("pikepdf not installed")
        return
    src = out("basic.pdf")
    if not os.path.exists(src):
        warn("basic.pdf missing")
        return

    with pikepdf.open(src) as pdf:
        pdf.save(out("xref_stream.pdf"), object_stream_mode=pikepdf.ObjectStreamMode.generate,
                 static_id=True, deterministic_id=False)
    with pikepdf.open(src) as pdf:
        pdf.save(out("linearized.pdf"), linearize=True, static_id=True)
    with pikepdf.open(src) as pdf:
        pdf.save(out("encrypted_owner.pdf"), static_id=True,
                 encryption=pikepdf.Encryption(owner="owner-secret", user="", R=6,
                                               allow=pikepdf.Permissions(extract=False, modify_other=False)))
    with pikepdf.open(src) as pdf:
        pdf.save(out("encrypted_user.pdf"), static_id=True,
                 encryption=pikepdf.Encryption(owner="owner-secret", user="open-sesame", R=6))

    # annotated.pdf: highlights written by "another application", in assorted styles
    with pikepdf.open(src) as pdf:
        page = pdf.pages[0]
        A = pikepdf.Array
        N = pikepdf.Name

        def annot(subtype, rect, quads=None, color=(1, 1, 0), extra=None):
            d = pikepdf.Dictionary(Type=N.Annot, Subtype=N("/" + subtype), Rect=A(rect), C=A(color), F=4)
            if quads is not None:
                d.QuadPoints = A(quads)
            if extra:
                for k, v in extra.items():
                    d[k] = v
            return pdf.make_indirect(d)

        # first line of paragraph 1 sits on baseline 640, Helvetica 12
        top, bottom = 651.0, 637.0
        annots = [
            # standard order: TL TR BL BR, covering "The first paragraph" (which ends at x = 173.4)
            annot("Highlight", [72, bottom, 174, top], [72, top, 174, top, 72, bottom, 174, bottom]),
            # ring order (BL BR TR TL) as the specification text literally says, second line
            annot("Highlight", [72, bottom - 15, 250, top - 15],
                  [72, bottom - 15, 250, bottom - 15, 250, top - 15, 72, top - 15], color=(0.5, 1, 0.5)),
            # no QuadPoints at all: only a Rect, third line
            annot("Highlight", [72, bottom - 30, 200, top - 30], None, color=(1, 0.6, 0.8)),
            # other markup kinds must be left alone
            annot("Underline", [72, bottom - 45, 160, top - 45],
                  [72, top - 45, 160, top - 45, 72, bottom - 45, 160, bottom - 45], color=(1, 0, 0)),
            # hidden annotation must not be shown
            annot("Highlight", [300, 300, 400, 320], [300, 320, 400, 320, 300, 300, 400, 300],
                  extra={"/F": 2}),
        ]
        page.Annots = pdf.make_indirect(A(annots))  # indirect array, as many producers write it
        pdf.save(out("annotated.pdf"), static_id=True)

    # incremental.pdf: a file that already carries an incremental update
    make_incremental(src, out("incremental.pdf"))

    # form_stamp.pdf: annotations that are neither text markup nor links
    make_form_stamp(src, out("form_stamp.pdf"))

    # encrypted_cert.pdf: claims certificate (public-key) encryption
    make_cert_encrypted(src, out("encrypted_cert.pdf"))


def make_cert_encrypted(src, dst):
    """
    A file that says it is encrypted for the holder of a certificate (the public-key security
    handler, /Filter /Adobe.PubSec). Nothing in it is really encrypted: readers must give up
    as soon as they see the handler, and that - a clean refusal - is what is tested. The app
    does not bundle the cryptography library this handler needs.
    """
    import re
    data = open(src, "rb").read()
    m = re.search(rb"startxref\s+(\d+)\s+%%EOF\s*$", data)
    size = re.findall(rb"/Size\s+(\d+)", data)
    root = re.findall(rb"/Root\s+(\d+)\s+(\d+)\s+R", data)
    ident = re.findall(rb"/ID\s*(\[[^\]]*\])", data)
    if not m or not size or not root:
        warn("cannot build encrypted_cert.pdf from " + src)
        return
    prev = int(m.group(1))
    new_id = int(size[-1])
    buf = bytearray(data)
    if not buf.endswith(b"\n"):
        buf += b"\n"
    offset = len(buf)
    recipient = b"3082" + b"00" * 30
    buf += (b"%d 0 obj\n<< /Filter /Adobe.PubSec /SubFilter /adbe.pkcs7.s5 /V 4 /R 4 /Length 128 "
            b"/CF << /DefaultCryptFilter << /CFM /AESV2 /Length 16 /EncryptMetadata true "
            b"/Recipients [<%s>] >> >> /StmF /DefaultCryptFilter /StrF /DefaultCryptFilter >>\nendobj\n"
            % (new_id, recipient))
    xref = len(buf)
    buf += b"xref\n%d 1\n%010d 00000 n \n" % (new_id, offset)
    buf += b"trailer\n<< /Size %d /Root %d %d R /Encrypt %d 0 R /ID %s /Prev %d >>\nstartxref\n%d\n%%%%EOF\n" % (
        new_id + 1, int(root[-1][0]), int(root[-1][1]), new_id,
        ident[-1] if ident else b"[<0123456789abcdef0123456789abcdef> <0123456789abcdef0123456789abcdef>]", prev, xref)
    with open(dst, "wb") as f:
        f.write(buf)


def make_form_stamp(src, dst):
    """
    Page 1 gets a filled-in form field, a stamp and a sticky note; page 2 only things that do
    not count as "content the reader would miss": a link and a hidden stamp. Android's renderer
    draws none of these before Android 15, so the app has to say so.
    """
    import pikepdf
    with pikepdf.open(src) as pdf:
        A = pikepdf.Array
        N = pikepdf.Name
        D = pikepdf.Dictionary

        def form(data, bbox, resources=None):
            x = pdf.make_stream(data)
            x["/Type"] = N.XObject
            x["/Subtype"] = N.Form
            x["/BBox"] = A(bbox)
            if resources is not None:
                x["/Resources"] = resources
            return x

        helv = pdf.make_indirect(D(Type=N.Font, Subtype=N.Type1, BaseFont=N.Helvetica))
        field_ap = form(b"0.9 0.93 1 rg 0 0 220 22 re f 0 g BT /Helv 11 Tf 4 7 Td (Jane Example) Tj ET",
                        [0, 0, 220, 22], D(Font=D(Helv=helv)))
        field = pdf.make_indirect(D(
            Type=N.Annot, Subtype=N.Widget, FT=N.Tx, T="name", V="Jane Example", F=4,
            Rect=A([72, 420, 292, 442]), DA="/Helv 11 Tf 0 g", AP=D(N=field_ap)))
        stamp = pdf.make_indirect(D(
            Type=N.Annot, Subtype=N.Stamp, F=4, Rect=A([330, 415, 500, 447]), Contents="APPROVED",
            AP=D(N=form(b"0.8 0 0 RG 2 w 1 1 168 30 re S BT /Helv 16 Tf 0.8 0 0 rg 34 9 Td (APPROVED) Tj ET",
                        [0, 0, 170, 32], D(Font=D(Helv=helv))))))
        note = pdf.make_indirect(D(
            Type=N.Annot, Subtype=N.Text, F=4, Rect=A([520, 640, 540, 660]), Contents="Check this figure",
            Name=N.Comment, C=A([1, 0.8, 0])))
        pdf.pages[0].Annots = A([field, stamp, note])
        pdf.Root.AcroForm = pdf.make_indirect(D(Fields=A([field]), DR=D(Font=D(Helv=helv)), DA="/Helv 11 Tf 0 g"))

        link = pdf.make_indirect(D(
            Type=N.Annot, Subtype=N.Link, F=4, Rect=A([72, 700, 200, 715]), Border=A([0, 0, 0]),
            A=D(S=N.URI, URI="https://example.com/")))
        hidden = pdf.make_indirect(D(
            Type=N.Annot, Subtype=N.Stamp, F=2, Rect=A([300, 300, 400, 330]),
            AP=D(N=form(b"1 0 0 rg 0 0 100 30 re f", [0, 0, 100, 30]))))
        pdf.pages[1].Annots = A([link, hidden])
        pdf.save(dst, static_id=True)


def make_incremental(src, dst):
    """Appends a hand-written incremental update (a new Info dictionary) to a classic-xref PDF."""
    import re
    data = open(src, "rb").read()
    m = re.search(rb"startxref\s+(\d+)\s+%%EOF\s*$", data)
    size = re.findall(rb"/Size\s+(\d+)", data)
    root = re.findall(rb"/Root\s+(\d+)\s+(\d+)\s+R", data)
    if not m or not size or not root:
        warn("cannot build incremental.pdf from " + src)
        return
    prev = int(m.group(1))
    new_id = int(size[-1])
    buf = bytearray(data)
    if not buf.endswith(b"\n"):
        buf += b"\n"
    offset = len(buf)
    buf += b"%d 0 obj\n<< /Title (Basic fixture) /Subject (updated incrementally) >>\nendobj\n" % new_id
    xref = len(buf)
    buf += b"xref\n%d 1\n%010d 00000 n \n" % (new_id, offset)
    buf += b"trailer\n<< /Size %d /Root %d %d R /Info %d 0 R /Prev %d >>\nstartxref\n%d\n%%%%EOF\n" % (
        new_id + 1, int(root[-1][0]), int(root[-1][1]), new_id, prev, xref)
    with open(dst, "wb") as f:
        f.write(buf)


# --------------------------------------------------------------------------------------------
# Boxes to tick
# --------------------------------------------------------------------------------------------
def circle_path(cx, cy, r):
    k = 0.5523 * r
    return ("%.3f %.3f m %.3f %.3f %.3f %.3f %.3f %.3f c %.3f %.3f %.3f %.3f %.3f %.3f c "
            "%.3f %.3f %.3f %.3f %.3f %.3f c %.3f %.3f %.3f %.3f %.3f %.3f c h" % (
                cx + r, cy, cx + r, cy + k, cx + k, cy + r, cx, cy + r,
                cx - k, cy + r, cx - r, cy + k, cx - r, cy,
                cx - r, cy - k, cx - k, cy - r, cx, cy - r,
                cx + k, cy - r, cx + r, cy - k, cx + r, cy))


def scan_image(width=850, height=1100):
    """
    A page as a scanner delivers it: grey values with a little noise, here with a few boxes on
    it, one of them ticked. Returns the samples and the boxes as (left, top, right, bottom,
    ticked) in pixels – the outer edge of their lines.
    """
    seed = [12345]

    def noise():
        seed[0] = (seed[0] * 1103515245 + 12345) & 0x7FFFFFFF
        return (seed[0] >> 16) % 9 - 4

    # (noisy only where the boxes are: noise does not pack, and the file is kept in the repository)
    rows = [bytearray((max(0, min(255, 246 + noise())) if 60 <= y < 340 and 60 <= x < 520 else 246) for x in range(width))
            for y in range(height)]

    def dark(x, y, value=45):
        if 0 <= x < width and 0 <= y < height:
            rows[y][x] = max(0, min(255, value + noise() * 3))

    def frame(left, top, side, line=2):
        for t in range(line):
            for i in range(side):
                dark(left + i, top + t)
                dark(left + i, top + side - 1 - t)
                dark(left + t, top + i)
                dark(left + side - 1 - t, top + i)

    def stroke(x1, y1, x2, y2, pen=2):
        steps = int(max(abs(x2 - x1), abs(y2 - y1)) * 2) + 1
        for i in range(steps + 1):
            x = x1 + (x2 - x1) * i / steps
            y = y1 + (y2 - y1) * i / steps
            for dx in range(pen):
                for dy in range(pen):
                    dark(int(x) + dx, int(y) + dy)

    def words(left, top, count):
        # grey bars where a line of print would be
        x = left
        for i in range(count):
            w = 18 + (i * 37) % 40
            for yy in range(top, top + 9):
                for xx in range(x, x + w):
                    if (xx + yy * 3 + i) % 5:
                        dark(xx, yy, 70)
            x += w + 9

    boxes = []
    for i, ticked in enumerate((False, True, False)):
        left, top, side = 100, 150 + i * 60, 18
        frame(left, top, side)
        if ticked:
            stroke(left + 4, top + 9, left + 7, top + 13)
            stroke(left + 7, top + 13, left + 14, top + 4)
        words(left + 34, top + 5, 6)
        boxes.append((left, top, left + side, top + side, ticked))
    words(100, 90, 9)
    return b"".join(bytes(r) for r in rows), boxes


def make_boxes():
    """
    boxes.pdf: boxes to tick that are drawn on the page – nothing here is a form field.

      page 1 (A4)        boxes drawn in every usual way, some of them marked, and things
                         that are no boxes
      page 2 (turned)    two boxes on a page that is displayed turned by 90 degrees
      page 3 (a scan)    a picture of a page with three boxes, the second one ticked

    The comments name each box; BOXES in the tests lists where they are.
    """
    pdf = RawPdf()
    catalog = pdf.reserve()
    root = pdf.reserve()
    f1 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    f2 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>")
    zd = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /ZapfDingbats >>")
    fonts = "<< /Font << /F1 %d 0 R /F2 %d 0 R /ZD %d 0 R >> >>" % (f1, f2, zd)

    def label(x, y, text, size=11, font="F1"):
        return "BT /%s %g Tf %g %g Td (%s) Tj ET\n" % (font, size, x, y, esc(text))

    c = []
    c.append(label(72, 790, "Registration form", 16, "F2"))
    # plain: one rectangle, stroked
    c.append("0.8 w 72 738 12 12 re S\n" + label(96, 740, "I agree to the terms (a box of four lines)"))
    # four thin filled bars
    c.append("72 702 10 0.6 re f 72 711.4 10 0.6 re f 72 702 0.6 10 re f 81.4 702 0.6 10 re f\n"
             + label(96, 703, "Send me the newsletter (a box of four thin bars)"))
    # ticked by whoever made the document
    c.append("0.8 w 72 666 12 12 re S 1.2 w 74.5 671.5 m 77.5 668.5 l 82 676 l S\n"
             + label(96, 668, "Ticked by the sender"))
    # crossed, corner to corner
    c.append("0.8 w 72 630 12 12 re S 72 630 m 84 642 l S 72 642 m 84 630 l S\n"
             + label(96, 632, "Crossed by the sender"))
    # a character of a symbol font
    c.append("BT /ZD 14 Tf 72 595 Td (o) Tj ET\n" + label(96, 596, "A box that is a character of a symbol font"))
    # rounded corners
    c.append("0.8 w 73.5 557 m 82.5 557 l 84.5 557 85 557.5 85 559.5 c 85 568.5 l 85 570.5 84.5 571 82.5 571 c "
             "73.5 571 l 71.5 571 71 570.5 71 568.5 c 71 559.5 l 71 557.5 71.5 557 73.5 557 c h S\n"
             + label(96, 560, "A box with rounded corners"))
    # faint lines
    c.append("0.75 G 0.5 w 72 522 12 12 re S 0 G\n" + label(96, 524, "A box drawn faintly"))
    # white on a tinted band
    c.append("0.85 0.92 1 rg 60 480 320 28 re f 1 g 72 486 12 12 re f 0.3 G 0.8 w 72 486 12 12 re S 0 g 0 G\n"
             + label(96, 488, "A white box on a tinted band"))
    # cells of a table
    c.append("0.6 w 72 432 54 18 re S 90 432 m 90 450 l S 108 432 m 108 450 l S\n"
             + label(74, 453, "Yes", 7) + label(93, 453, "No", 7) + label(109, 453, "Maybe", 6)
             + label(140, 437, "Cells of a table"))
    # no boxes: a letter, a filled square, a circle, a field to write in
    c.append(label(72, 384, "O", 24) + "110 386 9 9 re f\n0.8 w " + circle_path(150, 391, 6) + " S\n"
             + "0.8 w 200 384 150 16 re S\n" + label(360, 388, "(none of these is a box to tick)", 9))
    # too large, and too small
    c.append("0.8 w 72 290 60 60 re S\n" + label(140, 316, "A frame, not a box to tick"))
    c.append("0.4 w 72 262 4 4 re S\n" + label(96, 261, "Too small to be one"))
    # text to edit, for what the two features make of each other
    c.append(para_stream(["The boxes above are drawn with lines; none of them is a form field.",
                          "Ticking one draws a tick into it, and that is all it does."], 72, 215, size=11, leading=14))
    # in the far corner of the page, where a renderer's rounding shows most
    c.append("0.8 w 540 40 12 12 re S\n" + label(478, 43, "Far corner", 10))
    page1 = pdf.stream("".join(c), compress=True)

    # Page 2 is displayed turned by 90 degrees; what is upright on screen is written turned back.
    def turned_label(display_x, display_baseline, text):
        return "BT /F1 11 Tf 0 1 -1 0 %g %g Tm (%s) Tj ET\n" % (display_baseline, display_x, esc(text))

    t = [turned_label(100, 60, "A page that is displayed turned")]
    t.append("0.8 w 100 100 12 12 re S\n" + turned_label(124, 110, "An empty box on a turned page"))
    t.append("0.8 w 140 100 12 12 re S 1.2 w 146.5 102.4 m 149 104.8 l 142.9 109.7 l S\n"
             + turned_label(124, 150, "A ticked box on a turned page"))
    page2 = pdf.stream("".join(t))

    samples, _ = scan_image()
    image = pdf.stream(samples, " /Type /XObject /Subtype /Image /Width 850 /Height 1100 /ColorSpace /DeviceGray "
                                "/BitsPerComponent 8", compress=True)
    page3 = pdf.stream("q 612 0 0 792 0 0 cm /Im0 Do Q\n")

    a4 = "[0 0 595.276 841.89]"
    kids = [
        pdf.add("<< /Type /Page /Parent %d 0 R /MediaBox %s /Resources %s /Contents %d 0 R >>" % (root, a4, fonts, page1)),
        pdf.add("<< /Type /Page /Parent %d 0 R /MediaBox [0 0 612 792] /Rotate 90 /Resources %s /Contents %d 0 R >>" % (root, fonts, page2)),
        pdf.add("<< /Type /Page /Parent %d 0 R /MediaBox [0 0 612 792] /Resources << /XObject << /Im0 %d 0 R >> >> "
                "/Contents %d 0 R >>" % (root, image, page3)),
    ]
    pdf.set(root, "<< /Type /Pages /Count 3 /Kids [%s] >>" % " ".join("%d 0 R" % k for k in kids))
    pdf.set(catalog, "<< /Type /Catalog /Pages %d 0 R >>" % root)
    pdf.write(out("boxes.pdf"), catalog)


def make_form_boxes(name="form_boxes.pdf", xfa=False):
    """
    form_boxes.pdf: tick boxes and option buttons that are real form fields.

      agree        tick box, not ticked; its states are called Yes and Off
      newsletter   tick box, ticked; its "on" state is called Checked
      colour       three options (Red, Green, Blue), Green chosen; one has to stay chosen
      size         three options (S, M, L), none chosen; may be cleared again
      locked       tick box the form does not allow to be changed
      bare         tick box without any picture of its states (the page draws its outline)
      both         one tick box shown twice: on page 1 and on page 2
      send         a push button, and "name", a text field: neither is a box to tick

    form_xfa.pdf is the same form carrying a second description of itself (XFA).
    """
    pdf = RawPdf()
    catalog = pdf.reserve()
    root = pdf.reserve()
    f1 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    pages = [pdf.reserve(), pdf.reserve()]
    form = pdf.reserve()

    def look(content, size=13):
        return pdf.stream(content, " /Type /XObject /Subtype /Form /BBox [0 0 %d %d] /Resources << >>" % (size, size))

    box_off = look("q 0.8 w 0.4 0.4 12.2 12.2 re S Q\n")
    box_on = look("q 0.8 w 0.4 0.4 12.2 12.2 re S 1.3 w 1 J 1 j 3 6.5 m 5.5 3.5 l 10 10 l S Q\n")
    ring = "q 0.8 w " + circle_path(6.5, 6.5, 5.8) + " S Q\n"
    radio_off = look(ring)
    radio_on = look(ring + "q " + circle_path(6.5, 6.5, 3) + " f Q\n")

    fields = []
    annots = [[], []]

    def widget(page, rect, body):
        obj = pdf.add("<< /Type /Annot /Subtype /Widget /Rect %s /P %d 0 R /F 4 %s >>" % (rect, pages[page], body))
        annots[page].append(obj)
        return obj

    def tick_box(title, rect, on, checked, extra="", with_look=True):
        ap = " /AP << /N << /%s %d 0 R /Off %d 0 R >> >>" % (on, box_on, box_off) if with_look else ""
        state = on if checked else "Off"
        obj = widget(0, rect, "/FT /Btn /T (%s) /V /%s /AS /%s%s %s" % (title, state, state, ap, extra))
        fields.append(obj)
        return obj

    def options(title, names, rects, chosen, flags):
        parent = pdf.reserve()
        kids = []
        for n, rect in zip(names, rects):
            state = n if n == chosen else "Off"
            kids.append(widget(0, rect, "/Parent %d 0 R /AS /%s /AP << /N << /%s %d 0 R /Off %d 0 R >> >>" % (
                parent, state, n, radio_on, radio_off)))
        pdf.set(parent, "<< /FT /Btn /Ff %d /T (%s) /V /%s /Kids [%s] >>" % (
            flags, title, chosen or "Off", " ".join("%d 0 R" % k for k in kids)))
        fields.append(parent)

    tick_box("agree", "[72 700 85 713]", "Yes", False)
    tick_box("newsletter", "[72 670 85 683]", "Checked", True)
    options("colour", ["Red", "Green", "Blue"], ["[72 640 85 653]", "[142 640 155 653]", "[212 640 225 653]"], "Green", 32768 + 16384)
    options("size", ["S", "M", "L"], ["[72 610 85 623]", "[142 610 155 623]", "[212 610 225 623]"], None, 32768)
    tick_box("locked", "[72 580 85 593]", "Yes", False, extra="/Ff 1")
    tick_box("bare", "[72 550 85 563]", "Yes", False, with_look=False)
    # one field, two places
    both = pdf.reserve()
    both_kids = [
        widget(0, "[72 520 85 533]", "/Parent %d 0 R /AS /Off /AP << /N << /On %d 0 R /Off %d 0 R >> >>" % (both, box_on, box_off)),
        widget(1, "[72 700 85 713]", "/Parent %d 0 R /AS /Off /AP << /N << /On %d 0 R /Off %d 0 R >> >>" % (both, box_on, box_off)),
    ]
    pdf.set(both, "<< /FT /Btn /T (both) /V /Off /Kids [%s] >>" % " ".join("%d 0 R" % k for k in both_kids))
    fields.append(both)
    button_look = look("q 0.9 g 0 0 60 16 re f Q BT /Helv 9 Tf 0 g 18 4 Td (Send) Tj ET\n")
    fields.append(widget(0, "[72 480 132 496]", "/FT /Btn /Ff 65536 /T (send) /AP << /N %d 0 R >>" % button_look))
    fields.append(widget(0, "[72 440 300 462]", "/FT /Tx /T (name) /V (Alice Example) /DA (/Helv 12 Tf 0 g)"))

    def label(x, y, text, size=11):
        return "BT /F1 %g Tf %g %g Td (%s) Tj ET\n" % (size, x, y, esc(text))

    c1 = [label(72, 740, "A form with boxes to tick", 16)]
    c1.append(label(96, 703, "I agree to the terms"))
    c1.append(label(96, 673, "Send me the newsletter"))
    c1.append(label(92, 643, "Red") + label(162, 643, "Green") + label(232, 643, "Blue"))
    c1.append(label(92, 613, "Small") + label(162, 613, "Medium") + label(232, 613, "Large"))
    c1.append(label(96, 583, "Cannot be changed"))
    c1.append("0.8 w 72.4 550.4 12.2 12.2 re S\n" + label(96, 553, "A field without a picture of its own"))
    c1.append(label(96, 523, "Shown here and on the next page"))
    c2 = [label(72, 740, "The second page of the form", 16), label(96, 703, "The same box as on page one")]
    contents = [pdf.stream("".join(c1)), pdf.stream("".join(c2))]
    for i, page in enumerate(pages):
        pdf.set(page, "<< /Type /Page /Parent %d 0 R /Contents %d 0 R /Annots [%s] >>" % (
            root, contents[i], " ".join("%d 0 R" % a for a in annots[i])))
    pdf.set(root, "<< /Type /Pages /Count 2 /Kids [%s] /MediaBox [0 0 612 792] /Resources << /Font << /F1 %d 0 R >> >> >>" % (
        " ".join("%d 0 R" % p for p in pages), f1))
    extra = ""
    if xfa:
        packet = pdf.stream('<xdp:xdp xmlns:xdp="http://ns.adobe.com/xdp/"><template/></xdp:xdp>')
        extra = " /XFA %d 0 R" % packet
    pdf.set(form, "<< /Fields [%s] /DA (/Helv 12 Tf 0 g) /DR << /Font << /Helv %d 0 R >> >>%s >>" % (
        " ".join("%d 0 R" % f for f in fields), f1, extra))
    pdf.set(catalog, "<< /Type /Catalog /Pages %d 0 R /AcroForm %d 0 R >>" % (root, form))
    pdf.write(out(name), catalog)


# --------------------------------------------------------------------------------------------
# Documents for moving the text below an edited paragraph ("flow")
# --------------------------------------------------------------------------------------------
FLOW_SENTENCES = [
    "The club had a busy year on the water and an even busier one on land.",
    "Membership grew for the third season in a row, helped by the open days in spring.",
    "The boathouse roof was repaired before the winter rains, slightly under budget.",
    "Two new coaching launches were bought with the help of a grant from the city.",
    "Junior crews trained four mornings a week and brought home medals from three regattas.",
    "The committee met eleven times and every meeting had enough members present to decide.",
    "Costs for fuel and insurance rose, while income from hiring out the hall fell a little.",
    "A survey showed that most members want longer opening hours at the weekend.",
    "Volunteers gave more than two thousand hours, which the club could never have paid for.",
    "Next year the slipway has to be rebuilt, and the plans are with the harbour office.",
]

A4 = "[0 0 595 842]"


def flow_wrap(text, width, font="Helvetica", size=11):
    """Breaks text into lines no wider than width, by the font's real widths."""
    from reportlab.pdfbase.pdfmetrics import stringWidth
    lines, cur = [], ""
    for word in text.split():
        trial = word if not cur else cur + " " + word
        if stringWidth(trial, font, size) <= width or not cur:
            cur = trial
        else:
            lines.append(cur)
            cur = word
    if cur:
        lines.append(cur)
    return lines


def flow_text(marker, sentences, start=0):
    """A paragraph that begins with a word no other paragraph has, so that tests can find it."""
    picked = [FLOW_SENTENCES[(start + i) % len(FLOW_SENTENCES)] for i in range(sentences)]
    return marker + ": " + " ".join(picked)


def flow_lines(lines, x, y, size=11, leading=14, font="F1"):
    """Lines of text from the baseline y downwards; returns (content, baseline below the last line)."""
    return para_stream(lines, x, y, size=size, leading=leading, font=font), y - leading * len(lines)


def flow_image(pdf, width=40, height=20):
    """A small picture: a blue-to-green gradient with a darker frame."""
    rows = bytearray()
    for yy in range(height):
        for xx in range(width):
            edge = xx in (0, width - 1) or yy in (0, height - 1)
            if edge:
                rows += bytes((40, 60, 90))
            else:
                rows += bytes((90, 120 + 3 * yy, 235 - 4 * xx))
    return pdf.stream(bytes(rows), extra=" /Type /XObject /Subtype /Image /Width %d /Height %d"
                      " /ColorSpace /DeviceRGB /BitsPerComponent 8" % (width, height), compress=True)


def make_flow():
    """
    flow.pdf: a report of four A4 pages with a running head and page numbers.

      page 1   full to the last line; its last paragraph runs on to page 2
      page 2   begins with the rest of that paragraph and ends half way down; a link
      page 3   begins with a heading ("Appendix") and is short
      page 4   full to the last line, and nothing follows it

    Body text is Helvetica 11 on 14, from x = 72 to 523; first baseline 770, last 70.
    Every paragraph begins with a word of its own (Alpha:, Bravo:, ...).
    """
    try:
        import reportlab  # noqa: F401  (widths for breaking lines)
    except ImportError:
        warn("reportlab not available: flow.pdf, flow_table.pdf, flow_odd.pdf")
        return
    width = 451
    first, last, lead = 770, 70, 14
    image_holder = {}

    def resources(pdf, f1, f2, f3):
        if "id" not in image_holder:
            image_holder["id"] = flow_image(pdf)
        return "<< /Font << /F1 %d 0 R /F2 %d 0 R /F3 %d 0 R >> /XObject << /Im1 %d 0 R >> >>" % (
            f1, f2, f3, image_holder["id"])

    def furniture(number):
        from reportlab.pdfbase.pdfmetrics import stringWidth
        foot = "Page %d of 4" % number
        x = (595 - stringWidth(foot, "Helvetica", 9)) / 2
        return ("BT /F1 9 Tf 72 806 Td (Riverside Rowing Club - annual report) Tj ET\n"
                "0.5 w 72 798 m 523 798 l S\n"
                "BT /F1 9 Tf %.2f 36 Td (%s) Tj ET\n" % (x, foot))

    # ---- page 1 ----
    c = [furniture(1)]
    y = first
    c.append("BT /F2 18 Tf 72 %d Td (Annual report) Tj ET\n" % y)
    y -= 30
    for marker, n, start in (("Alpha", 4, 0), ("Bravo", 3, 4)):
        part, y = flow_lines(flow_wrap(flow_text(marker, n, start), width), 72, y)
        c.append(part)
        y -= 8
    # a picture with a frame around it and a caption under it
    y -= 4
    c.append("q 120 0 0 60 72 %d cm /Im1 Do Q\n" % (y - 50))
    c.append("0.3 G 0.75 w 70 %d 124 64 re S 0 G\n" % (y - 52))
    y -= 66
    c.append("BT /F1 9 Tf 72 %d Td (Figure 1: the boathouse seen from the river) Tj ET\n" % y)
    y -= 22
    part, y = flow_lines(flow_wrap(flow_text("Charlie", 5, 7), width), 72, y)
    c.append(part)
    y -= 12
    # a heading with a line under it
    c.append("BT /F2 12 Tf 72 %d Td (Membership) Tj ET\n" % y)
    c.append("0.75 w 72 %g m 141 %g l S\n" % (y - 2.5, y - 2.5))
    y -= 20
    part, y = flow_lines(flow_wrap(flow_text("Delta", 4, 2), width), 72, y)
    c.append(part)
    y -= 8
    part, y = flow_lines(["\x95 Renew the lease of the boathouse", "\x95 Order six new oars",
                          "\x95 Paint the clubroom"], 86, y)
    c.append(part)
    y -= 8
    part, y = flow_lines(flow_wrap(flow_text("Echo", 6, 5), width), 72, y)
    c.append(part)
    y -= 8
    # the paragraph that fills the page and runs on
    fox = flow_wrap(flow_text("Foxtrot", 40, 1), width)
    room = (y - last) // lead + 1
    y = last + lead * (room - 1)  # so that the last line stands exactly on the last baseline
    part, y = flow_lines(fox[:room], 72, y)
    c.append(part)
    assert y + lead == last, (y, last)
    page1 = "".join(c)

    # ---- page 2 ----
    c = [furniture(2)]
    y = first
    rest = fox[room:room + 3]
    part, y = flow_lines(rest, 72, y)
    c.append(part)
    y -= 8
    part, y = flow_lines(flow_wrap(flow_text("Golf", 4, 3), width), 72, y)
    c.append(part)
    y -= 8
    hotel = flow_wrap(flow_text("Hotel", 4, 6), width)
    hotel_y = y
    part, y = flow_lines(hotel, 72, y)
    c.append(part)
    page2 = "".join(c)
    # a link over the first words of the Hotel paragraph
    link = ("/Annots [<< /Type /Annot /Subtype /Link /Rect [72 %d 150 %d] /Border [0 0 0]"
            " /A << /S /URI /URI (https://example.org/hotel) >> >>]" % (hotel_y - 3, hotel_y + 9))

    # ---- page 3 ----
    c = [furniture(3)]
    y = first
    c.append("BT /F2 16 Tf 72 %d Td (Appendix) Tj ET\n" % y)
    y -= 28
    part, y = flow_lines(flow_wrap(flow_text("India", 3, 8), width), 72, y)
    c.append(part)
    page3 = "".join(c)

    # ---- page 4 ----
    c = [furniture(4)]
    y = first
    part, y = flow_lines(flow_wrap(flow_text("Juliet", 5, 9), width), 72, y)
    c.append(part)
    y -= 8
    kilo = flow_wrap(flow_text("Kilo", 60, 2), width)
    room = (y - last) // lead + 1
    y = last + lead * (room - 1)
    part, y = flow_lines(kilo[:room], 72, y)
    c.append(part)
    assert y + lead == last, (y, last)
    page4 = "".join(c)

    raw_document([
        {"content": page1, "mediabox": A4, "resources_fn": resources},
        {"content": page2, "mediabox": A4, "resources_fn": resources, "extra": link},
        {"content": page3, "mediabox": A4, "resources_fn": resources},
        {"content": page4, "mediabox": A4, "resources_fn": resources},
    ], out("flow.pdf"))
    make_flow_table()
    make_flow_odd()
    make_flow_book()
    make_flow_foot()
    make_flow_form()


def make_flow_form():
    """
    flow_form.pdf: four A4 pages that end with something drawn right under a short line of
    text, for what belongs to that line and what belongs to the page.

      page 1   a form, full to the last line: that line is the label "Notes:", and the three
               lines to write on are below it, in the margin; across the very foot of the
               page a coloured stripe - on this page only
      page 2   begins lower, with a heading; ends with "Remarks:" and three lines to write
               on, which reach down to where the content of a page ends
      page 3   a letter that ends with "Yours faithfully," and room for a signature under it
      page 4   ends with a table without lines down it: five rows with a rule under each,
               the last row on the last line of the page and its rule in the margin

    Body text is Helvetica 11 on 14, from x = 72 to 523; first baseline 770, last 70. No
    running heads and no page numbers. Paragraphs begin with a word of their own (F1:, G1:,
    H1:, T1:, ...).
    """
    try:
        import reportlab  # noqa: F401  (widths for breaking lines)
    except ImportError:
        warn("reportlab not available: flow_form.pdf")
        return
    width = 451
    first, last, lead = 770, 70, 14

    def filled(c, y, marker, start, until):
        """A long paragraph whose last line stands exactly on the baseline until."""
        lines = flow_wrap(flow_text(marker, 60, start), width)
        room = (y - until) // lead + 1
        y = until + lead * (room - 1)
        part, y = flow_lines(lines[:room], 72, y)
        c.append(part)
        assert y + lead == until, (y, until)

    def paragraphs(c, y, specs):
        for marker, n, start in specs:
            part, y = flow_lines(flow_wrap(flow_text(marker, n, start), width), 72, y)
            c.append(part)
            y -= 8
        return y

    def rule(y):
        return "0.5 w 72 %d m 523 %d l S\n" % (y, y)

    # ---- page 1: a form that is full; lines to write on in the margin, a stripe at the foot ----
    c = []
    y = paragraphs(c, first, (("F1", 5, 0), ("F2", 6, 3), ("F3", 5, 6)))
    filled(c, y, "F4", 1, last + lead + 8)
    c.append("BT /F1 11 Tf 72 %d Td (Notes:) Tj ET\n" % last)
    for k in (1, 2, 3):
        c.append(rule(last - 18 * k))
    c.append("0.20 0.33 0.55 rg 0 0 595 6 re f\n")
    page1 = "".join(c)

    # ---- page 2: begins lower; "Remarks:" and lines to write on down to the foot ----
    c = ["BT /F2 14 Tf 72 700 Td (Application for a mooring) Tj ET\n"]
    y = paragraphs(c, 672, (("G1", 4, 2), ("G2", 5, 5), ("G3", 4, 8)))
    filled(c, y, "G4", 3, 142 + lead + 8)
    c.append("BT /F1 11 Tf 72 142 Td (Remarks:) Tj ET\n")
    for yy in (124, 100, 76):
        c.append(rule(yy))
    page2 = "".join(c)

    # ---- page 3: a letter that ends with its closing ----
    c = ["BT /F1 11 Tf 72 %d Td (9 December 2026) Tj ET\n" % first]
    y = paragraphs(c, first - lead - 8, (("H1", 5, 1), ("H2", 6, 4), ("H3", 5, 7)))
    filled(c, y, "H4", 2, 126 + lead + 8)
    c.append("BT /F1 11 Tf 72 126 Td (Yours faithfully,) Tj ET\n")
    page3 = "".join(c)

    # ---- page 4: a table without lines down it, to the last line of the page ----
    c = []
    y = paragraphs(c, first, (("T1", 4, 0), ("T2", 5, 4)))
    rows = [("Mooring A, north bank", "1 240.00"), ("Mooring B, north bank", "1 240.00"),
            ("Mooring C, by the slipway", "1 480.00"), ("Mooring D, south bank", "980.00"),
            ("Mooring E, south bank", "980.00")]
    top = last + 36 * (len(rows) - 1)
    filled(c, y, "T3", 6, top + 20 + 22)
    c.append(rule(top + 20))
    for k, (item, price) in enumerate(rows):
        yy = top - 36 * k
        c.append("BT /F1 11 Tf 72 %d Td (%s) Tj ET\n" % (yy, item))
        c.append("BT /F1 11 Tf 440 %d Td (%s) Tj ET\n" % (yy, price))
        c.append(rule(yy - 16))
    page4 = "".join(c)

    raw_document([
        {"content": page1, "mediabox": A4},
        {"content": page2, "mediabox": A4},
        {"content": page3, "mediabox": A4},
        {"content": page4, "mediabox": A4},
    ], out("flow_form.pdf"))


def make_flow_foot():
    """
    flow_foot.pdf: three A4 pages with something at the foot of each, for what stays there
    when the text above it gets longer and what goes on with the text.

      page 1   full to the last line; in the margin below the text a small picture in the
               corner (initials) and a short rule - on this page only, so nothing says that
               they are what every page has
      page 2   carries on from page 1 and is full: its last line is a line to sign on - a
               label, a rule, and a picture (a signature) that hangs below the rule, most of
               it in the margin
      page 3   a letter: it begins lower on the page, ends half way down and has "Signed"
               and "Date" with their rules on the last line of the page

    Body text is Helvetica 11 on 14, from x = 72 to 523; first baseline 770, last 70. No
    running heads and no page numbers. Paragraphs begin with a word of their own (M1:, N1:,
    L1:, ...).
    """
    try:
        import reportlab  # noqa: F401  (widths for breaking lines)
    except ImportError:
        warn("reportlab not available: flow_foot.pdf")
        return
    width = 451
    first, last, lead = 770, 70, 14
    holder = {}

    def resources(pdf, f1, f2, f3):
        if "id" not in holder:
            holder["id"] = flow_image(pdf)
        return "<< /Font << /F1 %d 0 R /F2 %d 0 R /F3 %d 0 R >> /XObject << /Im1 %d 0 R >> >>" % (
            f1, f2, f3, holder["id"])

    def filled(c, y, marker, start, until):
        """A long paragraph cut so that its last line stands exactly on the baseline until."""
        lines = flow_wrap(flow_text(marker, 60, start), width)
        room = (y - until) // lead + 1
        y = until + lead * (room - 1)
        part, y = flow_lines(lines[:room], 72, y)
        c.append(part)
        assert y + lead == until, (y, until)
        return lines[room:]

    # ---- page 1: full, with initials and a rule in the margin ----
    c = []
    y = first
    for marker, n, start in (("M1", 5, 0), ("M2", 6, 3), ("M3", 5, 6)):
        part, y = flow_lines(flow_wrap(flow_text(marker, n, start), width), 72, y)
        c.append(part)
        y -= 8
    rest = filled(c, y, "M4", 1, last)
    c.append("q 30 0 0 15 493 38 cm /Im1 Do Q\n")
    c.append("0.5 w 72 44 m 200 44 l S\n")
    page1 = "".join(c)

    # ---- page 2: carries on; a line to sign on is its last line ----
    c = []
    y = first
    part, y = flow_lines(rest[:4], 72, y)
    c.append(part)
    y -= 8
    for marker, n, start in (("N1", 6, 2), ("N2", 7, 5), ("N3", 6, 8)):
        part, y = flow_lines(flow_wrap(flow_text(marker, n, start), width), 72, y)
        c.append(part)
        y -= 8
    filled(c, y, "N4", 4, last + 2 * lead)
    c.append("BT /F1 11 Tf 72 %d Td (Signature:) Tj ET\n" % last)
    c.append("0.5 w 130 %d m 330 %d l S\n" % (last - 2, last - 2))
    c.append("q 80 0 0 32 150 %d cm /Im1 Do Q\n" % (last - 26))
    page2 = "".join(c)

    # ---- page 3: a letter, signed at the foot ----
    c = ["BT /F2 14 Tf 72 700 Td (Riverside Rowing Club) Tj ET\n",
         "BT /F1 11 Tf 72 672 Td (9 December 2026) Tj ET\n"]
    y = 644
    for marker, n, start in (("L1", 4, 0), ("L2", 3, 4), ("L3", 3, 7)):
        part, y = flow_lines(flow_wrap(flow_text(marker, n, start), width), 72, y)
        c.append(part)
        y -= 8
    c.append("BT /F1 11 Tf 72 %d Td (Signed:) Tj ET\n0.5 w 116 %d m 300 %d l S\n" % (last, last - 2, last - 2))
    c.append("BT /F1 11 Tf 330 %d Td (Date:) Tj ET\n0.5 w 362 %d m 523 %d l S\n" % (last, last - 2, last - 2))
    page3 = "".join(c)

    raw_document([
        {"content": page1, "mediabox": A4, "resources_fn": resources},
        {"content": page2, "mediabox": A4, "resources_fn": resources},
        {"content": page3, "mediabox": A4, "resources_fn": resources},
    ], out("flow_foot.pdf"))


def make_flow_book():
    """
    flow_book.pdf: a book of 25 pages, for text that no longer fits on its page and has to go
    on on the next - or cannot.

    Body text is Helvetica 11 on 14 with 7 points between paragraphs, 451 wide; first baseline
    770, the last 70 or a little above (nothing is made to stand on a grid). As in a book, the
    text stands nearer the inner edge: from x = 80 on right-hand pages (1, 3, ...), from
    x = 64 on left-hand pages. Running head with a rule under it: the chapter on right-hand
    pages, the title of the book on left-hand ones; the page number at the foot. Every
    paragraph begins with a word of its own (R01:, R02:, ...).

      page  1      chapter 1 begins: its heading stands low on the page; text to the last line
      page  2      full; a paragraph runs on from page 1
      page  3      full
      page  4      the chapter ends less than half way down
      page  5      chapter 2 begins (heading low on the page); full
      page  6      full, and its last paragraph ends with the page (its last line is short)
      page  7      begins with a new paragraph; full, and the chapter ends with the page
      page  8      chapter 3 begins (heading low on the page); full
      page  9      full
      page 10      a page on its side for a wide table (842 x 595)
      page 11      full
      page 12      a plate: a picture all over the page, with a caption
      page 13      full
      page 14      text in two columns, full
      pages 15-24  ten full pages of text that runs on
      page 25      full; the last page
    """
    try:
        from reportlab.pdfbase.pdfmetrics import stringWidth
    except ImportError:
        warn("reportlab not available: flow_book.pdf")
        return
    width, first, last, lead, gap = 451, 770, 70, 14, 7
    holder = {}
    count = {"n": 0, "seed": 7}

    def resources(pdf, f1, f2, f3):
        if "id" not in holder:
            holder["id"] = flow_image(pdf)
        return "<< /Font << /F1 %d 0 R /F2 %d 0 R /F3 %d 0 R >> /XObject << /Im1 %d 0 R >> >>" % (
            f1, f2, f3, holder["id"])

    def left_of(number):
        return 80 if number % 2 == 1 else 64

    def furniture(number, chapter):
        x = left_of(number)
        head = chapter if number % 2 == 1 else "The River Book"
        hx = x + width - stringWidth(head, "Helvetica", 9) if number % 2 == 1 else x
        foot = str(number)
        return ("BT /F1 9 Tf %.2f 806 Td (%s) Tj ET\n" % (hx, head)
                + "0.5 w %d 798 m %d 798 l S\n" % (x, x + width)
                + "BT /F1 9 Tf %.2f 36 Td (%s) Tj ET\n" % (x + (width - stringWidth(foot, "Helvetica", 9)) / 2, foot))

    def paragraph(sentences=None):
        count["n"] += 1
        count["seed"] = (count["seed"] * 73 + 19) % 101
        n = sentences or 4 + count["seed"] % 6
        return flow_wrap(flow_text("R%02d" % count["n"], n, count["seed"] % 10), width)

    class Story:
        """Text that runs on from page to page."""

        def __init__(self):
            self.rest = None  # the lines of a paragraph that the end of a page parted
            self.y = first

        def fill(self, x, y=first, stop=last, until=None):
            """
            Sets text from the baseline y down to stop. With until, no paragraph begins below
            that baseline. Leaves the baseline of the line after the last in self.y.
            """
            parts = []
            while True:
                if self.rest is None:
                    if y < stop or (until is not None and y < until):
                        break
                    self.rest = paragraph()
                room = int((y - stop) // lead) + 1
                if room <= 0:
                    break
                take = self.rest[:room]
                parts.append(para_stream(take, x, y, size=11, leading=lead))
                y -= lead * len(take)
                if len(take) < len(self.rest):
                    self.rest = self.rest[len(take):]
                    break
                self.rest = None
                y -= gap
            self.y = y
            return "".join(parts)

        def close(self, x):
            """A last paragraph that ends exactly with the page, on a short line."""
            assert self.rest is None
            room = int((self.y - last) // lead) + 1
            lines = paragraph(14)[:room - 1] + ["and so it ended."]
            assert len(lines) == room and room >= 3, room
            self.y -= lead * room
            return para_stream(lines, x, self.y + lead * room, size=11, leading=lead)

    pages = []

    def text_page(content):
        pages.append({"content": content, "mediabox": A4, "resources_fn": resources, "compress": True})

    def opening(number, chapter, title, story, **how):
        x = left_of(number)
        return (furniture(number, chapter) + "BT /F2 20 Tf %d 640 Td (%s) Tj ET\n" % (x, title)
                + story.fill(x, 596, **how))

    def running(number, chapter, story, **how):
        return furniture(number, chapter) + story.fill(left_of(number), **how)

    # ---- chapter 1: pages 1 to 4 ----
    story = Story()
    text_page(opening(1, "The river", "1  The river", story))
    text_page(running(2, "The river", story))
    text_page(running(3, "The river", story))
    text_page(running(4, "The river", story, until=640))
    assert story.rest is None and 420 < story.y < 640, story.y

    # ---- chapter 2: pages 5 to 7 ----
    story = Story()
    text_page(opening(5, "The boats", "2  The boats", story))
    text_page(running(6, "The boats", story, until=250) + story.close(left_of(6)))
    assert story.rest is None
    text_page(running(7, "The boats", story, until=250) + story.close(left_of(7)))
    assert story.rest is None

    # ---- chapter 3: pages 8, 9, 11 and 13, with a table and a plate between them ----
    story = Story()
    text_page(opening(8, "The crews", "3  The crews", story))
    text_page(running(9, "The crews", story))
    # page 10: on its side, for a wide table
    c = ["BT /F2 12 Tf 60 540 Td (Table 1: crews and their results by season) Tj ET\n"]
    rows = ["Season", "2019", "2020", "2021", "2022", "2023"]
    cols = ["Senior eight", "Junior four", "Masters pair", "Novice eight", "Coxed four"]
    c.append("0.75 w\n")
    for r in range(len(rows) + 1):
        c.append("60 %d m 782 %d l S\n" % (510 - 28 * r, 510 - 28 * r))
    for k in range(len(cols) + 2):
        c.append("%d 510 m %d %d l S\n" % (60 + 120.33 * k, 60 + 120.33 * k, 510 - 28 * len(rows)))
    for r, label in enumerate(rows):
        c.append("BT /F1 10 Tf 66 %d Td (%s) Tj ET\n" % (492 - 28 * r, label))
        for k, name in enumerate(cols):
            cell = name if r == 0 else "%d wins, %d races" % ((r * 3 + k * 5) % 7, 9 + (r + k) % 5)
            c.append("BT /F1 10 Tf %d %d Td (%s) Tj ET\n" % (66 + 120.33 * (k + 1), 492 - 28 * r, cell))
    pages.append({"content": "".join(c), "mediabox": "[0 0 842 595]", "resources_fn": resources, "compress": True})
    text_page(running(11, "The crews", story))
    # page 12: a plate
    pages.append({"content": "q 595 0 0 842 0 0 cm /Im1 Do Q\n"
                             "BT /F2 11 Tf 1 g 64 60 Td (Plate 1: the boathouse at dusk) Tj ET\n",
                  "mediabox": A4, "resources_fn": resources, "compress": True})
    text_page(running(13, "The crews", story))

    # ---- page 14: two columns ----
    c = [furniture(14, "The crews")]
    for k, x in enumerate((64, 300)):
        y = first
        for marker, n, start in (("C%da" % (k + 1), 9, 2 + k), ("C%db" % (k + 1), 12, 5 + k), ("C%dc" % (k + 1), 40, 1 + k)):
            lines = flow_wrap(flow_text(marker, n, start), 215)
            room = int((y - last) // lead) + 1
            take = lines[:room]
            c.append(para_stream(take, x, y, size=11, leading=lead))
            y -= lead * len(take) + gap
    text_page("".join(c))

    # ---- chapter 4: pages 15 to 25 ----
    story = Story()
    for number in range(15, 26):
        text_page(running(number, "The seasons", story))

    assert len(pages) == 25, len(pages)
    raw_document(pages, out("flow_book.pdf"))


def make_flow_table():
    """
    flow_table.pdf: pages where what is below a paragraph is not simply more text.

      page 1   an invoice: a table with lines down its whole height, totals, a tinted panel
               with two paragraphs in it, a box to tick, a line to sign on, a footer
      page 2   an article in two columns with a note across the page under them; the
               paragraphs of one column do not begin where those of the other do
      page 3   text beside a picture and across the page below it
      page 4   years on the left and what happened in them on the right, as in a CV: rows of
               a table that has no lines
    """
    holder = {}

    def resources(pdf, f1, f2, f3):
        if "id" not in holder:
            holder["id"] = flow_image(pdf)
        return "<< /Font << /F1 %d 0 R /F2 %d 0 R /F3 %d 0 R >> /XObject << /Im1 %d 0 R >> >>" % (
            f1, f2, f3, holder["id"])

    def text(x, y, s, size=11, font="F1"):
        return "BT /%s %g Tf %g %g Td (%s) Tj ET\n" % (font, size, x, y, esc(s))

    def right(x, y, s, size=11, font="F1"):
        from reportlab.pdfbase.pdfmetrics import stringWidth
        name = {"F1": "Helvetica", "F2": "Helvetica-Bold"}[font]
        return text(x - stringWidth(s, name, size), y, s, size, font)

    # ---- page 1: invoice ----
    c = []
    c.append(text(72, 770, "Invoice 2026-0042", 16, "F2"))
    c.append(right(523, 770, "9 December 2026"))
    c.append(para_stream(["Legacy Trading (Pty) Ltd", "14 Harbour Road", "Bloemfontein 9301"], 72, 740, 11, 14))
    # the table: a tinted head, five rows, a line under each, lines down its whole height
    top = 690
    c.append("0.88 g 72 %d 451 20 re f 0 g\n" % (top - 20))
    c.append(text(78, top - 14, "Description", 11, "F2") + text(336, top - 14, "Qty", 11, "F2")
             + text(406, top - 14, "Unit price", 11, "F2") + text(476, top - 14, "Amount", 11, "F2"))
    rows = [
        (["Oars, carbon, pair"], "6", "1 450.00", "8 700.00"),
        (["Varnish for the wooden boats,", "two coats each"], "12", "185.00", "2 220.00"),
        (["Life jackets, adult"], "10", "640.00", "6 400.00"),
        (["Launch fuel"], "1", "2 310.50", "2 310.50"),
        (["Repairs to the slipway winch"], "1", "4 875.00", "4 875.00"),
    ]
    y = top - 20
    lines = []
    for desc, qty, unit, amount in rows:
        base = y - 15
        c.append(para_stream(desc, 78, base, 11, 13))
        c.append(text(336, base, qty) + text(406, base, unit) + text(476, base, amount))
        y = base - 13 * (len(desc) - 1) - 7
        lines.append("72 %g m 523 %g l S\n" % (y, y))
    bottom = y
    c.append("0.5 w 0.4 G\n" + "".join(lines))
    for x in (72, 330, 400, 470, 523):
        c.append("%d %g m %d %g l S\n" % (x, top, x, bottom))
    c.append("72 %d m 523 %d l S 0 G\n" % (top, top))
    y = bottom - 20
    for label, value in (("Subtotal", "24 505.50"), ("VAT 15 %", "3 675.83"), ("Total due", "28 181.33")):
        font = "F2" if label.startswith("Total") else "F1"
        c.append(right(460, y, label, 11, font) + right(517, y, value, 11, font))
        y -= 16
    # a tinted panel with a frame, two paragraphs in it
    y -= 14
    panel_top = y + 14
    terms = flow_wrap("Payment terms: please pay within thirty days of the date of this invoice, "
                      "quoting the invoice number.", 427)
    part = para_stream(terms, 84, y, 11, 14)
    y -= 14 * len(terms) + 6
    part += text(84, y, "Bank: First Harbour Bank, account 62 0042 7781")
    panel_bottom = y - 10
    c.append("1 0.97 0.8 rg 0.6 0.5 0.2 RG 0.75 w 72 %g 451 %g re B 0 g 0 G\n" % (panel_bottom, panel_top - panel_bottom))
    c.append(part)
    # a box to tick, and a line to sign on
    y = panel_bottom - 30
    c.append("0.8 w 72 %g 11 11 re S\n" % (y - 1.5))
    c.append(text(90, y, "Paid in full"))
    y -= 50
    c.append("0.5 w 72 %g m 250 %g l S\n" % (y, y))
    c.append(text(72, y - 12, "Signature", 9))
    c.append(text(72, 40, "Thank you for your business.", 8))
    invoice = "".join(c)

    # ---- page 2: two columns ----
    c = [text(72, 770, "Two columns", 16, "F2")]
    col = 213

    def column(x, paragraphs, y):
        parts = []
        for marker, n, start in paragraphs:
            lines_ = flow_wrap(flow_text(marker, n, start), col, size=10)
            parts.append(para_stream(lines_, x, y, 10, 13))
            y -= 13 * len(lines_) + 7
        return "".join(parts), y

    left, left_end = column(72, (("Lima", 3, 0), ("Mike", 4, 3), ("November", 4, 7), ("Oscar", 3, 1)), 740)
    rightc, right_end = column(310, (("Papa", 4, 5), ("Quebec", 2, 9), ("Romeo", 4, 2), ("Sierra", 2, 6)), 740)
    c.append(left + rightc)
    note_y = min(left_end, right_end) - 12
    c.append("0.5 w 72 %g m 523 %g l S\n" % (note_y + 12, note_y + 12))
    c.append(text(72, note_y, "Note: both columns were written for this test and say nothing of importance.", 9))
    columns = "".join(c)

    # ---- page 3: text beside a picture ----
    c = [text(72, 770, "Beside a picture", 16, "F2")]
    c.append("q 160 0 0 180 363 540 cm /Im1 Do Q\n")
    y = 740
    for marker, n, start in (("Tango", 3, 4), ("Uniform", 4, 8), ("Victor", 3, 1)):
        lines_ = flow_wrap(flow_text(marker, n, start), 270)
        c.append(para_stream(lines_, 72, y, 11, 14))
        y -= 14 * len(lines_) + 8
    y = min(y, 520)
    for marker, n, start in (("Whiskey", 4, 3), ("Xray", 3, 6)):
        lines_ = flow_wrap(flow_text(marker, n, start), 451)
        c.append(para_stream(lines_, 72, y, 11, 14))
        y -= 14 * len(lines_) + 8
    beside = "".join(c)

    # ---- page 4: side by side ----
    c = [text(72, 770, "Side by side", 16, "F2")]
    y = 740
    for years, marker, n, start in (("2019 - 2023", "Hazel", 3, 2), ("2015 - 2019", "Ivy", 2, 6),
                                    ("2012 - 2015", "Jasmine", 3, 9)):
        lines_ = flow_wrap(flow_text(marker, n, start), 343)
        c.append(text(72, y, years))
        c.append(para_stream(lines_, 180, y, 11, 14))
        y -= 14 * len(lines_) + 10
    c.append(text(72, y - 6, "Records: kept by the club secretary."))
    side = "".join(c)

    raw_document([
        {"content": invoice, "mediabox": A4, "resources_fn": resources},
        {"content": columns, "mediabox": A4, "resources_fn": resources},
        {"content": beside, "mediabox": A4, "resources_fn": resources},
        {"content": side, "mediabox": A4, "resources_fn": resources},
    ], out("flow_table.pdf"))


def make_flow_odd():
    """
    flow_odd.pdf: content that is written in ways that make moving it harder.

      page 1   the page turns its coordinates upside down at the start and never turns them
               back, leaves a `q` open, and below its first paragraph draws: text inside a
               clipping rectangle, a form that holds text and a line (used twice), a picture
               written into the content itself, a shading, and text that runs up the margin
      page 2   a page displayed turned by 90 degrees, three paragraphs
      page 3   a word that is used as a clipping path (cannot be moved)
    """
    pdf = RawPdf()
    catalog = pdf.reserve()
    pages_id = pdf.reserve()
    f1 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    f2 = pdf.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>")
    form = pdf.stream(
        "0.9 0.95 1 rg 0 0 220 34 re f 0 g\n"
        "BT /F1 10 Tf 6 20 Td (Stamp: checked by the treasurer) Tj 0 -13 Td (and filed under 2026) Tj ET\n"
        "0.5 w 0 0 m 220 0 l S\n",
        extra=" /Type /XObject /Subtype /Form /BBox [0 0 220 34] /Resources << /Font << /F1 %d 0 R >> >>" % f1)
    shading = ("<< /ShadingType 2 /ColorSpace /DeviceRGB /Coords [0 0 120 0] /Extend [true true]"
               " /Function << /FunctionType 2 /Domain [0 1] /C0 [1 0.85 0.5] /C1 [0.5 0.75 1] /N 1 >> >>")
    res = ("<< /Font << /F1 %d 0 R /F2 %d 0 R >> /XObject << /Fm1 %d 0 R >> /Shading << /Sh1 %s >> >>"
           % (f1, f2, form, shading))

    # Everything on page 1 is written with y running down, as Chrome and Skia write it.
    def flipped(lines, x, y, size=11, leading=14, font="F1"):
        parts = ["BT", "/%s %g Tf" % (font, size)]
        for i, line in enumerate(lines):
            parts.append("1 0 0 -1 %g %g Tm (%s) Tj" % (x, y + i * leading, esc(line)))
        parts.append("ET")
        return "\n".join(parts) + "\n"

    c = ["1 0 0 -1 0 842 cm\n"]
    c.append(flipped(["Odd page"], 72, 72, 16, 20, "F2"))
    y = 104
    lines = flow_wrap(flow_text("Yankee", 3, 2), 451)
    c.append(flipped(lines, 72, y))
    y += 14 * len(lines) + 10
    # text inside a clipping rectangle (the way Skia writes every run of text)
    lines = flow_wrap(flow_text("Zulu", 2, 5), 451)
    c.append("q 70 %g 455 %g re W n\n" % (y - 12, 14 * len(lines) + 6) + flipped(lines, 72, y) + "Q\n")
    y += 14 * len(lines) + 14
    # the form, twice, the right way up again
    for x in (72, 303):
        c.append("q 1 0 0 -1 %d %g cm /Fm1 Do Q\n" % (x, y + 34))
    y += 54
    # a picture that is part of the content, and a shading in a clipped strip
    c.append("q 36 0 0 -36 72 %g cm BI /W 2 /H 2 /CS /G /BPC 8 ID \x20\x70\xb0\xf0 EI Q\n" % (y + 36))
    c.append("q 130 %g 120 36 re W n 1 0 0 1 130 0 cm /Sh1 sh Q\n" % y)
    y += 56
    c.append("q\n")  # never closed
    lines = flow_wrap(flow_text("Amber", 3, 0), 451)
    c.append(flipped(lines, 72, y))
    # text that runs up the left margin
    c.append("BT /F1 8 Tf 0 -1 -1 0 40 600 Tm (Printed for the members of the club) Tj ET\n")
    odd = pdf.stream("".join(c))

    # Page 2 is displayed turned by 90 degrees, so what reads upright on the screen is written
    # running up the sheet: a line that is displayed at the height v begins at x = v.
    def upright_when_turned(lines, v, size=11, leading=14):
        parts = ["BT", "/F1 %g Tf" % size]
        for i, line in enumerate(lines):
            parts.append("0 1 -1 0 %g 72 Tm (%s) Tj" % (v + i * leading, esc(line)))
        parts.append("ET")
        return "\n".join(parts) + "\n"

    turned = pdf.stream(
        upright_when_turned(flow_wrap(flow_text("Birch", 3, 1), 620), 90)
        + upright_when_turned(flow_wrap(flow_text("Cedar", 2, 4), 620), 150)
        + "0.5 w 196 72 m 196 692 l S\n"
        + upright_when_turned(flow_wrap(flow_text("Dogwood", 2, 7), 620), 220))

    clip = pdf.stream(
        para_stream(flow_wrap(flow_text("Elder", 2, 3), 451), 72, 770, 11, 14)
        + "q BT /F2 40 Tf 7 Tr 72 660 Td (WINDOW) Tj ET 0.5 0.7 1 rg 60 640 300 60 re f Q\n"
        + para_stream(flow_wrap(flow_text("Fig", 2, 6), 451), 72, 600, 11, 14))

    kids = []
    for content, extra, box in ((odd, "", A4), (turned, "/Rotate 90", "[0 0 595 842]"), (clip, "", A4)):
        kids.append(pdf.add("<< /Type /Page /Parent %d 0 R /MediaBox %s /Resources %s /Contents %d 0 R %s >>" % (
            pages_id, box, res, content, extra)))
    pdf.set(pages_id, "<< /Type /Pages /Count %d /Kids [%s] >>" % (len(kids), " ".join("%d 0 R" % k for k in kids)))
    pdf.set(catalog, "<< /Type /Catalog /Pages %d 0 R >>" % pages_id)
    pdf.write(out("flow_odd.pdf"), catalog)



def main():
    print("Writing fixtures to", OUT)
    # "python3 tools/make_fixtures.py <dir> flow" writes only the fixtures named: the ones of
    # other producers come out a little differently on every machine and need not be rewritten
    only = sys.argv[2:]
    if only:
        for name in only:
            globals()["make_" + name]()
        return
    make_reportlab()
    make_raw()
    make_page_tree()
    make_form_pages()
    make_layers()
    make_extras()
    make_pool()
    make_signed()
    make_boxes()
    make_form_boxes()
    make_form_boxes("form_xfa.pdf", xfa=True)
    make_flow()
    if make_libreoffice():
        make_cairo()
    make_chromium()
    make_fpdf()
    make_matplotlib()
    make_variants()
    for name in sorted(os.listdir(OUT)):
        if name.endswith(".pdf"):
            print("  %-24s %8d bytes" % (name, os.path.getsize(os.path.join(OUT, name))))


if __name__ == "__main__":
    main()

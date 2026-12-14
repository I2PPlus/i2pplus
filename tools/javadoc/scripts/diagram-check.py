#!/usr/bin/env python3
"""Measure the diagrams authored inside package.html files.

A diagram is authored as coordinates, so the two failure modes are invisible
until the page is rendered: an element drawn on top of another one, and a
figure whose scale differs from its neighbours. The second one is the subtle
failure - the figure is laid out at the page's content width, so a 660-unit
viewBox is scaled up by half again and every label in it lands on top of the
arrowhead it was meant to sit between, while the same 10px label in a 940-unit
figure stays in its gap.

This measures both without a browser, plus a third failure mode that is a frame
problem rather than a content problem: a figure whose ink sits 24 units from the
left edge and 76 from the right was drawn against one side, and the reader sees
the gap. Text width is estimated from the CSS metrics (mono 10px is 6.0 px per
character, plus 0.4 px of letter-spacing for a label; body 13px semibold is 7.5;
body 11px semibold with 0.08em spacing is 7.3), which is accurate enough to catch
a collision and not accurate enough to certify a fit - a clean report is not a
review, and diagram-render.py is still what shows the figure.

Usage:
  tools/javadoc/scripts/diagram-check.py FILE...
  tools/javadoc/scripts/diagram-check.py --all          # every package.html
  tools/javadoc/scripts/diagram-check.py --width 940    # house viewBox width
"""

import argparse
import os
import re
import sys
import xml.etree.ElementTree as ET

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))

_FIGURE = re.compile(r"<svg\b[^>]*>.*?</svg>", re.DOTALL)
_VIEWBOX = re.compile(r'viewBox="0 0 (\d+) (\d+)"')
_MINWIDTH = re.compile(r"min-width:\s*(\d+)px")

# Estimated advance per character, in user units, per role class.
_ADVANCE = {"dgm-label": 6.4, "dgm-sub": 6.0, "dgm-name": 7.5, "dgm-heading": 7.3}
# Glyph box above and below the baseline. A connector label is always set in
# caps, so it has no descent below the baseline - measuring one invents 2 units
# of ink that no reader ever sees, and a head 3 units below the baseline then
# reads as a collision.
_ASCENT = {"dgm-label": 7.5, "dgm-sub": 7.5, "dgm-name": 9.5, "dgm-heading": 8.0}
_DESCENT = {"dgm-label": 0.0, "dgm-sub": 2.0, "dgm-name": 3.5, "dgm-heading": 2.5}

# An arrow head, as the stylesheet draws it: markerWidth 6 on a 1.5 stroke with
# markerUnits=strokeWidth scales to 9 user units long, refX 8 of 10 puts the tip
# 1.8 past the line's end and the base 7.2 before it, and the head is 4.5 wide at
# the base. A label may sit between two heads; it may not run into one.
HEAD_BACK = 7.2
HEAD_FWD = 1.8
HEAD_HALF = 4.5

BOX_CLASSES = ("dgm-node", "dgm-store", "dgm-focal")
TEXT_CLASSES = tuple(_ADVANCE)

# Edge clearance, in user units. The horizontal pair is a centre test: a figure
# whose left margin is 24 and whose right margin is 76 was drawn against the
# left edge and the reader sees the gap on the right, which reads as a mistake
# in the drawing rather than a choice.
_MINMARGIN = 12
_MAXLOPSIDE = 16
_MINTOP = 8
_MINBOTTOM = 8


def _text_box(node):
    """The rectangle a text element occupies, or None when it has no class we know."""
    cls = (node.get("class") or "").split()
    role = next((c for c in cls if c in _ADVANCE), None)
    if role is None:
        return None
    text = "".join(node.itertext())
    if not text.strip():
        return None
    width = len(text) * _ADVANCE[role]
    x = float(node.get("x", "0"))
    y = float(node.get("y", "0"))
    anchor = node.get("text-anchor", "start")
    if anchor == "middle":
        left = x - width / 2.0
    elif anchor == "end":
        left = x - width
    else:
        left = x
    return (role, text, left, y - _ASCENT[role], left + width, y + _DESCENT[role])


def _segments(node):
    """Line segments of one connector, as ((x1, y1), (x2, y2)) pairs."""
    tag = node.tag.split("}")[-1]
    if tag == "line":
        return [((float(node.get("x1")), float(node.get("y1"))),
                 (float(node.get("x2")), float(node.get("y2"))))]
    if tag == "path":
        nums = [float(n) for n in re.findall(r"-?\d*\.?\d+", node.get("d", ""))]
        segs = []
        for i in range(2, len(nums) - 1, 2):
            segs.append(((nums[i - 2], nums[i - 1]), (nums[i], nums[i + 1])))
        return segs
    return []


def _unit(delta):
    """Sign of a coordinate step - every connector here is orthogonal."""
    return 1 if delta > 0 else (-1 if delta < 0 else 0)


def _midpoint(segs):
    """The point at half the total length of a polyline."""
    lengths = [abs(b[0] - a[0]) + abs(b[1] - a[1]) for a, b in segs]
    total = sum(lengths)
    if not total:
        return None
    want = total / 2.0
    for (a, b), length in zip(segs, lengths):
        if want <= length:
            frac = want / length if length else 0
            return (a[0] + (b[0] - a[0]) * frac, a[1] + (b[1] - a[1]) * frac)
        want -= length
    return None


def _hits_head(box, head):
    """True when a text box runs into the triangle of one arrow head.

    The head is a triangle, not a square, so the test is done in the head's own
    frame: `a` along the direction it points, `c` across it, with the direction
    folded into the sign so the head always points towards +a. The triangle is
    widest at its base and narrows to the tip, so the widest point of the text
    box it can reach is the box edge nearest the base.
    """
    _, _, x1, y1, x2, y2 = box
    tipx, tipy, dirx, diry = head
    if dirx:                      # horizontal head: along = x, across = y
        a1, a2 = (x1, x2) if dirx > 0 else (-x2, -x1)
        c1, c2 = y1, y2
        tipa = tipx if dirx > 0 else -tipx
        tipc = tipy
    else:                         # vertical head: along = y, across = x
        a1, a2 = (y1, y2) if diry > 0 else (-y2, -y1)
        c1, c2 = x1, x2
        tipa = tipy if diry > 0 else -tipy
        tipc = tipx
    base = tipa - HEAD_BACK
    apex = tipa + HEAD_FWD
    lo = max(min(a1, a2), base)
    hi = min(max(a1, a2), apex)
    if lo > hi:
        return False
    half = HEAD_HALF * (apex - lo) / float(apex - base)
    return c1 < tipc + half and c2 > tipc - half


def check(svg, width=940):
    """Findings for one authored SVG element, as a list of strings."""
    out = []
    vb = _VIEWBOX.search(svg)
    if not vb:
        return ["no viewBox"]
    vb_w, vb_h = int(vb.group(1)), int(vb.group(2))
    if vb_w != width:
        out.append("viewbox-width: %d, house width is %d - the page scales the "
                   "figure to its own width, so every label in it renders at "
                   "%.2fx the size of the others"
                   % (vb_w, width, width / float(vb_w) if vb_w else 0))
    mw = _MINWIDTH.search(svg)
    if not mw or int(mw.group(1)) != vb_w:
        out.append("min-width: %s, must equal the viewBox width %d"
                   % (mw.group(1) if mw else "absent", vb_w))

    try:
        root = ET.fromstring(svg)
    except ET.ParseError as exc:
        return out + ["not well-formed: %s" % exc]

    boxes = []      # (class, x, y, x2, y2)
    texts = []      # (role, text, x1, y1, x2, y2)
    connectors = []
    segments = []   # (x1, y1, x2, y2) of every connector leg
    heads = []      # (tipx, tipy, dirx, diry)
    accent = 0

    def walk(node, in_arrows):
        # ElementTree folds the SVG namespace into the tag name, so compare on
        # the local name - matching on "text" alone matches nothing and every
        # check below reports a vacuous zero.
        tag = node.tag.split("}")[-1]
        cls = (node.get("class") or "").split()
        nonlocal accent
        if tag == "rect" and any(c in BOX_CLASSES for c in cls):
            x, y = float(node.get("x", "0")), float(node.get("y", "0"))
            boxes.append((cls[0], x, y, x + float(node.get("width", "0")),
                          y + float(node.get("height", "0"))))
            if "dgm-focal" in cls:
                accent += 1
        elif tag in ("line", "path") and (in_arrows or "dgm-arrow" in cls):
            segs = [s for s in _segments(node) if s[0] != s[1]]
            segments.extend((a[0], a[1], b[0], b[1]) for a, b in segs)
            mid = _midpoint(segs)
            if mid:
                connectors.append(mid)
            if segs and node.get("marker-end"):
                (ax, ay), (bx, by) = segs[-1]
                heads.append((bx, by, _unit(bx - ax), _unit(by - ay)))
            if segs and node.get("marker-start"):
                (ax, ay), (bx, by) = segs[0]
                heads.append((ax, ay, _unit(ax - bx), _unit(ay - by)))
        elif tag == "text":
            box = _text_box(node)
            if box:
                texts.append(box)
        for child in node:
            walk(child, in_arrows or "dgm-arrow" in cls)

    walk(root, False)
    if accent > 2:
        out.append("accent-count: %d shaded boxes, at most 2 carry meaning" % accent)

    # Everything the reader sees, as one rectangle: boxes, text ink, connector
    # legs, and the arrow heads that reach past a line's end. <defs> and marker
    # geometry are excluded by walk(), which only follows connectors.
    ink = [(b[1], b[2], b[3], b[4]) for b in boxes]
    ink += [(t[2], t[3], t[4], t[5]) for t in texts]
    ink += [(min(ax, bx), min(ay, by), max(ax, bx), max(ay, by)) for ax, ay, bx, by in segments]
    ink += [(tipx - HEAD_FWD, tipy - HEAD_HALF, tipx + HEAD_FWD, tipy + HEAD_HALF)
            if dirx else
            (tipx - HEAD_HALF, tipy - HEAD_FWD, tipx + HEAD_HALF, tipy + HEAD_FWD)
            for tipx, tipy, dirx, diry in heads]
    if ink:
        left = min(i[0] for i in ink)
        top = min(i[1] for i in ink)
        right = max(i[2] for i in ink)
        bottom = max(i[3] for i in ink)
        # A figure is centred by eye, not measured against a template, so the
        # rule is only that the drawing is not pushed to one side: both edges
        # keep some clearance, and the two horizontal margins stay near equal.
        if left < _MINMARGIN or right > vb_w - _MINMARGIN:
            out.append("edge-margin: ink runs to x=%d..%d in a %d-wide drawing - "
                       "each side needs %d units of clearance"
                       % (left, right, vb_w, _MINMARGIN))
        if abs((vb_w - right) - left) > _MAXLOPSIDE:
            out.append("lopsided: left margin %d, right margin %d - the figure is "
                       "drawn off to one side, off by %d units"
                       % (left, vb_w - right, abs((vb_w - right) - left)))
        if top < _MINTOP or bottom > vb_h - _MINBOTTOM:
            out.append("edge-margin: ink runs to y=%d..%d in a %d-tall drawing - "
                       "%d above and %d below are needed"
                       % (top, bottom, vb_h, _MINTOP, _MINBOTTOM))

    for role, text, x1, y1, x2, y2 in texts:
        label = "%s %r" % (role, text)
        # 12, not 24: the 24-unit margin is for boxes, and a connector label
        # that sits on a channel in that margin is legitimate. What is not
        # legitimate is ink touching the edge of the drawing.
        if x1 < 12 or x2 > vb_w - 12 or y1 < 8 or y2 > vb_h - 8:
            out.append("text-overflow: %s runs to x=%d..%d y=%d..%d, outside the "
                       "drawing %dx%d with its edge margin" % (label, x1, x2, y1, y2,
                                                               vb_w, vb_h))
        if role == "dgm-label":
            cx, cy = (x1 + x2) / 2.0, (y1 + y2) / 2.0
            near = [c for c in connectors
                    if c and abs(c[0] - cx) <= 8 and abs(c[1] - cy) <= 8]
            if not near:
                out.append("label-off-connector: %s is not at the middle of a "
                           "connector" % label)
            for head in heads:
                if _hits_head((role, text, x1, y1, x2, y2), head):
                    out.append("label-hits-arrowhead: %s runs into the head at "
                               "x=%d y=%d" % (label, head[0], head[1]))
            for bcls, bx1, by1, bx2, by2 in boxes:
                if x1 < bx2 and x2 > bx1 and y1 < by2 and y2 > by1:
                    out.append("label-hits-box: %s overlaps the %s at x=%d..%d "
                               "y=%d..%d" % (label, bcls, bx1, bx2, by1, by2))
        else:
            cx, cy = (x1 + x2) / 2.0, (y1 + y2) / 2.0
            owner = next((b for b in boxes
                          if b[1] <= cx <= b[3] and b[2] <= cy <= b[4]), None)
            if role in ("dgm-name", "dgm-sub"):
                if owner is None:
                    out.append("text-outside-box: %s is not inside any box" % label)
                elif x1 < owner[1] + 6 or x2 > owner[3] - 6:
                    out.append("text-overflows-box: %s runs to x=%d..%d in the %s at "
                               "x=%d..%d" % (label, x1, x2, owner[0], owner[1], owner[3]))
            for bcls, bx1, by1, bx2, by2 in boxes:
                if (owner is not None and bcls == owner[0]
                        and (bx1, by1) == (owner[1], owner[2])):
                    continue
                if (x1 < bx2 and x2 > bx1 and y1 < by2 and y2 > by1):
                    out.append("text-hits-box: %s overlaps the %s at x=%d..%d "
                               "y=%d..%d" % (label, bcls, bx1, bx2, by1, by2))

    for i in range(len(texts)):
        for j in range(i + 1, len(texts)):
            a, b = texts[i], texts[j]
            if a[2] < b[4] and b[2] < a[4] and a[3] < b[5] and b[3] < a[5]:
                out.append("text-hits-text: %r and %r overlap" % (a[1], b[1]))

    for i in range(len(boxes)):
        for j in range(len(boxes)):
            if j <= i:
                continue
            a, b = boxes[i], boxes[j]
            if a[1] < b[3] and b[1] < a[3] and a[2] < b[4] and b[2] < a[4]:
                out.append("box-hits-box: %s at x=%d..%d y=%d..%d overlaps %s at "
                           "x=%d..%d y=%d..%d"
                           % (a[0], a[1], a[3], a[2], a[4],
                              b[0], b[1], b[3], b[2], b[4]))

    # A connector that runs through a box it does not attach to reads as a line
    # drawn across a component. The ends are pulled in first, because a
    # connector always touches the two boxes it joins.
    for ax, ay, bx, by in segments:
        if ax == bx:                    # vertical leg
            lo, hi = min(ay, by) + 3, max(ay, by) - 3
            if lo >= hi:
                continue
            for bcls, x1, y1, x2, y2 in boxes:
                if x1 + 1 < ax < x2 - 1 and y1 + 1 < hi and lo < y2 - 1:
                    out.append("connector-crosses-box: the leg at x=%d from y=%d to "
                               "y=%d crosses the %s at x=%d..%d y=%d..%d"
                               % (ax, min(ay, by), max(ay, by), bcls, x1, x2, y1, y2))
        elif ay == by:                  # horizontal leg
            lo, hi = min(ax, bx) + 3, max(ax, bx) - 3
            if lo >= hi:
                continue
            for bcls, x1, y1, x2, y2 in boxes:
                if y1 + 1 < ay < y2 - 1 and x1 + 1 < hi and lo < x2 - 1:
                    out.append("connector-crosses-box: the leg at y=%d from x=%d to "
                               "x=%d crosses the %s at x=%d..%d y=%d..%d"
                               % (ay, min(ax, bx), max(ax, bx), bcls, x1, x2, y1, y2))
    return out


def check_file(path, width=940):
    """Findings for every diagram in one file. Returns (figures, findings)."""
    with open(path, encoding="utf-8") as handle:
        text = handle.read()
    figures = _FIGURE.findall(text)
    return figures, [(i, f) for i, fig in enumerate(figures) for f in check(fig, width)]


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("paths", nargs="*")
    ap.add_argument("--all", action="store_true",
                    help="every package.html in the tree")
    ap.add_argument("--width", type=int, default=940, help="house viewBox width")
    opts = ap.parse_args(argv)

    paths = opts.paths
    if opts.all:
        paths = []
        for root, _dirs, names in os.walk(REPO):
            if "package.html" in names:
                p = os.path.join(root, "package.html")
                if "/build/" in p or "/dist/" in p or "/bin/" in p:
                    continue
                paths.append(p)
        paths.sort()

    figures = 0
    pages = 0
    total = 0
    for path in paths:
        figs, found = check_file(path, opts.width)
        if not figs:
            continue
        figures += len(figs)
        pages += 1
        for index, finding in found:
            total += 1
            print("%s [%d]: %s" % (os.path.relpath(path, REPO), index, finding))
    print("pages %d * diagrams %d * findings %d" % (pages, figures, total))
    return 1 if total else 0


if __name__ == "__main__":
    sys.exit(main())

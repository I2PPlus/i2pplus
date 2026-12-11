#!/usr/bin/env python3
"""Render the diagrams in a package.html file to PNG, in both javadoc themes.

A diagram is authored blind - coordinates, no preview - so the check is the
render. This pulls every <figure class="diagram"> out of the file it is given,
puts it on a page that loads the generator's real stylesheet, and screenshots
it once with data-theme="light" and once with data-theme="dark", so a colour
that only works in one theme shows up rather than being argued about.

Chromium is required; without it the script says so and exits 0, because a
missing browser is not a defect in the diagram.

Usage:
  tools/javadoc/scripts/diagram-render.py FILE...      # -> /tmp/opencode/diagrams/
  tools/javadoc/scripts/diagram-render.py --out DIR FILE...
"""

import argparse
import os
import re
import shutil
import subprocess
import sys

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
CSS = os.path.join(REPO, "tools", "javadoc", "assets", "css", "javadoc.css")
_FIGURE = re.compile(r'<figure class="diagram">.*?</figure>', re.DOTALL)
_VIEWBOX = re.compile(r'viewBox="0 0 (\d+) (\d+)"')
_PKGSEG = re.compile(r"[a-z][a-z0-9_]*$")


def slug(path):
    """Name the output after the package, not just its last segment.

    `net.i2p.client` and `net.i2p.router.client` both end in `client`, and one
    render silently overwrote the other, so the last two package segments are
    used.
    """
    run = []
    for part in reversed(os.path.dirname(path).split(os.sep)):
        if _PKGSEG.match(part):
            run.append(part)
        else:
            break
    run.reverse()
    return "_".join(run[-2:]) if len(run) >= 2 else (run[-1] if run else "root")


def page(fig, out_html):
    """A page that carries one diagram and the generator's real stylesheet."""
    doc = (
        '<!doctype html><html lang="en" data-theme="{theme}"><head><meta charset="utf-8">'
        '<link rel="stylesheet" href="file://' + CSS + '"></head>'
        '<body style="max-width:1040px;margin:0 auto;padding:24px">' + fig + "</body></html>"
    )
    return doc


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("paths", nargs="+")
    ap.add_argument("--out", default="/tmp/opencode/diagrams")
    opts = ap.parse_args(argv)

    chromium = next((c for c in ("chromium", "chromium-browser", "google-chrome")
                     if shutil.which(c)), None)
    if chromium is None:
        print("no chromium found; diagrams not rendered")
        return 0
    os.makedirs(opts.out, exist_ok=True)
    made = 0
    for path in opts.paths:
        text = open(path, encoding="utf-8").read()
        figures = _FIGURE.findall(text)
        base = slug(path)
        for i, fig in enumerate(figures):
            vb = _VIEWBOX.search(fig)
            w, h = (int(vb.group(1)), int(vb.group(2))) if vb else (960, 480)
            for theme in ("light", "dark"):
                name = "%s-%d-%s" % (base, i, theme)
                html = os.path.join(opts.out, name + ".html")
                with open(html, "w", encoding="utf-8") as handle:
                    handle.write(page(fig, html).replace("{theme}", theme))
                png = os.path.join(opts.out, name + ".png")
                subprocess.run(
                    [chromium, "--headless", "--disable-gpu", "--no-sandbox",
                     "--hide-scrollbars", "--window-size=%d,%d" % (w + 140, h + 120),
                     "--screenshot=" + png, "file://" + html],
                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                made += 1
                print(png)
    if not made:
        print("%s: no <figure class=\"diagram\"> found" % ", ".join(opts.paths))
    return 0


if __name__ == "__main__":
    sys.exit(main())

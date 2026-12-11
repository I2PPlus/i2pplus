#!/usr/bin/env python3
"""The javadoc palette contract: theme blocks set colours, the wiring layer maps them.

A theme block (``:root``, ``:root[data-theme="dark"]``, a console palette) sets only
``--p-*`` primitives. Every other custom property in the stylesheet is defined once, in
the ``:root`` wiring block, as a ``var()`` reference - so adding a theme means writing
one palette block and never touching the wiring again.

``contract`` rewrites the two built-in blocks into that form, allocating a primitive for
each colour the wiring layer used to hold as a literal. It is a pure refactor: the
resolved value of every property is unchanged, which the caller verifies by rendering.
"""

import argparse
import re
import sys

CSS = "tools/javadoc/assets/css/javadoc.css"

# derived property -> primitive that now holds its colour.
# Only entries where a theme block currently carries a literal are listed; the rest of
# the wiring already references a primitive.
PRIMITIVES = {
    "--bg-code": "--p-code",
    "--bg-kbd": "--p-kbd",
    "--ink-kbd": "--p-kbd-ink",
    "--bg-mark": "--p-mark",
    "--bg-pre": "--p-pre",
    "--bg-snippet": "--p-snippet",
    "--bg-search-hover": "--p-search-hover",
    "--bg-sel": "--p-sel",
    "--bg-subnav": "--p-subnav",
    "--bg-toc-hi": "--p-toc-hi",
    "--bg-tag": "--p-tag",
    "--ink-tag": "--p-tag-ink",
    "--border-ctl-hover": "--p-border-hover",
    "--border-kbd": "--p-border-kbd",
    "--border-nav": "--p-border-nav",
    "--frame": "--p-frame",
    "--frame-ink": "--p-frame-ink",
    "--tab-bg": "--p-tab",
    "--tab-ink": "--p-tab-ink",
    "--ink-title": "--p-ink-title",
    "--link-desc": "--p-link-desc",
    "--link-subnav": "--p-link-subnav",
    "--ink-search-ph": "--p-search-ph",
    "--diagram-accent": "--p-diagram-accent",
    "--diagram-accent-fill": "--p-diagram-accent-fill",
    "--diagram-fill": "--p-diagram-fill",
    "--diagram-fill-alt": "--p-diagram-fill-alt",
    "--diagram-ink": "--p-diagram-ink",
    "--diagram-link": "--p-diagram-link",
    "--diagram-muted": "--p-diagram-muted",
    "--diagram-paper": "--p-diagram-paper",
    "--diagram-rule": "--p-diagram-rule",
}

# wiring that references more than one primitive, or keeps a unit, written by hand
WIRING = {
    "--border-thick": "5px solid var(--p-thick)",
    "--bg-member": "var(--p-subnav)",
}

# primitives with no property of their own to convert from
EXTRA = {
    ":root": {"--p-thick": "#aecaff"},
    ':root[data-theme="dark"]': {"--p-thick": "#2b4763"},
}


def blocks(src):
    """(selector, body_start, body_end) for each palette block, in file order.

    The selector may be indented - the no-script palette sits inside a media query.
    """
    out = []
    for m in re.finditer(
            r"^[ \t]*(:root(?::[a-z-]+(?:\([^)]*\))?(?:\[[^\]]*\])?|\[[^\]]*\])*) \{",
            src, re.M):
        i = m.end() - 1
        depth, k = 0, i
        while True:
            if src[k] == "{":
                depth += 1
            elif src[k] == "}":
                depth -= 1
                if depth == 0:
                    break
            k += 1
        out.append((m.group(1), i + 1, k))
    return out


def pairs(text):
    return [(m.group(1), m.group(2).strip())
            for m in re.finditer(r"^\s*(--[A-Za-z0-9-]+):\s*([^;]+);", text, re.M)]


def contract(src):
    """Rewrite the light and dark blocks so colours live in primitives only."""
    bl = blocks(src)
    light = next(b for b in bl if b[0] == ":root" and "color-scheme: light" in src[b[1]:b[2]])
    dark = next(b for b in bl if b[0] == ':root[data-theme="dark"]')

    # the wiring the light block owns; the dark block only repeats what differs
    light_wire = {}
    for prop, val in pairs(src[light[1]:light[2]]):
        if prop in PRIMITIVES:
            light_wire[prop] = "var(%s)" % PRIMITIVES[prop]
        elif prop in WIRING:
            light_wire[prop] = WIRING[prop]
        elif not prop.startswith("--p-") and "var(" in val:
            light_wire[prop] = val

    out = src
    for name, start, end in reversed([light, dark]):
        body = out[start:end]
        # the light block owns the wiring; the dark block only repeats what differs
        dedup = name != ":root"
        prim, wire, keep = [], [], []
        for prop, val in pairs(body):
            if prop in PRIMITIVES:
                prim.append((PRIMITIVES[prop], val))
                ref = "var(%s)" % PRIMITIVES[prop]
                if not dedup or light_wire.get(prop) != ref:
                    wire.append((prop, ref))
            elif prop.startswith("--p-"):
                prim.append((prop, val))
            elif prop in WIRING:
                if not dedup or light_wire.get(prop) != WIRING[prop]:
                    wire.append((prop, WIRING[prop]))
            elif "var(" in val:
                if not dedup or light_wire.get(prop) != val:
                    wire.append((prop, val))
            else:
                keep.append((prop, val))
        if name == ":root":
            # the thick rule colour has no property of its own to convert
            prim.extend(EXTRA[name].items())
        lines = []
        for prop, val in sorted(set(prim)):
            lines.append("  %s: %s;" % (prop, val))
        for prop, val in keep:
            lines.append("  %s: %s;" % (prop, val))
        for prop, val in wire:
            lines.append("  %s: %s;" % (prop, val))
        out = out[:start] + "\n" + "\n".join(lines) + "\n" + out[end:]
    return out


def sync(src):
    """Rewrite the no-script dark block from the dark palette.

    ``@media (prefers-color-scheme: dark) { :root:not([data-theme]) }`` is the palette
    a reader who never touches the toggle gets. Left hand-maintained it drifts into a
    third theme that matches neither, so it is generated from the dark block.
    """
    bl = blocks(src)
    dark = next(b for b in bl if b[0] == ':root[data-theme="dark"]')
    media = next((b for b in bl if ":not([data-theme])" in b[0]), None)
    if media is None:
        return src, 0
    prim = [(p, v) for p, v in pairs(src[dark[1]:dark[2]]) if p.startswith("--p-")]
    keep = [(p, v) for p, v in pairs(src[dark[1]:dark[2]])
            if not p.startswith("--p-") and "var(" not in v]
    lines = ["    color-scheme: dark;"]
    lines += ["    %s: %s;" % (p, v) for p, v in sorted(prim)]
    lines += ["    %s: %s;" % (p, v) for p, v in keep]
    a, b = media[1], media[2]
    body = src[a:b]
    head = body[:body.index("\n") + 1] if "color-scheme" in body else "\n"
    out = src[:a] + "\n" + "\n".join(lines) + "\n  " + src[b:]
    return out, len(prim) + len(keep)


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--css", default=CSS)
    ap.add_argument("--apply", action="store_true")
    ap.add_argument("command", nargs="?", default="contract",
                    choices=("contract", "sync"),
                    help="contract: split colours from wiring; sync: regenerate the "
                         "no-script dark palette from the dark block")
    args = ap.parse_args()
    src = open(args.css, encoding="utf-8").read()
    if args.command == "sync":
        new, n = sync(src)
        print("no-script dark palette regenerated from %d properties" % n)
    else:
        new = contract(src)
        print("lines: %d -> %d" % (src.count("\n"), new.count("\n")))
    if not args.apply:
        print("### dry run, nothing written")
        return 0
    open(args.css, "w", encoding="utf-8").write(new)
    print("### written")
    return 0


if __name__ == "__main__":
    sys.exit(main())

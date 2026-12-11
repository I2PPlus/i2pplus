"""Write the four console javadoc palettes from one table.

Each palette sets exactly the primitives the documentation stylesheet defines - no
layout, no typography - so the docs take the console theme's colours and nothing else.
"""
import os
import re
import sys

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
CSS = os.path.join(REPO, "tools", "javadoc", "assets", "css", "javadoc-console.css")
OUT = os.path.join(REPO, "installer", "resources", "console", "themes", "console")

# taken from each theme's global.css: ink, links, borders, surfaces, accent
THEMES = {
    "dark": dict(
        scheme="dark",
        label="Camo",
        note="the near-black greens of --nav (#002900), --h1 (#020) and --title for "
             "surfaces, --ink #ee9 for text and headings, --a #494 for links, --ink_bright "
             "#aa3 for the sub-nav, and --hover #f60 / --active #f90 as the accent",
        p={
            "--p-art-hue": "none", "--p-accent": "#002900", "--p-accent-active": "#224422", "--p-accent-border": "#224422",
            "--p-accent-active-ink": "#eeee99",
            "--p-bg": "#010401", "--p-bg-alt": "#041004", "--p-border": "#224422",
            "--p-border-hover": "#ff6600", "--p-border-kbd": "#225522", "--p-border-nav": "#000000",
            "--p-box": "#0a1a0a", "--p-code": "#041004", "--p-diagram-accent": "#ff6600",
            "--p-diagram-accent-fill": "#1a1206", "--p-diagram-fill": "#041004",
            "--p-diagram-fill-alt": "#0a1a0a", "--p-diagram-ink": "#eeee99",
            "--p-diagram-link": "#5fae5f", "--p-diagram-muted": "#8a9a7a",
            "--p-diagram-paper": "#010401", "--p-diagram-rule": "#225522",
            "--p-frame": "#123312", "--p-frame-ink": "#eeee99", "--p-frame-link": "#eeee99",
            "--p-gutter": "#0a1a0a", "--p-zebra": "#06120a", "--p-hr": "#224422",
            "--p-ink": "#eeee99", 
            "--p-ink-nav": "#eeee99", "--p-ink-title": "#eeee99", "--p-kbd": "#0a1a0a",
            "--p-kbd-ink": "#eeee99", "--p-link": "#5fae5f", "--p-link-active": "#eeee55", "--p-link-desc": "#5fae5f",
            "--p-link-subnav": "#eeee99", "--p-mark": "#102010", "--p-nav-hover": "#eeee55",
            "--p-nav-item": "#001a00",
            "--p-pre": "#041004", "--p-row-even": "#041004", "--p-row-hover": "#12200f",
            "--p-row-odd": "#010401",
            "--p-scroll": "#224422", "--p-search": "#001400", "--p-search-hover": "#0a2410",
            "--p-search-ph": "#6f8f6f", "--p-sel": "#14301a", "--p-sel-mark": "#00bb00", "--p-sel-ink": "#000000",
            "--p-snippet": "#020a02", "--p-snippet-hi": "#225522", "--p-subnav": "#001800",
            "--p-tab": "#0a140a", "--p-tab-active": "#224422", "--p-tab-active-ink": "#eeee99",
            "--p-tab-ink": "#999955", "--p-tag": "#225522", "--p-tag-ink": "#eeee99",
            "--p-thick": "#225522", "--p-toc": "#000a00", "--p-toc-hi": "#16260f",
            "--p-tok-anno": "#aadd33", "--p-tok-com": "#5f8f5f", "--p-tok-key": "#ff9900",
            "--p-tok-num": "#ff6600", "--p-tok-str": "#88cc88",
            "--p-ring": "#5fae5f55", "--p-watermark": "#9fd09f", "--p-focus": "#ff6600",
            "--p-focus-wash": "#ff660038", "--p-overlay": "#00000073", "--p-bevel": "#ffffff12",
            "--p-shadow-ctl": "#00000040", "--p-shadow-title": "#00000060",
        },
    ),
    "light": dict(
        scheme="light",
        label="Light",
        note="the lavender-whites of --bg2, --bg3 and --bg4 for surfaces, --ink #5b5b71 for "
             "text, --a #4d5f80 for links, and --hover #f60 / --active #f30 as the accent",
        p={
            "--p-art-hue": "none", "--p-accent": "#4d5f80", "--p-accent-active": "#cc2200", "--p-accent-border": "#ff6600",
            "--p-accent-active-ink": "#ffffff",
            "--p-bg": "#fcfcff", "--p-bg-alt": "#f4f4ff", "--p-border": "#b6b6c9",
            "--p-border-hover": "#ff6600", "--p-border-kbd": "#9898b3", "--p-border-nav": "#3a4763",
            "--p-box": "#e8e8ff", "--p-code": "#f0f0ff", "--p-diagram-accent": "#cc5500",
            "--p-diagram-accent-fill": "#ffeede", "--p-diagram-fill": "#f4f4ff",
            "--p-diagram-fill-alt": "#e8e8ff", "--p-diagram-ink": "#393947",
            "--p-diagram-link": "#4d5f80", "--p-diagram-muted": "#71718e",
            "--p-diagram-paper": "#ffffff", "--p-diagram-rule": "#9898b3",
            "--p-frame": "#dfe0f5", "--p-frame-ink": "#393947", "--p-frame-link": "#33476b",
            "--p-gutter": "#e2e4f0", "--p-zebra": "#f4f4ff", "--p-hr": "#c9c9dd",
            "--p-ink": "#4f4f66", 
            "--p-ink-nav": "#ffffff", "--p-ink-title": "#393947", "--p-kbd": "#f0f0ff",
            "--p-kbd-ink": "#393947", "--p-link": "#4d5f80", "--p-link-active": "#cc2200", "--p-link-desc": "#4d5f80",
            "--p-link-subnav": "#33476b", "--p-mark": "#f4f4ff", "--p-nav-hover": "#cc2200",
            "--p-nav-item": "#00000026",
            "--p-pre": "#f4f4ff", "--p-row-even": "#fcfcff", "--p-row-hover": "#ffffdd",
            "--p-row-odd": "#f0f0ff", "--p-search": "#ffffff", "--p-search-hover": "#f0f0ff",
            "--p-search-ph": "#71718e",
            "--p-scroll": "#9898b3", "--p-sel": "#c9d3f0", "--p-sel-mark": "#27377f", "--p-sel-ink": "#ffffff",
            "--p-snippet": "#f6f6ff", "--p-snippet-hi": "#ffeeaa", "--p-subnav": "#e8e8ff",
            "--p-tab": "#f0f0ff", "--p-tab-active": "#cc2200", "--p-tab-active-ink": "#ffffff",
            "--p-tab-ink": "#666a78", "--p-tag": "#ffeeaa", "--p-tag-ink": "#393947",
            "--p-thick": "#9898b3", "--p-toc": "#f0f0ff", "--p-toc-hi": "#dfe0f5",
            "--p-tok-anno": "#1f389c", "--p-tok-com": "#667085", "--p-tok-key": "#a11a6f",
            "--p-tok-num": "#9a4a00", "--p-tok-str": "#1f6b3a",
            "--p-ring": "#00000022", "--p-watermark": "#4d5f80", "--p-focus": "#ff6600",
            "--p-focus-wash": "#ff660033", "--p-overlay": "#99a9b74c", "--p-bevel": "#ffffffe6",
            "--p-shadow-ctl": "#00000024", "--p-shadow-title": "#00000044",
        },
    ),
    "midnight": dict(
        scheme="dark",
        label="Midnight",
        note="the theme's own near-black blues for surfaces (--bodybg #001, --row "
             "#080818 over #010010, --element #112), --ink #c9ceff for text, --a "
             "#7171d1 for links with --a_hover #bf2295 as the hover, --border "
             "#26235c for every rule and for the selected surface, and --active "
             "#fc1c66 kept to the accent roles the theme uses it in",
        p={
            "--p-art-hue": "hue-rotate(205deg) saturate(.75)",
            "--p-accent": "#0a0a22", "--p-accent-active": "#26235c",
            "--p-accent-border": "#26235c", "--p-accent-active-ink": "#e6e9ff",
            "--p-bg": "#000011", "--p-bg-alt": "#080818", "--p-border": "#26235c",
            "--p-border-hover": "#bf2295", "--p-border-kbd": "#2a2760",
            "--p-border-nav": "#000008",
            "--p-box": "#111122", "--p-code": "#080818", "--p-diagram-accent": "#fc1c66",
            "--p-diagram-accent-fill": "#2a1030", "--p-diagram-fill": "#080818",
            "--p-diagram-fill-alt": "#111122", "--p-diagram-ink": "#c9ceff",
            "--p-diagram-link": "#7171d1", "--p-diagram-muted": "#8589ad",
            "--p-diagram-paper": "#000011", "--p-diagram-rule": "#4a4790",
            "--p-frame": "#1e1c4a", "--p-frame-ink": "#dfe2ff", "--p-frame-link": "#99a3ff",
            "--p-gutter": "#0a0a18", "--p-zebra": "#080818", "--p-hr": "#26235c",
            "--p-ink": "#c9ceff", 
            "--p-ink-nav": "#e6e9ff", "--p-ink-title": "#e6e9ff", "--p-kbd": "#111122",
            "--p-kbd-ink": "#c9ceff", "--p-link": "#7171d1", "--p-link-active": "#bf2295",
            "--p-link-desc": "#7171d1", "--p-link-subnav": "#cfd2ff", "--p-mark": "#1a1a30",
            "--p-nav-hover": "#bf2295", "--p-nav-item": "#000010",
            "--p-pre": "#010010", "--p-row-even": "#080818", "--p-row-hover": "#1e1c4a",
            "--p-row-odd": "#010010",
            "--p-scroll": "#222255", "--p-search": "#010010",
            "--p-search-hover": "#1a1a30", "--p-search-ph": "#7d82b8",
            "--p-sel": "#22296f", "--p-sel-mark": "#22296f", "--p-sel-ink": "#ffffff",
            "--p-snippet": "#010010", "--p-snippet-hi": "#6a1698", "--p-subnav": "#080818",
            "--p-tab": "#111122", "--p-tab-active": "#26235c",
            "--p-tab-active-ink": "#e6e9ff", "--p-tab-ink": "#8888aa",
            "--p-tag": "#6a1698", "--p-tag-ink": "#ffe9f4", "--p-thick": "#26235c",
            "--p-toc": "#010010", "--p-toc-hi": "#1e1c4a", 
            "--p-tok-anno": "#8f8fe8", "--p-tok-com": "#7d82b8", "--p-tok-key": "#fc1c66",
            "--p-tok-num": "#bf2295", "--p-tok-str": "#a9a9f5",
            "--p-ring": "#7171d155", "--p-watermark": "#7171d1", "--p-focus": "#bf2295",
            "--p-focus-wash": "#bf229538", "--p-overlay": "#000000a0",
            "--p-bevel": "#ffffff10", "--p-shadow-ctl": "#00000040",
            "--p-shadow-title": "#00000060",
        },
    ),
    "classic": dict(
        scheme="light",
        label="Classic",
        note="--bg, --bg2, --bg3 and --bg4 for surfaces, --ink #525660 for text, --a #5c5c8a "
             "for links, --select #4a90d9 for selection, and --hover #f60 / --active #f30 as "
             "the accent",
        p={
            "--p-art-hue": "none", "--p-accent": "#5c5c8a", "--p-accent-active": "#cc2200", "--p-accent-border": "#ff6600",
            "--p-accent-active-ink": "#ffffff",
            "--p-bg": "#ffffff", "--p-bg-alt": "#f4f4ff", "--p-border": "#bfc3d9",
            "--p-border-hover": "#ff6600", "--p-border-kbd": "#9fa5c6", "--p-border-nav": "#46466e",
            "--p-box": "#e8e8ff", "--p-code": "#f0f0ff", "--p-diagram-accent": "#cc5500",
            "--p-diagram-accent-fill": "#ffeede", "--p-diagram-fill": "#f4f4ff",
            "--p-diagram-fill-alt": "#e8e8ff", "--p-diagram-ink": "#3a3d47",
            "--p-diagram-link": "#5c5c8a", "--p-diagram-muted": "#757a8a",
            "--p-diagram-paper": "#ffffff", "--p-diagram-rule": "#9fa5c6",
            "--p-frame": "#dfe1ec", "--p-frame-ink": "#3a3d47", "--p-frame-link": "#3f3f6b",
            "--p-gutter": "#e4e6f2", "--p-zebra": "#f4f4ff", "--p-hr": "#cfd2e2",
            "--p-ink": "#525660", 
            "--p-ink-nav": "#ffffff", "--p-ink-title": "#6c7293", "--p-kbd": "#f0f0ff",
            "--p-kbd-ink": "#3a3d47", "--p-link": "#5c5c8a", "--p-link-active": "#cc2200", "--p-link-desc": "#5c5c8a",
            "--p-link-subnav": "#3f3f6b", "--p-mark": "#f4f4ff", "--p-nav-hover": "#cc2200",
            "--p-nav-item": "#00000026",
            "--p-pre": "#f4f4ff", "--p-row-even": "#ffffff", "--p-row-hover": "#ffffdd",
            "--p-row-odd": "#f0f0ff", "--p-search": "#ffffff", "--p-search-hover": "#f0f0ff",
            "--p-search-ph": "#757a8a",
            "--p-scroll": "#9fa5c6", "--p-sel": "#bcd8f0", "--p-sel-mark": "#4a90d9", "--p-sel-ink": "#ffffff",
            "--p-snippet": "#f6f6ff", "--p-snippet-hi": "#ffeeaa", "--p-subnav": "#e8e8ff",
            "--p-tab": "#f0f0ff", "--p-tab-active": "#cc2200", "--p-tab-active-ink": "#ffffff",
            "--p-tab-ink": "#666a78", "--p-tag": "#ffeeaa", "--p-tag-ink": "#3a3d47",
            "--p-thick": "#9fa5c6", "--p-toc": "#f0f0ff", "--p-toc-hi": "#dfe1ec",
            "--p-tok-anno": "#1f389c", "--p-tok-com": "#667085", "--p-tok-key": "#a11a6f",
            "--p-tok-num": "#9a4a00", "--p-tok-str": "#1f6b3a",
            "--p-ring": "#00000022", "--p-watermark": "#5c5c8a", "--p-focus": "#ff6600",
            "--p-focus-wash": "#ff660033", "--p-overlay": "#99a9b74c", "--p-bevel": "#ffffffe6",
            "--p-shadow-ctl": "#00000024", "--p-shadow-title": "#00000044",
        },
    ),
}

HEAD = """/* Javadoc palette for the {label} console theme.
 *
 * Colours only - the documentation supplies its own layout and typography, and this
 * file supplies the shades. It is loaded by a documentation page when the console is
 * themed {label}, after the documentation's own stylesheet, so setting the primitives
 * on :root is enough to recolour every surface, rule, tab and glyph.
 *
 * Every value comes from this theme's own palette in global.css: {note}. The
 * gradients, tiles and noise of the console are deliberately left out - the
 * documentation reads better with the same hues held at flat shades.
 *
 * The selector matches the root whether or not the page has picked a scheme of its
 * own, and carries a pseudo-class either way, so it outranks the documentation's
 * :root and :root[data-theme="..."] blocks: loaded last at equal specificity is what
 * makes it win.
 */
:root[data-theme],
:root:not([data-theme]) {{
  color-scheme: {scheme};
  /* The console's own settings page picks the theme, so the documentation's
     theme button would only contradict it. The stylesheet reads this flag. */
  --theme-switch: none;
  --nav-list-margin: 2px;
{body}
}}
"""


def main():
    src = open(CSS, encoding="utf-8").read()
    m = re.search(r'^:root\[data-theme="dark"\] \{', src, re.M)
    i = m.end() - 1
    d, k = 0, i
    while True:
        if src[k] == "{":
            d += 1
        elif src[k] == "}":
            d -= 1
            if d == 0:
                break
        k += 1
    want = [p for p, _ in re.findall(r"^  (--p-[a-z0-9-]+):\s*([^;]+);", src[i + 1:k], re.M)]
    print("primitives in the documentation stylesheet:", len(want))
    for name, th in THEMES.items():
        got = sorted(th["p"])
        if set(got) != set(want):
            sys.exit("%s: missing %s, extra %s" % (name, sorted(set(want) - set(got)),
                                                   sorted(set(got) - set(want))))
        body = "\n".join("  %s: %s;" % (p, th["p"][p]) for p in want)
        path = "%s/%s/javadoc.css" % (OUT, name)
        open(path, "w", encoding="utf-8").write(
            HEAD.format(label=th["label"], scheme=th["scheme"], note=th["note"], body=body))
        print("wrote %s (%d primitives)" % (path, len(want)))


main()

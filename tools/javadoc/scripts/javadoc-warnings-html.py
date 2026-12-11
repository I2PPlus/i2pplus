#!/usr/bin/env python3
"""Render the javadoc warning report as one self-contained HTML page.

Usage:
    javadoc-warnings-html.py ROWS CLEAN_LOG OUTPUT

ROWS is the report the shell script assembles, one record per line:
    section|<text>            header|<left>|<right>
    row|<key>|<value>|STYLE   note|<text>   error|<text>
STYLE is a run of tokens: l/r for alignment and C to render the value as code.

CLEAN_LOG holds one "path:line: message" per warning. It is the page's only
source of per-warning detail, so the report stays readable once the log is gone.

The page groups warnings by subsystem with a badge per subsystem, matching
tools/template/report-all-java.py: a badge click filters to that subsystem and
opens its section, a second click releases the filter. Why in Python rather than
a shell heredoc: the grouping, the navbar and the filter state are all data
transforms, and doing them in Python keeps them out of a string-quoting mine.

Reuses tools/template/common.py when it is present so the page carries the same
favicon, stylesheet and JS as the other analysis reports. Without it the page
still renders, from a small built-in template with the same markup.
"""

import html as htmlmod
import os
import re
import sys
from collections import defaultdict
from datetime import datetime, timezone
from urllib.parse import quote

# --- row grammar -------------------------------------------------------------

def parse_rows(path):
    """Yield (kind, cells, style) records from the assembled report."""
    out = []
    if not path or not os.path.exists(path):
        return out
    for line in open(path, encoding="utf-8", errors="replace"):
        line = line.rstrip("\n")
        if not line:
            continue
        kind, _, rest = line.partition("|")
        if kind == "row":
            a, _, tail = rest.partition("|")
            b, _, spec = tail.partition("|")
            out.append(("row", [a, b], spec[2:]))
        elif kind == "header":
            a, _, b = rest.partition("|")
            out.append(("header", [a.upper(), b.upper()], ""))
        elif kind in ("section", "note", "more", "error", "bullet"):
            out.append((kind, [rest.upper() if kind == "section" else rest], ""))
    return out


def split_timing(entries):
    """Lift the timing line out of the table and return (entries, text).

    The measurement is page furniture, not a finding: it belongs above the
    table, where the other run facts already are, not in a column beside the
    warning counts. The report spells it either way - "row|time taken|0m 09s" or
    "bullet|time taken: 0m 09s" - so both are recognised, and either is dropped
    from the table once it has been lifted.
    """
    text = None
    kept = []
    for kind, cells, style in entries:
        if kind == "row" and cells and cells[0] == "time taken":
            text = (cells[1] if len(cells) > 1 else "").strip() or None
            continue
        if kind == "bullet" and cells and cells[0].startswith("time taken:"):
            text = cells[0][len("time taken:"):].strip() or None
            continue
        kept.append((kind, cells, style))
    # The bare section header would otherwise print with nothing under it.
    return [e for e in kept
            if not (e[0] == "section" and e[1] and e[1][0] == "TIMING")], text


# --- subsystem ---------------------------------------------------------------
# Same derivation report-all-java.py uses, so the two reports bucket a path
# identically. Local rather than imported: this script must render even from a
# checkout with no tools/template.

APP_NAMES = {
    "routerconsole": "Router Console", "i2ptunnel": "I2PTunnel",
    "i2psnark": "I2PSnark", "susidns": "SusiDNS",
    "susimail": "SusiMail", "addressbook": "Addressbook",
    "jetty": "Jetty", "wrapper": "Wrapper",
    "i2pcontrol": "I2PControl", "imagegen": "ImageGen",
    "sam": "SAM", "streaming": "Streaming",
}

PKG_NAMES = {
    "router": "Router", "data": "Data", "streaming": "Streaming",
    "client": "Client", "crypto": "Crypto", "util": "Utilities",
    "transport": "Transport", "tunnel": "Tunnel", "networkdb": "NetworkDB",
    "kademlia": "Kademlia", "peermanager": "Peermanager",
    "message": "Message", "startup": "Startup", "peermanager": "Peermanager",
}


def get_subsystem(path):
    """Derive the subsystem a source file belongs to."""
    if not path:
        return "Other"
    path = path.replace("\\", "/")
    if "apps/" in path:
        app = path.split("apps/")[1].split("/")[0]
        return APP_NAMES.get(app, app.replace("-", " ").title())
    if "/core/" in path:
        return "Core"
    if "/router/" in path:
        return "Router"
    for marker in ("/src/", "/java/src/"):
        idx = path.rfind(marker)
        if idx > 0:
            parts = path[idx + len(marker):].replace("/", ".")
            parts = parts.rsplit(".", 1)[0].split(".")
            if len(parts) >= 3 and parts[0] == "net" and parts[1] == "i2p":
                return PKG_NAMES.get(parts[2], parts[2].capitalize())
    return "Other"


def read_warnings(clean_log):
    """Return [(path, line, message)] parsed from the clean log."""
    out = []
    if not clean_log or not os.path.exists(clean_log):
        return out
    for raw in open(clean_log, encoding="utf-8", errors="replace"):
        raw = raw.rstrip("\n")
        if not raw.strip():
            continue
        m = re.match(r"^(.*?):(\d+):\s*(.*)$", raw)
        if m:
            out.append((m.group(1), m.group(2), m.group(3)))
        else:
            out.append(("", "", raw))
    return out


# --- shared template ---------------------------------------------------------

def load_common():
    """Import tools/template/common.py, or None when it is not available."""
    here = os.path.dirname(os.path.abspath(__file__))
    # This file lives in tools/javadoc/scripts/, so tools/template is two levels
    # up; the first candidate covers running from tools/javadoc/ itself.
    for cand in (os.path.join(here, "..", "template"),
                 os.path.join(here, "..", "..", "template"),
                 os.path.join(here, "..", "..", "..", "tools", "template")):
        tpl = os.path.abspath(cand)
        if not os.path.isdir(tpl):
            continue
        if tpl not in sys.path:
            sys.path.insert(0, tpl)
        try:
            import common  # noqa: F401  (imported for its side effect on sys.path)
            return common
        except Exception:
            continue
    return None


FALLBACK_CSS = """
body { font: 13px/1.5 sans-serif; margin: 25px; background: #101014; color: #ccc; }
.meta { color: #888; font-size: 90%; }
table { border-collapse: collapse; width: 100%; }
th, td { border-top: 1px solid #2a2a30; padding: 3px 8px; text-align: left;
         vertical-align: top; }
code { font-family: ui-monospace, Menlo, Consolas, monospace; color: #c8c8d4; }
.badge { background: #840e0e; color: #fff; border-radius: 3px; padding: 2px 8px; }
.tabletitle { font-weight: 700; margin: 14px 0 4px; }
"""


def fallback_header(title):
    return ('<!DOCTYPE html><html><head><meta charset="utf-8">'
            '<title>%s</title><style>%s</style></head><body>'
            '<h1>%s</h1>' % (htmlmod.escape(title), FALLBACK_CSS,
                             htmlmod.escape(title)))


def fallback_footer():
    return "</body></html>"


# --- page --------------------------------------------------------------------
# Report-specific rules are inlined rather than added to the shared sheet: a rule
# that exists only inside a generated page cannot be reviewed in report.css.

STYLE = """
<style>
#timing { color:#cfcfd8; font-size:90%; margin:0 0 10px; }
#timing b { color:#ddd; font-weight:600; }
#summary { table-layout: fixed; width: 100%; }
#summary col.k { width: 26%; }
#summary col.v { width: 74%; }
#summary th, #summary td { border-top: 1px solid #2a2a30; vertical-align: top; }
#summary tr.sect th { text-align:left; padding-top:14px; color:#ddd;
  border-top:2px solid #3a3a45; }
#summary tr.colhead th { text-align:left; }
#summary tr.note td, #summary tr.more td { color:#9a9aa6; font-weight:400; font-style:italic; }
#summary tr.error td { color:#e06060; font-weight:400; }
#summary td.k { color:#cfcfd8; }
#summary td.ok { color:#6fbf73; } #summary td.warn { color:#d8b365; }
#summary td.bad { color:#e06060; }
ul.bullets { color:#9a9aa6; font-size:90%; margin:6px 0 14px; padding-left:18px; }
ul.bullets li { margin:2px 0; }
ul.bullets code { font-size:1em; }
#summary code, #wtable code, .wsub code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: .85em; color:#c8c8d4; background:#1e1e26;
  padding:1px 5px; border-radius:3px;
}
.wsub table { table-layout:auto; margin-bottom:6px; }
.wsub td { font-size:8.5pt; }
.wsub td.f { width:46%; }
.wsub td.l { width:5%; color:#9a9aa6; text-align:right; }
.wsub td.m { color:#d8d8e0; }
.wsub.is-hidden { display:none !important; }
#wtools { display:flex; gap:8px; align-items:center; margin:.4rem 0 .6rem; }
/* No focus ring on the report's own controls: the badge already shows which
   subsystem is active, and the ring adds a hard blue edge to a dark page. */
input, button { outline: none; }
#wfilter {
  flex:1; padding:4px 8px; background:#131316; color:#ddd;
  border:1px solid #2a2a30; border-radius:3px; font-size:8.5pt;
}
#wtools button {
  padding:4px 10px; background:#1e1e26; color:#ccc; cursor:pointer;
  border:1px solid #2a2a30; border-radius:3px; font-size:8pt;
}
#wtools button:hover { background:#262633; }
#wshown { color:#9a9aa6; font-size:8pt; min-width:9ch; }
</style>"""

SCRIPT = """
<script>
document.addEventListener("DOMContentLoaded", function () {
  var box = document.getElementById("wfilter");
  var shown = document.getElementById("wshown");
  var sections = Array.prototype.slice.call(document.querySelectorAll("details.wsub"));
  var links = Array.prototype.slice.call(document.querySelectorAll("#navbar a[data-sub]"));
  var total = 0;
  sections.forEach(function (s) { total += s.querySelectorAll("tbody tr").length; });
  var active = null;

  function apply() {
    var q = box ? box.value.trim().toLowerCase() : "";
    var n = 0;
    sections.forEach(function (sec) {
      var on = active === null || sec.id === active;
      sec.classList.toggle("is-hidden", !on);
      var rows = sec.querySelectorAll("tbody tr");
      var hits = 0;
      rows.forEach(function (r) {
        var hit = !q || r.textContent.toLowerCase().indexOf(q) !== -1;
        r.hidden = !hit;
        if (hit) { hits++; n++; }
      });
      var badge = sec.querySelector("summary .badge");
      if (badge) {
        badge.textContent = (q || active === sec.id)
          ? hits + " / " + rows.length : String(rows.length);
      }
    });
    if (shown) { shown.textContent = n + " / " + total; }
  }
  if (box) { box.addEventListener("input", apply); }

  // A badge is a filter and a disclosure at once: it leaves only its own
  // subsystem visible and opens that section. Clicking the live badge again
  // releases both, so the page is never one click from a dead end.
  links.forEach(function (a) {
    a.addEventListener("click", function (e) {
      e.preventDefault();
      var sub = a.getAttribute("data-sub");
      active = (sub === active) ? null : sub;
      if (active === "") { active = null; }
      links.forEach(function (l) {
        var lsub = l.getAttribute("data-sub");
        l.classList.toggle("active", active !== null && lsub === active);
      });
      sections.forEach(function (sec) { sec.open = active !== null && sec.id === active; });
      apply();
    });
  });

  var open = document.getElementById("wopen");
  if (open) {
    open.addEventListener("click", function () {
      sections.forEach(function (s) { if (!s.classList.contains("is-hidden")) { s.open = true; } });
    });
  }
  var close = document.getElementById("wclose");
  if (close) {
    close.addEventListener("click", function () {
      sections.forEach(function (s) { s.open = false; });
    });
  }
  apply();
});
</script>"""


def build(common, entries, warnings, timing, tool_info):
    """Return the whole page as a string."""
    esc = common.escape if common else (lambda s: htmlmod.escape(str(s), quote=True))
    head = (common.html_header("Javadoc Warnings", "Javadoc", "javadoc",
                               js_files=["shared.js"])
            if common else fallback_header("Javadoc Warnings"))
    foot = common.html_footer() if common else fallback_footer()

    body = [head, STYLE, SCRIPT]

    now = datetime.now(timezone.utc).strftime("%B %d, %Y, %H:%M UTC")
    files = len({p for p, _l, _m in warnings if p})
    if common:
        # Same meta line the other reports use, so the pages read alike.
        body.append(common.html_meta_line(len(warnings), files, tool_info))
    else:
        meta = " &middot; ".join(x for x in (tool_info, now) if x)
        body.append('<p class="meta">%s</p>' % esc(meta))
    if timing:
        body.append('<p id="timing">TIMING &middot; time taken '
                    '<b>%s</b></p>' % esc(timing))

    body.append('<table id="summary">')
    body.append('<colgroup><col class="k"><col class="v"></colgroup>')
    n = 0
    bullets = []
    for kind, cells, style in entries:
        # Bullets are prose - scope, provenance, follow-up commands. Inside a
        # numeric grid they read as data, and a column wide enough for a command
        # pushes the counts out of view, so they go under the table instead,
        # exactly where the terminal renderer puts them.
        if kind == "bullet":
            bullets.append(cells[0] if cells else "")
        elif kind == "section":
            body.append('<tr class="sect"><th colspan="2">%s</th></tr>'
                        % esc(cells[0]))
        elif kind == "header":
            body.append('<tr class="colhead"><th>%s</th><th>%s</th></tr>'
                        % (esc(cells[0]), esc(cells[1])))
        elif kind in ("note", "more", "error"):
            body.append('<tr class="%s"><td colspan="2">%s</td></tr>'
                        % (kind, esc(cells[0])))
        else:
            n += 1
            tint = " ".join({"G": "ok", "Y": "warn", "R": "bad"}[ch]
                            for ch in style if ch in "GYR")
            cls = ("tablerow%d %s" % (n % 2, tint)).strip()
            a = cells[0] if cells else ""
            b = cells[1] if len(cells) > 1 else ""
            val = ("<code>%s</code>" if "C" in style else "") + esc(b)
            body.append('<tr class="%s"><td class="k">%s</td><td>%s</td></tr>'
                        % (cls, esc(a), val))
    body.append("</table>")

    if bullets:
        body.append('<ul class="bullets">')
        for b in bullets:
            body.append("<li>%s</li>" % esc(b))
        body.append("</ul>")

    if not warnings:
        body.append(foot)
        return "\n".join(body)

    # Group by subsystem, largest first: a reader wants the debt that matters at
    # the top of the navbar, not an alphabetical one.
    groups = defaultdict(list)
    for path, line, msg in warnings:
        try:
            sub = get_subsystem(path)
        except Exception:
            # A path this build cannot scope is not a reason to lose the report.
            # Forks of the repo do not carry every sub-system, and a classfile
            # lookup that comes back empty must degrade, not abort.
            sub = "Other"
        groups[sub].append((path, line, msg))
    order = sorted(groups, key=lambda s: (-len(groups[s]), s))

    body.append('<div id="navbar">')
    body.append('<span><a href="#" data-sub="">All '
                '<span class="badge">%d</span></a></span>' % len(warnings))
    for sub in order:
        body.append('<span><a href="#sub-%s" data-sub="sub-%s">%s '
                    '<span class="badge">%d</span></a></span>'
                    % (quote(sub), quote(sub), esc(sub), len(groups[sub])))
    body.append("</div>")

    body.append('<div id="wtools">'
                '<input id="wfilter" type="search" placeholder="filter by file or message">'
                '<button id="wopen" type="button">expand all</button>'
                '<button id="wclose" type="button">collapse all</button>'
                '<span id="wshown"></span></div>')

    for sub in order:
        slug = quote(sub)
        # Collapsed by default: 28 open sections is a wall of warnings, and the
        # navbar badges already carry the counts. A click on a badge opens the
        # one the reader asked about.
        body.append('<details id="sub-%s" class="wsub">' % slug)
        body.append('<summary><div class="tabletitle"><a name="sub-%s">%s</a>'
                    '&#32;<span class="badge">%d / %d</span></div></summary>'
                    % (slug, esc(sub), len(groups[sub]), len(warnings)))
        body.append('<table><thead><tr><th>file</th><th>line</th>'
                    '<th>warning</th></tr></thead><tbody>')
        for path, line, msg in groups[sub]:
            body.append('<tr><td class="f"><code>%s</code></td>'
                        '<td class="l">%s</td><td class="m">%s</td></tr>'
                        % (esc(path), esc(line), esc(msg)))
        body.append("</tbody></table></details>")

    body.append(foot)
    return "\n".join(body)


def main(argv):
    """argv: ROWS CLEAN_LOG OUTPUT [TOOL_INFO]"""
    if len(argv) < 4:
        sys.stderr.write("usage: javadoc-warnings-html.py ROWS CLEAN_LOG OUTPUT"
                         " [TOOL_INFO]\n")
        return 2
    rows_path, clean_log, out = argv[1], argv[2], argv[3]
    # The command that produced the warnings, quoted verbatim by the caller so
    # the page cannot drift from the invocation the moment a flag changes.
    tool_info = argv[4] if len(argv) > 4 else ""

    entries, timing = split_timing(parse_rows(rows_path))
    warnings = read_warnings(clean_log)

    # The row that names the command run, e.g. "javadoc -Xdoclint:all -package",
    # so the page can state what produced it without re-deriving the flags.
    common = load_common()
    page = build(common, entries, warnings, timing, tool_info)

    os.makedirs(os.path.dirname(os.path.abspath(out)) or ".", exist_ok=True)
    if common:
        # Same writer the other reports use: it minifies on the way out.
        common.write_report(out, page)
    else:
        with open(out, "w", encoding="utf-8") as fh:
            fh.write(page)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

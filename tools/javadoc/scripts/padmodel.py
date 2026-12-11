#!/usr/bin/env python3
"""Asterisk padding model shared by javadoc-pad.py and javadoc-pad-fix.py.

The house rule is ONE space after the body `*` - ` * text`. Deciding what the
pad *is* cannot be done by looking at one line, because the spaces after the
`*` carry two different things: the pad, and content indentation (a nested
`<li>`, a hanging paragraph, a wrapped tag description). This model separates
them by the block, which is the only scope that can:

  * A block's pad is the MINIMUM space run across its non-blank body lines.
  * Minimum 2 or more: the block is two-spaced throughout. Every body line with
    a run of 2+ is a defect, and the fix removes exactly ONE space from each.
    Every line loses the same one space, so every relative column in the block
    survives: nested lists stay nested, hanging paragraphs stay aligned.
    Collapsing the runs to one space instead would flatten the nesting while
    leaving the continuation lines at their old column, which destroys the
    structure - the defect this model exists to prevent.
  * Minimum 1: the block's prose column is 1. A body line at exactly 2 is a
    stray pad - collapse it to 1. Anything deeper is indentation of some kind
    (alignment under an open HTML element, a wrapped tag description, a bullet
    continuation, a deliberately indented paragraph) and is left alone.
  * The interior of a `<pre> ... </pre>` verbatim block is never a defect and
    is never touched.
  * Vendored trees keep their upstream style and are excluded from --all.

Imported by both tools; the agreement between what is flagged and what is
fixed is pinned by test-javadoc-tools.py.
"""
import os
import re

BLOCK = re.compile(r'/\*\*(?!\*)')
BODY = re.compile(r'^(\s*\*)(\s+)(.*)$')             # '*' + the padding run + text
BULLET = re.compile(r'^- ')
TAG = re.compile(r'^</?([a-zA-Z][a-zA-Z0-9]*)\b')
# HTML elements that never take a closing tag, so they never go on the stack
VOID = {'br', 'hr', 'img', 'p', 'li', 'dt', 'dd', 'tr', 'td', 'th', 'meta', 'link'}
PRE_OPEN = re.compile(r'<pre\b')
PRE_CLOSE = re.compile(r'</pre\b')

# Vendored / third-party code keeps its upstream style (see AGENTS.md), so the
# tree-wide sweep leaves it alone. Matched against the path with a separator on
# each side so `apps/jetty` cannot match a house directory named `myjetty`.
VENDORED = re.compile(
    r'(?:^|/)(?:org/(?:bouncycastle|cybergarage|freenetproject|xlattice|jfree|jrob|rrd4j)'
    r'|apps/(?:jrobin|pack200|jetty|routerconsole/java/src/edu)'
    r'|core/java/src/(?:gnu|org/json)'
    r'|apps/addressbook/java/src/net/metanotion'
    r'|com/(?:southernstorm|thetransactioncompany)'
    r'|edu/internet2|com/vuze)/')

SRC_ROOTS = ('core/java/src', 'router/java/src', 'apps', 'installer')


def is_vendored(path):
    """True for third-party code that keeps its upstream comment style."""
    return bool(VENDORED.search(path.replace(os.sep, '/')))


def all_paths(roots=SRC_ROOTS, include_vendored=False):
    """Source files for a tree-wide run; test sources and vendored code excluded."""
    paths = []
    for root in roots:
        if not os.path.isdir(root):
            continue
        for dp, _dn, fn in os.walk(root):
            if '/test' in dp:
                continue
            paths += [os.path.join(dp, f) for f in fn if f.endswith('.java')]
    if include_vendored:
        return paths
    return [p for p in paths if not is_vendored(p)]


def blocks(lines):
    """Yield (start, end) indices of each multi-line `/** ... */` javadoc block."""
    i, n = 0, len(lines)
    while i < n:
        idx = lines[i].find('/**')
        if idx >= 0 and BLOCK.search(lines[i]) and '*/' not in lines[i][idx + 3:]:
            j = i + 1
            while j < n and '*/' not in lines[j]:
                j += 1
            if j < n:
                yield i, j
                i = j
        i += 1


def analyse(lines, lo, hi):
    """Inspect the block `lines[lo:hi + 1]`.

    Returns (defects, uniform). `defects` is a list of (index, pad, kind) for
    the body lines that break the one-space rule, where kind is `block` for a
    line inside a two-spaced-throughout block, and `prose` or `tag` for a
    stray two-space line in a block whose prose column is already one.
    `uniform` is True when the block's minimum run is 2+.
    """
    rows = [(k, BODY.match(lines[k])) for k in range(lo + 1, hi)]
    pads = [len(m.group(2)) for _k, m in rows if m and m.group(3).strip()]
    uniform = bool(pads) and min(pads) >= 2

    defects = []
    in_pre = False
    stack = []          # (tag, pad) of the HTML elements left open, innermost last
    tag_pad = None      # run of the `@tag` line whose description is in force
    bullet_pad = None   # run of the most recent `- ` bullet
    for k, m in rows:
        if not m:
            # a bare `*` separates paragraphs; the tag column and the open
            # element stack survive it, so a hanging paragraph keeps its column
            continue
        pad, text = len(m.group(2)), m.group(3).strip()
        if PRE_OPEN.search(text):
            in_pre = True
        if PRE_CLOSE.search(text):
            in_pre = False
            stack, tag_pad, bullet_pad = [], None, None
            continue
        # a blank body line, and everything inside <pre>, carry no pad
        if in_pre or not text:
            continue
        # Indentation that is alignment rather than pad: deeper than the
        # innermost open HTML element, deeper than the tag whose description
        # this is, or lined up under a `- ` bullet's text.
        open_pad = stack[-1][1] if stack else None
        aligned = ((open_pad is not None and pad > open_pad)
                   or (tag_pad is not None and pad > tag_pad)
                   or (bullet_pad is not None and pad == bullet_pad + 2))
        if BULLET.match(text):
            bullet_pad = pad
        tm = TAG.match(text)
        if tm:
            name = tm.group(1).lower()
            if text.startswith('</'):
                for idx in range(len(stack) - 1, -1, -1):
                    if stack[idx][0] == name:
                        del stack[idx:]
                        break
            elif name not in VOID:
                stack.append((name, pad))
        if text.startswith('@'):
            tag_pad, bullet_pad = pad, None
        # A two-spaced-throughout block is fixed by shifting every body line
        # down one space, so every line at 2+ is a defect, aligned or not -
        # the shift keeps the alignment. In a block whose prose column is
        # already one, only a stray two-space line is a defect.
        if uniform:
            if pad >= 2:
                defects.append((k, pad, 'block'))
        elif pad == 2 and not aligned:
            defects.append((k, pad, 'tag' if text.startswith('@') else 'prose'))
    return defects, uniform


def fix_lines(lines):
    """Apply the model to a whole file. Returns (new_lines, changed_count)."""
    out = list(lines)
    changed = 0
    for lo, hi in blocks(out):
        defects, uniform = analyse(out, lo, hi)
        for k, pad, _kind in defects:
            m = BODY.match(out[k])
            if uniform:
                # remove exactly one space, preserving the relative column
                out[k] = m.group(1) + ' ' * (pad - 1) + m.group(3)
            else:
                out[k] = m.group(1) + ' ' + m.group(3)
            changed += 1
    return out, changed


def scan(path):
    """Return (line, kind, text) for each padding defect in one file."""
    try:
        lines = open(path, encoding='utf-8', errors='replace').read().split('\n')
    except Exception:
        return []
    out = []
    for lo, hi in blocks(lines):
        defects, _uniform = analyse(lines, lo, hi)
        for k, _pad, kind in defects:
            out.append((k + 1, kind, lines[k].strip()[1:51].strip()))
    return out

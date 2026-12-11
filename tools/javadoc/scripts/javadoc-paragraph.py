#!/usr/bin/env python3
"""Paragraph-tag management for javadoc blocks.

Five independent modes, each verify-only by default:

  check    Report every defect below, exit 1 if any.
  tag      Rewrite a bare ' *' body separator into ' * <p>' so each paragraph
           break is explicit rather than implied by a blank line.
  empty    Remove the paragraphs doclint reports as
           'warning: empty <p> tag'.
  unpre    Restore a blank separator where tag put a <p> inside a <pre> fence,
           which doclint reports as 'error: tag not allowed here: <p>'.
  firstp   Open every main description with <p>, so the first paragraph is a
           <p> element like every later one. Without it the description's
           first paragraph is a bare text run in the generated <div class=block>
           and misses the 'section[class$="-description"] .block p' rule in
           tools/javadoc/assets/css/javadoc.css, so it renders with no top and
           bottom margin while every paragraph after it has both.

A description whose first line is already a block element (<pre>, <h*>, <ul>,
<ol>, <dl>, <table>, <blockquote>, <hr>) or a tag gets no <p>: a paragraph tag
in front of those is the empty-<p> defect this tool reports elsewhere.

Pass --all to include the vendored trees this tool otherwise skips.

The <p> goes inline before the first word. Where that would push a body line
past 100 columns, it goes on its own ' * <p>' line instead - the same form tag
writes, and it renders identically.

Each shape below was reproduced against javadoc -Xdoclint:all,-missing before
being accepted as a rule, and the negatives are pinned too:

  empty <p> tag:
    a. a bare ' * <p>' whose next meaningful line - skipping blank ' *'
       separators and other bare <p> runs - is a tag (@param/@return/...),
       the block closer '*/', or a block-level element (<h2>, <ul>, <li>,
       <pre>). None of those need a paragraph break, so the <p> stands alone.
    b. a run of two or more bare <p> lines: only the one nearest the prose
       is wanted.
    c. a prose line ending in an inline <p> immediately followed by a bare
       ' * <p>' line. The prose line's own tag already opened the paragraph,
       so the second opens an empty one inside it.

  tag not allowed here: <p>:
    d. a <p> between the <pre> and </pre> fences. Markup is illegal inside
       preformatted text, and the blank separator it replaced was part of the
       diagram's layout.

Not defects, verified clean and deliberately left alone: a bare ' * <p>'
followed by prose, and a <p> after a </ul>.

Comment text only: every rewrite is verified against javadoc-codestrip.py,
so a file whose code changes is rejected rather than written.

Usage:
  javadoc-paragraph.py check  <files...>
  javadoc-paragraph.py tag    <files...>
  javadoc-paragraph.py empty  <files...>
  javadoc-paragraph.py unpre  <files...>
  javadoc-paragraph.py firstp <files...>

  --all is accepted with any mode and includes the vendored trees.
"""
import re
import sys

VENDORED = ('/com/', '/edu/', '/freenet/', '/gnu/', '/io/', '/net/metanotion',
            '/ndt/', '/org/', 'net/i2p/apps/systray')

BARE_P = re.compile(r'^\s*\*\s*<p>\s*$')
BARE_SEP = re.compile(r'^\s*\*\s*$')
INLINE_P = re.compile(r'<p>\s*$')
BLANK = re.compile(r'^\s*\*\s*$')
TAG = re.compile(r'^\s*\*\s*@\w')
CLOSER = re.compile(r'^\s*\*/\s*$')
BLOCK = re.compile(r'^\s*\*\s*</?(h[1-6]|ul|ol|dl|li|pre|table|thead|tbody'
                   r'|tr|blockquote|hr)[\s>]')
PRE_OPEN = re.compile(r'^\s*\*\s*<pre>\s*$')
PRE_END = re.compile(r'^\s*\*\s*</pre>\s*$')

# A javadoc opener that is not a '/*****' banner comment.
OPENER = re.compile(r'/\*\*(?!\*)')
# The body of a javadoc line: the star and its padding, then the text. The
# padding is all of it, so the <p> lands on the first word and never after a
# space - a two-space block gets ' *  <p>Text', not ' * <p> Text'.
STAR_TEXT = re.compile(r'^(\s*\*\s*)(.*)$')
# Text that opens a block of its own, so a <p> in front of it is empty.
FIRST_BLOCK = re.compile(r'^(</?(?:h[1-6]|ul|ol|dl|li|pre|table|thead|tbody|tr'
                         r'|blockquote|hr)(?=[\s>])|<!--)', re.I)
# A description that already opens a paragraph.
FIRST_P = re.compile(r'^<p(?=[\s/>]|$)', re.I)
# Column past which the inline <p> moves to its own line instead.
LINE_LIMIT = 100


def codestrip(src):
    """Strip comments, leaving only executable code and whitespace.

    A rewrite that alters this output has reached past the comment block and
    is refused.
    """
    stripped = re.sub(r'/\*.*?\*/', '', src, flags=re.S)
    stripped = re.sub(r'//[^\n]*', '', stripped)
    return '\n'.join(x for x in stripped.split('\n') if x.strip())


def empty_sites(lines):
    """Return the set of body indices holding an empty <p>."""
    drop = set()
    for i, line in enumerate(lines):
        if not BARE_P.match(line):
            continue
        # (a) skip blanks and other bare <p> lines to find the next real line
        j = i + 1
        while j < len(lines) and (BLANK.match(lines[j]) or BARE_P.match(lines[j])):
            j += 1
        nxt = lines[j] if j < len(lines) else ''
        if TAG.match(nxt) or CLOSER.match(nxt) or BLOCK.match(nxt):
            drop.add(i)
            continue
        # (c) the previous line already opened this paragraph inline
        if i > 0 and INLINE_P.search(lines[i - 1]):
            drop.add(i)
    # (b) collapse a run of bare <p> lines to the one nearest the prose
    i = 0
    while i < len(lines):
        if i in drop or not BARE_P.match(lines[i]):
            i += 1
            continue
        j = i
        while j + 1 < len(lines) and BARE_P.match(lines[j + 1]):
            j += 1
        for k in range(i, j):
            drop.add(k)
        i = j + 1
    return drop


def scan_empty(src):
    """1-based line numbers of every empty <p> in src."""
    lines = src.split('\n')
    return [i + 1 for i in sorted(empty_sites(lines))]


def scan_pre(src):
    """1-based line numbers of every <p> sitting inside a <pre> fence."""
    lines = src.split('\n')
    found, inside = [], False
    for i, line in enumerate(lines):
        if PRE_OPEN.match(line):
            inside = True
        elif PRE_END.match(line):
            inside = False
        elif inside and BARE_P.match(line):
            found.append(i + 1)
    return found


def scan_tag(src):
    """1-based line numbers of every paragraph separator still untagged."""
    lines = src.split('\n')
    found = []
    for i, line in enumerate(lines):
        if not BARE_SEP.match(line):
            continue
        # a separator the opener starts is the block's first line, not a gap
        if i and re.search(r'/\*\*(?!\*)', lines[i - 1]):
            continue
        j = i + 1
        while j < len(lines) and (BARE_SEP.match(lines[j]) or BARE_P.match(lines[j])):
            j += 1
        nxt = lines[j] if j < len(lines) else ''
        if nxt and not TAG.match(nxt) and not CLOSER.match(nxt) \
                and not BLOCK.match(nxt) and '*/' not in nxt:
            found.append(i + 1)
    return found


def apply_empty(src):
    lines = src.split('\n')
    drop = empty_sites(lines)
    if not drop:
        return src, 0
    out = [line for i, line in enumerate(lines) if i not in drop]
    return join(src, out), len(drop)


def apply_unpre(src):
    """Restore ' * <p>' inside a <pre> fence to the blank separator it was."""
    lines = src.split('\n')
    out, count, inside = [], 0, False
    for line in lines:
        if PRE_OPEN.match(line):
            inside = True
            out.append(line)
        elif PRE_END.match(line):
            inside = False
            out.append(line)
        elif inside and BARE_P.match(line):
            indent = re.match(r'^(\s*)\*', line).group(1)
            out.append(indent + '*')
            count += 1
        else:
            out.append(line)
    if not count:
        return src, 0
    return join(src, out), count


def apply_tag(src):
    """Turn a bare ' *' separator that precedes prose into ' * <p>'."""
    lines = src.split('\n')
    out, count = [], 0
    for i, line in enumerate(lines):
        if BARE_SEP.match(line):
            indent = re.match(r'^(\s*)\*', line).group(1)
            if i and re.search(r'/\*\*(?!\*)', lines[i - 1]):
                out.append(line)
                continue
            j = i + 1
            while j < len(lines) and (BARE_SEP.match(lines[j]) or BARE_P.match(lines[j])):
                j += 1
            nxt = lines[j] if j < len(lines) else ''
            if nxt and not TAG.match(nxt) and not CLOSER.match(nxt) \
                    and not BLOCK.match(nxt) and '*/' not in nxt:
                out.append(indent + '* <p>')
                count += 1
                continue
        out.append(line)
    if not count:
        return src, 0
    return join(src, out), count


def block_end(lines, i):
    """Index of the line closing the block opened at i (i itself if one-line)."""
    m = OPENER.search(lines[i])
    if '*/' in lines[i][m.end():]:
        return i
    j = i + 1
    while j < len(lines):
        if '*/' in lines[j]:
            return j
        j += 1
    return len(lines) - 1


def bare_first(text):
    """True if text opens a description that needs no <p> added.

    A tag, an existing paragraph tag, or a block element - a <p> in front of a
    <pre> or a list is the empty-<p> defect, not a paragraph opening.
    """
    return (text.startswith('@') or FIRST_P.match(text) is not None
            or FIRST_BLOCK.match(text) is not None)


def line_comment_col(line):
    """Column of the `//` that starts this line's comment, or -1.

    Quotes are tracked so a URL in a string literal is not mistaken for one.
    """
    quote = ''
    i = 0
    while i < len(line):
        c = line[i]
        if quote:
            if c == '\\':
                i += 2
                continue
            if c == quote:
                quote = ''
        elif c in '"\'':
            quote = c
        elif c == '/' and i + 1 < len(line) and line[i + 1] == '/':
            return i
        i += 1
    return -1


def first_sites(lines):
    """(line index, insert column, own-line?) for every bare description.

    The description's first word is the text on the opener line when the opener
    carries any, otherwise the first non-blank body line.
    """
    out = []
    i = 0
    n = len(lines)
    while i < n:
        m = OPENER.search(lines[i])
        if not m:
            i += 1
            continue
        # '/**' inside a string literal, or inside the line's own comment
        # ("doc-files/**/*.html"), is not a javadoc opener.
        before = lines[i][:m.start()]
        if '"' in before or "'" in before:
            i += 1
            continue
        ccol = line_comment_col(lines[i])
        if 0 <= ccol < m.start():
            i += 1
            continue
        end = block_end(lines, i)
        head = lines[i][m.end():]
        stop = head.find('*/')
        text = head[:stop] if stop >= 0 else head
        if text.strip():
            if not bare_first(text.strip()):
                out.append((i, m.end() + len(text) - len(text.lstrip()), False))
            i = end + 1
            continue
        for j in range(i + 1, end + 1):
            if CLOSER.match(lines[j]):
                break
            st = STAR_TEXT.match(lines[j])
            if not st:
                break
            if st.group(2).strip():
                if not bare_first(st.group(2).strip()):
                    # inline costs three columns; past the limit the <p> takes
                    # its own line instead of pushing the text over
                    out.append((j, len(st.group(1)),
                                len(lines[j]) + 3 > LINE_LIMIT))
                break
        i = end + 1
    return out


def scan_firstp(src):
    """1-based line numbers of every description that opens without <p>."""
    return [i + 1 for i, _c, _o in first_sites(src.split('\n'))]


def apply_firstp(src):
    lines = src.split('\n')
    sites = {i: (col, own) for i, col, own in first_sites(lines)}
    if not sites:
        return src, 0
    out = []
    for i, line in enumerate(lines):
        if i in sites:
            col, own = sites[i]
            if own:
                indent = re.match(r'^(\s*)\*', line).group(1)
                out.append(indent + '* <p>')
                out.append(line)
                continue
            out.append(line[:col] + '<p>' + line[col:])
            continue
        out.append(line)
    return join(src, out), len(sites)


def join(src, lines):
    """Reassemble, keeping the file's final-newline state."""
    text = '\n'.join(lines)
    assert codestrip(src) == codestrip(text), 'rewrite changed code'
    if src.endswith('\n') and not text.endswith('\n'):
        text += '\n'
    return text


def read_src(path):
    """Decode a file and report whether it uses CRLF line endings.

    The rewrite works on '\\n' lines, so a CRLF file has to be written back the
    way it came or a comment-only pass turns into a whole-file whitespace edit.
    """
    raw = open(path, 'rb').read()
    crlf = b'\r\n' in raw
    return raw.decode('utf-8', errors='replace').replace('\r\n', '\n'), crlf


def write_src(path, text, crlf):
    if crlf:
        text = text.replace('\n', '\r\n')
    open(path, 'wb').write(text.encode('utf-8'))


def main():
    args = sys.argv[1:]
    include_all = '--all' in args
    args = [a for a in args if a != '--all']
    if len(args) < 2 or args[0] not in ('check', 'tag', 'empty', 'unpre',
                                        'firstp'):
        sys.stderr.write(__doc__)
        return 2
    mode, files = args[0], args[1:]
    findings = 0
    for path in files:
        if '/build/' in path:
            continue
        if not include_all and any(v in '/' + path for v in VENDORED):
            continue
        src, crlf = read_src(path)

        if mode == 'check':
            for ln in scan_empty(src):
                print('%s:%d: empty <p>' % (path, ln))
                findings += 1
            for ln in scan_pre(src):
                print('%s:%d: <p> inside <pre>' % (path, ln))
                findings += 1
            for ln in scan_firstp(src):
                print('%s:%d: description opens without <p>' % (path, ln))
                findings += 1
            continue

        if mode == 'tag':
            new, n = apply_tag(src)
        elif mode == 'unpre':
            new, n = apply_unpre(src)
        elif mode == 'firstp':
            new, n = apply_firstp(src)
        else:
            new, n = apply_empty(src)
        if n:
            write_src(path, new, crlf)
            print('%s: %d' % (path, n))

    if findings:
        print('TOTAL: %d' % findings)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())

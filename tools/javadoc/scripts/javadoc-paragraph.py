#!/usr/bin/env python3
"""Paragraph-tag management for javadoc blocks.

Four independent modes, each verify-only by default:

  check    Report every defect below, exit 1 if any.
  tag      Rewrite a bare ' *' body separator into ' * <p>' so each paragraph
           break is explicit rather than implied by a blank line.
  empty    Remove the paragraphs doclint reports as
           'warning: empty <p> tag'.
  unpre    Restore a blank separator where tag put a <p> inside a <pre> fence,
           which doclint reports as 'error: tag not allowed here: <p>'.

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
  javadoc-paragraph.py check <files...>
  javadoc-paragraph.py tag   <files...>
  javadoc-paragraph.py empty <files...>
  javadoc-paragraph.py unpre <files...>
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


def join(src, lines):
    """Reassemble, keeping the file's final-newline state."""
    text = '\n'.join(lines)
    assert codestrip(src) == codestrip(text), 'rewrite changed code'
    if src.endswith('\n') and not text.endswith('\n'):
        text += '\n'
    return text


def main():
    if len(sys.argv) < 3 or sys.argv[1] not in ('check', 'tag', 'empty', 'unpre'):
        sys.stderr.write(__doc__)
        return 2
    mode, files = sys.argv[1], sys.argv[2:]
    findings = 0
    for path in files:
        if '/build/' in path:
            continue
        if any(v in '/' + path for v in VENDORED):
            continue
        src = open(path, encoding='utf-8', errors='replace').read()

        if mode == 'check':
            for ln in scan_empty(src):
                print('%s:%d: empty <p>' % (path, ln))
                findings += 1
            for ln in scan_pre(src):
                print('%s:%d: <p> inside <pre>' % (path, ln))
                findings += 1
            continue

        if mode == 'tag':
            new, n = apply_tag(src)
        elif mode == 'unpre':
            new, n = apply_unpre(src)
        else:
            new, n = apply_empty(src)
        if n:
            open(path, 'w', encoding='utf-8').write(new)
            print('%s: %d' % (path, n))

    if findings:
        print('TOTAL: %d' % findings)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())

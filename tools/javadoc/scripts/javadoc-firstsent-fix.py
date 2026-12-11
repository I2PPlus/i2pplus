#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Add terminal periods and sentence capitalization to javadoc first paragraphs.

Mechanical first-sentence fixes only:
  period   first paragraph not ending in . ! ? or : gets a period appended
           (inserted before a trailing </p> when present)
  cap      first paragraph starting with a bare lowercase English word gets
           it capitalized

Never touches: {@inheritDoc}-only blocks, tag-only blocks, paragraphs
ending in ':' (those are dangling-colon findings, a prose decision),
paragraphs ending in ',' or ';', code-y openers ({@code, {@link, $math$,
<code>, i2p, e.g., single letters), and words not followed by a sentence.

  Usage:
    javadoc-firstsent-fix.py PATH ...        # dry-run preview (DEFAULT)
    javadoc-firstsent-fix.py --apply PATH ...
    javadoc-firstsent-fix.py --all           # whole tree, our code only

Always run verify-comment-only.py and the javadoc-fork gate after --apply.
"""
import os, re, sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
DOC = re.compile(r'/\*\*(.*?)\*/', re.S)
VEND = ('bouncycastle', 'jrobin', 'noise', 'pack200', 'i2pcontrol', 'metanotion',
        'maxmind', 'minidns', 'jbcrypt', 'json/simple', 'gnu/getopt', 'jetty',
        'cybergarage', 'xlattice', 'freenet', 'zxing', 'vuze', 'mindrot',
        'tools/javadoc', 'installer/lib')
def vendored(p):
    return any(v in p for v in VEND)

# first words that stay lowercase on purpose
LOWER_OK = {'i2p', 'e.g', 'i.e', 'id', 'ip', 'dns', 'url', 'uri', 'http',
            'https', 'cpu', 'api', 'ssl', 'tls', 'ssu', 'ntcp', 'sam', 'b32',
            'base32', 'base64'}

def first_para_span(doc):
    """(start, end) char offsets of the first paragraph text, or None.

    start points at the first non-blank char; end points just after the
    last non-blank char of the paragraph (before tags or a blank line).
    """
    pos = 0
    start = None
    last_text = None
    for ln in doc.split('\n'):
        stripped = re.sub(r'^\s*\*\s?', '', ln)
        if re.match(r'\s*@\w', stripped):
            break
        if re.search(r'<\s*(ul|ol|table|dl|blockquote|pre)\b', stripped, re.I):
            break   # paragraph text never spans a structural block
        if stripped.strip():
            if re.fullmatch(r'\s*(<[^>]+>\s*)+', stripped):
                # tag-only line (e.g. a bare <p> separator): not paragraph text
                pos += len(ln) + 1
                continue
            if start is None:
                lead = len(ln) - len(stripped)
                start = pos + lead + (len(stripped) - len(stripped.lstrip()))
            last_text = pos + len(ln.rstrip())
        elif start is not None:
            break
        pos += len(ln) + 1
    if start is None or last_text is None or last_text <= start:
        return None
    return (start, last_text)

def cap_fix(doc, s):
    """Capitalize the first word of the paragraph at s, if it is prose."""
    lead = re.match(r'(?:<p\s*>\s*)*', doc[s:])
    off = s + lead.end()
    m = re.match(r'([a-z][a-zA-Z.]*)\s+\w', doc[off:])
    if not m:
        return doc
    word = m.group(1).rstrip('.')
    if word in LOWER_OK or len(word) <= 1:
        return doc
    return doc[:off] + doc[off].upper() + doc[off + 1:]

def fix_block(doc):
    """Return the new doc, or None for no change."""
    span = first_para_span(doc)
    if not span:
        return None
    s, e = span
    para = doc[s:e]
    if para.strip() == '{@inheritDoc}' or '<pre' in para:
        return None
    text = para.rstrip()
    if text.endswith(':') or text.endswith((',', ';')):
        return None
    if re.search(r'https?://\S+$', text):
        return None
    changed = False
    if not re.search(r'[.!?]$', text):
        # if the paragraph ends with HTML tags, put the period on the text,
        # not after the tags (a '.' after <ul> is text inside the list)
        m = re.search(r'((?:<[^>]+>\s*)+)$', text)
        if m:
            body = text[:m.start()].rstrip()
            if not body or re.search(r'[.!?]$', body) or body.endswith(':'):
                pass
            else:
                doc = doc[:s] + body + '.' + text[m.start():] + doc[e:]
                changed = True
        else:
            doc = doc[:s] + text + '.' + doc[e:]
            changed = True
    capped = cap_fix(doc, s)
    if capped != doc:
        doc = capped
        changed = True
    return doc if changed else None

def split_first(doc):
    """End an over-long first sentence by turning a mid-sentence '; ' into
    '. '. Operates in place, preserving line structure. Returns new doc or
    None if no change."""
    span = first_para_span(doc)
    if not span:
        return None
    s, e = span
    para = doc[s:e]
    # sentence end: '. ' (same line or across a ' * ' continuation) then a
    # capital, tag, or inline tag
    m = re.search(r'[a-z0-9][.!?](?:\s+\*\s+|\s+)(?:[A-Z<{])', para)
    first_end = m.end() if m else len(para)
    if first_end < 250:
        return None
    # split points: prefer '; ', fall back to ' \u2014 ' (em dash) when the
    # clause after it can stand as a sentence
    UNSAFE = ('which', 'who', 'whom', 'whose', 'meaning', 'including',
              'except', 'because', 'since', 'where', 'when', 'while',
              'that', 'as', 'if', 'and', 'or', 'but', 'to', 'being',
              'having', 'given', 'unless', 'after', 'before')

    def bad(pos, dash=False):
        return (pos < 80 or pos > first_end
                or para[:pos].count('{@') > para[:pos].count('}')
                or (not dash and re.search(r'&\w*$', para[:pos])))
    pos = para.find('; ')
    while pos != -1 and bad(pos):
        pos = para.find('; ', pos + 2)
    if pos != -1 and pos <= first_end:
        new = para[:pos] + '.' + para[pos + 1:]
        nxt = pos + 2
    else:
        pos = -1
        seg = ''
        for dm in re.finditer(r'(?<=[^\s*]) \u2014\s*', para):
            tail = dm.end()
            pm = re.match(r'\**\s*', para[tail:])
            w = re.match(r'[A-Za-z]+', para[tail + pm.end():])
            if (not bad(dm.start(), dash=True) and w
                    and (w.group(0).lower() not in UNSAFE
                         and not w.group(0).lower().endswith('ing'))):
                pos = dm.start()
                seg = dm.group(0)
                break
        if pos == -1:
            return None
        if '\n' in seg:
            # dash at line end: keep the line break and the ' * ' prefix
            new = para[:pos] + '.\n' + para[pos + len(seg):]
        else:
            new = para[:pos] + '. ' + para[pos + len(seg):]
        nxt = pos + 2
    gap = re.compile(r'[\s*]*').match(new, nxt)
    i = gap.end()
    if i < len(new) and new[i].islower():
        new = new[:i] + new[i].upper() + new[i + 1:]
    return doc[:s] + new + doc[e:]

def process(path, apply):
    try:
        t = open(path, encoding='utf-8', errors='replace').read()
    except OSError:
        return 0
    if '/**' not in t:
        return 0
    n = 0
    out = []
    last = 0
    for m in DOC.finditer(t):
        # skip inline /** */ comments that share a line with code
        ls = t.rfind('\n', 0, m.start()) + 1
        if t[ls:m.start()].strip():
            continue
        doc0 = m.group(1)
        fixed = fix_block(doc0)
        doc1 = fixed if fixed is not None else doc0
        sp = split_first(doc1)
        final = sp if sp is not None else doc1
        if final != doc0:
            out.append(t[last:m.start(1)])
            out.append(final)
            last = m.end(1)
            n += 1
    if not n:
        return 0
    out.append(t[last:])
    if apply:
        with open(path, 'w', encoding='utf-8') as f:
            f.write(''.join(out))
    else:
        print('%s: %d' % (path, n))
    return n

def walk(prefixes):
    for pre in prefixes:
        if os.path.isfile(pre):
            yield os.path.dirname(pre), [], [os.path.basename(pre)]
            continue
        for root, dirs, fs in os.walk(pre):
            dirs[:] = [d for d in dirs if d not in ('.git', 'wip', 'dist', 'build-i2p')]
            yield root, dirs, fs

def main():
    args = sys.argv[1:]
    apply = '--apply' in args
    args = [a for a in args if not a.startswith('-')]
    prefixes = args or [ROOT]
    total = files = 0
    for root, _d, fs in walk(prefixes):
        for fn in fs:
            if not fn.endswith('.java'):
                continue
            p = os.path.join(root, fn)
            if vendored(p):
                continue
            n = process(p, apply)
            if n:
                total += n
                files += 1
    print('%s: %d block(s) in %d file(s)%s' %
          ('APPLIED' if apply else 'WOULD FIX', total, files,
           '' if apply else ' (dry-run; use --apply)'))

if __name__ == '__main__':
    main()

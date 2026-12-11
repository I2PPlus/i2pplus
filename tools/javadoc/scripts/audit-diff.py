#!/usr/bin/env python3
"""Audit added lines in the working-tree diff for javadoc quality damage.

Checks every line the diff adds inside .java files for:
  star-col0            continuation line starting at column 0 (lost indent)
  star-no-space        "*text" without a space after the star
  star-double-space    "*  text" (padding inconsistent with the block)
  tab                  tab added in a file whose javadoc does not use tabs
  long-line            added line over 118 chars (unless a single atomic tag)
  empty-tag            {@link} / {@code } with no content
  link-lower-target    {@link} target with no capitals (unresolvable)
  nested-tag           {@link} inside {@link}, {@code} inside {@code}
  code-in-code         {@link}/{@code} inside an HTML <code> span
  double-wrap          {@code {@code ...}}
  double-period        ".." that is not an ellipsis or range
  double-comma         ",,"
  space-before-punct   " ," or " ." in prose
  punct-stack          ".," ".;" leftovers from bulk edits
  double-dash          em dash doubled
  period-after-tag     sentence period stranded after <br>
  star-midline         ". * X" artifact of a botched line-end split
  li-punct             punctuation stranded after </li>
  bare-tag             @param/@throws with no description
  repeat-word          duplicated adjacent word (outside link text)
  lower-after-period   sentence starts lowercase (abbrev-aware)
  unbalanced-tag       {@...} not closed inside its doc block
  unbalanced-html      <pre>/<ul>/<ol>/<table> not closed in a doc block

Exit code is always 0; the summary counts are for human and harness review.
"""
import argparse
import collections
import os
import re
import subprocess

REPO = os.path.expanduser('~/i2pplus')
REF = 'HEAD'


def git(*a):
    return subprocess.run(['git', '-C', REPO] + list(a),
                          capture_output=True, text=True)


REPEAT = re.compile(r'\b([A-Za-z]{2,}) \1\b', re.I)
LOWER_AFTER = re.compile(r'[.!?]\s+([a-z])')
ABBREV = re.compile(r'(?:e\.g|i\.e|etc|vs|approx|Fig|fig|Inc|inc|Ltd|Nr|nr|'
                    r'de|des|el|op|cf|Dr|dr|St|st|No|no)\.\s+[a-z]')


def audit():
    issues = collections.defaultdict(list)

    def flag(kind, f, ln, txt):
        issues[kind].append((f, ln, txt.strip()[:110]))

    d = git('diff', '-U3', REF).stdout
    per_file = collections.defaultdict(list)   # file -> [(new_ln, text)]
    f = None
    ln = 0
    for l in d.split('\n'):
        m = re.match(r'^\+\+\+ b/(.*)$', l)
        if m:
            f = m.group(1) if m.group(1).endswith('.java') else None
            continue
        m = re.match(r'^@@ -\d+(?:,\d+)? \+(\d+)', l)
        if m:
            ln = int(m.group(1))
            continue
        if f is None:
            continue
        if l.startswith('+++'):
            continue
        if l.startswith('+'):
            per_file[f].append((ln, l[1:]))
            ln += 1
        elif not l.startswith('-') and not l.startswith('\\'):
            ln += 1

    for f, lines in per_file.items():
        src = open(os.path.join(REPO, f), encoding='utf-8',
                   errors='replace').read()
        head = git('show', '%s:%s' % (REF, f)).stdout
        file_uses_tabs = bool(re.search(r'^\t+ ?\*', head, re.M))
        for ln, t in lines:
            if not t.strip():
                continue
            if '\t' in t and not file_uses_tabs:
                flag('tab', f, ln, t)
            if len(t) > 118 and not re.search(r'<pre|https?://|Usage:', t):
                # a single atomic token (long {@link}, usage line) can't wrap
                toks = re.findall(r'\{\@\w+[^}]*\}|\S+', t)
                if not (len(toks) == 1 or
                        (len(toks) >= 1 and len(toks[0]) > 100)):
                    flag('long-line', f, ln, t)
            if t.startswith('*') and not t.startswith('*/'):
                flag('star-col0', f, ln, t)
            if re.match(r'^\s*\*[^ */]', t):
                flag('star-no-space', f, ln, t)
            if re.match(r'^\s*\*  +\S', t):
                flag('star-double-space', f, ln, t)
            if re.search(r'\{\s*@(link|code|literal|linkplain)\s*\}', t):
                flag('empty-tag', f, ln, t)
            if re.search(r'\{\s*@(link|linkplain)\s+(?:[a-z][A-Za-z0-9]*\.)*'
                         r'[a-z][A-Za-z0-9]*(?:\([^{]*\))?\s*[#}]', t):
                flag('link-lower-target', f, ln, t)
            if re.search(r'\{\@(link|code|literal)[^}]*\{\@', t):
                flag('nested-tag', f, ln, t)
            if re.search(r'<code>[^<]*\{\@(code|link)', t):
                flag('code-in-code', f, ln, t)
            if re.search(r'\{\@(code|link)\s*\{\@', t):
                flag('double-wrap', f, ln, t)
            if re.search(r'(?<!\.)\.\.(?!\.)', t) and not re.search(r'\d\.\.\d|\.\.\s|/|\d\.\.|[a-z]\.\.\w', t):
                flag('double-period', f, ln, t)
            if re.search(r',,|,\s*,', t):
                flag('double-comma', f, ln, t)
            if re.search(r'\s,.|\s,\s*$|\s\.(?=[\s)]|$)', t) and not re.search(r'\{\@|\}', t):
                flag('space-before-punct', f, ln, t)
            if re.search(r'(?<![.\w])[.!?]\s*[,.](?!\.)|(?<=[a-z])[.!?]{2,}(?!\.)', t):
                flag('punct-stack', f, ln, t)
            if re.search(r'\u2014\s*\u2014', t):
                flag('double-dash', f, ln, t)
            if re.search(r'>\s*[.!?]\s*(\*/)?\s*$', t):
                flag('period-after-tag', f, ln, t)
            if re.search(r'\. \* [A-Z]', t):
                flag('star-midline', f, ln, t)
            if re.search(r'</li>\s*[.,]', t):
                flag('li-punct', f, ln, t)
            if re.match(r'^\s*\*\s*@(?:param|throws)\s+\S+\s*$', t):
                flag('bare-tag', f, ln, t)
            if re.match(r'^\s*\*\s*@param\s*$', t):
                flag('bare-tag', f, ln, t)
            t2 = re.sub(r'\{\@(link|linkplain)[^}]*\}', ' L ', t)
            m2 = REPEAT.search(t2)
            if m2 and m2.group(1).lower() not in ('had', 'that'):
                flag('repeat-word', f, ln, t)
            for m3 in LOWER_AFTER.finditer(t):
                ctx = t[max(0, m3.start() - 12):m3.end() + 2]
                if ABBREV.search(ctx):
                    continue
                before = t[:m3.start() + 1]
                if re.search(r'(?:[A-Za-z]\.[a-z]\.|[0-9]\.[0-9])\s*$', before):
                    continue
                if re.search(r'\{\@\w+ [^}]*$', before):
                    continue
                flag('lower-after-period', f, ln, t)
                break

    DOC = re.compile(r'/\*\*(?:.*?)\*/', re.S)
    BLANK = re.compile(r'^\s*\*\s*$')
    for f in per_file:
        added = {ln for ln, _ in per_file[f]}
        src = open(os.path.join(REPO, f), encoding='utf-8',
                   errors='replace').read()
        for m in DOC.finditer(src):
            doc = m.group(0)
            ln = src[:m.start()].count('\n') + 1
            rest = re.sub(r'\{\@\w+[^}]*\}', '', doc)
            if re.search(r'\{@', rest):
                flag('unbalanced-tag', f, ln, doc[:100].replace('\n', ' '))
            for tag in ('pre', 'ul', 'ol', 'table'):
                o = len(re.findall(r'<%s\b' % tag, doc))
                c = len(re.findall(r'</%s>' % tag, doc))
                if o != c:
                    flag('unbalanced-html', f, ln,
                         '%s %d/%d %s' % (tag, o, c,
                                          doc[:70].replace('\n', ' ')))
            # 2+ blank lines inside a block the diff touched: a deleted tag
            # line leaves a stranded blank run even though the blanks are
            # context lines, so test block overlap with the diff, not the
            # blank lines themselves
            if added & set(range(ln, ln + doc.count('\n') + 1)):
                dl = doc.split('\n')
                inpre = [False] * len(dl)
                pre = False
                for i, l in enumerate(dl):
                    inpre[i] = pre
                    if re.search(r'<pre\b', l): pre = True
                    if re.search(r'</pre>', l): pre = False
                run = 0
                for i in range(len(dl) + 1):
                    if i < len(dl) and BLANK.match(dl[i]) and not inpre[i]:
                        run += 1
                    else:
                        if run >= 2:
                            flag('blank-run', f, ln + i - run,
                                 doc[:70].replace('\n', ' '))
                        run = 0
    return issues


def main():
    global REPO, REF
    ap = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    ap.add_argument('--repo', default=REPO, help='repo root')
    ap.add_argument('--ref', default='HEAD', help='ref to diff against')
    ap.add_argument('-v', '--verbose', action='store_true')
    opts = ap.parse_args()
    REPO = os.path.abspath(opts.repo)
    REF = opts.ref
    issues = audit()
    total = 0
    for kind in sorted(issues):
        lst = issues[kind]
        total += len(lst)
        print('== %s: %d' % (kind, len(lst)))
        if opts.verbose:
            for f, ln, t in lst[:12]:
                print('   %s:%d %s' % (f, ln, t))
    print('TOTAL flags:', total)


if __name__ == '__main__':
    main()

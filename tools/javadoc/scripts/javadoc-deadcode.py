#!/usr/bin/env python3
"""Find commented-out CODE in Java sources and classify it as test vs dead code.

Commented-out code is a `//` line or a `/* ... */` block whose body parses as
Java rather than prose. Prose is told apart structurally, not by keyword
spotting: real code has statements ending in `;` or `{`/`}`, assignments,
declarations, calls, or control keywords - and a prose comment almost never
does. Block-comment bodies keep their leading `*` decoration, which is stripped
before classification so `* if (...)` is treated as code, not prose.

Two bug classes this file specifically guards against:
  - decorative comment blocks written as `/***** ... ****/` (every line is
    `* code`), which the old scanner missed entirely;
  - prose that merely contains a keyword (`if`, `test`, `verify`) being scored
    as code, which flooded the old candidate list with false positives.

Every hit is tagged 'test' (disabled test code -> candidate unit test) or
'dead' (ordinary dead code -> purge). The enclosing member is reported so a
reviewer can route test code to a unit test.

    python3 tools/javadoc/scripts/javadoc-deadcode.py --all
    python3 tools/javadoc/scripts/javadoc-deadcode.py --all --csv
    python3 tools/javadoc/scripts/javadoc-deadcode.py <file>...
"""
import re
import os
import sys

# --- statement-ish shapes that distinguish code from prose -------------------
DECL = re.compile(r'^\s*(?:public|protected|private|static|final|abstract|synchronized'
                  r'|native|transient|volatile|strictfp|\s)*[\w<>\[\],.\s?]+'
                  r'\s+\w+\s*(?:=|;|\()')
ASSIGN = re.compile(r'^\s*[\w.\[\]()]+(?:\s*\.\s*\w+)*\s*(?:[+\-*/&|^%]?=|\+\+|--)\s*\S')
CALL = re.compile(r'^\s*[\w.]+\s*\([^;]*\)\s*[;{]?\s*$')
CONTROL = re.compile(r'^\s*(?:if|else|for|while|do|switch|case|default|try|catch|finally'
                     r'|synchronized|assert)\b\s*[\(\{]'
                     r'|^\s*(?:else|do|try)\s*$'
                     r'|^\s*(?:return|throw|break|continue)\b.*;\s*$')
BRACE = re.compile(r'^\s*[{}]\s*$')
METHOD_HDR = re.compile(r'^\s*(?:(?:public|protected|private|static|final|abstract|synchronized'
                        r'|native|default|strictfp)\s+)*[\w<>\[\],.\s?]+\s+\w+\s*'
                        r'\([^;]*\)\s*(?:throws [\w\s,.]+)?\s*[{;]?\s*$')
CLASSISH = re.compile(r'^\s*(?:(?:public|protected|private|static|final|abstract)\s+)*'
                      r'(?:class|interface|enum|record)\s+\w+')
GENERIC = re.compile(r'^\s*(?:List|Map|Set|Collection|Iterator|ArrayList|HashMap|HashSet|'
                     r'byte\[\]|int\[\]|String\[\]|Object)\s*<?[^=]*>\s*\w+\s*=')
NEWOBJ = re.compile(r'^\s*new\s+\w+\s*\(')
# code-ish markers; prose must not be dominated by these
CODE_MARK = re.compile(r'[;{}()]|::|->|\+\+|--|==|!=|<=|>=|\+=|-=|\*=|/=')

# words that mark a block as disabled TEST code (vs generic dead code).
# NOTE: `assert`/`expected`/`actual` must appear as a real assertion CALL, not as
# English prose ("the actual network RTT", "assert this is broken"). Matching the
# bare word was the single biggest source of false positives.
TEST_MARK = re.compile(r'\b(?:test[A-Za-z0-9_]*|junit|@Test|selfTest|setUp|tearDown)\b'
                       r'|\bmain\s*\('
                       r'|\b(?:assert|verify|check)\w*\s*\('
                       r'|\b(?:org\.junit|TestCase|Assert\.)\b'
                       r'|\bPASS\b|\bFAIL\b')
# prose signal: a full sentence (leading cap, trailing period, long) with no code marks
PROSE_SENT = re.compile(r'^[A-Z(].*[.:;!?)]\s*$')


def _body_line(raw):
    """Strip block-comment decoration from a body line."""
    s = raw.strip()
    if s.startswith('/**'):
        s = s[3:].strip()
    elif s.startswith('/*'):
        s = s[2:].strip()
    if s.startswith('*'):
        s = s.lstrip('*').strip()
    return s.rstrip('*/').strip()


def classify(body_lines, strict=False):
    """Return (kind, score) where kind is 'code', 'prose', or 'empty'.

    strict=True is used for `//` runs: a line comment is code only when it
    begins with a real statement shape (control / assign / call / decl / ends
    in ; or a brace). Bare code punctuation such as a stray ';' or '()' inside
    a sentence is NOT enough - that is how prose like
    'leave P200 null; callers report ...' slips through.
    """
    lines = []
    for raw in body_lines:
        s = _body_line(raw)
        if s:
            lines.append(s)
    if not lines:
        return 'empty', 0
    joined = '\n'.join(lines)
    if CLASSISH.match(lines[0]) or METHOD_HDR.match(lines[0]):
        return 'code', 3
    score = 0
    hits = 0
    for s in lines:
        hits += 1
        # strict: a ';' with prose after it means a sentence, not a statement
        if strict and re.match(r'^[^;]*;\s+\S+\s+\S', s):
            words = len(s.split())
            score -= 3 if words > 8 else 2
            continue
        if CONTROL.match(s):
            score += 2
        elif NEWOBJ.match(s):
            score += 3
        elif ASSIGN.match(s) or DECL.match(s) or GENERIC.match(s):
            score += 2
        elif CALL.match(s):
            score += 2
        elif s.endswith(';') or s.endswith('{') or s.endswith('}'):
            score += 2
        elif BRACE.match(s):
            score += 1
        elif strict:
            # no credit for loose code punctuation on line comments
            score -= 1
        elif CODE_MARK.search(s):
            score += 1
        else:
            words = len(s.split())
            if words > 8 or s.endswith(('.', ',', ':')) or PROSE_SENT.match(s):
                score -= 3
            else:
                score -= 1
    if hits == 0:
        return 'empty', 0
    return ('code' if score >= 2 else 'prose'), score


def is_test(text):
    return bool(TEST_MARK.search(text))


def _block_text(body_lines):
    """Joined, decoration-stripped body used for test/dead classification."""
    return ' '.join(_body_line(b) for b in body_lines if _body_line(b))


def enclosing_member(lines, idx):
    """Nearest preceding declaration line above a comment block."""
    for k in range(idx - 1, max(0, idx - 400), -1):
        s = lines[k].strip()
        if not s or s.startswith('*') or s.startswith('//') or s.startswith('/**'):
            continue
        if (METHOD_HDR.match(s) or CLASSISH.match(s)
                or re.match(r'^\s*(?:public|protected|private|static|final)[\w\s<>\[\],.]*[\w>]+\s+\w+\s*[=;]', s)):
            return s[:80]
    return '<unknown>'


def _is_javadoc_open(rest):
    """True for real javadoc (/** ... */), False for decorative /**** blocks.

    Decorative blocks open with '/****' -> rest begins with '***', which must
    NOT be read as javadoc or the scanner skips the block entirely.
    """
    after = rest.lstrip()
    if after.startswith('*/'):
        return False
    if not after.startswith('*'):
        return False
    # '/**' -> rest '* ...'; '/****' -> rest '**** ...'. Count leading stars.
    stars = len(after) - len(after.lstrip('*'))
    # exactly one leading star = javadoc; more = decorative banner block
    return stars == 1


def scan(path):
    src = open(path, encoding='utf-8', errors='replace').read()
    lines = src.split('\n')
    out = []

    # --- multi-line block comments (plain, decorative /****, non-javadoc) ----
    i = 0
    while i < len(lines):
        l = lines[i]
        # A block opener inside a // comment is NOT a block comment: prose such as
        # '// unknown /.ajax/* must NOT be claimed' contains '/*' but opens nothing.
        st = l.lstrip()
        if st.startswith('//'):
            i += 1
            continue
        j = l.find('/*')
        if j < 0 or l[:j].rstrip().endswith('/'):
            i += 1
            continue
        rest = l[j + 2:]
        # Any real javadoc is skipped, whether '/** ... */' closes on this line
        # or many lines later. Only non-javadoc '/* ... */' is dead-code material.
        if _is_javadoc_open(rest):
            # closed on this same line: nothing to skip forward, or the
            # forward scan would swallow the next real comment block
            if '*/' in rest:
                i += 1
                continue
            # multi-line javadoc: skip to its close
            i += 1
            while i < len(lines) and '*/' not in lines[i]:
                i += 1
            i += 1
            continue
        start = i
        body = [rest]
        k = rest.find('*/')
        if k >= 0:
            body[-1] = rest[:k]
            kind, sc = classify(body)
            if kind == 'code':
                out.append((start + 1, 'block', sc, _body_line(body[0])[:60], _block_text(body)))
            i += 1
            continue
        i += 1
        closed = False
        while i < len(lines):
            kk = lines[i].find('*/')
            if kk >= 0:
                body.append(lines[i][:kk])
                closed = True
                break
            body.append(lines[i])
            i += 1
        kind, sc = classify(body)
        if kind == 'code':
            out.append((start + 1, 'block', sc, _body_line(body[0])[:60], _block_text(body)))
        if closed:
            i += 1

    # --- // runs -------------------------------------------------------------
    i = 0
    while i < len(lines):
        s = lines[i].strip()
        if s.startswith('//') and not s.startswith('///'):
            run = []
            j = i
            while j < len(lines) and lines[j].strip().startswith('//'):
                run.append(lines[j].strip()[2:])
                j += 1
            kind, sc = classify(run, strict=True)
            if kind == 'code':
                joined = _block_text(run)
                out.append((i + 1, 'line', sc, joined[:60], joined))
            i = j
        else:
            i += 1

    res = []
    for ln, kind, sc, txt, full in out:
        member = enclosing_member(lines, ln - 1)
        res.append({'line': ln, 'type': kind, 'score': sc, 'text': txt,
                    'member': member,
                    'test': is_test(full + ' ' + member)})
    return res


def _all_paths():
    paths = []
    for r in ('core/java/src', 'router/java/src', 'apps', 'installer'):
        if not os.path.isdir(r):
            continue
        for dp, _dn, fn in os.walk(r):
            paths += [os.path.join(dp, f) for f in fn if f.endswith('.java')]
    return sorted(paths)


def main(argv):
    csv = '--csv' in argv
    if '--all' in argv:
        paths = _all_paths()
    else:
        paths = [a for a in argv if not a.startswith('--')]
    total = 0
    tests = 0
    byfile = {}
    rows = []
    for p in paths:
        if not p.endswith('.java') or not os.path.exists(p):
            continue
        r = scan(p)
        if r:
            byfile[p] = r
            total += len(r)
            for h in r:
                tests += 1 if h['test'] else 0
                rows.append((p, h))
    if csv:
        print('file,line,type,score,kind,member,text')
        for p, h in rows:
            kind = 'test' if h['test'] else 'dead'
            member = h['member'].replace('"', "'")
            text = h['text'].replace('"', "'")
            print('%s,%d,%s,%d,%s,"%s","%s"' % (p, h['line'], h['type'], h['score'], kind, member, text))
        return 0
    print('  commented-out CODE candidates: %d in %d files  (test=%d dead=%d)'
          % (total, len(byfile), tests, total - tests))
    for p, r in sorted(byfile.items(), key=lambda x: -len(x[1]))[:40]:
        nt = sum(1 for h in r if h['test'])
        print('    %-58s %3d  (test=%d)' % (p.split('/')[-1], len(r), nt))
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
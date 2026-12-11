#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""javadoc-gate.py - certify a javadoc pass touched nothing but comments, and left
no formatting debt behind.

This is the orchestrator's gate over a batch of files. The per-file checkers in this
directory each answer one question; running them by hand over 80 files is how a
category gets skipped. One command runs all of them, over the working tree AND over a
HEAD mirror of the same files, and compares them by category:

  * code identity      comment-stripped code must be byte-identical to HEAD
                       (javadoc-codecmp.strip_comments)
  * damage             a `* /` where a `*/` belongs, or a doubled `* *` - absolute,
                       not a regression: corruption is corruption whatever HEAD said
                       (javadoc-scan.DAMAGED_BOUNDARY / DOUBLED_STAR)
  * block format       asterisk-column drift (indentation), continuation-align
                       (a wrapped tag description off its description column),
                       paren-broken (a `(` opened on one line and closed on a later
                       one), opener/closer inline, merged brace, trailing
                       whitespace, missing final newline  (javadoc-fmt.check)
  * asterisk padding   the one-space-after-`*` house rule                (javadoc-pad.scan)
  * description prose  param-echo, return-placeholder, short-tag, vague-*,
                       comment-above-doc                                 (javadoc-boilerplate.scan)

Format, padding and prose are compared PER CATEGORY against HEAD, not in absolute
terms. A file that arrives with three paren-broken findings may leave with three;
leaving with four means the pass created one. Absolute zero is the goal for the tree
and the wrong gate for one pass, because it would fail every file that already had
debt and teach everyone to ignore the gate.

Damage and code identity are absolute: those are the two ways a comment-only pass
silently destroys the tree.

Doclint itself is NOT run here - that is a whole-tree measurement and lives in
tools/javadoc/scripts/javadoc-warnings.sh (pass --tests for the unit-test sources). A
per-file doclint run under-reports, because doclint checks private members' comments
only once the whole tree is parsed.

  usage:
    javadoc-gate.py <file>...
    javadoc-gate.py --changed              # every file with uncommitted changes
    javadoc-gate.py --list FILE            # file list, one path per line
    javadoc-gate.py --all-changed          # alias for --changed
    javadoc-gate.py --ref REF              # baseline ref (default HEAD)

  exit 0 = every file passes; exit 1 = at least one finding, listed per file.
"""
import collections
import importlib.util
import os
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))


def _load(name, filename):
    """Import a sibling script whose name contains dashes."""
    spec = importlib.util.spec_from_file_location(name, os.path.join(HERE, filename))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


fmt = _load('javadoc_fmt', 'javadoc-fmt.py')
pad = _load('javadoc_pad', 'javadoc-pad.py')
boiler = _load('javadoc_boilerplate', 'javadoc-boilerplate.py')
scan = _load('javadoc_scan', 'javadoc-scan.py')
codecmp = _load('javadoc_codecmp', 'javadoc-codecmp.py')

# Categories a pass is allowed to leave behind only if HEAD already had them.
FMT_KINDS = ('asterisk-column', 'continuation-align', 'paren-broken', 'opener-inline',
             'closer-inline', 'merged-brace', 'trailing-ws', 'no-final-newline')


def git_show(ref, path):
    """The file as of ref, or None if it does not exist there."""
    r = subprocess.run(['git', 'show', '%s:%s' % (ref, path)],
                       capture_output=True, text=True)
    return r.stdout if r.returncode == 0 else None


def counts(pairs):
    """(line, kind, text) findings -> Counter of kind, plus the findings by kind."""
    by_kind = collections.defaultdict(list)
    for _ln, kind, text in pairs:
        by_kind[kind].append(text)
    return collections.Counter({k: len(v) for k, v in by_kind.items()}), by_kind


def damage(path):
    """The silent-corruption signatures, read straight from the file on disk."""
    try:
        lines = open(path, encoding='utf-8', errors='replace').read().split('\n')
    except OSError:
        return [('unreadable', path)]
    out = []
    for i, line in enumerate(lines):
        if scan.DAMAGED_BOUNDARY.match(line):
            out.append(('damaged-closer', '%d: %s' % (i + 1, line.strip())))
        elif scan.DOUBLED_STAR.match(line):
            out.append(('doubled-star', '%d: %s' % (i + 1, line.strip())))
    return out


def gate_file(path, ref, mirror_root):
    """Return (ok, [report lines]) for one file."""
    report = []
    ok = True

    head = git_show(ref, path)
    mirror = None
    if head is not None:
        mirror = os.path.join(mirror_root, path)
        os.makedirs(os.path.dirname(mirror), exist_ok=True)
        with open(mirror, 'w', encoding='utf-8') as fh:
            fh.write(head)
    else:
        report.append('    note: not in %s - every finding is new by definition' % ref)

    # --- absolute: code identity and damage ---------------------------------
    try:
        work = open(path, encoding='utf-8', errors='replace').read()
    except OSError as e:
        return False, ['    FAIL unreadable: %s' % e]

    if head is not None:
        a, b = codecmp.code_lines(head), codecmp.code_lines(work)
        if a != b:
            import difflib
            ops = [o for o in difflib.SequenceMatcher(None, a, b, autojunk=False)
                   .get_opcodes() if o[0] != 'equal']
            if ops and all(o[0] in ('insert', 'delete') for o in ops):
                # No code line was altered, but lines appeared or vanished. The
                # house tool (javadoc-codecmp.py) treats this as the sanctioned
                # case - a documented no-arg constructor added to clear `use of
                # default constructor` - and prints the lines for review. Same
                # here: visible, not silent.
                report.append('    note: %d code line(s) added/removed vs %s, none altered:'
                              % (sum(o[4] - o[3] for o in ops if o[0] == 'insert')
                                 or sum(o[2] - o[1] for o in ops if o[0] == 'delete'),
                                 ref))
                for o in ops:
                    for l in b[o[3]:o[4]]:
                        report.append('           + %s' % l.strip()[:90])
            else:
                ok = False
                report.append('    FAIL code identity: a code line differs from %s' % ref)
                for i, (x, y) in enumerate(zip(a, b)):
                    if x != y:
                        report.append('           - %s' % x.strip()[:90])
                        report.append('           + %s' % y.strip()[:90])
                        break
                if len(a) != len(b):
                    report.append('           code line count: %d -> %d' % (len(a), len(b)))

    for kind, detail in damage(path):
        ok = False
        report.append('    FAIL damage: %s: %s' % (kind, detail))

    # --- regression: format, padding, prose ---------------------------------
    for label, fn, kinds in (('format', fmt.check, FMT_KINDS),
                             ('padding', pad.scan, None),
                             ('prose', boiler.scan, None)):
        cur_c, cur_by = counts(fn(path))
        base_c = collections.Counter()
        if mirror is not None:
            base_c, _ = counts(fn(mirror))
        for kind in sorted(set(cur_c) | set(base_c)):
            if kinds and kind not in kinds:
                continue
            if cur_c[kind] > base_c[kind]:
                ok = False
                report.append('    FAIL %s %s: %d now, %d at %s'
                              % (label, kind, cur_c[kind], base_c[kind], ref))
                for t in cur_by[kind][:3]:
                    report.append('           %s' % str(t)[:96])
            elif cur_c[kind] and base_c[kind]:
                report.append('    ok   %s %s: %d (unchanged from %s)'
                              % (label, kind, cur_c[kind], ref))
    return ok, report


def changed_files(ref):
    r = subprocess.run(['git', 'diff', '--name-only', ref, '--', '*.java'],
                       capture_output=True, text=True)
    return [p for p in r.stdout.split('\n') if p.strip()]


def main(argv):
    files, ref = [], 'HEAD'
    i = 0
    while i < len(argv):
        a = argv[i]
        if a in ('--changed', '--all-changed'):
            files += changed_files(ref)
        elif a == '--list':
            i += 1
            files += [ln.strip() for ln in open(argv[i], encoding='utf-8') if ln.strip()]
        elif a == '--ref':
            i += 1
            ref = argv[i]
        elif a in ('-h', '--help'):
            print(__doc__)
            return 0
        else:
            files.append(a)
        i += 1

    files = [f for f in files if f.endswith('.java')]
    if not files:
        print(__doc__)
        return 2

    missing = [f for f in files if not os.path.isfile(f)]
    if missing:
        for f in missing:
            print('  no such file: %s' % f)
        return 2

    fails = 0
    with tempfile.TemporaryDirectory() as mirror_root:
        for f in files:
            ok, report = gate_file(f, ref, mirror_root)
            print('%-4s %s' % ('FAIL' if not ok else 'PASS', f))
            for line in report:
                print(line)
            if not ok:
                fails += 1

    print('\n%d file(s) gated, %d failure(s)' % (len(files), fails))
    return 1 if fails else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))

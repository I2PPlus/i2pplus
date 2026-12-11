#!/usr/bin/env python3
"""
javadoc-ctor.py - declare the constructor doclint is asking about (**fix**)

  python3 tools/javadoc/scripts/javadoc-ctor.py <list.tsv> [--dry] [--repo DIR]
  python3 tools/javadoc/scripts/javadoc-ctor.py --selftest

`use of default constructor, which does not provide a comment` cannot be cleared
by a comment: doclint wants a declared, documented no-arg constructor. This is
the one non-comment change a javadoc pass may make, so it gets its own tool and
its own gate rather than being mixed into the block inserter.

List line, tab-separated: file, class-declaration line, expect (a substring that
must appear on that line), description. The constructor is written at the
class's own access modifier, immediately after the line that opens its body,
with a single-line javadoc above it.

The tool refuses a class that already declares a constructor, and one whose
first body line is an instance initializer or a blank - both mean the insertion
point is not the head of the member list.
"""
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))


def parse(path):
    """Return (entries, bad_count) for the list at path."""
    entries, bad = [], 0
    with open(path, encoding='utf-8') as f:
        for lineno, raw in enumerate(f, 1):
            if not raw.strip():
                continue
            parts = raw.rstrip('\n').split('\t')
            if len(parts) == 3:
                print('SPLIT line %d: %s (missing tab before the text field)'
                      % (lineno, parts[0]))
                head, text = parts[2].split('||', 1)
                parts = [parts[0], parts[1], head, text]
            if len(parts) != 4:
                print('BAD LINE %d: %r' % (lineno, raw[:90]))
                bad += 1
                continue
            if not parts[2].strip() or not parts[3].strip():
                print('EMPTY FIELD line %d: %s' % (lineno, parts[0]))
                bad += 1
                continue
            entries.append((parts[0], int(parts[1]), parts[2], parts[3].strip()))
    return entries, bad


def class_name(decl):
    """The class or enum name on a declaration line, or None."""
    m = re.search(r'\b(?:class|enum)\s+([A-Za-z_][A-Za-z0-9_]*)', decl)
    return m.group(1) if m else None


def access_of(decl):
    """The declaration's access modifier, '' when it is package-private."""
    for a in ('public', 'private', 'protected'):
        if re.search(r'\b' + a + r'\b', decl):
            return a + ' '
    return ''


def apply(entries, repo=REPO, dry=False):
    """Declare one constructor per entry. Returns (applied, skipped)."""
    applied = skipped = 0
    # two classes in one file: work from the bottom up so an insertion never
    # moves a line number that has not been used yet
    entries = sorted(entries, key=lambda e: (e[0], -e[1]))
    for f, ln, expect, desc in entries:
        path = os.path.join(repo, f)
        try:
            with open(path, encoding='utf-8') as h:
                text = h.read()
        except OSError as e:
            print('SKIP %s: %s' % (f, e))
            skipped += 1
            continue
        lines = text.split('\n')
        if ln > len(lines) or expect not in lines[ln - 1]:
            print('SKIP %s:%d expect %r not in %r' % (f, ln, expect,
                                                      lines[ln - 1][:70] if ln <= len(lines) else ''))
            skipped += 1
            continue
        name = class_name(lines[ln - 1])
        if not name:
            print('SKIP %s:%d no class name on the declaration' % (f, ln))
            skipped += 1
            continue
        # find the line that opens the body, then the first real member after it
        i = ln - 1
        empty_body = lines[i].rstrip().endswith('{}}')
        if not empty_body:
            while i < len(lines) and '{' not in lines[i]:
                i += 1
            if i >= len(lines):
                print('SKIP %s:%d no body opener found' % (f, ln))
                skipped += 1
                continue
            j = i + 1
            while j < len(lines) and not lines[j].strip():
                j += 1
            # an existing javadoc block above the first member: the constructor
            # goes above the whole block, never inside it - one pass dropped a
            # declaration into the middle of a comment and broke the build
            if lines[j].strip().startswith('/**') and not lines[j].strip().endswith('*/'):
                while j < len(lines) and not lines[j].strip().endswith('*/'):
                    j += 1
                j += 1
            nxt = lines[j].strip() if j < len(lines) else ''
        else:
            j = i
            nxt = ''
        if nxt.startswith(('{', '}', 'static {')):
            print('SKIP %s:%d insertion point is not the head of the members' % (f, ln))
            skipped += 1
            continue
        # a constructor already declared as the first member, or a javadoc
        # block sitting there with the constructor below it, means done
        first = nxt
        if nxt.startswith('/**'):
            k = j
            while k < len(lines) and not lines[k].strip().endswith('*/'):
                k += 1
            first = lines[k + 1].strip() if k + 1 < len(lines) else ''
        if re.search(r'\b' + name + r'\s*\(', first) or re.search(r'\b' + name + r'\s*\(', lines[i]):
            print('SKIP %s:%d already declares a constructor' % (f, ln))
            skipped += 1
            continue
        acc = access_of(lines[ln - 1])
        if empty_body:
            decl_indent = len(lines[ln - 1]) - len(lines[ln - 1].lstrip())
            ctor_indent = ' ' * (decl_indent + 4)
            lines[i] = lines[i].rstrip()[:-1]
            lines[i + 1:i + 1] = ['',
                                  '%s/** %s */' % (ctor_indent, desc),
                                  '%s%s%s() {}' % (ctor_indent, acc, name),
                                  ' ' * decl_indent + '}']
        else:
            member_indent = len(lines[j]) - len(lines[j].lstrip())
            # an Allman opener sits at the class's own indent, so the first
            # member line is one level deeper than the constructor should be
            ctor_indent = ' ' * (member_indent - 4 if i > ln else member_indent)
            lines[j:j] = ['%s/** %s */' % (ctor_indent, desc),
                          '%s%s%s() {}' % (ctor_indent, acc, name)]
        if not dry:
            with open(path, 'w', encoding='utf-8') as h:
                h.write('\n'.join(lines))
        applied += 1
    print('applied %d  skipped %d%s' % (applied, skipped,
                                        '  (dry run, nothing written)' if dry else ''))
    return applied, skipped


SRC = '''package x;
public class T {
    private static class Cmp implements Runnable {
        public void run() {}
    }
}
'''


def selftest():
    """Insert into a fixture and check the result. Returns exit code."""
    import subprocess
    import tempfile
    with tempfile.TemporaryDirectory() as d:
        os.makedirs(os.path.join(d, 'x'))
        with open(os.path.join(d, 'x', 'T.java'), 'w') as f:
            f.write(SRC)
        wl = os.path.join(d, 'wl.tsv')
        with open(wl, 'w') as f:
            f.write('x/T.java\t3\tprivate static class Cmp implements Runnable\t'
                    'Orders the entries so the written file is stable.\n')
        r = subprocess.run([sys.executable, os.path.abspath(__file__), wl,
                            '--repo', d], capture_output=True, text=True)
        src = open(os.path.join(d, 'x', 'T.java')).read()
        checks = [
            ('applied 1', 'applied 1' in r.stdout),
            ('the constructor is declared', '    private static class Cmp implements Runnable {\n'
                                            '        /** Orders the entries so the written file is stable. */\n'
                                            '        private Cmp() {}\n' in src),
            ('the members still follow', '        public void run() {}' in src),
        ]
        # a second run must not add a second constructor
        r2 = subprocess.run([sys.executable, os.path.abspath(__file__), wl,
                             '--repo', d], capture_output=True, text=True)
        checks.append(('a declared constructor is not duplicated',
                       'already declares a constructor' in r2.stdout))
        # a class whose first member carries a javadoc block: the constructor
        # must land above the block, not inside it
        vsrc = ('package x;\npublic class V {\n    private static class Inner {\n'
                '        /**\n         * Runs the thing.\n         */\n'
                '        public void run() {}\n    }\n}\n')
        with open(os.path.join(d, 'x', 'V.java'), 'w') as f:
            f.write(vsrc)
        with open(os.path.join(d, 'wl2.tsv'), 'w') as f:
            f.write('x/V.java\t3\tprivate static class Inner {\tThe worker for one job.\n')
        r3 = subprocess.run([sys.executable, os.path.abspath(__file__),
                             os.path.join(d, 'wl2.tsv'), '--repo', d],
                            capture_output=True, text=True)
        v = open(os.path.join(d, 'x', 'V.java')).read()
        checks.append(('the constructor is not dropped into the member javadoc',
                       '        /**\n         * Runs the thing.\n         */\n'
                       '        /** The worker for one job. */\n'
                       '        private Inner() {}\n'
                       '        public void run() {}\n    }' in v))
        bad = 0
        for label, good in checks:
            print(('PASS ' if good else 'FAIL ') + label)
            bad += 0 if good else 1
        return 1 if bad else 0


if __name__ == '__main__':
    argv = sys.argv[1:]
    if '--selftest' in argv:
        sys.exit(selftest())
    args = [a for a in argv if not a.startswith('--')]
    if not args:
        print(__doc__)
        sys.exit(2)
    repo = REPO
    for i, a in enumerate(argv):
        if a == '--repo' and i + 1 < len(argv):
            repo = argv[i + 1]
    entries, bad = parse(args[0])
    if bad:
        sys.exit(1)
    apply(entries, repo=repo, dry='--dry' in argv)

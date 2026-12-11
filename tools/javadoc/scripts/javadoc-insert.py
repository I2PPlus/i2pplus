#!/usr/bin/env python3
"""Insert hand-authored javadoc blocks above the declarations that need them.

A tree-wide pass has thousands of `no comment` sites, and each one still needs a
human to read the declaration and write the line. This tool does the mechanical
half only: it puts text that was authored elsewhere into place at the right
indentation, and it refuses to touch anything it cannot identify. It never
invents prose - a generated rewriter in this tree once rebuilt block bodies
without their `/**` and `*/` and reported a cheerful `warnings: 0`.

Worklist, one entry per line (tab-separated):

    file <TAB> decl-line <TAB> expect <TAB> text

  decl-line  1-based line of the DECLARATION the block goes above
  expect     a substring that must appear on that line - the guard against a
             line number that has drifted since the log was written
  text       one part  -> /** text */
             parts joined with || -> a block with the opener and closer on
             their own lines; a part of exactly ~ becomes the blank ` *` line
             that separates a main description from its tags

Rules enforced:
  * the block is indented at the DECLARATION's own indent, never column 0
  * a declaration that already has a comment above it is skipped and reported
  * a declaration whose `expect` does not match is skipped and reported
  * a `//` immediately above the declaration is reported as FOLD - house rule
    is that such a comment is duplication and belongs inside the block
  * nothing else in the file is touched; verify with javadoc-codecmp.py

    python3 tools/javadoc/scripts/javadoc-insert.py <worklist.tsv> [--dry]
            [--repo DIR]
    python3 tools/javadoc/scripts/javadoc-insert.py --selftest

  --repo DIR   resolve the worklist's file names against DIR instead of this
               repository
"""
import io
import os
import sys

REPO = os.path.dirname(os.path.dirname(os.path.dirname(
        os.path.dirname(os.path.abspath(__file__)))))


def indent_of(line):
    """The leading whitespace of a line, tabs included."""
    return line[:len(line) - len(line.lstrip())]


def render(text, ind):
    """Turn one worklist text field into the lines of a javadoc block."""
    parts = [p.strip() for p in text.split('||')]
    if len(parts) == 1:
        return [ind + '/** ' + parts[0] + ' */']
    out = [ind + '/**']
    for p in parts:
        out.append(ind + ' *' if p == '~' else ind + ' * ' + p)
    out.append(ind + ' */')
    return out


def parse(path):
    """Read a worklist, repairing the common authoring slip.

    A multi-line description is often typed as `expect {||text` with no tab
    before the text field; the first || marker is then the field boundary, so
    the line is split there and reported rather than dropped.
    """
    entries = []
    bad = 0
    for lineno, raw in enumerate(io.open(path, encoding='utf-8'), 1):
        raw = raw.rstrip('\n')
        if not raw or raw.startswith('#'):
            continue
        parts = raw.split('\t')
        if len(parts) == 3 and '||' in parts[2]:
            exp, text = parts[2].split('||', 1)
            parts = [parts[0], parts[1], exp, text]
            print('SPLIT line %d: %s (missing tab before the text field)'
                  % (lineno, parts[0]))
        if len(parts) != 4:
            print('BAD LINE %d: %r' % (lineno, raw[:90]))
            bad += 1
            continue
        # An empty expect would match every line and put the wrong text in the
        # block - one did, and a declaration ended up inside a javadoc body.
        if not parts[2].strip():
            print('EMPTY EXPECT line %d: %s' % (lineno, parts[0]))
            bad += 1
            continue
        if any(not p.strip() for p in parts[3].split('||')):
            print('EMPTY PART line %d: %s' % (lineno, parts[0]))
            bad += 1
            continue
        entries.append((parts[0], int(parts[1]), parts[2], parts[3]))
    return entries, bad


def apply(entries, repo=REPO, dry=False):
    """Insert every entry that can be placed safely. Returns (applied, skipped)."""
    byfile = {}
    for f, ln, expect, text in entries:
        byfile.setdefault(f, []).append((ln, expect, text))
    applied = skipped = 0
    for f, items in sorted(byfile.items()):
        path = os.path.join(repo, f)
        try:
            lines = io.open(path, encoding='utf-8').read().split('\n')
        except OSError as exc:
            print('SKIP %s: %s' % (f, exc))
            skipped += len(items)
            continue
        # descending, so an earlier insert cannot shift a later line number
        for ln, expect, text in sorted(items, key=lambda x: -x[0]):
            if ln < 1 or ln > len(lines):
                print('SKIP %s:%d out of range' % (f, ln))
                skipped += 1
                continue
            decl = lines[ln - 1]
            if expect not in decl:
                print('SKIP %s:%d expect %r not in %r'
                      % (f, ln, expect, decl.strip()[:70]))
                skipped += 1
                continue
            prev = lines[ln - 2].strip() if ln >= 2 else ''
            if prev.startswith('//'):
                print('FOLD %s:%d comment above: %s' % (f, ln, prev[:70]))
            elif prev.endswith('*/'):
                # A */ above may close a real javadoc (skip), a plain /* */
                # banner (insert, and the banner is reported for folding), or
                # a trailing comment on a code line (not above at all).
                k, opener = ln - 2, None
                while k >= 0:
                    idx = lines[k].find('/*')
                    if idx >= 0:
                        opener = (k, idx, lines[k][:idx].strip())
                        break
                    k -= 1
                if opener and not opener[2] and \
                        lines[opener[0]][opener[1]:opener[1] + 3].startswith('/**'):
                    print('SKIP %s:%d already documented above' % (f, ln))
                    skipped += 1
                    continue
                if opener and not opener[2]:
                    print('FOLD %s:%d block comment above: %s'
                          % (f, ln, lines[opener[0]].strip()[:60]))
            body = render(text, indent_of(decl))
            # A text part that repeats the declaration means the fields were
            # merged while authoring; inserting it would bury code in prose.
            if any(p.strip().rstrip(';').strip() ==
                   decl.strip().rstrip(';').strip() for p in text.split('||')):
                print('SKIP %s:%d text repeats the declaration' % (f, ln))
                skipped += 1
                continue
            lines[ln - 1:ln - 1] = body
            applied += 1
        if not dry:
            io.open(path, 'w', encoding='utf-8').write('\n'.join(lines))
    return applied, skipped


def selftest():
    """Negative controls: a wrong expect and a documented site must both skip."""
    import tempfile
    root = tempfile.mkdtemp(prefix='javadoc-insert-selftest')
    os.makedirs(os.path.join(root, 'x'))
    src = ('package x;\n'
           'public class T {\n'
           '    private int good;\n'
           '    /** Already has a comment. */\n'
           '    private int documented;\n'
           '        private int deepIndent;\n'
           '    // a note that belongs in the block\n'
           '    private int noted;\n'
           '    private int wrongExpect;\n'
           '    /*\n'
           '     * a section banner\n'
           '     */\n'
           '    private int banner;\n'
           '    private int prevTrailing; /* not above */\n'
           '    private int afterTrailing;\n'
           '}\n')
    with io.open(os.path.join(root, 'x', 'T.java'), 'w', encoding='utf-8') as o:
        o.write(src)
    entries = [('x/T.java', 3, 'private int good', 'The count of things seen.'),
               ('x/T.java', 5, 'private int documented', 'Should be skipped.'),
               ('x/T.java', 6, 'private int deepIndent', 'Indent must be 8 spaces.'),
               ('x/T.java', 8, 'private int noted', 'Carries the note.'),
               ('x/T.java', 9, 'private int absent', 'Should be skipped.'),
               ('x/T.java', 13, 'private int banner', 'Below a banner.'),
               ('x/T.java', 15, 'private int afterTrailing', 'Below a trailing comment.')]
    applied, skipped = apply(entries, repo=root)
    out = io.open(os.path.join(root, 'x', 'T.java'), encoding='utf-8').read()
    checks = [
        ('inserts above a bare field',
         '    /** The count of things seen. */\n    private int good;' in out),
        ('skips an already-documented field', 'Should be skipped.' not in out),
        ('keeps the declaration indent (8 spaces)',
         '        /** Indent must be 8 spaces. */' in out),
        ('skips a non-matching expect',
         'private int wrongExpect;' in out and 'Carries the note.' not in
         out.split('wrongExpect')[1]),
        ('keeps every declaration line',
         all(s in out for s in ('private int good;', 'private int documented;',
                                'private int deepIndent;', 'private int noted;',
                                'private int wrongExpect;', 'private int banner;',
                                 'private int afterTrailing;'))),
        ('inserts below a plain /* */ banner',
         '/** Below a banner. */\n    private int banner;' in out),
        ('inserts below a trailing comment',
         '/** Below a trailing comment. */\n    private int afterTrailing;' in out),
        ('applied 5, skipped 2', (applied, skipped) == (5, 2)),
        ('multi-line render',
         render('First sentence.||@param x the x', '     ') ==
         ['     /**', '      * First sentence.', '      * @param x the x',
          '      */']),
        ('~ renders the blank tag separator',
         render('Summary.||~||@param x the x', '  ') ==
         ['  /**', '   * Summary.', '   *', '   * @param x the x', '   */']),
    ]
    good = True
    for name, cond in checks:
        ok(name, cond)
        good = good and cond
    return 0 if good else 1


def ok(name, cond):
    print('%-4s %s' % ('PASS' if cond else 'FAIL', name))


def main(argv):
    if '--selftest' in argv:
        return selftest()
    args = [a for a in argv if not a.startswith('--')]
    if not args:
        print(__doc__)
        return 2
    repo = REPO
    for i, a in enumerate(argv):
        if a == '--repo' and i + 1 < len(argv):
            repo = argv[i + 1]
    entries, bad = parse(args[0])
    if bad:
        return 1
    applied, skipped = apply(entries, repo=repo, dry='--dry' in argv)
    print('applied %d  skipped %d%s'
          % (applied, skipped, '  (dry run, nothing written)' if '--dry' in argv else ''))
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))

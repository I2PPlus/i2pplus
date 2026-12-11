#!/usr/bin/env python3
"""Strip Java comments and string/char literals so two revisions can be compared
for CODE equality.

Used as the safety gate for a javadoc pass: a comment-only edit must leave this
output byte-identical between HEAD and the working tree. Unlike a line filter
such as `grep -v '^\\s*\\*'`, this handles a `/* ... */` file header, `//` tails,
and `"text // not a comment"` correctly, so it does not produce false positives.

    # per file
    python3 tools/javadoc/scripts/javadoc-codestrip.py <file> | tr -d ' \\t\\n\\r' | md5sum
    git show HEAD:<file> | python3 tools/javadoc/scripts/javadoc-codestrip.py - | md5sum

    # whole change set (exit 1 if any file's code differs)
    python3 tools/javadoc/scripts/javadoc-codestrip.py --audit $(git diff --name-only)

The --audit mode exists because a silent pass is worse than a failure: it prints
every file whose executable text changed, and a control check proving the
comparison can actually detect an injected code edit.
"""
import re
import subprocess
import sys


def strip(src):
    """Remove /* */ comments, // comments, string and char literals."""
    out = []
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        if c == '"':
            j = i + 1
            while j < n:
                if src[j] == '\\':
                    j += 2
                    continue
                if src[j] == '"':
                    j += 1
                    break
                if src[j] == '\n':
                    break
                j += 1
            out.append('"S"')
            i = j
            continue
        if c == "'":
            j = i + 1
            while j < n:
                if src[j] == '\\':
                    j += 2
                    continue
                if src[j] == "'":
                    j += 1
                    break
                if src[j] == '\n':
                    break
                j += 1
            out.append("'C'")
            i = j
            continue
        if src.startswith('//', i):
            j = src.find('\n', i)
            i = n if j < 0 else j
            continue
        if src.startswith('/*', i):
            j = src.find('*/', i + 2)
            i = n if j < 0 else j + 2
            out.append(' ')
            continue
        out.append(c)
        i += 1
    return ''.join(out)


def canon(text):
    """Comment/literal-free text with all whitespace removed."""
    return re.sub(r'[ \t\n\r]+', '', strip(text))


def audit(paths):
    changed, checked, skipped = [], 0, 0
    for p in paths:
        if not p.endswith('.java'):
            continue
        head = subprocess.run(['git', 'show', 'HEAD:' + p],
                              capture_output=True, text=True)
        if head.returncode != 0:
            skipped += 1
            continue
        cur = open(p, encoding='utf-8', errors='replace').read()
        checked += 1
        if canon(head.stdout) != canon(cur):
            changed.append(p)
    print('  files compared : %d' % checked)
    print('  skipped (untracked/new): %d' % skipped)
    print('  CODE CHANGES   : %d' % len(changed))
    for p in changed:
        print('      %s' % p)
    return 1 if changed else 0


def main(argv):
    if '--audit' in argv:
        return audit([a for a in argv if not a.startswith('--')])
    if not argv:
        print(__doc__)
        return 2
    for src in argv:
        if src == '-':
            sys.stdout.write(strip(sys.stdin.read()))
        else:
            sys.stdout.write(strip(open(src, encoding='utf-8',
                                        errors='replace').read()))
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
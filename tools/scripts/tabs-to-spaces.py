#!/usr/bin/env python3
"""tabs-to-spaces.py - bring a Java file's whitespace up to the tree's style.

    tabs-to-spaces.py F.java ...             normalise whitespace, in place
    tabs-to-spaces.py --check src/...        report the files that still need it
    tabs-to-spaces.py --width 2 F.java       expand a tab to two spaces
    tabs-to-spaces.py --dry-run F.java       report what would change, write nothing
    tabs-to-spaces.py --no-blank-lines F.java  leave runs of blank lines alone

Three changes, all of them whitespace only:

* The leading whitespace of a line has its tabs expanded - the whole run of it,
  so a line indented with spaces then a tab is normalised too. A tab after the
  first non-space character is left exactly as it is: inside a string literal,
  in a comment's prose, or in a column someone aligned by hand, changing it
  changes what the program prints or what a reader sees, which is not what
  indentation is for.
* Trailing spaces and tabs are removed from the end of every line.
* More than one consecutive blank line is reduced to one. A blank line in a
  Java file is never inside a string literal - a literal cannot span a raw
  newline at this language level - so this cannot reach into a value.

The tree is indented with spaces and carries one blank line between members, so
a file that does otherwise is the odd one out: its indentation renders
differently in every editor with a different tab stop, and a tab counts as one
character to every line-length check while rendering as four or eight on screen.
Vendored code is the exception and is left alone, as everywhere else in the
tree - pass the files you mean.

Exit codes: 0 nothing to do, 1 files changed or would change, 3 tool failure.
"""

import argparse
import os
import re
import sys

DEFAULT_WIDTH = 4
EXTENSIONS = ('.java',)
BLANK_RUN = re.compile(r'\n{3,}')


def normalise(text, width, collapse_blanks=True):
    """
    Expand indentation tabs, strip trailing whitespace, and reduce runs of
    blank lines to one. Returns the new text and the number of lines changed.

    The text is split and rejoined on newlines, so a file's existing line
    endings come back unchanged - a carriage return stays at the end of the
    line it was on.
    """
    out = []
    changed = 0
    for line in text.split('\n'):
        rest = line.lstrip(' \t')
        lead = line[:len(line) - len(rest)]
        new_lead = lead.replace('\t', ' ' * width)
        new = new_lead + rest.rstrip(' \t')
        if new != line:
            changed += 1
        out.append(new)
    new_text = '\n'.join(out)
    if collapse_blanks:
        collapsed, runs = BLANK_RUN.subn('\n\n', new_text)
        if collapsed != new_text:
            changed += runs
            new_text = collapsed
    return new_text, changed


def needs_work(path):
    """True if any line of the file has indentation tabs or trailing whitespace."""
    try:
        with open(path, 'r', encoding='utf-8', newline='') as f:
            for line in f:
                line = line.rstrip('\r\n')
                if line[:len(line) - len(line.lstrip(' \t'))].find('\t') >= 0 or line != line.rstrip(' \t'):
                    return True
    except (OSError, UnicodeDecodeError) as e:
        fail('%s: %s' % (path, e))
    return False


def fail(message):
    sys.stderr.write('tabs-to-spaces: %s\n' % message)
    sys.exit(3)


def main(argv):
    ap = argparse.ArgumentParser(prog='tabs-to-spaces.py',
                                 description='Normalise a Java file\'s whitespace: '
                                             'indentation tabs, trailing whitespace, '
                                             'runs of blank lines.')
    ap.add_argument('paths', nargs='+', help='files to normalise, or directories to look in')
    ap.add_argument('--width', type=int, default=DEFAULT_WIDTH,
                    help='spaces per tab (default %d)' % DEFAULT_WIDTH)
    ap.add_argument('--check', action='store_true',
                    help='report the files that still need it, change nothing')
    ap.add_argument('--dry-run', action='store_true',
                    help='report the files that would change, write nothing')
    ap.add_argument('--no-blank-lines', dest='blank_lines', action='store_false',
                    help='leave runs of more than one blank line alone')
    args = ap.parse_args(argv)
    if args.width < 1:
        fail('--width must be at least 1')

    files = []
    for path in args.paths:
        if os.path.isdir(path):
            for root, dirs, names in os.walk(path):
                dirs.sort()
                for name in sorted(names):
                    if name.endswith(EXTENSIONS):
                        files.append(os.path.join(root, name))
        elif os.path.isfile(path):
            files.append(path)
        else:
            fail('no such file or directory: %s' % path)

    found = 0
    for path in files:
        if args.check:
            if needs_work(path):
                print(path)
                found += 1
            continue
        try:
            with open(path, 'r', encoding='utf-8', newline='') as f:
                text = f.read()
        except (OSError, UnicodeDecodeError) as e:
            fail('%s: %s' % (path, e))
        new_text, changed = normalise(text, args.width, args.blank_lines)
        if new_text == text:
            continue
        found += 1
        print('%-72s %s line(s)' % (path, changed))
        if not args.dry_run:
            try:
                with open(path, 'w', encoding='utf-8', newline='') as f:
                    f.write(new_text)
            except OSError as e:
                fail('%s: %s' % (path, e))
    return 1 if found else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))

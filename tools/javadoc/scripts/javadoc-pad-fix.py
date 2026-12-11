#!/usr/bin/env python3
"""Fix javadoc asterisk padding to the one-space house rule.

This is the fixer for javadoc-pad.py: both import the same model from
padmodel.py, and test-javadoc-tools.py pins that `--fix` leaves a clean
javadoc-pad.py run. Read padmodel.py for what counts as the pad and what is
content indentation.

Safety contract (why this cannot corrupt a file):
  * only `/** ... */` javadoc blocks are touched - never `//` comments, block
    comments, or code;
  * only the space run between the body `*` and its text is rewritten, and only
    downwards; the text itself is copied verbatim;
  * in a block that is two-spaced throughout, exactly ONE space is removed from
    each body line, so every relative column in the block is preserved - nested
    `<ul>/<li>` structure, hanging paragraphs and wrapped tag descriptions stay
    aligned. Collapsing every run to one space destroys that structure, which
    is the defect this contract rules out;
  * in a block whose prose column is already one, only a stray two-space line
    is collapsed;
  * the interior of a `<pre> ... </pre>` verbatim block is never touched;
  * vendored / third-party code keeps its upstream style and is skipped by --all;
  * dry-run by default; `--fix` writes. Line endings and the trailing newline
    are preserved byte-for-byte.

Cross-session safety (this writes outside the edit tool, so it must not clobber
a concurrent opencode session):
  * a file whose edit-lock is held FRESH by another session is skipped;
  * pass `--session <id>` to treat your own locks as free (fix them anyway);
    without it, every fresh lock - yours included - is treated as locked;
  * the lock path/hash mirrors plugins/edit-lock.js exactly.

    python3 tools/javadoc/scripts/javadoc-pad-fix.py <file>...              # preview
    python3 tools/javadoc/scripts/javadoc-pad-fix.py --fix <file>...        # write
    python3 tools/javadoc/scripts/javadoc-pad-fix.py --all --fix --session "$SID"
"""
import hashlib
import json
import os
import re
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from padmodel import all_paths, fix_lines  # noqa: E402

LOCK_DIR = os.environ.get('OPENCODE_EDIT_LOCK_DIR', '/tmp/opencode/edit-locks')
STALE_MS = int(os.environ.get('OPENCODE_EDIT_LOCK_TTL_MS')
               or os.environ.get('OPENCODE_EDIT_LOCK_SWEEP_MS') or 300000)


def lock_path_for(abspath):
    """Mirror edit-lock.js lockPathFor(): sanitize, sha1-fallback past 160."""
    name = re.sub(r'[^a-zA-Z0-9._-]+', '_', abspath)
    if len(name) > 160:
        name = 'h' + hashlib.sha1(abspath.encode()).hexdigest()
    return os.path.join(LOCK_DIR, name + '.lock')


def locked_by_other(abspath, my_session):
    """True if a fresh edit-lock is held by a session other than `my_session`."""
    try:
        with open(lock_path_for(abspath), encoding='utf-8') as f:
            lock = json.load(f)
    except (OSError, ValueError):
        return False
    at = lock.get('at')
    if not isinstance(at, (int, float)) or (time.time() * 1000 - at) >= STALE_MS:
        return False  # stale or malformed -> fair game, matching the plugin
    if not my_session:
        return True  # no session given: treat every fresh lock as held
    return lock.get('sessionID') != my_session


def main(argv):
    fix = '--fix' in argv
    my_session = None
    consumed = {'--fix', '--all', '--vendored'}
    if '--session' in argv:
        k = argv.index('--session')
        if k + 1 < len(argv):
            my_session = argv[k + 1]
            consumed |= {'--session', my_session}
    paths = (all_paths(include_vendored='--vendored' in argv)
             if '--all' in argv else
             [a for a in argv if a not in consumed and not a.startswith('--')])
    if not paths:
        print(__doc__)
        return 2
    total_files = total_lines = skipped = 0
    for p in paths:
        if not p.endswith('.java'):
            continue
        ap = os.path.abspath(p)
        if locked_by_other(ap, my_session):
            skipped += 1
            print('skip (locked): %s' % p)
            continue
        try:
            with open(p, encoding='utf-8', newline='') as f:
                data = f.read()
        except (OSError, UnicodeDecodeError) as e:
            print('skip %s: %s' % (p, e))
            continue
        nl = '\r\n' if '\r\n' in data else '\n'
        new, ch = fix_lines(data.split(nl))
        if not ch:
            continue
        if not fix:
            total_files += 1
            total_lines += ch
            print('%s: %d line(s) (dry run)' % (p, ch))
            continue
        # Re-check under write: a concurrent session may have taken a lock or
        # edited the file after we read it. Never write over that.
        if locked_by_other(ap, my_session):
            skipped += 1
            print('skip (locked before write): %s' % p)
            continue
        try:
            with open(p, encoding='utf-8', newline='') as f:
                cur = f.read()
        except OSError:
            cur = None
        if cur != data:
            skipped += 1
            print('skip (changed since read): %s' % p)
            continue
        with open(p, 'w', encoding='utf-8', newline='') as f:
            f.write(nl.join(new))
        total_files += 1
        total_lines += ch
        print('%s: %d line(s)' % (p, ch))
    print('%s %d line(s) in %d file(s); %d file(s) skipped (locked)' %
          ('fixed' if fix else 'would fix', total_lines, total_files, skipped))
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))

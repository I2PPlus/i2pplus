#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Verify a working-tree (or branch) diff touches ONLY comments and whitespace.

Bulk javadoc edits must never change code. This is the regression gate that
catches scripted damage: any added or deleted line that is not a comment,
not blank, and not a line-ending-only change is reported as CODE damage.

A file whose diff is empty under --ignore-cr-at-eol but non-empty without it
is reported as EOL damage (a script silently normalizing CRLF to LF).

  Usage:
    verify-comment-only.py                 # working tree vs HEAD
    verify-comment-only.py --ref REF       # working tree vs REF
    verify-comment-only.py --staged        # staged changes vs REF
    verify-comment-only.py PATH ...        # limit to these paths
    verify-comment-only.py -v              # show every offending line

Exit 0 = comment-only (or no diff). Exit 1 = code lines changed somewhere.
Exit 2 = git error.

Note: only files tracked by git are checked. Untracked trees (e.g. the
vendored javadoc tool under tools/javadoc) are invisible here; the
javadoc-fork.py compile step is the guard for those.
"""
import argparse, collections, os, re, subprocess, sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
BULLET = "\u2022 "

def git(args, cwd=None):
    return subprocess.run(['git'] + args, cwd=cwd or ROOT, capture_output=True,
                          text=True)

def is_comment(line):
    t = line.strip()
    if not t:
        return True
    if t.startswith(('*', '/*', '//')) or t == '*/':
        return True
    # block-comment closers with trailing code-free junk like */; are NOT code-safe:
    # anything else counts as code.
    return False

def in_block_at(lines, n):
    """True if line n (1-based) starts inside a /* */ block comment."""
    state = False
    for ln in lines[:n - 1]:
        j = 0
        while j < len(ln):
            two = ln[j:j + 2]
            if state:
                if two == '*/':
                    state = False
                    j += 2
                else:
                    j += 1
            else:
                if two == '/*':
                    state = True
                    j += 2
                elif two == '//':
                    break
                elif ln[j] in ('"', "'"):
                    q = ln[j]
                    j += 1
                    while j < len(ln):
                        if ln[j] == '\\':
                            j += 2
                            continue
                        if ln[j] == q:
                            j += 1
                            break
                        j += 1
                else:
                    j += 1
    return state

HUNK = re.compile(r'^@@ -(\d+)(?:,\d+)? \+(\d+)')

def strip_inline(line):
    """Remove same-line /* */ and // comments; keep the code part."""
    out = []
    j = 0
    while j < len(line):
        two = line[j:j + 2]
        if two == '/*':
            end = line.find('*/', j + 2)
            if end == -1:
                break
            j = end + 2
        elif two == '//':
            break
        elif line[j] in ('"', "'"):
            q = line[j]
            out.append(q)
            j += 1
            while j < len(line):
                if line[j] == '\\':
                    out.append(line[j:j + 2])
                    j += 2
                    continue
                out.append(line[j])
                j += 1
                if line[j - 1] == q:
                    break
        else:
            out.append(line[j])
            j += 1
    return ' '.join(''.join(out).split())

def check_file(path, ref, staged):
    """Return (code_issues, eol_only) for one file."""
    diff = git(['diff', '-U3', '--ignore-cr-at-eol'] +
               (['--cached'] if staged else []) + [ref, '--', path])
    if diff.returncode != 0:
        return None, False
    body = diff.stdout
    if not body.strip():
        return [], False
    ln = None
    ln_new = None
    issues = []
    cur_lines = head_lines = None
    for l in body.split('\n'):
        m = HUNK.match(l)
        if m:
            ln = int(m.group(1))
            ln_new = int(m.group(2))
            continue
        if ln is None:
            continue
        if l.startswith('-') and not l.startswith('---'):
            if not is_comment(l[1:]):
                if head_lines is None:
                    head_lines = git(['show', '%s:%s' % (ref, path)]).stdout.split('\n')
                if not (len(head_lines) >= ln and in_block_at(head_lines, ln)):
                    issues.append(('DEL', ln, l[1:]))
            ln += 1
        elif l.startswith('\\'):
            pass
        elif l.startswith('+'):
            if not is_comment(l[1:]):
                if cur_lines is None:
                    try:
                        cur_lines = open(os.path.join(ROOT, path),
                                         encoding='utf-8', errors='replace').read().split('\n')
                    except OSError:
                        cur_lines = []
                if not (len(cur_lines) >= ln_new and in_block_at(cur_lines, ln_new)):
                    issues.append(('ADD', ln_new, l[1:]))
            ln_new += 1
        else:
            ln += 1
            ln_new += 1
    # inline comment edits on code lines: DEL/ADD lines whose code parts
    # (comments stripped) match are comment-only, not damage
    delc = collections.Counter(strip_inline(it[2]) for it in issues
                               if it[0] == 'DEL')
    addc = collections.Counter(strip_inline(it[2]) for it in issues
                               if it[0] == 'ADD')
    shared = delc & addc
    dl, ad = collections.Counter(shared), collections.Counter(shared)
    pruned = []
    for it in issues:
        key = strip_inline(it[2])
        if it[0] == 'DEL' and dl[key]:
            dl[key] -= 1
            continue
        if it[0] == 'ADD' and ad[key]:
            ad[key] -= 1
            continue
        pruned.append((it[0], it[1], it[2].strip()[:100]))
    return pruned, False

def main():
    ap = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    ap.add_argument('--ref', default='HEAD', help='ref to diff against (default HEAD)')
    ap.add_argument('--repo', default=None, help='repo root (default: parent of tools/)')
    ap.add_argument('--staged', action='store_true', help='check staged changes')
    ap.add_argument('-v', '--verbose', action='store_true')
    ap.add_argument('paths', nargs='*', help='limit to these paths')
    opts = ap.parse_args()
    global ROOT
    if opts.repo:
        ROOT = os.path.abspath(opts.repo)

    base = ['--cached'] if opts.staged else []
    raw = git(['diff', '--name-only'] + base + [opts.ref, '--'] + opts.paths)
    if raw.returncode != 0:
        sys.stderr.write(raw.stderr or 'git diff failed\n')
        sys.exit(2)
    ign = git(['diff', '--name-only', '--ignore-cr-at-eol'] + base +
              [opts.ref, '--'] + opts.paths)
    if ign.returncode != 0:
        sys.stderr.write(ign.stderr or 'git diff failed\n')
        sys.exit(2)
    files = raw.stdout.split()
    eol_set = set(files) - set(ign.stdout.split())

    code_files, eol_files, other = {}, [], []
    for f in files:
        if not f.endswith('.java'):
            other.append(f)
            continue
        if f in eol_set:
            eol_files.append(f)
            continue
        issues, _ = check_file(f, opts.ref, opts.staged)
        if issues is None:
            sys.stderr.write("git diff failed for %s\n" % f)
            sys.exit(2)
        if issues:
            code_files[f] = issues

    for f, iss in sorted(code_files.items()):
        print('%sCODE  %s' % (BULLET, f))
        if opts.verbose:
            for k, ln, t in iss:
                print('    %s %d %s' % (k, ln, t))
    for f in sorted(eol_files):
        print('%sEOL   %s (line-ending-only change; restore original endings)' %
              (BULLET, f))

    if not code_files and not eol_files:
        print('%sStatus: OK - diff is comment-only (%d files checked)' %
              (BULLET, len(files)))
        sys.exit(0)
    print('%sStatus: %d file(s) with code damage, %d with EOL-only changes' %
          (BULLET, len(code_files), len(eol_files)))
    sys.exit(1 if code_files else 0)

if __name__ == '__main__':
    main()

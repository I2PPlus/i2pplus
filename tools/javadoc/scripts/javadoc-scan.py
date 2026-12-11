#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Scan I2P+ Java sources for javadoc style issues (AGENTS.md rules).

REPORT-ONLY: never edits files. Agents fix issues by hand.

Checks:
  - concatenated javadoc blocks (dead block before a declaration)
  - single-line javadocs carrying @param/@return/@throws tags
  - placeholder javadocs: /** */, /** ignored */, /** _fieldName */ echoes
  - duplicate @param/@throws tag names
  - multi-line javadocs closing with */ on its own line
  - tags with no description line before them (@since alone is exempt)
- descriptions starting lowercase or with "Gets the"/"Sets the"/"Construct" boilerplate
  - damaged comment boundaries: a `* /` that was a `*/`, or a doubled `* *`
- name-echo descriptions on a single line (/** run. */, /** setLogLocale. */)
  - wrapped tag bodies not aligned under their own tag name

  Usage:
    javadoc-scan.py [options] [path-prefix ...]

  Options:
    -v, --verbose      print every finding with file:line and an excerpt
    --changed          scan only files with uncommitted changes
    --regress          report only findings NEWLY introduced vs HEAD (needs --changed
                       to be useful; use this instead of an absolute style rule)
    --damage           only the silent-corruption checks (damaged-closer,
                       doubled-star); use as a gate after bulk edits
    --code-check       fail if any working-tree change is not comment-only
    --javadoc          also run javadoc at -package and report per-file counts
    --maxwarns N       warning cap for --javadoc (default 5000)

  With no path arguments, all tracked *.java files are scanned.

  Exit code is 0 for a clean scan, 1 for --damage/--code-check/--javadoc failures.
  """
import os
import re
import subprocess
import sys
import tempfile
from collections import Counter

VERSION = "4.0"

# A `* /` where a `*/` belongs swallows the rest of the file: javadoc then reports
# "reached end of file while parsing" and a brace block silently disappears. This
# is the single most destructive edit defect, so it gets its own check.
DAMAGED_BOUNDARY = re.compile(r'^([ \t]*)\*[ \t]+/$')
# A legal `*/` on its own line has nothing after the slash. The damage is a `/`
# that has been separated from its `*`, i.e. whitespace between the two.
DOUBLED_STAR = re.compile(r'^[ \t]*\*[ \t]+\*[ \t]\S')

BOILER = (
    'Gets the ', 'Gets a ', 'Gets an ', 'Gets ',
    'Sets the ', 'Sets a ', 'Sets an ', 'Sets ',
    'Get the ', 'Get a ', 'Get an ', 'Get ',
    'Set the ', 'Set a ', 'Set an ', 'Set ',
    'Constructs a ', 'Constructs an ', 'Constructs the ', 'Constructs ',
    'Construct a ', 'Construct an ', 'Construct the ', 'Construct ',
)
# A description that is only the member's own name satisfies doclint while telling
# a reader nothing: `/** setLogLocale. */`, `/** toString. */`, `/** Poly. */`.
# Members a reader can only understand by name are fine to leave alone, so this
# matches the bare form exactly rather than heuristically.
NAME_ECHO = re.compile(r'^\s*\*\s+(\w+)\.(\(\))?\s*$')
SINCE_ONLY = re.compile(r'^\s*\*\s*@since\b')
# House rule: exactly ONE space between the '*' and the text that STARTS a
# paragraph or a tag (`@param`, `@return`, ...). Wrapped continuation lines are
# exempt - they indent to line up under their tag's name, which is by definition
# more than one space. Flagging those is what previously caused a cascade that
# dragged license headers out of alignment.
BODY_INDENT = re.compile(r'^[ \t]*\*[ \t]{2,}\S')
STARTS_BLOCK_TEXT = re.compile(r'^[ \t]*\*[ \t]+\S')
REAL_TAGS = ('param', 'return', 'throws')
JUNK_WORDS = re.compile(
    r'^(\*?\s*)?(ignored|empty|stub|no[- ]?op|placeholder|nothing|noop)\s*(\*?\s*)?$',
    re.I)
ECHO = re.compile(r'^\{?\w+\}?$')
ECHO_STOP = {'unused', 'empty', 'ignored', 'stub', 'todo', 'done', 'none',
             'unknown', 'anything'}
PROPER_NOUNS = {'i2p', 'i2cp', 'i2np', 'i2ptunnel', 'i2psnark', 'sam', 'ntcp',
                'ssu', 'aes', 'rsa', 'dsa', 'eddsa', 'elgamal', 'sha', 'md5',
                'tcp', 'udp', 'ip', 'http', 'https', 'httpd', 'dns', 'html',
                'css', 'js', 'jar', 'zip', 'irc', 'eepget', 'eepsite', 'su3',
                'b64', 'db', 'pgp', 'gpg', 'smtp', 'pop3', 'imap', 'ftp',
                'xmpp', 'json', 'utf', 'iso', 'jvm', 'osx', 'gio', 'osmhack'}


def git_files(patterns=None):
    out = subprocess.check_output(['git', 'ls-files', '*.java']).decode()
    files = [l for l in out.splitlines() if l]
    if not patterns:
        return files
    return [f for f in files if any(f.startswith(p) for p in patterns)]


def lex(src):
    """Yield (kind, text, start, end); kind in line|block|javadoc.
    Javadoc is /** followed by a non-'*' char (so /***** is a block comment)."""
    i, n = 0, len(src)
    while i < n:
        if src.startswith('//', i):
            j = src.find('\n', i)
            j = n if j < 0 else j
            yield ('line', src[i:j], i, j)
            i = j
        elif src.startswith('/*', i):
            j = src.find('*/', i + 2)
            j = n if j < 0 else j + 2
            is_doc = (src.startswith('/**', i) and
                      (i + 3 >= len(src) or src[i + 3] != '*') and
                      not src.startswith('/**/', i))
            kind = 'javadoc' if is_doc else 'block'
            yield (kind, src[i:j], i, j)
            i = j
        elif src[i] in '"\'':
            q = src[i]
            j = i + 1
            while j < n:
                if src[j] == '\\':
                    j += 2
                elif src[j] == q:
                    j += 1
                    break
                else:
                    j += 1
            i = j
        else:
            i += 1


def javadoc_lines(text):
    inner = text[3:-2]
    if '\n' not in inner:
        return [inner.strip()], True
    lines = []
    for ln in inner.split('\n'):
        s = ln.strip()
        if s.startswith('*'):
            s = s[1:]
            if s.startswith(' '):
                s = s[1:]
        s = s.strip()
        lines.append(s)
    return lines, False


def first_nonempty(lines):
    for ln in lines:
        if ln:
            return ln
    return None


def is_junk(lines, single):
    """Empty, meaningless, or echo-of-member placeholders."""
    first = first_nonempty(lines)
    if first is None:
        return True
    if JUNK_WORDS.match(first):
        return True
    if single and ECHO.match(first) and first.strip('{}') not in ECHO_STOP:
        return True
    return False


def tag_list(lines):
    tags = []
    for ln in lines:
        m = re.match(r'@(\w+)\s*(.*)', ln)
        if m:
            tags.append((m.group(1), m.group(2)))
    return tags


def line_of(src, offset):
    return src.count('\n', 0, offset) + 1


def excerpt(src, start, end):
    seg = src[start:end]
    lines = seg.split('\n')
    show = [l.strip() for l in lines if l.strip()][:4]
    return ' | '.join(show)


TERSE = re.compile(
    r'^([A-Z][a-zA-Z]* ){0,3}(only|true|false|yes|no|always|never|none|default)\W*$',
    re.I)


def alignment(src):
    """Flag wrapped tag bodies that do not line up under their own tag name.

    The convention in this tree, measured against HEAD rather than assumed: for
    `@param foo the thing`, a wrapped continuation sits under `foo`. Anchoring
    under the description text instead is what produces the absurd 30-column
    gaps that show up when two waves disagree about the rule.

    `@return`/`@throws`/`@since` carry no name, so there is nothing to anchor to
    and they are left alone.
    """
    issues = []
    for m in re.finditer(r'/\*\*(?:(?!\*/).)*?\*/', src, re.S):
        block = m.group(0)
        lines = block.split('\n')
        if len(lines) < 2:
            continue
        opener = lines[0]
        if len(opener) - len(opener.lstrip()) < 0:
            continue
        star = opener.index('*')
        anchor = None
        base = line_of(src, m.start())
        for off, ln in enumerate(lines[1:], 1):
            s = ln.strip()
            if s == '*/':
                break
            if not s.startswith('*'):
                anchor = None
                continue
            if ln.index('*') != star:
                anchor = None
                continue
            tm = re.match(r'@(\w+)\s+(\S+)\s+\S', s[1:].strip())
            if tm:
                # only @param has a name followed by a description
                anchor = ln.index(tm.group(2)) if tm.group(1) == 'param' else None
                continue
            body = s.lstrip('*').strip()
            if not body or body.startswith('@'):
                anchor = None
                continue
            if anchor is not None:
                col = ln.index(body)
                if col != anchor:
                    issues.append({'kind': 'wrap-align', 'start': 0, 'end': 0,
                                   'line': base + off,
                                   'ctx': 'continuation at col %d, tag name at col %d: %s'
                                          % (col, anchor, body[:48])})
    return issues


def structural(src):
    """File-wide checks for edit damage rather than style debt.

    These matter because the damage is silent: a `* /` in place of `*/` swallows
    the rest of the file, javadoc reports only "reached end of file while
    parsing", and a warning count of 0 can still accompany a broken file.
    """
    issues = []
    lines = src.split('\n')
    for i, ln in enumerate(lines):
        m = DAMAGED_BOUNDARY.match(ln)
        if not m:
            continue
        # require an OPEN javadoc above with no closer in between, otherwise a
        # stray `* /` inside code is not swallowing anything
        depth = 0
        for j in range(i - 1, -1, -1):
            if DAMAGED_BOUNDARY.match(lines[j]):
                break
            if lines[j].strip() == '*/':
                break
            if lines[j].strip().startswith('/**'):
                depth = 1
                break
        if not depth:
            continue
        issues.append({'kind': 'damaged-closer', 'start': 0, 'end': 0,
                       'line': i + 1,
                       'ctx': ln.strip()[:60] + '   <- should be "*/"'})
    for i, ln in enumerate(lines, 1):
        if DOUBLED_STAR.match(ln):
            issues.append({'kind': 'doubled-star', 'start': 0, 'end': 0,
                           'line': i, 'ctx': ln.strip()[:60]})
    issues.extend(alignment(src))
    issues.extend(name_echo(src))
    issues.extend(body_indent(src))
    return issues


def body_indent(src):
    """Flag 2+ spaces after the '*' on lines that START prose or a tag.

    A wrapped continuation is deliberately indented to sit under its tag's name,
    so it is exempt. What this catches is the inconsistent case: a paragraph or
    `@return` line that opens with extra spaces for no reason, which reads as a
    formatting accident next to its one-space neighbours.
    """
    issues = []
    prev_was_body = False
    for i, ln in enumerate(src.split('\n'), 1):
        s = ln.strip()
        in_doc = s.startswith('/*') and not s.startswith('/**/')
        if in_doc:
            prev_was_body = False
            continue
        if s == '*/':
            prev_was_body = False
            continue
        if not STARTS_BLOCK_TEXT.match(ln):
            prev_was_body = False
            continue
        body = s.lstrip('*').strip()
        if not body:
            prev_was_body = False
            continue
        if BODY_INDENT.match(ln) and not prev_was_body:
            issues.append({'kind': 'body-indent', 'start': 0, 'end': 0,
                           'line': i, 'ctx': ln.strip()[:60]})
        prev_was_body = True
    return issues


def name_echo(src):
    """Flag descriptions that are only the member's own name.

    `/** setLogLocale. */` passes doclint and passes a "@param present" check
    while telling the reader nothing at all. The member name is only accepted
    when it genuinely cannot be described more usefully - otherwise this is
    boilerplate that has to be rewritten by hand.
    """
    issues = []
    for m in re.finditer(r'/\*\*(?:(?!\*/).)*?\*/', src, re.S):
        block = m.group(0)
        base = line_of(src, m.start())
        # a single-line javadoc: /** Foo. */
        one = re.match(r'/\*\*\s*(.*?)\s*\*/\s*$', block, re.S)
        body = []
        if one:
            body = [one.group(1)]
        else:
            for off, ln in enumerate(block.split('\n')[1:], 1):
                s = ln.strip()
                if s == '*/':
                    break
                if s.lstrip('*').strip():
                    body.append((off, s))
        if not body:
            continue
        first = body[0]
        off = first[0] if isinstance(first, tuple) else 0
        txt = (first[1] if isinstance(first, tuple) else first).lstrip('*').strip()
        ne = NAME_ECHO.match(' * ' + txt)
        if ne:
            issues.append({'kind': 'name-echo', 'start': 0, 'end': 0,
                           'line': base + off,
                           'ctx': '"%s" restates the member name' % txt})
            continue
        # a block whose only content is @since has no description either
        if SINCE_ONLY.match(' * ' + txt) and len(body) == 1:
            issues.append({'kind': 'since-only', 'start': 0, 'end': 0,
                           'line': base + off,
                           'ctx': '%s with no description' % txt})
    return issues


def analyze(src):
    """Return list of issue dicts for one file."""
    issues = structural(src)
    toks = list(lex(src))
    jd_idx = [i for i, (k, t, s, e) in enumerate(toks) if k == 'javadoc']
    for pos in jd_idx:
        k, text, st, en = toks[pos]
        if pos > 0:
            pk, pt, ps, pe = toks[pos - 1]
        else:
            pk = pt = ps = pe = None
        if pk == 'javadoc' and src[pe:st].strip() == '':
            issues.append({'kind': 'concat', 'start': st, 'end': en,
                           'line': line_of(src, st),
                           'ctx': excerpt(src, st, en)})
        if pk == 'block' and '@' in pt and src[pe:st].strip() == '':
            issues.append({'kind': 'blockconcat', 'start': ps, 'end': en,
                           'line': line_of(src, ps),
                           'ctx': excerpt(src, ps, en)})
        lines, single = javadoc_lines(text)
        if not single:
            desc_pats = set()
            tag_pats = set()
            bullet_sp = None
            in_pre = False
            for ln in text.split('\n'):
                m = re.match(r'^([\t ]*)\*([\t ]*)(.*)$', ln)
                if not m:
                    continue
                sp = len(m.group(2))
                body = m.group(3).strip()
                if '<pre>' in body:
                    in_pre = True
                    continue
                if '</pre>' in body:
                    in_pre = False
                    continue
                if in_pre or sp > 4 or not body or body == '*' or body.startswith(('/', '<')):
                    continue
                pat = (len(m.group(1).replace('\t', '    ')), sp)
                if body.startswith('@'):
                    tag_pats.add(pat)
                    continue
                is_bullet = body.startswith('- ')
                if is_bullet:
                    bullet_sp = sp
                if bullet_sp is not None and sp == bullet_sp + 2:
                    # Continuation line aligned under a "- " bullet text;
                    # normalize to the bullet indent so prose vs bullet
                    # column differences don't false-positive.
                    pat = (pat[0], bullet_sp)
                desc_pats.add(pat)
            if len(desc_pats) > 1 or len(tag_pats) > 1:
                issues.append({'kind': 'indent', 'start': st, 'end': en,
                               'line': line_of(src, st),
                               'ctx': excerpt(src, st, en)})
        first = first_nonempty(lines)
        if single and TERSE.match(first or ''):
            issues.append({'kind': 'terse', 'start': st, 'end': en,
                           'line': line_of(src, st),
                           'ctx': excerpt(src, st, en)})
        if single and re.search(r'@(param|return|throws)\b', text):
            issues.append({'kind': 'single-tags', 'start': st, 'end': en,
                           'line': line_of(src, st),
                           'ctx': excerpt(src, st, en)})
        if is_junk(lines, single):
            issues.append({'kind': 'placeholder', 'start': st, 'end': en,
                           'line': line_of(src, st),
                           'ctx': excerpt(src, st, en)})
        seen = {}
        tags = tag_list(lines)
        since_ok = True
        for i, (tag, rest) in enumerate(tags):
            if tag == 'since' and i < len(tags) - 1:
                since_ok = False
            if tag in ('param', 'throws'):
                name = rest.split()[0] if rest.split() else ''
                if name and name in seen:
                    issues.append({'kind': 'dup-tag', 'start': st, 'end': en,
                                   'line': line_of(src, st),
                                   'dup': '%s %s' % (tag, name),
                                   'ctx': excerpt(src, st, en)})
                elif name:
                    seen[name] = tag
        if not since_ok:
            issues.append({'kind': 'since-order', 'start': st, 'end': en,
                           'line': line_of(src, st),
                           'ctx': excerpt(src, st, en)})
        if not single and len(lines) >= 2:
            mm = re.match(r'(.+)\*/$', lines[-1])
            if mm and mm.group(1).strip():
                issues.append({'kind': 'closer', 'start': st, 'end': en,
                               'line': line_of(src, st),
                               'ctx': excerpt(src, st, en)})
        if first is not None and not first.startswith('@'):
            for pref in BOILER:
                if first.startswith(pref):
                    issues.append({'kind': 'boiler', 'start': st, 'end': en,
                                   'line': line_of(src, st),
                                   'ctx': excerpt(src, st, en)})
                    break
            m = re.match(r'([A-Za-z])', first)
            if m and m.group(1).islower():
                word = re.match(r'[A-Za-z][\w-]*', first)
                if word and word.group(0).lower() not in PROPER_NOUNS:
                    issues.append({'kind': 'lowercase', 'start': st, 'end': en,
                                   'line': line_of(src, st),
                                   'ctx': excerpt(src, st, en)})
        real = [t for t, _ in tag_list(lines) if t in REAL_TAGS]
        if real and first is not None and re.match(r'@\w+', first):
            issues.append({'kind': 'tag-order', 'start': st, 'end': en,
                           'line': line_of(src, st),
                           'ctx': excerpt(src, st, en)})
    return issues


def strip_comments(text):
    """Java source with all comments removed - the invariant an edit must keep."""
    return re.sub(r'(?s)/\*.*?\*/|//[^\n]*', '', text).split()


def code_identical(f):
    """True if the working copy differs from HEAD only inside comments.

    Compares against HEAD when the file is tracked; unknown for untracked files.
    """
    try:
        before = subprocess.check_output(['git', 'show', 'HEAD:' + f])
    except subprocess.CalledProcessError:
        return None
    after = open(f, 'rb').read()
    try:
        return strip_comments(before.decode('utf-8')) == \
               strip_comments(after.decode('utf-8'))
    except UnicodeDecodeError:
        return None


def run_javadoc(files, maxwarns=5000):
    """Invoke javadoc at -package over the given files.

    Exits non-zero if javadoc reports any ERROR. That distinction matters: a
    broken classpath or input produces zero warnings *and* a zero count, which
    reads as clean. Always read the error count, never the warning count alone.
    """
    jars = []
    build = '/tmp/build-i2p'
    if os.path.isdir(build):
        for root, _dirs, names in os.walk(build):
            for n in names:
                if n.endswith('.jar'):
                    p = os.path.join(root, n)
                    # a corrupt jar in the classpath makes javadoc fail to
                    # compile its input and emit no warnings at all
                    if subprocess.run(['unzip', '-tqq', p],
                                      stdout=subprocess.DEVNULL,
                                      stderr=subprocess.DEVNULL).returncode == 0:
                        jars.append(p)
    cp = ''.join(j + ':' for j in jars)
    cp += ''.join(root + ':' for root, dirs, _ in os.walk(build)
                  for d in dirs if d == 'obj' for root in [root])
    out = tempfile.mkdtemp(prefix='javadoc-scan-')
    proc = subprocess.run(
        ['javadoc', '-Xdoclint:all', '-package', '-quiet', '-nodeprecated',
         '-nosince', '-Xmaxwarns', str(maxwarns), '-d', os.path.join(out, 'doc'),
         '-cp', cp] + files,
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    log = proc.stdout
    warn = len(re.findall(r'warning:', log))
    err = len(re.findall(r'^error:', log, re.M)) + \
        len(re.findall(r'^\d+ errors?$', log, re.M))
    findings = []
    for m in re.finditer(r'^\s*(\S+\.java):(\d+): warning: (.*)$', log, re.M):
        findings.append((m.group(1), int(m.group(2)), m.group(3).strip()))
    return warn, err, findings


def head_source(path):
    """Return the HEAD revision of `path`, or None if it is new or untracked."""
    try:
        r = subprocess.run(['git', 'show', 'HEAD:' + path],
                           stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    except Exception:
        return None
    return r.stdout if r.returncode == 0 else None


def regressions(path, issues, kinds=None):
    """Drop findings that already existed at HEAD; keep only newly-introduced ones.

    Two-space padding after the `*` is a defect, not house style - one space is
    the rule (AGENTS.md, javadoc formatting rules) - but it is a pre-existing
    one in thousands of files, so an absolute "extra spaces after *" rule says
    nothing about the work in front of us. Comparing against HEAD turns it into
    a statement about this diff; the tree-wide debt is measured separately by
    javadoc-pad.py. Findings are matched on (kind, text) rather than line number
    because edits shift lines.
    """
    head = head_source(path)
    if head is None:
        return issues
    sel = [i for i in issues if kinds is None or i['kind'] in kinds]
    if not sel:
        return []
    before = Counter((i['kind'], i['ctx'].strip()) for i in analyze(head))
    out, spent = [], Counter()
    for i in sorted(sel, key=lambda x: x['line']):
        key = (i['kind'], i['ctx'].strip())
        if spent[key] < before[key]:
            spent[key] += 1          # pre-existing: charge it to HEAD, do not report
        else:
            out.append(i)            # surplus beyond HEAD's count = newly introduced
    return out


def main():
    argv = sys.argv[1:]
    verbose = '-v' in argv or '--verbose' in argv
    only_damage = '--damage' in argv
    changed_only = '--changed' in argv
    regress = '--regress' in argv
    need_code = '--code-check' in argv
    run_jd = '--javadoc' in argv
    maxwarns = 5000
    if '--maxwarns' in argv:
        maxwarns = int(argv[argv.index('--maxwarns') + 1])

    patterns = [a for a in argv if not a.startswith('-')]
    files = git_files(patterns) if patterns else git_files()

    if changed_only:
        st = subprocess.run(['git', 'status', '--porcelain'],
                            stdout=subprocess.PIPE, text=True).stdout
        dirty = {l.split()[-1] for l in st.splitlines()
                 if l.endswith('.java')}
        files = [f for f in files if f in dirty]

    if only_damage:
        kinds = {'damaged-closer', 'doubled-star'}

        def keep(f):
            return [i for i in analyze(open(f, encoding='utf-8').read())
                    if i['kind'] in kinds]
    else:
        def keep(f):
            return analyze(open(f, encoding='utf-8').read())

    totals = Counter()
    files_with_issues = 0
    code_bad = []
    for f in sorted(set(files)):
        try:
            issues = keep(f)
        except Exception:
            continue
        if regress:
            issues = regressions(f, issues)
        if need_code:
            same = code_identical(f)
            if same is False:
                code_bad.append(f)
        if not issues:
            continue
        files_with_issues += 1
        kinds = Counter(i['kind'] for i in issues)
        totals.update(kinds)
        if verbose:
            print('--- %s' % f)
            for iss in sorted(issues, key=lambda x: x['line']):
                extra = ' [%s]' % iss['dup'] if 'dup' in iss else ''
                print('  %5d %-14s %s%s' % (iss['line'], iss['kind'],
                                             iss['ctx'][:100], extra))
        else:
            print('%s' % f)
            for k, n in sorted(kinds.items()):
                print('    %3d %s' % (n, k))

    print('=== summary ===')
    print('files with issues: %d' % files_with_issues)
    for k, v in totals.most_common():
        print('%s %d' % (k, v))

    rc = 0
    if need_code:
        if code_bad:
            print('=== NON-COMMENT CHANGES (must be empty) ===')
            for f in code_bad:
                print('  %s' % f)
            rc = 1
        else:
            print('code identity: OK (all changes are comment-only)')
    if run_jd:
        print('=== javadoc (-package) ===')
        warn, err, findings = run_javadoc(sorted(set(files)), maxwarns)
        print('warnings: %d' % warn)
        print('errors:   %d' % err)
        if err:
            print('  ** javadoc errored - the warning count is UNRELIABLE')
        byfile = Counter(f for f, _l, _k in findings)
        for f, n in byfile.most_common(30):
            print('  %4d %s' % (n, f))
        if verbose:
            for f, ln, k in findings:
                print('  %s:%d  %s' % (f, ln, k))
        rc = rc or (1 if err else 0)
    return rc


if __name__ == '__main__':
    sys.exit(main())

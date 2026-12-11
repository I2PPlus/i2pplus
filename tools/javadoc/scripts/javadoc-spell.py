#!/usr/bin/env python3
"""Spell-check the prose inside javadoc comments.

Only javadoc PROSE is checked: the main description and tag description text.
Javadoc markup ({@link}, {@code}, <code>, <pre>), inline tags and anything that
looks like an identifier are stripped first, so this reports genuine English
misspellings rather than code vocabulary.

Requires aspell. Spelling is US English (en_US); British variants such as
"cancelled" or "colour" are reported as unknown for review, never auto-changed.

    python3 tools/javadoc/scripts/javadoc-spell.py <file>...      # report unknown words
    python3 tools/javadoc/scripts/javadoc-spell.py --words <f>..   # just the word list
"""
import re, sys, os, subprocess, tempfile

WORDLIST = None
for cand in ('/usr/share/dict/words', '/usr/share/dict/american-english'):
    if os.path.exists(cand):
        WORDLIST = cand
        break

# a word we accept: identifier-ish, contains a digit/underscore/dot, all-caps,
# or is a known protocol/acronym constant
ACRONYM = {
    'i2p', 'i2cp', 'i2pd', 'javadoc', 'java', 'jvm', 'jre', 'jdk', 'tls', 'ssl',
    'http', 'https', 'url', 'uri', 'utf', 'ascii', 'api', 'apikey', 'cpu', 'ip',
    'ipv4', 'ipv6', 'tcp', 'udp', 'dns', 'ssh', 'rfc', 'id', 'ids', 'uuid',
    'sha', 'sha1', 'sha2', 'md5', 'hmac', 'aes', 'rsa', 'ec', 'ecdsa', 'dsa',
    'elgamal', 'eddsa', 'x25519', 'curve', 'pkcs', 'pkcs1', 'pkcs8', 'x509',
    'base64', 'base32', 'hex', 'xml', 'json', 'html', 'css', 'jsp', 'servlet',
    'synchronized', 'runtime', 'startup', 'shutdown', 'callback', 'metadata',
    'datagram', 'datagrams', 'byte', 'bytes', 'bit', 'bits', 'boolean', 'booleans',
    'null', 'void', 'int', 'long', 'short', 'char', 'string', 'strings',
    'true', 'false', 'unknown', 'none', 'nulls', 'etc', 'eg', 'ie', 'vs',
    'param', 'params', 'deprecat', 'deprecate', 'deprecated', 'e', 'g', 'b', 'c',
    'behavior', 'behaviour', 'license', 'cache', 'cached', 'caches', 'unmodifiable',
    'finalize', 'finalizer', 'customize', 'customizable', 'sanitize', 'sanitized',
    'whitelist', 'blacklist', 'timestamp', 'timestamps', 'online', 'offline',
    'login', 'logout', 'lookup', 'lookups', 'upload', 'download', 'uploaded',
    'frontend', 'backend', 'router', 'routers', 'tunnel', 'tunnels', 'peer',
    'peers', 'lease', 'leases', 'leaseset', 'hash', 'hashes', 'dest', 'dests',
    'msg', 'msgs', 'ack', 'acks', 'nack', 'elapsed', 'req', 'res', 'ctx',
    'temp', 'tmp', 'buf', 'len', 'idx', 'num', 'val', 'obj', 'objs', 'arg',
    'args', 'str', 'ch', 'fd', 'pid', 'uid', 'gid', 'sig', 'cfg', 'db', 'ssl',
}
MARKUP = re.compile(r'\{@(?:link|linkplain|code|literal|value|docRoot|inheritDoc)\s+[^}]*\}')
HTMLTAG = re.compile(r'</?[a-zA-Z][^>]*>')
CODEISH = re.compile(r'^[^A-Za-z]*$|[_\W]|.*\d.*|[a-z][A-Z]')


def javadoc_lines(path):
    """Yield (lineno, text) for prose lines inside javadoc blocks."""
    L = open(path, encoding='utf-8', errors='replace').read().split('\n')
    i = 0
    while i < len(L):
        if '/**' in L[i]:
            k = L[i].index('/**')
            if L[i].find('//') >= 0 and L[i].find('//') < k:
                i += 1; continue
            if '*/' in L[i][k + 3:]:
                i += 1; continue
            j = i + 1
            while j < len(L) and '*/' not in L[j]: j += 1
            inpre = False
            for n in range(i + 1, min(j, len(L))):
                t = L[n].strip()
                if t.startswith('*'): t = t[1:].strip()
                if t.startswith('<pre>'): inpre = True; continue
                if t.startswith('</pre>'): inpre = False; continue
                if inpre: continue          # verbatim blocks are not prose
                if t.startswith('@'):       # drop the tag keyword only
                    t = t.split(None, 1)[1] if len(t.split(None, 1)) > 1 else ''
                yield n + 1, t
            i = j + 1
        else:
            i += 1


def code_identifiers(path):
    """Lowercased identifiers appearing in the source CODE (comments and string
    literals removed), so code vocabulary like addPage, IOException or nxt is not
    reported as a misspelling. A word that only occurs inside javadoc is prose and
    must still be checked."""
    src = open(path, encoding='utf-8', errors='replace').read()
    src = re.sub(r'/\*.*?\*/', ' ', src, flags=re.S)   # block comments
    src = re.sub(r'//[^\n]*', ' ', src)                 # line comments
    src = re.sub(r'"(?:\\.|[^"\\])*"', ' ', src)         # string literals
    src = re.sub(r"'(?:\\.|[^'\\])*'", ' ', src)         # char literals
    return {w.lower() for w in re.findall(r'[A-Za-z_]\w*', src)}


def words_of(path):
    ids = code_identifiers(path)
    out = {}
    for ln, t in javadoc_lines(path):
        t = MARKUP.sub(' ', t)
        t = HTMLTAG.sub(' ', t)
        t = re.sub(r'https?://\S+', ' ', t)
        for w in re.findall(r"[A-Za-z][A-Za-z']*", t):
            wl = w.lower().strip("'")
            if len(wl) < 3: continue
            if wl in ACRONYM: continue
            if CODEISH.match(w): continue  # identifier / camelCase / mixed
            if wl in ids and len(wl) >= 4: continue   # code vocabulary
            out.setdefault(wl, []).append(ln)
    return out


def near_misses(word, words):
    """Dictionary words within Damerau-Levenshtein distance 1 of `word`.

    This is the actual typo signature. A genuine domain term (floodfill, ssu,
    leasesets) is not one keystroke from an English word; a typo (recieve,
    holdz, seperate) is. Returns the nearest suggestions."""
    w = word
    cands = set()
    # deletions (word is one char too long)
    for i in range(len(w)):
        cands.add(w[:i] + w[i + 1:])
    # transpositions
    for i in range(len(w) - 1):
        cands.add(w[:i] + w[i + 1] + w[i] + w[i + 2:])
    # substitutions and insertions are covered by: delete from the candidate,
    # then compare against the word, i.e. add one char to w and test
    for i in range(len(w) + 1):
        for ch in 'abcdefghijklmnopqrstuvwxyz':
            cands.add(w[:i] + ch + w[i:])
    out = []
    for c in cands:
        if c == w: continue
        if len(c) < 3: continue
        if c in words and c not in out:
            out.append(c)
    return out


def load_words(path=None):
    path = path or WORDLIST
    with open(path, encoding='utf-8', errors='replace') as fh:
        return set(w.strip() for w in fh if w.strip().isalpha())


def main(argv):
    files = [a for a in argv if not a.startswith('-')]
    just_words = '--words' in argv
    typos_only = '--typos' in argv
    if not files:
        print(__doc__); return 2
    if WORDLIST is None:
        print('  no word list found; install dict at /usr/share/dict/words', file=sys.stderr)
        return 2
    found = {}
    for p in files:
        if not os.path.exists(p): continue
        for w, lns in words_of(p).items():
            found.setdefault(w, (p, lns[0]))
    if not found:
        print('  no prose to check')
        return 0
    with tempfile.NamedTemporaryFile('w', suffix='.txt', delete=False) as t:
        t.write('\n'.join(found) + '\n')
        tmp = t.name
    with open(tmp, 'rb') as fh:
        r = subprocess.run(['aspell', 'list', '--lang=en_US'], stdin=fh,
                           capture_output=True, text=True)
    os.unlink(tmp)
    unknown = sorted({w for w in r.stdout.split() if w in found})
    if just_words:
        for w in unknown: print(w)
        return 0
    if not unknown:
        print('  spell: OK (%d prose words checked)' % len(found))
        return 0
    words = load_words()
    typos, rest = [], []
    for w in unknown:
        # short tokens are abbreviations/acronyms, not typos
        nm = near_misses(w, words) if len(w) >= 5 else []
        if nm:
            typos.append((w, nm[:3], found[w]))
        else:
            rest.append((w, found[w]))
    if typos_only:
        rest = []
    print('  %d prose words; %d unknown; %d probable typos'
          % (len(found), len(unknown), len(typos)))
    if typos:
        print('  --- probable typos ---')
        for w, sug, (p, ln) in typos:
            print('      %-22s %s:%d   -> %s' % (w, p, ln, ', '.join(sug)))
    if rest:
        print('  --- %d other unknown word(s), review list ---' % len(rest))
        for w, (p, ln) in rest[:40]:
            print('      %-22s %s:%d' % (w, p, ln))
        if len(rest) > 40: print('      ... +%d more' % (len(rest) - 40))
    return 1


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
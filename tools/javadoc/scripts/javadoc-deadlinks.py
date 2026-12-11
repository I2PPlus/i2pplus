#!/usr/bin/env python3
"""
javadoc-deadlinks.py — find dead links in generated javadoc. REPORT-ONLY.

Scans every .html under a javadoc tree and checks:
  - href="..." links: relative targets exist on disk; external URLs answer 2xx/3xx
  - <img src="..."> only (a src= inside <code> text is not a link)
  - external 403/429 are reported separately as "blocked" (bot walls), not dead

Usage (from the repo root):
    python3 tools/javadoc/scripts/javadoc-deadlinks.py [DIR]   # default dist/javadoc
    python3 tools/javadoc/scripts/javadoc-deadlinks.py --external-only
    python3 tools/javadoc/scripts/javadoc-deadlinks.py --offline   # relative links only

Exit 0 = no dead links (blocked URLs do not fail the run), exit 1 otherwise.
Run after `javadoc-fork.py`; pair with audit-diff.py for comment-level damage.
"""
import os
import re
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor

HREF_RE = re.compile(r'href="([^"]+)"')
IMG_SRC_RE = re.compile(r'<img[^>]+src="([^"]+)["\s]')


def scan(root):
    """Return (dead_relative, blocked_external_or_None, all_external)."""
    rel_bad = []
    ext = set()
    files = 0
    for dirpath, _, names in os.walk(root):
        for n in names:
            if not n.endswith('.html'):
                continue
            p = os.path.join(dirpath, n)
            files += 1
            with open(p, encoding='utf-8', errors='replace') as f:
                html = f.read()
            for h in HREF_RE.findall(html):
                if h.startswith(('http://', 'https://')):
                    ext.add(h.split('#')[0])
                elif h.startswith(('mailto:', 'javascript:', '#', 'data:')):
                    continue
                elif h.startswith('/'):
                    rel_bad.append((p, h, 'absolute-path'))
                else:
                    target = h.split('#')[0]
                    if target:
                        tp = os.path.normpath(os.path.join(dirpath, target))
                        if not os.path.exists(tp):
                            rel_bad.append((p, h, 'missing-file'))
            for h in IMG_SRC_RE.findall(html):
                if not h.startswith(('http://', 'https://', 'data:', '/')):
                    tp = os.path.normpath(os.path.join(dirpath, h))
                    if not os.path.exists(tp):
                        rel_bad.append((p, h, 'missing-img'))
    return files, rel_bad, ext


def check(url):
    try:
        r = subprocess.run(
            ['curl', '-s', '-o', '/dev/null', '--max-time', '20', '-L',
             '-A', 'Mozilla/5.0', '-w', '%{http_code}', url],
            capture_output=True, text=True, timeout=30)
        return url, r.stdout.strip()
    except Exception:
        return url, 'ERR'


def main():
    args = [a for a in sys.argv[1:] if not a.startswith('--')]
    root = args[0] if args else 'dist/javadoc'
    external_only = '--external-only' in sys.argv
    offline = '--offline' in sys.argv

    files, rel_bad, ext = scan(root)
    print(f'HTML files scanned: {files}')

    dead_rel = 0
    if not external_only:
        seen = set()
        for p, h, why in rel_bad:
            if (h, why) in seen:
                continue
            seen.add((h, why))
            dead_rel += 1
            print(f'  RELATIVE {why}: {h}   e.g. {p}')
        print(f'RELATIVE dead: {dead_rel}')

    dead_ext = blocked = 0
    if not offline and ext:
        print(f'EXTERNAL unique: {len(ext)}')
        with ThreadPoolExecutor(max_workers=8) as pool:
            for url, code in pool.map(check, sorted(ext)):
                if code in ('200', '301', '302', '307'):
                    continue
                if code in ('403', '429'):
                    blocked += 1
                    print(f'  BLOCKED  {code} {url}')
                else:
                    dead_ext += 1
                    print(f'  DEAD     {code} {url}')
        print(f'EXTERNAL dead: {dead_ext}  blocked: {blocked}')

    ok = dead_rel == 0 and dead_ext == 0
    print('TOTAL dead links: %d' % (dead_rel + dead_ext))
    sys.exit(0 if ok else 1)


if __name__ == '__main__':
    main()

#!/usr/bin/env python3
"""Find boilerplate Javadoc tag descriptions.

Boilerplate here means a description that restates the member's own name or
type instead of saying what the value means. These are the forms `AGENTS.md`
names as defects, plus the close variants that bulk passes actually produce.

Run:  python3 tools/javadoc/scripts/javadoc-boilerplate.py <files...>
      python3 tools/javadoc/scripts/javadoc-boilerplate.py --all        # every source file
Exit 0 when nothing found, 1 otherwise.
"""
import os
import re
import sys

# a javadoc tag whose description is a bare restatement
PATTERNS = [
    # @param foo the foo / @param foo foo / @param foo The foo.
    (re.compile(r'^\*\s*@param\s+(\w+)\s+(?:the\s+|a\s+|an\s+)?\1\.?$', re.I), 'param-echo'),
    # @return the return value / the result / the value / null / true / false
    (re.compile(r'^\*\s*@return\s+(?:the\s+(?:return\s+value|result|value|string|int|integer'
                r'|boolean|object|list|map|array)|null|true|false)\.?$', re.I), 'return-placeholder'),
    # @throws E if an E occurs / if a E occurs / in case of E
    (re.compile(r'^\*\s*@throws\s+(\S+)\s+(?:if\s+an?\s+\1\s+occurs|if\s+\1|'
                r'in\s+case\s+of\s+\1|on\s+\1)\.?$', re.I), 'throws-echo'),
    # @param foo the foo value / @return the foo of the bar  -> still a restatement
    (re.compile(r'^\*\s*@param\s+(\w+)\s+(?:the\s+|a\s+|an\s+)?\1\s+'
                r'(?:value|object|instance|parameter|argument)s?\.?$', re.I), 'param-echo'),
    # main description restating a getter: "Returns the foo." on getFoo()
    (re.compile(r'^\*\s*Returns?\s+the\s+(\w+)\s*(?:value)?\.?$', re.I), 'returns-the-N'),
    # @param x the x's
    (re.compile(r"^\*\s*@param\s+(\w+)\s+the\s+\1['’]s\.?$", re.I), 'param-echo'),
]

# Short descriptions that name a thing without saying anything about it. These
# are not mechanically decidable - a human has to read the body - but they are
# where bulk passes actually land, so they are surfaced separately rather than
# silently kept.
VAGUE = re.compile(
    r'^\*\s*(?:@param\s+\w+|@return|@throws\s+\S+)?\s*'
    r'(?:The|A|An|Returns?|Gets?|Sets?|Creates?)?\s*'
    r'([\w\s\'’]+?)\.?\s*$')


def is_vague(body, line):
    """Short, and made only of generic nouns with no qualifier."""
    if len(line) > 5:
        return None
    text = re.sub(r'^\*\s*(@\w+\s+\S+\s*)?', '', line).strip().rstrip('.')
    if not text or len(text.split()) > 4:
        return None
    low = text.lower()
    if not re.match(r'^(the |a |an )?[a-z][\w\' ]*$', low):
        return None
    # a description that mentions a unit, range, sentinel or type is informative
    if re.search(r'\d|null|true|false|byte|second|ms|milli|array|list|map|'
                 r'\{@|or |if ', low):
        return None
    kind = 'vague-return' if line.lstrip().startswith('* @return') else 'vague-param'
    return kind

# a main description that is only the member name echoed back
NAME_ONLY = re.compile(r'^\*\s*(?:Gets?|Returns?|Sets?|Checks?|Creates?|A|An|The)\s+'
                       r'(?:the\s+)?(\w+)\s*(?:value)?\s*\.?$')

# An instruction rather than prose, exempt from comment-above-doc wherever it
# sits: a suppression pragma or a TODO is not a second copy of the description.
DIRECTIVE = re.compile(r'^//+\s*(TODO|FIXME|XXX|NOSONAR|CHECKSTYLE:|PMD:|SUPPRESS|SpotBugs)')


def comment_parts(line):
    """(number of leading slashes, text) for a // comment line, else None."""
    m = re.match(r'^(\s*)(//+)(.*)$', line)
    return (len(m.group(2)), m.group(3).strip()) if m else None


def is_banner(slashes, text):
    """True when a // line labels a region of the file instead of a member.

    Region banners organize the file; folding them into the javadoc below would
    destroy that organization. Shape decides it: a divider run used as the opener
    (`/////// begin X methods`), a divider-wrapped label (`// ==== X ====`), a
    bare divider line, a `begin`/`end` region marker, or a one-word section label
    (`// Accessors`). Prose matches none of these.
    """
    if slashes >= 3:
        return True
    bare = text.strip('/=-_*# ')
    if not bare:
        return True
    if re.match(r'^[/=\-_*#]{3,}', text) and re.search(r'[/=\-_*#]{3,}$', text):
        return True
    if re.match(r'^(begin|end)\s', bare, re.I):
        return True
    return bool(re.fullmatch(r'[A-Za-z][A-Za-z0-9]{0,28}', bare))


def above_doc(lines, i):
    """A // comment sitting above the javadoc opener on line i (0-based).

    Nearly always the same statement twice: the prose belongs in the description,
    not in a line comment one line above it. Covers one-line javadocs as well -
    `// Optional ListIterator methods - all unsupported` over
    `/** Not supported. */` is exactly that duplication and must be folded.

    Two narrow exemptions:
      - a directive (TODO, suppression pragma) is an instruction, not prose, and
        is exempt wherever it sits;
      - a region banner is a structural marker rather than a description, but only
        when a blank line separates it from the javadoc. Welded to the opener,
        even a banner-shaped line reads as the member's own description, so it is
        reported like any other comment.
    """
    k = i - 1
    while k >= 0 and lines[k].strip() == '':
        k -= 1
    if k < 0:
        return []
    parts = comment_parts(lines[k])
    if not parts or not parts[1] or DIRECTIVE.match(lines[k].strip()):
        return []
    separated = k < i - 1
    banner = is_banner(*parts)
    if not banner and separated:
        # the last line of a marker block can carry a short note of its own; that
        # note belongs to the marker, not to the member below it
        b = k
        while b - 1 >= 0 and comment_parts(lines[b - 1]):
            b -= 1
        first = comment_parts(lines[b])
        marker = (first is not None and
                  (is_banner(*first) or DIRECTIVE.match(lines[b].strip())))
        banner = b < k and marker and not re.search(r'[.!?]$', parts[1])
    if banner and separated:
        return []
    return [(k + 1, 'comment-above-doc', lines[k].strip()[:78])]


def scan(path):
    try:
        lines = open(path, encoding='utf-8').read().split('\n')
    except Exception:
        return []
    hits = []
    i, n = 0, len(lines)
    while i < n:
        if re.search(r'/\*\*(?!\*)', lines[i]):
            # An INLINE opener ("/** text" on its own line, closing later) still
            # starts a block. Its first description line is ON the opener line,
            # so body lines start at i+1 only when the opener carried no text.
            # Getting this wrong makes the second line look like the first and
            # reports wrapped continuations as defects.
            opener = lines[i]
            opener_text = opener[opener.index('/**') + 3:].strip()
            # The above-doc check runs for one-line javadocs too: a `//` line over
            # `/** Not supported. */` is the same duplication as over a multi-line
            # block, and skipping one-line openers hid it.
            hits.extend(above_doc(lines, i))
            if '*/' in opener_text:
                i += 1
                continue
            j = i + 1
            while j < n and '*/' not in lines[j]:
                j += 1
            if j < n:
                # Collect the block's DESCRIPTION only: the leading run of prose
                # lines before the first block tag. Everything after a tag is a tag
                # description, not part of the main description.
                desc = []
                # Seed with text on the opener line itself, so "one-line prose
                # then wrapped continuation" is read as a single description.
                if opener_text:
                    desc.append((i, opener_text))
                for k in range(i + 1, j):
                    body = lines[k].strip()
                    if not body.startswith('*'):
                        continue
                    t = body[1:].strip()
                    if t.startswith('*'):
                        # doubled-star "* * text" is a damage signature handled by
                        # javadoc-scan.py, not a description-initial line
                        continue
                    if not t:
                        if desc:
                            break
                        continue
                    if t.startswith('@'):
                        break
                    desc.append((k, t))

                # A main description that opens in lower case reads as a
                # continuation. Identifiers inside the sentence keep their case
                # ("take a pooled AckBlock"); only the opening letter moves.
                # Only the FIRST description line is eligible: a wrapped second
                # line legitimately starts lower case. A leading identifier
                # (a method or variable name) must never be capitalised.
                if desc:
                    k0, t0 = desc[0]
                    IDENT = re.compile(r'^[A-Za-z_][A-Za-z0-9_]*\s*\(')
                    CAMEL = re.compile(r'^[a-z]+[A-Z]')
                    BARE = re.compile(r'^[A-Za-z_][A-Za-z0-9_]*\.?$')
                    NOT_PROSE = re.compile(r'^(@\w|\{@|<[a-zA-Z/!]|---|\||\d|[A-Za-z0-9_]+\.(get|set|is|has|add|remove|parse|write|read)\w*\s*\()')
                    # A description that is ONLY the member's own name ("serialize.")
                    # is a short-main-desc defect, not a capitalisation one, and
                    # there is no safe "capitalise it" fix - it must be rewritten.
                    if (re.match(r'^[a-z]', t0)
                            and not IDENT.match(t0)
                            and not CAMEL.match(t0)
                            and not BARE.match(t0)
                            and not NOT_PROSE.match(t0)):
                        hits.append((k0 + 1, 'lowercase-start', t0))

                # A main description that is ONLY the member's own name carries nothing:
                # "serialize." or "RRWithTarget." restates the declaration and
                # tells a reader no more than the signature does. That is the
                # defect worth reporting, and it needs a REWRITE, not a case fix.
                # A genuine short phrase ("Blocking!") is fine and is not flagged.
                if desc:
                    joined = ' '.join(t for _k, t in desc)
                    words = joined.split()
                    BARE_DESC = re.compile(r'^[A-Za-z_][A-Za-z0-9_]*\s*(?:\(\))?\.?$')
                    if (len(words) <= 2
                            and not re.search(r'\d|\{@', joined)
                            and BARE_DESC.match(joined)):
                        hits.append((desc[0][0] + 1, 'short-main-desc', joined))

                for k in range(i + 1, j):
                    body = lines[k].strip()
                    matched = False
                    for rx, kind in PATTERNS:
                        if rx.match(body):
                            hits.append((k + 1, kind, body))
                            matched = True
                            break
                    if not matched:
                        m = re.match(r'^\*\s*(@param\s+\w+|@return|@throws\s+\S+)\s+(\S.*?)\.?$', body)
                        if m:
                            txt = m.group(2).strip()
                            words = txt.split()
                            # Short is not a defect. A value that carries
                            # information - a range, a bound, a role, a type, a
                            # literal - is correct as written and must be kept.
                            informative = (
                                bool(re.search(r'\d', txt))            # 1-255, 30s, non-negative
                                or bool(re.search(r'\{@', txt))        # {@link ...}
                                or txt.lower().startswith(('non-', 'the name of', 'callback'))
                                or bool(re.search(r'\w+Key$|\w*Key\b', txt))   # SessionKey
                                or bool(re.search(r'\b(?:true|false|null|callback|listener|handler|key|value|name|object|string|array|list|map|int|long|boolean|double|float|char|byte|short|void)\b', txt, re.I))
                                or txt.endswith('!')
                                or len(words) > 2                    # not "one or two words"
                            )
                            if len(words) <= 2 and not informative:
                                hits.append((k + 1, 'short-tag', body))
            i = j
        i += 1
    return hits


def main():
    args = sys.argv[1:]
    if args and args[0] == '--all':
        roots = ['core/java/src', 'router/java/src', 'apps']
        paths = []
        for r in roots:
            for dp, _dn, fn in os.walk(r):
                if '/test' in dp or '/java/test' in dp:
                    continue
                paths += [os.path.join(dp, f) for f in fn if f.endswith('.java')]
    else:
        paths = args
    total = 0
    kinds = {}
    per = {}
    for p in paths:
        h = scan(p)
        if not h:
            continue
        per[p] = len(h)
        total += len(h)
        for _ln, kind, _b in h:
            kinds[kind] = kinds.get(kind, 0) + 1
    print('files with boilerplate: %d   findings: %d' % (len(per), total))
    for k, v in sorted(kinds.items(), key=lambda x: -x[1]):
        print('  %-16s %5d' % (k, v))
    print()
    for p, c in sorted(per.items(), key=lambda x: -x[1])[:40]:
        print('  %-58s %3d' % (p, c))
    if '--verbose' in args:
        print()
        for p in per:
            for ln, kind, b in scan(p):
                print('%s:%d: %s: %s' % (p, ln, kind, b))
    return 1 if total else 0


if __name__ == '__main__':
    sys.exit(main())
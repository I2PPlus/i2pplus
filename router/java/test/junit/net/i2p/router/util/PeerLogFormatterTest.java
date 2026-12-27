package net.i2p.router.util;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>Pins the peer-list layout: the label line with the count in parentheses, the
 * peers on that line when they fit the logging guide's width, otherwise a
 * sub-list of at most sixteen hashes per line, each line opening with the house
 * bullet and no indent spaces, with the "more" tail ending the last entry line
 * rather than opening one. The layout is what the peer selectors emit, so it is
 * tested here rather than at each call site.
 *
 * @since 0.9.72+
 */
public class PeerLogFormatterTest {

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for
     * each one; the class carries no per-test state, only the pure formatting
     * helpers the assertions call.
     *
     * @since 0.9.72+
     */
    public PeerLogFormatterTest() {}

    /**
     * <p>A 32-byte hash filled with the byte {@code n}, so a test can name the peer it expects.
     *
     * @param n the byte to fill every position of the hash with
     * @return a hash of {@code Hash.HASH_LENGTH} bytes, each one {@code n}
     */
    private static Hash hash(int n) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        Arrays.fill(data, (byte) n);
        return new Hash(data);
    }

    /**
     * <p>Builds {@code n} distinct hashes, filled 1 through {@code n}, in order.
     *
     * @param n how many hashes to build
     * @return {@code n} hashes filled 1 through {@code n}, in that order
     */
    private static List<Hash> hashes(int n) {
        List<Hash> rv = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {rv.add(hash(i + 1));}
        return rv;
    }

    /**
     * <p>The 6-character base64 form of {@code hash(n)}, the form the formatter prints.
     *
     * @param n the byte {@code hash(n)} is filled with
     * @return the first 6 characters of that hash's base64 form
     */
    private static String shortHash(int n) {
        return hash(n).toBase64().substring(0, 6);
    }

    /** <p>One peer goes on the label's own line, beside the count it belongs to. */
    @Test
    public void testSingleEntryShape() {
        String s = PeerLogFormatter.peerList(hashes(1), "Excluding", 1);
        assertEquals("\n* Excluding (1): [" + shortHash(1) + ']', s);
    }

    /** <p>A short list shares the label line, one space between hashes. */
    @Test
    public void testEntriesShareOneLine() {
        String s = PeerLogFormatter.peerList(hashes(3), "Matched", 3);
        assertEquals("\n* Matched (3): [" + shortHash(1) + "] [" + shortHash(2) + "] [" + shortHash(3) + ']', s);
    }

    /**
     * <p>The width decides the shape, not a fixed count: seven peers under "Slow or
     * capped" render at 84 characters and stay inline, the eighth puts the line
     * past the logging guide's width and moves the whole list to the bulleted
     * shape. A shorter label fits more peers on the line.
     */
    @Test
    public void testTheWidthDecidesTheShape() {
        String inline = PeerLogFormatter.peerList(hashes(7), "Slow or capped", 7);
        assertEquals(1, splitLines(inline).length);
        assertTrue("not inline: [" + inline + ']', inline.startsWith("\n* Slow or capped (7): ["));
        String bulleted = PeerLogFormatter.peerList(hashes(8), "Slow or capped", 8);
        assertEquals(2, splitLines(bulleted).length);
        assertTrue(bulleted.startsWith("\n* Slow or capped (8):"));
        assertTrue(splitLines(bulleted)[1].startsWith("* ["));
        // The same eight peers under a shorter label still fit on the label line.
        assertEquals(1, splitLines(PeerLogFormatter.peerList(hashes(8), "Good", 8)).length);
    }

    /**
     * <p>Whatever is rendered inline stays inside the logging guide's width, for
     * every label length - the bulleted shape is checked by its own test below,
     * and it holds the same width.
     */
    @Test
    public void testInlineLinesStayInsideTheWidth() {
        String[] labels = {"Good", "Ignoring", "Slow or capped", "Recently rejected"};
        for (String label : labels) {
            for (int n = 1; n <= 12; n++) {
                String[] lines = splitLines(PeerLogFormatter.peerList(hashes(n), label, n));
                if (lines.length > 1) {continue;}
                assertTrue(label + ' ' + n + " peers, over 90 characters: [" + lines[0] + ']',
                           lines[0].length() <= 90);
            }
        }
    }

    /**
     * <p>Every line of the bulleted shape holds the guide's width too. Sixteen
     * hashes to a line was the old rule and it rendered 144 characters - the
     * floodfill row's entry lines measured that wide in the live ring, while the
     * same class capped its inline lines at 90.
     */
    @Test
    public void testEveryEntryLineStaysInsideTheWidth() {
        int[] counts = {16, 17, 32, 33, 50};
        for (int n : counts) {
            String[] lines = splitLines(PeerLogFormatter.peerList(hashes(n), "Good", n));
            for (int i = 1; i < lines.length; i++) {
                assertTrue(n + " peers, line " + i + " runs " + lines[i].length() +
                           " characters: [" + lines[i] + ']', lines[i].length() <= 90);
            }
            assertEquals(n + " peers lost", n, countHashes(String.join("\n", lines)));
        }
    }

    /**
     * <p>The entries are packed as tight as the width allows: an entry line has
     * room for at most one more hash's worth of slack, so a long list costs the
     * fewest lines it can. A fixed count per line leaves a short line whenever
     * the label or the tail is wider than the case it was sized for.
     */
    @Test
    public void testLinesArePackedToTheWidth() {
        String[] lines = splitLines(PeerLogFormatter.peerList(hashes(33), "Good", 33));
        assertTrue("more than 33 peers' worth of lines", lines.length <= 5);
        for (int i = 1; i < lines.length - 1; i++) {
            assertTrue("line " + i + " wrapped early at " + lines[i].length() +
                       " characters: [" + lines[i] + ']', lines[i].length() > 90 - 9);
        }
        assertEquals(33, countHashes(String.join("\n", lines)));
    }

    /**
     * <p>Every entry line opens with the house bullet and no indent spaces, so the
     * block reads as one group under its label and every hash sits at the same
     * column.
     */
    @Test
    public void testEntryLinesAreBulletedNotIndented() {
        String s = PeerLogFormatter.peerList(hashes(20), "Ignoring", 20);
        String[] lines = splitLines(s);
        for (int i = 1; i < lines.length; i++) {
            assertTrue("line " + i + " is not bulleted: [" + lines[i] + ']', lines[i].startsWith("* ["));
            assertFalse("line " + i + " is indented with spaces: [" + lines[i] + ']',
                        lines[i].startsWith(" ") || lines[i].startsWith("\t"));
        }
    }

    /** <p>The colon closes the label, before the count in parentheses. */
    @Test
    public void testLabelLineShape() {
        String s = PeerLogFormatter.peerList(hashes(2), "Tunnel", 2);
        assertEquals("\n* Tunnel (2): [" + shortHash(1) + "] [" + shortHash(2) + ']', s);
    }

    /** <p>A cap names that many peers, then reports the rest as a count on the last entry line. */
    @Test
    public void testCapAddsMoreTail() {
        String s = PeerLogFormatter.peerList(hashes(30), "Ignoring", 30, 16);
        String[] lines = splitLines(s);
        assertTrue(lines[lines.length - 1], lines[lines.length - 1].endsWith("(+14 more)"));
        assertEquals(16, countHashes(s));
        for (int i = 1; i < lines.length; i++) {
            assertTrue("line " + i + " runs " + lines[i].length() + " characters: [" + lines[i] + ']',
                       lines[i].length() <= 90);
        }
    }

    /** <p>A cap that is not reached adds no tail. */
    @Test
    public void testCapNotReachedAddsNoTail() {
        String s = PeerLogFormatter.peerList(hashes(5), "Ignoring", 5, 16);
        assertEquals(1, splitLines(s).length);
        assertFalse(s.contains("more)"));
    }

    /** <p>A cap of exactly eight lands on one entry line with the tail beside it. */
    @Test
    public void testCapOfEight() {
        String s = PeerLogFormatter.peerList(hashes(9), "Ignoring", 9, 8);
        String[] lines = splitLines(s);
        assertEquals(2, lines.length);
        assertEquals(8, countHashes(lines[1]));
        assertTrue(lines[1], lines[1].endsWith("(+1 more)"));
    }

    /** <p>The count in parentheses is the full size, not the number named. */
    @Test
    public void testCapKeepsTheFullCount() {
        String s = PeerLogFormatter.peerList(hashes(30), "Ignoring", 30, 16);
        assertTrue(s.startsWith("\n* Ignoring (30):"));
    }

    /** <p>A cap of zero means no cap. */
    @Test
    public void testZeroCapShowsAll() {
        String s = PeerLogFormatter.peerList(hashes(20), "Good", 20, 0);
        assertFalse(s.contains("more)"));
        assertEquals(20, countHashes(s));
    }

    /** <p>Null peers become a sentence, so a caller can append unconditionally. */
    @Test
    public void testNullPeers() {
        assertEquals("\n* Excluding 0 peers", PeerLogFormatter.peerList(null, "Excluding", 0));
        assertEquals("\n* Tunnel 0 peers", PeerLogFormatter.peerListOrdered(null, "Tunnel", 0));
    }

    /** <p>An empty list becomes a sentence, never a colon with nothing after it. */
    @Test
    public void testEmptyPeers() {
        List<Hash> none = Collections.emptyList();
        assertEquals("\n* Excluding 0 peers", PeerLogFormatter.peerList(none, "Excluding", 0));
        assertEquals("\n* Tunnel 0 peers", PeerLogFormatter.peerListOrdered(none, "Tunnel", 0));
    }

    /** <p>A null entry is skipped, and the rest stay laid out from the label line. */
    @Test
    public void testNullEntrySkipped() {
        List<Hash> peers = hashes(2);
        peers.add(1, null);
        String s = PeerLogFormatter.peerList(peers, "Good", 2);
        assertEquals("\n* Good (2): [" + shortHash(1) + "] [" + shortHash(2) + ']', s);
    }

    /**
     * <p>The exclusion helper states the count as a sentence when there is nothing
     * to name, with no colon and nothing after it.
     */
    @Test
    public void testExcludingEmptyForm() {
        assertEquals("\n* Excluding 0 peers", PeerLogFormatter.excluding(null, 0));
        assertEquals("\n* Excluding 0 peers", PeerLogFormatter.excluding(Collections.<Hash> emptyList(), 0));
        assertEquals("\n* Excluding (1): [" + shortHash(1) + ']', PeerLogFormatter.excluding(hashes(1), 1));
    }

    /**
     * <p>A capped list that still fits the width carries its "more" tail on the
     * same line as the peers it is counting.
     */
    @Test
    public void testTailJoinsAShortInlineList() {
        String s = PeerLogFormatter.peerList(hashes(5), "Slow or capped", 9, 5);
        assertEquals(1, splitLines(s).length);
        assertTrue(s.endsWith("(+4 more)"));
    }

    /**
     * <p>A tail that would push the inline line past the width moves the whole list
     * to the bulleted shape - a wrapped tail under an inline head is neither - and
     * the tail then ends the last entry line rather than opening one of its own.
     */
    @Test
    public void testTailMovesALongListToTheBulletedShape() {
        String s = PeerLogFormatter.peerList(hashes(7), "Slow or capped", 9, 7);
        String[] lines = splitLines(s);
        assertEquals(2, lines.length);
        assertEquals(7, countHashes(lines[1]));
        assertTrue(lines[1], lines[1].endsWith("(+2 more)"));
    }

    /**
     * <p>The ordered variant joins entries with an arrow, for a gateway-to-endpoint
     * list, and a tunnel-sized list sits on the label's own line: three hops
     * over two lines do not read as a path.
     */
    @Test
    public void testOrderedJoinsWithArrow() {
        String s = PeerLogFormatter.peerListOrdered(hashes(3), "Tunnel", 3);
        String want = "\n* Tunnel (3): [" + shortHash(1) + "] -> [" + shortHash(2) + "] -> [" + shortHash(3) + ']';
        assertEquals(want, s);
    }

    /**
     * <p>The inline shape runs to {@link PeerLogFormatter#INLINE_LIMIT} entries, and
     * one past it switches to the bulleted sub-list.
     */
    @Test
    public void testOrderedSwitchesShapeAtTheLimit() {
        String inline = PeerLogFormatter.peerListOrdered(hashes(PeerLogFormatter.INLINE_LIMIT), "Tunnel",
                                                        PeerLogFormatter.INLINE_LIMIT);
        assertEquals(1, splitLines(inline).length);
        assertTrue(inline.startsWith("\n* Tunnel (" + PeerLogFormatter.INLINE_LIMIT + "): ["));
        String bulleted = PeerLogFormatter.peerListOrdered(hashes(PeerLogFormatter.INLINE_LIMIT + 1), "Tunnel",
                                                          PeerLogFormatter.INLINE_LIMIT + 1);
        // Label line, then the hashes bulleted under it - 11 of them, and an entry
        // joined by " -> " is 12 characters, so they need two entry lines.
        String[] lines = splitLines(bulleted);
        assertEquals(3, lines.length);
        assertTrue(bulleted.startsWith("\n* Tunnel (" + (PeerLogFormatter.INLINE_LIMIT + 1) + "):"));
        assertTrue(lines[1].startsWith("* ["));
    }

    /**
     * <p>The ordered variant wraps at the guide's width, and the arrow never starts
     * a line - a line opening on " -&gt; " reads as a continuation of the one above
     * it, which is what the bullet is for.
     */
    @Test
    public void testOrderedWrapsAtTheWidth() {
        String[] lines = splitLines(PeerLogFormatter.peerListOrdered(hashes(17), "Tunnel", 17));
        assertEquals(4, lines.length);
        for (int i = 1; i < lines.length; i++) {
            assertTrue("line " + i + " runs " + lines[i].length() + " characters: [" + lines[i] + ']',
                       lines[i].length() <= 90);
            assertFalse("line " + i + " opens on an arrow: [" + lines[i] + ']',
                        lines[i].substring(2).startsWith("->"));
        }
        assertEquals(17, countHashes(String.join("\n", lines)));
    }

    /** <p>The tally leads with the total, then the reasons on one bullet line. */
    @Test
    public void testReasonsTally() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("unreachable", 5);
        counts.put("no-routerinfo", 2);
        assertEquals("\n* Excluded: 7\n* Unreachable: 5 * No RouterInfo: 2",
                     PeerLogFormatter.reasonsTally(counts));
    }

    /** <p>No reasons render as nothing. */
    @Test
    public void testReasonsTallyEmpty() {
        assertEquals("", PeerLogFormatter.reasonsTally(null));
        assertEquals("", PeerLogFormatter.reasonsTally(Collections.<String, Integer> emptyMap()));
    }

    /** <p>A long tally wraps, so no bullet line runs past the logging guide's width. */
    @Test
    public void testReasonsTallyWraps() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int i = 0; i < 12; i++) {counts.put("reason-number-" + i, i + 1);}
        String[] lines = splitLines(PeerLogFormatter.reasonsTally(counts));
        assertEquals("* Excluded: 78", lines[0]);
        int pairs = 0;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            assertTrue("not a bullet line: [" + line + ']', line.startsWith("* "));
            assertTrue("line over 90 characters: [" + line + ']', line.length() + 2 <= 90);
            pairs += 1 + line.split(" \\* ").length - 1;
        }
        assertEquals(12, pairs);
    }

    /** <p>A reason with no registered label is shown as recorded, so it stays greppable. */
    @Test
    public void testReasonLabelFallback() {
        assertEquals("Unreachable", PeerLogFormatter.reasonLabel("unreachable"));
        assertEquals("No RouterInfo", PeerLogFormatter.reasonLabel("no-routerinfo"));
        assertEquals("some-new-reason", PeerLogFormatter.reasonLabel("some-new-reason"));
    }

    /** <p>Our own hash is never printed - a shared log would carry a permanent identifier for this router. */
    @Test
    public void testOwnHashIsMasked() {
        assertEquals("[Us]", PeerLogFormatter.routerHashTag(hash(1), hash(1)));
        assertEquals(PeerLogFormatter.US, PeerLogFormatter.routerHashTag(hash(1), hash(1)));
    }

    /** <p>Any other router is named by its 6-character base64 form, bracketed so the log viewer links it. */
    @Test
    public void testOtherRouterIsBracketed() {
        assertEquals("[" + shortHash(2) + "]", PeerLogFormatter.routerHashTag(hash(2), hash(1)));
    }

    /** <p>A caller with no context to ask has no mask to apply, and a missing router is named none. */
    @Test
    public void testNoOwnHashAndNoRouter() {
        assertEquals("[" + shortHash(1) + "]", PeerLogFormatter.routerHashTag(hash(1), null));
        assertEquals("[none]", PeerLogFormatter.routerHashTag(null, hash(1)));
        assertEquals("[none]", PeerLogFormatter.routerHashTag(null, null));
    }

    /**
     * <p>The mask is not a length the log linkifier parses as a hash - six
     * characters of base64 for a router, eight of base32 for a lease set - so it
     * stays plain text instead of becoming a broken link.
     */
    @Test
    public void testMaskIsNotLinkified() {
        int inner = PeerLogFormatter.US.length() - 2;
        assertTrue("mask of " + inner + " characters would be linkified", inner != 6 && inner != 8);
    }

    /**
     * <p>The rendered lines, with the leading newline of the block dropped so
     * index 0 is the label line.
     *
     * @param s the rendered block
     * @return one element per emitted line
     */
    private static String[] splitLines(String s) {
        return s.substring(1).split("\n");
    }

    /**
     * <p>No rendering ends in a colon. A label line is only emitted when peers
     * follow it, and the empty case is a sentence.
     */
    @Test
    public void testNoDanglingColon() {
        List<List<Hash>> cases = new ArrayList<>();
        cases.add(null);
        cases.add(Collections.<Hash> emptyList());
        cases.add(Arrays.asList((Hash) null));
        cases.add(hashes(1));
        cases.add(hashes(20));
        int[] counts = {0, 0, 0, 1, 20};
        for (int i = 0; i < cases.size(); i++) {
            Iterable<Hash> peers = cases.get(i);
            int count = counts[i];
            for (String s : new String[] {PeerLogFormatter.peerList(peers, "Selected", count),
                                          PeerLogFormatter.peerList(peers, "Ignoring", count, 16),
                                          PeerLogFormatter.peerListOrdered(peers, "Tunnel", count),
                                          PeerLogFormatter.excluding(peers, count)}) {
                String last = s.substring(s.lastIndexOf('\n') + 1);
                assertFalse("ends in a colon: [" + last + ']', last.endsWith(":"));
            }
        }
    }

    /**
     * <p>Count the bracketed hashes in a rendered block.
     *
     * @param s the rendered block to scan
     * @return how many open brackets it holds, one per bracketed hash
     */
    private static int countHashes(String s) {
        int n = 0;
        for (int i = s.indexOf('['); i >= 0; i = s.indexOf('[', i + 1)) {n++;}
        return n;
    }
}

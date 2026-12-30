package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Unit tests for {@link SSU2Util#skewRow} and {@link SSU2Util#skewWords}, the rows
 * for an SSU2 timestamp this router cannot accept.
 * <p>Three sites reported the same condition three different ways and none of them said
 * what the router did. On a live router they read {@code [SSU] Too skewed (-288027ms) in
 * HolePunch from 145.236.136.110:19290} and {@code Too skewed for relay intro from
 * <peer dump>}: no arrow, the size as a signed raw millisecond count the reader divides
 * by a thousand by hand, and no way to tell a peer whose clock has drifted from one
 * replaying an old handshake, because a behind clock and an ahead clock printed the same
 * digits with a different sign.
 */
public class SSU2SkewRowTest {

    /**
     * <p>Runs the cases; the row is built from the skew and the segments it is handed, so
     * no transport, peer or router is needed.
     */
    public SSU2SkewRowTest() {
    }

    /** <p>The measured live skew: 4m48s, a peer behind our clock. */
    private static final long LIVE_SKEW_MS = -288_027L;

    /** <p>How long an emitted line may run, per the house logging rules. */
    private static final int LINE_LIMIT = 100;

    /**
     * <p>The row carries an arrow and an outcome: the old rows stated a measurement and
     * left the consequence to the reader, and the consequence differs per exchange - a
     * discarded punch is not a discarded relay response.
     */
    @Test
    public void theRowPointsAtWhatTheRouterDoes() {
        String row = SSU2Util.skewRow("Hole punch", "Discarding the punch", LIVE_SKEW_MS,
                                      "Address: 2001:db8::1:12345");
        assertTrue(row, row.startsWith("[SSU] Hole punch clock skew too large -> " +
                                       "Discarding the punch"));
        assertTrue(row, row.contains("* Skew: 4m behind"));
        assertTrue(row, row.contains("* Address: 2001:db8::1:12345"));
        assertEquals("one arrow", 2, row.split("->").length);
    }

    /**
     * <p>The size comes from the house duration formatter, not a millisecond count in
     * parentheses. {@code (-288027ms)} is not a duration a reader can use.
     */
    @Test
    public void theSkewIsADurationNotAMillisecondCount() {
        String row = SSU2Util.skewRow("Relay response", "Discarding the response",
                                      LIVE_SKEW_MS, "Router: [abcdef]");
        assertFalse(row, row.contains("288027"));
        assertFalse(row, row.contains("ms)"));
        assertTrue(SSU2Util.skewWords(12_000L, true),
                   SSU2Util.skewWords(12_000L, true).contains("Skew: 12s behind"));
        assertTrue(SSU2Util.skewWords(3 * 3600_000L, false),
                   SSU2Util.skewWords(3 * 3600_000L, false).contains("Skew: 3h ahead"));
    }

    /**
     * <p>The sign becomes words. A clock four minutes behind and one four minutes ahead
     * are different findings - drift versus a replay - and the old rows distinguished
     * them only by a minus sign inside a parenthetical.
     */
    @Test
    public void theDirectionIsSaidNotSigned() {
        String behind = SSU2Util.skewRow("Hole punch", "Discarding the punch", LIVE_SKEW_MS);
        String ahead = SSU2Util.skewRow("Hole punch", "Discarding the punch", -LIVE_SKEW_MS);
        assertTrue(behind, behind.contains("behind"));
        assertTrue(ahead, ahead.contains("ahead"));
        assertFalse("a signed millisecond count: " + behind, behind.matches(".*-\\d+.*"));
        assertFalse("a signed millisecond count: " + ahead, ahead.matches(".*-\\d+.*"));
    }

    /**
     * <p>No emitted line runs past the column limit once the peer's own labelled form is
     * pasted in - four labelled segments about a 100-character head is exactly where a
     * hand-joined row ran over.
     */
    @Test
    public void noEmittedLineRunsPastTheColumnLimit() {
        String row = SSU2Util.skewRow("Relay introduction", "Discarding the introduction",
                                      LIVE_SKEW_MS,
                                      "Router: [hBwvos] * Address: 198.51.100.7:17616",
                                      "Transport: SSU2 * Direction: Outbound");
        for (String emitted : row.split("\n")) {
            assertTrue("over " + LINE_LIMIT + " (" + emitted.length() + "): " + emitted,
                       emitted.length() <= LINE_LIMIT);
        }
    }

    /**
     * <p>A row with no peer segments is still a row - the skew and the outcome are the
     * finding, and a missing peer must not leave a dangling separator.
     */
    @Test
    public void aRowWithoutPeerSegmentsIsStillComplete() {
        String row = SSU2Util.skewRow("Hole punch", "Discarding the punch", LIVE_SKEW_MS);
        assertEquals("one line: " + row, 1, row.split("\n").length);
        assertTrue(row, row.endsWith("* Skew: 4m behind"));
    }
}

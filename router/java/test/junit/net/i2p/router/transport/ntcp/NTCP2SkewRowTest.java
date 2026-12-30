package net.i2p.router.transport.ntcp;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The row for a handshake timestamp this router cannot accept names the size of the
 * skew as a duration, says what the router did about it, and names the peer under a label.
 * <p>It used to read {@code [NTCP] Excessive clock skew (277000ms) on Inbound:
 * 87.240.240.102:8907 (first message received)} - 58 of these rows on a live router in
 * 9h52m, with a raw millisecond count the reader has to divide by a thousand, no arrow to
 * say what happened next, and the peer reached through the establish state's own
 * {@code toString()}.
 *
 * @since 0.9.72+
 */
public class NTCP2SkewRowTest {

    /** <p>Runs the row-format checks. Everything under test is static. */
    public NTCP2SkewRowTest() {}

    /** <p>House maximum for one emitted log line. */
    private static final int MAX_LINE = 100;

    /** <p>The skew from the live rows - 4.6 minutes, printed as 277000ms. */
    private static final long LIVE_SKEW_MS = 277_000L;

    /** <p>An address in the form the connection renders it. */
    private static final String PEER = "Inbound: 87.240.240.102:8907";

    /**
     * <p>The skew is a duration, never a millisecond count from the epoch arithmetic. A
     * reader at 3am should not have to divide to learn whether the peer is minutes or
     * hours out.
     */
    @Test
    public void theSkewIsADurationNotACount() {
        String row = InboundEstablishState.skewRow("Banning the peer", LIVE_SKEW_MS, true,
                                                   "Peer: [ERERER]");
        assertTrue(row, row.contains("Skew: 4m behind"));
        assertFalse("no raw millisecond count: " + row, row.contains("277000"));
        assertFalse("no unit arithmetic left behind: " + row, row.contains("ms)"));
    }

    /**
     * <p>The arrow points at what the router did. The two places a skew is caught answer
     * differently - one is answered anyway so the peer learns our time, the other bans the
     * peer - and the row says which, so a reader can tell a handshake we tolerated from a
     * peer we put on the banlist.
     */
    @Test
    public void theArrowNamesWhatTheRouterDid() {
        String banned = InboundEstablishState.skewRow("Banning the peer", LIVE_SKEW_MS, true,
                                                      "Peer: [ERERER]");
        assertTrue(banned, banned.startsWith("[NTCP] Inbound handshake clock skew too large -> " +
                                            "Banning the peer"));
        String answered = InboundEstablishState.skewRow("Sending our time anyway",
                                                        LIVE_SKEW_MS, true, PEER);
        assertTrue(answered, answered.contains("-> Sending our time anyway"));
        assertFalse(answered, answered.contains("Banning"));
    }

    /**
     * <p>The direction of the skew is part of the finding. A peer four minutes behind has
     * a drifted clock; one four minutes ahead is set wrong or is replaying an old
     * handshake, and the old row printed the same absolute number for both.
     */
    @Test
    public void theSkewDirectionDistinguishesTheTwoFailures() {
        String behind = InboundEstablishState.skewWords(LIVE_SKEW_MS, true);
        String ahead = InboundEstablishState.skewWords(LIVE_SKEW_MS, false);
        assertTrue(behind, behind.endsWith("behind"));
        assertTrue(ahead, ahead.endsWith("ahead"));
        assertFalse("the two are not the same segment", behind.equals(ahead));
        assertEquals("the size is the same in both",
                     behind.substring(0, behind.length() - " behind".length()),
                     ahead.substring(0, ahead.length() - " ahead".length()));
    }

    /**
     * <p>A sub-minute skew reads in seconds and a multi-hour one in hours - the unit
     * follows the value, so a 12-second skew is not printed as 12000ms and a 3-hour one is
     * not printed as 10800s.
     */
    @Test
    public void theUnitFollowsTheSizeOfTheSkew() {
        assertTrue(InboundEstablishState.skewWords(12_000L, true),
                   InboundEstablishState.skewWords(12_000L, true).contains("Skew: 12s"));
        assertTrue(InboundEstablishState.skewWords(3 * 3600_000L, false),
                   InboundEstablishState.skewWords(3 * 3600_000L, false).contains("Skew: 3h"));
    }

    /**
     * <p>The peer is named under a label, and a truncated hash keeps its brackets so the
     * console linkifier resolves it.
     */
    @Test
    public void thePeerIsNamedUnderALabelAndKeepsItsBrackets() {
        String row = InboundEstablishState.skewRow("Banning the peer", LIVE_SKEW_MS, true,
                                                   "Peer: [ERERER]", "Address: 87.240.240.102:8907");
        assertTrue(row, row.contains("Peer: [ERERER]"));
        assertTrue(row, row.contains("Address: 87.240.240.102:8907"));
    }

    /**
     * <p>Every emitted line stays inside the column, including the widest peer form the
     * call sites can hand over - a v6 address and a hash and an address segment.
     */
    @Test
    public void everyLineFitsTheColumn() {
        String row = InboundEstablishState.skewRow(
                         "Sending our time anyway", 3 * 3600_000L, false,
                         "Inbound: [2001:db8::1]:56972", "Peer: [ERERER]",
                         "Address: 120.79.81.161:56972");
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>No peer segment, no empty segment - a row that ends on a dangling separator
     * reads as a value that failed to print.
     */
    @Test
    public void noPeerWritesNoEmptySegment() {
        String row = InboundEstablishState.skewRow("Banning the peer", LIVE_SKEW_MS, true);
        assertFalse(row, row.endsWith("*"));
        assertTrue(row, row.contains("Skew: 4m behind"));
    }
}

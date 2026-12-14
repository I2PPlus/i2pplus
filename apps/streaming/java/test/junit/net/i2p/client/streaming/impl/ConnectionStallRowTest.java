package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the four liveness-backstop rows: each one names the destination it is
 * about, and none of them runs past the log page.
 *
 * <p>They did not use to. The throttle key behind them was one string for the whole
 * router, so a single stalled stream owned the throttle and every other stream's
 * stall was collapsed into its count. Measured over 115 minutes on a live router:
 * 91 {@code Holding the stream} rows, all of them about one destination, none of
 * them saying which, with {@code (1/30 shown)} counts beside them hiding every
 * other stalled stream in the process. Re-keying the throttle per destination only
 * helps if the row itself identifies the stream it speaks for.
 *
 * @since 0.9.72+
 */
public class ConnectionStallRowTest {

    /** <p>The longest an emitted line may run, per the house logging rules. */
    private static final int MAX_LINE = 100;

    /** <p>The worst-case collapsed-repeats tally the suppressor appends. */
    private static final String TALLY = " (1/1000 shown)";

    /** <p>A destination in the form the log linkifier parses. */
    private static final String PEER = "[nro2cwb7]";

    /**
     * <p>Builds nothing - every row under test is a static of {@link Connection}
     * and its inputs are passed in as arguments.
     */
    public ConnectionStallRowTest() {
    }

    /**
     * <p>The held row is the one that used to name nobody. With a per-destination
     * throttle key it is the only thing that says which stream is being held, so
     * the destination has to be on the first line, where a reader sees it before
     * any of the numbers.
     */
    @Test
    public void heldRowNamesTheStreamItHolds() {
        String row = Connection.stallHeldRow(PEER, 92_000L, 92_000L, 30);
        String first = row.split("\n")[0];
        assertTrue("the destination is on the first line: " + first, first.contains(PEER));
        assertTrue("the outcome follows the arrow: " + first,
                   first.startsWith("Oldest unacked packet stalled -> Holding the stream for "));
    }

    /** <p>The forcing row names the stream it closed and carries the path age. */
    @Test
    public void forcingRowNamesTheStreamItCloses() {
        String row = Connection.stallForcingRow(PEER, 120_000L, 120_000L);
        String first = row.split("\n")[0];
        assertTrue(first.contains(PEER));
        assertTrue(first.contains("Forcing disconnect for " + PEER));
        assertTrue(first.contains("Stalled on this path: "));
    }

    /**
     * <p>A re-anchored path ages from the re-anchor, not from the packet, and the
     * two ages differ: the shorter one is what the decision measured, so both are
     * printed - on a continuation line, never wrapped inside a value.
     */
    @Test
    public void forcingRowSplitsTheAgesOnlyWhenTheyDiffer() {
        assertFalse("one age needs no second line",
                    Connection.stallForcingRow(PEER, 120_000L, 120_000L).contains("\n"));
        String[] lines = Connection.stallForcingRow(PEER, 120_000L, 45_000L).split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[1].startsWith("* Packet unacked for: "));
    }

    /**
     * <p>The silent-peer row is one line, and the duration it names is the window
     * the silence outlasted. The silence itself is not measured: the decision is
     * only that the whole budget ran out, and the two durations used to render
     * identically beside each other on a line of their own. The window is printed
     * as a duration, never as the milliseconds the setting is held in.
     */
    @Test
    public void silentRowIsOneLineNamingTheWindow() {
        String row = Connection.peerSilentRow(PEER, 300_000L);
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
        assertEquals("Peer silent for the full inactivity window (5m) -> " +
                     "Forcing disconnect for " + PEER, row);
        assertFalse("no millisecond dump: " + row, row.contains("300000"));
        assertTrue("10m renders as 10m: " + Connection.peerSilentRow(PEER, 600_000L),
                   Connection.peerSilentRow(PEER, 600_000L).contains("(10m)"));
    }

    /**
     * <p>No rendered line runs past the log page, even with the suppressor's
     * worst-case tally appended to the last one.
     */
    @Test
    public void everyRowFitsTheLogPage() {
        String[] rows = {
            Connection.stallHeldRow(PEER, 3_600_000L, 3_600_000L, 12345),
            Connection.stallForcingRow(PEER, 3_600_000L, 61_000L),
            Connection.peerSilentRow(PEER, 3_600_000L),
        };
        for (String row : rows) {
            String[] lines = (row + TALLY).split("\n");
            for (String line : lines) {
                assertTrue("line runs " + line.length() + " chars: " + line,
                           line.length() <= MAX_LINE);
            }
        }
    }

    /**
     * <p>The held row keeps its three measurements apart: the silence that made the
     * decision, the age of the path, and how deep the unacked hole is.
     */
    @Test
    public void heldRowKeepsTheThreeMeasurementsApart() {
        String row = Connection.stallHeldRow(PEER, 92_000L, 45_000L, 30);
        assertTrue(row.contains("Last received: "));
        assertTrue(row.contains("Stalled on this path: "));
        assertTrue(row.contains("Resends: 30"));
        assertEquals("one line for the finding, two for the numbers", 3, row.split("\n").length);
    }

    /**
     * <p>The hold-spent row is the close the bound produces: the peer never went
     * silent, so it has to read differently from the dead-session forcing row, and
     * the hold length is the number that says how long the wait for a path change
     * ran.
     */
    @Test
    public void holdSpentRowNamesTheHoldItRanOut() {
        String row = Connection.stallHoldSpentRow(PEER, 181_000L, 181_000L, 91_000L);
        String first = row.split("\n")[0];
        assertTrue("the destination is on the first line: " + first, first.contains(PEER));
        assertTrue("the outcome follows the arrow: " + first,
                   first.startsWith("Oldest unacked packet stalled -> Forcing disconnect for "));
        assertTrue(first.contains("Stalled on this path: 3m"));
        assertTrue(row.contains("Held for a live peer: 91s"));
        assertFalse("one age needs no second line: " + row, row.contains("Packet unacked for"));
    }

    /**
     * <p>The hold-spent row is a different finding from the forcing row - a live
     * session on a destination that will not take our data, not a dead one - so it
     * carries the hold beside the path age, and both ages when the path was
     * re-anchored.
     */
    @Test
    public void holdSpentRowSplitsTheAgesOnlyWhenTheyDiffer() {
        String[] lines = Connection.stallHoldSpentRow(PEER, 181_000L, 240_000L,
                                                      91_000L).split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[1].startsWith("* Held for a live peer: "));
        assertTrue(lines[1].contains(" * Packet unacked for: 4m"));
    }

    /** <p>No hold-spent row runs past the log page, tally included. */
    @Test
    public void holdSpentRowFitsTheLogPage() {
        String[] lines = (Connection.stallHoldSpentRow(PEER, 3_600_000L, 61_000L,
                                                       3_600_000L) + TALLY).split("\n");
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }
}

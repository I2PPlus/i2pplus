package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a peer dropped when its first outbound message timed out, and the
 * hold-off that goes with the drop.
 *
 * <p>The row used to end its values line with "Dial again in: 5m". Nothing on the line
 * was being dialled - what is held off is a session with this peer; "again in" read as
 * a countdown measured from now, when the value is the fixed back-off window the
 * establisher had just been told to apply; and the reader could not tell whether the
 * router would try the peer again at all. 43 of these rows landed in a 21-minute window
 * on a live router.
 *
 * @since 0.9.72+
 */
public class PeerStateFirstMessageFailRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A peer summary in the form {@code toShortString()} writes. */
    private static final String PEER =
            "Router: [tfpG1X] * Address: 192.0.2.1:17894 * Transport: SSU2 * Direction: Outbound";

    /** <p>Holds no state; the row is a static that takes its inputs as arguments. */
    public PeerStateFirstMessageFailRowTest() {
    }

    /**
     * <p>The hold-off is the drop's consequence, so it sits on the drop's line beside
     * the words that say what is being held off and for how long.
     */
    @Test
    public void theHoldOffRidesOnTheDropLine() {
        String row = PeerState.firstMessageFailRow(PEER, 5 * 60 * 1000L);
        assertTrue(row, row.startsWith("[SSU] First outbound message timed out -> " +
                                      "Dropping the peer, no session retry for 5m"));
        assertEquals("two rendered lines: " + row, 2, row.split("\n").length);
    }

    /**
     * <p>"Dial" named no session and "again in" read as a measured countdown for what
     * is a fixed window. Neither form survives.
     */
    @Test
    public void noDialAndNoCountdownForm() {
        String row = PeerState.firstMessageFailRow(PEER, 5 * 60 * 1000L);
        assertFalse("no dialling jargon: " + row, row.toLowerCase().contains("dial"));
        assertFalse("not a countdown: " + row, row.contains("again in"));
    }

    /**
     * <p>When nothing holds the retry off - no hash to key the hold-off on, or no
     * establisher - the row says nothing about a retry rather than claiming a window
     * that is not in force.
     */
    @Test
    public void noHoldOffWritesNoRetryClause() {
        String row = PeerState.firstMessageFailRow(PEER, -1);
        assertEquals("[SSU] First outbound message timed out -> Dropping the peer\n* " + PEER,
                     row);
    }

    /**
     * <p>The peer's own summary stays on the continuation line, where the address and
     * form have room, and no rendered line runs past the column.
     */
    @Test
    public void everyLineFitsTheColumn() {
        String row = PeerState.firstMessageFailRow(PEER, 5 * 60 * 1000L);
        String[] lines = row.split("\n");
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
        assertTrue(row, lines[1].contains("192.0.2.1:17894"));
    }
}

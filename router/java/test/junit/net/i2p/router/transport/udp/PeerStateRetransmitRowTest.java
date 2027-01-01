package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a message the peer acknowledged only after a retransmit.
 * <p>The row used to lead with the peer's bracketed hash, put the send count inside the
 * sentence and then hand both measurements to a continuation line of their own, so it
 * spent two rendered lines on a row that fits on one.
 *
 * @since 0.9.72+
 */
public class PeerStateRetransmitRowTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /**
     * <p>Runs the cases. The row is a static of {@link PeerState}, so no peer,
     * transport or router context is needed.
     */
    public PeerStateRetransmitRowTest() {
    }

    /**
     * <p>The measurements ride the head line: one rendered line even with a message
     * that lived long enough to format as hours and a full 16KB message.
     */
    @Test
    public void theMeasurementsRideTheHeadLine() {
        String row = PeerState.ackedAfterRetransmitRow("[abc123]", 3, 7300000L, 16384);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.startsWith("[abc123] -> ACKed after 3 sends"));
        assertTrue(row, row.contains("Lifetime: 2h"));
        assertTrue(row, row.contains("Size: 16384 bytes"));
    }

    /**
     * <p>Every measurement carries its unit, and the sub-second lifetime renders in ms
     * rather than rounding to nothing.
     */
    @Test
    public void everyMeasurementCarriesItsUnit() {
        String row = PeerState.ackedAfterRetransmitRow("[abc123]", 2, 450L, 1200);
        assertTrue(row, row.contains("Lifetime: 450ms"));
        assertTrue(row, row.contains("Size: 1200 bytes"));
    }

    /**
     * <p>The peer leads as its bracketed hash and the finding follows the arrow, so the
     * row names who was slow before it says what was slow about them.
     */
    @Test
    public void thePeerLeadsAndTheArrowPointsAtTheFinding() {
        String row = PeerState.ackedAfterRetransmitRow("[abc123]", 9, 9200L, 99999);
        assertTrue(row, row.startsWith("[abc123] -> ACKed after 9 sends"));
        assertTrue("line runs " + row.length() + " chars: " + row, row.length() <= MAX_LINE);
    }
}

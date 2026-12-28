package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>When an outbound packet asks the peer for an ack right away.
 *
 * <p>The peer cannot see our send window, so we ask for the ack that refills it:
 * below a fixed floor of three unused slots, and below a fifth of the window,
 * rounded up. Each request makes the peer send an ack with no delay, and an ack
 * carries no data, so a threshold that fires while the window still has room buys
 * packets nobody needed. The boundary is what this pins down - the floor, the
 * fraction, and the rounding at window sizes that do not divide evenly.
 *
 * @since 0.9.72+
 */
public class ConnectionAckRequestTest {

    /** <p>Runs the threshold cases; it holds no state. */
    public ConnectionAckRequestTest() {}

    /**
     * <p>Three slots left is the floor, whatever the window: at two the window is
     * close enough to closing that the ack has to be on its way.
     */
    @Test
    public void threeSlotsLeftAlwaysRequestsTheAck() {
        assertTrue(Connection.requestsImmediateAck(2, 16));
        assertTrue(Connection.requestsImmediateAck(2, 4000));
        assertTrue(Connection.requestsImmediateAck(2, 3));
    }

    /**
     * <p>The fraction is a fifth of the window, rounded up, so a window that does
     * not divide evenly still has a defined boundary: 16 slots gives 4, and the
     * packet at 4 unused slots has 12 in flight, which is room enough to wait for
     * the ack the peer sends anyway.
     */
    @Test
    public void theFractionIsAFifthRoundedUp() {
        assertTrue("a 16-slot window stopped asking above 4 unused slots",
                   Connection.requestsImmediateAck(3, 16));
        assertFalse("a 16-slot window asked for an ack with 4 slots still free",
                    Connection.requestsImmediateAck(4, 16));
        // 6 slots: ceil(6/5) is 2, below the floor of 3, so the floor decides
        assertTrue(Connection.requestsImmediateAck(2, 6));
        assertFalse(Connection.requestsImmediateAck(3, 6));
    }

    /**
     * <p>A window with room to spare does not ask. The gap between a fifth and a
     * third is where this used to fire: a 4,000-slot window asked for an ack with
     * 1,333 slots still free, and every one of those requests cost a data-less
     * packet on the way back.
     */
    @Test
    public void aWindowWithRoomToSpareDoesNotAsk() {
        assertFalse("a 4000-slot window asked with 1000 slots still free",
                    Connection.requestsImmediateAck(1000, 4000));
        assertFalse(Connection.requestsImmediateAck(800, 4000));
        assertTrue("a 4000-slot window stopped asking below 800 unused slots",
                   Connection.requestsImmediateAck(799, 4000));
    }

    /**
     * <p>A window that shrank under us is already past the floor: the Tuner can cut
     * the window, or congestion avoidance can, and the slot count goes negative
     * before the send path notices.
     */
    @Test
    public void aShrunkenWindowAsks() {
        assertTrue(Connection.requestsImmediateAck(0, 1));
        assertTrue(Connection.requestsImmediateAck(-1, 16));
    }
}

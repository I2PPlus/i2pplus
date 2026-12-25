package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Checks the lag measurement that decides whether a peer's acknowledgements have
 * fallen so far behind that its bitfield window can no longer track them. An empty
 * ACK bitfield reports no packet at all, and treating that as packet number -1
 * counts every packet sent since the session began, which drops a peer that has
 * simply not acked anything yet.
 */
public class PeerState2UnackedGapTest {

    /**
     * <p>Holds the gap cases - JUnit builds one instance per test method, and the
     * cases read no state from it.
     */
    public PeerState2UnackedGapTest() {
    }

    /**
     * <p>No ACK bit set is not a packet number: the gap is unmeasurable however
     * many packets have been sent, so the sweep leaves the peer alone.
     */
    @Test
    public void testNoAcksIsNotMeasurable() {
        assertEquals(-1, PeerState2.unackedGap(0, -1));
        assertEquals(-1, PeerState2.unackedGap(100000, -1));
    }

    /**
     * <p>With a real ack the gap is the distance to the next packet number we will
     * send - the packet just acked leaves nothing outstanding.
     */
    @Test
    public void testGapFromARealAck() {
        assertEquals(0, PeerState2.unackedGap(100, 100));
        assertEquals(10, PeerState2.unackedGap(110, 100));
    }

    /**
     * <p>A peer that acks a packet number ahead of ours - a far-future number from
     * a corrupted header - gives a negative gap, which fails the drop comparison
     * rather than wrapping into a huge one.
     */
    @Test
    public void testAckAheadOfUsIsNotADrop() {
        assertEquals(-5, PeerState2.unackedGap(100, 105));
        assertTrue("an ack ahead of us must not trip the drop",
                   PeerState2.unackedGap(100, 105) <= PeerState2.BITFIELD_SIZE);
    }

    /**
     * <p>The drop fires one packet past the window the ACK bitfield covers, not at
     * its edge: a lag of exactly the window is still trackable.
     */
    @Test
    public void testDropFiresOnePastTheWindow() {
        int window = PeerState2.BITFIELD_SIZE;
        assertFalse(PeerState2.unackedGap(1000, 1000 - window) > window);
        assertTrue(PeerState2.unackedGap(1000, 1000 - window - 1) > window);
    }
}

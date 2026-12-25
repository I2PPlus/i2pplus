package net.i2p.router.transport.udp;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Checks the MTU ceiling a peer session starts with, taken from the interface
 * it goes out on - including the ordinary case where that interface reports no
 * MTU at all.
 */
public class PeerStateMtuCeilingTest {

    /**
     * <p>Holds the ceiling cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public PeerStateMtuCeilingTest() {
    }

    /**
     * <p>An interface that reports no MTU - the JVM or OS does not expose one, or
     * no interface carries the local address - must not become the ceiling. A
     * session whose ceiling is below the size it starts at can never increase, and
     * setHisMTU() ignores the peer's own MTU for the life of the session, so the
     * session is pinned at the floor.
     */
    @Test
    public void testUnreadableInterfaceFallsBackToTheFamilyMaximum() {
        assertEquals(PeerState.LARGE_MTU, PeerState.largeMTU(0, false));
        assertEquals(PeerState.MAX_IPV6_MTU, PeerState.largeMTU(0, true));
        // a failure reported as a negative, and a reading too small for SSU2 at
        // all, are the same case
        assertEquals(PeerState.LARGE_MTU, PeerState.largeMTU(-1, false));
        assertEquals(PeerState.MAX_IPV6_MTU, PeerState.largeMTU(-1, true));
        assertEquals(PeerState.LARGE_MTU, PeerState.largeMTU(1000, false));
        assertEquals(PeerState.MAX_IPV6_MTU, PeerState.largeMTU(1000, true));
    }

    /**
     * <p>A reading inside the range this transport uses is the ceiling, so a small
     * interface caps the session and a full-size one does not.
     */
    @Test
    public void testReadableInterfaceSetsTheCeiling() {
        assertEquals(PeerState2.MIN_MTU, PeerState.largeMTU(PeerState2.MIN_MTU, false));
        assertEquals(PeerState2.MIN_MTU, PeerState.largeMTU(PeerState2.MIN_MTU, true));
        assertEquals(1400, PeerState.largeMTU(1400, false));
        assertEquals(1400, PeerState.largeMTU(1400, true));
        assertEquals(1484, PeerState.largeMTU(1484, false));
    }

    /**
     * <p>A reading above the largest size this transport sizes its padding and ACK
     * allowances for is taken down to it - a jumbo-frame interface does not make a
     * bigger SSU2 packet correct.
     */
    @Test
    public void testReadingAboveTheFamilyMaximumIsTakenDown() {
        assertEquals(PeerState.LARGE_MTU, PeerState.largeMTU(1500, false));
        assertEquals(PeerState.LARGE_MTU, PeerState.largeMTU(9000, false));
        assertEquals(PeerState.MAX_IPV6_MTU, PeerState.largeMTU(1500, true));
        assertEquals(PeerState.MAX_IPV6_MTU, PeerState.largeMTU(9000, true));
    }

    /**
     * <p>Whatever the reading, the ceiling is at least the smallest size an SSU2
     * session may use, so the session always has room for one minimum packet.
     */
    @Test
    public void testCeilingNeverBelowTheFloor() {
        int[] readings = {Integer.MIN_VALUE, -1, 0, 1, 576, 1279, 1280, 1500,
                          Integer.MAX_VALUE};
        for (int mtu : readings) {
            assertTrue("ceiling " + PeerState.largeMTU(mtu, false) + " for " + mtu,
                       PeerState.largeMTU(mtu, false) >= PeerState2.MIN_MTU);
            assertTrue("ceiling " + PeerState.largeMTU(mtu, true) + " for " + mtu,
                       PeerState.largeMTU(mtu, true) >= PeerState2.MIN_MTU);
        }
    }
}

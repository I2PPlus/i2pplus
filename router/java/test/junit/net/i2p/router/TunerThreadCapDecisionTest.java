package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How large a worker pool may grow for the connections a transport holds.
 *
 * <p>The connection allowance used to be added to the pool's floor, so the ceiling
 * landed below the sizing the transport ships with: the NTCP reader and writer pools
 * start at {@code max(cores / 2, 3)} threads, while floor 2 plus one thread per 64
 * connections is 2 + 200/64 = 5 at NTCP's own 200-connection limit. Measured on a
 * live router all three NTCP pools sat at their floor of 2 threads and the UDP packet
 * handler at its floor too - an idle pass walks a pool to the floor in about a minute,
 * and every growth branch in the demand ladder then returned the floor, so the shipped
 * sizing could not be restored and the upper half of the 2-16 band was unreachable.
 *
 * <p>The helper below is the ceiling those ladders clamp to.
 *
 * @since 0.9.72+
 */
public class TunerThreadCapDecisionTest {

    /**
     * <p>Runs the ceiling cases; the helper under test is static and pure, so the
     * instance holds no state.
     */
    public TunerThreadCapDecisionTest() {
    }

    /** <p>The floor all four fast-cycle pools share, in threads. */
    private static final int MIN = 2;

    /** <p>The band ceiling all four share, in threads. */
    private static final int MAX = 16;

    /** <p>Connections per extra thread the three NTCP pools use. */
    private static final int NTCP_DIVISOR = 64;

    /** <p>Connections per extra thread the UDP packet handler uses. */
    private static final int UDP_DIVISOR = 512;

    /** <p>Threads the NTCP pools ship with on the 24-core development system. */
    private static final int SHIPPED_NTCP = 12;

    /** <p>NTCP's own connection limit, the most connections it can ever hold. */
    private static final int NTCP_CONNECTION_LIMIT = 200;

    /**
     * <p>The live state, and the defect: at NTCP's connection limit the ceiling has to
     * reach the shipped 12 threads, or a pool shrunk to its floor can never be
     * restored. Measured it was 5, so the pools stayed at 2.
     */
    @Test
    public void theCeilingReachesTheShippedSizing() {
        assertEquals(SHIPPED_NTCP + NTCP_CONNECTION_LIMIT / NTCP_DIVISOR,
                     Tuner.peerScaledCap(MIN, MAX, SHIPPED_NTCP, NTCP_CONNECTION_LIMIT,
                                         NTCP_DIVISOR));
        assertTrue("the shipped sizing must stay reachable",
                   Tuner.peerScaledCap(MIN, MAX, SHIPPED_NTCP, NTCP_CONNECTION_LIMIT,
                                       NTCP_DIVISOR) >= SHIPPED_NTCP);
    }

    /**
     * <p>A router that ships at the floor - a slow system, where the transport starts
     * two threads - still scales with connections: the allowance is what bounds growth
     * there, and it is unchanged.
     */
    @Test
    public void aRouterShippingAtTheFloorStillScales() {
        assertEquals(MIN + 512 / NTCP_DIVISOR,
                     Tuner.peerScaledCap(MIN, MAX, MIN, 512, NTCP_DIVISOR));
    }

    /**
     * <p>The allowance still tracks the connections: the UDP handler's one thread per
     * 512 peers gives more room with 2,121 peers reached than with 200.
     */
    @Test
    public void moreConnectionsRaiseTheCeiling() {
        int few = Tuner.peerScaledCap(MIN, MAX, SHIPPED_NTCP, 200, UDP_DIVISOR);
        int many = Tuner.peerScaledCap(MIN, MAX, SHIPPED_NTCP, 2_121, UDP_DIVISOR);
        assertTrue(many + " must exceed " + few, many > few);
        assertEquals(SHIPPED_NTCP + 2_121 / UDP_DIVISOR, many);
    }

    /**
     * <p>No connections means nothing to bound - the transport is not carrying traffic,
     * so the band itself is the ceiling, as before.
     */
    @Test
    public void noConnectionsLeaveTheBandAsTheCeiling() {
        assertEquals(MAX, Tuner.peerScaledCap(MIN, MAX, SHIPPED_NTCP, 0, NTCP_DIVISOR));
        assertEquals(MAX, Tuner.peerScaledCap(MIN, MAX, SHIPPED_NTCP, -1, NTCP_DIVISOR));
    }

    /**
     * <p>A divisor of zero would divide by zero, and a negative one is not a rate:
     * either way there is no scaling to apply, so the band stands.
     */
    @Test
    public void aDivisorThatIsNotARateLeavesTheBandAsTheCeiling() {
        assertEquals(MAX, Tuner.peerScaledCap(MIN, MAX, SHIPPED_NTCP, 1_000, 0));
        assertEquals(MAX, Tuner.peerScaledCap(MIN, MAX, SHIPPED_NTCP, 1_000, -8));
    }

    /**
     * <p>The ceiling stays inside the band however many connections arrive: it cannot
     * pass the band maximum, and a default below the floor cannot pull it under the
     * floor the pool itself enforces.
     */
    @Test
    public void theCeilingStaysInsideTheBand() {
        assertEquals(MAX, Tuner.peerScaledCap(MIN, MAX, SHIPPED_NTCP, 1_000_000, 1));
        assertEquals(MAX, Tuner.peerScaledCap(MIN, MAX, MAX, 1_000_000, 1));
        // a default under the floor cannot pull the ceiling under the floor the pool
        // itself enforces
        assertTrue(Tuner.peerScaledCap(MIN, MAX, 1, 1, NTCP_DIVISOR) >= MIN);
    }
}

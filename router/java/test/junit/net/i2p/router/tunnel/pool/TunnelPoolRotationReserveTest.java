package net.i2p.router.tunnel.pool;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * <p>Pins the rotation reserve: the tunnels a client pool holds above its target so a
 * stalled send has somewhere to move to, scaled by how many of the pool's tunnels are
 * failing and capped by the ceiling in force.
 * <p>A stalled send is moved to another outbound tunnel by
 * {@code OutboundClientMessageOneShotJob}, which refuses to rotate a pool holding
 * fewer than two usable tunnels. A pool held exactly at target therefore has nowhere
 * to go the moment one tunnel loses its session to its local hop, which is how a
 * long-lived client stream dies while its outbound direction still works.
 */
public class TunnelPoolRotationReserveTest {

    /**
     * <p>Tests the rotation reserve a client pool holds above its target.
     */
    public TunnelPoolRotationReserveTest() {
    }

    /**
     * <p>A pool with nothing failing holds no reserve - the headroom costs tunnels and
     * is only worth paying for when tunnels are dying.
     */
    @Test
    public void aHealthyPoolHoldsNoReserve() {
        assertEquals(0, TunnelPool.computeRotationReserve(0, 0, 0, 2));
    }

    /**
     * <p>One failing tunnel is the state in which the pool is one more failure away
     * from having no path to rotate onto, so it earns one tunnel of headroom. Both
     * failure kinds count: a tunnel whose local hop has no session passes every test
     * and carries nothing, and a soft-degraded tunnel passes tests while failing its
     * data-phase sends.
     */
    @Test
    public void oneFailingTunnelHoldsOneTunnelOfHeadroom() {
        assertEquals(1, TunnelPool.computeRotationReserve(0, 1, 0, 2));
        assertEquals(1, TunnelPool.computeRotationReserve(0, 0, 1, 2));
    }

    /**
     * <p>The two failure kinds are counted together, because they remove capacity from
     * the same pool: one tunnel with no session and one soft-degraded tunnel leave a
     * pool of target 3 with one tunnel that can carry a rotated send.
     */
    @Test
    public void theTwoFailureKindsScaleTogether() {
        assertEquals(2, TunnelPool.computeRotationReserve(0, 1, 1, 2));
        assertEquals(2, TunnelPool.computeRotationReserve(0, 2, 0, 2));
        assertEquals(2, TunnelPool.computeRotationReserve(0, 0, 3, 2));
    }

    /**
     * <p>The reserve climbs one tunnel per failing tunnel and then stops, so a pool
     * losing half its tunnels gets the whole ceiling rather than a fixed +1 that would
     * leave it with the same single usable path it had before.
     */
    @Test
    public void theReserveClimbsWithTheFailureCount() {
        assertEquals(1, TunnelPool.computeRotationReserve(0, 1, 0, 3));
        assertEquals(2, TunnelPool.computeRotationReserve(0, 2, 0, 3));
        assertEquals(3, TunnelPool.computeRotationReserve(0, 3, 0, 3));
        assertEquals(3, TunnelPool.computeRotationReserve(0, 5, 0, 3));
    }

    /**
     * <p>The spare demanded by sustained build timeouts is the floor of the reserve,
     * not an addition to it. Both signals describe the same "keep headroom" need, and
     * stacking them would double the pool every time both fire at once.
     */
    @Test
    public void theBuildTimeoutSpareIsAFloorNotAnAddition() {
        assertEquals(2, TunnelPool.computeRotationReserve(2, 0, 0, 3));
        assertEquals(2, TunnelPool.computeRotationReserve(2, 1, 0, 3));
        assertEquals(3, TunnelPool.computeRotationReserve(2, 3, 3, 3));
    }

    /**
     * <p>The ceiling caps the reserve whatever the failure evidence, including at zero,
     * which is how the Tuner turns the headroom off without a second code path.
     */
    @Test
    public void theCeilingCapsTheReserve() {
        assertEquals(1, TunnelPool.computeRotationReserve(2, 3, 3, 1));
        assertEquals(0, TunnelPool.computeRotationReserve(2, 3, 3, 0));
        assertEquals(3, TunnelPool.computeRotationReserve(0, 4, 4, 3));
    }

    /**
     * <p>Negative inputs are treated as zero: the reserve is a count of tunnels and
     * cannot go below the configured target because of a counter read as -1.
     */
    @Test
    public void negativeInputsAreClampedToZero() {
        assertEquals(0, TunnelPool.computeRotationReserve(-1, -1, -1, 2));
        assertEquals(0, TunnelPool.computeRotationReserve(0, 0, 0, -1));
    }

    /**
     * <p>The shipped ceiling is the middle of the band the Tuner may walk, so the
     * parameter is not pinned at a bound on a router that has never measured anything.
     */
    @Test
    public void theShippedCeilingSitsInsideTheTunerBand() {
        assertEquals(2, TunnelPool.ROTATION_RESERVE_CEILING_DEFAULT);
        assertEquals(3, TunnelPool.ROTATION_RESERVE_CEILING_MAX);
        assertEquals(TunnelPool.ROTATION_RESERVE_CEILING_DEFAULT,
                     TunnelPool.getRotationReserveCeiling());
    }

    /**
     * <p>The setter clamps to {@code [0, ROTATION_RESERVE_CEILING_MAX]}: a ceiling
     * below zero would ask a pool to hold fewer tunnels than it is configured for, and
     * one above the maximum is a footprint no measurement supports.
     */
    @Test
    public void theCeilingSetterClampsItsInput() {
        try {
            TunnelPool.setRotationReserveCeiling(9);
            assertEquals(TunnelPool.ROTATION_RESERVE_CEILING_MAX,
                         TunnelPool.getRotationReserveCeiling());
            TunnelPool.setRotationReserveCeiling(-4);
            assertEquals(0, TunnelPool.getRotationReserveCeiling());
            TunnelPool.setRotationReserveCeiling(1);
            assertEquals(1, TunnelPool.getRotationReserveCeiling());
        } finally {
            TunnelPool.setRotationReserveCeiling(TunnelPool.ROTATION_RESERVE_CEILING_DEFAULT);
        }
    }
}

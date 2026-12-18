package net.i2p.router;

import static org.junit.Assert.*;

import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import net.i2p.router.tunnel.pool.TunnelPool;

/**
 * <p>Pins the {@code tunnel.pool.rotationReserve} Tuner parameter: that it is
 * registered, that its band and observed stat agree with the pool code it drives, and
 * that writing its value reaches {@link TunnelPool}.
 * <p>The band and the stat are declared on both sides of a package boundary - the
 * ceiling lives in {@code TunnelPool}, the ladder that walks it lives here - and
 * nothing but this test keeps them the same. A drifted ceiling constant would leave
 * the Tuner walking to a bound the pool then clamps away, which reads on the tuning
 * page as a parameter that moves and does nothing.
 */
public class TunerRotationReserveParamTest {

    /** <p>The parameter key under test. */
    private static final String PARAM = "tunnel.pool.rotationReserve";

    /** <p>The tuner built once against an isolated context. */
    private static Tuner _tuner;

    /**
     * <p>Builds the tuner. It reads each parameter's runtime value from a context, so
     * without one every case here is skipped rather than passed.
     */
    @BeforeClass
    public static void setUp() {
        RouterContext ctx = RouterTestHelper.newContext();
        Assume.assumeTrue("No RouterContext available", ctx != null);
        try {
            _tuner = new Tuner(ctx);
        } catch (RuntimeException re) {
            Assume.assumeNoException("Tuner unavailable in this context", re);
        }
        Assume.assumeNotNull(_tuner);
    }

    /**
     * <p>Tests the rotation-reserve parameter's registration and band.
     */
    public TunerRotationReserveParamTest() {
    }

    /**
     * <p>Snapshot for one parameter key.
     *
     * @param name the registered parameter key
     * @return the snapshot, null when that key is not registered
     */
    private static Tuner.ParamSnapshot snapshot(String name) {
        for (Tuner.ParamSnapshot snap : _tuner.getSnapshots()) {
            if (snap.name.equals(name))
                return snap;
        }
        return null;
    }

    /**
     * <p>A parameter class that is never registered promises tuning that never
     * happens and leaves the reserve at its code default for the life of the router.
     */
    @Test
    public void theParameterIsRegistered() {
        assertNotNull(PARAM + " is not registered", snapshot(PARAM));
    }

    /**
     * <p>The band is the pool's own ceiling ladder: the shipped default in the middle,
     * one step of headroom below it and one above, so the parameter is not pinned at a
     * bound on a router that has measured nothing.
     */
    @Test
    public void theBandMatchesThePoolCeilingLadder() {
        Tuner.ParamSnapshot snap = snapshot(PARAM);
        assertEquals(TunnelPool.ROTATION_RESERVE_CEILING_DEFAULT, snap.defaultValue);
        assertEquals(TunnelPool.ROTATION_RESERVE_CEILING_MAX, snap.max);
        assertTrue("floor " + snap.min + " must leave some reserve to tune", snap.min >= 1);
        assertTrue("default " + snap.defaultValue + " sits at the floor",
                   snap.defaultValue > snap.min);
        assertEquals(1, snap.step);
    }

    /**
     * <p>The signal it watches is the count of tunnels a pool holds with no transport
     * session to their local hop - the condition that leaves a pool with tunnels it
     * cannot send on. Named through the pool's constant so a rename on either side
     * fails here instead of leaving the parameter reading a stat that does not exist.
     */
    @Test
    public void itWatchesTheLostSessionCount() {
        assertEquals(TunnelPool.ZOMBIE_STAT_USABLE, snapshot(PARAM).observedStat);
    }

    /**
     * <p>Writing the tuned value reaches the pool code. The ceiling is router-wide
     * static state, so the value is restored before the case returns.
     */
    @Test
    public void applyingAValueReachesThePool() {
        int saved = TunnelPool.getRotationReserveCeiling();
        try {
            TunnelPool.setRotationReserveCeiling(0);
            assertEquals(0, TunnelPool.getRotationReserveCeiling());
            TunnelPool.setRotationReserveCeiling(TunnelPool.ROTATION_RESERVE_CEILING_MAX);
            assertEquals(TunnelPool.ROTATION_RESERVE_CEILING_MAX,
                         TunnelPool.getRotationReserveCeiling());
        } finally {
            TunnelPool.setRotationReserveCeiling(saved);
        }
    }

    /**
     * <p>A router whose pools routinely hold a tunnel with no session to its local hop
     * climbs one step. The live reading that motivated the threshold is 0.29 - the
     * pool behind an IRC proxy holding a dead tunnel on roughly every fourth health
     * pass while the rest of the router's pools hold none.
     */
    @Test
    public void deadSlotsClimbTheCeiling() {
        assertEquals(3, Tuner.computeRotationReserveTarget(2, 1, 3, 0.29d, 0.7d,
                                                           false, false));
        assertEquals(2, Tuner.computeRotationReserveTarget(1, 1, 3, 1.5d, 0.7d,
                                                           false, false));
    }

    /**
     * <p>Almost no dead slots and builds landing: the headroom is not earning its
     * cost, so it steps back down toward the floor.
     */
    @Test
    public void aHealthyRouterGivesTheHeadroomBack() {
        assertEquals(1, Tuner.computeRotationReserveTarget(2, 1, 3, 0.0d, 0.95d,
                                                           false, false));
        assertEquals(2, Tuner.computeRotationReserveTarget(3, 1, 3, 0.01d, 0.95d,
                                                           false, false));
    }

    /**
     * <p>Between the two thresholds nothing moves. A router with a few dead tunnels
     * is one failure away from having no path to rotate onto, and a router with none
     * yet is not paying for headroom it cannot measure - a ladder that walked on
     * either reading would oscillate on the noise of a single health pass.
     */
    @Test
    public void theBandBetweenTheThresholdsHoldsTheCeiling() {
        assertEquals(2, Tuner.computeRotationReserveTarget(2, 1, 3, 0.1d, 0.95d,
                                                           false, false));
        assertEquals(2, Tuner.computeRotationReserveTarget(2, 1, 3, 0.2d, 0.5d,
                                                           false, false));
    }

    /**
     * <p>Weak builds do not cut the ceiling. The headroom is what a router failing
     * its builds needs most, and the reserve is scaled by that pool's own failures,
     * so cutting the ceiling during a build storm removes the only spare path.
     */
    @Test
    public void weakBuildsNeverCutTheCeiling() {
        assertEquals(2, Tuner.computeRotationReserveTarget(2, 1, 3, 0.0d, 0.5d,
                                                           false, false));
        assertEquals(2, Tuner.computeRotationReserveTarget(2, 1, 3, 0.0d, Double.NaN,
                                                           false, false));
    }

    /**
     * <p>No events in the stat window is no evidence, not a healthy reading: the
     * ceiling stands rather than stepping down on a router that has measured nothing.
     */
    @Test
    public void noEvidenceDoesNotMoveTheCeiling() {
        assertEquals(2, Tuner.computeRotationReserveTarget(2, 1, 3, Double.NaN, 0.95d,
                                                           false, false));
    }

    /**
     * <p>A short heap gives the headroom back before anything else does - every
     * reserve tunnel is one this router builds, keeps alive and offers as transit -
     * and a job queue running behind stops it climbing, because a build the router
     * cannot dispatch in time is a tunnel it did not get.
     */
    @Test
    public void pressureDecidesBeforeTheTunnelEvidence() {
        assertEquals(1, Tuner.computeRotationReserveTarget(2, 1, 3, 0.9d, 0.5d,
                                                           false, true));
        assertEquals(2, Tuner.computeRotationReserveTarget(2, 1, 3, 0.9d, 0.5d,
                                                           true, false));
    }

    /**
     * <p>The result never leaves the parameter's band, so a ladder that keeps seeing
     * the same reading cannot walk the ceiling past what the console offers to edit.
     */
    @Test
    public void theCeilingStaysInsideTheBand() {
        assertEquals(3, Tuner.computeRotationReserveTarget(3, 1, 3, 0.9d, 0.5d,
                                                           false, false));
        assertEquals(1, Tuner.computeRotationReserveTarget(1, 1, 3, 0.0d, 0.95d,
                                                           false, false));
        assertEquals(1, Tuner.computeRotationReserveTarget(1, 1, 3, 0.0d, 0.95d,
                                                           false, true));
    }
}

package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.util.SystemVersion;

import net.i2p.router.tunnel.pool.BuildExecutor;

/**
 * <p>The bounds the Tuner may move the pool-backoff pair inside.
 *
 * <p>Each Tuner parameter hill-climbs against its own stat inside its own
 * {@code [min, max]} range, so nothing notices when a value reaches a bound and
 * stays there. Measured on a live router, 92 of 143 parameters sat pinned at one
 * bound or the other, and the two that govern how a pool recovers from failed
 * builds were pinned in the punishing direction: {@code tunnel.pool.failureThreshold}
 * at its floor of 3 and {@code tunnel.pool.backoffMs} at its ceiling of 30s.
 * Three consecutive build timeouts then parked a client pool for half a minute,
 * which is what an eepget download showed as five attempts transferring nothing
 * between each partial transfer.
 *
 * <p>A bound is a decision, so it is pinned here rather than left as a literal
 * in a constructor. Each assertion names the quantity the bound is measured
 * against, so moving one means moving the reasoning with it.
 *
 * @since 0.9.72+
 */
public class TunerTunnelStabilityBoundsTest {

    /**
     * <p>JUnit creates one instance per test method; every value under test is a
     * static bound, so the instance carries no state.
     */
    public TunerTunnelStabilityBoundsTest() {
    }

    /** <p>The build reply budget the shipped config gives a build, in ms. */
    private static final int BUILD_ROUND_MS = 15_000;

    /**
     * <p>The least tolerance the Tuner may give a pool is the tolerance the code
     * ships with. The ladder walks the threshold down on weak builds, and a pool
     * that cannot build is the one that needs the tolerance - walking it below
     * the shipped default makes a build storm park pools sooner than the code
     * that detects the storm intended.
     */
    @Test
    public void thresholdFloorIsTheShippedDefault() {
        assertEquals("the Tuner cannot make a pool less tolerant than the code default",
                     5, Tuner.POOL_FAILURE_THRESHOLD_FLOOR);
    }

    /**
     * <p>A pool may be cooled for at most one build round. Cooling longer than it
     * takes to dispatch a build, reach the first hop and collect a reply skips a
     * round the pool could have tried, so the cooldown stops being cooling and
     * becomes an absence.
     */
    @Test
    public void backoffCeilingIsOneBuildRound() {
        assertTrue("the cooldown must not exceed one build round",
                   Tuner.POOL_BACKOFF_CEILING_MS <= BUILD_ROUND_MS);
        assertTrue("and it must still be able to cool longer than the shipped default",
                   Tuner.POOL_BACKOFF_CEILING_MS > 12_000);
    }

    /**
     * <p>Both bounds have to survive the setter that applies them. A Tuner bound
     * outside {@link BuildExecutor}'s own clamp is a bound on paper: the setter
     * silently moves the value back inside its range and the Tuner keeps
     * reporting the value it asked for.
     */
    @Test
    public void boundsSurviveTheSetterThatAppliesThem() {
        // The setter clamps to 1-20 and 1000-60000; read the effect back rather
        // than restating those numbers.
        BuildExecutor.setPoolFailureThreshold(Tuner.POOL_FAILURE_THRESHOLD_FLOOR);
        assertEquals("the threshold floor is inside the setter's clamp",
                     Tuner.POOL_FAILURE_THRESHOLD_FLOOR, BuildExecutor.getPoolFailureThreshold());
        BuildExecutor.setPoolFailureThreshold(Tuner.POOL_FAILURE_THRESHOLD_CEILING);
        assertEquals("and so is its ceiling",
                     Tuner.POOL_FAILURE_THRESHOLD_CEILING, BuildExecutor.getPoolFailureThreshold());

        BuildExecutor.setPoolBackoffMs(Tuner.POOL_BACKOFF_CEILING_MS);
        assertEquals("the backoff ceiling is inside the setter's clamp",
                     (long) Tuner.POOL_BACKOFF_CEILING_MS, BuildExecutor.getPoolBackoffMs());

        // leave the executor where the shipped defaults put it
        BuildExecutor.setPoolFailureThreshold(5);
        BuildExecutor.setPoolBackoffMs(12_000L);
    }

    /**
     * <p>The build queue may never be narrowed below the point where a burst of
     * replacement builds queues behind other pools. A build reply arrives in
     * milliseconds on a healthy path, so the cap costs latency rather than
     * protecting capacity, and the ladder walked it to the old floor of 16 on a
     * router carrying 1,498 tunnels.
     */
    @Test
    public void buildQueueFloorCoversABurstOfPools() {
        assertTrue("the queue must be wide enough for a router's own pools",
                   Tuner.MAX_CONCURRENT_BUILDS_FLOOR >= 64);
        // and the ceiling leaves the ladder somewhere to climb from the floor
        assertEquals(Tuner.MAX_CONCURRENT_BUILDS_FLOOR * 2, Tuner.MAX_CONCURRENT_BUILDS_CEILING);
    }

    /**
     * <p>A Tuner bound outside {@link BuildExecutor}'s own clamp is a bound on
     * paper: the setter moves the value back inside its range while the Tuner
     * keeps reporting the value it asked for.
     */
    @Test
    public void buildQueueBoundsSurviveTheSetter() {
        BuildExecutor.setMaxConcurrentBuilds(Tuner.MAX_CONCURRENT_BUILDS_FLOOR);
        assertEquals(Tuner.MAX_CONCURRENT_BUILDS_FLOOR, BuildExecutor.getMaxConcurrentBuilds());
        BuildExecutor.setMaxConcurrentBuilds(Tuner.MAX_CONCURRENT_BUILDS_CEILING);
        assertEquals(Tuner.MAX_CONCURRENT_BUILDS_CEILING, BuildExecutor.getMaxConcurrentBuilds());

        // leave the executor where the shipped default puts it
        BuildExecutor.setMaxConcurrentBuilds(Math.max(SystemVersion.getCores() * 4, 32));
    }

    /**
     * <p>The floor the Tuner holds a retransmit ceiling at is the higher of the
     * router-average RTT with headroom and the slowest peer's own estimate, so
     * the slow tail wins on a router whose average is fast, and the average still
     * governs when no peer is slow.
     */
    @Test
    public void rtoCeilingFloorTakesTheHigherOfAverageAndTail() {
        assertEquals("a 117ms average must not park the ceiling under a 6s peer",
                     6000, Tuner.rtoCeilingFloorMs(117, 6000));
        assertEquals(1500, Tuner.rtoCeilingFloorMs(1000, 900));
    }

    /**
     * <p>A stat with no events reads as NaN and a peer set with no RTT samples
     * reports 0. Neither is evidence that the ceiling may sit at zero, so an
     * unusable input contributes nothing instead of pulling the floor down.
     */
    @Test
    public void unusableRtoInputsContributeNothing() {
        assertEquals(0, Tuner.rtoCeilingFloorMs(Double.NaN, Double.NaN));
        assertEquals(0, Tuner.rtoCeilingFloorMs(Double.NaN, 0));
        assertEquals(1500, Tuner.rtoCeilingFloorMs(1000, Double.NaN));
        assertEquals(1500, Tuner.rtoCeilingFloorMs(1000, -5));
    }

    /**
     * <p>A band whose floor is above its ceiling is reset to the code defaults by
     * {@code refreshRanges()}, which throws away whatever the Tuner had settled
     * on, so every band here has to be a band.
     */
    @Test
    public void eachBandIsABand() {
        assertTrue(Tuner.POOL_FAILURE_THRESHOLD_FLOOR < Tuner.POOL_FAILURE_THRESHOLD_CEILING);
        assertTrue(Tuner.POOL_BACKOFF_CEILING_MS > 1000);
        assertTrue(Tuner.MAX_CONCURRENT_BUILDS_FLOOR < Tuner.MAX_CONCURRENT_BUILDS_CEILING);
    }
}

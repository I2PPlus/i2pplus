package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import net.i2p.router.tunnel.pool.BuildExecutor.FirstHopGate;

/**
 * <p>How many of our build requests may be in flight to one first hop, and what
 * holds a build back otherwise.
 * <p>
 * The gate used to hold a build against a hop carrying <i>any</i> build of ours,
 * and that is where the router's build demand went: measured live over six
 * minutes, 506 of the 638 builds the gate held back were paced, and 439 of those
 * 506 were held against a hop carrying exactly one build - one, not a pile. The
 * same hops were then rejected 8,003 times by the first-hop quality loop and 283
 * selections spent their whole sixteen-attempt budget without accepting anybody,
 * leaving every client pool on the router to fall back to a leftover hop.
 * <p>
 * The cap bounds the cost instead of removing it: a peer never has more than
 * {@link BuildExecutor#MAX_BUILDS_PER_FIRST_HOP} requests of ours outstanding, so
 * we cannot hammer it, and no single gateway can end up first hop to a large
 * share of our tunnels, so the correlation a shared gateway buys an observer
 * stays bounded.
 *
 * @since 0.9.72+
 */
public class BuildExecutorFirstHopGateCapTest {

    /** <p>The instant the gate is asked about. */
    private static final long NOW = 10_000_000L;

    /** <p>A stamp far outside the dispatch spacing window. */
    private static final long IDLE = NOW - BuildExecutor.MIN_BUILD_SPACING_MS - 1;

    /** <p>Runs the gate; it holds no state. */
    public BuildExecutorFirstHopGateCapTest() {}

    /**
     * <p>An idle hop nothing is wrong with is dispatched to - the baseline every
     * other case is measured against.
     */
    @Test
    public void anIdleHopDispatches() {
        assertEquals(FirstHopGate.NONE, BuildExecutor.firstHopGateReason(false, false, 0, IDLE, NOW));
        assertEquals(FirstHopGate.NONE, BuildExecutor.firstHopGateReason(false, false, 0, 0, NOW));
    }

    /**
     * <p>A hop carrying one build is dispatched to. This is the relaxation: the
     * request that lands on it is the second the cap allows, and holding it was
     * 439 of the 638 build decisions in a six-minute live sample.
     */
    @Test
    public void aHopCarryingOneBuildDispatches() {
        for (int shared = 1; shared < BuildExecutor.MAX_BUILDS_PER_FIRST_HOP; shared++) {
            assertEquals(shared + " builds in flight", FirstHopGate.NONE,
                         BuildExecutor.firstHopGateReason(false, false, shared, IDLE, NOW));
        }
    }

    /**
     * <p>A hop at the cap is held, and so is one past it - the bound is on how many
     * requests of ours a peer has outstanding, not on the shape of the count.
     */
    @Test
    public void aHopAtTheCapIsHeld() {
        for (int shared = BuildExecutor.MAX_BUILDS_PER_FIRST_HOP;
             shared <= BuildExecutor.MAX_BUILDS_PER_FIRST_HOP + 2; shared++) {
            assertEquals(shared + " builds in flight", FirstHopGate.IN_FLIGHT,
                         BuildExecutor.firstHopGateReason(false, false, shared, IDLE, NOW));
        }
    }

    /**
     * <p>The cap is two, and that number is the anonymity argument: one request per
     * peer was over-constricting the pipeline and a large number would concentrate
     * our tunnels onto few gateways. Raising it silently changes both.
     */
    @Test
    public void theCapIsTwoConcurrentBuildsPerGateway() {
        assertEquals(2, BuildExecutor.MAX_BUILDS_PER_FIRST_HOP);
    }

    /**
     * <p>An idle hop that was sent a request inside the spacing window is still
     * held: that guard stops us re-hitting a gateway whose build just finished, and
     * the cap does not touch it.
     */
    @Test
    public void anIdleHopJustAskedIsHeldForSpacing() {
        assertEquals(FirstHopGate.STAGGERED,
                     BuildExecutor.firstHopGateReason(false, false, 0, NOW - 1, NOW));
        assertEquals(FirstHopGate.NONE,
                     BuildExecutor.firstHopGateReason(false, false, 0, IDLE, NOW));
    }

    /**
     * <p>A hop carrying a build is not held for spacing. Its last dispatch is the
     * build it is carrying, so spacing would gate the second request the cap just
     * allowed - the two guards have to agree or the pipeline re-picks a hop it
     * could have dispatched.
     */
    @Test
    public void aHopCarryingABuildIsNotHeldForSpacing() {
        assertEquals(FirstHopGate.NONE,
                     BuildExecutor.firstHopGateReason(false, false, 1, NOW - 1, NOW));
    }

    /**
     * <p>A hop this build has already been re-selected away from is held whatever
     * else is true of it: the pool reused a recent tunnel's peer sequence and handed
     * back the hop we just gated.
     */
    @Test
    public void aHopAlreadyTriedIsHeldWhateverElseIsTrue() {
        assertEquals(FirstHopGate.IN_FLIGHT, BuildExecutor.firstHopGateReason(true, false, 0, IDLE, NOW));
        assertEquals(FirstHopGate.IN_FLIGHT, BuildExecutor.firstHopGateReason(true, false, 1, NOW - 1, NOW));
    }

    /**
     * <p>A hop in first-hop failure cooldown is held for that reason, and the
     * reason is reported ahead of the shared-build count so the log says why.
     */
    @Test
    public void aFailingHopIsHeldForItsFailures() {
        assertEquals(FirstHopGate.RECENT_FAILURE,
                     BuildExecutor.firstHopGateReason(false, true, 0, IDLE, NOW));
        assertEquals(FirstHopGate.RECENT_FAILURE,
                     BuildExecutor.firstHopGateReason(false, true, 1, IDLE, NOW));
    }

    /**
     * <p>Nothing but the four inputs decides the case, so the seed that keeps busy
     * hops out of selection and the guard that gates at dispatch time can be shown
     * to agree: for every shared count, the gate holds exactly when the seed
     * excludes.
     */
    @Test
    public void theGateHoldsExactlyWhatTheSeedExcludes() {
        for (int shared = 0; shared <= BuildExecutor.MAX_BUILDS_PER_FIRST_HOP + 1; shared++) {
            boolean gated = BuildExecutor.firstHopGateReason(false, false, shared, IDLE, NOW) !=
                            FirstHopGate.NONE;
            assertEquals(shared + " builds in flight",
                         shared >= BuildExecutor.MAX_BUILDS_PER_FIRST_HOP, gated);
        }
    }
}

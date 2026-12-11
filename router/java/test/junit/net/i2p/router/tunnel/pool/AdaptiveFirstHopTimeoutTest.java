package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>The first-hop timeout the build controller picks from the recent first-hop
 * success rate.
 * <p>
 * The step is a control loop: a first hop that answers gets a shorter wait for
 * its reply, one that does not gets a longer one. What the loop does not do is
 * publish a value outside its own bounds. The configured base is not inside
 * those bounds - {@code i2p.tunnel.build.firstHopTimeout} is a Tuner parameter,
 * and a live router was found running it at 20,000 ms against a 15,000 ms
 * ceiling - so the clamp has to be part of the step, not a pass over the field
 * afterwards. The old code wrote the base to the field, stepped it, then
 * clamped it, and the field is read by the build dispatch on another thread.
 * <p>
 * All cases are pure arithmetic on a static helper: no router needed.
 */
public class AdaptiveFirstHopTimeoutTest {

    /** <p>Runs the step and clamp cases. */
    public AdaptiveFirstHopTimeoutTest() {}

    /**
     * <p>A first hop answering more than 85% of the time earns two seconds back.
     */
    @Test
    public void testHighSuccessShortensTheWait() {
        assertEquals(8000L, BuildExecutor.nextFirstHopTimeout(10000L, 0.90));
        assertEquals(9000L, BuildExecutor.nextFirstHopTimeout(11000L, 0.86));
    }

    /**
     * <p>70-85% leaves the configured timeout alone - good enough to keep, not good
     * enough to cut.
     */
    @Test
    public void testMidHighSuccessHoldsAtBase() {
        assertEquals(12000L, BuildExecutor.nextFirstHopTimeout(12000L, 0.85));
        assertEquals(12000L, BuildExecutor.nextFirstHopTimeout(12000L, 0.75));
    }

    /**
     * <p>50-70% adds two seconds.
     */
    @Test
    public void testMidSuccessAddsTwoSeconds() {
        assertEquals(14000L, BuildExecutor.nextFirstHopTimeout(12000L, 0.70));
        assertEquals(14000L, BuildExecutor.nextFirstHopTimeout(12000L, 0.55));
    }

    /**
     * <p>Half or fewer answered: three seconds, the widest allowance.
     */
    @Test
    public void testLowSuccessAddsThreeSeconds() {
        assertEquals(15000L, BuildExecutor.nextFirstHopTimeout(12000L, 0.50));
        assertEquals(14000L, BuildExecutor.nextFirstHopTimeout(11000L, 0.10));
    }

    /**
     * <p>A base above the ceiling comes back inside it - the case the field-stepping
     * version published to the build dispatch before the clamp ran.
     */
    @Test
    public void testTunedBaseAboveTheCeilingIsClamped() {
        assertEquals(BuildExecutor.MAX_ADAPTIVE_FIRST_HOP_MS,
                     BuildExecutor.nextFirstHopTimeout(20000L, 0.90));
        assertEquals(BuildExecutor.MAX_ADAPTIVE_FIRST_HOP_MS,
                     BuildExecutor.nextFirstHopTimeout(20000L, 0.40));
    }

    /**
     * <p>A base below the floor comes back inside it, even on the shortening step
     * that would otherwise push it further down.
     */
    @Test
    public void testBaseBelowTheFloorIsClamped() {
        assertEquals(BuildExecutor.MIN_ADAPTIVE_FIRST_HOP_MS,
                     BuildExecutor.nextFirstHopTimeout(5000L, 0.95));
        assertEquals(BuildExecutor.MIN_ADAPTIVE_FIRST_HOP_MS,
                     BuildExecutor.nextFirstHopTimeout(9000L, 0.90));
    }

    /**
     * <p>Every band edge is exclusive at the top: a rate sitting exactly on an edge
     * falls to the slower band below it.
     */
    @Test
    public void testBandEdgesFallToTheSlowerBand() {
        assertEquals(12000L, BuildExecutor.nextFirstHopTimeout(12000L, 0.85));
        assertEquals(14000L, BuildExecutor.nextFirstHopTimeout(12000L, 0.70));
        assertEquals(14000L, BuildExecutor.nextFirstHopTimeout(11000L, 0.50));
    }
}

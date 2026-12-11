package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>The band the first-hop timeout is kept inside.
 * <p>
 * Three places read this number: the Tuner's parameter, the executor's adaptive
 * step, and the dispatch that waits for the first hop. The first two used to
 * declare their own bounds - the Tuner tuned 5,000 ms to 20,000 ms while the
 * executor clamped to 8,000 ms to 15,000 ms - so the tuner spent its entire
 * range inside a band it could not reach, and the value it wrote to
 * autotune.config read as a setting that was never in force. All three now take
 * the band from {@link BuildRequestor}.
 *
 * @since 0.9.72+
 */
public class FirstHopTimeoutBandTest {

    /** <p>Runs the first-hop timeout band decisions; it holds no state. */
    public FirstHopTimeoutBandTest() {
    }

    /** <p>A request above the band lands on its ceiling. */
    @Test
    public void aboveTheBandIsClampedToTheCeiling() {
        assertEquals(BuildRequestor.MAX_FIRST_HOP_TIMEOUT_MS, BuildRequestor.clampFirstHopTimeout(20000));
    }

    /** <p>A request below the band lands on its floor. */
    @Test
    public void belowTheBandIsClampedToTheFloor() {
        assertEquals(BuildRequestor.MIN_FIRST_HOP_TIMEOUT_MS, BuildRequestor.clampFirstHopTimeout(5000));
    }

    /** <p>A request inside the band is left alone. */
    @Test
    public void insideTheBandIsUntouched() {
        assertEquals(12000, BuildRequestor.clampFirstHopTimeout(12000));
    }

    /**
     * <p>A negative value means "nothing tuned yet", and clearing the override
     * depends on it surviving the clamp.
     */
    @Test
    public void theUnsetSentinelSurvivesTheClamp() {
        assertEquals(-1, BuildRequestor.clampFirstHopTimeout(-1));
    }

    /**
     * <p>The Tuner's bounds and the executor's adaptive bounds are the same pair of
     * numbers, so a value the tuner can reach is a value the executor will use.
     */
    @Test
    public void tunerAndExecutorShareOneBand() {
        assertEquals((long) BuildRequestor.MIN_FIRST_HOP_TIMEOUT_MS, BuildExecutor.MIN_ADAPTIVE_FIRST_HOP_MS);
        assertEquals((long) BuildRequestor.MAX_FIRST_HOP_TIMEOUT_MS, BuildExecutor.MAX_ADAPTIVE_FIRST_HOP_MS);
    }

    /**
     * <p>The adaptive step cannot leave the band either, from either side: a base
     * above the ceiling with a first hop that answers, and a base below the
     * floor with a first hop that does not.
     */
    @Test
    public void theAdaptiveStepStaysInsideTheBand() {
        assertEquals(BuildExecutor.MAX_ADAPTIVE_FIRST_HOP_MS, BuildExecutor.nextFirstHopTimeout(20000, 0.9));
        assertEquals(BuildExecutor.MIN_ADAPTIVE_FIRST_HOP_MS, BuildExecutor.nextFirstHopTimeout(5000, 0.1));
    }

    /**
     * <p>A Tuner override outside the band is clamped when it is set, so the
     * dispatch reads a number that is actually in force.
     */
    @Test
    public void aTunerOverrideIsClampedWhenSet() {
        try {
            BuildRequestor.setFirstHopTimeout(20000);
            assertEquals(BuildRequestor.MAX_FIRST_HOP_TIMEOUT_MS, BuildRequestor.getFirstHopTimeout(null));
            BuildRequestor.setFirstHopTimeout(5000);
            assertEquals(BuildRequestor.MIN_FIRST_HOP_TIMEOUT_MS, BuildRequestor.getFirstHopTimeout(null));
        } finally {
            // Back to "nothing tuned yet", the state a router is in before the
            // Tuner's first pass and the state the rest of the suite expects.
            BuildRequestor.setFirstHopTimeout(-1);
        }
    }
}

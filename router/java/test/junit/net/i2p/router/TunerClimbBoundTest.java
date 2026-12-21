package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>How high one climb cycle may take the streaming window ceiling.
 *
 * <p>The dead-band is switched off below the factory default - a ceiling parked
 * under the value the router ships with has nothing to overshoot - but the move
 * that switch authorises is the ordinary clean-path climb, four steps. Measured
 * on a live router at a 512 message recovery floor with a 1,024 default and a
 * 512 step, that lands at 2,560: the ceiling passes the value it was authorised
 * to reach by three steps, and because the global maximum is the <em>floor</em>
 * of every stream's own ceiling, the overshoot is 1,536 messages of unacknowledged
 * data per stream that nothing asked for.
 *
 * <p>Above the default the heap ladder owns the height and nothing is capped.
 *
 * @since 0.9.72+
 */
public class TunerClimbBoundTest {

    /** <p>Runs the climb-bound cases; it holds no state. */
    public TunerClimbBoundTest() {}

    /** <p>The recovery floor the live ceiling was parked at, messages. */
    private static final int FLOOR = 512;

    /** <p>The factory default of the same parameter, messages. */
    private static final int DEFAULT = 1024;

    /** <p>The tuning step the parameter ships with, messages. */
    private static final int STEP = 512;

    /** <p>The parameter's upper bound, messages. */
    private static final int MAX = 8192;

    /** <p>The byte-weighted loss the live router was reading, 16.1 % - dead-band. */
    private static final double LIVE_LOSS = 0.161d;

    /** <p>Heap use with room to climb, percent. */
    private static final double CLEAN_HEAP = 29.6d;

    /** <p>No gateway congestion, ms. */
    private static final long NO_CONGESTION = 1_760L;

    /**
     * <p>The measured case: recovering from the floor on a dead-band loss signal
     * stops at the default. The old behaviour was 2,560 in one cycle, which is
     * what the four-step clean-path climb always did - it was simply never reached
     * from the floor before, because the dead-band held the ceiling in place.
     */
    @Test
    public void aRecoveryClimbStopsAtTheDefault() {
        assertEquals(DEFAULT,
                     Tuner.computeStreamingMaxWindowTarget(FLOOR, FLOOR, MAX, STEP, DEFAULT,
                                                           NO_CONGESTION, LIVE_LOSS,
                                                           CLEAN_HEAP));
        assertEquals(DEFAULT, Tuner.climbUpperBound(MAX, DEFAULT, FLOOR, LIVE_LOSS));
    }

    /**
     * <p>A clean loss signal is different evidence: the path is not resending, so
     * the ceiling may run past the default toward its maximum on heap headroom
     * alone, exactly as it did before the dead-band was made one-sided.
     */
    @Test
    public void aCleanPathStillClimbsPastTheDefault() {
        assertEquals(FLOOR + STEP * 4,
                     Tuner.computeStreamingMaxWindowTarget(FLOOR, FLOOR, MAX, STEP, DEFAULT,
                                                           NO_CONGESTION, 0.05d, CLEAN_HEAP));
        assertEquals(MAX, Tuner.climbUpperBound(MAX, DEFAULT, FLOOR, 0.05d));
        // the climb band boundary is inclusive, so 10% is still a clean path
        assertEquals(MAX, Tuner.climbUpperBound(MAX, DEFAULT, FLOOR, 0.10d));
    }

    /**
     * <p>Above the default nothing is capped. A ceiling the Tuner raised on its own
     * is bounded by the heap ladder and the parameter's maximum, not by the shipped
     * value - capping it there would strand a router that had legitimately grown.
     */
    @Test
    public void aboveTheDefaultNothingIsCapped() {
        assertEquals(MAX, Tuner.climbUpperBound(MAX, DEFAULT, DEFAULT, LIVE_LOSS));
        assertEquals(MAX, Tuner.climbUpperBound(MAX, DEFAULT, 4_000, LIVE_LOSS));
        assertEquals(4_096,
                     Tuner.computeStreamingMaxWindowTarget(4_000, FLOOR, 4_096, STEP, DEFAULT,
                                                           NO_CONGESTION, LIVE_LOSS,
                                                           CLEAN_HEAP));
    }

    /**
     * <p>An unmeasured loss rate is not clean evidence, so below the default the
     * recovery climb is bounded at the default like any other reading. The
     * direction gate holds on NaN before this is reached; the bound is what keeps
     * the helper honest when it is called directly.
     */
    @Test
    public void anUnmeasuredLossRateIsNotCleanEvidence() {
        assertEquals(DEFAULT, Tuner.climbUpperBound(MAX, DEFAULT, FLOOR, Double.NaN));
        assertEquals(DEFAULT,
                     Tuner.computeStreamingMaxWindowTarget(FLOOR, FLOOR, MAX, STEP, DEFAULT,
                                                           NO_CONGESTION, Double.NaN,
                                                           CLEAN_HEAP));
    }

    /**
     * <p>The bound never sits below the current value, so a climb cannot be a
     * shrink in disguise however the parameters are arranged - a default below the
     * current ceiling (a parameter healed down after a config change, say) must not
     * pull a working ceiling back through it.
     */
    @Test
    public void theBoundNeverSitsBelowTheCurrentValue() {
        assertTrue(Tuner.climbUpperBound(MAX, 256, 4_096, LIVE_LOSS) >= 4_096);
        assertTrue(Tuner.climbUpperBound(MAX, 256, 256, LIVE_LOSS) >= 256);
        // and a recovery climb from under a raised default still moves at all
        assertTrue(Tuner.climbUpperBound(MAX, DEFAULT, FLOOR, LIVE_LOSS) > FLOOR);
    }

    /**
     * <p>Two cycles from the floor: the first lands exactly on the default, and the
     * second is no longer a recovery climb, so the heap ladder owns it. This is the
     * sequence the live router runs at 16.1 % loss - the ceiling leaves 512, reaches
     * 1,024, and the direction gate then holds it there.
     */
    @Test
    public void theCeilingWalksToTheDefaultAndStopsBeingARecoveryClimb() {
        int first = Tuner.computeStreamingMaxWindowTarget(FLOOR, FLOOR, MAX, STEP, DEFAULT,
                                                          NO_CONGESTION, LIVE_LOSS, CLEAN_HEAP);
        assertEquals(DEFAULT, first);
        assertEquals(MAX, Tuner.climbUpperBound(MAX, DEFAULT, first, LIVE_LOSS));
        assertTrue(Tuner.isClimbSignal(LIVE_LOSS, FLOOR, DEFAULT));
        assertTrue("at the default the one-sided band no longer applies",
                   !Tuner.isClimbSignal(LIVE_LOSS, DEFAULT, DEFAULT));
    }
}

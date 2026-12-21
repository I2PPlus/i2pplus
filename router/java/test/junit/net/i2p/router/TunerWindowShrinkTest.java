package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.function.IntUnaryOperator;

import org.junit.Test;

/**
 * <p>How fast the streaming window ceiling leaves a maximum it has outgrown.
 * <p>The ceiling climbs four steps per clean cycle and used to fall by half a step
 * per hard-signal cycle, so it reached its maximum eight times faster than it could
 * leave it. Measured on a live router: byte-weighted loss crossed the 20% threshold
 * at 31% and the ceiling moved 8192 -&gt; 7936 -&gt; 7680 in two decisions 100s
 * apart, one step per closed stat window, which is 256 messages a decision against a
 * ceiling of 8,192. Undoing one strong-headroom climb (2,048 messages) needed eight
 * of those windows, thirteen minutes of a transfer the cap was too large for.
 * <p>The shrink is now a quarter of the distance to the recovery floor, never less
 * than the old half-step, so the ceiling leaves a stale maximum at a rate that
 * matches how it got there and still eases into the floor it may not pass.
 *
 * @see Tuner#streamingWindowShrink(int, int, int)
 * @since 0.9.72+
 */
public class TunerWindowShrinkTest {

    /** <p>Runs the shrink-schedule cases; it holds no state. */
    public TunerWindowShrinkTest() {}

    /** <p>The live router's numbers: an 8192 ceiling, a 512 step, a 512 floor. */
    private static final int CEILING = 8192;
    private static final int STEP = 512;
    private static final int FLOOR = 512;

    /** <p>The rule as it was: half a step, whatever the distance left to go. */
    private static final IntUnaryOperator FIXED = v -> Math.max(1, STEP) / 2;

    /** <p>The shipped rule, at the shipped step. */
    private static final IntUnaryOperator PROPORTIONAL = v -> Tuner.streamingWindowShrink(v, FLOOR, STEP);

    /**
     * <p>Decisions to walk from {@code from} down to {@code to} under one shrink
     * rule, counting the clamp at the recovery floor.
     */
    private static int decisionsTo(int from, int to, IntUnaryOperator shrinkAt) {
        int value = from;
        int decisions = 0;
        while (value > to && decisions < 1000) {
            value = Math.max(FLOOR, value - shrinkAt.applyAsInt(value));
            decisions++;
        }
        return decisions;
    }

    /**
     * <p>A stale maximum is left in a few decisions, not a few dozen: from the
     * measured 8192 the shipped rule reaches the factory default in ten windows
     * where the fixed half-step needed twenty-eight, and its first decision moves
     * 1,920 messages rather than 256.
     */
    @Test
    public void aStaleMaximumIsLeftInAFewDecisions() {
        assertEquals(1920, Tuner.streamingWindowShrink(CEILING, FLOOR, STEP));
        assertEquals(10, decisionsTo(CEILING, 1024, PROPORTIONAL));
        assertEquals(28, decisionsTo(CEILING, 1024, FIXED));
    }

    /**
     * <p>The distance to go sets the move, so the schedule eases: each decision is
     * no larger than the one before it until the half-step floor of the rule takes
     * over, and the walk stops exactly at the recovery floor rather than overshooting
     * it.
     */
    @Test
    public void theShrinkEasesAsItApproachesTheFloor() {
        int value = CEILING;
        int previous = Integer.MAX_VALUE;
        while (value > FLOOR) {
            int shrink = Tuner.streamingWindowShrink(value, FLOOR, STEP);
            assertTrue("shrink grew at " + value + ": " + shrink + " > " + previous,
                       shrink <= previous);
            assertTrue("shrink below the half-step floor at " + value,
                       shrink >= FIXED.applyAsInt(value));
            previous = shrink;
            value = Math.max(FLOOR, value - shrink);
        }
        assertEquals(FLOOR, value);
    }

    /**
     * <p>Near the floor the rule is what it used to be: half a step, so a ceiling
     * already near where it belongs is not moved by a proportion of a distance that
     * is almost nothing.
     */
    @Test
    public void nearTheFloorTheShrinkIsTheOldHalfStep() {
        assertEquals(FIXED.applyAsInt(0), Tuner.streamingWindowShrink(FLOOR + 100, FLOOR, STEP));
        assertEquals(FIXED.applyAsInt(0), Tuner.streamingWindowShrink(FLOOR, FLOOR, STEP));
        // The same shape one step above the floor, at the smaller step the factory
        // default uses: a quarter of 384 is 96, still over the 64 half step.
        assertEquals(96, Tuner.streamingWindowShrink(640, 256, 128));
    }

    /** <p>A ceiling at or under its floor has no distance to go, and no negative move. */
    @Test
    public void aCeilingBelowItsFloorMovesNoFurtherThanTheHalfStep() {
        assertEquals(0, Tuner.streamingWindowShrink(FLOOR, FLOOR, 0));
        assertEquals(FIXED.applyAsInt(0), Tuner.streamingWindowShrink(1, FLOOR, STEP));
    }

    /**
     * <p>The step sizes a climb, not a retreat: a shrink is not capped by the climb
     * step, so even a one-message step leaves a stale maximum at the same rate.
     */
    @Test
    public void theStepDoesNotCapAShrink() {
        assertEquals(1920, Tuner.streamingWindowShrink(CEILING, FLOOR, 1));
        assertEquals(0, Tuner.streamingWindowShrink(FLOOR + 3, FLOOR, 0));
    }
}

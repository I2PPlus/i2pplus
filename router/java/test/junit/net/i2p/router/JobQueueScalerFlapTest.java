package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;

import org.junit.Test;

/**
 * <p>A scale-down that undoes the scale-up before it, rather than answering a
 * change in the queue.
 *
 * <p>The dwell already refuses a scale-down for two cooldowns after a scale-up,
 * so the pair the churn count is about is the one that clears the dwell and lands
 * anyway: the queue went quiet again on a signal that had nothing to do with the
 * runners that were added. The window has to sit past the dwell or the counter
 * can never fire, and a counter that can never fire reads as a healthy router.
 *
 * @since 0.9.72+
 */
public class JobQueueScalerFlapTest {

    /** <p>ms of the scale-up these cases measure back from. */
    private static final long SCALE_UP_AT = 1_000_000L;

    /** <p>Cooldown length these cases express the window in. */
    private static final long COOLDOWN = 10_000L;

    /**
     * <p>Runs the cases; it holds no state.
     */
    public JobQueueScalerFlapTest() {
    }

    /**
     * <p>Reads one of the scaler's private window constants, so the relationship
     * between the dwell and the flap window can be pinned rather than assumed.
     *
     * @param name the field to read
     * @return its value as a long
     * @throws Exception if the field is missing or not readable
     */
    private static long constant(String name) throws Exception {
        Field f = JobQueueScaler.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.getLong(null);
    }

    /**
     * <p>Inside the window it is an undo; at the window and past it, it is not.
     */
    @Test
    public void undoInsideTheWindowOnly() {
        long window = 6 * COOLDOWN;
        assertTrue("a scale-down just inside the window is an undo",
                   JobQueueScaler.flapped(SCALE_UP_AT, true, SCALE_UP_AT + window - 1, window));
        assertFalse("at the window it is a response, not an undo",
                    JobQueueScaler.flapped(SCALE_UP_AT, true, SCALE_UP_AT + window, window));
        assertFalse("past the window the queue has had its chance to move",
                    JobQueueScaler.flapped(SCALE_UP_AT, true, SCALE_UP_AT + window + 1, window));
    }

    /**
     * <p>Only a scale-up can be undone. A scale-down following a scale-down is the
     * scaler converging on the floor, and a scale-down with no scale event at all
     * has nothing to undo.
     */
    @Test
    public void onlyAScaleUpIsUndone() {
        long window = 6 * COOLDOWN;
        assertFalse("the previous event removed runners",
                    JobQueueScaler.flapped(SCALE_UP_AT, false, SCALE_UP_AT + 1, window));
        assertFalse("no scale event has happened yet",
                    JobQueueScaler.flapped(0, false, SCALE_UP_AT, window));
    }

    /**
     * <p>A zero window disables the count rather than making every scale-down an
     * undo, which is what a comparison against a window of zero would otherwise
     * report.
     */
    @Test
    public void zeroWindowCountsNothing() {
        assertFalse(JobQueueScaler.flapped(SCALE_UP_AT, true, SCALE_UP_AT + 1, 0));
    }

    /**
     * <p>The window has to start past the dwell. A scale-up and a scale-down inside
     * the dwell never both happen, so a window that ended before the dwell did
     * would count nothing on any router and the stat would read clean forever.
     *
     * @throws Exception if either constant is missing
     */
    @Test
    public void windowStartsPastTheDwellItIsBoundedBy() throws Exception {
        long dwell = constant("DWELL_AFTER_SCALE_UP_COOLDOWNS");
        long window = constant("FLAP_WINDOW_COOLDOWNS");
        assertTrue("the flap window must be wider than the dwell, was " + window +
                   " cooldowns against a dwell of " + dwell,
                   window > dwell);
        assertEquals("the window is three times the dwell", dwell * 3, window);
    }

    /**
     * <p>The congestion ceiling has to sit below the smallest step an uncongested
     * router takes, or bounding the step would change nothing, and it still has
     * to add a runner, or congestion would be a veto under another name.
     */
    @Test
    public void congestionCeilingIsBelowTheSmallestStep() {
        int uncapped = JobQueueScaler.scaleUpStep(0, 100, false, 0, 0, false, 0, false);
        int capped = JobQueueScaler.scaleUpStep(0, 100, false, 0, 0, false, 0, true);
        assertTrue("the ceiling must be below the smallest uncapped step of " + uncapped +
                   ", was " + capped, capped < uncapped);
        assertTrue("the ceiling still adds a runner", capped >= 1);
    }
}

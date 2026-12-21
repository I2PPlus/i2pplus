package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Stepping a window ceiling nobody reaches back toward what streams run.
 *
 * <p>The binding gate refuses a loss-driven shrink when no stream is anywhere near
 * the ceiling, and that refusal is the only thing left holding the value: nothing in
 * the Tuner moves the ceiling down for any other reason, and the heap ladder only
 * ever climbs. Measured on a live router after that gate landed, the ceiling held
 * 1,794 messages across 26 consecutive signal windows - 1.75 times the factory
 * default and 22.8 times the widest window any stream ran, 78.7 messages - with a
 * shrink refused in every one of those windows. The value is not inert at the router
 * level either: it is the floor of every stream's own ceiling, so it also disables
 * the per-stream bandwidth adaptation of any stream whose own product is smaller.
 *
 * <p>The decay is the counterpart of the gate. It steps one tuning step a window
 * toward a bound made of the factory default, four times the widest measured window,
 * and the pipe's bandwidth-delay product - so it can recover a ceiling an old episode
 * walked down without ever cutting into headroom a stream has demonstrably used.
 *
 * @since 0.9.72+
 */
public class TunerCeilingDecayTest {

    /** <p>Runs the decay cases; it holds no state. */
    public TunerCeilingDecayTest() {}

    /** <p>The ceiling the live router was parked at, messages. */
    private static final int LIVE_CEILING = 1794;

    /** <p>The widest window measured on that router, messages. */
    private static final double LIVE_PEAK = 78.7d;

    /** <p>The factory default the live router ships with, messages. */
    private static final int DEFAULT_MSGS = 1024;

    /** <p>The tuning step the parameter ships with, messages. */
    private static final int STEP = 512;

    /** <p>The lower bound the parameter ships with, messages. */
    private static final int MIN = 64;

    /** <p>The upper bound the parameter ships with, messages. */
    private static final int MAX = 8192;

    /** <p>No pipe to honour - the helper's unmeasured answer. */
    private static final int NO_PIPE = -1;

    /**
     * <p>The live case, end to end: 1,794 messages with a 78.7 message peak steps one
     * step a window and stops at the default. Two windows of travel, then it holds -
     * the ceiling is never taken below the shipped value by this path, whatever the
     * peak says.
     */
    @Test
    public void theLiveCeilingWalksToTheDefaultAndStops() {
        int first = Tuner.ceilingDecayTarget(LIVE_CEILING, DEFAULT_MSGS, MIN, STEP,
                                             LIVE_PEAK, NO_PIPE);
        assertEquals(1282, first);
        int second = Tuner.ceilingDecayTarget(first, DEFAULT_MSGS, MIN, STEP,
                                              LIVE_PEAK, NO_PIPE);
        assertEquals(DEFAULT_MSGS, second);
        assertEquals(DEFAULT_MSGS,
                     Tuner.ceilingDecayTarget(DEFAULT_MSGS, DEFAULT_MSGS, MIN, STEP,
                                              LIVE_PEAK, NO_PIPE));
        // and the peak is nowhere near the ceiling it started under - 22.8 times away
        assertTrue(LIVE_CEILING > 22 * LIVE_PEAK);
    }

    /**
     * <p>A ceiling already below the default is left alone. Below the shipped value
     * the one-sided dead-band owns the recovery and climbs toward the default; a
     * decay that pulled the same value further down would be the two paths fighting
     * over one number.
     */
    @Test
    public void aCeilingUnderTheDefaultIsNotTouched() {
        assertEquals(512, Tuner.ceilingDecayTarget(512, DEFAULT_MSGS, MIN, STEP,
                                                   LIVE_PEAK, NO_PIPE));
        assertEquals(MIN, Tuner.ceilingDecayTarget(MIN, DEFAULT_MSGS, MIN, STEP,
                                                   LIVE_PEAK, NO_PIPE));
        // a wide peak does not lift a low ceiling either - this path only ever steps
        // down or holds
        assertEquals(512, Tuner.ceilingDecayTarget(512, DEFAULT_MSGS, MIN, STEP,
                                                   4000.0d, NO_PIPE));
    }

    /**
     * <p>The bound is four times the widest window, not the default, when streams
     * genuinely run wide. A router whose streams held 500 messages keeps headroom
     * above 2,000 rather than being walked down to a shipped constant it has already
     * outgrown.
     */
    @Test
    public void aWidePeakKeepsItsHeadroom() {
        // 4 x 500 = 2,000 is the floor, and one step from 2,200 lands on it exactly
        assertEquals(2000, Tuner.ceilingDecayTarget(2200, DEFAULT_MSGS, MIN, STEP,
                                                    500.0d, NO_PIPE));
        // already at the bound, so nothing moves
        assertEquals(2000, Tuner.ceilingDecayTarget(2000, DEFAULT_MSGS, MIN, STEP,
                                                    500.0d, NO_PIPE));
        // and the bound beats the default, not the other way round
        assertTrue(Tuner.ceilingDecayTarget(2200, DEFAULT_MSGS, MIN, STEP, 500.0d, NO_PIPE) >
                   DEFAULT_MSGS);
    }

    /**
     * <p>The decay cannot undo the pipe. The bandwidth-delay product is a third floor
     * under the decay, so a step that would put the ceiling under what the network is
     * already carrying is not taken - the same priority the bandwidth-delay floor
     * asserts against a loss shrink.
     */
    @Test
    public void theDecayNeverUndercutsThePipe() {
        // pipe wants 3,000, ceiling is 2,500: the decay holds it where it is
        assertEquals(2500, Tuner.ceilingDecayTarget(2500, DEFAULT_MSGS, MIN, STEP,
                                                    LIVE_PEAK, 3000));
        // pipe wants 1,500: the decay walks down to the pipe and stops, not past it
        assertEquals(1500, Tuner.ceilingDecayTarget(1794, DEFAULT_MSGS, MIN, STEP,
                                                    LIVE_PEAK, 1500));
    }

    /**
     * <p>An unmeasured peak raises no floor. The peak is the only evidence the decay
     * has that the ceiling is unreached, and reading a NaN as zero would let a router
     * that has closed no stream in this window decay toward nothing. The default stays
     * the bound.
     */
    @Test
    public void anUnmeasuredPeakLowersNothing() {
        assertEquals(1282, Tuner.ceilingDecayTarget(LIVE_CEILING, DEFAULT_MSGS, MIN, STEP,
                                                    Double.NaN, NO_PIPE));
        // a zero peak is the same non-evidence
        assertEquals(1282, Tuner.ceilingDecayTarget(LIVE_CEILING, DEFAULT_MSGS, MIN, STEP,
                                                    0.0d, NO_PIPE));
    }

    /**
     * <p>One step per signal window, the ladder every other move in this parameter
     * takes. From the parameter's maximum to the default is 14 windows - 14 minutes -
     * so a ceiling left high by an old episode comes back inside a session, and a
     * decay that started on a single quiet minute still cannot outrun the heap gate.
     */
    @Test
    public void theDecayTakesOneStepAWindow() {
        int at = MAX;
        int windows = 0;
        while (at > DEFAULT_MSGS && windows < 40) {
            at = Tuner.ceilingDecayTarget(at, DEFAULT_MSGS, MIN, STEP, LIVE_PEAK, NO_PIPE);
            windows++;
        }
        assertEquals(DEFAULT_MSGS, at);
        assertEquals(14, windows);
        // one window of travel, never more
        assertTrue(LIVE_CEILING - Tuner.ceilingDecayTarget(LIVE_CEILING, DEFAULT_MSGS, MIN,
                                                           STEP, LIVE_PEAK, NO_PIPE) <= STEP);
    }

    /**
     * <p>The debounce is six windows, the same shape the two directions use. The peak
     * comes from a small-sample stat - {@code stream.con.windowSizeAtCongestion}
     * carried 7 events in a measured minute - so one quiet window is not evidence that
     * nothing reaches the ceiling.
     */
    @Test
    public void theDecayWaitsForSixWindows() {
        assertEquals(6, Tuner.CEILING_DECAY_CONFIRM_WINDOWS);
        assertTrue(Tuner.CEILING_DECAY_CONFIRM_WINDOWS > Tuner.CEILING_CONFIRM_WINDOWS);
        // and the multiple it keeps is four times the widest window, not the ceiling
        // itself - a ceiling is headroom, not a reading of demand
        assertEquals(4, Tuner.CEILING_DECAY_PEAK_MULT);
    }

    /**
     * <p>The row names the two numbers that decided the move, with units on both, and
     * records the loss reading as refused rather than as the driver. A reader at 3am
     * has to be able to tell this apart from a shrink, and the only difference between
     * them is that one of them looked at what the streams were doing.
     */
    @Test
    public void theRowNamesWhatDecided() {
        String row = Tuner.ceilingDecayReason(LIVE_CEILING, LIVE_PEAK, 0.65d, 6);
        assertTrue(row, row.startsWith("Decay (no stream reaches the ceiling)"));
        assertTrue(row, row.contains("Ceiling: 1794 messages"));
        assertTrue(row, row.contains("Peak window: 78 messages"));
        assertTrue(row, row.contains("Loss refused: 65%"));
        assertTrue(row, row.contains("Unreached: 6 of 6 windows"));
        // an unmeasured peak prints a word, never a cast zero
        assertTrue(Tuner.ceilingDecayReason(LIVE_CEILING, Double.NaN, 0.65d, 6)
                   .contains("Peak window: unmeasured"));
        // an unmeasured loss rate is simply not claimed
        String noloss = Tuner.ceilingDecayReason(LIVE_CEILING, LIVE_PEAK, Double.NaN, 6);
        assertTrue(noloss, !noloss.contains("Loss refused"));
    }
}

package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Whether a window ceiling is the thing actually constraining a stream.
 *
 * <p>A ceiling is a throttle, not a reservation: nothing is allocated at it and
 * nothing is saved by lowering it until a stream reaches it. Measured on a live
 * router the Tuner shrank {@code i2p.streaming.maxWindowSize} on a loss signal
 * while the ceiling sat at 512 messages and the widest window any stream ran was
 * 76 messages - the average live window was 19.8. Every one of those shrinks
 * moved a number no stream had reached, and the Tuner kept moving it, all the way
 * to its recovery floor.
 *
 * <p>The gate is only allowed to stop the loss-driven shrink. A ceiling pulled
 * down by gateway send failures or by heap pressure is answering a condition of
 * the router itself, and that reasoning does not depend on a stream having
 * reached the ceiling.
 *
 * @since 0.9.72+
 */
public class TunerWindowBindingTest {

    /** <p>Runs the binding cases; it holds no state. */
    public TunerWindowBindingTest() {}

    /** <p>The ceiling the live router was parked at when this was measured. */
    private static final int LIVE_CEILING = 512;

    /** <p>The highest one-minute average of {@code stream.con.windowSizeAtCongestion}. */
    private static final double LIVE_PEAK = 76;

    /**
     * <p>The measured case: a 512 message ceiling against a 76 message peak window
     * does not bind, and a shrink asked for on a loss signal is withheld.
     */
    @Test
    public void theMeasuredCaseDoesNotBind() {
        assertFalse(Tuner.ceilingBinds(LIVE_CEILING, LIVE_PEAK));
        assertFalse(Tuner.shrinkMayApply(Tuner.CEILING_SHRINK, false, false,
                                         LIVE_CEILING, LIVE_PEAK));
    }

    /**
     * <p>The boundary is inclusive at {@link Tuner#CEILING_BINDING_PCT} percent of
     * the ceiling: a peak exactly at that fraction is already close enough that
     * lowering the ceiling would cut a stream off.
     */
    @Test
    public void bindingBoundaryIsInclusive() {
        int at = LIVE_CEILING * Tuner.CEILING_BINDING_PCT / 100;
        assertTrue(Tuner.ceilingBinds(LIVE_CEILING, at));
        assertFalse(Tuner.ceilingBinds(LIVE_CEILING, at - 1));
        assertTrue(Tuner.ceilingBinds(LIVE_CEILING, at + 1));
        // a stream sitting at the ceiling itself always binds
        assertTrue(Tuner.ceilingBinds(LIVE_CEILING, LIVE_CEILING));
    }

    /**
     * <p>No evidence is not evidence to stop shrinking. A router that has closed no
     * stream and congested no stream in this window reads NaN, and freezing the
     * ceiling on a NaN would leave a genuinely lossy path stuck at whatever value
     * the last measured window happened to leave behind.
     */
    @Test
    public void anUnmeasuredPeakStillBinds() {
        assertTrue(Tuner.ceilingBinds(LIVE_CEILING, Double.NaN));
        assertTrue(Tuner.ceilingBinds(LIVE_CEILING, 0));
        assertTrue(Tuner.ceilingBinds(LIVE_CEILING, -1));
        // and a ceiling that was never raised cannot be compared with anything
        assertTrue(Tuner.ceilingBinds(0, LIVE_PEAK));
    }

    /**
     * <p>The gate flips exactly once as the peak window rises: far below the
     * ceiling it is withheld, at the boundary it applies, and above it stays
     * applied. A gate that flipped back and forth across one threshold would make
     * the ceiling's behaviour unreadable in the log.
     */
    @Test
    public void bindingFlipsOnceAsThePeakRises() {
        int at = LIVE_CEILING * Tuner.CEILING_BINDING_PCT / 100;
        for (int peak = 1; peak < at; peak++) {
            assertFalse("peak " + peak + " of ceiling " + LIVE_CEILING,
                        Tuner.ceilingBinds(LIVE_CEILING, peak));
        }
        for (int peak = at; peak <= LIVE_CEILING; peak++) {
            assertTrue("peak " + peak + " of ceiling " + LIVE_CEILING,
                       Tuner.ceilingBinds(LIVE_CEILING, peak));
        }
    }

    /**
     * <p>Only the loss-driven shrink is gated. A shrink the router asked for
     * because its gateway sends are sitting unacknowledged, or because its heap is
     * over the shrink threshold, is answering a condition of the router itself and
     * applies whatever the streams were doing.
     */
    @Test
    public void congestionAndHeapShrinksAreNeverGated() {
        // non-binding peak, congestion reason: still shrinks
        assertTrue(Tuner.shrinkMayApply(Tuner.CEILING_SHRINK, true, false,
                                        LIVE_CEILING, LIVE_PEAK));
        assertTrue(Tuner.shrinkMayApply(Tuner.CEILING_SHRINK, false, true,
                                        LIVE_CEILING, LIVE_PEAK));
        assertTrue(Tuner.shrinkMayApply(Tuner.CEILING_SHRINK, true, true,
                                        LIVE_CEILING, LIVE_PEAK));
        // and a binding peak with neither reason still shrinks
        assertTrue(Tuner.shrinkMayApply(Tuner.CEILING_SHRINK, false, false,
                                        LIVE_CEILING, LIVE_CEILING));
    }

    /**
     * <p>A climb is never blocked by this gate - the gate exists to stop the
     * ceiling being cut for no reason, not to stop it being raised. HOLD is not a
     * move at all and passes through untouched.
     */
    @Test
    public void climbAndHoldAreNotGated() {
        assertTrue(Tuner.shrinkMayApply(Tuner.CEILING_CLIMB, false, false,
                                        LIVE_CEILING, LIVE_PEAK));
        assertTrue(Tuner.shrinkMayApply(Tuner.CEILING_HOLD, false, false,
                                        LIVE_CEILING, LIVE_PEAK));
        // even with a peak of nothing
        assertTrue(Tuner.shrinkMayApply(Tuner.CEILING_CLIMB, false, false,
                                        LIVE_CEILING, 1));
    }

    /**
     * <p>The direction constants are ordered CLIMB &lt; HOLD &lt; SHRINK, which is
     * what lets the gate test for one direction rather than a flag, and what the
     * dead-band's monotonicity test relies on.
     */
    @Test
    public void directionConstantsStayOrdered() {
        assertTrue(Tuner.CEILING_CLIMB < Tuner.CEILING_HOLD);
        assertTrue(Tuner.CEILING_HOLD < Tuner.CEILING_SHRINK);
        assertEquals(2, Tuner.CEILING_SHRINK - Tuner.CEILING_CLIMB);
    }

    /**
     * <p>The binding percentage is a real fraction of the ceiling, not a second
     * ceiling of its own: it has to stay well under 100 so a stream that never
     * quite reaches the throttle still counts as constrained by it, and well over
     * the live 76 / 512 ratio of 15 % so the measured case is still gated.
     */
    @Test
    public void theBindingFractionSitsBetweenTheTwoCases() {
        assertTrue(Tuner.CEILING_BINDING_PCT > 0);
        assertTrue(Tuner.CEILING_BINDING_PCT < 100);
        double liveRatio = 100.0d * LIVE_PEAK / LIVE_CEILING;
        assertTrue("the live ratio " + liveRatio + "% must fall under the gate",
                   liveRatio < Tuner.CEILING_BINDING_PCT);
    }

    /**
     * <p>The gate reads the busiest window the stat holds, not the one that just
     * closed, and on the live router the two were 31 % apart: 78.7 messages in the
     * window that closed, 103.1 in the busiest one. Both stats are averages over their
     * events, so a stream that ran wide is diluted by the short streams closed in the
     * same minute - and the diluted reading is the one that decides whether a ceiling
     * is a throttle or a number nobody reads.
     * <p>The disagreement is not academic. At a 412 message ceiling the current-window
     * reading says nothing is near it and the busiest-window reading says something
     * is, and the two answers are "withhold the shrink" and "apply it".
     */
    @Test
    public void theBusiestWindowWinsAndNeitherReadingIsDropped() {
        assertEquals(103.1d, Tuner.peakOfAverages(78.7d, 103.1d), 0.0d);
        // a peak that never exceeds the current average keeps the current average -
        // this raises the signal, it never lowers it
        assertEquals(120.0d, Tuner.peakOfAverages(120.0d, 90.0d), 0.0d);
        // an unmeasured side never poisons the other, and both unmeasured stays NaN
        assertEquals(78.7d, Tuner.peakOfAverages(78.7d, Double.NaN), 0.0d);
        assertEquals(103.1d, Tuner.peakOfAverages(Double.NaN, 103.1d), 0.0d);
        assertTrue(Double.isNaN(Tuner.peakOfAverages(Double.NaN, Double.NaN)));
        // and the two readings really do disagree about this ceiling
        assertTrue(Tuner.ceilingBinds(412, Tuner.peakOfAverages(78.7d, 103.1d)));
        assertFalse(Tuner.ceilingBinds(412, 78.7d));
    }
}

package net.i2p.router;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests {@link Tuner#holdIsNew}, the rule that decides whether a held parameter
 * writes another row.
 *
 * <p>Three brakes hold a Tuner parameter where it is: its order partner, the dead
 * band, and a stat window the parameter has already acted on. Each wrote a row every
 * cycle it held, so a parameter pinned for a whole window was named four times a
 * minute. Measured on a live router over 21 minutes: 504 rows of {@code Held target …
 * for udp.peer.initRTO}, {@code minRTO} and {@code RED_MIN_THRESHOLD}, and 265 rows of
 * {@code … on a stat window already acted on}, every one repeating the row before it.
 * A hold that has not changed is one finding, and only a changed one is written again.
 *
 * @since 0.9.72+
 */
public class TunerHoldReportTest {

    /**
     * <p>Runs the reporting helper; every test drives a static, so the instance
     * carries no state.
     */
    public TunerHoldReportTest() {
    }

    /**
     * <p>The measured case: {@code RED_MIN_THRESHOLD} asked 2,899,723 and was held to
     * 2,352,751 by its order partner on 76 cycles in a row. The first cycle is the
     * finding; the other 75 say the same thing.
     */
    @Test
    public void anUnchangedHoldIsReportedOnce() {
        assertTrue(Tuner.holdIsNew(Tuner.NO_HOLD_REPORTED, 0, 0,
                                   Tuner.HOLD_PAIR_CLAMP, 2_899_723, 2_352_751));
        assertFalse(Tuner.holdIsNew(Tuner.HOLD_PAIR_CLAMP, 2_899_723, 2_352_751,
                                    Tuner.HOLD_PAIR_CLAMP, 2_899_723, 2_352_751));
    }

    /** <p>A different ask is a different decision, even from the same brake. */
    @Test
    public void aChangedAskIsNewsAgain() {
        assertTrue(Tuner.holdIsNew(Tuner.HOLD_PAIR_CLAMP, 2_899_723, 2_352_751,
                                   Tuner.HOLD_PAIR_CLAMP, 2_900_270, 2_352_751));
    }

    /**
     * <p>A different value held is news too - the pair is walking, not parked, and the
     * row is the only place that says so.
     */
    @Test
    public void aChangedHeldValueIsNewsAgain() {
        assertTrue(Tuner.holdIsNew(Tuner.HOLD_DEADBAND, 59_000, 60_000,
                                   Tuner.HOLD_DEADBAND, 59_000, 54_600));
    }

    /**
     * <p>Held by the dead band and then held by an order partner is two findings about
     * one parameter, so the second is written even when both name the same numbers.
     */
    @Test
    public void aDifferentBrakeIsANewFinding() {
        assertTrue(Tuner.holdIsNew(Tuner.HOLD_DEADBAND, 59_000, 60_000,
                                   Tuner.HOLD_PAIR_CLAMP, 59_000, 60_000));
        assertTrue(Tuner.holdIsNew(Tuner.HOLD_STALE_WINDOW, 59_000, 60_000,
                                   Tuner.HOLD_DEADBAND, 59_000, 60_000));
    }

    /**
     * <p>The reset a move or a convergence writes: with no hold reported, the same hold
     * seen again is news, which is what keeps a parameter shaken across a run of moves
     * from going silent.
     */
    @Test
    public void aResetMakesTheSameHoldNewsAgain() {
        assertTrue(Tuner.holdIsNew(Tuner.NO_HOLD_REPORTED, 59_000, 60_000,
                                   Tuner.HOLD_DEADBAND, 59_000, 60_000));
    }

    /**
     * <p>A stale-window hold repeats while the parameter's stat window does not
     * advance, which is every cycle for a parameter on the fast cycle - the 265 rows
     * measured in 21 minutes. One row covers the run.
     */
    @Test
    public void aStaleWindowHoldIsReportedOnce() {
        assertFalse(Tuner.holdIsNew(Tuner.HOLD_STALE_WINDOW, 12, 11,
                                    Tuner.HOLD_STALE_WINDOW, 12, 11));
        assertTrue(Tuner.holdIsNew(Tuner.HOLD_STALE_WINDOW, 12, 11,
                                   Tuner.HOLD_STALE_WINDOW, 13, 11));
    }
}

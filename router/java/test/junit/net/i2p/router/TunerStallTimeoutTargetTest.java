package net.i2p.router;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the pure I/O stall window policy {@link Tuner#nextStallTimeoutMs},
 * used by {@code I2PTunnelServerIOStallTimeoutParam.computeTarget}.
 *
 * <p>Two regressions this pins. The window once defaulted to 5s, shorter than any
 * pause in a bulk transfer, and the old policy tightened it whenever a cycle saw no
 * stalls - a limit cycle that aborted 45MB downloads partway through. The window now
 * relaxes to the floor and never below it, and only after several quiet cycles.
 *
 * <p>The second: the loosen threshold was more than two stall events per tuning
 * cycle, eight a minute. A live router spent 21 minutes killing bodies at 62s idle
 * on a rate of 0.24 stalls a minute, so the branch could never fire and the window
 * sat at its floor. Any stall at all now loosens it, and the signal is a per-minute
 * rate so the tuning cycle length cannot change the threshold.
 *
 * @since 0.9.71+
 */
public class TunerStallTimeoutTargetTest {

    /**
     * <p>Runs the cases. The helper under test is static and holds nothing, so no
     * router context is needed.
     */
    public TunerStallTimeoutTargetTest() {
    }

    /** <p>The window's floor and default, ms - the value it must never fall below. */
    private static final int MIN = Tuner.STALL_TIMEOUT_FLOOR_MS;

    /** <p>The window's ceiling, ms, as the parameter declares it. */
    private static final int MAX = 300_000;

    /** <p>How far the window moves in one cycle, ms. */
    private static final int STEP = Tuner.STALL_TIMEOUT_STEP_MS;

    /** <p>Quiet cycles a relaxed window must survive before it starts coming back. */
    private static final int QUIET = Tuner.STALL_QUIET_WINDOWS;

    /**
     * <p>The floor is the one number the whole policy is built on: it is sized for a
     * bulk transfer, and the 5s floor this file's namesake regression ran under cut
     * 45MB downloads off mid-body.
     */
    @Test
    public void floorIsSixtySeconds() {
        assertEquals(60_000, Tuner.STALL_TIMEOUT_FLOOR_MS);
    }

    /**
     * <p>The slider has to be able to express what the policy chooses, so the
     * parameter's step is the policy's step - not the 60s it used to carry, which
     * could not name a 70s window the tuner itself picked.
     */
    @Test
    public void stepMatchesThePolicyStep() {
        assertEquals(10_000, STEP);
        assertEquals(STEP, Tuner.nextStallTimeoutMs(MIN, 1.0, 0, MIN, MAX) - MIN);
    }

    /**
     * <p>A single stall per minute loosens the window. This is the rate a live router
     * actually ran - 0.24 stalls a minute while bodies were killed at the floor - and
     * the old threshold of two per cycle never reached it.
     */
    @Test
    public void oneStallPerMinuteLoosensTheWindow() {
        // The case the live router actually produced: 0.24-1 stalls a minute,
        // transfers killed at the floor, and the old threshold never reached.
        assertEquals(MIN + STEP, Tuner.nextStallTimeoutMs(MIN, 1.0, 0, MIN, MAX));
        assertEquals(MIN + STEP, Tuner.nextStallTimeoutMs(MIN, 0.24, 0, MIN, MAX));
    }

    /**
     * <p>A burst is transfers being cut off repeatedly rather than occasionally, and
     * earns three steps instead of one.
     */
    @Test
    public void aBurstOfStallsTakesTheLargeStep() {
        assertEquals(MIN + 3 * STEP,
                     Tuner.nextStallTimeoutMs(MIN, Tuner.STALL_BURST_PER_MINUTE, 0, MIN, MAX));
        assertEquals(MIN + 3 * STEP, Tuner.nextStallTimeoutMs(MIN, 40.0, 0, MIN, MAX));
    }

    /**
     * <p>One quiet cycle after a loosening does not undo it: a transfer that needed
     * the wider window pauses between bursts, and tightening on the first quiet cycle
     * cut it off again on the next one.
     */
    @Test
    public void oneQuietCycleDoesNotTighten() {
        assertEquals(MIN + 20_000, Tuner.nextStallTimeoutMs(MIN + 20_000, 0.0, 1, MIN, MAX));
    }

    /**
     * <p>Once the quiet streak is up, a window that has been loosened comes back down
     * by one step per cycle.
     */
    @Test
    public void quietCyclesDecayOneStepTowardFloor() {
        assertEquals(MIN + 20_000, Tuner.nextStallTimeoutMs(MIN + 30_000, 0.0, QUIET, MIN, MAX));
    }

    /**
     * <p>The decay is bounded: it walks to the floor and stops there rather than
     * continuing below it.
     */
    @Test
    public void repeatedQuietCyclesReachTheFloor() {
        int window = MIN + 30_000;
        for (int cycle = 0; cycle < 6; cycle++) {
            window = Tuner.nextStallTimeoutMs(window, 0.0, QUIET, MIN, MAX);
        }
        assertEquals(MIN, window);
    }

    /**
     * <p>No reading yet (router just started, or the counter unavailable): hold the
     * window rather than guess in either direction.
     */
    @Test
    public void noObservationHoldsTheWindow() {
        assertEquals(MIN + 20_000, Tuner.nextStallTimeoutMs(MIN + 20_000, Double.NaN, 0, MIN, MAX));
        assertEquals(MIN + 20_000, Tuner.nextStallTimeoutMs(MIN + 20_000, Double.NaN, 9, MIN, MAX));
    }

    /**
     * <p>The ceiling binds however hard the stalls press.
     */
    @Test
    public void neverExceedsCeiling() {
        assertEquals(MAX, Tuner.nextStallTimeoutMs(MAX, 99.0, 0, MIN, MAX));
    }

    /**
     * <p>A current value below the floor - a stale value from a prior build, or an
     * override an operator left - is pulled up to the floor, never honoured.
     */
    @Test
    public void neverGoesBelowFloorFromAnyInput() {
        // A current value below the floor (a stale value from a prior build or
        // an override) must be pulled up, never honoured.
        assertEquals(MIN, Tuner.nextStallTimeoutMs(5_000, 0.0, QUIET, MIN, MAX));
        assertEquals(MIN, Tuner.nextStallTimeoutMs(1, 0.0, QUIET, MIN, MAX));
    }

    /**
     * <p>The exact oscillation that broke the transfer: quiet, stall, quiet. The
     * window climbs while transfers are being cut off and only comes back after the
     * quiet streak, and it never once drops under the floor.
     */
    @Test
    public void noLimitCycleBelowFloor() {
        int window = MIN;
        double[] observed = {0.0, 0.24, 0.0, 0.24, 0.0, 0.24};
        int quiet = 0;
        for (double obs : observed) {
            window = Tuner.nextStallTimeoutMs(window, obs, quiet, MIN, MAX);
            assertTrue("window dipped below floor: " + window, window >= MIN);
            assertTrue("window exceeded ceiling: " + window, window <= MAX);
            quiet = obs > 0 ? 0 : quiet + 1;
        }
        assertTrue("stalls must net out looser than the floor: " + window, window > MIN);
    }

    /**
     * <p>A sustained quiet router does walk the window back down to the floor, so a
     * loosening earned during one busy spell is not kept forever.
     */
    @Test
    public void sustainedQuietReturnsToTheFloor() {
        int window = MIN + 30_000;
        int quiet = 0;
        for (int cycle = 0; cycle < 20; cycle++) {
            window = Tuner.nextStallTimeoutMs(window, 0.0, quiet, MIN, MAX);
            quiet++;
        }
        assertEquals(MIN, window);
    }

    /**
     * <p>A negative floor is clamped to 0, so decay bottoms out at 0 and is then
     * re-raised by the final clamp. The Tuner never passes one; this pins that the
     * helper does not throw or invert.
     */
    @Test
    public void negativeFloorIsTreatedAsZero() {
        // A negative floor is clamped to 0, so decay bottoms out at 0 and is
        // then re-raised by the final clamp to max(floor, ...). The Tuner never
        // passes one; this pins that the helper does not throw or invert.
        assertEquals(0, Tuner.nextStallTimeoutMs(10_000, 0.0, QUIET, -5, MAX));
    }
}

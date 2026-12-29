package net.i2p.router;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>A raise of the streaming minimum resend delay lands inside the band, even when
 * the value it starts from sits below the band floor.
 *
 * <p>The streaming stack ships a 100ms minimum resend delay and this parameter's band
 * starts at 300ms, so the first pass after a boot reads an out-of-band current value.
 * A raise computed from it asked for 200ms - still out of range - and the range clamp
 * had to heal the ladder's own arithmetic back to the floor, reporting it as
 * {@code Clamped target 200 to 300 for i2p.streaming.minResendDelay} on every
 * boot. The floor itself was never the problem: the rule targets 80% of the observed
 * round-trip time, and on the measured router that is 1,178ms against a 1,472ms RTT.
 *
 * @since 0.9.72+
 */
public class TunerResendDelayFloorTest {

    /**
     * <p>Runs the raise rule; it is static and pure, so the instance holds no state.
     */
    public TunerResendDelayFloorTest() {
    }

    /** <p>The band floor this parameter ships with, in ms. */
    private static final int FLOOR = 300;

    /** <p>The band ceiling this parameter ships with, in ms. */
    private static final int CEILING = 5_000;

    /** <p>The band step this parameter ships with, in ms. */
    private static final int STEP = 100;

    /** <p>What the streaming stack ships as its minimum resend delay, in ms. */
    private static final int STACK_DEFAULT = 100;

    /**
     * <p>A raise from the value the stack ships lands on the band floor, not one step
     * above the out-of-band value.
     */
    @Test
    public void aRaiseFromBelowTheFloorLandsOnTheFloor() {
        assertEquals(FLOOR, Tuner.raiseResendDelay(STACK_DEFAULT, FLOOR, CEILING, STEP));
        // one step below the floor, the step alone would land on it anyway
        assertEquals(FLOOR, Tuner.raiseResendDelay(FLOOR - STEP, FLOOR, CEILING, STEP));
    }

    /**
     * <p>Inside the band a raise is exactly one step - the floor is a bound, not a
     * ratchet that drags every value up to it.
     */
    @Test
    public void aRaiseInsideTheBandTakesOneStep() {
        assertEquals(1_800, Tuner.raiseResendDelay(1_700, FLOOR, CEILING, STEP));
        assertEquals(FLOOR + STEP, Tuner.raiseResendDelay(FLOOR, FLOOR, CEILING, STEP));
    }

    /**
     * <p>The ceiling still caps the raise, at the ceiling and not one step past it.
     */
    @Test
    public void aRaiseNeverPassesTheCeiling() {
        assertEquals(CEILING, Tuner.raiseResendDelay(CEILING, FLOOR, CEILING, STEP));
        assertEquals(CEILING, Tuner.raiseResendDelay(CEILING - 1, FLOOR, CEILING, STEP));
    }
}

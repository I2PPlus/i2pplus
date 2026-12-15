package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Which moves on the UDP retransmit ceiling are too small to be worth making.
 * <p>
 * The ceiling is driven by flags that flip with the sample - congestion fired, the
 * window collapsed, sends expired - and the rule was measured writing 22 rows in 25
 * minutes while the value walked 34,170 to 32,644 to 29,216 to 31,237 ms. Each of
 * those is a real change to the retransmit schedule of every live peer, applied and
 * then undone a cycle later. They were also applied at full speed, because a
 * parameter sitting below its default reads an upward move as a rollback and skips
 * the reversal gate, so nothing was holding them.
 * <p>These tests pin the band that now holds them, and - just as important - that a
 * move which means something still gets through it.
 *
 * @since 0.9.72+
 */
public class TunerMaxRtoDeadbandTest {

    /** <p>The parameter's tuning step, in ms. */
    private static final int STEP = 1000;

    /** <p>The band's floor, {@code PeerState.MAX_RTO_FLOOR}, in ms. */
    private static final int FLOOR = 3000;

    /** <p>The value the transport ships, the param's default, in ms. */
    private static final int DEFAULT_RTO = 60_000;

    /** <p>Runs the band helper; it holds no state. */
    public TunerMaxRtoDeadbandTest() {}

    /**
     * <p>The measured reversals, held. These are the four consecutive values the
     * live router wrote in one minute of the 25-minute window; with the band in
     * place the pass that asked for each of them leaves the ceiling where it was,
     * and a signal that keeps drifting still moves it one step behind.
     */
    @Test
    public void theMeasuredReversalsAreHeld() {
        assertTrue(Tuner.withinDeadband(34_170, 32_644, STEP, Tuner.MAX_RTO_DEADBAND_PCT));
        assertTrue(Tuner.withinDeadband(32_644, 29_216, STEP, Tuner.MAX_RTO_DEADBAND_PCT));
        assertTrue(Tuner.withinDeadband(29_216, 31_237, STEP, Tuner.MAX_RTO_DEADBAND_PCT));
    }

    /**
     * <p>A move that means something still gets through. The ceiling going from the
     * floor to nearly four times it, or from the shipped default to the floor, is
     * the difference between retransmitting a peer's ACK before it arrives and
     * declaring the peer gone - the band is not allowed to swallow either.
     */
    @Test
    public void aRealMoveStillFires() {
        assertFalse(Tuner.withinDeadband(FLOOR, 9_730, STEP, Tuner.MAX_RTO_DEADBAND_PCT));
        assertFalse(Tuner.withinDeadband(DEFAULT_RTO, FLOOR, STEP, Tuner.MAX_RTO_DEADBAND_PCT));
        assertFalse(Tuner.withinDeadband(60_000, 50_000, STEP, Tuner.MAX_RTO_DEADBAND_PCT));
    }

    /**
     * <p>Near the floor the percentage is smaller than the step, so the step governs
     * and the band is exactly what a zero percentage would give: a one-step move is
     * held, a step-and-a-half is not. Opting this parameter into the band must not
     * make it harder to move at the bottom of its range, where the tightening
     * branches do their work.
     */
    @Test
    public void theStepStillGovernsNearTheFloor() {
        assertTrue(Tuner.withinDeadband(FLOOR, FLOOR + STEP, STEP, Tuner.MAX_RTO_DEADBAND_PCT));
        assertFalse(Tuner.withinDeadband(FLOOR, FLOOR + STEP + 500, STEP,
                                         Tuner.MAX_RTO_DEADBAND_PCT));
    }

    /**
     * <p>The band is a percentage of the running value, so it widens as the ceiling
     * climbs and the same absolute move is held at 60,000 that would fire at 10,000.
     * That is deliberate: at the top of the range a few seconds either way is inside
     * the noise of the per-peer estimates the ceiling is compared against.
     */
    @Test
    public void theBandScalesWithTheRunningValue() {
        assertTrue(Tuner.withinDeadband(60_000, 55_000, STEP, Tuner.MAX_RTO_DEADBAND_PCT));
        assertTrue(Tuner.withinDeadband(10_000, 9_000, STEP, Tuner.MAX_RTO_DEADBAND_PCT));
        assertFalse(Tuner.withinDeadband(10_000, 8_000, STEP, Tuner.MAX_RTO_DEADBAND_PCT));
    }

    /**
     * <p>The band has to be at least the step where the measured reversals were, or
     * it holds nothing at all; and it has to stay well under the range of the
     * per-peer RTT estimates it is meant to be blind to. Pinned so a later retune
     * cannot turn this into a no-op or a freeze.
     */
    @Test
    public void theBandSitsBetweenTheStepAndTheSignal() {
        int pct = Tuner.MAX_RTO_DEADBAND_PCT;
        assertTrue("pct " + pct, pct > 0);
        assertTrue("band at 10,000ms is " + (10_000 * pct / 100),
                   10_000 * pct / 100 >= STEP);
        assertTrue("band at the floor is " + (FLOOR * pct / 100),
                   FLOOR * pct / 100 < STEP);
        assertEquals(12, pct);
    }
}

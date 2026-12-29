package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>A send pool far above the slots its peers need comes back down, and comes back
 * down in a reasonable time.
 *
 * <p>Both shrink paths of the NTCP send pool ladder are gated - one on the send queue
 * being healthy, one on the pool being busy - so a router that grew the pool for a load
 * that has gone, and whose transit backlog has since aged past the healthy gate, reaches
 * neither. Measured live: 12,288 slots against a 192-slot peer target, pool utilization
 * 0%, nothing evicted, and message ages of 94s on the peers' own outbound queues, which
 * say nothing about this pool. The ladder fell through every branch and returned the
 * value it was handed, in every pass, forever.
 *
 * <p>And a pool that is allowed down still moves one band step per pass: 64 slots every
 * 15s from 12,288 is 46 minutes of a 64-fold oversized pool. The stride closes a far
 * distance geometrically and keeps the single step for the last few slots, where a
 * ladder is supposed to be careful.
 *
 * @since 0.9.72+
 */
public class TunerSendPoolOversizeTest {

    /**
     * <p>Runs the oversize and stride rules; nothing here touches a running pool.
     */
    public TunerSendPoolOversizeTest() {
    }

    /** <p>The pool capacity measured live, in slots. */
    private static final int LIVE_CAPACITY = 12_288;

    /** <p>The peer-scaled target measured live, in slots. */
    private static final int LIVE_TARGET = 192;

    /** <p>The band step the live parameter ships with, in slots. */
    private static final int STEP = 64;

    /**
     * <p>The state measured on a live router is oversized: far above the target, the
     * pool idle, nothing dropped.
     */
    @Test
    public void theLiveOversizeIsDetected() {
        assertTrue("12,288 slots for a 192-slot target with the pool idle",
                   Tuner.oversizedSendPool(LIVE_CAPACITY, LIVE_TARGET, 0, 0));
    }

    /**
     * <p>A pool within four times its target is a tuned value, not an oversized one -
     * the rule must not fight the ladder in the range it tunes.
     */
    @Test
    public void aPoolWithinFourTimesItsTargetIsNotOversized() {
        assertFalse(Tuner.oversizedSendPool(LIVE_TARGET * 4, LIVE_TARGET, 0, 0));
        assertTrue(Tuner.oversizedSendPool(LIVE_TARGET * 4 + 1, LIVE_TARGET, 0, 0));
    }

    /**
     * <p>A pool that is busy is not oversized however high it sits, and neither is one
     * that is dropping sends: those are the states the grow branches want.
     */
    @Test
    public void aPoolUnderPressureIsNotOversized() {
        assertFalse("utilization above the idle line",
                    Tuner.oversizedSendPool(LIVE_CAPACITY, LIVE_TARGET, 45, 0));
        assertFalse("sends dropped because the pool was full",
                    Tuner.oversizedSendPool(LIVE_CAPACITY, LIVE_TARGET, 0, 5));
    }

    /**
     * <p>A signal that recorded no events is no pressure, not a reason to hold the pool:
     * the utilization stat reads NaN on a router that queued nothing.
     */
    @Test
    public void aSignalWithNoEventsIsNoPressure() {
        assertTrue(Tuner.oversizedSendPool(LIVE_CAPACITY, LIVE_TARGET,
                                           Double.NaN, Double.NaN));
    }

    /**
     * <p>Near the target the ladder keeps its single step.
     */
    @Test
    public void aNearDistanceKeepsOneStep() {
        assertEquals(STEP, Tuner.approachStride(1_000, 900, STEP));
        assertEquals(STEP, Tuner.approachStride(900, 900, STEP));
        assertEquals(STEP, Tuner.approachStride(900 + 8 * STEP, 900, STEP));
    }

    /**
     * <p>A far distance closes by a fraction of itself, never less than one step.
     */
    @Test
    public void aFarDistanceClosesByAFraction() {
        assertEquals((LIVE_CAPACITY - LIVE_TARGET) / 8,
                     Tuner.approachStride(LIVE_CAPACITY, LIVE_TARGET, STEP));
        assertTrue("never below the step",
                   Tuner.approachStride(LIVE_CAPACITY, LIVE_TARGET, 4_000) >= 4_000);
    }

    /**
     * <p>The descent lands on the target and gets there in minutes, not in an hour.
     * <p>32 passes of the 15s cycle is 8 minutes; the single-step rule needed 190.
     */
    @Test
    public void theDescentReachesTheTarget() {
        int value = LIVE_CAPACITY;
        int passes = 0;
        while (value > LIVE_TARGET && passes <= 40) {
            int before = value;
            value = Math.max(LIVE_TARGET, value - Tuner.approachStride(value, LIVE_TARGET, STEP));
            assertTrue("pass " + passes + " moved nothing", value < before);
            passes++;
        }
        assertEquals("reached the target in " + passes + " passes", LIVE_TARGET, value);
    }
}

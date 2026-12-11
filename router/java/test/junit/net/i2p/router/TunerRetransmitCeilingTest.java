package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests the floor under a streaming retransmit ceiling.
 * <p>A ceiling is where a backed-off timer lands, not where a healthy one fires.
 * The retransmit estimate is the smoothed RTT plus four times its variance, so a
 * variance of half the RTT - ordinary on a tunnel path - needs three RTTs of
 * room. A ceiling at 1.5 RTTs is the timer value itself: every loss retransmits
 * at it and the ceiling answers nothing. Measured live, both streaming ceilings
 * sat at 2,227ms on a 1,485ms path with 24.5% of sent messages retransmitted.
 *
 * @since 0.9.72+
 */
public class TunerRetransmitCeilingTest {

    /**
     * <p>JUnit creates one instance per test method; every value under test is
     * passed in, so the instance holds no state.
     */
    public TunerRetransmitCeilingTest() {
    }

    /** <p>The floor is the RTT with the ceiling multiplier applied to it. */
    @Test
    public void testFloorScalesTheObservedRtt() {
        assertEquals(5940, Tuner.streamingCeilingFloorMs(1485));
        assertEquals(4000, Tuner.streamingCeilingFloorMs(1000));
    }

    /**
     * <p>A ceiling must clear the estimate a half-RTT variance produces - RTT plus
     * four times that variance, three RTTs - or a backed-off timer is already at
     * the ceiling on its first backoff.
     */
    @Test
    public void testFloorClearsAVarianceDrivenEstimate() {
        for (double rtt : new double[] {200, 1485, 5000}) {
            double estimate = rtt + 4 * (rtt / 2);
            assertTrue("floor must clear " + estimate,
                       Tuner.streamingCeilingFloorMs(rtt) >= estimate);
        }
    }

    /**
     * <p>The measured live state: 2,227ms on a 1,485ms path is 1.5 RTTs, under the
     * three RTTs a half-RTT variance needs, and the floor now sits above it.
     */
    @Test
    public void testMeasuredLiveCeilingWasBelowTheRequirement() {
        double rtt = 1485;
        int measured = 2227;
        assertTrue(measured < 3 * rtt);
        assertTrue(Tuner.streamingCeilingFloorMs(rtt) > measured);
    }

    /** <p>No RTT to scale is no evidence, so the param's own range governs. */
    @Test
    public void testNoRttGivesNoFloor() {
        assertEquals(0, Tuner.streamingCeilingFloorMs(Double.NaN));
        assertEquals(0, Tuner.streamingCeilingFloorMs(0));
        assertEquals(0, Tuner.streamingCeilingFloorMs(-1500));
    }

    /** <p>A huge RTT is clamped, not wrapped. */
    @Test
    public void testOverflowIsClamped() {
        assertEquals(Integer.MAX_VALUE, Tuner.streamingCeilingFloorMs(1e12));
    }

    /** <p>The multiplier is a headroom choice, and three RTTs is the floor of it. */
    @Test
    public void testMultiplierLeavesRoomForBackoff() {
        assertTrue(Tuner.RETRANSMIT_CEILING_RTT_MULTIPLIER >= 3.0d);
        assertTrue(Tuner.RETRANSMIT_CEILING_RTT_MULTIPLIER < 10.0d);
    }
}

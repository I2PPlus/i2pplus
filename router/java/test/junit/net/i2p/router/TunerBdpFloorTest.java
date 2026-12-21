package net.i2p.router;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Keeping a message-count ceiling above the byte pipe it throttles.
 *
 * <p>The ceiling counts messages; the network carries bytes. The two agree only at
 * one message size, and that size is negotiated per stream - 1,730 B by default, a
 * 512 B floor, and it moves mid-connection. Measured on a live router at 698,310
 * bytes per second and a 952.8 ms round trip, the same pipe is 384 messages at the
 * default size and 1,299 messages at the floor, against a ceiling parked at 512 by
 * an earlier loss episode. On the small-message path that ceiling is below what the
 * network is already carrying, and nothing in the Tuner knew.
 *
 * <p>The byte-aware helper this pins was already in the tree and already tested -
 * it was simply called by nothing in production.
 *
 * @since 0.9.72+
 */
public class TunerBdpFloorTest {

    /** <p>Runs the floor cases; it holds no state. */
    public TunerBdpFloorTest() {}

    /** <p>The live send bandwidth this was measured at, bytes per second. */
    private static final double LIVE_BPS = 698_310.0d;

    /** <p>The live streaming round trip this was measured at, ms. */
    private static final double LIVE_RTT_MS = 952.8d;

    /** <p>The message size streaming negotiates by default. */
    private static final int DEFAULT_MTU = 1730;

    /** <p>The floor a renegotiation may take the message size down to. */
    private static final int MIN_MTU = 512;

    /** <p>The recovery floor the live ceiling was parked at, messages. */
    private static final int CEILING = 512;

    /** <p>The tuning step the parameter ships with, messages. */
    private static final int STEP = 512;

    /** <p>The lower bound the parameter ships with, messages. */
    private static final int MIN = 64;

    /** <p>The upper bound the parameter ships with, messages. */
    private static final int MAX = 8192;

    /** <p>Heap use with room to climb, percent. */
    private static final double CLEAN_MEM_PCT = 30.0d;

    /**
     * <p>The pipe's bandwidth-delay product in messages, at the bounds this
     * parameter ships with.
     *
     * @param bps send bandwidth, bytes per second
     * @param rttMs round trip, ms
     * @param mtuBytes negotiated message size, bytes
     * @return the window the pipe needs, or -1 when a signal is unmeasured
     */
    private static int bdp(double bps, double rttMs, int mtuBytes) {
        return Tuner.computeStreamingBdpTarget(bps, rttMs, mtuBytes, MIN, MAX);
    }

    /**
     * <p>The measured pipe at the default message size is 384 messages, below the
     * 512 message ceiling the router was sitting at, so the floor is inert and the
     * target stands. The floor is not a way to raise the ceiling on a fast router -
     * it is a way to stop it ending up under the pipe.
     */
    @Test
    public void theMeasuredPipeNeedsNoFloorAtTheDefaultMessageSize() {
        int needed = bdp(LIVE_BPS, LIVE_RTT_MS, DEFAULT_MTU);
        assertEquals(384, needed);
        assertEquals(CEILING,
                     Tuner.applyBdpFloor(CEILING, CEILING, STEP, needed, CLEAN_MEM_PCT));
        // and a hold is still a hold
        assertEquals(400, Tuner.applyBdpFloor(400, CEILING, STEP, needed, CLEAN_MEM_PCT));
    }

    /**
     * <p>The same pipe at the 512 B negotiated floor is 1,299 messages, so the same
     * 512 message ceiling that was inert above is below the pipe here. The message
     * size is the whole difference, and it is the one input no stat reported before
     * this - which is why "can we send larger packets" was unanswerable.
     */
    @Test
    public void theSamePipeNeedsThreeTimesTheWindowAtTheMessageSizeFloor() {
        int atDefault = bdp(LIVE_BPS, LIVE_RTT_MS, DEFAULT_MTU);
        int atFloor = bdp(LIVE_BPS, LIVE_RTT_MS, MIN_MTU);
        assertEquals(1299, atFloor);
        assertTrue("the small-message pipe needs more than three times the window",
                   atFloor > 3 * atDefault);
        assertEquals(atFloor,
                     Tuner.applyBdpFloor(CEILING, CEILING, STEP, atFloor, CLEAN_MEM_PCT));
    }

    /**
     * <p>The raise is capped at one climb's worth of steps, the same ladder the
     * clean-path climb uses. A floor that lands far above the ceiling - a router
     * whose send bandwidth is mostly transit, or a ceiling walked to its hard floor
     * - reaches it over a few cycles, so the heap gate gets a chance to stop it
     * rather than being overtaken in one move.
     */
    @Test
    public void theFloorClimbsByStepsNotInOneJump() {
        int limit = CEILING + STEP * Tuner.BDP_FLOOR_CLIMB_STEPS;
        assertEquals(limit, Tuner.applyBdpFloor(CEILING, CEILING, STEP, MAX, CLEAN_MEM_PCT));
        // it keeps taking the same ladder until it arrives - four cycles to cover
        // the whole band from the recovery floor to the parameter's maximum
        int at = CEILING;
        int cycles = 0;
        while (at < MAX && cycles < 10) {
            at = Tuner.applyBdpFloor(at, at, STEP, MAX, CLEAN_MEM_PCT);
            cycles++;
        }
        assertEquals(MAX, at);
        assertEquals(4, cycles);
        // and it does not overshoot
        assertEquals(MAX, Tuner.applyBdpFloor(MAX, MAX, STEP, MAX, CLEAN_MEM_PCT));
    }

    /**
     * <p>A hard-signal shrink outranks the pipe. The bandwidth figure is measured
     * through the current ceiling, so overriding a loss, congestion or heap shrink
     * with a floor computed from that same measurement would ratchet the ceiling
     * back up on its own artifact - the down-only spiral this file already removed
     * once, run backwards.
     */
    @Test
    public void aHardSignalShrinkOutranksThePipe() {
        int needed = bdp(LIVE_BPS, LIVE_RTT_MS, MIN_MTU);
        assertEquals(384, Tuner.applyBdpFloor(384, CEILING, STEP, needed, CLEAN_MEM_PCT));
        // a hold at the current value is not a shrink and does climb
        assertEquals(needed,
                     Tuner.applyBdpFloor(CEILING, CEILING, STEP, needed, CLEAN_MEM_PCT));
    }

    /**
     * <p>The floor needs heap headroom, and an unmeasured heap is not headroom.
     * At or above the climb threshold the ceiling holds whatever the pipe wants:
     * a window ceiling is unacknowledged bytes, and spending headroom the heap has
     * already asked for is how a ceiling becomes an out-of-memory event.
     */
    @Test
    public void theFloorNeedsHeapHeadroom() {
        int needed = bdp(LIVE_BPS, LIVE_RTT_MS, MIN_MTU);
        assertEquals(CEILING, Tuner.applyBdpFloor(CEILING, CEILING, STEP, needed, 50.0d));
        assertEquals(CEILING, Tuner.applyBdpFloor(CEILING, CEILING, STEP, needed, 90.0d));
        assertEquals(CEILING, Tuner.applyBdpFloor(CEILING, CEILING, STEP, needed, Double.NaN));
        // just under the threshold it does climb
        assertEquals(needed, Tuner.applyBdpFloor(CEILING, CEILING, STEP, needed, 49.9d));
    }

    /**
     * <p>No usable signal means no floor. An unmeasured bandwidth, round trip or
     * message size returns -1 from the BDP helper, and reading that as a value of
     * -1 - or as a cast NaN of 0 - would either lower the ceiling or divide by zero.
     * A router that has closed no stream in this window keeps the target it decided
     * on.
     */
    @Test
    public void anUnmeasuredSignalRaisesNothing() {
        assertEquals(CEILING, Tuner.applyBdpFloor(CEILING, CEILING, STEP, -1, CLEAN_MEM_PCT));
        assertEquals(CEILING, Tuner.applyBdpFloor(CEILING, CEILING, STEP, 0, CLEAN_MEM_PCT));
        // each unmeasured input on its own
        assertEquals(-1, bdp(Double.NaN, LIVE_RTT_MS, DEFAULT_MTU));
        assertEquals(-1, bdp(LIVE_BPS, Double.NaN, DEFAULT_MTU));
        assertEquals(-1, bdp(LIVE_BPS, LIVE_RTT_MS, 0));
        // a round trip too short to measure is not a tiny pipe
        assertEquals(-1, bdp(LIVE_BPS, 50.0d, DEFAULT_MTU));
    }

    /**
     * <p>The floor never lowers anything: a target already above the pipe is left
     * alone, and a target between the current value and the pipe keeps the larger
     * of the two. The floor can only ever add to a decision, never replace it.
     */
    @Test
    public void theFloorOnlyRaises() {
        int needed = bdp(LIVE_BPS, LIVE_RTT_MS, MIN_MTU);
        // target already above the pipe
        assertEquals(2048, Tuner.applyBdpFloor(2048, 1900, STEP, needed, CLEAN_MEM_PCT));
        // target climbing past the current value but short of the pipe
        int target = CEILING + STEP;
        assertEquals(needed, Tuner.applyBdpFloor(target, CEILING, STEP, needed, CLEAN_MEM_PCT));
        assertTrue(Tuner.applyBdpFloor(target, CEILING, STEP, needed, CLEAN_MEM_PCT) >= target);
    }

    /**
     * <p>The floor is read before the binding gate, so a shrink the gate refused
     * still pays the pipe its due. The gate's whole point is to stop a loss reading
     * pulling down a ceiling no stream has reached, and that leaves the ceiling
     * exactly where an earlier episode put it - possibly under the bandwidth the
     * router is already carrying. A floor placed behind that gate was never
     * evaluated while loss was high, which is the only time it is wanted: measured
     * live, the ceiling held one value for 26 consecutive cycles, every one of them
     * a refused shrink.
     */
    @Test
    public void aRefusedShrinkStillPaysThePipeItsDue() {
        int needed = bdp(LIVE_BPS, LIVE_RTT_MS, MIN_MTU);
        // the gate refused a shrink, so the target is the current value itself
        assertEquals(needed,
                     Tuner.applyBdpFloor(CEILING, CEILING, STEP, needed, CLEAN_MEM_PCT));
        // and with no pipe to speak of, the refusal really does hold the value
        int inert = bdp(LIVE_BPS, LIVE_RTT_MS, DEFAULT_MTU);
        assertEquals(CEILING,
                     Tuner.applyBdpFloor(CEILING, CEILING, STEP, inert, CLEAN_MEM_PCT));
        // heap pressure still has the last word, floor or no floor
        assertEquals(CEILING, Tuner.applyBdpFloor(CEILING, CEILING, STEP, needed, 75.0d));
    }

    /**
     * <p>The bounds the helper clamps to are the parameter's own, so a floor can
     * never land outside the band the Tuner is allowed to write.
     */
    @Test
    public void theFloorStaysInsideTheParameterBounds() {
        // a huge bandwidth at a tiny message size, clamped at max
        assertEquals(MAX, bdp(100_000_000.0d, 5_000.0d, MIN_MTU));
        // a trickle, clamped at min
        assertEquals(MIN, bdp(100.0d, 1_000.0d, DEFAULT_MTU));
    }
}

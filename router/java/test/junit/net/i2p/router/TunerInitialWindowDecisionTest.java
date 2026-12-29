package net.i2p.router;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Where the Tuner puts the window a new UDP peer starts at
 * ({@code udp.peer.initConcurrentMsgs}).
 * <p>
 * The start only matters while a peer is ramping toward the window its traffic earns, so
 * it should track the window peers actually run at: below it, every new peer spends round
 * trips climbing to where the network has already put its neighbours; above it, the router
 * starts peers with more in flight than the path holds.
 * <p>
 * Measured live, the start climbed from the shipped 64 to 136 on heap headroom alone -
 * the rule had no branch that could bring it back - while peers ran 3.5 to 8.7 messages in
 * flight and the transport's own average window was 153. These tests pin the tracking in
 * both directions, the no-overshoot bound, and the heap and job-queue ceilings that cap it.
 *
 * @since 0.9.72+
 */
public class TunerInitialWindowDecisionTest {

    /** <p>Runs the rule; it holds no state. */
    public TunerInitialWindowDecisionTest() {}

    /** <p>The band floor the setter accepts. */
    private static final int MIN = 16;

    /** <p>The band ceiling, from the memory-derived cap and the setter's own clamp. */
    private static final int MAX = 256;

    /** <p>The parameter's own tuning step, in messages per peer. */
    private static final int STEP = 4;

    /** <p>The start the measured router had ratcheted up to. */
    private static final int MEASURED_START = 136;

    /** <p>The average window peers actually held on that router. */
    private static final int MEASURED_WINDOW = 153;

    /**
     * <p>The missing return path: a start far above the window peers run at comes back
     * down. The measured router sat at 136 with peers running 8 messages, and no branch
     * in the old rule could move it - the only downward branch needed a round trip over
     * 2,000ms.
     */
    @Test
    public void aStartAboveTheWindowComesBackDown() {
        // the window clamps up to the band floor of 16, and the stride is a quarter of
        // the distance, so the descent is 30 messages this cycle
        int after = Tuner.initialWindowTarget(MEASURED_START, 8, MIN, MAX, STEP);
        assertEquals(106, after);
        // and it keeps coming down until it reaches the floor
        int next = Tuner.initialWindowTarget(after, 8, MIN, MAX, STEP);
        assertEquals(84, next);
        assertEquals(MIN, Tuner.initialWindowTarget(20, 8, MIN, MAX, STEP));
    }

    /**
     * <p>A start below the window grows toward it, faster than one step when the two are
     * far apart, so a network whose working window moves takes its start with it in a few
     * cycles rather than twenty.
     */
    @Test
    public void aStartBelowTheWindowGrowsTowardIt() {
        assertEquals(140, Tuner.initialWindowTarget(MEASURED_START, MEASURED_WINDOW,
                                                   MIN, MAX, STEP));
        assertEquals(64 + STEP, Tuner.initialWindowTarget(64, 68, MIN, MAX, STEP));
        int far = Tuner.initialWindowTarget(16, 200, MIN, MAX, STEP);
        assertEquals(16 + (200 - 16) / Tuner.WINDOW_TRACK_STRIDE_DIVISOR, far);
    }

    /**
     * <p>Tracking never overshoots: a move stops at the window, however large the stride
     * would have been, so the start cannot oscillate around a steady network.
     */
    @Test
    public void theStartNeverPassesTheWindowItTracks() {
        assertEquals(153, Tuner.initialWindowTarget(150, MEASURED_WINDOW, MIN, MAX, STEP));
        assertEquals(153, Tuner.initialWindowTarget(156, MEASURED_WINDOW, MIN, MAX, STEP));
        // one cycle's stride toward a window 16 away, and no further
        assertEquals(140, Tuner.initialWindowTarget(MEASURED_START, 152, MIN, MAX, STEP));
    }

    /**
     * <p>No window data is not a window of zero: the start stays where it is rather than
     * collapsing to the floor on a quiet cycle.
     */
    @Test
    public void noWindowDataHoldsTheStart() {
        assertEquals(MEASURED_START,
                     Tuner.initialWindowTarget(MEASURED_START, Double.NaN, MIN, MAX, STEP));
    }

    /**
     * <p>The heap gets the last word: the start never exceeds what the JVM can currently
     * sustain, and a router behind on its job queue does not chase the window upward -
     * though it still comes back down to it.
     */
    @Test
    public void theHeapAndTheJobQueueCapTheMove() {
        // window far above, heap ceiling just above the current start
        assertEquals(140, Tuner.initialWindowTarget(MEASURED_START, 250, MIN, 140, STEP));
        // router behind: ceiling is the current value, so no growth
        assertEquals(MEASURED_START,
                     Tuner.initialWindowTarget(MEASURED_START, 250, MIN, MEASURED_START,
                                               STEP));
        // and the same cycle can still bring an oversized start down
        assertEquals(107, Tuner.initialWindowTarget(MEASURED_START, 20, MIN, MEASURED_START,
                                                   STEP));
    }

    /**
     * <p>The result is always inside the band the setter accepts, whatever the window
     * claims - the transport's own clamp would silently rewrite anything outside it.
     */
    @Test
    public void theResultStaysInsideTheBand() {
        assertEquals(MAX, Tuner.initialWindowTarget(MAX - 1, 10_000, MIN, MAX, STEP));
        assertEquals(MIN, Tuner.initialWindowTarget(MIN + 1, 0, MIN, MAX, STEP));
        // a window of 0 clamps up to the floor, and the stride is a quarter of the
        // distance there - it descends, it does not jump past the band
        assertEquals(154, Tuner.initialWindowTarget(200, 0, MIN, 200, STEP));
    }
}

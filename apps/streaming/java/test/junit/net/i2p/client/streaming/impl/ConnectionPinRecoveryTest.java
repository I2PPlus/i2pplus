package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Tests what a pinned congestion window is allowed to do about it
 * ({@link Connection#pinRecoverySsthresh(int, int, int, int)}).
 *
 * <p>The pin detector only reported. Measured live, one window sat at 5 messages
 * for 150 seconds having demonstrably held 17, and another at 28 having held 80.
 * The reason it stays there: every cut sets the slow-start threshold to the window
 * in force at that cut, so a run of cuts leaves the threshold at the last, lowest
 * level while the peak stays at the highest window ever held. Growth below the
 * threshold is exponential; at or above it, one message per round trip. From the
 * pinned 28 back to the 80 it has already carried, at the measured 1.1s round
 * trip, is 52 seconds of climbing - and the next cut lands first.
 *
 * <p>Lifting the threshold to the peak puts the connection back into slow start
 * without touching the window, so the regrowth is not paid for with a burst of
 * unacknowledged packets on a path that is still losing. The peak is the cap:
 * exponential growth only to a size this connection has already carried.
 *
 * <p>Pure and static, so no router is needed.
 *
 * @since 0.9.72+
 */
public class ConnectionPinRecoveryTest {

    /** <p>The Tuner's slow-start maximum as registered by the streaming defaults. */
    private static final int MAX_SLOW_START = 512;

    /**
     * <p>No peak measured: the threshold is left exactly as it stands, so a
     * connection that has never grown is not given a target it never earned.
     */
    @Test
    public void anUnmeasuredPeakChangesNothing() {
        assertEquals(8, Connection.pinRecoverySsthresh(8, 0, 5632, MAX_SLOW_START));
        assertEquals(8, Connection.pinRecoverySsthresh(8, -1, 5632, MAX_SLOW_START));
    }

    /**
     * <p>The measured case: a threshold left at the post-cut 8 while the connection
     * has held 17 is lifted to 17, so the way back is slow start.
     */
    @Test
    public void theThresholdIsLiftedToTheDemonstratedPeak() {
        assertEquals(17, Connection.pinRecoverySsthresh(8, 17, 5632, MAX_SLOW_START));
        assertEquals(80, Connection.pinRecoverySsthresh(28, 80, 5632, MAX_SLOW_START));
    }

    /**
     * <p>The per-stream ceiling still binds: a peak recorded under a more generous
     * ceiling cannot buy exponential growth past what the pipe and heap allow now.
     */
    @Test
    public void theStreamCeilingCapsTheTarget() {
        assertEquals(40, Connection.pinRecoverySsthresh(8, 80, 40, MAX_SLOW_START));
    }

    /**
     * <p>The Tuner's slow-start maximum still binds, whichever of the two caps is
     * smaller.
     */
    @Test
    public void theSlowStartMaximumCapsTheTarget() {
        assertEquals(MAX_SLOW_START, Connection.pinRecoverySsthresh(8, 4096, 5632, MAX_SLOW_START));
    }

    /**
     * <p>The helper only ever lifts. A threshold already above the peak - a
     * connection that has been cut below a threshold it earned earlier - is left
     * alone, so this can never undo a cut.
     */
    @Test
    public void aHigherThresholdIsNeverLowered() {
        assertEquals(64, Connection.pinRecoverySsthresh(64, 17, 5632, MAX_SLOW_START));
        assertEquals(MAX_SLOW_START,
                     Connection.pinRecoverySsthresh(MAX_SLOW_START, 17, 5632, MAX_SLOW_START));
    }

    /**
     * <p>What the lift buys, modelled at the measured round trip: below the
     * threshold growth is a third of the window per round trip, at or above it one
     * message per round trip. From the pinned 28 back to the 80 it has already
     * carried, the threshold the last cut left behind takes 52 round trips - 57
     * seconds at the measured 1.1s - and the raised one takes 4.
     */
    @Test
    public void slowStartReachesThePeakInRoundTripsNotMinutes() {
        int peak = 80;
        int leftByTheCut = Connection.pinRecoverySsthresh(28, 0, 5632, MAX_SLOW_START);
        int raised = Connection.pinRecoverySsthresh(28, peak, 5632, MAX_SLOW_START);
        assertEquals(28, leftByTheCut);
        assertEquals(80, raised);
        assertEquals(52, roundTripsToPeak(28, leftByTheCut, peak));
        assertEquals(4, roundTripsToPeak(28, raised, peak));
    }

    /**
     * <p>Round trips for the window to reach {@code peak}, growing a third of the
     * window per round trip below {@code ssthresh} and one message per round trip at
     * or above it - the two rates the two growth rules actually apply.
     *
     * @param window window to start from, in messages
     * @param ssthresh growth-mode threshold, in messages
     * @param peak window to reach, in messages
     * @return round trips taken, capped at 1000 when the peak is never reached
     */
    private static int roundTripsToPeak(int window, int ssthresh, int peak) {
        for (int rtts = 1; rtts <= 1000; rtts++) {
            window += window >= ssthresh ? 1 : Math.max(1, window / 3);
            if (window >= peak) {return rtts;}
        }
        return 1000;
    }
}

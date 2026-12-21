package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Tests how often a stalled stream is allowed onto another outbound tunnel.
 * <p>The rotation used to be armed on the rising edge of the stall, because it
 * shared that gate with the once-per-episode warning, so a log-volume rule decided
 * how many times a stream could change path and the answer was once. Measured on a
 * live router over 100 minutes: 74 stall episodes produced 23 tunnel moves, and
 * one download retransmitted a single head-of-line packet 60 times across 76s and
 * changed path once, at 31s, then sat on the replacement for the remaining 45s.
 * A handshake in the same file changes path up to three times.
 * <p>The other direction is the one that took a measurement to find: a live router
 * running the per-connection RTO floor logged 6,891 rotations in 38 minutes, at
 * least 1,148 streams behind them at the cap, against 10 byte-level stall
 * detections. Four firings is 5.4s at the 1.1s round trip those paths run, but a
 * fraction of a second on a path whose RTO comes from its own 100ms RTT sample, so
 * the firing count alone is a cadence that changes with the RTO. The clock floor
 * beside it is what makes the rate mean the same thing on both paths.
 *
 * @see Connection#stallRotationDue(int, int, int, int, int, long, long, long)
 * @since 0.9.72+
 */
public class ConnectionStallRotationCadenceTest {

    /** <p>Runs the cadence cases; it holds no state. */
    public ConnectionStallRotationCadenceTest() {}

    /** <p>The shipped spacing and cap, so the tests move with the constants. */
    private static final int SPACING = Connection.STALL_ROTATION_PASSES;
    private static final int MAX = Connection.STALL_ROTATION_MAX;

    /** <p>The shipped clock floor, so the tests move with the constant. */
    private static final long MIN_SPACING_MS = Connection.STALL_ROTATION_MIN_SPACING_MS;

    /** <p>A clock value well past any floor, for the cases about firings only. */
    private static final long NOW = 1_000_000L;

    /** <p>A last rotation long enough ago that the clock floor never binds. */
    private static final long LONG_AGO = NOW - 10 * MIN_SPACING_MS;

    /**
     * <p>The firing-count gate with the clock floor held open, so a case about
     * firings is not also a case about time.
     */
    private static boolean due(int passes, int atLast, int done) {
        return Connection.stallRotationDue(passes, atLast, done, SPACING, MAX,
                                           NOW, LONG_AGO, MIN_SPACING_MS);
    }

    /**
     * <p>The pass that crosses the stall threshold rotates at once - the stream has
     * already waited {@code RETRANSMIT_STALL_MS} for that firing.
     */
    @Test
    public void theFirstStalledPassRotates() {
        // The measured episode: 23 firings in the 31s before the stall verdict.
        assertTrue(due(23, 0, 0));
    }

    /** <p>One firing short of the spacing is not a new path yet. */
    @Test
    public void aPassInsideTheSpacingDoesNotRotate() {
        assertFalse(due(24, 23, 1));
        assertFalse(due(26, 23, 1));
        assertTrue(due(27, 23, 1));
    }

    /**
     * <p>The stall keeps holding, so the stream keeps trying tunnels: the measured
     * 60-send, 76s episode gets one path per {@code SPACING} firings, not one path
     * in total.
     */
    @Test
    public void aStallThatHoldsKeepsChangingPath() {
        int atLast = 0;
        int done = 0;
        for (int passes = 23; passes <= 60; passes++) {
            if (due(passes, atLast, done)) {
                done++;
                atLast = passes;
            }
        }
        assertEquals(MAX, done);
    }

    /** <p>The cap is what bounds an episode, so a stall cannot spend the whole pool. */
    @Test
    public void theCapStopsRotatingOnceSpent() {
        assertFalse(due(1000, 996, MAX));
    }

    /**
     * <p>Forward ACK progress clears the episode, and the recovered stream gets the
     * whole allowance again - a long-lived download must not run out of path
     * changes for good after one bad stretch.
     */
    @Test
    public void aRecoveredStallRotatesAgainFromTheFirstPass() {
        assertTrue(due(41, 0, 0));
    }

    /**
     * <p>The spacing counts firings, not time: RTO doubling stretches the gap between
     * firings on a lossy path, and the trial each tunnel gets has to track the
     * path's own round trip rather than a wall clock.
     */
    @Test
    public void theSpacingIsFiringsNotElapsed() {
        assertFalse(due(23 + SPACING - 1, 23, 1));
        assertTrue(due(23 + SPACING, 23, 1));
    }

    /**
     * <p>The warning stays on the edge while the rotation is level-triggered - the
     * two rules no longer share one gate.
     */
    @Test
    public void theWarningStaysOncePerEpisode() {
        assertTrue(due(27, 23, 1));
        assertTrue(Connection.shouldLogStallEdge(true, false));
        assertFalse(Connection.shouldLogStallEdge(true, true));
    }

    /**
     * <p>The first ask of an episode is not held by the clock floor: the stream has
     * already run the whole stall threshold without forward ACK progress before
     * this firing, so delaying the first path change costs recovery time and buys
     * no evidence.
     */
    @Test
    public void theFloorDoesNotDelayTheFirstAsk() {
        assertTrue(Connection.stallRotationDue(23, 0, 0, SPACING, MAX,
                                               NOW, 0, MIN_SPACING_MS));
    }

    /**
     * <p>A repeat asked for before the floor has passed is held. This is the fast
     * path the firing count cannot rate-limit: at a 100ms RTO, {@code SPACING}
     * firings is 400ms, so the whole allowance would go on six tunnels inside
     * 2.4s, each abandoned before it had a round trip and a half to answer.
     */
    @Test
    public void theFloorHoldsARepeatOnAFastPath() {
        long rto = 100;
        long lastRotation = NOW;
        long nextFiring = NOW + SPACING * rto;
        assertFalse(Connection.stallRotationDue(SPACING, 0, 1, SPACING, MAX,
                                                nextFiring, lastRotation, MIN_SPACING_MS));
    }

    /**
     * <p>The floor does not bind on the paths this was tuned against: four firings
     * at the 1.35s round trip a live router measured (5.4s for 23 firings in 31s)
     * is already past it, so an ordinary stall keeps the cadence it has.
     */
    @Test
    public void theFloorDoesNotBindOnAnOrdinaryPath() {
        long rto = 1350;
        long lastRotation = NOW;
        long nextFiring = NOW + SPACING * rto;
        assertTrue(Connection.stallRotationDue(SPACING, 0, 1, SPACING, MAX,
                                               nextFiring, lastRotation, MIN_SPACING_MS));
    }

    /**
     * <p>The rate, not the firing count, is what the floor bounds: replaying a fast
     * path's firings at 100ms apart, the episode still spends its whole allowance,
     * but no sooner than one floor per rotation. Six rotations take at least five
     * floors, so a stream cannot change tunnel six times in under ten seconds.
     */
    @Test
    public void aFastPathSpendsItsAllowanceOverFloorsNotFirings() {
        long rto = 100;
        long now = 0;
        int passes = 0;
        int atLast = 0;
        int done = 0;
        long lastRotation = 0;
        long firstAt = -1;
        long lastAt = -1;
        while (done < MAX && passes < 10_000) {
            now += rto;
            passes++;
            if (Connection.stallRotationDue(passes, atLast, done, SPACING, MAX,
                                            now, lastRotation, MIN_SPACING_MS)) {
                if (firstAt < 0) {
                    firstAt = now;
                }
                lastAt = now;
                done++;
                atLast = passes;
                lastRotation = now;
            }
        }
        assertEquals(MAX, done);
        assertEquals((MAX - 1) * MIN_SPACING_MS, lastAt - firstAt);
    }

    /**
     * <p>A recovered episode clears the clock as well as the firing count and the
     * allowance, so the next stall's first path change is not held back by the
     * floor the previous one left behind.
     */
    @Test
    public void aRecoveredEpisodeClearsTheFloor() {
        assertTrue(Connection.stallRotationDue(41, 0, 0, SPACING, MAX,
                                               NOW, 0, MIN_SPACING_MS));
        // And the floor is what the reset removed: the same firing held at a
        // rotation timestamp one ms short of it.
        assertFalse(Connection.stallRotationDue(41, 0, 0, SPACING, MAX,
                                                NOW, NOW - MIN_SPACING_MS + 1,
                                                MIN_SPACING_MS));
    }

    /** <p>The floor is a duration, so a spacing of zero asks for the firing gate alone. */
    @Test
    public void aZeroFloorLeavesTheFiringGateAlone() {
        assertTrue(Connection.stallRotationDue(27, 23, 1, SPACING, MAX,
                                               NOW, NOW, 0));
    }
}

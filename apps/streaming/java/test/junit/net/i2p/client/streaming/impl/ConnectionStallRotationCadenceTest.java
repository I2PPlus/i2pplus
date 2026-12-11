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
 *
 * @see Connection#stallRotationDue(int, int, int, int, int)
 * @since 0.9.72+
 */
public class ConnectionStallRotationCadenceTest {

    /** <p>The shipped spacing and cap, so the tests move with the constants. */
    private static final int SPACING = Connection.STALL_ROTATION_PASSES;
    private static final int MAX = Connection.STALL_ROTATION_MAX;

    /**
     * <p>The pass that crosses the stall threshold rotates at once - the stream has
     * already waited {@code RETRANSMIT_STALL_MS} for that firing.
     */
    @Test
    public void theFirstStalledPassRotates() {
        // The measured episode: 23 firings in the 31s before the stall verdict.
        assertTrue(Connection.stallRotationDue(23, 0, 0, SPACING, MAX));
    }

    /** <p>One firing short of the spacing is not a new path yet. */
    @Test
    public void aPassInsideTheSpacingDoesNotRotate() {
        assertFalse(Connection.stallRotationDue(24, 23, 1, SPACING, MAX));
        assertFalse(Connection.stallRotationDue(26, 23, 1, SPACING, MAX));
        assertTrue(Connection.stallRotationDue(27, 23, 1, SPACING, MAX));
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
            if (Connection.stallRotationDue(passes, atLast, done, SPACING, MAX)) {
                done++;
                atLast = passes;
            }
        }
        assertEquals(MAX, done);
    }

    /** <p>The cap is what bounds an episode, so a stall cannot spend the whole pool. */
    @Test
    public void theCapStopsRotatingOnceSpent() {
        assertFalse(Connection.stallRotationDue(1000, 996, MAX, SPACING, MAX));
    }

    /**
     * <p>Forward ACK progress clears the episode, and the recovered stream gets the
     * whole allowance again - a long-lived download must not run out of path
     * changes for good after one bad stretch.
     */
    @Test
    public void aRecoveredStallRotatesAgainFromTheFirstPass() {
        assertTrue(Connection.stallRotationDue(41, 0, 0, SPACING, MAX));
    }

    /**
     * <p>The spacing counts firings, not time: RTO doubling stretches the gap between
     * firings on a lossy path, and the trial each tunnel gets has to track the
     * path's own round trip rather than a wall clock.
     */
    @Test
    public void theSpacingIsFiringsNotElapsed() {
        assertFalse(Connection.stallRotationDue(23 + SPACING - 1, 23, 1, SPACING, MAX));
        assertTrue(Connection.stallRotationDue(23 + SPACING, 23, 1, SPACING, MAX));
    }

    /**
     * <p>The warning stays on the edge while the rotation is level-triggered - the
     * two rules no longer share one gate.
     */
    @Test
    public void theWarningStaysOncePerEpisode() {
        assertTrue(Connection.stallRotationDue(27, 23, 1, SPACING, MAX));
        assertTrue(Connection.shouldLogStallEdge(true, false));
        assertFalse(Connection.shouldLogStallEdge(true, true));
    }
}

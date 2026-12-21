package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Which retransmits record the window they are about to cut.
 *
 * <p>{@code stream.con.windowSizeAtCongestion} is the Tuner's only measurement of
 * how wide a stream's window actually gets, and the binding gate built on it asks one
 * question before lowering a ceiling: is any stream anywhere near it. A retransmit is
 * the one moment that window is known, and {@code ResendPacketEvent.retransmit()}
 * cuts it in two places while sampling in only one. The choke path - the peer asked
 * for a delay, the window goes to 1 - cut without recording, so every congestion
 * episode that arrived as a choke was invisible to the gate. Measured live the stat
 * carried 7 events in a minute, and a minute with no events reads NaN, which the gate
 * can only fall back on as "no evidence".
 *
 * <p>Both helpers are pure, so no router is required.
 *
 * @since 0.9.72+
 */
public class ConnectionWindowCutSamplingTest {

    /** <p>Runs the sampling cases; it holds no state. */
    public ConnectionWindowCutSamplingTest() {}

    /** <p>A sequence past the last cut, the case that is entitled to cut again. */
    private static final long PAST = 101L;

    /** <p>Highest unacked sequence at the previous cut. */
    private static final long LAST = 100L;

    /**
     * <p>The regression. A choked peer cuts the window to 1 on every retransmit,
     * whether or not anything has been acknowledged since the last cut, and the old
     * code sampled only the acknowledged case - so the widest cut of all, the one to
     * 1, was the one that never reached the stat.
     */
    @Test
    public void aChokeIsSampledEvenWithNoAckProgress() {
        assertTrue(Connection.recordsWindowCut(true, false, LAST, LAST));
        // and a sequence number that has not moved at all still cuts, still samples
        assertTrue(Connection.recordsWindowCut(true, false, 0L, LAST));
        // the guard that suppresses the dup path has no hold over the choke path
        assertTrue(Connection.recordsWindowCut(true, false, 1L, Long.MAX_VALUE));
    }

    /**
     * <p>The dup path keeps its once-per-window guard exactly as it was: an ACK since
     * the last cut and a sequence past the highest unacked at that cut. Nothing about
     * when the window is cut changed - only what is recorded before the cut.
     */
    @Test
    public void theDupPathNeedsAckProgressPastTheLastCut() {
        assertTrue(Connection.recordsWindowCut(false, true, PAST, LAST));
        assertFalse(Connection.recordsWindowCut(false, false, PAST, LAST));
        // exactly at the last cut is not past it
        assertFalse(Connection.recordsWindowCut(false, true, LAST, LAST));
        assertFalse(Connection.recordsWindowCut(false, true, LAST - 1, LAST));
    }

    /**
     * <p>A retransmit that cuts nothing records nothing. Sampling unconditionally
     * would turn the stat into a sample of the window at every resend, which is a
     * different quantity from the window a congestion response was cutting, and would
     * bury the two real cuts in resend traffic.
     */
    @Test
    public void aRetransmitThatCutsNothingRecordsNothing() {
        assertFalse(Connection.recordsWindowCut(false, false, LAST, LAST));
        assertFalse(Connection.recordsWindowCut(false, false, PAST, LAST));
    }

    /**
     * <p>The two predicates cannot drift: the sampling decision is the union of the
     * two cut paths, so a window cut is recorded and an uncut window is not. Pinning
     * the union is what stops a future edit adding a third cut path that samples
     * nothing.
     */
    @Test
    public void samplingCoversExactlyTheCutPaths() {
        for (boolean choked : new boolean[] {true, false}) {
            for (boolean acked : new boolean[] {true, false}) {
                for (long seq : new long[] {0L, LAST, PAST}) {
                    boolean cuts = choked ||
                                   Connection.cutsWindowOncePerWindow(acked, seq, LAST);
                    assertEquals("choked=" + choked + " acked=" + acked + " seq=" + seq,
                                 cuts, Connection.recordsWindowCut(choked, acked, seq, LAST));
                }
            }
        }
    }
}

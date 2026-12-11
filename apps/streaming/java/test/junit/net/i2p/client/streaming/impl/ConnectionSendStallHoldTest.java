package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the decision about what a send-side stall proves: a stalled
 * head-of-line packet with the peer still answering is a recoverable stall, not
 * a dead connection, and only a stall the peer has also gone silent on closes
 * the stream. Measured on a live router, all 20 stall episodes in 48 minutes of
 * an IRC session kept receiving from the peer and 388 of 394 episodes ended
 * with no disconnect - the force-disconnect was the harm.
 *
 * @since 0.9.72+
 */
public class ConnectionSendStallHoldTest {

    private static final long BUDGET = 90_000L;
    private static final int WINDOW = 120_000;
    private static final long ANCHOR = 100_000L;

    /** <p>Not past the stall budget: nothing to decide, whatever the peer is doing. */
    @Test
    public void notStalledIsNeverFatal() {
        assertFalse(Connection.sendStallIsFatal(BUDGET, ANCHOR + BUDGET, ANCHOR,
                                                0, WINDOW));
        assertFalse(Connection.sendStallIsFatal(BUDGET, ANCHOR + BUDGET - 1, ANCHOR,
                                                ANCHOR - 10_000L, WINDOW));
    }

    /** <p>The measured IRC shape: 321s of stall, a line from the peer 30s ago. */
    @Test
    public void stallWithPeerAnsweringHoldsTheStream() {
        long now = ANCHOR + 321_000L;
        assertFalse(Connection.sendStallIsFatal(320_000L, now, ANCHOR,
                                                now - 30_000L, 320_000));
    }

    /** <p>Stall plus a peer silent past the inactivity window: both directions dead. */
    @Test
    public void stallWithSilentPeerCloses() {
        long now = ANCHOR + BUDGET + 1;
        assertTrue(Connection.sendStallIsFatal(BUDGET, now, ANCHOR,
                                               now - WINDOW - 1, WINDOW));
    }

    /** <p>A peer on the window boundary is still a live peer. */
    @Test
    public void stallWithPeerOnWindowBoundaryHolds() {
        long now = ANCHOR + BUDGET + 1;
        assertFalse(Connection.sendStallIsFatal(BUDGET, now, ANCHOR,
                                                now - WINDOW, WINDOW));
    }

    /**
     * <p>A remote that has never sent anything is not a live peer - holding on it
     * would make the backstop unreachable.
     */
    @Test
    public void neverHeardFromPeerIsFatal() {
        long now = ANCHOR + BUDGET + 1;
        assertTrue(Connection.sendStallIsFatal(BUDGET, now, ANCHOR, 0, WINDOW));
        assertTrue(Connection.sendStallIsFatal(BUDGET, now, ANCHOR, -1, WINDOW));
    }

    /** <p>A disabled stall budget disables the whole check. */
    @Test
    public void disabledBudgetNeverCloses() {
        long now = ANCHOR + 10L * BUDGET;
        assertFalse(Connection.sendStallIsFatal(0, now, ANCHOR, now - WINDOW - 1, WINDOW));
        assertFalse(Connection.sendStallIsFatal(-1, now, ANCHOR, 0, WINDOW));
    }

    /** <p>An unknown anchor leaves the stall unmeasurable, so nothing is closed. */
    @Test
    public void unknownAnchorNeverCloses() {
        long now = 900_000L;
        assertFalse(Connection.sendStallIsFatal(BUDGET, now, 0, 0, WINDOW));
        assertFalse(Connection.sendStallIsFatal(BUDGET, now, -1, now - WINDOW - 1, WINDOW));
    }

    /**
     * <p>The same stream moves from held to closed as the peer falls silent - the
     * hold is a delay, not a licence to hang forever.
     */
    @Test
    public void holdBecomesFatalWhenThePeerGoesSilent() {
        long stalledAt = ANCHOR + BUDGET + 1;
        long lastHeard = ANCHOR + BUDGET - 5_000L;
        // one window after the peer last spoke: still held
        assertFalse(Connection.sendStallIsFatal(BUDGET, lastHeard + WINDOW, lastHeard,
                                                lastHeard, WINDOW));
        // one ms past it: closed
        assertTrue(Connection.sendStallIsFatal(BUDGET, lastHeard + WINDOW + 1, lastHeard,
                                               lastHeard, WINDOW));
    }

    /**
     * <p>A disarmed inactivity window proves no silence, so the stall alone never
     * closes. The caller cannot reach this with a disarmed window - it floors it
     * through {@link Connection#effectiveInactivityTimeout(int, int)} - and the
     * helper stays consistent with {@link Connection#remoteSilentTooLong(long, int, long)}.
     */
    @Test
    public void disarmedWindowProvesNoSilence() {
        long now = ANCHOR + BUDGET + 1;
        assertFalse(Connection.sendStallIsFatal(BUDGET, now, ANCHOR, now - 1_000L, 0));
        assertFalse(Connection.sendStallIsFatal(BUDGET, now, ANCHOR, now - 1_000L, -1));
    }
}

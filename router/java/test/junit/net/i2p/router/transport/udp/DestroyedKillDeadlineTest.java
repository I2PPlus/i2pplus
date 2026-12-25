package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>When a destroyed peer state is removed after the peer answers our
 * TERMINATION with a TERMINATION of its own. The peer's packets are not
 * duplicate-checked on purpose, so a reply that restarts the wait each time lets
 * a chatty peer hold the state, its timers and its two crypto channels open for
 * as long as it keeps talking.
 */
public class DestroyedKillDeadlineTest {

    /** <p>A time to start from, away from 0 so an epoch bug cannot pass. */
    private static final long NOW = 1_700_000_000_000L;

    /** <p>The window the first reply opens. */
    private static final long WINDOW = 15 * 1000L;

    /**
     * <p>Holds the deadline cases - JUnit builds one instance per test method,
     * and the cases read no state from it.
     */
    public DestroyedKillDeadlineTest() {
    }

    /**
     * <p>The first reply fixes the deadline one window from then.
     */
    @Test
    public void testFirstReplyFixesTheDeadline() {
        assertEquals(NOW + WINDOW, PeerStateDestroyed.killDeadline(0, NOW));
    }

    /**
     * <p>A replay does not move the deadline, so the removal cannot be pushed out
     * by repeating the same TERMINATION.
     */
    @Test
    public void testReplayKeepsTheDeadline() {
        long deadline = PeerStateDestroyed.killDeadline(0, NOW);
        assertEquals(deadline, PeerStateDestroyed.killDeadline(deadline, NOW + 1000L));
        assertEquals(deadline, PeerStateDestroyed.killDeadline(deadline, NOW + 14_000L));
    }

    /**
     * <p>A reply after the deadline has passed keeps it, and the caller removes
     * the state on the spot rather than waiting another window.
     */
    @Test
    public void testLateReplyDoesNotReopenTheWindow() {
        long deadline = NOW + WINDOW;
        long now = NOW + WINDOW + 5000L;
        assertEquals(deadline, PeerStateDestroyed.killDeadline(deadline, now));
        assertEquals(0, Math.max(0, deadline - now));
    }
}

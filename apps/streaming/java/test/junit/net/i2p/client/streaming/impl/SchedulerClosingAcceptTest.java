package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doReturn;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.MockitoJUnit;
import org.mockito.junit.MockitoRule;

import net.i2p.I2PAppContext;
import net.i2p.util.Clock;

/**
 * <p>Which connections the closing scheduler takes, and which it hands on.
 *
 * <p>The predicate admits a connection whose only CLOSE is the one it received, but the
 * window was measured from the CLOSE this side sent, and that stamp is 0 when we never
 * sent one - so the elapsed time was the whole epoch and the connection was refused
 * here, at the closed scheduler (which requires a CLOSE we sent) and at the dead one
 * (which requires a scheduled disconnect). The chooser then falls back to its null
 * scheduler and every task that connection queues runs nothing: the ACK for the peer's
 * CLOSE, the retransmit of our own unacked data, our own CLOSE. One live router logged
 * 744 of those rows in a ring window, 708 of them for a single peer.
 *
 * @since 0.9.72+
 */
public class SchedulerClosingAcceptTest {

    /** <p>Mockito's rule, so the mocked clock and connection are reset per case. */
    @Rule public MockitoRule rule = MockitoJUnit.rule();

    /** <p>Context the scheduler runs under, with the clock replaced below. */
    @Spy protected I2PAppContext context = I2PAppContext.getGlobalContext();
    /** <p>Fixed clock so the window is measured against a known now. */
    @Mock protected Clock clock;
    /** <p>The connection under test, state by state. */
    @Mock protected Connection con;

    /** <p>A time to start from, away from 0 so an epoch bug cannot pass. */
    private static final long NOW = 1_700_000_000_000L;

    /**
     * <p>Installs the fixed clock in the context the scheduler reads.
     * <p>The scheduler takes its "now" from the context, not from the test, and the context's
     * clock carries the offset the router's timestamp sync left on it - measured at 64ms on a
     * development system. A case that sits exactly on the edge of the teardown window then
     * lands on the wrong side of it, and only when some other test has run first to leave that
     * offset behind.
     */
    @Before
    public void installTheFixedClock() {
        doReturn(clock).when(context).clock();
    }

    /** <p>How long a closed connection is kept around, as the router runs it. */
    private static final long TIMEOUT = 60_000L;

    /**
     * <p>Runs the accept cases; holds no state.
     */
    public SchedulerClosingAcceptTest() {}

    /**
     * <p>Calls the decision at the shared now and window, so each case reads as the
     * connection state it is about.
     *
     * @param closeSentOn when we sent our CLOSE, 0 if we never sent one
     * @param closeReceivedOn when the peer's CLOSE arrived, 0 if none did
     * @param resetSent true if we sent a RESET
     * @param resetReceived true if a RESET arrived
     * @param unackedReceived packets the peer has not ACKed
     * @param unackedSent packets we have not ACKed
     * @return true if the closing scheduler owns the connection
     */
    private static boolean closing(long closeSentOn, long closeReceivedOn, boolean resetSent,
                                   boolean resetReceived, int unackedReceived, int unackedSent) {
        return SchedulerClosing.accepts(NOW, closeSentOn, closeReceivedOn, resetSent, resetReceived,
                                        unackedReceived, unackedSent, TIMEOUT);
    }

    /**
     * <p>A CLOSE received with none sent is the case the window used to lose: the
     * window is measured from the CLOSE that exists, and either direction having
     * unacked packets is enough work for this scheduler.
     */
    @Test
    public void aCloseReceivedWithoutOneSentIsAccepted() {
        long received = NOW - 10_000L;
        assertTrue(closing(0, received, false, false, 0, 3));
        assertTrue(closing(0, received, false, false, 2, 0));
        // Received a long time ago, but still inside the window.
        assertTrue(closing(0, NOW - TIMEOUT + 1, false, false, 1, 0));
    }

    /**
     * <p>A CLOSE we sent behaves exactly as before: the window starts there, whether or
     * not the peer has closed too, so no connection this scheduler already owned
     * changes hands.
     */
    @Test
    public void aCloseSentStillStartsTheWindowThere() {
        assertTrue(closing(NOW - 10_000L, 0, false, false, 0, 3));
        assertFalse(closing(NOW - TIMEOUT, 0, false, false, 0, 3));
        // Both sides closed: the sent stamp wins, so a later CLOSE from the peer does
        // not extend a window that has already run out.
        assertFalse(closing(NOW - TIMEOUT, NOW - 1, false, false, 1, 1));
    }

    /**
     * <p>No CLOSE in either direction is not a closing connection, whatever the rest of
     * the state says.
     */
    @Test
    public void noCloseInEitherDirectionIsNotClosing() {
        assertFalse(closing(0, 0, false, false, 5, 5));
    }

    /**
     * <p>A RESET ends the close handshake: we sent one, or one arrived. Either way the
     * dead or hard-disconnected scheduler owns the connection, not this one.
     */
    @Test
    public void aResetHandsTheConnectionToAnotherScheduler() {
        long received = NOW - 10_000L;
        assertFalse(closing(0, received, true, false, 3, 3));
        assertFalse(closing(0, received, false, true, 3, 3));
        assertFalse(closing(NOW - 10_000L, 0, true, true, 3, 3));
    }

    /**
     * <p>Nothing unacked in either direction is nothing for this scheduler to do, even
     * mid-close.
     */
    @Test
    public void nothingUnackedIsNothingToDo() {
        assertFalse(closing(NOW - 10_000L, 0, false, false, 0, 0));
        assertFalse(closing(0, NOW - 10_000L, false, false, 0, 0));
    }

    /**
     * <p>The window is exclusive at the timeout: one ms short of it is still closing, at
     * it the connection is dead. A negative elapsed time, from a clock that moved back
     * under a stamp, is inside the window rather than outside it.
     */
    @Test
    public void theWindowEndsAtTheTimeout() {
        assertTrue(closing(0, NOW - 1, false, false, 1, 0));
        assertFalse(closing(0, NOW - TIMEOUT, false, false, 1, 0));
        assertFalse(closing(0, NOW - TIMEOUT - 1, false, false, 1, 0));
        // Clock skew: the stamp is ahead of now.
        assertTrue(closing(0, NOW + 5_000L, false, false, 1, 0));
        // A zero window admits nothing, and a stamp of 0 means "never", not "the epoch".
        assertFalse(SchedulerClosing.accepts(NOW, 0, NOW, false, false, 5, 5, 0));
    }

    /**
     * <p>The same case through the real accept(Connection) path, with the scheduler the
     * chooser builds: a CLOSE arrived, we have not answered with one of our own, and the
     * peer still has our data unacked. This is the state that used to reach the chooser's
     * null scheduler, where the connection's every task ran nothing.
     */
    @Test
    public void aCloseReceivedWithoutOneSentIsAcceptedOnARealConnection() {
        long now = System.currentTimeMillis();
        doReturn(now).when(clock).now();
        doReturn(0L).when(con).getCloseSentOn();
        doReturn(now - 10_000L).when(con).getCloseReceivedOn();
        doReturn(false).when(con).getResetSent();
        doReturn(false).when(con).getResetReceived();
        doReturn(0).when(con).getUnackedPacketsReceived();
        doReturn(3).when(con).getUnackedPacketsSent();
        assertTrue(new SchedulerClosing(context).accept(con));
    }

    /**
     * <p>And the same connection past the TIME-WAIT window is handed on, so the fix does
     * not hold a closed connection here for ever.
     */
    @Test
    public void aCloseReceivedLongAgoIsHandedOn() {
        long now = System.currentTimeMillis();
        doReturn(now).when(clock).now();
        doReturn(0L).when(con).getCloseSentOn();
        doReturn(now - Connection.getDisconnectTimeout()).when(con).getCloseReceivedOn();
        doReturn(false).when(con).getResetSent();
        doReturn(false).when(con).getResetReceived();
        doReturn(1).when(con).getUnackedPacketsReceived();
        doReturn(0).when(con).getUnackedPacketsSent();
        assertFalse(new SchedulerClosing(context).accept(con));
    }
}

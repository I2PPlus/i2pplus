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
 * <p>Which connections the hard-disconnect scheduler keeps during TIME-WAIT.
 *
 * <p>The window used to start at the CLOSE stamp, falling back to the RESET stamp only
 * when a RESET had been sent. A hard disconnect that sent neither - the teardown skips
 * the RESET when we never received a packet from the peer - left the stamp at 0, so the
 * elapsed time read as the whole epoch and the connection was refused here and at the
 * dead scheduler (which needs the timeout to have passed). The chooser then falls back
 * to its null scheduler, and every task that connection queues runs nothing.
 *
 * @since 0.9.72+
 */
public class SchedulerHardDisconnectedAcceptTest {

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

    /** <p>The TIME-WAIT window, as the router runs it. */
    private static final long TIMEOUT = 60_000L;

    /**
     * <p>Installs the fixed clock in the context the scheduler reads.
     * <p>The scheduler takes its "now" from the context, not from the test, and the context's
     * clock carries the offset the router's timestamp sync left on it - measured at 64ms on a
     * development system. A case that sits exactly on the edge of the TIME-WAIT window then
     * lands on the wrong side of it, and only when some other test has run first to leave that
     * offset behind.
     */
    @Before
    public void installTheFixedClock() {
        doReturn(clock).when(context).clock();
    }

    /**
     * <p>Runs the accept cases; holds no state.
     */
    public SchedulerHardDisconnectedAcceptTest() {}

    /**
     * <p>Calls the decision at the shared now and window, so each case reads as the
     * teardown state it is about.
     *
     * @param hardDisconnected true if we tore the connection down locally
     * @param resetSent true if we sent a RESET
     * @param resetReceived true if a RESET arrived
     * @param resetSentOn when we sent the RESET, 0 if we never did
     * @param closeSentOn when we sent a CLOSE, 0 if we never sent one
     * @param disconnectScheduledOn when TIME-WAIT opened, 0 if it never did
     * @return true if this scheduler owns the connection
     */
    private static boolean held(boolean hardDisconnected, boolean resetSent, boolean resetReceived,
                                long resetSentOn, long closeSentOn, long disconnectScheduledOn) {
        return SchedulerHardDisconnected.accepts(NOW, hardDisconnected, resetSent, resetReceived,
                                                 resetSentOn, closeSentOn, disconnectScheduledOn,
                                                 TIMEOUT);
    }

    /**
     * <p>A hard disconnect that sent neither a RESET nor a CLOSE still opened a
     * TIME-WAIT window, and that window is what this scheduler is for: the moment the
     * disconnect was scheduled starts it.
     */
    @Test
    public void aTeardownWithNoResetAndNoCloseIsStillHeld() {
        assertTrue(held(true, false, false, 0, 0, NOW - 10_000L));
        // One ms before the window ends, it is still this scheduler's connection.
        assertTrue(held(true, false, false, 0, 0, NOW - TIMEOUT + 1));
        // Once the window has run out, the dead scheduler takes over.
        assertFalse(held(true, false, false, 0, 0, NOW - TIMEOUT));
    }

    /**
     * <p>No teardown stamp at all means no window to wait out - the connection went
     * straight to disconnectComplete() - so nothing here owns it.
     */
    @Test
    public void noTeardownStampOpensNoWindow() {
        assertFalse(held(true, false, false, 0, 0, 0));
        assertFalse(held(false, false, false, 0, 0, NOW - 1));
    }

    /**
     * <p>A RESET we sent starts the window at its own stamp, exactly as before, and a
     * RESET is enough on its own without the hard-disconnect flag.
     */
    @Test
    public void aResetSentStartsTheWindowAtTheReset() {
        assertTrue(held(false, true, false, NOW - 10_000L, 0, 0));
        assertFalse(held(false, true, false, NOW - TIMEOUT, 0, 0));
        // The RESET stamp wins over an older CLOSE stamp: the later event is the
        // teardown, and the window must run from it.
        assertTrue(held(true, true, false, NOW - 10_000L, NOW - TIMEOUT - 5_000L, 0));
    }

    /**
     * <p>With no RESET sent, a CLOSE we sent starts the window, as it always did.
     */
    @Test
    public void aCloseSentStartsTheWindowAtTheClose() {
        assertTrue(held(true, false, false, 0, NOW - 10_000L, 0));
        assertFalse(held(true, false, false, 0, NOW - TIMEOUT, 0));
    }

    /**
     * <p>A RESET received ends the close handshake, so the connection is held here
     * whatever the stamps say - the rule the scheduler already had.
     */
    @Test
    public void aResetReceivedAcceptsOnItsOwn() {
        assertTrue(held(false, false, true, 0, 0, 0));
        assertTrue(SchedulerHardDisconnected.accepts(NOW, false, false, true, 0, 0, 0, 0));
    }

    /**
     * <p>Neither a local hard disconnect nor a RESET we sent is not a teardown at all,
     * so an ordinary connection is left to the schedulers that own its state.
     */
    @Test
    public void anOrdinaryConnectionIsNotATeardown() {
        assertFalse(held(false, false, false, 0, NOW - 1, NOW - 1));
        assertFalse(held(false, false, false, NOW - 1, 0, NOW - 1));
    }

    /**
     * <p>The same case through the real accept(Connection) path: we tore the connection
     * down, the teardown sent no RESET because no packet had arrived from the peer, and
     * no CLOSE was sent either. The TIME-WAIT window is the only stamp that exists, and
     * it is the one this scheduler is meant to wait out.
     */
    @Test
    public void aTeardownThatSentNothingIsStillHeldOnARealConnection() {
        long now = System.currentTimeMillis();
        doReturn(now).when(clock).now();
        doReturn(true).when(con).getHardDisconnected();
        doReturn(false).when(con).getResetSent();
        doReturn(false).when(con).getResetReceived();
        doReturn(0L).when(con).getResetSentOn();
        doReturn(0L).when(con).getCloseSentOn();
        doReturn(now - 10_000L).when(con).getDisconnectScheduledOn();
        assertTrue(new SchedulerHardDisconnected(context).accept(con));
    }

    /**
     * <p>And once that window has run out the connection is handed to the dead scheduler,
     * so holding it here does not extend TIME-WAIT.
     */
    @Test
    public void aTeardownPastTheWindowIsHandedOn() {
        long now = System.currentTimeMillis();
        doReturn(now).when(clock).now();
        doReturn(true).when(con).getHardDisconnected();
        doReturn(false).when(con).getResetSent();
        doReturn(false).when(con).getResetReceived();
        doReturn(0L).when(con).getResetSentOn();
        doReturn(0L).when(con).getCloseSentOn();
        doReturn(now - Connection.getDisconnectTimeout()).when(con).getDisconnectScheduledOn();
        assertFalse(new SchedulerHardDisconnected(context).accept(con));
    }
}

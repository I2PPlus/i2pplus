package net.i2p.client.streaming.impl;

import net.i2p.I2PAppContext;

/**
 * <p>Scheduler used after we've locally done a hard disconnect,
 * but the final timeout hasn't passed.</p>
 * <h2>Entry conditions:</h2>
 * <ul>
 * <li>Locally disconnected hard.</li>
 * <li>Less than the final timeout period has passed since the last ACK.</li>
 * </ul>
 * <h2>Events:</h2>
 * <ul>
 * <li>Packets received</li>
 * <li>RESET received</li>
 * <li>Message sending fails (error talking to the session)</li>
 * </ul>
 * <h2>Next states:</h2>
 * <ul>
 * <li>{@link SchedulerDead dead} - after the final timeout passes</li>
 * </ul>
 *
 */
class SchedulerHardDisconnected extends SchedulerImpl {

    /**
     * <p>Hands the application context to the superclass.
     *
     * @param ctx application context the connection scheduler runs under
     */
    public SchedulerHardDisconnected(I2PAppContext ctx) {
        super(ctx);
    }

    /**
     * <p>Accept connections that have been locally hard disconnected or
     * sent a RESET, and the final timeout hasn't passed.
     *
     * @param con the connection to check
     * @return true if the connection is in the hard disconnected state
     */
    public boolean accept(Connection con) {
        if (con == null) return false;
        return accepts(_context.clock().now(), con.getHardDisconnected(), con.getResetSent(),
                       con.getResetReceived(), con.getResetSentOn(), con.getCloseSentOn(),
                       con.getDisconnectScheduledOn(), Connection.getDisconnectTimeout());
    }

    /**
     * <p>Pure decision: is this connection a teardown still inside its TIME-WAIT window?
     * <p>The window starts at whichever teardown stamp exists - the RESET we sent, the
     * CLOSE we sent, or the moment the disconnect was scheduled. It used to start at the
     * CLOSE stamp alone, falling back to the RESET stamp only when a RESET had been sent,
     * so a hard disconnect that sent neither - {@link Connection#disconnect disconnect(false)}
     * skips the RESET when we never received a packet from the peer - left the stamp at 0,
     * the elapsed time read as the whole epoch, and the connection was refused here and at
     * {@link SchedulerDead} (which needs the timeout to have passed). The chooser then
     * falls back to its null scheduler and every task this connection queues runs nothing.
     * <p>A RESET received ends the close handshake outright, as before.
     *
     * @param now the current time, in ms
     * @param hardDisconnected true if we tore the connection down locally
     * @param resetSent true if we sent a RESET - its stamp then starts the window
     * @param resetReceived true if a RESET arrived, which accepts on its own
     * @param resetSentOn when we sent the RESET, 0 if we never did
     * @param closeSentOn when we sent a CLOSE, 0 if we never sent one
     * @param disconnectScheduledOn when the TIME-WAIT window opened, 0 if it never did
     * @param disconnectTimeout how long the TIME-WAIT window runs, in ms
     * @return true if this scheduler owns the connection
     * @since 0.9.72+
     */
    static boolean accepts(long now, boolean hardDisconnected, boolean resetSent,
                           boolean resetReceived, long resetSentOn, long closeSentOn,
                           long disconnectScheduledOn, long disconnectTimeout) {
        if (resetReceived) {return true;}
        if (!hardDisconnected && !resetSent) {return false;}
        long anchor = resetSentOn > 0 ? resetSentOn :
                      closeSentOn > 0 ? closeSentOn : disconnectScheduledOn;
        return anchor > 0 && now - anchor < disconnectTimeout;
    }

    /**
     * <p>Handle an event on a hard-disconnected connection. No-op since
     * timeout is handled by the simpleTimer.
     *
     * @param con the connection that had an event
     */
    public void eventOccurred(Connection con) {
        // noop - timeout handled by the simpleTimer
    }
}

package net.i2p.client.streaming.impl;

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;

/**
 * <p>Scheduler used for after both SYNs have been ACKed and both sides
 * have closed the stream, but either we haven't ACKed their close or
 * they haven't ACKed ours.</p>
 * <h2>Entry conditions:</h2>
 * <ul>
 * <li>At least one side has initiated close.</li>
 * <li>At least one direction has not ACKed the close.</li>
 * </ul>
 * <h2>Events:</h2>
 * <ul>
 * <li>Packets received (which may or may not ACK the ones sent)</li>
 * <li>RESET received</li>
 * <li>Message sending fails (error talking to the session)</li>
 * <li>Message sending fails (too many resends)</li>
 * </ul>
 * <h2>Next states:</h2>
 * <ul>
 * <li>{@link SchedulerClosed closed} - after both sending and receiving ACKs on the CLOSE</li>
 * <li>{@link SchedulerDead dead} - after sending or receiving a RESET</li>
 * </ul>
 *
 */
class SchedulerClosing extends SchedulerImpl {

    /**
     * <p>Creates the closing-connection scheduler for the given application context.
     *
     * @param ctx application context supplying the transport and clock
     */
    public SchedulerClosing(I2PAppContext ctx) {
        super(ctx);
    }

    /**
     * <p>Accept connections where a CLOSE has happened in at least one direction
     * and the other side has not ACKed it.
     *
     * @param con the connection to check
     * @return true if the connection is in the closing state
     */
    @Override
    public boolean accept(Connection con) {
        if (con == null)
            return false;
        return accepts(_context.clock().now(), con.getCloseSentOn(), con.getCloseReceivedOn(),
                       con.getResetSent(), con.getResetReceived(),
                       con.getUnackedPacketsReceived(), con.getUnackedPacketsSent(),
                       Connection.getDisconnectTimeout());
    }

    /**
     * <p>Pure decision: does this connection still have close work for this scheduler?
     * <p>The window runs from whichever CLOSE exists. The predicate has always admitted
     * a connection whose only CLOSE is the one it received, but the window was measured
     * from the CLOSE <em>we</em> sent, and that stamp is 0 when we never sent one - so
     * the elapsed time was the whole epoch and the connection was refused here, and at
     * {@link SchedulerClosed} (which requires a CLOSE we sent) and at {@link SchedulerDead}
     * (which requires a scheduled disconnect). With no scheduler left the chooser falls
     * back to its null scheduler, and every task that connection queues - the ACK for
     * the peer's CLOSE, the retransmit of our own unacked data, our own CLOSE - runs
     * nothing, leaving the stream to sit until the disconnect timer collects it. One
     * live router logged 744 of those rows in a ring window, 708 of them for one peer.
     * <p>When a CLOSE was sent, the window still starts there, so no connection that
     * this scheduler already owned changes hands.
     *
     * @param now the current time, in ms
     * @param closeSentOn when we sent our CLOSE, 0 if we never sent one
     * @param closeReceivedOn when the peer's CLOSE arrived, 0 if none did
     * @param resetSent true if we sent a RESET - that is {@link SchedulerDead}'s state
     * @param resetReceived true if a RESET arrived, which ends the close handshake
     * @param unackedReceived packets the peer has not ACKed
     * @param unackedSent packets we have not ACKed
     * @param disconnectTimeout how long a closed connection is kept around, in ms
     * @return true if this scheduler owns the connection
     * @since 0.9.72+
     */
    static boolean accepts(long now, long closeSentOn, long closeReceivedOn, boolean resetSent,
                           boolean resetReceived, int unackedReceived, int unackedSent,
                           long disconnectTimeout) {
        if (resetSent || resetReceived) {return false;}
        // A CLOSE we never sent has no stamp at all, and measuring from 0 makes the
        // window read as already spent before it starts.
        long closeOn = closeSentOn > 0 ? closeSentOn : closeReceivedOn;
        if (closeOn <= 0) {return false;}
        return now - closeOn < disconnectTimeout && (unackedReceived > 0 || unackedSent > 0);
    }

    /**
     * <p>Handle an event on a closing connection. If there's data to send
     * and the send delay has elapsed, send it. Otherwise reschedule.
     *
     * @param con the connection that had an event
     */
    public void eventOccurred(Connection con) {
        long nextSend = con.getNextSendTime();
        long now = _context.clock().now();
        long remaining;
        if (nextSend <= 0) {
            remaining = con.getOptions().getSendAckDelay();
            nextSend = now + remaining;
            con.setNextSendTime(nextSend);
        } else {
            remaining = nextSend - now;
        }
        if (_log.shouldDebug())
            _log.debug("Event on a closing stream -> Next send in " +
                       DataHelper.formatDuration(remaining) + "\n* " + con);
        if (remaining <= 0) {
            if (con.getCloseSentOn() <= 0) {
                con.sendAvailable();
            }
            con.setNextSendTime(now + con.getOptions().getSendAckDelay());
        } else {
            reschedule(remaining, con);
        }
    }
}

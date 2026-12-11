package net.i2p.client.streaming.impl;

import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;

/**
 * <p>Scheduler used after receiving an inbound connection but before
 * we have sent our own SYN.
 */
class SchedulerReceived extends SchedulerImpl {

    /**
     * <p>Sets up the scheduler for connections awaiting our own SYN.
     * @param ctx the application context supplying the clock and log used by
     *            the scheduler
     */
    public SchedulerReceived(I2PAppContext ctx) {
        super(ctx);
    }

    /**
     * <p>Accept connections that have received a SYN but haven't sent one.
     *
     * @param con the connection to check
     * @return true if the connection is in the received state
     */
    public boolean accept(Connection con) {
        return (con != null) &&
               (con.getLastSendId() < 0) &&
               (con.getSendStreamId() > 0);
    }

    /**
     * <p>Handle an event on a received connection. Sends the SYN when
     * the send delay has elapsed.
     *
     * @param con the connection that had an event
     */
    public void eventOccurred(Connection con) {
        if (con.getUnackedPacketsReceived() <= 0) {
            if (_log.shouldWarn())
                _log.warn("State received but no unacked packets remain");
            return;
        }

        long timeTillSend = con.getNextSendTime() - _context.clock().now();
        if (timeTillSend <= 0) {
            if (con.getNextSendTime() > 0) {
                if (_log.shouldDebug())
                    _log.debug("Send time passed for a received connection -> Sending the packet");
                con.sendAvailable();
                con.setNextSendTime(-1);
            } else {
                con.setNextSendTime(_context.clock().now() + con.getOptions().getSendAckDelay());
                reschedule(con.getOptions().getSendAckDelay(), con);
            }
        } else {
            if (_log.shouldDebug())
                _log.debug("Rescheduling a received connection's send"
                           + " -> Next send in: " + DataHelper.formatDuration(timeTillSend));
            reschedule(timeTillSend, con);
        }
    }
}

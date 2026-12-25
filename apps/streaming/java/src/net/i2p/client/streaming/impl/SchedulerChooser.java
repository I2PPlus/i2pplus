package net.i2p.client.streaming.impl;

import java.util.ArrayList;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.util.Log;

/**
 * <p>Examine a connection's state and pick the right scheduler for it.
 */
class SchedulerChooser {
    /** <p>The context the schedulers run in. */
    private final I2PAppContext _context;
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Scheduler that runs nothing, used when the session dies. */
    private final TaskScheduler _nullScheduler;
    /** <p>List of TaskScheduler objects. */
    private final List<TaskScheduler> _schedulers;

    /**
     * <p>Create a new scheduler chooser with all available schedulers.
     *
     * @param context the application context
     */
    public SchedulerChooser(I2PAppContext context) {
        _context = context;
        _log = context.logManager().getLog(SchedulerChooser.class);
        _schedulers = createSchedulers();
        _nullScheduler = new NullScheduler();
    }

    /**
     * <p>Return the appropriate scheduler for the given connection.
     *
     * @param con the connection to schedule
     * @return the scheduler that accepts this connection, or the null scheduler
     */
    public TaskScheduler getScheduler(Connection con) {
        for (int i = 0; i < _schedulers.size(); i++) {
            TaskScheduler scheduler = _schedulers.get(i);
            if (scheduler.accept(con)) {
                return scheduler;
            }
        }
        return _nullScheduler;
    }

    /**
     * <p>Builds the pool of task schedulers.
     *
     * @return the schedulers to use
     */
    private List<TaskScheduler> createSchedulers() {
        List<TaskScheduler> rv = new ArrayList<>(8);
        rv.add(new SchedulerHardDisconnected(_context));
        rv.add(new SchedulerPreconnect(_context));
        rv.add(new SchedulerConnecting(_context));
        rv.add(new SchedulerReceived(_context));
        rv.add(new SchedulerConnectedBulk(_context));
        rv.add(new SchedulerClosing(_context));
        rv.add(new SchedulerClosed(_context));
        rv.add(new SchedulerDead(_context));
        return rv;
    }

    /** <p>A scheduler that drops every task. */
    private class NullScheduler implements TaskScheduler {

        /** <p>Used when no other scheduler accepts the connection. */
        private NullScheduler() {}
        @Override
        public void eventOccurred(Connection con) {
            if (_log.shouldWarn())
                _log.warn(noSchedulerRow("[" + con.remoteTag() + "]",
                                         con.streamIds()));
        }
        public boolean accept(Connection con) { return true; }
    }

    /**
     * <p>The row for a connection no scheduler accepted, so the null scheduler
     * took it and every task it queues runs nothing - no retransmit, no ack, no
     * close.
     * <p>The connection is named by its peer and stream IDs, not by
     * {@link Connection#toString()}: that opens with a bracketed local tag, and
     * eight bracketed characters are what the console linkifier parses as a
     * lease-set link, so the tag linked at a lease set that does not exist.
     *
     * @param peer the remote destination, in its bracketed hash form
     * @param streamIds this connection's receive and send stream IDs, as
     *                  {@link Connection#streamIds()} prints them
     * @return the row on two lines - the finding, then the connection
     * @since 0.9.72+
     */
    static String noSchedulerRow(String peer, String streamIds) {
        return "No streaming scheduler matched this connection ->" +
               " Every task it queues is dropped" +
               "\n* Peer: " + peer + " * Stream: " + streamIds;
    }
}

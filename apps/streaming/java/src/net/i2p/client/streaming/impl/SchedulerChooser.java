package net.i2p.client.streaming.impl;

import java.util.ArrayList;
import java.util.List;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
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
            // Throttled per peer: a connection in a state no scheduler covers
            // asks again on every event, so one live router wrote 883 of these
            // in a single ring, 708 of them for one peer, over connections that
            // each asked two to five times.
            String key = noSchedulerKey(con.remoteTag());
            long anchor = teardownAnchor(con.getCloseSentOn(), con.getCloseReceivedOn(),
                                         con.getResetSentOn(), con.getDisconnectScheduledOn());
            long now = _context.clock().now();
            long timeout = Connection.getDisconnectTimeout();
            if (missIsPastTeardownWindow(now, anchor, timeout)) {
                // The connection is already finished - its CLOSE or RESET window
                // is spent and it is only waiting to be removed - so the tasks
                // being dropped are the last packets of a stream nobody is using
                // any more. Measured live, every scheduler-miss row in a 71-minute
                // window was of this kind, each one sitting beside a handshake
                // failure or a "data received after we closed" row.
                _log.debugThrottled(key,
                                    noSchedulerRow("[" + con.remoteTag() + "]", con.streamIds(),
                                                   "Closed " +
                                                   DataHelper.formatDuration(now - anchor) +
                                                   " ago, past the teardown window"));
            } else {
                boolean profileGap = missIsUncoveredProfile(con.getHighestAckedThrough(),
                                                           con.getOptions().getProfile());
                String state = profileGap
                               ? "Established, no scheduler covers this profile"
                               : "Handshake never completed";
                String row = noSchedulerRow("[" + con.remoteTag() + "]",
                                            con.streamIds(), state);
                if (profileGap)
                    _log.warnThrottled(key, row);
                else
                    // Only the profile gap is a WARN - an established connection that
                    // stopped retransmitting because no scheduler takes its profile is a
                    // hole in the scheduler set and nothing else says so. A miss on a
                    // connection whose handshake never completed is the aftermath of a
                    // handshake the transport already reported: measured live, this row sat
                    // beside "NewSessionReply did not decrypt -> State already destroyed"
                    // naming the same peer, and a connection that never carried data has no
                    // tasks worth warning about.
                    _log.debugThrottled(key, row);
            }
        }
        public boolean accept(Connection con) { return true; }
    }

    /**
     * <p>Pure decision: is this an established connection whose traffic profile no
     * scheduler accepts?
     * <p>Every scheduler that owns a connected connection requires the bulk profile,
     * and only bulk is supported, so an interactive-profile connection that has been
     * acknowledged at least once falls through to the null scheduler and stops
     * retransmitting. That is a gap in the scheduler set, not a connection on its way
     * out, and it is the one case the row has to write at WARN.
     *
     * @param highestAckedThrough the highest sequence the peer has acknowledged,
     *                            negative until the first ACK arrives
     * @param profile the connection's traffic profile, as
     *                {@link ConnectionOptions#getProfile()} reports it
     * @return true when the connection is established and no scheduler takes it
     * @since 0.9.72+
     */
    static boolean missIsUncoveredProfile(long highestAckedThrough, int profile) {
        return highestAckedThrough >= 0 && profile != ConnectionOptions.PROFILE_BULK;
    }

    /**
     * <p>Pure decision: the most recent teardown stamp this connection carries.
     * <p>A teardown is stamped in up to four places depending on how it started - a
     * CLOSE we sent, a CLOSE that arrived, a RESET we sent, or the scheduled
     * disconnect - and the one that matters is the latest of them.
     *
     * @param closeSentOn when we sent our CLOSE, 0 if we never did
     * @param closeReceivedOn when the peer's CLOSE arrived, 0 if it never did
     * @param resetSentOn when we sent a RESET, 0 if we never did
     * @param disconnectScheduledOn when the disconnect was scheduled, 0 if it was not
     * @return the latest stamp, 0 when the connection carries no teardown at all
     * @since 0.9.72+
     */
    static long teardownAnchor(long closeSentOn, long closeReceivedOn, long resetSentOn,
                               long disconnectScheduledOn) {
        return Math.max(Math.max(closeSentOn, closeReceivedOn),
                        Math.max(resetSentOn, disconnectScheduledOn));
    }

    /**
     * <p>Pure decision: has this connection spent the window every teardown scheduler
     * covers?
     * <p>The teardown schedulers all stop owning a connection once its CLOSE or RESET
     * window is spent; so does the null scheduler's only alternative. Past that window
     * the connection is finished and simply has not been removed yet, so a packet
     * arriving for it drops tasks that no longer matter - a race, not a stream that
     * stopped working.
     *
     * @param now the current time, in ms
     * @param anchor the latest teardown stamp, 0 when there is none
     * @param disconnectTimeout how long a teardown is covered, in ms
     * @return true when a teardown exists and its window has passed
     * @since 0.9.72+
     */
    static boolean missIsPastTeardownWindow(long now, long anchor, long disconnectTimeout) {
        return anchor > 0 && now - anchor >= disconnectTimeout;
    }

    /**
     * <p>The throttle key for the scheduler-miss row of one peer.
     * <p>Keyed by peer rather than by connection: the point is to collapse a
     * burst of misses against one destination, and a key per connection would
     * let every new stream start a fresh burst. The tag is used bare, without
     * the brackets the row needs, so the key stays a plain identifier.
     *
     * @param peerTag the remote destination's truncated hash, as
     *                {@link Connection#remoteTag()} prints it
     * @return the key for {@link net.i2p.util.Log#warnThrottled} or
     *         {@link net.i2p.util.Log#debugThrottled}, never null
     * @since 0.9.72+
     */
    static String noSchedulerKey(String peerTag) {
        return "streaming-no-scheduler-" + peerTag;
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
     * @param state what state left the connection unmatched, in prose
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String noSchedulerRow(String peer, String streamIds, String state) {
        List<String> segs = new ArrayList<>(3);
        segs.add("State: " + state);
        segs.add("Peer: " + peer);
        segs.add("Stream: " + streamIds);
        return Log.packRow("No streaming scheduler matched this connection ->" +
                           " Every task it queues is dropped", segs);
    }
}


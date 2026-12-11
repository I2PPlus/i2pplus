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

        /** <p>A scheduler that runs nothing, used as a placeholder. */
        private NullScheduler() {}
        @Override
        public void eventOccurred(Connection con) {
            if (_log.shouldWarn())
                _log.warn("No scheduler matched connection: " + con);
        }
        public boolean accept(Connection con) { return true; }
    }
}

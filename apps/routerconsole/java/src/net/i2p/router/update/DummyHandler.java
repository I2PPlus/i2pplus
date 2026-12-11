package net.i2p.router.update;

import java.net.URI;
import java.util.Collections;
import java.util.List;
import net.i2p.router.RouterContext;
import net.i2p.update.*;

/**
 * <p>Dummy to lock up the updates for a period of time.
 *
 * @since 0.9.4
 */
class DummyHandler implements Checker, Updater {
    /** <p>The router the dummy update runs on. */
    private final RouterContext _context;
    /** <p>Reports the dummy update's progress. */
    private final ConsoleUpdateManager _mgr;

    /**
     * <p>Creates a handler that serves dummy update checks only.
     * @param ctx router context handed to the runner as the runner's owner
     * @param mgr update manager notified when the dummy run finishes or fails
     */
    public DummyHandler(RouterContext ctx, ConsoleUpdateManager mgr) {
        _context = ctx;
        _mgr = mgr;
    }

    /**
     * <p>Spins off an UpdateTask that sleeps.
     */
    @Override
    public UpdateTask check(UpdateType type, UpdateMethod method,
                            String id, String currentVersion, long maxTime) {
        if (type != UpdateType.TYPE_DUMMY)
            return null;
         return new DummyRunner(_context, _mgr, maxTime);
    }

    /**
     * <p>Spins off an UpdateTask that sleeps.
     */
    public UpdateTask update(UpdateType type, UpdateMethod method, List<URI> updateSources,
                             String id, String newVersion, long maxTime) {
        if (type != UpdateType.TYPE_DUMMY)
            return null;
         return new DummyRunner(_context, _mgr, maxTime);
    }

    /**
     * <p>Use for both check and update.
     */
    private static class DummyRunner extends UpdateRunner {
        /** <p>How long the dummy update should run, in ms. */
        private final long _delay;

        /**
         * <p>Creates a runner that sleeps for the requested time, then reports failure.
         *
         * @param ctx the router context
         * @param mgr the update manager to report to
         * @param maxTime how long to sleep, in milliseconds
         */
        public DummyRunner(RouterContext ctx, ConsoleUpdateManager mgr, long maxTime) {
            super(ctx, mgr, UpdateType.TYPE_DUMMY, Collections.<URI> emptyList());
            _delay = maxTime;
        }

        /**
         * <p>Always DUMMY.
         *
         * @return METHOD_DUMMY, which never downloads anything
         */
        @Override
        public UpdateMethod getMethod() { return UpdateMethod.METHOD_DUMMY; }

        /**
         * <p>Sleeps for the configured delay, then reports the run as failed.
         */
        @Override
        protected void update() {
            try {
                Thread.sleep(_delay);
            } catch (InterruptedException ie) { Thread.currentThread().interrupt(); /* ignored */ }
            _mgr.notifyCheckComplete(this, false, false);
            _mgr.notifyTaskFailed(this, "dummy", null);
        }
    }
}

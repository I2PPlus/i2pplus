package net.i2p.router.tasks;

import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>GracefulShutdown manages the router's graceful shutdown/restart lifecycle.
 * Uses configurable timings to control when to re-check state and how long to wait
 * before finalizing a restart/shutdown after signaling.
 */
public class GracefulShutdown implements Runnable {
    /** <p>The router being shut down. */
    private final RouterContext _context;
    /** <p>Cleared to let the loop finish. */
    private volatile boolean running = true;
    /** <p>Held while waiting between passes. */
    private final Object _wakeLock = new Object();

    /**
     * <p>The lock object for wake/sleep coordination with the shutdown detector.
     *
     * @return the shared lock object
     */
    public Object getWakeLock() {
        return _wakeLock;
    }

    /** <p>Delay before finalizing a restart/shutdown after a signaling condition is met (ms). */
    private static final int RESTART_DELAY_MS = 20_000;

    /** <p>Interval between status checks while a restart/shutdown is in progress (ms). */
    private static final int CHECK_STATUS_INTERVAL_MS = 5_000;

    /**
     * <p>Create a new graceful shutdown handler.
     *
     * @param ctx the router context for accessing router state and services
     */
    public GracefulShutdown(RouterContext ctx) {
        _context = ctx;
    }

    @Override
    public void run() {
        Log log = _context.logManager().getLog(Router.class);
        while (running) {
            boolean shutdownInProgress = _context.router().gracefulShutdownInProgress();

            if (shutdownInProgress) {
                int exitCode = _context.router().scheduledGracefulExitCode();

                if (exitCode == Router.EXIT_HARD || exitCode == Router.EXIT_HARD_RESTART ||
                    (_context.tunnelManager().getParticipatingCount() <= 0 &&
                     !net.i2p.i2ptunnel.TunnelControllerGroup.isDelayedShutdownInProgress())) {

                    if (log.shouldWarn()) {
                        if (exitCode == Router.EXIT_HARD)
                            log.warn("Shutting down after a brief delay");
                        else if (exitCode == Router.EXIT_HARD_RESTART)
                            log.warn("Restarting after a brief delay");
                        else
                            log.warn("Graceful shutdown progress: No more tunnels, starting final shutdown");
                    }

                    // Brief pause for UI/state cleanup, then finalize shutdown/restart
                    try {
                        synchronized (_wakeLock) {
                            _wakeLock.wait(RESTART_DELAY_MS);
                        }
                    } catch (InterruptedException ie) {
                        // Someone else is already finalizing the shutdown
                        break;
                    }

                    _context.router().shutdown(exitCode);
                    return;
                } else {
                    // Re-check at a short, deterministic cadence
                    try {
                        Thread.sleep(CHECK_STATUS_INTERVAL_MS);
                    } catch (InterruptedException ie) {
                        // Only an interrupt from Router.shutdown() means stop;
                        // anything else is worth one more look.
                        if (!_context.router().isAlive()) {break;}
                    }
                }
            } else {
                // Idle: wait indefinitely until signaled to re-check
                synchronized (_wakeLock) {
                    try {
                        _wakeLock.wait();
                    } catch (InterruptedException ie) {
                        // Router.shutdown() interrupts us on its way out; any
                        // other interrupt is worth one more look.
                        if (!_context.router().isAlive()) {break;}
                    }
                }
            }
        }
    }

    /**
     * <p>Wake up the shutdown thread when a relevant state change occurs.
     * This method should be called when the router's shutdown state changes
     * to prompt the graceful shutdown thread to re-evaluate the current situation.
     */
    public void wakeUp() {
        synchronized (_wakeLock) {
            _wakeLock.notifyAll();
        }
    }

    /**
     * <p>Stop the shutdown thread gracefully.
     * Sets the running flag to false and wakes up the thread to allow it
     * to exit cleanly. This should be called during router shutdown to
     * properly terminate the graceful shutdown monitor.
     */
    public void stop() {
        running = false;
        wakeUp();
    }
}

package net.i2p.router.tasks;

import net.i2p.data.DataHelper;
import net.i2p.router.Router;
import net.i2p.router.RouterClock;
import net.i2p.router.RouterContext;
import net.i2p.router.util.EventLog;
import net.i2p.util.Log;

/**
 * <p>Router restarter implementation.
 * @since 0.8.8, moved from Router in 0.8.12
 */
public class Restarter implements Runnable {
    /** <p>The router to restart. */
    private final RouterContext _context;

    /**
     * <p>Create a new router restarter.
     *
     * @param ctx the router context for accessing router services
     * @since 0.8.8, moved from Router in 0.8.12
     */
    public Restarter(RouterContext ctx) {_context = ctx;}

    /**
     * <p>Perform a soft restart of the router.
     * <p>
     * This method gracefully restarts all major router components in sequence:
     * <ul>
     * <li>Stops the client manager</li>
     * <li>Reinitializes the bandwidth limiter</li>
     * <li>Restarts the message registry and communication system</li>
     * <li>Restarts the tunnel manager</li>
     * <li>Waits for components to stabilize</li>
     * <li>Restarts the client manager and message pool</li>
     * <li>Rebuilds router info and marks router as alive</li>
     * </ul>
     * <p>
     * The restart process is designed to minimize downtime and maintain
     * network connectivity where possible.
     */
    @Override
    public void run() {
        long start = System.currentTimeMillis();
        _context.router().eventLog().addEvent(EventLog.SOFT_RESTART);
        Log log = _context.logManager().getLog(Router.class);
        if (log.shouldWarn())
            log.warn("Performing a soft restart");
        log.logAlways(Log.WARN, "Stopping the Client Manager");
        // NOTE: DisconnectMessageHandler keys off "restart"
        try {_context.clientManager().shutdown("Router restart");}
        catch (Throwable t) {log.log(Log.CRIT, "Error stopping the Client Manager -> " + DataHelper.messageOf(t));} // NOSONAR restart path
        log.logAlways(Log.WARN, "Stopping the Comm system");
        _context.bandwidthLimiter().reinitialize();
        try {_context.messageRegistry().restart();}
        catch (Throwable t) {log.log(Log.CRIT, "Error restarting the Message Registry -> " + DataHelper.messageOf(t));} // NOSONAR restart path
        try {_context.commSystem().restart();}
        catch (Throwable t) {log.log(Log.CRIT, "Error restarting the Comm System -> " + DataHelper.messageOf(t));} // NOSONAR restart path
        log.logAlways(Log.WARN, "Stopping the Tunnel Manager");
        try {_context.tunnelManager().restart();}
        catch (Throwable t) {log.log(Log.CRIT, "Error restarting the Tunnel Manager -> " + DataHelper.messageOf(t));} // NOSONAR restart path
        log.logAlways(Log.WARN, "Restarted the tunnel manager");

        try {Thread.sleep(10*1000L);} catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        _context.router().setEstimatedDowntime(System.currentTimeMillis() - start);

        log.logAlways(Log.WARN, "Restarting the Client Manager");
        try {_context.clientMessagePool().restart();}
        catch (Throwable t) {log.log(Log.CRIT, "Error restarting the ClientMessagePool -> " + DataHelper.messageOf(t));} // NOSONAR restart path
        try {_context.clientManager().startup();}
        catch (Throwable t) {log.log(Log.CRIT, "Error starting the Client Manager -> " + DataHelper.messageOf(t));} // NOSONAR restart path

        _context.router().setIsAlive();
        _context.router().rebuildRouterInfo();

        log.logAlways(Log.WARN, "Restart complete");
        ((RouterClock) _context.clock()).addShiftListener(_context.router());
    }

}

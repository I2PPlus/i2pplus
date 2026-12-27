package net.i2p.router.web;

import java.util.Collections;
import java.util.List;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;
import org.eclipse.jetty.server.Server;

/**
 * <p>Stop all plugins that are installed and running.
 *
 * @since 0.7.13
 */
class PluginStopper extends PluginStarter {

    /** <p>The webapp server being stopped. */
    private final Server _server;

    /**
     * <p>Remembers the jetty server whose plugins are to be stopped.
     *
     * @param ctx the router context the plugin starter works against
     * @param server the jetty server whose running plugins are to be stopped
     */
    public PluginStopper(RouterContext ctx, Server server) {
        super(ctx);
        _server = server;
    }

    /**
     * <p>Stops every running plugin.
     */
    @Override
    public void run() {
        stopPlugins();
    }

    /**
     * <p>Stop all running plugins
     * <p>
     * this shouldn't throw anything.
     */
    private void stopPlugins() {
        Log log = _context.logManager().getLog(PluginStopper.class);
        List<String> pl = getPlugins();
        Collections.reverse(pl); // reverse the order
        for (String app : pl) {
            if (isPluginRunning(app, _context, _server)) {
                try {
                    if (log.shouldInfo())
                        log.info("Stopping plugin: " + app);
                    stopPlugin(_context, _server, app);
                } catch (Throwable e) {
                   if (log.shouldWarn())
                       log.warn("Stopping a plugin failed -> Continuing" +
                                " the shutdown" +
                                "\n* Plugin: " + app + Log.errorWords(e));
                }
            } else {
                if (log.shouldInfo())
                    log.info("Plugin not running: " + app);
            }
        }
    }
}

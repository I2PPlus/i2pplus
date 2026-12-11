package net.i2p.desktopgui.router;

import java.io.IOException;
import net.i2p.I2PAppContext;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Handle communications with the router instance.
 *
 * See ConfigServiceHandler for best practices on stopping the router.
 * We don't bother notifying any Wrapper instance here.
 */
public class RouterManager {

    /**
     * <p>The router is reached through the global I2PAppContext rather than through a
     * field, so an instance holds nothing and {@link #start()} is the only entry point.
     */
    public RouterManager() {}

    /**
     * <p>The running router's context, if any.
     *
     * @return non-null
     */
    private static I2PAppContext getAppContext() {
        return I2PAppContext.getGlobalContext();
    }

    /**
     * <p>Start an I2P router instance.
     * This method has limited knowledge
     * (there is no I2P instance running to collect information from).
     *
     * It determines the I2P location using the I2PAppContext.
     */
    public static void start() {
        try {
            //TODO: set/get PID
            String separator = System.getProperty("file.separator");
            String location = getAppContext().getBaseDir().getAbsolutePath();
            String[] args = new String[] { location + separator + "i2psvc", location + separator + "wrapper.config" };
            Runtime.getRuntime().exec(args);
        } catch (IOException e) {
            Log log = getAppContext().logManager().getLog(RouterManager.class);
            log.log(Log.WARN, "Failed to start I2P", e);
        }
    }

    /**
     * <p>Restart the running I2P instance immediately.
     *
     * @param ctx the router context
     */
    public static void restart(RouterContext ctx) {
        ctx.router().shutdownGracefully(Router.EXIT_HARD_RESTART);
    }

    /**
     * <p>Stop the running I2P instance immediately.
     *
     * @param ctx the router context
     */
    public static void shutDown(RouterContext ctx) {
        ctx.router().shutdownGracefully(Router.EXIT_HARD);
    }

    /**
     * <p>Restart the running I2P instance gracefully.
     *
     * @param ctx the router context
     * @since 0.9.26
     */
    public static void restartGracefully(RouterContext ctx) {
        ctx.router().shutdownGracefully(Router.EXIT_GRACEFUL_RESTART);
    }

    /**
     * <p>Stop the running I2P instance gracefully.
     *
     * @param ctx the router context
     * @since 0.9.26
     */
    public static void shutDownGracefully(RouterContext ctx) {
        ctx.router().shutdownGracefully();
    }

    /**
     * <p>Cancel a graceful shutdown or restart.
     *
     * @param ctx the router context
     * @since 0.9.26
     */
    public static void cancelShutdown(RouterContext ctx) {
        ctx.router().cancelGracefulShutdown();
    }

    /**
     * <p>Is a graceful shutdown or restart in progress?
     *
     * @param ctx the router context
     * @return true if a graceful shutdown or restart is in progress
     * @since 0.9.26
     */
    public static boolean isShutdownInProgress(RouterContext ctx) {
        return ctx.router().scheduledGracefulExitCode() > 0;
    }

    /**
     * <p>Get time until shutdown.
     *
     * @param ctx the router context
     * @return -1 if no shutdown in progress, otherwise milliseconds until shutdown
     * @since 0.9.26
     */
    public static long getShutdownTimeRemaining(RouterContext ctx) {
        return ctx.router().getShutdownTimeRemaining();
    }

    /**
     * <p>Get network status, untranslated.
     *
     * @param ctx the router context
     * @return the current network status string
     * @since 0.9.26
     */
    public static String getStatus(RouterContext ctx) {
        return ctx.commSystem().getStatus().toStatusString();
    }
}

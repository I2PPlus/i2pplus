package net.i2p.router.update;

import static net.i2p.update.UpdateMethod.*;
import static net.i2p.update.UpdateType.*;

import java.net.URI;
import java.util.List;
import net.i2p.router.RouterContext;
import net.i2p.router.web.ConfigUpdateHandler;
import net.i2p.update.*;

/**
 * <p>Handles the request to update the router by firing one or more
 * {@link net.i2p.util.EepGet} calls to download the latest signed update file
 * and displaying the status to anyone who asks.</p>
 * <p>After the download completes the signed update file is verified with
 * {@link net.i2p.crypto.TrustedUpdate}, and if it's authentic the payload
 * of the signed update file is unpacked and the router is restarted to complete
 * the update process.</p>
 * <p>
 * This does not do any checking, that is handled by the NewsFetcher.
 */
class UpdateHandler implements Updater {
    /** <p>The router context for configuration access. */
    protected final RouterContext _context;
    /** <p>The update manager for coordinating updates. */
    protected final ConsoleUpdateManager _mgr;

    /**
     * <p>Stores the context and the manager that owns the update runner.
     * @param ctx router context used to read the proxy setting and to run the download
     * @param mgr update manager that owns the runner and receives progress notifications
     */
    public UpdateHandler(RouterContext ctx, ConsoleUpdateManager mgr) {
        _context = ctx;
        _mgr = mgr;
    }

    /**
     * <p>Start a download and return a handle to the download task.
     * Should not block.
     *
     * @param id plugin name or ignored
     * @param maxTime how long you have
     * @return active task or null if unable to download
     */
    @Override
    public UpdateTask update(UpdateType type, UpdateMethod method, List<URI> updateSources,
                             String id, String newVersion, long maxTime) {
        boolean shouldProxy = _context.getProperty(ConfigUpdateHandler.PROP_SHOULD_PROXY, ConfigUpdateHandler.DEFAULT_SHOULD_PROXY);
        if ((type != ROUTER_SIGNED && type != ROUTER_SIGNED_SU3) || (shouldProxy && method != HTTP) ||
            ((!shouldProxy) && method != HTTP_CLEARNET && method != HTTPS_CLEARNET) || updateSources.isEmpty()) {
            return null;
        }
        UpdateRunner update = new UpdateRunner(_context, _mgr, type, method, updateSources);
        // Set status before thread to ensure UI feedback
        if (updateSources.toString().contains("skank") && type == ROUTER_UNSIGNED) {
            _mgr.notifyProgress(update, "<b>" + _mgr._t("Updating I2P").replace("Updating I2P", "Downloading I2P+ update") + "&hellip;</b>");
        } else {
            _mgr.notifyProgress(update, "<b>" + _mgr._t("Updating I2P").replace("Updating I2P", "Downloading update") + "&hellip;</b>");
        }
        return update;
    }
}

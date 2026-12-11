package net.i2p.router.update;

import static net.i2p.update.UpdateMethod.*;
import static net.i2p.update.UpdateType.*;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Collections;
import java.util.List;
import net.i2p.router.RouterContext;
import net.i2p.router.web.ConfigUpdateHandler;
import net.i2p.router.web.NewsHelper;
import net.i2p.update.*;

/**
 * <p>Handles the request to update the router by firing off an
 * {@link net.i2p.util.EepGet} call to download the latest su3 file
 * and display the status.
 * </p>
 * <p>After the download completes the su3 is verified, and the zip is extracted
 * and copied to the router directory,
 * and if configured the router is restarted to complete
 * the update process.
 * </p>
 *
 * @since 0.9.20
 */
class DevSU3UpdateHandler implements Checker, Updater {
    /** <p>The router context the handler runs in. */
    private final RouterContext _context;
    /** <p>The manager that installs the update. */
    private final ConsoleUpdateManager _mgr;

    /**
     * <p>DevSU3UpdateHandler.
     * @param ctx the router context supplying the dev SU3 URL property and the log
     * @param mgr the update manager that runs the checker and reports its progress
     */
    public DevSU3UpdateHandler(RouterContext ctx, ConsoleUpdateManager mgr) {
        _context = ctx;
        _mgr = mgr;
    }

    /**
     * <p>Returns the dev SU3 download location as a single-element list. The URL comes from the
     * console property set by the user, so it is null when that property is unset and also when
     * its value does not parse as a URI, leaving the checker with nothing to fetch.
     * @return null if none
     */
    public List<URI> getUpdateSources() {
        String url = _context.getProperty(ConfigUpdateHandler.PROP_DEV_SU3_URL);
        if (url == null)
            return null;

        try {
            return Collections.singletonList(new URI(url));
        } catch (URISyntaxException use) {
            return null;
        }
    }

    /**
     * <p>Look for a dev SU3 update.
     *
     * @param currentVersion ignored, we use current router version
     * @return active task or null if unable to check
     */
    @Override
    public UpdateTask check(UpdateType type, UpdateMethod method,
                            String id, String currentVersion, long maxTime) {
        if (type != UpdateType.ROUTER_DEV_SU3 || method != UpdateMethod.HTTP)
            return null;

        List<URI> updateSources = getUpdateSources();
        if (updateSources == null)
            return null;

        long ms = _context.getProperty(NewsHelper.PROP_LAST_UPDATE_TIME, 0L);
        if (ms <= 0) {
            // we don't know what version you have, so stamp it with the current time,
            // and we'll look for something newer next time around.
            _context.router().saveConfig(NewsHelper.PROP_LAST_UPDATE_TIME,
                                               Long.toString(_context.clock().now()));
        }

        return new DevSU3UpdateChecker(_context, _mgr, updateSources);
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
        if (type != ROUTER_DEV_SU3 || method != HTTP || updateSources.isEmpty())
            return null;
        UpdateRunner update = new DevSU3UpdateRunner(_context, _mgr, updateSources);
        // set status before thread to ensure UI feedback
        _mgr.notifyProgress(update, "<b>" + _mgr._t("Updating") + "</b>");
        return update;
    }
}

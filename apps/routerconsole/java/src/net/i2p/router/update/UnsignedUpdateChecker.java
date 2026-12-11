package net.i2p.router.update;

import java.net.URI;
import java.util.List;
import net.i2p.data.DataHelper;
import net.i2p.router.RouterContext;
import net.i2p.router.web.ConfigUpdateHandler;
import net.i2p.update.*;
import net.i2p.util.EepHead;
import net.i2p.util.Log;
import net.i2p.util.PortMapper;
import net.i2p.util.RFC822Date;
import net.i2p.util.SystemVersion;

/**
 * <p>Does a simple EepHead to get the last-modified header.
 * Moved from {@link NewsFetcher} and turned into an UpdateTask.
 * <p>
 * Overrides UpdateRunner for convenience, does not use super's Eepget StatusListener.
 *
 * @since 0.9.4
 */
class UnsignedUpdateChecker extends UpdateRunner {
    /** <p>Milliseconds between checks. */
    private final long _ms;
    /** <p>True once an update with no valid signature is found */
    private boolean _unsignedUpdateAvailable;

    /**
     * <p>Records the installed version time used to decide if an update is newer.
     *
     * @param ctx the router context, passed to the superclass for fetching
     * @param mgr the update manager to notify of the check's progress and result
     * @param uris the update URLs to HEAD, tried in turn
     * @param lastUpdateTime the time in milliseconds of the currently installed
     *                       version; 0 or less means unknown, and no update is then offered
     */
    public UnsignedUpdateChecker(RouterContext ctx, ConsoleUpdateManager mgr, List<URI> uris, long lastUpdateTime) {
        super(ctx, mgr, UpdateType.ROUTER_UNSIGNED, uris);
        _ms = lastUpdateTime;
    }

    /**
     * <p>Checks for a newer unsigned update and reports the outcome to the manager.
     */
    @Override
    public void run() {
        _isRunning = true;
        boolean success = false;
        try {success = fetchUnsignedHead();}
        catch (Throwable t) {_mgr.notifyTaskFailed(this, "", t);}
        finally {
            _mgr.notifyCheckComplete(this, _unsignedUpdateAvailable, success);
            _isRunning = false;
        }
    }

    /**
     * <p>HEAD the update url, and if the last-mod time is newer than the last update we
     * downloaded, as stored in the properties, then we download it using eepget.
     *
     * @return true if the HEAD request succeeded, false if there is no URL or the request failed
     */
    private boolean fetchUnsignedHead() {
        if (_urls.isEmpty()) {return false;}
        _currentURI = _urls.get(0);
        String url = _currentURI.toString();
        // assume always proxied for now
        String proxyHost = _context.getProperty(ConfigUpdateHandler.PROP_PROXY_HOST, ConfigUpdateHandler.DEFAULT_PROXY_HOST);
        int proxyPort = _context.getProperty(ConfigUpdateHandler.PROP_PROXY_PORT, ConfigUpdateHandler.DEFAULT_PROXY_PORT_INT);
        if (proxyPort == ConfigUpdateHandler.DEFAULT_PROXY_PORT_INT &&
            proxyHost.equals(ConfigUpdateHandler.DEFAULT_PROXY_HOST) &&
            _context.portMapper().getPort(PortMapper.SVC_HTTP_PROXY) < 0) {
            String msg = _t("HTTP client proxy tunnel must be running");
            if (_log.shouldWarn()) {_log.warn("Cannot check for updates -> " + msg);}
            updateStatus("<b>" + msg + "</b>");
            return false;
        }

        EepHead get = new EepHead(_context, proxyHost, proxyPort, 0, url);
        if (get.fetch()) {
            String lastmod = get.getLastModified();
            if (lastmod != null) {
                long modtime = RFC822Date.parse822Date(lastmod);
                if (modtime <= 0) return false;
                if (_ms <= 0) return false;
                if (modtime > _ms) {
                    String newVersion = Long.toString(modtime);
                    if (SystemVersion.isJava7()) {
                        _unsignedUpdateAvailable = true;
                        _mgr.notifyVersionAvailable(this, _urls.get(0), getType(), "", getMethod(), _urls,
                                                    newVersion, "");
                    } else {
                        String ourJava = System.getProperty("java.version");
                        String msg = _mgr._t("Requires Java version {0} but installed Java version is {1}", "1.8", ourJava);
                        _log.logAlways(Log.WARN, "Cannot update to version " + newVersion + ": " + msg);
                        _mgr.notifyVersionConstraint(this, _urls.get(0), getType(), "", newVersion, msg);
                    }
                }
            }
            return true;
        } else {
            int status = get.getStatusCode();
            String msg;
            if (status == 504 || status <= 0) {
                msg = _mgr._t("Unable to connect to update server ") + _currentURI.getHost();
                if (url.contains("skank.i2p")) {
                    msg = msg.replace("update", "I2P+ update");
                }
            } else if (status == 500) {
                msg = _mgr._t("Update server {0} not found in address book", _currentURI.getHost());
                if (url.contains("skank.i2p")) {
                    msg = msg.replace("Update", "I2P+ Update");
                }
            } else if (status == 404) {
                msg = _mgr._t("Update not found:<br>{0}", url);
                if (url.contains("skank.i2p")) {
                    msg = msg.replace("Update", "I2P+ update");
                }
            } else {
                msg = status + " " + DataHelper.stripHTML(get.getStatusText().replace("http://", ""));
            }
            updateStatus("<b>" + msg + "</b>");
        }
        return false;
    }
}

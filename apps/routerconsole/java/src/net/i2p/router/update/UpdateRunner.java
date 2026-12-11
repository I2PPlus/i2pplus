package net.i2p.router.update;

import static net.i2p.update.UpdateMethod.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import net.i2p.crypto.TrustedUpdate;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterVersion;
import net.i2p.router.web.ConfigUpdateHandler;
import net.i2p.update.*;
import net.i2p.util.EepGet;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.PartialEepGet;
import net.i2p.util.PortMapper;
import net.i2p.util.SSLEepGet;
import net.i2p.util.VersionComparator;

/**
 * <p>The downloader for router signed updates,
 * and the base class for all the other Checkers and Runners.
 *
 * @since 0.9.4 moved from {@link UpdateHandler}
 */
class UpdateRunner extends I2PAppThread implements UpdateTask, EepGet.StatusListener {
    /** <p>Router context. */
    protected final RouterContext _context;
    /** <p>Class logger. */
    protected final Log _log;
    /** <p>Update manager. */
    protected final ConsoleUpdateManager _mgr;
    /** <p>Update type. */
    protected final UpdateType _type;
    /** <p>Update method. */
    protected final UpdateMethod _method;
    /** <p>List of update URIs. */
    protected final List<URI> _urls;
    /** <p>Temporary file for the update download. */
    protected final String _updateFile;
    /** <p>Whether the runner is currently running. */
    protected volatile boolean _isRunning;
    /** <p>Whether the update completed. */
    protected boolean done;
    /** <p>The current EepGet instance. */
    protected EepGet _get;
    /** <p>Tells the listeners what mode we are in - set to true in extending classes for checks. */
    protected boolean _isPartial;
    /** <p>Set by the listeners on completion. */
    protected String _newVersion;
    /** <p>56 byte header, only used for suds. */
    protected final ByteArrayOutputStream _baos;
    /** <p>Current URI being fetched. */
    protected URI _currentURI;
    /** <p>Current router version for comparison. */
    private final String _currentVersion;

    /** <p>Connect timeout in ms. */
    protected static final long CONNECT_TIMEOUT = (long) 55*1000;
    /** <p>Inactivity timeout with proxy in ms. */
    protected static final long INACTIVITY_TIMEOUT = 5 * (long) 60 * 1000;
    /** <p>Inactivity timeout without proxy in ms. */
    protected static final long NOPROXY_INACTIVITY_TIMEOUT = (long) 60*1000;

    /**
     * <p>Uses router version for partial checks.
     *
     * @param ctx the router context supplying the logger and temp directory
     * @param mgr the update manager notified of progress and results
     * @param type what is being updated, as an UpdateType constant
     * @param uris list of update URIs
     */
    public UpdateRunner(RouterContext ctx, ConsoleUpdateManager mgr, UpdateType type, List<URI> uris) {
        this(ctx, mgr, type, uris, RouterVersion.VERSION);
    }

    /**
     * <p>Uses router version for partial checks.
     *
     * @param ctx the router context supplying the logger and temp directory
     * @param mgr the update manager notified of progress and results
     * @param type what is being updated, as an UpdateType constant
     * @param method how to fetch the update, as an UpdateMethod constant
     * @param uris list of update URIs
     * @since 0.9.9
     */
    public UpdateRunner(RouterContext ctx, ConsoleUpdateManager mgr, UpdateType type,
                        UpdateMethod method, List<URI> uris) {
        this(ctx, mgr, type, method, uris, RouterVersion.VERSION);
    }

    /**
     * <p>Constructor with explicit current version.
     *
     * @param ctx the router context supplying the logger and temp directory
     * @param mgr the update manager notified of progress and results
     * @param type what is being updated, as an UpdateType constant
     * @param uris list of update URIs
     * @param currentVersion used for partial checks
     * @since 0.9.7
     */
    public UpdateRunner(RouterContext ctx, ConsoleUpdateManager mgr, UpdateType type,
                        List<URI> uris, String currentVersion) {
        this(ctx, mgr, type, HTTP, uris, currentVersion);
    }

    /**
     * <p>Full constructor.
     *
     * @param ctx the router context supplying the logger and temp directory
     * @param mgr the update manager notified of progress and results
     * @param type what is being updated, as an UpdateType constant
     * @param method HTTP, HTTP_CLEARNET, or HTTPS_CLEARNET
     * @param uris list of update URIs
     * @param currentVersion used for partial checks
     * @since 0.9.9
     */
    public UpdateRunner(RouterContext ctx, ConsoleUpdateManager mgr, UpdateType type,
                        UpdateMethod method, List<URI> uris, String currentVersion) {
        super("UpdateRunner");
        setDaemon(true);
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
        _mgr = mgr;
        _type = type;
        _method = method;
        _urls = uris;
        _baos = new ByteArrayOutputStream(TrustedUpdate.HEADER_BYTES);
        _updateFile = (new File(ctx.getTempDir(), "update" + ctx.random().nextInt() + ".tmp")).getAbsolutePath();
        _currentVersion = currentVersion;
    }

    // begin UpdateTask methods

    /**
     * <p>Whether running.
     * @return true while an update is in progress
     */
    public boolean isRunning() { return _isRunning; }

    /**
     * <p>Clears the running flag and interrupts any update in progress.
     */
    public void shutdown() {
        _isRunning = false;
        interrupt();
    }

    /**
     * <p>Returns what kind of update this runner handles.
     * @return the UpdateType this runner was created for
     */
    public UpdateType getType() { return _type; }

    /**
     * <p>Returns how the update is fetched, such as HTTP or torrent.
     * @return the UpdateMethod this runner was created for
     */
    public UpdateMethod getMethod() { return _method; }

    /**
     * <p>U r i.
     * @return the u r i
     */
    public URI getURI() { return _currentURI; }

    /**
     * <p>I d.
     * @return the i d
     */
    public String getID() { return ""; }

    // end UpdateTask methods

    /**
     * <p>Runs the update, reporting any failure to the update manager.
     */
    @Override
    public void run() {
        _isRunning = true;
        try {
            update();
        } catch (Throwable t) {
            _mgr.notifyTaskFailed(this, "", t);
        } finally {
            _isRunning = false;
        }
    }

    /**
     * <p>Loop through the entire list of update URLs.
     * For each one, first get the version from the first 56 bytes and see if
     * it is newer than what we are running now.
     * If it is, get the whole thing.
     */
    protected void update() {
        // Do a PartialEepGet on the selected URL, check for version we expect,
        // and loop if it isn't what we want.
        // This will allows us to do a release without waiting for the last host to install the update.
        // Alternative: In bytesTransferred(), Check the data in the output file after
        // we've received at least 56 bytes. Need a cancel() method in EepGet ?

        boolean shouldProxy;
        String proxyHost;
        int proxyPort;
        boolean isSSL = false;
        if (_method == HTTP) {
            shouldProxy = _context.getProperty(ConfigUpdateHandler.PROP_SHOULD_PROXY, ConfigUpdateHandler.DEFAULT_SHOULD_PROXY);
            if (shouldProxy) {
                proxyHost = _context.getProperty(ConfigUpdateHandler.PROP_PROXY_HOST, ConfigUpdateHandler.DEFAULT_PROXY_HOST);
                proxyPort = ConfigUpdateHandler.proxyPort(_context);
                if (proxyPort == ConfigUpdateHandler.DEFAULT_PROXY_PORT_INT &&
                    proxyHost.equals(ConfigUpdateHandler.DEFAULT_PROXY_HOST) &&
                    _context.portMapper().getPort(PortMapper.SVC_HTTP_PROXY) < 0) {
                    String msg = _t("HTTP client proxy tunnel must be running");
                    if (_log.shouldWarn())
                        _log.warn(msg);
                    updateStatus("<b>" + msg + "</b>");
                    _mgr.notifyTaskFailed(this, msg, null);
                    return;
                }
            } else {
                // TODO, wrong method, fail
                proxyHost = null;
                proxyPort = 0;
            }
        } else if (_method == HTTP_CLEARNET) {
            shouldProxy = false;
            proxyHost = null;
            proxyPort = 0;
        } else if (_method == HTTPS_CLEARNET) {
            shouldProxy = false;
            proxyHost = null;
            proxyPort = 0;
            isSSL = true;
        } else {
            throw new IllegalArgumentException();
        }

        if (_urls.isEmpty()) {
            // not likely, don't bother translating
            String msg = "Update source list is empty, cannot download update";
            updateStatus("<b>" + msg + "</b>");
            _log.error(msg);
            _mgr.notifyTaskFailed(this, msg, null);
            return;
        }

        for (URI uri : _urls) {
            _currentURI = uri;
            String updateURL = uri.toString();
            if ((_method == HTTP && !"http".equals(uri.getScheme())) ||
                (_method == HTTP_CLEARNET && !"http".equals(uri.getScheme())) ||
                (_method == HTTPS_CLEARNET && !"https".equals(uri.getScheme())) ||
                uri.getHost() == null ||
                (_method != HTTP && uri.getHost().toLowerCase(Locale.US).endsWith(".i2p"))) {
                if (_log.shouldWarn()) {_log.warn("Bad update URI " + uri + " for method " + _method);}
                continue;
            }

            updateStatus("<b>" + _t("Updating from {0}", linkify(updateURL)) + "</b>");
            if (_log.shouldDebug()) {_log.debug("Selected update URL: " + updateURL);}

            // Check the first 56 bytes for the version.
            // Only plaintext sources are pre-checked: the partial fetch uses
            // EepGet, which cannot read from an SSL URL. Without the
            // pre-check we download the whole file before knowing the version,
            // and _newVersion stays null (see transferComplete()).
            _newVersion = null;
            if (!isSSL) {
                _isPartial = true;
                _baos.reset();
                try {
                    // PartialEepGet retries (default 10) so a transient empty or
                    // flaky upstream response is not treated as an unresponsive source.
                    _get = new PartialEepGet(_context, proxyHost, proxyPort, _baos, updateURL, TrustedUpdate.HEADER_BYTES);
                    _get.addStatusListener(UpdateRunner.this);
                    _get.fetch(CONNECT_TIMEOUT);
                } catch (Throwable t) { /* ignored */ }
                _isPartial = false;
                if (_newVersion == null) {continue;}
            }

            // Now get the whole thing
            try {
                if (shouldProxy) {_get = new EepGet(_context, proxyHost, proxyPort, 40, _updateFile, updateURL, false);} // 40 retries!!
                else if (isSSL) {_get = new SSLEepGet(_context, _updateFile, updateURL);}
                else {_get = new EepGet(_context, 1, _updateFile, updateURL, false);}
                _get.addStatusListener(UpdateRunner.this);
                _get.fetch(CONNECT_TIMEOUT, -1, shouldProxy ? INACTIVITY_TIMEOUT : NOPROXY_INACTIVITY_TIMEOUT);
            } catch (Throwable t) {_log.error("Error updating", t);}
            if (this.done) {break;}
        }
        (new File(_updateFile)).delete();
        if (!this.done) {_mgr.notifyTaskFailed(this, "", null);}
    }

    /**
     * <p>An attempt failed. We do not abort here - EepGet retries on its own -
     * so this only reports the failure to the user.
     * <p>
     * First of the EepGet listeners below; the same listeners are used for
     * both the partial and the full EepGet, with a couple of adjustments
     * depending on which mode.
     */
    public void attemptFailed(String url, long bytesTransferred, long bytesRemaining, int currentAttempt, int numRetries, Exception cause) {
        if (_log.shouldDebug()) {_log.debug("Attempt failed on " + url, cause);}
        _mgr.notifyAttemptFailed(this, url, null); // ignored
    }

    /**
     * <p>Download progress callback; updates the console status line with the
     * bytes transferred so far. Ignored in partial-update mode, where the
     * byte counts cover the whole archive, not the pending range.
     */
    public void bytesTransferred(long alreadyTransferred, int currentWrite, long bytesTransferred, long bytesRemaining, String url) {
        if (_isPartial) {return;}
        long d = currentWrite + bytesTransferred;
        String status = "<b>" + _t("Updating I2P").replace("Updating I2P", "Downloading I2P Update") + "&hellip;</b>";
        if (url.contains("skank"))
            status = "<b>" + _t("Updating I2P").replace("Updating", "Downloading")
                                               .replace("I2P", "I2P+")
                                               .replace("I2P+", "I2P+ Update") + "&hellip;</b>";
        _mgr.notifyProgress(this, status, d, d + bytesRemaining);
    }

    /**
     * <p>Download finished. In partial-update mode extracts the new version
     * from the downloaded data and compares it with what we have now,
     * returning without an update if it is not newer; otherwise hands the
     * update off to the update manager, which verifies the signature.
     */
    public void transferComplete(long alreadyTransferred, long bytesTransferred, long bytesRemaining, String url, String outputFile, boolean notModified) {
        if (_isPartial) {
            // Compare version with what we have now
            String newVersion = TrustedUpdate.getVersionString(new ByteArrayInputStream(_baos.toByteArray()));
            boolean newer = VersionComparator.comp(newVersion, _currentVersion) > 0;
            if (newer) {_newVersion = newVersion;}
            else {
                updateStatus("<b>" + _t("No new version found at {0}", linkify(url)) + "</b>");
                if (_log.shouldWarn())
                    _log.warn("Found old version \"" + newVersion + "\" at " + url);
            }
            return;
        }

        // No partial pre-check was done (SSL source), so the version in the
        // file is unknown here. Report it as such rather than reading the
        // file again; notifyComplete() verifies the signature anyway.
        if (_newVersion == null) {_newVersion = "unknown";}
        File tmp = new File(_updateFile);
        if (_mgr.notifyComplete(this, _newVersion, tmp)) {this.done = true;}
        else {tmp.delete();} // corrupt
    }

    /**
     * <p>One download attempt failed for good; EepGet retries on its own, so
     * this reports the failure to the update manager for the console.
     */
    public void transferFailed(String url, long bytesTransferred, long bytesRemaining, int currentAttempt) {
        if (_log.shouldWarn()) {
            _log.warn("Update from " + url + " did not download completely (" + bytesRemaining +
                      " remaining after " + currentAttempt + " tries)");
        }
        updateStatus("<b>" + _t("Transfer of {0} failed", linkify(url)) + "</b>");
        _mgr.notifyAttemptFailed(this, url, null);
        // update() will call notifyTaskFailed() after last URL
    }

    /**
     * <p>HTTP response headers are not used to determine the update version.
     */
    public void headerReceived(String url, int attemptNum, String key, String val) { /* nop */ }

    /**
     * <p>A retry is starting. Retries are counted by {@link EepGet}, which reports the
     * final failure through {@link #transferFailed}, so there is nothing to do.
     */
    public void attempting(String url) { /* nop */ }

    /**
     * <p>Report progress to the user.
     *
     * @param s the progress line to show, already translated
     */
    protected void updateStatus(String s) {_mgr.notifyProgress(this, s);}

    /**
     * <p>Wrap a URL in an anchor tag for display.
     * @param url the URL to link to
     * @return the anchor-tagged HTML for that URL
     */
    protected static String linkify(String url) {return ConsoleUpdateManager.linkify(url);}

    /**
     * <p>Translate a string.
     *
     * @param s the message key to look up
     * @return the translated text, or the key itself if there is no translation
     */
    protected String _t(String s) {return _mgr._t(s);}

    /**
     * <p>Translate a string with a parameter.
     *
     * @param s the message key to look up
     * @param o substituted for {0} in the message
     * @return the translated text, or the key itself if there is no translation
     */
    protected String _t(String s, Object o) {return _mgr._t(s, o);}

    /**
     * <p>Handler summary for log messages.
     *
     * @return the class name, type, ID, method and URI
     */
    @Override
    public String toString() {return getClass().getName() + ' ' + getType() + ' ' + getID() + ' ' + getMethod() + ' ' + getURI();}

}

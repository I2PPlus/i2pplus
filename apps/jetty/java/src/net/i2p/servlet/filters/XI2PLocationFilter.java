package net.i2p.servlet.filters;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Properties;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import net.i2p.I2PAppContext;
import net.i2p.I2PException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.PrivateKeyFile;
import net.i2p.util.Log;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.handler.HandlerWrapper;

/**
 * <p>Adds a header, X-I2P-Location, to requests when they do **not** come in on an I2P hostname.
 * This header contains a URL that looks like: [scheme://][i2phostname.i2p][/path][?query]
 * and expresses the I2P-Equivalent URL of the clearnet query. Clients can use this to prompt
 * users to switch from a non-I2P host to an I2P host or to redirect them automatically. It
 * automatically enabled on the default I2P site located on port 7658 by default.
 *
 * @since 0.9.51
 */
public class XI2PLocationFilter extends HandlerWrapper {
    /**
     * <p>No location header prefix is cached and no failure is recorded; {@link #setLocation} picks
     * the prefix up from the first request that carries one.
     */
    public XI2PLocationFilter() {}

    /** <p>Config key enabling the location header. */
    private static final String PROP_ENABLE_LOCATION_HEADER = "i2p.tunnel.webserverLocationHeader";
    /** <p>The cached header value. */
    private String X_I2P_Location = null;
    /** <p>When the last fetch failed. */
    private long lastFailure = -1;
    /** <p>Time before retrying after a failure. */
    private static final long failTimeout = 600000;
    /** <p>The log for the filter. */
    private final Log _log = I2PAppContext.getGlobalContext().logManager().getLog(XI2PLocationFilter.class);


    /**
     * <p>Caches the header value.
     *
     * @param xi2plocation the value to cache
     */
    private synchronized void setLocation(String xi2plocation) {
        if (_log.shouldInfo())
            _log.info("Checking X-I2P-Location header prefix: " + xi2plocation);
        if (X_I2P_Location != null)
            return;
        if (xi2plocation == null)
            return;
        if (xi2plocation.isEmpty())
            return;
        X_I2P_Location = xi2plocation;
        if (_log.shouldInfo())
            _log.info("Caching X-I2P-Location header prefix: " + X_I2P_Location);
    }

    /**
     * <p>Whether to retry the fetch after a failure.
     *
     * @return true when it is time to retry
     */
    private synchronized boolean shouldRecheck() {
        boolean settable = (X_I2P_Location == null);
        if (!settable) return settable;
        if (lastFailure == -1) {
            lastFailure = System.currentTimeMillis();
            if (_log.shouldDebug())
                _log.debug("Setting the X-I2P-Location header -> First attempt for this instance");
            return settable;
        }
        if ((System.currentTimeMillis() - lastFailure) > failTimeout){
            lastFailure = System.currentTimeMillis();
            if (_log.shouldDebug())
                _log.debug("Attempt to re-check X-I2P-Location header failed (10min timeout reached)");
            return settable;
        }
        if (_log.shouldDebug())
            _log.debug("Not attempting to re-check X-I2P-Location header");
        return false;
    }

    /**
     * <p>Gets the location header for a target.
     *
     * @param host the target host
     * @param port the target port
     * @return the header value
     */
    private synchronized String getXI2PLocation(String host, String port) {
        boolean shouldConfigure = I2PAppContext.getGlobalContext().getBooleanProperty(PROP_ENABLE_LOCATION_HEADER);
        File configDir = I2PAppContext.getGlobalContext().getConfigDir();
        File tunnelConfig = new File(configDir, "i2ptunnel.config");
        boolean isSingleFile = tunnelConfig.exists();
        if (!isSingleFile && shouldConfigure) {
            File tunnelConfigD = new File(configDir, "i2ptunnel.config.d");
            File[] configFiles = tunnelConfigD.listFiles(new net.i2p.util.FileSuffixFilter(".config"));
            if (configFiles == null)
                return null;
            for (int fnum=0; fnum < configFiles.length; fnum++) {
                Properties tunnelProps = new Properties();
                try {
                    DataHelper.loadProps(tunnelProps, configFiles[fnum]);
                    String targetHost = tunnelProps.getProperty("targetHost");
                    boolean hostmatch = (host.equals(targetHost) || "0.0.0.0".equals(targetHost) || "::".equals(targetHost));
                    if ( hostmatch && port.equals(tunnelProps.getProperty("targetPort")) ) {
                        String sh = tunnelProps.getProperty("spoofedHost");
                        if (sh != null && sh.endsWith(".i2p"))
                            return sh;
                        String kf = tunnelProps.getProperty("privKeyFile");
                        if (kf != null) {
                            File keyFile = I2PAppContext.getGlobalContext().keyFile(kf);
                            if (keyFile.exists()) {
                                PrivateKeyFile pkf = new PrivateKeyFile(keyFile);
                                try {
                                    Destination rv = pkf.getDestination();
                                    if (rv != null)
                                        return rv.toBase32();
                                } catch (I2PException e) {
                                    if (_log.shouldWarn())
                                        _log.warn("Unable to set X-I2P-Location -> Keys not ready"
                                                  + " (safe to ignore, resolves after the first run)"
                                                  + "\n* Error: " + DataHelper.messageOf(e));
                                    return null;
                                } catch (IOException e) {
                                    if (_log.shouldWarn())
                                        _log.warn("Unable to set X-I2P-Location -> Location not initialized (probably safe to ignore)\n* Error: " + DataHelper.messageOf(e));
                                    return null;
                                }
                            }
                        }
                        if (_log.shouldWarn())
                            _log.warn("Unable to set X-I2P-Location -> Location target not found in any I2PTunnel config");
                        return null;
                    }
                } catch (IOException ioe) {
                    if (_log.shouldWarn())
                        _log.warn("Unable to set X-I2P-Location -> Location not initialized (probably safe to ignore)\n* Error: " + DataHelper.messageOf(ioe));
                    return null;
                }
            }
        } else {
            // don't bother
        }
        return null;
    }

    /**
     * <p>Builds the header value from the request.
     *
     * @param httpRequest the request to describe
     * @return the header value
     */
    private synchronized String headerContents(final HttpServletRequest httpRequest) {
        if (X_I2P_Location != null) {
            String scheme = httpRequest.getScheme();
            if (scheme == null)
                 scheme = "";
            String path = httpRequest.getPathInfo();
            if (path == null)
                path = "";
            String query = httpRequest.getQueryString();
            if (query == null)
                query = "";
            try {
                if (query.isEmpty()) {
                    URI uri = new URI(scheme, X_I2P_Location, path, null);
                    String encodedURL = uri.toASCIIString();
                    return encodedURL;
                } else {
                    URI uri = new URI(scheme, X_I2P_Location, path, query, null);
                    String encodedURL = uri.toASCIIString();
                    return encodedURL;
                }
            } catch(URISyntaxException use) {
                return null;
            }
        }
        return null;
    }

    @Override
    public void handle(final String target, final Request request, final HttpServletRequest httpRequest, HttpServletResponse httpResponse)
    throws IOException, ServletException {
        final String hashHeader = httpRequest.getHeader("X-I2P-DestHash");

        if (hashHeader == null) {
            if (shouldRecheck()) {
                // Jetty has no local address for some requests - one read after its
                // socket is gone, or a held async request. The lookup below matches that
                // address against the tunnel configs, so a null there matches nothing, and
                // it throws before the request is ever handed on.
                String localAddr = request.getLocalAddr();
                if (localAddr == null) {
                    if (_log.shouldDebug())
                        _log.debug("No local address for the request -> Skipping the X-I2P-Location lookup");
                } else {
                    String xi2plocation = getXI2PLocation(localAddr, String.valueOf(request.getLocalPort()));
                    if (_log.shouldInfo())
                       _log.info("Checking X-I2P-Location header for " + localAddr + ":" + request.getLocalPort() + " (Prefix: " + xi2plocation + ")");
                    setLocation(xi2plocation);
                }
            }
            String headerURL = headerContents(httpRequest);
            if (headerURL != null) {
                if (_log.shouldInfo())
                    _log.info("Checking X-I2P-Location header: " + headerURL);
                httpResponse.addHeader("X-I2P-Location", headerURL);
            }
        }

        _handler.handle(target, request, httpRequest, httpResponse);
    }
}

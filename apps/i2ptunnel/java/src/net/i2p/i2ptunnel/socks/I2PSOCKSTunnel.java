// License: GPLv2+ with I2PTunnel exception. See I2PTunnel.java and docs/LICENSES.md
package net.i2p.i2ptunnel.socks;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.StringTokenizer;
import net.i2p.client.naming.NamingService;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketOptions;
import net.i2p.i2ptunnel.I2PTunnel;
import net.i2p.i2ptunnel.I2PTunnelClientBase;
import net.i2p.i2ptunnel.I2PTunnelRunner;
import net.i2p.i2ptunnel.Logging;
import net.i2p.i2ptunnel.TunnelController;
import net.i2p.socks.SOCKSException;
import net.i2p.util.EventDispatcher;
import net.i2p.util.Log;

/**
 * <p>SOCKS proxy server that routes TCP connections through I2P network.
 * <p>
 * This class implements a SOCKS4a/5 proxy server that accepts local SOCKS
 * connections and forwards them to I2P destinations or configured outproxies.
 * It supports both I2P destination routing (for .i2p addresses) and
 * outproxy routing for clearnet access, with authentication and port-specific
 * proxy configuration.
 * <p>
 * The tunnel provides dynamic destination resolution, connection management,
 * and serves as a flexible proxy solution for applications that support
 * SOCKS protocol, enabling seamless I2P integration for various clients.
 */
public class I2PSOCKSTunnel extends I2PTunnelClientBase {

    /**
     * <p>This is a standard soTimeout, not a total timeout.
     * We have no slowloris protection on the client side.
     * See I2PTunnelHTTPServer or SAM's ReadLine if we need that.
     * @since 0.9.33
     */
    protected static final int INITIAL_SO_TIMEOUT = 30*1000;

    /**
     * <p>Proxy settings by port, with a "default" entry for the rest.
     * Replaced wholesale (never mutated in place) by parseOptions() on the
     * config thread while connection threads read it — the volatile reference
     * gives them a consistent snapshot.
     */
    private volatile Map<String, List<String>> proxies = new HashMap<>(2);

    /**
     * <p>The HTTP auth realm presented to clients that authenticate.
     *
     * @since 0.9.57 for storing passwords
     */
    public static final String AUTH_REALM = "I2P SOCKS Proxy";
    /**
     * <p>The property naming the outproxy type ("none", "HTTP", "SOCKS", "SOCKS4a").
     *
     * @since 0.9.57
     */
    public static final String PROP_OUTPROXY_TYPE = "outproxyType";

    /**
     * <p>Create a SOCKS proxy on the given local port.
     * <p>
     * Since 0.9.20 this is fast, and does NOT connect the manager to the router,
     * or open the local socket. You MUST call startRunning() for that.
     *
     * @param localPort the local port to listen on
     * @param l the logging instance
     * @param ownDest whether to use own destination
     * @param notifyThis the event dispatcher for notifications
     * @param tunnel the I2P tunnel
     * @param pkf private key file name or null for transient key
     */
    public I2PSOCKSTunnel(int localPort, Logging l, boolean ownDest, EventDispatcher notifyThis, I2PTunnel tunnel, String pkf) {
        super(localPort, ownDest, l, notifyThis, "SOCKS Proxy on " + tunnel.listenHost + ':' + localPort, tunnel, pkf);
        // force connect delay and bulk profile
        Properties opts = tunnel.getClientOptions();
        opts.setProperty("i2p.streaming.connectDelay", "150");
        opts.remove("i2p.streaming.maxWindowSize");
        setName("SocksProxy");
        proxies = new HashMap<>(1);
        parseOptions();
        notifyEvent("openSOCKSTunnelResult", "ok");
    }

    protected void clientConnectionRun(Socket s) {
        I2PSocket destSock = null;
        try {
            try {
                s.setSoTimeout(INITIAL_SO_TIMEOUT);
            } catch (SocketException ioe) { /* ignored */ }
            SOCKSServer serv = SOCKSServerFactory.createSOCKSServer(_context, s, getTunnel().getClientOptions());
            Socket clientSock = serv.getClientSocket();
            try {
                s.setSoTimeout(0);
            } catch (SocketException ioe) { /* ignored */ }
            destSock = serv.getDestinationI2PSocket(this);
            I2PTunnelRunner t = new I2PTunnelRunner(clientSock, destSock, sockLock, null, null, mySockets,
                                           (I2PTunnelRunner.FailCallback) null);
            t.setExecutor(_executor);
            t.run();
        } catch (SOCKSException e) {
            if (_log.shouldWarn())
                _log.warn("The SOCKS connection failed -> Closing the socket" + Log.errorWords(e));
        } finally {
            // only because we are running it inline
            closeSocket(s);
            if (destSock != null) try { destSock.close(); } catch (IOException ioe) { /* ignored */ }
        }
    }

/** <p>Prefix of the per-port proxy property names. */
    public static final String PROP_PROXY_PREFIX = "i2ptunnel.socks.proxy.";
    /** <p>The key used for the default (first) proxy. */
    public static final String DEFAULT = "default";
    /** <p>The full property name of the default proxy. */
    public static final String PROP_PROXY_DEFAULT = PROP_PROXY_PREFIX + DEFAULT;

    /**
     * <p>Update the outproxy list then call super.
     *
     * @since 0.9.57
     */
    @Override
    public void optionsUpdated(I2PTunnel tunnel) {
        if (getTunnel() != tunnel)
            return;
        parseOptions();
        super.optionsUpdated(tunnel);
    }

    /** <p>Reads the proxy settings out of the tunnel's options and swaps in the new map. */
    private void parseOptions() {
        Properties opts = getTunnel().getClientOptions();
        if (!opts.containsKey(PROP_PROXY_DEFAULT)) {
            String proxyList = opts.getProperty(TunnelController.PROP_PROXIES);
            if (proxyList != null)
                opts.setProperty(PROP_PROXY_DEFAULT, proxyList);
        }
        Map<String, List<String>> newProxies = new HashMap<>(4);
        for (Map.Entry<Object, Object> e : opts.entrySet()) {
           String prop = (String)e.getKey();
           if ((!prop.startsWith(PROP_PROXY_PREFIX)) || prop.length() <= PROP_PROXY_PREFIX.length())
              continue;
           String port = prop.substring(PROP_PROXY_PREFIX.length());
           List<String> proxyList = new ArrayList<>(1);
           StringTokenizer tok = new StringTokenizer((String)e.getValue(), ", \t");
           while (tok.hasMoreTokens()) {
               String proxy = tok.nextToken().trim();
               String host = proxy;
               int colon = proxy.indexOf(':');
               if (colon > 0) {host = host.substring(0, colon);}
               if (NamingService.isI2PHost(host)) {proxyList.add(proxy);}
               else {
                   String m = "Non-i2p SOCKS outproxy: " + proxy;
                   l.log(m);
                   _log.error(m);
               }
           }
           newProxies.put(port, proxyList);
        }
        proxies = newProxies;
    }

    /**
     * <p>Gets the proxy map for all configured ports.
     *
     * @return a map of port strings to proxy lists
     */
    public Map<String, List<String>> getProxyMap() {return proxies;}

    /**
     * <p>Get the default proxy list.
     *
     * @return the default proxy list
     */
    public List<String> getDefaultProxies() {return proxies.get(DEFAULT);}

    /**
     * <p>Gets the proxy list for a specific port.
     * <p>
     * If no proxies are configured for the port, returns the default proxies.
     * </p>
     *
     * @param port the local port to get proxies for
     * @return the list of proxy destinations for the port, or default proxies
     */
    public List<String> getProxies(int port) {
        List<String> rv = proxies.get(Integer.toString(port));
        if (rv == null) {rv = getDefaultProxies();}
        return rv;
    }

    /**
     * <p>Build socket options from the tunnel config merged with overrides.
     *
     * @param overrides properties to override the default options
     * @return the built socket options
     * @since 0.8.2
     */
    public I2PSocketOptions buildOptions(Properties overrides) {
        // Merge into a copy — putAll on the tunnel's shared options wrote
        // per-connection overrides (e.g. streaming.connectDelay) permanently
        // into every consumer of getClientOptions().
        Properties defaultOpts = new Properties();
        defaultOpts.putAll(getTunnel().getClientOptions());
        defaultOpts.putAll(overrides);
        // delayed start
        verifySocketManager();
        I2PSocketOptions opts = sockMgr.buildOptions(defaultOpts);
        if (!defaultOpts.containsKey(I2PSocketOptions.PROP_CONNECT_TIMEOUT))
            opts.setConnectTimeout((long) 60 * 1000);
        return opts;
    }

}

package net.i2p.router.web.helpers;

import java.io.IOException;
import java.text.Collator;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import javax.servlet.http.HttpSession;

import net.i2p.app.ClientAppManager;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.stat.RateConstants;
import net.i2p.data.Hash;
import net.i2p.data.i2cp.SessionConfig;
import net.i2p.data.LeaseSet;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterVersion;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.router.networkdb.kademlia.KademliaNetworkDatabaseFacade;
import net.i2p.router.networkdb.reseed.ReseedChecker;
import net.i2p.router.transport.FIFOBandwidthLimiter;
import net.i2p.router.transport.TransportUtil;
import net.i2p.router.web.CSSHelper;
import net.i2p.router.web.ConfigUpdateHandler;
import net.i2p.router.web.DeadlockDetector;
import net.i2p.router.web.HelperBase;
import net.i2p.router.web.NewsHelper;
import net.i2p.servlet.util.ServletUtil;
import net.i2p.stat.Rate;
import net.i2p.stat.RateStat;
import net.i2p.util.PortMapper;
import net.i2p.util.SystemVersion;
import net.i2p.CoreVersion;
import net.i2p.I2PAppContext;

/**
 * <p>Simple helper to query the appropriate router for data necessary to render
 * the summary sections on the router console.
 * <p>
 * For the full summary bar use {@link #renderSummaryBar()}.
 */
public class SidebarHelper extends HelperBase {

    /**
     * <p>No HTTP session is bound yet, so the summary sections fall back to the
     * session-less nonce path until {@link #storeSession} supplies one.
     */
    public SidebarHelper() {}

    /** <p>Active HTTP session for nonce-based form validation. */
    private HttpSession _session;

    /**
     * <p>Expiry for the cached tunnel build success. The cache is shared
     * across requests and refreshed once per sidebar cycle, not on
     * every render.
     */
    private static volatile long _buildSuccessCachedUntil;
    /** <p>Expiry for the cached concurrency string. */
    private static volatile long _concurrencyCachedUntil;
    /** <p>Expiry for the cached share ratio string. */
    private static volatile long _shareRatioCachedUntil;
    /** <p>Expiry for the cached active profile count. */
    private static volatile long _activeProfilesCachedUntil;
    /** <p>Cached tunnel build success percentage. */
    private static volatile int _cachedTunnelBuildSuccess;
    /** <p>Cached concurrency string. */
    private static volatile String _cachedConcurrency;
    /** <p>Cached share ratio string. */
    private static volatile String _cachedShareRatio;
    /** <p>Cached active profile count. */
    private static volatile int _cachedActiveProfiles;

/**
 * <p>How long cached sidebar stats stay valid: one sidebar refresh interval.
 * Never shorter than 1 second so concurrent renders share the cache.
 *
 * @return the refresh interval, in milliseconds
 * @since 0.9.72+
 */
    private long statsCacheMs() {
        int refresh = _context.getProperty(CSSHelper.PROP_REFRESH, 3);
        if (refresh < 1) {refresh = 3;}
        return refresh * 1000L;
    }

    /**
     * <p>For form validation and session-bound nonce generation.
     *
     * @param session the request session to bind, read back when minting CSRF
     * nonces and when rendering the config restart status
     * @since 0.9.69
     */
    public void storeSession(HttpSession session) { _session = session; }

    /**
     * <p>
     * The session bound by {@link #storeSession} - the one {@link CSSHelper#getNonce(HttpSession)}
     * mints into and the console validates a submitted nonce against, so a link that
     * carries any other value is refused.
     *
     * @return the request session, or null on a request that has none
     * @since 0.9.72+
     */
    HttpSession getSession() {return _session;}

    /** <p>Thin space separator. */
    static final String THINSP = " / ";
    /** <p>Separator character for summary bar section configuration. */
    private static final char S = ',';
    /** <p>Integer formatter with thousands separators. */
    private static final DecimalFormat INTEGER_FORMAT = new DecimalFormat("###,###,##0");
    /**
     * <p>Format a long value with thousands separators.
     *
     * @param val the number to format, grouped in thousands
     * @return the formatted digits with grouping separators
     */
    private static String fmtInt(long val) { synchronized (INTEGER_FORMAT) { return INTEGER_FORMAT.format(val); } }
    /** <p>Zero-decimal-place formatter. */
    private static final DecimalFormat ZERO_DECIMAL = new DecimalFormat("##0");
    /** <p>Zero-decimal one-digit formatter. */
    private static final DecimalFormat ZERO_ONE_DECIMAL = new DecimalFormat("##0.0");
    /** <p>Zero-decimal two-digit formatter. */
    private static final DecimalFormat ZERO_TWO_DECIMALS = new DecimalFormat("##0.00");
    /** <p>Global application context. */
    I2PAppContext ctx = I2PAppContext.getGlobalContext();
    /** <p>Property name for advanced mode toggle. */
    private static final String PROP_ADVANCED = "routerconsole.advanced";
    /** <p>Property name for unified sidebar toggle. */
    private static final String PROP_UNIFIED_SIDEBAR = "routerconsole.unifiedSidebar";
    /**
     * <p>Whether advanced mode is on, which selects the fuller sidebar sections.
     * @return true if routerconsole.advanced is set
     */
    @Override
    public boolean isAdvanced() {return ctx.getBooleanProperty(PROP_ADVANCED);}
    /**
     * <p>Whether the unified sidebar layout is used instead of the classic one.
     * @return true if routerconsole.unifiedSidebar is set
     */
    public boolean unifiedSidebar() {return _context.getBooleanProperty(PROP_UNIFIED_SIDEBAR);}
    /** <p>Property prefix for summary bar section configuration per page. */
    static final String PROP_SUMMARYBAR = "routerconsole.summaryBar.";
    /** <p>First version the router was started with, used to detect new installs. */
    String firstVersion = ctx.getProperty("router.firstVersion");
    /** <p>Current I2P core version. */
    String version = CoreVersion.VERSION;

    /** <p>Default full summary bar sections for new users. */
    static final String DEFAULT_FULL_NEWUSER =
        "RouterInfo" + S +
        "CPUBar" + S +
        "MemoryBar" + S +
        "UpdateStatus" + S +
        "Bandwidth" + S +
        "BandwidthGraph" + S +
        "NetworkReachability" + S +
        "FirewallAndReseedStatus" + S +
        "I2PServices" + S +
        "I2PInternals" + S +
        "HelpAndFAQ" + S +
        "Peers" + S +
        "Tunnels" + S +
        "TunnelStatus" + S +
        "NewsHeadings" + S +
        "RestartStatus" + S +
        "Destinations" + S +
        "";

    /** <p>Default full summary bar sections. */
    static final String DEFAULT_FULL =
        "RouterInfo" + S +
        "CPUBar" + S +
        "MemoryBar" + S +
        "UpdateStatus" + S +
        "Bandwidth" + S +
        "BandwidthGraph" + S +
        "NetworkReachability" + S +
        "FirewallAndReseedStatus" + S +
        "I2PServices" + S +
        "I2PInternals" + S +
        "Peers" + S +
        "Tunnels" + S +
        "TunnelStatus" + S +
        "NewsHeadings" + S +
        "RestartStatus" + S +
        "Destinations" + S +
        "";

    /** <p>Default full summary bar sections for advanced mode. */
    static final String DEFAULT_FULL_ADVANCED =
        "AdvancedRouterInfo" + S +
        "CPUBar" + S +
        "MemoryBar" + S +
        "UpdateStatus" + S +
        "Bandwidth" + S +
        "BandwidthGraph" + S +
        "NetworkReachability" + S +
        "FirewallAndReseedStatus" + S +
        "I2PServices" + S +
        "I2PInternals" + S +
        "Advanced" + S +
        "Peers" + S +
        "Tunnels" + S +
        "Congestion" + S +
        "NewsHeadings" + S +
        "RestartStatus" + S +
        "Destinations" + S +
        "";

    /** <p>Default minimal summary bar sections. */
    static final String DEFAULT_MINIMAL =
        "ShortRouterInfo" + S +
        "CPUBar" + S +
        "MemoryBar" + S +
        "UpdateStatus" + S +
        "Bandwidth" + S +
        "BandwidthGraph" + S +
        "NetworkReachability" + S +
        "FirewallAndReseedStatus" + S +
        "Peers" + S +
        "Tunnels" + S +
        "NewsHeadings" + S +
        "RestartStatus" + S +
        "Destinations" + S +
        "";

     /**
      * <p>Default minimal summary bar sections for advanced mode
      *
      * @since 0.9.32
      */
    static final String DEFAULT_MINIMAL_ADVANCED =
        "AdvancedRouterInfo" + S +
        "CPUBar" + S +
        "MemoryBar" + S +
        "UpdateStatus" + S +
        "Bandwidth" + S +
        "BandwidthGraph" + S +
        "NetworkReachability" + S +
        "FirewallAndReseedStatus" + S +
        "Peers" + S +
        "Tunnels" + S +
        "Congestion" + S +
        "NewsHeadings" + S +
        "RestartStatus" + S +
        "Destinations" + S +
        "";

    /**
     * <p>Retrieve the shortened 4 character ident for the router located within
     * the current JVM at the given context.
     *
     * @return the first 4 base64 characters of the router hash, or the
     *         {@code "[no router]"} / {@code "[unknown]"} placeholder when no
     *         local router is running
     */
    public String getIdent() {
        if (_context == null) {return "[no router]";}
        if (_context.routerHash() != null) {return _context.routerHash().toBase64().substring(0, 4);}
        return "[unknown]";
    }

    /**
     * <p>Retrieve the version number of the router.
     *
     * @return {@link RouterVersion#FULL_VERSION}
     */
    public String getVersion() {return RouterVersion.FULL_VERSION;}

    /**
     * <p>Retrieve a pretty printed uptime count (ala 4d or 7h or 39m).
     *
     * @return the formatted duration, or the {@code "[no router]"} /
     * {@code "[not up]"} placeholder when no router is running
     */
    public String getUptime() {
        if (_context == null) {return "[no router]";}
        Router router = _context.router();
        if (router == null) {return "[not up]";}
        return DataHelper.formatDuration2(router.getUptime());
    }

    /**
     * <p>Whether manual reseed should be allowed, based on uptime and known router count
     * or the always-allow property.
     *
     * @return true if the network database is up and either reseed is warranted
     *         or it has been force-allowed, else false
     */
    public boolean allowReseed() {
        long uptime = _context.router().getUptime();
        return _context.netDb().isInitialized() &&
               (_context.netDb().getKnownRouters() < ReseedChecker.MINIMUM && uptime > 60*1000) ||
                _context.getBooleanProperty("i2p.alwaysAllowReseed");
    }

    /**
     * <p>How many routers we know about, minus ourselves.
     *
     * @return peer count, minimum 0
     */
    public int getAllPeers() {return Math.max(_context.netDb().getKnownRouters() - 1, 0);}

    /**
     * <p>Enumeration of network reachability state values.
     * @since 0.9.33
     */
    public enum NetworkState {
        /** <p>Hidden mode active. */
        HIDDEN,
        /** <p>Reachability testing in progress. */
        TESTING,
        /** <p>Firewalled but operational. */
        FIREWALLED,
        /** <p>Fully reachable. */
        RUNNING,
        /** <p>Warning state. */
        WARN,
        /** <p>Error state. */
        ERROR,
        /** <p>Clock skew detected. */
        CLOCKSKEW,
        /** <p>VM comm system active. */
        VMCOMM;
    }

    /**
     * <p>State message to be displayed to the user in the summary bar.
     *
     * @since 0.9.31
     */
    public static class NetworkStateMessage {
        /** <p>Reachability shown on the page. */
        private NetworkState state;
        /** <p>Message explaining the reachability. */
        private String msg;

        /**
         * <p>Create a network state message.
         *
         * @param state the reachability state
         * @param msg   text already localized by the caller, which may be a
         * {@link java.text.MessageFormat} pattern such as
         * "Clock Skew of {0}"
         */
        NetworkStateMessage(NetworkState state, String msg) {setMessage(state, msg);}

        /**
         * <p>Update the state and message.
         *
         * @param state the reachability state
         * @param msg   text already localized by the caller, which may be a
         * {@link java.text.MessageFormat} pattern such as
         * "Clock Skew of {0}"
         */
        public void setMessage(NetworkState state, String msg) {
            this.state = state;
            this.msg = msg;
        }

        /**
         * <p>Gets the reachability state to show in the summary bar.
         * @return one of the NetworkState values, never null
         */
        public NetworkState getState() {return state;}

        /**
         * <p>Gets the text explaining the reachability state.
         * @return the text last set by setMessage, possibly a MessageFormat pattern
         */
        public String getMessage() {return msg;}

        /**
         * <p>Renders the state and its localized description for debug output.
         */
        @Override
        public String toString() {return "(" + state + ", " + msg + ')';}
    }

    /**
     * <p>Gets the router's network reachability for the summary bar.
     * @return the state plus a localized message explaining it
     */
    public NetworkStateMessage getReachability() {return reachability();}

    /**
     * <p>Asks the router how reachable it is.
     *
     * @return the state and the message to show
     */
    private NetworkStateMessage reachability() {
        if (_context.commSystem().isDummy()) {return new NetworkStateMessage(NetworkState.VMCOMM, "VM Comm System");}
/*
        if (_context.router().getUptime() > 60*1000 &&
            !_context.clientManager().isAlive() &&
            !_context.router().gracefulShutdownInProgress() &&
            !_context.router().isRestarting())
            return new NetworkStateMessage(NetworkState.ERROR, _t("Client Manager I2CP Error"));
// TODO: display advice in .sb_warning i.e. repurposed showFirewallWarning  ->  _t("Check logs!"));  // not a router problem but the user should know
    */
        // Warn based on actual skew from peers, not update status, so if we successfully offset
        // the clock, we don't complain.
        long skew = _context.commSystem().getFramedAveragePeerClockSkew(10);
        // Display the actual skew, not the offset
        if (Math.abs(skew) > 30*1000) {
            return new NetworkStateMessage(NetworkState.CLOCKSKEW, _t("Clock Skew of {0}", DataHelper.formatDuration2(Math.abs(skew))));
        }
        if (_context.router().isHidden()) {return new NetworkStateMessage(NetworkState.HIDDEN, _t("Hidden"));}
        RouterInfo routerInfo = _context.router().getRouterInfo();
        if (routerInfo == null) {return new NetworkStateMessage(NetworkState.TESTING, _t("Testing"));}

        // TODO: Migrate/decouple + enhance .sb_netstatus linked advice to Network Reachability section,
        // add tooltips to .sb_netstatus to explain status/nature of error (user may have Reachability section hidden),
        // color .sb_netstatus text according to status
        Status status = _context.commSystem().getStatus();
        String txstatus = _context.commSystem().getLocalizedStatusString();
        NetworkState state = NetworkState.RUNNING;
        switch (status) {
            case OK:
            case IPV4_OK_IPV6_UNKNOWN:
            case IPV4_OK_IPV6_FIREWALLED:
            case IPV4_UNKNOWN_IPV6_OK:
            case IPV4_DISABLED_IPV6_OK:
            case IPV4_SNAT_IPV6_OK:
                List<RouterAddress> ras = routerInfo.getTargetAddresses("NTCP", "NTCP2");
                if (ras.isEmpty()) {return new NetworkStateMessage(NetworkState.RUNNING, txstatus);}
                byte[] ip = null;
                for (RouterAddress ra : ras) {
                    ip = ra.getIP();
                    if (ip != null) {break;}
                }
                if (ip == null) {
                    // Usually a transient issue during state transitions, possibly with hidden mod, don't show this
                    // NTCP2 addresses may not have an IP
                    return new NetworkStateMessage(NetworkState.RUNNING, txstatus);
                }
                if (TransportUtil.isPubliclyRoutable(ip, true)) { // TODO set IPv6 arg based on configuration?
                    return new NetworkStateMessage(NetworkState.RUNNING, txstatus);
                }
                return new NetworkStateMessage(NetworkState.ERROR, _t("Private TCP Address"));

            case IPV4_SNAT_IPV6_UNKNOWN:
            case DIFFERENT:
                return new NetworkStateMessage(NetworkState.ERROR, _t("SymmetricNAT"));

            case REJECT_UNSOLICITED:
                state = NetworkState.FIREWALLED;
                // fall through

            case IPV4_DISABLED_IPV6_FIREWALLED:
                if (routerInfo.getTargetAddress("NTCP") != null) {
                    return new NetworkStateMessage(NetworkState.WARN, _t("Firewalled with Inbound TCP Enabled"));
                }

            // fall through...
            case IPV4_FIREWALLED_IPV6_OK:
            case IPV4_FIREWALLED_IPV6_UNKNOWN:
                if ((_context.netDb()).floodfillEnabled()) {
                    return new NetworkStateMessage(NetworkState.WARN, _t("Firewalled &amp; Floodfill"));
                }
                return new NetworkStateMessage(state, txstatus);

            case DISCONNECTED:
                return new NetworkStateMessage(NetworkState.ERROR, _t("Disconnected")); // .sb_warning shows -> _t("Check Network Connection"));

            case HOSED:
                return new NetworkStateMessage(NetworkState.ERROR, _t("UDP Port In Use"));
            // TODO: display advice in .sb_warning -> _t("Set i2np.udp.internalPort=xxxx in advanced config and restart"));

            case UNKNOWN:
                state = NetworkState.TESTING;

            // fall through
            case IPV4_UNKNOWN_IPV6_FIREWALLED:
            case IPV4_DISABLED_IPV6_UNKNOWN:
            default:
                List<RouterAddress> ra = routerInfo.getTargetAddresses("SSU", "SSU2");
                if (ra.isEmpty() && _context.router().getUptime() > 5*60*1000) {
                    if (getActivePeers() <= 0) {
                        // TODO: display advice in .sb_warning -> _t("Check Network Connection and Firewall"));
                        return new NetworkStateMessage(NetworkState.ERROR, _t("No Active Peers"));
                    } else if (_context.getProperty(ConfigNetHelper.PROP_I2NP_NTCP_HOSTNAME) == null ||
                        _context.getProperty(ConfigNetHelper.PROP_I2NP_NTCP_PORT) == null) {
                        return new NetworkStateMessage(NetworkState.ERROR, _t("UDP Disabled &amp; Inbound TCP host/port not set"));
                    } else {
                        return new NetworkStateMessage(NetworkState.WARN, _t("Firewalled with UDP Disabled"));
                    }
                }
                return new NetworkStateMessage(state, txstatus);
        }
    }

    /**
     * <p>Retrieve amount of used memory.
     * @return a display string of {@code "used / total M"}, both in MiB
     * @since 0.9.32 uncommented
     */
    @SuppressWarnings("PMD.UnsynchronizedStaticFormatter")
    public synchronized String getMemory() {
        long tot = SystemVersion.getMaxMemory();
        // This reads much higher than the graph, possibly because it's right in
        // the middle of a console refresh... so get it from the Rate instead.
        //long free = Runtime.getRuntime().freeMemory();
        long used = 0;
        RateStat rs = _context.statManager().getRate("router.memoryUsed");
        if (rs != null) {
            Rate r = rs.getRate(RateConstants.ONE_MINUTE);
            if (r != null) {used = (long) r.getAvgOrLifetimeAvg();}
        }
        if (used <= 0) {
            long free = Runtime.getRuntime().freeMemory();
            used = tot - free;
        }
        used /= 1024*1024;
        long total = tot / (1024*1024);
        if (used > total) {used = total;}
        return fmtInt(used) + " / " + total + " M";
    }

    /**
     * <p>Render the memory usage bar with blended real-time and one-minute average.
     *
     * @return HTML for the memory bar display
     * @since 0.9.32
     */
    @SuppressWarnings("PMD.UnsynchronizedStaticFormatter")
    public synchronized String getMemoryBar() {
        long tot = SystemVersion.getMaxMemory();
        // Give 30s for stats to warm up - show 0% initially
        long uptime = _context.router().getUptime();
        long usedPc;
        long used;
        long totalMem = Runtime.getRuntime().totalMemory();
        long freeMem = Runtime.getRuntime().freeMemory();
        long realtime = totalMem - freeMem;
        RateStat rs = _context.statManager().getRate("router.memoryUsed");
        long avg = 0;

        if (rs != null) {
            Rate r = rs.getRate(RateConstants.ONE_MINUTE);
            if (r != null) {avg = (long) r.getAvgOrLifetimeAvg();}
        }

        // Weighted: 70% realtime + 30% average
        long blended = (realtime * 70 + avg * 30) / 100;
        if (uptime > 15*1000) {
            if (blended <= 0) {
                usedPc = (realtime * 100) / tot;
                used = realtime / (1024*1024);
            } else {
                usedPc = (blended * 100) / tot;
                used = blended / (1024*1024);
            }
        } else {
            usedPc = 0;
            used = 0;
        }

        if (usedPc > 100) {usedPc = 100;}
        long total = tot / (1024*1024);
        if (used > total) {used = total;}
        String bar = "<div class=\"percentBarOuter\" id=sb_memoryBar><div class=percentBarText>RAM: " +
                      fmtInt(used) + " / " + total + " M</div><div class=percentBarInner style=width:" +
                      fmtInt(usedPc) + "%></div></div>";
        return bar;
    }

    /**
     * <p>Retrieve CPU Load as a percentage.
     * @return the CPU load
     * @since 0.9.58+
     */
    public int getCPULoad() {
        if (_context == null) {return 0;}
        return SystemVersion.getCPULoad();
    }

    /**
     * <p>Retrieve CPU Load Average as a percentage.
     * @return the CPU load avg
     * @since 0.9.58+
     */
    public int getCPULoadAvg() {
        if (_context == null) {return 0;}
        return SystemVersion.getCPULoadAvg();
    }

    /**
     * <p>Retrieve System Load Average as a percentage.
     * @return the system load
     * @since 0.9.58+
     */
    public int getSystemLoad() {
        if (_context == null) {return 0;}
        return SystemVersion.getSystemLoad();
    }

    /**
     * <p>Render JVM CPU Load Bar.
     * @return the CPU bar
     * @since 0.9.58+
     */
    public String getCPUBar() {
        int cpu = getCPULoad();
        String bar = "<div class=\"percentBarOuter\" id=sb_CPUBar><div class=percentBarText>CPU: " +
                      cpu + "%" + (getSystemLoad() > 0 ? " | Sys Load Avg: " + getSystemLoad() + "%" : "") +
                      "</div><div class=percentBarInner style=width:" + cpu + "%></div></div>";
        return bar;
    }

    /**
     * <p>Retrieve Tunnel build success as a percentage.
     * Returns the higher of the 1-minute or 10-minute average.
     * @return the tunnel build success
     * @since 0.9.58+
     */
    public int getTunnelBuildSuccess() {
        if (_context == null) {return 0;}
        if (_context.clock().now() < _buildSuccessCachedUntil) {return _cachedTunnelBuildSuccess;}

        // Only show after 1 minute of uptime (since we're now showing 1m or 10m average)
        if (_context.router().getUptime() < 60*1000) {return cacheBuildSuccess(0);}

        // Fetch the 1-minute and 10-minute rates, one manager lookup per stat
        Rate[] rates = getTunnelBuildRates("tunnel.buildExploratorySuccess");
        Rate explSuccess1 = rates[0];
        Rate explSuccess10 = rates[1];
        rates = getTunnelBuildRates("tunnel.buildExploratoryReject");
        Rate explReject1 = rates[0];
        Rate explReject10 = rates[1];
        rates = getTunnelBuildRates("tunnel.buildExploratoryExpire");
        Rate explExpire1 = rates[0];
        Rate explExpire10 = rates[1];
        rates = getTunnelBuildRates("tunnel.buildClientSuccess");
        Rate clientSuccess1 = rates[0];
        Rate clientSuccess10 = rates[1];
        rates = getTunnelBuildRates("tunnel.buildClientReject");
        Rate clientReject1 = rates[0];
        Rate clientReject10 = rates[1];
        rates = getTunnelBuildRates("tunnel.buildClientExpire");
        Rate clientExpire1 = rates[0];
        Rate clientExpire10 = rates[1];

        // Return 0 if no stats available yet (check both 10m and 1m rates)
        if (explSuccess10 == null && explReject10 == null && explExpire10 == null &&
            clientSuccess10 == null && clientReject10 == null && clientExpire10 == null &&
            explSuccess1 == null && explReject1 == null && explExpire1 == null &&
            clientSuccess1 == null && clientReject1 == null && clientExpire1 == null) {return cacheBuildSuccess(0);}

        // Calculate 10-minute percentage
        int success10 = 0;
        int reject10 = 0;
        int expire10 = 0;
        if (explSuccess10 != null) success10 = (int)explSuccess10.getLastEventCount();
        if (clientSuccess10 != null) success10 += (int)clientSuccess10.getLastEventCount();
        if (explReject10 != null) reject10 = (int)explReject10.getLastEventCount();
        if (clientReject10 != null) reject10 += (int)clientReject10.getLastEventCount();
        if (explExpire10 != null) expire10 = (int)explExpire10.getLastEventCount();
        if (clientExpire10 != null) expire10 += (int)clientExpire10.getLastEventCount();
        int total10 = success10 + reject10 + expire10;
        int percentage10 = 0;
        if (total10 > 0) {
            percentage10 = (100 * success10) / total10;
        }

        // Calculate 1-minute percentage
        int success1 = 0;
        int reject1 = 0;
        int expire1 = 0;
        if (explSuccess1 != null) success1 = (int)explSuccess1.getLastEventCount();
        if (clientSuccess1 != null) success1 += (int)clientSuccess1.getLastEventCount();
        if (explReject1 != null) reject1 = (int)explReject1.getLastEventCount();
        if (clientReject1 != null) reject1 += (int)clientReject1.getLastEventCount();
        if (explExpire1 != null) expire1 = (int)explExpire1.getLastEventCount();
        if (clientExpire1 != null) expire1 += (int)clientExpire1.getLastEventCount();
        int total1 = success1 + reject1 + expire1;
        int percentage1 = 0;
        if (total1 > 0) {
            percentage1 = (100 * success1) / total1;
        }

        // Return the higher of the two
        return cacheBuildSuccess(Math.max(percentage10, percentage1));
    }

    /**
     * <p>Fetch the 1-minute and 10-minute rates for a named tunnel build stat.
     *
     * @param name the stat name
     * @return two-element array [ONE_MINUTE, TEN_MINUTES], entries null if the stat is missing
     */
    private Rate[] getTunnelBuildRates(String name) {
        RateStat stat = _context.statManager().getRate(name);
        if (stat == null) {return new Rate[]{null, null};}
        return new Rate[]{stat.getRate(RateConstants.ONE_MINUTE), stat.getRate(RateConstants.TEN_MINUTES)};
    }

    /**
     * <p>Cache the tunnel build success result for the current sidebar refresh cycle.
     *
     * @param value the computed percentage
     * @return value, as stored in the cache
     */
    private int cacheBuildSuccess(int value) {
        _buildSuccessCachedUntil = _context.clock().now() + statsCacheMs();
        _cachedTunnelBuildSuccess = value;
        return value;
    }

    /**
     * <p>How many peers we are talking to now.
     *
     * @return the active peers
     */
    public int getActivePeers() {
        if (_context == null) {return 0;}
        else {return _context.commSystem().countActivePeers();}
    }

    /**
     * <p>Should we warn about a possible firewall problem?
     *
     * @return true if the network database is ready, the router has been up over two
     *         minutes, and it knows enough routers but has no active peers, which is the
     *         signature of inbound traffic being blocked
     */
    public boolean showFirewallWarning() {
        if (_context == null) { return false; }
        boolean netDbReady = _context.netDb().isInitialized();
        long uptime = _context.router().getUptime();
        boolean hasPeers = _context.commSystem().countActivePeers() > 0;
        boolean isDummy = _context.commSystem().isDummy();
        boolean enoughRouters = _context.netDb().getKnownRouters() > 5;
        return netDbReady && uptime > 2*60*1000 && !isDummy && !hasPeers && enoughRouters;
    }

/**
 * <p>How many active identities have we spoken with recently.
 * <p>
 * Counted over a one-hour window, and the underlying scan walks every tracked
 * profile while holding the profile organizer's reorganize read lock - the lock
 * tunnel peer selection contends on. Cached for one refresh interval, like the
 * other sidebar peer stats.
 *
 * @return the active profiles
 */
    public int getActiveProfiles() {
        if (_context == null) {return 0;}
        if (_context.clock().now() < _activeProfilesCachedUntil) {return _cachedActiveProfiles;}
        int count = _context.profileOrganizer().countActivePeersInLastHour();
        _activeProfilesCachedUntil = _context.clock().now() + statsCacheMs();
        _cachedActiveProfiles = count;
        return count;
    }
    /**
     * <p>How many active peers the router ranks as fast.
     *
     * @return fast peer count
     */
    public int getFastPeers() {
        if (_context == null) {return 0;}
        else {return _context.profileOrganizer().countFastPeers();}
    }
    /**
     * <p>How many active peers the router ranks as having a high capacity.
     *
     * @return high capacity peer count
     */
    public int getHighCapacityPeers() {
        if (_context == null) {return 0;}
        else {return _context.profileOrganizer().countHighCapacityPeers();}
    }
    /**
     * <p>How many active peers the router ranks as well integrated (floodfill).
     *
     * @return floodfill peer count
     */
    public int getWellIntegratedPeers() {
        if (_context == null) {return 0;}
        return _context.peerManager().getPeersByCapability(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL).size();
    }

    /**
     * <p>How many peers are banned.
     *
     * @return banned peer count
     * @since 0.9.32
     */
    public int getBanlistedPeers() {
        if (_context == null) {return 0;}
        else {return _context.banlist().getRouterCount();}
    }

    /**
     * <p>How many peers are unreachable.
     *
     * @return unreachable peer count
     */
    public int getUnreachablePeers() {
        if (_context == null) {return 0;}
        return _context.peerManager().getPeersByCapability(FloodfillNetworkDatabaseFacade.CAPABILITY_UNREACHABLE).size();
    }

    /**
     * <p>The bandwidth the limiter reports right now, inbound and outbound.
     * <p>
     * This is the limiter's own smoothed figure - an exponential average of the
     * bytes it allocated, updated once a second - so it leads the traffic it
     * describes on a ramp and trails it on a drop. The /bandwidth page reports
     * the same traffic as a window average of the message-byte counters, and the
     * two differ by more than the units: the limiter also charges framing,
     * fragment headers and retransmits.
     *
     * @return the two rates on one binary unit, e.g. "525 / 601KBps"
     */
    public String getSecondKBps() {
        if (_context == null) {return "0 / 0Bps";}
        return BandwidthFormatter.formatRatePair(_context.bandwidthLimiter().getReceiveBps(),
                                                 _context.bandwidthLimiter().getSendBps());
    }

    /**
     * <p>The five-minute average of the limiter's reported rates, inbound and
     * outbound.
     * <p>
     * The window holds one sample per coalesce, each sample the smoothed figure
     * {@link #getSecondKBps()} reports, so this is an average of five samples
     * rather than a count of bytes over 300 seconds.
     *
     * @return the two rates on one binary unit, e.g. "550 / 453KBps"
     */
    public String getFiveMinuteKBps() {
        if (_context == null) {return "0 / 0Bps";}
        return BandwidthFormatter.formatRatePair(rateAverage("bw.recvRate", RateConstants.FIVE_MINUTES),
                                                 rateAverage("bw.sendRate", RateConstants.FIVE_MINUTES));
    }

    /**
     * <p>The lifetime average of the limiter's reported rates, inbound and
     * outbound, over every coalesce since the router started.
     *
     * @return the two rates on one binary unit, e.g. "530 / 385KBps"
     */
    public String getLifetimeKBps() {
        if (_context == null) {return "0 / 0Bps";}
        RateStat receiveRate = _context.statManager().getRate("bw.recvRate");
        RateStat sendRate = _context.statManager().getRate("bw.sendRate");
        double in = receiveRate == null ? 0 : receiveRate.getLifetimeAverageValue();
        double out = sendRate == null ? 0 : sendRate.getLifetimeAverageValue();
        return BandwidthFormatter.formatRatePair(in, out);
    }

    /**
     * <p>The average value one rate stat carried over one of its windows.
     *
     * @param name the stat's name
     * @param period the window in ms
     * @return the average, 0 when the stat or that window has no data
     */
    private double rateAverage(String name, long period) {
        RateStat stat = _context.statManager().getRate(name);
        if (stat == null) {return 0;}
        Rate rate = stat.getRate(period);
        return rate != null ? rate.getAverageValue() : 0;
    }

    /**
     * <p>How much data each direction has moved since the router started, as the
     * limiter counted it, on the unit the larger of the two needs and with that
     * unit written once.
     *
     * @return the two totals, e.g. "1.3 / 1.4 G"
     */
    public String getTransferredPair() {
        if (_context == null) {return "0 / 0B";}
        net.i2p.router.transport.FIFOBandwidthLimiter lim = _context.bandwidthLimiter();
        return BandwidthFormatter.formatBytesPair(lim.getTotalAllocatedInboundBytes(),
                                                  lim.getTotalAllocatedOutboundBytes());
    }

    /**
     * <p>How much data we have received since the router started, as the limiter
     * counted it, in the console's short binary form.
     *
     * @return the inbound total, e.g. "5.1G"
     */
    public String getInboundTransferred() {
        if (_context == null) {return "0";}
        return BandwidthFormatter.formatBytes(_context.bandwidthLimiter().getTotalAllocatedInboundBytes());
    }

    /**
     * <p>How much data we have sent since the router started, as the limiter
     * counted it, in the console's short binary form.
     *
     * @return the outbound total, e.g. "3.6G"
     */
    public String getOutboundTransferred() {
        if (_context == null) {return "0";}
        return BandwidthFormatter.formatBytes(_context.bandwidthLimiter().getTotalAllocatedOutboundBytes());
    }

    /**
     * <p>Are both the webapp and TCG running?
     *
     * @return whether i2 p tunnel running
     * @since 0.9.58
     */
    public boolean isI2PTunnelRunning() {
        if (!_context.portMapper().isRegistered(PortMapper.SVC_I2PTUNNEL)) {return false;}
        ClientAppManager cmgr = _context.clientAppManager();
        return cmgr != null && cmgr.getRegisteredApp("i2ptunnel") != null;
    }

    /**
     * <p>Client destinations connected locally.
     *
     * @return html section summary
     */
    public String getDestinations() {
        // convert the set to a list so we can sort by name and not lose duplicates
        List<Destination> clients = new ArrayList<>(_context.clientManager().listClients());

        StringBuilder buf = new StringBuilder(512);
        boolean link = isI2PTunnelRunning();
        long now = _context.clock().now();
        int clientCount = 0;
        if (!clients.isEmpty()) {
            DataHelper.sort(clients, new AlphaComparator());
            clientCount = clients.size();
            buf.append("<h3 id=sb_localTunnelsHeading");
            if (!link) {buf.append(" class=unregistered");}
            buf.append("><a href=\"/tunnelmanager\" target=_top title=\"")
               .append(_t("Add/remove/edit &amp; control your client and server tunnels"))
               .append("\">").append(_t("Service Tunnels"))
               .append(" <span id=tunnelCount class=\"badge volatile\" title=\"").append(_t("How many local service tunnels we're running"))
               .append("\">").append(clientCount).append("</span>").append("</a>")
               .append("<input type=checkbox id=toggle_sb_localtunnels class=\"toggleSection script\" checked hidden></h3>\n<hr class=\"b\">\n")
               .append("<table id=sb_localtunnels class=volatile>");

            for (Destination client : clients) {
                String name = getTunnelName(client);
                Hash h = client.calculateHash();
                boolean server = _context.clientManager().shouldPublishLeaseSet(h);
                boolean isPing = name.startsWith("Ping [") || name.equals("I2Ping") || name.equals("HostChecker");
                boolean isSnark = name.equals(_t("I2PSnark")) || name.startsWith("I2PSnark -");
                boolean isI2PChat = name.equals(_t("Messenger")) || _t("i2pchat").equalsIgnoreCase(name);

                buf.append("<tr><td ");
                if (isSnark) {buf.append("class=tunnelI2PSnark ");}
                else if (isI2PChat) {buf.append("class=tunnelI2PChat ");}
                else if (isPing) {buf.append("class=ping ");}
                else if (server) {buf.append("class=tunnelServer ");}
                else {buf.append("class=tunnelClient ");}
                buf.append("><img src=/themes/console/images/");
                if (isSnark) {buf.append("snark.svg alt=I2PSnark title=\"").append(_t("Torrents"));}
                else if (isI2PChat) {buf.append("i2pchat.svg alt=I2PChat title=\"").append(_t("I2PChat"));}
                else if (server) {
                    buf.append("server.svg alt=Server title=\"").append(_t("Server"));
                    if (!isAdvanced()) {buf.append(" (").append(_t("service may be available to peers")).append(")");}
                } else {
                    if (isPing) {buf.append("ping.svg alt=Client title=\"").append(_t("Client"));}
                    else {buf.append("client.svg alt=Client title=\"").append(_t("Client"));}
                    if (!isAdvanced()) {buf.append(" (").append(_t("service is only available locally")).append(")");}
                }
                buf.append("\" width=16 height=16>");
                buf.append("</td><td><b><a href=\"/tunnels#").append(h.toBase64().substring(0,4));
                buf.append("\" target=_top title=\"").append(_t("Show tunnels"));
                if (isAdvanced()) {
                    buf.append(" [").append(h.toShortBase32()).append("&hellip;b32.i2p]");
                }
                buf.append("\">");
                // Increase permitted max length of tunnel name & handle overflow with css
                if (name.length() <= 32) {buf.append(DataHelper.escapeHTML(name));}
                else {buf.append(DataHelper.escapeHTML(ServletUtil.truncate(name, 29))).append("&hellip;");}
                buf.append("</a></b></td>\n");
                LeaseSet ls = _context.clientNetDb(h).lookupLeaseSetLocally(h);
                int outboundCount = _context.tunnelManager().getOutboundClientTunnelCount(h);
                int inboundCount = _context.tunnelManager().getInboundClientTunnelCount(h);
                boolean hasTunnels = outboundCount > 0 && inboundCount > 0;
                if (ls != null && hasTunnels) {
                    long timeToExpire = ls.getEarliestLeaseDate() - now;
                    if ((timeToExpire < 0) || !ls.isCurrent(0)) {
                        // red light
                        buf.append("<td class=tunnelRebuilding><img src=/themes/console/images/local_down.svg alt=\"")
                           .append(_t("Rebuilding")).append("&hellip;\" title=\"").append(_t("Leases expired")).append(" ")
                           .append(DataHelper.formatDuration2(0 - timeToExpire))
                           .append(" ").append(_t("ago")).append(". ").append(_t("Rebuilding"))
                           .append("&hellip;\" width=16 height=16></td></tr>\n");
                    } else {
                        // green light
                        buf.append("<td class=tunnelReady><img src=/themes/console/images/local_up.svg alt=\"")
                           .append(_t("Ready")).append("\" title=\"").append(_t("Ready"))
                           .append("\" width=16 height=16></td></tr>\n");
                    }
                } else {
                    // yellow light
                    buf.append("<td class=tunnelBuilding><img src=/themes/console/images/local_inprogress.svg alt=\"")
                       .append(_t("Building")).append("&hellip;\" title=\"").append(_t("Building tunnels"))
                       .append("&hellip;\" width=16 height=16></td></tr>\n");
                }
            }
            buf.append("</table>");
        } else {
            buf.append("<h3 id=sb_localTunnelsHeading");
            if (!link) {buf.append(" class=unregistered");}
            buf.append("><a href=\"/tunnelmanager\" target=_top title=\"")
               .append(_t("Add/remove/edit &amp; control your client and server tunnels"))
               .append("\">").append(_t("Service Tunnels"))
               .append(" <span id=tunnelCount class=\"badge volatile\" title=\"").append(_t("How many local service tunnels we're running"))
               .append("\">").append(clientCount).append("</span>").append("</a>")
               .append("<input type=checkbox id=toggle_sb_localtunnels class=\"toggleSection script\" checked hidden></h3>\n<hr class=\"b\">\n")
               .append("<table id=sb_localtunnels class=\"volatile notunnels\">\n<tr><td colspan=3 class=center><i>")
               .append(_t("none")).append("</i></td></tr>\n</table>\n");
        }
        buf.append("<table id=localtunnelSummary hidden>\n<tr id=localtunnelsActive><td>")
           .append("<span id=snarkCount class=count_0>0 x <img src=/themes/console/images/snark.svg alt=\"\"></span>")
           .append("<span id=serverCount class=count_0>0 x <img src=/themes/console/images/server.svg alt=\"\"></span>")
           .append("<span id=clientCount class=count_0>0 x <img src=/themes/console/images/client.svg alt=\"\"></span>")
           .append("<span id=pingCount class=count_0>0 x <img src=/themes/console/images/ping.svg alt=\"\"></span>")
           .append("</td></tr>\n</table>\n");
        return buf.toString();
    }

    /**
     * <p>Compare translated nicknames - put "shared clients" first in the sort
     * Inner class, can't be Serializable.
     */
    private class AlphaComparator implements Comparator<Destination> {
        /** <p>Orders the sidebar's destinations by name. */
        private AlphaComparator() {}
        /** <p>Translated name of the torrent app. */
        private final String snark = _t("I2PSnark");

        /**
         * <p>Orders two clients by type (HostChecker, chat, snark, server, client, ping),
         * falling back to a locale-aware name collation.
         */
        @Override
        public int compare(Destination lhs, Destination rhs) {
            String lname = getTunnelName(lhs);
            String rname = getTunnelName(rhs);

            boolean lSnark = lname.startsWith("I2PSnark") || lname.equalsIgnoreCase(snark);
            boolean rSnark = rname.startsWith("I2PSnark") || rname.equalsIgnoreCase(snark);
            boolean lServer = _context.clientManager().shouldPublishLeaseSet(lhs.calculateHash()) && !lSnark;
            boolean rServer = _context.clientManager().shouldPublishLeaseSet(rhs.calculateHash()) && !rSnark;
            boolean lClient = !lServer && !lSnark;
            boolean rClient = !rServer && !rSnark;
            boolean lI2PChat = lname.equalsIgnoreCase("Messenger") || lname.equalsIgnoreCase(_t("Messenger")) ||
                               lname.equalsIgnoreCase("I2PChat") || lname.equalsIgnoreCase(_t("I2PChat"));
            boolean rI2PChat = rname.equalsIgnoreCase("Messenger") || rname.equalsIgnoreCase(_t("Messenger")) ||
                               rname.equalsIgnoreCase("I2PChat") || rname.equalsIgnoreCase(_t("I2PChat"));
            boolean lHostCheck = lname.equals("HostChecker");
            boolean rHostCheck = rname.equals("HostChecker");
            boolean lPing = lname.startsWith("Ping") || lname.startsWith(_t("Ping")) ||
                            lname.equalsIgnoreCase("I2Ping") || lname.equalsIgnoreCase(_t("I2Ping"));
            boolean rPing = rname.startsWith("Ping") || rname.startsWith(_t("Ping")) ||
                            rname.equalsIgnoreCase("I2Ping") || rname.equalsIgnoreCase(_t("I2Ping"));

            if (lHostCheck && !rHostCheck) return -1;
            if (!lHostCheck && rHostCheck) return 1;
            if (lI2PChat && !rI2PChat) return -1;
            if (!lI2PChat && rI2PChat) return 1;
            if (lSnark && !rSnark) return -1;
            if (!lSnark && rSnark) return 1;
            if (lServer && !rServer) return -1;
            if (!lServer && rServer) return 1;
            if (lClient && !rClient) return -1;
            if (!lClient && rClient) return 1;
            if (lPing && !rPing) return 1;
            if (!lPing && rPing) return -1;

            return Collator.getInstance().compare(lname.toLowerCase(), rname.toLowerCase());
        }
    }

    /**
     * <p>Look up the translated display name for a client destination,
     * checking SessionConfig first then TunnelPoolSettings.
     *
     * @param d the destination whose name is wanted, looked up by its
     * {@link Destination#calculateHash} hash
     * @return translated tunnel name or base32 fallback
     */
    private String getTunnelName(Destination d) {
        // First try to get nickname from SessionConfig (for socket manager clients like HostChecker)
        try {
            SessionConfig config = _context.clientManager().getClientSessionConfig(d);
            if (config != null) {
                Properties options = config.getOptions();
                if (options != null) {
                    String nickname = options.getProperty("inbound.nickname");
                    if (nickname != null) {
                        return _t(nickname);
                    }
                }
            }
        } catch (Exception e) {
            // Ignore errors and fall back to tunnel manager
        }

        // Fall back to TunnelPoolSettings (for managed tunnels)
        TunnelPoolSettings in = _context.tunnelManager().getInboundSettings(d.calculateHash());
        String name = (in != null ? in.getDestinationNickname() : null);
        if (name == null) {
            TunnelPoolSettings out = _context.tunnelManager().getOutboundSettings(d.calculateHash());
            name = (out != null ? out.getDestinationNickname() : null);
            if (name == null) {name = d.toBase32();}
            else {name = _t(name);}
        } else {name = _t(name);}
        return name;
    }

    /**
     * <p>How many free inbound tunnels we have.
     *
     * @return the inbound tunnels
     */
    public int getInboundTunnels() {
        if (_context == null) {return 0;}
        else {return _context.tunnelManager().getFreeTunnelCount();}
    }

    /**
     * <p>How many active outbound tunnels we have.
     *
     * @return the outbound tunnels
     */
    public int getOutboundTunnels() {
        if (_context == null) {return 0;}
        else {return _context.tunnelManager().getOutboundTunnelCount();}
    }

    /**
     * <p>How many inbound client tunnels we have.
     *
     * @return the inbound client tunnels
     */
    public int getInboundClientTunnels() {
        if (_context == null) {return 0;}
        else {return _context.tunnelManager().getInboundClientTunnelCount();}
    }

    /**
     * <p>How many active outbound client tunnels we have.
     *
     * @return the outbound client tunnels
     */
    public int getOutboundClientTunnels() {
        if (_context == null) {return 0;}
        else {return _context.tunnelManager().getOutboundClientTunnelCount();}
    }

    /**
     * <p>How many tunnels we are participating in.
     *
     * @return the participating tunnels
     */
    public int getParticipatingTunnels() {
        if (_context == null) {return 0;}
        else {return _context.tunnelManager().getParticipatingCount();}
    }

    /**
     * <p>Maximum number of tunnels we are willing to participate in,
     * either from config or a reasonable default based on system resources.
     *
     * @return max participating tunnel count as string
     */
    public String getMaxParticipatingTunnels() {
        int defaultMax = SystemVersion.isSlow() ? 2*1000 :
                         SystemVersion.getMaxMemory() < 512*1024*1024 ? 5*1000 :
                         SystemVersion.getCores() >= 8 ? 12*1000 : 8*1000;
        if (_context.getProperty("router.maxParticipatingTunnels") != null) {
            return _context.getProperty("router.maxParticipatingTunnels");
        } else {
            return Integer.toString(defaultMax);
        }
    }

    /**
     * <p>Participant-to-client tunnel share ratio.
     *
     * @return ratio string formatted to appropriate precision
     * @since 0.7.10
     */
    public String getShareRatio() {
        if (_context == null) {return "0";}
        if (_context.clock().now() < _shareRatioCachedUntil) {return _cachedShareRatio;}
        double sr = _context.tunnelManager().getShareRatio();
        DecimalFormat fmt = ZERO_DECIMAL;
        if (sr < 1) {fmt = ZERO_TWO_DECIMALS;}
        else if (sr < 10) {fmt = ZERO_ONE_DECIMAL;}
        String result = fmt.format(sr).replace("0.00", "0");
        _shareRatioCachedUntil = _context.clock().now() + statsCacheMs();
        _cachedShareRatio = result;
        return result;
    }

    /**
     * <p>How lagged our job queue is over the last minute (pretty printed with
     * the units attached).
     *
     * @return the job lag
     */
    public String getJobLag() {
        if (_context == null) {return "0";}
        RateStat rs = _context.statManager().getRate("jobQueue.jobLag");
        if (rs == null) {return "0";}
        Rate lagRate = rs.getRate(RateConstants.ONE_MINUTE);
        if (lagRate == null) {return "0";}
        long maxLag = _context.jobQueue().getMaxLag();
        if (!isAdvanced() || maxLag < (double)30) {
            if (lagRate.getAverageValue() < 1) {
                return DataHelper.formatDuration2(lagRate.getAverageValue());
            } else {
                return DataHelper.formatDuration2((long)lagRate.getAverageValue());
            }
        } else {
            if (lagRate.getAverageValue() < 1 && (double)maxLag < 1) {
                return DataHelper.formatDuration2(lagRate.getAverageValue()) + THINSP + (double)maxLag + "&nbsp;µs";
            } else if (lagRate.getAverageValue() < 1) {
                return DataHelper.formatDuration2(lagRate.getAverageValue()) + THINSP + maxLag + "&nbsp;ms";
            } else {
                return (long)lagRate.getAverageValue() + THINSP + maxLag + "&nbsp;ms";
            }
        }
    }

    /**
     * <p>How long it takes us to pump out a message, averaged over the last minute
     * (pretty printed with the units attached).
     *
     * @return the message delay
     */
    public String getMessageDelay() {
        if (_context == null) {return "0";}
        RateStat rs = _context.statManager().getRate("transport.sendProcessingTime");
        if (rs == null) {return "0";}
        Rate rate = rs.getRate(RateConstants.ONE_MINUTE);
        if (rate == null) {return "0";}
        double avg = rate.getAverageValue();
        if (avg < 1) {
            return DataHelper.formatDuration2(avg);
        } else {
            return DataHelper.formatDuration2((long) avg);
        }
    }

    /**
     * <p>How long it takes us to test our tunnels, averaged over the last 10 minutes
     * (pretty printed with the units attached).
     *
     * @return the tunnel lag
     */
    public String getTunnelLag() {
        if (_context == null) {return "0";}
        return DataHelper.formatDuration2(_context.throttle().getTunnelLag());
    }

    /**
     * <p>Localized tunnel status string (e.g. overload/congested/normal).
     *
     * @return tunnel status or empty string if no context
     */
    public String getTunnelStatus() {
        if (_context == null) {return "";}
        return _context.throttle().getLocalizedTunnelStatus();
    }

    /**
     * <p>Concurrent build count and average build request time.
     *
     * @return formatted string "concurrent / requestTime"
     */
    public String getConcurrency() {
        if (_context == null) {return "0 / 0";}
        if (_context.clock().now() < _concurrencyCachedUntil) {return _cachedConcurrency;}
        RateStat cb = _context.statManager().getRate("tunnel.concurrentBuilds");
        RateStat brt = _context.statManager().getRate("tunnel.buildRequestTime");
        String result;
        if (cb == null || brt == null) {
            result = "0 / 0";
        } else {
            Rate concurrentBuilds = cb.getRate(RateConstants.ONE_MINUTE);
            Rate buildRequestTime = brt.getRate(RateConstants.ONE_MINUTE);
            double cbavg = concurrentBuilds.getAvgOrLifetimeAvg();
            String brtavg = DataHelper.formatDuration2((long)buildRequestTime.getAvgOrLifetimeAvg());
            Router router = _context.router();
            if (router.getUptime() < 15 * 1000) {result = "0 / 0";}
            else {result = concurrencyCount(cbavg) + " / " + brtavg;}
        }
        _concurrencyCachedUntil = _context.clock().now() + statsCacheMs();
        _cachedConcurrency = result;
        return result;
    }

    /**
     * <p>How many tunnels are being built right now, as a whole number of tunnels.
     * <p>The stat is a 1-minute average of a count, and the old readout printed it with
     * a decimal place - "7.4" beside a label that means tunnels. No router has 0.4 of a
     * tunnel in flight, and the fraction asked the reader to divide a count of whole
     * things by the window. Rounding to the nearest tunnel is the honest reading of the
     * same average: a router with one build in flight every few seconds reads 0, which
     * is what "nothing is being built right now" means.
     * <p>Rounded and printed apart from the stat so the reading can be pinned without a
     * running router.
     *
     * @param averageBuilds the 1-minute average of {@code tunnel.concurrentBuilds}, in
     *                      tunnels; NaN, infinite and negative all read as nothing
     *                      building
     * @return the count of tunnels to show, as digits, never negative
     * @since 0.9.72+
     */
    static String concurrencyCount(double averageBuilds) {
        // Not Math.round on its own: NaN rounds to 0 but -Infinity rounds to
        // Long.MIN_VALUE, and a negative count would print as a minus sign.
        long tunnels = averageBuilds > 0 && !Double.isInfinite(averageBuilds) ?
                       Math.round(averageBuilds) : 0;
        return String.valueOf(tunnels);
    }

    /**
     * <p>Inbound tunnel build queue size.
     *
     * @return backlog count as string
     */
    public String getInboundBacklog() {
        if (_context == null) {return "0";}
        return String.valueOf(_context.tunnelManager().getInboundBuildQueueSize());
    }

    /**
     * <p>Average peer test round-trip time (good + too-slow combined).
     *
     * @return average test time in milliseconds
     * @since 0.9.49
     */
    public int getAvgPeerTestTime() {
        if (_context == null) {return 0;}
        RateStat ok = _context.statManager().getRate("peer.testOK");
        RateStat tooslow = _context.statManager().getRate("peer.testTooSlow");
        if (ok == null || tooslow == null) {return 0;}
        Rate rok = ok.getRate(RateConstants.ONE_HOUR);
        Rate rtooslow = tooslow.getRate(RateConstants.ONE_HOUR);
        if (rok == null || rtooslow == null) {return 0;}
        int avgTestTime = (int) rok.getLifetimeAverageValue() + (int) rtooslow.getLifetimeAverageValue();
        return avgTestTime;
    }

    /**
     * <p>Average successful peer test round-trip time.
     *
     * @return average good-test time in milliseconds
     * @since 0.9.50
     */
    public int getAvgPeerTestTimeGood() {
        if (_context == null) {return 0;}
        RateStat ok = _context.statManager().getRate("peer.testOK");
        if (ok == null) {return 0;}
        Rate rok = ok.getRate(RateConstants.ONE_HOUR);
        if (rok == null) {return 0;}
        int avgTestTimeGood = (int) rok.getLifetimeAverageValue();
        return avgTestTimeGood;
    }

    /**
     * <p>Number of router infos stored in the Kademlia netDb.
     *
     * @return stored router info count
     */
    public int getStoredRouterInfos() {
       if (_context == null) return 0;
       NetworkDatabaseFacade netDb = _context.netDb();
        if (netDb instanceof KademliaNetworkDatabaseFacade) {
            return ((KademliaNetworkDatabaseFacade) netDb).getStoredRouterInfoCount();
        }
        return 0;
    }

    /**
     * <p>Whether the sidebar should offer a signed release update.
     * @return true if one is available and has not been downloaded
     */
    private static boolean updateAvailable() {
        return NewsHelper.isUpdateAvailable();
    }

    /**
     * <p>Whether an unsigned router update is on offer.
     * @return true if one is available and router.updateUnsigned is set
     */
    private boolean unsignedUpdateAvailable() {
        return NewsHelper.isUnsignedUpdateAvailable(_context);
    }

    /**
     * <p>Whether a signed development SU3 update is on offer.
     * @return true if one is available and router.updateDevSU3 is set
     * @since 0.9.20
     */
    private boolean devSU3UpdateAvailable() {
        return NewsHelper.isDevSU3UpdateAvailable(_context);
    }

    /**
     * <p>Gets the version of the unsigned update on offer.
     * @return the date and time in the local zone, null if none
     */
    private static String getUnsignedUpdateVersion() {
        // value is a formatted date, does not need escaping
        return NewsHelper.unsignedUpdateVersion();
    }

    /**
     * <p>Gets the version of the development SU3 update on offer.
     * @return the HTML-escaped version, null if none
     * @since 0.9.20
     */
    private static String getDevSU3UpdateVersion() {
        return DataHelper.escapeHTML(NewsHelper.devSU3UpdateVersion());
    }

    /**
     * <p>How long a finished update message that is not describing a downloaded
     * router update stays in the sidebar, in ms. Long enough to read what the
     * update did and act on it, short enough that it is gone before it starts
     * describing a restart the user has already done.
     */
    static final long STATUS_NOTICE_TTL_MS = 5 * 60 * 1000L;

    /**
     * <p>Whether the update manager's status line belongs in the sidebar right now.
     *
     * <p>An update in progress is always shown, since the line is the progress.
     * So is a finished one while a router update sits downloaded and waits for
     * a restart: that message is the reason the nav is asking for the restart,
     * and the marker it hangs on outlives any window we could pick. Everything
     * else - the plugin-updated line and a download failure - is shown for
     * {@link #STATUS_NOTICE_TTL_MS} from when the manager set it, then dropped:
     * the sidebar re-renders every few seconds, so a finished message would
     * otherwise sit in the nav indefinitely.
     *
     * @param status the manager's status line, empty for none
     * @param inProgress true while an update is running
     * @param awaitingRestart true while a router update is downloaded and
     *                        waiting to be installed
     * @param statusTime when the manager set the line, in ms, 0 when unknown
     * @param now the current time in ms, passed in so the policy is testable
     *            without sleeping
     * @return true to show the line
     * @since 0.9.72+
     */
    static boolean showUpdateStatus(String status, boolean inProgress, boolean awaitingRestart,
                                    long statusTime, long now) {
        if (status == null || status.isEmpty()) {return false;}
        if (inProgress || awaitingRestart) {return true;}
        // No stamp at all (a manager from before this build): show it, as we did.
        if (statusTime <= 0) {return true;}
        return now - statusTime < STATUS_NOTICE_TTL_MS;
    }

    /**
     * <p>The update status and buttons.
     * @return the update status
     * @since 0.8.13 moved from {@link SidebarRenderer}
     */
    public String getUpdateStatus() {
        StringBuilder buf = new StringBuilder(512);
        // The manager's own line, including the final failure message and the
        // plugin update messages. A downloaded router update keeps it while it
        // waits to be installed; anything else is shown for
        // STATUS_NOTICE_TTL_MS after it finished - a plugin update has said its
        // piece once, and a heading that outlives the restart it describes is
        // just noise in the nav.
        String dver = NewsHelper.updateVersionDownloaded();
        if (dver == null) {
            dver = NewsHelper.devSU3VersionDownloaded();
            if (dver == null) {dver = NewsHelper.unsignedVersionDownloaded();}
        }
        boolean awaitingRestart = dver != null;
        String status = NewsHelper.getUpdateStatus();
        if (!showUpdateStatus(status, NewsHelper.isUpdateInProgress(), awaitingRestart,
                              NewsHelper.updateStatusTime(), System.currentTimeMillis())) {
            status = "";
        }
        String source = _context.getProperty(ConfigUpdateHandler.PROP_ZIP_URL);
        boolean needSpace = false;
        if (!status.isEmpty()) {
            buf.append("<h4 class=\"sb_info sb_update volatile");
            if (NewsHelper.isUpdateInProgress()) {buf.append(" inProgress");}
            buf.append("\">").append(status).append("</h4>\n");
            needSpace = true;
        }
        if (dver != null && !NewsHelper.isUpdateInProgress() && !_context.router().gracefulShutdownInProgress()) {
            if (needSpace) {buf.append("<hr>");}
            else {needSpace = true;}
            if (!_context.router().gracefulShutdownInProgress() && !NewsHelper.isUpdateInProgress()) {
                buf.append("<h4 id=restartRequired class=\"sb_info sb_update volatile\" title=\"");
                if (_context.hasWrapper() || NewsHelper.isExternalRestartPending()) {
                    buf.append(_t("Click Restart to install").replace("Click ", ""));
                } else {
                    buf.append(_t("Click Shutdown and restart to install").replace("Click ", ""));
                }
                buf.append("\"><b");
                if (status.contains(_t("Unable"))) {buf.append(" class=fail");}
                buf.append(">");
                if (source != null && source.contains("skank")) {buf.append("I2P+ ");}
                buf.append(_t("Update downloaded")).append("<br>")
                   .append("[").append(_t("{0}", DataHelper.escapeHTML(dver))).append("]")
                   .append("</b></h4>");
            } else {buf.append("<h4 id=restartRequired class=\"sb_info sb_update volatile inactive\" hidden></h4>");}
        } else if (dver != null && _context.router().gracefulShutdownInProgress() &&
                   !NewsHelper.isUpdateInProgress() &&
                   (_context.getProperty("router.updatePolicy") != null &&
                   !_context.getProperty("router.updatePolicy").equals("install"))) {
            buf.append("<h4 id=shutdownInProgress class=\"sb_info sb_update volatile\"><b>")
               .append(_t("Updating after restart")).append("&hellip;</b></h4>");
        }
        boolean avail = updateAvailable();
        boolean unsignedAvail = unsignedUpdateAvailable();
        boolean devSU3Avail = devSU3UpdateAvailable();
        String unsignedConstraint = unsignedAvail ? NewsHelper.unsignedUpdateConstraint() : null;
        String devSU3Constraint = devSU3Avail ? NewsHelper.devSU3UpdateConstraint() : null;
        if (unsignedAvail && unsignedConstraint != null &&
            !NewsHelper.isUpdateInProgress() &&
            !_context.router().gracefulShutdownInProgress()) {
            if (needSpace) {buf.append("<hr>");}
            else {needSpace = true;}
            buf.append("<h4 class=\"sb_info sb_update volatile\"><b>")
               .append(_t("Update available"))
               .append(":<br>")
               .append(_t("Version {0}", getUnsignedUpdateVersion()))
               .append("<br>")
               .append(unsignedConstraint)
               .append("</b></h4>");
            unsignedAvail = false;
        }
        if (devSU3Avail && devSU3Constraint != null && !NewsHelper.isUpdateInProgress() && !_context.router().gracefulShutdownInProgress()) {
            if (needSpace) {buf.append("<hr>");}
            else {needSpace = true;}
            buf.append("<h4 class=\"sb_info sb_update volatile\"><b>")
               .append(_t("Update available"))
               .append(":<br>")
               .append(_t("Version {0}", getDevSU3UpdateVersion()))
               .append("<br>")
               .append(devSU3Constraint)
               .append("</b></h4>");
            devSU3Avail = false;
        }
        if ((avail || unsignedAvail || devSU3Avail) && !NewsHelper.isUpdateInProgress() &&
            !_context.router().gracefulShutdownInProgress() && !_context.commSystem().isDummy() &&
            _context.portMapper().isRegistered(PortMapper.SVC_HTTP_PROXY) && // assume using proxy for now
            getAction() == null && getUpdateNonce() == null) {
                if (needSpace) {buf.append("<hr>");}
                // else {needSpace = true;} // needed ?
                String nonce;
                if (_session != null) {
                    nonce = CSSHelper.getNonce(_session);
                } else {
                    // Fallback: generate nonce and store in System properties for backward compatibility
                    nonce = Long.toString(_context.random().nextLong());
                    String prev = System.getProperty("net.i2p.router.web.UpdateHandler.nonce");
                    if (prev != null) {
                        System.setProperty("net.i2p.router.web.UpdateHandler.noncePrev", prev);
                    }
                    System.setProperty("net.i2p.router.web.UpdateHandler.nonce", nonce);
                }
                String uri = getRequestURI();
                buf.append("<form id=sb_updateform action=\"")
                   .append(uri)
                   .append("\" method=POST class=volatile>\n<input type=hidden name=updateNonce value=\"")
                   .append(nonce)
                   .append("\">\n");
/*
                if (avail) {
                    buf.append("<span id=updateAvailable class=volatile>").append(_t("Release update available")).append("<br><i>")
                       .append(_t("Version")).append(": ").append(getUpdateVersion())
                       .append("</i></span><br><button type=submit id=sb_downloadReleaseUpdate class=download name=updateAction value=signed>")
                       // Note to translators: parameter is a version, e.g. "0.8.4"
                       .append(_t("Download {0} Update", getUpdateVersion()))
                       .append(_t("Download I2P Update"))
                       .append("</button><br>\n");
                }
*/
                if (devSU3Avail) {
                    buf.append("<span id=updateAvailable class=volatile>")
                       .append(_t("Signed development update available"))
                       .append("<br><i>")
                       .append(_t("Version"))
                       .append(": ")
                       .append(getDevSU3UpdateVersion())
                       .append("</i></span><br><button type=submit id=sb_downloadSignedDevUpdate class=download name=updateAction value=DevSU3>")
                       .append(_t("Download I2P Update"))
                       .append("</button><br>\n");
                }

                if (unsignedAvail) {
                    buf.append("<span id=updateAvailable class=volatile>");
                    if (source.contains("skank")) {buf.append(_t("Unsigned update available").replace("update", "I2P+ update"));}
                    else {buf.append(_t("Unsigned update available").replace("update", "I2P update"));}
                    buf.append("<br><i>").append(getUnsignedUpdateVersion())
                       .append("</i></span><br><button type=submit id=sb_downloadUnsignedDevUpdate class=download name=updateAction value=Unsigned>");
                    if (source.contains("skank")) {buf.append(_t("Download I2P Update").replace("I2P", "I2P+"));}
                    else {buf.append(_t("Download I2P Update"));}
                    buf.append("</button><br>\n");
                }
                buf.append("</form>\n");
        }
        return buf.toString();
    }

    /**
     * <p>The restart status and buttons.
     * @return the restart status
     * @since 0.8.13 moved from SidebarRenderer
     */
    public String getRestartStatus() {
        // Issue a fresh nonce for this render. A nonce is consumed when it is
        // validated, so a nonce shared with the page's own action link — as the
        // log pages' Clear logs link and this form both used to be — leaves the
        // other control dead as soon as one of them is used, and a nonce handed
        // out on an earlier render stops validating once the session stops
        // remembering it.
        String nextNonce = _session != null ? CSSHelper.getNonce(_session) : CSSHelper.getNonce();
        return ConfigRestartBean.renderStatus(getRequestURI(), getAction(), _session, nextNonce, getConsoleNonce());
    }

    /**
     * <p>The firewall status and reseed status/buttons.
     * @return the firewall and reseed status
     */
    public String getFirewallAndReseedStatus() {
        StringBuilder buf = new StringBuilder(256);
        if (showFirewallWarning()) {
            buf.append("<h4 id=sb_warning class=volatile><span><a href=\"/help#configurationhelp\" target=_top title=\"")
               .append(_t("Help with firewall configuration")).append("\">").append(_t("Check network connection and NAT/firewall!"))
               .append("</a></span></h4>");
        } else {buf.append("<h4 id=sb_warning class=\"volatile hide\" hidden></h4>");} // Hide warn but retain h4 so ajax refresh picks it up

        if (DeadlockDetector.isDeadlocked()) {
            buf.append("<div class=sb_notice><b>")
               .append(_t("Deadlock detected"))
               .append(" - <a href=\"/logs\">")
               .append(_t("Please report"))
               .append("</a> - ").append(_t("After reporting, please restart your router"))
               .append("</b></div>");
        }

        // checker will be null for DummyNetworkDatabaseFacade
        ReseedChecker checker = _context.netDb().reseedChecker();
        String status = checker != null ? checker.getStatus() : "";
        if (!status.isEmpty()) {
            // Show status message even if not running, timer in ReseedChecker should remove after 20 minutes
            buf.append("<div class=\"sb_notice volatile\" id=sb_notice><i>").append(status).append("</i></div>");
        } else {
            // Hide status message but retain div so ajax refresh picks it up
            buf.append("<div class=\"sb_notice volatile hide\" id=sb_notice hidden></div>");
        }
        if (checker != null && !checker.inProgress()) {
            // If a new reseed isn't running, and the last reseed had errors, show error message
            String reseedErrorMessage = checker.getError();
            if (!reseedErrorMessage.isEmpty()) {
                buf.append("<div class=\"sb_notice volatile\" id=sb_notice><i>").append(reseedErrorMessage).append("</i></div>");
            }
            // If showing the reseed link is allowed
            if (allowReseed()) {
                // While no reseed occurring, show reseed link
                String nonce;
                if (_session != null) {
                    nonce = CSSHelper.getNonce(_session);
                } else {
                    // Fallback: generate nonce and store in System properties for backward compatibility
                    nonce = Long.toString(_context.random().nextLong());
                    String prev = System.getProperty("net.i2p.router.web.ReseedHandler.nonce");
                    if (prev != null) System.setProperty("net.i2p.router.web.ReseedHandler.noncePrev", prev);
                    System.setProperty("net.i2p.router.web.ReseedHandler.nonce", nonce);
                }
                String uri = getRequestURI();
                buf.append("<p class=volatile><form action=\"").append(uri).append("\" method=POST>\n");
                buf.append("<input type=hidden name=reseedNonce value=\"").append(nonce).append("\">\n");
                buf.append("<button type=submit title=\"").append(_t("Attempt to download router reference files (if automatic reseed has failed)"));
                buf.append("\" id=sb_manualReseed class=reload value=Reseed>").append(_t("Reseed")).append("</button></form></p>\n");
            }
        }
        if (buf.length() <= 0) {return "";}
        return buf.toString();
    }

    /** <p>Cached news helper instance. */
    private NewsHelper _newshelper;
    /**
     * <p>NewsHelper to store for sidebar rendering.
     * @param n NewsHelper to store for sidebar rendering
     */
    public void storeNewsHelper(NewsHelper n) {_newshelper = n;}
    /**
     * <p>Gets the news helper stored for this sidebar render.
     * @return the helper passed to storeNewsHelper(), null before that
     */
    public NewsHelper getNewsHelper() {return _newshelper;}

    /** <p>Separator string for summary bar config. */
    private static final String SS = Character.toString(S);

    /**
     * <p>Get the list of active summary bar sections for a given page.
     *
     * @param page the page name (e.g. "home" or "default")
     * @return list of section identifiers, or empty list if none configured
     */
    public List<String> getSummaryBarSections(String page) {
        String config;
        if ("home".equals(page) && !unifiedSidebar()) {
            config = _context.getProperty(PROP_SUMMARYBAR + page, isAdvanced() ? DEFAULT_MINIMAL_ADVANCED : DEFAULT_MINIMAL);
        } else {
            config = _context.getProperty(PROP_SUMMARYBAR + page);
            if (config == null) {
                if (version.equals(firstVersion)) {
                    config = _context.getProperty(PROP_SUMMARYBAR + "default", isAdvanced() ? DEFAULT_FULL_ADVANCED : DEFAULT_FULL_NEWUSER);
                } else {
                    config = _context.getProperty(PROP_SUMMARYBAR + "default", isAdvanced() ? DEFAULT_FULL_ADVANCED : DEFAULT_FULL);
                }
            }
        }
        if (config.length() <= 0) {return Collections.emptyList();}
        return Arrays.asList(DataHelper.split(config, SS));
    }

    /**
     * <p>Save the summary bar section order to router config.
     *
     * @param ctx      the context whose router config receives the setting
     * @param page     appended to {@code PROP_SUMMARYBAR} to form the config
     * key, so a wrong value silently stores a second setting
     * @param sections ordered map of section index to section id
     */
    static void saveSummaryBarSections(RouterContext ctx, String page, Map<Integer, String> sections) {
        StringBuilder buf = new StringBuilder(512);
        for(String section : sections.values()) {buf.append(section).append(S);}
        ctx.router().saveConfig(PROP_SUMMARYBAR + page, buf.toString());
    }

    /**
     * <p>Render the full summary bar HTML to the output writer.
     *
     * @throws IOException if the underlying writer fails partway through the markup
     */
    public void renderSummaryBar() throws IOException {
        SidebarRenderer renderer = new SidebarRenderer(_context, this);
        renderer.renderSummaryHTML(_out);
    }

    /* below here is stuff we need to get from sidebar_noframe.jsp to SidebarRenderer */

    /** <p>Action parameter from the sidebar form. */
    private String _action;
    /**
     * <p>Form action, HTML-stripped before storing.
     * @param s form action, HTML-stripped before storing
     */
    public void setAction(String s) {_action = s == null ? null : DataHelper.stripHTML(s);}
    /**
     * <p>Gets the action the sidebar form submitted.
     * @return the HTML-stripped action, null if setAction() was not called
     */
    public String getAction() {return _action;}

    /** <p>Console nonce for form validation. */
    private String _consoleNonce;
    /**
     * <p>Console nonce, HTML-stripped before storing.
     * @param s console nonce, HTML-stripped before storing
     */
    public void setConsoleNonce(String s) {_consoleNonce = s == null ? null : DataHelper.stripHTML(s);}
    /**
     * <p>Gets the console nonce submitted with the sidebar form.
     * @return the HTML-stripped nonce, null if not submitted
     */
    public String getConsoleNonce() {return _consoleNonce;}

    /** <p>Update nonce for form validation. */
    private String _updateNonce;
    /**
     * <p>Update nonce, HTML-stripped before storing.
     * @param s update nonce, HTML-stripped before storing
     */
    public void setUpdateNonce(String s) {_updateNonce = s == null ? null : DataHelper.stripHTML(s);}
    /**
     * <p>Gets the update nonce submitted with the sidebar form.
     * @return the HTML-stripped nonce, null if not submitted
     */
    public String getUpdateNonce() {return _updateNonce;}

    /** <p>Cached request URI. */
    private String _requestURI;
    /**
     * <p>Request URI, HTML-stripped before storing.
     * @param s the request URI, HTML-stripped before storing
     */
    public void setRequestURI(String s) {_requestURI = s == null ? null : DataHelper.stripHTML(s);}

    /**
     * <p>Return the request URI, or /home as default.
     *
     * @return non-null; "/home" if (strangely) not set by jsp
     */
    public String getRequestURI() {return _requestURI != null ? _requestURI : "/home";}

    /**
     * <p>Build the HTML table for configuring which sidebar sections are shown
     * and their display order.
     *
     * @return HTML table with move/delete/add controls
     */
    public String getConfigTable() {
        String[] allSections = SidebarRenderer.ALL_SECTIONS;
        Map<String, String> sectionNames = SidebarRenderer.SECTION_NAMES;
        List<String> sections = getSummaryBarSections("default");
        // translated section name to section id
        TreeMap<String, String> sortedSections = new TreeMap<>(Collator.getInstance());

        // Forward-convert old section names
        int pos = sections.indexOf("General");
        if (pos >= 0) {sections.set(pos, "RouterInfo");}
        pos = sections.indexOf("ShortGeneral");
        if (pos >= 0) {sections.set(pos, "ShortRouterInfo");}

        for (int i = 0; i < allSections.length; i++) {
            String section = allSections[i];
            if (!sections.contains(section)) {
                String name = sectionNames.get(section);
                if (name != null) {sortedSections.put(_t(name), section);}
            }
        }

        String imgPath = CSSHelper.BASE_THEME_PATH + "/images/";

        StringBuilder buf = new StringBuilder(2048);
        buf.append("<table id=sidebarconf><tr><th title=\"Mark section for removal from the sidebar\">")
           .append(_t("Remove"))
           .append("</th><th>")
           .append(_t("Name"))
           .append("</th><th colspan=2>")
           .append(_t("Order"))
           .append("</th></tr>\n");
        for (String section : sections) {
            int i = sections.indexOf(section);
            String name = sectionNames.get(section);
            if (name == null) {continue;}
            buf.append("<tr><td><input type=checkbox class=optbox id=\"")
               .append(name.replace(" ", "_").replace("\'", "").replace("(", "").replace(")", "").replace("&amp;", ""))
               .append("\" name=\"delete_")
               .append(i)
               .append("\"></td><td><label for=\"")
               .append(name.replace(" ", "_").replace("\'", "").replace("(", "").replace(")", "").replace("&amp;", ""))
               .append("\">")
               .append(_t(name))
               .append("</label></td><td><input type=hidden name=\"order_")
               .append(i).append('_').append(section)
               .append("\" value=\"")
               .append(i)
               .append("\">");
            if (i > 0) {
                buf.append("<button type=submit class=buttonTop name=action value=\"move_")
                   .append(i)
                   .append("_top\"><img alt=\"")
                   .append(_t("Top"))
                   .append("\" src=\"")
                   .append(imgPath)
                   .append("move_top.svg")
                   .append("\" title=\"")
                   .append(_t("Move to top"))
                   .append("\"/></button>")
                   .append("<button type=submit class=buttonUp name=action value=\"move_")
                   .append(i)
                   .append("_up\"><img alt=\"")
                   .append(_t("Up"))
                   .append("\" src=\"")
                   .append(imgPath)
                   .append("move_up.svg")
                   .append("\" title=\"")
                   .append(_t("Move up"))
                   .append("\"/></button>");
            }
            buf.append("</td><td>");
            if (i < sections.size() - 1) {
                buf.append("<button type=submit class=buttonDown name=action value=\"move_")
                   .append(i)
                   .append("_down\"><img alt=\"")
                   .append(_t("Down"))
                   .append("\" src=\"")
                   .append(imgPath)
                   .append("move_down.svg")
                   .append("\" title=\"")
                   .append(_t("Move down"))
                   .append("\"/></button>")
                   .append("<button type=submit class=buttonBottom name=action value=\"move_")
                   .append(i)
                   .append("_bottom\"><img alt=\"")
                   .append(_t("Bottom"))
                   .append("\" src=\"")
                   .append(imgPath)
                   .append("move_bottom.svg")
                   .append("\" title=\"")
                   .append(_t("Move to bottom"))
                   .append("\"/></button>");
            }
            buf.append("</td></tr>\n");
        }
        buf.append("<tr><td><button type=submit name=action class=delete value=deleteitems>")
           .append(_t("Delete selected")).append("</button></td><td>")
           .append("<select name=name>\n<option value=\"\" selected>")
           .append(_t("Select a section to add"))
           .append("</option>\n");

        for (Map.Entry<String, String> e : sortedSections.entrySet()) {
            String name = e.getKey();
            String s = e.getValue();
            buf.append("<option value=\"").append(s).append("\">").append(name).append("</option>\n");
        }

        buf.append("</select>\n<input type=hidden name=order value=\"")
           .append(sections.size()).append("\"></td><td colspan=2>")
           .append("<button type=submit name=action class=add value=additem>")
           .append(_t("Add item")).append("</button></td></tr>\n").append("</table>\n");
        return buf.toString();
    }
}

package net.i2p.router.transport;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.io.IOException;
import java.io.Writer;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.crypto.SigType;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.BanLogger;
import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.Tuner;
import net.i2p.router.TunnelManagerFacade;
import net.i2p.router.transport.crypto.X25519KeyFactory;
import net.i2p.router.transport.ntcp.NTCPTransport;
import net.i2p.router.transport.udp.UDPTransport;
import net.i2p.router.tunnel.pool.GhostPeerManager;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.util.Addresses;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;
import net.i2p.util.Translate;
import net.i2p.util.VersionComparator;
import static net.i2p.router.transport.Transport.AddressSource.*;

/**
 * <p>Central coordinator for all I2P transport protocols.
 * <p>
 * This class manages the lifecycle, configuration, and coordination
 * of all enabled transport protocols (NTCP, UDP, SSU, etc.).
 * It provides unified access to transport functionality and handles
 * transport-specific operations like address management, peer discovery,
 * and message routing.
 * <p>
 * <strong>Core Responsibilities:</strong>
 * <ul>
 *   <li>Transport lifecycle management (start/stop/restart)</li>
 * <li>Address discovery and configuration</li>
 * <li>Peer connection management and statistics</li>
 * <li>Message routing between transports</li>
 * <li>UPnP integration for NAT traversal</li>
 * <li>Bandwidth allocation and coordination</li>
 * <li>Transport event handling and notifications</li>
 * </ul>
 * <p>
 * <strong>Transport Support:</strong>
 * <ul>
 *   <li>Built-in transports: NTCP, UDP, SSU</li>
 * <li>Pluggable transport support (incomplete)</li>
 * <li>IPv4 and IPv6 addressing</li>
 * <li>Automatic transport selection and failover</li>
 * </ul>
 * <p>
 * <strong>UPnP Integration:</strong>
 * Automatically starts and manages UPnP service for
 * NAT traversal and port forwarding discovery.
 * <p>
 * <strong>API Access:</strong>
 * This class is primarily internal to the router. Only a few
 * methods are public for console and Android integration.
 * External components should use {@link CommSystemFacadeImpl} for
 * transport access rather than calling this class directly.
 * <p>
 * <strong>Note:</strong> This is not intended as a public API
 * for external use. Implementation details may change without notice.
 */
public class TransportManager implements TransportEventListener {
    /** <p>Logger for the transports. */
    private final Log _log;
    /** <p>Records why routers were banned. */
    private final BanLogger _banLogger;
    /**
     * <p>Converted from List to prevent concurrent modification exceptions.
     * If we want more than one transport with the same style we will have to change this.
     */
    private final Map<String, Transport> _transports;
            /** <p>Locking: this. */
    private final Map<String, Transport> _pluggableTransports;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>The UPnP port forwarding manager. */
    private final UPnPManager _upnpManager;
    /** <p>Timer refreshing the UPnP mappings. */
    private final SimpleTimer2.TimedEvent _upnpRefresher;
    /** <p>Factory for the NTCP2 and SSU2 key agreements. */
    private final X25519KeyFactory _xdhThread;
    /** <p>True if UDP transports are enabled. */
    private final boolean _enableUDP;
    /** <p>True while a UPnP update is queued. */
    private boolean _upnpUpdateQueued;
    /**
     * <p>Cached {@link #getEstablished()} result.  Held as a single immutable holder so
     * that publishing the list and its deadline is one volatile write — two
     * separate volatiles would let a reader pair a fresh deadline with the
     * previous list.
     *
     * @since 0.9.71+
     */
    private volatile EstablishedSnapshot _establishedCache;
            /** <p>How long a getEstablished() snapshot is reused, in ms. @since 0.9.71+. */
    private static final long ESTABLISHED_CACHE_TTL = 1000;

    /**
     * <p>Immutable getEstablished() snapshot plus its expiry, holding an
     * unmodifiable peer hash list and the wall-clock ms after which the
     * snapshot is stale.
     */
    private static final class EstablishedSnapshot {
        /** <p>Peers in the summary. */
        private final List<Hash> peers;
        /** <p>When the summary expires. */
        private final long expiresAt;

        /**
         * <p>Creates a snapshot of established peers valid until the given time.
         *
         * @param peers the unmodifiable peer hash list
         * @param expiresAt wall-clock ms after which this snapshot is stale
         */
        EstablishedSnapshot(List<Hash> peers, long expiresAt) {
            this.peers = peers;
            this.expiresAt = expiresAt;
        }
    }

            /** <p>Property enabling the UDP transport; defaults to true. */
    public static final String PROP_ENABLE_UDP = "i2np.udp.enable";
            /** <p>Property enabling the NTCP transport; defaults to true. */
    public static final String PROP_ENABLE_NTCP = "i2np.ntcp.enable";
            /** <p>Property enabling UPnP port forwarding; defaults to true. */
    public static final String PROP_ENABLE_UPNP = "i2np.upnp.enable";
            /** <p>Enable UPnP for IPv6. */
    public static final String PROP_ENABLE_UPNP_IPV6 = "i2np.upnp.ipv6.enable";
            /** <p>Default UPnP IPv6 enable. */
    public static final boolean DEFAULT_ENABLE_UPNP_IPV6 = true;
    /** <p>Java property naming a SOCKS proxy. */
    private static final String PROP_JAVA_PROXY1 = "socksProxyHost";
    /** <p>Java property enabling the system proxies. */
    private static final String PROP_JAVA_PROXY2 = "java.net.useSystemProxies";
    /** <p>Java property naming the HTTP proxy. */
    private static final String PROP_JAVA_PROXY3 = "http.proxyHost";
    /** <p>Java property naming the HTTPS proxy. */
    private static final String PROP_JAVA_PROXY4 = "https.proxyHost";

            /** <p>Not forever, since they may update. */
    private static final long SIGTYPE_BANLIST_DURATION = 36*60*60*1000L;
    /** <p>Interval between UPnP mapping refreshes. */
    private static final long UPNP_REFRESH_TIME = UPnP.LEASE_TIME_SECONDS * 1000L / 3;
    /** <p>XOR value randomizing the message id bloom filter. */
    private final long _msgIDBloomXor;
    /** <p>Rate stat periods for the transport statistics. */
    private static final long[] RATES = RateConstants.SHORT_TERM_RATES;

    /**
     * <p>Interval for the outbound connection maintainer (60 seconds).
     * Periodically checks whether we have enough outbound connections
     * to Fast peers and proactively establishes new ones.
     */
    private static final long MAINTAINER_INTERVAL = 60*1000L;
            /** <p>Maximum per-cycle establishments to avoid flooding the network. */
    private static final int MAINTAINER_MAX_PER_CYCLE = 10;
            /** <p>Minimum outbound Fast connections to maintain (below this, we establish more). */
    private static final int MAINTAINER_MIN_OUTBOUND = 150;

    /** <p>Timer maintaining the outbound capacity. */
    private OutboundMaintainerEvent _outboundMaintainer;

    /**
     * <p>Create the counters the transport dispatch and banlisting paths write.
     * <p>
     * {@link net.i2p.stat.StatManager#addRateData(String, long)} looks the name
     * up and drops the write when no such stat was created, so a counter written
     * without its registration reports nothing while looking like a working one.
     * The null-target bid failure was in that state: every message dispatched at
     * a target the message no longer held was counted, and the sample was thrown
     * away, while its neighbours on the same code path - banlisted, self, no
     * transports, all transports - reported normally. The name is a constant on
     * the job that writes it, shared with this registration, so the two cannot
     * drift apart.
     * <p>
     * The bid failures on the two paths that end a message outright, and the
     * dispatch-age drop, are declared required; the rest keep the plain
     * declaration they have always had, so a stock router reports what it
     * reported before.
     *
     * @param stats the context's stat manager, never null
     * @since 0.9.72+
     */
    static void registerStats(StatManager stats) {
        // Renamed from "banlistOnUnreachable": the path stopped banlisting when it
        // started ghosting, and the old name kept promising a ban the peer never
        // got. A rate stat's name is what the console shows, so a name that
        // describes an action the code no longer takes reads as a ban that never
        // happened.
        stats.createRateStat("transport.ghostOnUnreachable", "Peer marked unreachable after every transport failed", "Transport", RATES);
        // Spelling fixed from "Usupported" to "Unsupported". Two call sites below emit the
        // correctly spelled name, so both were being dropped by StatManager for a name
        // that had never been registered, and this counter sat at zero through every
        // signature-type banlisting. Keep this spelling and the emission spelling in
        // step: a single-character divergence here is invisible from the console.
        stats.createRateStat("transport.banlistOnUnsupportedSigType", "Add peer to banlist (unsupported signature type)", "Transport", RATES);
        stats.createRateStat("transport.noBidsYetNotAllUnreachable", "Add peer to banlist (unreachable on any transport)", "Transport", RATES);
        // The success counterpart of the four bidFail* counters below. Without it
        // the path reports only its failures, and the line that used to carry the
        // successes is now debug.
        stats.createRequiredRateStat(GetBidsJob.STAT_BID_ACCEPTED, "Bid accepted for a message (bid latency, ms)", "Transport", RATES);
        stats.createRateStat("transport.bidFailBanlisted", "Failed to bid on message (banlisted peer)", "Transport", RATES);
        stats.createRateStat("transport.bidFailSelf", "Failed to bid on message (self as target)", "Transport", RATES);
        stats.createRateStat("transport.bidFailNoTransports", "Failed to bid on message (unreachable on any transport)", "Transport", RATES);
        stats.createRequiredRateStat("transport.bidFailAllTransports", "Failed to bid on message (failed on all transports)", "Transport", RATES);
        stats.createRequiredRateStat(GetBidsJob.STAT_BID_FAIL_NULL_TARGET, "Failed to bid on message (no target on the message)", "Transport", RATES);
        stats.createRequiredRateStat("transport.dispatchExpired", "Messages dropped after exceeding max dispatch age", "Transport", RATES);
        // The build-request halves of this path, counted only for our own tunnel
        // build requests and grouped with the pool's dispatch counters rather than
        // here: the pools are what read them, and a build that expires with its first
        // hop blamed for silence is a different finding depending on which of these
        // two rows its request landed in.
        stats.createRateStat(GetBidsJob.STAT_BUILD_DISPATCH_ACCEPTED,
                             "Build requests a transport took (age at dispatch, ms)", "Tunnels", RATES);
        stats.createRateStat(GetBidsJob.STAT_BUILD_DISPATCH_REFUSED,
                             "Build requests dropped before any transport wrote them (age, ms)", "Tunnels", RATES);
    }

    /**
     * <p>Manager for all enabled transports.
     *
     * @param context the context whose transports this manager will create and own
     */
    public TransportManager(RouterContext context) {
        _context = context;
        _log = _context.logManager().getLog(TransportManager.class);
        _banLogger = BanLogger.get(context);
        registerStats(context.statManager());
        _transports = new ConcurrentHashMap<>(2);
        _pluggableTransports = new HashMap<>(2);

        boolean isProxied = isProxied();
        boolean enableUPnP = !isProxied && _context.getBooleanPropertyDefaultTrue(PROP_ENABLE_UPNP);
        _upnpManager = enableUPnP ? new UPnPManager(context, this) : null;
        _upnpRefresher = enableUPnP ? new UPnPRefresher() : null;
        _enableUDP = _context.getBooleanPropertyDefaultTrue(PROP_ENABLE_UDP);
        // always created, even if NTCP2 is not enabled, because ratchet needs it
        _xdhThread = new X25519KeyFactory(context);
        _msgIDBloomXor = _context.random().nextLong(I2NPMessage.MAX_ID_VALUE);
        _outboundMaintainer = new OutboundMaintainerEvent();
    }

    /**
     * <p>Detect system settings and log warnings.
     * ref: https://docs.oracle.com/javase/8/docs/api/java/net/doc-files/net-properties.html
     *
     * @return true if a system proxy is configured, which disables UPnP; also
     *         logs the warning explaining why
     * @since 0.9.47
     */
    private boolean isProxied() {
        boolean rv = false;
        // These two affect all standard Sockets (but NOT NIO)
        String proxy = System.getProperty(PROP_JAVA_PROXY1);
        if (proxy != null && !proxy.isEmpty()) {
            String msg = "UPnP disabled by system property " + PROP_JAVA_PROXY1 + '=' + proxy +
                         "\n* I2P connections will not be proxied." +
                         "\n* Reseeding will be proxied.";
            _log.logAlways(Log.WARN, msg);
            rv = true;
        } else if (!SystemVersion.isMac() && Boolean.parseBoolean(System.getProperty(PROP_JAVA_PROXY2))) {
            try {
                // Use ProxySelector to see if we would be proxied
                // using a dummy address.
                // This does not actually connect out.
                ProxySelector ps = ProxySelector.getDefault();
                List<Proxy> p = ps.select(new URI("socket://192.168.1.1:1234"));
                if (proxiedByFirst(p)) {
                    String msg = "UPnP disabled by system property " + PROP_JAVA_PROXY2 + "=true" +
                                 "\n* I2P connections will not be proxied." +
                                 "\n* Reseeding will be proxied.";
                    _log.logAlways(Log.WARN, msg);
                    rv = true;
                } else {
                    String msg = "System property " + PROP_JAVA_PROXY2 + "=true but no system proxy is enabled";
                    _log.logAlways(Log.WARN, msg);
                }
            } catch (URISyntaxException use) { /* ignored */ }
        }
        // These only apply to Http/HttpsURLConnection
        proxy = System.getProperty(PROP_JAVA_PROXY3);
        if (proxy != null && !proxy.isEmpty()) {
            String msg = "Ignoring proxy setting " + PROP_JAVA_PROXY3 + '=' + proxy;
            _log.logAlways(Log.WARN, msg);
        }
        proxy = System.getProperty(PROP_JAVA_PROXY4);
        if (proxy != null && !proxy.isEmpty()) {
            String msg = "Ignoring proxy setting " + PROP_JAVA_PROXY4 + '=' + proxy;
            _log.logAlways(Log.WARN, msg);
        }
        return rv;
    }

    /**
     * <p>Whether the proxies offered for the probe socket route it through
     * something other than a direct connection.
     * <p>{@link ProxySelector#select(java.net.URI)} is documented to return a
     * list that may be empty, and an empty list says the same thing as a
     * {@link Proxy.Type#DIRECT} entry: nothing proxies the connection. Reading
     * element zero without checking the size let a selector with no proxy for
     * the socket scheme throw an IndexOutOfBoundsException out of transport
     * startup, where nothing catches it.
     *
     * @param proxies the proxies the default selector offers, empty for none,
     *                not null
     * @return true when the first proxy is not a direct connection
     * @since 0.9.72+
     */
    static boolean proxiedByFirst(List<Proxy> proxies) {
        return !proxies.isEmpty() && proxies.get(0).type() != Proxy.Type.DIRECT;
    }

    /**
     * <p>Register and start a pluggable transport.
     * <p>
     * This method registers a new pluggable transport (not NTCP or SSU)
     * with the transport manager and starts it if this is the first
     * transport being registered. The method handles validation,
     * initialization, and lifecycle management.
     * <p>
     * <strong>Process:</strong>
     * <ul>
     *   <li>Validates transport is not built-in (NTCP/UDP)</li>
     * <li>Checks for duplicate transport styles</li>
     * <li>Adds to pluggable transport registry</li>
     * <li>Sets transport event listener</li>
     * <li>Initializes transport addresses</li>
     * <li>Starts transport listening if first transport</li>
     * <li>Rebuilds router info with new addresses</li>
     * </ul>
     *
     * @param t the transport to register and start
     * @throws IllegalArgumentException if transport is built-in type
     * @throws IllegalStateException if transport style already exists
     * @since 0.9.16
     */
    synchronized void registerAndStart(Transport t) {
        String style = t.getStyle();
        if (style.equals(Transport.STYLE_NTCP) || style.equals(Transport.STYLE_SSU))
            throw new IllegalArgumentException("Builtin transport");
        if (_transports.containsKey(style) || _pluggableTransports.containsKey(style))
            throw new IllegalStateException("Duplicate transport");
        boolean shouldStart = !_transports.isEmpty();
        _pluggableTransports.put(style, t);
        addTransport(t);
        t.setListener(this);
        if (shouldStart) {
            initializeAddress(t);
            t.startListening();
            _context.router().rebuildRouterInfo();
        } // else will be started by configTransports() (unlikely)
    }

    /**
     * <p>Stop and unregister a pluggable transport.
     * <p>
     * This method gracefully shuts down a pluggable transport
     * (not NTCP or SSU) and removes it from the
     * transport registry. The method handles cleanup,
     * listener removal, and address updates.
     * <p>
     * <strong>Process:</strong>
     * <ul>
     *   <li>Validates transport is not built-in (NTCP/UDP)</li>
     * <li>Removes transport event listener</li>
     * <li>Removes from pluggable transport registry</li>
     * <li>Stops transport listening</li>
     * <li>Removes from main transport registry</li>
     * <li>Rebuilds router info without transport addresses</li>
     * </ul>
     *
     * @param t the transport to stop and unregister
     * @throws IllegalArgumentException if transport is built-in type
     * @since 0.9.16
     */
    synchronized void stopAndUnregister(Transport t) {
        String style = t.getStyle();
        if (style.equals(Transport.STYLE_NTCP) || style.equals(Transport.STYLE_SSU))
            throw new IllegalArgumentException("Builtin transport");
        t.setListener(null);
        _pluggableTransports.remove(style);
        removeTransport(t);
        t.stopListening();
        _context.router().rebuildRouterInfo();
    }

    /**
     * <p>The X25519 key factory used by transports.
     * <p>
     * This method returns the key factory that provides
     * X25519 key pairs for transport encryption operations.
     * The factory is used by NTCP and UDP transports for
     * ephemeral key generation in session establishment.
     *
     * @return X25519KeyFactory instance for transport cryptography
     * @since 0.9.46
     */
    X25519KeyFactory getXDHFactory() {
        return _xdhThread;
    }

    /**
     * <p>Adds a started transport to the lists.
     *
     * @param transport the transport to add
     */
    private void addTransport(Transport transport) {
        if (transport == null) return;
        Transport old = _transports.put(transport.getStyle(), transport);
        if (old != null && old != transport && _log.shouldWarn())
            _log.warn("Replacing transport [" + transport.getStyle() + "]");
        transport.setListener(this);
    }

    /**
     * <p>Removes a stopped transport from the lists.
     *
     * @param transport the transport to remove
     */
    private void removeTransport(Transport transport) {
        if (transport == null) return;
        transport.setListener(null);
        Transport old = _transports.remove(transport.getStyle());
        if (old != null && _log.shouldWarn())
            _log.warn("Removing transport [" + transport.getStyle() + "]");
    }

    /** <p>Applies the current config to the running transports. */
    private void configTransports() {
        Transport udp = null;
        if (_enableUDP) {
            udp = new UDPTransport(_context, _xdhThread);
            addTransport(udp);
            initializeAddress(udp);
        }
        if (isNTCPEnabled(_context)) {
            Transport ntcp = new NTCPTransport(_context, _xdhThread);
            addTransport(ntcp);
            initializeAddress(ntcp);
            if (udp != null) {
                // pass along the port SSU is probably going to use
                // so that NTCP may bind early
                int port = udp.getRequestedPort();
                if (port > 0)
                    ntcp.externalAddressReceived(SOURCE_CONFIG, (byte[]) null, port);
            } else {
                // SSU disabled
                int port = ntcp.getRequestedPort();
                if (port > 0)
                    ntcp.externalAddressReceived(SOURCE_CONFIG, (byte[]) null, port);
            }
        }
        if (_transports.isEmpty())
            _log.log(Log.CRIT, "No transports are enabled -> The router cannot function");
    }

    /**
     * <p>Whether the NTCP transport is enabled.
     *
     * @param ctx the context to read the NTCP enable property from
     * @return true if NTCP enabled
     */
    public static boolean isNTCPEnabled(RouterContext ctx) {
        return ctx.getBooleanPropertyDefaultTrue(PROP_ENABLE_NTCP);
    }

    /**
     * <p>Notify transport of ALL routable interface addresses, including IPv6.
     * It's the transport's job to ignore what it can't handle.
     *
     * @param t the transport to notify
     */
    private void initializeAddress(Transport t) {
        initializeAddress(Collections.singleton(t));
    }

    /**
     * <p>Notify all transports of ALL routable interface addresses, including IPv6.
     * It's the transport's job to ignore what it can't handle.
     * @since 0.9.34
     */
    void initializeAddress() {
        initializeAddress(_transports.values());
    }

    /**
     * <p>Notify transports of ALL routable interface addresses, including IPv6.
     * It's the transport's job to ignore what it can't handle.
     *
     * @param ts the transports to notify
     * @since 0.9.34
     */
    private void initializeAddress(Collection<Transport> ts) {
        if (ts.isEmpty())
            return;
        // non-local (unless test mode), don't include loopback, include IPv6
        Set<String> ipset = Addresses.getAddresses(_context.getBooleanProperty("i2np.allowLocal"), false, true);
        String lastv4 = _context.getProperty(Transport.PROP_IP);
        String lastv6 = _context.getProperty(Transport.PROP_IPV6);
        boolean preferTemp = Boolean.parseBoolean(Addresses.useIPv6TempAddresses());
        // Avoid IPv6 temporary addresses if we have a non-temporary one,
        // unless the kernel prefers them
        boolean hasPreferredV6Address = false;
        List<InetAddress> addresses = new ArrayList<>(4);
        List<Inet6Address> nonPreferredV6Addresses = new ArrayList<>(4);
        for (String ips : ipset) {
            try {
                InetAddress addr = InetAddress.getByName(ips);
                if (ips.contains(":") && (addr instanceof Inet6Address)) {
                    Inet6Address v6addr = (Inet6Address) addr;
                    // getAddresses(false, true) will not return deprecated addresses
                    boolean isTemp = Addresses.isTemporary(v6addr);
                    if (preferTemp) {
                        if (!isTemp) {
                            // Save permanent addresses
                            // we only use these if we don't have a temporary address,
                            nonPreferredV6Addresses.add(v6addr);
                            continue;
                        }
                    } else {
                        if (isTemp && !ips.equals(lastv6)) {
                            // Save temporary addresses
                            // we only use these if we don't have a permanent address,
                            // unless it's the last IP we used
                            nonPreferredV6Addresses.add(v6addr);
                            continue;
                        }
                    }
                    hasPreferredV6Address = true;
                }
                // put previously used addresses at the front of the list
                if (ips.equals(lastv4) || ips.equals(lastv6))
                    addresses.add(0, addr);
                else
                    addresses.add(addr);
            } catch (UnknownHostException e) {
                _log.error("UDP failed to bind to local address", e);
            }
        }
        // we only use these if we don't have a preferred address
        if (!nonPreferredV6Addresses.isEmpty()) {
            if (hasPreferredV6Address) {
                if (_log.shouldWarn()) {
                    for (Inet6Address addr : nonPreferredV6Addresses) {
                        _log.warn("Not binding to address: " + addr.getHostAddress());
                    }
                }
            } else {
                addresses.addAll(nonPreferredV6Addresses);
            }
        }
        if (_log.shouldWarn()) {
            for (InetAddress ia : addresses) {
                _log.warn("Transport address: " + ia.getHostAddress());
            }
        }
        for (Transport t : ts) {
            // the transports really don't like being called with more than one of each
            boolean hasv4 = false;
            boolean hasv6 = false;
            for (InetAddress ia : addresses) {
                byte[] ip = ia.getAddress();
                if (ip.length == 4) {
                    if (hasv4)
                        continue;
                    hasv4 = true;
                } else {
                    if (hasv6)
                        continue;
                    hasv6 = true;
                }
                t.externalAddressReceived(SOURCE_INTERFACE, ip, 0);
            }
        }
    }

    /**
     * <p>Initialize from interfaces, and callback from UPnP or SSU.
     * See {@code CSFI.notifyReplaceAddress()}.
     * Tell all transports... but don't loop.
     *
     * @param source where the address came from, so the transport that reported
     * it is not told about its own address
     * @param ip the new external address, 4 bytes for IPv4 or 16 for IPv6
     * @param port the external port, or 0 when the source did not report one
     */
    void externalAddressReceived(Transport.AddressSource source, byte[] ip, int port) {
        for (Transport t : _transports.values()) {
            // don't loop
            if (!(source == SOURCE_SSU && t.getStyle().equals(Transport.STYLE_SSU)))
                t.externalAddressReceived(source, ip, port);
        }
    }

    /**
     * <p>Remove all ipv4 or ipv6 addresses.
     * See {@code CSFI.notifyRemoveAddress()}.
     * Tell all transports... but don't loop.
     *
     * @param source where the removal came from, so the transport that reported
     * it is not told to drop its own address
     * @param ipv6 true to remove the IPv6 addresses, false for the IPv4 ones
     * @since 0.9.20
     */
    void externalAddressRemoved(Transport.AddressSource source, boolean ipv6) {
        for (Transport t : _transports.values()) {
            // don't loop
            if (!(source == SOURCE_SSU && t.getStyle().equals(Transport.STYLE_SSU)))
                t.externalAddressRemoved(source, ipv6);
        }
    }

    /**
     * <p>Callback from UPnP, reporting whether the port mapping was established.
     *
     * @param style the transport style the mapping was requested for, e.g. SSU
     * @param ip the local address the mapping was requested on
     * @param port the local port the mapping was requested for
     * @param externalPort the external port the router mapped it to
     * @param success true if the mapping is now in place, false if it was refused
     * @param reason the router's explanation, used when success is false
     */
    void forwardPortStatus(String style, byte[] ip, int port, int externalPort, boolean success, String reason) {
        Transport t = getTransport(style);
        if (t != null)
            t.forwardPortStatus(ip, port, externalPort, success, reason);
    }

            /** <p>Start listening on all configured transports. */
    synchronized void startListening() {
        if (_xdhThread != null && _xdhThread.getState() == Thread.State.NEW)
            _xdhThread.start();
        // For now, only start UPnP if we have no publicly-routable addresses
        // so we don't open the listener ports to the world.
        // Maybe we need a config option to force on? Probably not.
        // What firewall supports UPnP and is configured with a public address on the LAN side? Unlikely.
        // Always start on Android, as we may have a cellular IPv4 address but are routing all traffic through WiFi.
        // Also, conditions may change rapidly.
        if (_upnpManager != null && (SystemVersion.isAndroid() || Addresses.getAnyAddress() == null)) {
            _upnpManager.start();
            _upnpRefresher.schedule(UPNP_REFRESH_TIME);
        }
        configTransports();
        if (_log.shouldDebug())
            _log.debug("Starting up the Transport Manager");
        // Let's do this in a predictable order to make testing easier
        // Start NTCP first so it can get notified from SSU
        List<Transport> tps = new ArrayList<>();
        Transport tp = getTransport(Transport.STYLE_NTCP);
        if (tp != null)
            tps.add(tp);
        tp = getTransport(Transport.STYLE_SSU);
        if (tp != null)
            tps.add(tp);
        // now add any others (pluggable)
        for (Transport t : _pluggableTransports.values()) {
             tps.add(t);
        }
        for (Transport t : tps) {
            t.startListening();
            if (_log.shouldDebug())
                _log.debug("Transport [" + t.getStyle() + "] started");
        }
        // Start the outbound connection maintainer
        _outboundMaintainer.schedule(MAINTAINER_INTERVAL);
        // kick UPnP - Do this to get the ports opened even before UDP registers an address
        transportAddressChanged();
        if (_log.shouldDebug())
            _log.debug("Done start listening on transports");
        _context.router().rebuildRouterInfo();
    }

            /**
             * <p>Restart all transports (stop, wait, start).
             * <p>The five-second wait for the transports to finish stopping is
             * taken under this object's monitor, which is the same monitor as
             * {@code startListening()}, {@code stopListening()},
             * {@code registerAndStart()} and {@code shutdown()} - so a transport
             * cannot be registered or unregistered into a half-restarted set. No
             * packet path takes this monitor.
             */
    synchronized void restart() {
        stopListening();
        try { Thread.sleep(5*1000L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        startListening();
    }

    /**
     * <p>Can be restarted.
     */
    synchronized void stopListening() {
        if (_upnpManager != null) {
            _upnpRefresher.cancel();
            _upnpManager.stop();
        }
        for (Transport t : _transports.values()) {
            t.stopListening();
        }
        _transports.clear();
    }

    /**
     * <p>Cannot be restarted.
     * @since 0.9
     */
    synchronized void shutdown() {
        stopListening();
        if (_xdhThread != null)
            _xdhThread.shutdown();
        Addresses.clearCaches();
        TransportImpl.clearCaches();
    }

    /**
     * <p>The registered transport for the given style.
     *
     * @param style a transport style, e.g. {@link Transport#STYLE_SSU}
     * @return the transport for the given style or null
     */
    Transport getTransport(String style) {
        return _transports.get(style);
    }

    /**
     * <p>Count of the registered transports.
     *
     * @return the number in the list
     */
    int getTransportCount() { return _transports.size(); }

    /**
     * <p>The registered transports by style, for the console pages that enumerate them.
     *
     * @return SortedMap of style to Transport (a copy)
     * @since 0.9.31
     */
    SortedMap<String, Transport> getTransports() {
        TreeMap<String, Transport> rv = new TreeMap<>();
        rv.putAll(_transports);
        // TODO (also synch)
        //rv.putAll(_pluggableTransports);
        return rv;
    }

    /**
     * <p>Adaptive tuner from the UDP transport.
     *
     * @return the adaptive tuner, or null if not available
     * @since 0.9.70+
     */
    public Tuner getTuner() {
        Transport udp = _transports.get(Transport.STYLE_SSU);
        if (udp instanceof UDPTransport)
            return ((UDPTransport) udp).getTuner();
        return null;
    }

    /**
     * <p>How many peers are we currently connected to, that we have
     * sent a message to or received a message from in the last five minutes.
     * @return the summed count across every transport
     */
    int countActivePeers() {
        int peers = 0;
        for (Transport t : _transports.values()) {
            peers += t.countActivePeers();
        }
        return peers;
    }

    /**
     * <p>How many peers we have sent to in the last minute, summed across transports.
     * <p>Each transport owns the window, so this is a strict sum and not a union: a
     * peer reachable over both NTCP and UDP counts on each. The transports maintain
     * this by summing two such counts, matching how {@link #countActivePeers} is
     * built, so the two are directly comparable.
     *
     * @return the number of peers sent to in the last minute, summed across every
     * transport, and so a peer reachable over two of them counted twice
     * @since 0.9.71+
     */
    int countActiveSendPeers() {
        int peers = 0;
        for (Transport t : _transports.values()) {
            peers += t.countActiveSendPeers();
        }
        return peers;
    }

    /**
     * <p>Is at least one transport below its outbound connection limit + some margin
     * Use for throttling in the router.
     *
     * @param pct percent of limit 0-100
     * @return true if at least one transport is under pct of its outbound limit
     */
    boolean haveOutboundCapacity(int pct) {
        for (Transport t : _transports.values()) {
            if (t.haveCapacity(pct))
                return true;
        }
        return false;
    }

    /** <p>Share of capacity counted as high. */
    private static final int HIGH_CAPACITY_PCT = 50;
    /**
     * <p>Are all transports well below their outbound connection limit
     * Use for throttling in the router.
     *
     * @return true if every transport is under {@link #HIGH_CAPACITY_PCT} of its
     *         outbound limit; false if there are no transports at all
     */
    boolean haveHighOutboundCapacity() {
        if (_transports.isEmpty())
            return false;
        for (Transport t : _transports.values()) {
            if (!t.haveCapacity(HIGH_CAPACITY_PCT))
                return false;
        }
        return true;
    }

    /**
     * <p>Is at least one transport below its inbound connection limit + some margin
     * Use for throttling in the router.
     *
     * @param pct percent of limit 0-100
     * @return true if at least one transport with a current address is under pct
     *         of its inbound limit
     */
    boolean haveInboundCapacity(int pct) {
        for (Transport t : _transports.values()) {
            if (t.hasCurrentAddress() && t.haveCapacity(pct))
                return true;
        }
        return false;
    }

    /**
     * <p>Return our peer clock skews on all transports.
     * List composed of Long, each element representing a peer skew in seconds.
     * A positive number means our clock is ahead of theirs.
     * Note: this method returns them in whimsical order.
     * @return the skews in seconds collected from every transport, never null
     */
    List<Long> getClockSkews() {
        List<Long> skews = new ArrayList<>();
        for (Transport t : _transports.values()) {
            List<Long> tempSkews = t.getClockSkews();
            if ((tempSkews == null) || (tempSkews.isEmpty())) continue;
            skews.addAll(tempSkews);
        }
        return skews;
    }

    /**
     * <p>Previously returned short, now enum as of 0.9.20.
     * @return the best status of any transport
     */
    Status getReachabilityStatus() {
        Status rv = Status.UNKNOWN;
        for (Transport t : _transports.values()) {
            Status s = t.getReachabilityStatus();
            if (s.getCode() < rv.getCode())
                rv = s;
        }
        return rv;
    }

    /**
     * <p>Whether any transport is backlogged to the given peer.
     * @param peer the peer's {@link RouterIdentity} hash
     * @return true if any transport is backlogged to peer
     */
    boolean isBacklogged(Hash peer) {
        for (Transport t : _transports.values()) {
            if (t.isBacklogged(peer))
                return true;
        }
        return false;
    }

    /**
     * <p>Whether any transport has an established connection to the given peer.
     * @param peer the peer's {@link RouterIdentity} hash
     * @return true if any transport has an established connection
     */
    boolean isEstablished(Hash peer) {
        for (Transport t : _transports.values()) {
            if (t.isEstablished(peer))
                return true;
        }
        return false;
    }

    /**
     * <p>Whether any transport closed a session to this peer for idleness recently.
     * True when at least one transport remembers such a close, which is enough to
     * attribute a connectivity loss to this router rather than to the peer.
     *
     * @param peer the peer to ask about
     * @param withinMs how far back counts as recent; non-positive means nothing is
     * @return true when some transport closed a session to the peer that recently
     * @since 0.9.71+
     */
    boolean wasFailsafeClosed(Hash peer, long withinMs) {
        for (Transport t : _transports.values()) {
            if (t.wasFailsafeClosed(peer, withinMs))
                return true;
        }
        return false;
    }

    /**
     * <p>Check if any transport has a connection attempt in progress for the peer.
     *
     * @param peer hash of the peer to check
     * @return true if at least one transport is currently establishing
     * @since 0.9.62
     */
    boolean isConnecting(Hash peer) {
        for (Transport t : _transports.values()) {
            if (t.isConnecting(peer))
                return true;
        }
        return false;
    }

    /**
     * <p>The list of peer hashes with established connections, may be empty.
     * <p>
     * The result is an unmodifiable snapshot shared across callers for up to
     * {@link #ESTABLISHED_CACHE_TTL} ms. Merging cost two list allocations
     * plus two full traversals of the NTCP and SSU connection tables, and
     * BuildRequestor alone calls this up to five times per tunnel build. Every
     * caller (ProfileOrganizer selection, BuildRequestor logging and hop
     * checks, ConnectChecker, ExploratoryPeerSelector, KademliaNetworkDatabaseFacade,
     * and our own outbound maintainer) only reads the list, so sharing is safe;
     * the TTL is well under the 60s maintainer interval, so the only possible
     * effect is a momentarily stale view of which peers are connected.
     *
     * @return unmodifiable list of peer hashes with established connections, may be empty
     */
    public List<Hash> getEstablished() {
        long now = System.currentTimeMillis();
        EstablishedSnapshot cached = _establishedCache;
        if (cached != null && now < cached.expiresAt)
            return cached.peers;
        // for efficiency
        Transport t = _transports.get(Transport.STYLE_NTCP);
        List<Hash> rv = null;
        if (t != null)
            rv = t.getEstablished();
        t = _transports.get(Transport.STYLE_SSU);
        if (t != null) {
            if (rv != null)
                rv.addAll(t.getEstablished());
            else
                rv = t.getEstablished();
        } else if (rv == null) {
            rv = new ArrayList<>(0);
        }
        List<Hash> snapshot = Collections.unmodifiableList(rv);
        _establishedCache = new EstablishedSnapshot(snapshot, now + ESTABLISHED_CACHE_TTL);
        return snapshot;
    }

    /**
     * <p>Tell the transports that we may disconnect from this peer.
     * This is advisory only.
     *
     * @param peer the peer that may be dropped
     * @since 0.9.24
     */
    void mayDisconnect(Hash peer) {
        for (Transport t : _transports.values()) {
             t.mayDisconnect(peer);
        }
    }

    /**
     * <p>Tell the transports to disconnect from this peer.
     *
     * @param peer the peer to disconnect from
     * @since 0.9.38
     */
    void forceDisconnect(Hash peer) {
        for (Transport t : _transports.values()) {
             t.forceDisconnect(peer);
        }
    }

    /**
     * <p>Tell the transports to disconnect from this peer with a reason for logging.
     *
     * @param peer the peer hash
     * @param reason reason for disconnection (for logging), may be null
     * @since 0.9.38
     */
    void forceDisconnect(Hash peer, String reason) {
        for (Transport t : _transports.values()) {
             t.forceDisconnect(peer, reason);
        }
    }

    /**
     * <p>Was the peer unreachable (outbound only) on every transport,
     * based on the last time we tried it for each transport?
     * This is NOT reset if the peer contacts us.
     * A single transport that reached the peer makes this false, and with no
     * transports registered at all it is vacuously true.
     *
     * @param peer the peer to test
     * @return true only if no transport has reached the peer since its last attempt
     */
    boolean wasUnreachable(Hash peer) {
        for (Transport t : _transports.values()) {
            if (!t.wasUnreachable(peer))
                return false;
        }
        return true;
    }

    /**
     * <p>IP of the peer from the last connection (in or out, any transport).
     * This may be different from that advertised in the netDb,
     * as the peer may be hidden, or connect from a different IP, or
     * change his netDb later, in an attempt to avoid restrictions.
     * <p>
     * For blocking purposes, etc. it's worth checking both
     * the netDb addresses and this address.
     *
     * @param peer the peer whose last known address is wanted
     * @return IPv4 or IPv6 or null
     */
    byte[] getIP(Hash peer) {
        return TransportImpl.getIP(peer);
    }

    /**
     * <p>This forces a rebuild.
     *
     * @return the addresses every transport currently publishes, after asking
     * each to refresh
     */
    List<RouterAddress> getAddresses() {
        List<RouterAddress> rv = new ArrayList<>(4);
        // do this first since SSU may force a NTCP change
        for (Transport t : _transports.values())
            t.updateAddress();
        for (Transport t : _transports.values()) {
            rv.addAll(t.getCurrentAddresses());
        }
        return rv;
    }

    /**
     * <p>Port configuration for transport protocols.
     * @since IPv6
     */
    @SuppressWarnings("PMD.AvoidFieldNameMatchingTypeName")
    static class Port {
                        /** <p>Transport style. */
        public final String style;
                        /** <p>Port number. */
        public final int port;
                        /** <p>True if IPv6. */
        public final boolean isIPv6;
                        /** <p>IP address string. */
        public final String ip;

        /**
         * <p>IPv4 only.
         *
         * @param style the transport style the port is for, e.g. SSU or NTCP
         * @param port the configured port number
         */
        public Port(String style, int port) {
            this.style = style;
            this.port = port;
            isIPv6 = false;
            ip = null;
        }

        /**
         * <p>IPv6 only.
         *
         * @param style the transport style the port is for, e.g. SSU or NTCP
         * @param host the IPv6 address literal the port is bound to
         * @param port the configured port number
         * @since 0.9.50
         */
        public Port(String style, String host, int port) {
            this.style = style;
            this.port = port;
            isIPv6 = true;
            ip = host;
        }

        /**
         * <p>Hash code combining style, port, and IP.
         *
         * @return the XOR of the style hash, the port and the IP hash
         */
        @Override
        public int hashCode() {
            return style.hashCode() ^ port ^ DataHelper.hashCode(ip);
        }

        /**
         * <p>Whether this port equals the given object: same transport style, same
         * port number and the same IP, comparing a null IP as equal only to null.
         *
         * @param o the object to compare against, which must be a Port to match
         * @return true if equal
         */
        @Override
        public boolean equals(Object o) {
            if (o == this)
                return true;
            if (! (o instanceof Port))
                return false;
            Port p = (Port) o;
            return port == p.port && style.equals(p.style) && DataHelper.eq(ip, p.ip);
        }
    }

    /**
     * <p>Include the published port, or the requested port, for each transport
     * which we will pass along to UPnP.
     * @return one {@link Port} per transport style and address family that is
     * listening, un-firewalled and not disabled; empty when we are hidden
     */
    private Set<Port> getPorts() {
        Set<Port> rv = new HashSet<>(4);
        if (_context.router().isHidden())
            return rv;
        for (Transport t : _transports.values()) {
            int port = t.getRequestedPort();
            // Use UDP port for NTCP too - see comment in NTCPTransport.getRequestedPort() for why this is here
            if (t.getStyle().equals(Transport.STYLE_NTCP) && port <= 0 &&
                _context.getBooleanProperty(Transport.PROP_I2NP_NTCP_AUTO_PORT)) {
                Transport udp = getTransport(Transport.STYLE_SSU);
                if (udp != null)
                    port = udp.getRequestedPort();
            }
            if (port > 0) {
                TransportUtil.IPv6Config config = t.getIPv6Config();
                // ipv4
                if (config != TransportUtil.IPv6Config.IPV6_ONLY &&
                    !t.isIPv4Firewalled()) {
                    rv.add(new Port(t.getStyle(), port));
                }
                // ipv6
                if (_context.getProperty(PROP_ENABLE_UPNP_IPV6, DEFAULT_ENABLE_UPNP_IPV6) &&
                    config != TransportUtil.IPv6Config.IPV6_DISABLED &&
                    !t.isIPv6Firewalled()) {
                    RouterAddress ra = t.getCurrentAddress(true);
                    if ((ra == null || ra.getHost() == null) && t.getStyle().equals(Transport.STYLE_SSU)) {
                        UDPTransport udp = (UDPTransport) t;
                        ra = udp.getCurrentExternalAddress(true);
                    }
                    if (ra != null) {
                        String host = ra.getHost();
                        if (host != null)
                            rv.add(new Port(t.getStyle(), host, port));
                    }
                }
            }
        }
        return rv;
    }

    /**
     * <p>The best bid for a message across all transports.
     * @param msg the message to bid on
     * @return the winning bid or null
     */
    TransportBid getBid(OutNetMessage msg) {
        List<TransportBid> bids = getBids(msg);
        if ( (bids == null) || (bids.isEmpty()) )
            return null;
        else
            return bids.get(0);
    }

    /**
     * <p>All bids for a message across all transports.
     * @param msg the message to bid on
     * @return list of bids, never null
     */
    List<TransportBid> getBids(OutNetMessage msg) {
        if (msg == null)
            throw new IllegalArgumentException("Null message? No bidding on a null outNetMessage!");
        if (_context.router().getRouterInfo().equals(msg.getTarget()))
            throw new IllegalArgumentException("Bids for a message bound to ourselves?");

        List<TransportBid> rv = new ArrayList<>(_transports.size());
        List<String> failedTransports = msg.getFailedTransports();
        for (Transport t : _transports.values()) {
            if (failedTransports.contains(t.getStyle())) {
                if (_log.shouldDebug())
                    _log.debug("Skipping transport [" + t.getStyle() + "] as it already failed");
                continue;
            }
            // we always want to try all transports, in case there is a faster bidirectional one
            // already connected (e.g. peer only has a public PHTTP address, but they've connected
            // to us via TCP, send via TCP)
            TransportBid bid = t.bid(msg.getTarget(), msg.getMessageSize());
            if (bid != null) {
                if (_log.shouldDebug())
                    _log.debug("Transport [" + t.getStyle() + "] Bid: " + bid);
                rv.add(bid);
            } else {
                if (_log.shouldDebug())
                    _log.debug("Transport [" + t.getStyle() + "] did not produce a bid");
            }
        }
        return rv;
    }

    /**
     * <p>Words for a transport bid's cost, for the log. The two sentinel values
     * are named instead of printed as numbers, since 999999 and a negative cost
     * say nothing to a reader comparing two transports.
     *
     * @param ms the bid's cost, in milliseconds, lower is better
     * @return the cost with its unit, or the words for a sentinel
     * @since 0.9.72+
     */
    static String bidCost(int ms) {
        if (ms == TransportBid.TRANSIENT_FAIL) {return "not available";}
        if (ms < 0) {return "none";}
        return ms + "ms";
    }

    /**
     * <p>The best bid, skipping failed transports and unreachable peers.
     * @param msg the message to bid on
     * @return the winning bid or null
     */
    TransportBid getNextBid(OutNetMessage msg) {
        int unreachableTransports = 0;
        RouterInfo targetRI = msg.getTarget();
        Hash peer = targetRI.getIdentity().calculateHash();
        List<String> failedTransports = msg.getFailedTransports();
        TransportBid rv = null;
        for (Transport t : _transports.values()) {
            if (t.isUnreachable(peer)) {
                unreachableTransports++;
                // this keeps GetBids() from banlisting for "no common transports"
                // right after we banlisted for "unreachable on any transport" below...
                msg.transportFailed(t.getStyle());
                continue;
            }
            if (failedTransports.contains(t.getStyle())) {
                if (_log.shouldDebug())
                    _log.debug("Skipping transport " + t.getStyle() + " as it has already failed");
                continue;
            }
            // we always want to try all transports, in case there is a faster bidirectional one
            // already connected (e.g. peer only has a public PHTTP address, but they've connected
            // to us via TCP, send via TCP)
            TransportBid bid = t.bid(msg.getTarget(), msg.getMessageSize());
            if (bid != null) {
                if (bid.getLatencyMs() == TransportBid.TRANSIENT_FAIL)
                    // this keeps GetBids() from banlisting for "no common transports"
                    msg.transportFailed(t.getStyle());
                else if ( (rv == null) || (rv.getLatencyMs() > bid.getLatencyMs()) )
                    rv = bid;
                if (_log.shouldDebug() && rv != null)
                    _log.debug("Transport " + t.getStyle() + " bid -> " +
                               (rv == bid ? "Now the winning bid" : "Behind the current winner") +
                               "\n* Bid: " + bidCost(bid.getLatencyMs()) +
                               " * Winning bid: " + bidCost(rv.getLatencyMs()));
            } else {
                if (_log.shouldDebug())
                    _log.debug("Transport " + t.getStyle() + " did not produce a bid");
                if (t.isUnreachable(peer))
                    unreachableTransports++;
            }
        }
        if (unreachableTransports >= _transports.size()) {
            // Extract IP for ban logging — only needed on this rare ban path,
            // not for every routed message.
            String _peerIP = peerIPFromRI(targetRI);
            if (msg.getTarget().getIdentity().getSigningPublicKey().getType() == null) {
                // we don't support his crypto
                _context.statManager().addRateData("transport.banlistOnUnsupportedSigType", 1);
                _banLogger.logBanForever(peer, _peerIP, "Unsupported signature type", targetRI);
                _context.banlist().banlistRouterForever(peer, "" + _x("Unsupported signature type"));
            } else if (unreachableTransports >= _transports.size() && countActivePeers() > 0) {
                // Don't banlist if we aren't talking to anybody, as we may have a network connection issue
                // TODO if we are IPv6 only, ban for longer
                boolean incompat = false;
                RouterInfo us = _context.router().getRouterInfo();
                if (us != null) {
                    RouterIdentity id = us.getIdentity();
                    if (id.getSigType() != SigType.DSA_SHA1) {
                        String v = msg.getTarget().getVersion();
                        // NTCP is earlier than SSU, use that one
                        if (VersionComparator.comp(v, NTCPTransport.MIN_SIGTYPE_VERSION) < 0)
                            incompat = true;
                    }
                }
                if (incompat) {
                    // they don't support our crypto
                    _context.statManager().addRateData("transport.banlistOnUnsupportedSigType", 1);
                    _banLogger.logBan(peer, _peerIP, "No support for our signature type", SIGTYPE_BANLIST_DURATION, targetRI);
                    _context.banlist().banlistRouter(peer, "" + _x("No support for our signature type"), null, null,
                                                     _context.clock().now() + SIGTYPE_BANLIST_DURATION);
                } else {
                    _context.statManager().addRateData("transport.ghostOnUnreachable", msg.getLifetime(), msg.getLifetime());
                    // Unreachable is not misbehaviour. It means we could not reach them,
                    // which may be their end, a NAT, or our own connectivity -- none of
                    // which is grounds for a banlist entry the peer cannot appeal and that
                    // survives them coming back. This used to banlist outright, so a peer
                    // that had demonstrably returned was banned anyway, because the
                    // persistent wasUnreachable flag feeding this branch was never cleared
                    // by an inbound reconnect. Ghosting states the same judgement with the
                    // right shape: out of selection for a bounded, decaying window, cleared
                    // by a successful build.
                    //
                    // Ghosting is preferred over banlisting, but the ghost carries tunnel
                    // BUILD semantics: its cooldown derives from the pool build success
                    // rate and it only affects build selection. A routing-level
                    // reachability failure is not a build outcome, so ghosting here is an
                    // approximation, not an exact fit. That is still the better trade than
                    // a ban, which is why this is not simply stat-only.
                    TunnelManagerFacade tmf = _context.tunnelManager();
                    GhostPeerManager ghostMgr = tmf != null ? tmf.getGhostPeerManager() : null;
                    if (ghostMgr != null) {
                        // Recorded once per exclusion, not once per timeout: the
                        // peer keeps timing out while it is ghosted, and the record
                        // of it says the same thing each time. 2,315 of these
                        // records in 2h22m, 262 of them one peer already marked.
                        if (ghostMgr.recordTimeout(peer)) {
                            _banLogger.logBan(peer, _peerIP, "Unreachable on any transport -> Marked unreachable", 0, targetRI);
                        }
                    } else {
                        // No pool manager yet (very early startup). There is no evidence of
                        // an offence, so the fallback records nothing further rather than
                        // banlisting: dropping the signal is preferable to asserting
                        // misbehaviour we never observed. The stat on the line above is
                        // already recorded, so the case remains visible in the aggregate.
                        if (_log.shouldWarn())
                            _log.warn("Unreachable on any transport -> Not banning"
                                      + " [" + peer.toShortBase64() + "] (No ghost manager yet)");
                    }
                }
            }
        } else if (rv == null) {
            _context.statManager().addRateData("transport.noBidsYetNotAllUnreachable", unreachableTransports, msg.getLifetime());
        }
        return rv;
    }

    /**
     * <p>Build the {@code host:port} string for a peer's first usable transport
     * address, for ban/ghost logging. Returns "" if the RouterInfo has no usable
     * address. Only called on the rare unreachable/ban path, not per message.
     *
     * @param ri the target RouterInfo
     * @return the peer IP:port, or "" if none
     */
    static String peerIPFromRI(RouterInfo ri) {
        for (RouterAddress ra : ri.getAddresses()) {
            if (ra != null && ra.getHost() != null && ra.getPort() > 0) {
                // collapse ::ffff:a.b.c.d so an IPv4 peer is not bracketed as IPv6 here
                String host = Addresses.normalizeHost(ra.getHost());
                return host.contains(":") && !host.startsWith("[")
                    ? "[" + host + "]:" + ra.getPort()
                    : host + ":" + ra.getPort();
            }
        }
        return "";
    }

    /**
     * <p>Handle incoming I2NP message from a peer.
     * <p>
     * This method is called by transports when they receive an
     * I2NP message that needs to be processed by the router.
     * The TransportManager acts as a central message dispatcher
     * and routes messages to appropriate handlers.
     *
     * @param message the received I2NP message to be processed
     * @param fromRouter identity of the sending router
     * @param fromRouterHash hash of the sending router for quick lookup
     */
    public void messageReceived(I2NPMessage message, RouterIdentity fromRouter, Hash fromRouterHash) {
        if (_log.shouldDebug()) {
            _log.debug("I2NPMessage received: " + message.getClass().getSimpleName());
        }
        try {_context.inNetMessagePool().add(message, fromRouter, fromRouterHash, _msgIDBloomXor);}
        catch (IllegalArgumentException iae) {
            if (_log.shouldWarn()) {_log.warn("Queueing received message failed -> Dropping it" +
                                  Log.errorWords(iae));}
        }
    }

    /**
     * <p>Handle transport address change notifications.
     * <p>
     * This method is called when any transport reports a
     * change in its advertised addresses. The TransportManager
     * coordinates address updates across all transports and
     * updates the router's published information accordingly.
     * <p>
     * This method is typically called by transports in response
     * to:
     * <ul>
     *   <li>UPnP address discovery</li>
     * <li>Interface address changes</li>
     * <li>Configuration updates</li>
     * <li>Network topology changes</li>
     * </ul>
     */
    public void transportAddressChanged() {
        if (_upnpManager != null) {
            synchronized (_upnpManager) {
                if (!_upnpUpdateQueued) {
                    boolean shouldWait = _upnpManager.rescan();
                    if (shouldWait) {
                        // Delay until the rescan finishes, MX time + 250
                        _upnpUpdateQueued = true;
                        _context.simpleTimer2().addEvent(new UpdatePorts(), 3250);
                    } else {
                        // throw onto timer to avoid deadlock
                        //_upnpManager.update(getPorts());
                        _upnpUpdateQueued = true;
                        _context.simpleTimer2().addEvent(new UpdatePorts(), 0);
                    }
                }
            }
        }
    }

    /**
     * <p>Delayed update of UPnP ports.
     *
     * @since 0.9.39
     */
    private class UpdatePorts extends SimpleTimer2.TimedEvent {
        /**
         * <p>Creates a timer on the shared simple timer pool.
         */
        public UpdatePorts() { super(_context.simpleTimer2()); }
        /**
         * <p>Apply the queued UPnP port updates.
         */
        public void timeReached() {
            Set<Port> ports = getPorts();
            synchronized (_upnpManager) {
                _upnpUpdateQueued = false;
                _upnpManager.update(ports);
            }
        }
    }

    /**
     * <p>Periodic refresh of UPnP ports.
     * This is required because UPnP leases expire.
     * UPnPManager.Rescanner finds new devices but does not refresh the ports.
     * Caller must schedule.
     *
     * @since 0.9.50
     */
    private class UPnPRefresher extends SimpleTimer2.TimedEvent {
        /**
         * <p>Creates a timer on the shared simple timer pool.
         */
        public UPnPRefresher() { super(_context.simpleTimer2()); }

        /**
         * <p>Notify transports of an address change and reschedule.
         */
        public void timeReached() {
            transportAddressChanged();
            reschedule(UPNP_REFRESH_TIME);
        }
    }

    /**
     * <p>Recent error messages from all the transports.
     *
     * @return the messages, aggregated and de-duplicated
     */
    List<String> getMostRecentErrorMessages() {
        List<String> rv = new ArrayList<>(16);
        for (Transport t : _transports.values()) {
            rv.addAll(t.getMostRecentErrorMessages());
        }
        return rv;
    }

    /**
     * <p>Render transport status information as HTML for console display.
     * <p>
     * As of 0.9.31, only outputs UPnP status.
     * <p>
     * This method generates detailed HTML status for all
     * transports, including connection counts, peer information,
     * bandwidth usage, and transport-specific statistics. The output
     * is used by the router console for transport monitoring.
     * <p>
     * Warning - blocking, very slow, queries the active UPnP router,
     * will take many seconds if it has vanished.
     *
     * @param out writer to write HTML output to
     * @param urlBase base URL for generating links
     * @param sortFlags flags controlling sorting and display options
     * @throws IOException if writing to output fails
     */
    public void renderStatusHTML(Writer out, String urlBase, int sortFlags) throws IOException {
        if (SystemVersion.isAndroid()) {
            out.write("<div id=upnp><p class=infohelp id=upnpstatus>" + _t("Cannot enumerate UPnP devices on Android.") +
                      "</p></div>\n");
        } else if (_upnpManager != null) {out.write(_upnpManager.renderStatusHTML());}
        else {
            out.write("<div id=upnp><p class=infohelp id=upnpstatus>" + _t("UPnP is not enabled")
                      .replace("not enabled", "not enabled on this router. To enable UPnP, see the <a href=\"/confignet#ipv4config\">network configuration page</a>.") +
                      "</p></div>\n");
        }
    }

    /**
     * <p>Mark a string for extraction by xgettext and translation.
     * Use this only in static initializers.
     * It does not translate!
     *
     * @param s the literal string to mark for extraction
     * @return s, unchanged; the marker works by naming the literal
     */
    private static final String _x(String s) {
        return s;
    }

    /** <p>Bundle holding the translated console strings. */
    private static final String BUNDLE_NAME = "net.i2p.router.web.messages";

    /**
     * <p>Looks up a localised string in the console bundle.
     *
     * @param s the string to translate
     * @return the localised string, or s itself when no translation exists
     */
    private final String _t(String s) {
        return Translate.getString(s, _context, BUNDLE_NAME);
    }

    /**
     * <p>Periodically ensures we have enough outbound connections to Fast peers.
     * <p>
     * The transport layer creates outbound connections on-demand when a message
     * needs to be sent. However, in low-traffic scenarios or when the I2P+ pre-send
     * check blocks sends to unconnected peers, outbound connections can dry up,
     * causing tunnel build failures ("first hop unreachable").
     * <p>
     * This maintainer runs every 60 seconds, checks how many outbound connections
     * we have to Fast/HiCap peers, and proactively establishes new ones if the count
     * is below the threshold.
     */
    private class OutboundMaintainerEvent extends SimpleTimer2.TimedEvent {
        /**
         * <p>Creates a timer on the shared simple timer pool.
         */
        public OutboundMaintainerEvent() {
            super(_context.simpleTimer2());
        }

        /**
         * <p>Run the outbound connection maintainer.
         */
        public void timeReached() {
            try {
                maintainOutboundConnections();
            } catch (Exception t) {
                _log.log(Log.WARN, "Error in outbound connection maintainer", t);
            }
            reschedule(MAINTAINER_INTERVAL);
        }
    }

    /**
     * <p>Check outbound connection count and establish new ones if below threshold.
     */
    private void maintainOutboundConnections() {
        List<Hash> established = getEstablished();
        Set<Hash> establishedSet;
        if (established != null && !established.isEmpty()) {
            establishedSet = new HashSet<>(established);
        } else {
            establishedSet = Collections.emptySet();
        }
        int fastCount = 0;
        if (!establishedSet.isEmpty()) {
            for (Hash h : establishedSet) {
                if (_context.profileOrganizer().isFast(h))
                    fastCount++;
            }
        }
        if (fastCount >= MAINTAINER_MIN_OUTBOUND)
            return;
        Set<Hash> candidates = new HashSet<>();
        Set<Hash> exclude = new HashSet<>(establishedSet);
        _context.profileOrganizer().selectFastPeers(MAINTAINER_MAX_PER_CYCLE, exclude, candidates);
        if (candidates.size() < MAINTAINER_MAX_PER_CYCLE) {
            _context.profileOrganizer().selectHighCapacityPeers(
                MAINTAINER_MAX_PER_CYCLE - candidates.size(), exclude, candidates);
        }
        if (candidates.isEmpty())
            return;
        if (_log.shouldInfo())
            _log.info("Outbound maintainer: " + fastCount + "/" + establishedSet.size() +
                      " Fast outbound connections, establishing to " + candidates.size() +
                      " more peers");
        for (Hash peer : candidates) {
            establishTo(peer);
        }
    }

    /**
     * <p>Trigger transport connection establishment to a peer.
     * Uses a DatabaseLookupMessage to warm the connection, which triggers
     * a real handshake and keeps the session alive (peer replies with its
     * RouterInfo). NTCP crashes on null messages, so we always provide
     * a real payload.
     *
     * @param peer the peer to connect to
     */
    private void establishTo(Hash peer) {
        RouterInfo ri = _context.netDb().lookupRouterInfoLocally(peer);
        if (ri == null)
            return;
        long lifetime = _context.clock().now() + 30*1000L;
        DatabaseLookupMessage dlm = new DatabaseLookupMessage(_context, true);
        dlm.setFrom(_context.routerHash());
        dlm.setSearchKey(peer);
        dlm.setSearchType(DatabaseLookupMessage.Type.RI);
        dlm.setMessageExpiration(lifetime);
        OutNetMessage onm = new OutNetMessage(_context, dlm, lifetime,
            OutNetMessage.PRIORITY_LOWEST, ri);
        Transport udp = _transports.get("SSU");
        if (udp != null && !ri.getTargetAddresses("SSU", "SSU2").isEmpty()) {
            try {
                udp.send(onm);
                return;
            } catch (Exception e) {
                if (_log.shouldWarn())
                    _log.warn("Establishing through SSU failed -> Trying NTCP" +
                              " * Peer: [" + peer.toShortBase64() + "]" + Log.errorWords(e));
            }
        }
        Transport ntcp = _transports.get(Transport.STYLE_NTCP);
        if (ntcp != null && !ri.getTargetAddresses(Transport.STYLE_NTCP, Transport.STYLE_NTCP2).isEmpty()) {
            try {
                ntcp.send(onm);
            } catch (Exception e) {
                if (_log.shouldWarn())
                    _log.warn("Establishing through NTCP failed -> Leaving peer unestablished" +
                              " * Peer: [" + peer.toShortBase64() + "]" + Log.errorWords(e));
            }
        }
    }
}

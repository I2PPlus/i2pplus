package net.i2p.router.transport;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.IOException;
import java.io.Serializable;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;

import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.CommSystemFacade;
import net.i2p.router.OutNetMessage;
import net.i2p.router.RouterContext;
import net.i2p.router.transport.crypto.X25519KeyFactory;
import net.i2p.router.util.EventLog;
import net.i2p.util.AddressType;
import net.i2p.util.Addresses;
import net.i2p.util.ArraySet;
import net.i2p.util.LHMCache;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.Translate;

/**
 * <p>Primary implementation of the communication system facade for I2P network operations.
 * <p>
 * This class provides the main interface between the router core and
 * all transport protocols. It coordinates message sending,
 * peer management, address configuration, and network monitoring
 * while abstracting the underlying transport details.
 * <p>
 * <strong>Core Responsibilities:</strong>
 * <ul>
 * <li>Message routing and delivery across all transports</li>
 * <li>Peer connection management and statistics</li>
 * <li>Network address discovery and configuration</li>
 * <li>Bandwidth allocation and monitoring</li>
 * <li>Transport lifecycle management (start/stop/restart)</li>
 * <li>Network reachability testing and reporting</li>
 * <li>Geographic IP filtering and country blocking</li>
 * <li>Communication system status and health monitoring</li>
 * </ul>
 * <p>
 * <strong>Transport Integration:</strong>
 * <ul>
 * <li>Manages NTCP, UDP, and SSU transports</li>
 * <li>Handles transport selection and failover</li>
 * <li>Coordinates address updates across protocols</li>
 * <li>Provides unified API for router components</li>
 * </ul>
 * <p>
 * <strong>Configuration Features:</strong>
 * <ul>
 * <li>Transport enable/disable controls</li>
 * <li>Country-based blocking and filtering</li>
 * <li>Proxy configuration and detection</li>
 * <li>Network monitoring and testing options</li>
 * <li>IPv4 and IPv6 addressing support</li>
 * </ul>
 * <p>
 * <strong>Security Features:</strong>
 * <ul>
 * <li>Geographic IP filtering</li>
 * <li>Country-based access controls</li>
 * <li>Peer reputation and banlist management</li>
 * <li>Transport-specific security policies</li>
 * </ul>
 */
public class CommSystemFacadeImpl extends CommSystemFacade {
    /** <p>Logger for the comm system facade. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>The manager the facade reports to. */
    private final TransportManager _manager;
    /** <p>The GeoIP lookup helper. */
    private final GeoIP _geoIP;
    /** <p>The reverse DNS lookup helper. */
    private final ReverseDnsLookup _rdns;
    /** <p>The country name lookup helper. */
    private final CountryLookup _countryLookup;
    /** <p>Renderer of the peer detail pages. */
    private final PeerHTMLRenderer _peerHTML;
    /** <p>Peers exempt from the incoming rate limits. */
    private final Map<String, Object> _exemptIncoming;
    /** <p>True while the network monitoring is enabled. */
    private volatile boolean _netMonitorStatus;
    /** <p>True once the transports were started. */
    private boolean _wasStarted;

    /**
     * <p>Property to disable all network connections for testing purposes.
     * <p>
     * When this property is set to true, the communication
     * system will not establish any outbound connections or accept
     * inbound connections. This is useful for testing scenarios
     * or when running in debug mode.
     */
    private static final String PROP_DISABLED = "i2np.disable";

    /** <p>Placeholder value for the exempt peer sets. */
    private static final Object DUMMY = Integer.valueOf(0);

    /**
     * <p>Build the transport manager, GeoIP database and address lookup services.
     *
     * @param context the router context, used to build the transport manager,
     *                GeoIP database and rDNS/country lookup services
     */
    public CommSystemFacadeImpl(RouterContext context) {
        _context = context;
        _log = _context.logManager().getLog(CommSystemFacadeImpl.class);
        _netMonitorStatus = true;
        _geoIP = new GeoIP(_context);
        _manager = new TransportManager(_context);
        _exemptIncoming = new LHMCache<>(128);
        _rdns = new ReverseDnsLookup(_context, _geoIP);
        _countryLookup = new CountryLookup(_context, _geoIP);
        _peerHTML = new PeerHTMLRenderer(_context, _countryLookup, _rdns);
    }

    /**
     * <p>The rDNS executor core pool size.
     * @return the number of threads currently in the rDNS core pool
     * @since 0.9.70+
     */
    public static int getRdnsCorePoolSize() { return ReverseDnsLookup.getCorePoolSize(); }

    /**
     * <p>The rDNS executor core pool size, bounded 2-8.
     * @param size the requested core pool size, clamped by rDNS to 2-8
     * @since 0.9.70+
     */
    public static void setRdnsCorePoolSize(int size) {
        ReverseDnsLookup.setCorePoolSize(size);
    }

    /**
     * <p>The rDNS executor max pool size.
     * @return the upper bound on rDNS executor threads
     * @since 0.9.70+
     */
    public static int getRdnsMaxPoolSize() { return ReverseDnsLookup.getMaxPoolSize(); }

    /**
     * <p>The rDNS executor max pool size, bounded 2-8.
     * @param size the requested maximum pool size, clamped by rDNS to 2-8
     * @since 0.9.70+
     */
    public static void setRdnsMaxPoolSize(int size) {
        ReverseDnsLookup.setMaxPoolSize(size);
    }

    /**
     * <p>The size of the rDNS cache file, in KB.
     * @return the on-disk size of the rDNS cache, in kilobytes
     */
    public static String rdnsCacheSize() { return ReverseDnsLookup.rdnsCacheSize(); }

    /**
     * <p>The number of entries in the rDNS cache.
     * @return how many hostnames are currently held in the rDNS cache
     */
    public static int countRdnsCacheEntries() { return ReverseDnsLookup.countRdnsCacheEntries(); }

    /**
     * <p>Cache statistics for monitoring.
     * @return formatted string with cache stats
     */
    public static String getRdnsCacheStats() { return ReverseDnsLookup.getRdnsCacheStats(); }

    /**
     * <p>The maximum rDNS cache size, computed from the memory available.
     *
     * @return the entries the cache holds
     * @since 0.9.61+
     */
    public static int getMaxRdnsCacheSize() { return ReverseDnsLookup.getMaxRdnsCacheSize(); }

    /**
     * <p>Adjust the running rDNS executor pool sizes.
     * Called by the Tuner when queue depth signals scaling.
     *
     * @param coreSize new core pool size (bounded 2-8)
     * @since 0.9.70+
     */
    public void adjustRdnsPool(int coreSize) {
        _rdns.adjustPool(coreSize);
    }

    /**
     * <p>Returns rDNS executor pending lookup count, or 0 if not running.
     *
     * @return the rdns queue size
     * @since 0.9.70+
     */
    public int getRdnsQueueSize() {
        return _rdns.getQueueSize();
    }

    /**
     * <p>Returns rDNS executor active thread count, or 0 if not running.
     *
     * @return the rdns active count
     * @since 0.9.70+
     */
    public int getRdnsActiveCount() {
        return _rdns.getActiveCount();
    }

    /**
     * <p>Returns rDNS executor total thread count, or 0 if not running.
     *
     * @return the rdns pool size
     * @since 0.9.70+
     */
    public int getRdnsPoolSize() {
        return _rdns.getPoolSize();
    }

    /**
     * <p>Returns rDNS executor utilization as a ratio (0.0-1.0),
     * or {@link Double#NaN} if not running.
     *
     * @return the rdns utilization
     * @since 0.9.70+
     */
    public double getRdnsUtilization() {
        return _rdns.getUtilization();
    }

    /**
     * <p>Whether reverse lookups are enabled.
     * @since 0.9.71+
     */
    @Override
    public boolean enableReverseLookups() {return _rdns.enableReverseLookups();}

    /**
     * <p>Canonical hostname for the given IP address from cache or DNS.
     * If RDNS is enabled, performs a reverse DNS lookup first.
     * Falls back to local ASN database if DNS fails, returning the org name.
     *
     * @param ipAddress IP address to resolve, or null/"null" to return null
     * @return hostname, org name from ASN database, or null for invalid input
     * @since 0.9.58+
     */
    @Override
    public String getCanonicalHostName(String ipAddress) {
        return _rdns.getCanonicalHostName(ipAddress);
    }

    /**
     * <p>The canonical host name for the given IP address, resolved synchronously.
     * @return the canonical host name
     */
    @Override
    public String getCanonicalHostNameSync(String ipAddress) {
        return _rdns.getCanonicalHostNameSync(ipAddress);
    }

    /**
     * <p>Fast hostname lookup that never blocks on I/O (MMDB or network).
     * Returns cached result if available and useful.
     * On cache miss, queues a background job that does ASN org name lookup
     * (MMDB file read + regex normalization) and optional RDNS, then
     * returns null immediately — page rendering is never blocked.
     *
     * @return cached hostname/ASN org name, or null if not yet resolved
     * @since 0.9.70+
     */
    @Override
    public String getLocalHostName(String ipAddress) {
        return _rdns.getLocalHostName(ipAddress);
    }

    /**
     * <p>Start the communication system and all transport protocols.
     * <p>
     * This method initializes the communication system, starts all
     * configured transports, and begins network operations. It handles
     * transport discovery, address configuration, and peer management
     * setup.
     * <p>
     * <strong>Startup Process:</strong>
     * <ul>
     * <li>Initialize geographic IP filtering</li>
     * <li>Start network monitoring</li>
     * <li>Register and start all configured transports</li>
     * <li>Begin peer discovery and connection attempts</li>
     * <li>Setup address change notifications</li>
     * </ul>
     *
     * @throws IllegalStateException if already running
     */
    public synchronized void startup() {
        if (_log.shouldInfo())
            _log.info("Starting the Comm System");
        _manager.startListening();
        startTimestamper();
        startNetMonitor();
        _wasStarted = true;
    }

    /**
     * <p>Cannot be restarted after calling this. Use {@link #restart()} for that.
     * <p>
     * Gracefully shutdown the communication system.
     * <p>
     * This method performs a clean shutdown of all transport
     * protocols and network operations. It stops accepting
     * new connections, closes existing ones, and performs
     * cleanup of system resources.
     * <p>
     * <strong>Shutdown Process:</strong>
     * <ul>
     * <li>Stop network monitoring</li>
     * <li>Stop all transport protocols</li>
     * <li>Close all active connections</li>
     * <li>Cleanup system resources and caches</li>
     * <li>Save final state and statistics</li>
     * </ul>
     *
     * @throws IllegalStateException if not running
     */
    public synchronized void shutdown() {
        _manager.shutdown();
        _geoIP.shutdown();
        _rdns.shutdown();
    }

    /**
     * <p>Restart the communication system.
     * <p>
     * This method performs a complete restart of all transport
     * protocols while preserving router state. It stops all
     * transports, reinitializes system components, and restarts
     * network operations.
     * <p>
     * <strong>Restart Process:</strong>
     * <ul>
     * <li>Stop all transport protocols gracefully</li>
     * <li>Reinitialize system components</li>
     * <li>Restart transports with preserved state</li>
     * <li>Resume network operations and monitoring</li>
     * <li>Reconfigure address management</li>
     * </ul>
     *
     * @throws IllegalStateException if not running
     */
    public synchronized void restart() {
        if (!_wasStarted) {
            startup();
        } else {
            _wasStarted = false;
            _manager.restart();
            _wasStarted = true;
        }
    }

    /**
     * <p>Whether the comm system is running.
     * @return true if start() has been called and not stopped or restarted
     * @since 0.9.53
     */
    @Override
    public synchronized boolean isRunning() { return _wasStarted; }

    /**
     * <p>How many peers are we currently connected to, that we have
     * sent a message to or received a message from in the last minute.
     */
    @Override
    public int countActivePeers() { return _manager.countActivePeers(); }

    /**
     * <p>{@inheritDoc}
     * <p>The javadoc on this method said "in the last minute" already, while
     * {@link #countActivePeers} above it says five. Only the latter is inaccurate:
     * every transport's active window is sixty seconds. The send-only count is the
     * one this declares, per transport.
     */
    @Override
    public int countActiveSendPeers() { return _manager.countActiveSendPeers(); }

    /**
     * <p>Whether we have capacity to handle an inbound message at the given percentage.
     */
    @Override
    public boolean haveInboundCapacity(int pct) { return _manager.haveInboundCapacity(pct); }
    /**
     * <p>Whether we have capacity to handle an outbound message at the given percentage.
     */
    @Override
    public boolean haveOutboundCapacity(int pct) { return _manager.haveOutboundCapacity(pct); }
    /**
     * <p>Whether we have high outbound capacity.
     */
    @Override
    public boolean haveHighOutboundCapacity() { return _manager.haveHighOutboundCapacity(); }

    /**
     * <p>
     * The framed average clock skew of connected peers in milliseconds, or the clock offset if we cannot answer.
     * A positive number means our clock is ahead of theirs.
     * Todo: change List to milliseconds.
     *
     * @param percentToInclude 1-100
     * @return The framed average clock skew of connected peers in milliseconds, or the clock offset if we cannot answer.
     * Average is calculated over the middle "percentToInclude" peers.
     */
    @Override
    public long getFramedAveragePeerClockSkew(int percentToInclude) {
        List<Long> skews = _manager.getClockSkews();
        if (skews == null ||
            skews.isEmpty() ||
            (skews.size() < 5 && _context.clock().getUpdatedSuccessfully())) {
            return _context.clock().getOffset();
        }

        // Going to calculate, sort them
        Collections.sort(skews);
        // Calculate frame size
        int frameSize = Math.max((skews.size() * percentToInclude / 100), 1);
        int first = (skews.size() / 2) - (frameSize / 2);
        int last = Math.min((skews.size() / 2) + (frameSize / 2), skews.size() - 1);
        // Sum skew values
        long sum = 0;
        for (int i = first; i <= last; i++) {
            long value = skews.get(i).longValue();
            sum = sum + value;
        }
        // Calculate average
        return sum * 1000 / frameSize;
    }

    /**
     * <p>Process and route an outbound message through the transport system.
     * <p>
     * This method is the central entry point for sending messages
     * to other I2P peers. It selects appropriate transport,
     * handles message queuing, and manages delivery tracking.
     * <p>
     * <strong>Message Processing:</strong>
     * <ul>
     * <li>Transport selection based on destination</li>
     * <li>Message validation and filtering</li>
     * <li>Queueing and throttling</li>
     * <li>Delivery status tracking</li>
     * <li>Failure handling and retry logic</li>
     * <li>Callback execution for send completion</li>
     * </ul>
     *
     * @param msg the outbound message to be processed and delivered
     */
    public void processMessage(OutNetMessage msg) {
        if (msg == null) {return;}
        if (isDummy()) { // testing
            GetBidsJob.fail(_context, msg);
            return;
        }
        GetBidsJob.getBids(_context, _manager, msg);
    }

    /**
     * <p>Whether the given peer is backlogged.
     *
     * @return true if we have messages queued for the peer, awaiting responses
     */
    @Override
    public boolean isBacklogged(Hash peer) {
        return _manager.isBacklogged(peer);
    }

    /**
     * <p>Whether the given peer is established.
     * @return true if the transport session to the peer is up
     */
    @Override
    public boolean isEstablished(Hash peer) {
        return _manager.isEstablished(peer);
    }

    /**
     * <p>Whether the peer's most recent connection was closed by the failsafe.
     *
     * @since 0.9.71+
     */
    public boolean wasFailsafeClosed(Hash peer, long withinMs) {
        return _manager.wasFailsafeClosed(peer, withinMs);
    }

    /**
     * <p>Established peers.
     *
     * @return a new list, may be modified
     * @since 0.9.34
     */
    public List<Hash> getEstablished() {
        return _manager.getEstablished();
    }

    /**
     * <p>Whether the given peer was recently unreachable.
     */
    @Override
    public boolean wasUnreachable(Hash peer) {
        return _manager.wasUnreachable(peer);
    }

    /**
     * <p>Whether we are currently connecting to the given peer.
     * @return true if a connection attempt to the peer is in progress
     */
    @Override
    public boolean isConnecting(Hash peer) {
        return _manager.isConnecting(peer);
    }

    /**
     * <p>The known IP address of the given peer.
     * @return the IP address
     */
    @Override
    public byte[] getIP(Hash peer) {
        return _manager.getIP(peer);
    }

    /**
     * <p>Tell the comm system that we may disconnect from this peer.
     * This is advisory only.
     *
     * @since 0.9.24
     */
    @Override
    public void mayDisconnect(Hash peer) {
        _manager.mayDisconnect(peer);
    }

    /**
     * <p>Tell the comm system to disconnect from this peer.
     *
     * @since 0.9.38
     */
    @Override
    public void forceDisconnect(Hash peer) {
        _manager.forceDisconnect(peer);
    }

    /**
     * <p>Force an immediate disconnect from the given peer with the given reason.
     */
    @Override
    public void forceDisconnect(Hash peer, String reason) {
        _manager.forceDisconnect(peer, reason);
    }

    /**
     * <p>The status of the communication system.
     *
     * @return most recent error messages, most recent first
     * @since 0.9.20
     */
    @Override
    public List<String> getMostRecentErrorMessages() {
        return _manager.getMostRecentErrorMessages();
    }

    /**
     * <p>The current network status.
     * @return the router reachability status
     * @since 0.9.20
     */
    @Override
    public Status getStatus() {
        if (!_netMonitorStatus)
            return Status.DISCONNECTED;
        Status rv = _manager.getReachabilityStatus();
        if (rv != Status.HOSED && _context.router().isHidden())
            return Status.OK;
        return rv;
    }

    /**
     * <p>
     * The localized status string from {@link #getStatus()}.toStatusString(), translated if available.
     * @return the localized status string
     * @since 0.9.45
     */
    @Override
    public String getLocalizedStatusString() {
        return Translate.getString(getStatus().toStatusString(), _context, ROUTER_BUNDLE_NAME);
    }

    /**
     * <p>Render the status of the transport manager to the console as HTML.
     * <p>
     * As of 0.9.31, only outputs UPnP status.
     * <p>
     * Warning - blocking, very slow, queries the active UPnP router,
     * will take many seconds if it has vanished.
     */
    @Override
    public void renderStatusHTML(Writer out, String urlBase, int sortFlags) throws IOException {
        _manager.renderStatusHTML(out, urlBase, sortFlags);
    }

    /**
     * <p>Transports in use.
     *
     * @return SortedMap of style to Transport (a copy)
     * @since 0.9.31
     */
    public SortedMap<String, Transport> getTransports() {
        return _manager.getTransports();
    }

     /**
      * <p>Create router addresses for all configured transport protocols.
      * <p>
      * This method generates RouterAddress objects for each
      * transport protocol based on current configuration and
      * network conditions. It handles address discovery,
      * validation, and format conversion.
      * <p>
      * <strong>Address Creation:</strong>
      * <ul>
      * <li>Iterates through all registered transports</li>
      * <li>Gets current addresses from each transport</li>
      * <li>Validates address format and consistency</li>
      * <li>Handles IPv4 and IPv6 address generation</li>
      * <li>Applies geographic and network filtering</li>
      * </ul>
      *
      * @return list of RouterAddress objects for all active transports,
      *         may be empty if no addresses available
      */
     @Override
     public List<RouterAddress> createAddresses() {
        List<RouterAddress> addresses = new ArrayList<>(_manager.getAddresses());
        if (addresses.size() > 1) {Collections.sort(addresses, new AddrComparator());}
        return addresses;
    }

    /**
     * <p>Arbitrary sort for consistency.
     * Note that the console UI has its own sorter.
     * @since 0.9.50
     */
    private static class AddrComparator implements Comparator<RouterAddress>, Serializable {
        /** <p>Orders router addresses by transport. */
        private AddrComparator() {}

        /**
         * <p>Compare two router addresses for consistent ordering.
         */
        @Override
        public int compare(RouterAddress l, RouterAddress r) {
            int rv = l.getCost() - r.getCost();
            if (rv != 0) {return rv;}
            int lh = l.hashCode();
            int rh = r.hashCode();
            if (lh > rh) {return 1;}
            if (lh < rh) {return -1;}
            return 0;
        }
    }

    /**
     * <p>UDP changed addresses, tell NTCP and restart
     * All the work moved to {@link net.i2p.router.transport.ntcp.NTCPTransport#externalAddressReceived}.
     * @param udpAddr may be null; or udpAddr's host/IP may be null
     */
    @Override
    public void notifyReplaceAddress(RouterAddress udpAddr) {
        byte[] ip = null;
        int port = 0;
        // Don't pass IP along if address has introducers
        // Tracked limitation: the direct UDP address is published even when
        // introducers are being published, which we probably shouldn't. See
        // UDPTransport.rebuildExternalAddress(boolean, boolean).
        if (udpAddr != null && udpAddr.getOption("itag0") == null) {
            ip = udpAddr.getIP();
            port = udpAddr.getPort();
        }
        if (port < 0) {
            Transport udp = _manager.getTransport(Transport.STYLE_SSU);
            if (udp != null) {port = udp.getRequestedPort();}
        }
        if (ip != null || port > 0) {
            _manager.externalAddressReceived(Transport.AddressSource.SOURCE_SSU, ip, port);
        } else {notifyRemoveAddress(udpAddr);}
    }

    /**
     * <p>Tell other transports our address changed.
     *
     * @param address may be null; or address's host/IP may be null
     * @since 0.9.20
     */
    @Override
    public void notifyRemoveAddress(RouterAddress address) {
        // just keep this simple for now, multiple v4 or v6 addresses not yet supported
        notifyRemoveAddress(address != null && TransportUtil.isIPv6(address));
    }

    /**
     * <p>Tell other transports our address changed.
     *
     * @since 0.9.20
     */
    @Override
    public void notifyRemoveAddress(boolean ipv6) {
        _manager.externalAddressRemoved(Transport.AddressSource.SOURCE_SSU, ipv6);
    }

    /**
     * <p>Exempt this router hash from any incoming throttles or rejections.
     *
     * @since 0.9.58
     */
    @Override
    public void exemptIncoming(Hash peer) {
        if (_manager.isEstablished(peer)) {return;}
        RouterInfo ri = _context.netDb().lookupRouterInfoLocally(peer);
        if (ri == null) {return;}
        Collection<RouterAddress> addrs = ri.getAddresses();
        ArraySet<String> ips = new ArraySet<>(addrs.size());
        for (RouterAddress addr : addrs) {
            String ip = addr.getHost();
            if (ip == null) {continue;}
            // Add IPv6 even if we don't have an address, not worth the check
            ips.add(Addresses.toCanonicalString(ip));
        }
        int sz = ips.size();
        if (sz > 0) {
            synchronized(_exemptIncoming) {
                for (int i = 0; i < sz; i++) {
                    _exemptIncoming.put(ips.get(i), DUMMY);
                }
            }
        }
    }

    /**
     * <p>Is this IP exempt from any incoming throttles or rejections.
     *
     * @param ip canonical string
     * @return whether exempt incoming
     * @since 0.9.58
     */
    @Override
    public boolean isExemptIncoming(String ip) {
        synchronized(_exemptIncoming) {
            return _exemptIncoming.containsKey(ip);
        }
    }

    /**
     * <p>Remove this IP from the exemptions.
     *
     * @param ip canonical string
     * @since 0.9.58
     */
    public void removeExemption(String ip) {
        synchronized(_exemptIncoming) {
            _exemptIncoming.remove(ip);
        }
    }

    /**
     * <p>Pluggable transports. Not for NTCP or SSU.
     * <p>
     * Do not call from transport constructor. Transport must be ready to be started.
     * <p>
     * Following transport methods will be called:
     * setListener()
     * externalAddressReceived() (zero or more times, one for each known address)
     * startListening();
     *
     * @since 0.9.16
     */
    @Override
    public void registerTransport(Transport t) {
        _manager.registerAndStart(t);
    }

    /**
     * <p>Pluggable transports. Not for NTCP or SSU.
     * <p>
     * Following transport methods will be called:
     * setListener(null)
     * stopListening();
     *
     * @since 0.9.16
     */
    @Override
    public void unregisterTransport(Transport t) {
        _manager.stopAndUnregister(t);
    }

    /**
     * <p>Factory for making X25519 key pairs.
     * @return the XDHE factory
     * @since 0.9.46
     */
    @Override
    public X25519KeyFactory getXDHFactory() {
        return _manager.getXDHFactory();
    }


    /**
     * <p>Router must call after netdb is initialized.
     * @since 0.9.41
     */
    @Override
    public void initGeoIP() {startGeoIP();}

    /**
     * <p>Router must call after netdb is initialized.
     * Starts the recurring country-lookup pipeline; the reverse-DNS cache
     * file is loaded once the GeoIP queue has had a chance to settle.
     * @since 0.9.41
     */
    private void startGeoIP() {
        _countryLookup.start();
        if (_rdns.enableReverseLookups()) {ReverseDnsLookup.readRDNSCacheFromFile();}
    }

    /**
     * <p>Country code for this router, from the GeoIP lookup.
     * @return two-letter lower-case country code or null
     * @since 0.8.11
     */
    @Override
    public String getOurCountry() {return _countryLookup.getOurCountry();}

    /**
     * <p>Are we in a strict country.
     * @return whether in strict country
     * @since 0.8.13
     */
    @Override
    public boolean isInStrictCountry() {return _countryLookup.isInStrictCountry();}

    /**
     * <p>Are they in a strict country.
     * @param peer hash of the peer to look up
     * @return whether in strict country
     * @since 0.9.16
     */
    @Override
    public boolean isInStrictCountry(Hash peer) {return _countryLookup.isInStrictCountry(peer);}

    /**
     * <p>Are they in a strict country.
     * @param ri RouterInfo of the peer, used for IP extraction
     * @return whether in strict country
     * @since 0.9.16
     */
    @Override
    public boolean isInStrictCountry(RouterInfo ri) {return _countryLookup.isInStrictCountry(ri);}

    /**
     * <p>Uses the transport IP first because that lookup is fast, then the IP from the netDb.
     * Not recommended for our local router hash, as we may not be either in the cache or netdb,
     * or may not be publishing an IP.
     * <p>
     * As of 0.9.32, works only for literal IPs, returns null for hostnames.
     *
     * @param peer not ourselves - use {@link #getOurCountry()} for that
     * @return two-letter lower-case country code or xx for non-banned peers, or null otherwise
     */
    @Override
    public String getCountry(Hash peer) {return _countryLookup.getCountry(peer);}

    /**
     * <p>The two-letter country code for an IP address string.
     * @param ip IP address string
     * @return two-letter country code or null if unknown
     */
    @Override
    public String getCountry(String ip) {return _countryLookup.getCountry(ip);}

    /**
     * <p>Full name for a country code.
     * @param c the two letter country code to resolve
     * @return full name or the code if unknown
     */
    @Override
    public String getCountryName(String c) {return _countryLookup.getCountryName(c);}

    /**
     * <p>Provides country code mappings.
     * @return Unmodifiable map of lower-case country codes to untranslated names
     * @since 0.9.53
     */
    @Override
    public Map<String, String> getCountries() {return _countryLookup.getCountries();}

    /**
     * <p>Queue all current destination for lookup.
     * For internal use only.
     * @param ip full 128 bit ip address
     */
    public void queueLookup(byte[] ip) {_countryLookup.queueLookup(ip);}

    /**
     * <p>Domain name from a reverse DNS hostname.
     * @param hostname the reverse DNS hostname, whose leading labels are
     * stripped down to the registrable domain
     * @return domain name only from reverse dns hostname lookups
     * @since 0.9.58+
     */
    public static String getDomain(String hostname) {return CountryLookup.getDomain(hostname);}

    /**
     * <p>Return first valid IP (v4 or v6) we find, any transport.
     * @param ri RouterInfo whose addresses are examined in order until one
     *           parses as a valid address
     * @return IP or null
     * @since 0.9.18
     */
    public static byte[] getValidIP(RouterInfo ri) {return CountryLookup.getValidIP(ri);}

    /**
     * <p>IP address compatible with our capabilities (IPv4/IPv6).
     * @param ri RouterInfo to get IP from
     * @return IP or null
     * @since 0.9.68+
     */
    public static byte[] getCompatibleIP(RouterInfo ri) {return CountryLookup.getCompatibleIP(ri);}

    /**
     * <p>Renders HTML for a peer with optional extended info.
     * Uses cached RouterInfo, country info, and reverse lookup cache.
     *
     * @param peer hash of the peer to render
     * @param extended Whether to show extended capabilities
     * @return HTML snippet representing peer
     * @since 0.9.71+
     */
    @Override
    public String renderPeerHTML(Hash peer, boolean extended) {return _peerHTML.renderPeerHTML(peer, extended);}

    /**
     * <p>Render the HTML flag image for the given peer.
     * @since 0.9.71+
     */
    @Override
    public String renderPeerFlag(Hash peer) {return _peerHTML.renderPeerFlag(peer);}

    /**
     * <p>Renders the peer's capability HTML block.
     * Caches data and removes unnecessary repeated computation.
     *
     * @param peer hash of the peer to render
     * @param inline If true, render inline without table wrapper
     * @return HTML snippet of peer capabilities
     * @since 0.9.71+
     */
    @Override
    public String renderPeerCaps(Hash peer, boolean inline) {return _peerHTML.renderPeerCaps(peer, inline);}

    /**
     * <p>Is everything disabled for testing?
     * @return true if the {@code i2np.disable} property is set
     * @since 0.8.13
     */
    @Override
    public boolean isDummy() {return _context.getBooleanProperty(PROP_DISABLED);}


    /** <p>Startup delay before the first status ping. */
    private static final int TIME_START_DELAY = 5*60*1000;
    /** <p>Interval between the status pings. */
    private static final int TIME_REPEAT_DELAY = 8*60*1000;

    /** <p>Start the backup timestamper. */
    private void startTimestamper() {
        new Timestamper().schedule(TIME_START_DELAY);
    }

    /**
     * <p>Update the clock offset based on the average of the peers.
     * This uses the default stratum which is lower than any reasonable
     * NTP source, so it will be ignored unless NTP is broken.
     * @since 0.7.12
     */
    private class Timestamper extends SimpleTimer2.TimedEvent {
        /**
         * <p>Create the clock-skew updater, scheduled to repeat.
         */
        public Timestamper() { super(_context.simpleTimer2()); }
        /**
         * <p>Run the scheduled task.
         */
        @Override
        public void timeReached() {
             // use the same % as in RouterClock so that check will never fail
             // This is their our offset w.r.t. them...
             long peerOffset = getFramedAveragePeerClockSkew(10);
             if (peerOffset == 0) {return;}
             long currentOffset = _context.clock().getOffset();
             // ... so we subtract it to get in sync with them
             long newOffset = currentOffset - peerOffset;
             _context.clock().setOffset(newOffset);
             schedule(TIME_REPEAT_DELAY);
        }
    }

    /** <p>Start the network monitor. */
    private void startNetMonitor() {new NetMonitor();}

    /**
     * <p>Simple check to see if we have a network connection.
     * @since 0.9.4
     */
    private class NetMonitor extends SimpleTimer2.TimedEvent {
        /** <p>Short delay before a status check. */
        private static final long SHORT_DELAY = 15*1000L;
        /** <p>Long delay before a status check. */
        private static final long LONG_DELAY = 90*1000L;

        /**
         * <p>Create the connectivity poller, firing immediately.
         */
        public NetMonitor() {super(_context.simpleTimer2(), 0);}

        /**
         * <p>Run the scheduled task.
         */
        @Override
        public void timeReached() {
            Set<AddressType> addrs = Addresses.getConnectedAddressTypes();
            boolean good = addrs.contains(AddressType.IPV4) || addrs.contains(AddressType.IPV6);
             if (_netMonitorStatus != good) {
                 if (good) {_log.logAlways(Log.INFO, "Network reconnected");}
                 else {_log.error("Network disconnected");}
                 _context.router().eventLog().addEvent(EventLog.NETWORK, good ? "connected" : "disconnected");
                 _netMonitorStatus = good;
                 if (good) {
                     _manager.initializeAddress(); // Check local addresses
                     _manager.transportAddressChanged(); // fire UPnP
                 }
             }
             reschedule(good ? LONG_DELAY : SHORT_DELAY);
        }
    }
}

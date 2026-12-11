package net.i2p.router.transport;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.IOException;
import java.io.Writer;
import java.util.List;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.OutNetMessage;

/**
 * <p>Core interface for I2P transport protocols.
 * <p>
 * This interface defines the contract for all transport implementations
 * that enable I2P routers to communicate with each other. Transports
 * handle message sending, receiving, peer management, and network
 * address configuration.
 * <p>
 * <strong>Transport Types:</strong>
 * <ul>
 * <li>NTCP - Stream-based TCP transport with encryption</li>
 * <li>UDP - Datagram-based transport with reliability</li>
 * <li>SSU - Sessionless UDP for introduction</li>
 * </ul>
 * <p>
 * <strong>Implementation Requirements:</strong>
 * <ul>
 * <li>Implement all interface methods for proper functionality</li>
 * <li>Handle both IPv4 and IPv6 addressing</li>
 * <li>Support concurrent message sending and receiving</li>
 * <li>Provide proper error handling and logging</li>
 * <li>Integrate with {@link TransportManager} lifecycle</li>
 * </ul>
 * <p>
 * <strong>Plugin Development:</strong>
 * To implement a new transport plugin:
 * <ol>
 * <li>Implement this interface and required base classes</li>
 * <li>Add transport to {@link net.i2p.router.transport.TransportManager#startListening}</li>
 * <li>Ensure proper configuration and discovery</li>
 * <li>Test with existing I2P network compatibility</li>
 * </ol>
 * <p>
 * <strong>Note:</strong> API is subject to change. Please contact the
 * I2P development team if you're writing a new transport or
 * transport plugin to ensure compatibility and guidance.
 * <p>
 * The style and config-key constants are the single source of truth;
 * the concrete transports keep legacy aliases for them (e.g.
 * NTCPTransport.STYLE == Transport.STYLE_NTCP).
 */
public interface Transport {

    /**
     * <p>Style identifier for the NTCP transport, used in {@link RouterAddress} style tags,
     * transport map keys, and style comparisons.
     */
    public static final String STYLE_NTCP = "NTCP";
    /**
     * <p>Style identifier for the NTCP2 protocol variant of the NTCP transport.
     */
    public static final String STYLE_NTCP2 = "NTCP2";
    /**
     * <p>Style identifier for the SSU transport, used in RouterAddress style tags,
     * transport map keys, and style comparisons.
     */
    public static final String STYLE_SSU = "SSU";
    /**
     * <p>Style identifier for the SSU2 protocol variant of the SSU transport.
     */
    public static final String STYLE_SSU2 = "SSU2";
    /**
     * <p>Config key for the port the NTCP transport listens for inbound connections on.
     */
    public static final String PROP_I2NP_NTCP_PORT = "i2np.ntcp.port";
    /**
     * <p>Config key controlling whether NTCP may auto-update its advertised port
     * based on peer feedback.
     */
    public static final String PROP_I2NP_NTCP_AUTO_PORT = "i2np.ntcp.autoport";
    /**
     * <p>Config key controlling whether NTCP may auto-update its advertised IP
     * based on peer feedback.
     */
    public static final String PROP_I2NP_NTCP_AUTO_IP = "i2np.ntcp.autoip";
    /**
     * <p>Config key for an explicitly configured hostname the NTCP transport advertises.
     * The SSU equivalent is {@link #PROP_EXTERNAL_HOST}.
     */
    public static final String PROP_I2NP_NTCP_HOSTNAME = "i2np.ntcp.hostname";
    /**
     * <p>Config key for the NTCP2 static private key.
     */
    public static final String PROP_NTCP2_SP = "i2np.ntcp2.sp";
    /**
     * <p>Config key for the NTCP2 static IV.
     */
    public static final String PROP_NTCP2_IV = "i2np.ntcp2.iv";
    /**
     * <p>Config key for the SSU2 static private key.
     */
    public static final String PROP_SSU2_SP = "i2np.ssu2.sp";
    /**
     * <p>Config key for the SSU2 static IV.
     */
    public static final String PROP_SSU2_IKEY = "i2np.ssu2.ikey";
    /**
     * <p>Config key for the SSU internal port, the port the SSU transport binds.
     */
    public static final String PROP_INTERNAL_PORT = "i2np.udp.internalPort";
    /**
     * <p>Config key to force advertising a fixed external IP address.
     */
    public static final String PROP_EXTERNAL_HOST = "i2np.udp.host";
    /**
     * <p>Config key to force advertising a fixed external port.
     */
    public static final String PROP_EXTERNAL_PORT = "i2np.udp.port";
    /**
     * <p>Config key to keep the SSU advertised port fixed regardless of peer feedback.
     */
    public static final String PROP_FIXED_PORT = "i2np.udp.fixedPort";
    /**
     * <p>Config key naming the allowed sources of address updates, e.g. "local,upnp,ssu".
     */
    public static final String PROP_SOURCES = "i2np.udp.addressSources";
    /**
     * <p>Default value of {@link #PROP_SOURCES}: the local interface, UPnP, and
     * SSU-learned addresses.
     */
    public static final String DEFAULT_SOURCES = AddressSource.SOURCE_INTERFACE.toConfigString() + ',' +
                                                 AddressSource.SOURCE_UPNP.toConfigString() + ',' +
                                                 AddressSource.SOURCE_SSU.toConfigString();
    /**
     * <p>Config key remembering the last IPv4 address so IP changes can be detected
     * across restarts.
     */
    public static final String PROP_IP = "i2np.lastIP";
    /**
     * <p>Config key enabling laptop power-saving mode, which reduces connection activity.
     */
    public static final String PROP_LAPTOP_MODE = "i2np.laptopMode";
    /**
     * <p>Config key remembering the last IPv6 address.
     * @since 0.9.43
     */
    public static final String PROP_IPV6 = "i2np.lastIPv6";
    /**
     * <p>Config key to require SSU introducers regardless of our reachability status.
     */
    public static final String PROP_FORCE_INTRODUCERS = "i2np.udp.forceIntroducers";

    /**
     * <p>Request to send a message to the specified router.
     * <p>
     * This method allows the transport to evaluate whether it can
     * and wants to send a message to the target router. The transport
     * may decline based on current load, peer reputation, or
     * transport-specific constraints.
     *
     * @param toAddress the target router's contact information
     * @param dataSize size of message payload, assumes full 16-byte header,
     *                 transports should adjust as necessary for their overhead
     * @return a TransportBid containing send details, or null if unwilling to send
     */
    public TransportBid bid(RouterInfo toAddress, int dataSize);

    /**
     * <p>Asynchronously send a message to the specified peer.
     * <p>
     * This method handles the actual message transmission. If the send
     * operation succeeds, it queues up any follow-up jobs defined in
     * msg.getOnSendJob() and registers them with {@link OutboundMessageRegistry}
     * (if the message has a reply selector). If the send fails,
     * it queues up any failure handling jobs from msg.getOnFailedSendJob().
     * <p>
     * The method should return immediately and perform the actual sending
     * asynchronously to avoid blocking the calling thread.
     *
     * @param msg the message to send, containing destination, payload, and callbacks
     */
    public void send(OutNetMessage msg);

    /**
     * <p>The transport's own measured round trip time to a peer.
     * <p>This is the direct link cost of reaching the peer, which is what
     * first-hop selection needs. It is deliberately distinct from
     * {@code PeerProfile.getTunnelTestTimeAverage()}, which is the round trip
     * through an entire multi-hop tunnel and is not a valid measure of one hop.
     * <p>Implementations that do not track latency return 0, which callers
     * must read as <em>unknown</em> rather than as zero latency. Unknown is
     * never treated as slow.
     *
     * @param peer the peer to measure
     * @return the estimated round trip time in ms, or 0 if not measured
     * @since 0.9.71+
     */
    default int getEstimatedRTT(Hash peer) {return 0;}

    /**
     * <p>When {@link #getEstimatedRTT(Hash)} last measured this peer, on the router
     * clock.
     * <p>A transport that measures once per session and then holds the number -
     * NTCP2, whose only round trip is its handshake - returns the handshake time,
     * not the present. Reporting {@code now} instead would let a reading hours
     * old pass as fresh and keep resetting the profile's staleness window, which
     * is what stops it from ever expiring.
     * <p>A transport whose reading is refreshed by ongoing traffic, such as SSU2
     * on acknowledgement, has nothing to report: the value it returns is current
     * by construction, and it returns {@link #RTT_TIME_CURRENT}.
     *
     * @param peer the peer to look up
     * @return the timestamp of the measurement in ms, {@link #RTT_TIME_CURRENT}
     *         when the reading is always current, or {@link #RTT_TIME_UNKNOWN}
     *         when the transport does not track one
     * @since 0.9.71+
     */
    default long getEstimatedRTTTime(Hash peer) {return RTT_TIME_UNKNOWN;}

    /**
     * <p>Sentinel for {@link #getEstimatedRTTTime(Hash)} meaning the transport's
     * reading is refreshed by live traffic and is never out of date.
     *
     * @since 0.9.71+
     */
    long RTT_TIME_CURRENT = -1L;

    /**
     * <p>Sentinel for {@link #getEstimatedRTTTime(Hash)} meaning the transport does
     * not record when it measured. Callers must then treat the reading as
     * current, which preserves the pre-existing behaviour.
     *
     * @since 0.9.71+
     */
    long RTT_TIME_UNKNOWN = -2L;

    /** <p>Start accepting connections. */
    public void startListening();
    /** <p>Stop accepting connections. */
    public void stopListening();

    /**
     * <p>All addresses this transport is currently listening on.
     * <p>
     * This method returns the complete list of RouterAddress objects
     * representing all network endpoints (both IPv4 and IPv6) that
     * this transport is actively listening for connections on.
     * <p>
     * This method replaces the older {@link #getCurrentAddress} method
     * to support multiple addresses per transport.
     *
     * @return list of all currently listening addresses, never null
     */
    public List<RouterAddress> getCurrentAddresses();

    /**
     * <p>The first currently listening address of specified IP version.
     * <p>
     * This method returns the first RouterAddress matching the requested
     * IP version from the list of current addresses. This is useful
     * when a specific address type is needed rather than all addresses.
     * <p>
     * Note: An address without a host component is considered IPv4.
     * This method replaces the older getCurrentAddress() method.
     *
     * @param ipv6 true to return IPv6 address only; false to return IPv4 address only
     * @return first matching address for the specified IP version, or null if no such address exists
     * @since 0.9.50 lifted from {@link TransportImpl} for interface consistency
     */
    public RouterAddress getCurrentAddress(boolean ipv6);

    /**
     * <p>Do we have any current address?
     * @return whether current address is present
     */
    public boolean hasCurrentAddress();

    /**
     * <p>Request transport to update its addresses based on current conditions.
     * <p>
     * This method asks the transport to re-evaluate its current
     * network configuration and update its advertised addresses accordingly.
     * The transport should consider:
     * <ul>
     * <li>Current network interface status</li>
     * <li>UPnP discovery results</li>
     * <li>Configuration file settings</li>
     * <li>Firewall and NAT constraints</li>
     * </ul>
     *
     * @return updated list of all addresses the transport is now advertising, never null
     */
    public List<RouterAddress> updateAddress();

    /**
     * <p>Source of transport address configuration.
     */
    public enum AddressSource {
        /** <p>Address from a UPnP port mapping. */
        SOURCE_UPNP("upnp", "UPnP"),
        /** <p>Address of a local interface. */
        SOURCE_INTERFACE("local", "local interface"),
        /** <p>Address port from the configured settings, not from discovery. */
        SOURCE_CONFIG("config", "config"),
        /** <p>Address from the SSU transport. */
        SOURCE_SSU("ssu", "SSU");

        /** <p>Name written for this source in the transport's config. */
        private final String cfgstr;

        /** <p>What this source is called in a log message or a console page. */
        private final String display;

        /**
         * <p>Names a source by its configuration string.
         *
         * @param cfgstr the configuration string
         */
        AddressSource(String cfgstr) {
            this(cfgstr, cfgstr);
        }

        /**
         * <p>Names a source by its configuration string and the words a reader sees.
         *
         * @param cfgstr the configuration string
         * @param display the words for a log message, never null
         */
        AddressSource(String cfgstr, String display) {
            this.cfgstr = cfgstr;
            this.display = display;
        }

    /**
     * <p>Config string for this address source.
     *
     * @return config string
     */
    public String toConfigString() {
            return cfgstr;
        }

        /**
         * <p>This source in words, for a log message. The enum constant's own name
         * ({@code SOURCE_SSU}) is not what a reader skimming the log needs, and
         * the config string is lower case and ambiguous beside other values on
         * the same line.
         *
         * @return the words, never null
         * @since 0.9.72+
         */
        public String display() {
            return display;
        }
    }

    /**
     * <p>Notify transport of an external address change event.
     * <p>
     * This method informs the transport that its external address has
     * changed due to various sources like UPnP discovery, interface
     * changes, or configuration updates. The transport should evaluate
     * whether to accept this change based on the source and current state.
     * <p>
     * <strong>Call Conditions:</strong>
     * <ul>
     * <li>Should NOT be called if IP didn't change from source's perspective</li>
     * <li>Should NOT be called for local/private addresses</li>
     * <li>May be called multiple times (once for IPv4, once for IPv6)</li>
     * <li>Transport should validate source before accepting</li>
     * </ul>
     * <p>
     * <strong>Timing:</strong>
     * Can be called before {@link #startListening()} to set initial address,
     * or after transport is already running.
     *
     * @param source the address source reporting the newly seen address
     * @param ip the new external IP address (IPv4 or IPv6), may be null to indicate IPv4 failure or port-only change
     * @param port the new external port number, 0 if unknown or unchanged
     */
    public void externalAddressReceived(AddressSource source, byte[] ip, int port);

    /**
     * <p>Notify a transport of an external address change.
     * This may be from a local interface, UPnP, a config change, etc.
     * This should not be called if the ip didn't change
     * (from that source's point of view), or is a local address.
     * May be called multiple times for IPv4 or IPv6.
     * The transport should also do its own checking on whether to accept
     * notifications from this source.
     * <p>
     * This can be called after the transport is running.
     * @param source the address source whose address has gone away
     * @param ipv6 true for IPv6, false for IPv4
     * @since 0.9.20
     */
    public void externalAddressRemoved(AddressSource source, boolean ipv6);

    /**
     * <p>Notify a transport of the results of trying to forward a port.
     *
     * @param ip may be null
     * @param port the internal port
     * @param externalPort the external port, which for now should always be the same as
     *                     the internal port if the forwarding was successful.
     * @param success true if the router managed to establish the mapping
     * @param reason the text describing the outcome, for the console and the logs
     */
    public void forwardPortStatus(byte[] ip, int port, int externalPort, boolean success, String reason);

    /**
     * <p>The internal port that the transport wants forwarded via UPnP.
     * <p>
     * This method returns the preferred internal port that the
     * transport would like to have mapped to an external port through
     * UPnP port forwarding. This is different from the actual
     * listening port because UPnP may map a different external port.
     * <p>
     * <strong>Note:</strong>
     * This cannot be determined from getCurrentAddress() because:
     * <ul>
     * <li>Transport must open the port before publishing address</li>
     * <li>UPnP may map different external port</li>
     * <li>External port is what gets advertised, not internal</li>
     * </ul>
     *
     * @return preferred internal port for UPnP forwarding, -1 for no preference, or 0 for any port
     */
    public int getRequestedPort();

    /**
     * <p>The event listener for transport-related notifications.
     * <p>
     * The listener will be notified of various transport events
     * such as message availability, peer status changes, and
     * transport state changes. Only one listener can be active
     * at a time.
     *
     * @param listener the event listener to receive transport notifications
     */
    public void setListener(TransportEventListener listener);

    /**
     * <p>The unique style identifier for this transport.
     * <p>
     * This method returns a string that uniquely identifies the
     * transport type (e.g., "NTCP", "UDP", "SSU"). This
     * is used for configuration, logging, and transport selection.
     *
     * @return unique transport style identifier
     */
    public String getStyle();

    /**
     * <p>The list of peers this transport has established connections with.
     * <p>
     * This method returns the current set of peer hashes that
     * have successfully completed connection establishment. These are
     * peers that the transport can actively communicate with.
     * <p>
     * <strong>Note:</strong> The returned list may or may not be
     * modifiable depending on implementation. Callers should not
     * modify the returned list directly.
     *
     * @return list of established peer hashes, may be unmodifiable
     * @since 0.9.34
     */
    public List<Hash> getEstablished();

    /**
     * <p>Number of peers.
     *
     * @return the number of peers this transport knows of, established or not
     */
    public int countPeers();
    /**
     * <p>Number of active peers.
     *
     * @return active peer count
     */
    public int countActivePeers();
    /**
     * <p>Number of active send peers.
     *
     * @return active send peer count
     */
    public int countActiveSendPeers();

    /**
     * <p>Detailed peer count statistics by IP version and direction.
     * <p>
     * This method returns an array containing peer counts broken
     * down by IP version and connection direction. This provides
     * detailed visibility into transport usage patterns and
     * network composition.
     * <p>
     * <strong>Array Format:</strong>
     * <ul>
     * <li>Version 1 (8 bytes): IPv4 inbound/outbound counts</li>
     * <li>Version 2 (8 bytes): IPv4 inbound/outbound, IPv6 inbound/outbound counts</li>
     * </ul>
     *
     * @return 8-byte array with peer counts:
     *         version 1: [ipv4_in, ipv4_out, ipv6_in, ipv6_out, 0, 0, 0, 0]
     *         version 2: [ipv4_in, ipv4_out, ipv6_in, ipv6_out, 0, 0, 0, 0]
     * @since 0.9.57
     */
    public int[] getPeerCounts();

    /**
     * <p>Whether capacity is available for a message.
     * @return true if capacity available
     */
    public boolean haveCapacity();
    /**
     * <p>Whether capacity is available for the given percentage.
     * @param pct percent 0-100
     * @return true if capacity available
     */
    public boolean haveCapacity(int pct);

    /**
     * <p>The list of clock skew measurements from peer communications.
     * <p>
     * This method returns a list of measured clock differences
     * (in milliseconds) between this router and various peers.
     * Clock skew is important for network time synchronization
     * and can affect message validation and routing.
     * <p>
     * <strong>Historical Note:</strong> This method previously
     * returned a Vector, now returns a List as of 0.9.46.
     *
     * @return list of clock skew measurements in milliseconds,
     *         may be empty if no measurements available
     */
    public List<Long> getClockSkews();

    /**
     * <p>The most recent error messages.
     * @return copy of the list of recent human-readable error strings
     */
    public List<String> getMostRecentErrorMessages();

    /**
     * <p>Render the transport status HTML to the given writer.
     * @param out writer the status HTML is rendered into
     * @param urlBase base URL for the links embedded in the HTML
     * @param sortFlags flags controlling sorting and display options
     * @throws IOException if the status HTML cannot be written to the writer
     */
    public void renderStatusHTML(Writer out, String urlBase, int sortFlags) throws IOException;

    /**
     * <p>The current reachability status of this transport.
     * <p>
     * This method returns the transport's ability to establish
     * and maintain connections with other peers. The status indicates
     * whether the transport can successfully communicate through
     * firewalls, NAT, and network restrictions.
     * <p>
     * <strong>Historical Note:</strong> This method previously
     * returned a short value, now returns a Status enum as of 0.9.20.
     *
     * @return current reachability status indicating transport's network accessibility
     */
    public Status getReachabilityStatus();

    /**
     * <p>The current IPv6 configuration.
     * @return IPv6 config
     */
    public TransportUtil.IPv6Config getIPv6Config();

    /**
     * <p>Whether force-firewalled for IPv4.
     * @return true if force-firewalled for IPv4
     */
    public boolean isIPv4Firewalled();

    /**
     * <p>Whether force-firewalled for IPv6.
     * @return true if force-firewalled for IPv6
     */
    public boolean isIPv6Firewalled();

    /**
     * <p>Whether the given peer is backlogged.
     * @param peer hash of the peer to check
     * @return true if backlogged
     */
    public boolean isBacklogged(Hash peer);

    /**
     * <p>Check if peer was unreachable on last outbound attempt.
     * <p>
     * This method determines whether the last attempt to contact
     * the specified peer failed due to reachability issues.
     * This is specifically for outbound connection attempts only.
     * <p>
     * <strong>Important Notes:</strong>
     * <ul>
     * <li>This is NOT reset if the peer contacts us successfully</li>
     * <li>Status persists until peer is contacted or expires</li>
     * <li>Used for connection retry decisions</li>
     * <li>Different from {@link #isUnreachable} which checks current state</li>
     * </ul>
     *
     * @param peer hash of the peer to check reachability for
     * @return true if peer was unreachable on last outbound attempt
     */
    public boolean wasUnreachable(Hash peer);

    /**
     * <p>Whether the given peer is unreachable.
     * @param peer hash of the peer to check
     * @return true if unreachable
     */
    public boolean isUnreachable(Hash peer);
    /**
     * <p>Whether the given peer is established.
     * @param peer hash of the peer to check
     * @return true if established
     */
    public boolean isEstablished(Hash peer);

    /**
     * <p>Whether this transport closed a session to the given peer for idleness within
     * the given window.
     * <p>True means this router declined to keep talking to the peer, which is not
     * the same as the peer having gone away. Transports without a notion of closing
     * idle sessions return false, and callers must read that as "no information"
     * rather than as evidence about the peer.
     *
     * @param peer the peer to ask about, non-null
     * @param withinMs how far back counts as recent in ms; non-positive means
     *                 nothing is recent
     * @return true when this transport closed a session to the peer that recently
     * @since 0.9.71+
     */
    public boolean wasFailsafeClosed(Hash peer, long withinMs);

    /**
     * <p>Check if a connection attempt is in progress for the given peer.
     * <p>
     * This method returns true when the transport has accepted a message
     * for this peer and initiated a connection handshake, but the
     * handshake has not yet completed. Unlike {@link #isEstablished}, which
     * only returns true for fully-connected peers, this method detects
     * connections that are still being set up.
     * <p>
     * Used by the tunnel build system to distinguish between peers that
     * are genuinely unreachable vs. peers that just need more time for
     * the initial NTCP2/SSU2 handshake.
     *
     * @param peer hash of the peer to check
     * @return true if a connection attempt is in progress
     * @since 0.9.62
     */
    public boolean isConnecting(Hash peer);

    /**
     * <p>Suggest that transport may disconnect from specified peer.
     * <p>
     * This method provides an advisory recommendation that the
     * transport should consider disconnecting from the specified peer.
     * The transport may choose to ignore this suggestion based on
     * its own criteria and current state.
     * <p>
     * <strong>Advisory Nature:</strong>
     * <ul>
     * <li>Transport is not required to disconnect</li>
     * <li>Used for peer management and load balancing</li>
     * <li>May be called by router or other components</li>
     * <li>Transport should evaluate based on its own state</li>
     * </ul>
     *
     * @param peer hash of the peer that may be disconnected
     * @since 0.9.24
     */
    public void mayDisconnect(Hash peer);

    /**
     * <p>Force immediate disconnection from specified peer.
     * <p>
     * This method commands the transport to immediately terminate
     * the connection to the specified peer. Unlike {@link #mayDisconnect},
     * this is not advisory - the transport must comply and
     * disconnect as soon as possible.
     * <p>
     * <strong>Use Cases:</strong>
     * <ul>
     * <li>Peer misbehavior or protocol violations</li>
     * <li>Router shutdown or transport shutdown</li>
     * <li>Network topology changes requiring disconnection</li>
     * <li>Administrative or manual disconnection requests</li>
     * </ul>
     *
     * @param peer hash of the peer to forcefully disconnect from
     * @since 0.9.38
     */
    public void forceDisconnect(Hash peer);

    /**
     * <p>Forcefully disconnect from a peer with a reason for logging.
     *
     * @param peer hash of the peer to forcefully disconnect from
     * @param reason reason for disconnection (for logging)
     */
    public void forceDisconnect(Hash peer, String reason);
}

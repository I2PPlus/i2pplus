package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.IOException;
import java.io.Writer;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import net.i2p.I2PAppContext;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.transport.Transport;
import net.i2p.router.transport.crypto.X25519KeyFactory;
import net.i2p.util.Translate;

/**
 * <p>
 * Manages peer communication subsystem including transport protocols, connection handling, and network address management for router-to-router messaging.
 */
public abstract class CommSystemFacade implements Service {

    /**
     * <p>Bundle holding the translatable messages this subsystem logs.
     * @since 0.9.45
     */
    protected static final String ROUTER_BUNDLE_NAME = "net.i2p.router.util.messages";
    /** <p>Not instantiable; a RouterContext subclass supplies the implementation. */
    protected CommSystemFacade() {}

    /**
     * <p>Queue an outbound message for delivery through the appropriate transport.
     *
     * @param msg the message to send
     */
    public abstract void processMessage(OutNetMessage msg);

    /**
     * <p>Render the transport status section of the router console page.
     *
     * @param out receives the HTML for this transport's status section
     * @param urlBase base URL for links, may be null
     * @param sortFlags flags controlling sort order
     * @throws IOException on write error
     */
    public void renderStatusHTML(Writer out, String urlBase, int sortFlags) throws IOException { }
    /**
     * <p>Render the transport status section of the router console page with default flags.
     *
     * @param out receives the HTML for this transport's status section
     * @throws IOException on write error
     */
    public void renderStatusHTML(Writer out) throws IOException { renderStatusHTML(out, null, 0); }

    /**
     * <p>Create the list of RouterAddress structures based on the router's config.
     *
     * @return the published addresses, empty when none are configured
     */
    public List<RouterAddress> createAddresses() { return Collections.emptyList(); }

    /**
     * <p>How many peers are we currently connected to, that we have
     * sent a message to or received a message from in the last five minutes.
     *
     * @return the number of active peers
     */
    public abstract int countActivePeers();

    /**
     * <p>How many peers we have sent a message to in the last minute.
     * <p>Narrower than {@link #countActivePeers} in both respects that matter: send
     * only, and a one-minute window rather than the transport's active window. The
     * pair answers different questions - how many peers we can reach against how many
     * we are actually driving traffic to right now.
     *
     * @return the number of peers sent to in the last minute
     * @since 0.9.71+
     */
    public abstract int countActiveSendPeers();

    /**
     * <p>Report whether inbound bandwidth has capacity for the given percentage load.
     *
     * @param pct percentage of bandwidth currently in use
     * @return true if capacity is available
     */
    public boolean haveInboundCapacity(int pct) { return true; }
    /**
     * <p>Report whether outbound bandwidth has capacity for the given percentage load.
     *
     * @param pct percentage of bandwidth currently in use
     * @return true if capacity is available
     */
    public boolean haveOutboundCapacity(int pct) { return true; }
    /**
     * <p>Report whether outbound bandwidth is operating well below its limit.
     *
     * @return true if high outbound capacity is available
     */
    public boolean haveHighOutboundCapacity() { return true; }
    /**
     * <p>Retrieve recent transport-related error messages for display in the console.
     *
     * @return list of error message strings, non-null
     */
    public List<String> getMostRecentErrorMessages() { return Collections.emptyList(); }

    /**
     * <p>Median clock skew of connected peers in seconds, or null if we cannot answer.
     * CommSystemFacadeImpl overrides this.
     * @return the median peer clock skew
     */
    public Long getMedianPeerClockSkew() { return null; }

    /**
     * <p>
     * Return framed average clock skew of connected peers in seconds, or null if we cannot answer.
     * CommSystemFacadeImpl overrides this.
     *
     * @param percentToInclude percentage of peers to include in the frame
     * @return average skew in seconds
     */
    public long getFramedAveragePeerClockSkew(int percentToInclude) { return 0; }

    /**
     * <p>Determine under what conditions we are remotely reachable.
     *
     * @return the reachability {@link Status}, {@link Status#OK} unless an
     *         implementation overrides this
     * @since 0.9.20
     */
    public Status getStatus() { return Status.OK; }

    /**
     * <p>Localized reachability status string.
     *
     * @return the localized status string
     * @since 0.9.45
     */
    public String getLocalizedStatusString() {
        return getStatus().toStatusString();
    }

    /**
     * <p>Check whether the given peer has excessive pending outbound messages.
     *
     * @param peer the router to test, identified by its router identity hash
     * @return true if the peer is backlogged
     */
    public boolean isBacklogged(Hash peer) { return false; }
    /**
     * <p>Check whether the given peer was recently unreachable.
     *
     * @param peer the router to test, identified by its router identity hash
     * @return true if the peer was unreachable
     */
    public boolean wasUnreachable(Hash peer) { return false; }
    /**
     * <p>Check whether a transport connection exists with the given peer.
     *
     * @param peer the router to test, identified by its router identity hash
     * @return true if a connection is established
     */
    public abstract boolean isEstablished(Hash peer);

    /**
     * <p>Whether any transport closed a session to the given peer for idleness within
     * the given window.
     *
     * <p>True means this router declined to keep talking to the peer, which is the
     * opposite of the peer having gone away. Callers attribute a later loss of
     * connectivity with it, and must treat a false as "no information" rather than
     * as evidence the peer is at fault: only a transport that remembers the close
     * can answer, and an answer of false covers never-established, still-open, and
     * closed-for-other-reasons alike.
     *
     * @param peer the peer to ask about, non-null
     * @param withinMs how far back counts as recent in ms; non-positive means
     *                 nothing is recent
     * @return true when some transport closed a session to the peer that recently
     * @since 0.9.71+
     */
    public abstract boolean wasFailsafeClosed(Hash peer, long withinMs);

    /**
     * <p>Check if any transport has a connection attempt in progress
     * for the given peer (handshake started but not yet complete).
     *
     * @param peer hash of the peer to check
     * @return true if at least one transport is currently establishing
     * @since 0.9.62
     */
    public boolean isConnecting(Hash peer) { return false; }
    /**
     * <p>Get the IP address associated with the given destination.
     *
     * @param dest the destination hash to resolve; no entry means null is returned
     * @return IP address bytes or null if unknown
     */
    public byte[] getIP(Hash dest) { return null; }
    /**
     * <p>Queue a reverse-DNS lookup for the given IP address.
     *
     * @param ip IP address bytes to look up
     */
    public void queueLookup(byte[] ip) {}

    /**
     * <p>Tell the comm system that we may disconnect from this peer.
     * This is advisory only.
     *
     * @param peer the peer we may drop
     * @since 0.9.24
     */
    public void mayDisconnect(Hash peer) {}

    /**
     * <p>Tell the comm system to disconnect from this peer.
     *
     * @param peer the peer to disconnect from
     * @since 0.9.38
     */
    public void forceDisconnect(Hash peer) {}

    /**
     * <p>Tell the comm system to disconnect from this peer with a reason.
     *
     * @param peer the router to disconnect from, identified by its router identity hash
     * @param reason reason for disconnection (for logging), may be null
     * @since 0.9.38
     */
    public void forceDisconnect(Hash peer, String reason) {}

    /**
     * <p>Our two-letter country code determined from our external IP.
     *
     * @return the our country
     * @since 0.8.11
     */
    public String getOurCountry() { return null; }

    /**
     * <p>Whether country blocking is enabled at all.
     *
     * @return whether in strict country
     * @since 0.8.13
     */
    public boolean isInStrictCountry() { return false; }

    /**
     * <p>Whether the given peer's country is blocked.
     *
     * @param peer peer to check
     * @return whether in strict country
     * @since 0.9.16
     */
    public boolean isInStrictCountry(Hash peer) { return false; }

    /**
     * <p>Whether the given router's country is blocked.
     *
     * @param ri router info to check
     * @return whether in strict country
     * @since 0.9.16
     */
    public boolean isInStrictCountry(RouterInfo ri) { return false; }

    /**
     * <p>Get the two-letter country code for the given peer's IP address.
     *
     * @param peer the router whose current IP address is looked up
     * @return two-letter country code or null if unknown
     */
    public String getCountry(Hash peer) { return null; }
    /**
     * <p>Get the two-letter country code for the given IP address.
     *
     * @param ip the IP address to look up
     * @return two-letter country code or null if unknown
     */
    public String getCountry(String ip) { return null; }
    /**
     * <p>Resolve a two-letter country code to its full country name.
     *
     * @param code two-letter country code
     * @return country name, or the code itself if unknown
     */
    public String getCountryName(String code) { return code; }

    /**
     * <p>The map of all country codes.
     *
     * @return Map of two-letter lower case code to untranslated country name, unmodifiable
     * @since 0.9.53
     */
    public Map<String, String> getCountries() {
        return Collections.emptyMap();
    }

    /**
     * <p>Render an HTML snippet identifying the given peer, optionally with extended details.
     *
     * @param peer the router to describe, identified by its router identity hash
     * @param extended if true include extended information
     * @return HTML string
     */
    public String renderPeerHTML(Hash peer, boolean extended) {
        return peer.toBase64().substring(0, 4);
    }

    /**
     * <p>Render the country flag for the given peer as HTML.
     *
     * @param peer the router whose country is shown, identified by its router identity hash
     * @return HTML string for the flag
     */
    public String renderPeerFlag(Hash peer) {
        return peer.toBase64().substring(0, 4);
    }

    /**
     * <p>Render the peer's capabilities as HTML, optionally inline.
     *
     * @param peer the router whose capabilities are shown, identified by its router identity hash
     * @param inline if true render inline
     * @return HTML string
     */
    public String renderPeerCaps(Hash peer, boolean inline) {
        return peer.toBase64().substring(0, 4);
    }

    /**
     * <p>Look up the canonical hostname for the given IP, blocking on DNS if necessary.
     *
     * @param ipAddress the IP address to look up
     * @return hostname, or the IP itself if not resolvable
     */
    public synchronized String getCanonicalHostName(String ipAddress) {
        return ipAddress;
    }

    /**
     * <p>Synchronous canonical hostname lookup for the given IP.
     *
     * @param ipAddress the IP address to look up
     * @return hostname, or the IP itself if not resolvable
     */
    public String getCanonicalHostNameSync(String ipAddress) {
        return ipAddress;
    }

    /**
     * <p>Fast hostname lookup that never blocks on network DNS.
     * Returns cached result if available, otherwise does a local ASN lookup.
     * Queues background async RDNS if enabled, updating the cache on success.
     *
     * @param ipAddress the address to resolve, as text
     * @return hostname from cache, ASN org name, or null if not resolvable
     * @since 0.9.70+
     */
    public String getLocalHostName(String ipAddress) {
        return ipAddress;
    }

    /**
     * <p>Whether reverse DNS lookups of router IPs are enabled.
     * Single source of truth for the {@code routerconsole.enableReverseLookups} setting;
     * used by the comm system, netDb, and the console UI.
     *
     * @return true if reverse lookups are enabled
     * @since 0.9.71+
     */
    public abstract boolean enableReverseLookups();

    /**
     * <p>Registered transports by style name.
     *
     * @return SortedMap of style to Transport (a copy)
     * @since 0.9.31
     */
    public SortedMap<String, Transport> getTransports() {
        return new TreeMap<>();
    }

    /**
     * <p>Get all the peers we are connected to.
     * This should be more efficient than repeated calls to {@link #isEstablished}
     * if you have to check a lot.
     *
     * @return the hashes of all the routers we are connected to, non-null
     * @since 0.9.34
     */
    public abstract List<Hash> getEstablished();

    /**
     * <p>Whether this is a dummy implementation with no real transports.
     *
     * @return true for this base implementation, which carries no transports
     * @since 0.8.13
     */
    public boolean isDummy() { return true; }

    /**
     * <p>Whether the comm system is fully initialized and running.
     *
     * @return true when the comm system is running
     * @since 0.9.53
     */
    public boolean isRunning() { return true; }

    /**
     * <p>Tell other transports our address changed.
     *
     * @param address the address that replaced the previous one
     */
    public void notifyReplaceAddress(RouterAddress address) {}

    /**
     * <p>Tell other transports our address changed.
     *
     * @param address the address that was removed
     * @since 0.9.20
     */
    public void notifyRemoveAddress(RouterAddress address) {}

    /**
     * <p>Tell other transports our address changed.
     *
     * @param ipv6 true to remove the IPv6 address, false for IPv4
     * @since 0.9.20
     */
    public void notifyRemoveAddress(boolean ipv6) {}

    /**
     * <p>Register a transport for use by the comm system.
     *
     * @param t the transport to register
     * @since 0.9.16
     */
    public void registerTransport(Transport t) {}

    /**
     * <p>Unregister a transport from the comm system.
     *
     * @param t the transport to unregister
     * @since 0.9.16
     */
    public void unregisterTransport(Transport t) {}

    /**
     * <p>Factory for making X25519 key pairs.
     *
     * @return the XDHE factory
     * @since 0.9.46
     */
    public X25519KeyFactory getXDHFactory() { return null; }

    /**
     * <p>Router must call after netdb is initialized.
     *
     * @since 0.9.41
     */
    public void initGeoIP() {}

    /**
     * <p>Exempt this router hash from any incoming throttles or rejections.
     *
     * @param peer the router to exempt
     * @since 0.9.58
     */
    public void exemptIncoming(Hash peer) {}

    /**
     * <p>Is this IP exempt from any incoming throttles or rejections.
     *
     * @param ip the address to test
     * @return whether exempt incoming
     * @since 0.9.58
     */
    public boolean isExemptIncoming(String ip) { return false; }

    /**
     * <p>Remove this IP from the exemptions.
     *
     * @param ip the address to remove from the exemptions
     * @since 0.9.58
     */
    public void removeExemption(String ip) {}

    /*
     * Reachability status codes
     *
     *	IPv4	IPv6	Status
     *	----	----	------
     *	ok	ok	OK 0
     *	ok	x	OK 0
     *	ok	unk	OK/UNKNOWN 1
     *	ok	fw	OK/FIREWALLED 2
     *
     *	x	ok	DISABLED/OK 5
     *	x	x	HOSED 12
     *	x	unk	DISABLED/UNKNOWN 10
     *	x	fw	DISABLED/FIREWALLED 11
     *
     *	unk	ok	UNKNOWN/OK 3
     *	unk	x	UNKNOWN 14
     *	unk	unk	UNKNOWN 14
     *	unk	fw	UNKNOWN/FIREWALLED 9
     *
     *	fw	ok	FIREWALLED/OK 4
     *	fw	x	FIREWALLED 8
     *	fw	unk	FIREWALLED/UNKNOWN 7
     *	fw	fw	FIREWALLED 8
     *
     *	sym	any	DIFFERENT 6 (TODO add IPv6 states or not worth it?)
     *	disconnected	DISCONNECTED 12
     *	hosed		HOSED 13
     */

    /**
     * <p>These must be increasing in "badness" (see TransportManager.java),
     * but UNKNOWN must be last.
     * <p>
     * We are able to receive unsolicited connections
     * on all enabled transports.
     */
    public static final short STATUS_OK = 0;

    /**
     * <p>We have an IPv6 transport enabled and a public IPv6 address.
     * We can receive unsolicited connections on IPv4.
     * We might be able to receive unsolicited connections on IPv6.
     *
     * @since 0.9.20
     */
    public static final short STATUS_IPV4_OK_IPV6_UNKNOWN = 2;

    /**
     * <p>We have an IPv6 transport enabled and a public IPv6 address.
     * We can receive unsolicited connections on IPv4.
     * We cannot receive unsolicited connections on IPv6.
     *
     * @since 0.9.20
     */
    public static final short STATUS_IPV4_OK_IPV6_FIREWALLED = 1;

    /**
     * <p>We have an IPv6 transport enabled and a public IPv6 address.
     * We may be able to receive unsolicited connections on IPv4.
     * We can receive unsolicited connections on IPv6.
     *
     * @since 0.9.20
     */
    public static final short STATUS_IPV4_UNKNOWN_IPV6_OK = 4;

    /**
     * <p>We have an IPv6 transport enabled and a public IPv6 address.
     * We cannot receive unsolicited connections on IPv4.
     * We can receive unsolicited connections on IPv6.
     *
     * @since 0.9.20
     */
    public static final short STATUS_IPV4_FIREWALLED_IPV6_OK = 3;

    /**
     * <p>We have an IPv6 transport enabled and a public IPv6 address.
     * IPv4 is disabled.
     * We can receive unsolicited connections on IPv6.
     *
     * @since 0.9.20
     */
    public static final short STATUS_IPV4_DISABLED_IPV6_OK = 5;

    /**
     * <p>We are behind a symmetric NAT which will make our 'from' address look
     * differently when we talk to multiple people
     * We can receive unsolicited connections on IPv6.
     *
     * @since 0.9.20
     */
    public static final short STATUS_IPV4_SNAT_IPV6_OK = 6;

    /**
     * <p>We are behind a symmetric NAT which will make our 'from' address look
     * differently when we talk to multiple people.
     */
    public static final short STATUS_DIFFERENT = 7;

    /**
     * <p>We are behind a symmetric NAT which will make our 'from' address look
     * differently when we talk to multiple people
     * We might be able to receive unsolicited connections on IPv6.
     *
     * @since 0.9.20
     */
    public static final short STATUS_IPV4_SNAT_IPV6_UNKNOWN = 8;

    /**
     * <p>We have an IPv6 transport enabled and a public IPv6 address.
     * We cannot receive unsolicited connections on IPv4.
     * We might be able to receive unsolicited connections on IPv6.
     *
     * @since 0.9.20
     */
    public static final short STATUS_IPV4_FIREWALLED_IPV6_UNKNOWN = 10;

    /**
     * <p>We are able to talk to peers that we initiate communication with, but
     * cannot receive unsolicited connections, i.e. Firewalled,
     * on all enabled transports.
     */
    public static final short STATUS_REJECT_UNSOLICITED = 9;

    /**
     * <p>We have an IPv6 transport enabled and a public IPv6 address.
     * We may be able to receive unsolicited connections on IPv4.
     * We cannot receive unsolicited connections on IPv6.
     *
     * @since 0.9.20
     */
    public static final short STATUS_IPV4_UNKNOWN_IPV6_FIREWALLED = 11;

    /**
     * <p>We have an IPv6 transport enabled and a public IPv6 address.
     * IPv4 is disabled.
     * We might be able to receive unsolicited connections on IPv6.
     *
     * @since 0.9.20
     */
    public static final short STATUS_IPV4_DISABLED_IPV6_UNKNOWN = 13;

    /**
     * <p>We have an IPv6 transport enabled and a public IPv6 address.
     * IPv4 is disabled.
     * We can receive unsolicited connections on IPv6.
     *
     * @since 0.9.20
     */
    public static final short STATUS_IPV4_DISABLED_IPV6_FIREWALLED = 12;

    /**
     * <p>We have no network interface at all enabled transports.
     *
     * @since 0.9.4
     */
    public static final short STATUS_DISCONNECTED = 14;

    /**
     * <p>Our detection system is broken (SSU bind port failed).
     */
    public static final short STATUS_HOSED = 15;

    /**
     * <p>Our reachability is unknown on all.
     */
    public static final short STATUS_UNKNOWN = 16;

    /**
     * <p>Network connectivity status enumeration for IPv4 and IPv6 transport capabilities.
     * Represents firewall status, NAT configuration, and transport readiness for tunnel participation.
     * Since codes may change.
     *
     * @since 0.9.20
     */
    public enum Status {
        /** <p>IPv4 OK, IPv6 OK or disabled or no address. */
        OK(STATUS_OK, _x("OK")),
        /** <p>IPv4 OK, IPv6 connectivity testing. */
        IPV4_OK_IPV6_UNKNOWN(STATUS_IPV4_OK_IPV6_UNKNOWN, _x("IPv4: OK; IPv6: Testing")),
        /** <p>IPv4 OK, IPv6 firewalled. */
        IPV4_OK_IPV6_FIREWALLED(STATUS_IPV4_OK_IPV6_FIREWALLED, _x("IPv4: OK; IPv6: Firewalled")),
        /** <p>IPv4 connectivity testing, IPv6 OK. */
        IPV4_UNKNOWN_IPV6_OK(STATUS_IPV4_UNKNOWN_IPV6_OK, _x("IPv4: Testing; IPv6: OK")),
        /** <p>IPv4 firewalled, IPv6 OK. */
        IPV4_FIREWALLED_IPV6_OK(STATUS_IPV4_FIREWALLED_IPV6_OK, _x("IPv4: Firewalled; IPv6: OK")),
        /** <p>IPv4 disabled, IPv6 OK. */
        IPV4_DISABLED_IPV6_OK(STATUS_IPV4_DISABLED_IPV6_OK, _x("IPv4: Disabled; IPv6: OK")),
        /** <p>IPv4 symmetric NAT (not source NAT). */
        IPV4_SNAT_IPV6_OK(STATUS_IPV4_SNAT_IPV6_OK, _x("IPv4: Symmetric NAT; IPv6: OK")),
        /** <p>IPv4 symmetric NAT, IPv6 firewalled or disabled or no address. */
        DIFFERENT(STATUS_DIFFERENT, _x("Symmetric NAT")),
        /** <p>IPv4 symmetric NAT (not source NAT). */
        IPV4_SNAT_IPV6_UNKNOWN(STATUS_IPV4_SNAT_IPV6_UNKNOWN, _x("IPv4: Symmetric NAT; IPv6: Testing")),
        /** <p>IPv4 firewalled, IPv6 connectivity testing. */
        IPV4_FIREWALLED_IPV6_UNKNOWN(STATUS_IPV4_FIREWALLED_IPV6_UNKNOWN, _x("IPv4: Firewalled; IPv6: Testing")),
        /** <p>IPv4 firewalled, IPv6 firewalled or disabled or no address. */
        REJECT_UNSOLICITED(STATUS_REJECT_UNSOLICITED, _x("Firewalled")),
        /** <p>IPv4 connectivity testing, IPv6 firewalled. */
        IPV4_UNKNOWN_IPV6_FIREWALLED(STATUS_IPV4_UNKNOWN_IPV6_FIREWALLED, _x("IPv4: Testing; IPv6: Firewalled")),
        /** <p>IPv4 disabled, IPv6 connectivity testing. */
        IPV4_DISABLED_IPV6_UNKNOWN(STATUS_IPV4_DISABLED_IPV6_UNKNOWN, _x("IPv4: Disabled; IPv6: Testing")),
        /** <p>IPv4 disabled, IPv6 firewalled. */
        IPV4_DISABLED_IPV6_FIREWALLED(STATUS_IPV4_DISABLED_IPV6_FIREWALLED, _x("IPv4: Disabled; IPv6: Firewalled")),
        /** <p>No network interface available on any transport. */
        DISCONNECTED(STATUS_DISCONNECTED, _x("Disconnected")),
        /** <p>Transport detection failure, SSU bind port conflict. */
        HOSED(STATUS_HOSED, _x("Port Conflict")),
        /** <p>Reachability has not been determined on any transport. */
        UNKNOWN(STATUS_UNKNOWN, _x("Testing"));

        /** <p>Number for this status. */
        private final int code;
        /** <p>Text describing the status. */
        private final String status;

        /**
         * <p>Creates a status with the given code and text.
         *
         * @param code the integer status code
         * @param status the human-readable status string
         */
        Status(int code, String status) {
            this.code = code;
            this.status = status;
        }

        /**
         * <p>Get the integer code for this reachability status.
         *
         * @return the integer status code
         */
        public int getCode() {
            return code;
        }

        /**
         * <p>Merge the new status with the old status, producing the best combined estimate.
         *
         * @param oldStatus the previous status
         * @param newStatus the newly observed status
         * @return the merged status reflecting both observations
         */
        public static Status merge(Status oldStatus, Status newStatus) {
            // shortcut newStatus
            if (oldStatus == newStatus || newStatus == UNKNOWN)
                return oldStatus;
            // shortcut oldStatus
            if (oldStatus == UNKNOWN || oldStatus == DISCONNECTED || oldStatus == HOSED)
                return newStatus;
            switch (newStatus) {
                case IPV4_OK_IPV6_UNKNOWN:
                    switch (oldStatus) {
                        // cases where we already knew both states
                        case OK:
                        case IPV4_FIREWALLED_IPV6_OK:
                        case IPV4_DISABLED_IPV6_OK:
                        case IPV4_SNAT_IPV6_OK:
                            return OK;

                        case IPV4_OK_IPV6_FIREWALLED:
                            return oldStatus;

                        case DIFFERENT:
                        case REJECT_UNSOLICITED:
                        case IPV4_DISABLED_IPV6_FIREWALLED:
                            return IPV4_OK_IPV6_FIREWALLED;

                        // cases where we already knew the IPv6 state only
                        case IPV4_UNKNOWN_IPV6_OK:
                            return OK;

                        case IPV4_UNKNOWN_IPV6_FIREWALLED:
                            return IPV4_OK_IPV6_FIREWALLED;

                        // cases where we already knew the IPv4 state only
                        case IPV4_OK_IPV6_UNKNOWN:
                        case IPV4_FIREWALLED_IPV6_UNKNOWN:
                        case IPV4_DISABLED_IPV6_UNKNOWN:
                        case IPV4_SNAT_IPV6_UNKNOWN:
                            return newStatus;

                        default:
                            return newStatus;
                    }

                // fall through
                case IPV4_UNKNOWN_IPV6_OK:
                    switch (oldStatus) {
                        // cases where we already knew both states
                        case OK:
                        case IPV4_OK_IPV6_FIREWALLED:
                            return OK;

                        case IPV4_FIREWALLED_IPV6_OK:
                        case IPV4_DISABLED_IPV6_OK:
                        case DIFFERENT:
                        case IPV4_SNAT_IPV6_OK:
                            return oldStatus;

                        case REJECT_UNSOLICITED:
                            return IPV4_FIREWALLED_IPV6_OK;

                        case IPV4_DISABLED_IPV6_FIREWALLED:
                            return IPV4_DISABLED_IPV6_OK;

                        // cases where we already knew the IPv6 state only
                        case IPV4_UNKNOWN_IPV6_OK:
                        case IPV4_UNKNOWN_IPV6_FIREWALLED:
                            return newStatus;

                        // cases where we already knew the IPv4 state only
                        case IPV4_OK_IPV6_UNKNOWN:
                            return OK;

                        case IPV4_FIREWALLED_IPV6_UNKNOWN:
                            return IPV4_FIREWALLED_IPV6_OK;

                        case IPV4_DISABLED_IPV6_UNKNOWN:
                            return IPV4_DISABLED_IPV6_OK;

                        case IPV4_SNAT_IPV6_UNKNOWN:
                            return IPV4_SNAT_IPV6_OK;

                        default:
                            return newStatus;
                    }

                // fall through
                case IPV4_FIREWALLED_IPV6_UNKNOWN:
                    switch (oldStatus) {
                        // cases where we already knew both states
                        case OK:
                        case IPV4_DISABLED_IPV6_OK:
                        case IPV4_FIREWALLED_IPV6_OK:
                        case IPV4_SNAT_IPV6_OK:
                            return IPV4_FIREWALLED_IPV6_OK;

                        case REJECT_UNSOLICITED:
                        case IPV4_OK_IPV6_FIREWALLED:
                        case IPV4_DISABLED_IPV6_FIREWALLED:
                            return REJECT_UNSOLICITED;

                        case DIFFERENT:
                            return newStatus;

                        // cases where we already knew the IPv6 state only
                        case IPV4_UNKNOWN_IPV6_OK:
                            return IPV4_FIREWALLED_IPV6_OK;

                        case IPV4_UNKNOWN_IPV6_FIREWALLED:
                            return REJECT_UNSOLICITED;

                        // cases where we already knew the IPv4 state only
                        case IPV4_OK_IPV6_UNKNOWN:
                        case IPV4_FIREWALLED_IPV6_UNKNOWN:
                        case IPV4_DISABLED_IPV6_UNKNOWN:
                        case IPV4_SNAT_IPV6_UNKNOWN:
                            return newStatus;

                        default:
                            return newStatus;
                    }

                // fall through
                case IPV4_UNKNOWN_IPV6_FIREWALLED:
                    switch (oldStatus) {
                        // cases where we already knew both states
                        case OK:
                            return IPV4_OK_IPV6_FIREWALLED;

                        case IPV4_OK_IPV6_FIREWALLED:
                            return oldStatus;

                        case REJECT_UNSOLICITED:
                        case IPV4_FIREWALLED_IPV6_OK:
                            return REJECT_UNSOLICITED;

                        case IPV4_DISABLED_IPV6_OK:
                            return IPV4_DISABLED_IPV6_FIREWALLED;

                        case DIFFERENT:
                        case IPV4_DISABLED_IPV6_FIREWALLED:
                            return oldStatus;

                        // cases where we already knew the IPv6 state only
                        case IPV4_UNKNOWN_IPV6_OK:
                        case IPV4_UNKNOWN_IPV6_FIREWALLED:
                            return newStatus;

                        // cases where we already knew the IPv4 state only
                        case IPV4_OK_IPV6_UNKNOWN:
                            return IPV4_OK_IPV6_FIREWALLED;

                        case IPV4_FIREWALLED_IPV6_UNKNOWN:
                            return REJECT_UNSOLICITED;

                        case IPV4_DISABLED_IPV6_UNKNOWN:
                            return IPV4_DISABLED_IPV6_FIREWALLED;

                        case IPV4_SNAT_IPV6_UNKNOWN:
                        case IPV4_SNAT_IPV6_OK:
                            return DIFFERENT;

                        default:
                            return newStatus;
                    }

                // fall through
                case IPV4_DISABLED_IPV6_UNKNOWN:
                    switch (oldStatus) {
                        // cases where we already knew both states
                        case OK:
                        case IPV4_DISABLED_IPV6_OK:
                        case IPV4_FIREWALLED_IPV6_OK:
                        case IPV4_SNAT_IPV6_OK:
                            return IPV4_DISABLED_IPV6_OK;

                        case IPV4_OK_IPV6_FIREWALLED:
                        case IPV4_DISABLED_IPV6_FIREWALLED:
                        case REJECT_UNSOLICITED:
                            return IPV4_DISABLED_IPV6_FIREWALLED;

                        case DIFFERENT:
                            return newStatus;

                        // cases where we already knew the IPv6 state only
                        case IPV4_UNKNOWN_IPV6_OK:
                            return IPV4_DISABLED_IPV6_OK;

                        case IPV4_UNKNOWN_IPV6_FIREWALLED:
                            return IPV4_DISABLED_IPV6_FIREWALLED;

                        // cases where we already knew the IPv4 state only
                        case IPV4_OK_IPV6_UNKNOWN:
                        case IPV4_FIREWALLED_IPV6_UNKNOWN:
                        case IPV4_DISABLED_IPV6_UNKNOWN:
                        case IPV4_SNAT_IPV6_UNKNOWN:
                            return newStatus;

                        default:
                            return newStatus;
                    }

                // fall through
                case IPV4_SNAT_IPV6_UNKNOWN:
                    switch (oldStatus) {
                        // cases where we already knew both states
                        case OK:
                        case IPV4_DISABLED_IPV6_OK:
                        case IPV4_FIREWALLED_IPV6_OK:
                        case IPV4_SNAT_IPV6_OK:
                            return IPV4_SNAT_IPV6_OK;

                        case IPV4_OK_IPV6_FIREWALLED:
                        case IPV4_DISABLED_IPV6_FIREWALLED:
                        case REJECT_UNSOLICITED:
                            return DIFFERENT;

                        case DIFFERENT:
                            return newStatus;

                        // cases where we already knew the IPv6 state only
                        case IPV4_UNKNOWN_IPV6_OK:
                            return IPV4_SNAT_IPV6_OK;

                        case IPV4_UNKNOWN_IPV6_FIREWALLED:
                            return DIFFERENT;

                        // cases where we already knew the IPv4 state only
                        case IPV4_OK_IPV6_UNKNOWN:
                        case IPV4_FIREWALLED_IPV6_UNKNOWN:
                        case IPV4_DISABLED_IPV6_UNKNOWN:
                        case IPV4_SNAT_IPV6_UNKNOWN:
                            return newStatus;

                        default:
                            return newStatus;
                    }

                case UNKNOWN:
                    return oldStatus;

                default:
                    return newStatus;
            }
        }

        /**
         * <p>Readable status, not translated.
         *
         * @return the status as a human readable string
         */
        public String toStatusString() {
            return status;
        }

        /**
         * <p>Status string translated to the current language if available.
         *
         * @param ctx the context for translation lookup
         * @return translated status string
         * @since 0.9.45
         */
        public String toLocalizedStatusString(I2PAppContext ctx) {
            return Translate.getString(status, ctx, ROUTER_BUNDLE_NAME);
        }

        /**
         * <p>String representation of this status.
         */
        @Override
        public String toString() {
            return super.toString() + " (" + code + "; " + status + ')';
        }

        /**
         * <p>Tag for translation.
         *
         * @param s the string to mark for extraction
         * @return the string, unchanged and untranslated
         */
        private static String _x(String s) { return s; }
    }
}

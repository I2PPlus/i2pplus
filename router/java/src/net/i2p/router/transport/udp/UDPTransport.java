package net.i2p.router.transport.udp;

import static net.i2p.router.transport.Transport.AddressSource.*;
import static net.i2p.router.transport.TransportUtil.IPv6Config.*;
import static net.i2p.router.transport.udp.PeerTestState.Role.*;

import java.io.IOException;
import java.io.Writer;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyPair;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Banlist;
import net.i2p.router.BanLogger;
import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.OutNetMessage;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.router.peermanager.PeerProfile;
import net.i2p.router.Tuner;
import net.i2p.router.transport.Transport;
import net.i2p.router.transport.TransportBid;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.transport.TransportUtil;
import net.i2p.router.transport.crypto.X25519KeyFactory;
import net.i2p.router.util.EventLog;
import net.i2p.router.util.RandomIterator;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.util.Addresses;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.LHMCache;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;
import net.i2p.util.VersionComparator;
import net.i2p.router.util.CoDelPriorityBlockingQueue;

/** <p>SSU/SSU2 transport implementation with UDP endpoint management and packet dispatch. */
public class UDPTransport extends TransportImpl {

    /**
     * <p>Stat name for the UDP connection cap the active peer count is measured
     * against, written beside {@code udp.peerCount} by the expire pass. Without
     * it the console shows how many peers are held with nothing to compare the
     * number to.
     */
    static final String STAT_PEER_COUNT_MAX = "udp.peerCount.max";

    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>Logger for peers banned by this transport. */
    private final BanLogger _banLogger;
    /** <p>The sockets listened on, one per local address. */
    private final List<UDPEndpoint> _endpoints;
    /** <p>Lock serializing peer adds against drop-list changes. */
    private final Object _addDropLock = new Object();
    /**
     * <p>Map of known peers, keyed by their identity hash.
     * Used for fast lookup of peer state information during message handling and routing.
     */
    private final Map<Hash, PeerState> _peersByIdent;
    /**
     * <p>Map of known peers, keyed by their remote host and port.
     * Used to identify peers based on source address in incoming packets.
     */
    private final Map<RemoteHostId, PeerState> _peersByRemoteHost;
    /** <p>Connected peers, by connection id. */
    private final Map<Long, PeerState2> _peersByConnID;
    /**
     * <p>Recently closed connections, by receive connection ID, still tracked so
     * late packets are answered. See {@link RecentlyClosed} for how the read and
     * write paths differ and why the cache itself is never read directly.
     */
    private final RecentlyClosed _recentlyClosed;
    /** <p>Thread reading packets off the sockets. */
    private PacketHandler _handler;
    /** <p>Runs the SSU2 handshakes. */
    private EstablishmentManager _establisher;
    /** <p>Queue of outbound message fragments. */
    private final OutboundMessageFragments _fragments;
    /** <p>Thread pushing queued packets to the sockets. */
    private volatile PacketPusher _pusher;
    /** <p>Queue of inbound message fragments. */
    private final InboundMessageFragments _inboundFragments;
    /**
     * <p>Manages peer reachability testing to determine if we are firewalled or reachable.
     */
    private final PeerTestManager _testManager;
    /** <p>Manages introducers and introductions. */
    private final IntroductionManager _introManager;
    /** <p>Timer expiring idle peers. */
    private final ExpirePeerEvent _expireEvent;
    /** <p>Timer running reachability peer tests. */
    private final PeerTestEvent _testEvent;
    /** <p>Our measured reachability. */
    private volatile Status _reachabilityStatus;
    /** <p>A new reachability awaiting confirmation. */
    private volatile Status _reachabilityStatusPending;
    /**
     * <p>How many tests in a row have reported {@code _reachabilityStatusPending}.
     * Guarded the same way as {@code _reachabilityStatusUnchanged} - only
     * {@code locked_setReachabilityStatus()} writes it, under {@code _rebuildLock}.
     * Reset when the pending status changes, when it is committed, and when the
     * reachability is unchanged, so a streak is always consecutive.
     */
    private int _reachabilityStatusPendingCount;
    /**
     * <p>Loops the reachability has been unchanged, logging only.
     * <p>Guarded, not atomic: the only writer is {@code locked_setReachabilityStatus()},
     * and its single caller holds {@code _rebuildLock} across the call, so the
     * increment and the reset cannot race each other. The {@code volatile} is for
     * the readers on other threads.
     */
    private volatile int _reachabilityStatusUnchanged;
    /** <p>Time the IPv4 introducer set was last chosen. */
    private long _v4IntroducersSelectedOn;
    /** <p>Time the IPv6 introducer set was last chosen. */
    private long _v6IntroducersSelectedOn;
    /** <p>Time the last inbound packet arrived. */
    private volatile long _lastInboundReceivedOn;
    /** <p>The SSU2 MTU in use, in bytes. */
    private int _mtu_ssu2;
    /** <p>The SSU2 IPv6 MTU in use, in bytes. */
    private int _mtu_ssu2_ipv6;
    /** <p>The MTU configured at startup, in bytes. */
    private final int _defaultMTU;
    /** <p>True once the MTU mismatch has been logged. */
    private boolean _mismatchLogged;
    /** <p>Network id of the packets we accept. */
    private final int _networkID;

    /**
     * <p>Do we have a public IPv6 address?
     */
    private volatile boolean _haveIPv6Address;
    /** <p>Time the last inbound IPv6 packet arrived. */
    private volatile long _lastInboundIPv6;
    /** <p>Fewest peers to keep connected. */
    private final int _min_peers;
    /** <p>Fewest IPv6-capable peers to keep connected. */
    private final int _min_v6_peers;

    /**
     * <p>Flag indicating whether the router's external address needs to be rebuilt.
     * This is typically set after significant network changes or reachability updates.
     */
    private volatile boolean _needsRebuild;
    /** <p>Lock serializing external-address rebuilds. */
    private final Object _rebuildLock = new Object();

    /**
     * <p>List of RemoteHostId for peers whose packets we want to drop outright
     * This is only for old network IDs (pre-0.6.1.10), so it isn't really used now.
     */
    private final Set<RemoteHostId> _dropList;

    /** <p>Idle time at which a peer is expired, in ms. */
    private volatile long _expireTimeout;

    /** <p>Last report from a peer of our IP. */
    private Hash _lastFromv4;
    /** <p>Hash of the last peer reached over IPv6. */
    private Hash _lastFromv6;
    /** <p>Source of the last inbound IPv4 packet. */
    private byte[] _lastFromIPv4;
    /** <p>Source of the last inbound IPv6 packet. */
    private byte[] _lastFromIPv6;
    /** <p>Local address the last outbound IPv4 packet left. */
    private byte[] _lastOurIPv4;
    /** <p>Local address the last outbound IPv6 packet left. */
    private byte[] _lastOurIPv6;
    /** <p>Local port the last outbound IPv4 packet left. */
    private int _lastOurPortv4;
    /** <p>Local port the last outbound IPv6 packet left. */
    private int _lastOurPortv6;
    /** <p>True once a UPnP port mapping exists. */
    private boolean _haveUPnP;
    /** <p>We don't publish our IP/port if introduced, so we need to store it somewhere. */
    private RouterAddress _currentOurV4Address;
    /** <p>Our current IPv6 endpoint as a router address. */
    private RouterAddress _currentOurV6Address;

    /** <p>Adaptive tuner. */
    private final Tuner _tuner;

    /**
     * <p>The transport tuner.
     * @return adaptive tuner for transport parameters
     * @since 0.9.70+
     */
    public Tuner getTuner() { return _tuner; }

    /** <p>Style identifier for the SSU2 protocol variant. Value sourced from {@link Transport#STYLE_SSU2}. */
    public static final String STYLE2 = Transport.STYLE_SSU2;
    /** <p>SSU2 protocol version. */
    static final int SSU2_INT_VERSION = 2;
    /** <p>"2". */
    static final String SSU2_VERSION = Integer.toString(SSU2_INT_VERSION);
    /** <p>"3", the NTSNTT hybrid, as one entry of the pq option. */
    static final String PQ_VERSION_NTSNTT = "3";
    /** <p>"4", the MLKEM768 hybrid, as one entry of the pq option. */
    static final String PQ_VERSION_MLKEM768 = "4";
    /** <p>Builds the SSU2 packets we send. */
    private final PacketBuilder2 _packetBuilder2;
    /** <p>Shared X25519 factory for the handshakes. */
    private final X25519KeyFactory _xdhFactory;
    /** <p>Our SSU2 static public key. */
    private final byte[] _ssu2StaticPubKey;
    /** <p>Our SSU2 static private key. */
    private final byte[] _ssu2StaticPrivKey;
    /** <p>Our SSU2 introducer-only static key. */
    private final byte[] _ssu2StaticIntroKey;
    /** <p>The static public key, base64, for the router info. */
    private final String _ssu2B64StaticPubKey;
    /** <p>The introducer key, base64, for the router info. */
    private final String _ssu2B64StaticIntroKey;
    /** <p>Config key for the base-64 SSU2 static private key. Value sourced from {@link Transport#PROP_SSU2_SP}. */
    public static final String PROP_SSU2_SP = Transport.PROP_SSU2_SP;
    /** <p>Config key for the base-64 SSU2 static IV. Value sourced from {@link Transport#PROP_SSU2_IKEY}. */
    public static final String PROP_SSU2_IKEY = Transport.PROP_SSU2_IKEY;
    /** <p>Hidden routers re-key after 24 hours of downtime. */
    private static final long MIN_DOWNTIME_TO_REKEY_HIDDEN = 24*60*60*1000L;

    /** <p>Stale drop-list entries are removed every 10 minutes. */
    private static final int DROPLIST_PERIOD = 10*60*1000;
    /** <p>Style identifier for the SSU transport. Value sourced from {@link Transport#STYLE_SSU}. */
    public static final String STYLE = Transport.STYLE_SSU;
    /** <p>Config key for the SSU internal listening port. Value sourced from {@link Transport#PROP_INTERNAL_PORT}. */
    public static final String PROP_INTERNAL_PORT = Transport.PROP_INTERNAL_PORT;
    /** <p>Config key to force advertising a fixed external IP address. Value sourced from {@link Transport#PROP_EXTERNAL_HOST}. */
    public static final String PROP_EXTERNAL_HOST = Transport.PROP_EXTERNAL_HOST;
    /** <p>Config key to force advertising a fixed external port. Value sourced from {@link Transport#PROP_EXTERNAL_PORT}. */
    public static final String PROP_EXTERNAL_PORT = Transport.PROP_EXTERNAL_PORT;
    /** <p>Config key to prefer UDP transport. */
    public static final String PROP_PREFER_UDP = "i2np.udp.preferred";
    /** <p>Default for preferring UDP over NTCP. */
    private static final String DEFAULT_PREFER_UDP = "false";

    /** <p>Override whether we will change our advertised port no matter what our peers tell us.
     * See {@link #getIsPortFixed} for default behaviour.
     * Value sourced from {@link Transport#PROP_FIXED_PORT}.
     */
    public static final String PROP_FIXED_PORT = Transport.PROP_FIXED_PORT;

    /** <p>Allowed sources of address updates. Value sourced from {@link Transport#PROP_SOURCES}. */
    public static final String PROP_SOURCES = Transport.PROP_SOURCES;
    /** <p>Default address sources. Value sourced from {@link Transport#DEFAULT_SOURCES}. */
    public static final String DEFAULT_SOURCES = Transport.DEFAULT_SOURCES;
    /** <p>Remember IP changes across restarts. Value sourced from {@link Transport#PROP_IP}. */
    public static final String PROP_IP = Transport.PROP_IP;
    /** <p>Config key tracking when the last IP address change occurred. */
    public static final String PROP_IP_CHANGE = "i2np.lastIPChange";
    /** <p>Config key for laptop power-saving mode. Value sourced from {@link Transport#PROP_LAPTOP_MODE}. */
    public static final String PROP_LAPTOP_MODE = Transport.PROP_LAPTOP_MODE;
    /**
     * <p>Last IPv6 config.
     * Value sourced from {@link Transport#PROP_IPV6}.
     * @since 0.9.43
     */
    public static final String PROP_IPV6 = Transport.PROP_IPV6;

    /** <p>Do we require introducers, regardless of our status? Value sourced from {@link Transport#PROP_FORCE_INTRODUCERS}. */
    public static final String PROP_FORCE_INTRODUCERS = Transport.PROP_FORCE_INTRODUCERS;
    /** <p>Do we allow direct SSU connections, sans introducers?  */
    public static final String PROP_ALLOW_DIRECT = "i2np.udp.allowDirect";
    /** <p>This is rarely if ever used, default is to bind to wildcard address. */
    public static final String PROP_BIND_INTERFACE = "i2np.udp.bindInterface";
    /** <p>Override the "large" (max) MTU, default is PeerState.LARGE_MTU. */
    private static final String PROP_DEFAULT_MTU = "i2np.udp.mtu";

    /** <p>Capacity letter for a peer under testing. */
    private static final String CAP_TESTING = Character.toString(UDPAddress.CAPACITY_TESTING);
    /** <p>Capacity letters for a testing introducer. */
    private static final String CAP_TESTING_INTRO = CAP_TESTING + UDPAddress.CAPACITY_INTRODUCER;
    /** <p>Capacity letters for a testing IPv4 peer. */
    private static final String CAP_TESTING_4 = CAP_TESTING + CAP_IPV4;
    /** <p>Capacity letters for a testing IPv6 peer. */
    private static final String CAP_TESTING_6 = CAP_TESTING + CAP_IPV6;

    /** <p>How many relays offered to us will we use at a time? */
    public static final int PUBLIC_RELAY_COUNT = 3;

    /** <p>Consecutive send failures before considering a peer for drop (requires inactivity too). */
    private static final int MAX_CONSECUTIVE_FAILED = 3;

    /**
     * <p>The outbound establish timeout in ms.
     * @return the timeout, in ms
     */
    public static long getMaxObEstablishTime() { return EstablishmentManager.MAX_OB_ESTABLISH_TIME.get(); }
    /**
     * <p>Outbound establish timeout.
     * @param ms the outbound establish timeout, bounded 1500-5000ms
     */
    public static void setMaxObEstablishTime(long ms) {
        // Floor is Tuner.ESTABLISH_TIMEOUT_MIN: below roughly this value the deadline,
        // not the peer, is what ends an establishment, and the resulting build timeouts
        // get charged to the peer's name.
        EstablishmentManager.MAX_OB_ESTABLISH_TIME.set(
            Math.max(Tuner.ESTABLISH_TIMEOUT_MIN, Math.min(10000, ms)));
    }

    /**
     * <p>The inbound establish timeout in ms.
     * @return the timeout, in ms
     */
    public static long getMaxIbEstablishTime() { return EstablishmentManager.MAX_IB_ESTABLISH_TIME.get(); }
    /**
     * <p>Inbound establish timeout.
     * @param ms the inbound establish timeout, bounded 1500-5000ms
     */
    public static void setMaxIbEstablishTime(long ms) {
        EstablishmentManager.MAX_IB_ESTABLISH_TIME.set(
            Math.max(Tuner.ESTABLISH_TIMEOUT_MIN, Math.min(10000, ms)));
    }

    /**
     * <p>The data message timeout in ms.
     * @return the timeout, in ms
     */
    public static long getDataMessageTimeout() { return EstablishmentManager.DATA_MESSAGE_TIMEOUT.get(); }
    /**
     * <p>Data message timeout.
     * @param ms the data message timeout, bounded 15000-120000ms
     */
    public static void setDataMessageTimeout(long ms) {
        EstablishmentManager.DATA_MESSAGE_TIMEOUT.set(Math.max(15000, Math.min(120000, ms)));
    }

    /** <p>Default cost value for SSU peer selection. */
    public static final int DEFAULT_COST = 5;
    /** <p>Relative cost of sending via SSU, against NTCP's 10. */
    private static final int SSU_OUTBOUND_COST = 14;
    /** <p>Short-term rate limits for SSU. */
    static final long[] RATES = RateConstants.SHORT_TERM_RATES;
    /** <p>Minimum active peers to maintain IP detection, etc. */
    private static final int MIN_PEERS = 80;
    /** <p>Peer target once we are reachable over IPv6. */
    private static final int MIN_PEERS_IF_HAVE_V6 = 100;
    /** <p>Minimum peers volunteering to be introducers if we need that. */
    private static final int MIN_INTRODUCER_POOL = 30;
    /** <p>Default introducer expiration in ms. */
    static final long INTRODUCER_EXPIRATION_MARGIN = 20*60*1000L;
    /** <p>We re-key after 7 days of downtime. */
    private static final long MIN_DOWNTIME_TO_REKEY = 7*24*60*60*1000L;

    /** <p>Bid values for each peer class, worst last. */
    private static final int[] BID_VALUES = { 15, 20, 50, 65, 80, 95, 100, 115, TransportBid.TRANSIENT_FAIL };
    /** <p>Bid index for a fast peer we prefer. */
    private static final int FAST_PREFERRED_BID = 0;
    /** <p>Bid index for a slow peer we prefer. */
    private static final int SLOW_PREFERRED_BID = 1;
    /** <p>Bid index for a fast peer. */
    private static final int FAST_BID = 2;
    /** <p>Bid index for a slow peer. */
    private static final int SLOW_BID = 3;
    /** <p>Bid index for the slowest tier. */
    private static final int SLOWEST_BID = 4;
    /** <p>Bid index for the slowest tier by cost. */
    private static final int SLOWEST_COST_BID = 5;
    /** <p>Bid index for a peer near its capacity. */
    private static final int NEAR_CAPACITY_BID = 6;
    /** <p>Bid index for a peer near capacity by cost. */
    private static final int NEAR_CAPACITY_COST_BID = 7;
    /** <p>Bid index for a peer with a recent failure. */
    private static final int TRANSIENT_FAIL_BID = 8;
    /** <p>Precomputed bids, indexed by the constants above. */
    private final TransportBid[] _cachedBid;

    /**
     * <p>RI sigtypes supported in 0.9.16, but due to a bug in {@link InboundEstablishState}
     * fixed in 0.9.17, we cannot connect out to routers before that version.
     */
    private static final String MIN_SIGTYPE_VERSION = "0.9.17";

    /** <p>Oldest version whose SSU2 peer tests are trusted, SSU2 having become stable then. */
    private static final String MIN_PEER_TEST_VERSION = "0.9.62";

    /**
     * <p>Oldest version that builds tunnels through a floodfill itself, so that we
     * no longer have to avoid bidding on one (prop. 165).
     */
    private static final String MIN_FLOODFILL_VERSION = "0.9.70";

    /** <p>Consecutive test readings needed to commit an IPv4 reachability change. */
    private static final int REACHABILITY_READS_IPV4 = 2;

    /**
     * <p>Consecutive test readings needed to commit an IPv6 reachability change -
     * one more than IPv4 because IPv6 tests report firewalled far too often.
     */
    private static final int REACHABILITY_READS_IPV6 = 3;

    /** <p>Statuses in which our IPv4 reachability is unknown. */
    private static final Set<Status> STATUS_IPV4_UNK =   EnumSet.of(Status.UNKNOWN,
                                                                    Status.DISCONNECTED,
                                                                    Status.HOSED,
                                                                    Status.IPV4_UNKNOWN_IPV6_OK,
                                                                    Status.IPV4_UNKNOWN_IPV6_FIREWALLED);

    /** <p>Statuses in which our IPv6 reachability is unknown. */
    private static final Set<Status> STATUS_IPV6_UNK =   EnumSet.of(Status.UNKNOWN,
                                                                    Status.DISCONNECTED,
                                                                    Status.HOSED,
                                                                    Status.IPV4_OK_IPV6_UNKNOWN,
                                                                    Status.IPV4_FIREWALLED_IPV6_UNKNOWN,
                                                                    Status.IPV4_SNAT_IPV6_UNKNOWN,
                                                                    Status.IPV4_DISABLED_IPV6_UNKNOWN);

    /** <p>Statuses in which our IPv4 is firewalled. */
    private static final Set<Status> STATUS_IPV4_FW =    EnumSet.of(Status.DIFFERENT,
                                                                    Status.REJECT_UNSOLICITED,
                                                                    Status.IPV4_FIREWALLED_IPV6_OK,
                                                                    Status.IPV4_SNAT_IPV6_OK,
                                                                    Status.IPV4_SNAT_IPV6_UNKNOWN,
                                                                    Status.IPV4_FIREWALLED_IPV6_UNKNOWN);

    /** <p>Statuses in which our IPv6 is firewalled. */
    private static final Set<Status> STATUS_IPV6_FW =    EnumSet.of(Status.IPV4_OK_IPV6_FIREWALLED,
                                                                    Status.IPV4_UNKNOWN_IPV6_FIREWALLED,
                                                                    Status.IPV4_DISABLED_IPV6_FIREWALLED);

    /** <p>Statuses in which either family is firewalled. */
    private static final Set<Status> STATUS_FW =         EnumSet.of(Status.DIFFERENT,
                                                                    Status.REJECT_UNSOLICITED,
                                                                    Status.IPV4_FIREWALLED_IPV6_OK,
                                                                    Status.IPV4_SNAT_IPV6_OK,
                                                                    Status.IPV4_SNAT_IPV6_UNKNOWN,
                                                                    Status.IPV4_FIREWALLED_IPV6_UNKNOWN,
                                                                    Status.IPV4_OK_IPV6_FIREWALLED,
                                                                    Status.IPV4_UNKNOWN_IPV6_FIREWALLED,
                                                                    Status.IPV4_DISABLED_IPV6_FIREWALLED);

    /** <p>Statuses treating IPv6 as firewalled, ambiguous ones included. */
    private static final Set<Status> STATUS_IPV6_FW_2 =  EnumSet.of(Status.IPV4_OK_IPV6_FIREWALLED,
                                                                    Status.IPV4_UNKNOWN_IPV6_FIREWALLED,
                                                                    Status.IPV4_DISABLED_IPV6_FIREWALLED,
                                                                    Status.DIFFERENT,
                                                                    Status.REJECT_UNSOLICITED);

    /** <p>Statuses in which our IPv6 is reachable. */
    private static final Set<Status> STATUS_IPV6_OK =    EnumSet.of(Status.OK,
                                                                    Status.IPV4_UNKNOWN_IPV6_OK,
                                                                    Status.IPV4_FIREWALLED_IPV6_OK,
                                                                    Status.IPV4_DISABLED_IPV6_OK,
                                                                    Status.IPV4_SNAT_IPV6_OK);

    /** <p>Statuses in which our IPv4 is reachable. */
    private static final Set<Status> STATUS_OK =         EnumSet.of(Status.OK,
                                                                    Status.IPV4_DISABLED_IPV6_OK);

    /** <p>Statuses in which IPv4 sits behind a symmetric NAT. */
    private static final Set<Status> STATUS_IPV4_SYMNAT =  EnumSet.of(Status.DIFFERENT,
                                                                    Status.IPV4_SNAT_IPV6_OK,
                                                                    Status.IPV4_SNAT_IPV6_UNKNOWN);

    /** <p>Statuses in which we cannot be a v4 Charlie. */
    private static final Set<Status> STATUS_IPV4_NO_TEST = EnumSet.of(Status.DIFFERENT,
                                                                      Status.DISCONNECTED,
                                                                      Status.HOSED,
                                                                      Status.UNKNOWN,
                                                                      Status.IPV4_UNKNOWN_IPV6_OK,
                                                                      Status.IPV4_UNKNOWN_IPV6_FIREWALLED,
                                                                      Status.IPV4_DISABLED_IPV6_OK,
                                                                      Status.IPV4_DISABLED_IPV6_UNKNOWN,
                                                                      Status.IPV4_DISABLED_IPV6_FIREWALLED,
                                                                      Status.IPV4_SNAT_IPV6_OK,
                                                                      Status.IPV4_SNAT_IPV6_UNKNOWN);

    /**
     * <p>Peers below which a reachability test is unlikely to find a Bob at all.
     * Deliberately not {@link #MIN_PEERS} - that is the peer target this transport
     * maintains, far above the count needed to run one test.
     */
    private static final int MIN_PEERS_FOR_TEST = 10;

    /**
     * <p>How long the router must have been up, and how long nothing may have
     * arrived inbound, before a peer test that found nobody to test with is taken
     * as evidence that the family is firewalled - 10 minutes for each.
     */
    private static final long NO_PEER_EVIDENCE_MS = 10*60*1000L;

    /** <p>Statuses in which we cannot be a v6 Charlie. */
    private static final Set<Status> STATUS_IPV6_NO_TEST = EnumSet.of(Status.DIFFERENT,
                                                                      Status.DISCONNECTED,
                                                                      Status.HOSED,
                                                                      Status.UNKNOWN,
                                                                      Status.IPV4_OK_IPV6_UNKNOWN,
                                                                      Status.IPV4_FIREWALLED_IPV6_UNKNOWN,
                                                                      Status.IPV4_DISABLED_IPV6_UNKNOWN,
                                                                      Status.IPV4_SNAT_IPV6_UNKNOWN);

    /**
     * <p>Statuses in which an IPv4 family that finds no test peer at all is taken
     * to be firewalled. The symmetric-NAT, disconnected and hosed group is left
     * out: there "no test peer" is the expected state, not evidence.
     */
    private static final Set<Status> STATUS_IPV4_NO_PEER_FW = EnumSet.of(Status.OK,
                                                                        Status.UNKNOWN,
                                                                        Status.REJECT_UNSOLICITED,
                                                                        Status.IPV4_OK_IPV6_UNKNOWN,
                                                                        Status.IPV4_OK_IPV6_FIREWALLED,
                                                                        Status.IPV4_UNKNOWN_IPV6_OK,
                                                                        Status.IPV4_UNKNOWN_IPV6_FIREWALLED,
                                                                        Status.IPV4_FIREWALLED_IPV6_OK,
                                                                        Status.IPV4_FIREWALLED_IPV6_UNKNOWN,
                                                                        Status.IPV4_DISABLED_IPV6_OK,
                                                                        Status.IPV4_DISABLED_IPV6_UNKNOWN,
                                                                        Status.IPV4_DISABLED_IPV6_FIREWALLED);

    /**
     * <p>The same for IPv6. It differs from the IPv4 group in two places: a router
     * that rejects unsolicited connections cannot act as an IPv6 Charlie at all, so
     * a missing IPv6 test there says nothing new, and the symmetric-NAT status whose
     * IPv6 is unknown does count as evidence there.
     */
    private static final Set<Status> STATUS_IPV6_NO_PEER_FW = EnumSet.of(Status.OK,
                                                                        Status.UNKNOWN,
                                                                        Status.IPV4_OK_IPV6_UNKNOWN,
                                                                        Status.IPV4_OK_IPV6_FIREWALLED,
                                                                        Status.IPV4_UNKNOWN_IPV6_OK,
                                                                        Status.IPV4_UNKNOWN_IPV6_FIREWALLED,
                                                                        Status.IPV4_FIREWALLED_IPV6_OK,
                                                                        Status.IPV4_FIREWALLED_IPV6_UNKNOWN,
                                                                        Status.IPV4_SNAT_IPV6_UNKNOWN,
                                                                        Status.IPV4_DISABLED_IPV6_OK,
                                                                        Status.IPV4_DISABLED_IPV6_UNKNOWN,
                                                                        Status.IPV4_DISABLED_IPV6_FIREWALLED);

    /**
     * <p>Create the counters this transport writes.
     * <p>
     * {@link net.i2p.stat.StatManager#addRateData(String, long)} looks the name
     * up and drops the write when no such stat was created, so a counter written
     * without its registration reports nothing while looking like a working one.
     * The peer-count cap was in that state: the expire pass records the active
     * peer count and the connection cap it is measured against side by side, and
     * only the first of the two survived, so the console could show how many UDP
     * peers were held without showing how close that is to the limit the Tuner
     * keeps moving. The name is a constant shared by the write site and this
     * registration so the two cannot drift apart.
     * <p>
     * It is declared required, like its {@code udp.peerCount} sibling, so a stock
     * router reports it; the rest of the family keeps the declaration it has
     * always had.
     *
     * @param stats the context's stat manager, never null
     * @since 0.9.72+
     */
    static void registerStats(StatManager stats) {
        stats.createRateStat("udp.addressTestInsteadOfUpdate", "Number of times we fire off a peer test of ourselves instead of adjusting our own reachable address", "Transport [UDP]", RATES);
        stats.createRateStat("udp.addressUpdated", "How often we adjust our own reachable IP address", "Transport [UDP]", RATES);
        stats.createRateStat("udp.alreadyConnected", "Lifetime of a reestablished session", "Transport [UDP]", RATES);
        stats.createRateStat("udp.blockRejected", "Payload blocks rejected as wrong on their face", "Transport [UDP]", RATES);
        stats.createRateStat("udp.droppedPeer", "Peer silence before the drop (ms)", "Transport [UDP]", RATES);
        stats.createRateStat("udp.dropPeerConsecutiveFailures", "Consecutive failed sends to a peer before establishing new session (lifetime is inactivity period)", "Transport [UDP]", RATES);
        stats.createRateStat("udp.dropPeerDroplist", "Number of current peers experiencing dropped packets when new peer is added to list", "Transport [UDP]", RATES);
        stats.createRateStat("udp.inboundIPv4Conn", "Inbound IPv4 UDP Connection", "Transport [UDP]", RATES);
        stats.createRateStat("udp.inboundIPv6Conn", "Inbound IPv6 UDP Connection", "Transport [UDP]", RATES);
        stats.createRateStat("udp.inboundMessageEvicted",
                                              "Partial inbound messages evicted",
                                              "Transport [UDP]", RATES);
        stats.createRateStat("udp.proactiveReestablish", "Time session was idle for when we proactively reestablished it", "Transport [UDP]", RATES);
        // Required rate stats for tuner cross-refs (CoDel queue delay/drop stats)
        stats.createRequiredRateStat("codel.UDP-Receiver.delay",
            CoDelPriorityBlockingQueue.delayDescription("UDP-Receiver"), "Transport [UDP]", RATES);
        stats.createRequiredRateStat("codel.UDP-Sender.delay",
            CoDelPriorityBlockingQueue.delayDescription("UDP-Sender"), "Transport [UDP]", RATES);
        stats.createRequiredRateStat("codel.UDP-Sender.drop", "Queue delay of dropped items (ms)", "Transport [UDP]", RATES);
        // Aggregate transport stats for tuner visibility
        stats.createRequiredRateStat("udp.avgSendWindow", "Average send window (CWIN) across peers (bytes)", "Transport [UDP]", RATES);
        stats.createRequiredRateStat("udp.avgRTO", "Average retransmission timeout across peers (ms)", "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        stats.createRequiredRateStat("udp.avgConcurrentMsgs", "Average concurrent messages allowed per peer", "Transport [UDP]", RATES);
        // Event-count stat for retransmission storm detection (value=1 per event)
        stats.createRequiredRateStat("udp.retransmitEvents", "Retransmission events (1 per retransmit)", "Transport [UDP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        // Outbound queue depth — total across all peers, for Tuner cross-references
        // on outbound pressure. Emitted by the same aggregate round as the averages
        // above; the name is PeerState's, so emitter and registration cannot drift.
        stats.createRequiredRateStat(PeerState.STAT_OUTBOUND_QUEUE_DEPTH,
            "Total outbound messages queued across all UDP peers", "Transport [UDP]", RATES);
        // The tail of udp.avgConcurrentMsgs above - the busiest single peer, not the
        // mean. Concurrency refusals arrive one peer at a time, and a mean cannot show
        // a peer set pinned at the per-peer cap. Emitted by the same aggregate round.
        stats.createRequiredRateStat(PeerState.STAT_WORST_CONCURRENT_MSGS,
            "Most messages in flight on any one UDP peer", "Transport [UDP]", RATES);
        // One event per message dropped because a peer's outbound queue was full - the
        // only direct measurement of the cap router.peerOutboundQueueSize sets. Emitted
        // by PeerState.add(); the name is PeerState's, so emitter and registration
        // cannot drift.
        stats.createRequiredRateStat(PeerState.STAT_OUTBOUND_QUEUE_FULL,
            "Messages dropped on a full per-peer outbound queue", "Transport [UDP]", RATES);
        // Peer-count / expiry / send-depth signals: read by the Tuner both as cross-references
        // and as the primary stat for the peer-count and sent-messages-depth params. They are
        // emitted via addRateData but were never registered, so the Tuner silently saw NaN.
        stats.createRequiredRateStat("udp.peerCount", "Total active UDP peers", "Transport [UDP]", RATES);
        stats.createRequiredRateStat(STAT_PEER_COUNT_MAX, "UDP connection cap the peer count is measured against", "Transport [UDP]", RATES);
        stats.createRequiredRateStat("udp.peerExpired", "Peers expired in the last expire run", "Transport [UDP]", RATES);
        stats.createRequiredRateStat("udp.sentMessagesDepth", "Average outbound messages in flight per peer (depth)", "Transport [UDP]", RATES);
        // Written by PeerState2 whenever the host we sent a path challenge to
        // answers with something other than that challenge. It was being written
        // before it was registered, so a peer's path-verification failures had no
        // counter at all - only a throttled row that names one peer a minute.
        stats.createRequiredRateStat(PeerState2.STAT_PATH_RESPONSE_MISMATCH,
                                     "Path replies echoing no challenge", "Transport [UDP]", RATES);
        // Both written by PeerState2 as it reassembles a multi-fragment message,
        // and both lost their registration once: addRateData() drops the sample for
        // a name nobody created, so inbound message latency and the fragment counts
        // behind it were measured and thrown away.
        stats.createRequiredRateStat(PeerState2.STAT_RECEIVED_COMPLETE_TIME,
                                     "Full message receive time (ms)", "Transport [UDP]", RATES);
        stats.createRequiredRateStat(PeerState2.STAT_RECEIVED_COMPLETE_FRAGMENTS,
                                     "Fragments per full message (count)", "Transport [UDP]", RATES);
    }

    /**
     * <p>Create the UDP transport for the given router context and SSU2 XDH factory.
     *
     * @param ctx the router context
     * @param xdh non-null
     */
    public UDPTransport(RouterContext ctx, X25519KeyFactory xdh) {
        super(ctx);
        PeerState.loadConfig(ctx);
        _networkID = ctx.router().getNetworkID();
        _xdhFactory = xdh;
        _log = ctx.logManager().getLog(UDPTransport.class);
        _banLogger = BanLogger.get(ctx);
        _peersByIdent = new ConcurrentHashMap<>(128);
        _peersByRemoteHost = new ConcurrentHashMap<>(128);
        _peersByConnID = (xdh != null) ? new ConcurrentHashMap<>(32) : null;
        // roughly scale based on expected traffic
        int sz = Math.max(16, Math.min(128, getMaxConnections() / 16));
        _recentlyClosed = new RecentlyClosed(sz);
        _dropList = new ConcurrentHashSet<>(2);
        _endpoints = new CopyOnWriteArrayList<>();

        _cachedBid = new SharedBid[BID_VALUES.length];
        for (int i = 0; i < BID_VALUES.length; i++) {
            _cachedBid[i] = new SharedBid(BID_VALUES[i]);
        }

        _packetBuilder2 = new PacketBuilder2(_context, this);
        _fragments = new OutboundMessageFragments(_context, this);
        _inboundFragments = new InboundMessageFragments(_context);
        _expireTimeout = EXPIRE_TIMEOUT;
        _expireEvent = new ExpirePeerEvent();
        _testManager = new PeerTestManager(_context, this);
        _testEvent = new PeerTestEvent(_context, this, _testManager);
        _reachabilityStatus = Status.UNKNOWN;
        _reachabilityStatusPending = Status.OK;
        _introManager = new IntroductionManager(_context, this);
        _v4IntroducersSelectedOn = -1;
        _v6IntroducersSelectedOn = -1;
        _lastInboundReceivedOn = -1;
        setupPort();
        _needsRebuild = true;
        _min_peers = _context.getProperty("i2np.udp.minpeers", MIN_PEERS);
        _min_v6_peers = _context.getProperty("i2np.udp.minv6peers", MIN_PEERS_IF_HAVE_V6);

        registerStats(ctx.statManager());

        new PingIntroducers().schedule(MIN_EXPIRE_TIMEOUT * 3 / 4);

        _tuner = new Tuner(_context);
        _tuner.schedule(30*1000L);

        // SSU2 key and IV generation if required
        _defaultMTU = PeerState2.DEFAULT_MTU;
        _mtu_ssu2 = PeerState2.MIN_MTU;
        _mtu_ssu2_ipv6 = PeerState2.MIN_MTU;

        // If any ipv4 address is lower than 1280 MTU, disable
        Set<String> ipset = Addresses.getAddresses(true, false, false);
        for (String ips : ipset) {
            try {
                InetAddress addr = InetAddress.getByName(ips);
                int mtu = MTU.getMTU(addr, true);
                if (mtu > 0 && mtu < PeerState2.MIN_MTU) {
                    _log.logAlways(Log.WARN, "Disabling SSU2 on address " + ips + " -> MTU is " + mtu + ", minimum required is " + PeerState2.MIN_MTU);
                }
            } catch (UnknownHostException e) { /* ignored */ }
        }

        byte[] ikey = null;
        String b64Ikey = null;
        byte[] priv = null;
        boolean shouldSave = false;
        String s = null;
        // Try to determine if we've been down for 30 days or more
        long minDowntime = _context.router().isHidden() ? MIN_DOWNTIME_TO_REKEY_HIDDEN : MIN_DOWNTIME_TO_REKEY;
        boolean shouldRekey = !allowLocal() && _context.getEstimatedDowntime() >= minDowntime;
        if (!shouldRekey) {
            s = ctx.getProperty(PROP_SSU2_SP);
            if (s != null) {
                priv = Base64.decode(s);
            }
        }
        if (priv == null || priv.length != SSU2Util.KEY_LEN) {
            if (_xdhFactory != null) {
                KeyPair keys = _xdhFactory.getKeys();
                _ssu2StaticPrivKey = keys.getPrivate().getData();
                _ssu2StaticPubKey = keys.getPublic().getData();
            } else {
                _ssu2StaticPrivKey = null;
                _ssu2StaticPubKey = null;
            }
            shouldSave = true;
        } else {
            _ssu2StaticPrivKey = priv;
            _ssu2StaticPubKey = (new PrivateKey(EncType.ECIES_X25519, priv)).toPublic().getData();
        }
        if (!shouldSave) {
            s = ctx.getProperty(PROP_SSU2_IKEY);
            if (s != null) {
                ikey = Base64.decode(s);
                b64Ikey = s;
            }
        }
        if (ikey == null || ikey.length != SSU2Util.INTRO_KEY_LEN) {
            ikey = new byte[SSU2Util.INTRO_KEY_LEN];
            do {
                ctx.random().nextBytes(ikey);
            } while (DataHelper.eq(ikey, 0, SSU2Util.ZEROKEY, 0, SSU2Util.INTRO_KEY_LEN));
            shouldSave = true;
        }
        if (shouldSave) {
            Map<String, String> changes = new HashMap<>(2);
            String b64Priv = Base64.encode(_ssu2StaticPrivKey);
            b64Ikey = Base64.encode(ikey);
            changes.put(PROP_SSU2_SP, b64Priv);
            changes.put(PROP_SSU2_IKEY, b64Ikey);
            ctx.router().saveConfig(changes, null);
        }

        _ssu2StaticIntroKey = ikey;
        _ssu2B64StaticIntroKey = b64Ikey;
        _ssu2B64StaticPubKey = (_ssu2StaticPubKey != null) ? Base64.encode(_ssu2StaticPubKey) : null;
    }

    /**
     * <p>The OutboundMessageFragments instance.
     *
     * @return the instance of OutboundMessageFragments
     * @since 0.9.48
     */
    OutboundMessageFragments getOMF() {
        return _fragments;
    }

    /**
     * <p>Pick a port if not previously configured, so that TransportManager may
     * call {@link #getRequestedPort()} before we've started to get a best-guess of what our
     * port is going to be, and pass that to NTCP.
     */
    private void setupPort() {
        int port = getRequestedPort();
        if (port <= 0) {
            port = TransportUtil.selectRandomPort(_context, STYLE);
            Map<String, String> changes = new HashMap<>(2);
            String sport = Integer.toString(port);
            changes.put(PROP_INTERNAL_PORT, sport);
            changes.put(PROP_EXTERNAL_PORT, sport);
            _context.router().saveConfig(changes, null);
            _log.logAlways(Log.INFO, "UDP selected random port " + port);
        }
    }

    /**
     * <p>Starts up the SSU transport listener, configuring and binding UDP endpoints,
     * initializing components, and setting reachability status.
     * This method is synchronized to prevent concurrent startup attempts.
     */
    private synchronized void startup() {
        shutdownComponents();
        Set<InetAddress> bindToAddrs = resolveBindAddresses();
        int port = determinePort(bindToAddrs);
        setupEndpoints(bindToAddrs, port);
        initializeManagers();

        int newPort = startEndpointsAndGetPort();
        if (_endpoints.isEmpty()) {
            _log.log(Log.CRIT, "[SSU] Unable to open port");
            setReachabilityStatus(Status.HOSED);
            return;
        }

        updatePortsInConfig(port, newPort);
        startupComponentServices();

        configureExternalAddressesAndStatus(newPort, bindToAddrs);

        adjustReachabilityForFirewalled();

        _establisher.startup();
        _handler.startup();
        rebuildExternalAddress(false, getIPv6Config() == IPV6_ONLY);
    }

    /**
     * <p>Shutdown components and clear endpoints safely.
     */
    private void shutdownComponents() {
        _fragments.shutdown();
        if (_pusher != null)
            _pusher.shutdown();
        if (_handler != null)
            _handler.shutdown();

        Iterator<UDPEndpoint> iterator = _endpoints.iterator();
        while (iterator.hasNext()) {
            UDPEndpoint endpoint = iterator.next();
            endpoint.shutdown();
            iterator.remove();
        }

        if (_establisher != null)
            _establisher.shutdown();

        // the peer-test throttle's decay timer re-arms itself, and this is the
        // only place that ends it
        _testManager.shutdown();

        _inboundFragments.shutdown();
        _introManager.reset();
        UDPPacket.clearCache();

        if (_log.shouldInfo())
            _log.info("Starting SSU transport listener");
    }

    /**
     * <p>Resolves bind addresses from configuration properties,
     * expanding hostnames if necessary.
     *
     * @return set of InetAddress to bind to, empty if none specified
     */
    private Set<InetAddress> resolveBindAddresses() {
        String bindTo = _context.getProperty(PROP_BIND_INTERFACE);
        if (bindTo == null) {
            bindTo = expandExternalHostToBind();
        }
        Set<InetAddress> bindToAddrs = new HashSet<>(4);
        if (bindTo != null) {
            String[] bta = DataHelper.split(bindTo, "[,; \r\n\t]");
            for (String bt : bta) {
                if (bt.length() <= 0) continue;
                try {
                    bindToAddrs.add(InetAddress.getByName(bt));
                } catch (UnknownHostException uhe) {
                    _log.error("Invalid SSU bind interface specified -> Not binding * Interface: " +
                             bt, uhe);
                }
            }
        }
        return bindToAddrs;
    }

    /**
     * <p>Expands the PROP_EXTERNAL_HOST configuration into a comma-separated
     * string of IP addresses that are local and allowed.
     *
     * @return expanded bind string or null if no resolved addresses
     */
    private String expandExternalHostToBind() {
        String fixedHost = _context.getProperty(PROP_EXTERNAL_HOST);
        if (fixedHost == null || fixedHost.isEmpty())
            return null;

        TransportUtil.IPv6Config cfg = getIPv6Config();
        Set<String> myAddrs = (cfg == IPV6_DISABLED) ? Addresses.getAddresses(false, false) : Addresses.getAddresses(false, true);

        StringBuilder buf = new StringBuilder();
        String[] hosts = DataHelper.split(fixedHost, "[,; \r\n\t]");
        for (String bt : hosts) {
            if (bt.isEmpty())
                continue;
            try {
                InetAddress[] all = InetAddress.getAllByName(bt);
                for (InetAddress ia : all) {
                    if (cfg == IPV6_ONLY && (ia instanceof Inet4Address)) {
                        if (_log.shouldWarn())
                            _log.warn("Configured for IPv6 only, not binding to configured IPv4 host " + bt);
                        continue;
                    }
                    String testAddr = ia.getHostAddress();
                    if (myAddrs.contains(testAddr)) {
                        if (buf.length() > 0)
                            buf.append(',');
                        buf.append(testAddr);
                    } else {
                        if (_log.shouldWarn())
                            _log.warn("Not a local address, not binding to configured IP " + testAddr);
                    }
                }
            } catch (UnknownHostException uhe) {
                if (_log.shouldWarn())
                    _log.warn("Not binding to configured host " + bt + " - " + uhe);
            }
        }

        String expanded = (buf.length() > 0) ? buf.toString() : null;
        if (_log.shouldWarn() && expanded != null && !fixedHost.equals(expanded))
            _log.warn("Expanded external host config \"" + fixedHost + "\" to \"" + expanded + '"');
        return expanded;
    }

    /**
     * <p>Determines the port to bind to based on internal, bind, or external port properties.
     *
     * @param bindToAddrs set of addresses to bind; used for logging
     * @return the port to bind to
     */
    private int determinePort(Set<InetAddress> bindToAddrs) {
        int oldIPort = _context.getProperty(PROP_INTERNAL_PORT, -1);
        int oldBindPort = getListenPort(false);
        int oldEPort = _context.getProperty(PROP_EXTERNAL_PORT, -1);
        int port;
        if (oldIPort > 0)
            port = oldIPort;
        else if (oldBindPort > 0)
            port = oldBindPort;
        else
            port = oldEPort;

        if (!bindToAddrs.isEmpty() && _log.shouldWarn())
            _log.warn("Binding only to " + bindToAddrs);
        if (_log.shouldInfo())
            _log.info("Binding to port: " + port);

        return port;
    }

    /**
     * <p>Create UDP endpoints for the given bind addresses and port.
     *
     * @param bindToAddrs addresses to bind, empty means wildcard
     * @param port port to bind endpoints on
     */
    private void setupEndpoints(Set<InetAddress> bindToAddrs, int port) {
        if (_endpoints.isEmpty()) {
            if (bindToAddrs.isEmpty()) {
                UDPEndpoint endpoint = new UDPEndpoint(_context, this, port, null);
                _endpoints.add(endpoint);
                setMTU(null);
            } else {
                for (InetAddress addr : bindToAddrs) {
                    UDPEndpoint endpoint = new UDPEndpoint(_context, this, port, addr);
                    _endpoints.add(endpoint);
                    setMTU(addr);
                }
            }
        } else {
            for (UDPEndpoint endpoint : _endpoints) {
                if (endpoint.isIPv4()) {
                    endpoint.setListenPort(port);
                    break;
                }
            }
        }
    }

    /**
     * <p>The outbound queues SSU holds a message behind, for the severe-latency line
     * written by {@link TransportImpl}.
     * <p>Two waits sit under the router's send pool. Each endpoint has its own
     * sender and its own CoDel queue, so a backlog on one address delays that
     * address's transit traffic while the others look healthy; the depth is summed
     * because the send pool feeds all of them, and the delay is the worst of them.
     * <p>Behind that sits the per-peer message queue, and it is usually the one
     * holding a slow send: a peer whose window is closed, whose packets are
     * waiting for ACKs, or that is still being established keeps its messages
     * there while every sender queue is empty. Measured on a live router: 79
     * severe-latency lines, none of them carrying the sender clause, with the
     * messages queued between 60s and 5m. So the peer the message is going to is
     * named by the message, and its queue is reported beside the sender's.
     *
     * @param head the log line as built so far
     * @param msg the message whose slow send is being reported
     * @return the queue segments, inline or on a continuation line, empty when
     *         nothing of this transport's own is queued for that message
     * @since 0.9.72+
     */
    @Override
    protected String outboundQueueClause(String head, OutNetMessage msg) {
        int packets = 0;
        long delay = 0;
        for (UDPEndpoint endpoint : _endpoints) {
            UDPSender sender = endpoint.getSender();
            if (sender == null) {continue;}
            packets += sender.getQueueSize();
            long senderDelay = sender.getQueueDelay();
            if (senderDelay > delay) {delay = senderDelay;}
        }
        String rv = queueClause(packets, delay);
        RouterInfo tori = msg.getTarget();
        if (tori != null && tori.getIdentity() != null) {
            PeerState peer = getPeerState(tori.getIdentity().calculateHash());
            if (peer != null) {
                rv += peerQueueClause(peer.getOutboundMessageCount(),
                                      peer.getOldestOutboundLifetime());
            }
        }
        return queueReport(head, rv);
    }

    /**
     * <p>Initializes establishment and handler managers if missing.
     */
    private void initializeManagers() {
        if (_establisher == null)
            _establisher = new EstablishmentManager(_context, this);
        if (_handler == null)
            _handler = new PacketHandler(_context, this, _establisher, _testManager, _introManager);
    }

    /**
     * <p>
     * Starts all endpoints, returns the listen port of the first IPv4 endpoint started or -1 if none.
     *
     * @return new port that endpoints are listening on or -1
     */
    private int startEndpointsAndGetPort() {
        int newPort = -1;
        Iterator<UDPEndpoint> iterator = _endpoints.iterator();
        while (iterator.hasNext()) {
            UDPEndpoint endpoint = iterator.next();
            try {
                endpoint.startup();
                if (newPort < 0 && endpoint.isIPv4()) {
                    newPort = endpoint.getListenPort();
                }
                if (_log.shouldWarn())
                    _log.warn("Started " + endpoint);
            } catch (SocketException se) {
                iterator.remove();
                _log.error("Failed to start " + endpoint, se);
            }
        }
        return newPort;
    }

    /**
     * <p>Updates internal and external port config after successful endpoint startup.
     *
     * @param port previously requested port
     * @param newPort actual port endpoints listen on
     */
    private void updatePortsInConfig(int port, int newPort) {
        int oldIPort = _context.getProperty(PROP_INTERNAL_PORT, -1);
        int oldEPort = _context.getProperty(PROP_EXTERNAL_PORT, -1);
        if (newPort > 0 && (newPort != port || newPort != oldIPort)) {
            Map<String, String> changes = new HashMap<>();
            String sport = Integer.toString(newPort);
            changes.put(PROP_INTERNAL_PORT, sport);
            if (oldEPort <= 0)
                changes.put(PROP_EXTERNAL_PORT, sport);
            _context.router().saveConfig(changes, null);
        }
    }

    /**
     * <p>Starts fragment and packet components.
     */
    private void startupComponentServices() {
        _fragments.startup();
        _inboundFragments.startup();
        _pusher = new PacketPusher(_context, _fragments, _endpoints);
        _pusher.startup();
        _expireEvent.setIsAlive(true);
        _reachabilityStatus = Status.UNKNOWN;
        _testEvent.setIsAlive(true);
    }

    /**
     * <p>Configures external addresses and sets reachability status based on current state.
     *
     * @param newPort port that endpoints are listening on
     * @param bindToAddrs bind addresses provided
     */
    private void configureExternalAddressesAndStatus(int newPort, Set<InetAddress> bindToAddrs) {
        boolean v6only = getIPv6Config() == IPV6_ONLY;
        boolean save = _context.router().isHidden();
        Map<String, String> changes = save ? new HashMap<>(4) : null;

        if (newPort > 0 && bindToAddrs.isEmpty()) {
            boolean hasv6 = false;
            for (InetAddress ia : getSavedLocalAddresses()) {
                byte[] addr = ia.getAddress();
                String prop = addr.length == 4 ? PROP_IP : PROP_IPV6;
                String oldIP = save ? _context.getProperty(prop) : null;
                String newIP = Addresses.toString(addr);

                if (addr.length == 16) {
                    if (hasv6) continue;
                    hasv6 = true;

                    OrderedProperties localOpts = new OrderedProperties();
                    localOpts.setProperty(UDPAddress.PROP_PORT, String.valueOf(newPort));
                    localOpts.setProperty(UDPAddress.PROP_HOST, newIP);
                    RouterAddress local = new RouterAddress(getPublishStyle(), localOpts, DEFAULT_COST);
                    replaceCurrentExternalAddress(local, true);

                    if (isIPv6Firewalled()) {
                        setReachabilityStatus(Status.IPV4_UNKNOWN_IPV6_FIREWALLED, true);
                    } else if (_context.getBooleanProperty(PROP_IPV6_FIREWALLED)) {
                        setReachabilityStatus(Status.IPV4_UNKNOWN_IPV6_FIREWALLED, true);
                        _testEvent.forceRunSoon(true, v6only ? 10_000 : 60_000);
                    } else {
                        _lastInboundIPv6 = _context.clock().now();
                        setReachabilityStatus(Status.IPV4_UNKNOWN_IPV6_OK, true);
                        rebuildExternalAddress(newIP, newPort, false);
                        _testEvent.forceRunSoon(true, v6only ? 10_000 : 60_000);
                    }
                } else {
                    OrderedProperties localOpts = new OrderedProperties();
                    localOpts.setProperty(UDPAddress.PROP_PORT, String.valueOf(newPort));
                    localOpts.setProperty(UDPAddress.PROP_HOST, newIP);
                    RouterAddress local = new RouterAddress(getPublishStyle(), localOpts, DEFAULT_COST);
                    replaceCurrentExternalAddress(local, false);

                    if (isIPv4Firewalled()) {
                        setReachabilityStatus(Status.IPV4_FIREWALLED_IPV6_UNKNOWN);
                    } else {
                        setReachabilityStatus(Status.IPV4_OK_IPV6_UNKNOWN);
                        rebuildExternalAddress(newIP, newPort, false);
                        if (!v6only)
                            _testEvent.forceRunSoon(false, 10_000);
                    }
                }

                if (save && !newIP.equals(oldIP)) {
                    changes.put(prop, newIP);
                    if (addr.length == 4)
                        changes.put(PROP_IP_CHANGE, Long.toString(_context.clock().now()));
                    if (oldIP != null)
                        _context.router().eventLog().addEvent(EventLog.CHANGE_IP, newIP);
                }
            }
            if (save && changes != null && !changes.isEmpty())
                _context.router().saveConfig(changes, null);
        } else if (newPort > 0) { // bindToAddrs not empty
            for (InetAddress ia : bindToAddrs) {
                if (ia.getAddress().length == 16) {
                    _lastInboundIPv6 = _context.clock().now();
                    if (!isIPv6Firewalled())
                        setReachabilityStatus(Status.IPV4_UNKNOWN_IPV6_OK, true);
                } else {
                    if (!isIPv4Firewalled())
                        setReachabilityStatus(Status.IPV4_OK_IPV6_UNKNOWN);
                }
                rebuildExternalAddress(ia.getHostAddress(), newPort, false);
            }
            // TODO: IPv4/IPv6 binding edge cases
        } else { // newPort <= 0
            if ((!v6only && !isIPv4Firewalled()) || (v6only && !isIPv6Firewalled()))
                _testEvent.forceRunSoon(v6only, 10_000);
        }
    }

    /**
     * <p>Adjusts reachability status when IPv4 is firewalled.
     */
    private void adjustReachabilityForFirewalled() {
        if (isIPv4Firewalled()) {
            if (_lastInboundIPv6 > 0)
                setReachabilityStatus(Status.IPV4_FIREWALLED_IPV6_UNKNOWN);
            else
                setReachabilityStatus(Status.REJECT_UNSOLICITED);
        }
    }

    /** <p>Stop all UDP endpoints, handlers, and background threads. */
    public synchronized void shutdown() {
        if (_haveIPv6Address) {
            boolean fwOld = _context.getBooleanProperty(PROP_IPV6_FIREWALLED);
            boolean fwNew = STATUS_IPV6_FW_2.contains(_reachabilityStatus);
            if (fwOld != fwNew)
                _context.router().saveConfig(PROP_IPV6_FIREWALLED, Boolean.toString(fwNew));
        }
        stopCleanupJob();
        destroyAll();
        for (UDPEndpoint endpoint : _endpoints) {
            endpoint.shutdown();
        }
        _endpoints.clear();
        if (_handler != null)
            _handler.shutdown();
        if (_pusher != null)
            _pusher.shutdown();
        _fragments.shutdown();
        if (_establisher != null)
            _establisher.shutdown();
        _inboundFragments.shutdown();
        _expireEvent.setIsAlive(false);
        _testEvent.setIsAlive(false);
        _peersByRemoteHost.clear();
        _peersByIdent.clear();
        if (_peersByConnID != null)
            _peersByConnID.clear();
        if (_recentlyClosed != null)
            _recentlyClosed.clear();
        _dropList.clear();
        _introManager.reset();
        UDPPacket.clearCache();
        UDPAddress.clearCache();
        _lastInboundIPv6 = 0;
        if (_tuner != null)
            _tuner.shutdown();
    }

    /**
     * <p>The endpoint has failed. Remove it.
     *
     * @param endpoint the failed endpoint; dropping it rebuilds the external address advertisement
     * @since 0.9.16
     */
    public void fail(UDPEndpoint endpoint) {
        if (_endpoints.remove(endpoint)) {
            _log.log(Log.CRIT, "UDP port failure: " + endpoint);
            if (_endpoints.isEmpty()) {
                _log.log(Log.CRIT, "No more UDP sockets open");
                setReachabilityStatus(Status.HOSED);
            // TODO restart?
            }
            rebuildExternalAddress(endpoint.isIPv6());
        }
    }

    /**
     * <p>Check if inbound fragment handler is alive.
     *
     * @return true if the inbound fragment handler job is still running
     */
    private boolean isAlive() {
        return _inboundFragments.isAlive();
    }

    /**
     * <p>The static Intro key.
     *
     * @return null if not configured for SSU2
     * @since 0.9.54
     */
    byte[] getSSU2StaticIntroKey() {
        return _ssu2StaticIntroKey;
    }

    /**
     * <p>The static pub key.
     *
     * @return null if not configured for SSU2
     * @since 0.9.54
     */
    byte[] getSSU2StaticPubKey() {
        return _ssu2StaticPubKey;
    }

    /**
     * <p>The static priv key.
     *
     * @return null if not configured for SSU2
     * @since 0.9.54
     */
    byte[] getSSU2StaticPrivKey() {
        return _ssu2StaticPrivKey;
    }

    /**
     * <p>Which SSU2 handshake to attempt against Bob's SSU address, for our
     * outbound connections as Alice.
     *
     * @param addr the remote RouterAddress, whose transport style and options
     *             decide the version
     * @return 2 for plain SSU2, 3 for the NTSNTT hybrid, 4 for the MLKEM768
     *         hybrid, or 0 if no SSU2 handshake can be attempted
     * @since 0.9.54
     */
    int getSSUVersion(RouterAddress addr) {
        String style = addr.getTransportStyle();
        if (style.equals(STYLE)) {
            /* both SSU styles are accepted; the option checks below decide */
        } else if (style.equals(STYLE2)) {
            /* likewise accepted; the option checks below decide */
        } else {
            return 0;
        }
        String smtu = addr.getOption("mtu");
        int theirMtu = 0;
        if (smtu != null) {
            try {
                theirMtu = Integer.parseInt(smtu);
            } catch (NumberFormatException nfe) { /* treated as absent */ }
        }
        // Not addr.getHost(): an address that reaches us through introducers has
        // no host option at all, so the host string cannot say which family it
        // is, and every IPv6 introducer would be measured against the IPv4 MTU
        // floor. isIPv6() reads the caps option when there is no host.
        boolean ipv6 = TransportUtil.isIPv6(addr);
        return negotiateVersion(addr.getOption("v"), addr.getOption("pq"), addr.getOption("i"),
                                addr.getOption("s"), theirMtu, getSSU2MTU(ipv6), ipv6);
    }

    /**
     * <p>Is this version one whole entry of a comma-delimited version option? A
     * substring test reads a peer advertising pq=14 as offering hybrid 4, and
     * v=12 as offering version 2, and we then attempt a handshake the peer never
     * advertised. The delimiters are part of the match, so a list with a trailing
     * comma (v=2,) still matches, as does a single value with none (v=2).
     *
     * @param versions the option value, null if the option is absent
     * @param version the version to look for, as digits
     * @return true if it is one entry of the list
     * @since 0.9.72+
     */
    static boolean hasVersion(String versions, String version) {
        return versions != null && version != null &&
               (',' + versions + ',').contains(',' + version + ',');
    }

    /**
     * <p>Does this key option decode, and to the size the handshake needs? Checking
     * it here is what lets an unusable address be skipped rather than tried: the
     * same malformed option throws part-way through the handshake otherwise,
     * where it reads as a peer that does not support SSU2 instead of an address
     * we should never have selected.
     *
     * @param key the base64 option value, null if the option is absent
     * @param length the exact number of bytes it must decode to
     * @return true if it decodes to exactly that many bytes
     * @since 0.9.72+
     */
    static boolean isKeyOfLength(String key, int length) {
        byte[] decoded = Base64.decode(key);
        return decoded != null && decoded.length == length;
    }

    /**
     * <p>Which SSU2 handshake to attempt against a remote address, from the options
     * it advertises. The post-quantum hybrids need a larger packet than plain
     * SSU2, so the MTU both sides can carry decides which of them, if either, is
     * usable; the version and both keys have to be present and well-formed
     * before any handshake is attempted at all.
     *
     * @param v the v option, a comma-delimited version list, null if absent
     * @param pq the pq option, a comma-delimited list of post-quantum hybrids,
     *           null if the peer advertises none
     * @param introKey the i option, base64
     * @param staticKey the s option, base64
     * @param theirMtu the mtu option in bytes, 0 if absent or unparseable
     * @param ourMtu our MTU in bytes for the address's family, 0 if unavailable
     * @param ipv6 whether the address is IPv6, from {@link TransportUtil#isIPv6}
     *             so an introducer address with no host is read from its caps
     * @return 2 for plain SSU2, 3 for the NTSNTT hybrid, 4 for the MLKEM768
     *         hybrid, or 0 if no SSU2 handshake can be attempted
     * @since 0.9.72+
     */
    static int negotiateVersion(String v, String pq, String introKey, String staticKey,
                                int theirMtu, int ourMtu, boolean ipv6) {
        if (!hasVersion(v, SSU2_VERSION)) {
            // he does not advertise v=2, so no SSU2 handshake can be attempted
            return 0;
        }
        if (!isKeyOfLength(introKey, SSU2Util.INTRO_KEY_LEN) ||
            !isKeyOfLength(staticKey, SSU2Util.KEY_LEN)) {
            return 0;
        }
        if ((theirMtu != 0 && theirMtu < PeerState2.MIN_MTU) ||
            (ourMtu != 0 && ourMtu < PeerState2.MIN_MTU)) {
            // below the SSU2 floor on either side, so no SSU2 packet fits
            return 0;
        }
        if (hasVersion(pq, PQ_VERSION_MLKEM768)) {
            int min = ipv6 ? PeerState2.MIN_MLKEM768_IPV6_MTU : PeerState2.MIN_MLKEM768_IPV4_MTU;
            if ((theirMtu == 0 || theirMtu >= min) && (ourMtu == 0 || ourMtu >= min))
                return 4;
        }
        if (hasVersion(pq, PQ_VERSION_NTSNTT))
            return 3;
        return SSU2_INT_VERSION;
    }

    /**
     * <p>Add the required options to the properties for a SSU2 address.
     * Host/port must already be set in props if they are going to be.
     * Must only be called if SSU2 is enabled.
     *
     * @param props the address options to add the SSU2 intro key, static key
     *              and version entries to
     * @since 0.9.54
     */
    private void addSSU2Options(Properties props) {
        // Unlike in NTCP2, we need the intro key whether firewalled or not
        props.setProperty("i", _ssu2B64StaticIntroKey);
        if (_ssu2B64StaticPubKey != null) {
            props.setProperty("s", _ssu2B64StaticPubKey);
        }
        props.setProperty("v", SSU2_VERSION);
    }

    /**
     * <p>Published or requested port.
     *
     * @param ipv6 {@code true} for the IPv6 socket
     * @return the published port, else the requested port
     */
    int getExternalPort(boolean ipv6) {
        RouterAddress addr = getCurrentAddress(ipv6);
        if (addr != null) {
            int rv = addr.getPort();
            if (rv > 0)
                return rv;
        }
        return getRequestedPort(ipv6);
    }

    /**
     * <p>The port to advertise to a peer we are introducing, or to the introducer we
     * are asking: the port stored with the external address we are advertising,
     * because that is the mapping the peer has to reach. A firewalled router
     * publishes no port, so fall back to the published-or-requested port, never
     * to the local socket port - a NAT may have translated it.
     *
     * @param published the external address being advertised, null if none
     * @param externalPort the fallback port for that address family
     * @return the port to advertise, 0 or less if nothing is known
     * @since 0.9.72+
     */
    static int advertisedPort(RouterAddress published, int externalPort) {
        int port = published != null ? published.getPort() : 0;
        return port > 0 ? port : externalPort;
    }

    /**
     * <p>The port to advertise for one address family, see
     * {@link #advertisedPort(RouterAddress, int)}.
     *
     * @param published the external address being advertised, null if none
     * @param ipv6 {@code true} for the IPv6 socket
     * @return the port to advertise
     * @since 0.9.72+
     */
    int advertisedPort(RouterAddress published, boolean ipv6) {
        return advertisedPort(published, getExternalPort(ipv6));
    }

    /**
     * <p>Published IP, IPv4 only.
     * <p>
     * Reads the cached IPv4 address rather than scanning _currentAddresses,
     * so this does not take the address-list monitor. For the per-packet
     * comparison, prefer {@link #isCurrentIPv4(byte[])} over copying the array.
     *
     * @return a copy of the IP, or null if we have no IPv4 address
     * @since 0.9.2
     */
    byte[] getExternalIP() {
        return getCurrentIPv4();
    }

    /**
     * <p>For PeerTestManager.
     * @return {@code true} if we have a published IPv6 address
     * @since 0.9.30
     */
    boolean hasIPv6Address() {
        return _haveIPv6Address;
    }

    /**
     * <p>Is this IP too close to ours to trust it for
     * things like relaying?
     * @param ip IPv4 or IPv6
     * @return {@code true} if it shares our subnet prefix (2 bytes IPv4, 4 bytes IPv6)
     */
    boolean isTooClose(byte[] ip) {
        if (allowLocal())
            return false;
        byte[] myip = ip.length == 16 ? _lastOurIPv6 : _lastOurIPv4;
        if (myip == null)
            return false;
        if (ip.length == 4) {
            if (DataHelper.eq(ip, 0, myip, 0, 2))
                return true;
        } else if (ip.length == 16 && DataHelper.eq(ip, 0, myip, 0, 4)) {
            return true;
        }
        return false;
    }

    /**
     * <p>The current port of the first matching endpoint.
     * To be enhanced to handle multiple endpoints of the same type.
     *
     * @param ipv6 true to match an IPv6 endpoint, false for IPv4
     * @return port or -1
     */
    private int getListenPort(boolean ipv6) {
        for (UDPEndpoint endpoint : _endpoints) {
            if (((!ipv6) && endpoint.isIPv4()) ||
                (ipv6 && endpoint.isIPv6()))
                return endpoint.getListenPort();
       }
       return -1;
    }

    /**
     * <p>The current or configured internal IPv4 port.
     * UDPEndpoint should always be instantiated (and a random port picked if not configured)
     * before this is called, so the returned value should be &gt; 0
     * unless the endpoint failed to bind.
     * @return the requested port
     */
    @Override
    public int getRequestedPort() {
        return getRequestedPort(false);
    }

    /**
     * <p>The current or configured internal port.
     * UDPEndpoint should always be instantiated (and a random port picked if not configured)
     * before this is called, so the returned value should be &gt; 0
     * unless the endpoint failed to bind.
     *
     * @param ipv6 true to return the IPv6 port, false for IPv4
     * @return the requested port
     */
    private int getRequestedPort(boolean ipv6) {
        int rv = getListenPort(ipv6);
        if (rv > 0)
            return rv;
        // fallbacks
        rv = _context.getProperty(PROP_INTERNAL_PORT, -1);
        if (rv > 0)
            return rv;
        return _context.getProperty(PROP_EXTERNAL_PORT, -1);
    }

    /**
     * <p>Read the MTU of the interface the socket at addr is bound to, and cache it
     * as the SSU2 MTU for that family. A null address leaves both cached values
     * alone.
     * <p>The deprecated i2np.udp.mtu key short-circuits the read. That key sized
     * the SSU v1 packet builder, which this fork does not have, so setting it now
     * only skips the interface read: both SSU2 values stay at zero, which
     * {@link #getSSU2MTU(boolean)} reports as "unavailable" and a session starts at
     * the largest size this transport uses for the family.
     *
     * @param addr null ok
     * @since 0.9.2
     */
    private void setMTU(InetAddress addr) {
        // TODO remove config
        String p = _context.getProperty(PROP_DEFAULT_MTU);
        if (p != null) {
            try {
                // parsed, so the key is set and the interface read is skipped
                Integer.parseInt(p);
                return;
            } catch (NumberFormatException nfe) { /* ignored */ }
        }
        if (addr != null) {
            int mtussu2 = MTU.getMTU(addr, true);
            if (mtussu2 > 0 && mtussu2 < PeerState2.MIN_MTU) {
                _log.logAlways(Log.WARN, "Low MTU " + mtussu2 + " for interface " + addr + ", consider disabling SSU2");
                mtussu2 = PeerState2.MIN_MTU;
            }
            if (addr.getAddress().length == 16) {
                _mtu_ssu2_ipv6 = mtussu2;
            } else {
                _mtu_ssu2 = mtussu2;
            }
        }
    }

    /**
     * <p>The MTU for the socket interface, as read for the SSU2 session sizes.
     *
     * @param ipv6 true for IPv6, false for IPv4
     * @return limited to range PeerState2.MIN_MTU to PeerState2.MAX_MTU, or 0 if
     *         the interface MTU could not be read
     * @since 0.9.2, public since 0.9.31
     */
    public int getMTU(boolean ipv6) {
        // TODO multiple interfaces of each type
        return getSSU2MTU(ipv6);
    }

    /**
     * <p>The SSU2 MTU for the socket interface.
     * To be used as the "large" MTU.
     *
     * @param ipv6 true for IPv6, false for IPv4
     * @return limited to range PeerState2.MIN_MTU to PeerState2.LARGE_MTU, or 0 if unavailable
     * @since 0.9.55
     */
    public int getSSU2MTU(boolean ipv6) {
        return ipv6 ? _mtu_ssu2_ipv6 : _mtu_ssu2;
    }

    /**
     * <p>If we have received an inbound connection in the last 2 minutes, don't allow
     * our IP to change.
     */
    private static final int ALLOW_IP_CHANGE_INTERVAL = 2*60*1000;

    /**
     * <p>Inbound connection received, which locks our IP against changing for
     * {@link #ALLOW_IP_CHANGE_INTERVAL}.
     *
     * @param isIPv6 {@code true} for the IPv6 socket
     */
    void inboundConnectionReceived(boolean isIPv6) {
        if (isIPv6) {
            _lastInboundIPv6 = _context.clock().now();
            _context.statManager().addRateData("udp.inboundIPv6Conn", 1);
            // former workaround for lack of IPv6 peer testing
        } else {
            // Introduced connections are still inbound, this is not evidence
            // that we are not firewalled.
            // Router clock, not the OS clock: the reachability inference compares
            // this against clock().now(), and an OS clock running hours ahead
            // reads as an inbound connection we never had
            _lastInboundReceivedOn = _context.clock().now();
            _context.statManager().addRateData("udp.inboundIPv4Conn", 1);
        }
    }

    /**
     * <p>When an inbound connection last arrived on that family.
     *
     * @param isIPv6 true for the IPv6 family
     * @return the time on the router clock, or 0 or less if there has been none
     * @since 0.9.72+
     */
    long getInboundConnectionLastReceived(boolean isIPv6) {
        return isIPv6 ? _lastInboundIPv6 : _lastInboundReceivedOn;
    }

    /**
     * <p>Whether a reachability test that found no peer to test with is evidence
     * that this family is firewalled rather than that we are merely short of peers.
     * It is, when the router has been up for ten minutes, has fewer than
     * {@value #MIN_PEERS_FOR_TEST} peers, has received nothing inbound on that
     * family for that long, and its current status is one in which a failed
     * test says something - see {@code STATUS_IPV4_NO_PEER_FW} and
     * {@code STATUS_IPV6_NO_PEER_FW}. A router that can be reached still gets inbound
     * connections even with few peers, so the silence is what makes "nobody to test"
     * meaningful; it is how a completely broken IPv6 gets caught.
     *
     * @param isIPv6 true for the family the test was run on
     * @return true to report that family as firewalled
     * @since 0.9.72+
     */
    boolean noPeersMeansFirewalled(boolean isIPv6) {
        return noPeersMeansFirewalled(getReachabilityStatus(), isIPv6, countPeers(), _context.router().getUptime(),
                                      getInboundConnectionLastReceived(isIPv6), _context.clock().now());
    }

    /**
     * <p>The decision behind {@link #noPeersMeansFirewalled(boolean)}, with every
     * input passed in so it can be tested without a transport.
     *
     * @param current the current reachability status
     * @param isIPv6 true for the family the test was run on
     * @param peerCount peers this transport currently has
     * @param uptime how long the router has been up, in ms
     * @param lastInbound when an inbound connection last arrived on that family,
     *                    or 0 or less if none ever has
     * @param now the current time on the router clock
     * @return true to report that family as firewalled
     * @since 0.9.72+
     */
    static boolean noPeersMeansFirewalled(Status current, boolean isIPv6, int peerCount, long uptime,
                                          long lastInbound, long now) {
        Set<Status> group = isIPv6 ? STATUS_IPV6_NO_PEER_FW : STATUS_IPV4_NO_PEER_FW;
        return group.contains(current) &&
               peerCount < MIN_PEERS_FOR_TEST &&
               uptime > NO_PEER_EVIDENCE_MS &&
               lastInbound + NO_PEER_EVIDENCE_MS < now;
    }

    /** <p>True once the IPv4 address has been reported, to stop repeats. */
    private boolean gotIPv4Addr = false;
    /** <p>True once the IPv6 address has been reported, to stop repeats. */
    private boolean gotIPv6Addr = false;

    /**
     * <p>From config, UPnP, local i/f, ...
     * Not for info received from peers - see externalAddressReceived(Hash, ip, port).
     *
     * @param source as defined in Transport.SOURCE_xxx
     * @param ip publicly routable IPv4 or IPv6, null ok
     * @param port 0 if unknown
     */
    @Override
    public void externalAddressReceived(Transport.AddressSource source, byte[] ip, int port) {
        if (_log.shouldWarn())
            _log.warn(receivedAddressRow(source.display(), ip, port));
        if (ip == null)
            return;
        // this is essentially isValid(ip), but we can't use that because
        // _haveIPv6Address is not set yet
        if (!(isPubliclyRoutable(ip) || allowLocal())) {
            if (_log.shouldWarn())
                _log.warn("Invalid address " + formatIPPort(ip, port) + " from " + source.display());
            return;
        }
        if (source == SOURCE_INTERFACE && ip.length == 16) {
            // NOW we can set it, it's a valid v6 address
            // (we don't want to set this for Teredo, 6to4, ...)
            _haveIPv6Address = true;
        }
        if (source == SOURCE_UPNP)
            _haveUPnP = true;
        if (explicitAddressSpecified())
            return;
        String sources = _context.getProperty(PROP_SOURCES, DEFAULT_SOURCES);
        if (!sources.contains(source.toConfigString()))
            return;
        if (!isAlive()) {
            if (source == SOURCE_INTERFACE || source == SOURCE_UPNP) {
                try {
                    InetAddress ia = InetAddress.getByAddress(ip);
                    saveLocalAddress(ia);
                    setMTU(ia);
                } catch (UnknownHostException uhe) { /* ignored */ }
            }
            return;
        }
        if (source == SOURCE_INTERFACE) {
            // temp prevent multiples
            if (ip.length == 4) {
                if (gotIPv4Addr)
                    return;
                else
                    gotIPv4Addr = true;
            } else if (ip.length == 16) {
                if (gotIPv6Addr)
                    return;
                else
                    gotIPv6Addr = true;
            }
        }
        if ((source == SOURCE_INTERFACE || source == SOURCE_UPNP) &&
            _context.router().isHidden()) {
            // Update some config variables and event logs,
            // because changeAddress() below won't do that for hidden mode
            // because rebuildExternalAddress() always returns null.
            String prop = ip.length == 4 ? PROP_IP : PROP_IPV6;
            String oldIP = _context.getProperty(prop);
            String newIP = Addresses.toString(ip);
            if (!newIP.equals(oldIP)) {
                Map<String, String> changes = new HashMap<>(2);
                changes.put(prop, newIP);
                if (ip.length == 4)
                    changes.put(PROP_IP_CHANGE, Long.toString(_context.clock().now()));
                _context.router().saveConfig(changes, null);
                if (oldIP != null)
                    _context.router().eventLog().addEvent(EventLog.CHANGE_IP, newIP);
            }
        }
        boolean changed = changeAddress(ip, port);
        // Assume if we have an interface with a public IP that we aren't firewalled.
        // If this is wrong, the peer test will figure it out and change the status.
        if (changed && source == SOURCE_INTERFACE) {
            if (ip.length == 4) {
                if (!isIPv4Firewalled())
                    setReachabilityStatus(Status.IPV4_OK_IPV6_UNKNOWN);
            } else if (ip.length == 16) {
                // TODO if we start periodically scanning our interfaces (we don't now),
                // this will set non-firewalled every time our IPv6 address changes
                if (!isIPv6Firewalled())
                    setReachabilityStatus(Status.IPV4_UNKNOWN_IPV6_OK, true);
            }
        }
    }

    /**
     * <p>Callback from UPnP.
     * If we we have an IP address and UPnP claims success, believe it.
     * If this is wrong, the peer test will figure it out and change the status.
     * Don't do anything if UPnP claims failure.
     */
    @Override
    public void forwardPortStatus(byte[] ip, int port, int externalPort, boolean success, String reason) {
        if (success)
            _haveUPnP = true;
        if (_log.shouldWarn()) {
            if (success)
                _log.warn("UPnP has opened the SSU port: " + port + " via " + Addresses.toString(ip, externalPort));
            else
                _log.warn("UPnP has failed to open the SSU port: " + Addresses.toString(ip, externalPort) + " reason: " + reason);
        }
        if (success && ip != null) {
            if (ip.length == 4) {
                if (getCurrentExternalAddress(false) != null && !isIPv4Firewalled())
                    setReachabilityStatus(Status.IPV4_OK_IPV6_UNKNOWN);
            } else if (ip.length == 16) {
                boolean fwOld = _context.getBooleanProperty(PROP_IPV6_FIREWALLED);
                if (!fwOld)
                    _context.router().saveConfig(PROP_IPV6_FIREWALLED, "false");
                if (!isIPv6Firewalled())
                    setReachabilityStatus(Status.IPV4_UNKNOWN_IPV6_OK, true);
            }
        }
    }

    /**
     * <p>Someone we tried to contact gave us what they think our IP address is.
     * Right now, we just blindly trust them, changing our IP and port on a
     * whim.  this is not good ;)
     * <p>
     * Slight enhancement - require two different peers in a row to agree
     * <p>
     * Todo:
     * - Much better tracking of troublemakers
     * - Disable if we have good local address or UPnP
     * - This gets harder if and when we publish multiple addresses, or IPv6.
     *
     * @param from Hash of inbound destination
     * @param hisIP the IP of the peer telling us
     * @param ourIP publicly routable IPv4 or IPv6 only, non-null
     * @param ourPort &gt;= 1024
     */
    void externalAddressReceived(Hash from, byte[] hisIP, byte[] ourIP, int ourPort) {
        boolean isValid = isValid(ourIP) &&
                          TransportUtil.isValidPort(ourPort);
        boolean explicitSpecified = explicitAddressSpecified();
        boolean inboundRecent;
        if (ourIP == null) return;
        boolean isIPv6 = ourIP.length == 16;
        if (!isIPv6)
            inboundRecent = _lastInboundReceivedOn + ALLOW_IP_CHANGE_INTERVAL > _context.clock().now();
        else
            inboundRecent = _lastInboundIPv6 + ALLOW_IP_CHANGE_INTERVAL > _context.clock().now();
        if (_log.shouldInfo())
            _log.info("External address received from [" + from.toShortBase64() + "] -> " +
                      Addresses.toString(ourIP, ourPort) +
                      "\n* Valid: " + (isValid ? "Yes" : "No") +
                      " * Explicit address configured: " + (explicitSpecified ? "Yes" : "No") +
                      " * Recent inbound: " + (inboundRecent ? "Yes" : "No") +
                      " * Status: " + _reachabilityStatus);

        if (explicitSpecified)
            return;
        String sources = _context.getProperty(PROP_SOURCES, DEFAULT_SOURCES);
        if (!sources.contains("ssu"))
            return;

        if (!isValid) {
            // ignore them
            // ticket #2467 natted to an invalid port
            // if the port is the only issue, don't call markUnreachable()
            if (ourPort < 1024 || ourPort > 65535 || !isValid(ourIP)) {
                if (_log.shouldWarn()) {
                    _log.warn("[" + from.toShortBase64() + "] reported our address as invalid -> Marking it unreachable"
                              + "\n* Address: " + Addresses.toString(ourIP, ourPort));
                }
            markUnreachable(from);
            } else {
                _log.logAlways(Log.WARN, "[" + from.toShortBase64() + "] reported our port as invalid: "
                                         + ourPort
                                         + "\n* Check the NAT/firewall configuration, the IANA recommended dynamic outside port range is 49152-65535");
            }
            _context.banlist().banlistRouter(from, "Reported our IP/port as invalid", STYLE);
            _banLogger.logBan(from, _context, "Reported our IP/port as invalid", 4*60*60*1000L);
            return;
        }

        RouterAddress addr = getCurrentExternalAddress(isIPv6);
        if (inboundRecent && addr != null && addr.getPort() > 0 && addr.getHost() != null) {
            // Note that this fails us if we switch from one IP to a second, then back to the first,
            // as some routers still have the first IP and will successfully connect,
            // leaving us thinking the second IP is still good.
            if (_log.shouldDebug())
                _log.debug("Ignoring IP address suggestion as we have received an inbound connection recently");
            return;
        }

        boolean changeIt = false;
        Hash lastFrom = null;
        synchronized(this) {
            if (!isIPv6) {
                if (from.equals(_lastFromv4))
                    return;
                if (!eq(_lastOurIPv4, _lastOurPortv4, ourIP, ourPort)) {
                    if (_log.shouldInfo())
                        _log.info("Router [" + from.toShortBase64() + "] told us we have a new IP/port ("
                                  + Addresses.toString(ourIP, ourPort) + ") -> Waiting for a second opinion");
                } else {
                    if (!DataHelper.eq(_lastFromIPv4, 0, hisIP, 0, 2)) {
                        changeIt = true;
                        lastFrom = _lastFromv4;
                    }
                }
                _lastFromv4 = from;
                _lastFromIPv4 = hisIP;
                _lastOurIPv4 = ourIP;
                _lastOurPortv4 = ourPort;
            } else {
                if (from.equals(_lastFromv6))
                    return;
                if (!eq(_lastOurIPv6, _lastOurPortv6, ourIP, ourPort)) {
                    if (_log.shouldInfo())
                        _log.info("Router [" + from.toShortBase64() + "] told us we have a new IP/port ("
                                  + Addresses.toString(ourIP, ourPort) + ") -> Waiting for a second opinion");
                } else {
                    if (!DataHelper.eq(_lastFromIPv6, 0, hisIP, 0, 4)) {
                        changeIt = true;
                        lastFrom = _lastFromv6;
                    }
                }
                _lastFromv6 = from;
                _lastFromIPv6 = hisIP;
                _lastOurIPv6 = ourIP;
                _lastOurPortv6 = ourPort;
            }
        }
        if (changeIt) {
            if (_log.shouldInfo())
                _log.info("Routers [" + from.toShortBase64() + "] and [" + lastFrom.toShortBase64() +
                          "] agree our address is " + Addresses.toString(ourIP, ourPort));
            if (_haveUPnP || isIPv6)
                ourPort = 0;
            changeAddress(ourIP, ourPort);
        }
    }

    /**
     * <p>Updates the external IP address and/or port based on feedback from a peer.
     * This is used when a peer reports our external address, or when we detect a change.
     *
     * @param ourIP the new IP address (IPv4 or IPv6)
     * @param ourPort the new port number, or 0 to keep the current port
     * @return true if the address was successfully updated
     */
    private boolean changeAddress(byte[] ourIP, int ourPort) {
        boolean updated = false;
        boolean fireTest = false;

        boolean isIPv6 = ourIP.length == 16;
        // this defaults to true when we are firewalled or unknown and false otherwise.
        boolean fixedPort = getIsPortFixed(isIPv6);

        /** <p>Lock for rebuilding external address. */
        synchronized (_rebuildLock) {
            RouterAddress current = getCurrentExternalAddress(isIPv6);
            byte[] externalListenHost = current != null ? current.getIP() : null;
            int externalListenPort = current != null ? current.getPort() : getRequestedPort(isIPv6);

            if (_log.shouldDebug()) {
                _log.debug("Considering an external address change -> Status: " + _reachabilityStatus +
                          "\n* Old: " + Addresses.toString(externalListenHost, externalListenPort) +
                          " * New: " + Addresses.toString(ourIP, ourPort));
            }

            if (shouldOverrideReportedPort(fixedPort, externalListenPort, ourPort))
                ourPort = externalListenPort;

                if (isAddressChange(externalListenHost, externalListenPort, ourIP, ourPort)) {
                    boolean rebuild = true;
                    if (isIPv6) {
                        // For IPv6, we only accept changes if this is one of our local addresses
                        if (!isLocalAddress(ourIP)) {
                            if (_log.shouldInfo())
                                _log.info("New IPv6 address received but not one of our local addresses: " + Addresses.toString(ourIP));
                            return false;
                        }
                        if (STATUS_IPV6_FW_2.contains(_reachabilityStatus)) {
                            // If we were firewalled before, let's assume we're still firewalled.
                            // Save the new IP and fire a test
                            String oldIP = _context.getProperty(PROP_IPV6);
                            String newIP = Addresses.toString(ourIP);
                            if (!newIP.equals(oldIP)) {
                                Map<String, String> changes = new HashMap<>(1);
                                changes.put(PROP_IPV6, newIP);
                                _context.router().saveConfig(changes, null);
                                if (oldIP != null) {
                                    _context.router().eventLog().addEvent(EventLog.CHANGE_IP, newIP);
                                }
                                // save the external address but don't publish it
                                OrderedProperties localOpts = new OrderedProperties();
                                localOpts.setProperty(UDPAddress.PROP_PORT, String.valueOf(ourPort));
                                localOpts.setProperty(UDPAddress.PROP_HOST, newIP);
                                RouterAddress local = new RouterAddress(getPublishStyle(), localOpts, DEFAULT_COST);
                                replaceCurrentExternalAddress(local, true);
                                if (_log.shouldWarn())
                                    _log.warn("New IPv6 address -> Assuming still firewalled * Address: " +
                                              newIP + ":" + ourPort);
                            } else {
                                if (_log.shouldInfo())
                                    _log.info("Same IPv6 address -> Assuming still firewalled * Address: " +
                                              newIP + ":" + ourPort);
                                return false;
                            }
                            rebuild = false;
                            fireTest = true;
                        }
                    }

                    // they told us something different and our tests are either old or failing
                    if (rebuild) {
                            if (shouldSaveExternalPort(externalListenPort, ourPort,
                                                       _context.getProperty(PROP_EXTERNAL_PORT, 0))) {
                                // save the external port setting only
                                _context.router().saveConfig(PROP_EXTERNAL_PORT, Integer.toString(ourPort));
                                _context.router().eventLog().addEvent(EventLog.CHANGE_PORT, "IPv" +
                                                                                            (isIPv6 ? '6' : '4') +
                                                                                            " port " + ourPort);
                            }

                            // flush SSU2 tokens
                            if (ourPort != externalListenPort) {
                                _establisher.portChanged();
                            } else if (isIPChange(externalListenHost, ourIP)) {
                                _establisher.ipChanged(isIPv6);
                            }

                            if (_log.shouldWarn())
                                _log.warn("Trying to change our external address to " +
                                          Addresses.toString(ourIP, ourPort));
                            RouterAddress newAddr = rebuildExternalAddress(ourIP, ourPort, true);
                            updated = newAddr != null;
                    }
                } else {
                    // matched what we expect
                    if (_log.shouldInfo())
                        _log.info("Not updating our external address -> Matches the existing one");
                }
        }

        if (fireTest) {
            _context.statManager().addRateData("udp.addressTestInsteadOfUpdate", 1);
            _testEvent.forceRunImmediately(isIPv6);
        } else if (updated) {
            _context.statManager().addRateData("udp.addressUpdated", 1);
            Map<String, String> changes = new HashMap<>();
            if (!isIPv6 && !fixedPort)
                changes.put(PROP_EXTERNAL_PORT, Integer.toString(ourPort));
            // Queue a country code lookup of the new IP
            _context.commSystem().queueLookup(ourIP);
            // store these for laptop-mode (change ident on restart... or every time... when IP changes)
            // IPV4 ONLY
            String oldIP = _context.getProperty(PROP_IP);
            String newIP = Addresses.toString(ourIP);
            if (!isIPv6 && !newIP.equals(oldIP)) {
                long lastChanged = parseLastAddressChange(_context.getProperty(PROP_IP_CHANGE));
                long now = _context.clock().now();

                changes.put(PROP_IP, newIP);
                changes.put(PROP_IP_CHANGE, Long.toString(now));
                _context.router().saveConfig(changes, null);

                if (oldIP != null) {
                    _context.router().eventLog().addEvent(EventLog.CHANGE_IP, newIP);
                }

                // laptop mode
                // For now, only do this at startup
                if (shouldRestartForLaptopMode(oldIP,
                                               SystemVersion.hasWrapper(),
                                               _context.getBooleanProperty(PROP_LAPTOP_MODE),
                                               lastChanged, now,
                                               _context.router().getUptime())) {
                    _log.logAlways(Log.WARN, "IP changed -> Restarting with a new identity and port");
                    // this removes the UDP port config
                    _context.router().killKeys();
                    // do we need WrapperManager.signalStopped() like in ConfigServiceHandler ???
                    // without it, the wrapper complains "shutdown unexpectedly"
                    // but we can't have that dependency in the router
                    _context.router().shutdown(Router.EXIT_HARD_RESTART);
                    // doesn't return
                }
            } else if (!isIPv6 && !fixedPort) {
                // save PROP_EXTERNAL_PORT
                _context.router().saveConfig(changes, null);
            } else if (isIPv6) {
                oldIP = _context.getProperty(PROP_IPV6);
                if (!newIP.equals(oldIP)) {
                    changes.put(PROP_IPV6, newIP);
                    _context.router().saveConfig(changes, null);
                    if (oldIP != null) {
                        _context.router().eventLog().addEvent(EventLog.CHANGE_IP, newIP);
                    }
                }
            }
            // deadlock thru here ticket #1699
            // this causes duplicate publish, REA() call above calls rebuildRouterInfo
            _testEvent.forceRunImmediately(isIPv6);
        }
        return updated;
    }

    /**
     * <p>Whether the reported (peer-observed) port should be discarded in favour
     * of the currently configured external listen port.
     * <p>
     * The port is pinned when the operator fixed it ({@code fixedPort} with a
     * known listen port) or when the peer reported no port at all.
     *
     * @param fixedPort true if the transport runs with a fixed port
     * @param externalListenPort current external listen port
     * @param reportedPort port reported by the peer (may be &lt;= 0)
     * @return true if {@code reportedPort} must be discarded
     * @since 0.9.71+
     */
    static boolean shouldOverrideReportedPort(boolean fixedPort, int externalListenPort, int reportedPort) {
        return (fixedPort && externalListenPort > 0) || reportedPort <= 0;
    }

    /**
     * <p>Whether the peer-reported address differs from the current external
     * address and is worth acting on. A reported port of 0 means "keep the
     * current port", so a zero port is never an address change.
     *
     * @param externalListenHost current external host, may be null
     * @param externalListenPort current external port
     * @param ourIP reported host (IPv4 or IPv6)
     * @param ourPort reported port, 0 = keep current
     * @return true if the address pair should be updated
     * @since 0.9.71+
     */
    static boolean isAddressChange(byte[] externalListenHost, int externalListenPort, byte[] ourIP, int ourPort) {
        return ourPort > 0 && !eq(externalListenHost, externalListenPort, ourIP, ourPort);
    }

    /**
     * <p>Whether the reported host differs from the current external host.
     *
     * @param externalListenHost current external host, may be null
     * @param ourIP host address the peer reported for us
     * @return true if the host differs
     * @since 0.9.71+
     */
    static boolean isIPChange(byte[] externalListenHost, byte[] ourIP) {
        return externalListenHost != null && !DataHelper.eq(ourIP, externalListenHost);
    }

    /**
     * <p>Whether a peer-reported external port change should be persisted to the
     * configuration. The configured external port (explicit operator setting)
     * takes precedence over any report and is never overwritten.
     *
     * @param externalListenPort current external listen port
     * @param ourPort port the peer reported for us
     * @param configuredExternalPort externally configured port, 0 if none
     * @return true if the reported port must be persisted
     * @since 0.9.71+
     */
    static boolean shouldSaveExternalPort(int externalListenPort, int ourPort, int configuredExternalPort) {
        return externalListenPort > 0 && ourPort > 0 &&
               externalListenPort != ourPort && configuredExternalPort != ourPort;
    }

    /**
     * <p>Whether the configured IP change rate and startup window require a
     * hard restart with a fresh identity (laptop mode).
     *
     * @param oldIP the previously configured IP, null if never set
     * @param hasWrapper true if running under the service wrapper
     * @param laptopMode true if the {@code i2np.laptopMode} property is set
     * @param lastChanged ms of the previous IP change, 0 if unknown
     * @param now current time ms
     * @param uptime router uptime ms
     * @return true if the router should restart with a new identity
     * @since 0.9.71+
     */
    static boolean shouldRestartForLaptopMode(String oldIP, boolean hasWrapper, boolean laptopMode,
                                              long lastChanged, long now, long uptime) {
        return oldIP != null && hasWrapper && laptopMode &&
               now - lastChanged > 10*60*1000L && uptime < 10*60*1000L;
    }

    /**
     * <p>Parse the stored last-IP-change timestamp, tolerating garbage.
     *
     * @param value the property value, may be null or non-numeric
     * @return the timestamp in ms, or 0 when unset or unparsable
     * @since 0.9.71+
     */
    static long parseLastAddressChange(String value) {
        if (value == null)
            return 0;
        try {return Long.parseLong(value);}
        catch (NumberFormatException nfe) {return 0;}
    }

    /**
     * <p>Whether the given IP is one of this host's local addresses.
     *
     * @param ip absolute IPv4 or IPv6 address bytes, may be null
     * @return true if it matches a local interface address
     * @since 0.9.71+
     */
    static boolean isLocalAddress(byte[] ip) {
        return Addresses.getAddresses(false, true).contains(Addresses.toString(ip));
    }

    /**
     * <p>Compare two address and port pairs for equality; either address may be null.
     *
     * @param laddr local address, may be null
     * @param lport local port, 0-65535
     * @param raddr remote address, may be null
     * @param rport remote port, 0-65535
     * @return true if the ports are equal and the addresses are equal, with
     *         null addresses equal only when both are null
     */
    private static final boolean eq(byte[] laddr, int lport, byte[] raddr, int rport) {
        return (rport == lport) && DataHelper.eq(laddr, raddr);
    }

    /**
     * <p>An IPv6 address is only valid if we are configured to support IPv6
     * AND we have a public IPv6 address.
     *
     * @param addr may be null, returns false
     * @return true if valid
     */
    public final boolean isValid(byte[] addr) {
        if (addr == null) return false;
        if (isPubliclyRoutable(addr) &&
            (addr.length != 16 || _haveIPv6Address))
            return true;
        return allowLocal();
    }

    /**
     * <p>Was true before 0.9.2
     * Now false if we need introducers (as perhaps that's why we need them,
     * our firewall is changing our port), unless overridden by the property.
     * We must have an accurate external port when firewalled, or else
     * our signature of the SessionCreated packet will be invalid.
     * <p>
     * As of 0.9.58, returns false if status is UNKNOWN.
     *
     * @param isIPv6 true to evaluate the IPv6 reachability status, false for IPv4
     * @return true if our port is fixed and stable, false if we are firewalled
     *         or the status for that family is unknown
     */
    private boolean getIsPortFixed(boolean isIPv6) {
        String prop = _context.getProperty(PROP_FIXED_PORT);
        if (prop != null)
            return Boolean.parseBoolean(prop);
        Status status = getReachabilityStatus();
        if (isIPv6) {
            if (STATUS_IPV6_UNK.contains(status))
                return false;
            return !STATUS_IPV6_FW.contains(status);
        } else {
            if (STATUS_IPV4_UNK.contains(status))
                return false;
            return !STATUS_IPV4_FW.contains(status);
        }
    }

    /**
     * <p>
     * Retrieves the current connection state for a peer identified by their remote host and port.
     *
     * @param hostInfo the remote host and port of the peer
     * @return the peer state, or null if not found
     */
    PeerState getPeerState(RemoteHostId hostInfo) {
        return _peersByRemoteHost.get(hostInfo);
    }

    /**
     * <p>The peer state for the peer with the given ident, or null
     * if no state exists.
     *
     * @param remotePeer the router identity hash
     * @return the peer state, or null if none exists
     */
    PeerState getPeerState(Hash remotePeer) {
        return _peersByIdent.get(remotePeer);
    }

    /**
     * <p>Measured round trip time to a peer over SSU.
     * <p>PeerState seeds its RTT at 0 and only assigns a real value from an
     * observed round trip, so 0 here means the session has not measured yet.
     * Callers treat that as unknown, not as an impossibly good peer.
     *
     * @param peer the peer to measure
     * @return the measured RTT in ms, or 0 if there is no session or none measured
     * @since 0.9.71+
     */
    @Override
    public int getEstimatedRTT(Hash peer) {
        PeerState state = getPeerState(peer);
        return (state != null) ? state.getRTT() : 0;
    }

    /**
     * <p>When {@link #getEstimatedRTT(Hash)} was measured, on the router clock.
     * <p>Always {@link #RTT_TIME_CURRENT}: SSU refreshes a session's RTT on
     * every acknowledgement, so whatever this returns was measured by traffic
     * the session is carrying now. There is no reading here that can go stale
     * while a session is alive, which is the property NTCP2 lacks.
     *
     * @param peer the peer to report on
     * @return {@link #RTT_TIME_CURRENT}, always
     * @since 0.9.71+
     */
    @Override
    public long getEstimatedRTTTime(Hash peer) {
        return RTT_TIME_CURRENT;
    }

    /**
     * <p>Peer state by SSU2 connection ID.
     *
     * @param rcvConnID the receive connection ID of the session
     * @return the peer state, or null if none exists
     * @since 0.9.55
     */
    PeerState2 getPeerState(long rcvConnID) {
        return _peersByConnID.get(Long.valueOf(rcvConnID));
    }

    /**
     * <p>Was the state for this SSU2 receive connection ID recently closed?
     * <p>Lock-free, and it does not disturb the LRU order - see
     * {@link RecentlyClosed}, which is what keeps both of those true of a lookup
     * reached from the receive path at a rate an attacker sets. A reader that
     * took the published copy before a change may name a peer that was dropped a
     * moment earlier; that state's own kill timer and the destroy path both cope
     * with a packet arriving afterwards.
     *
     * @param rcvConnID the receive connection ID of the closed session
     * @return the destroyed state, or null if the ID is not in the recent list
     * @since 0.9.56
     */
    PeerStateDestroyed getRecentlyClosed(long rcvConnID) {
        return _recentlyClosed.get(rcvConnID);
    }

    /**
     * <p>Start listening for packets on a destroyed connection.
     *
     * @param peer the destroyed session to keep reachable
     * @since 0.9.57
     */
    void addRecentlyClosed(PeerStateDestroyed peer) {
        _recentlyClosed.put(peer.getRcvConnID(), peer);
    }

    /**
     * <p>Stop listening for packets on a destroyed connection.
     *
     * @param peer the destroyed session to stop tracking
     * @since 0.9.57
     */
    void removeRecentlyClosed(PeerStateDestroyed peer) {
        _recentlyClosed.remove(peer.getRcvConnID());
    }

    /**
     * <p>For /peers UI only. Not a public API, not for external use.
     *
     * @return not a copy, do not modify
     * @since 0.9.31
     */
    public Collection<PeerState> getPeers() {
        return _peersByIdent.values();
    }

    /** <p>Identities of all currently established peers. */
    public List<Hash> getEstablished() {
        return new ArrayList<>(_peersByIdent.keySet());
    }

    /**
     * <p>Remove and add to peersByRemoteHost map.
     * @param peer the peer whose port changed
     * @param newPort the peer's new port
     * @since 0.9.3
     */
    void changePeerPort(PeerState peer, int newPort) {
        // this happens a lot
        int oldPort;
        /** <p>Add/drop lock. */
        synchronized (_addDropLock) {
            oldPort = peer.getRemotePort();
            if (oldPort != newPort) {
                _peersByRemoteHost.remove(peer.getRemoteHostId());
                peer.changePort(newPort);
                _peersByRemoteHost.put(peer.getRemoteHostId(), peer);
            }
        }
        if (_log.shouldInfo() && oldPort != newPort)
            _log.info("Changed port from " + oldPort + " to " + newPort + " for " + peer.toShortString());
    }

    /**
     * <p>Remove and add to peersByRemoteHost map.
     * @param peer the peer whose address changed
     * @param newAddress the peer's new IP and port
     * @since 0.9.56
     */
    void changePeerAddress(PeerState2 peer, RemoteHostId newAddress) {
        RemoteHostId oldAddress;
        /** <p>Add/drop lock. */
        synchronized (_addDropLock) {
            oldAddress = peer.getRemoteHostId();
            if (!oldAddress.equals(newAddress)) {
                _peersByRemoteHost.remove(oldAddress);
                peer.changeAddress(newAddress);
                _peersByRemoteHost.put(newAddress, peer);
            }
        }
        if (_log.shouldInfo() && !oldAddress.equals(newAddress))
            _log.info("Changed address from " + oldAddress + " to " + newAddress + " for " + peer.toShortString());
    }

    /**
     * <p>For IntroductionManager.
     * @return may be null if not started
     * @since 0.9.2
     */
    EstablishmentManager getEstablisher() {
        return _establisher;
    }

    /**
     * <p>Adds a new peer state or replaces an existing one if the peer identity or address changes.
     * This method ensures thread-safe updates to internal peer tracking maps.
     *
     * @param peer the peer state to add or update
     * @return true if the peer was successfully added or updated
     */
    boolean addRemotePeerState(PeerState peer) {
        if (_log.shouldDebug())
            _log.debug("Adding remote peer state -> Peer: " + peer);
        synchronized(_addDropLock) {
            return locked_addRemotePeerState(peer);
        }
    }

    /**
     * <p>Adds a connected peer under the add/drop lock.
     *
     * @param peer the peer to add
     * @return true if it was added
     */
    private boolean locked_addRemotePeerState(PeerState peer) {
        Hash remotePeer = peer.getRemotePeer();
        long oldEstablishedOn = -1;
        PeerState oldPeer = null;
        if (remotePeer != null) {
            oldPeer = _peersByIdent.put(remotePeer, peer);
            if ( (oldPeer != null) && (oldPeer != peer) ) {
                // this happens a lot
                if (_log.shouldInfo())
                    _log.info(alreadyConnectedLine("PBID", oldPeer.shortRouterTag(),
                                                   oldPeer.getRemoteHostId().toString(),
                                                   peer.shortRouterTag(),
                                                   peer.getRemoteHostId().toString()));
                // transfer over the old state/inbound message fragments/etc
                peer.loadFrom(oldPeer);
                oldEstablishedOn = oldPeer.getKeyEstablishedTime();
            }
        }

        PeerState2 state2 = (PeerState2) peer;
        _peersByConnID.put(Long.valueOf(state2.getRcvConnID()), state2);

        RemoteHostId remoteId = peer.getRemoteHostId();
        if (oldPeer != null) {
            sendDestroy(oldPeer, SSU2Util.REASON_REPLACED);
            oldPeer.dropOutbound();
            _introManager.remove(oldPeer);
            RemoteHostId oldID = oldPeer.getRemoteHostId();
            if (!remoteId.equals(oldID)) {
                // leak fix, remove old address
                if (_log.shouldInfo())
                    _log.info("Changed address for [" +
                              remotePeer.toShortBase64() + "]" +
                              " from " + oldID + " to " + remoteId);
                PeerState oldPeer2 = _peersByRemoteHost.remove(oldID);
                // different ones in the two maps? shouldn't happen
                if (oldPeer2 != oldPeer && oldPeer2 != null) {
                    oldPeer2.dropOutbound();
                     _introManager.remove(oldPeer2);
                }
            }
            if (oldPeer != peer) {
                PeerState2 oldState2 = (PeerState2) oldPeer;
                Long id = Long.valueOf(oldState2.getRcvConnID());
                _recentlyClosed.put(id, new PeerStateDestroyed(_context, this, oldState2));
                _peersByConnID.remove(id);
            }
        }

        // don't do this twice
        PeerState oldPeer2 = _peersByRemoteHost.put(remoteId, peer);
        if (oldPeer2 != null && oldPeer2 != peer && oldPeer2 != oldPeer) {
            // this shouldn't happen, should have been removed above
            if (_log.shouldWarn())
                _log.warn(alreadyConnectedLine("PBRH", oldPeer2.shortRouterTag(),
                                               oldPeer2.getRemoteHostId().toString(),
                                               peer.shortRouterTag(),
                                               peer.getRemoteHostId().toString()));
            // transfer over the old state/inbound message fragments/etc
            // Send destroy before loadFrom(), because loadFrom() sets dead = true
            sendDestroy(oldPeer2, SSU2Util.REASON_REPLACED);
            peer.loadFrom(oldPeer2);
            oldEstablishedOn = oldPeer2.getKeyEstablishedTime();
            oldPeer2.dropOutbound();
            _introManager.remove(oldPeer2);
        }

        if (_log.shouldWarn() && !_mismatchLogged && _peersByIdent.size() != _peersByRemoteHost.size()) {
            _mismatchLogged = true;
            _log.warn("Peer map size mismatch after adding a peer -> By ident: " + _peersByIdent.size()
                      + " * By remote host: " + _peersByRemoteHost.size()
                      + "\n* " + peer.toShortString());
        }

        markReachable(peer.getRemotePeer(), peer.isInbound());
        _introManager.add(peer);

        if (oldEstablishedOn > 0)
            _context.statManager().addRateData("udp.alreadyConnected", oldEstablishedOn);

        // The only possible reason to rebuild is if they can be an introducer for us
        // so avoid going through rebuildIfNecessary()
        long tag = peer.getTheyRelayToUsAs();
        if (tag > 0) {
            boolean ipv6 = peer.isIPv6();
            if (introducersRequired(ipv6)) {
                RouterAddress addr = getCurrentAddress(ipv6);
                if (addr != null) {
                    int count = 0;
                    for (String p : UDPAddress.PROP_INTRO_TAG) {
                        if (addr.getOption(p) == null)
                            break;
                        count++;
                    }
                    if (count < PUBLIC_RELAY_COUNT) {
                        long now = _context.clock().now();
                        /** <p>Lock for rebuilding external address. */
                        synchronized (_rebuildLock) {
                            long sinceSelected = now - (ipv6 ? _v6IntroducersSelectedOn : _v4IntroducersSelectedOn);
                            if (count == 0 || sinceSelected > 2*60*1000) {
                                // Rate limit to prevent rapid churn after transition to firewalled or at startup
                                if (_log.shouldWarn())
                                    _log.warn(Log.packRow("Rebuilding the external address" +
                                                          " -> Selecting a new introducer" +
                                                          (count <= 1 ? "" : "s (" + count + ')'),
                                                          "Peer: " + peer.toShortString()));
                                rebuildExternalAddress(ipv6);
                            }
                        }
                    }
                }
            }
        }
        return true;
    }

    /**
     * <p>The row for a peer replaced while establishing a second session with the
     * same router. The tag says which map held the previous peer - PBID for the
     * remote router hash, PBRH for the remote host id.
     * <p>Both peers are flat {@code key: value} segments under the finding, so the
     * row is two lines. Hand-broken, with each peer pushed onto its own continuation
     * line, it spent three lines and the second and third were half empty. The
     * session direction is not printed: the tag already names the half of the pair
     * the router collided on, and a replaced session's direction is not something a
     * reader acts on.
     *
     * @param kind PBID or PBRH
     * @param oldTag the peer being replaced, in its bracketed hash form
     * @param oldAddress the address that peer's session was on
     * @param tag the peer taking its place, in its bracketed hash form
     * @param address the address the new session is on
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String alreadyConnectedLine(String kind, String oldTag, String oldAddress,
                                       String tag, String address) {
        List<String> segs = new ArrayList<>(4);
        segs.add("Old router: " + oldTag);
        segs.add("Old address: " + oldAddress);
        segs.add("New router: " + tag);
        segs.add("New address: " + address);
        return Log.packRow("Router already connected (" + kind +
                           ") -> Replacing the previous peer", segs);
    }

    /**
     * <p>Handle incoming message from transport layer.
     */
    @Override
    public void messageReceived(I2NPMessage inMsg, RouterIdentity remoteIdent, Hash remoteIdentHash, long msToReceive, int bytesReceived) {
        if (inMsg.getType() == DatabaseStoreMessage.MESSAGE_TYPE) {
            DatabaseStoreMessage dsm = (DatabaseStoreMessage)inMsg;
            DatabaseEntry entry = dsm.getEntry();
            if (entry == null)
                return;
            if (entry.getType() == DatabaseEntry.KEY_TYPE_ROUTERINFO) {
                RouterInfo ri = (RouterInfo) entry;
                int id = ri.getNetworkId();
                if (id != _networkID) {
                    Hash peerHash = entry.getHash();
                    if (peerHash.equals(remoteIdentHash)) {
                        PeerState peer = getPeerState(peerHash);
                        if (peer != null) {
                            RemoteHostId remote = peer.getRemoteHostId();
                            _dropList.add(remote);
                            _context.statManager().addRateData("udp.dropPeerDroplist", 1);
                            new RemoveDropList(remote).schedule(DROPLIST_PERIOD);
                        }
                        markUnreachable(peerHash);
                        if (id == -1) {
                            String ipPort = peer != null ? Addresses.toString(peer.getRemoteIP(), peer.getRemotePort()) : "UNKNOWN";
                            _banLogger.logBan(peerHash, ipPort, "No network specified", Banlist.BANLIST_DURATION_NO_NETWORK);
                            _context.banlist().banlistRouter(peerHash, "No network specified", null, null, _context.clock().now() + Banlist.BANLIST_DURATION_NO_NETWORK);
                        } else {
                            String ipPort = peer != null ? Addresses.toString(peer.getRemoteIP(), peer.getRemotePort()) : "UNKNOWN";
                            _banLogger.logBanForever(peerHash, ipPort, "Not in our network: " + id);
                            _context.banlist().banlistRouterForever(peerHash, "Not in our network: " + id);
                        }
                        if (peer != null)
                            sendDestroy(peer, SSU2Util.REASON_NETID);
                        dropPeer(peerHash, false, "Not in our network");
                        if (_log.shouldInfo())
                            _log.info("Not in our network: [" + peerHash.toShortBase64() + ']');
                        return;
                    } // else will be invalidated and handled by netdb
                }
            }
        }
        super.messageReceived(inMsg, remoteIdent, remoteIdentHash, msToReceive, bytesReceived);
    }

    /** <p>Timer removing a peer from the drop list when it ages out. */
    private class RemoveDropList extends SimpleTimer2.TimedEvent {
        /** <p>The peer whose entry is being removed. */
        private final RemoteHostId _peer;
        /**
         * <p>Create a drop-list entry for the given peer.
         *
         * @param peer peer to remove after delay
         */
        public RemoveDropList(RemoteHostId peer) { super(_context.simpleTimer2()); _peer = peer; }
        /** <p>Time reached. */
        public void timeReached() {
            _dropList.remove(_peer);
        }
    }

    /**
     * <p>Is in drop list.
     *
     * @param peer the peer to look for
     * @return {@code true} if a delayed drop is still pending for the peer
     */
    boolean isInDropList(RemoteHostId peer) { return _dropList.contains(peer); }

    /**
     * <p>This does not send a session destroy, caller must do that if desired.
     *
     * @param peer the router identity hash of the peer to drop
     * @param shouldBanlist doesn't really, only sets unreachable
     * @param why cause, for the debug log only, may be null
     */
    void dropPeer(Hash peer, boolean shouldBanlist, String why) {
        PeerState state = getPeerState(peer);
        if (state != null)
            dropPeer(state, shouldBanlist, why);
    }

    /**
     * <p>This does not send a session destroy, caller must do that if desired.
     *
     * @param peer the session to drop, recursing if another session shares its ident or host
     * @param shouldBanlist doesn't really, only sets unreachable
     * @param why cause, for the debug log only, may be null
     */
    void dropPeer(PeerState peer, boolean shouldBanlist, String why) {
        if (_log.shouldDebug()) {
            // The peer's own form already reports its identity, its send and
            // receive timings and its congestion state, so this adds only what
            // the drop decision itself knows. It used to repeat the timings a
            // second time as a bracketed list of four durations.
            StringBuilder buf = new StringBuilder(256);
            buf.append("Dropping a remote peer").append(peer)
               .append("\n* Marking unreachable: ").append(shouldBanlist);
            if (why != null) {buf.append("\n* Cause: ").append(why);}
            _log.debug(buf.toString());
        }
        synchronized(_addDropLock) {locked_dropPeer(peer, shouldBanlist, why);}
        // The only possible reason to rebuild is if they were an introducer for us
        // so avoid going through rebuildIfNecessary()
        long tag = peer.getTheyRelayToUsAs();
        if (tag > 0) {
            boolean ipv6 = peer.isIPv6();
            if (!introducersRequired(ipv6))
                return;
            RouterAddress addr = getCurrentAddress(ipv6);
            if (addr == null)
                return;
            String stag = Long.toString(tag);
            for (String p : UDPAddress.PROP_INTRO_TAG) {
                String itag = addr.getOption(p);
                if (itag == null)
                    break;
                if (itag.equals(stag)) {
                    if (_log.shouldWarn())
                        _log.warn("Rebuilding address -> Dropped published introducer " + peer);
                    /** <p>Trigger rebuild of external IPv6 address. */
                    synchronized (_rebuildLock) {rebuildExternalAddress(ipv6);}
                    break;
                }
            }
        }
    }

    /**
     * <p>This does not send a session destroy, caller must do that if desired.
     *
     * @param peer the peer state to remove from all peer maps and drop
     * @param shouldBanlist doesn't really, only sets unreachable
     * @param why unused, the reason for the drop given at the call site
     */
    private void locked_dropPeer(PeerState peer, boolean shouldBanlist, String why) {
        peer.dropOutbound();
        peer.expireInboundMessages();
        _introManager.remove(peer);
        _fragments.dropPeer(peer);

        PeerState altByIdent = null;
        if (peer.getRemotePeer() != null) {
            if (shouldBanlist) {
                markUnreachable(peer.getRemotePeer());
            }
            long now = _context.clock().now();
            // Two values in one stat: how long the peer had been silent when we
            // dropped it, and how long the session it went silent in had been up.
            _context.statManager().addRateData("udp.droppedPeer", now - peer.getLastReceiveTime(), now - peer.getKeyEstablishedTime());
            altByIdent = _peersByIdent.remove(peer.getRemotePeer());
        }

        PeerState2 state2 = (PeerState2) peer;
        Long id = Long.valueOf(state2.getRcvConnID());
        _recentlyClosed.put(id, new PeerStateDestroyed(_context, this, state2));
        _peersByConnID.remove(id);

        RemoteHostId remoteId = peer.getRemoteHostId();
        PeerState altByHost = _peersByRemoteHost.remove(remoteId);

        if (altByIdent != altByHost && _log.shouldWarn())
            _log.warn("[SSU] Mismatch on removing a peer -> Dropping the alternates" +
                      "\n* Peer: " + peer.toShortString() +
                      (remoteId != null ? " * Remote host: " + remoteId : "") +
                      (altByIdent != null ? " * byID: " + altByIdent.toShortString() : "") +
                      (altByHost != null ? " * byHost: " + altByHost.toShortString() : ""));

        // deal with races to make sure we drop the peers fully
        if ( (altByIdent != null) && (peer != altByIdent) ) locked_dropPeer(altByIdent, shouldBanlist, "recurse");
        if ( (altByHost != null) && (peer != altByHost) ) locked_dropPeer(altByHost, shouldBanlist, "recurse");
    }


    /**
     * <p>This sends it directly out, bypassing OutboundMessageFragments.
     * The only queueing is for the bandwidth limiter.
     * BLOCKING if OB queue is full.
     *
     * @param packet already built, addressed, and encrypted
     */
    void send(UDPPacket packet) {
        if (_pusher != null) {
            // No row here: the sender logs the one row this path needs, naming the
            // peer and the size when the datagram actually reaches the socket.
            _pusher.send(packet);
        } else {
            _log.error("No pusher -> Dropping packet");
        }
    }

    /**
     * <p>Send a session destroy message, bypassing OMF and PacketPusher.
     * BLOCKING if OB queue is full.
     *
     * @param peer the session to tear down
     * @param reasonCode why the session is going away, an SSU2 destroy reason
     * @since 0.8.9
     */
    void sendDestroy(PeerState peer, int reasonCode) {
        UDPPacket pkt;
        try {
            pkt = _packetBuilder2.buildSessionDestroyPacket(reasonCode, (PeerState2) peer);
        } catch (IOException ioe) {
            return;
        }
        if (_log.shouldDebug())
            _log.debug("Sending destroy packet to " + peer);
        send(pkt);
    }

    /**
     * <p>Send a session destroy message to everybody.
     * BLOCKING for at least 1 sec per 1K peers, more if BW is very low or if OB queue is full.
     *
     * @since 0.8.9
     */
    private void destroyAll() {
        for (UDPEndpoint endpoint : _endpoints) {
            endpoint.clearOutbound();
        }
        int howMany = _peersByIdent.size();
        // use no more than 1/4 of configured bandwidth
        // Maximum burst count for SSU sends.
        final int burst = 8;
        int pps = Math.max(48, (_context.bandwidthLimiter().getOutboundKBytesPerSecond() * 1000 / 4) /  48);
        int burstps = pps / burst;
        // max of 1000 pps
        int toSleep = Math.max(8, (1000 / burstps));
        int count = 0;
        if (_log.shouldInfo())
            _log.info("Sending destroy to: " + howMany + " peers");
        for (PeerState peer : _peersByIdent.values()) {
            sendDestroy(peer, SSU2Util.REASON_TIMEOUT);
            // 1000 per second * 48 bytes = 400 KBps
            if ((++count) % burst == 0) {
                try {
                    Thread.sleep(toSleep);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        toSleep = Math.min(howMany / 3, 750);
        if (toSleep > 0) {
            try {
                Thread.sleep(toSleep);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * <p>Bid on a message to the given router.
     *
     * @param toAddress target router info
     * @param dataSize message size in bytes
     * @return the bid, or null if we can't (or shouldn't) send via UDP
     */
    public TransportBid bid(RouterInfo toAddress, int dataSize) {
        if (isTooLarge(dataSize)) {
            // NTCP max is lower, so msg will get dropped
            return null;
        }
        Hash to = toAddress.getIdentity().calculateHash();
        PeerState peer = getPeerState(to);
        if (peer != null) {
            if (preferUDP())
                return _cachedBid[FAST_PREFERRED_BID];
            else
                return _cachedBid[FAST_BID];
        } else {
            int nid = toAddress.getNetworkId();
            if (isDifferentNetwork(nid, _networkID)) {
                if (nid == -1) {
                    _banLogger.logBan(to, _context, "No network specified", Banlist.BANLIST_DURATION_NO_NETWORK);
                    _context.banlist().banlistRouter(to, "No network specified", null, null, _context.clock().now() + Banlist.BANLIST_DURATION_NO_NETWORK);
                } else {
                    _banLogger.logBanForever(to, _context, "Not in our network: " + nid);
                    _context.banlist().banlistRouterForever(to, "Not in our network: " + nid);
                }
                markUnreachable(to);
                return null;
            }

            // If we don't have a port, all is lost
            if ( _reachabilityStatus == Status.HOSED) {
                markUnreachable(to);
                return null;
            }

            if (isUnreachable(to))
                return null;

            // temp, let NTCP2 deal with him (prop. 165)
            if (rejectFloodfill(to, toAddress))
                return null;

            // Validate his SSU address
            RouterAddress addr = getTargetAddress(toAddress);
            if (addr == null) {
                markUnreachable(to);
                return null;
            }

            // c++ bug thru 2.36.0/0.9.49, will disconnect inbound session after 5 seconds
            int cost = addr.getCost();
            if (rejectCppBug(cost, toAddress.getVersion())) {
                markUnreachable(to);
                return null;
            }

            // Check for supported sig type
            SigType type = toAddress.getIdentity().getSigType();
            if (sigTypeUnsupported(type)) {
                markUnreachable(to);
                return null;
            }

            // Can we connect to them if we are not DSA?
            RouterInfo us = _context.router().getRouterInfo();
            if (us != null && needsMinimumSigTypeVersion(us.getIdentity().getSigType(), toAddress.getVersion())) {
                markUnreachable(to);
                return null;
            }

            if (!allowConnection())
                return _cachedBid[TRANSIENT_FAIL_BID];

            return selectBid(addr, cost, isFirewalled());
        }
    }

    /**
     * <p>Not-a-note: the message is too large for SSU to carry at all.
     *
     * @param dataSize message size in bytes
     * @return true if the message exceeds the maximum SSU message size
     * @since 0.9.71+
     */
    static boolean isTooLarge(int dataSize) {
        return dataSize > OutboundMessageState.MAX_MSG_SIZE;
    }

    /**
     * <p>Whether the target router belongs to a different network than ours.
     *
     * @param nid the target router's network id
     * @param ourNetworkId this router's network id
     * @return true when the network ids differ
     * @since 0.9.71+
     */
    static boolean isDifferentNetwork(int nid, int ourNetworkId) {
        return nid != ourNetworkId;
    }

    /**
     * <p>Reject known c++ SSU disconnect bugs (through 0.9.52), which drop
     * inbound sessions shortly after establishment.
     *
     * @param cost the target's address cost, 10 for an SSU address, 9 for an
     *             SSU2 one
     * @param version the target's router software version
     * @return true when the target may exhibit the disconnect bug
     * @since 0.9.71+
     */
    static boolean rejectCppBug(int cost, String version) {
        if (cost == 10)
            return VersionComparator.comp(version, "0.9.52") <= 0;
        return cost == 9 && "0.9.52".equals(version);
    }

    /**
     * <p>Whether the target identity uses a signature type we cannot verify.
     *
     * @param type the target identity's signature type
     * @return true when the type is missing or unsupported by this build
     * @since 0.9.71+
     */
    static boolean sigTypeUnsupported(SigType type) {
        return type == null || !type.isAvailable();
    }

    /**
     * <p>Whether we need a minimum software version on the target because we
     * are not DSA-signed: non-DSA routers cannot be reached by pre-0.9.17
     * builds that do not understand their signature types.
     *
     * @param ourSigType this router's signature type
     * @param theirVersion the target's router software version
     * @return true when our non-DSA signature requires a 0.9.17+ target
     * @since 0.9.71+
     */
    static boolean needsMinimumSigTypeVersion(SigType ourSigType, String theirVersion) {
        return ourSigType != SigType.DSA_SHA1 && VersionComparator.comp(theirVersion, MIN_SIGTYPE_VERSION) < 0;
    }

    /**
     * <p>Reject a floodfill router that we have no history with, or that has
     * rejected tunnel creation far more often than it has agreed.
     * <p>
     * Be less aggressive about rejecting floodfills when firewalled, as we need more peers.
     * Temporary - let NTCP2 deal with them (prop. 165), and only with routers old
     * enough to need it: from {@value #MIN_FLOODFILL_VERSION} on they build through
     * a floodfill themselves.
     *
     * @param to target identity hash
     * @param toAddress target router info
     * @return true to skip bidding on this router
     */
    private boolean rejectFloodfill(Hash to, RouterInfo toAddress) {
        if (toAddress.getCapabilities().indexOf(FloodfillNetworkDatabaseFacade.CAPABILITY_FLOODFILL) < 0)
            return false;
        if (VersionComparator.comp(toAddress.getVersion(), MIN_FLOODFILL_VERSION) >= 0)
            return false;
        PeerProfile prof = _context.profileOrganizer().getProfileNonblocking(to);
        if (prof == null)
            return true;
        int agreed = (int) prof.getTunnelHistory().getLifetimeAgreedTo();
        int rejected = (int) prof.getTunnelHistory().getLifetimeRejected();
        // Much more lenient rejection threshold when firewalled (5x instead of 2x)
        int threshold = isFirewalled() ? 10 : 2; // 10/2 = 5x for firewalled
        return prof.getLastHeardFrom() <= 0 || rejected > agreed*threshold;
    }

    /**
     * <p>Are we behind a firewall, with no way to accept incoming UDP?
     *
     * @return true if any firewall state is active
     */
    private boolean isFirewalled() {
        return isFirewalled(_context.commSystem().getStatus());
    }

    /**
     * <p>Select the bid tier for a message to an unestablished peer.
     * <p>
     * Try to maintain at least 5 peers (30 for v6) so we can determine our IP address and
     * we have a selection to run peer tests with.  If we are firewalled, and we don't have
     * enough peers that volunteered to also introduce us, also bid aggressively so we are
     * preferred over NTCP - otherwise we only talk UDP to those that are firewalled, and we
     * will never get any introducers.
     *
     * @param addr validated target SSU address
     * @param cost the target's address cost
     * @param weAreFirewalled status computed by {@link #isFirewalled}
     * @return the bid to send, higher values being preferred by the peer
     */
    private TransportBid selectBid(RouterAddress addr, int cost, boolean weAreFirewalled) {
        if (alwaysPreferUDP()) {
            int capacityThreshold = weAreFirewalled ? 75 : 90;
            if (haveCapacity(capacityThreshold))
                return _cachedBid[SLOW_PREFERRED_BID];
            if (cost > DEFAULT_COST)
                return _cachedBid[NEAR_CAPACITY_COST_BID];
            return _cachedBid[NEAR_CAPACITY_BID];
        }
        int count = _peersByIdent.size();
        boolean ipv6 = TransportUtil.isIPv6(addr);
        boolean needIntroducers = (introducersRequired(ipv6) &&
                    addr.getOption(UDPAddress.PROP_CAPACITY) != null &&
                    addr.getOption(UDPAddress.PROP_CAPACITY).indexOf(UDPAddress.CAPACITY_INTRODUCER) >= 0 &&
                    _introManager.introducerCount(ipv6) < MIN_INTRODUCER_POOL);
        if ((!ipv6 && count < _min_peers) ||
                   (ipv6 && _haveIPv6Address && count < _min_v6_peers) ||
                   needIntroducers) {
             /*
              * Even if we haven't hit our minimums, give NTCP a chance some of the time.
              * This may make things work a little faster at startup, especially when we
              * have an IPv6 address and the increased minimums, and if UDP is completely
              * blocked we'll still have some connectivity.
              *
              * TODO After some time, decide that UDP is blocked/broken and return TRANSIENT_FAIL_BID?
              * Even more if hidden.
              * We'll have very low connection counts, and we don't need peer testing
              */
            int ratio;
            if (needIntroducers) {
                // When we need introducers, prefer UDP but not too aggressively (75% chance)
                ratio = 4; // 1 in 4 = 25% chance of SLOWEST, 75% chance of SLOW_PREFERRED
            } else if (_context.router().isHidden() || weAreFirewalled) {
                ratio = 2;
            } else {
                ratio = 4;
            }
            if (_context.random().nextInt(ratio) == 0) {return _cachedBid[SLOWEST_BID];}
            return _cachedBid[SLOW_PREFERRED_BID];
        } else if (preferUDP()) {return _cachedBid[SLOW_BID];}
        else if (haveCapacity()) {
            if (cost > DEFAULT_COST) {return _cachedBid[SLOWEST_COST_BID];}
            return _cachedBid[SLOWEST_BID];
        } else {
            if (cost > DEFAULT_COST) {return _cachedBid[NEAR_CAPACITY_COST_BID];}
            return _cachedBid[NEAR_CAPACITY_BID];
        }
    }

    /**
     * <p>First available address of the target that we can use.
     * @param target the remote RouterInfo whose addresses are scanned in order
     * @return address or null
     * @since 0.9.6
     */
    RouterAddress getTargetAddress(RouterInfo target) {
        List<RouterAddress> addrs = getTargetAddresses(target);
        for (int i = 0; i < addrs.size(); i++) {
            RouterAddress addr = addrs.get(i);
            // Ask the target the same question the handshake will ask, so the two
            // cannot disagree: the literal option test this replaces took an address
            // advertising v=2,4 as the target and then refused to connect to it.
            if (getSSUVersion(addr) == 0)
                continue;
            if (addr.getOption("itag0") == null) {
                // No introducers
                // Skip outbound-only or invalid address/port
                byte[] ip = addr.getIP();
                int port = addr.getPort();
                if (ip == null || !TransportUtil.isValidPort(port) ||
                    (!isValid(ip)) ||
                    (isCurrentIPv4(ip) && !allowLocal())) {
                    continue;
                }
            } else {
                // introducers
                String caps = addr.getOption(UDPAddress.PROP_CAPACITY);
                if (caps != null && caps.contains(CAP_IPV6) && !_haveIPv6Address)
                    continue;
            }
            return addr;
        }
        return null;
    }

    /**
     * <p>Whether the config prefers UDP over NTCP.
     *
     * @return true to prefer UDP
     */
    private boolean preferUDP() {
        String pref = _context.getProperty(PROP_PREFER_UDP, DEFAULT_PREFER_UDP);
        return !"false".equals(pref);
    }

    /**
     * <p>Whether UDP is preferred in every situation.
     *
     * @return true to always prefer UDP
     */
    private boolean alwaysPreferUDP() {
        return "always".equals(_context.getProperty(PROP_PREFER_UDP)) ||
               "cn".equals(_context.commSystem().getOurCountry());
    }

    /** <p>Default introducer expiration in ms. */
    public static final int EXPIRE_TIMEOUT = 20*60*1000;
    /** <p>Idle time past which a peer is disconnected. */
    private static final int MAX_IDLE_TIME = EXPIRE_TIMEOUT;
    /** <p>Minimum introducer expiration in ms. */
    public static final int MIN_EXPIRE_TIMEOUT = 3*60*1000;

    /** <p>Transport style string "SSU". */
    public String getStyle() {return STYLE;}

    /**
     * <p>An alternate supported style, or null.
     * @return the alt style, always "SSU2"
     * @since 0.9.54
     */
    @Override
    public String getAltStyle() {return STYLE2;}

    /**
     * <p>The address style we publish our external address under.
     *
     * @return always "SSU2"
     * @since 0.9.57
     */
    private String getPublishStyle() {return STYLE2;}

    /**
     * <p>Is an established peer idle past the threshold in both directions, and so
     * due for teardown and re-establishment rather than continued selection?
     * <p>Pure decision, extracted from {@link #send(OutNetMessage)} so the truth
     * table can be pinned in a test without a router.
     * <p>This predicate is deliberately <em>time-only</em>, where the code it
     * replaces also required {@code getConsecutiveFailedSends() > 2}. That counter is
     * incremented from exactly one place, {@link #failed(OutboundMessageState, boolean)},
     * and only once a message has exhausted its retransmits or expired. A half-open
     * session therefore never accumulates it — the peer still ACKs enough traffic to
     * keep messages alive, or we stop sending and never reach {@code failed()} at all.
     * Either way the session stays in {@code _peersByIdent} indefinitely and keeps
     * answering {@link #isEstablished(Hash)} true, so peer selection keeps choosing peers
     * we have not heard from in days. Of the hop records on expired builds, 85% had this
     * shape and only 15% had been heard from within 3 seconds.
     * <p>The slack is intentional. {@link #MAX_IDLE_TIME} is {@link #EXPIRE_TIMEOUT}, 20
     * minutes, which already governed this drop and which the consecutive-failure path
     * relaxes toward. A peer silent in both directions for twenty minutes is not carrying
     * traffic, and a false positive costs one re-establishment, not a lost session.
     *
     * @param now current time in ms
     * @param lastSend time of the last fully sent message, or 0 if never
     * @param lastRecv time of the last receive, or 0 if never
     * @param maxIdleTime idle threshold in ms
     * @return true if the session is idle in both directions past the threshold
     * @since 0.9.71+
     */
    static boolean isIdleEstablished(long now, long lastSend, long lastRecv, long maxIdleTime) {
        // A zero timestamp means never sent or never received, which is not evidence of
        // idleness: a peer that has not spoken yet has not been shown to be silent.
        if (lastSend <= 0 || lastRecv <= 0) {return false;}
        return (now - lastSend > maxIdleTime) && (now - lastRecv > maxIdleTime);
    }

    /**
     * <p>Is the peer idle in both directions past the threshold, disregarding send failures.
     *
     * @param peer the peer state, may be null
     * @param now current time in ms
     * @param maxIdleTime idle threshold in ms
     * @return true if the peer should be dropped and re-established
     * @since 0.9.71+
     */
    boolean isIdleEstablished(PeerState peer, long now, long maxIdleTime) {
        if (peer == null) {return false;}
        return isIdleEstablished(now, peer.getLastSendFullyTime(),
                                peer.getLastReceiveTime(), maxIdleTime);
    }

    @Override
    public void send(OutNetMessage msg) {
        if (msg == null) return;
        RouterInfo tori = msg.getTarget();
        if (tori == null) return;
        if (tori.getIdentity() == null) return;
        if (_establisher == null) {
            failed(msg, "UDP not up yet");
            return;
        }

        msg.setTransportQueued(_context.clock().now());
        msg.timestamp("Sending on UDP transport");
        Hash to = tori.getIdentity().calculateHash();
        PeerState peer = getPeerState(to);
        if (_log.shouldDebug()) {_log.debug("Sending to [" + to.toShortBase64() + "]");}
        if (peer != null) {
            long lastSend = peer.getLastSendFullyTime();
            long now = _context.clock().now();
            // expireInboundMessages() walks the inbound message map under
            // _inboundLock and is only consumed by the idle check below, so call
            // it only once the time gate has passed rather than for every
            // message to an established peer. The sweep is not load-bearing
            // otherwise: stale states are also released when the peer is dropped,
            // and a peer idle in both directions for MAX_IDLE_TIME is dropped
            // here or by the expire event.
            //
            // The gate is time-only; it no longer waits on getConsecutiveFailedSends().
            // That counter is reached solely through failed(), and only once a message
            // has exhausted its retransmits, so a half-open session never builds it and
            // stayed "established" indefinitely while selection kept choosing it.
            // See isIdleEstablished().
            if (isIdleEstablished(peer, now, MAX_IDLE_TIME) &&
                (peer.expireInboundMessages() <= 0)) {
                // peer is waaaay idle, drop the con and queue it up as a new con
                dropPeer(peer, false, "proactive reconnection");
                msg.timestamp("peer is really idle, dropping con and reestablishing");
                if (_log.shouldDebug()) {_log.debug("Proactive reestablish to [" + to.toShortBase64() + ']');}
                _establisher.establish(msg);
                _context.statManager().addRateData("udp.proactiveReestablish", now-lastSend, now-peer.getKeyEstablishedTime());
                return;
            }
            msg.timestamp("Enqueueing for an already established peer");
            // skip the priority queue and go straight to the active pool
            _fragments.add(msg);
        } else {
            if (_log.shouldDebug())
                _log.debug("Establish new connection to [" + to.toShortBase64() + ']');
            msg.timestamp("Establishing a new connection");
            _establisher.establish(msg);
        }
    }

    /**
     * <p>Send only if established, otherwise fail immediately.
     * Never queue with the establisher.
     * @param msg the message to send, which must have an established peer
     * @since 0.9.2
     */
    void sendIfEstablished(OutNetMessage msg) {
        _fragments.add(msg);
    }

    /**
     * <p>"injected" message from the EstablishmentManager.
     * If you have multiple messages, use the list variant, so the messages may be bundled efficiently.
     *
     * @param msg the message to send, which must have an established peer
     * @param peer the message MUST be going to this peer
     */
    void send(I2NPMessage msg, PeerState peer) {
        try {
            OutboundMessageState state = new OutboundMessageState(_context, msg, peer);
            if (_log.shouldDebug())
                _log.debug("Injecting a data message to a new peer: " + peer);
            _fragments.add(state, peer);
        } catch (IllegalArgumentException iae) {
            if (_log.shouldWarn())
                _log.warn("Queueing the injected message failed for " + peer.toShortString() +
                          "\n* Error: " + DataHelper.messageOf(iae));
        }
    }

    /**
     * <p>"injected" message from the EstablishmentManager, plus pending messages to send,
     * so the messages may be bundled efficiently. Called at end of outbound establishment.
     *
     * @param msg may be null if nothing to inject
     * @param msgs pending messages to bundle with {@code msg}, non-null, may be empty
     * @param peer all messages MUST be going to this peer
     * @since 0.9.24
     */
    void send(I2NPMessage msg, List<OutNetMessage> msgs, PeerState peer) {
        try {
            int sz = msgs.size();
            List<OutboundMessageState> states = new ArrayList<>(sz + 1);
            if (msg != null) {
                OutboundMessageState state = new OutboundMessageState(_context, msg, peer);
                states.add(state);
            }
            for (int i = 0; i < sz; i++) {
                OutboundMessageState state = new OutboundMessageState(_context, msgs.get(i), peer);
                states.add(state);
            }
            if (_log.shouldDebug())
                _log.debug("Injecting " + states.size() + " data messages to a new peer: " + peer);
            _fragments.add(states, peer);
        } catch (IllegalArgumentException iae) {
            if (_log.shouldWarn())
                _log.warn("Queueing the injected messages failed for " + peer.toShortString() +
                          "\n* Error: " + DataHelper.messageOf(iae));
        }
    }

    /**
     * <p>"injected" messages from the EstablishmentManager.
     * Called at end of inbound establishment.
     *
     * @param msgs the messages to bundle, non-null, may be empty
     * @param peer all messages MUST be going to this peer
     * @since 0.9.24
     */
    void send(List<I2NPMessage> msgs, PeerState peer) {
        try {
            int sz = msgs.size();
            List<OutboundMessageState> states = new ArrayList<>(sz);
            for (int i = 0; i < sz; i++) {
                OutboundMessageState state = new OutboundMessageState(_context, msgs.get(i), peer);
                states.add(state);
            }
            if (_log.shouldDebug())
                _log.debug("Injecting " + sz + " data messages to a new peer: " + peer);
            _fragments.add(states, peer);
        } catch (IllegalArgumentException iae) {
            if (_log.shouldWarn())
                _log.warn("Queueing the injected messages failed for " + peer.toShortString() +
                          "\n* Error: " + DataHelper.messageOf(iae));
        }
    }

    /** <p>Not used for UDP, which does its own queueing. */
    protected void outboundMessageReady() { throw new UnsupportedOperationException("Not used for UDP"); }

    /**
     * <p>Start the transport listener.
     */
    public void startListening() {startup();}

    /** <p>Stop listening. */
    public void stopListening() {
        shutdown();
        replaceAddress(null);
    }

    /**
     * <p>Whether the config pins our external address.
     *
     * @return true if a host or port is configured
     */
    private boolean explicitAddressSpecified() {
        String h = _context.getProperty(PROP_EXTERNAL_HOST);
        // Bug in config.jsp prior to 0.7.14, sets an empty host config
        return h != null && !h.isEmpty();
    }

    /**
     * <p>Rebuild to get updated cost and introducers. IPv4 only, unless configured as IPv6 only.
     * Do not tell the router (he is the one calling this).
     * @return the current router addresses
     * @since 0.7.12
     */
    @Override
    public List<RouterAddress> updateAddress() {
        boolean ipv6 = getIPv6Config() == IPV6_ONLY;
        rebuildExternalAddress(false, ipv6);
        return getCurrentAddresses();
    }

    /**
     * <p>Rebuilds the external router address for either IPv4 or IPv6.
     * This is called when the router needs to update its published address,
     * typically after a reachability change or IP update.
     *
     * @param ipv6 true to rebuild the IPv6 address, false for IPv4
     * @return the new router address if changed, otherwise null
     */
    private RouterAddress rebuildExternalAddress(boolean ipv6) {
        if (_log.shouldDebug())
            _log.debug("External address rebuild requested -> " + (ipv6 ? "IPv6" : "IPv4"));
        return rebuildExternalAddress(true, ipv6);
    }

    /**
     * <p>
     * Update our IPv4 address and optionally tell the router to rebuild and republish the router info.
     * <p>
     * If PROP_EXTERNAL_HOST is set, use those addresses (comma/space separated).
     * If a hostname is configured in that property, use it.
     * As of 0.9.32, a hostname is resolved here into one or more addresses
     * and the IPs are published, to implement proposal 141.
     * <p>
     * A max of one v4 and one v6 address will be set. Significant changes both
     * here and in NTCP would be required to publish multiple v4 or v6 addresses.
     *
     * @param allowRebuildRouterInfo whether to tell the router
     * @param ipv6 true to rebuild the IPv6 address, false for IPv4
     * @return the new address if changed, else null
     */
    private RouterAddress rebuildExternalAddress(boolean allowRebuildRouterInfo, boolean ipv6) {
        if (_log.shouldDebug())
            _log.debug("Rebuilding our external address -> " + (ipv6 ? "IPv6" : "IPv4") +
                       " * Router info rebuild allowed: " + (allowRebuildRouterInfo ? "Yes" : "No"));
        // if the external port is specified, we want to use that to bind to even
        // if we don't know the external host.
        int port = _context.getProperty(PROP_EXTERNAL_PORT, -1);

        String host = null;
        if (explicitAddressSpecified()) {
            host = _context.getProperty(PROP_EXTERNAL_HOST);
            if (host != null) {
                String[] hosts = DataHelper.split(host, "[,; \r\n\t]");
                RouterAddress rv = null;
                // we only take one each of v4 and v6
                boolean v4 = false;
                boolean v6 = false;
                // prevent adding a type if disabled
                TransportUtil.IPv6Config cfg = getIPv6Config();
                if (cfg == IPV6_DISABLED)
                    v6 = true;
                else if (cfg == IPV6_ONLY)
                    v4 = true;
                for (int i = 0; i < hosts.length; i++) {
                    String h = hosts[i];
                    if (h.length() <= 0)
                        continue;
                    if (Addresses.isIPv4Address(h)) {
                        if (v4)
                            continue;
                        v4 = true;
                    } else if (Addresses.isIPv6Address(h)) {
                        if (v6)
                            continue;
                        v6 = true;
                    } else {
                        int valid = 0;
                        List<byte[]> ips = Addresses.getIPs(h);
                        if (ips != null) {
                            for (byte[] ip : ips) {
                                if (!isValid(ip)) {
                                    if (_log.shouldWarn())
                                        _log.warn("REA2: skipping invalid " + Addresses.toString(ip) + " for " + h);
                                    continue;
                                }
                                if ((v4 && ip.length == 4) || (v6 && ip.length == 16)) {
                                    if (_log.shouldWarn())
                                        _log.warn("REA2: skipping additional " + Addresses.toString(ip) + " for " + h);
                                    continue;
                                }
                                if (ip.length == 4)
                                    v4 = true;
                                else if (ip.length == 16)
                                    v6 = true;
                                valid++;
                                if (_log.shouldDebug())
                                    _log.debug("REA2: adding " + Addresses.toString(ip) + " for " + h);
                                RouterAddress trv = rebuildExternalAddress(ip, port, allowRebuildRouterInfo);
                                if (trv != null)
                                    rv = trv;
                            }
                        }
                        if (valid == 0)
                            _log.error("No valid IPs for configured hostname " + h);
                        continue;
                    }
                    RouterAddress trv = rebuildExternalAddress(h, port, allowRebuildRouterInfo);
                    if (trv != null)
                        rv = trv;
                }
                return rv;
            }
        } else {
            if (!introducersRequired(ipv6)) {
                RouterAddress cur = getCurrentExternalAddress(ipv6);
                if (cur != null)
                    host = cur.getHost();
            }
            if (ipv6 && host == null)
                host = ":";  // special flag, see REA4
        }
        return rebuildExternalAddress(host, port, allowRebuildRouterInfo);
    }

    /**
     * <p>
     * Update our IPv4 or IPv6 address and optionally tell the router to rebuild and republish the router info.
     *
     * @param ip new ip valid IPv4 or IPv6 or null
     * @param port new valid port or -1
     * @param allowRebuildRouterInfo whether to tell the router
     * @return the new address if changed, else null
     */
    private RouterAddress rebuildExternalAddress(byte[] ip, int port, boolean allowRebuildRouterInfo) {
        if (_log.shouldDebug())
            _log.debug("REA3 " + Addresses.toString(ip, port));
        if (ip == null)
            return rebuildExternalAddress((String) null, port, allowRebuildRouterInfo);
        if (isValid(ip))
            return rebuildExternalAddress(Addresses.toString(ip), port, allowRebuildRouterInfo);
        return null;
    }

    /**
     * <p>Rebuilds the router address for our external endpoint.
     *
     * @param host the external host
     * @param port the external port
     * @param allowRebuildRouterInfo true to publish the change
     * @return the new address, null if unchanged
     */
    private RouterAddress rebuildExternalAddress(String host, int port, boolean allowRebuildRouterInfo) {
        /** <p>Lock for rebuilding external address. */
        synchronized (_rebuildLock) {
            return locked_rebuildExternalAddress(host, port, allowRebuildRouterInfo);
        }
    }

    // FIXME no way to remove an IPv6 address
    /**
     * <p>
     * Rebuild the external address from the given validated host; caller must hold the rebuild lock.
     *
     * @param host new validated IPv4 or IPv6 or DNS hostname or null
     *             or ":" to force IPv6 introducer rebuild
     * @param port the port to publish, 0 or less if unknown
     * @param allowRebuildRouterInfo whether to rebuild and republish the router info
     * @return the new RouterAddress, or null if it equals the current one
     */
    private RouterAddress locked_rebuildExternalAddress(String host, int port, boolean allowRebuildRouterInfo) {
        if (_log.shouldDebug())
            _log.debug("Rebuilding the external address -> " + host + ':' + port);
        boolean isIPv6 = host != null && host.contains(":");
        if (isIPv6 && host.equals(":"))
            host = null;
        if (_context.router().isHidden())
            return rebuildHiddenExternalAddress(host, port, allowRebuildRouterInfo, isIPv6);
        OrderedProperties options = new OrderedProperties();
        boolean introducersRequired = introducersRequired(isIPv6);
        // DNS name assumed IPv4
        boolean directIncluded = !introducersRequired && allowDirectUDP() && port > 0 && host != null;
        if (directIncluded) {
            options.setProperty(UDPAddress.PROP_PORT, String.valueOf(port));
            options.setProperty(UDPAddress.PROP_HOST, host);
        }
        boolean introducersIncluded = introducersRequired && selectIntroducers(isIPv6, getCurrentAddress(isIPv6), options);
        // if we have explicit external addresses, they had better be reachable
        options.setProperty(UDPAddress.PROP_CAPACITY, selectCapacity(isIPv6, directIncluded, introducersRequired));
        // MTU since 0.9.2
        int mtu = getMTU(isIPv6);
        if (mtu != _defaultMTU && mtu > 0)
            options.setProperty(UDPAddress.PROP_MTU, Integer.toString(mtu));
        if (directIncluded || introducersIncluded)
            return rebuildPublishedAddress(host, port, allowRebuildRouterInfo, isIPv6, directIncluded, introducersIncluded, mtu, options);
        return rebuildEmptyAddress(host, port, allowRebuildRouterInfo, isIPv6, introducersRequired, mtu);
    }

    /**
     * <p>Rebuild the external address of a hidden router: nothing is published,
     * so only an address with 4/6 caps is made.
     *
     * @param host new validated host or null
     * @param port new validated port or 0/-1
     * @param allowRebuildRouterInfo whether to tell the router
     * @param isIPv6 true for an IPv6 address
     * @return the new address if changed, else null
     */
    private RouterAddress rebuildHiddenExternalAddress(String host, int port, boolean allowRebuildRouterInfo, boolean isIPv6) {
        OrderedProperties options = new OrderedProperties();
        // save the external address, since we didn't publish it
        if (port > 0 && host != null) {
            RouterAddress old = getCurrentExternalAddress(isIPv6);
            if (old == null || !host.equals(old.getHost()) || port != old.getPort()) {
                options.setProperty(UDPAddress.PROP_PORT, String.valueOf(port));
                options.setProperty(UDPAddress.PROP_HOST, host);
                RouterAddress local = new RouterAddress(getPublishStyle(), options, SSU_OUTBOUND_COST);
                replaceCurrentExternalAddress(local, isIPv6);
                options = new OrderedProperties();
            }
        }
        // As of 0.9.50, make an address with only 4/6 caps
        String caps;
        int mtu;
        TransportUtil.IPv6Config config = getIPv6Config();
        if (config == IPV6_ONLY) {
            caps = CAP_IPV6;
            mtu = getMTU(true);
        } else if (config != IPV6_DISABLED && hasIPv6Address()) {
            caps = CAP_IPV4_IPV6;
            mtu = getMTU(true);
        } else {
            caps = CAP_IPV4;
            mtu = getMTU(false);
        }
        options.setProperty(UDPAddress.PROP_CAPACITY, caps);
        if (mtu != _defaultMTU && mtu > 0)
            options.setProperty(UDPAddress.PROP_MTU, Integer.toString(mtu));
        if (mtu >= PeerState2.MIN_MTU || mtu == 0)
            addSSU2Options(options);
        RouterAddress current = getCurrentAddress(false);
        RouterAddress addr = new RouterAddress(getPublishStyle(), options, SSU_OUTBOUND_COST);
        if (!addr.deepEquals(current)) {
            if (_log.shouldInfo())
                _log.info("Address rebuilt -> " + addr);
            replaceAddress(addr);
            if (allowRebuildRouterInfo)
                rebuildRouterInfo();
        } else {
            addr = null;
        }
        _needsRebuild = false;
        return addr;
    }

    /**
     * <p>Pick inbound introducers for the address options.
     * The intro manager now sorts introducers, so deepEquals() will not fail
     * even with the same introducers (was only a problem when we had very
     * very few peers to pick from).
     *
     * @param isIPv6 true for an IPv6 address
     * @param current current address, used as the introducer pool source
     * @param options address options to fill in
     * @return true if introducers were selected
     */
    private boolean selectIntroducers(boolean isIPv6, RouterAddress current, OrderedProperties options) {
        int found = _introManager.pickInbound(current, isIPv6, options, PUBLIC_RELAY_COUNT);
        if (found > 0) {
            if (_log.shouldInfo())
                _log.info("Selected " + (isIPv6 ? "IPv6 " : "") + "introducers: " + found);
            long now = _context.clock().now();
            if (isIPv6)
                _v6IntroducersSelectedOn = now;
            else
                _v4IntroducersSelectedOn = now;
            return true;
        }
        // no introducers found; logged elsewhere
        return false;
    }

    /**
     * <p>Select the address capacity string for the given state.
     *
     * @param isIPv6 true for an IPv6 address
     * @param directIncluded whether a direct address is in the options
     * @param introducersRequired whether this address must have introducers
     * @return the capacity string
     */
    private String selectCapacity(boolean isIPv6, boolean directIncluded, boolean introducersRequired) {
        if (!canTestAsCharlie(isIPv6)) {
            // we could still be a Bob, but we don't have separate caps for Bob and Charlie
            return isIPv6 ? CAP_IPV6 : CAP_IPV4;
        } else if (introducersRequired || !canIntroduce(isIPv6)) {
            if (!directIncluded) {
                if (isIPv6) {return CAP_TESTING_6;}
                else {return CAP_TESTING_4;}
            } else {return CAP_TESTING;}
        } else {return CAP_TESTING_INTRO;}
    }

    /**
     * <p>Publish the fully populated address (direct and/or introducers).
     *
     * @param host new validated host or null
     * @param port new validated port or 0/-1
     * @param allowRebuildRouterInfo whether to tell the router
     * @param isIPv6 true for an IPv6 address
     * @param directIncluded whether a direct address is in the options
     * @param introducersIncluded whether introducers are in the options
     * @param mtu the MTU for this address
     * @param options address options (host, port, caps, mtu, introducers)
     * @return the new address if changed, else null
     */
    private RouterAddress rebuildPublishedAddress(String host, int port, boolean allowRebuildRouterInfo, boolean isIPv6,
                                                  boolean directIncluded, boolean introducersIncluded, int mtu, OrderedProperties options) {
        // SSU seems to regulate at about 85%, so make it a little higher.
        // If this is too low, both NTCP and SSU always have incremented cost and
        // the whole mechanism is not helpful.
        int cost = DEFAULT_COST;
        if (ADJUST_COST && !haveCapacity(91))
            cost += CONGESTION_COST_ADJUSTMENT;
        if (introducersIncluded)
            cost += 2;
        if (isIPv6) {
            TransportUtil.IPv6Config config = getIPv6Config();
            if (config == IPV6_PREFERRED)
                cost--;
            else if (config == IPV6_NOT_PREFERRED)
                cost++;
        }
        if (mtu >= PeerState2.MIN_MTU || mtu == 0)
            addSSU2Options(options);
        RouterAddress addr = new RouterAddress(getPublishStyle(), options, cost);

        RouterAddress current = getCurrentAddress(isIPv6);
        boolean wantsRebuild = !addr.deepEquals(current);

        // save the external address, even if we didn't publish it
        if (port > 0 && host != null) {
            RouterAddress local;
            if (directIncluded) {
                local = addr;
            } else {
                OrderedProperties localOpts = new OrderedProperties();
                localOpts.setProperty(UDPAddress.PROP_PORT, String.valueOf(port));
                localOpts.setProperty(UDPAddress.PROP_HOST, host);
                local = new RouterAddress(getPublishStyle(), localOpts, cost);
            }
            replaceCurrentExternalAddress(local, isIPv6);
        }

        if (wantsRebuild) {
            if (_log.shouldInfo())
                _log.info("Address rebuilt\n* " + addr);
            replaceAddress(addr);
            if (!isIPv6 &&
                getCurrentAddress(true) == null &&
                getIPv6Config() != IPV6_DISABLED &&
                hasIPv6Address()) {
                // Also make an empty "6" address
                OrderedProperties opts = new OrderedProperties();
                opts.setProperty(UDPAddress.PROP_CAPACITY, CAP_IPV6);
                mtu = getMTU(true);
                if (mtu != _defaultMTU && mtu > 0)
                    opts.setProperty(UDPAddress.PROP_MTU, Integer.toString(mtu));
                addSSU2Options(opts);
                RouterAddress addr6 = new RouterAddress(getPublishStyle(), opts, SSU_OUTBOUND_COST);
                replaceAddress(addr6);
            }
            // warning, this calls back into us with allowRebuildRouterInfo = false,
            // via CSFI.createAddresses->TM.getAddresses()->updateAddress()->REA
            if (allowRebuildRouterInfo)
                rebuildRouterInfo();
        } else {
            addr = null;
        }

        _needsRebuild = false;
        return addr;
    }

    /**
     * <p>No direct address and no introducers available; publish an empty
     * "4" or "6" address so peers know the address exists, and retry later.
     *
     * @param host new validated host or null
     * @param port new validated port or 0/-1
     * @param allowRebuildRouterInfo whether to tell the router
     * @param isIPv6 true for an IPv6 address
     * @param introducersRequired whether this address must have introducers
     * @param mtu the MTU for this address
     * @return the new address if changed, else null
     */
    private RouterAddress rebuildEmptyAddress(String host, int port, boolean allowRebuildRouterInfo, boolean isIPv6,
                                              boolean introducersRequired, int mtu) {
        long uptime = _context.router().getUptime();
        if (_log.shouldWarn() && uptime > 3*60*1000) {
            _log.warn("Failed to rebuild our " + (isIPv6 ? "IPv6 " : "") + "SSU address" + (introducersRequired ? " -> Need introducers" : ""));
        }
        _needsRebuild = true;
        // save the external address, even if we didn't publish it
        if (port > 0 && host != null) {
            OrderedProperties localOpts = new OrderedProperties();
            localOpts.setProperty(UDPAddress.PROP_PORT, String.valueOf(port));
            localOpts.setProperty(UDPAddress.PROP_HOST, host);
            RouterAddress local = new RouterAddress(getPublishStyle(), localOpts, DEFAULT_COST);
            replaceCurrentExternalAddress(local, isIPv6);
        }
        // Make an empty "4" or "6" address
        OrderedProperties opts = new OrderedProperties();
        opts.setProperty(UDPAddress.PROP_CAPACITY, isIPv6 ? CAP_IPV6 : CAP_IPV4);
        if (mtu != _defaultMTU && mtu > 0)
            opts.setProperty(UDPAddress.PROP_MTU, Integer.toString(mtu));
        if (mtu >= PeerState2.MIN_MTU || mtu == 0)
            addSSU2Options(opts);
        RouterAddress addr = new RouterAddress(getPublishStyle(), opts, SSU_OUTBOUND_COST);
        RouterAddress current = getCurrentAddress(isIPv6);
        boolean wantsRebuild = !addr.deepEquals(current);
        if (!wantsRebuild)
            return null;
        replaceAddress(addr);
        if (allowRebuildRouterInfo)
            rebuildRouterInfo();
        return addr;
    }

    /**
     * <p>Simple storage of IP and port, since
     * we don't put them in the real, published RouterAddress anymore
     * if we are firewalled.
     * <p>
     * Side effect: Sets our MTU
     * <p>
     * Caller must sync on _rebuildLock.
     *
     * @param ra the new external address to store, with host and port options
     * @param isIPv6 true to store it as the current IPv6 address, false for IPv4
     * @since 0.9.18
     */
    private void replaceCurrentExternalAddress(RouterAddress ra, boolean isIPv6) {
        if (isIPv6)
            _currentOurV6Address = ra;
        else
            _currentOurV4Address = ra;
        try {
            InetAddress ia = InetAddress.getByName(ra.getHost());
            setMTU(ia);
        } catch (UnknownHostException uhe) { /* ignored */ }
    }

    /**
     * <p>Avoid deadlocks part 999.
     * @since 0.9.49
     */
    private void rebuildRouterInfo() {
        (new RebuildEvent()).schedule(0);
    }

    /**
     * <p>Creates the periodic SSU2 rebuild timer event.
     *
     * @since 0.9.49
     */
    private class RebuildEvent extends SimpleTimer2.TimedEvent {
        /** <p>Rebuild event. */
        public RebuildEvent() {
            super(_context.simpleTimer2());
        }
        /** <p>Time reached. */
        public void timeReached() {
            _context.router().rebuildRouterInfo(true);
        }
    }

    /**
     * <p>Simple fetch of stored IP and port, since
     * we don't put them in the real, published RouterAddress anymore
     * if we are firewalled.
     *
     * @param isIPv6 true for IPv6, false for IPv4
     * @return the external address or null
     * @since 0.9.18, public for PacketBuilder2 and TransportManager since 0.9.50
     */
    public RouterAddress getCurrentExternalAddress(boolean isIPv6) {
        // deadlock thru here ticket #1699
        synchronized (_rebuildLock) {
            return isIPv6 ? _currentOurV6Address : _currentOurV4Address;
        }
    }

    /**
     * <p>Replace then tell NTCP that we changed.
     *
     * @param address the new address or null to remove all
     */
    @Override
    protected void replaceAddress(RouterAddress address) {
        super.replaceAddress(address);
        _context.commSystem().notifyReplaceAddress(address);
    }

    /**
     * <p>Remove then tell NTCP that we changed.
     *
     * @param address the address to remove
     * @since 0.9.20
     */
    @Override
    protected void removeAddress(RouterAddress address) {
        super.removeAddress(address);
        _context.commSystem().notifyRemoveAddress(address);
    }

    /**
     * <p>Remove then tell NTCP that we changed.
     *
     * @param ipv6 true to remove the IPv6 address, false for IPv4
     * @since 0.9.20
     */
    @Override
    protected void removeAddress(boolean ipv6) {
        super.removeAddress(ipv6);
        if (ipv6)
            _lastInboundIPv6 = 0;
        _context.commSystem().notifyRemoveAddress(ipv6);
    }

    /**
     * <p>Do we require introducers?
     *
     * @param ipv6 true to test the IPv6 side of our reachability, false for IPv4
     * @return true if we cannot accept unsolicited UDP packets on that side, or
     *         direct connections are disallowed, so outbound introducers are needed
     */
    private boolean introducersRequired(boolean ipv6) {
        if (_context.router().isHidden())
            return false;
        Status status = getReachabilityStatus();
        TransportUtil.IPv6Config config = getIPv6Config();
        if (ipv6) {
            if (!_haveIPv6Address)
                return false;
            if (config == IPV6_DISABLED)
                return false;
            if (isIPv6Firewalled())
                return true;
            switch (status) {
                case REJECT_UNSOLICITED:
                case DIFFERENT:
                case IPV4_OK_IPV6_FIREWALLED:
                case IPV4_UNKNOWN_IPV6_FIREWALLED:
                    if (_log.shouldDebug())
                        _log.debug("Require IPv6 introducers, status is " + status);
                    return true;
                default:
                    break;
            }
        } else {
            if (config == IPV6_ONLY)
                return false;
            if (isIPv4Firewalled())
                return true;
            switch (status) {
                case REJECT_UNSOLICITED:
                case DIFFERENT:
                case IPV4_FIREWALLED_IPV6_OK:
                case IPV4_FIREWALLED_IPV6_UNKNOWN:
                case IPV4_SNAT_IPV6_OK:
                case IPV4_SNAT_IPV6_UNKNOWN:
                if (_log.shouldDebug())
                    _log.debug("IPv4 introducers required -> Our status: " + status);
                return true;
                default:
                    break;
            }
        }
        if (!allowDirectUDP()) {
            if (_log.shouldDebug())
                _log.debug("Introducers required because we do not allow direct UDP connections");
            return true;
        }
        return false;
    }

    /**
     * <p>MIGHT we require introducers?
     * This is like introducersRequired, but if we aren't sure, this returns true.
     * Used only by {@link EstablishmentManager}.
     *
     * @param ipv6 {@code true} to test the IPv6 side of our reachability
     * @return {@code true} if introducers may be required
     * @since 0.9.24
     */
    boolean introducersMaybeRequired(boolean ipv6) {
        if (_context.router().isHidden())
            return false;
        Status status = getReachabilityStatus();
        TransportUtil.IPv6Config config = getIPv6Config();
        if (ipv6) {
            if (!_haveIPv6Address)
                return false;
            if (config == IPV6_DISABLED)
                return false;
            if (isIPv6Firewalled())
                return true;
            switch (status) {
                case REJECT_UNSOLICITED:
                case DIFFERENT:
                case IPV4_OK_IPV6_FIREWALLED:
                case IPV4_UNKNOWN_IPV6_FIREWALLED:
                case IPV4_OK_IPV6_UNKNOWN:
                case IPV4_FIREWALLED_IPV6_UNKNOWN:
                case UNKNOWN:
                    return _introManager.introducerCount(true) < 3 * MIN_INTRODUCER_POOL;
                default:
                    break;
            }
        } else {
            if (config == IPV6_ONLY)
                return false;
            if (isIPv4Firewalled())
                return true;
            switch (status) {
                case REJECT_UNSOLICITED:
                case DIFFERENT:
                case IPV4_FIREWALLED_IPV6_OK:
                case IPV4_FIREWALLED_IPV6_UNKNOWN:
                case IPV4_UNKNOWN_IPV6_OK:
                case IPV4_UNKNOWN_IPV6_FIREWALLED:
                case UNKNOWN:
                return _introManager.introducerCount(false) < 3 * MIN_INTRODUCER_POOL;
                default:
                    break;
            }
        }
        return !allowDirectUDP();
    }

    /**
     * <p>For EstablishmentManager.
     *
     * @param ipv6 {@code true} to test the IPv6 side of our reachability
     * @return {@code true} if we are eligible to offer relay introductions
     * @since 0.9.3
     */
    boolean canIntroduce(boolean ipv6) {
        // we don't expect inbound connections when hidden, but it could happen
        // Don't offer if we are approaching max connections. While Relay Intros do not
        // count as connections, we have to keep the connection to this peer up longer if
        // we are offering introductions.
        return
            !SystemVersion.isAndroid() &&
            (!_context.router().isHidden()) &&
            (!introducersRequired(ipv6)) &&
            haveCapacity() &&
            (!_context.netDb().floodfillEnabled()) &&
            (!ipv6 || _haveIPv6Address) &&
            ((!ipv6 && getIPv6Config() != IPV6_ONLY) ||
             (ipv6 && getIPv6Config() != IPV6_DISABLED)) &&
            _introManager.introducedCount() < IntroductionManager.MAX_OUTBOUND &&
            _introManager.introducedCount() < getMaxConnections() / 4;
    }

    /**
     * <p>Whether direct UDP connections to other routers are allowed; defaults to true.
     *
     * @return false only if i2np.udp.allowDirect is explicitly set to false
     */
    private boolean allowDirectUDP() {
        return _context.getBooleanPropertyDefaultTrue(PROP_ALLOW_DIRECT);
    }

    /**
     * <p>Packet handler status.
     *
     * @return the handler's status string, or empty if not yet started
     */
    String getPacketHandlerStatus() {
        PacketHandler handler = _handler;
        if (handler != null)
            return handler.getHandlerStatus();
        else
            return "";
    }

    /**
     * <p>The packet handler.
     *
     * @return the handler, or null if not yet started
     */
    PacketHandler getPacketHandler() {
        return _handler;
    }

    /**
     * <p>Handle a failed outbound message.
     * @param msg the outbound message
     */
    public void failed(OutboundMessageState msg) { failed(msg, true); }

    /**
     * <p>Handle a failed outbound message, blaming the peer only after
     * MAX_CONSECUTIVE_FAILED failures with no recent activity.
     *
     * @param msg the outbound message
     * @param allowPeerFailure {@code false} to count the failure without blaming the peer
     */
    void failed(OutboundMessageState msg, boolean allowPeerFailure) {
        if (msg == null) return;
        OutNetMessage m = msg.getMessage();
        if ( allowPeerFailure && (msg.getPeer() != null) &&
             ( (msg.getMaxSends() >= OutboundMessageFragments.MAX_VOLLEYS) ||
               (msg.isExpired())) ) {
            int consecutive = msg.getPeer().incrementConsecutiveFailedSends();
            if (_log.shouldInfo())
                _log.info("Consecutive failure #" + consecutive
                          + " (MsgID " + msg.getMessageId() + ") to " + msg.getPeer().toShortString());
            // Relaxed: only drop after more consecutive failures AND longer timeouts,
            // to handle NAT port churn without prematurely dropping peers
            long now = _context.clock().now();
            if (consecutive < MAX_CONSECUTIVE_FAILED ||
                now - msg.getPeer().getLastSendFullyTime() <= 90*1000 ||
                now - msg.getPeer().getLastReceiveTime() <= 120*1000) {
                // recent activity on the connection — keep it alive
            } else {
                _context.statManager().addRateData("udp.dropPeerConsecutiveFailures", consecutive, msg.getPeer().getInactivityTime());
                sendDestroy(msg.getPeer(), SSU2Util.REASON_FRAME_TIMEOUT);
                dropPeer(msg.getPeer(), true, "too many failures");
            }
        } else {
            if (_log.shouldDebug())
                _log.debug("Failed sending " + msg + " to " + msg.getPeer());
        }
        //noteSend(msg, false);
        if (m != null)
            super.afterSend(m, false);
    }

    /**
     * <p>Handle a failed outbound network message.
     * @param msg the outbound network message
     * @param reason the failure reason
     */
    public void failed(OutNetMessage msg, String reason) {
        if (msg == null) return;
        if (_log.shouldInfo())
            _log.info("Send failed -> " + reason + " (MsgID " + msg.getMessageId() + ' ' + msg.getMessageType() + ')');

        if (_context.messageHistory().getDoLog())
            _context.messageHistory().sendMessage(msg.getMessageType(), msg.getMessageId(), msg.getExpiration(),
                                              msg.getTarget().getIdentity().calculateHash(), false, reason);
        super.afterSend(msg, false);
    }

    /**
     * <p>Handle a successful outbound message.
     * @param msg the outbound message
     */
    public void succeeded(OutboundMessageState msg) {
        if (msg == null) return;
        // No row here. The ACK that completed the message logs it, naming the
        // peer, the MsgID, the volleys it took and how long it was outstanding -
        // 1,411 of these rows and 1,408 ACK rows in one log window, for the same
        // event. udp.sendConfirmTime is the stat for the ones that complete
        // without an ACK row, found complete while allocating a send.
        OutNetMessage m = msg.getMessage();
        if (m != null)
            super.afterSend(m, true);
    }

    /** <p>Count peers. */
    public int countPeers() {
            return _peersByIdent.size();
    }

    /** <p>Peer counts. */
    public int[] getPeerCounts() {
        int[] rv = new int[8];
        long old = _context.clock().now() - 60*1000L;
        for (PeerState peer : _peersByIdent.values()) {
            if ((peer.getMessagesReceived() > 0 && peer.getLastReceiveTime() >= old) ||
                (peer.getMessagesSent() > 0 && peer.getLastSendTime() >= old)) {
                int idx = 4;
                if (peer.isIPv6())
                    idx += 2;
                if (!peer.isInbound())
                    idx++;
                rv[idx]++;
            }
        }
        return rv;
    }

    /** <p>Active peers. */
    public int countActivePeers() {
        long old = _context.clock().now() - 60*1000L;
        int active = 0;
        for (PeerState peer : _peersByIdent.values()) {
            // PeerState initializes times at construction, so check message count also
            if ((peer.getMessagesReceived() > 0 && peer.getLastReceiveTime() >= old) ||
                (peer.getMessagesSent() > 0 && peer.getLastSendTime() >= old)) {
                active++;
            }
        }
        return active;
    }

    /** <p>Active send peers. */
    public int countActiveSendPeers() {
        long old = _context.clock().now() - 60*1000L;
        int active = 0;
        for (PeerState peer : _peersByIdent.values()) {
                if (peer.getLastSendFullyTime() >= old)
                    active++;
            }
        return active;
    }

    @Override
    public boolean isEstablished(Hash dest) {
        return _peersByIdent.containsKey(dest);
    }

    /**
     * <p>Whether the peer for the given destination is backlogged.
     *
     * @return true if messages are queued for the peer, awaiting responses
     * @since 0.9.3
     */
    @Override
    public boolean isBacklogged(Hash dest) {
        PeerState peer =  _peersByIdent.get(dest);
        return peer != null && peer.isBacklogged();
    }

    @Override
    public boolean isConnecting(Hash dest) {
        return _establisher != null && _establisher.isConnecting(dest);
    }

    /**
     * <p>Tell the transport that we may disconnect from this peer.
     * This is advisory only.
     *
     * @param peer the peer to consider
     * @since 0.9.24
     */
    @Override
    public void mayDisconnect(final Hash peer) {
        /** <p>Peer state. */
        final PeerState ps =  _peersByIdent.get(peer);
        if (ps != null &&
            ps.getWeRelayToThemAs() <= 0 &&
            (ps.getTheyRelayToUsAs() <= 0 || ps.getIntroducerTime() < _context.clock().now() - 2*60*60*1000L) &&
            ps.getMessagesReceived() <= 2 && ps.getMessagesSent() <= 2) {
            ps.setMayDisconnect();
        }
    }

    /** <p>Force disconnect a peer. */
    public void forceDisconnect(Hash peer) {
        forceDisconnect(peer, null);
    }

    /** <p>Force disconnect with reason. */
    public void forceDisconnect(Hash peer, String reason) {
        PeerState ps =  _peersByIdent.get(peer);
        boolean isBanned = _context.banlist().isBanlisted(peer);
        boolean isBannedHard = _context.banlist().isBanlistedForever(peer);
        boolean isBlocklisted = _context.blocklist().isBlocklisted(peer);
        if (ps != null) {
            String banStatus;
            if (isBannedHard) {
                banStatus = "permanently banned ";
            } else if (isBanned) {
                banStatus = "temp banned ";
            } else if (isBlocklisted) {
                banStatus = "blocklisted ";
            } else {
                banStatus = "";
            }
            // A ban or blocklist action is an event worth a warning;
            // a plain forced disconnect is routine churn.
            boolean worthWarn = !banStatus.isEmpty();
            if (worthWarn ? _log.shouldWarn() : _log.shouldInfo()) {
                String reasonStr = reason != null ? " -> " + reason : "";
                String msg = "[SSU2] Forcing immediate disconnection of " +
                             banStatus +
                             "Router [" + peer.toShortBase64() + "]" + reasonStr;
                if (worthWarn) {
                    _log.warn(msg);
                } else {
                    _log.info(msg);
                }
            }
            dropPeer(ps, true, "router");
        }
    }

    /**
     * <p>Whether a new connection is allowed.
     * @return true if connection is allowed
     */
    public boolean allowConnection() {
        int maxConn = getMaxConnections();
        // getStatus() walks every transport and reads properties; it was called six
        // times in this one expression, on a path a spoofed session request reaches
        Status status = _context.commSystem().getStatus();
        boolean weAreFirewalled = status == Status.REJECT_UNSOLICITED ||
                                  status == Status.IPV4_FIREWALLED_IPV6_OK ||
                                  status == Status.IPV4_FIREWALLED_IPV6_UNKNOWN ||
                                  status == Status.IPV4_OK_IPV6_FIREWALLED ||
                                  status == Status.IPV4_UNKNOWN_IPV6_FIREWALLED ||
                                  status == Status.IPV4_DISABLED_IPV6_FIREWALLED;
        if (weAreFirewalled) {maxConn = (int) (maxConn * 2.5);} // Increase from 1.5x to 2.5x for firewalled routers
        return _peersByIdent.size() < maxConn;
    }

    /**
     * <p>Return our peer clock skews on this transport.
     * List composed of Long, each element representing a peer skew in seconds.
     * A positive number means our clock is ahead of theirs.
     * @return the clock skews
     */
    @Override
    public List<Long> getClockSkews() {
        List<Long> skews = new ArrayList<>(_peersByIdent.size());

        // If our clock is way off, we may not have many (or any) successful connections,
        // so try hard in that case to return good data
        boolean includeEverybody = _context.router().getUptime() < 10*60*1000 || _peersByIdent.size() < 10;
        long now = _context.clock().now();
        for (PeerState peer : _peersByIdent.values()) {
            if ((!includeEverybody) && now - peer.getLastReceiveTime() > 60*1000)
                continue; // skip old peers
            if (peer.getRTT() > 1250)
                continue; // Big RTT makes for a poor calculation
            skews.add(Long.valueOf(peer.getClockSkew() / 1000));
        }
        return skews;
    }

    /**
     * <p>XDH key factory for SSU2, or null if not configured for SSU2.
     *
     * @return null if not configured for SSU2
     * @since 0.9.54
     */
    X25519KeyFactory getXDHFactory() {
        return _xdhFactory;
    }

    /**
     * <p>Packet builder for SSU2, or null if not configured for SSU2.
     *
     * @return null if not configured for SSU2
     * @since 0.9.54
     */
    PacketBuilder2 getBuilder2() {
        return _packetBuilder2;
    }

    /**
     * <p>The introduction manager.
     *
     * @return the manager, or null if not started
     * @since 0.9.54
     */
    IntroductionManager getIntroManager() {
        return _introManager;
    }

    /**
     * <p>The peer test manager.
     *
     * @return the manager, or null if not started
     * @since 0.9.54
     */
    PeerTestManager getPeerTestManager() {
        return _testManager;
    }

    /**
     * <p>The inbound fragment reassembler.
     *
     * @return the reassembler, or null if not started
     * @since 0.9.54
     */
    InboundMessageFragments getInboundFragments() {
        return _inboundFragments;
    }

    /**
     * <p>Does nothing.
     * @deprecated as of 0.9.31
     */
    @Override
    @Deprecated
    public void renderStatusHTML(Writer out, String urlBase, int sortFlags) throws IOException {
        // Deprecated - moved to routerconsole
    }

    /** <p>A bid shared by all peers in one class, cached to reduce object churn. */
    private class SharedBid extends TransportBid {
        /**
         * <p>Latency ms.
         *
         * @param ms the bid latency in milliseconds
         */
        public SharedBid(int ms) { super(); setLatencyMs(ms); }
        @Override
        public Transport getTransport() { return UDPTransport.this; }
        /**
         * <p>String representation.
         *
         * @return the transport and latency
         */
        @Override
        public String toString() { return "UDP bid @ " + getLatencyMs(); }
    }

    /**
     * <p>Time past which a ping keeps the firewall open, 30 seconds; firewalls
     * have been seen to change ports after 40.
     */
    private static final long PING_FIREWALL_TIME = 30*1000L;
    /** <p>Half of that, the time by which the ping must be sent. */
    private static final long PING_FIREWALL_CUTOFF = PING_FIREWALL_TIME / 2;
    /** <p>Peer slices pinged one per loop. */
    private static final int SLICES = 4;
    /** <p>Loop interval while pings are due. */
    private static final long SHORT_LOOP_TIME = PING_FIREWALL_CUTOFF / (SLICES + 1);
    /** <p>Loop interval while no pings are due. */
    private static final long LONG_LOOP_TIME = 25*1000L;
    /** <p>Amount the expire timeout grows per adjustment. */
    private static final long EXPIRE_INCREMENT = 15*1000L;
    /** <p>Amount the expire timeout shrinks per adjustment. */
    private static final long EXPIRE_DECREMENT = 45*1000L;
    /** <p>Idle time past which a peer may be disconnected. */
    private static final long MAY_DISCON_TIMEOUT = 15*1000L;
    /** <p>The router info is re-stored every 29 minutes. */
    private static final long RI_STORE_INTERVAL = 29*60*1000L;

    /** <p>Timer expiring idle peers and pinging the rest. */
    private class ExpirePeerEvent extends SimpleTimer2.TimedEvent {
        /** <p>Scratch list for the peers examined each loop. */
        private final List<PeerState> _expireBuffer;
        /** <p>True while the timer should keep rescheduling. */
        private volatile boolean _alive;
        /** <p>Loops run since the transport started. */
        private int _runCount;
        /** <p>True if the last loop used the short interval. */
        private boolean _lastLoopShort;

        /** <p>Expire peer event. */
        public ExpirePeerEvent() {
            super(_context.simpleTimer2());
            _expireBuffer = new ArrayList<>();
        }

        /** <p>Time reached. */
        public void timeReached() {
            int totalPeers = _peersByIdent.size();
            int maxConn = getMaxConnections();
            // Stats: peer counts and sent-messages backlog
            _context.statManager().addRateData("udp.peerCount", totalPeers);
            _context.statManager().addRateData(STAT_PEER_COUNT_MAX, maxConn);
            if (!_peersByIdent.isEmpty()) {
                // Sample sent-messages backlog across peers (every 4th peer for perf)
                int sentTotal = 0;
                int sampled = 0;
                int idx = 0;
                for (PeerState ps : _peersByIdent.values()) {
                    if ((idx++ & 3) == 0) {
                        sentTotal += ((PeerState2) ps).sentMessagesSize();
                        sampled++;
                    }
                }
                if (sampled > 0)
                    _context.statManager().addRateData("udp.sentMessagesDepth", sentTotal / sampled);
            }

            boolean weAreFirewalled = isFirewalled(_context.commSystem().getStatus());

            // Increase allowed idle time if we are well under allowed connections, otherwise decrease
            // Much more lenient capacity check for firewalled routers to keep peers longer
            boolean haveCap = haveCapacity(weAreFirewalled ? 15 : 33); // 15% instead of 25% for firewalled
            _expireTimeout = adjustExpireTimeout(_expireTimeout, haveCap, _lastLoopShort);

            long now = _context.clock().now();
            boolean overCapacity = totalPeers > maxConn;
            // Hard cap: when over max connections, use aggressive 30s idle cutoff
            long overCapCutoff = idleHardCutoff(now, overCapacity);
            // Use much more lenient timeouts for firewalled routers to retain peers
            long shortInactivityCutoff = inactivityCutoff(now, _expireTimeout, weAreFirewalled, 25*60*1000L);  // Min 25 minutes
            long longInactivityCutoff = inactivityCutoff(now, EXPIRE_TIMEOUT, weAreFirewalled, 45*60*1000L); // Min 45 minutes

            // MAY_DISCON_TIMEOUT cutoff for stale peer cleanup
            final long mayDisconCutoff = now - MAY_DISCON_TIMEOUT;
            long pingCutoff = now - (2 * 60*60*1000L);
            long pingFirewallCutoff = now - PING_FIREWALL_CUTOFF;
            boolean shouldPingFirewall = !STATUS_OK.contains(_reachabilityStatus);
            int currentListenPort = getListenPort(false);
            // Whether one ping covers every IPv4 peer, see pingOneIPv4Only() -
            // the published address, not getExternalPort(), which falls back to the
            // local port and hides the NAT's translation for a firewalled router.
            boolean pingOneIPv4Only = pingOneIPv4Only(shouldPingFirewall, isSymNatted(),
                                                      currentListenPort,
                                                      getCurrentExternalAddress(false));
            boolean pingedIPv4 = false;
            boolean shortLoop = shouldPingFirewall || !haveCap || _context.netDb().floodfillEnabled();
            long loopTime = shortLoop ? SHORT_LOOP_TIME : LONG_LOOP_TIME;
            _lastLoopShort = shortLoop;
            _expireBuffer.clear();
            _runCount++;

                for (PeerState peer : _peersByIdent.values()) {
                    // An idle peer is not in the send pool, so nothing else
                    // releases the packets it sent that were never acknowledged
                    peer.sweepSentMessages(now);
                    // Hard cap enforcement: drop peers idle >30s when over capacity
                    if (overCapacity &&
                        idleSince(peer.getLastReceiveTime(), peer.getLastSendTime(), overCapCutoff)) {
                        _expireBuffer.add(peer);
                        continue;
                    }
                    long tierCutoff;
                    // if we offered to introduce them, or we used them as introducer in last 2 hours
                    if (reliedOnRecently(peer.getWeRelayToThemAs(), peer.getIntroducerTime(), pingCutoff)) {
                        tierCutoff = longInactivityCutoff;
                    } else if (mayDisconnectLowTraffic(haveCap, peer.isInbound(), peer.getMayDisconnect(),
                                                       peer.getMessagesReceived(), peer.getMessagesSent())) {
                        tierCutoff = mayDisconCutoff;
                    } else {
                        tierCutoff = shortInactivityCutoff;
                    }
                    if (idleSince(peer.getLastReceiveTime(), peer.getLastSendTime(), tierCutoff)) {
                        _expireBuffer.add(peer);
                    } else if (shouldFirewallPing(needsFirewallPing(shouldPingFirewall, pingedIPv4,
                                                                    peer.isIPv6()),
                                                  firewallPingSliceMatched(_runCount, peer.hashCode()),
                                                  peer.getLastSendOrPingTime(), peer.getLastReceiveTime(),
                                                  pingFirewallCutoff)) {
                        // ping if firewall is mapping the port to keep port the same...
                        // if the port changes we are screwed
                        if (_log.shouldDebug())
                            _log.debug("Pinging for firewall: " + peer);
                        // don't update or idle time won't be right and peer won't get dropped
                        // TODO if both sides are firewalled should only one ping
                        // or else session will stay open forever?
                        //peer.setLastSendTime(now);
                        UDPPacket ping;
                        try {ping = _packetBuilder2.buildPing((PeerState2) peer);}
                        catch (IOException ioe) {continue;}
                        send(ping);
                        peer.setLastPingTime(now);
                        // Only a shared mapping lets one ping stand for the rest of
                        // the pass, and an IPv6 peer is never covered by an IPv4 one.
                        if (pingOneIPv4Only && !peer.isIPv6())
                            pingedIPv4 = true;
                    } else {
                        // periodically send our RI
                        long uptime = now - peer.getKeyEstablishedTime();
                        if (shouldStoreRI(uptime, loopTime)) {
                            DatabaseStoreMessage dsm = _establisher.getOurInfo();
                            send(dsm, peer);
                        }
                    }
                }

            if (!_expireBuffer.isEmpty()) {
                if (_log.shouldDebug())
                    _log.debug("Expiring " + _expireBuffer.size() + " peers");
                _context.statManager().addRateData("udp.peerExpired", _expireBuffer.size());
                for (PeerState peer : _expireBuffer) {
                    sendDestroy(peer, SSU2Util.REASON_TIMEOUT);
                    dropPeer(peer, false, "idle too long");
                    // TODO sleep to limit burst like in destroyAll() ??
                    // but we are on the timer thread...
                    // hopefully this isn't too many at once
                    // ... or only send a max of x, then requeue
                }
                _expireBuffer.clear();
            }
if (_alive)
                schedule(loopTime);
        }

        /**
         * <p>Alive flag.
         *
         * @param isAlive true to mark the job alive and reschedule it at the
         *                long loop time, false to let it wind down
         */
        public void setIsAlive(boolean isAlive) {
            _alive = isAlive;
            if (isAlive) {
                reschedule(LONG_LOOP_TIME);
            } else {
                cancel();
            }
        }
    }

    /**
     * <p>Whether a comm-system reachability status means we are firewalled for
     * at least one address family.
     *
     * @param status the current comm-system status
     * @return true for any of the six firewalled statuses
     * @since 0.9.71+
     */
    static boolean isFirewalled(net.i2p.router.CommSystemFacade.Status status) {
        return status == net.i2p.router.CommSystemFacade.Status.REJECT_UNSOLICITED ||
               status == net.i2p.router.CommSystemFacade.Status.IPV4_FIREWALLED_IPV6_OK ||
               status == net.i2p.router.CommSystemFacade.Status.IPV4_FIREWALLED_IPV6_UNKNOWN ||
               status == net.i2p.router.CommSystemFacade.Status.IPV4_OK_IPV6_FIREWALLED ||
               status == net.i2p.router.CommSystemFacade.Status.IPV4_UNKNOWN_IPV6_FIREWALLED ||
               status == net.i2p.router.CommSystemFacade.Status.IPV4_DISABLED_IPV6_FIREWALLED;
    }

    /**
     * <p>Adjust the idle-timeout towards the target as a function of spare
     * connection capacity, ramping slowly when the loop is running short.
     *
     * @param expireTimeout current idle-expire timeout
     * @param haveCap true when connection capacity remains
     * @param lastLoopShort true if the previous loop was a short (fast) pass
     * @return the adjusted timeout, clamped to [MIN_EXPIRE_TIMEOUT, EXPIRE_TIMEOUT]
     * @since 0.9.71+
     */
    static long adjustExpireTimeout(long expireTimeout, boolean haveCap, boolean lastLoopShort) {
        if (haveCap) {
            long inc;
            // don't adjust too quickly if we are looping fast
            if (lastLoopShort)
                inc = EXPIRE_INCREMENT * SHORT_LOOP_TIME / LONG_LOOP_TIME;
            else
                inc = EXPIRE_INCREMENT;
            return Math.min(expireTimeout + inc, EXPIRE_TIMEOUT);
        }
        long dec;
        if (lastLoopShort)
            dec = EXPIRE_DECREMENT * SHORT_LOOP_TIME / LONG_LOOP_TIME;
        else
            dec = EXPIRE_DECREMENT;
        return Math.max(expireTimeout - dec, MIN_EXPIRE_TIMEOUT);
    }

    /**
     * <p>Hard-cap idle cutoff: peers idle past this are dropped when the
     * connection maximum is exceeded, otherwise the cutoff is unbounded.
     *
     * @param now current time ms
     * @param overCapacity true when peer count exceeds the connection max
     * @return the idle cutoff (30s before now), or Long.MIN_VALUE when not over capacity
     * @since 0.9.71+
     */
    static long idleHardCutoff(long now, boolean overCapacity) {
        return overCapacity ? now - 30*1000L : Long.MIN_VALUE;
    }

    /**
     * <p>Idle cutoff for a peer tier. Firewalled routers keep peers much
     * longer by flooring the cutoff at {@code firewalledMin}.
     *
     * @param now current time ms
     * @param timeout idle timeout for this tier, in ms
     * @param weAreFirewalled true for lenient firewalled behavior
     * @param firewalledMin minimum timeout when firewalled
     * @return the inactivity cutoff; peers idle before it are expirable
     * @since 0.9.71+
     */
    static long inactivityCutoff(long now, long timeout, boolean weAreFirewalled, long firewalledMin) {
        return weAreFirewalled ? now - Math.max(timeout, firewalledMin) : now - timeout;
    }

    /**
     * <p>Whether we have recently relied on this peer as a relay or
     * introducer, in which case it gets the long inactivity tier.
     *
     * @param weRelayToThemAs nonzero when we offer this peer as introducer
     * @param introducerTime ms since this peer was used as introducer
     * @param pingCutoff the 2-hour reference cutoff
     * @return true if the peer was relied on recently
     * @since 0.9.71+
     */
    static boolean reliedOnRecently(long weRelayToThemAs, long introducerTime, long pingCutoff) {
        return weRelayToThemAs > 0 || introducerTime > pingCutoff;
    }

    /**
     * <p>Whether an inbound (or capacity-starved) peer with may-disconnect
     * set and near-zero traffic is a stale candidate for the aggressive
     * 15-second cutoff.
     *
     * @param haveCap true when connection capacity remains
     * @param inbound true if the peer connected inbound
     * @param mayDisconnect peer's may-disconnect flag
     * @param messagesReceived messages received from the peer
     * @param messagesSent messages sent to the peer
     * @return true when the peer qualifies for the stale-cutoff tier
     * @since 0.9.71+
     */
    static boolean mayDisconnectLowTraffic(boolean haveCap, boolean inbound, boolean mayDisconnect,
                                           int messagesReceived, int messagesSent) {
        return (!haveCap || !inbound) && mayDisconnect &&
               messagesReceived <= 2 && messagesSent <= 2;
    }

    /**
     * <p>Select the inactivity tier for a peer.
     *
     * @param reliedOnRecently peer acted as relay/introducer recently
     * @param mayDisconnectLowTraffic peer is stale and may disconnect
     * @param longInactivityCutoff lenient tier cutoff
     * @param mayDisconCutoff aggressive stale-peer cutoff
     * @param shortInactivityCutoff default tier cutoff
     * @return the cutoff to compare both last-send and last-receive against
     * @since 0.9.71+
     */
    static long pickInactivityCutoff(boolean reliedOnRecently, boolean mayDisconnectLowTraffic,
                                     long longInactivityCutoff, long mayDisconCutoff, long shortInactivityCutoff) {
        if (reliedOnRecently)
            return longInactivityCutoff;
        if (mayDisconnectLowTraffic)
            return mayDisconCutoff;
        return shortInactivityCutoff;
    }

    /**
     * <p>Whether a peer has been idle (no receive and no send) since the
     * given cutoff.
     *
     * @param lastReceive last receive time ms
     * @param lastSend last send time ms
     * @param cutoff inactivity cutoff ms
     * @return true if both activity stamps precede the cutoff
     * @since 0.9.71+
     */
    static boolean idleSince(long lastReceive, long lastSend, long cutoff) {
        return lastReceive < cutoff && lastSend < cutoff;
    }

    /**
     * <p>Firewall-keepalive slice gate: roughly one peer in SLICES pings per
     * pass, so pings are spread out over the short loop.
     *
     * @param runCount current expire-loop run counter
     * @param peerHash the peer's hashCode, to place it in a slice
     * @return true if this peer is scheduled for a keepalive ping
     * @since 0.9.71+
     */
    static boolean firewallPingSliceMatched(int runCount, int peerHash) {
        return ((runCount ^ peerHash) & (SLICES - 1)) == 0;
    }

    /**
     * <p>Whether a firewall keepalive ping should be sent to this peer:
     * ping mode on, peer in this pass's slice, and no send-or-ping or
     * receive in the PING_FIREWALL_CUTOFF window.
     *
     * @param shouldPingFirewall ping mode is active
     * @param sliceMatched peer selected for this pass
     * @param lastSendOrPing last send-or-ping time ms
     * @param lastReceive last receive time ms
     * @param pingFirewallCutoff ping-due cutoff ms
     * @return true when the keepalive ping should be sent
     * @since 0.9.71+
     */
    static boolean shouldFirewallPing(boolean shouldPingFirewall, boolean sliceMatched,
                                      long lastSendOrPing, long lastReceive, long pingFirewallCutoff) {
        return shouldPingFirewall && sliceMatched &&
               lastSendOrPing < pingFirewallCutoff && lastReceive < pingFirewallCutoff;
    }

    /**
     * <p>Whether one keepalive ping is enough for every IPv4 peer this pass, which
     * is only true when our own outbound mapping is shared: not symmetric NAT,
     * and the IPv4 address we publish really is the port we listen on. A
     * symmetric NAT keeps a mapping per destination even when one of those
     * mappings happens to preserve the local port, so it needs a ping per peer.
     * A published firewalled address carries no port (0), and no published
     * address at all means we do not know what is mapped - both ping everything.
     *
     * @param shouldPingFirewall ping mode is active
     * @param symNatted our NAT rewrites the source port per destination
     * @param listenPort the local IPv4 listen port, &lt;= 0 if not listening
     * @param publishedIPv4 the IPv4 address we publish, null if none
     * @return true when a single IPv4 ping refreshes the mapping for all peers
     * @since 0.9.72+
     */
    static boolean pingOneIPv4Only(boolean shouldPingFirewall, boolean symNatted,
                                   int listenPort, RouterAddress publishedIPv4) {
        return shouldPingFirewall && !symNatted && listenPort > 0 &&
               publishedIPv4 != null && publishedIPv4.getPort() == listenPort;
    }

    /**
     * <p>Whether this peer is still due a keepalive ping, given what this pass has
     * already refreshed. A ping to one IPv4 peer refreshes the others only when
     * the mapping is shared (see {@link #pingOneIPv4Only}); an IPv6 peer is never
     * covered by an IPv4 ping, because IPv6 firewall state is per session.
     *
     * @param shouldPingFirewall ping mode is active
     * @param pingedIPv4 an IPv4 peer was already pinged this pass
     * @param peerIsIPv6 this peer's address family is IPv6
     * @return true when this peer still needs a ping
     * @since 0.9.72+
     */
    static boolean needsFirewallPing(boolean shouldPingFirewall, boolean pingedIPv4,
                                     boolean peerIsIPv6) {
        return shouldPingFirewall && !(pingedIPv4 && !peerIsIPv6);
    }

    /**
     * <p>Whether the peer session key is old enough to warrant re-publishing
     * our RouterInfo. Publishes on the first loop at/after each RI_STORE_INTERVAL
     * boundary.
     *
     * @param uptime ms since the peer session key was established
     * @param loopTime ms of the current loop interval
     * @return true when a periodic RouterInfo store is due
     * @since 0.9.71+
     */
    static boolean shouldStoreRI(long uptime, long loopTime) {
        return uptime >= RI_STORE_INTERVAL && (uptime % RI_STORE_INTERVAL) < loopTime;
    }

    /**
     * <p>IPv4 only.
     *
     * @param status the new IPv4 reachability status
     */
    private void setReachabilityStatus(Status status) {
        setReachabilityStatus(status, false);
    }

    /**
     * <p>Update the reachability status of this router, optionally for an IPv6 change.
     *
     * @param status the merged IPv4/IPv6 reachability status
     * @param isIPv6 Is the change an IPv6 change?
     * @since 0.9.27
     */
    void setReachabilityStatus(Status status, boolean isIPv6) {
        /** <p>Lock for rebuilding external address. */
        synchronized (_rebuildLock) {
            locked_setReachabilityStatus(status, isIPv6);
        }
    }

    /**
     * <p>1) Merge IPv4 or IPv6 newStatus into the current IPv4+IPv6 status
     * 2a) If current status changed, call {@link #rebuildExternalAddress(boolean)}
     * 2b) Otherwise, If we need to retest, call {@link net.i2p.router.transport.udp.PeerTestEvent#forceRunSoon(boolean)}.
     *
     * @param newStatus the new IPv4 or IPv6 status to merge into the combined status
     * @param isIPv6 Is the change an IPv6 change?
     */
    private void locked_setReachabilityStatus(Status newStatus, boolean isIPv6) {
        Status old = _reachabilityStatus;
        if (newStatus == Status.UNKNOWN) {
            // now that addRemotePeerState() doesn't schedule peer tests like crazy,
            // we need to reschedule here
            boolean runtest = shouldRerunStatusTest(old, isIPv6);
            if (runtest || old != _reachabilityStatusPending) {
                if (_log.shouldWarn())
                    _log.warn("Reachability update returned UNKNOWN -> Status unchanged, testing again soon" +
                              "\n* Old status: " + old + " * IPv6: " + (isIPv6 ? "Yes" : "No"));
                // 60 sec, greater than MIN_TEST_FREQUENCY, so that IPv6 will get a chance if IPv4, and vice versa
                _testEvent.forceRunSoon(isIPv6, RateConstants.ONE_MINUTE);
            } else {
                // run a little sooner than usual
                _testEvent.forceRunSoon(isIPv6, 5*60*1000L);
            }
            return;
        }
        // merge new status into old
        Status status = Status.merge(old, newStatus);
        _testEvent.setLastTested(isIPv6);
        // now modify if we are IPv6 only
        status = applyIPv6Only(status, getIPv6Config() == IPV6_ONLY);
        if (status != Status.UNKNOWN) {
            // now modify if we have no IPv6 address
            status = applyNoIPv6Address(status, _currentOurV6Address != null || _haveIPv6Address);

            if (status != old) {
                // for the following transitions ONLY, require consecutive readings
                // to prevent thrashing - two for IPv4, three for IPv6, whose tests
                // report firewalled far too often to be trusted on two
                if (requiresConfirmation(old, status, isIPv6)) {
                    if (status != _reachabilityStatusPending) {
                        // Info, not warn: a reachability change is a network
                        // event, not a fault. The "Caused by update" bullet
                        // restated line 1 in a different notation, so it is gone.
                        if (_log.shouldInfo())
                            _log.info("Reachability status changed from " + old + " to " + status +
                                      " -> Awaiting confirmation");
                        _reachabilityStatusPending = status;
                        _reachabilityStatusPendingCount = 1;
                        _testEvent.forceRunSoon(isIPv6);
                        return;
                    }
                    int reqd = isIPv6 ? REACHABILITY_READS_IPV6 : REACHABILITY_READS_IPV4;
                    if (++_reachabilityStatusPendingCount < reqd) {
                        if (_log.shouldInfo())
                            _log.info("Reachability status reported again -> Still awaiting confirmation"
                                      + "\n* Status: " + status
                                      + " * Readings: " + _reachabilityStatusPendingCount + " of " + reqd
                                      + " * IPv6: " + isIPv6);
                        _testEvent.forceRunSoon(isIPv6);
                        return;
                    }
                }
                _reachabilityStatusUnchanged = 0;
                _reachabilityStatusPendingCount = 0;
                _reachabilityStatus = status;
            } else {
                _reachabilityStatusUnchanged++;
                _reachabilityStatusPendingCount = 0;
            }
            _reachabilityStatusPending = status;
        }
        if (status != old) {
            if (_log.shouldInfo())
                _log.info("Reachability status changed from " + old + " to " + status +
                          " -> Rebuilding the address");
            if (old != Status.UNKNOWN && _context.router().getUptime() > 5*60*1000) {
                _context.router().eventLog().addEvent(EventLog.REACHABILITY,
                _t(old.toStatusString()) + " ➜ " +  _t(status.toStatusString()));
            }
            // Always rebuild when the status changes, even if our address hasn't changed,
            // as rebuildExternalAddress() calls replaceAddress() which calls CSFI.notifyReplaceAddress()
            // which will start up NTCP inbound when we transition to OK.
            if (isIPv6) {
                switch (decideIPv6Rebuild(old, status, explicitAddressSpecified())) {
                    case REBUILD_PUBLISH:
                        rebuildExternalAddress(true);   // we must publish i/s/v
                        break;
                    case REBUILD_ADDRESS:
                        RouterAddress ra = _currentOurV6Address;
                        if (ra != null) {
                            String addr = ra.getHost();
                            if (addr != null) {
                                int port = _context.getProperty(PROP_EXTERNAL_PORT, -1);
                                rebuildExternalAddress(addr, port, true);
                            } else if (_log.shouldWarn()) {
                                _log.warn("[SSU] Rebuilding the IPv6 address -> The current address has no host");
                            }
                        } else if (_log.shouldWarn()) {
                            _log.warn("[SSU] Rebuilding the IPv6 address -> No current IPv6 address to rebuild");
                        }
                        break;
                    default:
                        break;
                }
            } else {
                rebuildExternalAddress(false);
            }
        } else {
            if (newStatus == Status.UNKNOWN && status != _reachabilityStatusPending) {
                // still have something pending, try again
                if (_log.shouldWarn())
                    _log.warn("Reachability status " + status + " with " + _reachabilityStatusPending +
                              " pending -> Testing again soon" +
                              "\n* Caused by update: " + newStatus);
                _testEvent.forceRunSoon(isIPv6);
            }
            if (_log.shouldInfo())
                _log.info("Status unchanged: " + _reachabilityStatus +
                          " after update: " + newStatus +
                          " (unchanged " + _reachabilityStatusUnchanged + " consecutive times)");
        }
    }

    /**
     * <p>Whether an UNKNOWN reachability update should reschedule a peer test.
     * <p>
     * UNKNOWN is only a click-flag, never stored; any UNKNOWN result against
     * UNKNOWN always repeats the test. States with an unknown IPv6 component
     * also repeat on an IPv6 test (independent of the IPv4 component), while the
     * remaining statuses are unchanged and just bump the counter.
     *
     * @param old the current reachability status
     * @param isIPv6 true if the update concerns IPv6
     * @return true if a peer test should be run immediately
     * @since 0.9.71+
     */
    static boolean shouldRerunStatusTest(Status old, boolean isIPv6) {
        switch (old) {
            case UNKNOWN:
                return true;
            case IPV4_UNKNOWN_IPV6_OK:
            case IPV4_UNKNOWN_IPV6_FIREWALLED:
            case IPV4_OK_IPV6_UNKNOWN:
            case IPV4_DISABLED_IPV6_UNKNOWN:
            case IPV4_FIREWALLED_IPV6_UNKNOWN:
            case IPV4_SNAT_IPV6_UNKNOWN:
                return isIPv6;
            default:
                return false;
        }
    }

    /**
     * <p>Collapse a merged status when the transport runs in IPv6-only mode.
     * <p>
     * The IPv4 component cannot be tested, so any merged state with an IPv4
     * UNKNOWN component becomes the matching DISABLED state.
     *
     * @param status the merged IPv4+IPv6 status
     * @param isIPv6Only true if the transport is configured IPv6-only
     * @return the status to store
     * @since 0.9.71+
     */
    static Status applyIPv6Only(Status status, boolean isIPv6Only) {
        if (!isIPv6Only)
            return status;
        if (status == Status.IPV4_UNKNOWN_IPV6_OK)
            return Status.IPV4_DISABLED_IPV6_OK;
        if (status == Status.IPV4_UNKNOWN_IPV6_FIREWALLED)
            return Status.IPV4_DISABLED_IPV6_FIREWALLED;
        if (status == Status.UNKNOWN)
            return Status.IPV4_DISABLED_IPV6_UNKNOWN;
        return status;
    }

    /**
     * <p>Collapse a merged status when the router has no IPv6 address to publish.
     * <p>
     * The IPv6 component of the status is dropped and only the IPv4 result
     * matters; in particular a firewalled-or-ok v6 component cannot turn the
     * IPv4 result into a paradox (firewalled-&gt;OK-&gt;firewalled+OK thrash),
     * so the *_IPV6_OK states map down to the plain IPv4 equivalents.
     *
     * @param status the merged IPv4+IPv6 status
     * @param hasIPv6Address true if the router has an IPv6 address to publish
     * @return the status to store
     * @since 0.9.71+
     */
    static Status applyNoIPv6Address(Status status, boolean hasIPv6Address) {
        if (hasIPv6Address)
            return status;
        switch (status) {
            case IPV4_OK_IPV6_UNKNOWN:
                return Status.OK;
            case IPV4_FIREWALLED_IPV6_UNKNOWN:
            case IPV4_FIREWALLED_IPV6_OK:
                return Status.REJECT_UNSOLICITED;
            case IPV4_SNAT_IPV6_UNKNOWN:
            case IPV4_SNAT_IPV6_OK:
                return Status.DIFFERENT;
            default:
                return status;
        }
    }

    /**
     * <p>Whether the status transition must be confirmed by further consecutive
     * tests before it is committed, to prevent thrashing between OK and firewalled
     * - {@value #REACHABILITY_READS_IPV4} readings for IPv4,
     * {@value #REACHABILITY_READS_IPV6} for IPv6.
     * <p>
     * Any jump into, out of, or between the firewalled group is staged as
     * pending confirmation; for IPv4, leaving the IPv4-unknown group is also
     * staged (an IPv6-unrelated UNKNOWN result must not flip IPv4 flapping).
     *
     * @param old the current reachability status
     * @param status the (possibly adjusted) merged new status
     * @param isIPv6 true if the update concerns IPv6
     * @return true if the new status must be confirmed by further tests
     * @since 0.9.71+
     */
    static boolean requiresConfirmation(Status old, Status status, boolean isIPv6) {
        return (STATUS_OK.contains(old) && STATUS_FW.contains(status)) ||
               (STATUS_OK.contains(status) && STATUS_FW.contains(old)) ||
               (STATUS_FW.contains(status) && STATUS_FW.contains(old)) ||
               (!isIPv6 && STATUS_IPV4_UNK.contains(old) && !STATUS_IPV4_UNK.contains(status));
    }

    /**
     * <p>The IPv6 external-address rebuild to perform after a committed status
     * change.
     *
     * @param old the previous reachability status
     * @param status the new committed reachability status
     * @param explicitAddressSpecified true if the operator configured an explicit IPv6 address
     * @return the rebuild action to take
     * @since 0.9.71+
     */
    static IPv6Rebuild decideIPv6Rebuild(Status old, Status status, boolean explicitAddressSpecified) {
        if (STATUS_IPV6_FW_2.contains(status))
            return IPv6Rebuild.REBUILD_PUBLISH;
        if (STATUS_IPV6_FW_2.contains(old) && STATUS_IPV6_OK.contains(status) && !explicitAddressSpecified)
            return IPv6Rebuild.REBUILD_ADDRESS;
        return IPv6Rebuild.NONE;
    }

    /**
     * <p>IPv6 external-address rebuild action for a reachability status change.
     *
     * @since 0.9.71+
     */
    enum IPv6Rebuild {
        /** <p>Publish i/s/v with the existing address (must include the IPv6 flag). */
        REBUILD_PUBLISH,
        /** <p>Rebuild explicitly with the currently stored IPv6 address. */
        REBUILD_ADDRESS,
        /** <p>No IPv6 rebuild needed. */
        NONE
    }

    /** <p>Property overriding the measured reachability. */
    private static final String PROP_REACHABILITY_STATUS_OVERRIDE = "i2np.udp.status";

    /** <p>Current reachability status, possibly overridden by configuration. */
    public Status getReachabilityStatus() {
        String override = _context.getProperty(PROP_REACHABILITY_STATUS_OVERRIDE);
        if (override != null) {
            if ("ok".equals(override))
                return Status.OK;
            else if ("err-reject".equals(override))
                return Status.REJECT_UNSOLICITED;
            else if ("err-different".equals(override))
                return Status.DIFFERENT;
        }
        return _reachabilityStatus;
    }

    /**
     * <p>Is IPv4 Symmetric NATted?
     * @return {@code true} if the IPv4 status is one of the SYMNAT states
     * @since 0.9.57
     */
    boolean isSymNatted() {
        return STATUS_IPV4_SYMNAT.contains(getReachabilityStatus());
    }

    /**
     * <p>Can we be a Charlie right now?
     * @param ipv6 {@code true} to test the IPv6 side of our reachability
     * @return true if we can participate
     * @since 0.9.57
     */
    boolean canTestAsCharlie(boolean ipv6) {
        Status status = getReachabilityStatus();
        if (ipv6)
            return !STATUS_IPV6_NO_TEST.contains(status);
        return !STATUS_IPV4_NO_TEST.contains(status);
    }

    /**
     * <p>Pick a Bob (if we are Alice) or a Charlie (if we are Bob).
     * <p>
     * For Bob (as called from {@link PeerTestEvent} below), returns an established IPv4/v6 peer.
     * While the protocol allows Alice to select an unestablished Bob, we don't support that.
     * <p>
     * For Charlie (as called from {@link PeerTestManager}), returns an established IPv4 or IPv6 peer.
     * (doesn't matter how Bob and Charlie communicate)
     * <p>
     * Any returned peer must advertise an IPv4 address to prove it is IPv4-capable.
     * Ditto for v6.
     *
     * @param peerRole The role of the peer we are looking for, BOB or CHARLIE only (NOT our role)
     * @param version the protocol version a Charlie must speak; for role BOB this
     *                is replaced by the candidate's own version
     * @param isIPv6 true to get a v6-capable peer back
     * @param dontInclude may be null
     * @return peer or null
     */
    PeerState pickTestPeer(PeerTestState.Role peerRole, int version, boolean isIPv6, RemoteHostId dontInclude) {
        if (peerRole == ALICE)
            throw new IllegalArgumentException();
        List<PeerState> peers = new ArrayList<>(_peersByIdent.values());
        for (Iterator<PeerState> iter = new RandomIterator<>(peers); iter.hasNext(); ) {
            PeerState peer = iter.next();
            if (peerRole == BOB) {
                version = peer.getVersion();
                // we must know our IP/port
                PeerState2 bob = (PeerState2) peer;
                if (bob.getOurIP() == null || bob.getOurPort() <= 0)
                    continue;
            } else {
                // charlie must be same version
                if (peer.getVersion() != version)
                    continue;
            }
            if ( (dontInclude != null) && (dontInclude.equals(peer.getRemoteHostId())) )
                continue;
            // enforce IPv4/v6 connection if we are ALICE looking for a BOB
            byte[] ip = peer.getRemoteIP();
            if (peerRole == BOB) {
                if (isIPv6) {
                    if (ip.length != 16)
                        continue;
                } else {
                    if (ip.length != 4)
                        continue;
                }
            }
            // enforce IPv4/v6 advertised for all
            RouterInfo peerInfo = _context.netDb().lookupRouterInfoLocally(peer.getRemotePeer());
            if (peerInfo == null)
                continue;
            String v = peerInfo.getVersion();
            if (VersionComparator.comp(v, MIN_PEER_TEST_VERSION) < 0)
                continue;
            ip = null;
            List<RouterAddress> addrs = getTargetAddresses(peerInfo);
            for (RouterAddress addr : addrs) {
                // get the right address
                String style = addr.getTransportStyle();
                if (style.equals("SSU") && !"2".equals(addr.getOption("v")))
                    continue;

                byte[] rip = addr.getIP();
                if (rip != null) {
                    if (isIPv6) {
                        if (rip.length != 16)
                            continue;
                    } else {
                        if (rip.length != 4)
                            continue;
                    }
                    // as of 0.9.27, we trust the 'B' cap for IPv6
                    String caps = addr.getOption(UDPAddress.PROP_CAPACITY);
                    if (caps != null && caps.contains(CAP_TESTING)) {
                        ip = rip;
                        break;
                    }
                }
            }
            if (ip == null)
                continue;
            if (isTooClose(ip))
                continue;
            return peer;
        }
        return null;
    }

    /**
     * <p>Periodically ping the introducers, split out since we need to do it faster
     * than we rebuild our address.
     * @since 0.8.11
     */
    private class PingIntroducers extends SimpleTimer2.TimedEvent {
        /** <p>Ping introducers. */
        public PingIntroducers() { super(_context.simpleTimer2()); }
        /** <p>Time reached. */
        public void timeReached() {
            if (introducersRequired(false) || introducersRequired(true))
                _introManager.pingIntroducers();
        }
    }

    /**
     * <p>Connections closed recently enough to still answer late packets, keyed by
     * the receive connection ID of the session they went silent in.
     * <p>The two paths that use this want different things, so the contents are
     * held twice. The receive path looks an ID up on an unauthenticated packet, at
     * a rate an attacker sets, and must neither take a lock nor re-order anything:
     * the cache is an LRU map, so reading it re-links the entry read, and a read
     * that takes no lock races with the adds and drops below into a corrupted
     * entry list. The write path changes the cache under this object's monitor and
     * then publishes an immutable copy, so a read is one volatile read and a
     * lookup, and is at worst a moment stale.
     *
     * @since 0.9.72+
     */
    static class RecentlyClosed {

        /** <p>The LRU cache, guarded by this object's monitor. */
        private final DestroyedCache _cache;

        /** <p>An immutable copy of {@link #_cache}, safe to read with no lock. */
        private volatile Map<Long, PeerStateDestroyed> _published;

        /**
         * <p>Tracks closed connections for at most max entries.
         *
         * @param max entries kept before the least recently used is evicted
         */
        RecentlyClosed(int max) {
            _cache = new DestroyedCache(max);
            _published = Collections.emptyMap();
        }

        /**
         * <p>Looks up a closed connection by the receive connection ID of the
         * session it went silent in. Takes no lock and leaves the LRU order alone.
         *
         * @param rcvConnID the receive connection ID to look up
         * @return the destroyed state tracking that ID, or null if none does
         */
        PeerStateDestroyed get(long rcvConnID) {
            return _published.get(Long.valueOf(rcvConnID));
        }

        /**
         * <p>Starts tracking a destroyed connection. If that ID is already
         * tracked, the older entry is put back and the state passed in is killed
         * here, so the older session keeps answering late packets with its timers
         * still armed.
         *
         * @param rcvConnID the receive connection ID to track
         * @param peer the destroyed state to track if that ID is free
         */
        void put(long rcvConnID, PeerStateDestroyed peer) {
            Long id = Long.valueOf(rcvConnID);
            synchronized (this) {
                PeerStateDestroyed old = _cache.put(id, peer);
                if (old != null) {
                    _cache.put(id, old);
                    peer.kill();
                }
                publish();
            }
        }

        /**
         * <p>Stops tracking a destroyed connection, when its own lifetime ends.
         *
         * @param rcvConnID the receive connection ID to stop tracking
         */
        void remove(long rcvConnID) {
            synchronized (this) {
                _cache.remove(Long.valueOf(rcvConnID));
                publish();
            }
        }

        /**
         * <p>Stops tracking every connection, killing each one's timers.
         */
        void clear() {
            synchronized (this) {
                for (PeerStateDestroyed psd : _cache.values()) {
                    psd.kill();
                }
                _cache.clear();
                publish();
            }
        }

        /**
         * <p>Publishes the current contents for the lock-free reader. Call with
         * this object's monitor held, after every change: the copy is bounded by
         * the cache size, and the cache changes on connection churn, not at
         * packet rate.
         */
        private void publish() {
            Map<Long, PeerStateDestroyed> copy = new HashMap<Long, PeerStateDestroyed>(_cache);
            _published = Collections.unmodifiableMap(copy);
        }
    }

    /**
     * <p>For PeerStateDestroyed, to kill the timers on overflow, else the memory won't be freed.
     * @since 0.9.57
     */
    private static class DestroyedCache extends LHMCache<Long, PeerStateDestroyed> {

        /**
         * <p>Maximum threshold.
         *
         * @param max the maximum number of entries kept before eviction
         */
        public DestroyedCache(int max) {
            super(max);
        }

        /**
         * <p>Remove the eldest entry and kill its timers.
         *
         * @param eldest the least recently used entry
         * @return true if the entry was evicted
         */
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, PeerStateDestroyed> eldest) {
            boolean rv = super.removeEldestEntry(eldest);
            if (rv) {
                eldest.getValue().kill();
            }
            return rv;
        }
    }

    /**
     * <p>The max packet handler threads.
     * @return the current ceiling on SSU2 packet handler threads
     */
    public static int getPacketHandlerMaxThreads() { return PacketHandler.getMaxHandlers(); }

    /**
     * <p>Max packet handler threads.
     * @param handlers max packet handler threads
     */
    public static void setPacketHandlerMaxThreads(int handlers) { PacketHandler.setMaxHandlers(handlers); }

    /**
     * <p>Dynamically adjusts PacketHandler thread count to match the target.
     * @since 0.9.70+
     */
    public void adjustPacketHandlerThreads() {
        if (_handler != null) _handler.adjustThreads();
    }

    /**
     * <p>Total outbound messages queued across all UDP peers.
     * Unsynchronized — uses {@link java.util.concurrent.ConcurrentHashMap#values} which is weakly consistent.
     * For Tuner cross-references on outbound pressure.
     *
     * @return total outbound queue depth
     * @since 0.9.70+
     */
    public int getTotalOutboundQueueDepth() {
        int total = 0;
        for (PeerState ps : _peersByRemoteHost.values()) {
            total += ps.getOutboundMessageCount();
        }
        return total;
    }

    /**
     * <p>Packet handler pool utilization as a ratio (0.0-1.0).
     * Returns NaN if not started.
     *
     * @return packet handler utilization
     * @since 0.9.70+
     */
    public double getPacketHandlerUtilization() {
        return _handler != null ? _handler.getUtilization() : Double.NaN;
    }

}

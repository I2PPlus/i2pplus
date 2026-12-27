package net.i2p.router.transport.ntcp;

import static net.i2p.router.transport.Transport.AddressSource.*;
import static net.i2p.router.transport.TransportUtil.IPv6Config.*;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyPair;
import net.i2p.crypto.SigType;
import net.i2p.data.Base64;
import net.i2p.data.DataFormatException;
import net.i2p.data.DataHelper;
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
import net.i2p.router.RouterContext;
import net.i2p.router.transport.Transport;
import net.i2p.router.transport.TransportBid;
import net.i2p.router.transport.TransportImpl;
import net.i2p.router.transport.TransportManager;
import net.i2p.router.transport.TransportUtil;
import net.i2p.router.transport.crypto.X25519KeyFactory;
import net.i2p.router.util.DecayingBloomFilter;
import net.i2p.router.util.DecayingHashSet;
import net.i2p.router.util.EventLog;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.util.Addresses;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;
import net.i2p.util.VersionComparator;

/**
 * <p>Non-blocking TCP (NTCP) transport implementation for I2P.
 * <p>
 * This class provides the primary TCP-based transport for I2P
 * communication using Java NIO for non-blocking I/O operations.
 * It speaks NTCP2 only - the NTCP1 handshake is no longer in this
 * build - with connection pooling, bandwidth management, and
 * sophisticated peer management.
 * <p>
 * <strong>Protocol Features:</strong>
 * <ul>
 * <li>NTCP2 handshake, Noise XK with optional post-quantum keys</li>
 * <li>Configurable bandwidth limits and throttling</li>
 * <li>Connection pooling and reuse</li>
 * <li>IPv4 and IPv6 support</li>
 * <li>Versioned NTCP2 addresses, 2 through 5</li>
 * </ul>
 * <p>
 * <strong>Architecture:</strong>
 * <ul>
 * <li>Non-blocking I/O with NIO channels</li>
 * <li>Separate reader and writer threads</li>
 * <li>Event-driven message processing</li>
 * <li>Connection state machines for establishment</li>
 * <li>Peer reputation and cost-based routing</li>
 * </ul>
 * <p>
 * <strong>Connection Management:</strong>
 * <ul>
 * <li>Multiple bid tiers (fast, slow, high-cost)</li>
 * <li>Connection pooling and reuse</li>
 * <li>Automatic failover and retry logic</li>
 * <li>Peer blacklisting and banlist support</li>
 * </ul>
 *
 * @since 0.9.16
 */
public class NTCPTransport extends TransportImpl {

    /**
     * <p>Stat name for an outbound send NTCP gave up on because the peer publishes
     * no usable NTCP address - the bid found no transport that could reach it,
     * so the message was failed and the peer marked unreachable.
     */
    static final String STAT_NO_BID_NO_ADDRESS = "ntcp.noBidNoAddress";

    /** <p>Logger for NTCP connections. */
    private final Log _log;
    /** <p>Records why routers were banned. */
    private final BanLogger _banLogger;
    /** <p>Peer selection bid for fast peers. */
    private final SharedBid _fastBid;
    /** <p>Peer selection bid for slow peers. */
    private final SharedBid _slowBid;
    /** <p>Bid raising the cost of slow peers. */
    private final SharedBid _slowCostBid;
    /** <p>Save some conns for inbound. */
    private final SharedBid _nearCapacityBid;
    /** <p>Bid raising costs when near capacity. */
    private final SharedBid _nearCapacityCostBid;
    /** <p>Bid for peers with transient failures. */
    private final SharedBid _transientFail;
    /** <p>Lock for the connection maps. */
    private final Object _conLock;
    /** <p>Open connections, by peer hash. */
    private final ConcurrentHashMap<Hash, NTCPConnection> _conByIdent;
    /** <p>NIO event pumper for the connections. */
    private final EventPumper _pumper;
    /** <p>The accept and connect thread. */
    private final Reader _reader;
    /** <p>The write thread, null until started. */
    private Writer _writer;
    /** <p>SSU port advertised in NTCP2 handshakes. */
    private int _ssuPort;
    /**
     * <p>Bound listening endpoints. All entries MUST be resolved InetSocketAddress
     * instances (created via port-only or InetAddress constructors), NOT unresolved
     * hostname-based addresses. {@link java.net.InetSocketAddress#equals} returns false when
     * comparing resolved vs. unresolved, so contains() checks would silently fail
     * on unresolved entries.
     */
    private final Set<InetSocketAddress> _endpoints;
    /** <p>The network id we communicate on. */
    private final int _networkID;

    /**
     * <p>List of NTCPConnection of connections not yet established that we
     * want to remove on establishment or close on timeout.
     */
    private final Set<NTCPConnection> _establishing;
    /** <p>"bloom filter". */
    private final DecayingBloomFilter _replayFilter;

    /**
     * <p>Do we have a public IPv6 address?
     */
    private boolean _haveIPv6Address;
    /** <p>When the last inbound IPv4 connection arrived. */
    private long _lastInboundIPv4;
    /** <p>When the last inbound IPv6 connection arrived. */
    private long _lastInboundIPv6;

    /**
     * <p>Config key for an explicitly configured hostname the NTCP transport advertises.
     * The SSU equivalent is {@code i2np.udp.host}, not hostname.
     * Value sourced from {@link Transport#PROP_I2NP_NTCP_HOSTNAME}.
     */
    public static final String PROP_I2NP_NTCP_HOSTNAME = Transport.PROP_I2NP_NTCP_HOSTNAME;
    /**
     * <p>Config key for the port the NTCP transport listens for inbound connections on.
     * Value sourced from {@link Transport#PROP_I2NP_NTCP_PORT}.
     */
    public static final String PROP_I2NP_NTCP_PORT = Transport.PROP_I2NP_NTCP_PORT;
    /**
     * <p>Config key controlling whether NTCP may auto-update its advertised port
     * based on peer feedback.
     * Value sourced from {@link Transport#PROP_I2NP_NTCP_AUTO_PORT}.
     */
    public static final String PROP_I2NP_NTCP_AUTO_PORT = Transport.PROP_I2NP_NTCP_AUTO_PORT;
    /**
     * <p>Config key controlling whether NTCP may auto-update its advertised IP
     * based on peer feedback.
     * Value sourced from {@link Transport#PROP_I2NP_NTCP_AUTO_IP}.
     */
    public static final String PROP_I2NP_NTCP_AUTO_IP = Transport.PROP_I2NP_NTCP_AUTO_IP;
    /** <p>Default peer selection cost for NTCP. */
    private static final int DEFAULT_COST = 10;
    /** <p>Peer selection cost for outbound NTCP2. */
    private static final int NTCP2_OUTBOUND_COST = 14;

    /** <p>This is rarely if ever used, default is to bind to wildcard address. */
    public static final String PROP_BIND_INTERFACE = "i2np.ntcp.bindInterface";

    /** <p>Closes connections after their writes finish. */
    private final NTCPSendFinisher _finisher;
    /** <p>Factory for the NTCP2 ephemeral key pairs. */
    private final X25519KeyFactory _xdhFactory;
    /** <p>When a bad clock skew was last logged. */
    private long _lastBadSkew;
    /** <p>Rate stat periods for the connection statistics. */
    private static final long[] RATES = RateConstants.SHORT_TERM_RATES;

    /** <p>Disconnect reasons with repetitive log suppression. */
    private static final Set<String> SUPPRESSION_PATTERNS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "Old and slow",
        "RouterInfo store fail"
    )));

    /**
     * <p>RI sigtypes supported in 0.9.16.
     */
    public static final String MIN_SIGTYPE_VERSION = "0.9.16";

    /**
     * <p>Style identifier for the NTCP transport.
     * Value sourced from {@link Transport#STYLE_NTCP}.
     */
    public static final String STYLE = Transport.STYLE_NTCP;
    /**
     * <p>Style identifier for the NTCP2 protocol variant.
     * Value sourced from {@link Transport#STYLE_NTCP2}.
     */
    public static final String STYLE2 = Transport.STYLE_NTCP2;
    /** <p>NTCP2 protocol version. */
    static final int NTCP2_INT_VERSION = 2;
    /** <p>"2". */
    static final String NTCP2_VERSION = Integer.toString(NTCP2_INT_VERSION);
    /** <p>"2,". */
    static final String NTCP2_VERSION_ALT = NTCP2_VERSION + ',';
    /** <p>0 to disable, or 3/4/5 for enctypes 5/6/7. */
    static final int PQ_INT_VERSION = 4;
    /** <p>PQ protocol version string. */
    static final String PQ_VERSION = Integer.toString(PQ_INT_VERSION);
    /** <p>Config key for the base-64 NTCP2 static private key. Value sourced from {@link Transport#PROP_NTCP2_SP}. */
    public static final String PROP_NTCP2_SP = Transport.PROP_NTCP2_SP;
    /** <p>Config key for the base-64 NTCP2 static IV. Value sourced from {@link Transport#PROP_NTCP2_IV}. */
    public static final String PROP_NTCP2_IV = Transport.PROP_NTCP2_IV;
    /** <p>NTCP2 handshake IV length, in bytes. */
    private static final int NTCP2_IV_LEN = OutboundNTCP2State.IV_SIZE;
    /** <p>NTCP2 handshake key length, in bytes. */
    private static final int NTCP2_KEY_LEN = OutboundNTCP2State.KEY_SIZE;
    /** <p>Downtime after which the NTCP2 static key is replaced. */
    private static final long MIN_DOWNTIME_TO_REKEY = 7*24*60*60*1000L;
    /** <p>Downtime after which a hidden router rekeys. */
    private static final long MIN_DOWNTIME_TO_REKEY_HIDDEN = 24*60*60*1000L;
    /** <p>Our NTCP2 static public key. */
    private final byte[] _ntcp2StaticPubkey;
    /** <p>Our NTCP2 static private key. */
    private final byte[] _ntcp2StaticPrivkey;
    /** <p>Our NTCP2 static initialization vector. */
    private final byte[] _ntcp2StaticIV;
    /** <p>Static public key, base64, for the router info. */
    private final String _b64Ntcp2StaticPubkey;
    /** <p>Static IV, base64, for the router info. */
    private final String _b64Ntcp2StaticIV;

    /**
     * <p>Create the counters this transport writes.
     * <p>
     * {@link net.i2p.stat.StatManager#addRateData(String, long)} looks the name
     * up and drops the write when no such stat was created, so a counter written
     * without its registration reports nothing while looking like a working one.
     * The no-address bid failure was in that state: every send NTCP gave up on
     * because the peer publishes no usable address was counted, and the sample
     * was thrown away, while its neighbour on the same path, the oversized
     * message, was registered. The name is a constant shared by the write site
     * and this registration so the two cannot drift apart.
     * <p>
     * It is declared required, not plain: {@code createRateStat()} is a no-op
     * unless <code>stat.full</code> is set, and its default is false. The rest of
     * the family keeps the declaration it has always had, so a stock router
     * reports what it reported before.
     *
     * @param stats the context's stat manager, never null
     * @since 0.9.72+
     */
    static void registerStats(StatManager stats) {
        stats.createRateStat("ntcp.accept", "Accepted NTCP requests", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.attemptBanlistedPeer", "Connection attempts to banlisted NTCP peer", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.attemptUnreachablePeer", "Connection attempts to unreachable NTCP peer", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.connectFailedTimeout", "Failed connection attempts to NTCP peer", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.connectFailedTimeoutIOE", "Failed connection attempts to NTCP peer (IO error)", "Transport [NTCP]", RATES);
        stats.createRequiredRateStat("ntcp.connectSuccessful", "Successful connection attempts to NTCP peer", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.corruptI2NPIME", "Corrupt NTCP messages decrypted (IME)", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.corruptSkew", "Corrupt clock skews received from NTCP peer", "Transport [NTCP]", RATES);
        stats.createRequiredRateStat(EventPumper.STAT_FAILSAFE_CLOSES, "Idle connection to peer closed (failsafe)", "Transport [NTCP]", RATES);
        stats.createRateStat(EventPumper.STAT_FAILSAFE_CLOSES_OUR_HOP, "Idle connection closed (failsafe) - peer carries one of our tunnels", "Transport [NTCP]", RATES);
        stats.createRateStat(EventPumper.STAT_FAILSAFE_CLOSES_HELD, "Idle connection kept (failsafe) - peer carries one of our tunnels", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.failsafeInvalid", "Connection to peer closed (JVM bug workaround)", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.failsafeThrottle", "Delay event pumper", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.failsafeWrites", "Extra nio writes added to peer (failsafe)", "Transport [NTCP]", RATES);
        stats.createRequiredRateStat("ntcp.writeBufs.size", "Write buffer queue size per connection", "Transport [NTCP]", RATES);
        stats.createRequiredRateStat("ntcp.readQueueSize", "Pending connections awaiting reader threads", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.inboundEstablishedDuplicate", "Duplicate inbound connection replaced (ms)", "Transport [NTCP]", RATES);
        stats.createRequiredRateStat("ntcp.inboundEstablished", "Established Inbound NTCP connections", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.inboundIPv4Conn", "Inbound IPv4 NTCP connections", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.inboundIPv6Conn", "Inbound IPv6 NTCP connections", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.invalidInboundSignature", "Invalid Inbound signatures received from NTCP peer", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.invalidInboundSkew", "Invalid clockskew reports received from NTCP peer", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.invalidOutboundSkew", "Invalid NTCP Outbound clock skews", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.multipleCloseOnRemove", "Number of NTCP multipleCloseOnRemove events", "Transport [NTCP]", RATES);
        stats.createRequiredRateStat(STAT_NO_BID_NO_ADDRESS, "Failed to bid on message (no NTCP address for the peer)", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.noBidTooLargeI2NP", "NTCP tunnel send size", "Transport [NTCP]", RATES);
        stats.createRequiredRateStat("ntcp.outboundEstablishFailed", "Failed NTCP Outbound Tunnel Establishment events", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.outboundFailedIOEImmediate", "Failed NTCP Outbound Tunnel events (IOerror)", "Transport [NTCP]", RATES);
        stats.createRequiredRateStat("ntcp.readError", "Number of NTCP read errors", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.readQueuePause", "Times the NTCP read queue filled and socket reads were paused", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.receiveCorruptEstablishment", "Corrupt NTCP establishment events received", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.receiveMeta", "Number of NTCP receiveMeta events", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.registerConnect", "Number of NTCP registerConnect events", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.replayHXxorBIH", "Number of NTCP replayHXxorBIH events", "Transport [NTCP]", RATES);
        stats.createRequiredRateStat("ntcp.sendBacklogTime", "Send queue latency when adding new message fails (ms)", "Transport [NTCP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        stats.createRequiredRateStat("ntcp.sendQueueSize", "Messages in queue when new message added", "Transport [NTCP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        stats.createRequiredRateStat("ntcp.sendTime", "Total message lifetime when send complete", "Transport [NTCP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        stats.createRateStat("ntcp.throttledReadComplete", "Throttled NTCP ReadComplete events", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.throttledWriteComplete", "Throttled NTCP WriteComplete events", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.wantsQueuedWrite", "Number of wanted NTCP QueuedWrite events", "Transport [NTCP]", RATES);
        stats.createRateStat("ntcp.writeError", "Number of NTCP write errors", "Transport [NTCP]", RATES);
        stats.createRequiredRateStat("ntcp.writeQueueFull", "NTCP write queue full (frames dropped)", "Transport [NTCP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        stats.createRequiredRateStat("ntcp.outboundEstablishTime", "Time to establish new outbound NTCP connection (ms)", "Transport [NTCP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        stats.createRequiredRateStat("ntcp.inboundEstablishTime", "Time to establish new inbound NTCP connection (ms)", "Transport [NTCP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
    }

    /**
     * <p>Registers the NTCP rate statistics and loads or creates the NTCP2 static
     * keys; nothing is started until {@link #startListening()}.
     *
     * @param ctx the router context
     * @param xdh null to disable NTCP2
     */
    public NTCPTransport(RouterContext ctx, X25519KeyFactory xdh) {
        super(ctx);
        _xdhFactory = xdh;
        _log = ctx.logManager().getLog(getClass());
        _banLogger = BanLogger.get(ctx);

        registerStats(ctx.statManager());

        _endpoints = new HashSet<>(4);
        _establishing = new ConcurrentHashSet<>(64);
        _conLock = new Object();
        _conByIdent = new ConcurrentHashMap<>(256);
        _replayFilter = new DecayingHashSet(ctx, 10*60*1000, 8, "NTCP-Hx^HI");
        _finisher = new NTCPSendFinisher(ctx, this);
        _pumper = new EventPumper(ctx, this);
        _reader = new Reader(ctx);
        _writer = new Writer(ctx);
        _networkID = ctx.router().getNetworkID();
        _fastBid = new SharedBid(25); // best
        _slowBid = new SharedBid(70); // better than ssu unestablished, but not better than ssu established
        _slowCostBid = new SharedBid(85);
        _nearCapacityBid = new SharedBid(90); // not better than ssu - save our conns for inbound
        _nearCapacityCostBid = new SharedBid(105);
        _transientFail = new SharedBid(TransportBid.TRANSIENT_FAIL);

        setupPort();
        if (xdh == null)
            throw new IllegalArgumentException();

            boolean shouldSave = false;
            byte[] priv = null;
            byte[] iv = null;
            String b64IV = null;
            String s = null;
            // try to determine if we've been down for 30 days or more
            long minDowntime = _context.router().isHidden() ? MIN_DOWNTIME_TO_REKEY_HIDDEN : MIN_DOWNTIME_TO_REKEY;
            boolean shouldRekey = !allowLocal() && _context.getEstimatedDowntime() >= minDowntime;
            if (!shouldRekey) {
                s = ctx.getProperty(PROP_NTCP2_SP);
                if (s != null) {
                    priv = Base64.decode(s);
                }
            }
            if (priv == null || priv.length != NTCP2_KEY_LEN) {
                KeyPair keys = xdh.getKeys();
                _ntcp2StaticPrivkey = keys.getPrivate().getData();
                _ntcp2StaticPubkey = keys.getPublic().getData();
                shouldSave = true;
            } else {
                _ntcp2StaticPrivkey = priv;
                _ntcp2StaticPubkey = (new PrivateKey(EncType.ECIES_X25519, priv)).toPublic().getData();
            }
            if (!shouldSave) {
                s = ctx.getProperty(PROP_NTCP2_IV);
                if (s != null) {
                    iv = Base64.decode(s);
                    b64IV = s;
                }
            }
            if (iv == null || iv.length != NTCP2_IV_LEN) {
                iv = new byte[NTCP2_IV_LEN];
                do {
                    ctx.random().nextBytes(iv);
                } while (DataHelper.eqCT(iv, 0, OutboundNTCP2State.ZEROKEY, 0, NTCP2_IV_LEN));
                shouldSave = true;
            }
            if (shouldSave) {
                Map<String, String> changes = new HashMap<>(2);
                String b64Priv = Base64.encode(_ntcp2StaticPrivkey);
                b64IV = Base64.encode(iv);
                changes.put(PROP_NTCP2_SP, b64Priv);
                changes.put(PROP_NTCP2_IV, b64IV);
                ctx.router().saveConfig(changes, null);
            }
            _ntcp2StaticIV = iv;
            _b64Ntcp2StaticPubkey = Base64.encode(_ntcp2StaticPubkey);
            _b64Ntcp2StaticIV = b64IV;

    }

    /**
     * <p>Pick a port if not previously configured.
     * Only if UDP is disabled.
     *
     * @return the port or -1
     * @since 0.9.39
     */
    private int setupPort() {
        if (_context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_UDP))
            return -1;
        int port = getRequestedPort();
        if (port > 0 && !TransportUtil.isValidPort(port)) {
            TransportUtil.logInvalidPort(_log, STYLE, port);
            port = -1;
        }
        if (port <= 0) {
            // If we previously had a UDP port, use it
            port = _context.getProperty(Transport.PROP_INTERNAL_PORT, -1);
            if (port <= 0)
                port = _context.getProperty(Transport.PROP_EXTERNAL_PORT, -1);
            if (port > 0 && !TransportUtil.isValidPort(port)) {
                TransportUtil.logInvalidPort(_log, STYLE, port);
                port = -1;
            }
            if (port > 0)
                _context.router().saveConfig(PROP_I2NP_NTCP_PORT, Integer.toString(port));
        }
        if (port <= 0) {
            port = TransportUtil.selectRandomPort(_context, STYLE);
            _context.router().saveConfig(PROP_I2NP_NTCP_PORT, Integer.toString(port));
            _log.logAlways(Log.INFO, "NTCP selected random port " + port);
        }
        return port;
    }

    /**
     * <p>Registers a newly established inbound connection, replacing any existing connection
     * for the same peer. Updates reachability status and connection statistics.
     *
     * @param con The newly established NTCPConnection.
     * @return The previous NTCPConnection to the same peer if one existed, or null otherwise.
     */
    NTCPConnection inboundEstablished(NTCPConnection con) {
        _context.statManager().addRateData("ntcp.inboundEstablished", 1);
        Hash peer = con.getRemotePeer().calculateHash();
        markReachable(peer, true);
        NTCPConnection old;
        synchronized (_conLock) {
            old = _conByIdent.put(peer, con);
        }
        updateInboundIPStats(con.isIPv6(), con.getCreated());
        return old;
    }

    /**
     * <p>Updates statistics and reachability status related to inbound connections
     * based on IP version and connection creation time. Triggers address change
     * notification if this is the first inbound connection of the IP family.
     *
     * @param ipv6 True if the connection is IPv6, false if IPv4.
     * @param created The creation timestamp of the inbound connection.
     */
    private synchronized void updateInboundIPStats(boolean ipv6, long created) {
        long last;
        Status oldStatus = null;
        if (ipv6) {
            last = _lastInboundIPv6;
            if (last <= 0)
                oldStatus = getReachabilityStatus();
            _lastInboundIPv6 = created;
            if (last <= 0 && oldStatus != null)
                addressChanged(oldStatus);
            _context.statManager().addRateData("ntcp.inboundIPv6Conn", 1);
        } else {
            last = _lastInboundIPv4;
            if (last <= 0)
                oldStatus = getReachabilityStatus();
            _lastInboundIPv4 = created;
            if (last <= 0 && oldStatus != null)
                addressChanged(oldStatus);
            _context.statManager().addRateData("ntcp.inboundIPv4Conn", 1);
        }
    }

    /**
     * <p>Processes the next outbound message by retrieving or creating a connection,
     * preparing it for sending, and handling related failures or bans.
     */
    protected void outboundMessageReady() {
        OutNetMessage msg = getNextMessage();
        if (msg == null) return;

        RouterInfo target = msg.getTarget();
        RouterIdentity ident = target.getIdentity();
        Hash ih = ident.calculateHash();

        NTCPConnection con = getConnectionOrCreateNew(ih, target);
        if (con == null) {
            if (_log.shouldDebug()) {
                _log.debug("[NTCP] No valid NTCP address for [" +
                           ih.toShortBase64() + "] -> Send failed");
            }
            _context.statManager().addRateData(STAT_NO_BID_NO_ADDRESS, 1);
            markUnreachable(ih);
            afterSend(msg, false);
            return;
        }

        try {
            prepareConnectionForSending(con, msg);
        } catch (IOException | IllegalStateException e) {
            logConnectionSetupError(e);
            con.close();
            afterSend(msg, false);
        }
    }

    /**
     * <p>Retrieves an existing NTCPConnection for the given peer hash or creates a new one.
     * Synchronizes minimally on the connection map to avoid race conditions.
     *
     * @param ih The hash identifier of the target router identity.
     * @param target The RouterInfo object representing the connection target.
     * @return An existing or newly created NTCPConnection, or null if creation failed.
     */
    private NTCPConnection getConnectionOrCreateNew(Hash ih, RouterInfo target) {
        NTCPConnection con;
        synchronized (_conLock) {
            con = _conByIdent.get(ih);
            if (con != null) return con;
        }

        RouterAddress addr = getTargetAddress(target);
        if (addr == null) return null;

        int newVersion = getNTCPVersion(addr);
        if (newVersion == 0) return null;

        try {
            NTCPConnection newCon = new NTCPConnection(_context, this, target.getIdentity(), addr, newVersion);
            synchronized (_conLock) {
                // Check again for race
                NTCPConnection existingCon = _conByIdent.get(ih);
                if (existingCon != null) {
                    newCon.close();
                    return existingCon;
                }
                _conByIdent.put(ih, newCon);
            }
            establishing(newCon);
            return newCon;
        } catch (DataFormatException dfe) {
            return null;
        }
    }

    /**
     * <p>Extract IP:port from {@link RouterInfo} for NTCP transport.
     *
     * @param ri the router info to read the NTCP host and port from, null yields "UNKNOWN"
     * @return the IP port from router info
     */
    private String getIPPortFromRouterInfo(RouterInfo ri) {
        if (ri == null) return "UNKNOWN";
        try {
            for (RouterAddress ra : ri.getAddresses()) {
                if (ra != null && "NTCP".equals(ra.getTransportStyle())) {
                    String host = ra.getHost();
                    int port = ra.getPort();
                    if (host != null && port > 0) {
                        return host + ":" + port;
                    }
                }
            }
        } catch (Exception e) { /* ignored */ }
        return "UNKNOWN";
    }

    /**
     * <p>Prepares the given NTCPConnection for sending the specified message,
     * including checking message types and connection version, sending
     * control info if needed, and ensuring the channel is open.
     *
     * @param con The NTCPConnection to prepare and send on.
     * @param msg The outbound message to send.
     * @throws IOException If channel operations fail.
     */
    private void prepareConnectionForSending(NTCPConnection con, OutNetMessage msg) throws IOException {
        I2NPMessage m = msg.getMessage();
        boolean shouldSkipInfo = false;
        boolean shouldFlood = false;

        if (isOwnRouterInfoStore(m, _context.routerHash())) {
            shouldSkipInfo = true;
            shouldFlood = isRouterInfoStoreFlood(m);
        }

        if (shouldSendInfoNow(shouldSkipInfo, shouldFlood)) {
            con.send(msg);
        } else if (_log.shouldInfo()) {
            _log.info("SKIPPING INFO message: " + con);
        }

        if (con.getChannel() == null) {
            SocketChannel channel = SocketChannel.open();
            con.setChannel(channel);
            channel.configureBlocking(false);
            _pumper.registerConnect(con);
            // Only call prepareOutbound() if connection is in initial state
            // to avoid IllegalStateException when connection is already in progress
            EstablishState est = con.getEstablishState();
            if (est != null) {
                if (isAlreadyInProgress(est)) {
                    if (_log.shouldDebug())
                        _log.debug("Skipping outbound preparation -> Connection already in progress\n* " + con);
                } else if (est instanceof OutboundNTCP2State) {
                    est.prepareOutbound();
                } else {
                    try {
                        est.prepareOutbound();
                    } catch (IllegalStateException ise) {
                        // Connection is already in progress, this is expected in race conditions
                        if (_log.shouldDebug()) {
                            _log.debug("Ignoring IllegalStateException for connection already in progress: " + con + " - " + ise.getMessage());
                        }
                        // Don't log as warning since this is expected behavior
                    }
                }
            }
        }
    }

    /**
     * <p>Logs errors or warnings related to connection setup failures, differentiating
     * between IOExceptions and IllegalStateExceptions with appropriate log levels.
     *
     * @param e The exception that occurred during connection setup.
     */
    private void logConnectionSetupError(Exception e) {
        if (shouldSuppressException(e))
            return;
        if (e instanceof IOException) {
            if (_log.shouldWarn()) _log.warn("[NTCP] Error opening a channel -> IO Exception" + (e.getMessage() != null ? ":" + e.getMessage() : ""));
            _context.statManager().addRateData("ntcp.outboundFailedIOEImmediate", 1);
        } else if (e instanceof IllegalStateException) {
            if (isExpectedRaceCondition(e)) {
                // This is an expected race condition, log at debug level only
                if (_log.shouldDebug()) _log.debug("[NTCP] Race condition during channel setup - " + e.getMessage());
            } else {
                // Other IllegalStateExceptions are still warnings
                String msg = e.getMessage();
                if (_log.shouldWarn()) _log.warn("[NTCP] Failed opening a channel -> IllegalStateException" + (msg != null ? ": " + msg : ""));
            }
        }
    }

    /**
     * <p>Notify after the message send attempt completes.
     */
    @Override
    public void afterSend(OutNetMessage msg, boolean sendSuccessful, boolean allowRequeue, long msToSend) {
        super.afterSend(msg, sendSuccessful, allowRequeue, msToSend);
    }

    /**
     * <p>Bid on sending the message to the target.
     */
    public TransportBid bid(RouterInfo toAddress, int dataSize) {
        if (!isAlive()) {return null;}
        // passed in dataSize assumes 16 byte header, if NTCP2 then
        // we have a 9-byte header so there's 7 to spare
        if (isTooLargeForNTCP2(dataSize)) {
            // Too big for NTCP2
            // Let SSU deal with it
            _context.statManager().addRateData("ntcp.noBidTooLargeI2NP", dataSize);
            return null;
        }
        Hash peer = toAddress.getIdentity().calculateHash();
        if (_context.banlist().isBanlisted(peer, STYLE)) {
            // we aren't banlisted in general (since we are trying to get a bid), but we have
            // recently banlisted the peer on the NTCP transport, so don't try it
            _context.statManager().addRateData("ntcp.attemptBanlistedPeer", 1);
            return null;
        } else if (isUnreachable(peer)) {
            _context.statManager().addRateData("ntcp.attemptUnreachablePeer", 1);
            return null;
        }

        boolean established = isEstablished(peer);
        if (established) {// should we check the queue size?  nah, if its valid, use it
            return _fastBid;
        }
        int nid = toAddress.getNetworkId();
        NetworkIdIssue nidIssue = classifyNetworkId(nid, _networkID);
        if (nidIssue != NetworkIdIssue.OK) {
            String ipPort = getIPPortFromRouterInfo(toAddress);
            if (nidIssue == NetworkIdIssue.NO_NETWORK) {
                _banLogger.logBan(peer, ipPort, "No network specified", Banlist.BANLIST_DURATION_NO_NETWORK);
                _context.banlist().banlistRouter(peer, "No network specified", null, null, _context.clock().now() + Banlist.BANLIST_DURATION_NO_NETWORK);
            } else {
                _banLogger.logBanForever(peer, ipPort, "Invalid NetworkId (" + nid + ")");
                _context.banlist().banlistRouterForever(peer, "Invalid NetworkId (" + nid + ")");
            }
            if (_log.shouldInfo())
                _log.info("[NTCP] Not in our network: " + toAddress);
            markUnreachable(peer);
            return null;
        }

        RouterAddress addr = getTargetAddress(toAddress);
        if (addr == null) {
            markUnreachable(peer);
            return null;
        }

        // Check for supported sig type
        SigType type = toAddress.getIdentity().getSigType();
        if (!isSigTypeUsable(type)) {
            markUnreachable(peer);
            return null;
        }

        // Can we connect to them if we are not DSA?
        RouterInfo us = _context.router().getRouterInfo();
        if (us != null && !isConnectableVersion(us.getIdentity().getSigType() == SigType.DSA_SHA1,
                                                toAddress.getVersion())) {
            markUnreachable(peer);
            return null;
        }

        if (!allowConnection()) {
            return _transientFail;
        }

        return bidFor(chooseBidTier(haveCapacity(), addr.getCost() > DEFAULT_COST));
    }

    /**
     * <p>The bid tier selected by the capacity/cost cascade, in order from most to
     * least attractive.  Each tier maps to one of the shared cached bids.
     */
    static enum BidTier {
        /** <p>Have capacity, normal cost. */
        SLOW,
        /** <p>Have capacity, high cost. */
        SLOW_COST,
        /** <p>At capacity, normal cost. */
        NEAR_CAPACITY,
        /** <p>At capacity, high cost. */
        NEAR_CAPACITY_COST
    }

    /**
     * <p>How a peer's announced network id compares with ours: the same, absent, or
     * a different network, which {@link #bid(RouterInfo, int)} treats as grounds
     * for a ban rather than an unreachable peer.
     *
     * @since 0.9.71+
     */
    static enum NetworkIdIssue {
        /** <p>The peer is in our network. */
        OK,
        /** <p>The peer did not specify a network. */
        NO_NETWORK,
        /** <p>The peer specifies a different network. */
        WRONG_NETWORK
    }

    /**
     * <p>Whether the message is too large for NTCP2 to carry.
     * <p>The passed-in dataSize assumes a 16-byte header; NTCP2 uses a 9-byte
     * header, so there are 7 bytes to spare over the NTCP2 maximum.
     *
     * @param dataSize the message data size, assuming the 16-byte header
     * @return true if the message cannot fit on NTCP2
     * @since 0.9.71+
     */
    static boolean isTooLargeForNTCP2(int dataSize) {
        return dataSize > NTCPConnection.NTCP2_MAX_MSG_SIZE + 7;
    }

    /**
     * <p>Classify the peer's network id relative to ours, for the ban-on-mismatch
     * decision in {@link #bid(RouterInfo, int)}.
     *
     * @param nid the peer's announced network id
     * @param ourNetworkID our own network id
     * @return OK if equal; NO_NETWORK if the peer sent the no-network sentinel (~0);
     *         WRONG_NETWORK otherwise
     * @since 0.9.71+
     */
    static NetworkIdIssue classifyNetworkId(int nid, int ourNetworkID) {
        if (nid == ourNetworkID)
            return NetworkIdIssue.OK;
        return nid == -1 ? NetworkIdIssue.NO_NETWORK : NetworkIdIssue.WRONG_NETWORK;
    }

    /**
     * <p>Whether the peer's signature type is usable: it must exist and be
     * available on this build.
     *
     * @param type the peer's signature type
     * @return true if we can sign with (or accept) that type
     * @since 0.9.71+
     */
    static boolean isSigTypeUsable(SigType type) {
        return type != null && type.isAvailable();
    }

    /**
     * <p>Whether we can connect on signatures: if we ourselves advertise a
     * non-DSA signature type, the peer must announce a version at least as new
     * as {@link #MIN_SIGTYPE_VERSION}.  A DSA-signing router never has a
     * version restriction.
     *
     * @param weAreDSA true if our own signature type is DSA_SHA1
     * @param theirVersion the peer's announced version
     * @return true if the version satisfies the signature-type floor
     * @since 0.9.71+
     */
    static boolean isConnectableVersion(boolean weAreDSA, String theirVersion) {
        return weAreDSA || VersionComparator.comp(theirVersion, MIN_SIGTYPE_VERSION) >= 0;
    }

    /**
     * <p>Select the bid tier from the capacity/cost cascade, in the stable order
     * SLOW &gt; SLOW_COST &gt; NEAR_CAPACITY &gt; NEAR_CAPACITY_COST.
     *
     * @param haveCapacity whether the transport has spare connection capacity
     * @param highCost whether the peer's address cost exceeds {@link #DEFAULT_COST}
     * @return the tier to quote
     * @since 0.9.71+
     */
    static BidTier chooseBidTier(boolean haveCapacity, boolean highCost) {
        if (haveCapacity)
            return highCost ? BidTier.SLOW_COST : BidTier.SLOW;
        return highCost ? BidTier.NEAR_CAPACITY_COST : BidTier.NEAR_CAPACITY;
    }

    /**
     * <p>Map a bid tier to the cached shared bid, so the compare-and-log hot path
     * allocates nothing.
     *
     * @param tier the tier selected by {@link #chooseBidTier}
     * @return the cached bid for that tier
     */
    private TransportBid bidFor(BidTier tier) {
        switch (tier) {
            case SLOW: return _slowBid;
            case SLOW_COST: return _slowCostBid;
            case NEAR_CAPACITY: return _nearCapacityBid;
            default: return _nearCapacityCostBid;
        }
    }

    /**
     * <p>Whether the exception is the expected channel-setup race: the peer
     * started building the tunnel before we called prepareOutbound().
     *
     * @param e the exception thrown during connection setup
     * @return true if it is the benign preparation race
     * @since 0.9.71+
     */
    static boolean isExpectedRaceCondition(Exception e) {
        String msg = e.getMessage();
        return msg != null && msg.contains("Unexpected prepareOutbound()");
    }

    /**
     * <p>Whether a DatabaseStoreMessage stored our own RouterInfo under our own key.
     * <p>Such a store is looped-back control info: the router already has its own
     * RouterInfo, so the message must not be handed to the send pipeline as data;
     * only the optional flood spike (see {@link #isRouterInfoStoreFlood}) is relevant.
     *
     * @param m the outbound message
     * @param ourHash our own router hash
     * @return true if the message is a store of our own RouterInfo
     * @since 0.9.71+
     */
    static boolean isOwnRouterInfoStore(I2NPMessage m, Hash ourHash) {
        return m.getType() == DatabaseStoreMessage.MESSAGE_TYPE &&
               ((DatabaseStoreMessage) m).getKey().equals(ourHash);
    }

    /**
     * <p>Whether a DatabaseStoreMessage of our own RouterInfo carries a flood reply
     * token.  Only meaningful when {@link #isOwnRouterInfoStore} already returned
     * true for the same message.
     *
     * @param m the outbound message
     * @return true if the store requests a flood
     * @since 0.9.71+
     */
    static boolean isRouterInfoStoreFlood(I2NPMessage m) {
        return m.getType() == DatabaseStoreMessage.MESSAGE_TYPE &&
               ((DatabaseStoreMessage) m).getReplyToken() != 0;
    }

    /**
     * <p>Whether the outbound message should be sent on the connection instead of
     * skipped. A store of our own RouterInfo is skipped unless it carries a flood
     * request; every connection here speaks NTCP2, so there is no older behavior to
     * fall back to.
     *
     * @param shouldSkipInfo whether the message is a store of our own RouterInfo
     * @param shouldFlood whether that store requests a flood
     * @return true if the message should be handed to the send pipeline
     * @since 0.9.71+
     */
    static boolean shouldSendInfoNow(boolean shouldSkipInfo, boolean shouldFlood) {
        return !shouldSkipInfo || shouldFlood;
    }

    /**
     * <p>Whether the connection's outbound establishment has already left the
     * initial state, in which case prepareOutbound() must not be called again.
     *
     * @param est the connection's establishment state, or null
     * @return true if establishment is already in progress
     * @since 0.9.71+
     */
    static boolean isAlreadyInProgress(EstablishState est) {
        return est instanceof OutboundNTCP2State && !((OutboundNTCP2State) est).isInitialState();
    }

    /**
     * <p>Get first available address we can use.
     *
     * @param target the peer whose first usable NTCP address is returned
     * @return address or null
     * @since 0.9.6
     */
    private RouterAddress getTargetAddress(RouterInfo target) {
        List<RouterAddress> addrs = getTargetAddresses(target);
        for (int i = 0; i < addrs.size(); i++) {
            RouterAddress addr = addrs.get(i);
            // skips an address that is outbound-only NTCP2, or whose handshake
            // material cannot be used for an outbound connection
            if (getNTCPVersion(addr) == 0)
                continue;
            byte[] ip = addr.getIP();
            if (!TransportUtil.isValidPort(addr.getPort()) || ip == null) {
                continue;
            }
            if (!isValid(ip)) {
                if (! allowLocal()) {
                    continue;
                }
            }
            return addr;
        }
        return null;
    }

    /**
     * <p>An IPv6 address is only valid if we are configured to support IPv6
     * AND we have a public IPv6 address.
     *
     * @param addr may be null, returns false
     * @return true only for a publicly routable address; a 16-byte address
     *         additionally requires that we hold a public IPv6
     * @since 0.9.8
     */
    private boolean isValid(byte[] addr) {
        if (addr == null) return false;
        return isPubliclyRoutable(addr) &&
            (addr.length != 16 || _haveIPv6Address);
    }

    /**
     * <p>Whether an additional outbound connection may be accepted.
     *
     * @return true if the connection count is below {@link #getMaxConnections}
     */
    public boolean allowConnection() {
        return _conByIdent.size() < getMaxConnections();
    }

    /**
     * <p>Queue up the afterSend call, which can take some time with jobs, etc.
     *
     * @param msg the message that finished sending, whose afterSend runs later
     *            on the finisher thread
     */
    void sendComplete(OutNetMessage msg) {_finisher.add(msg);}

    /**
     * <p>How far back a failsafe close keeps its peer attributable.
     * <p>Long enough that a pool noticing the loss later in its own walk still
     * finds the cause, short enough that the structure stays small and a peer
     * reconnecting is not blamed for the connection it lost minutes ago.
     *
     * @since 0.9.71+
     */
    private static final long FAILSAFE_CLOSE_MEMORY_MS = 10 * 60 * 1000L;

    /**
     * <p>Upper bound on peers remembered for failsafe closes. Chosen so the worst-case
     * scan finds an evictable entry in bounded time on the close path, which is
     * already the expensive one.
     *
     * @since 0.9.71+
     */
    private static final int MAX_FAILSAFE_CLOSE_MEMORY = 1024;

    /**
     * <p>Peers this transport closed an idle session to, and when.
     * <p>A closed session is indistinguishable from a dead peer by anyone who only
     * sees the absence, so the fact is recorded here and read back by the pool that
     * has to attribute the loss. Bounded by age and by count. Once full the oldest
     * entry is dropped rather than refusing to record, because the newest close is
     * the one most likely to be the cause being investigated.
     *
     * @since 0.9.71+
     */
    private final Map<Hash, Long> _failsafeClosesAt = new ConcurrentHashMap<>(64);

    /**
     * <p>Record that an idle session to this peer was just closed.
     *
     * @param peer the peer whose session was closed
     * @param now current time in ms
     * @since 0.9.71+
     */
    void noteFailsafeClose(Hash peer, long now) {
        if (peer == null) {return;}
        if (_failsafeClosesAt.size() >= MAX_FAILSAFE_CLOSE_MEMORY
            && !pruneFailsafeCloses(now)) {
            // Still full after dropping the expired entries: give up the oldest one
            // rather than dropping the newest close, which is the likelier cause.
            Map.Entry<Hash, Long> oldest = null;
            for (Map.Entry<Hash, Long> e : _failsafeClosesAt.entrySet()) {
                if (oldest == null || e.getValue().longValue() < oldest.getValue().longValue()) {
                    oldest = e;
                }
            }
            if (oldest != null) {_failsafeClosesAt.remove(oldest.getKey());}
        }
        _failsafeClosesAt.put(peer, Long.valueOf(now));
    }

    /**
     * <p>Drop remembered closes that have aged out of the memory window.
     *
     * @param now current time in ms
     * @return true when at least one entry was removed
     * @since 0.9.71+
     */
    private boolean pruneFailsafeCloses(long now) {
        boolean removed = false;
        for (Iterator<Map.Entry<Hash, Long>> it = _failsafeClosesAt.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Hash, Long> e = it.next();
            if (!failsafeCloseStillRemembered(e.getValue().longValue(), now, FAILSAFE_CLOSE_MEMORY_MS)) {
                it.remove();
                removed = true;
            }
        }
        return removed;
    }

    /**
     * <p>Whether a remembered close is still inside its memory window. Pure decision
     * helper for unit tests.
     *
     * @param closedAt when the session was closed in ms, or 0 when never
     * @param now current time in ms
     * @param window how long the close stays remembered; non-positive remembers
     *               nothing
     * @return true when the close is still recent enough to be reported
     * @since 0.9.71+
     */
    static boolean failsafeCloseStillRemembered(long closedAt, long now, long window) {
        if (closedAt <= 0 || window <= 0) {return false;}
        long age = now - closedAt;
        return age >= 0 && age < window;
    }

    /**
     * <p>Whether the peer's most recent connection was closed by the failsafe.
     *
     * @since 0.9.71+
     */
    @Override
    public boolean wasFailsafeClosed(Hash peer, long withinMs) {
        Long at = _failsafeClosesAt.get(peer);
        if (at == null) {return false;}
        return failsafeCloseStillRemembered(at.longValue(), _context.clock().now(), withinMs);
    }

    /**
     * <p>Whether an established connection exists to the given peer.
     *
     * @param dest the peer's hash
     * @return true if a connection to that peer is open and has completed the
     *         handshake
     */
    @Override
    public boolean isEstablished(Hash dest) {
            NTCPConnection con = _conByIdent.get(dest);
            return (con != null) && con.isEstablished() && !con.isClosed();
    }

    /**
     * <p>Whether a connection attempt is in progress to the given peer.
     * @return true if the connection is not closed and has not completed the
     *         handshake
     */
    @Override
    public boolean isConnecting(Hash dest) {
            NTCPConnection con = _conByIdent.get(dest);
            return (con != null) && !con.isEstablished() && !con.isClosed();
    }

    /**
     * <p>Whether the connection to the given peer is backlogged.
     *
     * @return true if the connection is established, has been up at least 15
     *         seconds, and the bandwidth limiter flags its outbound queue
     */
    @Override
    public boolean isBacklogged(Hash dest) {
            NTCPConnection con = _conByIdent.get(dest);
            return (con != null) && con.isEstablished() && con.tooBacklogged();
    }

    /**
     * <p>Tell the transport that we may disconnect from this peer.
     * This is advisory only.
     *
     * @since 0.9.24
     */
    @Override
    public void mayDisconnect(final Hash peer) {
        final NTCPConnection con = _conByIdent.get(peer);
        if (con != null && con.isEstablished() &&
            con.getMessagesReceived() <= 2 && con.getMessagesSent() <= 1) {
            con.setMayDisconnect();
        }
    }

    /**
     * <p>Tell the transport to disconnect from this peer.
     *
     * @since 0.9.38
     */
    public void forceDisconnect(Hash peer) {
        forceDisconnect(peer, null);
    }

    /**
     * <p>Tell the transport to disconnect from this peer with a reason for logging.
     *
     * @param peer the peer to drop, identified by its router hash
     * @param reason reason for disconnection (for logging), may be null
     * @since 0.9.38
     */
    public void forceDisconnect(Hash peer, String reason) {
        NTCPConnection con = _conByIdent.remove(peer);
        boolean isBanned = _context.banlist().isBanlisted(peer);
        boolean isBannedHard = _context.banlist().isBanlistedForever(peer);
        boolean isBlocklisted = _context.blocklist().isBlocklisted(peer);
        if (con != null) {
            // Only log if not already banlisted (blocklisted may result in new ban)
            if (!isBanned && !isBannedHard) {
                String reasonStr = reason != null ? " -> " + reason : "";
                String banStatus = isBlocklisted ? "blocklisted " : "";
                // A blocklist action is an event worth a warning;
                // a plain forced disconnect is routine churn.
                boolean worthWarn = !banStatus.isEmpty();
                if (worthWarn ? _log.shouldWarn() : _log.shouldInfo()) {
                    String msg = "[NTCP] Forcing immediate disconnection of " +
                                 banStatus +
                                 "Router [" + peer.toShortBase64() + "]" + reasonStr;
                    if (worthWarn) {
                        _log.warn(msg);
                    } else {
                        _log.info(msg);
                    }
                }
            }
            con.close();
        }
    }

    /**
     * <p>
     * The connection removed; usually the con passed in, but possibly a second connection with the same peer.
     * @param con the connection being torn down, whose remote peer identifies it
     * @return usually the con passed in, but possibly a second connection with the same peer...
     *         only con or null as of 0.9.37
     */
    NTCPConnection removeCon(NTCPConnection con) {
        NTCPConnection removed = null;
        RouterIdentity ident = con.getRemotePeer();
        if (ident != null) {
            synchronized (_conLock) {
                // only remove the con passed in
                if (_conByIdent.remove(ident.calculateHash(), con))
                    removed = con;
            }
        }
        return removed;
    }

    /**
     * <p>Number of known connections.
     */
    public int countPeers() {
            return _conByIdent.size();
    }

    /**
     * <p>Peer counts by transport type and direction.
     * @return 8 bytes: version 1 4 bytes all zeros, version 2 ipv4 in/out, ipv6 in/out
     * @since 0.9.57
     */
    public int[] getPeerCounts() {
        int[] rv = new int[8];
        final long now = _context.clock().now();
        for (NTCPConnection con : _conByIdent.values()) {
            if ((con.getMessagesSent() > 0 && con.getTimeSinceSend(now) <= 60*1000L) ||
                (con.getMessagesReceived() > 0 && con.getTimeSinceReceive(now) <= 60*1000L)) {
                int idx = 4;
                if (con.isIPv6())
                    idx += 2;
                if (!con.isInbound())
                    idx++;
                rv[idx]++;
            }
        }
        return rv;
    }

    /**
     * <p>For /peers UI only. Not a public API, not for external use.
     *
     * @return not a copy, do not modify
     * @since 0.9.31
     */
public Collection<NTCPConnection> getPeers() {
          return _conByIdent.values();
      }

  /**
   * <p>Round trip time measured for this peer during the NTCP2 handshake.
   * <p>Answers from the session itself rather than from any estimate, so the
   * value has exactly one source: {@link NTCPConnection#getEstimatedRTT},
   * written once when the handshake completes. Previously this inherited the
   * interface default of 0, which meant no NTCP2 peer was ever considered to
   * have a measured latency, and every profile first-hop RTT derived from a
   * transport reading stayed empty.
   * <p>Returns 0 when there is no session or the session has not finished
   * establishing; callers already treat 0 as unknown rather than as an
   * impossibly good peer.
   *
   * @param peer the peer to report on
   * @return the measured handshake round trip time in ms, or 0 if unmeasured
   * @since 0.9.71+
   */
  @Override
public int getEstimatedRTT(Hash peer) {
     if (peer == null) return 0;
     NTCPConnection con = _conByIdent.get(peer);
     return (con != null) ? con.getEstimatedRTT() : 0;
   }

   /**
    * <p>When {@link #getEstimatedRTT(Hash)} was measured for this peer.
    * <p>NTCP2 has no acknowledgement to refresh its reading, so the value is
    * the handshake's for the life of the session and this reports when that
    * handshake completed. A caller that stamps the present onto the value
    * instead would keep a day-old measurement looking fresh and would hold the
    * profile's staleness window open indefinitely.
    *
    * @param peer the peer to report on
    * @return the handshake completion time in ms, or {@link #RTT_TIME_UNKNOWN}
    *         if there is no session or it has not established
    * @since 0.9.71+
    */
   @Override
   public long getEstimatedRTTTime(Hash peer) {
     if (peer == null) return RTT_TIME_UNKNOWN;
     NTCPConnection con = _conByIdent.get(peer);
     long when = (con != null) ? con.getEstimatedRTTTime() : RTT_TIME_UNKNOWN;
     // A session with no recorded time has not supplied a reading, which
     // getEstimatedRTT(Hash) reports as 0 rather than as a measurement.
     return (con == null || con.getEstimatedRTT() <= 0) ? RTT_TIME_UNKNOWN : when;
   }

    /**
     * <p>Connected peers.
     *
     * @return a copy, modifiable
     * @since 0.9.34
     */
    public List<Hash> getEstablished() {
        List<Hash> rv = new ArrayList<>(_conByIdent.size());
        for (Map.Entry<Hash, NTCPConnection> e : _conByIdent.entrySet()) {
            NTCPConnection con = e.getValue();
            if (con.isEstablished() && !con.isClosed())
                rv.add(e.getKey());
        }
        return rv;
    }

    /**
     * <p>How many peers have we talked to in the last minute?
     * As of 0.9.20, actually returns active peer count, not total.
     */
    public int countActivePeers() {
        final long now = _context.clock().now();
        int active = 0;
        for (NTCPConnection con : _conByIdent.values()) {
            // con initializes times at construction, so check message count also
            if ((con.getMessagesSent() > 0 && con.getTimeSinceSend(now) <= 60*1000L) ||
                (con.getMessagesReceived() > 0 && con.getTimeSinceReceive(now) <= 60*1000L)) {
                active++;
            }
        }
        return active;
    }

    /**
     * <p>How many peers are we actively sending messages to (this minute).
     */
    public int countActiveSendPeers() {
        final long now = _context.clock().now();
        int active = 0;
        for (NTCPConnection con : _conByIdent.values()) {
            // con initializes times at construction, so check message count also
            if (con.getMessagesSent() > 0 && con.getTimeSinceSend(now) <= 60*1000L) {active++;}
        }
        return active;
    }

    /**
     * <p>A positive number means our clock is ahead of theirs.
     *
     * @param skew the rejected clock skew in seconds
     */
    void setLastBadSkew(long skew) {_lastBadSkew = skew;}

    /**
     * <p>Peer clock skews on this transport.
     * List composed of Long, each element representing a peer skew in seconds.
     * A positive number means our clock is ahead of theirs.
     * @return the clock skews
     */
    @Override
    public List<Long> getClockSkews() {
        List<Long> skews = new ArrayList<>(_conByIdent.size());
        // Omit ones established too long ago,
        // since the skew is only set at startup (or after a meta message)
        // and won't include effects of later offset adjustments
        long tooOld = _context.clock().now() - 10*60*1000L;

        for (NTCPConnection con : _conByIdent.values()) {

            if (con.isEstablished() && con.getCreated() > tooOld) {
                skews.add(Long.valueOf(con.getClockSkew()));
            }
        }

        // If we don't have many peers, maybe it is because of a bad clock, so
        // return the last bad skew we got
        if (skews.size() < 5 && _lastBadSkew != 0) {skews.add(Long.valueOf(_lastBadSkew));}
        return skews;
    }

    /**
     * <p>Incoming connection replay detection.
     * As there is no timestamp in the first message, we can't detect
     * something long-delayed. To be fixed in next version of NTCP.
     *
     * @param hxhi using first 8 bytes only
     * @return true if these 8 bytes have not been seen in the last 10 minutes
     * @since 0.9.12
     */
    boolean isHXHIValid(byte[] hxhi) {
        return !_replayFilter.add(hxhi, 0, 8);
    }

    /**
     * <p>Starts the NTCP transport listening process, ensuring only one pumper is running
     * by checking existing state since the caller may not stop the transport correctly.
     * It configures and binds local addresses, handles firewall and network interface
     * settings, and sets fallback addresses as needed. This method is synchronized
     * to prevent concurrent starts.
     */
    public synchronized void startListening() {
        if (_pumper.isAlive()) return;
        if (_log.shouldWarn()) _log.warn("Starting NTCP transport listening");

        startIt();
        RouterAddress addr = configureLocalAddress();
        boolean ssuDisabled = !_context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_UDP);
        boolean isFixedOrForceFirewalled = !"false".equalsIgnoreCase(_context.getProperty(PROP_I2NP_NTCP_AUTO_IP, "true"));

        int port = chooseListenPort(addr, ssuDisabled);
        RouterAddress myAddress = bindAddress(port);

        if (myAddress != null) {
            replaceAddress(myAddress);
        } else if (addr != null) {
            replaceAddress(addr);
        } else if (port > 0 && !isFixedOrForceFirewalled) {
            restoreSavedLocalAddresses(port, ssuDisabled);
        } else {
            setOutboundNTCP2Address();
        }

        if (ssuDisabled) {
            long now = _context.clock().now();
            _lastInboundIPv4 = now;
            _lastInboundIPv6 = now;
        }
    }

    /**
     * <p>Selects the port to listen on.
     * Private helper for {@link #startListening}.
     * <p>An address handed back by SSU configuration wins; otherwise the NTCP
     * port is used if SSU (the usual port oracle) is disabled, falling back to
     * the SSU-discovered port.
     *
     * @param addr the transport's current configured address, or null
     * @param ssuDisabled whether UDP is disabled
     * @return the chosen listen port, possibly {@link #_ssuPort}
     * @since 0.9.71+
     */
    private int chooseListenPort(RouterAddress addr, boolean ssuDisabled) {
        if (addr != null)
            return addr.getPort();
        if (ssuDisabled)
            return setupPort();
        return _ssuPort;
    }

    /**
     * <p>Whether a saved local address should be skipped for publishing.
     * Pure decision helper for {@link #restoreSavedLocalAddresses(int, boolean)}.
     * <p>Internet-facing saved addresses are skipped when their family is
     * firewalled; IPv6 additionally honors the explicit {@code i2p.ipv6.firewalled}
     * property when UDP is enabled.
     *
     * @param ipv6 the address family
     * @param ipv6Firewalled IPv6 firewall detected
     * @param propIPv6Firewalled the {@code i2p.ipv6.firewalled} property
     * @param ssuDisabled whether UDP is disabled
     * @param ipv4Firewalled IPv4 firewall detected
     * @return true if the address must not be published
     * @since 0.9.71+
     */
    static boolean shouldSkipSavedAddress(boolean ipv6, boolean ipv6Firewalled,
            boolean propIPv6Firewalled, boolean ssuDisabled, boolean ipv4Firewalled) {
        if (ipv6)
            return ipv6Firewalled || (propIPv6Firewalled && !ssuDisabled);
        return ipv4Firewalled;
    }

    /**
     * <p>Restores the saved local addresses as the published address set.
     * Private helper for {@link #startListening}.
     * <p>Only reached when no address could be bound or configured. Firewalled
     * families are dropped from the set; if no publishable address remains, an
     * outbound-only NTCP2 address is published instead.
     *
     * @param port the selected listen port
     * @param ssuDisabled whether UDP is disabled
     * @since 0.9.71+
     */
    private void restoreSavedLocalAddresses(int port, boolean ssuDisabled) {
        Collection<InetAddress> addrs = getSavedLocalAddresses();
        if (addrs.isEmpty() || _context.router().isHidden()) {
            setOutboundNTCP2Address();
            return;
        }
        boolean ipv6Firewalled = isIPv6Firewalled();
        boolean propIPv6Firewalled = _context.getBooleanProperty(PROP_IPV6_FIREWALLED);
        boolean skipv4 = false;
        boolean skipv6 = false;
        int count = 0;
        for (InetAddress ia : addrs) {
            boolean ipv6 = ia instanceof Inet6Address;
            if (shouldSkipSavedAddress(ipv6, ipv6Firewalled, propIPv6Firewalled, ssuDisabled, isIPv4Firewalled())) {
                if (ipv6) skipv6 = true;
                else skipv4 = true;
                if (skipv4 && skipv6) break; // early exit, both skipped
                continue;
            }
            OrderedProperties props = new OrderedProperties();
            props.setProperty(RouterAddress.PROP_HOST, ia.getHostAddress());
            props.setProperty(RouterAddress.PROP_PORT, Integer.toString(port));
            addNTCP2Options(props);
            int cost = getDefaultCost(ipv6);
            RouterAddress address = new RouterAddress(getPublishStyle(), props, cost);
            replaceAddress(address);
            count++;
        }
        setOutboundForSkipped(count, skipv6, skipv4);
    }

    /**
     * <p>Fills in an outbound-only NTCP2 address when saved addresses were
     * partially or fully skipped. Private helper for
     * {@link #restoreSavedLocalAddresses(int, boolean)}.
     * <p>With nothing published an outbound NTCP2 address covering both families
     * is published; when only one family was skipped, a single-family outbound
     * marker is merged in.
     *
     * @param count number of successfully published saved addresses
     * @param skipv6 IPv6 addresses were skipped
     * @param skipv4 IPv4 addresses were skipped
     * @since 0.9.71+
     */
    private void setOutboundForSkipped(int count, boolean skipv6, boolean skipv4) {
        if (count <= 0) {
            setOutboundNTCP2Address();
        } else if (skipv6) {
            setOutboundNTCP2Address(true);
        } else if (skipv4) {
            setOutboundNTCP2Address(false);
        }
    }

    /**
     * <p>Outbound only, both IPv4 and IPv6, NTCP2 with "s" and "v" only.
     * @since 0.9.36
     */
    private void setOutboundNTCP2Address() {
        OrderedProperties props = new OrderedProperties();
        addNTCP2Options(props);
        RouterAddress myAddress = new RouterAddress(STYLE2, props, NTCP2_OUTBOUND_COST);
        replaceAddress(myAddress);
    }

    /**
     * <p>Outbound only, either IPv4 or IPv6, NTCP2 with "s" and "v" only.
     *
     * @param ipv6 true to build the IPv6 outbound address, false for IPv4
     * @since 0.9.50
     */
    private void setOutboundNTCP2Address(boolean ipv6) {
        // following is like addNTCP2Options() but adds 4 or 6 only,
        // and returns if not appropriately configured
        String caps;
        TransportUtil.IPv6Config config = getIPv6Config();
        if (ipv6) {
            if (config == IPV6_DISABLED) {return;}
            caps = CAP_IPV6;
        } else {
            if (config == IPV6_ONLY) {return;}
            caps = CAP_IPV4;
        }
        OrderedProperties props = new OrderedProperties();
        props.setProperty("caps", caps);
        props.setProperty("s", _b64Ntcp2StaticPubkey);
        props.setProperty("v", NTCP2_VERSION);
        // not needed for outbound
        RouterAddress myAddress = new RouterAddress(STYLE2, props, NTCP2_OUTBOUND_COST);
        replaceAddress(myAddress);
    }

    /**
     * <p>Only called by {@link #externalAddressReceived(byte[], boolean, int)}.
     * Calls replaceAddress() or removeAddress().
     * To remove all addresses, call replaceAddress(null) directly.
     * <p>
     * Doesn't actually restart unless addr is non-null and
     * the port is different from the current listen port.
     * If addr is null, removes the addresses specified (v4 or v6)
     * <p>
     * If we had interface addresses before, we lost them.
     *
     * @param addr may be null to indicate remove the address
     * @param ipv6 only used when addr is null, selects address family to remove
     */
    private synchronized void restartListening(RouterAddress addr, boolean ipv6) {
        if (addr != null) {
            RouterAddress myAddress = bindAddress(addr.getPort());
            if (myAddress != null) {replaceAddress(myAddress);}
            else {replaceAddress(addr);}
            // UDPTransport.rebuildExternalAddress() calls router.rebuildRouterInfo()
        } else {
            removeAddress(ipv6);
            if (ipv6) {_lastInboundIPv6 = 0;}
            else {_lastInboundIPv4 = 0;}
        }
    }

    /**
     * <p>Start up. Caller must synchronize.
     * @since 0.8.3
     */
    private void startIt() {
        _finisher.start();
        _pumper.startPumping();
        int threads = Reader.getThreadCount();
        _reader.startReading(threads);
        _writer.startWriting(threads);
    }

    /**
     * <p>Whether the pumper thread is alive.
     * @return true if the transport's pumper thread is running
     */
    public boolean isAlive() {return _pumper.isAlive();}

    /**
     * <p>Adjust reader threads to match configured count.
     * @since 0.9.70+
     */
    public void adjustReaderThreads() { _reader.adjustThreads(); }

    /**
     * <p>Adjust writer threads to match configured count.
     * @since 0.9.70+
     */
    public void adjustWriterThreads() { _writer.adjustThreads(); }

    /**
     * <p>Only does something if port &gt; 0 and port != current bound port
     * (or there's no current port, or the configured interface or hostname changed).
     * If we are changing the bound port, this restarts everything, which takes a long time.
     * <p>
     * call from synchronized method.
     *
     * @param port the requested bind port, does nothing if &lt;= 0
     * @return new address ONLY if bound to specific address, otherwise null
     */
    private RouterAddress bindAddress(int port) {
        RouterAddress myAddress = null;
        if (port > 0) {
            InetAddress bindToAddr = null;
            String bindTo = _context.getProperty(PROP_BIND_INTERFACE);

            if (bindTo == null) {
                // If we are configured with a fixed IP address,
                // AND it's one of our local interfaces,
                // bind only to that.
                bindTo = getFixedHost();
            }

            bindToAddr = resolveBindTarget(bindTo);

            try {
                InetSocketAddress addr;
                if (bindToAddr == null) {addr = new InetSocketAddress(port);}
                else {
                    addr = new InetSocketAddress(bindToAddr, port);
                    myAddress = buildBoundAddress(bindToAddr, bindTo, port);
                }
                if (!_endpoints.isEmpty()) {
                    // If we are already bound to the new address, OR
                    // if the host is specified and we are bound to the wildcard on the same port,
                    // do nothing. Changing config from wildcard to a specified host will
                    // require a restart.
                    if (isAlreadyListening(_endpoints, addr, bindToAddr, port)) {
                        if (_log.shouldWarn()) {_log.warn("[NTCP] Already listening on " + addr);}
                        return null;
                    }
                    // if UDP only changed external port and not internal port,
                    // do not rebind internally and restart, just change the address
                    int eport = _context.getProperty(Transport.PROP_EXTERNAL_PORT, 0);
                    int iport = _context.getProperty(Transport.PROP_INTERNAL_PORT, 0);
                    if (isExternalOnlyPortChange(port, eport, iport)) {
                        if (_log.shouldWarn()) {
                            _log.warn("[NTCP] External port changed to " + eport + ", keep listening on internal port " + iport);
                        }
                        return null;
                    }
                    // Tracked limitation: a port change restarts every
                    // listener, so only a single bind address per family is
                    // supported. Multiple binds would need the endpoint list
                    // reworked rather than restarted.
                    stopWaitAndRestart();
                }
                if (!TransportUtil.isValidPort(port)) {
                    _log.error("[NTCP] Specified port is " + port + ", ports lower than 1024 not recommended");
                }
                ServerSocketChannel chan = ServerSocketChannel.open();
                try {
                chan.configureBlocking(false);
                // No retry: an IOException here is fatal for NTCP, is
                // logged, and leaves NTCP unstarted.
                chan.socket().bind(addr);
                _endpoints.add(addr);
                if (_log.shouldInfo()) {_log.info("[NTCP] Listening on " + addr);}
                _pumper.register(chan);
                } catch (IOException ioe2) {
                    try {chan.close();} catch (IOException ignore) { /* close not allowed; the original IOException is rethrown below */ }
                    throw ioe2;
                }
            } catch (IOException ioe) {
                _log.error("[NTCP] Error listening", ioe);
                myAddress = null;
            }
        } else {
            if (_log.shouldInfo()) {
                _log.info("[NTCP] Outbound connections only - no listener configured");
            }
        }
        return myAddress;
    }

    /**
     * <p>Resolves the configured bind target to an IP address.
     * Private helper for {@link #bindAddress(int)}.
     * <p>An unresolvable configured interface is reported and treated as a
     * wildcard bind (the published address keeps the configured host name).
     *
     * @param bindTo the configured interface or fixed host, or null for wildcard
     * @return the resolved address, or null to bind the wildcard
     * @since 0.9.71+
     */
    private InetAddress resolveBindTarget(String bindTo) {
        if (bindTo == null)
            return null;
        try {
            return InetAddress.getByName(bindTo);
        } catch (UnknownHostException uhe) {
            _log.error("[NTCP] Invalid bind interface specified [" + bindTo + "]", uhe);
            return null;
        }
    }

    /**
     * <p>Builds the RouterAddress to publish for a specific-interface bind.
     * Private helper for {@link #bindAddress(int)}.
     * <p>The address identifies the bound host and port with the standard NTCP2
     * options, so a host-specific bind is announced even though every inbound
     * listener shares the transport's cost model.
     *
     * @param bindToAddr the resolved bind address
     * @param bindTo the configured host name or interface as published
     * @param port the listen port
     * @return the published address
     * @since 0.9.71+
     */
    private RouterAddress buildBoundAddress(InetAddress bindToAddr, String bindTo, int port) {
        if (_log.shouldWarn()) {_log.warn("[NTCP] Binding only to " + bindToAddr);}
        OrderedProperties props = new OrderedProperties();
        props.setProperty(RouterAddress.PROP_HOST, bindTo);
        props.setProperty(RouterAddress.PROP_PORT, Integer.toString(port));
        addNTCP2Options(props);
        int cost = getDefaultCost(false);
        return new RouterAddress(getPublishStyle(), props, cost);
    }

    /**
     * <p>Whether the transport is already listening on the requested address.
     * Pure decision helper for {@link #bindAddress(int)}.
     * <p>An exact match on the bound address short-circuits, as does a hostname
     * bind on the same port as an existing wildcard bind - changing from wildcard
     * to a specified host would otherwise force a needless restart.
     *
     * @param endpoints the currently bound server-socket addresses
     * @param addr the address about to be bound
     * @param bindToAddr the configured bind target, or null for wildcard
     * @param port the requested listen port
     * @return true if nothing needs to change
     * @since 0.9.71+
     */
    static boolean isAlreadyListening(Set<InetSocketAddress> endpoints, InetSocketAddress addr,
            InetAddress bindToAddr, int port) {
        return endpoints.contains(addr) ||
               (bindToAddr != null && endpoints.contains(new InetSocketAddress(port)));
    }

    /**
     * <p>Whether a UDP port change is external-only and needs no NTCP restart.
     * Pure decision helper for {@link #bindAddress(int)}.
     * <p>When UDP's external port changed to the port being bound but the
     * internal port stayed, the NAT mapping moved; NTCP keeps listening on the
     * internal port and just republishes.
     *
     * @param port the requested NTCP listen port
     * @param externalPort the configured UDP external port
     * @param internalPort the configured UDP internal port
     * @return true when only the published port must change
     * @since 0.9.71+
     */
    static boolean isExternalOnlyPortChange(int port, int externalPort, int internalPort) {
        return port == externalPort && internalPort > 0 && externalPort != internalPort;
    }

    /**
     * <p>The host to advertise, fixed by config if set.
     *
     * @return configured host (as an IP String) or null. Must be one of our local interfaces.
     */
    private String getFixedHost() {
        boolean isFixed = _context.getProperty(PROP_I2NP_NTCP_AUTO_IP, "true")
                          .toLowerCase(Locale.US).equals("false");
        String fixedHost = _context.getProperty(PROP_I2NP_NTCP_HOSTNAME);
        if (isFixed && fixedHost != null) {
            try {
                String testAddr = InetAddress.getByName(fixedHost).getHostAddress();
                // Tracked limitation: only single IPv6 addresses are matched,
                // so configuring an IPv6 range selects none of it.
                if (Addresses.getAddresses().contains(testAddr))
                    return testAddr;
            } catch (UnknownHostException uhe) { /* ignored */ }
        }
        return null;
    }

    /**
     * <p>Caller must sync.
     */
    private void stopWaitAndRestart() {
        if (_log.shouldWarn()) {_log.warn("Halting NTCP to change address");}
        stopListening();
        // Wait for NTCP Pumper to stop so we don't end up with two...
        while (isAlive()) {
            try {Thread.sleep(5*1000L);}
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        if (_log.shouldWarn()) {_log.warn("Restarting NTCP transport listener");}
        startIt();
    }

    /**
     * <p>The single reader thread shared by every NTCPConnection: one reader is
     * started for the transport, and connections register with it rather than
     * starting a thread each.
     *
     * @return the transport's shared reader thread
     */
    Reader getReader() {return _reader;}

    /**
     * <p>The single writer thread shared by every NTCPConnection, started alongside
     * the reader.
     *
     * @return the transport's shared writer thread
     */
    Writer getWriter() {return _writer;}

    /**
     * <p>Transport style.
     * @return always the string "NTCP"
     */
    public String getStyle() {return STYLE;}

    /**
     * <p>Alternate supported style.
     * @return "NTCP2" always
     * @since 0.9.35
     */
    @Override
    public String getAltStyle() {return STYLE2;}

    /**
     * <p>The style to publish.
     * @return "NTCP2" always
     * @since 0.9.39
     */
    private String getPublishStyle() {return STYLE2;}

    /**
     * <p>The single event pumper shared by every NTCPConnection, which also drives
     * the periodic close of connections that never establish.
     *
     * @return the transport's shared event pumper
     */
    EventPumper getPumper() {return _pumper;}

    /**
     * <p>The X25519 key factory backing NTCP2 static key agreement, absent when the
     * router was configured without NTCP2.
     *
     * @return null if not configured for NTCP2
     * @since 0.9.36
     */
    X25519KeyFactory getXDHFactory() {return _xdhFactory;}

    /**
     * <p>How long from initial connection attempt (accept() or connect()) until
     * the con must be established to avoid premature close()ing.
     * Tuned to ~3-5x average establish time; the Tuner further adjusts this at runtime.
     */
    static volatile int ESTABLISH_TIMEOUT = 5*1000;

    /**
     * <p>NTCP establish timeout in ms.
     *
     * @return the current establishment timeout, 1500 to 10000
     * @since 0.9.70+
     */
    public static int getEstablishTimeout() { return ESTABLISH_TIMEOUT; }

    /**
     * <p>NTCP establish timeout, bounded 1500-10000ms.
     *
     * @param ms the requested timeout in ms, clamped into 1500 to 10000
     * @since 0.9.70+
     */
    public static void setEstablishTimeout(int ms) {
        ESTABLISH_TIMEOUT = Math.max(1500, Math.min(10000, ms));
    }

    /**
     * <p>Add us to the establishment timeout process.
     *
     * @param con the connection being established, which {@link #expireTimedOut}
     * closes if it has not established in time
     */
    void establishing(NTCPConnection con) {_establishing.add(con);}

    /**
     * <p>Called in the EventPumper no more than once a second or so, closing
     * any unconnected/unestablished connections.
     */
    void expireTimedOut() {
        int expired = 0;
        final long now = _context.clock().now();

            for (Iterator<NTCPConnection> iter = _establishing.iterator(); iter.hasNext(); ) {
                NTCPConnection con = iter.next();
                if (con.isClosed() || con.isEstablished()) {iter.remove();}
                else if (con.getTimeSinceCreated(now) > ESTABLISH_TIMEOUT) {
                    iter.remove();
                    con.closeOnTimeout("Timed out (" + DataHelper.formatDuration(ESTABLISH_TIMEOUT) + ")", null);
                    expired++;
                }
            }

        if (expired > 0) {
            _context.statManager().addRateData("ntcp.outboundEstablishFailed", expired);
        }
    }

    /**
     * <p>Generally returns null.
     * Caller must synch on this.
     * Note this is only called from startListening().
     * Only returns non-null if port is configured.
     *
     * @return the configured local address, normally null for outbound-only,
     *         non-null only when a valid NTCP port is set
     */
    private RouterAddress configureLocalAddress() {
        // this generally returns null -- see javadoc
        RouterAddress addr = createNTCPAddress();
        if (addr != null) {
            if (addr.getPort() <= 0) {
                addr = null;
                if (_log.shouldError()) {
                    _log.error("NTCP address is outbound only, since the NTCP configuration is INVALID");
                }
            } else {
                if (_log.shouldInfo()) {_log.info("NTCP address configured: " + addr);}
            }
        } else if (_log.shouldInfo()) {_log.info("NTCP address is outbound only");}
        return addr;
    }

    /**
     * <p>This only creates an address if the hostname AND port are set in {@code router.config},
     * which should be rare.
     * Otherwise, notifyReplaceAddress() below takes care of it.
     * Note this is only called from startListening() via {@link #configureLocalAddress()}.
     * Unlike in UDP rebuildExternalAddress(), this only runs once, at startup,
     * so we won't pick up IP changes.
     * Only returns non-null if port is configured.
     *
     * @return the address built from the configured hostname and port, null
     *         if either is missing or invalid
     */
    private RouterAddress createNTCPAddress() {
        int p = _context.getProperty(PROP_I2NP_NTCP_PORT, -1);
        if (p <= 0 || p >= 64*1024L) {return null;}

        String name = getConfiguredIP();
        if (name == null) {return null;}

        OrderedProperties props = new OrderedProperties();
        props.setProperty(RouterAddress.PROP_HOST, name);
        props.setProperty(RouterAddress.PROP_PORT, Integer.toString(p));
        addNTCP2Options(props);
        int cost = getDefaultCost(false);
        return new RouterAddress(getPublishStyle(), props, cost);
    }

    /**
     * <p>Add the required options to the properties for a NTCP2 address.
     * Host/port must already be set in props if they are going to be.
     *
     * @param props the address properties to add the NTCP2 options to
     * @since 0.9.35
     */
    private void addNTCP2Options(Properties props) {
        // only set i if we are not firewalled
        if (props.containsKey("host")) {
            props.setProperty("i", _b64Ntcp2StaticIV);
            // only needed for inbound
            props.setProperty("pq", PQ_VERSION);
            props.remove("caps");
        } else {
            String caps;
            TransportUtil.IPv6Config config = getIPv6Config();
            if (config == IPV6_ONLY) {caps = CAP_IPV6;}
            else if (config != IPV6_DISABLED && _haveIPv6Address) {caps = CAP_IPV4_IPV6;}
            else {caps = CAP_IPV4;}
            props.setProperty("caps", caps);
        }
        props.setProperty("s", _b64Ntcp2StaticPubkey);
        props.setProperty("v", NTCP2_VERSION);
    }

    /**
     * <p>The NTCP2 static public key Bob publishes to Alice, base64 of the raw key.
     *
     * @return the NTCP2 static public key
     * @since 0.9.36
     */
    byte[] getNTCP2StaticPubkey() {return _ntcp2StaticPubkey;}

    /**
     * <p>The NTCP2 static private key for this router's own NTCP2 sessions.
     *
     * @return the NTCP2 static private key
     * @since 0.9.35
     */
    byte[] getNTCP2StaticPrivkey() {return _ntcp2StaticPrivkey;}

    /**
     * <p>The NTCP2 static IV, shared by both sides of an NTCP2 session.
     *
     * @return the NTCP2 static IV
     * @since 0.9.36
     */
    byte[] getNTCP2StaticIV() {return _ntcp2StaticIV;}

    /**
     * <p>Valid NTCP version of Bob's NTCP address
     * for our outbound connections as Alice.
     * <p>
     * The handshake material is decoded and checked here rather than left for the
     * connection, because the caller picks the first address that passes: a peer
     * whose first NTCP2 address carries a corrupt static key or IV would otherwise
     * be the only address we ever try, and the peer is then marked unreachable even
     * though its second address is fine.
     *
     * @param addr Bob's NTCP router address to evaluate
     * @return the valid version 2-5, or 0 if the address is unusable
     * @since 0.9.35
     */
    static int getNTCPVersion(RouterAddress addr) {
        String style = addr.getTransportStyle();
        if (style.equals(STYLE)) { /* both NTCP styles are accepted; the option checks below decide */ }
        else if (style.equals(STYLE2)) { /* likewise accepted; the option checks below decide */ }
        else {return 0;}
        // check version == "2" || version starts with "2,"
        // and static key, and iv
        String v = addr.getOption("v");
        if (v == null ||
            addr.getOption("i") == null ||
            addr.getOption("s") == null ||
            (!v.equals(NTCP2_VERSION) && !v.startsWith(NTCP2_VERSION_ALT))) {
            // his address is not usable for an outbound NTCP2 connection
            return 0;
        }
        byte[] iv = Base64.decode(addr.getOption("i"));
        if (!OutboundNTCP2State.isValidIV(iv))
            return 0;
        byte[] key = Base64.decode(addr.getOption("s"));
        if (!OutboundNTCP2State.isValidStaticKey(key))
            return 0;
        {
            String pq = addr.getOption("pq");
            if (pq != null) {
                if (pq.equals(PQ_VERSION))
                    return PQ_INT_VERSION;
                // allow outbound PQ different from our inbound
                try {
                    int pqn = Integer.parseInt(pq);
                    if (pqn >= 3 && pqn <= 5)
                        return pqn;
                } catch (NumberFormatException nfe) { /* ignored */ }
            }
        }
        // his address is NTCP2
        return NTCP2_INT_VERSION;
    }

    /**
     * <p>Single configured IP (as a String) or null if not configured or invalid.
     * Resolves a hostname to an IP.
     * Called at startup via {@link #createNTCPAddress()} and later via externalAddressReceived().
     *
     * @return the configured IP
     * @since 0.9.32
     */
    private String getConfiguredIP() {
        // What to advertise, decided from i2np.ntcp.host and the IPv6 config alone.
        // i2np.ntcp.bindInterface is applied later, when the server socket is
        // created, and nothing here cross-checks the two: a host of one family
        // bound to an interface of the other is published as configured.
        String name = _context.getProperty(PROP_I2NP_NTCP_HOSTNAME);
        if (isBlankName(name)) {
            return null;
        }
        String[] hosts = DataHelper.split(name, "[,; \r\n\t]");
        List<String> ipstrings = new ArrayList<>(2);
        // we only take one each of v4 and v6
        boolean v4 = false;
        boolean v6 = false;
        // prevent adding a type if disabled
        TransportUtil.IPv6Config cfg = getIPv6Config();
        if (cfg == IPV6_DISABLED) {v6 = true;}
        else if (cfg == IPV6_ONLY) {v4 = true;}
        for (int i = 0; i < hosts.length; i++) {
            String h = hosts[i];
            if (h.length() <= 0) {continue;}
            if (Addresses.isIPv4Address(h)) {
                if (v4) {continue;}
                v4 = true;
                ipstrings.add(h);
            } else if (Addresses.isIPv6Address(h)) {
                if (v6) {continue;}
                v6 = true;
                ipstrings.add(h);
            } else {
                int valid = 0;
                List<byte[]> ips = Addresses.getIPs(h);
                if (ips != null) {
                    for (byte[] ip : ips) {
                        if (!isValid(ip)) {
                            if (_log.shouldWarn()) {
                                _log.warn("[NTCP] Skipping invalid " + Addresses.toString(ip) + " for " + h);
                            }
                            continue;
                        }
                        if (alreadyHaveFamily(v4, v6, ip.length)) {
                            if (_log.shouldWarn()) {
                                _log.warn("[NTCP] Skipping additional " + Addresses.toString(ip) + " for " + h);
                            }
                            continue;
                        }
                        if (ip.length == 4) {v4 = true;}
                        else if (ip.length == 16) {v6 = true;}
                        valid++;
                        if (_log.shouldDebug()) {
                            _log.debug("[NTCP] Adding " + Addresses.toString(ip) + " for " + h);
                        }
                        ipstrings.add(Addresses.toString(ip));
                    }
                }
                if (valid == 0) {_log.error("[NTCP] No valid IPs for configured hostname " + h);}
            }
        }

        if (ipstrings.isEmpty()) {
            _log.error("[NTCP] No valid IPs for configuration: " + name);
            return null;
        }

        // Tracked limitation: only the primary address is returned (first
        // IPv4, else the first IPv6), even though up to one address of each
        // family is parsed. Publishing both would require returning a list and
        // changing the caller.
        return choosePrimaryIP(ipstrings);
    }

    /**
     * <p>Whether an address family has already contributed an address to the
     * configured-IP list. Pure decision helper for {@link #getConfiguredIP}.
     * <p>Hostnames may resolve to several addresses; at most one IPv4 and one
     * IPv6 address are published.
     *
     * @param v4 an IPv4 address is already selected
     * @param v6 an IPv6 address is already selected
     * @param addrLen address length in bytes, 4 for IPv4 or 16 for IPv6
     * @return true if that family is already represented
     * @since 0.9.71+
     */
    static boolean alreadyHaveFamily(boolean v4, boolean v6, int addrLen) {
        return (v4 && addrLen == 4) || (v6 && addrLen == 16);
    }

    /**
     * <p>Whether the configured hostname is absent or unusable.
     * Pure decision helper for {@link #getConfiguredIP}.
     * <p>Empty, whitespace-only, and the literal "null" (from a cleared config)
     * values are all treated as unset.
     *
     * @param name the {@code i2p.ntcp.hostname} value, or null
     * @return true if no usable configured host exists
     * @since 0.9.71+
     */
    static boolean isBlankName(String name) {
        return name == null || name.trim().length() <= 0 || "null".equals(name);
    }

    /**
     * <p>Picks the primary configured IP: the first IPv4, else the first IPv6.
     * Pure decision helper for {@link #getConfiguredIP}.
     *
     * @param ipstrings the collected addresses, in resolution order
     * @return the primary address; the list must not be empty
     * @since 0.9.71+
     */
    static String choosePrimaryIP(List<String> ipstrings) {
        for (String ips : ipstrings) {
            if (ips.contains(".")) {
                return ips;
            }
        }
        return ipstrings.get(0);
    }

    /**
     * <p>Returns the peer selection cost for this transport.
     *
     * @param isIPv6 true to price an IPv6 connection
     * @return the default cost
     */
    private int getDefaultCost(boolean isIPv6) {
        int rv = DEFAULT_COST;
        if (isIPv6) {
            TransportUtil.IPv6Config config = getIPv6Config();
            if (config == IPV6_PREFERRED) {rv--;}
            else if (config == IPV6_NOT_PREFERRED) {rv++;}
        }
        return rv;
    }

    /**
     * <p>UDP changed addresses, tell NTCP and (possibly) restart.
     *
     * @param ip typ. IPv4 or IPv6 non-local; may be null to indicate IPv4 failure or port info only
     */
    @Override
    public void externalAddressReceived(AddressSource source, byte[] ip, int port) {
        if (_log.shouldWarn()) {
            _log.warn("Received address " + reportedAddress(ip, port) + " from " + source.display());
        }
        if ((source == SOURCE_INTERFACE || source == SOURCE_SSU)
             && ip != null && ip.length == 16) {_haveIPv6Address = true;} // must be set before isValid() call
        if (ip != null && !isValid(ip) && !allowLocal()) {
            if (_log.shouldWarn()) {
                _log.warn("Invalid address " + formatIPPort(ip, port) + " from " + source.display());
            }
            return;
        }
        if (!isAlive()) {
            if (source == SOURCE_INTERFACE || source == SOURCE_UPNP) {
                try {
                    InetAddress ia = InetAddress.getByAddress(ip);
                    saveLocalAddress(ia);
                } catch (UnknownHostException uhe) { /* ignored */ }
            } else if (source == SOURCE_CONFIG) {synchronized(this) {_ssuPort = port;}} // save for startListening()
            return;
        }
        // ignore UPnP for now, get everything from SSU if it's enabled
        boolean ssuEnabled = _context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_UDP);
        if (source != SOURCE_SSU && ssuEnabled) {return;}
        Status old = ssuEnabled ? null : getReachabilityStatus();
        boolean isIPv6 = ip != null && ip.length == 16;
        boolean changed = externalAddressReceived(ip, isIPv6, port);
        if (changed && !ssuEnabled) {addressChanged(old);}
    }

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
     *
     * @param source defined in Transport.java
     * @since 0.9.20
     */
    @Override
    public void externalAddressRemoved(AddressSource source, boolean ipv6) {
        if (_log.shouldWarn()) {
            _log.warn("Removing the external address -> IPv6: " + (ipv6 ? "Yes" : "No") +
                      " * Source: " + source.display());
        }
        // ignore UPnP for now, get everything from SSU if it's enabled
        boolean ssuEnabled = _context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_UDP);
        if (source != SOURCE_SSU && ssuEnabled) {return;}
        Status old = ssuEnabled ? null : getReachabilityStatus();
        boolean changed = externalAddressReceived(null, ipv6, 0);
        if (changed && !ssuEnabled) {addressChanged(old);}
    }

    /**
     * <p>Only called if SSU is disabled AND our address changed.
     * Tell the event log, and tell the router.
     *
     * @param old the reachability status before the change
     * @since 0.9.40
     */
    private void addressChanged(Status old) {
        Status status = getReachabilityStatus();
        if (status != old) {
            if (_log.shouldWarn()) {
                _log.warn("[NTCP] Reachability status changed from " + old + " to " + status);
            }
            if (old != Status.UNKNOWN && _context.router().getUptime() > 5*60*1000L) {
                _context.router().eventLog().addEvent(EventLog.REACHABILITY,
                _t(old.toStatusString()) + " ➜ " +  _t(status.toStatusString()));
            }
        }
        _context.router().rebuildRouterInfo();
    }

    /**
     * <p>UDP changed addresses, tell NTCP and restart.
     * Port may be set to indicate requested port even if ip is null.
     *
     * @param ip previously validated; may be null to indicate IPv4 failure or port info only
     * @param isIPv6 true for the IPv6 address, false for IPv4
     * @param port the requested port, 0 when not specified
     * @return true if our address changed
     */
    private synchronized boolean externalAddressReceived(byte[] ip, boolean isIPv6, int port) {
        // Tracked limitation: only the first address of the requested family
        // is considered, so a multi-address NTCP change is partially applied.
        // Warning, this returns null when isIPv6 == true and it's an empty "46" address
        // See below
        RouterAddress oldAddr = getCurrentAddress(isIPv6);
        if (_log.shouldInfo())
            _log.info("Changing the NTCP IPv" + (isIPv6 ? "6" : "4") + " address -> " +
                      (oldAddr != null ? "Replacing the address in use\n* Current: " + oldAddr
                                       : "No address of this family yet"));

        OrderedProperties newProps = new OrderedProperties();
        int cost;
        if (oldAddr == null) {
            cost = getDefaultCost(isIPv6);
        } else {
            cost = oldAddr.getCost();
            newProps.putAll(oldAddr.getOptionsMap());
        }
        String style = getPublishStyle();
        // newAddr is constructed below, after all options are set,
        // because RouterAddress copies the options at construction.
        boolean changed = false;

        // Auto Port Setting
        // auto-port defaults to true, but an explicit setting trumps auto

        String oport = newProps.getProperty(RouterAddress.PROP_PORT);
        String cport = _context.getProperty(PROP_I2NP_NTCP_PORT);
        String nport = chooseAutomaticPort(cport, port);
        if (_log.shouldInfo())
            // the old port and the config value are both unset in the common
            // auto-port case, so a null there is the normal state, not a value
            _log.info("NTCP port check ->" +
                      (isBlank(oport) ? "" : " Old port: " + oport) +
                      (isBlank(cport) ? "" : " * Config port: " + cport) +
                      (isBlank(nport) ? "" : " * Auto port: " + nport));

        if (oport == null && !isBlank(nport)) {
            newProps.setProperty(RouterAddress.PROP_PORT, nport);
            changed = true;
        }

        // Auto IP Setting
        // auto-ip defaults to true, and an explicit hostname setting trumps auto,
        // and only takes effect if reachability is OK.
        // The "always" setting ignores reachability status, like "true" was in 0.7.3
        String ohost = newProps.getProperty(RouterAddress.PROP_HOST);
        String enabled = _context.getProperty(PROP_I2NP_NTCP_AUTO_IP, "true").toLowerCase(Locale.US);
        String name = getConfiguredIP();
        // hostname config trumps auto config
        if (!isBlank(name))
            enabled = "false";

        // Assume SSU is happy if the address is non-null. Tracked limitation:
        // this is only a liveness guess, so NTCP will auto-configure its host
        // from an SSU address that later proves unreachable. A real SSU
        // reachability query is not consulted here.
        boolean ssuOK = ip != null;
        if (_log.shouldInfo())
            // an unset old host or hostname config is the normal auto state,
            // so those segments are left out rather than logged as null
            _log.info("NTCP host check ->" +
                      (isBlank(ohost) ? "" : " Old host: " + ohost) +
                      (isBlank(name) ? "" : " * Config host: " + name) +
                      " * Auto enabled: " + enabled + " * SSU OK: " + ssuOK);
        if (wantsAutoHost(enabled, ssuOK)) {
            if (!ssuOK) {
                if (_log.shouldWarn())
                    _log.warn("Auto address requested with always config but no SSU address is available");
                return false;
            }
            // ip non-null
            String nhost = Addresses.toString(ip);
            if (_log.shouldInfo())
                _log.info("Auto NTCP host -> Auto host: " + (isBlank(nhost) ? "none" : nhost) +
                          (isBlank(ohost) ? "" : " * Old host: " + ohost));
            if (isBlank(nhost))
                return false;
            if (isBlank(ohost) || !ohost.equalsIgnoreCase(nhost)) {
                newProps.setProperty(RouterAddress.PROP_HOST, nhost);
                if (cost == NTCP2_OUTBOUND_COST)
                    cost = DEFAULT_COST;
                changed = true;
            }
        } else if (wantsConfiguredHost(enabled, name, ohost)) {
            // Host name is configured, and we have a port (either auto or configured)
            // but we probably only get here if the port is auto,
            // otherwise createNTCPAddress() would have done it already
            if (_log.shouldInfo())
                _log.info("Configured NTCP host -> Config host: " + name +
                          (isBlank(ohost) ? "" : " * Old host: " + ohost));
            newProps.setProperty(RouterAddress.PROP_HOST, name);
            if (cost == NTCP2_OUTBOUND_COST)
                cost = DEFAULT_COST;
            changed = true;
        } else if (isBlank(ohost)) {
            // SSU2 told us to remove our IPv6 address
            // getCurrentAddress(true) returns null for a "46" address
            // Get v4 address and see if it has a "6" in it,
            // if not, put in a "6" address
            return handleIPv6FirewalledTransition(isIPv6, oldAddr, ip, port);
        } else if (wantsRemoveAutoHost(enabled, ssuOK)) {
            // UDP transitioned to not-OK, turn off NTCP address
            // This will commonly happen at startup if we were initially OK
            // because UPnP was successful, but a subsequent SSU Peer Test determines
            // we are still firewalled (SW firewall, bad UPnP indication, etc.)
            if (_log.shouldInfo())
                _log.info("Removing the auto host -> Config: " + name +
                          (isBlank(ohost) ? "" : " * Old host: " + ohost) + " * New host: none");
            // addNTCP2Options() called below
            newProps.clear();
            style = STYLE2;
            cost = NTCP2_OUTBOUND_COST;
            changed = true;
        }

        if (!changed) {
            if (oldAddr != null) {
                // change cost only?
                int oldCost = oldAddr.getCost();
                int newCost = getDefaultCost(ohost != null && ohost.contains(":"));
                if (ADJUST_COST && !haveCapacity())
                    newCost += CONGESTION_COST_ADJUSTMENT;
                if (newCost != oldCost) {
                    cost = newCost;
                    if (_log.shouldWarn())
                        _log.warn("Changing NTCP cost from " + oldCost + " to " + newCost);
                    // fall thru and republish
                } else {
                    _log.info("No change to the NTCP address -> Cost unchanged too");
                    return false;
                }
            } else {
                _log.info("No change to the NTCP address -> No previous address");
                return false;
            }
        }

        if (wantsFullOptions(isIPv6, newProps, getIPv6Config())) {
            addNTCP2Options(newProps);
        } else {
            // IPv6
            // We have an IPv4 address, IPv6 transitioned to firewalled,
            if (_log.shouldInfo())
                _log.info("[NTCP] IPv6 became firewalled -> Publishing an outbound-only IPv6 address");
            setOutboundNTCP2Address(true);
            return true;
        }

        // now that all options are set, build the address
        RouterAddress newAddr = new RouterAddress(style, newProps, cost);

        // do not restart on transition to firewalled
        if (ip != null || port > 0) {
            restartListening(newAddr, isIPv6);
        } else {
            replaceAddress(newAddr);
        }
        if (_log.shouldWarn()) {
            _log.warn("Updating NTCP address (IPv6 (" + isIPv6 + ")) with " + newAddr);
        }
        return true;
    }

    /**
     * <p>If we didn't used to be forwarded, and we have an address,
     * and we are configured to use UPnP, update our RouterAddress
     * <p>
     * Don't do anything now. If it fails, we don't know if it's
     * because there is no firewall, or if the firewall rejected the request.
     * So we just use the SSU reachability status
     * to decide whether to enable inbound NTCP. SSU will have CSFI build a new
     * NTCP address when it transitions to OK.
     */
    @Override
    public void forwardPortStatus(byte[] ip, int port, int externalPort, boolean success, String reason) {
        if (_log.shouldWarn()) {
            if (success)
                _log.warn("UPnP has opened the NTCP port: " + port + " via " + Addresses.toString(ip, externalPort));
            else
                _log.warn("UPnP has failed to open the NTCP port: " + Addresses.toString(ip, externalPort) + " reason: " + reason);
        }
    }

    /**
     * <p>The port requested by config, -1 for automatic.
     *
     * @return current IPv4 port, else NTCP configured port, else -1 (but not UDP port if auto)
     */
    @Override
    public int getRequestedPort() {
        RouterAddress addr = getCurrentAddress(false);
        if (addr != null) {
            int port = addr.getPort();
            if (port > 0)
                return port;
        }
        // would be nice to do this here but we can't easily get to the UDP transport.getRequested_Port()
        // from here, so we do it in TransportManager.
        return _context.getProperty(PROP_I2NP_NTCP_PORT, -1);
    }

    /**
     * <p>Decides the reachability status that does not depend on live inbound
     * connections. Pure decision helper for {@link #getReachabilityStatus}.
     * <p>Mirrors the ordering of the original cascades exactly: both families
     * firewalled yields rejection before the liveness check, and a router with no
     * published address reports firewalled only once it has been up long enough
     * for the status to be meaningful.
     *
     * @param fwV4 IPv4 firewall reported
     * @param fwV6 IPv6 firewall reported
     * @param alive whether the transport is currently listening
     * @param hasV4 a published non-firewalled IPv4 address is present
     * @param hasV6 a published non-firewalled IPv6 address is present
     * @param showFirewalled SSU disabled and the router has been up more than 10 minutes
     * @return the final status, or null when a live inbound-connection check is required
     * @since 0.9.71+
     */
    static Status decideReachabilityHeader(boolean fwV4, boolean fwV6, boolean alive,
            boolean hasV4, boolean hasV6, boolean showFirewalled) {
        if (fwV4 && fwV6)
            return Status.REJECT_UNSOLICITED;
        if (!alive)
            return Status.UNKNOWN;
        if (!hasV4 && !hasV6)
            return showFirewalled ? Status.REJECT_UNSOLICITED : Status.UNKNOWN;
        return null;
    }

    /**
     * <p>Decides the reachability status from recent inbound activity of each
     * address family. Pure decision helper for {@link #getReachabilityStatus}.
     * <p>When either family has seen an inbound connection recently, the verdict
     * is positive for both families unless the other family is explicitly
     * firewalled, disabled, or simply absent.
     *
     * @param v4OK recent IPv4 inbound activity (or later enabled by a live connection)
     * @param v6OK recent IPv6 inbound activity (or later enabled by a live connection)
     * @param v4Disabled IPv4 address family disabled by configuration
     * @param v6Disabled IPv6 address family disabled by configuration
     * @param fwV4 IPv4 firewall reported
     * @param fwV6 IPv6 firewall reported
     * @param hasV4 a published non-firewalled IPv4 address is present
     * @param hasV6 a published non-firewalled IPv6 address is present
     * @param haveIPv6Address an IPv6 address was ever seen on a local interface or SSU
     * @param showFirewalled SSU disabled and the router has been up more than 10 minutes
     * @return the final status, or null when the live inbound-connection check is required
     * @since 0.9.71+
     */
    static Status decideReachabilityFromInboundActivity(boolean v4OK, boolean v6OK,
            boolean v4Disabled, boolean v6Disabled, boolean fwV4, boolean fwV6,
            boolean hasV4, boolean hasV6, boolean haveIPv6Address, boolean showFirewalled) {
        if (v4OK) {
            if (v6OK)
                return Status.OK;
            if (v6Disabled)
                return Status.OK;
            if (!haveIPv6Address)
                return Status.OK;
            if (fwV6)
                return Status.IPV4_OK_IPV6_FIREWALLED;
            if (!hasV6)
                return Status.IPV4_OK_IPV6_UNKNOWN;
        }
        if (v6OK) {
            if (v4Disabled)
                return Status.IPV4_DISABLED_IPV6_OK;
            if (fwV4)
                return Status.IPV4_FIREWALLED_IPV6_OK;
            if (!hasV4)
                return showFirewalled ? Status.IPV4_FIREWALLED_IPV6_OK : Status.IPV4_UNKNOWN_IPV6_OK;
        }
        return null;
    }

    /**
     * <p>Decides the reachability status after the live inbound-connection scan.
     * Pure decision helper for {@link #getReachabilityStatus}.
     * <p>Half-OK verdicts fall back to the per-family status of the working
     * family; a family that reports OK only because of a live connection and is
     * the only working family reports as reachable.
     *
     * @param v4OK whether v4 may be treated as reachable after the scan
     * @param v6OK whether v6 may be treated as reachable after the scan
     * @param v4Disabled IPv4 address family disabled by configuration
     * @param showFirewalled SSU disabled and the router has been up more than 10 minutes
     * @param haveIPv6Address an IPv6 address was ever seen on a local interface or SSU
     * @return the final status; never null
     * @since 0.9.71+
     */
    static Status decideReachabilityTail(boolean v4OK, boolean v6OK, boolean v4Disabled,
            boolean showFirewalled, boolean haveIPv6Address) {
        if (v4OK) {
            if (!haveIPv6Address)
                return Status.OK;
            return Status.IPV4_OK_IPV6_UNKNOWN;
        }
        if (v6OK)
            return showFirewalled ? Status.IPV4_FIREWALLED_IPV6_OK : Status.IPV4_UNKNOWN_IPV6_OK;
        if (v4Disabled)
            return Status.IPV4_DISABLED_IPV6_UNKNOWN;
        return showFirewalled ? Status.REJECT_UNSOLICITED : Status.UNKNOWN;
    }

    /**
     * <p>Whether an address family is disabled by the IPv6 configuration.
     * Pure decision helper for {@link #getReachabilityStatus}.
     * <p>An IPv6-disabled router publishes no IPv6 addresses and an
     * IPv6-only router publishes no IPv4 addresses; anything in between enables
     * both families.
     *
     * @param config the router's IPv6 configuration
     * @param isIPv6 the address family to query
     * @return true if that family is disabled
     * @since 0.9.71+
     */
    static boolean isFamilyDisabled(TransportUtil.IPv6Config config, boolean isIPv6) {
        if (config == IPV6_DISABLED)
            return isIPv6;
        if (config == IPV6_ONLY)
            return !isIPv6;
        return false;
    }

    /**
     * <p>Whether a configured value counts as absent.
     *
     * @param s the value
     * @return true if it is null or the empty string
     * @since 0.9.71+
     */
    static boolean isBlank(String s) {
        return s == null || s.isEmpty();
    }

    /**
     * <p>Whether the auto-host setting wants to publish an externally detected IP.
     * Pure decision helper for {@link #externalAddressReceived(byte[], boolean, int)}.
     * <p>Hostname configuration trumps auto-IP (encoded as "false"), a value of
     * "always" ignores reachability, otherwise "true" takes effect only when SSU
     * reports the address as usable.
     *
     * @param enabled the normalized {@code i2p.ntcp.autoip} preference
     * @param ssuOK whether a usable IP was supplied in the notification
     * @return true when the auto host should be applied
     * @since 0.9.71+
     */
    static boolean wantsAutoHost(String enabled, boolean ssuOK) {
        return enabled.equals("always") || (Boolean.parseBoolean(enabled) && ssuOK);
    }

    /**
     * <p>Whether the configured hostname should be published in place of the current
     * host.
     * Pure decision helper for {@link #externalAddressReceived(byte[], boolean, int)}.
     * <p>Only when auto-IP is off, a hostname is configured, and it differs from
     * the currently published host does the configuration win.
     *
     * @param enabled the normalized {@code i2p.ntcp.autoip} preference
     * @param name the configured hostname, or null
     * @param ohost the currently published host, or null
     * @return true when the configured host should be applied
     * @since 0.9.71+
     */
    static boolean wantsConfiguredHost(String enabled, String name, String ohost) {
        return enabled.equals("false") && name != null && !name.isEmpty() && !name.equals(ohost);
    }

    /**
     * <p>Whether a previously auto-published address should be dropped.
     * Pure decision helper for {@link #externalAddressReceived(byte[], boolean, int)}.
     * <p>Auto-IP hosts are removed when the notify source stops reporting a usable
     * address (e.g. a follow-up SSU peer test determined the router is still
     * firewalled).
     *
     * @param enabled the normalized {@code i2p.ntcp.autoip} preference
     * @param ssuOK whether a usable IP was supplied in the notification
     * @return true when the auto host should be removed
     * @since 0.9.71+
     */
    static boolean wantsRemoveAutoHost(String enabled, boolean ssuOK) {
        return Boolean.parseBoolean(enabled) && !ssuOK;
    }

    /**
     * <p>Whether the address should carry the full NTCP2 option set.
     * Pure decision helper for {@link #externalAddressReceived(byte[], boolean, int)}.
     * <p>The full options are added for IPv4 always, and for IPv6 when the
     * notification carried a usable host or IPv6 is the only enabled family;
     * otherwise the router publishes an outbound-only NTCP2 address instead.
     *
     * @param isIPv6 the address family of the notification
     * @param props the newly built address options
     * @param config the router's IPv6 configuration
     * @return true when the full options should be applied
     * @since 0.9.71+
     */
    static boolean wantsFullOptions(boolean isIPv6, OrderedProperties props, TransportUtil.IPv6Config config) {
        return !isIPv6 || props.containsKey(RouterAddress.PROP_HOST) || config == IPV6_ONLY;
    }

    /**
     * <p>Selects the port to publish for the NTCP address.
     * Private helper for {@link #externalAddressReceived(byte[], boolean, int)}.
     * <p>An explicit configured port trumps everything, and the notification port
     * is only used when auto-port is enabled. A mismatch between the UDP-detected
     * external port and the explicitly configured port is logged - the NAT is
     * probably mapping UDP and TCP differently, so NTCP binds the config.
     *
     * @param configuredPort the {@code i2p.ntcp.port} value, or null
     * @param notifiedPort the externally detected port, or 0
     * @return the port to publish, or null to keep the current one
     * @since 0.9.71+
     */
    private String chooseAutomaticPort(String configuredPort, int notifiedPort) {
        if (configuredPort != null && !configuredPort.isEmpty()) {
            if (notifiedPort > 0 && !configuredPort.equals(Integer.toString(notifiedPort)))
                _log.logAlways(Log.WARN, "UDP detected external port is " + notifiedPort +
                               " but TCP configured port is " + configuredPort);
            return configuredPort;
        }
        // 0.9.6 change
        // This wasn't quite right, as udpAddr is the EXTERNAL port and we really
        // want NTCP to bind to the INTERNAL port the first time,
        // because if they are different, the NAT is changing them, and
        // it probably isn't mapping UDP and TCP the same.
        if (_context.getBooleanPropertyDefaultTrue(PROP_I2NP_NTCP_AUTO_PORT) && notifiedPort > 0)
            // should always be true
            return Integer.toString(notifiedPort);
        return null;
    }

    /**
     * <p>Handles a notification that carries no host at all.
     * Private helper for {@link #externalAddressReceived(byte[], boolean, int)}.
     * <p>When a configured IPv6 address is removed (SSU2 told us to drop it) and
     * the IPv4 address still advertises the IPv6 capability, nothing is published;
     * if the IPv4 address lacks the capability, an outbound-only IPv6 marker is
     * added so peers stop trying IPv6 inbound.
     *
     * @param isIPv6 the family being notified
     * @param oldAddr the current address for that family, may be null for IPv6
     * @param ip the notification IP, may be null
     * @param port the notification port, may be 0
     * @return true if the NTCP address changed
     * @since 0.9.71+
     */
    private boolean handleIPv6FirewalledTransition(boolean isIPv6, RouterAddress oldAddr, byte[] ip, int port) {
        if (isIPv6 && _haveIPv6Address && oldAddr == null && ip == null && port <= 0) {
            RouterAddress v4Addr = getCurrentAddress(false);
            if (v4Addr != null) {
                String caps = v4Addr.getOption("caps");
                if (caps != null && caps.contains(CAP_IPV6)) {
                    if (_log.shouldInfo())
                        _log.info("[NTCP] IPv6 address removed -> No change, IPv4 still advertises IPv6");
                    return false;
                }
            }
            if (_log.shouldInfo())
                _log.info("[NTCP] IPv6 address removed -> Publishing an outbound-only IPv6 address");
            setOutboundNTCP2Address(true);
            return true;
        }
        if (_log.shouldInfo())
            _log.info("No old or new host -> No address change");
        return false;
    }

    /**
     * <p>Maybe we should trust UPnP here and report OK if it opened the port, but
     * for now we don't. Just go through and if we have one inbound connection,
     * we must be good. As we drop idle connections pretty quickly, this will
     * be fairly accurate.
     * <p>
     * We have to be careful here because much of the router console code assumes
     * that the reachability status is really just the UDP status.
     * <p>
     * This only returns OK, DISABLED, or UNKNOWN for IPv4 and IPv6.
     * We leave the FIREWALLED status for UDP.
     * <p>
     * Previously returned short, now enum as of 0.9.20.
     * @return the reachability status
     */
    public Status getReachabilityStatus() {
        boolean fwV4 = isIPv4Firewalled();
        boolean fwV6 = isIPv6Firewalled();
        boolean showFirewalled = !_context.getBooleanPropertyDefaultTrue(TransportManager.PROP_ENABLE_UDP) &&
                                 _context.router().getUptime() > 10*60*1000L;
        TransportUtil.IPv6Config config = getIPv6Config();
        boolean v4Disabled = isFamilyDisabled(config, false);
        boolean v6Disabled = isFamilyDisabled(config, true);
        boolean hasV4 = !fwV4 && getCurrentAddress(false) != null;
        boolean hasV6 = !fwV6 && getCurrentAddress(true) != null;
        Status status = decideReachabilityHeader(fwV4, fwV6, isAlive(), hasV4, hasV6, showFirewalled);
        if (status != null)
            return status;
        long now = _context.clock().now();
        boolean v4OK = hasV4 && !v4Disabled && now - _lastInboundIPv4 < 10*60*1000L;
        boolean v6OK = hasV6 && !v6Disabled && now - _lastInboundIPv6 < 30*60*1000L;
        status = decideReachabilityFromInboundActivity(v4OK, v6OK, v4Disabled, v6Disabled,
                                                       fwV4, fwV6, hasV4, hasV6,
                                                       _haveIPv6Address, showFirewalled);
        if (status != null)
            return status;
        for (NTCPConnection con : _conByIdent.values()) {
            if (con.isInbound()) {
                if (con.isIPv6()) {
                    if (hasV6)
                        v6OK = true;
                } else {
                    if (hasV4)
                        v4OK = true;
                }
                if (v4OK) {
                    if (v6OK)
                        return Status.OK;
                    if (v6Disabled)
                        return Status.OK;
                    if (!hasV6)
                        return Status.IPV4_OK_IPV6_UNKNOWN;
                }
                if (v6OK) {
                    if (v4Disabled)
                        return Status.IPV4_DISABLED_IPV6_OK;
                    if (!hasV4)
                        return showFirewalled ? Status.IPV4_FIREWALLED_IPV6_OK : Status.IPV4_UNKNOWN_IPV6_OK;
                }
            }
        }
        return decideReachabilityTail(v4OK, v6OK, v4Disabled, showFirewalled, _haveIPv6Address);
    }

    /**
     * <p>This doesn't (completely) block, caller should check {@link #isAlive()}
     * before calling startListening() or {@link #restartListening}.
     */
    public synchronized void stopListening() {
        if (_log.shouldWarn()) _log.warn("Stopping NTCP transport");
        stopCleanupJob();
        _pumper.stopPumping();
        _writer.stopWriting();
        _reader.stopReading();
        _finisher.stop();
        List<NTCPConnection> cons;
        synchronized (_conLock) {
            cons = new ArrayList<>(_conByIdent.values());
            _conByIdent.clear();
        }
        for (NTCPConnection con : cons) {
            con.close();
        }
        replaceAddress(null);
        _endpoints.clear();
        _lastInboundIPv4 = 0;
        _lastInboundIPv6 = 0;
    }

    /**
     * <p>Determines whether the given Throwable (or any of its causes)
     * contains a message that should be suppressed from logging.
     *
     * @param t the Throwable to check
     * @return true if the exception should be suppressed, false otherwise
     * @since 0.9.68+
     */
    private boolean shouldSuppressException(Throwable t) {
        while (t != null) {
            String message = t.getMessage();
            if (message != null) {
                for (String pattern : SUPPRESSION_PATTERNS) {
                    if (message.contains(pattern)) {
                        return true;
                    }
                }
            }
            t = t.getCause();
        }
        return false;
    }

    /**
     * <p>Cache the bid to reduce object churn.
     */
    private class SharedBid extends TransportBid {
        /**
         * <p>Bid for this transport with a fixed latency.
         *
         * @param ms the latency of this bid in milliseconds
         */
        public SharedBid(int ms) {super(); setLatencyMs(ms);}
        /**
         * <p>The transport this bid is for.
         *
         * @return the enclosing {@link NTCPTransport} instance
         */
        @Override
        public Transport getTransport() {return NTCPTransport.this;}
        /** <p>String form of this bid. */
        @Override
        public String toString() {return "NTCP bid @ " + getLatencyMs();}
    }

    /**
     * <p>Selector loop delay in milliseconds.
     *
     * @return the delay between selector wakeups, 1 to {@link #getSelectorLoopDelayCeiling()}
     */
    public static long getSelectorLoopDelay() { return EventPumper.getSelectorLoopDelay(); }

    /**
     * <p>Highest selector loop delay the transport accepts — the ceiling
     * {@link #setSelectorLoopDelay(long)} clamps to, and the number the Tuner's
     * band for {@code SELECTOR_LOOP_DELAY} is built from. 20ms on a normal
     * system; the 100ms a slow system ships with is larger and is what the band
     * has to hold there.
     *
     * @return the selector delay ceiling in ms
     * @since 0.9.72+
     */
    public static long getSelectorLoopDelayCeiling() { return EventPumper.SELECTOR_BASE_DELAY_CEILING; }

    /**
     * <p>Selector loop delay, bounded 1 to {@link #getSelectorLoopDelayCeiling()} ms.
     *
     * @param ms the requested delay in ms, clamped into that range
     */
    public static void setSelectorLoopDelay(long ms) { EventPumper.setSelectorLoopDelay(ms); }

    /**
     * <p>Max idle loop rate in loops per second.
     *
     * @return the idle-loop ceiling in loops per second, 1 to 5000
     */
    public static int getMaxIdleLps() { return EventPumper.getMaxIdleLps(); }

    /**
     * <p>Max idle loop rate in loops per second, bounded 1-5000.
     *
     * @param lps the requested ceiling in loops per second, clamped into 1 to 5000
     */
    public static void setMaxIdleLps(int lps) { EventPumper.setMaxIdleLps(lps); }

    /**
     * <p>Failsafe iteration frequency in milliseconds.
     *
     * @return the interval between failsafe passes, 2000 to 30000
     */
    public static long getFailsafeIterationFreq() { return EventPumper.getFailsafeIterationFreq(); }

    /**
     * <p>Failsafe iteration frequency, bounded to 2000-30000ms.
     *
     * @param ms the requested interval in ms, clamped into 2000 to 30000
     */
    public static void setFailsafeIterationFreq(long ms) { EventPumper.setFailsafeIterationFreq(ms); }

    /**
     * <p>Send finisher max threads.
     *
     * @return the send finisher pool's maximum thread count, 2 to 16
     */
    public static int getSendFinisherMaxThreads() { return NTCPSendFinisher.getMaxThreads(); }

    /**
     * <p>Send finisher max threads, bounded 2-16.
     *
     * @param threads the requested thread ceiling, clamped into 2 to 16
     */
    public static void setSendFinisherMaxThreads(int threads) { NTCPSendFinisher.setMaxThreads(threads); }

    /**
     * <p>Send finisher queue capacity.
     *
     * @return the send finisher queue depth, 256 to 16384
     */
    public static int getSendFinisherQueueCapacity() { return NTCPSendFinisher.getQueueCapacity(); }

    /**
     * <p>Send finisher queue capacity, bounded 256-16384.
     *
     * @param capacity the requested queue depth, clamped into 256 to 16384
     */
    public static void setSendFinisherQueueCapacity(int capacity) { NTCPSendFinisher.setQueueCapacity(capacity); }

    /**
     * <p>Adjusts the send finisher thread count for the running pool.
     *
     * @param threads new thread count (core and max)
     * @since 0.9.70+
     */
    public void adjustSendFinisherThreads(int threads) {
        _finisher.adjustThreads(threads);
    }

    /**
     * <p>Current send finisher queue depth.
     *
     * @return pending tasks count
     * @since 0.9.70+
     */
    public int getSendFinisherQueueSize() {
        return _finisher.getQueueSize();
    }

    /**
     * <p>Send finisher pool utilization as a ratio (0.0-1.0).
     * Returns NaN if pool not started.
     *
     * @return the send finisher utilization
     * @since 0.9.70+
     */
    public double getSendFinisherUtilization() {
        return _finisher.getUtilization();
    }

    /**
     * <p>Reader pool utilization as a ratio (0.0-1.0).
     * Returns NaN if not started.
     *
     * @return the reader utilization
     * @since 0.9.70+
     */
    public double getReaderUtilization() {
        return _reader.getUtilization();
    }

    /**
     * <p>Writer pool utilization as a ratio (0.0-1.0).
     * Returns NaN if not started.
     *
     * @return the writer utilization
     * @since 0.9.70+
     */
    public double getWriterUtilization() {
        return _writer.getUtilization();
    }
}

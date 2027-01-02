package net.i2p.router.transport;

/**
 * <p>Abstract base implementation for I2P transport protocols.
 * <p>
 * This class provides common functionality and default implementations
 * for transport protocols. It handles the boilerplate operations
 * that most transports need, allowing concrete implementations
 * to focus on protocol-specific logic.
 * <p>
 * <strong>Core Features:</strong>
 * <ul>
 *   <li>Peer connection management and state tracking</li>
 * <li>Message sending and receiving queues</li>
 * <li>Address management and validation</li>
 * <li>Event listener integration</li>
 * <li>Statistics collection and reporting</li>
 * <li>Clock skew monitoring and compensation</li>
 * <li>Reachability testing and status tracking</li>
 * </ul>
 * <p>
 * <strong>Extending Classes:</strong>
 * <ul>
 *   <li>NTCPTransport - Stream-based TCP with encryption</li>
 * <li>UDPTransport - Datagram-based with reliability</li>
 * <li>SSUTransport - Sessionless UDP for introductions</li>
 * </ul>
 * <p>
 * <strong>Thread Safety:</strong>
 * This implementation uses concurrent collections and proper
 * synchronization to handle multiple threads accessing
 * transport state simultaneously.
 */

import java.io.IOException;
import java.io.Serializable;
import java.io.Writer;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.i2np.DataMessage;
import net.i2p.data.i2np.DatabaseLookupMessage;
import net.i2p.data.i2np.DatabaseSearchReplyMessage;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.DeliveryStatusMessage;
import net.i2p.data.i2np.GarlicMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.OutboundTunnelBuildReplyMessage;
import net.i2p.data.i2np.ShortTunnelBuildMessage;
import net.i2p.data.i2np.TunnelBuildMessage;
import net.i2p.data.i2np.TunnelBuildReplyMessage;
import net.i2p.data.i2np.TunnelDataMessage;
import net.i2p.data.i2np.TunnelGatewayMessage;
import net.i2p.data.i2np.VariableTunnelBuildMessage;
import net.i2p.data.i2np.VariableTunnelBuildReplyMessage;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.Job;
import net.i2p.router.MessageSelector;
import net.i2p.router.OutNetMessage;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.util.PeerLogFormatter;
import net.i2p.stat.RateConstants;
import net.i2p.util.Addresses;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.LHMCache;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;
import net.i2p.util.Translate;

/**
 * <p>Defines a way to send a message to another peer and start listening for messages.
 *
 */
public abstract class TransportImpl implements Transport {
            /** <p>Timestamp labels for {@link #afterSend(OutNetMessage, boolean, boolean, long)}, constants so neither costs an allocation. */
    private static final String AFTER_SEND_SUCCESSFUL = "afterSend(successful)";
    /** <p>Name of the failed send callback. */
    private static final String AFTER_SEND_FAILED = "afterSend(failed)";

    /**
     * <p>Stat-name prefix for the per-kind expired-message counts, kept as a
     * constant so {@link #expiredQueueStatName(int)} cannot drift the five names
     * that have been in the stats file for years.
     */
    public static final String EXPIRED_STAT_PREFIX = "transport.expiredOnQueue";
    /**
     * <p>Stat-name prefix for the per-kind bytes the transport sent. The kind token
     * follows, so the family is {@code transport.sentBytes.build} and friends.
     * Public, along with the kind list, so the console reads the same names the
     * transport writes instead of keeping a second copy of them.
     */
    public static final String SENT_BYTES_PREFIX = "transport.sentBytes.";
    /**
     * <p>Stat-name prefix for the per-kind bytes the transport received.
     */
    public static final String RECEIVED_BYTES_PREFIX = "transport.receivedBytes.";
    /**
     * <p>Stat-name prefix for the per-kind bytes expired in the outbound queue.
     * The capitalised kind follows, matching {@link #expiredQueueStatName(int)}.
     */
    public static final String EXPIRED_BYTES_PREFIX = "transport.expiredBytesOnQueue";

    /** <p>Message kind token: a request to build a tunnel. */
    public static final String KIND_BUILD = "build";
    /** <p>Message kind token: the answer to a tunnel build request. */
    public static final String KIND_BUILD_REPLY = "buildReply";
    /** <p>Message kind token: payload, our own or someone else's traffic. */
    public static final String KIND_DATA = "data";
    /** <p>Message kind token: NetDb lookup, store or search reply. */
    public static final String KIND_NETDB = "netDb";
    /** <p>Message kind token: anything the classifier does not place. */
    public static final String KIND_OTHER = "other";
    /**
     * <p>Every kind token, in the order the bandwidth page lists them. The five
     * kinds are exhaustive by construction: {@link #messageKind(int)} returns one of
     * these for any type id, so the per-kind byte stats sum to the totals.
     */
    public static final String[] MESSAGE_KINDS = {KIND_DATA, KIND_BUILD, KIND_BUILD_REPLY, KIND_NETDB, KIND_OTHER};
    /** <p>Logger for the transport. */
    private final Log _log;
    /** <p>Listener notified of the transport events. */
    private TransportEventListener _listener;
    /** <p>The addresses currently published. */
    private final List<RouterAddress> _currentAddresses;
    /**
     * <p>IP of the current IPv4 address, or null.  Maintained by every mutation of
     * _currentAddresses so the per-packet "is this us?" check need not take that
     * list's monitor.  Cloned on read and on write, so no array escapes.
     *
     * @since 0.9.71+
     */
    private volatile byte[] _currentIPv4;
    /**
     * <p>Pool of the messages waiting to be sent, used by NTCP only,
     * see send() below.
     */
    private volatile PrioritySendPool _sendPool;
    /**
     * <p>The router context, which every subclass reads its configuration from.
     */
    protected final RouterContext _context;
            /** <p>Map from routerIdentHash to timestamp (Long) when the peer was last unreachable. */
    private final Map<Hash, Long>  _unreachableEntries;
    /** <p>Peers recently marked unreachable, by hash. */
    private final Map<Hash, Long> _wasUnreachableEntries;
    /** <p>The last peer checked for reachability, a one-entry cache. */
    private volatile Hash _lastReachablePeer;
    /** <p>Our local addresses, for loopback checks. */
    private final Set<InetAddress> _localAddresses;
    /** <p>Messages evicted from the pool last pass. */
    private volatile int _sendPoolEvictedLast;
    /** <p>Messages dropped from the pool last pass. */
    private volatile int _sendPoolDroppedLast;
    /** <p>When the pool statistics were last logged. */
    private long _lastSendPoolStatTime;
    /**
     * <p>Stat name this transport's own sent-byte sizes feed, e.g.
     * {@code ntcp.sentBytes}. Built once from {@link #getStyle()} because every
     * message the transport accounts goes through it.
     */
    private final String _sentBytesStat;
    /**
     * <p>Stat name this transport's own received-byte sizes feed, e.g.
     * {@code udp.receivedBytes}.
     */
    private final String _receivedBytesStat;

            /** <p>Global router ident -&gt; IP map. */
    private static final Map<Hash, byte[]> _IPMap;

    /** <p>Time a peer counts as unreachable. */
    private final long UNREACHABLE_PERIOD;
    /** <p>Time the unreachable mark is remembered. */
    private final long WAS_UNREACHABLE_PERIOD;
    /** <p>Timer clearing the unreachable entries. */
    private volatile CleanupUnreachable _cleanupJob;

/** <p>Advertised reachability value for a working IPv4 address. @since 0.9.50. */
    public static final String CAP_IPV4 = "4";
    /** <p>Advertised reachability value for a working IPv6 address. @since 0.9.50. */
    public static final String CAP_IPV6 = "6";
    /** <p>Advertised reachability value for both address families. @since 0.9.50. */
    public static final String CAP_IPV4_IPV6 = CAP_IPV4 + CAP_IPV6;

    /**
     * <p>Property recording the result of the last IPv6 firewall test.
     *
     * @since 0.9.44
     */
    protected static final String PROP_IPV6_FIREWALLED = "i2np.lastIPv6Firewalled";

    /**
     * <p>Property allowing a transport to lift its connection limit.
     *
     * @since 0.9.64+
     */
    protected static final String PROP_BOOST_CONNECTION_LIMITS = "i2np.boostConnectionLimits";

    /** <p>Rate stat periods for the transport statistics. */
    private static final long[] RATES = RateConstants.SHORT_TERM_RATES;

    static {
        long maxMemory = SystemVersion.getMaxMemory();
        long min = 512;
        long max = 8192;
        // 1024 nominal for 128 MB
        int size = (int) Math.max(min, Math.min(max, 1 + (maxMemory / (128*1024))));
        _IPMap = new LHMCache<>(size);
    }

            /** <p>50/100/150/250/450/550/700 for BW Tiers K/L/M/N/O/P/X. */
    private static final int MAX_CONNECTION_FACTOR = 100;
    /** <p>Messages the send pool holds, sized in the constructor. */
    private static volatile int SEND_POOL_CAPACITY = SystemVersion.isSlow() ? 64 : 128;

    /**
     * <p>Capacity of the NTCP send pool.
     *
     * @return the messages the pool holds
     * @since 0.9.70+
     */
    public static int getSendPoolCapacity() { return SEND_POOL_CAPACITY; }

    /**
     * <p>The send pool instance, for stat access.
     *
     * @return the pool, null if this is not NTCP
     * @since 0.9.70+
     */
    public PrioritySendPool getSendPool() { return _sendPool; }

    /**
     * <p>The NTCP send pool capacity (called by Tuner).
     * Resizes the pool on NTCP transports, draining old messages.
     * @param capacity the number of messages the pool should hold
     * @since 0.9.70+
     */
    public static void setSendPoolCapacity(int capacity) {
        SEND_POOL_CAPACITY = Math.max(sendPoolCapacityMin(),
                                      Math.min(sendPoolCapacityMax(), capacity));
    }

    /**
     * <p>The smallest capacity {@link #setSendPoolCapacity} accepts.
     *
     * @return half the platform default, in queued messages
     * @since 0.9.72+
     */
    public static int sendPoolCapacityMin() {
        return (SystemVersion.isSlow() ? 64 : 128) / 2;
    }

    /**
     * <p>The largest capacity {@link #setSendPoolCapacity} accepts.
     *
     * <p>Public because the auto-tuner declares a range for this pool and must not
     * propose a value the setter silently rewrites back — that reads as a param that
     * will not take effect.
     *
     * @return the core-scaled ceiling, in queued messages
     * @since 0.9.72+
     */
    public static int sendPoolCapacityMax() {
        int def = SystemVersion.isSlow() ? 64 : 128;
        // Scale max with cores: more connections = more queued sends
        // 4 cores → 2048, 8 cores → 4096, 16 cores → 8192
        return Math.max(def * 16, SystemVersion.getCores() * 512);
    }

    /**
     * <p>Initialize the new transport.
     *
     * @param context the router context supplying the log, statistics and comm system
     */
    public TransportImpl(RouterContext context) {
        _context = context;
        _log = _context.logManager().getLog(getClass());

        _context.statManager().createRequiredRateStat("transport.expiredOnQueueLifetime", "Time to process message expired in outbound queue (ms)", "Transport", RATES );
        _context.statManager().createRequiredRateStat("transport.expiredOnQueueCount", "Count of messages expired while queued", "Transport", RATES );
        _context.statManager().createRequiredRateStat("transport.expiredOnQueueBuild", "Tunnel build requests expired while queued", "Transport", RATES );
        _context.statManager().createRequiredRateStat("transport.expiredOnQueueBuildReply", "Tunnel build replies expired while queued", "Transport", RATES );
        _context.statManager().createRequiredRateStat("transport.expiredOnQueueData", "Payload messages expired while queued (Data, Garlic, Gateway)", "Transport", RATES );
        _context.statManager().createRequiredRateStat("transport.expiredOnQueueNetDb", "NetDb messages expired while queued (Lookup, Store, SearchReply)", "Transport", RATES );
        _context.statManager().createRequiredRateStat("transport.expiredOnQueueOther", "Other messages expired while queued", "Transport", RATES );
        _context.statManager().createRequiredRateStat("transport.messagesDelivered", "Count of messages successfully delivered", "Transport", RATES );
        _context.statManager().createRequiredRateStat("transport.sendMessageFailureLifetime", "Lifetime of failed sent messages", "Transport", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRequiredRateStat("transport.receiveMessageSize", "Size of received messages (bytes)", "Transport", RATES);
        _context.statManager().createRequiredRateStat("transport.sendMessageSize", "Size of sent messages (bytes)", "Transport", RATES);
        _context.statManager().createRequiredRateStat("transport.sendProcessingTime", "Time to process and send a message (ms)", "Transport", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        // The half of sendProcessingTime the job queue owns. sendProcessingTime
        // is the message's whole lifetime, creation to send completion, so it
        // charges the sender's runner shortage and the transport's own send
        // queue to the same number; this one is only the wait before a
        // transport took the message.
        _context.statManager().createRequiredRateStat("transport.preTransportDelay", "Time waiting for a transport to take a message (ms)", "Transport", RATES);
        _context.statManager().createRequiredRateStat("ntcp.sendPool.utilization", "Send pool size as fraction of capacity (pct)", "Transport", RATES);
        _context.statManager().createRequiredRateStat("transport.sendPool.full", "Send pool full events", "Transport", RATES);
        _context.statManager().createRequiredRateStat("transport.sendPool.evicted", "Send pool priority evictions", "Transport", RATES);
        _context.statManager().createRequiredRateStat("transport.sendPool.dropped", "Send pool drops (lower priority)", "Transport", RATES);

        // Where the bytes went, not just that they went. The two message-size stats
        // above are the totals; these are the same sizes filed by what the message
        // was for, and by which transport carried it, so the bandwidth page can say
        // how much of the total built tunnels, how much was payload, and how much
        // was NetDb work. Declared required so the page has a stat to read even on
        // a router that has not yet sent that kind of message.
        for (String kind : MESSAGE_KINDS) {
            _context.statManager().createRequiredRateStat(SENT_BYTES_PREFIX + kind,
                                                          "Size of sent messages of this kind (bytes)", "Transport", RATES);
            _context.statManager().createRequiredRateStat(RECEIVED_BYTES_PREFIX + kind,
                                                          "Size of received messages of this kind (bytes)", "Transport", RATES);
            _context.statManager().createRequiredRateStat(EXPIRED_BYTES_PREFIX + capitalizedKind(kind),
                                                          "Bytes of this kind expired while queued (bytes)", "Transport", RATES);
        }
        String stylePrefix = getStyle().toLowerCase(Locale.US);
        _sentBytesStat = stylePrefix + ".sentBytes";
        _receivedBytesStat = stylePrefix + ".receivedBytes";
        _context.statManager().createRequiredRateStat(_sentBytesStat,
                                                      "Size of messages this transport sent (bytes)", "Transport", RATES);
        _context.statManager().createRequiredRateStat(_receivedBytesStat,
                                                      "Size of messages this transport received (bytes)", "Transport", RATES);

        _currentAddresses = new ArrayList<>(3);
        if (getStyle().equals(Transport.STYLE_NTCP)) {_sendPool = new PrioritySendPool(SEND_POOL_CAPACITY);}
        else {_sendPool = null;}
        _unreachableEntries = new ConcurrentHashMap<>(32);
        _wasUnreachableEntries = new ConcurrentHashMap<>(32);
        _localAddresses = new ConcurrentHashSet<>(4);
        if (allowLocal()) {
            // don't ban for a long time in testnet, or else everybody is excluded by
            // ProfileOrganizer.selectPeersLocallyUnreachable() at startup for half an hour
            UNREACHABLE_PERIOD = 60*1000L;
            WAS_UNREACHABLE_PERIOD = 60*1000L;
        } else {
            UNREACHABLE_PERIOD = 5*60*1000L;
            WAS_UNREACHABLE_PERIOD = 5*60*1000L;
        }
        _cleanupJob = new CleanupUnreachable();
        _cleanupJob.schedule(2 * UNREACHABLE_PERIOD);
    }

    /**
     * <p>Resize the NTCP send pool if needed. Creates a new pool with the
     * current capacity and drains old messages into it.
     * @since 0.9.70+
     */
    public void resizeSendPool() {
        if (_sendPool == null) return;
        int newCap = SEND_POOL_CAPACITY;
        if (newCap == _sendPool.getCapacity()) return;
        if (newCap < _sendPool.getCapacity()) {
            _sendPool.setCapacity(newCap);
            return;
        }
        PrioritySendPool newPool = new PrioritySendPool(newCap);
        ArrayList<OutNetMessage> pending = new ArrayList<>();
        _sendPool.drainTo(pending);
        for (OutNetMessage msg : pending) {
            newPool.offer(msg);
        }
        _sendPool = newPool;
    }

    /**
     * <p>How many peers are we connected to?
     */
    public abstract int countPeers();

    /**
     * <p>How many peers are we currently connected to, that we have
     * sent a message to or received a message from in the last five minutes.
     * @return the number of such peers
     */
    public abstract int countActivePeers();

    /**
     * <p>Per-transport connection limit.
     *
     * @return the maximum concurrent peer connections for this transport,
     * 0 when the comm system is a test dummy
     */
    public int getMaxConnections() {
        if (_context.commSystem().isDummy()) {return 0;} // testing

        String style = getStyle();
        String maxProp;
        if (style.equals("SSU")) {maxProp = "i2np.udp.maxConnections";}
        else if (style.equals("NTCP")) {maxProp = "i2np.ntcp.maxConnections";}
        else {maxProp = "i2np." + style.toLowerCase(Locale.US) + ".maxConnections";} // shouldn't happen

        int def = MAX_CONNECTION_FACTOR;
        char bw = _context.router().getBandwidthClass();

        switch (bw) {
            case Router.CAPABILITY_BW12:
            case Router.CAPABILITY_BW32:
            case 'u': // unknown
                break;
            case Router.CAPABILITY_BW64:
                def *= 2;
                break;
            case Router.CAPABILITY_BW128:
                def *= 3;
                break;
            case Router.CAPABILITY_BW256:
                def *= 5;
                break;
            case Router.CAPABILITY_BW512:
                def *= 8;
                break;
            case Router.CAPABILITY_BW_UNLIMITED:
                def *= 10;
                break;
            default:
                break;
        }

        if (_context.netDb().floodfillEnabled() || _context.getBooleanProperty(PROP_BOOST_CONNECTION_LIMITS)) {
            def *= 2;
        }

        if (style.equals("SSU")) {
            def *= 3;
            if (def > 4000) {def = 4000;}
        } else if (style.equals("NTCP")) {
            def *= 3;
            if (def > 4000) {def = 4000;}
        }

        return _context.getProperty(maxProp, def);
    }

    /**
     * <p>The context this transport runs in.
     *
     * @return the context, never null
     * @since 0.9.70+
     */
    public RouterContext getContext() { return _context; }

    /**
     * <p>The transport max connections for the given context and style.
     *
     * @param ctx the router context to read the configuration from
     * @param style the transport style, e.g. "SSU" or "NTCP"
     * @return the transport max connections, 0 when the comm system is a test dummy
     */
    public static int getTransportMaxConnections(RouterContext ctx, String style) {
        if (ctx.commSystem().isDummy()) {return 0;} // testing

        String maxProp;
        if (style.equals("SSU")) {maxProp = "i2np.udp.maxConnections";}
        else if (style.equals("NTCP")) {maxProp = "i2np.ntcp.maxConnections";}
        else {maxProp = "i2np." + style.toLowerCase(Locale.US) + ".maxConnections";} // shouldn't happen

        int def = MAX_CONNECTION_FACTOR;
        char bw = ctx.router().getBandwidthClass();

        switch (bw) {
            case Router.CAPABILITY_BW12:
            case Router.CAPABILITY_BW32:
            case 'u': // unknown
                break;
            case Router.CAPABILITY_BW64:
                def *= 2;
                break;
            case Router.CAPABILITY_BW128:
                def *= 3;
                break;
            case Router.CAPABILITY_BW256:
                def *= 5;
                break;
            case Router.CAPABILITY_BW512:
                def *= 8;
                break;
            case Router.CAPABILITY_BW_UNLIMITED:
                def *= 10;
                break;
            default:
                break;
        }

        if (ctx.netDb().floodfillEnabled() || ctx.getBooleanProperty(PROP_BOOST_CONNECTION_LIMITS)) {
            def *= 2;
        }

        if (style.equals("SSU")) {
            def *= 3;
            if (def > 4000) {def = 4000;}
        } else if (style.equals("NTCP")) {
            def *= 3;
            if (def > 4000) {def = 4000;}
        }

        return ctx.getProperty(maxProp, def);
    }

    /** <p>Default share of our capacity we offer. */
    private static final int DEFAULT_CAPACITY_PCT = 90;

    /**
     * <p>Can we initiate or accept a connection to another peer, saving some margin.
     */
    public boolean haveCapacity() {
        return haveCapacity(DEFAULT_CAPACITY_PCT);
    }

    /**
     * <p>Whether we are under the given capacity level.
     *
     * @param pct are we under x% 0-100
     */
    public boolean haveCapacity(int pct) {
        return countPeers() < getMaxConnections() * pct / 100;
    }

    /**
     * <p>Peer clock skews on a transport.
     * List composed of Long, each element representing a peer skew in seconds.
     * Dummy version. Transports override it.
     * @return the clock skews
     */
    public List<Long> getClockSkews() {return Collections.emptyList();}

    /**
     * <p>Recent error messages from this transport.
     *
     * @return the messages, empty if there are none
     */
    public List<String> getMostRecentErrorMessages() {return Collections.emptyList();}

    /**
     * <p>Nonblocking call to pull the next outbound message
     * off the queue.
     * <p>
     * Only used by NTCP. SSU does not call.
     *
     * @return the next highest-priority message or null if none available
     */
    protected OutNetMessage getNextMessage() {
        OutNetMessage msg = _sendPool.poll();
        if (msg != null) {msg.beginSend();}
        return msg;
    }

    /**
     * <p>The transport is done sending this message.
     *
     * @param msg message in question
     * @param sendSuccessful true if the peer received it
     */
    protected void afterSend(OutNetMessage msg, boolean sendSuccessful) {
        afterSend(msg, sendSuccessful, true, 0);
    }

    /**
     * <p>The transport is done sending this message.
     *
     * @param msg message in question
     * @param sendSuccessful true if the peer received it
     * @param allowRequeue true if we should try other transports if available
     */
    protected void afterSend(OutNetMessage msg, boolean sendSuccessful, boolean allowRequeue) {
        afterSend(msg, sendSuccessful, allowRequeue, 0);
    }

    /**
     * <p>The transport is done sending this message.
     *
     * @param msg message in question
     * @param sendSuccessful true if the peer received it
     * @param msToSend how long it took to transfer the data to the peer
     */
    protected void afterSend(OutNetMessage msg, boolean sendSuccessful, long msToSend) {
        afterSend(msg, sendSuccessful, true, msToSend);
    }

    /**
     * <p>The transport is done sending this message.  This is the method that actually
     * does all of the cleanup - firing off jobs, requeueing, updating stats, etc.
     *
     * @param msg message in question
     * @param sendSuccessful true if the peer received it
     * @param allowRequeue true if we should try other transports if available
     * @param msToSend how long it took to transfer the data to the peer
     */
    protected void afterSend(OutNetMessage msg, boolean sendSuccessful, boolean allowRequeue, long msToSend) {
        if (msg.getTarget() == null) return; // early exit if no target

        final boolean debug = _log.shouldDebug();
        // The peer's hash only. Every row built here is about a send we made, so a
        // "from" hash would always be our own, and our own hash in a log readable
        // from the console is an anonymity leak.
        String peerHash = debug ? msg.getTarget().getIdentity().calculateHash().toShortBase64() : null;
        String style = getStyle();
        long now = _context.clock().now();

        // A constant rather than a concatenation: timestamp() ignores the label
        // unless the message is being timestamped, so building it per send is a
        // wasted allocation.
        msg.timestamp(sendSuccessful ? AFTER_SEND_SUCCESSFUL : AFTER_SEND_FAILED);

        if (!sendSuccessful) {
            int prev = msg.transportFailed(style);
            if (prev > 0) allowRequeue = false;
        }

        long lifetime = msg.getLifetime();
        long queueTime = msg.getTransportQueued() > 0 ? now - msg.getTransportQueued() : lifetime;
        // Resolved once, here, because three log sites and two stats want it. SSU
        // never calls beginSend() - getNextMessage() is NTCP-only - so for SSU the
        // send interval is genuinely unknown, and now - 0 is 56 years.
        long sendTime = sendDuration(msToSend, msg.getSendBegin(), now);
        // The >1500ms block above and the >3000ms block below both fired for the
        // same send, printing the size, type, MsgID and peer twice. The lifetime
        // block wins, so the first one is skipped when it is about to run.
        if (msToSend > 1500 && debug && lifetime <= 3000) {
            _log.debug("[" + style + "] Slow send -> " + (sendSuccessful ? "Succeeded" : "Failed")
                       + "\n* " + msg.getMessageSize() + " byte " + msg.getMessageType()
                       + " (MsgID " + msg.getMessageId() + ") to [" + peerHash
                       + "] took " + DataHelper.formatDuration(msToSend));
        }

        if (lifetime > 3000) {
            if (_log.shouldLog(Log.DEBUG)) {
                // String.format is ~10x a concatenation, and msg.toString() is a
                // multi-line dump repeating the size, type and MsgID printed here
                _log.debug("[" + style + "] Slow send -> " + (sendSuccessful ? "Succeeded" : "Failed")
                           + "\n* Lifetime: " + DataHelper.formatDuration(lifetime)
                           + durationClause("Time taken", sendTime)
                           + " * Queued: " + DataHelper.formatDuration(queueTime)
                           + "\n* " + msg.getMessageSize() + " byte " + msg.getMessageType()
                           + " (MsgID " + msg.getMessageId() + ") to [" + peerHash + "]");
            }
        } else if (debug) {
            _log.debug("[" + style + "] Send completed -> " + (sendSuccessful ? "Succeeded" : "Failed")
                       + "\n* " + msg.getMessageSize() + " byte " + msg.getMessageType()
                       + " (MsgID " + msg.getMessageId() + ") to [" + peerHash + "]");
        }

        if (sendSuccessful) {
            _context.statManager().addRateData("transport.messagesDelivered", 1);
            addJobIfPresent(msg.getOnSendJob());
            msg.discardData();
        } else {
            if (debug) {
                _log.debug("[" + style + "] Failed to send " + msg.getMessageType() +
                                   " to [" + peerHash + "] -> Queue time: " +
                                   DataHelper.formatDuration(queueTime));
            }
            if (msg.getExpiration() < now) {
                _context.statManager().addRateData("transport.expiredOnQueueLifetime", queueTime);
                _context.statManager().addRateData("transport.expiredOnQueueCount", 1);
                addExpiredQueueData(msg);
            }
            if (allowRequeue && ((msg.getExpiration() <= 0) || (msg.getExpiration() > now)) && (msg.getMessage() != null)) {
                msg.resetCreatedTime();
                _context.outNetMessagePool().add(msg);
            } else {
                if (debug) {
                    // Expiration 0 means "never expires", where an absolute date
                    // (the old new Date(...)) printed 1970 and an age would be absurd
                    long exp = msg.getExpiration();
                    _log.debug("[" + style + "] Failed to send the " + msg.getMessageType()
                               + " (MsgID " + msg.getMessageId() + ") to [" + peerHash + "] -> Out of time"
                               + "\n* " + (exp > 0 ? "Expired " + DataHelper.formatDuration(now - exp) + " ago"
                                                   : "No expiration, requeue not allowed"));
                }
                addJobIfPresent(msg.getOnFailedSendJob());
                unregisterAndDiscard(msg);
                return;
            }
        }

        long allTime = now - msg.getCreated();
        if (allTime > 5000 && debug) {
            // new Date(sendTime) was a duration formatted as a calendar date
            _log.debug(Log.packRow("[" + style + "] Slow send completed -> " +
                                   (sendSuccessful ? "Succeeded" : "Failed"),
                                   "From preparation to completion: " +
                                       DataHelper.formatDuration(allTime),
                                   durationSegment("Send", sendTime),
                                   "Failed transports: " + msg.getFailedTransports()));
        }
        if (allTime > 60000 && sendSuccessful && _log.shouldWarn()) {
            Hash to = msg.getTarget().getIdentity().calculateHash();
            String head = severeLatencyHead(allTime, to, _context.routerHash(), msg.getMessageType(),
                                            msg.getMessageId(), sendTime, queueTime);
            _log.warnThrottled(severeLatencyKey(to), head + outboundQueueClause(head, msg));
            _context.messageHistory().messageProcessingError(msg.getMessageId(), msg.getMessageType(),
                                                             "Took too long to send (" +
                                                             DataHelper.formatDuration(allTime) + ')');
        }

        if (sendSuccessful) {
            _context.statManager().addRateData("transport.sendProcessingTime", lifetime);
            // Recorded only when the split is known: a transport that never
            // stamped the handoff leaves queueTime equal to lifetime, and a
            // clock skew can make it larger than lifetime, so a recorded 0
            // would read as "no wait" on messages whose wait is simply
            // unmeasured.
            long handoff = handoffDelay(lifetime, queueTime);
            if (handoff >= 0) {
                _context.statManager().addRateData("transport.preTransportDelay", handoff);
            }
            // Recorded as 0, the documented "no duration" value, when the transport
            // never timed the send: a 56-year duration is bucketed far in the future
            // and drops out of every rate window, so the stat reads empty instead of
            // wrong only to whoever opens the graph.
            long knownSendTime = sendTime >= 0 ? sendTime : 0;
            int msgSize = msg.getMessageSize();
            _context.profileManager().messageSent(msg.getTarget().getIdentity().getHash(), style, knownSendTime, msgSize);
            _context.statManager().addRateData("transport.sendMessageSize", msgSize, knownSendTime);
            addKindBytes(true, msg.getMessageTypeId(), msgSize, knownSendTime);
        } else {
            _context.profileManager().messageFailed(msg.getTarget().getIdentity().getHash(), style);
            _context.statManager().addRateData("transport.sendMessageFailureLifetime", lifetime);
        }
    }

    /**
     * <p>The per-kind statistic a message that expired in the outbound queue feeds.
     * <p>The lifetime and count stats report that a few dozen messages a minute
     * die with most of their window unused, and nothing about which ones, while
     * the action differs by kind: an expired build request starves tunnel refill
     * and is a queue-priority problem, an expired build reply only delays a
     * stranger's tunnel, an expired payload is a stream the transports were
     * already too busy to carry, and an expired Lookup or Store says our own
     * NetDb work is losing the queue to transit traffic.
     *
     * @param typeId the I2NP message type id, 0 to 31
     * @return the stat name the message counts under, never null
     * @since 0.9.72+
     */
    static String expiredQueueStatName(int typeId) {
        return EXPIRED_STAT_PREFIX + capitalizedKind(messageKind(typeId));
    }

    /**
     * <p>The per-kind statistic holding the <b>bytes</b> of a message that expired
     * in the outbound queue, the same classifier as {@link #expiredQueueStatName(int)}
     * under a name carrying "Bytes".
     * <p>The counts alone cannot answer what an expired message cost: a 1 KB build
     * request and a 16 KB fragmented payload are one event each. The bytes are what
     * the bandwidth page reports as spent on traffic that never reached a peer.
     *
     * @param typeId the I2NP message type id, 0 to 31
     * @return the stat name the message's size feeds, never null
     * @since 0.9.72+
     */
    static String expiredBytesStatName(int typeId) {
        return EXPIRED_BYTES_PREFIX + capitalizedKind(messageKind(typeId));
    }

    /**
     * <p>What a message was for, as one of the five {@link #MESSAGE_KINDS} tokens.
     * <p>The transport carries the bytes; it does not know who asked for them. What
     * it does know is the message type, and the type is enough to say whether the
     * bytes built a tunnel, answered a build, carried a payload, did NetDb work, or
     * were something else. That is the split the bandwidth page needs, and it is the
     * same split the expired-queue stats already use, so both read one classifier.
     * <p>All fourteen wire types this router speaks are placed, so
     * {@link #KIND_OTHER} holds only a type from a newer build. The tunnel data
     * block is the bulk of what a transit hop carries and counts as payload; the
     * delivery status message is the acknowledgement and test-reply path of that
     * same carriage, so it counts with it rather than as its own kind.
     *
     * @param typeId the I2NP message type id, 0 to 31
     * @return the kind token, never null; an unrecognised type is
     *         {@link #KIND_OTHER}
     * @since 0.9.72+
     */
    static String messageKind(int typeId) {
        switch (typeId) {
            case TunnelBuildMessage.MESSAGE_TYPE:
            case VariableTunnelBuildMessage.MESSAGE_TYPE:
            case ShortTunnelBuildMessage.MESSAGE_TYPE:
                return KIND_BUILD;
            case TunnelBuildReplyMessage.MESSAGE_TYPE:
            case VariableTunnelBuildReplyMessage.MESSAGE_TYPE:
            case OutboundTunnelBuildReplyMessage.MESSAGE_TYPE:
                return KIND_BUILD_REPLY;
            case DataMessage.MESSAGE_TYPE:
            case GarlicMessage.MESSAGE_TYPE:
            case TunnelGatewayMessage.MESSAGE_TYPE:
            case TunnelDataMessage.MESSAGE_TYPE:
            case DeliveryStatusMessage.MESSAGE_TYPE:
                return KIND_DATA;
            case DatabaseLookupMessage.MESSAGE_TYPE:
            case DatabaseStoreMessage.MESSAGE_TYPE:
            case DatabaseSearchReplyMessage.MESSAGE_TYPE:
                return KIND_NETDB;
            default:
                return KIND_OTHER;
        }
    }

    /**
     * <p>The kind token with its first letter raised, for the stat names that have
     * always carried the kind that way ({@code transport.expiredOnQueueBuildReply}).
     *
     * @param kind one of the {@link #MESSAGE_KINDS} tokens
     * @return the same token with a capital first letter
     * @since 0.9.72+
     */
    public static String capitalizedKind(String kind) {
        return Character.toUpperCase(kind.charAt(0)) + kind.substring(1);
    }

    /**
     * <p>Record the size of one message under its kind, and under its transport.
     * <p>Called from the same two places that record {@code transport.sendMessageSize}
     * and {@code transport.receiveMessageSize}, with the same size and the same event
     * duration, so the five kinds of each direction sum to the total the router has
     * always reported. Nothing here is an estimate: it is the same byte count the
     * total stat carries, filed under one more label.
     *
     * @param sent true for a message the transport handed to a peer, false for one
     *             it took from a peer
     * @param typeId the I2NP message type id
     * @param size the message size in bytes
     * @param eventTime the send or receive duration in ms, the same value the total
     *                  stat is given, so both stats' windows line up
     */
    private void addKindBytes(boolean sent, int typeId, int size, long eventTime) {
        String kind = messageKind(typeId);
        _context.statManager().addRateData((sent ? SENT_BYTES_PREFIX : RECEIVED_BYTES_PREFIX) + kind,
                                          size, eventTime);
        _context.statManager().addRateData(sent ? _sentBytesStat : _receivedBytesStat, size, eventTime);
    }

    /**
     * <p>Count an expired message under its kind as well as in the totals, and
     * record its size beside the count. The count says a build request died in the
     * queue; the size says how much of the send budget was spent on messages that
     * never reached a peer, which is what the bandwidth page reports as wasted
     * bandwidth.
     *
     * @param msg the message that ran out of time in the outbound queue
     */
    private void addExpiredQueueData(OutNetMessage msg) {
        int typeId = msg.getMessageTypeId();
        _context.statManager().addRateData(expiredQueueStatName(typeId), 1);
        _context.statManager().addRateData(expiredBytesStatName(typeId), msg.getMessageSize());
    }

    /**
     * <p>How long the transport itself spent handing the message to the peer.
     *
     * <p>NTCP passes the interval it measured. SSU passes nothing and never calls
     * {@link OutNetMessage#beginSend()}, because the only caller of that method,
     * {@link #getNextMessage()}, is NTCP-only. Subtracting an unset start time from
     * now is what this closes: the answer is the epoch, which renders as 56 years
     * in a log line and, handed to a rate stat as the event duration, is bucketed
     * so far ahead that the sample never appears in any window.
     *
     * @param msToSend the duration the transport reported, or 0 if it reported none
     * @param sendBegin when the transport began the send, or 0 if it never recorded one
     * @param now the current time from the router clock, in ms
     * @return the send interval in ms, or -1 when no transport measured one
     * @since 0.9.72+
     */
    static long sendDuration(long msToSend, long sendBegin, long now) {
        if (msToSend > 0) {
            return msToSend;
        }
        return sendBegin > 0 ? now - sendBegin : -1;
    }

    /**
     * <p>How long a message waited before a transport took it, as opposed to how
     * long it then sat on that transport's queue.
     *
     * <p>{@code transport.sendProcessingTime} records the whole lifetime —
     * creation to send completion — so it charges a runner shortage in the job
     * queue and a full transport send queue to one number, and a controller
     * reading it cannot tell which of the two it is answering. Subtracting the
     * transport's queue time leaves the part the job queue is responsible for:
     * the sending job waiting for a runner, and the outbound queue build.
     *
     * @param lifetime the message's age at send completion, in ms
     * @param queueTime how long the message has sat on a transport's queue, in
     *                  ms; {@code lifetime} when no transport stamped the
     *                  handoff, which is how the caller marks it unknown
     * @return the wait before the handoff, in ms, or -1 when the split cannot be
     *         made — no handoff stamp, or a clock skew that put the queue time
     *         past the lifetime
     * @since 0.9.72+
     */
    static long handoffDelay(long lifetime, long queueTime) {
        return queueTime >= 0 && queueTime < lifetime ? lifetime - queueTime : -1;
    }

    /**
     * <p>A {@code " * label: duration"} log segment, empty when the duration is
     * unknown, so a measurement that was never taken is left off the line instead
     * of being printed as an absurd one.
     *
     * @param label the segment key, in the house prose form
     * @param duration the interval in ms, or -1 when unknown
     * @return the segment to concatenate, never null
     * @since 0.9.72+
     */
    static String durationClause(String label, long duration) {
        return duration >= 0 ? " * " + durationSegment(label, duration) : "";
    }

    /**
     * <p>The same measurement as {@link #durationClause}, as a {@link Log#packRow}
     * segment: no leading separator, and null when there is no duration to name,
     * which the packer skips.
     *
     * @param label the segment key, in the house prose form
     * @param duration the interval in ms, or -1 when unknown
     * @return the segment, or null when the measurement was never taken
     * @since 0.9.72+
     */
    static String durationSegment(String label, long duration) {
        return duration >= 0 ? label + ": " + DataHelper.formatDuration(duration) : null;
    }

    /**
     * <p>The transport's own outbound queue, as log segments, for a subclass that
     * holds packets before the wire.
     * <p>The base transport has no such queue: an {@link OutNetMessage} waits in
     * the router's send pool, and that wait is on the line as {@code Queued}
     * whenever the pool accounts for less than 90% of the total. SSU adds two
     * waits below it - the per-peer message queue,
     * and the per-endpoint packet queue - and a backlog in either delays transit
     * traffic, so the severe-latency line has to say which of them it found.
     * <p>The message is passed because the two queues are not global: the one that
     * holds this message belongs to the peer it is going to. Sampling only the
     * endpoint-wide queue after the send has already completed reports an empty
     * queue for a message that waited a minute elsewhere - measured on a live
     * router, 79 severe-latency lines and not one of them carried the clause.
     * <p>The line built so far is passed so the segments can be joined inline when
     * they fit and wrapped only when they do not.
     *
     * @param head the log line as built so far
     * @param msg the message whose send is being reported
     * @return {@code " * key: value"} segments, inline or on a continuation line,
     *         or an empty string when nothing of this transport's own is queued
     *         for that message
     * @since 0.9.72+
     */
    protected String outboundQueueClause(String head, OutNetMessage msg) {
        return "";
    }

    /**
     * <p>The wait in the router's send pool, only when it is not simply the whole
     * send again.
     * <p>The line already opens with the creation-to-completion duration, and on a
     * live router every one of 62 severe-latency records printed the same value
     * twice - 80s total, 80s queued - because the send pool holds the message for
     * essentially all of that time. A repeated number is a line spent twice, so it
     * is dropped unless the pool accounts for less than 90% of the wait, in which
     * case the difference is the finding.
     *
     * @param allTime the creation-to-completion duration, in ms
     * @param queueTime the part of that spent waiting in the send pool, in ms
     * @return the segment to concatenate, or an empty string when it repeats
     *         the total
     * @since 0.9.72+
     */
    static String queueWaitClause(long allTime, long queueTime) {
        return queueTime < allTime * 0.9 ? " * Queued: " + DataHelper.formatDuration(queueTime) : "";
    }

    /**
     * <p>The throttle key for one peer's severe-latency lines.
     * <p>Keyed per peer rather than globally: the collapsed count the suppressor
     * prints is then that peer's own, which is the per-peer stall attribution the
     * transport has nowhere else - {@code transport.expiredOnQueue*} is a single
     * router-wide number with no peer in it. A peer that stalls once is a
     * curiosity; a peer whose line repeats with a growing suppression count is the
     * finding. Keys are capped and evicted by the suppressor, and an evicted key
     * simply starts reporting again.
     *
     * @param peer the ident hash of the peer the send went to
     * @return the key to pass to the {@code Log.warnThrottled} method
     * @since 0.9.72+
     */
    static String severeLatencyKey(Hash peer) {
        return "severe-send-latency-" + peer.toShortBase64();
    }

    /**
     * <p>The first two lines of the severe-send-latency report.
     * <p>It names the peer the message was going to. A live router logged 476 of
     * these in five hours and not one of them said who the slow peer was, so the
     * reader could see that sends stalled and nothing about where; the peer is the
     * only part of the finding they can act on. Our own hash stands in as
     * {@code [Us]} like everywhere else in the tunnel and transport logs.
     *
     * @param allTime the creation-to-completion duration, in ms
     * @param peer the ident hash of the peer the message went to
     * @param us this router's own ident hash, to keep our own hash out of the line
     * @param type the message type name, as the message reports it
     * @param msgId the I2NP message id
     * @param sendTime how long the transfer itself took, in ms, or -1 when the
     *                 transport never timed it
     * @param queueTime the part of allTime spent in the transport's outbound
     *                  queue, in ms
     * @return the message, with the peer named on the second line
     * @since 0.9.72+
     */
    static String severeLatencyHead(long allTime, Hash peer, Hash us, String type, long msgId,
                                    long sendTime, long queueTime) {
        return "Severe send latency -> " + DataHelper.formatDuration(allTime) +
               " from creation to completion" +
               "\n* To: " + PeerLogFormatter.routerHashTag(peer, us) +
               " * Type: " + type + " * MsgID: " + msgId +
               durationClause("Send", sendTime) + queueWaitClause(allTime, queueTime);
    }

    /**
     * <p>Renders one transport's outbound packet queue for the log.
     * <p>An empty queue is not a finding, so it contributes nothing: the depth
     * and the delay are only worth a reader's eye when packets are actually
     * waiting. The delay is the wait of the packet next onto the wire, the
     * figure CoDel controls on, and it carries its unit from the house
     * formatter, because a bare count of seconds is a number to interpret.
     *
     * @param packets packets waiting now
     * @param delayMs how long the packet next onto the wire has waited, in ms
     * @return the segments to concatenate, never null
     * @since 0.9.72+
     */
    protected static String queueClause(int packets, long delayMs) {
        if (packets <= 0) {return "";}
        return " * Sender queue: " + packets + " packets * Queue delay: " +
               DataHelper.formatDuration(delayMs);
    }

    /**
     * <p>Renders one peer's outbound message queue for the log.
     * <p>Like the sender queue, an empty queue contributes nothing. The wait is
     * the age of the oldest message already being sent to that peer, which is the
     * figure the peer's own backoff and retransmit decisions are keyed on; it is
     * left off when it is not known, because the transport caches it from its
     * last build pass and a message still waiting to start has no age there.
     *
     * @param messages messages queued for that peer now
     * @param oldestMs how long the oldest message in flight has waited, in ms,
     *                 0 when the transport has no sample
     * @return the segments to concatenate, never null
     * @since 0.9.72+
     */
    protected static String peerQueueClause(int messages, long oldestMs) {
        if (messages <= 0) {return "";}
        return " * Peer queue: " + messages + " messages" +
               (oldestMs > 0 ? " * Peer wait: " + DataHelper.formatDuration(oldestMs) : "");
    }

    /**
     * <p>Joins a transport's queue segments to the line built so far, wrapping them
     * onto a continuation line only when the joined line would run past the log
     * column.
     * <p>One row is the goal: the queue segments are the same kind of measurement
     * as the ones the line already carries, and a continuation holding a single
     * {@code Peer queue: 61 messages} spends a line for six words. Nothing queued
     * adds nothing.
     *
     * @param head the line as built so far - the join is measured against its
     *             last line
     * @param clauses the {@code " * key: value"} segments from the queue builders
     * @return the segments inline, or on a continuation line when the joined
     *         line would run past the log column; empty when nothing is queued
     * @since 0.9.72+
     */
    protected static String queueReport(String head, String clauses) {
        if (clauses.isEmpty()) {return "";}
        int lastLine = head.lastIndexOf('\n');
        int width = (lastLine < 0 ? head.length() : head.length() - lastLine - 1) + clauses.length();
        return width <= LOG_LINE_LIMIT ? clauses : "\n* " + clauses.substring(3);
    }

    /** <p>The width an emitted log line is kept to. */
    static final int LOG_LINE_LIMIT = 100;

    /**
     * <p>Runs the job if the context has a job queue.
     *
     * @param job the job to run
     */
    private void addJobIfPresent(Job job) {
        if (job != null) {
            _context.jobQueue().addJob(job);
        }
    }

    /**
     * <p>Drops a message from the send queue.
     *
     * @param msg the message to discard
     */
    private void unregisterAndDiscard(OutNetMessage msg) {
        MessageSelector selector = msg.getReplySelector();
        if (selector != null) {
            _context.messageRegistry().unregisterPending(msg);
        }
        msg.discardData();
    }

    /**
     * <p>Asynchronously send the message as requested in the message and, if the
     * send is successful, queue up any msg.getOnSendJob job, and register it
     * with the OutboundMessageRegistry (if it has a reply selector).  If the
     * send fails, queue up any msg.getOnFailedSendJob
     * <p>
     * Only used by NTCP. SSU overrides.
     * <p>
     * Non-blocking: uses priority eviction when the pool is full.
     * Higher-priority messages (client data) evict lower-priority (transit).
     *
     */
    public void send(OutNetMessage msg) {
        if (msg.getTarget() == null) {
            if (_log.shouldError()) {
                _log.error("Message enqueued with no target -> Dropping it * Message: " + msg);
            }
            return;
        }
        msg.setTransportQueued(_context.clock().now());
        if (!_sendPool.offer(msg)) {
            _context.statManager().addRateData("transport.sendPool.full", 1);
            afterSend(msg, false);
            return;
        }
        // Emit priority eviction/drop deltas every 60s
        long now = _context.clock().now();
        if (now - _lastSendPoolStatTime >= 60_000) {
            int evictedDelta = _sendPool.getEvictedCount() - _sendPoolEvictedLast;
            int droppedDelta = _sendPool.getDroppedCount() - _sendPoolDroppedLast;
            if (evictedDelta > 0) {
                _context.statManager().addRateData("transport.sendPool.evicted", evictedDelta);
            }
            if (droppedDelta > 0) {
                _context.statManager().addRateData("transport.sendPool.dropped", droppedDelta);
            }
            _sendPoolEvictedLast = _sendPool.getEvictedCount();
            _sendPoolDroppedLast = _sendPool.getDroppedCount();
            _lastSendPoolStatTime = now;
        }
        int cap = SEND_POOL_CAPACITY;
        if (cap > 0) {
            int pct = (_sendPool.size() * 100) / cap;
            _context.statManager().addRateData("ntcp.sendPool.utilization", pct, _sendPool.size());
        }
        outboundMessageReady();
    }

    /**
     * <p>This message is called whenever a new message is added to the send pool,
     * and it should not block
     * <p>
     * Only used by NTCP. SSU throws UOE.
     */
    protected abstract void outboundMessageReady();

    /**
     * <p>Message received from the I2NPMessageReader - send it to the listener.
     *
     * @param inMsg non-null
     * @param remoteIdent may be null
     * @param remoteIdentHash may be null, calculated from remoteIdent if null
     * @param msToReceive milliseconds the read took, for the debug log
     * @param bytesReceived how many bytes of the message arrived, for the debug log
     */
    public void messageReceived(I2NPMessage inMsg, RouterIdentity remoteIdent, Hash remoteIdentHash, long msToReceive, int bytesReceived) {
        int level = Log.DEBUG;
        if (_log.shouldLog(level)) {
            StringBuilder buf = new StringBuilder(128);
            buf.append("Received ").append(inMsg.getClass().getSimpleName()).append(" from ");
            if (remoteIdentHash != null) {buf.append('[').append(remoteIdentHash.toShortBase64()).append(']');}
            else if (remoteIdent != null) {buf.append('[').append(remoteIdent.getHash().toShortBase64()).append(']');}
            else {buf.append("an unidentified peer");}
            buf.append(" -> MsgID: ").append(inMsg.getUniqueId())
               .append(" * Size: ").append(bytesReceived).append(" bytes")
               .append(" * Read time: ").append(msToReceive).append("ms");
            _log.log(level, buf.toString());
        }

        if (remoteIdent != null) {remoteIdentHash = remoteIdent.getHash();}
        if (remoteIdentHash != null) {
            _context.profileManager().messageReceived(remoteIdentHash, getStyle(), msToReceive, bytesReceived);
            _context.statManager().addRateData("transport.receiveMessageSize", bytesReceived, msToReceive);
            addKindBytes(false, inMsg.getType(), bytesReceived, msToReceive);
        }

        if (_listener != null) {_listener.messageReceived(inMsg, remoteIdent, remoteIdentHash);}
        else if (_log.shouldError()) {
            _log.error("[" + getStyle() + "] Null listener -> Message dropped");
        }
    }

            /** <p>Do we increase the advertised cost when approaching conn limits? */
    protected static final boolean ADJUST_COST = true;
            /** <p>Adjustment factor for congestion cost. */
    protected static final int CONGESTION_COST_ADJUSTMENT = 1;

    /**
     * <p>What addresses are we currently listening to?
     * Replaces {@link #getCurrentAddress}.
     * @return a copy of all addresses, non-null
     * @since IPv6
     */
    public List<RouterAddress> getCurrentAddresses() {
        synchronized(_currentAddresses) {
            return new ArrayList<>(_currentAddresses);
        }
    }

    /**
     * <p>What address are we currently listening to?
     * Replaces getCurrentAddress()
     * <p>
     * Note: An address without a host is considered IPv4.
     *
     * @param ipv6 true for IPv6 only; false for IPv4 only
     * @return first matching address or null
     * @since IPv6
     */
    public RouterAddress getCurrentAddress(boolean ipv6) {
        synchronized(_currentAddresses) {
            for (RouterAddress ra : _currentAddresses) {
                if (ipv6 == TransportUtil.isIPv6(ra)) {return ra;}
            }
        }
        return null;
    }

    /**
     * <p>Recompute the cached IPv4 address. Must be called with _currentAddresses
     * held, after every change to the list, so that
     * {@link #isCurrentIPv4(byte[])} tracks exactly what getCurrentAddress(false)
     * would return. Clones the IP so later mutation of the RouterAddress cannot
     * be seen through the cache.
     */
    private void refreshCurrentIPv4() {
        byte[] ip = null;
        for (RouterAddress ra : _currentAddresses) {
            if (!TransportUtil.isIPv6(ra)) {
                byte[] addrIP = ra.getIP();
                if (addrIP != null) {ip = addrIP.clone();}
                break;
            }
        }
        _currentIPv4 = ip;
    }

    /**
     * <p>Is the given IP the current external IPv4 address?
     * <p>
     * Equivalent to comparing against {@link #getCurrentAddress(boolean)}
     * with ipv6 false, but without taking the address-list monitor. For the
     * hot inbound path (per-packet "did this come from us?" check).
     *
     * @param ip the IP to test, may be null
     * @return true if we currently have an IPv4 address equal to ip
     * @since 0.9.71+
     */
    public boolean isCurrentIPv4(byte[] ip) {
        byte[] current = _currentIPv4;
        return current != null && DataHelper.eq(current, ip);
    }

    /**
     * <p>IP of the current IPv4 address, from the cache maintained by the address
     * mutators. Does not take the address-list monitor.
     *
     * @return a copy of the IP, or null if we have no IPv4 address
     * @since 0.9.71+
     */
    protected byte[] getCurrentIPv4() {
        byte[] current = _currentIPv4;
        return (current != null ? current.clone() : null);
    }

    /**
     * <p>Do we have any current address?
     * @return whether current address is present
     * @since IPv6
     */
    public boolean hasCurrentAddress() {
        synchronized(_currentAddresses) {return !_currentAddresses.isEmpty();}
    }

    /**
     * <p>Ask the transport to update its address based on current information and return it
     * Transports should override.
     * @return a copy of all addresses, non-null
     * @since 0.7.12
     */
    public List<RouterAddress> updateAddress() {
        synchronized(_currentAddresses) {return new ArrayList<>(_currentAddresses);}
    }

    /**
     * <p>Replace any existing addresses for the current transport
     * with the same IP length (4 or 16) with the given one.
     * Note: Does not currently allow multiple addresses of the same length.
     * Calls listener.transportAddressChanged()
     * To remove all IPv4 or IPv6 addresses, use removeAddress(boolean).
     *
     * @param address null to remove all
     */
    protected void replaceAddress(RouterAddress address) {
        boolean isIPv6;
        if (address != null) {
            isIPv6 = TransportUtil.isIPv6(address);
            if (_log.shouldWarn()) {
                _log.warn("Replacing IPv" + (isIPv6 ? '6' : '4') + " address -> " + addressSegments(address));
            }
        } else {isIPv6 = false;}
        int sz;
        synchronized(_currentAddresses) {
            if (address == null) {
                _currentAddresses.clear();
                sz = 0;
            } else {
                for (Iterator<RouterAddress> iter = _currentAddresses.iterator(); iter.hasNext(); ) {
                    RouterAddress ra = iter.next();
                    if (isIPv6 == TransportUtil.isIPv6(ra)) {iter.remove();}
                }
                _currentAddresses.add(address);
                sz = _currentAddresses.size();
            }
            refreshCurrentIPv4();
        }
        if (_log.shouldInfo()) {
             _log.info(getStyle() + " now has " + sz + (sz == 1 ? " address" : " addresses"));
        }
        if (_listener != null) {_listener.transportAddressChanged();}
    }

    /**
     * <p>The address's host, port and advertised options as log segments, for the
     * rows that report a transport's address being replaced or removed. The first
     * segment carries no separator: the caller's arrow points at it, so the line
     * reads "Replacing IPv4 address -> 192.0.2.1:12345 * Cost: 14" rather than
     * ending on a dangling arrow with no words after it.
     * <p>{@link RouterAddress#toString()} is not usable here: it leads with the
     * transport's own style, which the row already names, and it renders a
     * missing host as a bare colon - the measured rows read
     * {@code Replacing IPv4 address with NTCP2: : * Cost: 14}, where the empty
     * host is the whole finding and nothing on the line said so.
     *
     * @param address the address being advertised, non-null
     * @return the first segment then {@code " * key: value"} segments, never null
     * @since 0.9.72+
     */
    static String addressSegments(RouterAddress address) {
        StringBuilder buf = new StringBuilder(96);
        Object host = address.getOption("host");
        Object port = address.getOption("port");
        if (host != null) {
            buf.append(host);
            if (port != null) {buf.append(':').append(port);}
        } else {
            buf.append("No host in the address");
        }
        for (Map.Entry<Object, Object> e : address.getOptionsMap().entrySet()) {
            String key = (String) e.getKey();
            if ("host".equals(key) || "port".equals(key) || "i".equals(key) || "s".equals(key) ||
                "v".equals(key) || "caps".equals(key) || "pq".equals(key)) {
                continue;
            }
            buf.append(" * ").append(addressOptionKey(key)).append(": ").append(e.getValue());
        }
        buf.append(" * Cost: ").append(address.getCost());
        return buf.toString();
    }

    /**
     * <p>An address option's wire key as a log segment key.
     * <p>The wire keys are lowercase because they travel in a properties map; a log
     * row writes a protocol abbreviation in its own case, and the measured row read
     * {@code * mtu: 1280} beside a {@code * Cost:} segment written by this method
     * itself. A key with no abbreviation of its own is left exactly as the wire
     * spells it, so the row stays searchable against the address's own options.
     *
     * @param key the option key as the address stores it, non-null
     * @return the key as the row writes it, never null
     * @since 0.9.72+
     */
    static String addressOptionKey(String key) {
        if ("mtu".equals(key)) {
            return "MTU";
        }
        if ("ipv6".equals(key)) {
            return "IPv6";
        }
        return key;
    }

    /**
     * <p>An address reported by a source, for the rows that say an external
     * address was seen or removed.
     * <p>A null IP here is not an error - it means the source reported a port
     * change only, or that IPv4 went away - but {@code Addresses.toString()}
     * renders it as {@code null:12345}, which reads as a broken address. An IPv4
     * value is written bare, so the console links it to the netdb page; an IPv6
     * host keeps its brackets, the only form that separates the address from the
     * port.
     *
     * @param ip the address reported, null when the source named no address
     * @param port the port reported, 0 when unknown
     * @return the words for the address, never null
     * @since 0.9.72+
     */
    public static String reportedAddress(byte[] ip, int port) {
        return ip != null ? Addresses.toString(ip, port) : "No address, port only";
    }

    /**
     * <p>The row for an external address a source has just told this transport about.
     * <p>The two transports wrote this sentence themselves, and it read
     * {@code Received address No address, port only from config} - the word "address"
     * twice, with the finding ("there is no host in this") buried in the middle of it.
     * A port-only report is a different event from an address report: it means a port
     * changed or one family went away, and the row has to say which it received rather
     * than put the word "address" in front of a value that has none.
     * <p>No arrow: the sentence is the finding and the value after the colon is what it
     * is about, not a second measurement.
     *
     * @param source the reporter, as {@code AddressSource.display()} renders it
     * @param ip the address reported, null when the source named no address
     * @param port the port reported, 0 when unknown
     * @return the row, never null
     * @since 0.9.72+
     */
    protected static String receivedAddressRow(String source, byte[] ip, int port) {
        if (ip != null) {
            return "Received an external address from " + source + ": " +
                   Addresses.toString(ip, port);
        }
        if (port > 0) {
            return "Received a port with no address from " + source + ": " + port;
        }
        return "Received an address with no host or port from " + source;
    }

    /**
     * <p>Remove only this address.
     * Calls listener.transportAddressChanged().
     * To remove all IPv4 or IPv6 addresses, use removeAddress(boolean).
     * To remove all IPv4 and IPv6 addresses, use replaceAddress(null).
     *
     * @param address the address to remove from the transport's advertised list
     * @since 0.9.20
     */
    protected void removeAddress(RouterAddress address) {
        if (_log.shouldWarn()) {_log.warn("Removing the address -> " + addressSegments(address));}
        boolean changed;
        int sz;
        synchronized(_currentAddresses) {
            changed = _currentAddresses.remove(address);
            sz = _currentAddresses.size();
            refreshCurrentIPv4();
        }
        if (changed) {
            if (_log.shouldInfo())
                _log.info(getStyle() + " now has " + sz +
                          (sz == 1 ? " address" : " addresses"));
            if (_listener != null) {_listener.transportAddressChanged();}
        } else if (_log.shouldWarn()) {_log.warn("No addresses removed for " + getStyle());}
    }

    /**
     * <p>Remove all existing addresses with the specified IP length (4 or 16).
     * Calls listener.transportAddressChanged().
     * To remove all IPv4 and IPv6 addresses, use replaceAddress(null).
     *
     * @param ipv6 true to remove all IPv6 addresses, false to remove all IPv4 addresses
     * @since 0.9.20
     */
    protected void removeAddress(boolean ipv6) {
        if (_log.shouldWarn()) {_log.warn("Removing our transport addresses -> " + (ipv6 ? "IPv6 addresses" : "IPv4 addresses"));}
        boolean changed = false;
        int sz;
        synchronized(_currentAddresses) {
            for (Iterator<RouterAddress> iter = _currentAddresses.iterator(); iter.hasNext(); ) {
                RouterAddress ra = iter.next();
                if (ipv6 == TransportUtil.isIPv6(ra)) {
                    iter.remove();
                    changed = true;
                }
            }
            sz = _currentAddresses.size();
            refreshCurrentIPv4();
        }
        if (changed) {
            if (_log.shouldInfo())
                _log.info(getStyle() + " now has " + sz +
                          (sz == 1 ? " address" : " addresses"));
            if (_listener != null) {_listener.transportAddressChanged();}
        } else if (_log.shouldWarn()) {_log.warn("No addresses removed for " + getStyle());}
    }

    /**
     * <p>Save a local address we were notified about before we started.
     *
     * @param address the local address we were notified about
     * @since IPv6
     */
    protected void saveLocalAddress(InetAddress address) {
        _localAddresses.add(address);
    }

    /**
     * <p>Return and then clear all saved local addresses.
     *
     * @return the saved local addresses
     * @since IPv6
     */
    protected Collection<InetAddress> getSavedLocalAddresses() {
        List<InetAddress> rv = new ArrayList<>(_localAddresses);
        _localAddresses.clear();
        return rv;
    }

    /**
     * <p>All available addresses we can use, shuffled and then sorted by cost/preference.
     * Lowest cost (most preferred) first.
     * @param target the RouterInfo whose addresses are wanted
     * @return non-null, possibly empty
     * @since IPv6, public since 0.9.50, was protected
     */
    public List<RouterAddress> getTargetAddresses(RouterInfo target) {
        List<RouterAddress> rv;
        String alt = getAltStyle();
        if (alt != null)
            rv = target.getTargetAddresses(getStyle(), alt);
        else
            rv = target.getTargetAddresses(getStyle());
        if (rv.size() > 1) {
            // Shuffle so everybody doesn't use the first one
            Collections.shuffle(rv, _context.random());
            TransportUtil.IPv6Config config = getIPv6Config();
            int adj;
            switch (config) {
                  case IPV6_DISABLED:
                    adj = 10; break;

                  case IPV6_NOT_PREFERRED:
                    adj = 1; break;

                  default:
                  case IPV6_ENABLED:
                  case IPV6_FORCE_ON:
                    adj = 0; break;

                  case IPV6_PREFERRED:
                    adj = -1; break;

                  case IPV6_ONLY:
                    adj = -10; break;
            }
            Collections.sort(rv, new AddrComparator(adj));
        }
        return rv;
    }

    /**
     * <p>Compare based on published cost, adjusting for our IPv6 preference.
     * Lowest cost (most preferred) first.
     * @since IPv6
     */
    private static class AddrComparator implements Comparator<RouterAddress>, Serializable {
        /** <p>Cost adjustment for the IPv6 preference. */
        private final int adj;
        /**
         * <p>Sort addresses by published cost, biased by the configured IPv6
         * preference.
         *
         * @param ipv6Adjustment cost added to every IPv6 address
         */
        public AddrComparator(int ipv6Adjustment) {adj = ipv6Adjustment;}
        /**
         * <p>Compare router addresses for sort order.
         */
        public int compare(RouterAddress l, RouterAddress r) {
            int lc = l.getCost();
            int rc = r.getCost();
            byte[] lip = l.getIP();
            byte[] rip = r.getIP();
            if (lip == null) {lc += 20;}
            else if (lip.length == 16) {lc += adj;}
            if (rip == null) {rc += 20;}
            else if (rip.length == 16) {rc += adj;}
            if (lc > rc) {return 1;}
            if (lc < rc) {return -1;}
            return 0;
        }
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
     * This can be called before startListening() to set an initial address,
     * or after the transport is running.
     *
     * @param source defined in Transport.java
     * @param ip typ. IPv4 or IPv6 non-local; may be null to indicate IPv4 failure or port info only
     * @param port 0 for unknown or unchanged
     */
    public abstract void externalAddressReceived(AddressSource source, byte[] ip, int port);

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
     * <p>
     * This implementation does nothing. Transports should override if they want notification.
     *
     * @param source defined in Transport.java
     * @since 0.9.20
     */
    public void externalAddressRemoved(AddressSource source, boolean ipv6) { /* no-op */ }

    /**
     * <p>Notify a transport of the results of trying to forward a port.
     * <p>
     * This implementation does nothing. Transports should override if they want notification.
     *
     * @param ip may be null
     * @param port the internal port
     * @param externalPort the external port, which for now should always be the same as
     *                     the internal port if the forwarding was successful.
     */
    public void forwardPortStatus(byte[] ip, int port, int externalPort, boolean success, String reason) { /* no-op */ }

    /**
     * <p>What INTERNAL port would the transport like to have forwarded by UPnP.
     * This can't be passed via getCurrentAddress(), as we have to open the port
     * before we can publish the address, and that's the external port anyway.
     *
     * @return port or -1 for none or 0 for any
     */
    public int getRequestedPort() {return -1;}

            /** <p>Who to notify on message availability. */
    public void setListener(TransportEventListener listener) {_listener = listener;}
    /**
     * <p>Make this stuff pretty.
     *
     * @param out the writer to render to
     * @throws IOException if writing fails
     */
    public void renderStatusHTML(Writer out) throws IOException { /* no-op */ }
    /**
     * <p>Render the transport status HTML to the given writer.
     */
    public void renderStatusHTML(Writer out, String urlBase, int sortFlags) throws IOException {renderStatusHTML(out);}

    /**
     * <p>Previously returned short, now enum as of 0.9.20.
     * @return the reachability status
     */
    public abstract Status getReachabilityStatus();

    /**
     * <p>This returns true if the force-firewalled setting is configured, false otherwise.
     *
     * @return whether i pv4 firewalled
     * @since 0.9.20, public since 0.9.30
     */
    public boolean isIPv4Firewalled() {
        return TransportUtil.isIPv4Firewalled(_context);
    }

    /**
     * <p>This returns true if the force-firewalled setting is configured, false otherwise.
     *
     * @return whether IPv6 firewalled
     * @since 0.9.27, public since 0.9.30
     */
    public boolean isIPv6Firewalled() {
        return TransportUtil.isIPv6Firewalled(_context);
    }

    /**
     * <p>Whether the given peer is backlogged.
     *
     * @return false; this base class has no notion of backlogs
     */
    public boolean isBacklogged(Hash peer) {return false;}
    /**
     * <p>Whether the given peer is established.
     * @return false; only a real transport reports established sessions
     */
    public boolean isEstablished(Hash peer) {return false;}

    /**
     * <p>Whether this transport closed a session to the peer for idleness recently.
     *
     * <p>A peer whose session we closed ourselves is not a peer that went away: it
     * is one we declined to keep talking to. Callers use the distinction to
     * attribute a later loss of connectivity, where guessing is worse than not
     * knowing, so the default is a false rather than an approximation.
     *
     * @param peer the peer to ask about
     * @param withinMs how far back counts as recent; non-positive means nothing
     *                 is recent
     * @return true when this transport closed a session to the peer that recently
     * @since 0.9.71+
     */
    public boolean wasFailsafeClosed(Hash peer, long withinMs) {return false;}

    /**
     * <p>Check if a connection attempt is in progress for the given peer.
     * Default returns false.  NTCP2 and SSU2 transports that have an async
     * handshake phase should override to report in-progress connections.
     *
     * @param peer hash of the peer to check
     * @return true if a connection attempt is in progress but not yet established
     * @since 0.9.62
     */
    public boolean isConnecting(Hash peer) { return false; }

    /**
     * <p>Tell the transport that we may disconnect from this peer.
     * This is advisory only.
     *
     * @since 0.9.24
     */
    public void mayDisconnect(Hash peer) { /* no-op */ }

    /**
     * <p>Whether the given peer is unreachable.
     * @return true if the peer is in the unreachable cache and was not the
     *         last peer reached, false if it is reachable
     */
    public boolean isUnreachable(Hash peer) {
        if (peer == _lastReachablePeer) {return false;}
        boolean rv;
        Long when = _unreachableEntries.get(peer);
        if ((rv = when != null)) {
            long now = _context.clock().now();
            rv = when.longValue() + UNREACHABLE_PERIOD >= now;
            if (!rv) {
                _lastReachablePeer = peer;
                _unreachableEntries.remove(peer);
            }
        } else {_lastReachablePeer = peer;}
        return rv;
    }

    /**
     * <p>Called when we can't reach a peer.
     *
     * @param peer the router hash that did not answer
     */
    public void markUnreachable(Hash peer) {
        Status status = _context.commSystem().getStatus();
        if (status == Status.DISCONNECTED || status == Status.HOSED) {return;}
        Long now = Long.valueOf(_context.clock().now());
        _unreachableEntries.put(peer, now); // This isn't very useful since it is cleared when they contact us
        if (peer == _lastReachablePeer) {_lastReachablePeer = null;}
        markWasUnreachable(peer, true); // This is not cleared when they contact us
    }

    /**
     * <p>Called when we establish a peer connection (outbound or inbound).
     *
     * @param peer the router hash that just connected
     * @param isInbound true if we accepted the connection, false if we dialled out
     */
    public void markReachable(Hash peer, boolean isInbound) {
        /**
         * <p>The legacy treatment for the peer has been to unban them because if any transport
         * can reach them, then we shouldn't banlist them. But, we really shouldn't be here
         * if they're HARD banned.
         * <p>
         * Maintain the legacy treatment, but check to see if they were even HARD banned in
         * the first place (we've been unbanning everybody who reaches here, whether they're
         * banned or not), then mark it with an warning-level log entry.
         */
        if (_context.banlist().isBanlistedForever(peer)) {
            if (_log.shouldWarn()) {
                _log.warn("Unbanning [" + peer.toShortBase64() + "] -> Peer is now reachable");
            }
            _context.banlist().unbanlistRouter(peer);
        }
        _unreachableEntries.remove(peer);
        // Clear the persistent flag on contact regardless of direction. It used to be
        // cleared only for outbound peers, so a peer that reconnected inbound stayed
        // flagged "was unreachable" for the full WAS_UNREACHABLE_PERIOD. That flag is
        // what TransportManager escalates on when deciding "Unreachable on any
        // transport", so a peer that had demonstrably come back could still be
        // punished for it. Reaching us is the evidence that matters, whichever way
        // the connection was initiated.
        markWasUnreachable(peer, false);
    }

    /** <p>Timer clearing the unreachable entries. */
    private class CleanupUnreachable extends SimpleTimer2.TimedEvent {
        /**
         * <p>Start the recurring cleanup of stale unreachable entries.
         */
        public CleanupUnreachable() { super(_context.simpleTimer2()); }
        /**
         * <p>Run the scheduled cleanup of stale unreachable entries.
         */
        public void timeReached() {
            if (_cleanupJob == null)
                return;
            long now = _context.clock().now();
            long limit = now - UNREACHABLE_PERIOD;
            for (Iterator<Long> iter = _unreachableEntries.values().iterator(); iter.hasNext(); ) {
                Long when = iter.next();
                if (when.longValue() < limit)
                    iter.remove();
            }
            limit = now - WAS_UNREACHABLE_PERIOD;
            for (Iterator<Long> iter = _wasUnreachableEntries.values().iterator(); iter.hasNext(); ) {
                Long when = iter.next();
                if (when.longValue() < limit)
                    iter.remove();
            }
            schedule(UNREACHABLE_PERIOD / 2);
        }
    }

    /**
     * <p>Cancel the unreachable-entry cleanup, if one is scheduled.
     *
     * @since 0.9.70+
     */
    public void stopCleanupJob() {
        if (_cleanupJob != null) {
            _cleanupJob.cancel();
            _cleanupJob = null;
        }
    }

    /**
     * <p>Was the peer unreachable (outbound only) the last time we tried it?
     * This is NOT reset if the peer contacts us.
     */
    public boolean wasUnreachable(Hash peer) {
        Long when = _wasUnreachableEntries.get(peer);
        if (when != null) {
            long now = _context.clock().now();
            if (when.longValue() + WAS_UNREACHABLE_PERIOD < now) {
                _wasUnreachableEntries.remove(peer);
                return false;
            } else {return true;}
        }
        return false;
    }

    /**
     * <p>Maintain the WasUnreachable list.
     *
     * @param peer the peer to add or remove
     * @param yes true to add the peer to the list, false to remove it
     */
    private void markWasUnreachable(Hash peer, boolean yes) {
        if (yes) {
            Long now = Long.valueOf(_context.clock().now());
            _wasUnreachableEntries.put(peer, now);
            if (_log.shouldDebug()) {
                _log.debug("[" + this.getStyle() + "] -> Adding [" + peer.toShortBase64() + "] to the unreachable list");
            }
        } else {_wasUnreachableEntries.remove(peer);}
    }

    /**
     * <p>Are we allowed to connect to local addresses?
     *
     * @return true if {@code i2np.allowLocal} is set, false otherwise
     * @since 0.9.28 moved from UDPTransport
     */
    public boolean allowLocal() {return _context.getBooleanProperty("i2np.allowLocal");}

    /**
     * <p>IP of the peer from the last connection (in or out, any transport).
     *
     * @param peer the router hash the address was last seen for
     * @param ip IPv4 or IPv6, non-null
     */
    public void setIP(Hash peer, byte[] ip) {
        byte[] old;
        synchronized (_IPMap) {old = _IPMap.put(peer, ip);}
        if (!DataHelper.eq(old, ip)) {_context.commSystem().queueLookup(ip);}
    }

    /**
     * <p>IP of the peer from the last connection (in or out, any transport).
     *
     * @param peer the router hash to look the IP up for
     * @return IPv4 or IPv6 or null
     */
    public static byte[] getIP(Hash peer) {
        synchronized (_IPMap) {return _IPMap.get(peer);}
    }

    /**
     * <p>Format an IP byte array (4 or 16 bytes) as host:port, for logging.
     * <p>An IPv6 host keeps its brackets: with a port appended it is the only
     * unambiguous form, since the address carries its own colons, and the
     * console's own renderers write it the same way.
     *
     * @param ip 4 or 16 byte address, may be null
     * @param port port number, may be 0
     * @return "host:port" or "[host]:port", "UNKNOWN" for null or other lengths
     * @since 0.9.70
     */
    public static String formatIPPort(byte[] ip, int port) {
        String host = formatIP(ip);
        if (host == null) {return "UNKNOWN";}
        if (ip.length == 16) {return '[' + host + "]:" + port;}
        return host + ':' + port;
    }

    /**
     * <p>Format an IP byte array (4 or 16 bytes) as a host string with no port on
     * it, for logging. An IPv6 host is written unbracketed - the brackets are
     * only there to separate an address from a port, and there is no port here.
     *
     * @param ip 4 or 16 byte address, may be null
     * @return the address, or null for null or another length
     * @since 0.9.72+
     */
    static String formatIP(byte[] ip) {
        if (ip == null) {return null;}
        if (ip.length == 4) {
            return (ip[0] & 0xff) + "." + (ip[1] & 0xff) + "." + (ip[2] & 0xff) + "." + (ip[3] & 0xff);
        }
        if (ip.length == 16) {
            StringBuilder sb = new StringBuilder(40);
            for (int i = 0; i < 16; i += 2) {
                if (i > 0) {sb.append(':');}
                sb.append(Integer.toHexString(((ip[i] & 0xff) << 8) | (ip[i + 1] & 0xff)));
            }
            return sb.toString();
        }
        return null;
    }

    /**
     * <p>Best IP:port for a router, for ban logging: the direct connection
     * IP from the transport layer, else a compatible address, else any
     * announced address that carries a literal IP. Each source is tried on its
     * own, so one that fails does not hide an address another one holds.
     * <p>The port comes from the announced address that carries this IP, and the
     * address is written without one when no announced address does. The direct
     * connection cache holds an address only, and this used to append that
     * missing port as {@code :0} - 28,205 of the 29,775 IPv4 rows in one
     * router's ban log, every one of them a port the router never reported, in a
     * field the format documents as the peer's address and port.
     *
     * @param router may be null
     * @return "host:port", "host" when no port is known for the address, or
     *         "UNKNOWN"
     * @since 0.9.70
     */
    public static String getRouterIPPort(RouterInfo router) {
        if (router == null) {return "UNKNOWN";}
        // Each source is tried on its own, so a failure in one does not lose the
        // address another one holds. The compatible-IP step reads the router
        // context and the transport configuration; when it throws, the announced
        // addresses still answer, and returning UNKNOWN there threw away an
        // address the RouterInfo carried.
        try {
            byte[] direct = getIP(router.getHash());
            if (direct != null) {return formatIPPortOrBare(direct, announcedPort(router, direct));}
        } catch (Exception e) {
            // No cached address for this hash; fall through
        }
        try {
            byte[] ip = CommSystemFacadeImpl.getCompatibleIP(router);
            if (ip != null) {return formatIPPortOrBare(ip, announcedPort(router, ip));}
        } catch (Exception e) {
            // No compatible address could be chosen; fall through
        }
        return formatAnnouncedIPPort(router);
    }

    /**
     * <p>Format an address for the ban record: with its port when one is known for
     * it, bare when it is not. A bare address is a real gap in the record; a
     * fabricated port is a value a reader cannot tell from a real one.
     *
     * @param ip 4 or 16 byte address, may be null
     * @param port the port for this address, or anything at or below zero when
     *             unknown
     * @return "host:port", "[host]:port", "host" or "UNKNOWN"
     * @since 0.9.72+
     */
    static String formatIPPortOrBare(byte[] ip, int port) {
        String host = formatIP(ip);
        if (host == null) {return "UNKNOWN";}
        if (port <= 0) {return host;}
        if (ip.length == 16) {return '[' + host + "]:" + port;}
        return host + ':' + port;
    }

    /**
     * <p>The port a router announced for an address it also announced, or for an
     * address we only saw it at.
     * <p>The transports cache the address a peer connected from without its port,
     * so the port has to come from the RouterInfo: the announced address with
     * this exact IP carries it. An address we talked to that the peer does not
     * announce has no port we can report - its own listening port is not
     * necessarily the one on that address, and pairing the two would be a guess.
     *
     * @param router the router whose addresses are scanned, non-null
     * @param ip the address to find a port for, may be null
     * @return the announced port above zero, or -1 when no announced address
     *         carries this IP with a port
     * @since 0.9.72+
     */
    static int announcedPort(RouterInfo router, byte[] ip) {
        if (ip == null) {return -1;}
        for (RouterAddress addr : router.getAddresses()) {
            if (addr == null) {continue;}
            byte[] announced = addr.getIP();
            if (announced != null && Arrays.equals(announced, ip)) {
                int port = addr.getPort();
                if (port > 0) {return port;}
            }
        }
        return -1;
    }

    /**
     * <p>The first announced address carrying a literal IP, formatted for logging.
     * A peer picks its own host string, and a RouterAddress may hold a DNS name
     * rather than an address. Naming a banned peer by a name it chose itself
     * puts an unverified string in the ban log and passes it to the country and
     * ASN lookups, which would then resolve a peer-supplied name over DNS.
     *
     * @param router the router whose addresses are scanned, non-null
     * @return "host:port" or "[host]:port", or "UNKNOWN" when every address is
     *         a host name or carries no host at all
     * @since 0.9.72+
     */
    static String formatAnnouncedIPPort(RouterInfo router) {
        for (RouterAddress addr : router.getAddresses()) {
            if (addr == null) {continue;}
            String host = addr.getHost();
            if (host == null || !Addresses.isIPAddress(host)) {continue;}
            int port = addr.getPort();
            if (port <= 0) {return host;}
            if (host.indexOf(':') >= 0) {return '[' + host + "]:" + port;}
            return host + ':' + port;
        }
        return "UNKNOWN";
    }

    /**
     * <p>An alternate supported style, or null.
     * @return null, override to add support
     * @since 0.9.35
     */
    public String getAltStyle() {return null;}

    /**
     * <p>Drop the cached router-hash to IP mapping, so the next lookup reads it
     * again from the network database.
     *
     * @since 0.9.3
     */
    static void clearCaches() {
        synchronized(_IPMap) {_IPMap.clear();}
    }

    /**
     * <p>The IPv6 configuration for this transport.
     * @return the IPv6 config
     * @since IPv6, public since 0.9.30
     */
    public TransportUtil.IPv6Config getIPv6Config() {
        return TransportUtil.getIPv6Config(_context, getStyle());
    }

    /**
     * <p>Allows IPv6 only if the transport is configured for it.
     * Caller must check if we actually have a public IPv6 address.
     * @param addr non-null
     * @return whether publicly routable
     */
    protected boolean isPubliclyRoutable(byte[] addr) {
        TransportUtil.IPv6Config cfg = getIPv6Config();
        return TransportUtil.isPubliclyRoutable(addr,
                                                cfg != TransportUtil.IPv6Config.IPV6_ONLY,
                                                cfg != TransportUtil.IPv6Config.IPV6_DISABLED);
    }

    /** <p>Bundle holding the translated console strings. */
    private static final String BUNDLE_NAME = "net.i2p.router.web.messages";

    /**
     * <p>Looks the string up in the web messages bundle, returning s itself if
     * there is no translation.
     * @param s the string to be translated
     * @return the translated string, or s itself when there is no translation
     * @since 0.9.8 moved from transports
     */
    protected String _t(String s) {return Translate.getString(s, _context, BUNDLE_NAME);}

    /**
     * <p>Translate and substitute one parameter.
     * @param s the string to be translated, containing {0}
     * @param o the parameter, not translated itself
     * @return the translated string with {0} replaced by o
     * @since 0.9.8 moved from transports
     */
    protected String _t(String s, Object o) {return Translate.getString(s, o, _context, BUNDLE_NAME);}

    /**
     * <p>Translate, choosing between the singular and the plural form.
     * @param s the singular string, may contain {0} for the count
     * @param p the plural string, may contain {0} for the count
     * @param n the count, used to choose between s and p
     * @return the translated string for that count
     * @since 0.9.8
     */
    protected String ngettext(String s, String p, int n) {return Translate.getString(n, s, p, _context, BUNDLE_NAME);}
}

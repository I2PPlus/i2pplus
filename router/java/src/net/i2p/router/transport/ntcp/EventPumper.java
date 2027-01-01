package net.i2p.router.transport.ntcp;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.BufferOverflowException;
import java.nio.channels.AlreadyConnectedException;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.ConnectionPendingException;
import java.nio.channels.NoConnectionPendingException;
import java.nio.channels.NotYetConnectedException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.UnresolvedAddressException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.i2p.I2PAppContext;
import net.i2p.data.DataHelper;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterAddress;
import net.i2p.data.router.RouterIdentity;
import net.i2p.router.CommSystemFacade.Status;
import net.i2p.router.RouterContext;
import net.i2p.router.transport.FIFOBandwidthLimiter;
import net.i2p.router.tunnel.pool.TunnelPoolManager;
import net.i2p.router.BanLogger;
import net.i2p.stat.Rate;
import net.i2p.stat.RateConstants;
import net.i2p.stat.RateStat;
import net.i2p.stat.StatManager;
import net.i2p.util.Addresses;
import net.i2p.util.ConcurrentHashSet;
import net.i2p.util.I2PThread;
import net.i2p.util.Log;
import net.i2p.util.ObjectCounter;
import net.i2p.util.RandomSource;
import net.i2p.util.SystemVersion;
import net.i2p.util.TryCache;

/**
 * <p>The main NTCP NIO event loop thread responsible for high-throughput, low-latency
 * handling of inbound and outbound NTCP connections using non-blocking I/O.
 * <p>This class is optimized for minimal overhead and maximum event dispatch efficiency.
 * All hot paths (e.g., {@link #processRead}, {@link #processWrite}, {@link #runDelayedEvents})
 * avoid synchronization, allocations, and unnecessary syscalls.
 * <p>Key performance characteristics:
 * <ul>
 * <li>Fixed 200ms selector timeout for consistent latency</li>
 * <li>Immediate {@code wakeup()} on pending I/O</li>
 * <li>Duplicate-free write request tracking via {@code ConcurrentHashSet}</li>
 * <li>Spin detection: yields briefly when select() returns repeatedly without blocking</li>
 * <li>Failsafe iteration every 2 seconds to clean stale connections</li>
 * <li>Efficient buffer pooling with bounded size</li>
 * </ul>
 */
class EventPumper implements Runnable {

    /**
     * <p>Name of the single pumper thread. The Tuner attributes CPU time to
     * transport stages by matching live thread names against this stem, so the
     * name here and the Tuner's stage table are one fact, not two that can
     * drift.
     *
     * @since 0.9.72+
     */
    static final String THREAD_NAME_PREFIX = "NTCPPumper";

    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the pumper thread. */
    private final Log _log;
    /** <p>False once the pumper has been asked to stop. */
    private volatile boolean _alive;
    /** <p>The selector watching all NTCP channels. */
    private Selector _selector;
    /** <p>Connections waiting for the selector to watch writes. */
    private final Set<NTCPConnection> _wantsWrite = new ConcurrentHashSet<>(32);
    /**
     * <p>The following 3 are unbounded and lockless for performance in {@link #runDelayedEvents()}.
     */
    private final Queue<NTCPConnection> _wantsRead = new ConcurrentLinkedQueue<>();
    /** <p>Server channels waiting for selector registration. */
    private final Queue<ServerSocketChannel> _wantsRegister = new ConcurrentLinkedQueue<>();
    /** <p>Outbound connections waiting for selector registration. */
    private final Queue<NTCPConnection> _wantsConRegister = new ConcurrentLinkedQueue<>();
    /** <p>The transport this pumper serves. */
    private final NTCPTransport _transport;
    /** <p>Recent connection attempts from blocked IPs. */
    private final ObjectCounter<String> _blockedIPs;
    /** <p>Recent inbound handshake decryption failures by IP. */
    private final ObjectCounter<String> _failedInboundEncryption;
    /** <p>When idle write interest is next expired. */
    private long _expireIdleWriteTime;
    /** <p>Tracks consecutive select() calls that returned immediately (tight loop guard). */
    private int _consecutiveFastSelects;
    /** <p>After this many consecutive immediate select returns, yield briefly. */
    private static final int MAX_CONSECUTIVE_FAST_SELECTS = 100;
    /** <p>Whether TCP_NODELAY is set on connections. */
    private final boolean _nodelay;

    /** <p>When an outbound connection to a peer was last attempted. */
    private final Map<Hash, Long> _failedOutboundAttempts = new ConcurrentHashMap<>();
    /** <p>Failed outbound attempts per peer, for backoff. */
    private final Map<Hash, Integer> _failedOutboundCount = new ConcurrentHashMap<>();
    /** <p>A failed peer is retried no sooner than 500 ms. */
    private static final long MIN_RETRY_INTERVAL = 500;
    /** <p>Longest interval between pumper restart tries. */
    private static final int MAX_RETRY_INTERVAL = 5 * 60 * 1000; // 5 minutes
    /** <p>Multiplier applied to the retry wait per failure. */
    private static final float RETRY_BACKOFF_FACTOR = 1.5f;
    /** <p>Max consecutive failures before giving up on a peer entirely (until map clearance). */
    private static final int MAX_OUTBOUND_RETRY_COUNT = 3;
    /** <p>When the retry maps were last pruned. */
    private long _lastRetryMapClear = System.currentTimeMillis();
    /** <p>The retry maps are pruned every 5 minutes. */
    private static final long RETRY_MAP_CLEAR_INTERVAL = 5 * 60 * 1000L; // 5 minutes
    /** <p>Max entries before clearing retry maps to prevent unbounded growth under DoS. */
    private static final int MAX_RETRY_MAP_SIZE = 1024;

    /**
     * <p>How often the inbound rate snapshot is refreshed, one second.
     * The snapshot is lock-free, so the accept path does not grab the
     * global rate monitor during a flood.
     */
    private static final long INBOUND_RATE_REFRESH_MS = 1000;
    /** <p>When the inbound rate snapshot was taken. */
    private volatile long _inboundSnapshotAt;
    /** <p>Inbound connections in the current rate period. */
    private volatile int _inboundCurrentCount;
    /** <p>Inbound connections in the previous rate period. */
    private volatile int _inboundLastCount;
    /** <p>When the current rate period began. */
    private volatile long _inboundPeriodStart;

    /**
     * <p>This probably doesn't need to be bigger than the largest typical
     * message, which is a 5-slot VTBM (~2700 bytes).
     * The occasional larger message can use multiple buffers.
     */
    private static final int BUF_SIZE = 8 * 1024;

    /** <p>Creates byte buffers for the read buffer cache. */
    private static class BufferFactory implements TryCache.ObjectFactory<ByteBuffer> {
        /**
         * <p>Factory for the pooled read buffers.
         */
        private BufferFactory() {}

        /**
         * <p>Create a new heap buffer of BUF_SIZE.
         */
        @Override
        public ByteBuffer newInstance() {
            return ByteBuffer.allocate(BUF_SIZE);
        }
    }

    /**
     * <p>Every few seconds, iterate across all ntcp connections just to make sure
     * we have their interestOps set properly (and to expire any looong idle cons).
     * As the number of connections grows, we should try to make this happen
     * less frequently (or not at all), but while the connection count is small,
     * the time to iterate across them to check a few flags shouldn't be a problem.
     * True if the runtime is slow enough to throttle the failsafe iteration.
     */
    private static final boolean IS_SLOW = SystemVersion.isSlow();
    /** <p>How often the failsafe pass runs, tunable. */
    private static volatile long _failsafeIterationFreq = 2 * 1000L;
    /** <p>Fastest allowed failsafe interval. */
    private static final long MIN_FAILSAFE_FREQ = 2 * 1000L;
    /** <p>Slowest allowed failsafe interval. */
    private static final long MAX_FAILSAFE_FREQ = 30 * 1000L;
    /**
     * <p>Max idle loop iterations per second before the pumper sleeps to cap CPU.
     * This is the real governor for idle busy-spin: the selector timeout alone
     * is defeated by wakeup() storms, so we enforce a minimum idle iteration
     * time (1e9 / this) instead of the old fixed 25ms-per-2048-loops failsafe.
     */
    private static volatile int _maxIdleLps = 1000;
    /** <p>Lowest max idle loop setting. */
    private static final int MIN_MAX_IDLE_LPS = 1;
    /** <p>Highest max idle loop setting. */
    private static final int MAX_MAX_IDLE_LPS = 5000;
    /**
     * <p>The base idle selector delay this build ships with — 100ms on a slow
     * system, 5ms otherwise. Named so the setter's bound and the Tuner's band for
     * {@code SELECTOR_LOOP_DELAY} can both be shown to hold it: a band that stops
     * below the value the pumper starts from cannot restore its own default, and
     * the Tuner's revert-to-default and heal paths land on a number the transport
     * never runs with.
     */
    static final long DEFAULT_SELECTOR_LOOP_DELAY = IS_SLOW ? 100 : 5;
    /** <p>Max delay the idle-spin controller raises to on its own — must stay low for client responsiveness. */
    private static final long SELECTOR_MAX_DELAY = 20;
    /**
     * <p>Highest base idle delay the transport accepts — the idle-spin cap, or the
     * shipped slow-system default where that is larger, so
     * {@link #setSelectorLoopDelay(long)} can hold what the pumper starts with.
     *
     * @since 0.9.72+
     */
    static final long SELECTOR_BASE_DELAY_CEILING = Math.max(SELECTOR_MAX_DELAY, DEFAULT_SELECTOR_LOOP_DELAY);
    /** <p>Delay between selector passes when idle. */
    private static volatile long _selectorLoopDelay = DEFAULT_SELECTOR_LOOP_DELAY;
    /** <p>Selector delay in effect right now. */
    private static volatile long _currentDelay = _selectorLoopDelay;
    /** <p>Blocked-IP statistics are logged every 43 minutes. */
    private static final long BLOCKED_IP_FREQ = 43 * 60 * 1000L;
    /**
     * <p>Every idle connection the failsafe pass closed, whatever the peer was for us.
     * Registered by {@link NTCPTransport#registerStats}.
     *
     * @since 0.9.72+
     */
    static final String STAT_FAILSAFE_CLOSES = "ntcp.failsafeCloses";
    /**
     * <p>The share of those closes that ended the session to a peer carrying one of our
     * own tunnels - the closes that take a tunnel with them. Registered by
     * {@link NTCPTransport#registerStats}.
     *
     * @since 0.9.72+
     */
    static final String STAT_FAILSAFE_CLOSES_OUR_HOP = "ntcp.failsafeClosesOurHop";
    /**
     * <p>The idle closes this pass declined to make because the peer carries one of our
     * tunnels and a connection slot was free. Registered by
     * {@link NTCPTransport#registerStats}.
     *
     * @since 0.9.72+
     */
    static final String STAT_FAILSAFE_CLOSES_HELD = "ntcp.failsafeClosesHeld";
    /** <p>Tunnel test now disabled, but this should be long enough to allow an active tunnel to get started. */
    private static final long MIN_EXPIRE_IDLE_TIME = 120 * 1000L;
    /** <p>Longest a connection may stay idle before being closed. */
    private static final long MAX_EXPIRE_IDLE_TIME = 11 * 60 * 1000L;
    /** <p>A disconnect notice gets a 10 second grace period. */
    private static final long MAY_DISCON_TIMEOUT = 10 * 1000L;
    /** <p>The router info is re-stored every 29 minutes. */
    private static final long RI_STORE_INTERVAL = 29 * 60 * 1000L;

    /**
     * <p>Whether to disable Nagle on every NTCP2 socket we accept or dial.
     * Default true, and the only setting that has ever shipped: an I2P frame is
     * a full-mtu write in almost every case, so Nagle's wait to coalesce a
     * second frame only adds delay to the next one.
     *
     * @see java.net.SocketOptions#TCP_NODELAY
     */
    private static final String PROP_NODELAY = "i2np.ntcp.nodelay";
    /** <p>Lowest minimum buffer count. */
    private static final int MIN_MINB = SystemVersion.isSlow() ? 4 : 8;
    /** <p>Highest minimum buffer count. */
    private static final int MAX_MINB = SystemVersion.isSlow() ? 12 : Math.max(16, SystemVersion.getCores());
    /** <p>Fewest buffers the pumper uses. */
    private static final int MIN_BUFS;
    static {
        long maxMemory = SystemVersion.getMaxMemory();
        MIN_BUFS = (int) Math.max(MIN_MINB, Math.min(MAX_MINB, 1 + (maxMemory / (16 * 1024 * 1024L))));
    }

    /** <p>Pooled byte buffers for socket reads. */
    private static final TryCache<ByteBuffer> _bufferCache = new TryCache<>(new BufferFactory(), MIN_BUFS);

    /**
     * <p>Fixed size class for NTCP2 data-phase write frames.
     * <p>Each frame carries up to {@link NTCPConnection#BUFFER_SIZE} payload bytes
     * plus the 16-byte MAC (see {@link OutboundNTCP2State#MAC_SIZE}) and a 2-byte
     * length header. The buffer must be a constant size for pooling: the previous
     * per-frame {@code new byte[2 + framelen]} allocation was variable-sized, so
     * every frame smaller than {@link #BUF_SIZE} escaped the cache and was
     * reallocated on each send.
     */
    private static final int WRITE_BUFSIZE = NTCPConnection.BUFFER_SIZE + OutboundNTCP2State.MAC_SIZE + 2;

    /** <p>Creates byte arrays for the write buffer cache. */
    private static class WriteBufferFactory implements TryCache.ObjectFactory<byte[]> {
        /**
         * <p>Factory for the pooled NTCP2 write buffers.
         */
        private WriteBufferFactory() {}

        /**
         * <p>Create a new NTCP2 frame buffer.
         *
         * @return a buffer of {@link #WRITE_BUFSIZE} bytes
         */
        @Override
        public byte[] newInstance() {
            return new byte[WRITE_BUFSIZE];
        }
    }

    /** <p>NTCP2 write-frame buffers, fixed {@link #WRITE_BUFSIZE} class. */
    private static final TryCache<byte[]> _writeBufCache = new TryCache<>(new WriteBufferFactory(), MIN_BUFS);

    /**
     * <p>Acquire a fixed-size NTCP2 frame buffer for the next data-phase frame.
     * High-frequency path in the writer threads.
     * <p>The caller writes the frame into the returned buffer and hands it to the
     * connection via {@code wantsWrite(data, 0, len)}. The pumper later returns it
     * to the pool via {@link #releaseWriteBuf(byte[])} once the frame has fully
     * drained to the socket; error paths in the producer must release it instead.
     *
     * @return a byte array of length {@link #WRITE_BUFSIZE}
     * @since 0.9.71+
     */
    public static byte[] acquireWriteBuf() {
        byte[] data = _writeBufCache.acquire();
        if (data == null)
            return new byte[WRITE_BUFSIZE];
        return data;
    }

    /**
     * <p>Return an NTCP2 frame buffer to the pool.
     * <p>Only buffers of the exact {@link #WRITE_BUFSIZE} class are accepted, so
     * handshake and termination buffers that happen to drain through the same write
     * path never enter this pool. The buffer is discarded, not pooled, when the
     * cache is full.
     *
     * @param data the buffer to return, or null (no-op)
     * @since 0.9.71+
     */
    public static void releaseWriteBuf(byte[] data) {
        if (data == null || data.length != WRITE_BUFSIZE)
            return;
        _writeBufCache.release(data);
    }

    /** <p>Reachability statuses that allow inbound connections. */
    private static final Set<Status> STATUS_OK = EnumSet.of(Status.OK, Status.IPV4_OK_IPV6_UNKNOWN, Status.IPV4_OK_IPV6_FIREWALLED);
    /** <p>Rate stat periods for inbound connection rates. */
    private static final long[] RATES = { 60*1000L, 10*60*1000L };

    /**
     * <p>Create the pump for a transport, registering the rate stats it writes.
     * No thread is started until {@link #startPumping}.
     *
     * @param ctx the router context, used for configuration, logging and stats
     * @param transport the NTCP transport whose connections this pump drives
     */
    public EventPumper(RouterContext ctx, NTCPTransport transport) {
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
        _transport = transport;
        _expireIdleWriteTime = MAX_EXPIRE_IDLE_TIME;
        _nodelay = ctx.getBooleanPropertyDefaultTrue(PROP_NODELAY);
        _blockedIPs = new ObjectCounter<>();
        _failedInboundEncryption = new ObjectCounter<>();
        _context.statManager().createRequiredRateStat("ntcp.pumperKeySetSize", "Number of NTCP Pumper KeySetSize events", "Transport [NTCP]", RATES);
        _context.statManager().createRequiredRateStat("ntcp.pumperLoopsPerSecond", "Number of NTCP Pumper loops/s", "Transport [NTCP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRequiredRateStat("ntcp.pumperIdleLoops", "Number of NTCP Pumper idle loops/s", "Transport [NTCP]", RATES);
        _context.statManager().createRequiredRateStat("ntcp.failsafeIterationTime", "NTCP failsafe iteration time in ms", "Transport [NTCP]", new long[] { RateConstants.ONE_MINUTE, RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR });
        _context.statManager().createRateStat("ntcp.zeroRead", "Number of NTCP zero length read events", "Transport [NTCP]", RATES);
        _context.statManager().createRateStat("ntcp.zeroReadDrop", "Number of NTCP zero length read events dropped", "Transport [NTCP]", RATES);
        _context.statManager().createRateStat("ntcp.dropInboundNoMessage", "Number of NTCP Inbound empty message drop events", "Transport [NTCP]", RATES);
        _context.statManager().createRequiredRateStat("ntcp.inboundConn", "Inbound NTCP Connection", "Transport [NTCP]", RATES);
        _context.statManager().createRequiredRateStat("ntcp.inboundEstablishFailed", "Inbound NTCP handshake failures", "Transport [NTCP]", RATES);
    }

    /**
     * <p>Open the selector and start the pump thread.
     */
    public synchronized void startPumping() {
        if (_log.shouldInfo())
            _log.info("Starting NTCP Pumper");
        try {
            _selector = Selector.open();
            _alive = true;
            I2PThread t = new I2PThread(this, THREAD_NAME_PREFIX, true);
            t.setPriority(Thread.MAX_PRIORITY);
            t.start();
        } catch (IOException ioe) {
            _log.log(Log.CRIT, "Error opening the NTCP selector", ioe);
        } catch (InternalError jlie) {
            // "unable to get address of epoll functions, pre-2.6 kernel?"
            _log.log(Log.CRIT, "Error opening the NTCP selector", jlie);
        }
    }

    /**
     * <p>Stop the pump thread and wake the selector.
     */
    public synchronized void stopPumping() {
        _alive = false;
        if (_selector != null && _selector.isOpen())
            _selector.wakeup();
    }

    /**
     * <p>Selector can take quite a while to close after calling {@link #stopPumping()}.
     * @return true until stopPumping() is called and the selector has closed
     */
    public boolean isAlive() {
        return _alive || (_selector != null && _selector.isOpen());
    }

    /**
     * <p>Register the acceptor.
     * This is only called from {@link net.i2p.router.transport.ntcp.NTCPTransport#bindAddress}, so it isn't clear
     * why this needs a queue.
     *
     * @param chan the listening channel to add to the selector
     */
    public void register(ServerSocketChannel chan) {
        if (_log.shouldDebug())
            _log.debug("Registering ServerSocketChannel");
        _wantsRegister.offer(chan);
        _selector.wakeup();
    }

    /**
     * <p>Outbound connection registration with optional retry backoff.
     *
     * @param con the finished outbound connection to add to the selector
     */
    public void registerConnect(NTCPConnection con) {
        if (_log.shouldDebug()) {
            _log.debug("Registering " + con);
        }
        RouterIdentity remote = con.getRemotePeer();
        if (remote != null) {
            Hash peerHash = remote.calculateHash();
            Long lastFailed = _failedOutboundAttempts.get(peerHash);
            Integer failCount = _failedOutboundCount.get(peerHash);
            if (lastFailed != null) {
                long now = System.currentTimeMillis();
                int totalFailures = failCount != null ? failCount : 1;
                // Hard cap: don't retry peers that have failed too many times
                if (totalFailures > MAX_OUTBOUND_RETRY_COUNT) {
                    if (_log.shouldWarn()) {
                        _log.warn("Giving up on retry to " + remote + " (" + totalFailures + " failures, max " +
                                  MAX_OUTBOUND_RETRY_COUNT + ")");
                    }
                    con.closeOnTimeout("Too many consecutive failures", null);
                    return;
                }
                long delay = (long) (MIN_RETRY_INTERVAL * Math.pow(RETRY_BACKOFF_FACTOR, Math.min(100, totalFailures - 1)));
                delay = Math.min(delay, MAX_RETRY_INTERVAL);
                if (now - lastFailed < delay) {
                    if (_log.shouldWarn()) {
                        _log.warn("Throttling retry to " + remote + " (last failed " + (now - lastFailed) + "ms ago, attempt " + totalFailures + ")");
                    }
                    con.closeOnTimeout("Connection retry throttled", null);
                    return;
                }
            }
        }
        _context.statManager().addRateData("ntcp.registerConnect", 1);
        _wantsConRegister.offer(con);
        _selector.wakeup();
    }

    /**
     * <p>Run the selector event loop.
     */
    @Override
    public void run() {
        int loopCountSinceLastRate = 0;
        int idleLoopCountSinceLastRate = 0;
        long lastFailsafeIteration = System.currentTimeMillis();
        long lastLoopRateUpdate = System.currentTimeMillis();
        long lastKeySetUpdate = lastLoopRateUpdate;
        long lastBlockedIPClear = lastFailsafeIteration;
        final boolean shouldDebug = _log.shouldDebug();
        final boolean shouldWarn = _log.shouldWarn();

        while (_alive && _selector != null && _selector.isOpen()) {
            try {
                long iterStartNanos = System.nanoTime();
                loopCountSinceLastRate++;
                int selectedCount;
                try {
                    selectedCount = _selector.select(_currentDelay);
                } catch (ClosedSelectorException cse) {
                    continue;
                } catch (IOException | CancelledKeyException e) {
                    // Throttled: a broken selector spins through this on every iteration.
                    _log.warnThrottled("ntcp-select-error",
                                       "Selecting on the selector failed -> Retrying the loop * Reason: " + e);
                    continue;
                }

                if (selectedCount > 0) {
                    Set<SelectionKey> selected = _selector.selectedKeys();
                    processKeys(selected);
                    selected.clear();
                    _consecutiveFastSelects++;
                    if (_consecutiveFastSelects > MAX_CONSECUTIVE_FAST_SELECTS) {
                        Thread.yield();
                        _consecutiveFastSelects = _consecutiveFastSelects / 2;
                    }
                } else {
                    _consecutiveFastSelects = 0;
                    idleLoopCountSinceLastRate++;
                    if (throttleIdleLoop(iterStartNanos)) {
                        break;
                    }
                }

                runDelayedEvents();

                long now = _context.clock().now();

                // Update loop rate stat every 5 seconds
                if (now - lastLoopRateUpdate >= 5_000) {
                    updateLoopRateStats(loopCountSinceLastRate, idleLoopCountSinceLastRate, lastLoopRateUpdate, now);
                    loopCountSinceLastRate = 0;
                    idleLoopCountSinceLastRate = 0;
                    lastLoopRateUpdate = now;
                }

                // Update keyset size stat every 60 seconds
                if (now - lastKeySetUpdate >= 60_000) {
                    _context.statManager().addRateData("ntcp.pumperKeySetSize", _selector.keys().size());
                    lastKeySetUpdate = now;
                }

                // Clear old retry records
                if (now - _lastRetryMapClear >= RETRY_MAP_CLEAR_INTERVAL) {
                    long cutoff = now - MAX_RETRY_INTERVAL;
                    _failedOutboundAttempts.entrySet().removeIf(e -> e.getValue() < cutoff);
                    _failedOutboundCount.entrySet().removeIf(e -> !_failedOutboundAttempts.containsKey(e.getKey()));
                    _lastRetryMapClear = now;
                }

                // Periodic failsafe iteration (adaptive frequency)
                if (now - lastFailsafeIteration >= _failsafeIterationFreq) {
                    doFailsafeCheck();
                    lastFailsafeIteration = now;
                }

                // Clear blocked IP table periodically
                if (now - lastBlockedIPClear >= BLOCKED_IP_FREQ) {
                    synchronized (_blockedIPs) {
                        _blockedIPs.clear();
                    }
                    // Also clear failed-inbound-encryption counters so entries that
                    // never reach count 5 (and therefore never hit the individual clear
                    // in trackInvalidEncryption) don't accumulate permanently.
                    _failedInboundEncryption.clear();
                    lastBlockedIPClear = now;
                }

            } catch (RuntimeException re) {
                _log.error("Error in NTCP EventPumper", re);
            }
        }

        // Cleanup
        cleanupShutdown();
        _wantsConRegister.clear();
        _wantsRead.clear();
        _wantsRegister.clear();
        _wantsWrite.clear();
    }

    /**
     * <p>Throttle a single idle loop iteration when select() spins faster than the
     * configured maximum (1e9 / _maxIdleLps executes per second). Selector wakeup()
     * storms can defeat the select() timeout and busy-spin the loop. This holds each
     * no-work iteration to a minimum duration so the real work path never sleeps.
     *
     * @param iterStartNanos {@link java.lang.System#nanoTime} taken at the start of the iteration
     * @return {@code true} if throttling was interrupted and the pumper must exit
     * @since 0.9.71+
     */
    private boolean throttleIdleLoop(long iterStartNanos) {
        int maxIdleLps = _maxIdleLps;
        if (maxIdleLps <= 0) {
            return false;
        }
        long minNanos = 1_000_000_000L / maxIdleLps;
        long elapsed = System.nanoTime() - iterStartNanos;
        if (elapsed >= minNanos) {
            return false;
        }
        long toSleepNanos = minNanos - elapsed;
        _context.statManager().addRateData("ntcp.failsafeThrottle", 1);
        try {
            Thread.sleep(toSleepNanos / 1_000_000L, (int) (toSleepNanos % 1_000_000L));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return true;
        }
        return false;
    }

    /**
     * <p>Convert a raw window counter into a per-second rate.
     * <p>
     * Both pumper loop stats describe rates ("loops/s"), so both must be divided by
     * the window length. Reporting the raw idle count instead made that series read
     * about five times too large on the five-second window, which also made it
     * uncomparable with the total-loop series it is meant to be read against.
     *
     * @param count events observed across the window
     * @param elapsedSeconds window length in seconds, coerced to at least 1
     * @return the per-second rate, truncated toward zero
     * @since 0.9.71+
     */
    static int perSecond(int count, int elapsedSeconds) {
        return count / (elapsedSeconds > 0 ? elapsedSeconds : 1);
    }

    /**
     * <p>Whole seconds in a window, floored at 1 so a clock that has not advanced cannot
     * divide by zero and report an inflated rate.
     *
     * @param elapsedMs window length in milliseconds
     * @return window length in seconds, never below 1
     * @since 0.9.71+
     */
    static int elapsedSeconds(long elapsedMs) {
        int secs = (int) (elapsedMs / 1000);
        return secs > 0 ? secs : 1;
    }

    /**
     * <p>Publish both pumper loop rates, normalised by the same window.
     * <p>
     * Both stats are documented as a rate, so both are divided here rather than at the
     * call site. Publishing them from one place is deliberate: the original defect was a
     * raw idle count published beside a normalised total, which no test of either helper
     * alone could catch, because the error lived in which value reached the stat manager.
     *
     * @param publish receives the stat name and its per-second value
     * @param loopCount total iterations observed across the window
     * @param idleLoopCount no-work iterations observed across the window
     * @param elapsedSeconds window length in seconds
     * @since 0.9.71+
     */
    static void publishLoopRates(java.util.function.BiConsumer<String, Long> publish,
                                 int loopCount, int idleLoopCount, int elapsedSeconds) {
        publish.accept("ntcp.pumperLoopsPerSecond", (long) perSecond(loopCount, elapsedSeconds));
        publish.accept("ntcp.pumperIdleLoops", (long) perSecond(idleLoopCount, elapsedSeconds));
    }

    /**
     * <p>Record pumper loop statistics for each 5-second window: total loops per second
     * and the idle-loop count used by the Tuner to derive an idle ratio. Also scales
     * _currentDelay to curb busy-spinning: raise it quickly when the loop rate stays
     * far above the spin threshold, lower it slowly once the rate drops. The hard
     * idle cap lives in {@link #throttleIdleLoop(long)}; this stays as a responsiveness lever.
     *
     * @param loopCountSinceLastRate  total iterations in the window
     * @param idleLoopCountSinceLastRate  no-work iterations in the window
     * @param lastLoopRateUpdate  timestamp of the previous window start
     * @param now  current time in milliseconds, the end of the window
     * @since 0.9.71+
     */
    private void updateLoopRateStats(int loopCountSinceLastRate, int idleLoopCountSinceLastRate,
                                     long lastLoopRateUpdate, long now) {
        int elapsedSeconds = elapsedSeconds(now - lastLoopRateUpdate);
        int loopsPerSecond = perSecond(loopCountSinceLastRate, elapsedSeconds);
        publishLoopRates((name, value) -> _context.statManager().addRateData(name, value),
                         loopCountSinceLastRate, idleLoopCountSinceLastRate, elapsedSeconds);
        if (loopsPerSecond > 1000 && _currentDelay < SELECTOR_MAX_DELAY) {
            long step = Math.min(50, (loopsPerSecond - 1000) / 2000 + 5);
            _currentDelay = Math.min(_currentDelay + step, SELECTOR_MAX_DELAY);
        } else if (loopsPerSecond < 500 && _currentDelay > _selectorLoopDelay) {
            _currentDelay = Math.max(_currentDelay - 5, _selectorLoopDelay);
        }
    }

    /**
     * <p>Close every registered channel (NTCP connections and the server socket) and
     * the selector itself on pumper shutdown. Iterates a snapshot copy of the keys
     * because closing a connection cancels its key and mutates the selector's live
     * key set. Iterating the set directly would race with that mutation.
     * @since 0.9.71+
     */
    private void cleanupShutdown() {
        try {
            if (_selector.isOpen()) {
                if (_log.shouldDebug())
                    _log.debug("Closing NTCP EventPumper with " + _selector.keys().size() + " keys");
                List<SelectionKey> keys = new ArrayList<>(_selector.keys());
                for (SelectionKey key : keys) {
                    try {
                        Object att = key.attachment();
                        if (att instanceof ServerSocketChannel)
                            ((ServerSocketChannel) att).close();
                        else if (att instanceof NTCPConnection)
                            ((NTCPConnection) att).close();
                        key.cancel();
                    } catch (IOException e) {
                        _log.error("Error closing key on shutdown", e);
                    }
                }
                _selector.close();
            }
        } catch (IOException e) {
            _log.error("Error closing selector", e);
        }
    }

    /**
     * <p>Periodic failsafe scan of all connections to:
     * - Reassert OP_WRITE interest if data is pending
     * - Close idle/stale connections
     * - Send periodic RouterInfo.
     */
    private void doFailsafeCheck() {
        long startTime = System.nanoTime();
        try {
            Set<SelectionKey> all = _selector.keys();
            int failsafeWrites = 0;
            int failsafeCloses = 0;
            int failsafeClosesOurHops = 0;
            int failsafeHeldHops = 0;
            int failsafeInvalid = 0;
            boolean haveCap = _transport.haveCapacity(33);
            adjustExpireIdleWriteTime(haveCap);

            long now = System.currentTimeMillis();
            // Connection slots this transport still has before its own limit. A hop
            // connection is only worth keeping past the idle rule while a slot is
            // free; at the limit the idle rule runs exactly as before, so the guard
            // below cannot push the transport past its cap. Read once per pass and
            // adjusted by this pass's own closes and holds.
            int hopRoom = _transport.getMaxConnections() - _transport.countPeers();
            // The tier split reads the pools' hop set, and the context only hands out
            // the tunnel manager as its interface, so resolve it once per pass rather
            // than once per close.
            TunnelPoolManager pools = _context.tunnelManager() instanceof TunnelPoolManager ?
                                      (TunnelPoolManager) _context.tunnelManager() : null;
            for (SelectionKey key : all) {
                try {
                    Object att = key.attachment();
                    if (!(att instanceof NTCPConnection)) continue;
                    NTCPConnection con = (NTCPConnection) att;

                    if (!key.isValid() && con.getTimeSinceCreated(now) > 2 * NTCPTransport.ESTABLISH_TIMEOUT) {
                        con.closeOnTimeout("Key invalid and connection timeout (>30s)", null);
                        key.cancel();
                        failsafeInvalid++;
                        continue;
                    }

                    if (!con.isWriteBufEmpty() && (key.interestOps() & SelectionKey.OP_WRITE) == 0) {
                        setInterest(key, SelectionKey.OP_WRITE);
                        failsafeWrites++;
                    }

                    final long expire = getIdleExpire(con, haveCap, _expireIdleWriteTime);

                    // Ask the pools before the close, not after it. The hop set is the
                    // only thing that tells an idle stranger apart from a peer carrying
                    // one of our tunnels, and after the close the answer describes a
                    // connection that no longer exists: the tunnel it carried is already
                    // unusable, and its pool can neither use it nor put the session back,
                    // only wait it out and pay for a replacement build. Measured on a
                    // live router on 2026-12-22 over 35 minutes: 917 idle closes, 788 of
                    // them (86%) to a peer carrying one of our tunnels, and the pools
                    // attributed 256 zombie tunnels to this router's own idle closes
                    // against 72 where the peer itself went away.
                    boolean idle = isIdleExpired(con, now, expire);
                    Hash peerHash = idle ? remoteHash(con) : null;
                    boolean ourHop = peerHash != null && pools != null && pools.isOurTunnelHop(peerHash);
                    boolean hold = idle && holdsIdleHop(ourHop, hopRoom);

                    if (closeIdleOrSendRouterInfo(con, now, expire, _failsafeIterationFreq, hold)) {
                        failsafeCloses++;
                        // The slot this close just freed is available to a later hold
                        // in the same pass - keeping a hop is preferred to holding an
                        // idle stranger, so spend the room in the order the scan finds it.
                        hopRoom++;
                        // Remember which peer lost its session and why. A pool that
                        // later finds a tunnel unusable through this peer cannot tell
                        // our idle close from the peer dying, and the difference
                        // decides which side is at fault.
                        if (peerHash != null) {
                            _transport.noteFailsafeClose(peerHash, now);
                            // The tier split. A close that ends the session to a peer
                            // carrying one of our tunnels takes the tunnel with it -
                            // the pool can neither use that tunnel nor put the session
                            // back, only wait it out and pay for a replacement build -
                            // and the flat total cannot tell that case from closing an
                            // idle connection to a peer we have no tunnels through.
                            if (ourHop)
                                failsafeClosesOurHops++;
                        }
                    } else if (hold) {
                        failsafeHeldHops++;
                        hopRoom--;
                    }
                } catch (CancelledKeyException ignored) { /* ignored */ }
            }
            if (failsafeWrites > 0)
                _context.statManager().addRateData("ntcp.failsafeWrites", failsafeWrites);
            recordFailsafeCloses(_context.statManager(), failsafeCloses, failsafeClosesOurHops,
                                 failsafeHeldHops);
            if (failsafeInvalid > 0)
                _context.statManager().addRateData("ntcp.failsafeInvalid", failsafeInvalid);
        } catch (ClosedSelectorException ignored) { /* ignored */ }
        long elapsed = (System.nanoTime() - startTime) / 1_000_000;
        _context.statManager().addRateData("ntcp.failsafeIterationTime", elapsed);
    }

    /**
     * <p>Records one failsafe pass's idle closes: the total, and the share of them that
     * ended the session to a peer carrying one of our own tunnels.
     *
     * @param stats where to record the two counters
     * @param total closes this pass made, 0 or more
     * @param ourHopCloses how many of those were to a peer carrying one of our
     *                     tunnels, at most {@code total}
     * @since 0.9.72+
     */
    static void recordFailsafeCloses(StatManager stats, int total, int ourHopCloses) {
        recordFailsafeCloses(stats, total, ourHopCloses, 0);
    }

    /**
     * <p>Records one failsafe pass's idle closes: the total, the share of them that
     * ended the session to a peer carrying one of our own tunnels, and the idle hop
     * connections this pass declined to close.
     * <p>The tier split is the part that was missing. {@code ntcp.failsafeCloses}
     * counted every idle close the same way, so a router closing 40 idle connections
     * looked the same whether those closes took 40 tunnels with them or none, and the
     * pool's "why did this hop stop working" question had no answer beside the close.
     * A close to a peer we hold no tunnel through is ordinary housekeeping; a close to
     * a hop costs a replacement build, and the two rates move for different reasons.
     * <p>The third counter is the guard's own denominator. Without it a pass that kept
     * 30 hop connections open reports nothing at all, and a fall in
     * {@code failsafeClosesOurHop} cannot be told apart from a router that simply
     * stopped having hops to lose.
     *
     * @param stats where to record the counters
     * @param total closes this pass made, 0 or more
     * @param ourHopCloses how many of those were to a peer carrying one of our
     *                     tunnels, at most {@code total}
     * @param heldHops idle connections kept because the peer carries one of our
     *                 tunnels and a slot was free, 0 or more
     * @since 0.9.72+
     */
    static void recordFailsafeCloses(StatManager stats, int total, int ourHopCloses,
                                     int heldHops) {
        if (total > 0)
            stats.addRateData(STAT_FAILSAFE_CLOSES, total);
        if (ourHopCloses > 0)
            stats.addRateData(STAT_FAILSAFE_CLOSES_OUR_HOP, ourHopCloses);
        if (heldHops > 0)
            stats.addRateData(STAT_FAILSAFE_CLOSES_HELD, heldHops);
    }

    /**
     * <p>Pure decision: does this idle connection survive the failsafe scan because
     * the peer carries one of our own tunnels?
     * <p>An idle connection to a peer we hold no tunnel through is capacity we are not
     * using. An idle connection to a hop is the only thing keeping a live tunnel
     * usable: a tunnel is a crypto path above the transport, so closing the session
     * does not end the tunnel - it leaves a tunnel its pool still counts and can no
     * longer send through, with no way to put the session back except waiting the
     * tunnel out and paying for a replacement build. The two are idle in exactly the
     * same way and cost exactly the same socket, and the scan used to treat them the
     * same.
     * <p>The free-slot term is what keeps this from being a way to overrun the
     * transport. A hop connection is kept only while the transport is under its own
     * connection limit; at the limit the idle rule runs unchanged, and the closes fall
     * on the idle strangers first because that is the order the pass already produces.
     *
     * @param ourHop true when the peer is a hop in one of this router's tunnels
     * @param freeSlots connection slots left before the transport's limit, adjusted
     *                  for the closes and holds this pass has already made
     * @return true to leave the idle connection open
     * @since 0.9.72+
     */
    static boolean holdsIdleHop(boolean ourHop, int freeSlots) {
        return ourHop && freeSlots > 0;
    }

    /**
     * <p>Adjust the idle-expire window based on connection capacity so the router
     * keeps fewer idle connections when resources are tight. Raising the window
     * by 1s per check under capacity and lowering it by 3s under pressure lets the
     * window drift toward the useful range without hunting.
     *
     * @param haveCap  {@code true} when this router has spare connection capacity
     * @since 0.9.71+
     */
    private void adjustExpireIdleWriteTime(boolean haveCap) {
        if (haveCap)
            _expireIdleWriteTime = Math.min(_expireIdleWriteTime + 1000, MAX_EXPIRE_IDLE_TIME);
        else
            _expireIdleWriteTime = Math.max(_expireIdleWriteTime - 3000, MIN_EXPIRE_IDLE_TIME);
    }

    /**
     * <p>Choose the idle timeout for a single connection. A barely-communicative
     * connection that is disposable (may disconnect, hardly any traffic) gets the
     * short MAY_DISCON_TIMEOUT so dead handshakes free capacity quickly; everything
     * else falls back to the capacity-adjusted window.
     *
     * @param con  the connection being scanned
     * @param haveCap  {@code true} when this router has spare connection capacity
     * @param expireIdleWriteTime  current capacity-adjusted idle window
     * @return the timeout in milliseconds for this connection
     * @since 0.9.71+
     */
    static long getIdleExpire(NTCPConnection con, boolean haveCap, long expireIdleWriteTime) {
        if ((!haveCap || !con.isInbound()) &&
            con.getMayDisconnect() &&
            con.getMessagesReceived() <= 2 &&
            con.getMessagesSent() <= 1) {
            return MAY_DISCON_TIMEOUT;
        }
        return expireIdleWriteTime;
    }

    /**
     * <p>Pure decision: has this connection been idle past its timeout?
     * <p>Split out of {@link #closeIdleOrSendRouterInfo} because the caller has to know
     * the answer before it acts: whether the peer is a hop in one of our tunnels is
     * only worth asking of a connection this pass is about to close, and asking it
     * after the close can only report damage already done.
     *
     * @param con the connection being scanned
     * @param now current time in milliseconds
     * @param expire idle timeout for this connection, in milliseconds
     * @return true if the connection has been idle for longer than its timeout
     * @since 0.9.72+
     */
    static boolean isIdleExpired(NTCPConnection con, long now, long expire) {
        return con.getLastActiveTime() + expire < now;
    }

    /**
     * <p>The peer hash of a connection, or null while the identity is not yet known.
     * <p>Null means the handshake has not delivered a RouterIdentity yet, so there is
     * no peer to look up in the pools' hop set - a half-open connection is never a hop.
     *
     * @param con the connection being scanned
     * @return the remote peer's hash, null if the identity is not established
     * @since 0.9.72+
     */
    static Hash remoteHash(NTCPConnection con) {
        RouterIdentity peer = con.getRemotePeer();
        return peer != null ? peer.calculateHash() : null;
    }

    /**
     * <p>Close a connection that has exceeded its idle timeout, or send our RouterInfo
     * when the connection has been established long enough that periodic re-announce
     * is due (uptime in the RI_STORE_INTERVAL band).
     *
     * @param con  the connection being scanned
     * @param now  current time in milliseconds
     * @param expire  idle timeout for this connection
     * @param failsafeIterationFreq  pumper slab interval; keeps the RI re-announce
     *                               roughly once per interval per connection
     * @return {@code true} if the connection was idle and has been closed
     * @since 0.9.71+
     */
    static boolean closeIdleOrSendRouterInfo(NTCPConnection con, long now, long expire, long failsafeIterationFreq) {
        return closeIdleOrSendRouterInfo(con, now, expire, failsafeIterationFreq, false);
    }

    /**
     * <p>Close a connection that has exceeded its idle timeout, or send our RouterInfo
     * when the connection has been established long enough that periodic re-announce
     * is due (uptime in the RI_STORE_INTERVAL band).
     * <p>An idle connection held open by {@link #holdsIdleHop} is treated as not idle:
     * the re-announce is due on the connection's uptime, not on its last activity, and
     * the peers we keep open for the sake of our tunnels are exactly the peers that
     * route our traffic, so skipping their re-announce would let the RI we hand them
     * go stale on the one set of connections that matters.
     *
     * @param con  the connection being scanned
     * @param now  current time in milliseconds
     * @param expire  idle timeout for this connection
     * @param failsafeIterationFreq  pumper slab interval; keeps the RI re-announce
     *                               roughly once per interval per connection
     * @param holdIdle true to keep an idle connection open rather than terminate it
     * @return {@code true} if the connection was idle and has been closed
     * @since 0.9.72+
     */
    static boolean closeIdleOrSendRouterInfo(NTCPConnection con, long now, long expire,
                                             long failsafeIterationFreq, boolean holdIdle) {
        if (isIdleExpired(con, now, expire) && !holdIdle) {
            con.sendTerminationAndClose();
            return true;
        }
        long estab = con.getEstablishedOn();
        if (estab > 0) {
            long uptime = now - estab;
            if (uptime >= RI_STORE_INTERVAL && (uptime % RI_STORE_INTERVAL) < failsafeIterationFreq) {
                con.sendOurRouterInfo(false);
            }
        }
        return false;
    }

    /**
     * <p>Handles the keys the selector reported as ready.
     *
     * @param selected the ready keys
     */
    private void processKeys(Set<SelectionKey> selected) {
        for (SelectionKey key : selected) {
            try {
                int ops = key.readyOps();
                if ((ops & SelectionKey.OP_ACCEPT) != 0) {
                    _context.statManager().addRateData("ntcp.accept", 1);
                    processAccept(key);
                }
                if ((ops & SelectionKey.OP_CONNECT) != 0) {
                    clearInterest(key, SelectionKey.OP_CONNECT);
                    processConnect(key);
                }
                if ((ops & SelectionKey.OP_READ) != 0)
                    processRead(key);
                if ((ops & SelectionKey.OP_WRITE) != 0)
                    processWrite(key);
            } catch (CancelledKeyException ignored) {
                if (_log.shouldDebug())
                    _log.debug("Key cancelled");
            }
        }
    }

    /**
     * <p>Called by the connection when it has data ready to write (after bw allocation).
     * Only wakeup if new.
     *
     * @param con the connection with buffered data
     */
    public void wantsWrite(NTCPConnection con) {
        if (con.isClosed()) return;
        if (_wantsWrite.add(con)) {
            _selector.wakeup();
        }
    }

    /**
     * <p>This is only called from {@code NTCPConnection.complete()}
     * if there is more data, which is rare (never?)
     * so we don't need to check for dups or make _wantsRead a Set.
     *
     * @param con the connection with data to read
     */
    public void wantsRead(NTCPConnection con) {
        if (con.isClosed()) return;
        _wantsRead.offer(con);
        _selector.wakeup();
    }

    /**
     * <p>High-frequency path in thread.
     *
     * @return a cleared heap buffer of BUF_SIZE capacity
     */
    public static ByteBuffer acquireBuf() {
        ByteBuffer buf = _bufferCache.acquire();
        if (buf == null)
            return ByteBuffer.allocate(BUF_SIZE);
        buf.clear();
        return buf;
    }

    /**
     * <p>Read buffer returned to the pool.
     * These buffers must be from {@link #acquireBuf()}, i.e. capacity() == BUF_SIZE.
     * High-frequency path in thread.
     *
     * @param buf the buffer to give back, null and undersized buffers are ignored
     */
    public static void releaseBuf(ByteBuffer buf) {
        if (buf == null) return;
        if (buf.capacity() < BUF_SIZE) {
            I2PAppContext.getGlobalContext().logManager().getLog(EventPumper.class).error("Bad buffer size " + buf.capacity());
            return;
        }
        buf.clear();
        _bufferCache.release(buf);
    }

    /**
     * <p>Accepts one inbound connection and starts a handshake.
     *
     * @param key the server channel's selection key
     */
    private void processAccept(SelectionKey key) {
        Object att = key.attachment();
        if (!(att instanceof ServerSocketChannel)) {
            if (_log.shouldWarn()) {
                _log.warn("Invalid attachment on accept key -> Cancelling key" +
                          (att != null ? " * Attachment: " + att.getClass().getSimpleName() : ""));
            }
            key.cancel();
            return;
        }
        ServerSocketChannel servChan = (ServerSocketChannel) att;
        boolean shouldWarn = _log.shouldWarn();
        boolean shouldInfo = _log.shouldInfo();
        try {
            SocketChannel chan = servChan.accept();
            if (chan == null) return;
            chan.configureBlocking(false);
            byte[] ip = chan.socket().getInetAddress().getAddress();
            String ba = Addresses.toString(ip).replace("/", "");
            AcceptVerdict verdict = screenAccept(ip, ba);
            if (verdict != AcceptVerdict.ACCEPT) {
                refuseAccepted(chan, verdict, ba, shouldWarn, shouldInfo);
                return;
            }
            _context.statManager().addRateData("ntcp.inboundConn", 1);
            if (shouldSetKeepAlive(chan)) chan.socket().setKeepAlive(true);
            if (_nodelay) chan.socket().setTcpNoDelay(true);
            SelectionKey ckey = chan.register(_selector, SelectionKey.OP_READ);
            NTCPConnection con = new NTCPConnection(_context, _transport, chan, ckey);
            ckey.attach(con);
            _transport.establishing(con);
        } catch (IOException ioe) {
            if (ioe.toString().contains("reset by peer")) {
                if (_log.shouldWarn())
                    _log.warn("Error accepting NTCP connection: " + DataHelper.messageOf(ioe));
            } else {
                _log.error("Error accepting NTCP connection", ioe);
            }
        }
    }

    /**
     * <p>Outcome of screening an inbound Session Request against the bans,
     * connection limits, and flood defenses before the connection is accepted.
     * @since 0.9.71+
     */
    enum AcceptVerdict {
        /** <p>Accept the connection and register it for the handshake. */
        ACCEPT,
        /** <p>Peer IP is visibly blocklisted. */
        BANNED,
        /** <p>Global NTCP connection limit nearly reached, with no room left for outbound. */
        LIMIT,
        /** <p>Peer already has connections and is exceeding the per-IP cap. */
        BLOCKED,
        /** <p>Inbound flood defense dropped the connection. */
        FLOOD
    }

    /**
     * <p>Screen an inbound connection attempt and decide whether to register it.
     * Blocklisted peers and refused attempts skip the flood/establishment
     * decision entirely. The cheap hard rejections (bans, the connection limit)
     * are done first so the per-IP count and the rate-based flood check run only
     * for otherwise-eligible peers. The limit check stops at
     * {@code INBOUND_CAPACITY_PCT} of the ceiling rather than the ceiling itself,
     * so the connections we dial always have slots left.
     *
     * @param ip  raw address bytes of the peer
     * @param ba  canonical string form of the peer address
     * @return the {@link AcceptVerdict} for this attempt, never null
     * @since 0.9.71+
     */
    private AcceptVerdict screenAccept(byte[] ip, String ba) {
        if (_context.blocklist().isBlocklisted(ip)) {
            return AcceptVerdict.BANNED;
        }
        if (_context.commSystem().isExemptIncoming(Addresses.toCanonicalString(ba))) {
            return AcceptVerdict.ACCEPT;
        }
        if (!_transport.haveCapacity(INBOUND_CAPACITY_PCT)) {
            return AcceptVerdict.LIMIT;
        }
        if (_blockedIPs.count(ba) > 0) {
            int count = _blockedIPs.increment(ba);
            // Throttled: one per connection attempt from a source we already blocked.
            _log.infoThrottled("ntcp-inbound-blocked-attempt",
                               "Refusing an inbound NTCP connection -> Already blocked" +
                               "\n* From: " + ba + " * Attempts: " + count);
            if (count >= 30) {
                _log.warnThrottled("ntcp-inbound-excessive-attempts",
                                   "Excessive inbound NTCP attempts -> Blocking the address" +
                                   "\n* From: " + ba + " * Attempts: " + count);
            }
            return AcceptVerdict.BLOCKED;
        }
        return shouldAllowInboundEstablishment() ? AcceptVerdict.ACCEPT : AcceptVerdict.FLOOD;
    }

    /**
     * <p>Log and close a refused inbound connection. The BLOCKED and FLOOD verdicts
     * are already logged by their detectors; only BANNED and LIMIT emit a message
     * here so repeated refusals from the same source stay informative but quiet.
     *
     * @param chan  the rejected socket, closed by this call
     * @param verdict  why the connection was refused (never ACCEPT)
     * @param ba  canonical string form of the peer address
     * @param shouldWarn  pre-fetched log level check for warn
     * @param shouldInfo  pre-fetched log level check for info
     * @since 0.9.71+
     */
    private void refuseAccepted(SocketChannel chan, AcceptVerdict verdict, String ba,
                                boolean shouldWarn, boolean shouldInfo) {
        switch (verdict) {
            case BANNED:
                if (shouldInfo) {
                    // Throttled: one per refused connection from this address.
                    _log.infoThrottled("ntcp-refuse-banned",
                                       "Refusing a Session Request from a blocklisted IP address [" + ba + ']');
                }
                break;
            case LIMIT:
                if (shouldWarn) {
                    _log.warnThrottled("ntcp-refuse-limit",
                                       "Refusing a Session Request from [" + ba + "] ->" +
                                       " Near the NTCP connection limit");
                }
                break;
            default:
                break;
        }
        try {
            chan.close();
        } catch (IOException ioe) { /* ignored */ }
    }

    /**
     * <p>Decides whether load allows another inbound connection.
     *
     * @return true to accept the connection
     */
    private boolean shouldAllowInboundEstablishment() {
        refreshInboundRateIfStale();
        InboundFloodDecision verdict = evaluateInboundFlood(_context.clock().now(),
                                                            _inboundCurrentCount, _inboundLastCount, _inboundPeriodStart,
                                                            _transport.getMaxConnections(), _transport.countPeers(),
                                                            _context.random());
        if (verdict.isDrop()) {
            // Throttled: one per dropped inbound connection attempt.
            _log.infoThrottled("ntcp-inbound-flood-drop",
                               "[NTCP] Dropping an incoming TCP connection -> Accept chance: " +
                               verdict.getPercent() + "%" +
                               "\n* Previous per minute: " + verdict.getLastConnections() +
                               " * Current per minute: " + verdict.getCurrentConnectionsPerMinute());
        }
        return !verdict.isDrop();
    }

    /**
     * <p>Refresh the cached snapshot of the one-minute inbound accept rate.
     * <p>
     * The expensive part — aggregating the {@link Rate} buckets — requires the
     * global Rate monitor and only happens once per refresh interval; every
     * accepted connection in between reads the four volatile fields lock-free.
     * A connection flood therefore never contends on the stat lock.
     */
    private void refreshInboundRateIfStale() {
        long now = _context.clock().now();
        // Snapshot still fresh, serve the cached values without touching the Rate.
        if (now - _inboundSnapshotAt < INBOUND_RATE_REFRESH_MS) return;
        RateStat rs = _context.statManager().getRate("ntcp.inboundConn");
        Rate r = (rs != null) ? rs.getRate(RateConstants.ONE_MINUTE) : null;
        // Rate not registered yet (router startup): nothing to cache, allow everything.
        if (r == null) return;
        synchronized (r) {
            _inboundCurrentCount = (int) r.getCurrentEventCount();
            _inboundLastCount = (int) r.getLastEventCount();
            _inboundPeriodStart = r.getLastCoalesceDate();
        }
        _inboundSnapshotAt = now;
    }

    /** <p>Minimum accepted rate in the previous period; never below this floor. */
    private static final int MIN_INBOUND_LAST_EVENTS = 15;
    /** <p>Length of the previous period used to normalize the baseline rate. */
    private static final long INBOUND_LAST_PERIOD_MS = 60 * 1000L;
    /** <p>Right after a period rolls over, the accept rate is meaningless; always allow. */
    private static final long INBOUND_WARMUP_MS = 5 * 1000L;
    /** <p>Random range for the probabilistic reject decision. */
    private static final int INBOUND_DROP_RANGE = 128;
    /**
     * <p>Share of the NTCP connection ceiling an inbound connection is refused
     * above, leaving the rest for the connections we dial. Refusing at the hard
     * ceiling instead starves outbound: every slot is taken by a peer that asked
     * first, and a router that cannot dial out cannot publish or look up.
     */
    private static final int INBOUND_CAPACITY_PCT = 95;
    /**
     * <p>How far above the baseline rate the throttle starts dropping at all - a
     * third above it. The drop ramp runs from there to a quarter above the gate,
     * where it becomes total.
     */
    private static final float INBOUND_GATE_FACTOR = 5f / 3f;
    /** <p>Ratchet constant: drops are total a quarter past the gate (4 x the range). */
    private static final int INBOUND_DROP_BIAS = 512;
    /**
     * <p>The baseline accept rate is scaled up by this before the flood gate is
     * applied, so a 5% rise over the recent baseline is never a flood. The gate
     * itself is a further factor above this ({@link #INBOUND_GATE_FACTOR}).
     */
    private static final float INBOUND_BASE_FACTOR = 1.05f;

    /**
     * <p>Decide whether an inbound NTCP connection should be probabilistically
     * rejected because the accept rate is spiking well above the recent baseline
     * while the router is already heavily loaded with connections.
     * <p>
     * The throttle engages once the rate is a third above the baseline and the
     * router is past two-thirds of its connection ceiling, then ramps with the
     * spike: one just past that gate is dropped 1 time in
     * {@code INBOUND_DROP_RANGE}, one a quarter past it is always dropped, and the
     * verdict carries the chance of getting through for the log.
     * <p>
     * This is the pure decision half of {@link #shouldAllowInboundEstablishment}.
     * It performs no locking and takes raw counters instead of a {@link Rate}, so
     * the hot accept path never blocks on the global Rate monitor. The arithmetic
     * is pinned by {@code InboundFloodDecisionTest} in the router test tree.
     *
     * @param now router clock time in milliseconds
     * @param rawCurrentCount events so far in the current (partial) rate period
     * @param rawLastCount events in the most recent full rate period
     * @param periodStart start time of the current rate period, milliseconds
     * @param maxConnections the transport connection ceiling
     * @param currentConnections the live peer connection count
     * @param random source of randomness for the probabilistic decision
     * @return the decision; never null
     * @since 0.9.71+
     */
    static InboundFloodDecision evaluateInboundFlood(long now, int rawCurrentCount, int rawLastCount,
                                                     long periodStart,
                                                     int maxConnections, int currentConnections,
                                                     RandomSource random) {
        int last = Math.max(rawLastCount, MIN_INBOUND_LAST_EVENTS);
        // The Rate totals current + last period events; the original logic measured
        // "current" activity by subtracting the (floored) last period from that total.
        int current = rawCurrentCount + rawLastCount - last;
        if (current <= 0) return InboundFloodDecision.ALLOW;
        int currentTime = (int) (now - periodStart);
        if (currentTime <= INBOUND_WARMUP_MS) return InboundFloodDecision.ALLOW;
        float lastRate = last / (float) INBOUND_LAST_PERIOD_MS;
        float currentRate = (float) (current / (double) currentTime);
        float minThresh = INBOUND_BASE_FACTOR * lastRate;
        // Only engage when the current rate clearly exceeds the baseline AND the
        // router is past two-thirds of its connection ceiling.
        float gate = minThresh * INBOUND_GATE_FACTOR;
        if (currentRate > gate && currentConnections > (maxConnections * 2 / 3)) {
            // Weight of dropping this connection, out of INBOUND_DROP_RANGE - the
            // connection is kept when the draw lands above it. Upstream names this
            // probAccept, which describes it backwards. The ramp is anchored on the
            // gate, not on the bare baseline, so a spike that only just clears the
            // gate is dropped 1 time in INBOUND_DROP_RANGE and one a quarter past it
            // is always dropped.
            long probDrop = Math.max(1, ((int) (4 * INBOUND_DROP_RANGE * currentRate / gate)) - INBOUND_DROP_BIAS);
            if (probDrop >= INBOUND_DROP_RANGE || random.nextInt(INBOUND_DROP_RANGE) < probDrop) {
                // What the log reports is the chance of getting through, the
                // complement of the drop weight, and it is scaled before dividing:
                // dividing first would truncate every value inside the ramp to 0 and
                // report a 0% chance for a throttle accepting 99 connections in 128.
                int percent = probDrop >= INBOUND_DROP_RANGE
                              ? 0
                              : (int) ((INBOUND_DROP_RANGE - probDrop) * 100 / INBOUND_DROP_RANGE);
                return new InboundFloodDecision(true, percent, last,
                                                (int) (currentRate * 60 * 1000));
            }
        }
        return InboundFloodDecision.ALLOW;
    }

    /**
     * <p>
     * Outcome of {@link EventPumper#evaluateInboundFlood(long, int, int, long, int, int, RandomSource)}:
     * whether to reject the incoming connection plus the numbers used in the log
     * row, so the caller stays side-effect free.
     *
     * @since 0.9.71+
     */
    static final class InboundFloodDecision {
        /** <p>Constant for "accept, nothing to report", reused on every non-drop path. */
        static final InboundFloodDecision ALLOW = new InboundFloodDecision(false, 0, 0, 0);

        /** <p>Whether the throttle drops connections outright. */
        private final boolean _drop;
        /** <p>Percent of inbound connections the throttle still lets through. */
        private final int _percent;
        /** <p>Connection count used to compute the current rate. */
        private final int _lastConnections;
        /** <p>Inbound connections per minute right now. */
        private final int _currentConnectionsPerMinute;

        /**
         * <p>Freeze one verdict: whether to drop, the chance of getting through that
         * produced it, and the counts it was projected from.
         *
         * @param drop true to reject the connection
         * @param percent chance an inbound connection gets through, 0-100, 0 when the
         *                throttle refuses every one
         * @param lastConnections baseline connections in the previous period
         * @param currentConnectionsPerMinute projected current accept rate
         */
        private InboundFloodDecision(boolean drop, int percent, int lastConnections,
                                     int currentConnectionsPerMinute) {
            _drop = drop;
            _percent = percent;
            _lastConnections = lastConnections;
            _currentConnectionsPerMinute = currentConnectionsPerMinute;
        }

        /** <p>Whether to refuse the connection, per the flood decision.
         * @return true if the connection should be rejected */
        boolean isDrop() { return _drop; }

        /** <p>Chance an inbound connection gets through while the throttle is engaged.
         * @return accept chance, 0-100; 0 means every connection is refused */
        int getPercent() { return _percent; }

        /** <p>The accept count the rate was measured against.
         * @return baseline connections in the previous full rate period */
        int getLastConnections() { return _lastConnections; }

        /** <p>The accept rate the decision was projected from.
         * @return projected current accept rate in connections per minute */
        int getCurrentConnectionsPerMinute() { return _currentConnectionsPerMinute; }
    }

    /**
     * <p>Completes one outbound connection's handshake.
     *
     * @param key the channel's selection key
     */
    private void processConnect(SelectionKey key) {
        Object att = key.attachment();
        if (!(att instanceof NTCPConnection)) {
            if (_log.shouldWarn()) {
                _log.warn("Invalid attachment on connect key -> Cancelling key" +
                          (att != null ? " * Attachment: " + att.getClass().getSimpleName() : ""));
            }
            key.cancel();
            return;
        }
        final NTCPConnection con = (NTCPConnection) att;
        final SocketChannel chan = con.getChannel();
        if (chan == null) {
            con.closeOnTimeout("Channel is null", null);
            key.cancel();
            return;
        }
        try {
            boolean connected = chan.finishConnect();
            if (_log.shouldDebug())
                _log.debug("Processing connect for " + con + " (" + (connected ? "Connected" :  "Disconnected") + ")");
            if (connected) {
                if (shouldSetKeepAlive(chan))
                    chan.socket().setKeepAlive(true);
                if (_nodelay)
                    chan.socket().setTcpNoDelay(true);
                con.setKey(key);
                con.outboundConnected();
                _context.statManager().addRateData("ntcp.connectSuccessful", 1);
            } else {
                con.closeOnTimeout("15s connect timeout exceeded -> Marking unreachable", null);
                _transport.markUnreachable(con.getRemotePeer().calculateHash());
                _context.statManager().addRateData("ntcp.connectFailedTimeout", 1);
            }
        } catch (IOException ioe) {
            handleConnectError(con, ioe);
        } catch (NoConnectionPendingException ncpe) {
            if (_log.shouldWarn())
                _log.warn(Log.packRow("Finishing connection found no pending connect -> Leaving it to connect timeout",
                                      con.shortTag(),
                                      Log.errorSegment(ncpe)));
        }
    }

    /**
     * <p>Handle an outbound connect that failed with an I/O error: log at debug (or a
     * quiet warn) level, close the connection, record the peer for retry backoff,
     * and mark it unreachable so the transport stops attempting it until it hears
     * proof of life.
     *
     * @param con  the connection whose connect failed
     * @param ioe  the failure cause
     * @since 0.9.71+
     */
    private void handleConnectError(NTCPConnection con, IOException ioe) {
        if (_log.shouldDebug()) {
            _log.debug("[NTCP] Failed outbound connection to " + con.getRemotePeer(), ioe);
        }
        con.closeOnTimeout(connectFailReason(ioe), ioe);
        RouterIdentity remote = con.getRemotePeer();
        if (remote != null) {
            if (!con.isInbound()) {
                recordFailedOutbound(remote);
            }
            _transport.markUnreachable(remote.calculateHash());
        }
        _context.statManager().addRateData("ntcp.connectFailedTimeoutIOE", 1);
    }

    /**
     * <p>The bare failure reason from a failed connect: the exception message
     * without the JDK 13+ " (connect failed)" operation suffix, or the
     * exception class name when there is no message.
     *
     * @param e the exception from the failed connect attempt
     * @return the failure reason for the close-on-timeout message, never null
     */
    private static String connectFailReason(Exception e) {
        String msg = e.getMessage();
        if (msg == null)
            return e.getClass().getSimpleName();
        if (msg.endsWith(" (connect failed)"))
            msg = msg.substring(0, msg.length() - 17);
        return msg;
    }

    /**
     * <p>Remember a failed outbound connect attempt for retry backoff, evicting the
     * whole history when the cap is hit so the maps never grow past MAX_RETRY_MAP_SIZE.
     *
     * @param remote  the failed peer's identity; ignored when null
     * @since 0.9.71+
     */
    private void recordFailedOutbound(RouterIdentity remote) {
        if (remote == null) return;
        Hash peerHash = remote.calculateHash();
        if (_failedOutboundAttempts.size() >= MAX_RETRY_MAP_SIZE) {
            _failedOutboundAttempts.clear();
            _failedOutboundCount.clear();
        }
        _failedOutboundAttempts.put(peerHash, System.currentTimeMillis());
        _failedOutboundCount.merge(peerHash, 1, Integer::sum);
    }

    /**
     * <p>Decides whether to enable TCP keep-alive on a channel.
     *
     * @param chan the channel to check
     * @return true to enable keep-alive
     */
    private boolean shouldSetKeepAlive(SocketChannel chan) {
        // An IPv4 peer on a dual-stack listener arrives as an IPv4-mapped IPv6 address,
        // and it still wants keep-alive, so test the family off the bytes, not the class.
        InetAddress ia = chan.socket().getInetAddress();
        byte[] ip = ia != null ? Addresses.normalize(ia.getAddress()) : null;
        if (ip != null && ip.length == 16) return false;
        Status status = _context.commSystem().getStatus();
        return !STATUS_OK.contains(status);
    }

    /**
     * <p>Reads from one connection until drained.
     *
     * @param key the channel's selection key
     */
    private void processRead(SelectionKey key) {
        Object att = key.attachment();
        if (!(att instanceof NTCPConnection)) {
            if (_log.shouldWarn()) {
                _log.warn("Invalid attachment on read key -> Cancelling key" +
                          (att != null ? " * Attachment: " + att.getClass().getSimpleName() : ""));
            }
            key.cancel();
            return;
        }
        final NTCPConnection con = (NTCPConnection) att;
        final SocketChannel chan = con.getChannel();
        if (chan == null) {
            con.close();
            key.cancel();
            return;
        }
        ByteBuffer buf = null;
        boolean shouldDebug = _log.shouldDebug();
        boolean shouldInfo = _log.shouldInfo();
        try {
            while (true) {
                buf = acquireBuf();
                int totalRead = 0;
                // Zero, not unset: once the buffer is full the loop stops without a
                // read(), and the code below still reads this for the EOF check.
                int bytesRead = 0;
                while (buf.hasRemaining() && (bytesRead = chan.read(buf)) > 0) {
                    totalRead += bytesRead;
                }
                if (bytesRead < 0 && totalRead == 0) totalRead = bytesRead;
                if (shouldDebug && totalRead != 0) {
                    _log.debug("Read " + totalRead + " bytes from " + con.shortTag());
                }
                if (totalRead < 0) {
                    handleReadEof(con, chan, buf);
                    break;
                }
                if (totalRead == 0) {
                    releaseBuf(buf);
                    handleReadZero(con, shouldDebug, shouldInfo);
                    break;
                }
                con.clearZeroRead();
                buf.flip();
                if (!handleReadData(con, key, buf, totalRead, bytesRead < 0)) {
                    break;
                }
            }
        } catch (CancelledKeyException cke) {
            if (buf != null) releaseBuf(buf);
            if (shouldInfo) _log.info("Error reading on " + con + " -> " + DataHelper.messageOf(cke));
            con.close();
            _context.statManager().addRateData("ntcp.readError", 1);
        } catch (IOException ioe) {
            if (buf != null) releaseBuf(buf);
            handleReadError(con, ioe, shouldInfo);
        } catch (NotYetConnectedException nyce) {
            if (buf != null) releaseBuf(buf);
            clearInterest(key, SelectionKey.OP_READ);
            if (shouldInfo) _log.info("Error reading: " + con, nyce);
        } catch (BufferOverflowException boe) {
            // Rare unchecked exception on read() call, unknown cause
            // Not even listed on SocketChannel.read() javadoc
            // Do not release the buf, maybe it was in the pool twice?
            // We assume this is fatal for the con so we close it.
            clearInterest(key, SelectionKey.OP_READ);
            con.close();
            _context.statManager().addRateData("ntcp.readError", 1);
            if (_log.shouldWarn())
                _log.warn("Reading failed -> Closing connection" +
                          " * " + con.shortTag() + Log.errorWords(boe));
        }
    }

    /**
     * <p>Hand a filled read buffer to the connection, honoring the bandwidth limiter.
     * When the limiter queues the read, the buffer's ownership transfers to the
     * connection and read interest is cleared so no more data is drained while the
     * queue is backed up.
     *
     * @param con  the connection the data arrived on
     * @param key  the connection's selection key (to clear OP_READ when throttled)
     * @param buf  flipped buffer containing the received bytes
     * @param totalRead  bytes received in this iteration
     * @param eof  {@code true} if the socket signaled EOF after these bytes
     * @return {@code false} to stop the read loop (throttled, queued, or EOF)
     * @since 0.9.71+
     */
    private boolean handleReadData(NTCPConnection con, SelectionKey key, ByteBuffer buf, int totalRead, boolean eof) {
        FIFOBandwidthLimiter.Request req = _context.bandwidthLimiter().requestInbound(totalRead, "NTCP read");
        if (req.getPendingRequested() > 0) {
            clearInterest(key, SelectionKey.OP_READ);
            con.queuedRecv(buf, req);
            return false;
        }
        con.recv(buf);
        if (eof) {
            // The peer hung up after sending something. Before the handshake
            // verifies that is a failed handshake, and the establishment-failure
            // path is what counts it. On an established session it is an ordinary
            // hangup: the failure path ignores a verified state anyway, and calling
            // it a mid-handshake close describes a handshake that finished long ago.
            if (con.isEstablished())
                con.close();
            else
                con.closeOnTimeout("Peer closed before the handshake finished", null);
            return false;
        }
        if (con.isReadQueueFull()) {
            // connection is not processing fast enough; drop read interest until
            // the reader drains the queue (NTCPConnection.getNextReadBuf() re-arms)
            clearInterest(key, SelectionKey.OP_READ);
            return false;
        }
        return !buf.hasRemaining();
    }

    /**
     * <p>Handle end-of-stream on a read. An inbound connection that received nothing
     * before EOF is counted against the source address in {@link #_blockedIPs}, which
     * is what upstream reacts with; it is not escalated to the banlist.
     *
     * @param con  the connection that hit EOF
     * @param chan  the connection's socket channel (for the peer address)
     * @param buf  the read buffer, released by this call
     * @since 0.9.71+
     */
    private void handleReadEof(NTCPConnection con, SocketChannel chan, ByteBuffer buf) {
        if (con.isInbound() && con.getMessagesReceived() <= 0) {
            InetAddress addr = chan.socket().getInetAddress();
            // Counted, never struck. A peer that closes an inbound connection
            // before sending one message is a browser giving up on an <img>, a
            // scan that only says FIN, or an honest peer idling a connection it
            // no longer needs, and none of that says the address is bad. The
            // counter is the reaction: it refuses further accepts from the IP on
            // this transport only, and is cleared every BLOCKED_IP_FREQ.
            if (addr != null) {
                countInboundNoMessage(Addresses.toString(addr.getAddress()).replace("/", ""), con, "EOF");
            } else {
                countInboundNoMessage(null, con, "EOF");
            }
        } else if (_log.shouldDebug()) {
            _log.debug("EOF on " + con);
        }
        con.closeOnTimeout("EOF -> No data received", null);
        releaseBuf(buf);
    }

    /**
     * <p>Handle a select() wakeup with no readable bytes. A burst of these within a
     * one-second window is treated as a connection defect and closed. Otherwise the
     * connection stays read-interested and the zero-read count is recorded so the
     * Tuner can judge how much of the loop is spurious wakeups.
     *
     * @param con  the connection that returned zero bytes
     * @param shouldDebug  pre-fetched debug level
     * @param shouldInfo  pre-fetched info level
     * @since 0.9.71+
     */
    private void handleReadZero(NTCPConnection con, boolean shouldDebug, boolean shouldInfo) {
        int zeroReadCount = con.gotZeroRead();
        long now = System.currentTimeMillis();
        // Close connection if multiple zero reads within a short window
        if (zeroReadCount >= 3 && now - con.getLastZeroReadTime() <= 1000) {
            _context.statManager().addRateData("ntcp.zeroReadDrop", 1);
            if (shouldInfo) _log.info(con + " -> Closing after repeated zero reads");
            con.close();
        } else {
            _context.statManager().addRateData("ntcp.zeroRead", zeroReadCount);
            if (shouldDebug) {
                _log.debug(con + " -> Nothing to read, keeping the connection interested" +
                           " * Zero reads: " + zeroReadCount);
            }
        }
    }

    /**
     * <p>Record an inbound connection that closed before delivering any message,
     * feeding the per-IP attempt counter and the drop statistic. Shared by the EOF
     * and I/O-error paths so both connection-flood sources funnel into one counter.
     *
     * @param ipStr  the peer address string, or null when it cannot be resolved
     * @param con  the connection that dropped
     * @param reason  short phrase logged with the event, e.g. "EOF" or "IO Error: ..."
     * @since 0.9.71+
     */
    private void countInboundNoMessage(String ipStr, NTCPConnection con, String reason) {
        int count;
        if (ipStr != null) {
            count = _blockedIPs.increment(ipStr);
            // Throttled: one per inbound connection that dies before its first message.
            _log.infoThrottled("ntcp-inbound-nodata-blocked",
                               reason + " on an inbound connection before any data" +
                               " -> Blocking the IP [" + ipStr + "]" +
                               (count > 1 ? " * Prior blocks: " + count : ""));
        } else {
            count = 1;
            _log.infoThrottled("ntcp-inbound-nodata-closed",
                               reason + " on an inbound connection before any data" +
                               " -> Closing connection * " + con);
        }
        _context.statManager().addRateData("ntcp.dropInboundNoMessage", count);
    }

    /**
     * <p>Handle an I/O error on a read. An inbound connection that errored before its
     * first message escalates its IP through {@link #countInboundNoMessage(String, NTCPConnection, String)}; the connection
     * is recorded as a read error when established or as a failed connect otherwise
     * (marking the peer unreachable if it was an outbound attempt).
     *
     * @param con  the connection that failed
     * @param ioe  the failure cause
     * @param shouldInfo  pre-fetched info level
     * @since 0.9.71+
     */
    private void handleReadError(NTCPConnection con, IOException ioe, boolean shouldInfo) {
        if (con.isInbound() && con.getMessagesReceived() <= 0) {
            byte[] ip = con.getRemoteIP();
            countInboundNoMessage(ip != null ? Addresses.toString(ip).replace("/", "") : null,
                                  con, "IO failure " + ioe);
        } else if (shouldInfo) {
            _log.info("Error reading: " + con + " (" + DataHelper.messageOf(ioe) + ")");
        }
        if (con.isEstablished()) {
            _context.statManager().addRateData("ntcp.readError", 1);
        } else {
            _context.statManager().addRateData("ntcp.connectFailedTimeoutIOE", 1);
            RouterIdentity rem = con.getRemotePeer();
            if (rem != null && !con.isInbound()) {
                _transport.markUnreachable(rem.calculateHash());
            }
        }
        con.closeOnTimeout(connectFailReason(ioe), ioe);
    }

    /**
     * <p>Writes queued data to one connection.
     *
     * @param key the channel's selection key
     */
    private void processWrite(SelectionKey key) {
        Object att = key.attachment();
        if (!(att instanceof NTCPConnection)) {
            if (_log.shouldWarn()) {
                _log.warn("Invalid attachment on write key -> Cancelling key" +
                          (att != null ? " * Attachment: " + att.getClass().getSimpleName() : ""));
            }
            key.cancel();
            return;
        }
        final NTCPConnection con = (NTCPConnection) att;
        processWrite(con, key);
    }

    /**
     * <p>Try to write the queued buffers for the connection.
     * <p>
     * Single-writer contract: this must only be called on the pumper thread
     * (via processWrite(SelectionKey) for OP_WRITE events). Producer threads
     * call {@link #wantsWrite(NTCPConnection)} to register interest; they never write to the socket
     * themselves. This keeps {@link java.nio.channels.SocketChannel#write} strictly single-threaded per
     * connection and removes the _writeLock serialization that previously
     * spanned the whole drain loop (which could stall frame pushes from the
     * writer pool and other connections).
     *
     * @param con the connection whose outbound data is drained
     * @param key the selection key for the OP_WRITE event being processed
     * @return true if OP_WRITE interest was cleared (drain done or connection closed),
     *         false if it was re-set to keep draining
     * @since 0.9.71+ single-writer drain without _writeLock; previously the
     * drain ran under the connection's write lock and was also
     * invoked directly from producer threads
     */
    private boolean processWrite(final NTCPConnection con, final SelectionKey key) {
        boolean rv = false;
        final SocketChannel chan = con.getChannel();
        if (chan == null) {
            con.close();
            key.cancel();
            return true;
        }
        if (!key.isValid()) {
            con.close();
            key.cancel();
            return true;
        }
        try {
            WriteState state;
            do {
                state = writeOneBuffer(con, chan);
            } while (state == WriteState.DRAIN);
            if (state == WriteState.EMPTY && key.isValid()) {
                rv = true;
            }
            if (rv) {
                clearInterest(key, SelectionKey.OP_WRITE);
            } else {
                setInterest(key, SelectionKey.OP_WRITE);
            }
        } catch (CancelledKeyException cke) {
            if (_log.shouldInfo()) _log.info("Error writing on: " + con + " -> Socket channel closed or key cancelled");
            _context.statManager().addRateData("ntcp.writeError", 1);
            con.close();
            rv = true;
        } catch (IOException ioe) {
            if (_log.shouldInfo()) _log.info("Error writing on: " + con + " -> IO Error");
            _context.statManager().addRateData("ntcp.writeError", 1);
            con.close();
            rv = true;
        }
        return rv;
    }

    /**
     * <p>Progress of a single write-buffer drain step.
     * @since 0.9.71+
     */
    enum WriteState {
        /** <p>The head buffer was fully flushed; pull the next one. */
        DRAIN,
        /** <p>No more queued buffers; the queue is exhausted. */
        EMPTY,
        /** <p>Socket would block or a partial write remains; stay write-interested. */
        BLOCKED
    }

    /**
     * <p>Write one queued buffer to the socket. Empty head buffers are discarded and
     * the drain continues; a zero-byte write means the socket buffer is full and the
     * caller must keep OP_WRITE interest.
     * <p>Buffers are returned to the pool once their frame is fully flushed. Only
     * the fixed-size NTCP2 frame class re-enters the pool; smaller handshake and
     * termination buffers are left alone. The release happens on the pumper thread
     * immediately after {@link NTCPConnection#removeWriteBuf} so a frame array can
     * never be reused while any producer still references it.
     *
     * @param con  the connection being drained
     * @param chan  the connection's socket channel
     * @return the {@link WriteState} governing the next step in the drain loop
     * @throws IOException if the channel write fails
     * @since 0.9.71+
     */
    static WriteState writeOneBuffer(NTCPConnection con, SocketChannel chan) throws IOException {
        ByteBuffer buf = con.getNextWriteBuf();
        if (buf == null) {
            return WriteState.EMPTY;
        }
        if (buf.remaining() <= 0) {
            con.removeWriteBuf(buf);
            releaseDrainedWriteBuf(buf);
            return WriteState.DRAIN;
        }
        int written = chan.write(buf);
        if (written == 0) {
            // The buffer still holds the whole frame - an empty head buffer is
            // drained above, before any write - so the socket buffer is full.
            return WriteState.BLOCKED;
        }
        if (buf.remaining() > 0) {
            return WriteState.BLOCKED;
        }
        con.removeWriteBuf(buf);
        releaseDrainedWriteBuf(buf);
        return WriteState.DRAIN;
    }

    /**
     * <p>Return a fully drained NTCP2 frame buffer to the pool.
     * <p>Invoked from {@link #writeOneBuffer} on the pumper thread right after the
     * buffer leaves the connection's write queue. Only arrays of the pooled
     * {@link #WRITE_BUFSIZE} class are returned; everything else (handshake,
     * termination, and legacy buffers) is ignored.
     *
     * @param buf the drained buffer, wrapped around a frame array
     * @since 0.9.71+
     */
    static void releaseDrainedWriteBuf(ByteBuffer buf) {
        if (buf != null && buf.hasArray()) {
            releaseWriteBuf(buf.array());
        }
    }

    /** <p>Most messages written in one pass. */
    private static final int MAX_BATCH = SystemVersion.isSlow() ? 1024 : 16384;

    /** <p>Runs the periodic events queued for the pumper thread. */
    private void runDelayedEvents() {
        boolean debug = _log.shouldDebug();
        boolean warn = _log.shouldWarn();
        processReadRequests(debug, warn);
        processWriteRequests(debug, warn);
        processServerSocketRegistrations(debug, warn);
        processOutboundConnectionRegistrations(debug, warn);
        long now = System.currentTimeMillis();
        if (_lastExpired + 1000 <= now) {
            expireTimedOut();
            _lastExpired = now;
        }
    }

    /**
     * <p>Registers connections that asked to be read.
     *
     * @param debug true for debug logging
     * @param warn true to log slow passes
     */
    private void processReadRequests(boolean debug, boolean warn) {
        NTCPConnection con;
        int count = 0;
        while (count++ < MAX_BATCH && (con = _wantsRead.poll()) != null) {
            if (con.isClosed()) continue;
            SelectionKey key = con.getKey();
            if (key == null || !key.isValid()) {
                con.close();
                continue;
            }
            try {
                setInterest(key, SelectionKey.OP_READ);
            } catch (CancelledKeyException cke) {
                if (debug) _log.debug("Cancelled key during read registration for " + con, cke);
                con.close();
            } catch (IllegalArgumentException iae) {
                if (warn) _log.warn("Registering interest in reading failed -> Closing connection" +
                                    " * " + con.shortTag() + Log.errorWords(iae));
                con.close();
            }
        }
    }

    /**
     * <p>Registers connections that asked to be written to.
     *
     * @param debug true for debug logging
     * @param warn true to log slow passes
     */
    private void processWriteRequests(boolean debug, boolean warn) {
        if (_wantsWrite.isEmpty()) return;
        for (Iterator<NTCPConnection> iter = _wantsWrite.iterator(); iter.hasNext(); ) {
            NTCPConnection con = iter.next();
            iter.remove();
            if (con.isClosed()) continue;
            SelectionKey key = con.getKey();
            if (key == null || !key.isValid()) {
                con.close();
                continue;
            }
            try {
                setInterest(key, SelectionKey.OP_WRITE);
            } catch (CancelledKeyException cke) {
                if (debug) _log.debug("Cancelled key during write registration for " + con, cke);
                con.close();
            } catch (IllegalArgumentException iae) {
                if (warn) _log.warn("Registering interest in writing failed -> Closing connection" +
                                    " * " + con.shortTag() + Log.errorWords(iae));
                con.close();
            }
        }
    }

    /**
     * <p>Registers new listening channels with the selector.
     *
     * @param debug true for debug logging
     * @param warn true to log slow passes
     */
    private void processServerSocketRegistrations(boolean debug, boolean warn) {
        ServerSocketChannel chan;
        int count = 0;
        while (count++ < MAX_BATCH && (chan = _wantsRegister.poll()) != null) {
            try {
                SelectionKey key = chan.register(_selector, SelectionKey.OP_ACCEPT);
                key.attach(chan);
            } catch (ClosedChannelException cce) {
                if (debug) _log.debug("Error registering server socket", cce);
                else if (warn) _log.warn("Error registering server socket: " + DataHelper.messageOf(cce));
            }
        }
    }

    /**
     * <p>Registers new outbound channels with the selector.
     *
     * @param debug true for debug logging
     * @param warn true to log slow passes
     */
    private void processOutboundConnectionRegistrations(boolean debug, boolean warn) {
        NTCPConnection con;
        int count = 0;
        while (count++ < MAX_BATCH && (con = _wantsConRegister.poll()) != null) {
            if (con.isClosed()) continue;
            final SocketChannel schan = con.getChannel();
            if (schan == null) continue;
            try {
                SelectionKey key = schan.register(_selector, SelectionKey.OP_CONNECT);
                key.attach(con);
                con.setKey(key);
                RouterAddress naddr = con.getRemoteAddress();
                if (naddr == null || naddr.getPort() <= 0 || naddr.getIP() == null) {
                    throw new IOException("Invalid NTCP address: " + naddr);
                }
                InetSocketAddress saddr = new InetSocketAddress(InetAddress.getByAddress(naddr.getIP()), naddr.getPort());
                if (schan.connect(saddr)) {
                    setInterest(key, SelectionKey.OP_READ);
                    processConnect(key);
                }
            } catch (IOException | UnresolvedAddressException e) {
                if (debug) {
                    _log.debug("[NTCP] Failed outbound connection to " + con.getRemotePeer(), e);
                }
                con.closeOnTimeout(connectFailReason(e), e);
                RouterIdentity remote = con.getRemotePeer();
                if (remote != null) {
                    _transport.markUnreachable(remote.calculateHash());
                }
                _context.statManager().addRateData("ntcp.connectFailedTimeoutIOE", 1);
                recordFailedOutbound(con.getRemotePeer());
            } catch (CancelledKeyException cke) {
                if (debug) _log.debug("Cancelled key during connect to " + con.getRemotePeer(), cke);
                con.close();
            } catch (Exception e) {
                boolean isNetworkingError = classifyConnectException(e) == ConnectErrorKind.NETWORK;
                if (debug) {
                    _log.debug("[NTCP] " + (isNetworkingError ? "Connection setup error" : "Unexpected error") +
                              " during outbound registration for " + con.getRemotePeer(), e);
                } else if (warn && !isNetworkingError) {
                    _log.warn("[NTCP] Outbound registration error for " +
                              con.getRemotePeer() + ": " +
                              e.getClass().getSimpleName() +
                              " - " + DataHelper.messageOf(e));
                }
                if (isNetworkingError) {
                    _transport.markUnreachable(con.getRemotePeer().calculateHash());
                }
                con.close();
            }
        }
    }

    /**
     * <p>How a thrown exception from outbound connect setup should be treated.
     * @since 0.9.71+
     */
    enum ConnectErrorKind {
        /** <p>Transport-level failure: the peer should be marked unreachable. */
        NETWORK,
        /** <p>Unexpected internal error: the connection is closed but the peer stays reachable. */
        OTHER
    }

    /**
     * <p>Classify an exception thrown during outbound connect setup. Genuine
     * channel-state failures from the socket layer (already-connected, connect
     * pending, not-yet-connected) mean the peer or the connect attempt is at
     * fault and the peer should be marked unreachable. Anything else - local
     * configuration misuse (blocking-mode channel), invalid arguments, or an
     * internal defect - only tears down the local connection so an internal bug
     * never blames (and blacks out) a healthy remote peer.
     * <p>Classified by exception type rather than class-name substrings: name
     * matching silently misreads e.g. NotYetConnectedException as OTHER and
     * blames a peer for a local IllegalBlockingModeException.
     *
     * @param e  the exception to classify (never null)
     * @return the {@link ConnectErrorKind} for this exception
     * @since 0.9.71+
     */
    static ConnectErrorKind classifyConnectException(Exception e) {
        if (e instanceof AlreadyConnectedException ||
            e instanceof ConnectionPendingException ||
            e instanceof NotYetConnectedException) {
            return ConnectErrorKind.NETWORK;
        }
        return ConnectErrorKind.OTHER;
    }

    /**
     * <p>Record the given IP as blocked.
     *
     * @param ip the 4 or 16 byte address to count as blocked, null is ignored
     */
    public void blockIP(byte[] ip) {
        if (ip == null) return;
        String ba = Addresses.toString(ip);
        _blockedIPs.increment(ba);
    }

    /**
     * <p>Track failed inbound handshake for diagnostic stats.
     * Handshake timeouts on the open internet are network noise, not hostile,
     * so we do not ban for them.
     *
     * @param ip source IP address (tracked for stats only)
     * @param hash optional router hash if available
     */
    public void trackFailedInboundHandshake(byte[] ip, Hash hash) {
        if (ip == null) return;
        _context.statManager().addRateData("ntcp.inboundEstablishFailed", 1);
    }

    /**
     * <p>Track failed inbound handshake with invalid encryption and ban if too many failures.
     * Ban reason: "Invalid encryption".
     * @param ip byte array IP address
     * @param hash optional router hash if available
     */
    public void trackInvalidEncryption(byte[] ip, Hash hash) {
        if (ip == null) return;
        String ba = Addresses.toString(ip);
        int count = _failedInboundEncryption.increment(ba);
        if (count >= 5) {
            _failedInboundEncryption.clear(ba);
            BanLogger bl = BanLogger.getInstance();
            if (bl != null) {
                bl.logBan(hash, ba, "Invalid encryption", 60 * 60 * 1000L);
            }
        }
    }

    /**
     * <p>Track failed inbound handshake (IP only, no hash).
     *
     * @param ip the 4 or 16 byte source address, null is ignored
     */
    public void trackFailedInboundHandshake(byte[] ip) {
        trackFailedInboundHandshake(ip, null);
    }

    /** <p>When idle connections were last expired. */
    private long _lastExpired;
    /** <p>Closes connections that have been idle too long. */
    private void expireTimedOut() {
        _transport.expireTimedOut();
    }

    /**
     * <p>The idle timeout for connections.
     * @return the idle timeout
     */
    public long getIdleTimeout() {
        return _expireIdleWriteTime;
    }

    /**
     * <p>Selector loop delay in milliseconds.
     *
     * @return the base delay the pumper relaxes toward
     */
    public static long getSelectorLoopDelay() { return _selectorLoopDelay; }

    /**
     * <p>Max idle loop rate in loops per second.
     *
     * @return the ceiling on idle selector iterations per second
     */
    public static int getMaxIdleLps() { return _maxIdleLps; }

    /**
     * <p>Max idle loop rate in loops per second, bounded 1-5000.
     * The pumper enforces this as a minimum idle iteration time (1e9 / rate),
     * capping idle busy-spin even when selector wakeups defeat the timeout.
     *
     * @param lps the requested idle loop rate, clamped to 1-5000
     */
    public static void setMaxIdleLps(int lps) {
        _maxIdleLps = Math.max(MIN_MAX_IDLE_LPS, Math.min(MAX_MAX_IDLE_LPS, lps));
    }

    /**
     * <p>Selector loop delay, bounded 1 to {@link #SELECTOR_BASE_DELAY_CEILING} ms.
     * Updates the base delay the pumper relaxes toward and raises the live
     * delay immediately so Tuner-driven increases take effect without waiting
     * for the pumper's own 60s ramp.
     *
     * @param ms the requested base delay, clamped to 1-SELECTOR_BASE_DELAY_CEILING ms
     */
    public static void setSelectorLoopDelay(long ms) {
        long v = Math.max(1, Math.min(SELECTOR_BASE_DELAY_CEILING, ms));
        _selectorLoopDelay = v;
        if (_currentDelay < v)
            _currentDelay = v;
    }

    /**
     * <p>Failsafe iteration frequency in milliseconds.
     *
     * @return how often the failsafe iteration runs
     */
    public static long getFailsafeIterationFreq() { return _failsafeIterationFreq; }

    /**
     * <p>Failsafe iteration frequency, bounded by MIN-MAX.
     *
     * @param ms the requested interval, clamped to the supported range
     */
    public static void setFailsafeIterationFreq(long ms) { _failsafeIterationFreq = Math.max(MIN_FAILSAFE_FREQ, Math.min(MAX_FAILSAFE_FREQ, ms)); }

    /**
     * <p>Interest operations on the given selection key.
     *
     * @param key the selector key to add the interest to, ignored if invalid
     * @param op the SelectionKey interest operations to add
     */
    public static void setInterest(SelectionKey key, int op) throws CancelledKeyException {
        if (key == null || !key.isValid()) return;
        synchronized (key) {
            int old = key.interestOps();
            if ((old & op) == 0)
                key.interestOps(old | op);
        }
    }

    /**
     * <p>Clear the given interest operation on the selection key.
     *
     * @param key the selector key to remove the interest from, ignored if invalid
     * @param op the SelectionKey interest operations to remove
     */
    public static void clearInterest(SelectionKey key, int op) throws CancelledKeyException {
        if (key == null || !key.isValid()) return;
        synchronized (key) {
            int old = key.interestOps();
            if ((old & op) != 0)
                key.interestOps(old & ~op);
        }
    }
}

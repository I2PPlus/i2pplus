package net.i2p.router.tunnel;

import java.util.Iterator;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.util.CoDelBlockingQueue;
import net.i2p.router.util.CoDelPriorityBlockingQueue;
import net.i2p.util.SystemVersion;

/**
 * <p>This class represents a tunnel gateway with multiple hops that accepts messages,
 * then coalesces and fragments them before sending them down the tunnel.
 * <p>
 * The processing flow is:
 * <ol>
 * <li>add an I2NPMessage (and optionally, the target router or tunnel)</li>
 * <li>messages queue in this PumpedTunnelGateway's internal _prequeue</li>
 * <li>QueuePreprocessor pulls PendingGatewayMessages from _prequeue and processes them</li>
 * <li>Fragments are sent to Sender, encrypted, and delivered to the Receiver</li>
 * <li>Receiver directs the message to the next tunnel hop or endpoint</li>
 * </ol>
 * <p>
 * This class uses specialized CoDel queues to manage queue delays and bufferbloat.
 * The outbound gateway uses a priority queue, while inbound uses a bounded non-priority queue.
 * <p>
 * Thread safety:
 * <ul>
 * <li>_prequeue is a thread-safe blocking queue managing pending messages</li>
 * <li>_queue is synchronized for modifications and preprocessing</li>
 * <li>Expiration pruning is done outside locks to minimize contention</li>
 * <li>The {@link #pump} method is safe for concurrent invocation by pumper threads</li>
 * </ul>
 */
class PumpedTunnelGateway extends TunnelGateway {
    /** <p>Messages waiting to enter the tunnel queue. */
    private final BlockingQueue<PendingGatewayMessage> _prequeue;
    /** <p>The thread pumping messages into the tunnel. */
    private final TunnelGatewayPumper _pumper;
    /** <p>Whether this gateway is inbound (vs outbound). */
    public final boolean _isInbound;
    /** <p>The hash of the next hop. */
    private final Hash _nextHop;
    /**
     * <p>Gateway queue depths observed since the last flush, reported as one
     * mean sample per pump rather than one sample per message.  The stat is a
     * level the Tuner and the graphs read as a per-period average, so the
     * mean is the same quantity; sampling it per message cost a stat lookup
     * and one monitor per rate period for every message enqueued, which on a
     * busy gateway is thousands a second.
     * @since 0.9.71+
     */
    private final RateStatMeanBatch _queueSizeBatch = new RateStatMeanBatch();

    /** <p>Most outbound messages pumped at once. */
    private static volatile int _maxObMsgsPerPump;
    /** <p>Most inbound messages pumped at once. */
    private static volatile int _maxIbMsgsPerPump;
    /** <p>Initial size of the outbound queue. */
    private static final int INITIAL_OB_QUEUE;
    /** <p>Largest size of the inbound queue. */
    private static final int MAX_IB_QUEUE;
    /** <p>True once the stats were created. */
    private static volatile boolean _statsCreated;

    /** <p>Property key for max outbound messages per pump. */
    public static final String PROP_MAX_OB_MSGS_PER_PUMP = "router.pumpMaxOutboundMsgs";
    /** <p>Property key for max inbound messages per pump. */
    public static final String PROP_MAX_IB_MSGS_PER_PUMP = "router.pumpMaxInboundMsgs";
    /** <p>Property key for initial outbound queue size. */
    public static final String PROP_INITIAL_OB_QUEUE = "router.pumpInitialOutboundQueue";
    /** <p>Property key for max inbound queue size. */
    public static final String PROP_MAX_IB_QUEUE = "router.pumpMaxInboundQueue";

    /**
     * <p>The two per-pump caps above, read from the config on a TTL. pump() runs on
     * the gateway pumper loop, one of the busiest in the router, and a property
     * lookup is synchronized. Only the raw override is cached - the effective
     * value is resolved against _maxOb/IBMsgsPerPump at read time, so a Tuner
     * write takes effect immediately and is never clobbered by the refresh.
     *
     * @since 0.9.72+
     */
    private static final long PUMP_CONFIG_REFRESH_MS = 30 * 1000L;
    /** <p>When the two overrides below were last read from the config. */
    private static volatile long _pumpCfgRefreshed;
    /** <p>Cached override of the max outbound messages per pump, null for no override. */
    private static volatile Integer _cachedObMsgsProp;
    /** <p>Cached override of the max inbound messages per pump, null for no override. */
    private static volatile Integer _cachedIbMsgsProp;

    /**
     * <p>Re-read the two raw per-pump overrides at most once per
     * PUMP_CONFIG_REFRESH_MS. A value that does not parse is cached as no override,
     * leaving the computed default in force rather than poisoning the cache.
     *
     * @param ctx the context to read the two properties from
     */
    private static void refreshPumpConfig(RouterContext ctx) {
        long now = ctx.clock().now();
        if (now - _pumpCfgRefreshed < PUMP_CONFIG_REFRESH_MS)
            return;
        String ob = ctx.getProperty(PROP_MAX_OB_MSGS_PER_PUMP, null);
        String ib = ctx.getProperty(PROP_MAX_IB_MSGS_PER_PUMP, null);
        // A malformed value falls back to the computed default, as getProperty(int)
        // does, rather than poisoning the cache with a parse failure
        try {
            _cachedObMsgsProp = ob != null ? Integer.valueOf(ob.trim()) : null;
        } catch (NumberFormatException nfe) {
            _cachedObMsgsProp = null;
        }
        try {
            _cachedIbMsgsProp = ib != null ? Integer.valueOf(ib.trim()) : null;
        } catch (NumberFormatException nfe) {
            _cachedIbMsgsProp = null;
        }
        _pumpCfgRefreshed = now;
    }

    static {
        int cores = SystemVersion.getCores();
        long maxMem = SystemVersion.getMaxMemory();

        // Scale max messages per pump based on cores
        _maxObMsgsPerPump = SystemVersion.isSlow() ? 64 : Math.max(256, cores * 32);
        _maxIbMsgsPerPump = SystemVersion.isSlow() ? 32 : Math.max(128, cores * 16);

        // Scale queues based on memory
        if (maxMem < 256 * 1024 * 1024L) {
            INITIAL_OB_QUEUE = 64;
            MAX_IB_QUEUE = 1024;
        } else if (maxMem < 512 * 1024 * 1024L) {
            INITIAL_OB_QUEUE = 256;
            MAX_IB_QUEUE = 2048;
        } else {
            INITIAL_OB_QUEUE = 512;
            MAX_IB_QUEUE = 4096;
        }
    }

    /**
     * <p>The cap the pump applies to outbound messages, read once per pump pass so a
     * single busy iteration cannot monopolise the thread.
     *
     * @return the cap on outbound messages handled in one pump iteration, 8 to 1024
     * @since 0.9.70+
     */
    public static int getMaxObMsgsPerPump() { return _maxObMsgsPerPump; }

    /**
     * <p>The maximum outbound messages per pump.
     * @param val the requested cap, clamped into the range 8 to 1024
     * @since 0.9.70+
     */
    public static void setMaxObMsgsPerPump(int val) { _maxObMsgsPerPump = Math.max(8, Math.min(1024, val)); }

    /**
     * <p>The maximum inbound messages per pump.
     * @return the max ib msgs per pump
     * @since 0.9.70+
     */
    public static int getMaxIbMsgsPerPump() { return _maxIbMsgsPerPump; }

    /**
     * <p>The maximum inbound messages per pump.
     * @param val the requested cap, clamped into the range 8 to 1024
     * @since 0.9.70+
     */
    public static void setMaxIbMsgsPerPump(int val) { _maxIbMsgsPerPump = Math.max(8, Math.min(1024, val)); }

    /**
     * <p>A gateway for a single tunnel hop.
     * <p>
     * Outbound gateways use an unbounded priority queue;
     * inbound gateways use a bounded blocking queue.
     *
     * @param context RouterContext supplying the stat manager and clock the
     *                gateway queues are built against
     * @param preprocessor QueuePreprocessor responsible for preprocessing messages
     * @param sender Sender responsible for encrypting and delivering messages
     * @param receiver Receiver that consumes encrypted messages for forwarding
     * @param pumper TunnelGatewayPumper managing pumping threads
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public PumpedTunnelGateway(RouterContext context, QueuePreprocessor preprocessor,
                               Sender sender, Receiver receiver, TunnelGatewayPumper pumper) {
        super(context, preprocessor, sender, receiver);
        if (!_statsCreated) {
            synchronized (PumpedTunnelGateway.class) {
                if (!_statsCreated) {
                    context.statManager().createRequiredRateStat("tunnel.dropGatewayOverflowOB",
                        "Outbound gateway queue overflow drops", "Tunnels [Participating]",
                        new long[] { 60*1000, 10*60*1000, 60*60*1000 });
                    context.statManager().createRequiredRateStat("tunnel.dropGatewayOverflowIB",
                        "Inbound gateway queue overflow drops", "Tunnels [Participating]",
                        new long[] { 60*1000, 10*60*1000, 60*60*1000 });
                    context.statManager().createRequiredRateStat("tunnel.obgw.queueSize",
                        "Outbound gateway queue depth", "Tunnels [Participating]",
                        new long[] { 60*1000, 10*60*1000, 60*60*1000 });
                    context.statManager().createRequiredRateStat("tunnel.ibgw.queueSize",
                        "Inbound gateway queue depth", "Tunnels [Participating]",
                        new long[] { 60*1000, 10*60*1000, 60*60*1000 });
                    context.statManager().createRequiredRateStat("codel.OBGW.delay",
                        CoDelPriorityBlockingQueue.delayDescription("OBGW"),
                        "Tunnels [Participating]",
                        new long[] { 60*1000, 10*60*1000, 60*60*1000 });
                    // codel.IBGW.delay is live even though no source file names it literally.
                    // The inbound gateway builds a CoDelBlockingQueue(context, "IBGW"), which
                    // composes "codel." + name + ".delay" at construction and emits it on every
                    // dequeue. A grep for the literal therefore finds no emitter and reports the
                    // stat dead - it was removed on that basis once, which silently discarded
                    // every inbound queue-delay measurement. Pair it with OBGW above: the two
                    // queues are the same class family on the two directions, and neither name
                    // is ever written out in full.
                    context.statManager().createRequiredRateStat("codel.IBGW.delay",
                        CoDelPriorityBlockingQueue.delayDescription("IBGW"),
                        "Tunnels [Participating]",
                        new long[] { 60*1000, 10*60*1000, 60*60*1000 });
                    context.statManager().createRequiredRateStat("tunnel.dropGatewayOverflow",
                        "Gateway queue overflow (combined OB+IB)", "Tunnels [Participating]",
                        new long[] { 60*1000, 10*60*1000, 60*60*1000 });
                    _statsCreated = true;
                }
            }
        }
        if (getClass() == PumpedTunnelGateway.class) {
            // Outbound gateway uses priority queue
            _prequeue = new CoDelPriorityBlockingQueue(context, "OBGW",
                    context.getProperty(PROP_INITIAL_OB_QUEUE, INITIAL_OB_QUEUE));
            _isInbound = false;
        } else {
            // Inbound gateway uses bounded blocking queue
            _prequeue = new CoDelBlockingQueue<>(context, "IBGW",
                    context.getProperty(PROP_MAX_IB_QUEUE, MAX_IB_QUEUE));
            _isInbound = true;
        }
        _nextHop = receiver.getSendTo();
        _pumper = pumper;
    }

    /**
     * <p>Adds a message to be sent down the tunnel.
     * If the prequeue is full, the message is dropped and a statistic is updated.
     * <p>
     * This method is optimized for outbound gateways and called by TPTG for inbound.
     *
     * @param msg the message to send
     * @param toRouter optional target router
     * @param toTunnel optional target tunnel
     * @return true if the message was accepted, false if the prequeue is full
     */
    @Override
    public boolean add(I2NPMessage msg, Hash toRouter, TunnelId toTunnel) {
        OutboundGatewayMessage cur = new OutboundGatewayMessage(msg, toRouter, toTunnel);
        if (_log.shouldDebug()) {
            _log.debug("Outbound PumpedTunnelGateway added [Type " + msg.getType() + "] at priority: " + cur.getPriority());
        }
        return add(cur);
    }

    /**
     * <p>Adds a PendingGatewayMessage to the prequeue and notifies the pumper to process it.
     *
     * @param cur the PendingGatewayMessage to add
     * @return true if the message was accepted, false if the prequeue is full
     */
    protected boolean add(PendingGatewayMessage cur) {
        if (_prequeue.offer(cur)) {
            _messagesSent++;
            _pumper.wantsPumping(this);
            _queueSizeBatch.add(_prequeue.size());
            return true;
        } else {
            _context.statManager().addRateData("tunnel.dropGatewayOverflow", 1);
            if (_isInbound)
                _context.statManager().addRateData("tunnel.dropGatewayOverflowIB", 1);
            else
                _context.statManager().addRateData("tunnel.dropGatewayOverflowOB", 1);
            return false;
        }
    }

    /**
     * <p>Pumps messages from the internal prequeue into the processing queue.
     * <p>
     * This method tries to drain a bounded number of messages from _prequeue into the provided queueBuf,
     * then adds them to the internal _queue for preprocessing and fragmentation.
     * <p>
     * Expired messages are removed after preprocessing, outside the synchronization block, to reduce contention.
     *
     * @param queueBuf an empty list used as a temporary buffer for messages (will be cleared before return)
     * @return true if there are still messages remaining in _prequeue and the caller should requeue this gateway
     */
    public boolean pump(List<PendingGatewayMessage> queueBuf) {
        // Report the queue depths observed since the last pump before anything
        // can return early, so an idle pump still clears the accumulator.
        if (_isInbound)
            _queueSizeBatch.flush(_context, "tunnel.ibgw.queueSize");
        else
            _queueSizeBatch.flush(_context, "tunnel.obgw.queueSize");

        // Adjust max messages per pump based on backlog and system load
        int max;
        boolean backlogged = _context.commSystem().isBacklogged(_nextHop);

        if (backlogged && _log.shouldInfo()) {
            _log.info("Next hop backlogged -> Throttling the pump" +
                      "\n* Gateway: " + (_isInbound ? "inbound" : "outbound") +
                      " * Next hop: [" + _nextHop.toShortBase64() + "]" +
                      " * Queued: " + _prequeue.size() + " messages");
        }

        if (backlogged) {
            // Scale with queue depth: minimum 2, up to 1/10 of pending messages
            int pending = _prequeue.size();
            max = _isInbound ? Math.max(1, pending / 20) : Math.max(2, pending / 10);
        } else {
            refreshPumpConfig(_context);
            Integer ob = _cachedObMsgsProp;
            Integer ib = _cachedIbMsgsProp;
            max = _isInbound
                    ? (ib != null ? ib.intValue() : _maxIbMsgsPerPump)
                    : (ob != null ? ob.intValue() : _maxObMsgsPerPump);
        }

        _prequeue.drainTo(queueBuf, max);
        if (queueBuf.isEmpty()) {
            return false;
        }

        boolean moreMessagesExist = !_prequeue.isEmpty();

        final boolean debug = _log.shouldDebug();
        long startTime = debug ? _context.clock().now() : 0;

        synchronized (_queue) {
            _queue.addAll(queueBuf);
            if (debug) {
                _log.debug("Added before direct flush preprocessing for " + toString() + ":\n* " + _queue);
            }
            _preprocessor.preprocessQueue(_queue, _sender, _receiver);
            if (debug) {
                long afterPreprocess = _context.clock().now();
                if (afterPreprocess - startTime > 0) {
                    _log.debug("Preprocessing took " + (afterPreprocess - startTime) + " ms");
                }
            }
            _lastFlush = _context.clock().now();
            // Prune expired messages while holding the lock — only the pumper
            // thread accesses _queue, so there is no contention and the separate
            // synchronized block in pruneExpiredMessages() is pure overhead.
            if (!_queue.isEmpty()) {
                long now = _context.clock().now();
                long expirationCutoff = now - Router.CLOCK_FUDGE_FACTOR;
                Iterator<PendingGatewayMessage> it = _queue.iterator();
                while (it.hasNext()) {
                    PendingGatewayMessage m = it.next();
                    if (m.getExpiration() < expirationCutoff) {
                        if (debug) {
                            _log.debug("Expiring message from queue: " + m);
                        }
                        it.remove();
                    }
                }
            }
        }

        queueBuf.clear();

        if (debug) {
            long endTime = _context.clock().now();
            _log.debug("Total pump processing time for " + toString() + ": " + (endTime - startTime) + "ms");
        }

        if (moreMessagesExist && _log.shouldInfo()) {
            _log.info("Messages remain for the next hop -> Pumping again" +
                      "\n* Gateway: " + (_isInbound ? "inbound" : "outbound") +
                      " * Next hop: [" + _nextHop.toShortBase64() + "]" +
                      " * Pre-queue: " + _prequeue.size() + " messages" +
                      " * Backlogged: " + (backlogged ? "Yes" : "No"));
        }

        return moreMessagesExist;
    }

}

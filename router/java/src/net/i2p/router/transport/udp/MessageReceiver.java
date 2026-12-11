package net.i2p.router.transport.udp;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.data.ByteArray;
import net.i2p.data.i2np.DatabaseStoreMessage;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.I2NPMessageException;
import net.i2p.data.i2np.I2NPMessageHandler;
import net.i2p.data.i2np.I2NPMessageImpl;
import net.i2p.router.RouterContext;
import net.i2p.router.Tuner;
import net.i2p.router.BanLogger;
import net.i2p.router.util.CoDelBlockingQueue;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.ThreadNames;
import net.i2p.router.util.CoDelPriorityBlockingQueue;

/**
 * Pull fully completed fragments off the {@link InboundMessageFragments} queue,
 * parse 'em into I2NPMessages, and stick them on the
 * {@link net.i2p.router.InNetMessagePool} by way of the {@link UDPTransport}.
 * <p>
 * Supports dynamic thread count adjustment via {@link #setThreadCount(int)}.
 * @since 0.9.14 (dynamic resizing since 0.9.70+)
 */
class MessageReceiver {
    /** The router context. */
    private final RouterContext _context;
    /** Logger for the message receiver. */
    private final Log _log;
    /** The transport the messages belong to. */
    private final UDPTransport _transport;
    /** Logger recording the banned peers. */
    private final BanLogger _banLogger;
    /** List of messages (InboundMessageState) fully received but not interpreted yet. */
    private final BlockingQueue<InboundMessageState> _completeMessages;
    /** True while the receiver threads keep running. */
    private volatile boolean _alive;
    /** Number of receiver threads. */
    private static volatile int _threadCount = SystemVersion.isSlow() ? 2 : 3;
    /** Receiver threads currently reading. */
    private final AtomicInteger _activeRunners = new AtomicInteger();
    /** Messages being processed right now. */
    private final AtomicInteger _processingCount = new AtomicInteger();
    /** Queue entry that stops a receiver thread. */
    private static final long POISON_IMS = -99999999999L;
    /** Fewest receiver threads allowed. */
    private static final int MIN_THREADS = 2;
    /** Most receiver threads allowed. */
    private static final int MAX_THREADS = 16;
    /** Numbers for the receiver threads, harvested back when a runner stops. */
    private static final ThreadNames.Pool _threadNames = new ThreadNames.Pool();

    /**
     * Stem of every receiver thread's name. The Tuner attributes CPU time to
     * transport stages by matching live thread names against this stem, and it
     * scales this pool from that figure, so the stem here and the Tuner's stage
     * table are one fact, not two that can drift.
     *
     * @since 0.9.72+
     */
    public static final String THREAD_NAME_PREFIX = "UDPMsgRX";

    /**
     * Creates the completed-message queue, sized from available memory, and registers its rate stats.
     * @param ctx the router context, used for the log, the rate stats, and peer banning
     * @param transport the UDP transport that parsed messages are handed back to
     */
    public MessageReceiver(RouterContext ctx, UDPTransport transport) {
        _context = ctx;
        _log = ctx.logManager().getLog(MessageReceiver.class);
        _transport = transport;
        _banLogger = new BanLogger();
        _banLogger.initialize(ctx);
        long maxMemory = SystemVersion.getMaxMemory();
        int qsize = Math.max(64, Math.min(512, (int)(maxMemory / (32 * 1024 * 1024L))));
        _completeMessages = new CoDelBlockingQueue<>(ctx, "UDP-MessageReceiver", qsize);
        _context.statManager().createRequiredRateStat("udp.inboundExpired", "Number of inbound messages expired before receipt", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRequiredRateStat("udp.msgRx.queueSize", "UDP message receiver queue depth", "Transport [UDP]", UDPTransport.RATES);
        _context.statManager().createRequiredRateStat("codel.UDP-MessageReceiver.delay",
            CoDelPriorityBlockingQueue.delayDescription("UDP-MessageReceiver"),
            "Transport [UDP]", UDPTransport.RATES);
        _alive = true;
    }

    /**
     * Returns the current target thread count.
     * @return the thread count
     * @since 0.9.70+
     */
    public static int getThreadCount() { return _threadCount; }

    /**
     * Returns the current queue depth of the message receiver.
     * @return the queue size
     * @since 0.9.70+
     */
    public int getQueueSize() { return _completeMessages.size(); }

    /**
     * Returns the number of runners actively processing messages (not parked on take()).
     * @return the processing count
     * @since 0.9.70+
     */
    public int getProcessingCount() { return _processingCount.get(); }

    /**
     * Message receiver pool utilization as a ratio (0.0-1.0).
     * Returns NaN if not started.
     * @return in-flight messages divided by receiver threads, or NaN before
     *         any thread is running
     * @since 0.9.70+
     */
    public double getUtilization() {
        int count = _threadCount;
        return count > 0 ? (double) _processingCount.get() / count : Double.NaN;
    }

    /**
     * Returns the maximum capacity of the message receiver queue.
     * @return the queue capacity
     * @since 0.9.70+
     */
    public int getQueueCapacity() { return _completeMessages.size() + _completeMessages.remainingCapacity(); }

    /**
     * The target thread count. Takes effect immediately — excess threads
     * will exit, new threads will be started if needed.
     * @param count the requested number of processing threads, clamped into the range 2 to 16
     * @since 0.9.70+
     */
    public static void setThreadCount(int count) {
        _threadCount = Math.max(MIN_THREADS, Math.min(MAX_THREADS, count));
    }

    /**
     * Start the receiver threads.
     */
    public synchronized void startup() {
        _alive = true;
        int count = _threadCount;
        for (int i = 0; i < count; i++) {
            startRunner();
        }
    }

    /** Starts one more receiver thread if needed. */
    private void startRunner() {
        Runner r = new Runner();
        _activeRunners.incrementAndGet();
        _threadNames.i2pThread(r, THREAD_NAME_PREFIX).start();
    }

    /** Thread taking messages off the queue. */
    private class Runner implements Runnable {
        /** Handler processing the messages. */
        private final I2NPMessageHandler _handler;
        /** Builds a runner with its own message handler. */
        Runner() { _handler = new I2NPMessageHandler(_context); }
        /**
         * Run the receive loop.
         */
        @Override
        public void run() { loop(_handler); }
    }

    /**
     * Shut down the receiver threads.
     */
    public synchronized void shutdown() {
        _alive = false;
        _completeMessages.clear();
        // poison all active runners
        for (int i = 0; i < _activeRunners.get(); i++) {
            InboundMessageState ims = new InboundMessageState(_context, POISON_IMS, null);
            _completeMessages.offer(ims);
        }
        // Bounded drain: at most 150ms, and the queue is cleared afterwards
        // whatever is left. The monitor is the receiver's own lifecycle lock -
        // only startup() and shutdown() take it, no packet path does - so holding
        // it across the drain cannot stall a runner.
        for (int i = 1; i <= 5 && !_completeMessages.isEmpty(); i++) {
            try {Thread.sleep(i * 10L);}
            catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        _completeMessages.clear();
        _activeRunners.set(0);
    }

    /**
     * Dynamically adjust thread count. If target is higher than current,
     * start new runners. If lower, poison excess runners.
     *
     * @since 0.9.70+
     */
    void adjustThreads() {
        if (!_alive) return;
        int target = _threadCount;
        int current = _activeRunners.get();
        while (current < target) {
            if (_activeRunners.compareAndSet(current, current + 1)) {
                Runner r = new Runner();
                _threadNames.i2pThread(r, THREAD_NAME_PREFIX).start();
                _log.info("Added MessageReceiver thread, now " + (current + 1) + "/" + target);
                current = _activeRunners.get();
            } else {
                current = _activeRunners.get();
            }
        }
        while (current > target) {
            if (_activeRunners.compareAndSet(current, current - 1)) {
                // signal one runner to exit
                InboundMessageState ims = new InboundMessageState(_context, POISON_IMS, null);
                _completeMessages.offer(ims);
                _log.info("Removing MessageReceiver thread, now " + (current - 1) + "/" + target);
                current = _activeRunners.get();
            } else {
                current = _activeRunners.get();
            }
        }
    }

    /**
     * This queues the message for processing.
     * Processing will call state.releaseResources(), do not access state after calling this.
     * BLOCKING if queue is full.
     * @param state the parsed message state; ownership passes to the receiving thread
     */
    public void receiveMessage(InboundMessageState state) {
        if (_alive) {
            try {_completeMessages.put(state);}
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); _alive = false; }
            _context.statManager().addRateData("udp.msgRx.queueSize", _completeMessages.size());
        }
    }

    /**
     * Main processing loop. Pulls completed messages from the queue, parses them
     * into I2NPMessages, and delivers them to the transport.
     * @param handler the message reader that turns queued bytes into I2NPMessage objects
     */
    void loop(I2NPMessageHandler handler) {
        InboundMessageState message = null;
        ByteArray buf = new ByteArray(new byte[I2NPMessage.MAX_SIZE]);
        while (_alive) {
            Tuner.adjustHandlerPriority();
            int expired = 0;
            long expiredLifetime = 0;
            try {
                while (message == null) {
                    message = _completeMessages.take();
                    if ((message != null) && (message.getMessageId() == POISON_IMS)) {
                        return;
                    }
                    if ((message != null) && (message.isExpired())) {
                        expiredLifetime += message.getLifetime();
                        // Return pooled fragment buffers to the ByteCache before discarding
                        message.releaseResources();
                        message = null;
                        expired++;
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }

            if (expired > 0) {_context.statManager().addRateData("udp.inboundExpired", expired, expiredLifetime);}

            if (message != null) {
                int size = message.getCompleteSize();
                _processingCount.incrementAndGet();
                try {
                    I2NPMessage msg = readMessage(buf, message, handler);
                    if (msg != null) {_transport.messageReceived(msg, null, message.getFrom(), message.getLifetime(), size);}
                } catch (RuntimeException re) {
                    _log.error("Error processing UDP message from " + message.getFrom(), re);
                } finally {
                    _processingCount.decrementAndGet();
                }
                message = null;
            }
        }
    }

    /**
     * Assemble all the fragments into an I2NP message.
     * This calls state.releaseResources(), do not access state after calling this.
     *
     * @param buf temp buffer for convenience
     * @param state the fragments to assemble, released by this call
     * @param handler the handler the assembled message is delivered to
     * @return null on error
     */
    private I2NPMessage readMessage(ByteArray buf, InboundMessageState state, I2NPMessageHandler handler) {
        int sz = state.getCompleteSize();
        try {
            I2NPMessage m;
            int numFragments = state.getFragmentCount();
            if (numFragments > 1) {
                ByteArray[] fragments = state.getFragments();
                int off = 0;
                byte[] data = buf.getData();
                for (int i = 0; i < numFragments; i++) {
                    ByteArray ba = fragments[i];
                    int len = ba.getValid();
                    System.arraycopy(ba.getData(), 0, data, off, len);
                    off += len;
                }
                if (off != sz) {
                    if (_log.shouldWarn()) {
                        _log.warn("Fragment reassembly offset mismatch -> Assembled: " + off +
                                  " bytes * Expected: " + sz + " bytes");
                    }
                    return null;
                }
                m = I2NPMessageImpl.fromRawByteArray(_context, data, 0, sz, handler);
            } else {
                // zero copy for single fragment
                m = I2NPMessageImpl.fromRawByteArray(_context, state.getFragments()[0].getData(), 0, sz, handler);
            }
            m.setUniqueId(state.getMessageId());
            return m;
        } catch (I2NPMessageException ime) {
            // Throttled: a peer can send corrupt reassembled messages at will.
            // The PeerState and InboundMessageState toStrings were a dozen lines.
            _log.warnThrottled("ssu-message-invalid",
                               "SSU message invalid -> Dropping it" +
                               "\n* Peer: [" + state.getFrom().toShortBase64() + "]" +
                               " * MsgID: " + state.getMessageId() +
                               " * Size: " + sz + " bytes" +
                               " * Fragments: " + state.getFragmentCount() +
                               " * Reason: " + ime);
            if (state.getFragments()[0].getData()[0] == DatabaseStoreMessage.MESSAGE_TYPE) {
                PeerState ps = _transport.getPeerState(state.getFrom());
                if (ps != null && ps.getRemotePort() == 65520) {
                    // distinct port of buggy router
                    _transport.sendDestroy(ps, SSU2Util.REASON_BANNED);
                    _transport.dropPeer(ps, true, "Corrupt DSM");
                    _banLogger.logBanForever(state.getFrom(), _context, "Sent corrupt message");
                    _context.banlist().banlistRouterForever(state.getFrom(),
                        "Sent corrupt message");  // don't bother translate
                }
            }
            _context.messageHistory().droppedInboundMessage(state.getMessageId(), state.getFrom(),
                "error: " + ime.toString() + ": " + state.toString());
            return null;
        } catch (RuntimeException e) {
            // e.g. AIOOBE
            if (_log.shouldWarn()) {_log.warn("Error handling a message: " + state, e);}
            _context.messageHistory().droppedInboundMessage(state.getMessageId(), state.getFrom(),
                "error: " + e.toString() + ": " + state.toString());
            return null;
        } finally {state.releaseResources();}
    }

}

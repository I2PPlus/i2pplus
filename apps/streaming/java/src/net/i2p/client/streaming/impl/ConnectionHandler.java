package net.i2p.client.streaming.impl;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import net.i2p.I2PAppContext;
import net.i2p.client.streaming.RouterRestartException;
import net.i2p.data.ByteArray;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.ByteCache;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;
import net.i2p.util.ThreadNames;

/**
 * <p>Receive new connection attempts
 * <p>
 * Use a bounded queue to limit the damage from SYN floods,
 * router overload, or a slow client.
 *
 */
class ConnectionHandler {
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>Logger for the connection handler. */
    private final Log _log;
    /** <p>Cache supplying the packet buffers. */
    private final ByteCache _cache = ByteCache.getInstance(32, 4*1024);
    /** <p>The manager owning this handler. */
    private final ConnectionManager _manager;
    /** <p>Packets waiting to be sent. */
    private final LinkedBlockingDeque<Packet> _synQueue;
    /**
     * <p>When the current inbound SYN rate window opened, 0 before the first SYN.
     * Guarded by {@link #_inboundSynRateLock} along with the count below.
     */
    private long _inboundSynRateWindowStart;
    /** <p>Inbound handshakes started in the current rate window. */
    private int _inboundSynRateCount;
    /** <p>Lock for the inbound SYN rate window and its count. */
    private final Object _inboundSynRateLock = new Object();
    /** <p>The connections waiting for a worker. */
    private final LinkedBlockingQueue<Connection> _resultQueue;
    /** <p>The threads accepting connections. */
    private final List<Thread> _acceptWorkers;
    /**
     * <p>Accept workers that are alive: incremented when one is started, and
     * decremented by the worker itself as its run() ends.
     * <p>The worker owns its own decrement, because a worker in the middle of a
     * SYN outlives the listening period it was started in - the shutdown
     * interrupts it and drops it from the thread list, but its finally runs
     * whenever it gets back to the loop top. A shutdown that also reset this
     * count therefore subtracted live workers from it, and the pool read smaller
     * than it was: a pressure report on a live router named
     * <code>Workers: 1</code> at the moment it added a worker, while two
     * accept-worker threads were logging in the same minutes. Both the scale-up
     * gate and the number of poison packets offered on the way out read this.
     */
    private final AtomicInteger _activeWorkerCount;
    /**
     * <p>How many accept workers the SYN reaper has asked to stand down, because
     * the pool is above the configured count.
     * <p>A count, not a flag: the reaper sets it to the surplus and a worker claims
     * one slot from it, so a pool asked for two and waking at the same instant
     * retires two and not all of its workers. Cleared when a period starts, which
     * starts its pool at the configured count.
     */
    private final AtomicInteger _retireWorkers;
    /** <p>Sequence number of the worker threads. */
    private final AtomicInteger _workerId;
    /** <p>Timer running the reaper tasks. */
    private final SimpleTimer2 _timer;
    /**
     * <p>The one SYN-queue sweeper this handler owns, armed on activation and
     * cancelled on the way out.
     * <p>Held as a field rather than built per activation, because the sweep
     * re-arms itself while the handler is active: an activation that lands
     * before the previous period's sweeper next runs leaves that sweeper alive,
     * and it keeps re-arming for as long as the handler stays active. Measured
     * on a live router, three sweeper instances swept one accept queue in the
     * same window, each expiring and resetting the same SYNs and each making its
     * own scale-up decision off a queue another had already drained.
     * <p>{@code SimpleTimer2.addEvent()} is idempotent while an event is
     * scheduled, so re-arming this instance cannot double-book the timer.
     * @since 0.9.72+
     */
    private final SynReaper _synReaper = new SynReaper();
    /** <p>True while the handler accepts work. */
    private volatile boolean _active;
    /** <p>Explicit per-manager override, or -1 to use the live configured {@link #getAcceptTimeout}.
     * @since 0.9.71+ */
    private volatile int _acceptTimeout = -1;
    /**
     * <p>The listening period this handler is in, replaced rather than cleared when
     * a new one starts, so an acceptor parked across a restart keeps the reason
     * belonging to the period it entered.
     */
    private volatile ListenState _listenState = new ListenState();

    /**
     * <p>Max time a received SYN may sit in the accept queue before {@link #accept} is
     * expected to pull it. If accept() is delayed (busy or slow hosted server),
     * the queued SYN is reset after this window, so it must be long enough to
     * absorb brief stalls without refusing inbound connections. Tunable via
     * {@code i2p.streaming.acceptTimeout} (default: 60000 / 60 seconds). On a congested
     * fabric RTT is commonly 3-10s, so 30s was too short once a SYN actually
     * queued; 60s gives the RTT-aware floor (see {@link #getAdaptiveSynTimeout})
     * headroom to extend on slow-but-alive tunnels without refusing them.
     * The configured value is re-read on every SYN, so changes apply without
     * a restart unless this override is set.
     *
     * @param ms an explicit override, or &lt; 0 to return to the live configured value
     * @since 0.9.71+
     */
    synchronized void setAcceptTimeout(int ms) { _acceptTimeout = ms; }

    /**
     * <p>
     * Live configured accept timeout; re-read each SYN so config changes apply without a restart.
     *
     * @return the i2p.streaming.acceptTimeout property in ms, 60000 if unset
     */
    private int getAcceptTimeout() {
        return _context.getProperty("i2p.streaming.acceptTimeout", 60*1000);
    }

    /** <p>Build success fraction below which the tunnel system is considered stressed. */
    static final double SYN_STRESS_THRESHOLD = 0.40;
    /** <p>Minimum SYN accept-queue timeout (ms) kept even on a genuinely stressed, fast fabric. */
    static final int SYN_STRESS_MIN_TIMEOUT = 10 * 1000;
    /**
     * <p>
     * Default RTT scale factor: the adaptive SYN floor is {@code scale * recentRTT} (capped at the
     * configured timeout) whenever a positive stall is detected. 4 keeps a handshake alive through
     * roughly four round-trips of server/queue latency, matching live 3-10s-RTT fabrics while still
     * failing fast on genuinely dead fast tunnels. Tunable via {@link I2PSocketManagerFull#setRttSynTimeoutScale}.
     */
    static final int SYN_RTT_SCALE_DEFAULT = 4;
    /** <p>Baseline recent-SYN expire rate (percent) that must be exceeded, along with low
     * build success, before the clamp is armed. 100 disables the clamp. */
    static final int SYN_EXPIRE_THRESHOLD_DEFAULT = 60;
    /** <p>Minimum interval between re-sampling tunnel build success (ms). */
    private static final long SYN_STRESS_SAMPLE_INTERVAL = 10 * 1000;
    /** <p>Interval between SYN accept-queue sweeps (ms). Far shorter than any
     * accept timeout, so expiry latency is dominated by the timeout itself. */
    static final long SYN_SWEEP_INTERVAL = 1000;

    /** <p>Default max SYN queue size — large enough to absorb bursts. */
    private static final int DEFAULT_MAX_QUEUE_SIZE = 4096;
    /**
     * <p>Default number of accept worker threads. One worker cannot drain a
     * queue thousands deep on a busy public server (tracker, mail), so
     * every SYN behind it waits the full accept timeout.
     */
    private static final int DEFAULT_ACCEPT_WORKERS = 4;
    /**
     * <p>Ceiling for scale-up under SYN queue pressure, see {@code SynReaper}.
     * Package-visible so the scale-up decision can be tested against its ceiling.
     */
    static final int MAX_ACCEPT_WORKERS = 16;
    /**
     * <p>Property naming how long a blocked {@link #accept} waits for one result
     * before it re-checks whether the handler is still active, ms.
     *
     * @since 0.9.72+
     */
    static final String PROP_ACCEPT_POLL_INTERVAL = "i2p.streaming.acceptPollInterval";

    /**
     * <p>Default for {@link #PROP_ACCEPT_POLL_INTERVAL} (ms). One wakeup a second per
     * waiting thread is nothing next to an accept timeout measured in tens of
     * seconds.
     *
     * @since 0.9.72+
     */
    static final long ACCEPT_POLL_INTERVAL_DEFAULT = 1000;

    /**
     * <p>How long a blocked {@link #accept} waits for one result before it re-checks
     * whether the handler is still active (ms). Nothing is offered to the result
     * queue when the handler stops, so an untimed wait would sleep straight
     * through the shutdown and the caller would never learn the socket closed.
     * <p>A property rather than a constant because the interval is also the
     * latency at which a caller learns its listening period ended, and a test that
     * asserts that wakeup should not have to spend a second per case to see it.
     *
     * @return the interval, at least 1ms so a poll is never untimed
     * @since 0.9.72+
     */
    long acceptPollIntervalMs() {
        return Math.max(1, _context.getProperty(PROP_ACCEPT_POLL_INTERVAL, ACCEPT_POLL_INTERVAL_DEFAULT));
    }

    /**
     * <p>This is both SYNs and subsequent packets, and with an initial window size of 12,
     * this is a backlog of 5 to 64 Syns, which seems like plenty for now
     * Don't make this too big: removal of an expired entry is O(queue size), so
     * a sweep that reaps the whole queue is O(n**2) - sortof.
     * <p>Read from {@code i2p.streaming.maxQueueSize} on every call, so a config
     * change applies without a restart. The Tuner's override
     * ({@link I2PSocketManagerFull#getMaxSYNQueueSize()}) is checked first, so a
     * change on the tuning page takes effect on the next SYN.
     * @return the max queue size
     */
    private int getMaxQueueSize() {
        // API override first, then config: see I2PSocketManagerFull.getMaxSYNQueueSize()
        int tuner = I2PSocketManagerFull.getMaxSYNQueueSize();
        if (tuner > 0) return tuner;
        int def = SystemVersion.isSlow() ? 256 : DEFAULT_MAX_QUEUE_SIZE;
        return _context.getProperty("i2p.streaming.maxQueueSize", def);
    }

    /**
     * <p>The inbound SYN rate cap in force: how many SYNs this hosted destination
     * will start a handshake for per window. Re-read for every SYN, like the
     * queue cap, so the guard can be turned on, retuned, or turned off in the
     * middle of a flood without a restart. The Tuner's override is checked first,
     * then {@code i2p.streaming.maxInboundSynRate}.
     *
     * @return the cap per window, 0 or less for unlimited
     * @since 0.9.72+
     */
    private int getInboundSynRateCap() {
        int tuner = I2PSocketManagerFull.getInboundSynRateCap();
        if (tuner > 0) return tuner;
        return _context.getProperty(PROP_INBOUND_SYN_RATE, INBOUND_SYN_RATE_DEFAULT);
    }

    /**
     * <p>The window the inbound SYN rate is counted over.
     *
     * @return the window in ms, floored at one second so a 0 or negative setting
     *         cannot make every SYN its own window and switch the cap off while
     *         leaving a number in the config
     * @since 0.9.72+
     */
    private long getInboundSynWindowMs() {
        int secs = _context.getProperty(PROP_INBOUND_SYN_WINDOW, INBOUND_SYN_WINDOW_DEFAULT);
        return Math.max(1, secs) * 1000L;
    }

    /**
     * <p>Does the inbound SYN rate guard admit this SYN? Counts it when it does, and
     * opens a new window when the current one has ended.
     * <p>The peer and this manager's own destination are on the row, because the cap
     * is per hosted destination and the row used to name neither: 961 sheds in one
     * boot window read as "some listener is being flooded", with no way to tell which
     * site or which peer, and therefore no way to act on it.
     *
     * @param peer the destination the SYN came from, null when the SYN carried no
     *             identity
     * @return true to queue the SYN, false to answer it with a reset
     * @since 0.9.72+
     */
    private boolean inboundSynRateAllows(Hash peer) {
        int cap = getInboundSynRateCap();
        if (cap <= 0) {
            return true;
        }
        long windowMs = getInboundSynWindowMs();
        long now = _context.clock().now();
        boolean admitted;
        synchronized (_inboundSynRateLock) {
            if (synRateWindowEnded(now, _inboundSynRateWindowStart, windowMs)) {
                _inboundSynRateWindowStart = now;
                _inboundSynRateCount = 0;
            }
            admitted = inboundSynAdmitted(_inboundSynRateCount, cap);
            if (admitted) {
                _inboundSynRateCount++;
            }
        }
        if (!admitted) {
            _context.statManager().addRateData("stream.inboundSynShed", 1);
            Hash hosted = _manager.localDestHash();
            String hostedTag = hosted != null ? hosted.toShortBase32() : null;
            String peerTag = peer != null ? peer.toShortBase32() : null;
            // One row per hosted destination per window, not one per shed SYN: the
            // flood that trips this cap arrives at tens of SYNs a second.
            _log.warnThrottled("streaming-inbound-syn-rate" +
                               (hostedTag != null ? '-' + hostedTag : ""),
                               inboundSynShedLine(hostedTag, peerTag, cap, windowMs));
        }
        return admitted;
    }

    /**
     * <p>The row for a SYN the rate guard shed, built apart from the guard so the
     * wording can be pinned without a running handler.
     *
     * @param hosted this manager's destination tag, or null when it is not known
     * @param peer the sender's tag, or null when the SYN carried no identity
     * @param cap the cap in force, SYNs per window
     * @param windowMs the window the cap counts over
     * @return the row, one arrow, the values on a continuation line
     * @since 0.9.72+
     */
    static String inboundSynShedLine(String hosted, String peer, int cap, long windowMs) {
        return "Inbound SYN rate over the cap -> Reset sent" +
               (hosted != null ? " for [" + hosted + ']' : "") +
               "\n* Allowed: " + cap + " per " + DataHelper.formatDuration(windowMs) +
               (peer != null ? " * From: [" + peer + ']' : "");
    }

    /**
     * <p>Is there room in the accept queue for one more SYN?
     *
     * A cap of zero, or less, means uncapped — the same sentinel the accept-queue
     * reaper and {@link #synExpiryMessage(Packet, int, int, int)} use, and the same
     * one {@code i2p.streaming.maxQueueSize} is documented with. Comparing the depth
     * against the cap without honouring it makes an uncapped queue reject every
     * inbound connection instead, which is a live change: the cap is re-read on
     * every call, so one write of 0 stops the router accepting streams at all.
     *
     * @param queued SYNs waiting now
     * @param max the configured queue cap, 0 or less when uncapped
     * @return true if the SYN may be queued rather than answered with a reset
     * @since 0.9.72+
     */
    static boolean synAdmitted(int queued, int max) {
        return max <= 0 || queued < max;
    }

    /**
     * <p>Pure decision: can this inbound SYN be dropped without the peer noticing?
     * <p>It names a handshake already in the dispatch table, from the peer that
     * owns it, and that connection's SYN-ACK throttle says another SYN-ACK is not
     * due. An accept worker would reach exactly that conclusion after dequeuing
     * it, so dropping it here changes nothing the peer can observe - it saves the
     * queue slot, the dequeue and the worker iteration.
     * <p>When a re-send IS due the SYN is queued and answered as before, on a
     * worker thread, where the crypto cost of the SYN-ACK belongs. And when the
     * handshake is over - the re-send cap spent, the peer silent for its whole
     * connect window - the SYN has to be queued too, because the worker's job then
     * is not to answer it but to close the handshake and free the dispatch-table
     * entry and stream id it holds. Dropping that SYN at the door would keep the
     * entry alive until the inactivity action sent a keepalive and re-armed the
     * timer, which is the cost that close exists to avoid.
     *
     * @param existing the connection this SYN's stream id names, or null if none
     * @param from the sender the SYN names, or null if it names none
     * @param now current time in ms since epoch
     * @return true to drop the SYN without queueing it
     * @since 0.9.72+
     */
    static boolean synIsRedundant(Connection existing, Destination from, long now) {
        return existing != null && from != null &&
               from.equals(existing.getRemotePeer()) &&
               !existing.shouldResendSynAck(now) &&
               !existing.handshakeAbandoned(now);
    }

    /**
     * <p>Config property: how many inbound SYNs one hosted destination will start a
     * handshake for per window. 0 or less is unlimited.
     */
    static final String PROP_INBOUND_SYN_RATE = "i2p.streaming.maxInboundSynRate";
    /** <p>Config property: the window that rate is counted over, in seconds. */
    static final String PROP_INBOUND_SYN_WINDOW = "i2p.streaming.inboundSynRateWindow";
    /** <p>Default window for the inbound SYN rate, in seconds. */
    static final int INBOUND_SYN_WINDOW_DEFAULT = 10;
    /**
     * <p>Default inbound SYN rate cap: unlimited. The guard exists to be turned on
     * against a measured flood, not to be a guess about every hosted destination.
     */
    static final int INBOUND_SYN_RATE_DEFAULT = 0;

    /**
     * <p>Pure decision: may this hosted destination start one more inbound
     * handshake in the current window?
     * <p>A cap of 0 or less is unlimited, the same sentinel {@link #synAdmitted}
     * honours, and it has to be honoured first: the cap is re-read for every SYN,
     * so writing 0 into the config while a flood is running must stop the shed,
     * not stop the accepting.
     * <p>The cap is a rate, not a queue depth. A queue cap only bites once the
     * backlog exists, and a handshake that will never complete still costs its
     * SYN-ACK and its resends on the way in: measured live on 2026-12-06, one
     * published proxy destination took 1,907 inbound SYNs a minute from 262
     * distinct peers, 96% of which never acknowledged a SYN-ACK, and each of them
     * cost a handshake, about 8 SYN-ACK retransmits and a close cycle. That is a
     * connection-state and CPU load, and it is paid before the queue is deep
     * enough for a depth cap to notice.
     *
     * @param windowCount handshakes already started in this window
     * @param cap handshakes allowed per window, 0 or less for unlimited
     * @return true if this SYN may be queued
     * @since 0.9.72+
     */
    static boolean inboundSynAdmitted(int windowCount, int cap) {
        return cap <= 0 || windowCount < cap;
    }

    /**
     * <p>Pure decision: has the inbound SYN rate window ended, so its count starts
     * over? A window that has not been opened yet (0 or less) ends immediately,
     * which is how the first SYN after startup or after the cap is turned on
     * opens one.
     *
     * @param nowMs the current clock reading
     * @param windowStartMs when the current window opened, 0 or less if none
     * @param windowMs the window length, positive
     * @return true if a new window should be opened
     * @since 0.9.72+
     */
    static boolean synRateWindowEnded(long nowMs, long windowStartMs, long windowMs) {
        return windowStartMs <= 0 || nowMs - windowStartMs >= windowMs;
    }

    /**
     * <p>Hard ceiling on {@link #_synQueue}. The effective cap is the configurable
     * soft max, re-read for every SYN so a Tuner change applies without a
     * restart; this is only the backstop that stops the queue growing without
     * bound when that soft max is set to uncapped.
     */
    static final int SYN_QUEUE_BACKSTOP = 16384;

    /**
     * <p>The queue bound as a reader at 3am needs it. A cap of 0 or less means
     * uncapped - the sentinel {@link #synAdmitted} honours - and printing it
     * back as <code>Limit: 0 SYNs</code> reads as a zero-sized queue rather
     * than an uncapped one that ran into {@link #SYN_QUEUE_BACKSTOP}.
     *
     * @param max the configured soft cap, 0 or less when uncapped
     * @return the key: value segment to log, in prose for the sentinel
     * @since 0.9.72+
     */
    static String synQueueLimitText(int max) {
        return max > 0 ? "Limit: " + max + " SYNs"
                       : "Uncapped, at the backstop of " + SYN_QUEUE_BACKSTOP + " SYNs";
    }

    /**
     * <p>The depth the accept queue really stops at, which is what the pressure rules
     * have to be keyed on. A configured cap of 0 or less means uncapped for
     * admission, but the queue is still hard-bounded at
     * {@link #SYN_QUEUE_BACKSTOP}, so that backstop is the depth it will reach; a
     * rule keyed on the configured cap alone switches itself off precisely where
     * the queue can grow the most.
     *
     * @param max the configured soft cap, 0 or less when uncapped
     * @return the depth to key queue-pressure rules on, always positive
     * @since 0.9.72+
     */
    static int effectiveQueueLimit(int max) {
        return max > 0 ? max : SYN_QUEUE_BACKSTOP;
    }

    /**
     * <p>Whether the accept queue needs another worker.
     * <p>Two independent triggers:
     * <ol>
     * <li>Depth. One worker draining a deep queue leaves every SYN behind it
     * waiting the full accept timeout, so the pool grows once the queue passes a
     * quarter of the depth it will stop at - the configured cap, or the backstop
     * when the cap says uncapped. Keyed on the configured cap and gated on it
     * being positive, a router running uncapped never added a worker at all: the
     * one setting with no ceiling on the queue was the one the scale-up refused
     * to serve.</li>
     * <li>Expiry. A SYN that waited out its window was never accepted, whatever
     * the depth said about it. Measured on a live router: one hosted destination
     * ran with no accept worker at all, its queue climbed from 47 to 1,039 under
     * a 4,096 cap, and the depth rule stayed shut until the very last step -
     * 887 handshakes were reset to 54 peers over 3m 11s before one worker was
     * added, and the expiries stopped in the second it started. Depth is a
     * forecast; an expiry is the event.</li>
     * </ol>
     *
     * @param queued SYNs waiting now
     * @param max the configured soft cap, 0 or less when uncapped
     * @param workers accept workers running now
     * @param expired SYNs that just waited out their accept window, 0 if none
     * @return true to start one more accept worker
     * @since 0.9.72+
     */
    static boolean acceptWorkerNeeded(int queued, int max, int workers, int expired) {
        return workers < MAX_ACCEPT_WORKERS &&
               (queued > effectiveQueueLimit(max) / 4 || expired > 0);
    }

    /**
     * <p>Pure decision: is the pool below the accept-worker count the router is
     * configured for?
     * <p>{@link #acceptWorkerNeeded(int, int, int, int)} opens workers on queue
     * pressure; this opens them because the setting says there should be more. The
     * SYN reaper asks both once a sweep, so raising
     * {@code i2p.streaming.acceptWorkerThreads} - by config or on the tuning page -
     * is served within a second instead of at the next listener the hosted
     * application opens. Clamped to {@link #MAX_ACCEPT_WORKERS}, the ceiling the
     * pressure rule honours too, so a config value of 50 does not start 50 threads.
     *
     * @param workers accept workers running now
     * @param configured the accept-worker count in force, 0 or less for none
     * @return true to start one more accept worker
     * @since 0.9.72+
     */
    static boolean acceptWorkerFloor(int workers, int configured) {
        return workers < Math.min(configured, MAX_ACCEPT_WORKERS);
    }

    /**
     * <p>Pure decision: how many accept workers are above the configured count?
     * <p>The counterpart of {@link #acceptWorkerFloor(int, int)} on the
     * way down. Without it the Tuner could lower
     * {@code i2p.streaming.acceptWorkerThreads} and change nothing: a worker loops
     * while the handler is active and never ends itself, so a pool started at four
     * kept four threads after the setting said two, and the tuning page reported a
     * count the router was not running. Only the empty queue is worth retiring
     * into, so the reaper asks for this surplus only when nothing is waiting.
     *
     * @param workers accept workers running now
     * @param configured the accept-worker count in force, 0 or less for none - an
     *                   unset count asks for no retirement, not for an empty pool
     * @return how many workers should stand down, 0 if the pool is at or below it
     * @since 0.9.72+
     */
    static int acceptWorkerSurplus(int workers, int configured) {
        if (configured <= 0)
            return 0;
        return Math.max(0, workers - Math.min(configured, MAX_ACCEPT_WORKERS));
    }

    /**
     * <p>Claim one retirement slot, if the SYN reaper has asked for a worker to
     * stand down. Compare-and-set, so two workers waking on the same surplus
     * cannot both claim one slot and leave the pool short.
     *
     * @return true if this worker should end itself
     * @since 0.9.72+
     */
    private boolean retireRequested() {
        int surplus;
        while ((surplus = _retireWorkers.get()) > 0) {
            if (_retireWorkers.compareAndSet(surplus, surplus - 1))
                return true;
        }
        return false;
    }

    /**
     * <p>The line the reaper writes when it asks surplus workers to stand down.
     *
     * @param configured the accept-worker count in force now
     * @param workers the count running before any of them stood down
     * @return the line to log
     * @since 0.9.72+
     */
    static String acceptWorkerRetireText(int configured, int workers) {
        return "Accept worker count lowered -> Retiring surplus" +
               " * Running: " + workers + " of " + configured;
    }

    /**
     * <p>The line the reaper writes when it opens a worker because the configured
     * accept-worker count is above what is running.
     *
     * @param configured the accept-worker count in force now
     * @param workers the count running before this one was started
     * @param queued SYNs waiting in the accept queue
     * @return the line to log
     * @since 0.9.72+
     */
    static String acceptWorkerRaiseText(int configured, int workers, int queued) {
        return "Accept worker count raised -> Starting one" +
               " * Running: " + workers + " of " + configured +
               " * Queued: " + queued + " SYNs";
    }

    /**
     * <p>The line the reaper writes when a sweep adds an accept worker: the action
     * it took, then the depth and the bound that depth is measured against.
     * <p>Extracted from the reaper so the rendering is testable, and so the depth
     * and the bound are joined rather than added - see
     * {@link #synExpiryTally(int, int, int, int)} for what the arithmetic cost.
     * <p>The lead names which of the two triggers fired, because the two read
     * differently: a deep queue is pressure that has not hurt anyone yet, an
     * expired handshake is a client that was already reset.
     *
     * @param queued SYNs waiting now
     * @param max the configured soft cap, 0 or less when uncapped
     * @param workers accept workers running now, the one just started included
     * @param expired SYNs that just waited out their accept window, 0 if none
     * @return the line to log
     * @since 0.9.72+
     */
    static String synQueuePressureText(int queued, int max, int workers, int expired) {
        String reason = expired > 0 ? "SYN handshakes expired" : "SYN queue busy";
        return reason + " -> Added an accept worker" +
               " * Queued: " + queued + " SYNs * " + synQueueLimitText(max) +
               " * Workers: " + workers;
    }

    /**
     * <p>The accept pool a listening period opens with.
     * <p>A period that started with no worker at all stayed invisible until it
     * was over: nothing reported the pool at activation, so the only evidence
     * that a hosted destination had none was 887 handshakes dying on its accept
     * queue. Naming the pool as the period opens makes that state visible in the
     * second it begins, and it puts the queue cap beside the number that has to
     * be read with it.
     *
     * @param workers accept workers started for this listening period
     * @param max the configured accept-queue cap, 0 or less when uncapped
     * @return the INFO line to log, never null
     * @since 0.9.72+
     */
    static String listeningText(int workers, int max) {
        return "Listening -> Accept workers: " + workers + " * " + synQueueLimitText(max);
    }

    /**
     * <p>The one line a reaper sweep writes when SYNs waited out their accept window:
     * how many, the window they waited out, and how deep the queue is now against
     * the bound it stops at.
     * <p>Extracted from the reaper so the rendering is testable. The inline form it
     * replaces joined the depth and the cap with {@code + '/'} instead of
     * {@code + "/"}: {@code '/'} is a char, so both sides were added as numbers and
     * a queue 674 deep under a 4,096 cap printed 4817, a figure that reads as a
     * queue far over its cap. That is how a live router's accept queue came to be
     * read as saturated when it peaked at 1,028 of 4,096 and never sent a reset.
     *
     * @param expired SYNs that waited out their window in this sweep
     * @param timeoutMs the accept window they were quoted, in ms
     * @param depth SYNs still queued once the sweep is done
     * @param max the configured soft cap, 0 or less when uncapped
     * @return the line to log
     * @since 0.9.72+
     */
    static String synExpiryTally(int expired, int timeoutMs, int depth, int max) {
        List<String> segs = new ArrayList<>(3);
        segs.add("Window: " + timeoutMs + "ms");
        segs.add("Queued: " + depth + " SYNs");
        segs.add(synQueueLimitText(max));
        return Log.packRow("SYN queue expired " + expired +
                           (expired == 1 ? " connection" : " connections") +
                           " -> They waited out the accept window", segs);
    }

    /**
     * <p>Number of accept worker threads, from
     * {@code i2p.streaming.acceptWorkerThreads}. The Tuner's override
     * ({@link I2PSocketManagerFull#getAcceptWorkerThreads()}) is checked first, and
     * the SYN reaper raises a running pool to this count within one sweep, so a
     * raise on the tuning page is served without waiting for the next listener.
     * @return the number of accept worker threads
     */
    private int getAcceptWorkerCount() {
        int tuner = I2PSocketManagerFull.getAcceptWorkerThreads();
        if (tuner > 0) return tuner;
        return _context.getProperty("i2p.streaming.acceptWorkerThreads", DEFAULT_ACCEPT_WORKERS);
    }

    /**
     * <p>Compute the effective SYN accept-queue timeout for an inbound SYN.
     * <p>A queued SYN is reset via {@code SynReaper} after this window, so it
     * bounds how long a client waits for a connection the server never got
     * around to accepting.  A fixed low clamp (e.g. the historical 10s) fails
     * fast on genuinely dead tunnels but also expires slow-but-alive handshakes
     * on a high-latency / congested fabric, which surfaces as empty pages to
     * every client.  So the clamp is made evidence-gated and RTT-aware:
     * <p><b>Gate (#4).</b> The clamp fires only when there is positive evidence of
     * a real stall, not mere latency: {@code buildSuccess} below
     * {@link #SYN_STRESS_THRESHOLD} <b>and</b> the recent SYN expire rate
     * ({@code recentExpireRatePct}) at or above the Tuner threshold
     * ({@link I2PSocketManagerFull#getSynExprExpireThresh}, default 60).  A
     * server that is draining its SYN queue — even on a slow tunnel — is treated
     * as healthy and keeps the full configured window.
     * <p><b>RTT-aware floor (#2).</b> When the clamp does fire, the window is not
     * a flat constant: the floor rises with the sampled round-trip time
     * {@code rttMs}.  On a fast fabric the floor is {@link #SYN_STRESS_MIN_TIMEOUT}
     * (true fast-fail); on a slow fabric it is {@code scale * rttMs}, so a
     * slow-but-alive tunnel keeps substantially longer than the historical 10s and
     * its handshake has room to complete.  The result is always capped at the
     * configured timeout and never exceeds it.
     * <p>No data never triggers the clamp: a NaN build success (stand-alone
     * streaming or early startup) returns the configured timeout unchanged, an
     * unknown expire rate ({@code < 0}) is treated as "no evidence" (no clamp), and
     * a non-positive configured timeout is returned unchanged.  A fractional 0.0
     * build success is genuine failure, not "no data".
     *
     * @param configuredTimeoutMs the configured accept timeout ({@code i2p.streaming.acceptTimeout})
     * @param buildSuccess tunnel build success as a fraction [0.0, 1.0]; NaN when unavailable
     * @param recentExpireRatePct percent of recent SYN-queue entries that expired un-accepted,
     * or a negative value when the rate is not known yet
     * @param rttMs a recent round-trip time sample in milliseconds, or &lt;=0 when unavailable
     * @return the timeout (ms) to arm the SYN reap with
     */
    static int getAdaptiveSynTimeout(int configuredTimeoutMs, double buildSuccess,
                                     int recentExpireRatePct, int rttMs) {
        if (configuredTimeoutMs <= 0 || Double.isNaN(buildSuccess) || recentExpireRatePct < 0) {
            return configuredTimeoutMs;
        }
        int expireThresh = I2PSocketManagerFull.getSynExprExpireThresh();
        if (expireThresh <= 0) {expireThresh = SYN_EXPIRE_THRESHOLD_DEFAULT;}
        if (expireThresh >= 100) {return configuredTimeoutMs;}
        if (buildSuccess >= SYN_STRESS_THRESHOLD || recentExpireRatePct < expireThresh) {
            return configuredTimeoutMs;
        }
        int scale = I2PSocketManagerFull.getRttSynTimeoutScale();
        if (scale <= 0) {scale = SYN_RTT_SCALE_DEFAULT;}
        long floor = SYN_STRESS_MIN_TIMEOUT;
        if (scale > 0 && rttMs > 0) {
            long rttScaled = (long) scale * (long) rttMs;
            if (rttScaled > floor) {floor = rttScaled;}
        }
        long clamped = Math.min(floor, configuredTimeoutMs);
        return (int) clamped;
    }

    /** <p>Router-clock time of the last tunnel-stress sample. */
    private volatile long _lastStressSampleAt;
    /**
     * <p>Router-clock time of the last SYN expire-rate sample. Kept separate from
     * {@link #_lastStressSampleAt} because each sampler has its own window and
     * one must not refresh the other's (that would starve this window's
     * rollover: {@link #getSynExpireRatePct} would never publish).
     */
    private volatile long _lastSynExpireSampleAt;
    /** <p>Cached tunnel build success fraction; NaN when unavailable. */
    private volatile double _tunnelBuildSuccess;
    /**
     * <p>SYNs added to the acceptance queue within the current sample window.
     * A {@link LongAdder} because the accept workers (4-16 of them) and the
     * {@code SynReaper} all increment it; a volatile int with {@code ++} is not
     * atomic and the window silently lost updates, which is what the adaptive
     * clamp below is built on.
     */
    private final LongAdder _synQueueProcessed = new LongAdder();
    /**
     * <p>SYNs that expired un-accepted (removed by {@code SynReaper}) in the current
     * window. Same multi-writer reasoning as {@link #_synQueueProcessed}.
     */
    private final LongAdder _synQueueExpired = new LongAdder();
    /** <p>Most recently observed SYN accept-queue residence time (ms), i.e. how long a fresh SYN
     * waited in the queue before being accepted. 0 until the first acceptance. */
    private volatile int _synQueueResidenceMs;
    /**
     * <p>Enqueue records for packets currently in (or just polled from) the accept queue,
     * keyed by packet identity. Value holds the enqueue clock-time and the accept
     * timeout snapshot taken at that moment; a worker that polls a SYN refreshes the
     * entry so the expiry matches the timeout the client was quoted.
     * Swept by {@code SynReaper}; re-arming is O(1) per SYN instead of the
     * two per-packet timer events of the old {@code TimeoutSyn} design.
     */
    private final ConcurrentHashMap<Packet, SynEntry> _synEnqueueTimes =
            new ConcurrentHashMap<Packet, SynEntry>();

    /**
     * <p>Tunnel build success fraction, sampled at most once per
     * {@link #SYN_STRESS_SAMPLE_INTERVAL} to avoid per-packet StatManager
     * lookups (each {@code SystemVersion} probe is six RateStat reads).
     * <p>Outside a router context (stand-alone streaming) there are no tunnel
     * statistics at all. Report NaN so the configured timeout is kept.
     * {@code SystemVersion} reports 0% both for "no tunnel events yet" and for
     * real failure, so 0 is treated as unknown (NaN) rather than stress.
     *
     * @return the build success fraction [0.0, 1.0], or NaN when unavailable
     */
    private double getTunnelBuildSuccess() {
        long now = _context.clock().now();
        if (now - _lastStressSampleAt >= SYN_STRESS_SAMPLE_INTERVAL) {
            double bs = Double.NaN;
            if (_context.isRouterContext()) {
                int pct = SystemVersion.getTunnelBuildSuccess();
                if (pct > 0) {bs = pct / 100.0;}
            }
            _tunnelBuildSuccess = bs;
            _lastStressSampleAt = now;
        }
        return _tunnelBuildSuccess;
    }

    /**
     * <p>Recent SYN expire rate, sampled on the same interval as build success.
     * <p>Counts SYNs added to the accept queue ({@code _synQueueProcessed}) and
     * SYNs later removed by {@code SynReaper} without being accepted
     * ({@code _synQueueExpired}).  The window resets whenever a full
     * {@link #SYN_STRESS_SAMPLE_INTERVAL} elapses, so the rate reflects the
     * most recent tunnel-health window rather than the ever since startup.
     * <p>Until the first window completes there is <em>no evidence</em>, which is
     * reported as {@code -1} so the adaptive clamp never fires on startup.
     *
     * @return percent of queued SYNs that expired un-accepted [0,100], or -1 when
     *         not enough history has accumulated yet
     */
    private int getSynExpireRatePct() {
        long now = _context.clock().now();
        if (now - _lastSynExpireSampleAt >= SYN_STRESS_SAMPLE_INTERVAL) {
            // A full window has elapsed. Publish the just-closed window's expire
            // rate (so the Tuner sees the router-wide accept-queue health), then
            // reset for the next window. Returning the completed rate instead of
            // -1 avoids discarding the window's data at the rollover instant.
            // sumThenReset() takes each count in one pass, so an increment racing
            // the rollover lands wholly in the old window or the new one.
            int processed = (int) _synQueueProcessed.sumThenReset();
            int expired = (int) _synQueueExpired.sumThenReset();
            _lastSynExpireSampleAt = now;
            int rate = synExpireRatePct(processed, expired);
            publishSynExpireRate(rate);
            return rate;
        }
        return synExpireRatePct((int) _synQueueProcessed.sum(), (int) _synQueueExpired.sum());
    }

    /**
     * <p>The expire rate of one sample window: percent of queued SYNs that were
     * removed by SynReaper without ever being accepted.
     * <p>
     * Pure and static so the input to the adaptive stress clamp can be tested
     * without a running streaming handler.
     *
     * @param processed SYNs added to the accept queue during the window
     * @param expired of those, SYNs that expired un-accepted
     * @return percent [0,100] of queued SYNs that expired, or -1 when the window
     *         holds no evidence yet, i.e. nothing was processed. Clamped at 100:
     *         a SYN enqueued in an earlier window and reaped in this one is
     *         counted as expired here without having been processed here, so the
     *         raw ratio can exceed 1.
     * @since 0.9.72+
     */
    static int synExpireRatePct(int processed, int expired) {
        if (processed <= 0) {return -1;}
        if (expired <= 0) {return 0;}
        return (int) Math.min(100L, 100L * expired / processed);
    }

    /**
     * <p>Publish the SYN accept-queue expire rate as a router-wide RateStat so the
     * Tuner can distinguish latency-bound accept stalls (high expire rate: more
     * handler threads will not help. The transport is the bottleneck) from a
     * genuinely parallelizable load. Only meaningful in a router context, and
     * only when a real rate is available.
     *
     * @param ratePct the expire rate percent, or -1 when there is no evidence
     */
    private void publishSynExpireRate(int ratePct) {
        if (!_context.isRouterContext() || ratePct < 0) {return;}
        _context.statManager().addRateData("stream.con.synExpireRate", ratePct);
    }

    /**
     * <p>The effective SYN accept-queue timeout: the configured timeout, clamped
     * -- only while the tunnel system shows positive stall evidence -- to an
     * RTT-aware floor never below {@link #SYN_STRESS_MIN_TIMEOUT} and never
     * above the configured timeout.
     * The configured value is re-read on every call, so a {@code router.config} change
     * or Tuner override applies without a restart.
     *
     * @return timeout in ms to arm the SYN reap with
     */
    private int getEffectiveAcceptTimeout() {
        int timeoutMs = resolveAcceptTimeout(_acceptTimeout, getAcceptTimeout());
        return getAdaptiveSynTimeout(timeoutMs, getTunnelBuildSuccess(),
                                     getSynExpireRatePct(), getRttMs());
    }

    /**
     * <p>Resolve the effective SYN accept-queue timeout from an explicit override
     * and the live configured value.  A non-negative override (set via
     * {@link #setAcceptTimeout(int)}, e.g. by
     * {@link I2PSocketManagerFull#setAcceptTimeout(long)}) wins; otherwise the
     * configured value — re-read on each call so a {@code router.config} change or
     * Tuner override applies without a restart — is used.  A negative override
     * clears any earlier explicit value and falls back to the configuration.
     * <p>Pure decision helper, extracted so the override-vs-config precedence
     * is unit-testable without a router context.
     *
     * @param overrideMs the explicit override, or &lt; 0 for "not set"
     * @param configDefaultMs the live configured accept timeout
     * @return the timeout in ms to arm the SYN reap with
     * @since 0.9.71+
     */
    static int resolveAcceptTimeout(int overrideMs, int configDefaultMs) {
        return overrideMs >= 0 ? overrideMs : configDefaultMs;
    }

    /**
     * <p>A recent round-trip time sample in milliseconds, or 0 when unavailable.
     * <p>On a hosted (server) connection there is no handshake RTT to read before
     * the connection exists, so the adaptive floor uses the SYN accept-queue
     * <em>residence time</em> as a direct proxy for how long the server takes to
     * reach a freshly queued SYN: the window that must exceed this residence to
     * avoid expiring slow handshakes.  An unavailable/zero sample keeps the fixed
     * {@link #SYN_STRESS_MIN_TIMEOUT} floor and is always safe.
     *
     * @return a recent queue-residence RTT in milliseconds, or 0 when not known yet
     */
    private int getRttMs() {
        return _synQueueResidenceMs;
    }

    /**
     * <p>Smooth one SYN queue-residence sample into the running value.
     * <p>Extracted so the arithmetic is testable, and widened to <code>long</code>:
     * two samples near {@link Integer#MAX_VALUE} ms overflowed the sum and produced
     * a negative residence, which reads as "no RTT data" to the adaptive floor.
     *
     * @param prevMs the running smoothed value, 0 if none sampled yet
     * @param residenceMs the residence of one freshly accepted SYN, never negative
     * @return the value to store, halfway between the two
     * @since 0.9.72+
     */
    static int synResidenceEwma(int prevMs, int residenceMs) {
        return (int) (((long) Math.max(0, prevMs) + Math.max(0, residenceMs)) / 2);
    }

    /**
     * <p>Record how long a freshly accepted SYN spent in the accept queue.
     * <p>Called from the accept loop immediately before a fresh SYN is handed to
     * {@code receiveConnection()}.  The enqueue timestamp (stamped in
     * {@code receiveNewSyn}) is removed and the residence time becomes the
     * sampled {@link #getRttMs} input to the adaptive SYN timeout.  The sample
     * is lightly smoothed toward the previous value so a single slow acceptance
     * does not swing the floor all the way to configured on its own.
     * <p>The caller must sample <em>before</em> it refreshes the enqueue record:
     * the refresh re-stamps the entry with the current clock, so sampling after it
     * measured a residence of about zero for every SYN and the RTT-aware floor
     * never rose above {@link #SYN_STRESS_MIN_TIMEOUT}.
     * <p>Retransmitted and poison SYNs never reach this point, so only genuinely
     * fresh handshakes are measured.
     *
     * @param syn the freshly de-queued SYN about to be accepted
     */
    private void sampleSynResidence(Packet syn) {
        if (syn == null) {return;}
        SynEntry entry = _synEnqueueTimes.remove(syn);
        if (entry == null) {return;}
        int residence = (int) Math.min(Integer.MAX_VALUE,
                _context.clock().now() - entry.enqueuedMs);
        if (residence < 0) {residence = 0;}
        // The queue's own latency, once per accepted SYN: the number the adaptive
        // accept timeout is built from, and the one that says whether a deep queue
        // is costing handshakes yet.
        _context.statManager().addRateData("stream.con.synResidenceMs", residence);
        _synQueueResidenceMs = synResidenceEwma(_synQueueResidenceMs, residence);
    }

    /**
     * <p>Creates a new instance of ConnectionHandler.
     *
     * @param context the application context supplying the clock and logging
     * @param mgr the connection manager owning this handler and its queues
     * @param timer the shared timer used to schedule SYN expiry sweeps
     */
    public ConnectionHandler(I2PAppContext context, ConnectionManager mgr, SimpleTimer2 timer) {
        _context = context;
        _log = context.logManager().getLog(ConnectionHandler.class);
        _manager = mgr;
        _timer = timer;
        // Hard backstop only; the effective cap is the configurable soft max
        // (getMaxQueueSize) re-read on each SYN so Tuner wins apply live.
        _synQueue = new LinkedBlockingDeque<>(SYN_QUEUE_BACKSTOP);
        _resultQueue = new LinkedBlockingQueue<>(16384);
        _acceptWorkers = new ArrayList<>();
        _activeWorkerCount = new AtomicInteger(0);
        _retireWorkers = new AtomicInteger(0);
        _workerId = new AtomicInteger(0);
    }

    /**
     * <p>What one listening period knows about how it ended.
     * <p>
     * A boolean on the handler cannot carry the restart reason across a restart.
     * Starting a new period has to clear it, and an acceptor parked in
     * {@link ConnectionHandler#accept} from the previous period wakes after that
     * clear - within one poll interval if the hosted application reopens its
     * listener - and finds nothing to report, so it quietly joins the new period
     * instead of telling the application the router restarted. One object per
     * period means the parked acceptor keeps the period it entered, and a new
     * period's fresh object cannot hide the old one's reason.
     *
     * @since 0.9.72+
     */
    static class ListenState {

        /**
         * <p>A listening period with no reason recorded against it yet.
         */
        ListenState() {}

        /** <p>True once the router has said it is restarting during this period. */
        boolean restartPending;
    }

    /**
     * <p>The router told us it's going to restart.
     * Call instead of setActive(false).
     * <p>
     * The flag goes on the period we are in, not on the handler, so an acceptor
     * that entered this period still sees it after the next one starts.
     *
     * @since 0.9.34
     */
    public synchronized void setRestartPending() {
        _listenState.restartPending = true;
        setActive(false);
    }

    /**
     * <p>Whether this handler is actively accepting new connections.
     * Setting it to false offers a poison packet to each accept worker so they
     * leave their SYN-queue waits; a caller blocked in {@link #accept} is woken
     * by that method's own bounded poll, within {@link #acceptPollIntervalMs()}.
     * <p>Setting it to true marks the handler active before the worker pool is
     * started, not after: a worker tests this flag as the first thing it does, so
     * a worker started while the handler still reads inactive ends itself before
     * it can take a SYN off the queue.
     *
     * @param active true to accept connections, false to stop
     */
    public synchronized void setActive(boolean active) {
        boolean wasActive = _active;
        // if starting, clear any old poison
        if (active && !wasActive) {
            _listenState = new ListenState();
            _synQueue.clear();
            _synEnqueueTimes.clear();
            _resultQueue.clear();
            _synQueueProcessed.reset();
            _synQueueExpired.reset();
            // A new period starts its pool at the configured count, so any
            // retirement asked for by the last period is spent.
            _retireWorkers.set(0);
            // A listening period that starts its pool first gets no pool: every
            // worker it launched saw !_active at the loop top and exited. Measured
            // on a live router, one hosted destination's period ran with no accept
            // worker alive at all - its queue climbed from 47 to 1,039 under a
            // 4,096 cap and 887 handshakes from 54 peers were reset over 3m 11s,
            // and the only worker that ever served it was the one the pressure
            // rule added after the damage.
            _active = true;
            startAcceptWorkers();
            if (_log.shouldInfo()) {
                _log.info(listeningText(_activeWorkerCount.get(), getMaxQueueSize()));
            }
        } else {
            _active = active;
        }
        if (wasActive && !active) {
            // Stop sweeping before the queue is drained: the sweeper resets and
            // NACKs what it finds, and the drain below does the same for
            // whatever is left, so one of them has to stand down first.
            _synReaper.cancel();
            // stopping, drain queues and wake all workers.
            // The SYNs are reset before the queue is dropped: an accept worker
            // that is still running may take one and answer it, but a SYN that
            // nobody takes must not vanish silently, or the client sits out its
            // own retransmit on a connection that is never coming. handlerInactive()
            // promises the same thing to a parked acceptor, and it could not keep
            // that promise while this clear ran first.
            resetQueuedSyns();
            _synEnqueueTimes.clear();
            closeQueuedResults();
            _synQueueProcessed.reset();
            _synQueueExpired.reset();
            // Wake all worker threads with poison packets
            int count = _activeWorkerCount.get();
            for (int i = 0; i < count; i++) {
                _synQueue.offer(new PoisonPacket());
            }
            // The 50ms drain is taken under this handler's monitor on purpose: a
            // stop/start switch must not let a new listening period's workers be
            // shut down by the previous period's cleanup. Bounded at 50ms, and no
            // packet path takes this monitor - only setActive() and
            // setRestartPending() do.
            try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            shutdownAcceptWorkers();
        }
    }

    /**
     * <p>Reset and release every SYN still sitting on the accept queue.
     * <p>
     * Called on the way out of a listening period, before the queue is dropped.
     * A SYN dropped without a word costs the client a retransmit round and, if
     * the listener is not coming back, a connect timeout it could have avoided;
     * this is the same RESET the accept path sends when the queue is full. A
     * poison packet ends the drain - it wakes a worker and is not a connection,
     * and it carries no payload to hand back.
     */
    private void resetQueuedSyns() {
        while (true) {
            Packet packet = _synQueue.poll();
            if (packet == null || packet.getOptionalDelay() == PoisonPacket.POISON_MAX_DELAY_REQUEST)
                break;
            _synEnqueueTimes.remove(packet);
            sendReset(packet);
            // Polled, so no accept worker will see it - ours to return.
            packet.releasePayload();
        }
    }

    /**
     * <p>Close the connections an accept worker produced that no caller ever took.
     * <p>
     * Dropping them instead leaves the peer holding a half-open connection until
     * its own timeout, and leaves this side's streams holding their buffers.
     *
     * <p>The queue is emptied here, on the caller's thread, and the closes are
     * handed to one {@link OrphanCloser}: a close waits for its CLOSE to be
     * acknowledged, up to {@code i2p.streaming.disconnectTimeout} - two minutes by
     * default - and this method runs inside the handler's monitor, which
     * {@link #setRestartPending()}, a reopen, {@link #setAcceptTimeout(int)} and
     * the {@link SynReaper}'s scale-up all need. A slow accept loop is exactly what
     * builds a backlog of these, several of them to peers that never answer.
     */
    private void closeQueuedResults() {
        List<Connection> orphans = new ArrayList<>();
        Connection con;
        while ((con = _resultQueue.poll()) != null) {
            orphans.add(con);
        }
        if (orphans.isEmpty()) {
            return;
        }
        Thread t = new Thread(new OrphanCloser(orphans),
                              "StrmCls" + ThreadNames.seq(_workerId.incrementAndGet()));
        t.setDaemon(true);
        t.start();
    }

    /**
     * <p>Closes the connections no caller took, away from the handler's monitor. One
     * thread per stop, closing them in sequence: nothing else needs these
     * connections, so waiting behind them costs the stop path and nothing else.
     *
     * @since 0.9.72+
     */
    private class OrphanCloser implements Runnable {

        /** <p>The connections drained off the result queue by the stop, never empty. */
        private final List<Connection> _orphans;

        /**
         * <p>Holds what the stop took off the result queue.
         *
         * @param orphans the connections to close, never empty
         */
        OrphanCloser(List<Connection> orphans) {
            _orphans = orphans;
        }

        public void run() {
            int closed = 0;
            int failed = 0;
            String firstError = null;
            for (Connection con : _orphans) {
                try {
                    con.getOutputStream().close();
                    closed++;
                } catch (IOException e) {
                    failed++;
                    if (firstError == null) {
                        firstError = e.getMessage();
                    }
                }
            }
            if (failed > 0 && _log.shouldWarn()) {
                _log.warn(orphanCloseRow(_orphans.size(), closed, firstError));
            }
        }
    }

    /**
     * <p>The one row for a closer run that could not close everything cleanly.
     * <p>One row per run, not one per connection: a single stop drained 523 orphans
     * and wrote 523 WARNs, each with a six-frame trace for an
     * {@code IOException("disconnected")} - 270 KB, 7 lines each, all of it saying
     * that a connection nobody took was already gone. The exception is not passed,
     * so its message is printed here; a failure with something to learn from it
     * still reaches the reader with its own words.
     *
     * @param total connections the closer tried to close
     * @param closed how many closed without error
     * @param error the message of the first failure, never the throwable
     * @return the row, on two lines, never null
     * @since 0.9.72+
     */
    static String orphanCloseRow(int total, int closed, String error) {
        return "Closing the connections no caller took -> " + (total - closed) + " of " + total +
               " failed\n* Error: " + error + " * Closed cleanly: " + closed;
    }

    /**
     * <p>Check if this handler is actively accepting new connections.
     *
     * @return true if accepting connections
     */
    public boolean getActive() {return _active;}

    /**
     * <p>Start the accept worker threads. Called when setActive(true).
     */
    private void startAcceptWorkers() {
        int count = getAcceptWorkerCount();
        for (int i = 0; i < count; i++) {
            startAcceptWorker();
        }
        // One sweeper for the handler's whole life, re-armed here and cancelled
        // by setActive(false). Replaces two per-SYN timer events, and a per
        // activation instance, which outlived its own period.
        _timer.addEvent(_synReaper, SYN_SWEEP_INTERVAL);
    }

    /**
     * <p>Start one accept worker, named uniquely. Synchronized because the
     * {@code SynReaper} may scale the pool up while the app activates or
     * deactivates the handler.
     */
    private synchronized void startAcceptWorker() {
        Thread t = new Thread(new AcceptWorker(), "StrmAcc" + ThreadNames.seq(_workerId.incrementAndGet()));
        t.setDaemon(true);
        _acceptWorkers.add(t);
        t.start();
        _activeWorkerCount.incrementAndGet();
    }

    /**
     * <p>Stop all accept worker threads. Called when setActive(false).
     * <p>The live-worker count is left to the workers themselves: each one
     * subtracts itself as its run() ends, and a worker holding a SYN does not
     * stop just because the period it came from has been shut down.
     */
    private synchronized void shutdownAcceptWorkers() {
        for (Thread t : _acceptWorkers) {
            t.interrupt();
        }
        _acceptWorkers.clear();
    }

    /**
     * <p>Returns the current SYN accept queue depth for Tuner integration.
     * @return queue size / max queue size
     */
    int getQueueDepth() {
        return _synQueue.size();
    }

    /**
     * <p>Returns the max queue size for Tuner integration.
     * @return the configured max queue size
     */
    int getQueueCapacity() {
        return getMaxQueueSize();
    }

    /**
     * <p>How many accept workers are alive, including one still finishing a SYN
     * from an earlier listening period.
     *
     * @return the live accept-worker count
     * @since 0.9.72+
     */
    int getActiveWorkerCount() {
        return _activeWorkerCount.get();
    }

    /**
     * <p>Worker that pulls SYNs from the accept queue, processes them,
     * and puts resulting connections into the result queue.
     */
    private class AcceptWorker implements Runnable {
        /** <p>Accepts one incoming streaming connection. */
        private AcceptWorker() {}
        @Override
        public void run() {
            try {
                while (_active) {
                    if (retireRequested()) {
                        // Ends at the loop top, never mid-SYN, and the finally
                        // does the decrement, so the live count stays honest.
                        break;
                    }
                    Packet syn = null;
                    try {
                        syn = _synQueue.poll(100, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    if (syn == null) continue;
                    if (syn.getOptionalDelay() == PoisonPacket.POISON_MAX_DELAY_REQUEST) {
                        // Poison is a local shutdown marker inserted by
                        // setActive(false), one per worker. If we are still
                        // active it arrived over the wire - the delay field is
                        // sender-set, so a remote must never be able to kill a
                        // worker with it. Drop it and keep working.
                        if (!_active) break;
                        if (_log.shouldDebug())
                            _log.debug("Dropped poison packet while active");
                        continue;
                    }
                    if (_manager.wasRecentlyClosed(syn.getSendStreamId())) {
                        syn.releasePayload();
                        continue;
                    }
                    long badSeq = syn.getSequenceNum();
                    if (badSeq != 0) {
                        // The spec requires a SYN's sequence number to be zero. A
                        // nonzero one would be keyed on downstream - by the packet
                        // handler and by the input stream's accept check - as if it
                        // named a block already queued, which it cannot.
                        syn.releasePayload();
                        _log.warnThrottled("streaming-syn-bad-seq", badSynLine(badSeq, syn.getOptionalFrom()));
                        continue;
                    }
                    // Check for duplicate/retransmitted SYN
                    Destination from = syn.getOptionalFrom();
                    if (from != null) {
                        Connection oldcon = _manager.getConnectionByOutboundId(syn.getReceiveStreamId());
                        if (oldcon != null && from.equals(oldcon.getRemotePeer())) {
                            long now = _context.clock().now();
                            if (!oldcon.shouldResendSynAck(now)) {
                                // The throttle says no. If the reason is that we have
                                // already answered this peer's SYN as many times as its
                                // own connect window allows, and it has sent nothing but
                                // SYNs since, the handshake is over. Close it instead of
                                // holding a dispatch-table entry, a stream id and the
                                // connection's buffers until the peer's RESET, or until
                                // the inactivity action sends a keepalive and re-arms the
                                // timer five minutes on. A hard disconnect completes
                                // immediately, so no TIME-WAIT slot is left behind, and no
                                // RESET is sent: a peer that floods us with SYNs would be
                                // handed a crypto operation per SYN.
                                if (oldcon.handshakeAbandoned(now)) {
                                    if (_log.shouldWarn()) {
                                        _log.warn("Closing inbound handshake -> SYN-ACK unanswered"
                                                  + " * Re-sends: " + oldcon.synAckResendCount()
                                                  + " * Connect window: "
                                                  + DataHelper.formatDuration(oldcon.getEffectiveConnectWindow()));
                                    }
                                    oldcon.setDisconnectCause(Connection.CAUSE_SYN_ACK_UNANSWERED);
                                    oldcon.disconnect(false);
                                }
                                syn.releasePayload();
                                continue; // SYN-ACK throttle active
                            }
                            // Hash only when we reach the flood gate — a throttled
                            // duplicate SYN (the common flood case) never pays the
                            // SHA-256 over the freshly-parsed wire Destination.
                            if (_manager.checkInboundSynFlood(from.calculateHash(), _context.clock().now())) {
                                syn.releasePayload();
                                continue; // flood gate
                            }
                            resendSynAck(oldcon, syn);
                            syn.releasePayload();
                            continue;
                        }
                    }
                    // Sampled before the refresh below, which re-stamps the record
                    // with the current clock. Sampling after it measured a residence
                    // of about zero for every SYN, so the RTT-aware accept floor
                    // never rose above SYN_STRESS_MIN_TIMEOUT no matter how deep the
                    // queue got.
                    sampleSynResidence(syn);
                    int timeoutMs = getEffectiveAcceptTimeout();
                    // Refreshes the enqueue record so a depart-of-timeout SYN matches
                    // the timeout quoted when the worker picked it up.
                    _synEnqueueTimes.put(syn, new SynEntry(_context.clock().now(), timeoutMs));
                    // Not counted here: receiveNewSyn() already counted this SYN when
                    // it queued it. Counting it again at pickup doubled the denominator
                    // of stream.con.synExpireRate, halving the reported expire rate and
                    // keeping the stress clamp below its own trigger threshold.
                    try {
                        Connection con = _manager.receiveConnection(syn);
                        if (con != null) {
                            _resultQueue.put(con);
                        }
                    } catch (Exception e) {
                        _log.warnThrottled("streaming-accept-worker-syn-error",
                                           "Accept worker failed processing a SYN -> Dropped: " + e);
                    }
                }
            } finally {
                _activeWorkerCount.decrementAndGet();
            }
        }
    }

    /**
     * <p>Receive new connection attempts
     * <p>
     * Use a bounded queue to limit the damage from SYN floods,
     * router overload, or a slow client.
     *
     * @param packet the incoming connection attempt, null to do nothing
     * @since 0.9.71+ modified to use worker threads
     */
    public void receiveNewSyn(Packet packet) {
        if (packet == null) return;
        // Every exit below drops the packet without queueing it, so no accept
        // worker will ever see it and the payload is ours to return.
        if (!_active) {
            if (packet.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {
                _log.warnThrottled("streaming-syn-not-listening",
                                   "New SYN request while the handler is not listening -> Reset sent");
                sendReset(packet);
            } else {
                _log.warnThrottled("streaming-nonsyn-not-listening",
                                   "Non-SYN packet while the handler is not listening -> Packet dropped");
            }
            packet.releasePayload();
            return;
        }
        if (_manager.wasRecentlyClosed(packet.getSendStreamId())) {
            _log.warnThrottled("streaming-recently-closed",
                               "Dropped packet for a recently closed stream -> Stream: " +
                               Packet.toId(packet.getSendStreamId()));
            if (_log.shouldDebug()) {_log.debug("Packet for recently closed stream -> " + packet);}
            packet.releasePayload();
            return;
        }
        if (packet.getOptionalDelay() == PoisonPacket.POISON_MAX_DELAY_REQUEST) {
            // Poison is a local shutdown marker. Never enqueue one from the
            // wire, it would kill an accept worker.
            if (_log.shouldDebug())
                _log.debug("Dropping inbound packet with poison delay marker");
            packet.releasePayload();
            return;
        }
        int timeoutMs = getEffectiveAcceptTimeout();
        if (_log.shouldDebug()) {
            _log.debug("Received a new SYN packet with a " + DataHelper.formatDuration(timeoutMs) + " timeout: " + packet);
        }
        Destination synPeer = packet.getOptionalFrom();
        Hash synDestHash = synPeer != null ? synPeer.calculateHash() : null;
        // The rate guard runs before the queue, not after it: the queue cap only
        // bites once a backlog exists, and every handshake pays for its SYN-ACK
        // and that SYN-ACK's resends on the way in.
        if (!inboundSynRateAllows(synDestHash)) {
            sendReset(packet);
            packet.releasePayload();
            return;
        }
        // A peer that never acknowledged our last SYN-ACK retries as soon as we
        // close, and each retry pays the full handshake window: measured at 62
        // give-ups from one peer in 30 minutes, 8 sends and 16s each, with
        // nothing learned between them. Refusing at the door moves the pace to
        // the peer's retry cadence instead of our resend budget. One give-up does
        // not arm this - a temporary hole on our side is not the peer's fault -
        // so what gets refused here is a peer that has failed twice, or is
        // scanning us.
        if (_manager.inSynAckCooldown(synDestHash, _context.clock().now())) {
            _context.statManager().addRateData("stream.synAckCooldownRefused", 1);
            // The gate has no memory across packets, so a peer retrying at a SYN a
            // second is refused forever. The tally is what ends it: past the limit
            // the peer is held out outright and its SYNs are dropped before they
            // reach this gate.
            _manager.noteSynAckRefusal(synDestHash, _context.clock().now());
            // One row per peer per throttle window, not one per SYN: a peer whose
            // return path is down retries several times a second, and one row per
            // retry was 14,248 rows in 10 minutes - 57% of everything the router
            // logged. The throttle writes the first refusal, then one row per
            // minute carrying how many it stands for; the stat carries the total.
            String peerTag = synDestHash != null ? synDestHash.toShortBase32() : null;
            _log.infoThrottled("streaming-synack-cooldown-" + (peerTag != null ? peerTag : "unknown"),
                               "Refusing handshake" +
                               (peerTag != null ? " from [" + peerTag + ']' : "") +
                               " -> Last SYN-ACK never acknowledged");
            // Dropped, not reset: the RESET would go out the same return path that
            // just failed to carry a SYN-ACK, and 78,105 refusals in one 40-minute
            // window is 78,105 packets spent telling a peer nothing. It retries on
            // its own cadence either way.
            packet.releasePayload();
            return;
        }
        // Re-read the max queue size dynamically — Tuner override or config change
        // applies without a restart.
        int max = getMaxQueueSize();
        // A retransmitted SYN for a handshake we have already answered is the
        // common flood case, and it used to pay for an accept-queue slot before
        // anyone noticed: 203,050 SYNs were refused as "queue full" in 12.7 hours
        // while duplicates sat in that queue. The accept worker recognises the
        // duplicate and drops it when the SYN-ACK throttle says no re-send is due,
        // so queueing one buys a slot, a dequeue and a worker iteration to arrive
        // at a drop. Ask the same question at the door.
        if (synIsRedundant(_manager.getConnectionByOutboundId(packet.getReceiveStreamId()),
                           synPeer, _context.clock().now())) {
            _context.statManager().addRateData("stream.synDupDropped", 1);
            packet.releasePayload();
            return;
        }
        // Same reasoning for the per-destination burst: the burst window is
        // already over its threshold, and the SYN would take a slot in the one
        // accept queue every peer of this destination shares, for a handshake
        // receiveConnection() goes on to gate anyway. Read the window, do not
        // record into it - the strike and ban accounting stays where it is, so a
        // SYN is never counted twice toward a ban.
        if (synDestHash != null && _manager.synBurstActive(synDestHash, _context.clock().now())) {
            _context.statManager().addRateData("stream.synBurstShed", 1);
            _log.infoThrottled("streaming-syn-burst-" + synDestHash.toShortBase32(),
                               "Dropping inbound SYN" +
                               " -> Destination over its SYN burst rate" +
                               " * From [" + synDestHash.toShortBase32() + ']');
            packet.releasePayload();
            return;
        }
        boolean success = synAdmitted(_synQueue.size(), max) && _synQueue.offer(packet);
        if (success) {
            _synEnqueueTimes.put(packet, new SynEntry(_context.clock().now(), timeoutMs));
            _synQueueProcessed.increment();
        } else {
            // Send RESET so the client can establish a new connection
            // immediately (via its own connect retry logic) rather than
            // waiting for the full RTO (~3s) before the SYN retransmits.
            // The client's connect timeout (default 60s) gives plenty of
            // time for the server to drain its accept queue.
            _log.warnThrottled("streaming-syn-queue-full",
                               Log.packRow("SYN queue full -> Reset sent to the client",
                                           "Queued: " + _synQueue.size() + " SYNs",
                                           synQueueLimitText(max)));
            sendReset(packet);
            // Ours to release - the offer failed, so no accept worker will
            // ever pick this packet up.
            packet.releasePayload();
        }
    }

    /**
     * <p>Receive an incoming connection. Polls the result queue populated
     * by accept worker threads.
     *
     * @param timeoutMs max amount of time to wait for a connection (if less
     *                  than 1ms, wait indefinitely)
     * @return the connection received, never null; a timeout or a shut-down
     *         handler is reported by throwing instead
     * @throws RouterRestartException (extends I2PException) if the router is apparently restarting
     * @throws ConnectException if the I2PServerSocket is closed, or if interrupted.
     * @throws SocketTimeoutException if a timeout was previously set with setSoTimeout and the timeout has been reached.
     */
    public Connection accept(long timeoutMs) throws RouterRestartException, ConnectException, SocketTimeoutException {
        // One line per accept() call, and a busy proxy's tunnel server calls it
        // for every connection: 490,854 of these in five hours, every one of
        // them carrying the same -1. Waiting indefinitely is the steady state
        // and tells the reader nothing to act on, so only a caller that asked
        // for a real timeout gets a line.
        if (timeoutMs >= 1 && _log.shouldDebug()) {
            _log.debug("Accept called with a " + DataHelper.formatDuration(timeoutMs) + " timeout");
        }

        // The listening period we are accepting for, captured once. If the
        // handler is stopped and started again while we wait, this reference is
        // how we learn we were parked through the close, and it still carries
        // that period's reason for closing - the new period gets a fresh object.
        ListenState state = _listenState;

        if (!_active || state != _listenState)
            return handlerInactive(state);

        long expiration = timeoutMs > 0 ? timeoutMs + _context.clock().now() : 0;
        // Read once: the interval is a setting, and re-reading it per wakeup would
        // let a mid-accept change alter how long this accept has already waited.
        long pollMs = acceptPollIntervalMs();
        while (true) {
            if (timeoutMs > 0 && expiration < _context.clock().now()) {
                throw new SocketTimeoutException("accept() timed out");
            }
            Connection con = null;
            try {
                // Never an untimed take(): stopping the handler offers nothing to
                // this queue, so an untimed wait would sleep through the shutdown
                // and the caller would never learn the socket closed.
                long remaining = timeoutMs > 0 ? expiration - _context.clock().now() : pollMs;
                if (remaining < 1) break;
                con = _resultQueue.poll(Math.min(remaining, pollMs), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                ConnectException ce = new ConnectException("Interrupted accept()");
                ce.initCause(ie);
                throw ce;
            }
            if (con != null) return con;
            // Poll timed out — check state and retry
            if (!_active || state != _listenState)
                return handlerInactive(state);
            if (state.restartPending) throw new RouterRestartException();
        }
        throw new SocketTimeoutException("accept() timed out");
    }

    /**
     * <p>The handler stopped accepting. Hand back a connection a worker already
     * produced if there is one, reset the SYNs still waiting, and report why the
     * accept cannot go on. Called only when the handler is inactive, or when the
     * caller has been parked through a close into a new listening period, so it
     * never returns a connection for a handler that is still running.
     *
     * <p>Those two cases are not the same job. When the handler is inactive the
     * queues are ours to clean up. When it is running again, only the period this
     * caller entered has ended, and both queues belong to the new listener: taking
     * from them here resets SYNs its workers are about to serve.
     *
     * @param state the listening period the caller entered, which carries the
     *              reason that period stopped
     * @return a connection a worker queued before the shutdown, if any
     * @throws RouterRestartException if the router told us it is restarting
     * @throws ConnectException if the server socket is simply closed
     */
    private Connection handlerInactive(ListenState state) throws RouterRestartException, ConnectException {
        if (_active) {
            // Reopened while this caller was parked. Leave the new period's queues
            // alone and report the reason this caller is leaving.
            if (state.restartPending)
                throw new RouterRestartException();
            throw new ConnectException("ServerSocket closed");
        }
        // Drain any remaining results
        Connection con = _resultQueue.poll();
        if (con != null) return con;
        resetQueuedSyns();
        if (state.restartPending) throw new RouterRestartException();
        throw new ConnectException("ServerSocket closed");
    }

    /**
     * <p>We found a non-SYN packet that was queued in the syn queue,
     * check to see if it has a home now, else drop it ...
     *
     * @param packet the queued packet to re-route, logged and ignored if null
     */
    private void reReceivePacket(Packet packet) {
        if (packet == null) {
            if (_log.shouldWarn()) {_log.warn("Received null packet -> Nothing to process");}
            return;
        }
        Connection con = _manager.getConnectionByOutboundId(packet.getReceiveStreamId());
        if (con != null) {
            // Send it through the packet handler again
            _log.warnThrottled("streaming-queued-packet-refound",
                               "Connection found for a queued non-SYN packet -> Reprocessing" +
                               packet.formatAsString(false));
            // false -> don't requeue, fixes a race where a SYN gets dropped
            // between here and PacketHandler, causing the packet to loop forever....
            _manager.getPacketHandler().receivePacketDirect(packet, false);
        } else {
            // log it here, just before we kill it - dest will be unknown
            if (I2PSocketManagerFull.pcapWriter != null && _context.getBooleanProperty(I2PSocketManagerFull.PROP_PCAP)) {
                packet.logTCPDump(null);
            }
            // goodbye
            _log.warnThrottled("streaming-queued-packet-no-connection",
                               "Connection not found for a queued non-SYN packet -> Dropped" +
                               packet.formatAsString(false));
            packet.releasePayload();
        }
    }

    /**
     * <p>Send a reset in response to this packet, but only if it
     * contains a FROM field and Signature that can be verified.
     *
     * @param packet the incoming packet we're responding to
     */
    private void sendReset(Packet packet) {
        if (packet == null) {
            if (_log.shouldWarn()) {_log.warn("Received null packet, cannot send RESET");}
            return;
        }
        ByteArray ba = _cache.acquire();
        boolean ok = packet.verifySignature(_context, ba.getData());
        // verifySignature() hashes the received buffer in place, or rebuilds
        // the packet into this one, so no stale bytes are read - skip the memset
        _cache.release(ba, false);
        if (!ok) {
            _log.warnThrottled("streaming-reset-unverifiable",
                               "Cannot send RESET for an unverifiable packet -> Ignored" +
                               packet.formatAsString(false));
            return;
        }
        PacketLocal reply = new PacketLocal(_context, packet.getOptionalFrom(), packet.getSession());
        reply.setFlag(Packet.FLAG_RESET | Packet.FLAG_SIGNATURE_INCLUDED);
        reply.setAckThrough(packet.getSequenceNum());
        reply.setSendStreamId(packet.getReceiveStreamId());
        reply.setReceiveStreamId(0);
        reply.setLocalPort(packet.getLocalPort());
        reply.setRemotePort(packet.getRemotePort());
        if (_log.shouldDebug()) {_log.debug("Sending RESET: " + reply + " because of " + packet);}
        _manager.getPacketQueue().enqueue(reply); // this just sends the packet - no retries or whatnot
    }

    /**
     * <p>Re-send a SYN-ACK in response to a retransmitted SYN for an existing connection.
     * This prevents the race condition where:
     * 1. Client sends SYN, server creates connection, sends SYN-ACK
     * 2. Client retransmits SYN before receiving SYN-ACK (RTT &gt; RTO)
     * 3. Server destroys the old connection (which the client already completed handshake on)
     * 4. Client's data arrives on dead stream IDs - dropped forever
     * <p>
     * Instead, we just re-send the SYN-ACK for the existing connection, which is
     * the standard TCP behavior for retransmitted SYNs.
     *
     * @param con the existing connection to re-send the SYN-ACK for
     * @param syn the retransmitted SYN packet
     */
    private void resendSynAck(Connection con, Packet syn) {
        PacketLocal reply = new PacketLocal(_context, con.getRemotePeer(), syn.getSession());
        reply.setFlag(Packet.FLAG_SYNCHRONIZE | Packet.FLAG_SIGNATURE_INCLUDED);
        reply.setSequenceNum(0);
        reply.setAckThrough(syn.getSequenceNum());
        reply.setSendStreamId(con.getSendStreamId());
        reply.setReceiveStreamId(con.getReceiveStreamId());
        reply.setLocalPort(syn.getLocalPort());
        reply.setRemotePort(syn.getRemotePort());
        int mtu = con.getOptions().getMaxMessageSize();
        reply.setFlag(Packet.FLAG_MAX_PACKET_SIZE_INCLUDED);
        reply.setOptionalMaxSize(mtu);
        if (_log.shouldDebug()) {_log.debug("Re-sending SYN-ACK: " + reply + " for existing " + con);}
        if (_manager.getPacketQueue().enqueue(reply)) {
            // only advance the throttle window if the packet was actually queued;
            // a failed enqueue (dead queue) must not consume re-send budget
            con.recordSynAckResend(_context.clock().now());
        }
    }

    /**
     * <p>The WARN line for an inbound SYN dropped because the spec requires a SYN's
     * sequence number to be zero and this one is not. The number and the sender
     * are both printed because the drop is only actionable if a reader can tell
     * one flooding destination apart from many clients whose implementation is
     * simply wrong.
     * <p>
     * Idempotent and side-effect free so it can be unit-tested. Both ingress
     * paths report the drop through this one formatter, so the message stays one
     * greppable class of drop rather than two similar ones.
     *
     * @param seqNum the sequence number the SYN carried, never zero
     * @param from the destination that sent it, null if the packet carried no
     *             source
     * @return the single-line message, with the destination bracketed so the
     *         console links it
     * @since 0.9.72+
     */
    static String badSynLine(long seqNum, Destination from) {
        return "Dropping SYN -> Sequence number is not zero"
               + " * Seq: " + seqNum
               + (from != null ? " * From: [" + from.calculateHash().toShortBase32() + "]" : "");
    }

    /**
     * <p>Build a diagnostic message for a SYN that expired on the accept queue
     * without being accepted.  The historical message ("Expired on the SYN
     * queue: " + packet) printed only stream IDs and flags — no peer hash, no
     * queue pressure, no timeout — so a flood of these read as identical
     * trailing-colon lines that could not be attributed or rate-assessed.
     * <p>This surfaces the data needed to tell "one flooding dest" apart from
     * "many legit clients the app never accepted":
     * <ul>
     * <li>the <em>source</em> dest hash (short base32 prefix), which is the
     * peer that sent the SYN and what the per-dest flood gate keys on;</li>
     * <li>current queue depth vs max, so a spike is visible as near-full;</li>
     * <li>the effective accept timeout that expired it (evidence-gated clamp).</li>
     * </ul>
     * <p>Idempotent and side-effect free so it can be unit-tested; the appends
     * to {@code out} let the same formatting be reused for other SYN expiry
     * reports (e.g. DEBUG-level summaries) without duplicating the format.
     *
     * @param syn the expired SYN, described as "null SYN" when null
     * @param out the buffer receiving the packet description
     * @since 0.9.71+
     */
    static void synExpirySummary(Packet syn, StringBuilder out) {
        if (syn == null) {out.append("null SYN"); return;}
        if (syn.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {out.append("SYN ");}
        else {out.append("Pkt ");}
        out.append(syn.getSequenceNum());
        Destination from = syn.getOptionalFrom();
        if (from != null) {
            out.append(" from [").append(from.calculateHash().toShortBase32()).append(']');
        }
        out.append(" streamIDs [").append(Packet.toId(syn.getReceiveStreamId()))
           .append('/').append(Packet.toId(syn.getSendStreamId())).append(']');
    }

    /**
     * <p>Full single-line DEBUG detail for a timed-out SYN, folding in both the
     * packet detail and the queue/timeout pressure that caused the expiry.
     * The WARN-level report is one aggregate per sweep in {@code SynReaper}.
     *
     * @param syn the expired SYN, described as "null SYN" when null
     * @param queueDepth the accept queue depth at expiry, as the count of unaccepted SYNs
     * @param maxQueueSize the configured queue cap, 0 when uncapped
     * @param timeoutMs the accept window in ms that elapsed before this SYN expired
     * @return the complete single-line WARN message
     * @since 0.9.71+
     */
    static String synExpiryMessage(Packet syn, int queueDepth, int maxQueueSize, int timeoutMs) {
        StringBuilder out = new StringBuilder(96);
        out.append("Expired on SYN queue (accept timeout ").append(timeoutMs).append("ms, ");
        if (maxQueueSize > 0) {
            out.append(queueDepth).append('/').append(maxQueueSize);
        } else {
            out.append("depth ").append(queueDepth);
        }
        out.append("): ");
        synExpirySummary(syn, out);
        return out.toString();
    }

    /**
     * <p>Accept-queue bookkeeping for one enqueued SYN.
     * <p>Holds the enqueue clock-time and the accept-timeout snapshot taken at
     * that moment. The timeout is snapshotted because the adaptive
     * {@link #getEffectiveAcceptTimeout} moves as tunnel health changes; the
     * expiry must match what the client was quoted, not what health looks like
     * later. A worker that polls the SYN stores a fresh record, so expiry keeps
     * tracking the most recent quote.
     */
    static class SynEntry {
        /** <p>Clock time, in ms since the epoch, when this SYN was enqueued. */
        final long enqueuedMs;
        /** <p>Accept window, in ms, snapshotted from the adaptive timeout at enqueue time. */
        final int timeoutMs;

        /**
         * <p>Records one enqueued SYN against the accept window that was quoted to the client.
         * @param enqueuedMs clock time, in ms since the epoch, when the SYN was enqueued
         * @param timeoutMs accept window in ms, snapshotted from the adaptive timeout
         */
        SynEntry(long enqueuedMs, int timeoutMs) {this.enqueuedMs = enqueuedMs; this.timeoutMs = timeoutMs;}

        /**
         * <p>Tests whether this SYN has waited out its accept window.
         * @param now current clock time in ms since the epoch
         * @return true once the accept window has fully elapsed
         */
        boolean expired(long now) {return now - enqueuedMs >= timeoutMs;}
    }

    /**
     * <p>Periodic reaper that removes SYN packets from the accept queue after
     * their accept timeout has elapsed, sending a reset if it was a SYN.
     * <p>Replaces two per-SYN {@code TimedEvent}s (one at enqueue in
     * {@link #receiveNewSyn(Packet)}, one at dequeue in the accept worker) with
     * a single self-rescheduling event that scans the enqueue table every
     * {@link #SYN_SWEEP_INTERVAL}. Under a SYN flood the old model posted O(n)
     * timer events per second. This is O(1) posts per second regardless of
     * load. The time-between-sweeps bound means a SYN may persist at most
     * one interval past its timeout — negligible against 10s+ accept timeouts.
     * <p>The two-argument removal on the concurrent map is atomic against the
     * worker's refresh, so a packet that was re-quoted after this sweep read its
     * entry is left alone for the next sweep.
     * <p>One instance per handler, held in {@link #_synReaper}: armed by
     * {@code startAcceptWorkers()} and cancelled by {@code setActive(false)}.
     */
    private class SynReaper extends SimpleTimer2.TimedEvent {
        /** <p>Builds the half open connection reaper. */
        SynReaper() {super();}

        public void timeReached() {
            int max = getMaxQueueSize();
            long now = _context.clock().now();
            int expired = 0;
            int timeoutMs = 0;
            for (Map.Entry<Packet, SynEntry> e : _synEnqueueTimes.entrySet()) {
                SynEntry entry = e.getValue();
                if (!entry.expired(now)) {continue;}
                Packet syn = e.getKey();
                // atomic vs. the worker's refresh: only reap the record we read
                if (!_synEnqueueTimes.remove(syn, entry)) {continue;}
                if (_synQueue.remove(syn)) {
                    _synQueueExpired.increment();
                    if (syn.isFlagSet(Packet.FLAG_SYNCHRONIZE)) {
                        expired++;
                        timeoutMs = entry.timeoutMs;
                        if (_log.shouldDebug())
                            _log.debug(synExpiryMessage(syn, _synQueue.size(),
                                                        getMaxQueueSize(), entry.timeoutMs));
                        sendReset(syn);
                        // Ours to release - remove() above won the race with any
                        // accept worker, so this packet is off the queue for good.
                        syn.releasePayload();
                    } else {
                        reReceivePacket(syn);
                    }
                }
                // else: packet was already polled; the reaper only cleans the
                // stale record so a rejected SYN doesn't linger in the table.
            }
            // One aggregate per sweep. A full SYN queue expires thousands of
            // connections at once; the per-packet lines bury the only fact
            // that matters, which is how many and how deep.
            if (expired > 0 && _log.shouldDebug()) {
                _log.debug(synExpiryTally(expired, timeoutMs, _synQueue.size(), max));
            }
            // Scale up on what the drain just saw, not only on the depth. A
            // deep queue drained by one worker leaves every SYN behind it
            // waiting the full timeout, but a listener with no worker at all
            // resets handshakes long before the depth rule opens.
            if (_active) {
                int queued = _synQueue.size();
                int workers = _activeWorkerCount.get();
                // One sample per sweep, taken on the same numbers the sweep is
                // acting on: depth and worker count are what separate a queue that
                // is too small from a pool that is too thin.
                _context.statManager().addRateData("stream.con.synQueueDepth", queued);
                _context.statManager().addRateData("stream.con.acceptWorkers", workers);
                if (acceptWorkerFloor(workers, getAcceptWorkerCount())) {
                    // The configured count is above what is running - an operator
                    // or the Tuner raised it - so the sweep serves it instead of
                    // waiting for the next listener to be opened.
                    startAcceptWorker();
                    if (_log.shouldInfo())
                        _log.info(acceptWorkerRaiseText(getAcceptWorkerCount(), workers, queued));
                } else if (acceptWorkerNeeded(queued, max, workers, expired)) {
                    startAcceptWorker();
                    if (_log.shouldInfo()) {
                        _log.info(synQueuePressureText(queued, max, _activeWorkerCount.get(), expired));
                    }
                }
                // And scale down on the same setting. The Tuner can lower the
                // accept-worker count, but a worker loops while the handler is
                // active and never ends itself, so before this a pool started at
                // four kept four threads after the setting said two - the tuning
                // page reported a count the router was not running. Asked for only
                // on an empty queue: retiring into a queue that holds SYNs would
                // hand that work to the workers that stay.
                int surplus = acceptWorkerSurplus(workers, getAcceptWorkerCount());
                if (surplus > 0 && queued == 0) {
                    _retireWorkers.set(surplus);
                    _log.infoThrottled("streaming-accept-retire",
                                       acceptWorkerRetireText(getAcceptWorkerCount(), workers));
                } else {
                    _retireWorkers.set(0);
                }
            }
            if (_active)
                _timer.addEvent(this, SYN_SWEEP_INTERVAL);
        }
    }

    /**
     * <p>Simple end-of-queue marker.
     * The standard class limits the delay to POISON_MAX_DELAY_REQUEST so
     * an evil user can't use this to shut us down.
     */
    private static class PoisonPacket extends Packet {
        /** <p>Delay request that stops a sender thread. */
        public static final int POISON_MAX_DELAY_REQUEST = Packet.MAX_DELAY_REQUEST + 1;

        /** <p>Builds the packet that stops a sender thread. */
        public PoisonPacket() {super(null);}

        @Override
        public int getOptionalDelay() {return POISON_MAX_DELAY_REQUEST;}

        @Override
        public String toString() {return "POISON";}
    }

}

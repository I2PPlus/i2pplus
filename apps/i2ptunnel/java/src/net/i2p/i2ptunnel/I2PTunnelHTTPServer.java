/* I2PTunnel is GPL'ed (with the exception mentioned in I2PTunnel.java)
 * (c) 2003 - 2004 mihi
 */
package net.i2p.i2ptunnel;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.SSLException;
import net.i2p.I2PAppContext;
import net.i2p.client.streaming.I2PSocket;
import net.i2p.client.streaming.I2PSocketException;
import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.util.Addresses;
import net.i2p.util.EventDispatcher;
import net.i2p.stat.RateConstants;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.SystemVersion;

import java.nio.charset.StandardCharsets;
/**
 * <p>HTTP server tunnel that filters headers and provides compression.
 * <p>
 * Extends I2PTunnelServer to filter HTTP headers from client to server,
 * replacing the Host header with configured value. Compresses HTTP message
 * body and sets Content-Encoding: x-i2p-gzip when browser requests
 * Accept-Encoding: x-i2p-gzip.
 * <p>
 * Features include POST/PUT rate limiting, referer and user-agent rejection,
 * inproxy detection, HTTP blocklist support, keepalive management,
 * and response header security filtering.
 */
public class I2PTunnelHTTPServer extends I2PTunnelServer {

    /**
     * <p>Post throttle window (seconds).
     */
    public static final int DEFAULT_POST_BAN_TIME = 15*60;
    /** <p>Default max posts per window. */
    public static final int DEFAULT_POST_MAX = 16;
    /** <p>Default total ban time for excessive posts. */
    public static final int DEFAULT_POST_TOTAL_BAN_TIME = 10*60;
    /** <p>Default max total posts before ban. */
    public static final int DEFAULT_POST_TOTAL_MAX = 30;
    /** <p>Default post rate-limit window (seconds). */
    public static final int DEFAULT_POST_WINDOW = 3*60;
    /** <p>Default keepalive setting for HTTP persistent connections. */
    private static final boolean DEFAULT_KEEPALIVE = true;
    /** <p>Config key for post ban time. */
    public static final String OPT_POST_BAN_TIME = "postBanTime";
    /** <p>Config key for max posts. */
    public static final String OPT_POST_MAX = "maxPosts";
    /** <p>Config key for post total ban time. */
    public static final String OPT_POST_TOTAL_BAN_TIME = "postTotalBanTime";
    /** <p>Config key for max total posts. */
    public static final String OPT_POST_TOTAL_MAX = "maxTotalPosts";
    /** <p>Config key for post check time window. */
    public static final String OPT_POST_WINDOW = "postCheckTime";

    /**
     * <p>Ceiling on a request host as it is logged. The Host header is
     * attacker-controlled and a header line may be 8 KB, so an unbounded host
     * would put an 8 KB value on one log line. 64 keeps the widest line under
     * 100 characters, and a FQDN is 253 at most.
     */
    private static final int MAX_LOG_HOST_LEN = 64;

    /**
     * <p>The IPv4 wildcard address, named rather than parsed: the IPv4 pattern
     * the tree uses for literals requires a non-zero first field, so this form
     * is not an address to it.
     */
    private static final String WILDCARD_V4 = "0.0.0.0";

    /** <p>The IPv6 wildcard address, named for the same reason. */
    private static final String WILDCARD_V6 = "::";

    /**
     * <p>The one host name that always means loopback. Every other name is
     * accepted as given, since resolving it is what let a client drive the
     * router's resolver.
     */
    private static final String LOOPBACK_NAME = "localhost";

    /**
     * <p>Minimum interval between per-client "Request error" warnings. A single
     * torrent client reconnecting without sending a request produced 1000+
     * read timeouts in one rotation, which buried every other warning.
     * @since 0.9.71+
     */
    static final long REQUEST_ERROR_LOG_INTERVAL_MS = 5 * 60 * 1000;

    /**
     * <p>Cap on distinct clients tracked for warning rate limiting, so a
     * flood from many distinct peers cannot grow this map without bound.
     * @since 0.9.71+
     */
    static final int MAX_TRACKED_ERROR_CLIENTS = 1024;

    /**
     * <p>Last time each client was logged for a request error, for rate limiting.
     * Keyed on the base32 destination; bounded by {@link #MAX_TRACKED_ERROR_CLIENTS}.
     * @since 0.9.71+
     */
    private static final Map<String, Long> _lastErrorLogTime = new ConcurrentHashMap<>(64);

    /**
     * <p>Decide whether a request-error warning should be emitted for a client.
     * First occurrence for a client is always logged; subsequent ones only
     * after {@link #REQUEST_ERROR_LOG_INTERVAL_MS}. Evicts the oldest entries
     * once the tracking map is full, so a burst of distinct peers cannot
     * grow it without bound.
     *
     * @param peerB32 client base32, may be null
     * @param now current time in ms
     * @return true if the caller should log at WARN
     * @since 0.9.71+
     */
    static boolean shouldLogRequestError(String peerB32, long now) {
        if (peerB32 == null) {return true;}
        Long last = _lastErrorLogTime.get(peerB32);
        if (last != null && (now - last) < REQUEST_ERROR_LOG_INTERVAL_MS) {return false;}
        if (_lastErrorLogTime.size() >= MAX_TRACKED_ERROR_CLIENTS) {
            evictOldestErrorClients(now);
        }
        _lastErrorLogTime.put(peerB32, now);
        return true;
    }

    /**
     * <p>Free space in the tracking map, guaranteeing it never exceeds
     * {@link #MAX_TRACKED_ERROR_CLIENTS}. First drops clients whose last
     * warning is older than the log interval. If that is not enough (a burst
     * of distinct peers inside one interval leaves nothing stale), the single
     * oldest entry is evicted so the bound always holds. This runs only on the
     * overflow path, never on the normal per-request check.
     *
     * @param now current time in ms
     * @since 0.9.71+
     */
    private static void evictOldestErrorClients(long now) {
        _lastErrorLogTime.entrySet().removeIf(e -> (now - e.getValue()) >= REQUEST_ERROR_LOG_INTERVAL_MS);
        if (_lastErrorLogTime.size() < MAX_TRACKED_ERROR_CLIENTS) {return;}
        String oldestKey = null;
        long oldestTime = Long.MAX_VALUE;
        for (Map.Entry<String, Long> e : _lastErrorLogTime.entrySet()) {
            if (e.getValue() < oldestTime) {
                oldestTime = e.getValue();
                oldestKey = e.getKey();
            }
        }
        if (oldestKey != null) {_lastErrorLogTime.remove(oldestKey);}
    }

    /**
     * <p>Test seam: clear the request-error rate limiting state.
     * @since 0.9.71+
     */
    static void resetRequestErrorLimiter() { _lastErrorLogTime.clear(); }

    /**
     * <p>Test seam: number of clients currently tracked.
     * @return tracked client count
     * @since 0.9.71+
     */
    static int trackedErrorClients() { return _lastErrorLogTime.size(); }

    /**
     * <p>Per-tunnel I/O pools for Server→Client data transfer, keyed by this
     * server instance so a saturated dest cannot consume every IO thread.
     * Sized as shares of {@link TunnelControllerGroup#getIOTransferThreads}.
     * Separate from the runner pool so pinned runner threads are never
     * consumed by slow downloads.
     * @since 0.9.71+
     */
    private static final ConcurrentHashMap<Object, ThreadPoolExecutor> _ioPools =
        new ConcurrentHashMap<>(4);
    /** <p>Lock for creating the shared IO executor. */
    private static final Object _ioExecutorLock = new Object();
    /**
     * <p>
     * Default I/O transfer threads (global budget); Tuner adjusts via {@link TunnelControllerGroup}.
     * Sized for concurrent body transfers across many server tunnels (e.g. 16
     * eepsites x floor 8 = 128 threads when fully loaded).
     */
    static volatile int ioTransferThreads =
        Math.max(32, Math.min(128, Runtime.getRuntime().availableProcessors() * 4));
    /**
     * <p>Absolute floor for the global I/O budget. One transfer minimum, so the
     * budget can never be tuned below the per-tunnel reservation in
     * {@link #IO_POOL_FLOOR}; the per-pool floor is derived from it in
     * {@link #ioPoolFloor}.
     * @since 0.9.71+
     */
    static final int IO_THREADS_MIN = 1;
    /**
     * <p>Guaranteed I/O transfer threads for one live server tunnel.
     *
     * <p>One, not a larger number: a reservation exists so a tunnel's body
     * transfer can never wait forever behind other tunnels, and one worker per
     * tunnel is all that guarantees. A bigger reservation is unaffordable in the
     * same way a bigger floor always is — the global budget has to cover every
     * live tunnel before any of them gets load-based headroom, so a floor of 4
     * strands the budget on a router with a couple of eepsites and starves it on
     * a router with a dozen. One per tunnel means the budget covers N tunnels
     * for any N the router actually runs, and the elastic path in
     * {@link #growIOExecutorForDemand} supplies the concurrency a busy tunnel
     * needs when it arrives rather than at startup.
     *
     * @since 0.9.72+
     */
    static final int IO_POOL_FLOOR = 1;
    /** <p>Maximum global I/O budget (Tuner max must match). @since 0.9.71+. */
    static final int IO_THREADS_MAX = maxIOThreads();
    /**
     * <p>Sample periods for the I/O transfer load stat. Five minutes is included
     * because a body transfer holds its thread for the whole transfer, so the
     * per-minute view is noisy while the five-minute one shows the trend the
     * operator needs against the pool's ceiling.
     */
    private static final long[] IO_TRANSFER_RATES = {
        RateConstants.ONE_MINUTE, RateConstants.FIVE_MINUTES,
        RateConstants.TEN_MINUTES, RateConstants.ONE_HOUR };

    /**
     * <p>Heap-derived ceiling on the I/O transfer budget.
     *
     * <p>Each I/O thread holds 16 KB of buffer plus a 16 KB BufferedInputStream
     * and is blocked for the whole of a body transfer, so a thread costs roughly
     * an order of magnitude more than a runner-pool task, which finishes in
     * microseconds. Costing the divisor accordingly: 4 MB per thread rather than
     * the 2 MB the runner pool uses. At 8 GB that is 2048 threads, adding roughly
     * 190 MB to a 1.2 GB footprint — comfortable, and still large headroom over
     * the few hundred concurrent transfers a 40 K-client tracker produces at a
     * 30-minute announce interval.
     *
     * <p>The ceiling is burst headroom, not residency: {@code allowCoreThreadTimeOut}
     * with a 30-second keepalive reaps threads half a minute after their last
     * task, so an idle pool costs nothing whatever the ceiling says.
     *
     * @return the memory-feasible I/O thread ceiling, in [1024, 16384]
     * @since 0.9.71+
     */
    public static int maxIOThreads() {
        return Math.max(1024, Math.min(16384,
                (int) (SystemVersion.getMaxMemory() / (4L * 1024 * 1024))));
    }

    /**
     * <p>Floor for the configured stall window, ms. A window below this is
     * shorter than any pause in a bulk transfer over a congested path and
     * aborts healthy downloads; bodies that have moved megabytes scale up
     * further via {@link #computeStallWindowMs}.
     * @since 0.9.71+
     */
    static final long STALL_WINDOW_FLOOR_MS = 60_000L;
    /**
     * <p>The stall window for Server→Client transfers, ms, adjustable by the
     * Tuner between the floor and max. If no read/write progress occurs for this
     * long, the transfer is considered stalled and cancelled. Measured between
     * progress events, not as a total transfer deadline - multi-minute I2P
     * downloads are expected and must not be killed.
     */
    static volatile long ioStallTimeoutMs = STALL_WINDOW_FLOOR_MS;
    /**
     * <p>Monotonically increasing counter of stall events detected by runOnIO
     * or the Sender. Used by the Tuner as the observed signal for stall
     * timeout adjustment.
     */
    static final AtomicLong _stallEventCount = new AtomicLong();

    /**
     * <p>Stat holding one event per transfer stopped by the stall timeout. The
     * Tuner declares this name as the signal for
     * {@code i2ptunnel.serverIO.stallTimeoutMs}; the Tuner reads the live
     * counter above for its decision and this stat is the operator's history of
     * the same quantity, so the two must stay the same name.
     *
     * @since 0.9.72+
     */
    static final String STALL_EVENT_STAT = "i2ptunnel.serverIO.stallEvents";

    /**
     * <p>Bodies aborted because the I/O pool was saturated. A response aborted
     * here reaches the client as a truncated body, which is otherwise
     * indistinguishable from a socket close or a read timeout, so the counter
     * is what lets the cause be told apart in the log and on the console.
     * @since 0.9.71+
     */
    private static final AtomicLong _bodyAbortCount = new AtomicLong();

      /**
       * <p>Count of bodies dropped because the I/O pool had no free worker.
       *
       * @return bodies aborted due to I/O pool saturation since router start
       * @since 0.9.71+
       */
    public static long getBodyAbortCount() { return _bodyAbortCount.get(); }

    /**
     * <p>Get (creating on first use) this tunnel's private I/O pool for data
     * transfer. The pool is a share of the global ioTransferThreads budget so
     * one tunnel's bulk downloads cannot starve another's.
     *
     * @return non-null, this tunnel's I/O executor
     * @since 0.9.71+
     */
    ThreadPoolExecutor getIOExecutor() {
        synchronized (_ioExecutorLock) {
            ThreadPoolExecutor ex = _ioPools.get(this);
            if (ex == null || ex.isShutdown()) {
                ex = createIOExecutor(ioPoolFloor());
                _ioPools.put(this, ex);
            }
            rebalanceIOPools();
            return _ioPools.get(this);
        }
    }

    /**
     * <p>Grow this tunnel's runner pool if work is backing up, immediately before a
     * submit.
     *
     * <p>The fast path is one atomic load of the queue depth, so a request that
     * finds a free pool pays nothing. Only when the queue holds work is
     * {@code getActiveCount()} consulted, because that takes the pool's mainLock and
     * would otherwise be a per-request monitor acquisition on a busy tunnel.
     *
     * <p>Growing here rather than in the accept loop is deliberate: the accept loop
     * owns the server handler pool, and the runner pool is only reachable from a
     * request that has already been parsed.
     *
     * @since 0.9.71+
     */
     private void growRunnerPoolForSubmit() {
         TunnelControllerGroup tcg = _tcg;
         ThreadPoolExecutor ex = _clientExecutor;
         if (tcg == null || ex == null || ex.isShutdown()) {return;}
         int q = ex.getQueue().size();
         if (q <= 0) {
             // Nothing queued. The idle observation is what lets a stale elevation
             // decay, so it must be reported even on the quiet path — a pool that was
             // elevated under load otherwise holds its floor on the shared budget
             // forever. noteRunnerIdle returns immediately for a pool that was never
             // elevated, so an unelevated tunnel pays one map lookup.
             tcg.noteRunnerIdle(this);
             return;
         }
         tcg.growRunnerExecutorForLoad(this, q, ex.getActiveCount());
     }

    /**
     * <p>Report a runner-pool rejection to the Tuner and the log.
     *
     * <p>The shed stat is the point of this method. It is the unambiguous overload
     * signal {@code I2PTunnelClientRunnerMaxParam} grows on, and the server paths
     * that reject never wrote it: {@code i2ptunnel.clientConnectionShed} read
     * "No lifetime events" on a live router that was rejecting about 1.7 requests
     * a second. Without the write the Tuner reads such a tunnel as idle and decays
     * its runner budget toward the floor while the tunnel rejects at its share.
     *
     * <p>The active-thread sample is taken here because this is the only instant
     * the pool is observably pinned; the accept-loop sample is taken before the
     * work starts and reads low. Closing the connection is left to the caller,
     * which knows what it opened.
     *
     * @param tunnelId the tunnel identifier for the log line
     * @param peerB32 the client's base32 address for the log line
     * @since 0.9.71+
     */
    private void reportRunnerShed(String tunnelId, String peerB32) {
        TunnelControllerGroup.sampleRunnerActiveThreads(_clientExecutor);
        I2PAppContext ctx = getTunnel().getContext();
        if (ctx != null) {
            // No try/catch: StatManager.addRateData silently DEBUGs for
            // unregistered stats, never throws. The stat is registered in
            // I2PTunnelServer, which runs before any accept can reach here.
            ctx.statManager().addRateData("i2ptunnel.clientConnectionShed", 1L);
        }
        long now = ctx != null ? ctx.clock().now() : System.currentTimeMillis();
        if (now - _lastShedLog < SHED_LOG_THROTTLE_MS) {return;}
        _lastShedLog = now;
        if (_log.shouldWarn())
            _log.warn("[HTTPServer] Executor pool saturated -> Rejecting the request" +
                      clientSegments(tunnelId, peerB32));
    }

    /** <p>Minimum interval between shed warnings for this listener. */
    private static final long SHED_LOG_THROTTLE_MS = 5 * 60 * 1000L;
    /** <p>When the last overload shed was logged. */
    private volatile long _lastShedLog;

    /**
     * <p>Maximum queued body tasks for an I/O pool with {@code threads} workers.
     * The queue is bounded so a saturated pool cannot park an unbounded number
     * of sockets with their browser and I2P streams open; overflow runs the
     * body on the handler thread instead (see {@link #handOffBody}), which
     * preserves a response whose headers were already sent. Package-visible
     * for tests.
     *
     * @param threads pool worker count (already floored)
     * @return queue capacity, at least 32
     * @since 0.9.71+
     */
    static int ioQueueCap(int threads) {
        return Math.max(32, threads * 4);
    }

    /**
     * <p>Create a fixed-size I/O transfer pool. Package-visible for tests.
     *
     * @param threads fixed core/max worker count
     * @return non-null executor with a bounded queue ({@link #ioQueueCap(int)})
     * @since 0.9.71+
     */
    static ThreadPoolExecutor createIOExecutor(int threads) {
        int n = Math.max(ioPoolFloor(), threads);
        ThreadPoolExecutor ex = new ThreadPoolExecutor(n, n,
            30L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(ioQueueCap(n)),
            r -> {
                Thread t = new Thread(r, "IOTransfer");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });
        ex.allowCoreThreadTimeOut(true);
        return ex;
    }

    /**
     * <p>Rebalance every live I/O pool from the global ioTransferThreads budget.
     * Must run under {@link #_ioExecutorLock}.
     *
     * <p>Grows pools only. A pool's ceiling is where its elastic headroom is
     * remembered; its idle threads are already reclaimed by the pool's own
     * 30-second core-thread timeout, so a generous ceiling costs nothing while
     * the tunnel is quiet, and clamping the ceiling back between two transfers
     * of one burst would make the pool pay the grow path again on every submit.
     * The budget caps what the pools may commit to, not what each is pinned to.
     *
     * @since 0.9.71+
     */
    private static void rebalanceIOPools() {
        int n = _ioPools.size();
        if (n == 0) {return;}
        int budget = ioTransferThreads;
        int[] desired = new int[n];
        int w = 0;
        for (ThreadPoolExecutor ex : _ioPools.values()) {
            int load = ex != null && !ex.isShutdown()
                    ? ex.getActiveCount() + ex.getQueue().size() : 0;
            // An idle pool requests nothing rather than the whole budget. The old
            // code asked for the full budget from every pool, so an idle eepsite
            // had as much claim on a proportional cut as a tracker under load, and
            // the tracker's share fell as the tunnel count rose.
            desired[w++] = load > 0 ? budget : ioPoolFloor();
        }
        int[] alloc = TunnelControllerGroup.allocateServerThreads(budget, desired, ioPoolFloor());
        // Soft-floor: never starve a live tunnel below ioPoolFloor() even when
        // the global budget cannot cover every pool. Brief oversubscription is
        // preferable to body Senders queueing past the browser body-stall.
        for (int i = 0; i < alloc.length; i++) {
            if (alloc[i] < ioPoolFloor()) {alloc[i] = ioPoolFloor();}
        }
        int idx = 0;
        for (ThreadPoolExecutor ex : _ioPools.values()) {
            int want = alloc[idx++];
            if (ex == null || ex.isShutdown()) {continue;}
            // Never shrink: the reservation, and any headroom a burst already
            // claimed, stay. The budget only ever sets a higher ceiling.
            if (want > ex.getMaximumPoolSize()) {resizeIOExecutor(ex, want);}
        }
    }

    /**
     * <p>Resize an I/O pool, preserving core == max.
     * @param ex the pool; ignored if null or shut down
     * @param newThreads the new fixed size
     * @since 0.9.71+
     */
    private static void resizeIOExecutor(ThreadPoolExecutor ex, int newThreads) {
        if (ex == null || ex.isShutdown()) {return;}
        if (newThreads > ex.getMaximumPoolSize()) {
            ex.setMaximumPoolSize(newThreads);
            ex.setCorePoolSize(newThreads);
        } else {
            ex.setCorePoolSize(newThreads);
            ex.setMaximumPoolSize(newThreads);
        }
    }

    /**
     * <p>Deregister this tunnel's I/O pool on stop so its budget share is freed.
     * @since 0.9.71+
     */
    private void ioPoolStopped() {
        synchronized (_ioExecutorLock) {
            ThreadPoolExecutor ex = _ioPools.remove(this);
            if (ex != null) {ex.shutdown();}
            rebalanceIOPools();
        }
    }

    /**
     * <p>Trigger a full I/O-pool rebalance after a global budget change (Tuner).
     * @since 0.9.71+
     */
    static void rebalanceAllIOPools() {
        synchronized (_ioExecutorLock) {
            rebalanceIOPools();
        }
    }

    /**
     * <p>Get the saturation pressure summed across all live I/O pools:
     * running workers plus queued transfers. Used by the Tuner as the
     * reactive growth signal (queued bodies count as pressure so a backlog
     * grows the budget on the next cycle, not only when workers are full).
     *
     * @return active + queued transfers across pools, or 0 if none created
     * @since 0.9.71+
     */
    public static int getIOTransferActiveCount() {
        synchronized (_ioExecutorLock) {
            int total = 0;
            for (ThreadPoolExecutor ex : _ioPools.values()) {
                if (ex != null) {total += ex.getActiveCount() + ex.getQueue().size();}
            }
            return total;
        }
    }

    /**
     * <p>The busiest pool's utilization: its active plus queued transfers divided
     * by its present maximum, as a rate that may exceed 1.0 when the queue is
     * backing up past the pool's ceiling.
     *
     * <p>Operator-facing only — this is NOT the tuner's growth signal, and it
     * cannot be. The denominator is the pool's own maximum, which the tuner set,
     * so the ratio measures the pool against itself rather than against demand:
     * at the budget's floor of 8 with four tunnels the floor came to 2, one
     * bulk transfer read as 0.5 utilisation, and that sat exactly in the policy's
     * hold band — the budget could neither grow nor shrink however many transfers
     * queued behind it. The tuner reads absolute demand from
     * {@link #getIOTransferActiveCount()} instead, and
     * {@link #getIOSumPoolMaxima()} is what that demand is compared against.
     *
     * @return the busiest pool's utilization rate, or 0.0 when no pools exist
     * @since 0.9.71+
     */
    public static double getIOMaxPoolUtilization() {
        synchronized (_ioExecutorLock) {
            double max = 0.0d;
            for (ThreadPoolExecutor ex : _ioPools.values()) {
                if (ex == null || ex.isShutdown()) {continue;}
                int cap = ex.getMaximumPoolSize();
                if (cap <= 0) {continue;}
                double util = (double) (ex.getActiveCount() + ex.getQueue().size()) / (double) cap;
                if (util > max) {max = util;}
            }
            return max;
        }
    }

    /**
     * <p>The floor for one I/O pool, proportional to the budget and pool count.
     *
     * <p>Every earlier derivation of this number was a share of the global
     * budget, and every share of the budget is a function of the budget: at the
     * Tuner's floor of 8 with four tunnels the floor came to 2, so one bulk
     * download filled a pool and the next queued behind it. Measured live on
     * update.skank: a 347 MB body copy held one of those two threads and moved
     * 0 bytes in 16 seconds while the tracker's announces took the other.
     *
     * <p>The floor is now a flat reservation of one worker per tunnel, which is
     * the minimum that guarantees a tunnel's body is never blocked behind
     * another tunnel's, and which the budget can cover for any tunnel count the
     * router actually runs. Concurrency beyond the reservation is not allocated
     * at all — it is taken on demand at submit time by
     * {@link #growIOExecutorForDemand}, and reclaimed by the pool's own 30-second
     * core-thread timeout, so an idle tunnel holds threads whether its ceiling
     * is 1 or 1000.
     *
     * @return the per-pool floor, never below {@link #IO_THREADS_MIN}
     * @since 0.9.71+
     */
    static int ioPoolFloor() {
        return Math.max(IO_THREADS_MIN, IO_POOL_FLOOR);
    }

    /**
     * <p>Sum of the maxima of every live I/O pool — the thread count the router
     * has actually committed to body transfers, as opposed to the budget it
     * is willing to commit. {@link #growIOExecutorForDemand} grows one pool
     * only while that sum leaves room under {@link #ioTransferThreads}, and the
     * Tuner raises the budget when demand presses against the committed sum.
     *
     * @return threads committed across all live pools, 0 if none exist
     * @since 0.9.72+
     */
    static int getIOSumPoolMaxima() {
        synchronized (_ioExecutorLock) {
            int total = 0;
            for (ThreadPoolExecutor ex : _ioPools.values()) {
                if (ex != null && !ex.isShutdown()) {total += ex.getMaximumPoolSize();}
            }
            return total;
        }
    }

    /**
     * <p>Live per-tunnel I/O pool count — the server tunnels currently registered
     * for body transfer. The global budget is floored at this number so every
     * live tunnel keeps its one reserved worker.
     *
     * @return live I/O pools, 0 when none exist
     * @since 0.9.72+
     */
    public static int getIOPoolCount() {
        synchronized (_ioExecutorLock) {
            int n = 0;
            for (ThreadPoolExecutor ex : _ioPools.values()) {
                if (ex != null && !ex.isShutdown()) {n++;}
            }
            return n;
        }
    }

    /**
     * <p>Grow one tunnel's I/O pool to match the transfer demand it is actually
     * seeing, called immediately before a body is submitted.
     *
     * <p>The pool is created at the one-worker reservation and nothing else, so
     * this is the only path that gives a busy tunnel a second concurrent
     * transfer. It fires when a submit would find no free worker — every worker
     * busy, or work already queued — which is the instant the tunnel needs more
     * than its reservation, and it is a lock-free queue read plus an active
     * count on the quiet path.
     *
     * <p>Grows only. Shrinking here would race the next submit and park the pool
     * at the floor between two transfers of the same burst; an idle pool's
     * threads are reclaimed by {@code allowCoreThreadTimeOut} instead, at no cost.
     * The growth is bounded by the global budget so one tunnel cannot commit
     * every worker the router is willing to spend, and the budget itself is
     * raised by the Tuner when demand presses against the committed total.
     *
     * @param ioPool the pool about to receive a body; ignored if null or shut down
     * @return the pool's maximum after any growth
     * @since 0.9.72+
     */
    static int growIOExecutorForDemand(ThreadPoolExecutor ioPool) {
        if (ioPool == null || ioPool.isShutdown()) {return 0;}
        int current = ioPool.getMaximumPoolSize();
        // Only when this submit genuinely cannot be served by an idle worker.
        if (ioPool.getQueue().isEmpty() && ioPool.getActiveCount() < current) {return current;}
        int budget = ioTransferThreads;
        if (current >= budget) {return current;}
        int room = budget - getIOSumPoolMaxima();
        if (room <= 0) {return current;}
        // Double the pool rather than stepping by one: a tunnel that needs a
        // second transfer of a multi-hundred-megabyte body needs several, and
        // each of its threads is blocked for the whole transfer, so a +1-per-
        // submit ramp spends the burst climbing instead of moving data.
        int want = Math.min(Math.max(current * 2, current + 1), Math.min(budget, current + room));
        if (want <= current) {return current;}
        resizeIOExecutor(ioPool, want);
        return want;
    }

    /**
     * <p>Set the I/O transfer pool size (called by Tuner via reflection).
     * Clamped to the absolute bounds only: the per-pool floor is derived from
     * the budget it would clamp against, so using it here would make the
     * setter path-dependent. A set could never lower the budget below a
     * quarter of its previous value. The per-pool floor is enforced where it
     * is used, at allocation in {@link #rebalanceIOPools}.
     *
     * @param val new pool size (clamped to [{@link #IO_THREADS_MIN}, {@link #IO_THREADS_MAX}])
     * @since 0.9.71+
     */
    public static void setIOTransferThreads(int val) {
        ioTransferThreads = Math.max(IO_THREADS_MIN, Math.min(IO_THREADS_MAX, val));
        rebalanceAllIOPools();
    }

    /**
     * <p>Get the current I/O transfer pool size.
     *
     * @return current pool size
     * @since 0.9.71+
     */
    public static int getIOTransferThreads() { return ioTransferThreads; }

    /**
     * <p>Set the I/O stall timeout in ms (called by Tuner via reflection).
     * <p>The floor matches the Tuner's own floor: a window below
     * {@link #STALL_WINDOW_FLOOR_MS} is shorter than any pause in a bulk
     * transfer, so it aborts healthy downloads rather than freeing threads.
     * Bulk bodies get a larger window still via
     * {@link #computeStallWindowMs}.
     *
     * @param val new timeout in ms (clamped to [STALL_WINDOW_FLOOR_MS, 300000])
     * @since 0.9.71+
     */
    public static void setIOStallTimeoutMs(long val) {
        ioStallTimeoutMs = Math.max(STALL_WINDOW_FLOOR_MS, Math.min(300_000L, val));
    }

    /**
     * <p>Get the current I/O stall timeout in ms.
     *
     * @return current stall timeout
     * @since 0.9.71+
     */
    public static long getIOStallTimeoutMs() { return ioStallTimeoutMs; }

    /**
     * <p>Get the total number of stall events detected by Sender since router start.
     * Each stall event means a Server→Client transfer was interrupted because
     * no data arrived for {@link #ioStallTimeoutMs}. Used by the Tuner as a
     * real-time signal for stall timeout adjustment.
     *
     * @return monotonically increasing stall event count
     * @since 0.9.71+
     */
    public static long getStallEventCount() { return _stallEventCount.get(); }

    /**
     * <p>Records one Server→Client transfer stopped by the stall timeout, in both
     * places a stall needs to show up.
     * <p>The counter is what the Tuner reads each cycle to decide whether the
     * timeout is cutting transfers off. The stat is what the operator sees: the
     * Tuner names {@code i2ptunnel.serverIO.stallEvents} as this parameter's
     * signal, and until now no code wrote it, so a timeout could be loosened all
     * day by a stream of stalls and neither /stats nor the graphs page held a
     * single event to show for it. Writing both keeps the declared signal real.
     *
     * @since 0.9.72+
     */
    static void noteStallEvent() {
        _stallEventCount.incrementAndGet();
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        if (ctx != null) {
            ctx.statManager().createRequiredRateStat(STALL_EVENT_STAT,
                    "Server to Client transfers stopped by the stall timeout", "I2PTunnel",
                    IO_TRANSFER_RATES);
            ctx.statManager().addRateData(STALL_EVENT_STAT, 1);
        }
    }

    /**
     * <p>Publish a pool's load for the operator-facing view on /stats and the graphs
     * page.
     *
     * <p>This is the operator-facing history of the same quantity the Tuner
     * reads live: {@code I2PTunnelServerIOTransferParam.getObservedStat} takes
     * the instantaneous {@link #getIOTransferActiveCount} total on the fast
     * five-second cycle rather than a rate window, so the budget reacts to load
     * in seconds. The stat carries the history an operator needs to see the
     * pressure over time.
     *
     * <p>It is sampled on every submit, including the ones that succeed, so the
     * view is not limited to the moments the pool was already full. An earlier
     * revision of this comment blamed an equal-split rebalance for a pool frozen
     * at its floor; the actual cause was the Tuner's growth signal dividing by
     * the pool's own maximum — a number the Tuner had set — which read a
     * saturated pool as half-idle and parked the budget at its floor.
     *
     * @param ioPool the pool to sample; ignored if null or shut down
     * @since 0.9.71+
     */
    private static void sampleIOLoad(ThreadPoolExecutor ioPool) {
        if (ioPool == null || ioPool.isShutdown()) {return;}
        I2PAppContext ctx = I2PAppContext.getGlobalContext();
        if (ctx == null) {return;}
        ctx.statManager().createRequiredRateStat("i2ptunnel.serverIO.activeCount",
                "Active plus queued I/O transfer threads", "I2PTunnel",
                IO_TRANSFER_RATES);
        ctx.statManager().addRateData("i2ptunnel.serverIO.activeCount",
                                      ioPool.getActiveCount() + ioPool.getQueue().size());
    }

    /**
     * <p>Hand off the response body to the I/O transfer pool, or run it inline
     * when the pool is null or shut down.
     *
     * @param pool the I/O executor to submit to; null or shut down forces an inline run
     * @param s the Sender to run; null does nothing and reports false
     * @param desc descriptive name for error messages
     * @return true if the body was submitted asynchronously, false if it ran inline
     * @throws IOException part of the handoff API's signature; the body reports every
     *                     failure through the Sender rather than throwing
     * @since 0.9.71+
     */
    static boolean handOffBody(ThreadPoolExecutor pool, Sender s, String desc)
            throws IOException {
        return handOffBody(pool, s, desc, null);
    }

    /**
     * <p>As {@link #handOffBody(ThreadPoolExecutor, Sender, String)} with a
     * completion callback invoked after the Sender finishes (success,
     * failure, or abort), on the pool worker when submitted and on the
     * caller otherwise. The callback always runs, so a caller can rely on
     * it for connection teardown no matter which path was taken.
     *
     * @param pool the I/O executor to submit to; null or shut down forces an inline run
     * @param s the Sender to run; null runs the callback only and reports false
     * @param desc descriptive name for error messages
     * @param onCompletion may be null; must not throw
     * @return true if the body was submitted asynchronously, false if it ran
     *         inline or was aborted
     * @throws IOException part of the handoff API's signature; the body reports every
     *                     failure through the Sender rather than throwing
     * @since 0.9.71+
     */

    static boolean handOffBody(ThreadPoolExecutor pool, Sender s, String desc,
                               Runnable onCompletion) throws IOException {
        final Runnable completion = onCompletion;
        final Runnable task = () -> {
            try {
                if (s != null) {s.run();}
            } finally {
                if (completion != null) {
                    try {completion.run();}
                    catch (Throwable t) {
                        // Completion must not kill the pool worker
                        // (finish runs under AtomicBoolean; swallow here).
                    }
                }
            }
        };
        if (s == null) {
            task.run();
            return false;
        }
        if (pool == null || pool.isShutdown()) {
            task.run();
            return false;
        }
        // Publish the pool's load on every transfer so the operator-facing stat has
        // per-window history, not just the moments the pool was already full. Then
        // take the worker this transfer needs before submitting: the pool starts at
        // the one-worker reservation, and a body that arrives while that worker is
        // busy would otherwise queue behind a multi-minute transfer or abort here.
        sampleIOLoad(pool);
        growIOExecutorForDemand(pool);
        try {
            pool.execute(task);
            return true;
        } catch (RejectedExecutionException ree) {
            // The I/O pool is saturated. Do NOT run the body here: this is the
            // handler thread, and a multi-minute body would pin it for the
            // whole transfer, driving the runner pool to 0 free threads and
            // stalling every other request to this service. Abort instead so
            // the client fails fast and retries on a fresh connection.
            sampleIOLoad(pool);
            long aborts = _bodyAbortCount.incrementAndGet();
            s.abort(new IOException("I/O transfer pool saturated, body aborted (" + aborts
                                    + " this session): " + desc, ree));
            if (completion != null) {
                try {completion.run();}
                catch (Throwable t) {
                    // Same contract as the pool-worker path: never propagate.
                }
            }
            return false;
        }
    }

    /**
     * <p>Decide whether an async body handoff has stalled. Pure decision helper
     * for the body watchdog: true when the Sender's last-read stamp is at
     * least the stall window old. A task that has not started yet (stamp 0)
     * never stalls — queueing behind a healthy long transfer is normal — and
     * a disabled window (&lt;= 0) never stalls.
     *
     * @param lastReadNanos Sender#getLastReadNanos(); 0 or negative if the
     * worker has not started the copy yet
     * @param nowNanos the current {@link java.lang.System#nanoTime}, same base as lastReadNanos
     * @param stallNs stall window in nanoseconds; &lt;= 0 disables
     * @return true if the watchdog should close the streams and finish
     * @since 0.9.71+
     */
    static boolean isBodyWatchdogStalled(long lastReadNanos, long nowNanos, long stallNs) {
        if (stallNs <= 0 || lastReadNanos <= 0)
            return false;
        return nowNanos - lastReadNanos >= stallNs;
    }

    /**
     * <p>Stall window for a body that has already moved {@code bytesTransferred}.
     * <p>The configured window is right for a small response but wrong for a
     * bulk one: over a congested path a 45MB transfer routinely pauses for
     * many seconds between copy steps, and a single fixed window either kills
     * the transfer or, if sized for the bulk case, pins a worker for minutes
     * behind a dead peer. The response {@code Content-Length} is not available
     * here (it is never parsed, and gzip and chunked bodies have no useful
     * declared length anyway), so the window scales with progress instead: a
     * body that has already moved megabytes has demonstrably earned patience.
     *
     * @param baseMs configured window, {@link #ioStallTimeoutMs}
     * @param bytesTransferred bytes already moved by the body
     * @return the window to apply, ms
     * @since 0.9.71+
     */
    static long computeStallWindowMs(long baseMs, long bytesTransferred) {
        if (baseMs <= 0)
            return 0;
        long scale = 1;
        if (bytesTransferred >= BULK_STALL_32M) scale = 8;
        else if (bytesTransferred >= BULK_STALL_8M) scale = 4;
        else if (bytesTransferred >= BULK_STALL_1M) scale = 2;
        long scaled = baseMs * scale;
        return Math.min(MAX_STALL_WINDOW_MS, scaled);
    }

    /**
     * <p>The stall window to apply to a body, given the copy step in flight: the
     * progress-scaled window of {@link #computeStallWindowMs}, with a floor for a
     * transfer blocked writing to the destination rather than reading from the
     * source. See {@link #DEST_STALL_WINDOW_MS} for why those are not one
     * decision.
     *
     * @param baseMs configured window, {@link #ioStallTimeoutMs}
     * @param bytesTransferred bytes already moved by the body
     * @param phase the copy step in flight, one of {@link #STALL_PHASE_READ},
     *              {@link #STALL_PHASE_WRITE} or {@link #STALL_PHASE_IDLE}
     * @return the window to apply, ms; 0 means stall detection is off
     * @since 0.9.72+
     */
    static long stallWindowMs(long baseMs, long bytesTransferred, int phase) {
        long window = computeStallWindowMs(baseMs, bytesTransferred);
        // A 0 is the disabled sentinel - the floor must not turn it into a window.
        if (window == 0)
            return 0;
        return phase == STALL_PHASE_WRITE ? Math.max(window, DEST_STALL_WINDOW_MS) : window;
    }

    /** <p>Progress thresholds for {@link #computeStallWindowMs}. @since 0.9.71+. */
    private static final long BULK_STALL_1M = 1024L * 1024L;
    /**
     * <p>Body size where the bulk-transfer stall begins.
     *
     * @since 0.9.71+
     */
    private static final long BULK_STALL_8M = 8L * 1024L * 1024L;
    /**
     * <p>Body size where the bulk-transfer stall is at full delay.
     *
     * @since 0.9.71+
     */
    private static final long BULK_STALL_32M = 32L * 1024L * 1024L;
    /**
     * <p>Hard ceiling on a progress-scaled window, ms. Above the top progress
     * tier (8x) so a raised base window still cannot push a body past ten
     * minutes without a stall.
     * @since 0.9.71+
     */
    static final long MAX_STALL_WINDOW_MS = 600_000L;

    /**
     * <p>Minimum stall window when the copy loop is parked writing to the I2P
     * destination, ms.
     * <p>A write that will not return is not a dead transfer: it means the
     * destination is not accepting, and the stream itself stays alive while that
     * happens. Every body this server killed on a live router was parked in the
     * write - eleven of them, each at the configured 60s floor, after moving
     * 7KB to 400KB - and the same file resumed at speed on the next attempt, so
     * the kill was destroying a download that was merely rate-limited. One
     * browser fetch needed twelve attempts and 52 minutes to move 151MB.
     * <p>The streaming layer already owns the dead-peer decision and enforces it
     * at its own inactivity window (300s by default,
     * {@code i2p.streaming.inactivityTimeout}), so a write-parked body is left to
     * that rule rather than being cut at a fifth of it. A read-parked body - the
     * local backend silent - is still cut at the configured window, because that
     * one is a hung backend and a pinned thread.
     *
     * @since 0.9.72+
     */
    static final long DEST_STALL_WINDOW_MS = 300_000L;

    /** <p>Stall side reported when both stamps are equally stale. @since 0.9.71+. */
    static final String STALL_SIDE_INDETERMINATE = "source or destination (indeterminate)";
    /**
     * <p>Stall side reported when the source moved nothing and only a read blocked.
     *
     * @since 0.9.71+
     */
    static final String STALL_SIDE_SOURCE = "source (local backend silent)";
    /**
     * <p>Stall side reported when the destination moved nothing.
     *
     * @since 0.9.71+
     */
    static final String STALL_SIDE_DESTINATION = "destination (I2P egress congested)";

    /**
     * <p>Which side of a stalled body transfer stopped making progress.
     * <p>The stamps alone cannot tell the two failures apart, whatever the model of
     * the copy loop suggests. The read stamp advances as soon as a read returns and
     * the write stamp as soon as the write that follows it returns - microseconds
     * apart - so a thread parked in either call for a whole stall window leaves both
     * stamps the same age. Every stall row a live router logged read
     * {@code Read idle: 62198ms * Write idle: 62198ms}, and the classification came
     * back indeterminate every time.
     * <p>What separates them is the call the copy loop is parked in when the watchdog
     * fires, which the transfer reports as it enters and leaves each blocking call:
     * parked in the read, the source is silent; parked in the write or flush, the
     * destination's egress is congested.
     * <p>Reporting the ambiguous case as the source is actively misleading: a
     * 45MB download that stalled after 3.2MB was logged as "local backend silent"
     * while the same backend served the whole file in 4ms on a fresh connection,
     * sending every diagnosis to the wrong layer.
     *
     * @param readAgeMs age of the last-read stamp
     * @param writeAgeMs age of the last-write stamp
     * @param bytesTransferred bytes already moved by the body
     * @param phase the copy step in flight when the stall was seen, one of
     *              {@link #STALL_PHASE_READ}, {@link #STALL_PHASE_WRITE} or
     *              {@link #STALL_PHASE_IDLE}
     * @return one of {@link #STALL_SIDE_SOURCE}, {@link #STALL_SIDE_DESTINATION},
     *         or {@link #STALL_SIDE_INDETERMINATE}
     * @since 0.9.72+
     */
    static String classifyStalledSide(long readAgeMs, long writeAgeMs, long bytesTransferred,
                                      int phase) {
        // The parked call is the direct observation; the stamps are only a model of
        // it, and the model fails whenever the two stamps land in the same copy step.
        if (phase == STALL_PHASE_READ)
            return STALL_SIDE_SOURCE;
        if (phase == STALL_PHASE_WRITE)
            return STALL_SIDE_DESTINATION;
        // Write fresher than read: the sink is moving, so the source went quiet.
        if (writeAgeMs < readAgeMs)
            return STALL_SIDE_SOURCE;
        // Read fresher than write: the source is moving, so the sink backed up.
        if (readAgeMs < writeAgeMs)
            return STALL_SIDE_DESTINATION;
        // Equally stale: only possible before the first read returns (both stamps
        // still at the start value) — the source has sent nothing.
        if (bytesTransferred == 0)
            return STALL_SIDE_SOURCE;
        // Post-progress tie with no in-flight step: too close to call.
        return STALL_SIDE_INDETERMINATE;
    }

    /**
     * <p>The copy step a body transfer is parked in, reported by the transfer itself
     * as it enters and leaves each blocking call. This is what tells a stalled
     * transfer's silent side: the read and write stamps cannot, because they advance
     * microseconds apart inside one copy step.
     *
     * @since 0.9.72+
     */
    static final int STALL_PHASE_IDLE = 0;
    /** <p>Parked in the blocking read from the local source. @since 0.9.72+ */
    static final int STALL_PHASE_READ = 1;
    /** <p>Parked in the blocking write or flush to the I2P destination. @since 0.9.72+ */
    static final int STALL_PHASE_WRITE = 2;

    /**
     * <p>The in-flight copy step in the words an operator reads, for the stall row.
     *
     * @param phase one of {@link #STALL_PHASE_IDLE}, {@link #STALL_PHASE_READ} or
     *              {@link #STALL_PHASE_WRITE}
     * @return the prose form, never null
     * @since 0.9.72+
     */
    static String describeStallPhase(int phase) {
        if (phase == STALL_PHASE_READ) return "reading from the source";
        if (phase == STALL_PHASE_WRITE) return "writing to the destination";
        return "between copy steps";
    }

    /**
     * <p>Close a stream, ignoring failures. Used by stall/teardown paths where
     * the close is best-effort (the stream may already be dead) and the goal
     * is only to unblock a thread parked in read or write.
     *
     * @param c stream to close; ignored if null
     * @since 0.9.71+
     */
    private static void closeQuietly(Closeable c) {
        if (c == null) {return;}
        try { c.close(); }
        catch (IOException ioe) { /* ignored */ }
    }

    /** <p>Config key to reject requests from inproxy. */
    public static final String OPT_REJECT_INPROXY = "rejectInproxy";
    /** <p>Config key to reject requests with Referer header. */
    public static final String OPT_REJECT_REFERER = "rejectReferer";
    /** <p>Config key to reject specific User-Agents. */
    public static final String OPT_REJECT_USER_AGENTS = "rejectUserAgents";
    /** <p>Config key for User-Agent reject list. */
    public static final String OPT_USER_AGENTS = "userAgentRejectList";
    /** <p>Config key to enable keepalive (legacy short form; see PROP_KEEPALIVE). */
    public static final String OPT_KEEPALIVE = "keepalive.i2p";
    /**
     * <p>Config key to enable HTTP persistent connections; live via optionsUpdated.
     * Falls back to the legacy {@link #OPT_KEEPALIVE} short key when unset.
     * Key: {@code tunnel.N.option.i2ptunnel.server.keepalive}.
     * @since 0.9.71+
     */
    public static final String PROP_KEEPALIVE = "i2ptunnel.server.keepalive";
    /**
     * <p>Config key for the idle keepalive wait before closing a persistent
     * connection, in ms. Lets a tunnel shorten the wait where handler threads,
     * not connections, are the constraint; the default is the 130s the code
     * used before this key existed, for the reasons in
     * {@link #DEFAULT_KEEPALIVE_TIMEOUT_MS}.
     * Key: {@code tunnel.N.option.i2ptunnel.server.keepAliveTimeout}.
     * @since 0.9.71+
     */
    public static final String PROP_KEEPALIVE_TIMEOUT = "i2ptunnel.server.keepAliveTimeout";
    /**
     * <p>Config key for the first-request header read timeout, in ms.
     * Key: {@code tunnel.N.option.i2ptunnel.server.headerTimeout}.
     * @since 0.9.71+
     */
    public static final String PROP_HEADER_TIMEOUT = "i2ptunnel.server.headerTimeout";
    /**
     * <p>Default idle keepalive wait (ms) before a persistent connection is
     * closed. Derived, not picked: the client proxy holds its browser connection
     * for {@link I2PTunnelHTTPClient#BROWSER_KEEPALIVE_TIMEOUT}, so waiting that
     * plus 10s makes the client the one that always times out first - if both
     * ends give up at the same instant one of them sends a reset instead.
     * <p>A shorter wait is a false economy. On a router taking 13 connections a
     * second, the second-and-later requests that did arrive were spaced by a
     * median 0.6s but a 90th percentile of 10.2s, so a 10s wait cut roughly one
     * reused connection in ten and the client paid a fresh eight-hop stream for
     * the next asset. Only a connection whose client goes silent without closing
     * sits out the whole wait, and that was 65 connections in 24 minutes - about
     * six parked threads, against a per-tunnel handler pool auto-tuned into the
     * hundreds.
     */
    public static final long DEFAULT_KEEPALIVE_TIMEOUT_MS = 130 * 1000L;
    /**
     * <p>Default first-request header timeout (ms).  30s matches the pre-config
     * hard-coded value and gives slow eepsites time to start responding before
     * the 408 kill fires (which aborts Range-resume downloads mid-body).
     */
    public static final long DEFAULT_HEADER_TIMEOUT_MS = 30 * 1000L;
    /** <p>Bounds for {@link #PROP_KEEPALIVE_TIMEOUT} (ms). */
    public static final long MIN_KEEPALIVE_TIMEOUT_MS = 1000L;
    /** <p>Ceiling for {@link #PROP_KEEPALIVE_TIMEOUT} (ms). */
    public static final long MAX_KEEPALIVE_TIMEOUT_MS = 300 * 1000L;
    /** <p>Bounds for {@link #PROP_HEADER_TIMEOUT} (ms). */
    public static final long MIN_HEADER_TIMEOUT_MS = 1000L;
    /** <p>Ceiling for {@link #PROP_HEADER_TIMEOUT} (ms). */
    public static final long MAX_HEADER_TIMEOUT_MS = 120 * 1000L;
    /** <p>Config key to add Allow response header. */
    public static final String OPT_ADD_RESPONSE_HEADER_ALLOW = "addResponseHeaderAllow";
    /** <p>Config key to add Cache-Control response header. */
    public static final String OPT_ADD_RESPONSE_HEADER_CACHE_CONTROL = "addResponseHeaderCacheControl";
    /** <p>Config key to add X-Content-Type-Options: nosniff. */
    public static final String OPT_ADD_RESPONSE_HEADER_NOSNIFF = "addResponseHeaderNoSniff";
    /** <p>Config key to add Referrer-Policy response header. */
    public static final String OPT_ADD_RESPONSE_HEADER_REFERRER_POLICY = "addResponseHeaderReferrerPolicy";

    /** <p>The hostname to inject as the Host header, or null for passthrough. */
    private String _spoofHost;

    /** <p>Client request headers to remove. */
    private static final String HASH_HEADER = "X-I2P-DestHash";
    /** <p>Header carrying the server's destination in base64. */
    private static final String DEST64_HEADER = "X-I2P-DestB64";
    /** <p>Header carrying the server's destination in base32. */
    private static final String DEST32_HEADER = "X-I2P-DestB32";
    /** <p>The Proxy-Connection header. */
    private static final String PROXY_CONN_HEADER = "proxy-connection";
    /** <p>Header carrying the browser's request priority. */
    private static final String PRIORITY_HEADER = "Priority";
    /** <p>Header carrying the Global Privacy Control signal. */
    private static final String SEC_GPC_HEADER = "Sec-GPC";
    /** <p>Header a proxy uses to name the client address. */
    private static final String X_REAL_IP_HEADER = "X-Real-Ip";

    /** <p>Headers stripped from the client's request. */
    private static final Set<String> CLIENT_SKIPHEADERS = new HashSet<>();
    /** <p>Headers stripped from the server's response. */
    private static final Set<String> SERVER_SKIPHEADERS = new HashSet<>();

    /** <p>Age header, stripped for anonymity. */
    private static final String AGE_HEADER = "age"; // possible anonymity implications, informational
    /** <p>Alt-Svc header pointing elsewhere, stripped. */
    private static final String ALT_SVC_HEADER = "alt-svc"; // superfluous
    /** <p>Date header, replaced by the proxy. */
    private static final String DATE_HEADER = "date";
    /** <p>Expires header, stripped as it conflicts with cache-control. */
    private static final String EXPIRES_HEADER = "expires"; // not needed with cache-control max-age, and php inserts erroneous header
    /** <p>Obsolete Pragma header, stripped. */
    private static final String PRAGMA_HEADER = "pragma"; // obsolete
    /** <p>Referer header, stripped as it does not belong in responses. */
    private static final String REFERER_HEADER = "referer"; // shouldn't be in response headers
    /** <p>Server header naming the web server, stripped. */
    private static final String SERVER_HEADER = "server";
    /** <p>HSTS header, useless through the proxy, stripped. */
    private static final String STRICT_TRANSPORT_SECURITY_HEADER = "strict-transport-security"; // superfluous
    /** <p>Via header listing proxies, stripped for anonymity. */
    private static final String VIA_HEADER = "via"; // possible anonymity implications, informational
    /** <p>X-Cache header revealing cache state, stripped. */
    private static final String X_CACHE_HEADER = "x-cache"; // possible anonymity implications, informational
    /** <p>X-Cache-Hits header revealing cache state, stripped. */
    private static final String X_CACHE_HITS_HEADER = "x-cache-hits"; // possible anonymity implications, informational
    /** <p>Google Cloud trace header, stripped. */
    private static final String X_CLOUD_TRACE_CONTEXT_HEADER = "x-cloud-trace-context"; // superfluous
    /** <p>X-Contextid header, stripped. */
    private static final String X_CONTEXTID_HEADER = "x-contextid";
    /** <p>Google Cloud Storage generation header, stripped. */
    private static final String X_GOOG_GENERATION_HEADER = "x-goog-generation"; // superfluous
    /** <p>Google Cloud Storage hash header, stripped. */
    private static final String X_GOOG_HASH_HEADER = "x-goog-hash"; // superfluous
    /** <p>Google upload id header, stripped. */
    private static final String X_GUPLOADER_UPLOADID_HEADER = "x-guploader-uploadid"; // superfluous
    /** <p>Wordpress X-Hacker header, stripped. */
    private static final String X_HACKER_HEADER = "x-hacker"; // Wordpress
    /** <p>Wordpress Batcache header, stripped. */
    private static final String X_NANANANA_HEADER = "x-nananana"; // wordpress batcache, informational
    /** <p>Pantheon hosting host name, stripped for anonymity. */
    private static final String X_PANTHEON_STYX_HOSTNAME_HEADER = "x-pantheon-styx-hostname"; // possible anonymity implications, informational
    /** <p>X-Powered-By header naming the framework, stripped. */
    private static final String X_POWERED_BY_HEADER = "x-powered-by";
    /** <p>Rails runtime header, stripped. */
    private static final String X_RUNTIME_HEADER = "x-runtime"; // Rails
    /** <p>Host that served the response, stripped for anonymity. */
    private static final String X_SERVED_BY_HEADER = "x-served-by"; // possible anonymity implications, informational
    /** <p>Request id on Pantheon responses, stripped. */
    private static final String X_STYX_REQ_ID_HEADER = "x-styx-req-id"; // possible anonymity implications, informational

    /**
     * <p>Proxy header, checked against the httpoxy attack.
     * See also: <a href="https://httpoxy.org">httpoxy</a>
     */
    private static final String PROXY_HEADER = "proxy";
    /** <p>Pattern splitting a request line at CRLF. */
    private static final Pattern NEWLINE_SPLIT = Pattern.compile("\r\n");
    /** <p>Pattern splitting a request line at spaces. */
    private static final Pattern SPACE_SPLIT = Pattern.compile(" ");
    /** <p>Pattern splitting a path at slashes. */
    private static final Pattern SLASH_SPLIT = Pattern.compile("/");

    static {
        CLIENT_SKIPHEADERS.add(HASH_HEADER.toLowerCase(Locale.US));
        CLIENT_SKIPHEADERS.add(DEST64_HEADER.toLowerCase(Locale.US));
        CLIENT_SKIPHEADERS.add(DEST32_HEADER.toLowerCase(Locale.US));
        CLIENT_SKIPHEADERS.add(PRIORITY_HEADER.toLowerCase(Locale.US));
        CLIENT_SKIPHEADERS.add(PROXY_CONN_HEADER);
        CLIENT_SKIPHEADERS.add(SEC_GPC_HEADER.toLowerCase(Locale.US));
        CLIENT_SKIPHEADERS.add(X_REAL_IP_HEADER.toLowerCase(Locale.US));

        SERVER_SKIPHEADERS.add(AGE_HEADER);
        SERVER_SKIPHEADERS.add(ALT_SVC_HEADER);
        SERVER_SKIPHEADERS.add(DATE_HEADER);
        SERVER_SKIPHEADERS.add(EXPIRES_HEADER);
        SERVER_SKIPHEADERS.add(PRAGMA_HEADER);
        SERVER_SKIPHEADERS.add(PROXY_CONN_HEADER);
        SERVER_SKIPHEADERS.add(PROXY_HEADER);
        SERVER_SKIPHEADERS.add(REFERER_HEADER);
        SERVER_SKIPHEADERS.add(SERVER_HEADER);
        SERVER_SKIPHEADERS.add(STRICT_TRANSPORT_SECURITY_HEADER);
        SERVER_SKIPHEADERS.add(VIA_HEADER);
        SERVER_SKIPHEADERS.add(X_CACHE_HEADER);
        SERVER_SKIPHEADERS.add(X_CACHE_HITS_HEADER);
        SERVER_SKIPHEADERS.add(X_CLOUD_TRACE_CONTEXT_HEADER);
        SERVER_SKIPHEADERS.add(X_CONTEXTID_HEADER);
        SERVER_SKIPHEADERS.add(X_GOOG_GENERATION_HEADER);
        SERVER_SKIPHEADERS.add(X_GOOG_HASH_HEADER);
        SERVER_SKIPHEADERS.add(X_GUPLOADER_UPLOADID_HEADER);
        SERVER_SKIPHEADERS.add(X_HACKER_HEADER);
        SERVER_SKIPHEADERS.add(X_NANANANA_HEADER);
        SERVER_SKIPHEADERS.add(X_PANTHEON_STYX_HOSTNAME_HEADER);
        SERVER_SKIPHEADERS.add(X_POWERED_BY_HEADER);
        SERVER_SKIPHEADERS.add(X_RUNTIME_HEADER);
        SERVER_SKIPHEADERS.add(X_SERVED_BY_HEADER);
        SERVER_SKIPHEADERS.add(X_STYX_REQ_ID_HEADER);
    }

    /**
     * <p>Live first-request header timeout (ms); updated by optionsUpdated.
     * Was a hard-coded 30s constant.
     * @since 0.9.71+
     */
    private volatile long _headerTimeoutMs = DEFAULT_HEADER_TIMEOUT_MS;
    /**
     * <p>Live idle keepalive wait (ms); updated by optionsUpdated.
     * Was a hard-coded 130s wait.
     * @since 0.9.71+
     */
    private volatile long _keepAliveTimeoutMs = DEFAULT_KEEPALIVE_TIMEOUT_MS;
    /**
     * <p>Whether HTTP persistent connections are accepted; updated by optionsUpdated.
     * @since 0.9.71+
     */
    private volatile boolean _keepAlive = DEFAULT_KEEPALIVE;
    /**
     * <p>Nickname field of the tunnel log label, formatted by
     * {@link #parseLogNickname}; refreshed by optionsUpdated so an inbound
     * connection does not re-read and re-format the tunnel nickname.
     * @since 0.9.72+
     */
    private volatile String _logNickname = "?";
    /**
     * <p>Cached "[nickname / b32prefix]" label, rebuilt when the nickname (via
     * optionsUpdated) or the local destination changes.
     * @since 0.9.72+
     */
    private volatile String _tunnelLogId;
    /** <p>The destination {@link #_tunnelLogId} was built for. @since 0.9.72+ */
    private volatile Destination _tunnelLogIdDest;
    /** <p>Whether targetForPort.443 is set; refreshed by optionsUpdated. @since 0.9.72+ */
    private volatile boolean _has443Target;
    /**
     * <p>Grace period for remaining header lines after the first line, on top of
     * the initial header timeout (slowloris bound).
     */
    private static final long HEADER_FINISH_TIMEOUT = DEFAULT_HEADER_TIMEOUT_MS;
    /** <p>Min time before socket error is escalated to ERROR level. */
    private static final long START_INTERVAL = (60 * 1000) * 3;
    /** <p>Longest request header line accepted. */
    private static final int MAX_LINE_LENGTH = 8*1024;
    /**
     * <p>Ridiculously long, just to prevent OOM DOS.
     * @since 0.7.13
     */
    private static final int MAX_HEADERS = 60;
    /**
     * <p>Includes request, just to prevent OOM DOS.
     * @since 0.9.20
     */
    private static final int MAX_TOTAL_HEADER_SIZE = 32*1024;
    /**
     * <p>Default read timeout for the server socket, -1 for none.
     * It does not apply to header reads; forever keeps a large
     * response from timing out, and the web server presumably
     * implements its own timeout for POST requests.
     */
    private static final long DEFAULT_HTTP_READ_TIMEOUT = -1;
    /**
     * <p>Read budget for the request phase, applied to whichever socket is being
     * read: to the local backend's socket while its response headers are read for
     * a GET or HEAD, and to the client's socket while a POST or CONNECT body is
     * uploaded. GET is short because a GET has nothing to wait for; POST and
     * CONNECT get a long failsafe since the client may be uploading a massive
     * file. A response body gets a different, progress-scaled window — see
     * {@code computeStallWindowMs}.
     */
    private static final int SERVER_READ_TIMEOUT_GET = 60*1000;
    /** <p>Read budget for a medium upload on the client's socket. */
    private static final int SERVER_READ_TIMEOUT_MEDIUM = 3*60*1000;
    /** <p>Read budget for a POST body, on the client's socket and the backend's. */
    private static final int SERVER_READ_TIMEOUT_POST = 5*60*1000;

    /** <p>Timestamp when the tunnel started, used for error-level escalation timing. */
    private long _startedOn = 0L;
    /** <p>POST/PUT throttler for rate limiting. */
    private ConnThrottler _postThrottler;
    /**
     * <p>Max clients tracked by the HTTP blocklist.
     *
     * @since 0.9.62+
     */
    private static final int HTTP_BLOCKLIST_CLIENT_LIMIT = 512;
    /** <p>HTTP blocklist manager. */
    private BlocklistManager _blocklistManager;

    /** <p>404 Not Found error response. */
    final static String ERR_NOT_FOUND =
         "HTTP/1.1 404 Not Found\r\n" +
         "Content-Type: text/html; charset=utf-8\r\n" +
         "Cache-Control: no-cache\r\n" +
         "Connection: close\r\n" +
         "\r\n" +
         "<!doctype html>\n" +
         "<html lang=en>\n" +
         "<head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
         "<title>404 Not Found</title><meta name=color-scheme content=\"light dark\"></head>\n" +
         "<body>\n" +
         "<center><h1>404 Not Found</h1></center>\n" +
         "<hr>\n" +
         "</body>\n" +
         "</html>";

    /** <p>503 Service Unavailable error response. */
    private final static String ERR_UNAVAILABLE =
         "HTTP/1.1 503 Service Unavailable\r\n" +
         "Content-Type: text/html; charset=utf-8\r\n" +
         "Cache-Control: no-cache\r\n" +
         "Connection: close\r\n" +
         "\r\n" +
         "<!doctype html>\n" +
         "<html lang=en>\n" +
         "<head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
         "<title>503 Service Temporarily Unavailable</title><meta name=color-scheme content=\"light dark\"></head>\n" +
         "<body>\n" +
         "<center><h1>503 Service Temporarily Unavailable</h1></center>\n" +
         "<hr>\n" +
         "</body>\n" +
         "</html>";

    /** <p>429 Too Many Requests error response. */
    private final static String ERR_DENIED =
         "HTTP/1.1 429 Too Many Requests\r\n" +
         "Content-Type: text/html; charset=utf-8\r\n" +
         "Retry-After: 600\r\n" +
         "Cache-Control: no-cache\r\n" +
         "Connection: close\r\n" +
         "\r\n" +
         "<!doctype html>\n" +
         "<html lang=en>\n" +
         "<head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
         "<title>429 Too Many Requests</title><meta name=color-scheme content=\"light dark\"></head>\n" +
         "<body>\n" +
         "<center><h1>429 Too Many Requests</h1></center>\n" +
         "<hr>\n" +
         "</body>\n" +
         "</html>";

    /** <p>403 Forbidden error response. */
    final static String ERR_FORBIDDEN =

         "HTTP/1.1 403 Denied\r\n" +
         "Content-Type: text/html; charset=utf-8\r\n"+
         "Cache-Control: no-cache\r\n"+
         "Connection: close\r\n" +
         "\r\n" +
         "<!doctype html>\n" +
         "<html lang=en>\n" +
         "<head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
         "<title>403 Forbidden</title><meta name=color-scheme content=\"light dark\"></head>\n" +
         "<body>\n" +
         "<center><h1>403 Forbidden</h1></center>\n" +
         "<hr>\n" +
         "</body>\n" +
         "</html>";

    /** <p>414 Request URI too long error response. */
    private final static String ERR_REQUEST_URI_TOO_LONG =
         "HTTP/1.1 414 Request URI too long\r\n" +
         "Content-Type: text/html; charset=utf-8\r\n" +
         "Cache-Control: no-cache\r\n" +
         "Connection: close\r\n" +
         "\r\n" +
         "<!doctype html>\n" +
         "<html lang=en>\n" +
         "<head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
         "<title>414 Request URI Too Long</title><meta name=color-scheme content=\"light dark\"></head>\n" +
         "<body>\n" +
         "<center><h1>414 Request URI too long</h1></center>\n" +
         "<hr>\n" +
         "</body>\n" +
         "</html>";

    /** <p>431 Request header fields too large error response. */
    private final static String ERR_HEADERS_TOO_LARGE =
         "HTTP/1.1 431 Request header fields too large\r\n" +
         "Content-Type: text/html; charset=utf-8\r\n" +
         "Cache-Control: no-cache\r\n" +
         "Connection: close\r\n" +
         "\r\n" +
         "<!doctype html>\n" +
         "<html lang=en>\n<head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
         "<title>431 Request Header Fields Too Large</title><meta name=color-scheme content=\"light dark\"></head>\n" +
         "<center><h1>431 Request header fields too large</h1></center>\n" +
         "<hr>\n" +
         "</body>\n" +
         "</html>";

    /**
     * <p>HTTP 408 Request Timeout error response.
     * Includes a meta refresh to retry after 5 seconds.
     *
     * @since 0.9.33 made protected for I2PTunnelHTTPClientBase, was private
     */
    protected final static String ERR_REQUEST_TIMEOUT =
         "HTTP/1.1 408 Request timeout\r\n" +
         "Content-Type: text/html; charset=utf-8\r\n" +
         "Cache-Control: no-cache\r\n" +
         "Connection: close\r\n" +
         "\r\n" +
         "<!doctype html>\n" +
         "<html lang=en>\n" +
         "<head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
         "<meta http-equiv=\"refresh\" content=\"5\"></head>\n" +
         "</html>";

    /** <p>400 Bad Request error response. */
    private final static String ERR_BAD_REQUEST =
         "HTTP/1.1 400 Bad Request\r\n" +
         "Content-Type: text/html; charset=utf-8\r\n" +
         "Cache-Control: no-cache\r\n" +
         "Connection: close\r\n" +
         "\r\n" +
         "<!doctype html>\n" +
         "<html lang=en>\n<head><meta name=viewport content=\"width=device-width, initial-scale=1\">" +
         "<title>400 Bad Request</title><meta name=color-scheme content=\"light dark\"></head>\n" +
         "<center><h1>400 Bad request (malformed datastream)</h1></center>\n" +
         "<hr>\n" +
         "</body>\n" +
         "</html>";

    /**
     * <p>Create an HTTP tunnel server with a private key string.
     *
     * @param host the local address to bind to
     * @param port the local port
     * @param privData the private key data as a Base64 string
     * @param spoofHost the hostname to spoof in the Host header, or null
     * @param l the logging instance
     * @param notifyThis the event dispatcher for notifications
     * @param tunnel the parent tunnel configuration
     */
    public I2PTunnelHTTPServer(InetAddress host, int port, String privData, String spoofHost, Logging l, EventDispatcher notifyThis, I2PTunnel tunnel) {
        super(host, port, privData, l, notifyThis, tunnel);
        setupI2PTunnelHTTPServer(spoofHost);
    }

    /**
     * <p>Create an HTTP tunnel server from a private key file.
     *
     * @param host the local address to bind to
     * @param port the local port
     * @param privkey the private key file
     * @param privkeyname the name for the private key
     * @param spoofHost the hostname to spoof in the Host header, or null
     * @param l the logging instance
     * @param notifyThis the event dispatcher for notifications
     * @param tunnel the parent tunnel configuration
     */
    public I2PTunnelHTTPServer(InetAddress host, int port, File privkey, String privkeyname, String spoofHost, Logging l, EventDispatcher notifyThis, I2PTunnel tunnel) {
        super(host, port, privkey, privkeyname, l, notifyThis, tunnel);
        setupI2PTunnelHTTPServer(spoofHost);
    }

    /**
     * <p>Create an HTTP tunnel server from a private key stream.
     *
     * @param host the local address to bind to
     * @param port the local port
     * @param privData the input stream containing the private key data
     * @param privkeyname the name for the private key
     * @param spoofHost the hostname to spoof in the Host header, or null
     * @param l the logging instance
     * @param notifyThis the event dispatcher for notifications
     * @param tunnel the parent tunnel configuration
     */
    public I2PTunnelHTTPServer(InetAddress host, int port, InputStream privData, String privkeyname, String spoofHost, Logging l, EventDispatcher notifyThis, I2PTunnel tunnel) {
        super(host, port, privData, privkeyname, l, notifyThis, tunnel);
        setupI2PTunnelHTTPServer(spoofHost);
    }

    /**
     * <p>Common initialization for all constructors.
     * Sets the spoofed host, caches the nickname and port-443 target used by the
     * per-connection log label, creates stats, and initializes the blocklist manager.
     *
     * @param spoofHost the hostname to spoof in the Host header, or null for no spoofing
     */
    private void setupI2PTunnelHTTPServer(String spoofHost) {
        _spoofHost = (spoofHost != null && !spoofHost.trim().isEmpty()) ? spoofHost.trim() : null;
        Properties opts = getTunnel().getClientOptions();
        _logNickname = parseLogNickname(opts.getProperty("inbound.nickname"));
        _has443Target = opts.getProperty("targetForPort.443") != null;
        getTunnel().getContext().statManager().createRateStat("i2ptunnel.httpserver.blockingHandleTime",
                                                              "How long the blocking handle takes to complete",
                                                              "Tunnels [HTTPServer]", IO_TRANSFER_RATES);
        readTimeout = DEFAULT_HTTP_READ_TIMEOUT;
        _blocklistManager = new BlocklistManager(_log, HTTP_BLOCKLIST_CLIENT_LIMIT);
    }

    /**
     * <p>Start the tunnel and initialize timing and throttling.
     */
    @Override
    public void startRunning() {
        super.startRunning();
        // Would be better if this was set when the inbound tunnel becomes alive.
        _startedOn = getTunnel().getContext().clock().now();
        setupPostThrottle();
    }

    /**
     * <p>Initialize or update the POST/PUT throttler from tunnel options.
     * Creates a new ConnThrottler if limits are configured, or updates existing.
     *
     * @since 0.9.9
     */
    private void setupPostThrottle() {
        int pp = getIntOption(OPT_POST_MAX, 0);
        int pt = getIntOption(OPT_POST_TOTAL_MAX, 0);
        synchronized(this) {
            if (pp != 0 || pt != 0 || _postThrottler != null) {
                long pw = 1000L * getIntOption(OPT_POST_WINDOW, DEFAULT_POST_WINDOW);
                long pb = 1000L * getIntOption(OPT_POST_BAN_TIME, DEFAULT_POST_BAN_TIME);
                long px = 1000L * getIntOption(OPT_POST_TOTAL_BAN_TIME, DEFAULT_POST_TOTAL_BAN_TIME);
                if (_postThrottler == null)
                    _postThrottler = new ConnThrottler(pp, pt, pw, pb, px, "POST/PUT", _log);
                else
                    _postThrottler.updateLimits(pp, pt, pw, pb, px);
                _postThrottler.start();
            }
        }
    }

    /**
     * <p>Parse the keepalive enable flag from tunnel options.
     * Prefers {@link #PROP_KEEPALIVE}; falls back to the legacy
     * {@link #OPT_KEEPALIVE} short key; defaults to true when unset.
     *
     * @param opts the client options; may be null
     * @return true if persistent connections are enabled
     * @since 0.9.71+
     */
    static boolean parseKeepAlive(Properties opts) {
        if (opts == null) {return DEFAULT_KEEPALIVE;}
        String v = opts.getProperty(PROP_KEEPALIVE);
        if (v == null) {v = opts.getProperty(OPT_KEEPALIVE);}
        if (v == null) {return DEFAULT_KEEPALIVE;}
        return Boolean.parseBoolean(v.trim());
    }

    /**
     * <p>Parse and clamp the idle keepalive timeout (ms) from tunnel options.
     * Unparseable values fall back to the default; out-of-range values clamp.
     *
     * @param opts the client options; may be null
     * @return timeout in ms within [{@link #MIN_KEEPALIVE_TIMEOUT_MS},
     *         {@link #MAX_KEEPALIVE_TIMEOUT_MS}]
     * @since 0.9.71+
     */
    static long parseKeepAliveTimeout(Properties opts) {
        return parseTimeoutMs(opts, PROP_KEEPALIVE_TIMEOUT, DEFAULT_KEEPALIVE_TIMEOUT_MS,
                              MIN_KEEPALIVE_TIMEOUT_MS, MAX_KEEPALIVE_TIMEOUT_MS);
    }

    /**
     * <p>Parse and clamp the first-request header timeout (ms) from tunnel options.
     *
     * @param opts the client options; may be null
     * @return timeout in ms within [{@link #MIN_HEADER_TIMEOUT_MS},
     *         {@link #MAX_HEADER_TIMEOUT_MS}]
     * @since 0.9.71+
     */
    static long parseHeaderTimeout(Properties opts) {
        return parseTimeoutMs(opts, PROP_HEADER_TIMEOUT, DEFAULT_HEADER_TIMEOUT_MS,
                              MIN_HEADER_TIMEOUT_MS, MAX_HEADER_TIMEOUT_MS);
    }

    /**
     * <p>Shared timeout parser: default on missing/unparseable, clamp to [min, max].
     *
     * @param opts the options; may be null
     * @param key the property key
     * @param dflt default when unset or not a number
     * @param min inclusive lower bound
     * @param max inclusive upper bound
     * @return the parsed and clamped timeout in ms
     * @since 0.9.71+
     */
    private static long parseTimeoutMs(Properties opts, String key, long dflt, long min, long max) {
        if (opts == null) {return dflt;}
        String v = opts.getProperty(key);
        if (v == null) {return dflt;}
        try {
            long t = Long.parseLong(v.trim());
            return Math.max(min, Math.min(max, t));
        } catch (NumberFormatException nfe) {
            return dflt;
        }
    }

      /**
       * <p>Whether a client may reuse one connection for several requests.
       *
       * @return whether HTTP persistent connections are currently enabled
       * @since 0.9.71+
       */
    public boolean isKeepAlive() {return _keepAlive;}

    /**
     * <p>Enable/disable HTTP persistent connections without a tunnel restart.
     * @param on true to accept persistent connections
     * @since 0.9.71+
     */
    public void setKeepAlive(boolean on) {_keepAlive = on;}

      /**
       * <p>How long a persistent connection is held waiting for the next request
       * after a response, before it is closed.
       *
       * @return idle keepalive wait in ms
       * @since 0.9.71+
       */
    public long getKeepAliveTimeout() {return _keepAliveTimeoutMs;}

    /**
     * <p>Set the idle keepalive wait, clamped to the configured bounds.
     * @param ms timeout in ms
     * @since 0.9.71+
     */
    public void setKeepAliveTimeout(long ms) {
        _keepAliveTimeoutMs = Math.max(MIN_KEEPALIVE_TIMEOUT_MS, Math.min(MAX_KEEPALIVE_TIMEOUT_MS, ms));
    }

      /**
       * <p>How long the first request's headers may take to arrive.
       *
       * @return first-request header timeout in ms
       * @since 0.9.71+
       */
    public long getHeaderTimeout() {return _headerTimeoutMs;}

    /**
     * <p>Set the first-request header timeout, clamped to the configured bounds.
     * @param ms timeout in ms
     * @since 0.9.71+
     */
    public void setHeaderTimeout(long ms) {
        _headerTimeoutMs = Math.max(MIN_HEADER_TIMEOUT_MS, Math.min(MAX_HEADER_TIMEOUT_MS, ms));
    }

    /**
     * <p>Get an integer option from the tunnel client options.
     *
     * @param opt the option key
     * @param dflt the default value if not set or invalid
     * @return the option value, or dflt
     * @since 0.9.9
     */
    private int getIntOption(String opt, int dflt) {
        Properties opts = getTunnel().getClientOptions();
        String o = opts.getProperty(opt);
        if (o != null) {
            try {return Integer.parseInt(o);}
            catch (NumberFormatException nfe) { /* ignored */ }
        }
        return dflt;
    }

    /**
     * <p>Close the tunnel and stop the POST throttler.
     *
     * @param forced true to force close
     * @return true if closed successfully
     * @since 0.9.9
     */
    @Override
    public boolean close(boolean forced) {
        synchronized(this) {
            if (_postThrottler != null) {_postThrottler.stop();}
        }
        boolean closed = super.close(forced);
        if (closed) {ioPoolStopped();}
        return closed;
    }

    /**
     * <p>Called when tunnel options are updated.
     * Re-initializes the POST throttler and updates the spoofed host, the
     * keepalive settings, and the cached tunnel log label.
     *
     * @param tunnel tunnel that was updated; ignored unless it is the tunnel we serve
     * @since 0.9.9
     */
    @Override
    public void optionsUpdated(I2PTunnel tunnel) {
        if (getTunnel() != tunnel) {return;}
        setupPostThrottle();
        Properties props = tunnel.getClientOptions();
        // see TunnelController.setSessionOptions()
        String spoofHost = props.getProperty(TunnelController.PROP_SPOOFED_HOST);
        _spoofHost = (spoofHost != null && !spoofHost.trim().isEmpty()) ? spoofHost.trim() : null;
        _keepAlive = parseKeepAlive(props);
        _keepAliveTimeoutMs = parseKeepAliveTimeout(props);
        _headerTimeoutMs = parseHeaderTimeout(props);
        _logNickname = parseLogNickname(props.getProperty("inbound.nickname"));
        _tunnelLogId = null;
        _has443Target = props.getProperty("targetForPort.443") != null;
        super.optionsUpdated(tunnel);
    }

    /**
     * <p>Short human-readable identifier for this HTTP server tunnel, e.g.
     * "skank [8charB32]" - the configured nickname, then this tunnel's own
     * destination prefix bracketed on its own. A trailing ".i2p" on the
     * configured nickname is stripped so the label matches the outbound tunnel
     * logs and related warnings can be correlated across them.
     * <p>
     * The brackets sit around the address alone, not the whole label: the
     * console log viewer turns a bracketed eight-character base32 string into a
     * link, and "[skank / 8charB32]" is neither a hash nor anything it can link,
     * so the address came out as dead text.
     * <p>
     * The label is constant for the tunnel's lifetime, so it is cached: the
     * nickname is refreshed by optionsUpdated, and the label is rebuilt when
     * that nickname or the local destination changes.
     *
     * @param localDest this tunnel's own destination, may be null
     * @return the "nickname [prefix]" label, never null
     */
    private String getTunnelLogId(Destination localDest) {
        String id = _tunnelLogId;
        Destination cached = _tunnelLogIdDest;
        if (id != null && (localDest == cached || (localDest != null && localDest.equals(cached)))) {
            return id;
        }
        String prefix = destPrefix(localDest);
        id = prefix.isEmpty() ? _logNickname : _logNickname + " [" + prefix + "]";
        _tunnelLogIdDest = localDest;
        _tunnelLogId = id;
        return id;
    }

    /**
     * <p>Format the configured tunnel nickname for the log label: strip a
     * trailing ".i2p", matched case-insensitively but cut from the original
     * case, and use "?" when the nickname is unset.
     *
     * @param nickname the inbound.nickname option, may be null
     * @return the nickname field of the label, never null
     * @since 0.9.72+
     */
    static String parseLogNickname(String nickname) {
        if (nickname == null) {return "?";}
        if (nickname.toLowerCase(Locale.US).endsWith(".i2p")) {
            nickname = nickname.substring(0, nickname.length() - 4);
        }
        return nickname;
    }

    /**
     * <p>First 8 characters of the destination's Base 32, the second field of the
     * tunnel log label.
     *
     * @param localDest this tunnel's own destination, may be null
     * @return the prefix, empty string if the destination is null
     * @since 0.9.72+
     */
    private static String destPrefix(Destination localDest) {
        if (localDest == null) {return "";}
        String b32 = localDest.toBase32();
        return b32.substring(0, Math.min(8, b32.length()));
    }

    /**
     * <p>Longest one emitted line of this row may run. The house limit for a log
     * line is 90 characters, and this is the highest-volume row the router console
     * writes - 11,198 of them in one 20-minute ring on a live router - so it is
     * held to the target, not to the 100-character ceiling.
     */
    static final int REQUEST_ROW_CHARS = 90;

    /** <p>The segment that carries the request line, on the row's second line. */
    static final String REQUEST_ROW_SEGMENT = "\n* Request: ";

    /** <p>Query parameter that names the transfer a request is about. */
    private static final String TRANSFER_IDENTITY_PARAM = "info_hash=";

    /**
     * <p>The row for a request being handed to the local web server: the head names
     * the client and the tunnel it arrived on, the second line what was asked for.
     * <p>INFO used to dump the whole header block for every request - three or four
     * lines each, 2,132 records in an 18-minute ring - the same text debug already
     * carried, with the tunnel named twice in the head line and the request itself
     * buried below it in the dump. One row at info now says what the request was;
     * the headers stay debug detail.
     * <p>The client is named because the tunnel is not the client: a server tunnel
     * carries every visitor, so a row that names only the tunnel cannot say who
     * asked for a path, and the requests that matter - one client hammering an
     * endpoint, one client's path being probed - are unattributable. Eight
     * characters of the sender's base32, bracketed, is the form the console
     * linkifier turns into a link.
     *
     * @param tunnelId the tunnel label, "nickname [prefix]"
     * @param command the request line, e.g. "GET /index.html HTTP/1.1"
     * @param peerB32 the client's base32 address, may be null
     * @return the row to log: two lines, the request line never longer than
     *         {@link #REQUEST_ROW_CHARS} less its segment
     * @since 0.9.72+
     */
    static String requestLine(String tunnelId, CharSequence command, String peerB32) {
        int budget = REQUEST_ROW_CHARS - REQUEST_ROW_SEGMENT.length();
        return "[HTTPServer] Forwarding the request" + clientFrom(peerB32) +
               " to " + tunnelId + REQUEST_ROW_SEGMENT +
               requestPreview(command, budget);
    }

    /**
     * <p>The request line as the info row carries it: whole when it fits the row's
     * budget, otherwise the method, the path and the parameter that identifies the
     * transfer, with everything after them replaced by an ellipsis.
     * <p>A tracker announce is the worst case measured on a live router: 11,198 of
     * them in one 20-minute ring, each with a query of 700 to 1,100 characters,
     * because the {@code ip=} parameter repeats a 350-character encoded address
     * three times over. The row is there to say what was asked for, by whom and on
     * which tunnel, and the tail of that query carries none of it.
     * <p>The identity parameter is moved to the front of a cut query rather than
     * left where the client put it, so the part that survives the cut is the part
     * that names the transfer. The ellipsis marks a value cut short, not a message
     * that stopped mid-sentence.
     *
     * @param command the request line, e.g. "GET /index.html HTTP/1.1"
     * @param budgetChars how much of the request line the row can hold, at least 6
     * @return the request line, or its head followed by an ellipsis, never longer
     *         than {@code budgetChars}
     * @since 0.9.72+
     */
    static String requestPreview(CharSequence command, int budgetChars) {
        String line = command.toString().trim();
        if (line.length() <= budgetChars) {return line;}
        int sp = line.indexOf(' ');
        String method = sp > 0 ? line.substring(0, sp + 1) : "";
        String target = sp > 0 ? line.substring(sp + 1) : line;
        // The protocol version is the same on every request, so a cut line loses
        // nothing by dropping it.
        int ver = target.indexOf(' ');
        if (ver > 0) {target = target.substring(0, ver);}
        int q = target.indexOf('?');
        StringBuilder buf = new StringBuilder(budgetChars + 3).append(method);
        buf.append(q > 0 ? target.substring(0, q) : target);
        if (q > 0 && buf.length() + 1 < budgetChars - 2) {
            buf.append('?').append(identityFirst(target.substring(q + 1)));
        }
        if (buf.length() > budgetChars - 3) {buf.setLength(budgetChars - 3);}
        return buf.append("...").toString();
    }

    /**
     * <p>The query with the parameter that names the transfer moved to the front,
     * so a query cut to the row's budget still says what it is about.
     *
     * @param query the query string, without the leading "?"
     * @return the identity parameter alone when the query carries one, otherwise
     *         the query unchanged, for the caller to cut
     * @since 0.9.72+
     */
    static String identityFirst(String query) {
        for (String param : query.split("&")) {
            if (param.startsWith(TRANSFER_IDENTITY_PARAM)) {return param;}
        }
        return query;
    }

    /**
     * <p>The client as the phrase that names the sender of a request, for the
     * subject line of a row: {@code " from [xxxxxxxx]"}.
     * <p>Distinct from {@link #clientSegments(String, String)}, which writes the
     * same identity as a {@code " * "} measurement for rows whose subject line is
     * already full. Here the sender belongs in the sentence, because the sentence
     * is short and the sender is the finding.
     *
     * @param peerB32 the client's base32 address, may be null
     * @return {@code " from [prefix]"}, or "" when the client is unknown
     * @since 0.9.72+
     */
    static String clientFrom(String peerB32) {
        if (peerB32 == null || peerB32.isEmpty()) {return "";}
        return " from " + HttpHeaderFormatter.shortB32(peerB32);
    }

    /**
     * <p>Set once this tunnel has published its read-timeout budgets.
     *
     * @since 0.9.72+
     */
    private final AtomicBoolean _budgetsLogged = new AtomicBoolean();

    /**
     * <p>Publish the two read-timeout budgets a server tunnel serves with, once.
     * <p>They bound different sockets, and the keys say which: the client budget is
     * the I2P-side client socket ({@code 0} or less means no timeout, and header
     * reads carry their own budget), the backend budget is the local server's
     * socket, applied before its response is read. A row that named neither read as
     * the backend's made a bounded backend look unbounded.
     * <p>Once per tunnel, not per connection: they are tunnel settings the
     * stall-window tuner moves, and printing them on every connection put 37,508
     * two-line records of two constants into the 25 minutes one log ring holds.
     *
     * @param tunnelId the tunnel as its nickname and short base32, never null
     * @param clientTimeoutMs the client-side read timeout in ms, 0 or less for none
     * @param backendTimeoutMs the local backend's read timeout in ms
     * @since 0.9.72+
     */
    void logReadBudgets(String tunnelId, long clientTimeoutMs, long backendTimeoutMs) {
        if (_log.shouldInfo() && _budgetsLogged.compareAndSet(false, true)) {
            _log.info(readBudgetsLine(tunnelId, clientTimeoutMs, backendTimeoutMs));
        }
    }

    /**
     * <p>Builds the read-budget row. Extracted so the wording and its width are
     * testable without a live tunnel.
     *
     * @param tunnelId the tunnel as its nickname and short base32, never null
     * @param clientTimeoutMs the client-side read timeout in ms, 0 or less for none
     * @param backendTimeoutMs the local backend's read timeout in ms
     * @return the line to log, on one line
     * @since 0.9.72+
     */
    static String readBudgetsLine(String tunnelId, long clientTimeoutMs, long backendTimeoutMs) {
        return "[HTTPServer] Read budgets for " + tunnelId + " -> Client: " +
               (clientTimeoutMs > 0 ? clientTimeoutMs + "ms" : "none") +
               " * Backend: " + backendTimeoutMs + "ms";
    }

    /**
     * <p>Called by the thread pool of I2PSocket handlers.
     * Handles a single client connection through the HTTP proxy lifecycle:
     * read headers, validate, apply spoofing, compress, and forward.
     *
     * @param socket the incoming I2P socket from the client
     */
    @Override
    protected void blockingHandle(I2PSocket socket) {
        if (socket == null) {return;}
        Hash peerHash = socket.getPeerDestination() != null ? socket.getPeerDestination().calculateHash() : null;
        if (peerHash == null) {return;}
        String peerB32 = socket.getPeerDestination().toBase32();
        String tunnelId = getTunnelLogId(socket.getThisDestination());
        if (_log.shouldDebug()) {
            // One line naming the client, the tunnel and the backend it is served
            // from. The two read-timeout budgets used to ride every connection,
            // which put 37,508 two-line records of two constants in the 25 minutes
            // the log ring holds: they are tunnel settings the stall-window tuner
            // moves, not per-request values, so they are published once per tunnel
            // by the first connection instead. The client's own local port was
            // dropped as well - {@code socket.getPort()} is 0 on every I2P socket
            // (36,521 of 36,521 in one window), so the row spent 11 characters
            // saying "on port 0" per connection. The port after the backend
            // address is kept: {@code getLocalPort()} is the port the client
            // connected to on this tunnel, which is how a request is attributed to
            // one of several backends.
            _log.debug("[HTTPServer] Incoming connection" + clientFrom(peerB32) +
                       " -> " + tunnelId + " at " + remoteHost.getHostAddress() +
                       ':' + remotePort + ':' + socket.getLocalPort());
            logReadBudgets(tunnelId, readTimeout, SERVER_READ_TIMEOUT_GET);
        }
        // local is fast, so synchronously. Does not need that many threads.
        try {
            if (handlePort443(socket))
                return;

            long afterAccept = getTunnel().getContext().clock().now();
            int requestCount = 0;
            boolean keepalive = _keepAlive;
            long headerTimeout = _headerTimeoutMs;
            long keepAliveTimeout = _keepAliveTimeoutMs;

            do {
                if (requestCount > 0 && _log.shouldDebug()) {
                    _log.debug("[HTTPServer] KeepAlive -> Awaiting request #" + requestCount +
                               clientSegments(tunnelId, peerB32));
                }

                // The headers _should_ be in the first packet, but may not be, depending on the client-side options

                StringBuilder command = new StringBuilder(128);
                Map<String, List<String>> headers = readRequestHeaders(socket, command, requestCount, peerB32,
                                                                       getTunnel().getContext(), _log, tunnelId,
                                                                       headerTimeout, keepAliveTimeout);
                if (headers == null) {return;}

                if (!validateRequestHost(headers, socket, peerB32)) {return;}

                long afterHeaders = getTunnel().getContext().clock().now();
                Properties opts = getTunnel().getClientOptions();

                if (isInproxyRejection(headers, socket, peerB32, opts))
                    return;

                if (isRefererRejection(headers, socket, peerB32, opts))
                    return;

                if (isUserAgentRejection(headers, socket, peerB32, opts))
                    return;

                if (isPostThrottled(command, peerHash, socket, peerB32))
                    return;

                addEntry(headers, HASH_HEADER, peerHash.toBase64());
                addEntry(headers, DEST32_HEADER, peerB32);
                addEntry(headers, DEST64_HEADER, socket.getPeerDestination().toBase64());

                applySpoofedHost(socket, headers, opts);

                // Force Connection: close, unless websocket
                boolean upgrade = false;
                int connType = getConnectionType(headers);
                if (connType == CONN_UPGRADE || connType == CONN_CLOSE) {keepalive = false;}
                if (connType == CONN_UPGRADE) {upgrade = true;}
                else {setEntry(headers, "Connection", "close");}

                // process httpblocklist.txt entries
                if (command.length() > 0) {processBlocklist(socket, command);}

                // HTTP Persistent Connections (RFC 2616) for the I2P socket.
                // Keep it very simple.
                // Will be set to false for non-GET/HEAD, non-HTTP/1.1,
                // Connection: close, InternalSocket,
                // or after analysis of the response headers in CompressedOutputStream,
                // or on errors in I2PTunnelRunner.
                // We do NOT support keepalive on the server socket.
                String cmd = command.toString().trim();
                if (!isKeepAliveRequest(cmd)) {keepalive = false;}

                // we keep the enc sent by the browser before clobbering it, since it may have been x-i2p-gzip
                String enc = getEntryOrNull(headers, "Accept-Encoding");
                String altEnc = getEntryOrNull(headers, "X-Accept-Encoding");
                // We leave "Accept-Encoding" as the browser sent it. RFC 2616 s14.3
                // says '*;q=0' should force identity even without an explicit
                // 'identity;q=0', but the client passes the header through and so
                // do we: if the server and the browser can both do the
                // compression there is nothing to force.

                socket.setReadTimeout(readTimeout);
                Socket s = getSocket(peerHash, socket.getLocalPort());
                long afterSocket = getTunnel().getContext().clock().now();
                // No line here: the resolved target, the client and both timeout
                // budgets are already in the connection record above, and this
                // one repeated them for every request on the connection.

                // Instead of i2ptunnelrunner, use something that reads the HTTP
                // request from the socket, modifies the headers, sends the request
                // to the server, reads the response headers, rewriting to include
                // 'Content-Encoding: x-i2p-gzip' if it was one of the
                // Accept-Encoding: values, and gzips the payload
                boolean allowGZIP = isGzipAllowed(opts);
                boolean alt = hasGzipEncoding(altEnc);
                boolean useGZIP = alt || hasGzipEncoding(enc);
                // Only when we are about to drop the alternate header: the dump
                // below reports the map after that removal, and Accept-Encoding
                // itself is passed on exactly as the browser sent it, so at any
                // other time this line repeated a pair the dump already carried.
                if (alt && _log.shouldDebug()) {
                    _log.debug("[HTTPServer] Request encoding -> " +
                               logHeaderOrAbsent("Accept-Encoding", enc) + "\n* " +
                               logHeaderOrAbsent("X-Accept-Encoding", altEnc) +
                               clientSegments(null, peerB32));
                }
                // Don't pass this on, outproxies should strip so I2P traffic isn't so obvious but they probably don't
                if (alt) {headers.remove("X-Accept-Encoding");}

                String modifiedHeader = HttpHeaderFormatter.formatHeaders(headers, command);
                // What is dumped at debug is the map after our own rewrites - the
                // destination headers added and the alternate encoding header
                // dropped - so it is not what the browser sent, and nothing has
                // been written yet: the request goes out in the
                // CompressedRequestor below. INFO used to dump the same block, so
                // every request cost three or four lines at the default level -
                // 2,132 records in an 18-minute ring - with the tunnel named twice
                // in the head line and the request itself buried below it. INFO now
                // writes one line naming the request, the tunnel and the client; the
                // headers are debug detail.
                if (_log.shouldDebug()) {
                    _log.debug("[HTTPServer] Forwarding request headers -> Sending them to the backend" +
                               clientContinuation(tunnelId, peerB32) +
                               HttpHeaderFormatter.formatHeadersForLog(headers, command));
                } else if (_log.shouldInfo()) {
                    _log.info(requestLine(tunnelId, command, peerB32));
                }

                boolean compress = allowGZIP && useGZIP;
                AtomicInteger waiter = keepalive ? new AtomicInteger() : null;
                Runnable t = new CompressedRequestor(s, socket, modifiedHeader, getTunnel().getContext(),
                                                     _log, compress, upgrade, _clientExecutor, keepalive, waiter,
                                                     this::getIOExecutor, tunnelId, peerB32);
                // Timed before the two paths below, not after them: a persistent
                // connection runs its whole request inline right here, so a span
                // measured across the call reports the transfer, not the dispatch
                // cost — see recordInitialTiming().
                long beforeRun = getTunnel().getContext().clock().now();
                // Persistent connections run inline so the waiter can gate the
                // next request on this connection. Non-keepalive requests
                // (including GET/HEAD with keepalive off or Connection: close)
                // offload to the executor pool so a slow I2P write does not
                // pin this handler thread.
                if (keepalive) {
                    t.run();
                } else {
                    // Size the pool at the moment the work is handed to it. The queue
                    // depth is a lock-free read, so the common path costs one atomic
                    // load; getActiveCount() takes the pool's mainLock and is only
                    // paid when the queue is actually backing up.
                    growRunnerPoolForSubmit();
                    try {
                        _clientExecutor.execute(t);
                    } catch (RejectedExecutionException ree) {
                        // Recover rather than drop: one load-aware rebalance and a
                        // retry, as the client path does. An idle sibling runner
                        // pool may be sitting on budget this tunnel needs.
                        TunnelControllerGroup.rebalanceRunnerPoolsNow();
                        try {
                            _clientExecutor.execute(t);
                        } catch (RejectedExecutionException ree2) {
                            // Still full after rebalance.
                            reportRunnerShed(tunnelId, peerB32);
                            try { sendError(socket, ERR_UNAVAILABLE); } catch (IOException ioe) { /* ignore */ }
                            try { socket.close(); } catch (IOException ioe) { /* ignore */ }
                            // also close the raw TCP socket opened above - the runner
                            // never ran, so its cleanup never runs (as in handlePort443)
                            try { s.close(); } catch (IOException ioe) { /* ignore */ }
                            return;
                        }
                    }
                }

                long afterHandle = getTunnel().getContext().clock().now();
                recordInitialTiming(afterAccept, afterHeaders, afterSocket, beforeRun, afterHandle,
                                    requestCount, peerB32, keepalive);
                if (keepalive && !shouldKeepalive(waiter, afterAccept, requestCount, peerB32))
                    break;

                // go around again
                requestCount++;

            } while (keepalive);

        } catch (SocketException ex) {
            int port = socket.getLocalPort();
            sendErrorAndClose(socket);
            // Don't complain too early, Jetty may not be ready.
            int level = getTunnel().getContext().clock().now() - _startedOn > START_INTERVAL ? Log.ERROR : Log.WARN;
            if (_log.shouldLog(level)) {
                _log.log(level, "[HTTPServer] Error connecting to HTTP server -> The local backend was not reachable" +
                                "\n* Backend: " + getSocketString(port) +
                                clientContinuation(tunnelId, peerB32));
            }
        } catch (IOException ex) {
            try {
                socket.close();
            } catch (IOException ioe) { /* ignored */ }
            // DataHelper.messageOf because getMessage() is null far more often than
            // not - a stream that dies mid-read yields a message-less IOException,
            // and dereferencing it here threw an NPE out of this catch block and
            // replaced the diagnostic below with a stack trace.
            final String exMsg = DataHelper.messageOf(ex);
            if (exMsg.indexOf("Name or service not known") >= 0) {
                if (_log.shouldInfo()) {
                    _log.info("[HTTPServer] Request error -> The backend name did not resolve, it may be blocked" +
                              "\n* Detail: " + exMsg.replace(": Name or service not known", "") +
                              clientSegments(tunnelId, peerB32));
                }
            } else if (_log.shouldDebug()) {
                // Two lines, each short: the finding with the client that hit it,
                // then the tunnel and the backend it was served from. All four facts
                // on one line ran 123 characters, and the checker's estimate of the
                // two call-typed segments (8 characters each) reads that as 65, so
                // nothing flagged it.
                _log.debug("[HTTPServer] Request error" + clientFrom(peerB32) + " -> " + exMsg +
                           "\n* Tunnel: " + tunnelId +
                           " * Backend: " + getSocketString(socket.getLocalPort()));
            }
        } catch (OutOfMemoryError oom) {
            // Often actually a file handle limit problem so we can safely send a response
            // java.lang.OutOfMemoryError: unable to create new native thread
            sendErrorAndClose(socket);
            if (_log.shouldError()) {
                _log.error("[HTTPServer] Out of Memory error -> Dropping the request" +
                           clientContinuation(tunnelId, peerB32) +
                           "\n* Error: " + DataHelper.messageOf(oom));
            }
        }
    }

    /**
     * <p>The tunnel and the client as {@code " * "} segments, for the request-error
     * lines. The old form wrote them as {@code [nick / hash] client=base32} - a
     * bare label welded onto the end of a sentence and a {@code key=value} pair,
     * neither of which renders as a bullet the console can link.
     *
     * @param tunnelId "[nickname / hash]" label for this server tunnel, may be null
     * @param peerB32 the client's base32 address, may be null
     * @return the segments, "" when neither is known
     * @since 0.9.72+
     */
    static String clientSegments(String tunnelId, String peerB32) {
        StringBuilder buf = new StringBuilder(96);
        for (String seg : clientSegmentList(tunnelId, peerB32)) {buf.append(" * ").append(seg);}
        return buf.toString();
    }

    /**
     * <p>The same segments as a list, for a caller laying its row out with
     * {@link Log#packRow(String, List)} - the packer puts a segment on the head's line
     * when it fits there and starts a continuation only for the overflow, so a short
     * head does not spend a whole line on the client it names.
     *
     * @param tunnelId the tunnel label, may be null
     * @param peerB32 the client's base32 address, may be null
     * @return the {@code key: value} segments, mutable, empty when nothing is known
     * @since 0.9.72+
     */
    static List<String> clientSegmentList(String tunnelId, String peerB32) {
        List<String> rv = new ArrayList<>(2);
        if (tunnelId != null && !tunnelId.isEmpty()) {rv.add("Tunnel: " + tunnelId);}
        if (peerB32 != null && !peerB32.isEmpty()) {
            rv.add("Client: " + HttpHeaderFormatter.shortB32(peerB32));
        }
        return rv;
    }

    /**
     * <p>The same segments opening a continuation line, for a message whose subject
     * line is already at the house length - the segments begin with the
     * separator, so the continuation form is the separator's star moved onto the
     * new line.
     *
     * @param tunnelId the tunnel label, may be null
     * @param peerB32 the client's base32 address, may be null
     * @return {@code "\n* key: value"} segments, empty when nothing is known
     * @since 0.9.72+
     */
    static String clientContinuation(String tunnelId, String peerB32) {
        String segments = clientSegments(tunnelId, peerB32);
        // The segments open with " * "; the continuation form is the same
        // segments behind the house "\n* " separator.
        return segments.isEmpty() ? "" : "\n* " + segments.substring(3);
    }

    /**
     * <p>Read the request headers with the default timeouts.
     * Delegates to {@link #readRequestHeaders(I2PSocket, StringBuilder, int,
     * String, I2PAppContext, Log, String, long, long)}.
     *
     * @param socket the client socket
     * @param command buffer for the request line
     * @param requestCount the number of requests already handled on this connection (0 = first)
     * @param peerB32 the client's base32 for logging
     * @param ctx the I2P app context
     * @param log the logging instance
     * @param tunnelId "[nickname / b32prefix]" label for this server tunnel
     * @return the parsed headers, or null if the request failed and the client was notified
     * @throws IOException on other I/O errors, propagated to the caller
     */
    static Map<String, List<String>> readRequestHeaders(I2PSocket socket, StringBuilder command, int requestCount,
                                                        String peerB32, I2PAppContext ctx, Log log, String tunnelId) throws IOException {
        return readRequestHeaders(socket, command, requestCount, peerB32, ctx, log, tunnelId,
                                  DEFAULT_HEADER_TIMEOUT_MS, DEFAULT_KEEPALIVE_TIMEOUT_MS);
    }

    /**
     * <p>Read the request headers, handling the specific errors that can occur
     * by sending the appropriate error response to the client.
     * The 5 error handlers share this shape: send error, log, close, return null.
     *
     * @param socket the client socket
     * @param command buffer for the request line
     * @param requestCount the number of requests already handled on this connection (0 = first)
     * @param peerB32 the client's base32 for logging
     * @param ctx the I2P app context
     * @param log the logging instance
     * @param tunnelId "[nickname / b32prefix]" label for this server tunnel
     * @param headerTimeout first-request header timeout (ms)
     * @param keepAliveTimeout idle keepalive wait for subsequent requests (ms)
     * @return the parsed headers, or null if the request failed and the client was notified
     * @throws IOException on other I/O errors, propagated to the caller
     * @since 0.9.71+ timeout parameters added for live tuning
     */
    static Map<String, List<String>> readRequestHeaders(I2PSocket socket, StringBuilder command, int requestCount,
                                                        String peerB32, I2PAppContext ctx, Log log, String tunnelId,
                                                        long headerTimeout, long keepAliveTimeout) throws IOException {
        try {
            /*
             * Catch specific exceptions thrown, to return a good error to the client.
             * The keepalive wait is the configured idle timeout; the first request
             * uses the (shorter) header timeout. The default is the client proxy's
             * own browser-connection hold plus 10s, so the client is the end that
             * gives up first; shortening it reaps browsers that pause between
             * assets and makes them pay for a new stream.
             */
            long timeout = requestCount > 0 ? keepAliveTimeout : headerTimeout;
            Map<String, List<String>> headers = readHeaders(socket, null, command, CLIENT_SKIPHEADERS, ctx, timeout);
            // The body is forwarded byte for byte, so framing the backend reads
            // differently from a canonical parser lets the sender put a second
            // request where we see body bytes.
            String bad = framingError(headers);
            if (bad != null) {throw new BadRequestException(bad);}
            return headers;
        } catch (SocketTimeoutException ste) {
            if (requestCount > 0) {
                if (log.shouldDebug())
                     log.debug("[HTTPServer] Timeout reached awaiting request #" + requestCount +
                               clientSegments(tunnelId, peerB32));
            } else {
                try {sendError(socket, ERR_REQUEST_TIMEOUT);}
                catch (IOException ioe) { /* ignored */ }
                // Rate limited per client: a torrent client that reconnects
                // without ever sending a request generates thousands of these.
                if (log.shouldDebug() && ste.getMessage() != null
                        && shouldLogRequestError(peerB32, ctx.clock().now())) {
                    log.debug("[HTTPServer] Request error -> " + DataHelper.messageOf(ste) +
                              clientSegments(tunnelId, peerB32));
                }
            }
            try {socket.close();}
            catch (IOException ioe) { /* ignored */ }
            return null;
        } catch (EOFException eofe) {
            if (requestCount > 0) {
                if (log.shouldDebug())
                     log.debug("[HTTPServer] Client closed -> Waiting for request #" + requestCount +
                               clientSegments(tunnelId, null));
            } else {
                try {sendError(socket, ERR_BAD_REQUEST);}
                catch (IOException ioe) { /* ignored */ }
                if (log.shouldDebug() && eofe.getMessage() != null
                        && shouldLogRequestError(peerB32, ctx.clock().now())) {
                    log.debug("[HTTPServer] Request error -> " + DataHelper.messageOf(eofe) +
                              clientSegments(tunnelId, peerB32));
                }
            }
            try {socket.close();}
            catch (IOException ioe) { /* ignored */ }
            return null;
        } catch (LineTooLongException ltle) {
            try {sendError(socket, ERR_HEADERS_TOO_LARGE);}
            catch (IOException ioe) { /* ignored */ }
            finally {
                try {socket.close();}
                catch (IOException ioe) { /* ignored */ }
            }
            if (log.shouldDebug()) {
                log.debug("[HTTPServer] Request error -> Headers too large" +
                          clientSegments(tunnelId, peerB32));
            }
            return null;
        } catch (RequestTooLongException rtle) {
            try {sendError(socket, ERR_REQUEST_URI_TOO_LONG);}
            catch (IOException ioe) { /* ignored */ }
            finally {
                try {socket.close();}
                catch (IOException ioe) { /* ignored */ }
            }
            if (log.shouldDebug()) {
                log.debug("[HTTPServer] Request error -> URI too long" +
                          clientSegments(tunnelId, peerB32));
            }
            return null;
        } catch (BadRequestException bre) {
            try {sendError(socket, ERR_BAD_REQUEST);}
            catch (IOException ioe) { /* ignored */ }
            finally {
                try {socket.close();}
                catch (IOException ioe) { /* ignored */ }
            }
            if (log.shouldDebug() && bre.getMessage() != null) {
                log.debug("[HTTPServer] Request error -> " + DataHelper.messageOf(bre) +
                          clientSegments(tunnelId, peerB32));
            }
            return null;
        }
    }

    /** <p>Connection header absent. */
    static final int CONN_NONE = 0;
    /** <p>Connection: keep-alive. */
    static final int CONN_KEEPALIVE = 1;
    /** <p>Connection: upgrade (websocket). */
    static final int CONN_UPGRADE = 2;
    /** <p>Connection: close or unknown value. */
    static final int CONN_CLOSE = 3;

    /**
     * <p>Classify the request's Connection header value.
     *
     * @param headers the parsed request headers, searched for a Connection entry
     * @return CONN_NONE, CONN_KEEPALIVE, CONN_UPGRADE, or CONN_CLOSE
     */
    static int getConnectionType(Map<String, List<String>> headers) {
        String conn = getEntryOrNull(headers, "Connection");
        if (conn == null) {return CONN_NONE;}
        String connlc = conn.toLowerCase(Locale.US);
        if (connlc.contains("upgrade")) {return CONN_UPGRADE;}
        if (connlc.contains("keep-alive")) {return CONN_KEEPALIVE;}
        return CONN_CLOSE;
    }

    /**
     * <p>Is the request's body framing one this tunnel and the backend behind it
     * agree on? The tunnel never frames the body itself - it forwards the bytes -
     * so a length the backend reads differently from a canonical parser lets the
     * sender put a second request where we see body bytes. The backend trusts the
     * X-I2P-Dest header this tunnel adds, so a smuggled second request can carry
     * one of the sender's own and name a client that never connected.
     * <p>
     * Jetty 9.3.30, the container the eepsite and the console run on, accepts
     * <code>Content-Length: +13</code> as 13; Jetty 12 answers 400. Reject the
     * same shape here, before the body reaches the backend. A
     * <code>Transfer-Encoding</code> header needs no check of its own: the header
     * reader above already refuses any request header whose name ends in
     * "-encoding" other than Accept-Encoding, so no transfer coding reaches the
     * backend through this tunnel at all.
     * <p>
     * Repeating the header is not by itself a disagreement. RFC 9112 6.3.3
     * treats several <code>Content-Length</code> lines carrying the same value as
     * one message length, and a backend that accepted the request before this
     * check existed still accepts it; only differing values are two claims about
     * one body.
     *
     * @param headers the parsed request headers, as read from the client
     * @return null if the framing is canonical, otherwise why it is not
     * @since 0.9.72+
     */
    static String framingError(Map<String, List<String>> headers) {
        if (headers == null) {return null;}
        List<String> lengths = getValues(headers, "content-length");
        if (lengths == null) {return null;}
        String first = lengths.get(0);
        for (String length : lengths) {
            if (!length.equals(first)) {
                return "Conflicting Content-Length: \"" + first + "\" and \"" + length + "\"";
            }
        }
        if (!isCanonicalLength(first)) {
            return "Non-canonical Content-Length: \"" + first + "\"";
        }
        return null;
    }

    /**
     * <p>Is this a plain unsigned decimal length? A leading <code>+</code>, a sign,
     * spaces or anything else that is not a digit is read differently by
     * different parsers, which is what makes the body length something the sender
     * and the backend can disagree about.
     *
     * @param length the Content-Length value as the client sent it
     * @return true if it is digits only
     * @since 0.9.72+
     */
    static boolean isCanonicalLength(String length) {
        if (length == null || length.isEmpty()) {return false;}
        for (int i = 0; i < length.length(); i++) {
            char c = length.charAt(i);
            if (c < '0' || c > '9') {return false;}
        }
        return true;
    }

    /**
     * <p>A header pair for the log, or the words for the client not having sent it,
     * so a dump never prints "null" where no value was ever taken.
     *
     * @param name the header name, as it is written in the request
     * @param value the header value as the client sent it, may be null or empty
     * @return the pair, or "no" plus the name when there is no value to report
     * @since 0.9.72+
     */
    static String logHeaderOrAbsent(String name, String value) {
        return value != null && !value.isEmpty() ? name + ": " + value : "no " + name;
    }

    /**
     * <p>Does the request, as the client sent it, declare a body still to come?
     * Pure decision, read from the raw header block, because the response
     * thread holds the bytes to forward and not the parsed map.
     * <p>Only GET and HEAD are asked this, and only when the client has already
     * sent bytes past its headers. A request with no
     * <code>Content-Length</code>, or one that says zero, has no body by
     * definition, so whatever is waiting behind it is the next pipelined
     * request, not the tail of this one. A length this method cannot read as a
     * plain number counts as a body: {@link #framingError(java.util.Map)}
     * rejects the non-canonical forms before this runs, and a body that cannot
     * be sized is one that has to be forwarded rather than guessed away.
     *
     * @param headers the raw request headers, request line first, may be null
     * @return true if a body may still be arriving and must be forwarded
     * @since 0.9.72+
     */
    static boolean hasDeclaredBody(String headers) {
        if (headers == null || headers.isEmpty()) {return true;}
        String[] lines = NEWLINE_SPLIT.split(headers);
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon <= 0) {continue;}
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if ("transfer-encoding".equalsIgnoreCase(name)) {return true;}
            if (!"content-length".equalsIgnoreCase(name)) {continue;}
            if (!isCanonicalLength(value)) {return true;}
            try {
                if (Long.parseLong(value) > 0) {return true;}
            } catch (NumberFormatException nfe) {
                return true;  // digits, but too many to be a length we can size
            }
        }
        return false;
    }

    /**
     * <p>Every value sent for a header, whatever case the sender used for its name -
     * the parsed map keeps the names as they arrived.
     *
     * @param headers the parsed request headers
     * @param lcName the header name, lower case
     * @return the values in the order they were read, or null if the header is absent
     */
    private static List<String> getValues(Map<String, List<String>> headers, String lcName) {
        List<String> rv = null;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (lcName.equalsIgnoreCase(entry.getKey())) {
                if (rv == null) {rv = new ArrayList<>(entry.getValue().size());}
                rv.addAll(entry.getValue());
            }
        }
        return rv;
    }

    /**
     * <p>Whether the request can keep the connection alive: GET or HEAD with HTTP/1.1.
     *
     * @param cmd the trimmed request line
     * @return true if keepalive may continue
     */
    static boolean isKeepAliveRequest(String cmd) {
        return (cmd.startsWith("GET ") || cmd.startsWith("HEAD ")) && cmd.endsWith(" HTTP/1.1");
    }

    /**
     * <p>Whether the Accept-Encoding value includes x-i2p-gzip.
     *
     * @param enc an Accept-Encoding header value, or null
     * @return true if it includes x-i2p-gzip
     */
    static boolean hasGzipEncoding(String enc) {
        return enc != null && enc.indexOf("x-i2p-gzip") >= 0;
    }

    /**
     * <p>Whether the tunnel allows gzip responses, from the tunnel options.
     *
     * @param opts the client options
     * @return true unless PROP_TUN_GZIP is set to false
     */
    static boolean isGzipAllowed(Properties opts) {
        String val = opts.getProperty(TunnelController.PROP_TUN_GZIP);
        return val == null || Boolean.parseBoolean(val);
    }

    /**
     * <p>Handle port 443 (SSL passthrough).
     * If no target is configured for port 443, reset the socket.
     * Otherwise, set a long timeout and forward directly to the server
     * via {@link I2PTunnelRunner}.
     *
     * @param socket the incoming I2P socket
     * @return true if the socket was handled (port 443), false otherwise
     * @throws IOException if socket operations fail
     */
    private boolean handlePort443(I2PSocket socket) throws IOException {
        if (socket.getLocalPort() != 443)
            return false;
        if (!_has443Target) {
            // can't write non-ssl error message
            // client side already sent 200 to browser
            try {socket.reset();}
            catch (IOException ioe) { /* ignored */ }
            return true;
        }
        // We don't know if this is GET or POST or what, so set a huge timeout
        // and rely on the server to do the actual timeout
        socket.setReadTimeout(SERVER_READ_TIMEOUT_POST);
        Socket s = getSocket(socket.getPeerDestination().calculateHash(), 443);
        I2PTunnelRunner runner = new I2PTunnelRunner(s, socket, slock, null, null, null,
            (e) -> {
                // SSL passthrough: no HTTP error page possible (browser already
                // sent ClientHello).  Reset the socket so the browser gets a
                // clean failure instead of a silent hang.
                if (_log != null) {
                    // The client is named because this is the only row a failed
                    // passthrough writes, and without the sender it says which
                    // tunnel broke but not for whom.
                    _log.warnThrottled("httpserver-443-failed",
                                       "[HTTPServer] 443 passthrough failed -> Reset the socket" +
                                       (e != null ? "\n* Reason: " + DataHelper.messageOf(e) : "") +
                                       clientContinuation(null, socket.getPeerDestination().toBase32()));
                }
                try { socket.reset(); }
                catch (IOException ioe) { /* ignored */ }
            });
        runner.setExecutor(_clientExecutor);
        growRunnerPoolForSubmit();
        try {
            _clientExecutor.execute(runner);
        } catch (RejectedExecutionException ree) {
            // One load-aware rebalance and a retry before shedding: an idle sibling
            // runner pool may release budget to this one.
            TunnelControllerGroup.rebalanceRunnerPoolsNow();
            try {
                _clientExecutor.execute(runner);
            } catch (RejectedExecutionException ree2) {
                // All client runner threads busy, even after rebalance. Report it so
                // the Tuner can grow this tunnel's share instead of reading it idle.
                String peerB32;
                try {
                    peerB32 = socket.getPeerDestination().toBase32();
                } catch (RuntimeException re) {
                    peerB32 = null;
                }
                reportRunnerShed(getTunnelLogId(socket.getThisDestination()), peerB32);
                // also close the raw TCP socket opened above - the runner never ran, so its
                // cleanup never runs
                try {s.close();}
                catch (IOException ioe) { /* ignored */ }
                socket.close();
            }
        }
        return true;
    }

    /**
     * <p>Refuse an inbound connection when the gate cap is exceeded: send a 503
     * (SSL port 443 resets instead) and close. The base implementation then logs
     * the rate-limited warning.
     *
     * @param socket the accepted but undelivered I2PSocket to reject
     * @since 0.9.71+
     */
    @Override
    protected void rejectConnection(I2PSocket socket) {
        rejectConnection(socket, false);
    }

    /**
     * <p>Refuse an inbound connection (queue-full or connection-cap): send a 503
     * (SSL port 443 resets instead) and close, then log the accurate reason.
     *
     * @param socket the accepted but undelivered I2PSocket to reject
     * @param queueFull true if the handler queue gate rejected, false for the connection cap
     * @since 0.9.71+
     */
    @Override
    protected void rejectConnection(I2PSocket socket, boolean queueFull) {
        sendErrorAndClose(socket);
        super.rejectConnection(socket, queueFull);
    }

    /**
     * <p>Validate the request hostname against local/loopback/private addresses.
     * A host that names one of them, or the name localhost, gets the peer
     * blocklisted and the socket closed. The header is never resolved: the
     * client chooses it, and a lookup would hand a client-chosen name to the
     * router host's resolver and let any client bill the router for lookups.
     *
     * @param headers the request headers map (to extract Host header)
     * @param socket the incoming I2P socket
     * @param peerB32 the peer's base32 address for logging/blocklisting
     * @return true if the request may proceed, false if it was rejected and the
     *         socket closed (the caller must not continue processing)
     * @throws IOException if blocklist writing fails
     */
    private boolean validateRequestHost(Map<String, List<String>> headers, I2PSocket socket, String peerB32) throws IOException {
        String tunnelId = getTunnelLogId(socket.getThisDestination());
        String hostname = null;
        List<String> host = headers.get("Host");

        if (peerB32.length() != 60) {
            // The Host header has not been read at this point, so this line
            // names the tunnel and the client, never a host. The address is
            // printed whole and unbracketed because the value itself is the
            // finding, and brackets are what the log viewer reads as a link.
            _log.warnThrottled("httpserver-invalid-b32",
                               "[HTTPServer] Client address is not 60 characters -> Denying the request" +
                               "\n* Tunnel: " + tunnelId + " * Client: " + peerB32 +
                               " * Length: " + peerB32.length() + " chars");
            try {socket.close();}
            catch (IOException ioe) { /* ignored */ }
            return false;
        }

        if (host != null && !host.isEmpty()) {
            hostname = requestHost(host.get(0));
        }
        // No line here: the host is the dump's own Request: segment, the client
        // is the X-I2P-DestB32 pair the dump prints, and the tunnel rides the
        // dump's last line - this one spent two rendered lines repeating them.
        if (hostname != null && !hostname.endsWith(".i2p") && !hostname.endsWith(".onion")) {
            // The client picks this header, so it is never resolved. A lookup
            // hands a client-chosen name to the router host's resolver and lets
            // any client bill the router for lookups at wire speed. Only a
            // literal address can name one of the router host's own networks.
            if (isLocalRequestHost(hostname)) {
                _blocklistManager.logBlockedDestination(peerB32);
                _log.warnThrottled("httpserver-private-address",
                                   "[HTTPServer] Localhost or private address requested" +
                                   " -> Blocked the client" +
                                   "\n* Host: " + loggableHost(hostname) +
                                   clientSegments(tunnelId, peerB32));
                try {socket.close();}
                catch (IOException e) { /* ignored */ }
                return false;
            }
        }
        return true;
    }

    /**
     * <p>The host part of a Host header, with the port removed: "example.com:8080"
     * gives "example.com". A bracketed IPv6 literal gives the address inside the
     * brackets, so "[::1]:80" gives "::1" rather than the "[" the port split
     * alone would leave behind.
     * <p>
     * Package-visible and static so a test can cover the bracketed form, which
     * the request path only reaches with a hand-written header.
     *
     * @param header the Host header value, non-null
     * @return the host as the client named it, without the port
     * @since 0.9.72+
     */
    static String requestHost(String header) {
        String host = header.trim();
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            if (end > 0) {return host.substring(1, end);}
        }
        int port = host.indexOf(':');
        return port != -1 ? host.substring(0, port) : host;
    }

    /**
     * <p>Whether a request host names one of the router host's own networks:
     * loopback, link-local, site-local or the wildcard address, or the name
     * localhost, which means loopback wherever it is used. The host is read
     * literally and never resolved, so a client cannot make the router query
     * its resolver, and no name can hide a local address from this check.
     *
     * @param hostname the request host with the port removed, may be null or empty
     * @return true if the request must be denied and the client blocklisted
     * @since 0.9.72+
     */
    static boolean isLocalRequestHost(String hostname) {
        if (hostname == null || hostname.isEmpty()) {return false;}
        if (LOOPBACK_NAME.equals(hostname.toLowerCase(Locale.US))) {return true;}
        if (WILDCARD_V4.equals(hostname) || WILDCARD_V6.equals(hostname)) {return true;}
        if (!Addresses.isIPAddress(hostname)) {return false;}
        try {
            // A literal, so this parses without touching the resolver
            InetAddress address = InetAddress.getByName(hostname);
            return address.isLoopbackAddress() || address.isLinkLocalAddress() ||
                   address.isSiteLocalAddress() || address.isAnyLocalAddress();
        } catch (UnknownHostException e) {return false;}
    }

    /**
     * <p>The request host as it is logged: the name the client sent, with the port
     * already removed, or a fixed phrase when the client sent no usable Host
     * header. A name longer than 64 characters is cut to 61 plus an ellipsis.
     * <p>
     * The name is printed whole and unbracketed. It is neither a router hash
     * nor a destination, and the console log linkifier only recognizes
     * bracketed hashes - 6 characters base64 for a router, 8 characters base32
     * for a destination - so a bracketed host renders as a link to a
     * destination that does not exist.
     * <p>
     * Package-visible and static so a test can drive the shapes the request
     * path cannot: this site used to call substring(0, 8) on the name, which
     * threw on any host shorter than 8 characters, and dereferenced a null
     * hostname for a request with no Host header at all.
     *
     * @param hostname the host as the client named it, port removed, null or
     *                 empty when there was no Host header
     * @return a bounded, non-null, unbracketed host for the log
     * @since 0.9.72+
     */
    static String loggableHost(String hostname) {
        if (hostname == null || hostname.isEmpty()) {return "no host header";}
        if (hostname.length() <= MAX_LOG_HOST_LEN) {return hostname;}
        return hostname.substring(0, MAX_LOG_HOST_LEN - 3) + "...";
    }

    /**
     * <p>Reject requests that contain forwarded-for headers (inproxy detection).
     *
     * @param headers the request headers
     * @param socket the incoming I2P socket
     * @param peerB32 the peer's base32 address for logging
     * @param opts the tunnel client options
     * @return true if the request was rejected and the socket closed
     */
    boolean isInproxyRejection(Map<String, List<String>> headers, I2PSocket socket, String peerB32, Properties opts) {
        if (!Boolean.parseBoolean(opts.getProperty(OPT_REJECT_INPROXY)))
            return false;
        boolean forwarded = false;
        for (String name : FORWARDED_HEADERS) {
            if (headers.containsKey(name)) {forwarded = true; break;}
        }
        if (!forwarded)
            return false;
        if (_log.shouldWarn()) {
            _log.warn("[HTTPServer] Refusing inproxy access -> The client named a forwarding proxy" +
                      clientContinuation(getTunnelLogId(socket.getThisDestination()), peerB32) +
                      forwardedSegments(headers));
        }
        try {sendError(socket, ERR_FORBIDDEN);}
        catch (IOException ioe) { /* ignored */ }
        try {socket.close();}
        catch (IOException ioe) { /* ignored */ }
        return true;
    }

    /**
     * <p>The headers a client uses to name a proxy in front of it. A request
     * carrying any of them is refused when the tunnel is configured to reject
     * inproxy traffic: the client is claiming an address we cannot see.
     */
    private static final String[] FORWARDED_HEADERS = {
        "X-Forwarded-For", "X-Forwarded-Server", "X-Forwarded-Host", "Forwarded"
    };

    /**
     * <p>The forwarding headers the client sent, as house continuation segments
     * packed to the same budget the request dump uses, and cut to the same
     * length: an {@code X-Forwarded-For} chain a client controls can run to
     * hundreds of characters, and it is the client's claim, not a fact.
     *
     * @param headers the request headers
     * @return {@code "\n* name: value"} segments, empty when none were sent
     * @since 0.9.72+
     */
    static String forwardedSegments(Map<String, List<String>> headers) {
        StringBuilder buf = new StringBuilder(128);
        int used = 0;
        for (String name : FORWARDED_HEADERS) {
            List<String> values = headers.get(name);
            if (values == null || values.isEmpty()) {continue;}
            String value = values.get(0);
            if (value == null) {continue;}
            used = HttpHeaderFormatter.appendSegment(buf, used,
                                                     name + ": " + HttpHeaderFormatter.shortValue(value.trim()));
        }
        return buf.toString();
    }

    /**
     * <p>Reject requests with absolute Referer URIs.
     *
     * @param headers the request headers
     * @param socket the incoming I2P socket
     * @param peerB32 the peer's base32 address for logging
     * @param opts the tunnel client options
     * @return true if the request was rejected and the socket closed
     */
    boolean isRefererRejection(Map<String, List<String>> headers, I2PSocket socket, String peerB32, Properties opts) {
        if (!Boolean.parseBoolean(opts.getProperty(OPT_REJECT_REFERER)))
            return false;
        List<String> h = headers.get("Referer");
        if (h == null)
            return false;
        String referer = h.get(0);
        if (referer.startsWith("http://") || referer.startsWith("https://")) {
            if (_log.shouldInfo()) {
                _log.info("[HTTPServer] Bad referer -> Sending Error 403" +
                          "\n* Referer: " + HttpHeaderFormatter.shortValue(referer) +
                          clientSegments(getTunnelLogId(socket.getThisDestination()), peerB32));
            }
            try {sendError(socket, ERR_FORBIDDEN);}
            catch (IOException ioe) { /* ignored */ }
            try {socket.close();}
            catch (IOException ioe) { /* ignored */ }
            return true;
        }
        return false;
    }

    /**
     * <p>Reject requests with blacklisted User-Agent strings.
     *
     * @param headers the request headers
     * @param socket the incoming I2P socket
     * @param peerB32 the peer's base32 address for logging
     * @param opts the tunnel client options
     * @return true if the request was rejected and the socket closed
     */
    boolean isUserAgentRejection(Map<String, List<String>> headers, I2PSocket socket, String peerB32, Properties opts) {
        if (!Boolean.parseBoolean(opts.getProperty(OPT_REJECT_USER_AGENTS)))
            return false;
        String blockAgents = opts.getProperty(OPT_USER_AGENTS);
        if (blockAgents == null)
            return false;
        String[] agents = DataHelper.split(blockAgents, ",");
        if (headers != null && headers.containsKey("User-Agent")) {
            String ua = headers.get("User-Agent").get(0);
            if (ua.startsWith("MYOB"))
                return false;
            for (int i = 0; i < agents.length; i++) {
                String ag = agents[i].trim();
                if (ag.equals("none")) {continue;}
                if (!ag.isEmpty() && ua.contains(ag)) {
                    if (_log.shouldInfo()) {
                        _log.info("[HTTPServer] Blacklisted User Agent -> Sending Error 403" +
                                  "\n* User agent: " + HttpHeaderFormatter.shortValue(ua) +
                                  clientSegments(getTunnelLogId(socket.getThisDestination()), peerB32));
                    }
                    try {sendError(socket, ERR_FORBIDDEN);}
                    catch (IOException ioe) { /* ignored */ }
                    try {socket.close();}
                    catch (IOException ioe) { /* ignored */ }
                    return true;
                }
            }
        } else {
            // no user-agent, block if blocklist contains "none"
            for (int i = 0; i < agents.length; i++) {
                String ag = agents[i].trim();
                if (ag.equals("none")) {
                    if (_log.shouldInfo()) {
                        _log.info("[HTTPServer] Blank User Agent header -> Sending Error 403" +
                                  clientContinuation(getTunnelLogId(socket.getThisDestination()), peerB32));
                    }
                    try {sendError(socket, ERR_FORBIDDEN);}
                    catch (IOException ioe) { /* ignored */ }
                    try {socket.close();}
                    catch (IOException ioe) { /* ignored */ }
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * <p>Check POST/PUT throttling for this peer.
     *
     * @param command the request command string (first line)
     * @param peerHash the peer's hash for throttling lookup
     * @param socket the incoming I2P socket
     * @param peerB32 the peer's base32 address for logging
     * @return true if the request was throttled and the socket closed
     */
    boolean isPostThrottled(StringBuilder command, Hash peerHash, I2PSocket socket, String peerB32) {
        ConnThrottler postThrottler;
        synchronized(this) {
            postThrottler = _postThrottler;
        }
        if (postThrottler == null || command.length() < 4)
            return false;
        boolean isPost = command.length() >= 5 && command.substring(0, 5).toUpperCase(Locale.US).equals("POST ");
        boolean isPut = command.length() >= 4 && command.substring(0, 4).toUpperCase(Locale.US).equals("PUT ");
        if (!isPost && !isPut)
            return false;
        if (postThrottler.shouldThrottle(peerHash)) {
            if (_log.shouldWarn()) {
                _log.warn("[HTTPServer] Peer is throttled -> Refusing the POST/PUT" +
                          clientContinuation(getTunnelLogId(socket.getThisDestination()), peerB32));
            }
            try {sendError(socket, ERR_DENIED);}
            catch (IOException ioe) { /* ignored */ }
            try {socket.close();}
            catch (IOException ioe) { /* ignored */ }
            return true;
        }
        return false;
    }

    /**
     * <p>Record timing stats for the first request in a keepalive cycle.
     * <p>The row names four spans, because those are the four things a first
     * request can be slow at: waiting for the client's headers, opening the
     * backend socket, our own work on the headers, and handing the request to a
     * runner. A persistent connection runs its request inline, so that span is
     * labelled as the handling it is - the response transfer is not a scheduling
     * stall, and reporting it as one sent a search for a stall that was not there.
     *
     * @param afterAccept clock time right after accept
     * @param afterHeaders clock time after reading headers
     * @param afterSocket clock time after creating the server socket
     * @param beforeRun clock time before the request is run or handed to a runner
     * @param afterHandle clock time after the request is run or handed off
     * @param requestCount the request number (only logs for 0)
     * @param peerB32 the peer's base32 address for logging
     * @param inline true if the request ran on this thread, false if it went to
     *               the runner pool
     */
    private void recordInitialTiming(long afterAccept, long afterHeaders, long afterSocket,
                                     long beforeRun, long afterHandle, int requestCount,
                                     String peerB32, boolean inline) {
        if (requestCount != 0)
            return;
        long timeToHandle = afterHandle - afterAccept;
        getTunnel().getContext().statManager().addRateData("i2ptunnel.httpserver.blockingHandleTime", timeToHandle);
        if ((timeToHandle > 1500) && (_log.shouldInfo())) {
            _log.info(slowFirstRequestRow(timeToHandle, afterSocket - afterHeaders,
                                          beforeRun - afterSocket, afterHandle - beforeRun,
                                          afterHeaders - afterAccept,
                                          HttpHeaderFormatter.shortB32(peerB32), inline));
        }
    }

    /**
     * <p>The row for one slow first request, each span labelled for what it
     * measures.
     * <p>Package-visible and pure so the labels can be pinned without a running
     * tunnel. The two hand-off labels are the whole point: a request run inline on
     * the handler thread spends this span transferring its response, and a request
     * handed to the runner pool spends it queueing for a thread. Printing either as
     * "Start runners" made a 151 MB download read as a 227-second scheduling stall.
     *
     * @param totalMs the whole time from accept to hand-off, in ms
     * @param socketMs ms spent opening the backend socket
     * @param prepMs ms spent rewriting and logging the headers
     * @param handoffMs ms spent running the request inline or handing it to a runner
     * @param readMs ms spent waiting for the client's request headers
     * @param peer the client, in its bracketed base32 form
     * @param inline true if the request ran on this thread, false if it went to
     *               the runner pool
     * @return the row, on two lines, never null
     * @since 0.9.72+
     */
    static String slowFirstRequestRow(long totalMs, long socketMs, long prepMs, long handoffMs,
                                      long readMs, String peer, boolean inline) {
        return "[HTTPServer] Slow first request (" + totalMs + "ms) from " + peer +
               "\n* Read headers: " + readMs + "ms * Socket create: " + socketMs + "ms" +
               " * Header prep: " + prepMs + "ms * " +
               (inline ? "Handled inline: " : "Runner hand-off: ") + handoffMs + "ms";
    }

    /**
     * <p>Apply port-specific spoofed host header.
     * If no port-specific spoof is configured for the socket's port,
     * falls back to the default _spoofHost.
     *
     * @param socket the incoming I2P socket
     * @param headers the request header map to modify
     * @param opts the tunnel client options
     */
    private void applySpoofedHost(I2PSocket socket, Map<String, List<String>> headers, Properties opts) {
        String spoofHost;
        int ourPort = socket.getLocalPort();
        if (ourPort != 80 && ourPort > 0 && ourPort <= 65535) {
            String portSpoof = opts.getProperty("spoofedHost." + ourPort);
            if (portSpoof != null) {spoofHost = portSpoof.trim();}
            else {spoofHost = _spoofHost;}
        } else {spoofHost = _spoofHost;}
        if (spoofHost != null) {setEntry(headers, "Host", spoofHost);}
    }

    /**
     * <p>Check whether the keepalive waiter indicates we should stay alive.
     * @param waiter the AtomicInteger set by CompressedRequestor
     * @param afterAccept clock time right after accept (for debug logging)
     * @param requestCount the request number (for debug logging)
     * @return true if the waiter returned keepalive-eligible (value 2)
     */
    private boolean shouldKeepalive(AtomicInteger waiter, long afterAccept, int requestCount, String peerB32) {
        if (_log.shouldDebug()) {
            long timeToWait = getTunnel().getContext().clock().now() - afterAccept;
            // 0: not done; 1: not keepalive-able response; 2: keepalive
            String code;
            switch (waiter.get()) {
                case 0: code = "Not complete"; break;
                case 1: code = "Not KeepAlive"; break;
                case 2: code = "KeepAlive"; break;
                default: code = "Unknown";
           }
           _log.debug("[HTTPServer] Waited " + timeToWait + "ms for response #" + requestCount +
                      " to complete -> " + code + clientSegments(null, peerB32));
        }
        return waiter.get() == 2;
    }

    /**
     * <p>Send an error response to the client. For port 443 (SSL),
     * resets the socket instead since we can't send plaintext error messages.
     *
     * @param socket the client socket
     * @param resp the HTTP error response string
     * @throws IOException if writing the response fails
     * @since 0.9.62
     */
    private static void sendError(I2PSocket socket, String resp) throws IOException {
        if (socket.getLocalPort() == 443) {socket.reset();}
        else {socket.getOutputStream().write(resp.getBytes(StandardCharsets.UTF_8));}
    }

    /**
     * <p>Send a 503 and close the socket, ignoring any failures.
     *
     * @param socket the socket to respond on
     */
    private static void sendErrorAndClose(I2PSocket socket) {
        try {
            // Send a 503, so the user doesn't get an HTTP Proxy error message
            // and blame his router or the network.
            sendError(socket, ERR_UNAVAILABLE);
        } catch (IOException ioe) { /* ignored */ }
        try {
            socket.close();
        } catch (IOException ioe) { /* ignored */ }
    }

    /**
     * <p>Extract the request URL from the client's headers for logging.
     * <p>
     * Package-visible and static so a test can drive it with a hostile request
     * line: the URL is entirely attacker-controlled, and this method used to call
     * substring(0, 12) on any host merely containing "b32.i2p", so a request for
     * "/b32.i2p" aborted the handler with StringIndexOutOfBoundsException.
     *
     * @param headers the raw request headers, may be null
     * @return a human-readable request description, never null
     * @since 0.9.72+
     */
    static String extractRequestUrl(String headers) {
        if (headers == null || headers.isEmpty())
            return "Unknown request";
        String[] requestLines = NEWLINE_SPLIT.split(headers);
        if (requestLines.length == 0)
            return "Unknown request";
        String requestLine = requestLines[0];
        String[] requestParts = SPACE_SPLIT.split(requestLine);
        String url = requestParts.length > 1 ? requestParts[1] : null;
        if (url == null)
            return "Unknown request";
        if (url.startsWith("http://"))
            url = url.replace("http://", "");
        if (url.length() > 100)
            url = url.substring(0, 48) + "..." + url.substring(url.length() - 48);
        String[] urlParts = SLASH_SPLIT.split(url);
        StringBuilder hostBuilder = new StringBuilder();
        if (urlParts.length > 0) {
            hostBuilder.append(urlParts[0]);
            for (int i = 1; i < urlParts.length; i++) {
                if (!urlParts[i].trim().isEmpty())
                    hostBuilder.append("/").append(urlParts[i]);
            }
        } else {
            hostBuilder.append(url);
        }
        String host = hostBuilder.toString();
        // Shorten a full base32 address to its first 12 characters. The length
        // test matters: "b32.i2p" alone is 7 characters and contains the marker.
        if (host.contains("b32.i2p") && host.length() >= 12)
            host = host.substring(0, 12) + "...b32.i2p";
        return host;
    }

    /** <p>Copies a gzipped request through to the web server. */
    private static class CompressedRequestor implements Runnable {
        /**
         * <p>Far-side label for transfer logs, e.g. {@code [skank / aanoquc2]}.
         * Null when the caller did not supply one.
         * @since 0.9.71+
         */
        private final String _tunnelId;
        /**
         * <p>The client's base32 address, for the rows this task writes. A response
         * copy runs on another thread long after the handler read the request, so the
         * sender cannot look it up again - and a compress error or a stalled body with
         * no sender in it cannot be attributed to anyone.
         *
         * @since 0.9.72+
         */
        private final String _clientB32;
        /** <p>The web server socket. */
        private final Socket _webserver;
        /** <p>The browser's I2P socket. */
        private final I2PSocket _browser;
        /** <p>The request headers to forward. */
        private final String _headers;
        /** <p>The app context. */
        private final I2PAppContext _ctx;
        /** <p>Logger, shadows the one in the superclass. */
        private final Log _log;
        /** <p>True when the request is gzipped. */
        private final boolean _shouldCompress;
        /** <p>True for an upgrade request. */
        private final boolean _upgrade;
        /** <p>The executor running this task. */
        private final ThreadPoolExecutor _tpe;
        /** <p>Whether the browser connection stays open. */
        private volatile boolean _keepalive;
        /** <p>Waiter count for the IO pool. */
        private final AtomicInteger _waiter;
        /** <p>Supplier of the shared IO pool. */
        private final Supplier<ThreadPoolExecutor> _ioPool;
        /** <p>Copy buffer size. */
        private static final int BUF_SIZE = 16*1024;

        /**
         * <p>Serves a gzipped response from the web server to the browser.
         *
         * @param webserver the web server socket to read the response from
         * @param browser the browser socket to send the response to
         * @param headers the request headers to forward to the web server
         * @param ctx the application context, used to schedule the stall watchdog
         * @param log the logger for the transfer logs
         * @param shouldCompress if false, don't compress, just filter server headers
         * @param upgrade true if the request is a protocol upgrade, which disables keepalive
         * @param tpe the thread pool that runs the inline server-to-browser sender
         * @param keepalive true if the browser connection may be reused afterwards
         * @param waiter to notify when done, if non-null; will set value to 1: not keepalive-able response, or 2: keepalive
         * @param ioPool resolves the owning tunnel's I/O transfer pool (never returns null in production)
         */
          public CompressedRequestor(Socket webserver, I2PSocket browser, String headers,
                                     I2PAppContext ctx, Log log, boolean shouldCompress, boolean upgrade,
                                     ThreadPoolExecutor tpe, boolean keepalive, AtomicInteger waiter,
                                     Supplier<ThreadPoolExecutor> ioPool) {
              this(webserver, browser, headers, ctx, log, shouldCompress, upgrade, tpe, keepalive, waiter,
                   ioPool, null, null);
          }

          /**
           * <p>Serves a gzipped response, with an optional stall watchdog.
           *
           * @param webserver the web server socket to read the response from
           * @param browser the browser socket to send the response to
           * @param headers the request headers to forward to the web server
           * @param ctx the application context, used to schedule the stall watchdog
           * @param log the logger for the transfer logs
           * @param shouldCompress if false, don't compress, just filter server headers
           * @param upgrade true if the request is a protocol upgrade, which disables keepalive
           * @param tpe the thread pool that runs the inline server-to-browser sender
           * @param keepalive true if the browser connection may be reused afterwards
           * @param waiter to notify when done, if non-null; will set value to 1: not keepalive-able response, or 2: keepalive
           * @param ioPool resolves the owning tunnel's I/O transfer pool (never returns null in production)
           * @param tunnelId far-side label for transfer logs, e.g.
           *                 {@code [skank / aanoquc2]}; may be null
           * @param peerB32 the client's base32 address, for the transfer and error
           *                rows; may be null
           * @since 0.9.71+
           */
          public CompressedRequestor(Socket webserver, I2PSocket browser, String headers,
                                     I2PAppContext ctx, Log log, boolean shouldCompress, boolean upgrade,
                                     ThreadPoolExecutor tpe, boolean keepalive, AtomicInteger waiter,
                                     Supplier<ThreadPoolExecutor> ioPool, String tunnelId, String peerB32) {
              _tunnelId = tunnelId;
              _clientB32 = peerB32;
              _webserver = webserver;
              _browser = browser;
              _headers = headers;
            _ctx = ctx;
            _log = log;
            _shouldCompress = shouldCompress;
            _upgrade = upgrade;
            _tpe = tpe;
            _keepalive = keepalive;
            _waiter = waiter;
            _ioPool = ioPool;
        }

        /**
         * <p>The request's URL as a {@code key: value} segment, for the DEBUG rows
         * that report a request and then end.
         * <p>A request line is long enough that a same-bullet suffix pushes an
         * already-full line well past the house limit, so the URL goes to
         * {@link Log#packRow} as its own segment and the packer gives it the line it
         * needs. It is never appended to a label that is interpolated mid-message:
         * the transfer names in {@link Sender} are used inside
         * {@code " * Direction: " + name + " * After: …"} and inside an IOException
         * message, and a URL welded in there puts the consequence after the URL and
         * runs the line to 183 characters.
         *
         * @param req the request line
         * @return the path after the method as a labelled segment, null when there is
         *         nothing to name
         */
        private static String urlSegment(String req) {
            return req != null && !req.isEmpty() && !req.equals("Unknown request") ? "URL: " + req : null;
        }

        /**
         * <p>Run a Sender on the dedicated I/O pool with idle-based stall detection.
         * The handler thread polls {@link Future#get} in short slices and cancels
         * only after {@link I2PTunnelHTTPServer#ioStallTimeoutMs} with no read
         * progress. A total-timeout Future.get would kill any transfer longer
         * than the stall window (a multi-minute I2P download at hundreds of
         * KB/s), which is expected latency — not a stall. On true idle the
         * Sender thread is interrupted (breaking any blocking {@code read()}),
         * and an IOException propagates to the finally-block cleanup.
         * <p>
         * Used for keepalive responses (must wait before the next request)
         * and as a fallback when async handoff is not taken.
         * <p>The idle window is re-evaluated every poll with
         * {@link #computeStallWindowMs(long, long)}, exactly as the detached
         * body path does: a keepalive response that has already moved
         * megabytes earns the same patience as the same body handed off
         * asynchronously, instead of being cut off at the flat configured
         * floor.
         *
         * @param s the Sender to run
         * @param desc descriptive name for error messages
         * @throws IOException if the transfer goes idle for the stall timeout,
         *                     fails, or the pool rejects the task
         */
         private void runOnIO(Sender s, String desc) throws IOException {
             ThreadPoolExecutor ioPool = _ioPool != null ? _ioPool.get() : null;
             Future<?> f;
             if (ioPool == null) {
                 // Headless/unit path: no owning server, run inline rather than drop.
                 s.run();
                 return;
             }
             // Publish load every transfer, matching handOffBody, then take the
             // worker this transfer needs before submitting — the pool starts at
             // the one-worker reservation, and a keepalive body that arrives while
             // that worker is busy would otherwise queue behind it while this
             // handler thread waits on the very queue it is blocked in.
             sampleIOLoad(ioPool);
             growIOExecutorForDemand(ioPool);
             try {
                 f = ioPool.submit(s);
             } catch (RejectedExecutionException ree) {
                 // I/O pool saturated — fall back to inline to avoid dropping the
                 // connection entirely. The handler thread is pinned, but this is
                 // a transient overload, not a permanent state.
                 sampleIOLoad(ioPool);
                 if (_log.shouldWarn()) {
                     _log.warn("[HTTPServer] I/O pool saturated -> Falling back to an inline copy" +
                               "\n* Phase: " + desc + clientContinuation(_tunnelId, _clientB32));
                 }
                 s.run();
                 return;
             }
             sampleIOLoad(ioPool);
            final long baseStallMs = ioStallTimeoutMs;
            final long pollMs = Math.max(1_000L, Math.min(baseStallMs / 10, 5_000L));
            final long started = System.nanoTime();
            try {
                while (true) {
                    try {
                        f.get(pollMs, TimeUnit.MILLISECONDS);
                        return;
                    } catch (TimeoutException te) {
                        // slice expired — fall through to idle check
                    }
                    long last = s.getLastReadNanos();
                    if (last <= 0) {last = started;}
                    long idleMs = (System.nanoTime() - last) / 1_000_000L;
                    // Scale with body progress exactly as BodyWatchdog and the
                    // Sender loop do: a keepalive body that has already moved
                    // megabytes has demonstrably earned patience. A body parked
                    // writing to the destination also gets the destination floor
                    // - see DEST_STALL_WINDOW_MS for why that case is not a kill.
                    long stallMs = stallWindowMs(baseStallMs, s.getBytesTransferred(),
                                                 s.getInFlightPhase());
                    if (idleMs >= stallMs) {
                        f.cancel(true); // interrupts the Sender thread
                        noteStallEvent();
                        throw new IOException("[HTTPServer] I/O transfer stalled (no data for " +
                                              idleMs + "ms): " + desc);
                    }
                }
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof IOException) {throw (IOException) cause;}
                throw new IOException("[HTTPServer] I/O transfer failed: " + desc, cause);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                f.cancel(true);
                throw new IOException("[HTTPServer] I/O transfer interrupted: " + desc, ie);
            }
        }

        /**
         * <p>This thread handles the response from the server back to the browser.
         * If the request was not GET or HEAD, (typically POST or CONNECT), it spawns another thread
         * "Sender" to push the remaining request data from the browser to the server.
         */
        @Override
        public void run() {
            OutputStream serverout = null;
            OutputStream browserout = null;
            CompressedResponseOutputStream compressedout = null;
            InputStream browserin = null;
            InputStream serverin = null;
            Sender s = null;
            Sender sender = null;
            IOException ioex = null;
            String req = null;
            // Finish exactly once: async body completion and the finally path
            // both may call finishTransfer (inline fallback vs pool worker).
            final AtomicBoolean finished = new AtomicBoolean(false);
            boolean bodySubmitted = false;
            try {
                serverout = _webserver.getOutputStream();
                serverout.write(DataHelper.getUTF8(_headers));
                browserin = _browser.getInputStream();
                // Don't spin off a thread for this except for POSTs and PUTs and Connection: Upgrade
                // beware interference with Shoutcast, etc.?

                req = extractRequestUrl(_headers);

                boolean isHead = _headers != null && _headers.startsWith("HEAD ");
                boolean isGet = _headers != null && _headers.startsWith("GET ");
                boolean isPost = _headers != null && _headers.startsWith("POST ");
                // A GET or HEAD that declared no body has nothing left to pump:
                // bytes already waiting behind it are the client's next
                // pipelined request, and the keep-alive loop reads them as one.
                // Ending the connection there gave up a reuse the client had
                // asked for and handed the backend that request as this one's
                // body.
                if (!(isGet || isHead) || _upgrade ||
                    (browserin.available() > 0 && hasDeclaredBody(_headers))) {
                    // Unless this is POST, set a huge
                    // timeout and rely on the server to do the actual timeout
                    _browser.setReadTimeout(isPost ?
                                            SERVER_READ_TIMEOUT_MEDIUM :   // medium
                                            SERVER_READ_TIMEOUT_POST);     // long
                    _keepalive = false;
                    sender = new Sender(serverout, browserin, "from Client to Server", _tunnelId, _log);
                    sender.setClientLabel(_clientB32);
                    // The request line is only known now, so label the request
                    // direction after the fact; the response direction already
                    // carries the URL in its name.
                    sender.setRequestLabel(req);
                    // run in the limited client pool
                    try {
                        _tpe.execute(sender);
                    } catch (RejectedExecutionException ree) {
                        // pool saturated - reuse the IOException path so the client gets a 503
                        throw new IOException("Client pool saturated");
                    }
                }
                int timeout = (isGet || isHead) ?
                              SERVER_READ_TIMEOUT_GET :   // short
                              SERVER_READ_TIMEOUT_POST;   // long
                _webserver.setSoTimeout(timeout);
                browserout = _browser.getOutputStream();

                try {serverin = new BufferedInputStream(_webserver.getInputStream(), BUF_SIZE);}
                catch (NullPointerException npe) {throw new IOException("getInputStream NPE");}
                String modifiedHeaders = readAndRewriteServerResponse(serverin, timeout, _ctx, isHead);
                // After the headers, the body gets the same base window the
                // I2P-side watchdogs use (floor 60s, raisable by the Tuner),
                // and the Sender raises it further as the body crosses bulk
                // progress tiers — one arbiter, one scale, both ends of the
                // pump.
                _webserver.setSoTimeout((int) computeStallWindowMs(ioStallTimeoutMs, 0));

                if (_shouldCompress) {
                    // A HEAD response carries the GET's Content-Length but no body;
                    // without the flag it would be gzipped and the empty gzip
                    // member parsed as the next pipelined response. (isHead is the
                    // request-method flag computed at the top of run().)
                    compressedout = new CompressedResponseOutputStream(browserout, isHead, _keepalive, _headers);
                    compressedout.write(DataHelper.getUTF8(modifiedHeaders));
                    // Push headers before the body handoff so TTFB does not
                    // wait on MessageOutputStream's passive flush interval.
                    compressedout.flush();
                      s = new Sender(compressedout, serverin, "Server to Client (Gzip)",
                                     _tunnelId, _log);
                    browserout = compressedout;
                } else {
                    browserout.write(DataHelper.getUTF8(modifiedHeaders));
                    browserout.flush();
                      s = new Sender(browserout, serverin, "Server to Client",
                                     _tunnelId, _log);
                }
                // Both directions of this response carry the client's identity: the
                // copy runs on the I/O pool, where no socket is in scope to ask.
                s.setClientLabel(_clientB32);
                // Keep the local backend's read timeout in lockstep with the
                // progress-scaled stall window, so a backend that pauses
                // mid-body gets the same patience the I2P side would, instead
                // of being killed at the flat header value.
                s.setReadTimeoutTuner(ms -> {
                    try {_webserver.setSoTimeout(ms);}
                    catch (IOException ioe) { /* socket gone; the copy fails on its next read */ }
                });
                // No line at the start of the copy. The Sender about to run writes
                // its own "Begin sending" and "Done sending" pair for the body, and
                // the copy's own finish line below prints these same two flags and
                // the same request - 36,971 identical pairs in the 25 minutes the
                // log ring holds.
                // Non-keepalive: submit the body and free the handler thread
                // immediately. Keepalive still waits (runOnIO) so the next
                // request on this connection sees a finished body.
                if (!_keepalive) {
                    final Sender body = s;
                    final Sender reqSender = sender;
                    final OutputStream fServerOut = serverout;
                    final OutputStream fBrowserOut = browserout;
                    final CompressedResponseOutputStream fCompressedOut = compressedout;
                    final InputStream fBrowserIn = browserin;
                    final InputStream fServerIn = serverin;
                    final String fReq = req;
                    final Runnable finish = () -> finishTransfer(finished, body, reqSender,
                            fServerOut, fBrowserOut, fCompressedOut,
                            fBrowserIn, fServerIn, fReq);
                    bodySubmitted = handOffBody(_ioPool != null ? _ioPool.get() : null,
                            body, "Server to Client", finish);
                    if (bodySubmitted) {
                        // Non-keepalive is already decided; publish waiter before
                        // the pool worker's finishTransfer so the caller does
                        // not race on waiter.get() after run() returns.
                        if (_waiter != null) {_waiter.set(1);}
                        // The handler thread detaches here, so nothing would
                        // supervise a worker blocked on a non-reading browser;
                        // attach the periodic watchdog before returning.
                        scheduleBodyWatchdog(body, finished, finish,
                                fBrowserIn, fBrowserOut, fServerIn, fServerOut);
                        return;
                    }
                    // Inline fallback: handOffBody already ran body + finish
                    return;
                }
                runOnIO(s, "Server to Client");
            } catch (SSLException she) {
                if (_log.shouldError()) {
                    _log.error("[HTTPServer] Copying the response failed -> SSL error" +
                               clientContinuation(_tunnelId, _clientB32), she);
                }
                try {
                    if (_browser.getLocalPort() == 443) {_browser.reset();}
                    else {
                        if (browserout == null) {browserout = _browser.getOutputStream();}
                        browserout.write(ERR_UNAVAILABLE.getBytes(StandardCharsets.UTF_8));
                    }
                } catch (IOException ioe) { /* ignored */ }
                _keepalive = false;
            } catch (IOException ioe) {
                // DEBUG: usually the browser hanging up mid-request or mid-response,
                // not a server fault - the 105 lines this made in one run were all
                // "EOF reached before the end of the headers"
                if (_log.shouldDebug()) {
                    List<String> segs = clientSegmentList(_tunnelId, _clientB32);
                    segs.add(urlSegment(req));
                    _log.debug(Log.packRow("[HTTPServer] Error compressing -> " +
                                           DataHelper.messageOf(ioe), segs));
                }
                ioex = ioe;
                _keepalive = false;
            } finally {
                if (!bodySubmitted) {
                    finishTransfer(finished, s, sender, serverout, browserout,
                            compressedout, browserin, serverin, req);
                }
                // bodySubmitted: pool worker owns finishTransfer after the body
            }
        }

        /**
         * <p>Attach a {@link BodyWatchdog} to a detached async body. The poll
         * interval is fixed at {@link BodyWatchdog#POLL_MS} (the SimpleTimer2
         * 5s minimum); the stall window itself is {@link #ioStallTimeoutMs}.
         * The watchdog cancels itself on the next tick after finishTransfer
         * sets the finished flag, so it never outlives the connection.
         *
         * @param body detached Server-to-Client Sender
         * @param finished request-wide finish-once flag
         * @param finish idempotent finish shared with the handoff
         * @param browserin browser-side request stream; may be null
         * @param browserout browser-side response stream; may be null
         * @param serverin I2P-side response body stream; may be null
         * @param serverout I2P-side request stream; may be null
         * @since 0.9.71+
         */
        private void scheduleBodyWatchdog(Sender body, AtomicBoolean finished,
                                          Runnable finish, InputStream browserin,
                                          OutputStream browserout, InputStream serverin,
                                          OutputStream serverout) {
            BodyWatchdog watchdog = new BodyWatchdog(body, finished, finish, browserin,
                    browserout, serverin, serverout, _log);
            try {
                _ctx.simpleTimer2().addPeriodicEvent(watchdog,
                        BodyWatchdog.POLL_MS, BodyWatchdog.POLL_MS);
            } catch (RuntimeException re) {
                // A context without a timer pool (headless tests) runs the
                // transfer unsupervised; socket soTimeout still bounds reads.
                if (_log.shouldWarn()) {
                    _log.warn("[HTTPServer] Scheduling the body watchdog failed -> The transfer runs unsupervised" +
                              clientContinuation(_tunnelId, _clientB32) + Log.errorWords(re));
                }
            }
        }

        /**
         * <p>Tear down a completed (or failed) request exactly once. Invoked from
         * the handler finally when the body ran on this thread, or from the
         * I/O pool worker after an async body handoff.
         *
         * @param finished CAS flag; first caller performs cleanup
         * @param body Server→Client Sender (may be null)
         * @param reqSender Client→Server Sender (may be null)
         * @param serverout local webserver output (may be null)
         * @param browserout browser-side output (may be null)
         * @param compressedout gzip wrapper (may be null)
         * @param browserin local webserver input (may be null)
         * @param serverin I2P-side response body (may be null)
         * @param req request URL for logging (may be null)
         * @since 0.9.71+
         */
        private void finishTransfer(AtomicBoolean finished, Sender body, Sender reqSender,
                                    OutputStream serverout, OutputStream browserout,
                                    CompressedResponseOutputStream compressedout,
                                    InputStream browserin, InputStream serverin,
                                    String req) {
            if (!finished.compareAndSet(false, true)) {return;}
            IOException ioex = null;
            if (body != null) {
                ioex = body.getFailure();
                if (ioex == null && reqSender != null) {ioex = reqSender.getFailure();}
            } else if (reqSender != null) {
                ioex = reqSender.getFailure();
            }
            if (ioex != null) {propagateFailure(ioex, req);}
            if (_waiter != null) {_waiter.set(_keepalive ? 2 : 1);} // We are now run inline, no need to notify()
            // Close the I2PSocket first to signal the streaming layer that
            // the connection is dead.  This lets browserout.close() (which
            // calls MessageOutputStream.flush → PacketLocal.waitForCompletion)
            // exit immediately instead of blocking up to getDisconnectTimeout().
            if (!_keepalive) try { _browser.close(); } catch (IOException ioe) { /* ignored */ }
            if (browserout != null) {
                try {
                    if (_keepalive) {
                        if (compressedout != null) {compressedout.finish();}
                        else {browserout.flush();}
                    } else {browserout.close();}
                } catch (IOException ioe) { /* ignored */ }
            }
            if (serverout != null) try { serverout.close(); } catch (IOException ioe) { /* ignored */ }
            if (!_keepalive && browserin != null) try { browserin.close(); } catch (IOException ioe) { /* ignored */ }
            if (serverin != null) try { serverin.close(); } catch (IOException ioe) { /* ignored */ }
            try { _webserver.close(); } catch (IOException ioe) { /* ignored */ }
            if (_log.shouldDebug()) {
                _log.debug(Sender.responseCopyRow(_shouldCompress, _keepalive,
                                                  _tunnelId, _clientB32, req));
            }
        }

        /**
         * <p>Read the server response headers, filter them for security,
         * and re-format them for the client.
         * <p>
         * The backend's own {@code Connection} header is dropped rather than
         * forwarded: it describes the backend hop, which this tunnel closes after
         * every request on purpose, and a client that reads it as this tunnel's
         * verdict on the I2P hop opens a fresh eight-hop stream for the next
         * asset. Six assets fetched over one browser connection cost 36
         * connections and one reused request that way. When this tunnel really
         * is ending the I2P hop - the client asked for it, or the body's end is
         * not marked - the close is said here instead, and {@link #_keepalive} is
         * cleared so both ends agree on where the connection stops.
         *
         * @param serverin stream from the webserver
         * @param timeout timeout for the header read
         * @param ctx the I2P app context
         * @param isHead true when the request was a HEAD, so no body follows
         * @return the formatted, filtered headers
         * @throws IOException if the webserver stream fails
         */
        String readAndRewriteServerResponse(InputStream serverin, int timeout, I2PAppContext ctx,
                                            boolean isHead) throws IOException {
            StringBuilder command = new StringBuilder(512);
            // Change headers to protect server identity
            Map<String, List<String>> headers = readHeaders(null, serverin, command, SERVER_SKIPHEADERS, ctx, timeout);

            SecurityHeaderBuilder.filterCacheControlHeaders(headers);
            SecurityHeaderBuilder.filterSetCookieHeaders(headers);

            // The backend's own verdict on its hop says nothing about the I2P hop;
            // applyHopByHop() replaces it with ours.
            if (applyHopByHop(headers, _keepalive, statusCode(command.toString()), isHead))
                _keepalive = false;

            List<String> contentTypeList = headers.get("Content-Type");
            String mimeType = "application/octet-stream";
            if (contentTypeList != null && !contentTypeList.isEmpty()) {
                mimeType = contentTypeList.get(0);
            }

            SecurityHeaderBuilder.addSecurityHeaders(headers, mimeType);

            return HttpHeaderFormatter.formatHeaders(headers, command);
        }

        /**
         * <p>On failure, propagate a reset to the other end of the connection,
         * simplified from I2PTunnelRunner.
         *
         * @param ioex the failure that triggered the reset
         * @param req the request URL for logging
         */
        private void propagateFailure(IOException ioex, String req) {
            _keepalive = false;
            // Reset propagation, simplified from I2PTunnelRunner
            boolean i2pReset = false;
            if (ioex instanceof I2PSocketException) {
                I2PSocketException ise = (I2PSocketException) ioex;
                int status = ise.getStatus();
                i2pReset = status == I2PSocketException.STATUS_CONNECTION_RESET;
                if (i2pReset) {
                    if (_log.shouldDebug()) {
                        _log.debug(Log.packRow("[HTTPServer] Received I2P RESET -> Resetting the local socket",
                                               urlSegment(req)));
                    }
                    try {_webserver.setSoLinger(true, 0);}
                    catch (IOException ioe) { /* ignored */ }
                }
            }
            if (!i2pReset && ioex instanceof SocketException) {
                String msg = ioex.getMessage();
                boolean sockReset = msg != null && msg.contains("reset");
                if (sockReset) {
                    if (_log.shouldDebug()) {
                        _log.debug(Log.packRow("[HTTPServer] Received socket RESET -> Resetting the I2P socket",
                                               urlSegment(req)));
                    }
                    try {_browser.reset();}
                    catch (IOException ioe) { /* ignored */ }
                }
            }
        }
    }

    /**
     * <p>Watchdog for an async (detached) body handoff. After {@link #handOffBody}
     * queues the Server-to-Client Sender and the handler thread returns,
     * nothing supervises the pool worker: a browser that stops reading pins it
     * in a blocked write indefinitely (socket soTimeout bounds reads only).
     * This periodic event polls the Sender's last-read stamp and, once no
     * progress is made for {@link #ioStallTimeoutMs}, closes the streams to
     * unblock the worker and runs the idempotent finish so the connection is
     * torn down exactly once. Polling is every 5s, the SimpleTimer2 minimum;
     * detection therefore lands within one poll of the stall window.
     *
     * @since 0.9.71+
     */
    private static final class BodyWatchdog extends SimpleTimer2.TimedEvent {
        /** <p>SimpleTimer2 rejects periods below 5s. */
        private static final long POLL_MS = 5000L;

        /** <p>The sender copying the request body. */
        private final Sender _body;
        /** <p>Set when the copy is finished. */
        private final AtomicBoolean _finished;
        /** <p>Callback run when the copy finishes. */
        private final Runnable _finish;
        /** <p>The browser's input stream. */
        private final InputStream _browserin;
        /** <p>The browser's output stream. */
        private final OutputStream _browserout;
        /** <p>The web server's input stream. */
        private final InputStream _serverin;
        /** <p>The web server's output stream. */
        private final OutputStream _serverout;
        /** <p>Logger for this copy. */
        private final Log _log;

        /**
         * <p>Watches a stalled response body and aborts the connection.
         *
         * @param body the detached Server-to-Client Sender being supervised
         * @param finished request-wide finish-once flag
         * @param finish idempotent finish to run once a stall is confirmed
         * @param browserin browser-side request stream; may be null
         * @param browserout browser-side response stream; may be null
         * @param serverin I2P-side response body stream; may be null
         * @param serverout I2P-side request stream; may be null
         * @param log may be null
         */
        BodyWatchdog(Sender body, AtomicBoolean finished, Runnable finish,
                     InputStream browserin, OutputStream browserout,
                     InputStream serverin, OutputStream serverout, Log log) {
            _body = body;
            _finished = finished;
            _finish = finish;
            _browserin = browserin;
            _browserout = browserout;
            _serverin = serverin;
            _serverout = serverout;
            _log = log;
        }

        @Override
        public void timeReached() {
            if (_finished.get()) {
                cancel();
                return;
            }
            int phase = _body.getInFlightPhase();
            long stallMs = stallWindowMs(ioStallTimeoutMs, _body.getBytesTransferred(), phase);
            long stallNs = stallMs * 1_000_000L;
            if (!isBodyWatchdogStalled(_body.getLastReadNanos(), System.nanoTime(), stallNs)) {
                // Self-reschedule; cancel() in a later run terminates us.
                schedule(POLL_MS);
                return;
            }
            noteStallEvent();
            if (_log != null && _log.shouldWarn()) {
                // Name the side that actually stopped moving, and say so plainly
                // when the stamps cannot tell the two apart. See
                // classifyStalledSide() for why "no read progress" alone used to
                // point every bulk-transfer diagnosis at the local backend.
                long nowNanos = System.nanoTime();
                long readAgeMs = (nowNanos - _body.getLastReadNanos()) / 1_000_000L;
                long writeAgeMs = (nowNanos - _body.getLastWriteNanos()) / 1_000_000L;
                String side = classifyStalledSide(readAgeMs, writeAgeMs,
                                                 _body.getBytesTransferred(), phase);
                _log.warn("[HTTPServer] Async body stalled on the " + side + " -> Closing" +
                          "\n* Read idle: " + readAgeMs + "ms * Write idle: " + writeAgeMs +
                          "ms * Transferred: " + _body.getBytesTransferred() + " bytes" +
                          "\n* Body: " + _body.getName() + " * Parked in: " +
                          describeStallPhase(phase) +
                          Sender.describeClient(_body.getClientLabel()));
            }
            closeQuietly(_browserin);
            closeQuietly(_serverin);
            closeQuietly(_browserout);
            closeQuietly(_serverout);
            _finish.run();
            cancel();
        }
    }

    /** <p>Pumps a client request body through to the I2P side and back. */
    static class Sender implements Runnable {
        /** <p>Copy buffer size for both directions. */
        private static final int BUF_SIZE = 16*1024;
        /** <p>The output stream to the browser. */
        private final OutputStream _out;
        /** <p>The input stream from the browser. */
        private final InputStream _in;
        /** <p>Connection name used in the logs. */
        private final String _name;
        /**
         * <p>Identity of the far side, e.g. {@code [skank / aanoquc2]}. The
         * request direction used to log a bare "from Client -&gt; Server" with no
         * indication of which eepsite or client a transfer belonged to, which
         * made slow small transfers impossible to attribute.
         *
         * @since 0.9.71+
         */
        private volatile String _targetLabel;
        /**
         * <p>Parsed request line for the transfer, set once known. The request
         * direction builds the Sender before the request line is read, so this
         * is applied after the fact and rendered only when present.
         *
         * @since 0.9.71+
         */
        private volatile String _requestLabel;
        /**
         * <p>The client as a bracketed eight-character base32 prefix, e.g.
         * {@code [abcdefgh]}, or null when unknown. A transfer row named the
         * eepsite and the request but never the sender, so the rows that matter
         * - one client stalling a body, one client's send failing - could not be
         * attributed to anyone.
         *
         * @since 0.9.72+
         */
        private volatile String _clientLabel;
        /** <p>Logger, shadows the one in the superclass. */
        private final Log _log;
        /** <p>The failure that ended the copy, if any. */
        private volatile IOException _failure;
        /**
         * <p>Total bytes transferred successfully (read from _in, written to _out).
         * <p>One writer: the copy loop below adds to it, one send per thread, so
         * the compound update cannot lose a read. The {@code volatile} is for the
         * stall watchdogs that read it from another thread.
         */
        private volatile long _bytesTransferred;
        /** <p>NanoTime of the last successful read from _in. Used for stall detection. */
        private volatile long _lastReadNanos;
        /**
         * <p>NanoTime of the last completed write to _out. Tracked separately from
         * the read stamp because the two stall for entirely different reasons:
         * a stale read stamp means the local source is not delivering, while a
         * stale write stamp with the read stamp behind it means the destination is
         * not accepting, i.e. I2P egress congestion.
         * <p>The pair says which side <i>stopped making progress</i>, not which call
         * is blocking: both stamps advance inside one copy step, microseconds apart,
         * so a thread parked in either one for a whole stall window leaves them the
         * same age. {@link #_inFlightPhase} is what names the parked call.
         *
         * @since 0.9.71+
         */
        private volatile long _lastWriteNanos;
        /**
         * <p>The blocking call this copy loop is parked in right now, one of
         * {@link #STALL_PHASE_READ}, {@link #STALL_PHASE_WRITE} or
         * {@link #STALL_PHASE_IDLE}, set before the call is entered and cleared when
         * it returns.
         * <p>The stall watchdog runs on another thread and has to say which side of
         * the transfer went silent, and the read and write stamps cannot tell it -
         * they are set microseconds apart inside one copy step, so a thread parked in
         * either call for the whole window leaves both equally stale. Every stall row
         * a live router logged read {@code Read idle: 62198ms * Write idle: 62198ms}
         * and the side came back indeterminate. This field is the direct observation.
         *
         * @since 0.9.72+
         */
        private volatile int _inFlightPhase;
        /**
         * <p>Optional hook raising the source socket's read timeout as the body
         * earns a larger stall window. A response Sender reads the local
         * backend socket under a fixed soTimeout; without this hook that
         * timeout stays at the header-read value for the whole body, so a
         * slow-but-live backend generating a bulk response is killed at 60s
         * while the I2P-side watchdog would tolerate up to
         * {@link I2PTunnelHTTPServer#MAX_STALL_WINDOW_MS}. Null for senders
         * with no tunable source (e.g. the I2P-side request direction).
         *
         * @since 0.9.72+
         */
        private volatile IntConsumer _readTimeoutTuner;
        /**
         * <p>Stall window (ms) last pushed through {@link #_readTimeoutTuner};
         * 0 until the first application. The tuner is only invoked when the
         * progress-scaled window actually changes, so the per-chunk cost is
         * a long compare.
         *
         * @since 0.9.72+
         */
        private long _lastAppliedWindowMs;

        /**
         * <p>Create a Sender to copy data from input to output streams.
         * Caller MUST close streams after Sender completes.
         *
         * @param out the output stream to write to
         * @param in the input stream to read from
         * @param name descriptive name for logging
         * @param log the logging instance
         */
        public Sender(OutputStream out, InputStream in, String name, Log log) {
            this(out, in, name, null, log);
        }

        /**
         * <p>Create a Sender with an explicit far-side label.
         *
         * @param out the output stream to write to
         * @param in the input stream to read from
         * @param name descriptive name for logging
         * @param targetLabel far-side identity, e.g. {@code [skank / aanoquc2]};
         *                    may be null or empty
         * @param log the logging instance
         * @since 0.9.71+
         */
        public Sender(OutputStream out, InputStream in, String name, String targetLabel, Log log) {
            _out = out;
            _in = in;
            _name = name;
            _targetLabel = (targetLabel != null && !targetLabel.isEmpty()) ? targetLabel : null;
            _log = log;
        }

        /**
         * <p>Set the far-side label. The request direction constructs the Sender
         * before the request line is parsed, so the label is applied once it is
         * known rather than at construction.
         *
         * @param label far-side identity, or null/empty to leave unset
         * @since 0.9.71+
         */
        void setTargetLabel(String label) {
            _targetLabel = (label != null && !label.isEmpty()) ? label : null;
        }

        /**
         * <p>Set the parsed request line once it is known.
         *
         * @param request request line or path; null/empty/"Unknown request" leaves it unset
         * @since 0.9.71+
         */
        void setRequestLabel(String request) {
            _requestLabel = (request != null && !request.isEmpty()
                             && !request.equals("Unknown request")) ? request : null;
        }

        /**
         * <p>Set the client for the transfer rows, as the full base32 address the
         * socket reports. Stored in the eight-character bracketed form the console
         * linkifier turns into a link, so the cost is one substring, not a second
         * base32 encoding per row.
         *
         * @param peerB32 the client's base32 address; null or empty leaves it unset
         * @since 0.9.72+
         */
        void setClientLabel(String peerB32) {
            _clientLabel = (peerB32 == null || peerB32.isEmpty())
                           ? null : HttpHeaderFormatter.shortB32(peerB32);
        }

        /**
         * <p>The client as stored by {@link #setClientLabel(String)}, for the
         * watchdog that reports a stalled body from another thread.
         *
         * @return the bracketed prefix, null when the client is unknown
         * @since 0.9.72+
         */
        String getClientLabel() {
            return _clientLabel;
        }

        /**
         * <p>Install the hook that raises the source socket read timeout as this
         * body earns a larger stall window. Call before {@link #run()}; the
         * first application happens after the first body chunk is read.
         *
         * @param tuner receives the new read timeout in ms, or null for none
         * @since 0.9.72+
         */
        void setReadTimeoutTuner(IntConsumer tuner) {
            _readTimeoutTuner = tuner;
        }

        /**
         * <p>Push the progress-scaled stall window through to the source socket's
         * read timeout, but only when the window actually changes, a tier
         * crossing, so the per-chunk cost is one long compare. A no-op when
         * no tuner is installed.
         *
         * @since 0.9.72+
         */
        private void applySourceReadTimeout() {
            IntConsumer tuner = _readTimeoutTuner;
            if (tuner == null) {return;}
            long windowMs = computeStallWindowMs(ioStallTimeoutMs, _bytesTransferred);
            if (windowMs == _lastAppliedWindowMs) {return;}
            _lastAppliedWindowMs = windowMs;
            tuner.accept((int) Math.min(windowMs, Integer.MAX_VALUE));
        }

        /**
         * <p>Describe the far side for a transfer row, as one {@code " * "} segment:
         * {@code " * Target: [skank / aanoquc2] GET /installers/i2pinstall.exe"}.
         * The key is what keeps it a segment of its own - appended bare after the
         * transfer name, the tunnel label rode inside the "Direction" value and the
         * row read as one long direction. Symmetric with
         * {@link #describeClient(String)}. Pure and static so the formatting is
         * testable without streams.
         *
         * @param label far-side identity; may be null
         * @param request parsed request line or path; may be null
         * @return the segment, "" if neither is known
         * @since 0.9.71+
         */
        static String describeTarget(String label, String request) {
            String seg = targetSegment(label, request);
            return seg.isEmpty() ? "" : SEGMENT + seg;
        }

        /**
         * <p>The same far-side label as a bare segment, for a caller that lays its row
         * out with {@link Log#packRow} - the packer writes the separator itself, and a
         * segment that arrives carrying one is written twice.
         *
         * @param label far-side identity; may be null
         * @param request parsed request line or path; may be null
         * @return the segment, "" if neither is known, never null
         * @since 0.9.72+
         */
        static String targetSegment(String label, String request) {
            boolean hasLabel = label != null && !label.isEmpty();
            boolean hasRequest = request != null && !request.isEmpty()
                && !request.equals("Unknown request");
            if (!hasLabel && !hasRequest)
                return "";
            StringBuilder sb = new StringBuilder();
            sb.append("Target: ").append(hasLabel ? label : "[?]");
            if (hasRequest)
                sb.append(' ').append(request);
            return sb.toString();
        }

        /**
         * <p>Describe the client for a transfer row, as one {@code " * "} segment:
         * {@code " * Client: [abcdefgh]"}. The tunnel label says which eepsite took
         * the traffic; only the sender says who sent it, and a server tunnel carries
         * every visitor.
         * <p>Pure and static so the formatting is testable without streams.
         *
         * @param clientLabel the bracketed prefix from {@link #setClientLabel(String)};
         *                    may be null
         * @return the segment to append to a transfer row, "" when the client is unknown
         * @since 0.9.72+
         */
        static String describeClient(String clientLabel) {
            String seg = clientSegment(clientLabel);
            return seg.isEmpty() ? "" : SEGMENT + seg;
        }

        /**
         * <p>The same client label as a bare segment, for a {@link Log#packRow} caller.
         *
         * @param clientLabel the bracketed prefix from {@link #setClientLabel(String)};
         *                    may be null
         * @return the segment, "" when the client is unknown, never null
         * @since 0.9.72+
         */
        static String clientSegment(String clientLabel) {
            return (clientLabel == null || clientLabel.isEmpty())
                   ? "" : "Client: " + clientLabel;
        }

        /**
         * <p>The separator the hand-joined transfer rows put between their segments.
         */
        private static final String SEGMENT = " * ";

        /**
         * <p>Columns the failure's own words get before the row would run past the log
         * page. When the write was refused by the streaming layer, the reason it reports
         * is a packet description - longer than the whole row it belongs to.
         */
        static final int REASON_LIMIT = Log.segmentBudget("Reason: ");

        /**
         * <p>What a cut value ends with, so a reader sees the reason was shortened.
         */
        private static final String TRUNCATION = "...";

        /**
         * <p>The row for a response copy that failed part-way.
         * <p>Hand-joined it measured 151 columns on a live router: the reason is the
         * streaming layer's own packet description when the write was refused, and the
         * direction, target and client labels - which say whose transfer died - fell off
         * the end of the page. The reason is cut to what the page holds and the packer
         * lays the rest out.
         *
         * @param reason the failure's own words, never null
         * @param direction which half of the transfer failed
         * @param target the far-side segment from {@link #targetSegment(String, String)},
         *               "" when nothing is known
         * @param client the client segment from {@link #clientSegment(String)}, "" when
         *               nothing is known
         * @return the row, never null
         * @since 0.9.72+
         */
        static String sendFailedRow(String reason, String direction, String target,
                                    String client) {
            List<String> segs = new ArrayList<>(4);
            segs.add("Reason: " + (reason.length() > REASON_LIMIT
                                   ? reason.substring(0, REASON_LIMIT - TRUNCATION.length()) +
                                     TRUNCATION
                                   : reason));
            segs.add("Direction: " + direction);
            if (!target.isEmpty())
                segs.add(target);
            if (!client.isEmpty())
                segs.add(client);
            return Log.packRow("[HTTPServer] Send failed -> Aborting the transfer", segs);
        }

        /**
         * <p>The row for a response copy that finished, at DEBUG.
         * <p>Hand-joined the row ran 107 columns on the page: the two flags sat in the
         * head's sentence and the client and the request each started a line of their own
         * whatever the line above held. The packer puts them where they fit, and the URL
         * is cut to what one line holds - a long request line is a value, not a page.
         *
         * @param compressed whether the response was compressed
         * @param keepalive whether the connection stays open for another request
         * @param tunnelId the client tunnel label, may be null
         * @param peerB32 the client's base32 address, may be null
         * @param request the request line, may be null
         * @return the row, every line inside the log page, never null
         * @since 0.9.72+
         */
        static String responseCopyRow(boolean compressed, boolean keepalive, String tunnelId,
                                      String peerB32, String request) {
            List<String> segs = new ArrayList<>(5);
            segs.add("Compressed: " + compressed);
            segs.add("Keep-alive: " + keepalive);
            if (tunnelId != null && !tunnelId.isEmpty())
                segs.add("Tunnel: " + tunnelId);
            if (peerB32 != null && !peerB32.isEmpty())
                segs.add("Client: " + HttpHeaderFormatter.shortB32(peerB32));
            if (request != null && !request.isEmpty() && !request.equals("Unknown request"))
                segs.add("URL: " + (request.length() > URL_LIMIT
                                    ? request.substring(0, URL_LIMIT - TRUNCATION.length()) +
                                      TRUNCATION
                                    : request));
            return Log.packRow("[HTTPServer] Finished the response copy", segs);
        }

        /**
         * <p>Characters the request line gets, the row budget less its own label and the
         * continuation prefix the packer writes in front of it.
         */
        static final int URL_LIMIT = Log.segmentBudget("URL: ");

        /**
         * <p>Format a transfer rate as {@code 10.5K/s} / {@code 1.2M/s}, in bytes
         * per second using 1000-based units. Suffixes are B/s below 1 KB/s, K/s
         * below 1 MB/s, and M/s above, so a rate never reads as a bare number
         * with an ambiguous "kbps" that is easy to mistake for bits per second.
         *
         * @param bytes total bytes transferred, negative if the count is not trusted
         * @param secs elapsed seconds; a value of 0 or less formats as "0.0B/s"
         * @return formatted rate, e.g. {@code 60.6K/s}; "0.0B/s" if secs &lt;= 0
         * @since 0.9.71+
         */
    static String formatTransferRate(long bytes, double secs) {
        if (secs <= 0 || bytes < 0)
            return "0.0B/s";
        // Bytes per second, 1000-based. The unit is per second of transfer, not
        // bits per second: the byte count is already known and dividing by eight
        // to get a "kbps" figure only made the number harder to compare against
        // the sizes in the same line.
        double perSec = bytes / secs;
        if (perSec >= 1_000_000.0)
            return String.format(Locale.ROOT, "%.1fM/s", perSec / 1_000_000.0);
        if (perSec >= 1_000.0)
            return String.format(Locale.ROOT, "%.1fK/s", perSec / 1_000.0);
        return String.format(Locale.ROOT, "%.1fB/s", perSec);
    }

        /**
         * <p>Copy data from the input stream to the output stream, flushing
         * after each write to push data through any intermediate buffers
         * (e.g. GZIP or MessageOutputStream). Without explicit flushes,
         * data can accumulate in GZIP's deflater buffer or the streaming
         * layer's MessageOutputStream buffer, causing sawtooth throughput
         * patterns and intermittent stalls on the receiving end.
         * <p>
         * Tracks bytes transferred and detects stalls: if no data is read
         * for {@link I2PTunnelHTTPServer#ioStallTimeoutMs}, the loop breaks
         * and the partial transfer is logged. This prevents a dead peer from
         * holding a handler or I/O thread indefinitely.
         */
        @Override
        public void run() {
            if (_log != null && _log.shouldDebug()) {
                _log.debug("[HTTPServer] Begin sending " + _name +
                           describeTarget(_targetLabel, _requestLabel) +
                           describeClient(_clientLabel));
            }
            long startNanos = System.nanoTime();
            _lastReadNanos = startNanos;
            _lastWriteNanos = startNanos;
            try {
                byte[] buf = new byte[BUF_SIZE];
                int read;
                while (true) {
                    // Announce the blocking call before entering it: the watchdog
                    // runs on another thread and needs to know which call this one is
                    // parked in when the window expires. See classifyStalledSide().
                    _inFlightPhase = STALL_PHASE_READ;
                    read = _in.read(buf);
                    long now = System.nanoTime();
                    _inFlightPhase = STALL_PHASE_IDLE;
                    if (read == -1) {break;}
                    long stallNs = now - _lastReadNanos;
                    // Stamp the read before the write. The write is the step that
                    // blocks on I2P egress congestion, so advancing this stamp
                    // only after it returned made a congested destination
                    // indistinguishable from a silent local source.
                    _lastReadNanos = now;
                    _bytesTransferred += read;
                    // Raise the source read timeout in step with the earned
                    // window before the next (possibly long) blocking read.
                    applySourceReadTimeout();
                    _inFlightPhase = STALL_PHASE_WRITE;
                    _out.write(buf, 0, read);
                    _out.flush();
                    _lastWriteNanos = System.nanoTime();
                    _inFlightPhase = STALL_PHASE_IDLE;
                    // Progress includes the write: a slow but advancing I2P flush is
                    // not a stall. Idle is measured from the last completed copy step
                    // by runOnIO via getLastReadNanos(); the inter-read break below
                    // only fires when successive reads themselves were far apart.
                    if (stallNs > computeStallWindowMs(ioStallTimeoutMs, _bytesTransferred) * 1_000_000L) {
                        noteStallEvent();
                        if (_log != null) {
                            _log.warnThrottled("httpserver-sender-stall",
                                               "[HTTPServer] No data from the sender -> Stopped the transfer" +
                                               "\n* Direction: " + _name +
                                               describeTarget(_targetLabel, _requestLabel) +
                                               describeClient(_clientLabel) +
                                               "\n* After: " + DataHelper.formatDuration(stallNs / 1_000_000L) +
                                               " * Transferred: " + _bytesTransferred + " bytes");
                        }
                        // Record the truncation as a failure: without it finishTransfer
                        // sees a clean completion, keeps the connection alive, and the
                        // next response is pipelined onto a body that stopped short of
                        // Content-Length — the browser splices the two together.
                        _failure = new IOException("Sender stalled mid-body in " + _name +
                                                  " after " + _bytesTransferred + " bytes");
                        break;
                    }
                }
                long elapsed = System.nanoTime() - startNanos;
                String target = describeTarget(_targetLabel, _requestLabel);
                String client = describeClient(_clientLabel);
                if (_log != null && _log.shouldInfo() && elapsed > 5_000_000_000L) {
                    double secs = elapsed / 1_000_000_000.0;
                    _log.info("[HTTPServer] Done sending -> " + _bytesTransferred + " bytes in " +
                              String.format(Locale.ROOT, "%.1f", secs) + "s " + formatTransferRate(_bytesTransferred, secs) +
                              " * " + _name + target + client);
                } else if (_log != null && _log.shouldDebug()) {
                    _log.debug("[HTTPServer] Done sending -> " + _bytesTransferred + " bytes * " + _name +
                               target + client);
                }
            } catch (IOException ioe) {
                // The outer null test is gone because DataHelper.messageOf never
                // returns null: a message-less stream failure previously skipped
                // this whole block and logged nothing at all, which is a silent
                // failure rather than a quiet one.
                final String sendErr = DataHelper.messageOf(ioe);
                if (sendErr.indexOf("Input stream closed") >= 0 ||
                    sendErr.indexOf("Input stream error") >= 0 ||
                    sendErr.indexOf("Socket closed") >= 0 ||
                    sendErr.indexOf("Interrupted") >= 0) {
                    // client closed connection early, or thread interrupted for cancellation
                    if (_log != null && _log.shouldDebug()) {
                        _log.debug("[HTTPServer] Send error -> " + sendErr + " * " + _name +
                                   describeTarget(_targetLabel, _requestLabel) +
                                   describeClient(_clientLabel));
                    }
                } else {
                    if (_log != null) {
                        _log.warnThrottled("httpserver-send-failed",
                                           sendFailedRow(sendErr, _name,
                                                         targetSegment(_targetLabel,
                                                                       _requestLabel),
                                                         clientSegment(_clientLabel)));
                    }
                }
                synchronized(this) {_failure = ioe;}
            }
        }

        /**
         * <p>Get any IOException that occurred during the copy.
         *
         * @return the failure exception, or null if successful
         * @since 0.9.33
         */
        public synchronized IOException getFailure() {
            return _failure;
        }

        /**
         * <p>Total bytes successfully transferred (read from input, written to output).
         *
         * @return bytes transferred, updated live during the transfer
         * @since 0.9.71+
         */
        public long getBytesTransferred() { return _bytesTransferred; }

        /**
         * <p>The label this transfer is logged and reported under.
         *
         * @return the transfer description ("Server -&gt; Client ..."); never null
         * @since 0.9.72+
         */
        public String getName() { return _name; }

        /**
         * <p>NanoTime of the last successful read. Used by callers to detect stalls
         * without interrupting the Sender thread.
         *
         * @return {@link java.lang.System#nanoTime} of the last successful read
         * @since 0.9.72+
         */
        public long getLastReadNanos() { return _lastReadNanos; }

        /**
         * <p>NanoTime of the last completed write. Together with
         * {@link #getLastReadNanos} it says when the transfer last made progress; it
         * cannot say which call is blocking, because both stamps advance inside one
         * copy step. {@link #getInFlightPhase} does that.
         *
         * @return {@link java.lang.System#nanoTime} of the last completed write
         * @since 0.9.72+
         */
        public long getLastWriteNanos() { return _lastWriteNanos; }

        /**
         * <p>The blocking call the copy loop is parked in right now, for a stall
         * watchdog running on another thread: one of {@link #STALL_PHASE_READ},
         * {@link #STALL_PHASE_WRITE} or {@link #STALL_PHASE_IDLE}.
         *
         * @return the in-flight copy step
         * @since 0.9.72+
         */
        public int getInFlightPhase() { return _inFlightPhase; }

        /**
         * <p>Abort this transfer without ever running it, closing both ends so the
         * connection is torn down promptly.
         * <p>Used when the body cannot be handed to the I/O pool. Running the
         * body on the caller's handler thread instead would pin that thread for
         * the whole transfer, which is how one saturated body starves the
         * runner pool and takes the entire service offline; a client that gets
         * a fast close retries, while one that gets a pinned thread waits
         * indefinitely.
         *
         * @param cause recorded as the transfer failure, propagated to the caller
         * @since 0.9.72+
         */
        public void abort(IOException cause) {
            synchronized (this) {
                if (_failure == null) {
                    _failure = cause != null ? cause
                             : new IOException("Body transfer aborted before it started");
                }
            }
            closeQuietly(_in);
            closeQuietly(_out);
        }
    }

    /**
     * <p>Minimum response size in bytes before gzip compression is applied.
     */
    private static final int MIN_TO_COMPRESS = 1024;

    /** <p>Gzips the response on its way to the browser. */
    private static class CompressedResponseOutputStream extends HTTPResponseOutputStream {
        /** <p>The gzip stream for the response. */
        private GZIPOutputStream _gzipOut;
        /** <p>Request headers used to judge compression. */
        private final String _requestHeaders;

        /**
         * <p>Create a compressed response output stream.
         *
         * @param o the underlying output stream
         * @param isHead true if this filters the response to a HEAD request — no
         *               body is expected, so compression must stay off or the
         *               empty gzip member would be parsed as the next pipelined response
         * @param keepalive if true, don't close the stream on finish
         * @param requestHeaders the HTTP request headers for Accept-Encoding check
         */
        public CompressedResponseOutputStream(OutputStream o, boolean isHead, boolean keepalive, String requestHeaders) {
            super(o, false, keepalive, isHead, null);
            _requestHeaders = requestHeaders;
        }

        /**
         * <p>Finish gzipping but don't close the output stream if keepalive is true.
         * With keepalive off (or no gzip stream active) this flushes and closes.
         *
         * @throws IOException if finishing the gzip stream fails
         * @since 0.9.62
         */
        public void finish() throws IOException {
            if (getKeepAliveOut()) {
                if (_gzipOut != null) {_gzipOut.finish();}
                else {flush();}
            } else {close();}
        }

        /** <p>Content types that are already compressed; skip re-compression. */
        private static final Set<String> COMPRESSED_TYPES = new HashSet<>(
            Arrays.asList("image/gif", "image/jpeg", "image/jpg", "image/png",
                          "image/tiff", "image/webp", "font/woff2",
                          "application/compress", "application/bzip2",
                          "application/gzip", "application/x-bzip",
                          "application/x-bzip2", "application/x-gzip",
                          "application/zip"));

        /**
         * <p>Determine if the response should be gzip-compressed.
         * Skips small responses, images, audio, video, and already-compressed formats.
         * Compression is inline on the server side, decompression on the client side,
         * so we avoid re-compressing formats that are already compressed.
         *
         * @return true if the response should be compressed
         */
    @Override
    protected boolean shouldCompress() {
        return (_dataExpected < 0 || _dataExpected >= MIN_TO_COMPRESS) &&
               // must be null as we write the header in finishHeaders(), can't have two
               (_contentEncoding == null) &&
               (_contentType == null ||
                !_contentType.startsWith("audio/") &&
                !_contentType.startsWith("video/") &&
                !COMPRESSED_TYPES.contains(_contentType)) &&
               // browser must accept x-i2p-gzip
               (_requestHeaders != null && _requestHeaders.indexOf("x-i2p-gzip") >= 0);
    }

        /**
         * <p>Write the Content-Encoding header if compression is enabled.
         *
         * @throws IOException if writing the header fails
         */
        @Override
        protected void finishHeaders() throws IOException {
            // TODO if browser supports gzip, send as gzip
            if (shouldCompress())
                out.write(DataHelper.getASCII("Content-Encoding: x-i2p-gzip\r\n"));
            super.finishHeaders();
        }

        /**
         * <p>Wrap the output stream with gzip compression if compression is enabled.
         *
         * @throws IOException if creating the gzip stream fails
         */
        @Override
        protected void beginProcessing() throws IOException {
            if (shouldCompress()) {
                _gzipOut = new GZIPOutputStream(out);
                out = _gzipOut;
            }
        }
    }

    /**
     * <p>Add an entry to the multimap. If the key already exists, appends
     * the value to the existing list.
     *
     * @param headers the header multimap to modify
     * @param key the header name
     * @param value the header value to add
     */
    static void addEntry(Map<String, List<String>> headers, String key, String value) {
        List<String> entry = headers.get(key);
        if (entry == null) {
            entry = new ArrayList<>(1);
            headers.put(key, entry);
        }
        entry.add(value);
    }

    /**
     * <p>Remove the other matching entries and set this entry as the only one.
     *
     * @param headers the header multimap to modify
     * @param key the header name
     * @param value the header value to set (replaces all existing values for this key)
     */
    static void setEntry(Map<String, List<String>> headers, String key, String value) {
        List<String> entry = headers.get(key);
        if (entry == null) {
            entry = new ArrayList<>(1);
            headers.put(key, entry);
        } else {
            entry.clear();
        }
        entry.add(value);
    }

    /**
     * <p>Get the first matching entry in the multimap.
     *
     * @param headers the header multimap to search
     * @param key the header name to look up
     * @return the first matching entry or null if not present
     */
    private static String getEntryOrNull(Map<String, List<String>> headers, String key) {
      List<String> entries = headers.get(key);
      if (entries == null || entries.isEmpty()) {return null;}
      else {return entries.get(0);}
    }

    /**
     * <p>Drop a header whatever spelling it arrived with. The header reader
     * canonicalises the handful of names it knows and passes the rest through as
     * the peer wrote them, so removing one spelling leaves the others behind.
     *
     * @param headers the header multimap to modify
     * @param name the header name, matched case-insensitively
     * @since 0.9.72+
     */
    static void removeHeader(Map<String, List<String>> headers, String name) {
        headers.remove(name);
        for (Iterator<String> it = headers.keySet().iterator(); it.hasNext();) {
            if (name.equalsIgnoreCase(it.next())) {it.remove();}
        }
    }

    /**
     * <p>The status code out of a response line, {@code HTTP/1.1 200 OK}.
     *
     * @param responseLine the response line as read, without the line break
     * @return the three-digit code, or 0 when the line carries none
     * @since 0.9.72+
     */
    static int statusCode(String responseLine) {
        int sp = responseLine.indexOf(' ');
        if (sp <= 0 || responseLine.length() < sp + 4) {return 0;}
        try {
            return Integer.parseInt(responseLine.substring(sp + 1, sp + 4));
        } catch (NumberFormatException nfe) {
            return 0;
        }
    }

    /**
     * <p>Say what the I2P hop is told about persistence. The backend's Connection
     * header describes the backend hop, which this tunnel closes after every
     * request on purpose; forwarded, a client reads it as this tunnel's verdict on
     * the I2P hop and opens a fresh eight-hop stream for the next asset - six
     * assets fetched over one browser connection cost 36 connections and one
     * reused request that way. So the backend's Connection and Proxy-Connection
     * are dropped, and a close is written back only when this connection really
     * does end here: the client asked for it, or nothing marks the end of the body
     * and a second request could not be told from the first one's answer.
     *
     * @param headers the response headers, modified in place
     * @param keepalive whether the connection was still meant to outlive this response
     * @param statusCode the response's status code, or 0 when it did not parse
     * @param isHead true when the request was a HEAD, so no body follows
     * @return true when this response ends the connection
     * @since 0.9.72+
     */
    static boolean applyHopByHop(Map<String, List<String>> headers, boolean keepalive,
                                 int statusCode, boolean isHead) {
        removeHeader(headers, "Connection");
        removeHeader(headers, "Proxy-Connection");
        if (keepalive && bodyEndIsMarked(headers, statusCode, isHead)) {return false;}
        setEntry(headers, "Connection", "close");
        return true;
    }

    /**
     * <p>Does something mark the end of this response's body, so a second request
     * can follow it on the same connection? Exactly one of a Content-Length or a
     * chunked transfer does; both together, or neither, leaves the next request's
     * first byte indistinguishable from the body's last. A response with no body
     * at all is marked by having nothing to end: 1xx, 204, 304, and the empty
     * answer to a HEAD.
     *
     * @param headers the response headers, as read from the backend
     * @param statusCode the response's status code, or 0 when it did not parse
     * @param isHead true when the request was a HEAD, so no body follows
     * @return true when the connection may outlive this response
     * @since 0.9.72+
     */
    static boolean bodyEndIsMarked(Map<String, List<String>> headers, int statusCode, boolean isHead) {
        if (isHead || (statusCode >= 100 && statusCode < 200) || statusCode == 204 || statusCode == 304)
            return true;
        boolean chunked = false;
        boolean length = false;
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            String name = e.getKey();
            List<String> values = e.getValue();
            if ("transfer-encoding".equalsIgnoreCase(name)) {
                for (String v : values) {
                    if (v != null && v.toLowerCase(Locale.US).contains("chunked")) {
                        chunked = true;
                        break;
                    }
                }
            } else if ("content-length".equalsIgnoreCase(name)) {
                for (String v : values) {
                    try {
                        Long.parseLong(v.trim());
                        length = true;
                        break;
                    } catch (NumberFormatException nfe) { /* not a length we can count */ }
                }
            }
        }
        return chunked ^ length;
    }

    /**
     * <p>From I2P to server: socket non-null, in null.
     * From server to I2P: socket null, in non-null.
     * <p>
     * Note: This does not handle RFC 2616 header line splitting,
     * which is obsoleted in RFC 7230.
     *
     * @param socket if null, use in as InputStream
     * @param in if null, use socket.getInputStream() as InputStream
     * @param command out parameter, first line
     * @param skipHeaders MUST be lower case
     * @param ctx I2P app context for clock and timeout
     * @param initialTimeout timeout for the first line read
     * @return the parsed header multimap
     * @throws SocketTimeoutException if timeout is reached before newline
     * @throws EOFException if EOF is reached before newline
     * @throws LineTooLongException if one header too long, or too many headers, or total size too big
     * @throws RequestTooLongException if too long
     * @throws BadRequestException on bad headers
     * @throws IOException on other errors in the underlying stream
     */
    public static Map<String, List<String>> readHeaders(I2PSocket socket, InputStream in, StringBuilder command,
                                                        Set<String> skipHeaders, I2PAppContext ctx, long initialTimeout) throws IOException {
        return readHeadersInternal(socket, in, command, skipHeaders, ctx, initialTimeout);
    }

    /**
     * <p>Read headers from the input stream, using an array of skip headers.
     *
     * @param socket if non-null, read from socket; otherwise read from in
     * @param in if non-null and socket is null, read from this stream
     * @param command output buffer for the first request line
     * @param skipHeaders array of lower-case header names to filter out
     * @param ctx I2P app context for clock and timeout
     * @param initialTimeout timeout for the first line read
     * @return the parsed header multimap
     * @throws IOException on I/O errors
     */
    public static Map<String, List<String>> readHeaders(I2PSocket socket, InputStream in, StringBuilder command,
                                                        String[] skipHeaders, I2PAppContext ctx, long initialTimeout) throws IOException {
        return readHeadersInternal(socket, in, command, new HashSet<>(Arrays.asList(skipHeaders)), ctx, initialTimeout);
    }

    /**
     * <p>Read and parse HTTP headers, filtering out specified headers and enforcing size limits.
     *
     * @param socket if non-null, read from socket; otherwise read from in
     * @param in if non-null and socket is null, read from this stream
     * @param command output buffer for the first request line
     * @param skipHeaders set of lower-case header names to filter out
     * @param ctx I2P app context for clock and timeout
     * @param initialTimeout timeout for the first line read
     * @return the parsed header multimap
     * @throws SocketTimeoutException if the first line read exceeds initialTimeout
     * @throws EOFException on unexpected EOF
     * @throws LineTooLongException if a line, total, or count exceeds limits
     * @throws RequestTooLongException if the request line is too long
     * @throws BadRequestException on malformed headers
     * @throws IOException on other I/O errors
     */
    private static Map<String, List<String>> readHeadersInternal(I2PSocket socket, InputStream in, StringBuilder command,
                                                        Set<String> skipHeaders, I2PAppContext ctx, long initialTimeout) throws IOException {
        HashMap<String, List<String>> headers = new HashMap<>();
        StringBuilder buf = new StringBuilder(128);

        // slowloris / darkloris
        long expire = ctx.clock().now() + initialTimeout + HEADER_FINISH_TIMEOUT;
        if (socket != null) {
            try {
                readLine(socket, command, initialTimeout);
            } catch (LineTooLongException ltle) {
                // convert for first line
                throw new RequestTooLongException("Request too long (Max allowed: " + MAX_LINE_LENGTH + ")");
            }
        } else {
             boolean ok = DataHelper.readLine(in, command);
             if (!ok)
                 throw new EOFException("EOF reached before the end of the headers");
        }

        int totalSize = command.length();
        int i = 0;
        while (true) {
            if (++i > MAX_HEADERS) {
                throw new LineTooLongException("Too many header lines (Max allowed: " + MAX_HEADERS + ")");
            }
            buf.setLength(0);
            if (socket != null) {
                readLine(socket, buf, expire - ctx.clock().now());
            } else {
                 boolean ok = DataHelper.readLine(in, buf);
                 if (!ok)
                     throw new BadRequestException("EOF reached before the end of the headers");
            }
            if ( (buf.length() == 0) ||
                 ((buf.charAt(0) == '\n') || (buf.charAt(0) == '\r')) ) {
                // end of headers reached
                return headers;
            } else {
                if (ctx.clock().now() > expire) {
                    throw new SocketTimeoutException("Timeout (" + DataHelper.formatDuration(initialTimeout + HEADER_FINISH_TIMEOUT) + ") receiving headers");
                }
                int split = buf.indexOf(":");
                if (split <= 0)
                    throw new BadRequestException("Invalid HTTP header, missing colon: \"" + buf + "\" request: \"" + command + '"');
                totalSize += buf.length();
                if (totalSize > MAX_TOTAL_HEADER_SIZE)
                    throw new LineTooLongException("Request + headers too big");
                String name = buf.substring(0, split).trim();
                String value = null;
                if (buf.length() > split + 1) {value = buf.substring(split+1).trim();} // ":"
                else {value = "";}

                String lcName = name.toLowerCase(Locale.US);
                if ("accept-encoding".equals(lcName)) {name = "Accept-Encoding";}
                else if ("x-accept-encoding".equals(lcName)) {name = "X-Accept-Encoding";}
                else if ("x-forwarded-for".equals(lcName)) {name = "X-Forwarded-For";}
                else if ("x-forwarded-server".equals(lcName)) {name = "X-Forwarded-Server";}
                else if ("x-forwarded-host".equals(lcName)) {name = "X-Forwarded-Host";}
                else if ("forwarded".equals(lcName)) {name = "Forwarded";}
                else if ("user-agent".equals(lcName)) {name = "User-Agent";}
                else if ("referer".equals(lcName)) {name = "Referer";}
                else if ("connection".equals(lcName)) {name = "Connection";}
                else if ("host".equals(lcName)) {name = "Host";}
                else if (lcName.contains("-encoding") && !lcName.contains("accept") && socket != null) {
                    try {socket.close();}
                    catch (IOException ioe) { /* ignored */ }
                    throw new BadRequestException("Invalid HTTP header: \"" + name + "\" -> Terminating connection...");
                }
                // For incoming, we remove certain headers to prevent spoofing.
                // For outgoing, we remove certain headers to improve anonymity.
                boolean skip = skipHeaders.contains(lcName);
                if (skip) {continue;}

                addEntry(headers, name, value);
            }
        }
    }

    /**
     * <p>Read a line terminated by newline, with a total read timeout.
     * <p>
     * Warning - strips \n but not \r
     * Warning - 8KB line length limit as of 0.7.13, @throws IOException if exceeded
     * Warning - not UTF-8.
     *
     * @param socket the socket to read the line from
     * @param buf StringBuilder the line is appended to, without its newline
     * @param timeout throws SocketTimeoutException immediately if zero or negative
     * @throws SocketTimeoutException if timeout is reached before newline
     * @throws EOFException if EOF is reached before newline
     * @throws LineTooLongException if too long
     * @throws IOException on other errors in the underlying stream
     * @since 0.9.19 modified from {@link DataHelper}
     */
    private static void readLine(I2PSocket socket, StringBuilder buf, long timeout) throws IOException {
        if (timeout <= 0) {throw new SocketTimeoutException();}
        long expires = System.currentTimeMillis() + timeout;
        InputStream in = socket.getInputStream();
        int c;
        int i = 0;
        socket.setReadTimeout(timeout);
        while ((c = in.read()) != -1) {
            if (++i > MAX_LINE_LENGTH) {
                throw new LineTooLongException("Line too long (Maximum characters permitted: " + MAX_LINE_LENGTH + ")");
            }
            if (c == '\n') {break;}
            long newTimeout = expires - System.currentTimeMillis();
            if (newTimeout <= 0) {throw new SocketTimeoutException();}
            buf.append((char)c);
            if (newTimeout != timeout) {
                timeout = newTimeout;
                socket.setReadTimeout(timeout);
            }
        }
        if (c == -1) {
            if (System.currentTimeMillis() >= expires) {throw new SocketTimeoutException();}
            else {throw new EOFException();}
        }
    }

    /**
     * <p>Check the request command against the HTTP blocklist.
     * If matched, logs the blocked destination, closes the socket,
     * and throws BadRequestException.
     *
     * @param socket the incoming I2P socket to close if blocked
     * @param command the request command string to check
     * @throws BadRequestException if the request matches a blocklist entry
     * @throws IOException if closing the socket fails
     */
    private void processBlocklist(I2PSocket socket, StringBuilder command) throws IOException {
        if (_blocklistManager == null) {return;}
        if (_blocklistManager.shouldBlockRequest(command)) {
            String matchedString = _blocklistManager.getMatchedBlocklistString(command);
            String peerB32 = socket.getPeerDestination().toBase32();
            _blocklistManager.logBlockedDestination(peerB32);
            try {socket.close();}
            catch (IOException ioe) {_log.error("[HTTPServer] " + getTunnelLogId(socket.getThisDestination()) + " Error closing socket (" + DataHelper.messageOf(ioe) + ")");}
            throw new BadRequestException(command.toString() + "-> Matches blocklist entry \"" + matchedString + "\"");
        }
    }

    /**
     * <p>Thrown when a header line exceeds MAX_LINE_LENGTH,
     * when there are too many headers, or when total header size exceeds MAX_TOTAL_HEADER_SIZE.
     *
     * @since 0.9.19
     */
    private static class LineTooLongException extends IOException {
        /**
         * <p>Creates with the given message.
         *
         * @param s detail message passed to IOException
         */
        public LineTooLongException(String s) {super(s);}
    }

    /**
     * <p>Thrown when the request line exceeds MAX_LINE_LENGTH.
     */
    private static class RequestTooLongException extends IOException {
        /**
         * <p>Creates with the given message.
         *
         * @param s detail message passed to IOException
         */
        public RequestTooLongException(String s) {super(s);}
    }

    /**
     * <p>Thrown when HTTP headers are malformed.
     */
    private static class BadRequestException extends IOException {
        /**
         * <p>Creates with the given message.
         *
         * @param s detail message passed to IOException
         */
        public BadRequestException(String s) {super(s);}
    }
}

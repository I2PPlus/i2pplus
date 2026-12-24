package net.i2p.i2ptunnel;

import static net.i2p.app.ClientAppState.*;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import net.i2p.I2PAppContext;
import net.i2p.app.*;
import net.i2p.client.I2PSession;
import net.i2p.client.I2PSessionException;
import net.i2p.data.DataHelper;
import net.i2p.util.FileSuffixFilter;
import net.i2p.util.FileUtil;
import net.i2p.util.I2PAppThread;
import net.i2p.util.Log;
import net.i2p.util.OrderedProperties;
import net.i2p.util.RandomSource;
import net.i2p.util.SecureDirectory;
import net.i2p.util.SystemVersion;
import net.i2p.util.ThreadNames;

/**
 * <p>Coordinates tunnel groups within the JVM, managing configuration persistence.
 * <p>
 * Loads and stores tunnel configurations to disk, builds new tunnels on request.
 * Entry point from {@code clients.config}.
 */
public class TunnelControllerGroup implements ClientApp {
    /** <p>Logger for the tunnel controllers. */
    private final Log _log;
    /** <p>Current state of the tunnel apps. */
    private volatile ClientAppState _state;
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>The manager that starts the apps. */
    private final ClientAppManager _mgr;
    /** <p>The single instance of the group. */
    private static volatile TunnelControllerGroup instance;
    /** <p>Default config file name. */
    static final String DEFAULT_CONFIG_FILE = "i2ptunnel.config";
    /** <p>Config directory for split config files. */
    private static final String CONFIG_DIR = "i2ptunnel.config.d";
    /** <p>Config key prefix. */
    private static final String PREFIX = "tunnel.";

    /** <p>The client and server controllers. */
    private final List<TunnelController> _controllers;
    /** <p>Lock for the controller list. */
    private final ReadWriteLock _controllersLock;
    /** <p>True once the configs were read. Volatile: read unsynchronized by delayed-startup helpers. */
    private volatile boolean _controllersLoaded;
    /** <p>File holding the tunnel definitions. */
    private final String _configFile;
    /** <p>Directory of the per-tunnel configs. */
    private final String _configDirectory;

    /** <p>Service name for ClientApp registration. */
    private static final String REGISTERED_NAME = "i2ptunnel";

    /**
     * <p>Flag to indicate if delayed server tunnel shutdown is in progress.
     * Set by {@link #shutdownDelayedServers()} and checked by GracefulShutdown.
     * @since 0.9.68+
     */
    private static volatile boolean delayedShutdownInProgress = false;

    /**
     * <p>Timestamp when delayed shutdown started, used to calculate remaining wait time.
     * @since 0.9.68+
     */
    private static volatile long delayedShutdownStartTime = 0;

    /**
     * <p>Seconds from {@link #delayedShutdownStartTime} until the router begins its
     * shutdown - the longest stop scheduled by the deferral in progress.
     * <p>The countdown used to run from the longest <em>configured</em> delay, which is
     * only the top of the range the router draws from: for a server configured 90-600s
     * the console reached zero while the router still had minutes to run, and a schedule
     * cut to a shutdown wait is shorter again. This is the figure the router actually
     * waits for, so the countdown ends when the shutdown begins.
     * <p>Published with {@link #delayedShutdownInProgress}, before any timer starts.
     *
     * @since 0.9.72+
     */
    private static volatile long scheduledStopSecs = 0;

    /**
     * <p>Flag to signal that delayed shutdown should be cancelled.
     * Set by {@link #cancelDelayedShutdown()} and checked by shutdown tasks.
     * @since 0.9.68+
     */
    private static volatile boolean cancelDelayedShutdown = false;

    /**
     * <p>The timer threads sleeping out a configured shutdown delay, one per server.
     * <p>This replaces the shared executor these tasks ran on. An executor has to be
     * waited on with a bound, and a bound shorter than the longest configured delay
     * abandons that server with its tunnel still running, so it goes offline when the
     * process exits - the one correlation with router downtime the delay exists to
     * break. A thread per server needs no wait and abandons nothing.
     * <p>Guarded by {@code this} while being started; {@link #cancelDelayedShutdown()}
     * reads it under the same lock to interrupt the sleepers.
     *
     * @since 0.9.72+
     */
    private final List<Thread> _delayedShutdownThreads = new ArrayList<>();

    /**
     * <p>Servers stopped during a delayed shutdown, restarted if the shutdown is
     * cancelled before the router goes down. Guarded by {@code this}.
     *
     * @since 0.9.72+
     */
    private final List<TunnelController> _stoppedDelayedServers = new ArrayList<>();

    /** <p>Session ownership map for preventing premature session close. */
    private final Map<I2PSession, Set<TunnelController>> _sessions;

    /**
     * <p>Pool of socket handlers for all clients; volatile so the per-tunnel and
     * per-request read path ({@link #getClientExecutor}) never takes
     * {@link #_executorLock} in steady state. Mutation (create/resize/kill)
     * stays under the lock.
     * @since 0.9.71+
     */
    private volatile ThreadPoolExecutor _executor;
    /** <p>Client handler threads created. */
    private static final AtomicLong _executorThreadCount = new AtomicLong();
    /** <p>Lock for the client thread pool. */
    private final Object _executorLock = new Object();
    /** <p>How long to wait before dropping an idle thread. */
    private static final long HANDLER_KEEPALIVE_MS = (long) 30*1000;

    /**
     * <p>Private handler pools for server tunnels, keyed by the server instance.
     * Each server tunnel owns its pool so a saturated destination (its threads
     * and its queue full) rejects only ITS excess connections; a flood on one
     * port can no longer consume threads that other ports need.
     * @since 0.9.71+
     */
    private final ConcurrentHashMap<I2PTunnelServer, ServerHandler> _serverHandlers = new ConcurrentHashMap<>(4);
    /** <p>Server handler threads created. */
    private static final AtomicLong _serverExecutorThreadCount = new AtomicLong();
    /** <p>Lock for the server thread pool. */
    private final Object _serverExecutorLock = new Object();
    /** <p>True once the server pool stats are registered. */
    private boolean _serverHandlerStatsRegistered;
    /** <p>Server handler idle keepalive. */
    private static final long SERVER_KEEPALIVE_MS = (long) 30*1000;

    /** <p>Heap-safety ceiling on summed server handler threads (Tuner param, heap-clamped in the Tuner). */
    static final int SERVER_HANDLER_MAX_THREADS = 16384;
    /** <p>Per-tunnel server-handler cap ceiling (Tuner per-tunnel param max). */
    static final int SERVER_HANDLER_PER_TUNNEL_MAX = 4096;
    /** <p>Absolute floor for a live server tunnel's handler pool. */
    static final int SERVER_HANDLER_FLOOR = 4;

    /**
     * <p>Worker threads kept for a server tunnel that is currently serving
     * nothing. Deliberately 1, not {@link #SERVER_HANDLER_FLOOR}: a fixed
     * floor is charged against every open server tunnel before any demand
     * weighting is applied, so on a router with many eepsites it consumed
     * almost the entire budget and left the busiest tunnel with a handful of
     * threads while it rejected connections. An idle tunnel costs one thread
     * and grows on its own demand.
     * @since 0.9.71+
     */
    static final int SERVER_HANDLER_IDLE = 1;

    /**
     * <p>Extra threads a saturated pool is granted beyond its current load, so a
     * pool that is exactly full can still accept the connection that is being
     * admitted right now instead of rejecting it and then growing.
     * @since 0.9.71+
     */
    static final int SERVER_HANDLER_HEADROOM = 1;

    /**
     * <p>Private runner pools for client and server tunnels, keyed by tunnel
     * identity (I2PTunnel or I2PTunnelServer). Each pool is a share of the
     * global clientRunnerMax budget so a saturated dest/tunnel cannot consume
     * every runner thread. Rejection is per-tunnel (AbortPolicy after the
     * short burst queue fills) rather than global.
     * @since 0.9.71+
     */
    private final ConcurrentHashMap<Object, RunnerHandler> _runnerPools = new ConcurrentHashMap<>(8);
    /** <p>Runner threads created. */
    private static final AtomicLong _runnerPoolThreadCount = new AtomicLong();
    /** <p>Lock for the runner thread pool. */
    private final Object _runnerPoolLock = new Object();
    /** <p>True once the runner pool stats are registered. */
    private boolean _runnerPoolStatsRegistered;
    /** <p>Absolute floor for a live tunnel's runner pool (shares of clientRunnerMax). */
    static final int RUNNER_POOL_FLOOR = 4;
    /**
     * <p>Micro-burst absorption: tasks wait here when every worker is busy before
     * AbortPolicy. Small enough that a stuck flood still rejects promptly
     * (and sheds with a real HTTP page), large enough to cover a browser's
     * parallel open (typically ~6) plus a short spike.
     * @since 0.9.71+
     */
    static final int RUNNER_BURST_QUEUE = 64;

    /** <p>Tuned by Tuner: heap-safety ceiling on summed server handler threads across all server tunnels. */
    private static volatile int serverHandlerThreads = Math.max(SystemVersion.getCores() * 4, 16);
    /** <p>Tuned by Tuner. */
    private static volatile int clientRunnerMax = 1024;
    /** <p>Tuned by Tuner: how many inbound connections may wait in the server handler queue. */
    private static volatile int serverBacklogQueueCapacity = 2048;

    /**
     * <p>The number of server handler threads available in total across all server
     * tunnels: the heap-safety ceiling for the per-tunnel handler pools.
     * @return the global server handler thread budget
     * @since 0.9.71+
     */
    public static int getServerHandlerThreads() { return serverHandlerThreads; }
    /**
     * <p>Clamp and set the heap-safety ceiling on summed server handler threads,
     * 2 to {@value #SERVER_HANDLER_MAX_THREADS}. This is not a budget the pools
     * divide: each pool is sized from its own inbound demand by
     * {@link #serverThreadsForDemand} and capped by its per-tunnel ceiling
     * ({@link #getServerThreadsPerTunnel}), and this value only trims every
     * pool proportionally via {@link #scaleDemandsToCeiling} when the total is
     * unsupportable. The high ceiling lets the Tuner keep pace with sustained
     * inbound load where workers stall on slow inbound I2P writes rather than
     * finishing quickly; the memory-derived clamp in the Tuner keeps the
     * reachable ceiling at what the max heap can host. Live pools are
     * rebalanced to the new ceiling.
     * @param val the desired ceiling
     * @since 0.9.71+
     */
    public static void setServerHandlerThreads(int val) {
        serverHandlerThreads = Math.max(2, Math.min(SERVER_HANDLER_MAX_THREADS, val));
        TunnelControllerGroup g = instance;
        if (g != null) {g.rebalanceAll();}
    }
    /**
     * <p>The maximum number of connections that may wait in the server handler
     * bounded queue before overflow rejection ({@link java.util.concurrent.ThreadPoolExecutor.AbortPolicy}).
     * @return the queue capacity
     * @since 0.9.71+
     */
    public static int getServerBacklogQueueCapacity() { return serverBacklogQueueCapacity; }
    /**
     * <p>Clamp and set the server handler queue capacity, 16 to 65536.
     * The Tuner I2PTunnelServerBacklogParam stays within this same range.
     * @param val the desired capacity
     * @since 0.9.71+
     */
    public static void setServerBacklogQueueCapacity(int val) {
        serverBacklogQueueCapacity = Math.max(16, Math.min(65536, val));
    }

    /**
     * <p>I/O transfer pool size for Server→Client data forwarding.
     * Delegates to {@link I2PTunnelHTTPServer}.
     *
     * @return the current I/O transfer thread count
     * @since 0.9.71+
     */
    public static int getIOTransferThreads() { return I2PTunnelHTTPServer.getIOTransferThreads(); }
    /**
     * <p>Set the I/O transfer pool size (clamped to [2, 64]).
     *
     * @param val desired pool size
     * @since 0.9.71+
     */
    public static void setIOTransferThreads(int val) { I2PTunnelHTTPServer.setIOTransferThreads(val); }

    /**
     * <p>Active thread count in the I/O transfer pool (live saturation signal).
     *
     * @return active threads, or 0 if pool not yet created
     * @since 0.9.71+
     */
    public static int getIOTransferActiveCount() { return I2PTunnelHTTPServer.getIOTransferActiveCount(); }

    /**
     * <p>The busiest per-tunnel I/O transfer pool's utilization: its active plus
     * queued transfers divided by its present maximum, as a rate that may exceed
     * 1.0 when the queue backs up past the pool's ceiling. Delegates to
     * {@link I2PTunnelHTTPServer}.
     *
     * <p>Per-pool, not a global sum — the tuner grows the shared budget from this
     * so one saturated pool stays visible however quiet the others are.
     *
     * @return the busiest pool's utilization rate, or 0.0 when no pools exist
     * @since 0.9.72+
     */
    public static double getIOMaxPoolUtilization() {
        return I2PTunnelHTTPServer.getIOMaxPoolUtilization();
    }

    /**
     * <p>Threads committed to body transfers across every live per-tunnel I/O pool
     * — the sum of the pools' maxima, not the budget the router is willing to
     * spend. The tuner grows the budget when demand presses against this, so
     * the elastic per-pool growth in {@code growIOExecutorForDemand} has room
     * to work before the budget itself has to move.
     *
     * @return committed I/O threads, 0 when no pool exists
     * @since 0.9.72+
     */
    public static int getIOSumPoolMaxima() {
        return I2PTunnelHTTPServer.getIOSumPoolMaxima();
    }

    /**
     * <p>Live per-tunnel I/O pool count, i.e. the number of server tunnels
     * currently transferring bodies. The tuner floors the global budget at this
     * number so every live tunnel is guaranteed its one reserved worker no
     * matter how far the shrink policy runs the budget down.
     *
     * @return live I/O pools, 0 when none exist
     * @since 0.9.72+
     */
    public static int getIOPoolCount() {
        return I2PTunnelHTTPServer.getIOPoolCount();
    }

    /**
     * <p>I/O stall timeout in ms for Server→Client transfers.
     *
     * @return the current stall timeout
     * @since 0.9.71+
     */
    public static long getIOStallTimeoutMs() { return I2PTunnelHTTPServer.getIOStallTimeoutMs(); }
    /**
     * <p>Set the I/O stall timeout in ms (clamped to [5000, 300000]).
     *
     * @param val desired timeout in ms
     * @since 0.9.71+
     */
    public static void setIOStallTimeoutMs(long val) { I2PTunnelHTTPServer.setIOStallTimeoutMs(val); }

    /**
     * <p>Total stall events detected since router start (monotonically increasing).
     * Used by the Tuner as a real-time signal for stall timeout adjustment.
     *
     * @return total stall event count
     * @since 0.9.71+
     */
    public static long getStallEventCount() { return I2PTunnelHTTPServer.getStallEventCount(); }

    /**
     * <p>Live aggregate queue depth across all server tunnel executor pools.
     * Reads directly from each {@link ThreadPoolExecutor#getQueue}'s {@code size},
     * bypassing the Rate-averaged stat for instant saturation detection.
     *
     * @return total queued tasks across all server handler pools, or 0 if none
     * @since 0.9.71+
     */
    public static int getLiveServerHandlerQueueDepth() {
        TunnelControllerGroup g = instance;
        if (g == null) return 0;
        int total = 0;
        for (ServerHandler h : g._serverHandlers.values()) {
            ThreadPoolExecutor ex = h.executor;
            if (ex != null) {
                total += ex.getQueue().size();
            }
        }
        return total;
    }

    /**
     * <p>Live aggregate active thread count across all server tunnel executor pools.
     * Reads directly from each {@link ThreadPoolExecutor#getActiveCount},
     * bypassing the Rate-averaged stat for instant saturation detection.
     *
     * @return total active threads across all server handler pools, or 0 if none
     * @since 0.9.71+
     */
    public static int getLiveServerHandlerActiveCount() {
        TunnelControllerGroup g = instance;
        if (g == null) return 0;
        int total = 0;
        for (ServerHandler h : g._serverHandlers.values()) {
            ThreadPoolExecutor ex = h.executor;
            if (ex != null) {
                total += ex.getActiveCount();
            }
        }
        return total;
    }

    /**
     * <p>Live aggregate max pool size across all server tunnel executor pools.
     * The sum of each pool's {@link ThreadPoolExecutor#getMaximumPoolSize},
     * representing total handler capacity.
     *
     * @return total max threads across all server handler pools, or 0 if none
     * @since 0.9.71+
     */
    public static int getLiveServerHandlerMaxThreads() {
        TunnelControllerGroup g = instance;
        if (g == null) return 0;
        int total = 0;
        for (ServerHandler h : g._serverHandlers.values()) {
            ThreadPoolExecutor ex = h.executor;
            if (ex != null) {
                total += ex.getMaximumPoolSize();
            }
        }
        return total;
    }

    /**
     * <p>How many server tunnels currently own a private handler pool. The Tuner
     * divides the summed handler-thread budget across this count to get the
     * ceiling any one tunnel's pool may reach - see
     * {@code Tuner.perTunnelThreadCap}.
     *
     * @return the number of live server handler pools, 0 if none
     * @since 0.9.72+
     */
    public static int getServerHandlerPoolCount() {
        TunnelControllerGroup g = instance;
        return g == null ? 0 : g._serverHandlers.size();
    }

    /**
     * <p>The largest handler pool among the live server tunnels: the biggest
     * {@link ThreadPoolExecutor#getMaximumPoolSize} any one pool is sized at. The
     * Tuner will not reclaim the per-tunnel cap below this, because lowering the cap
     * resizes that pool downward and takes threads away from the tunnel running it.
     *
     * @return the largest live per-pool thread cap, 0 if no pool exists
     * @since 0.9.72+
     */
    public static int getBusiestServerHandlerPoolThreads() {
        TunnelControllerGroup g = instance;
        if (g == null) return 0;
        int largest = 0;
        for (ServerHandler h : g._serverHandlers.values()) {
            ThreadPoolExecutor ex = h.executor;
            if (ex != null) {
                largest = Math.max(largest, ex.getMaximumPoolSize());
            }
        }
        return largest;
    }

    /** <p>Tuned by Tuner: default per-tunnel ceiling on server handler threads. */
    private static volatile int serverThreadsPerTunnel =
        Math.max(64, Math.min(SERVER_HANDLER_PER_TUNNEL_MAX, SystemVersion.getCores() * 16));

    /**
     * <p>The default per-tunnel ceiling on server handler threads (the private
     * handler-pool size for a server tunnel that does not set an explicit
     * {@code i2ptunnel.server.threads} override). The pool for any server
     * tunnel is at most this many threads, bounded in total by the global
     * budget ({@link #getServerHandlerThreads}).
     * @return the default per-tunnel cap
     * @since 0.9.71+
     */
    public static int getServerThreadsPerTunnel() { return serverThreadsPerTunnel; }
    /**
     * <p>Clamp and set the default per-tunnel ceiling on server handler threads,
     * 2 to {@value #SERVER_HANDLER_PER_TUNNEL_MAX}. The Tuner
     * {@code I2PTunnelServerThreadsParam} stays within this range.
     * @param val the desired default per-tunnel cap
     * @since 0.9.71+
     */
    public static void setServerThreadsPerTunnel(int val) {
        serverThreadsPerTunnel = Math.max(2, Math.min(SERVER_HANDLER_PER_TUNNEL_MAX, val));
        TunnelControllerGroup g = instance;
        if (g != null) {g.rebalanceAll();}
    }
    /**
     * <p>The maximum number of concurrent client connections.
     * @return the client runner max
     */
    public static int getClientRunnerMax() { return clientRunnerMax; }
    /** <p>Ceiling for the concurrent client worker pool. */
    private static final int CLIENT_RUNNER_MAX_MAX = 16384;
    /**
     * <p>Clamp and set the maximum concurrent client connections, 4 to 16384.
     * The Tuner I2PTunnelClientRunnerMaxParam stays within this same range.
     * <p>Enforces a one-way invariant against the Tuner-managed admission gate
     * ({@link #clientDefaultMaxConnections}): the worker pool may never be shrunk
     * below what the gate admits. Connections are served thread-per-connection with
     * only a short {@link #RUNNER_BURST_QUEUE} of slack, so every admitted
     * connection needs its own worker; if the runner were allowed to collapse below
     * the gate, bursts would overflow the worker pool and be closed with zero bytes
     * as empty responses. Flooring the runner at the gate keeps admission and
     * serving capacity in the same ballpark; the runner may still grow above the
     * gate to absorb bursts.
     *
     * @param val the desired maximum
     * @since 0.9.71+
     */
    public static void setClientRunnerMax(int val) {
        int floor = clientDefaultMaxConnections;
        clientRunnerMax = Math.max(floor, Math.min(CLIENT_RUNNER_MAX_MAX, val));
        TunnelControllerGroup g = instance;
        if (g != null) {g.rebalanceAllRunnerPools();}
    }

    /** <p>Low clamp for the Tuner-managed default client cap. */
    private static final int CLIENT_MAX_CONNECTIONS_MIN = 256;
    /** <p>High clamp for the Tuner-managed default client cap. */
    private static final int CLIENT_MAX_CONNECTIONS_MAX = 16384;

    /**
     * <p>The Tuner-managed default concurrent-connection cap for client tunnels that
     * do not configure an explicit {@value I2PTunnelClientBase#PROP_MAX_CONNECTIONS}
     * override. Kept separate from {@link #clientRunnerMax} (the shared HTTP proxy
     * executor ceiling) because that cap bounds the worker pool, whereas this cap
     * gates the accept loop from over-dispatching before a handler thread exists.
     * <p>An explicit per-tunnel override always wins over this default; the Tuner
     * can only move the floor for tunnels that leave the cap at default. Raised
     * under sustained load to defer connection shedding (which the browser reports
     * as an empty response), lowered under idle to conserve memory/FDs.
     *
     * @since 0.9.71+
     */
    private static volatile int clientDefaultMaxConnections = I2PTunnelClientBase.DEFAULT_MAX_CONNECTIONS;

    /**
     * <p>The Tuner-managed default concurrent-connection cap for unset client tunnels.
     * @return the default caps, 256 to 16384
     * @since 0.9.71+
     */
    public static int getClientDefaultMaxConnections() { return clientDefaultMaxConnections; }
    /**
     * <p>Clamp and set the Tuner-managed default concurrent-connection cap, 256 to 16384.
     * The Tuner {@code I2PTunnelClientMaxConnectionsParam} stays within this range.
     * @param val the desired default cap
     * @since 0.9.71+
     */
    public static void setClientDefaultMaxConnections(int val) {
        clientDefaultMaxConnections = Math.max(CLIENT_MAX_CONNECTIONS_MIN, Math.min(CLIENT_MAX_CONNECTIONS_MAX, val));
        TunnelControllerGroup g = instance;
        if (g != null) {g.rebalanceAllRunnerPools();}
    }

    /** <p>Socket connect timeout in ms, tuned by Tuner. */
    private static volatile int socketConnectTimeout = 10000;

    /**
     * <p>The socket connect timeout in milliseconds.
     * @return the socket connect timeout
     */
    public static int getSocketConnectTimeout() { return socketConnectTimeout; }
    /**
     * <p>Clamp and set the socket connect timeout, 5000 to 120000 ms.
     * @param val the timeout in milliseconds
     */
    public static void setSocketConnectTimeout(int val) {
        socketConnectTimeout = Math.max(5000, Math.min(120000, val));
    }

    /** <p>Rate stat intervals. */
    static final long[] RATES = {60*1000L, 10*60*1000L, 60*60*1000L};

    /**
     * <p>In I2PAppContext will instantiate if necessary and always return non-null.
     * As of 0.9.4, when in RouterContext, will return null
     * if the TCG has not yet been started by the router.
     * As of 0.9.41, that's true for Android as well.
     * <p>
     * In Android, this should be used for all calls except from LoadClientsJob,
     * as we do not want to instantiate TCG too early. Android must do null
     * checks on the return value.
     *
     * @return the shared group, or null in RouterContext before the router starts it
     * @throws IllegalArgumentException if unable to load from {@code i2ptunnel.config}
     */
    public static TunnelControllerGroup getInstance() {
        synchronized (TunnelControllerGroup.class) {
            if (instance == null && !SystemVersion.isAndroid()) {
                I2PAppContext ctx = I2PAppContext.getGlobalContext();
                if (!ctx.isRouterContext()) {
                    instance = new TunnelControllerGroup(ctx, null, null);
                    instance.startup();
                }
            } // else wait for the router to start it
            return instance;
        }
    }

    /**
     * <p>In I2PAppContext will instantiate if necessary and always return non-null.
     * When in RouterContext, will return null (except in Android)
     * if the TCG has not yet been started by the router.
     * In Android, if the old instance uses a stale context, it will replace it.
     * <p>
     * In Android, this should only be called from LoadClientsJob, as we do not
     * want to instantiate TCG too early.
     *
     * @param ctx the context the instance is built against, replacing a stale Android one
     * @return the shared group, or null in RouterContext before the router starts it
     * @throws IllegalArgumentException if unable to load from {@code i2ptunnel.config}
     * @since 0.9.41
     */
    public static TunnelControllerGroup getInstance(I2PAppContext ctx) {
        synchronized (TunnelControllerGroup.class) {
            if (instance == null) {
                if (SystemVersion.isAndroid() || !ctx.isRouterContext()) {
                    instance = new TunnelControllerGroup(ctx, null, null);
                    instance.startup();
                } // else wait for the router to start it
            } else {
                if (SystemVersion.isAndroid() && instance._context != ctx) {
                    ctx.logManager().getLog(TunnelControllerGroup.class).warn("Old context in TunnelControllerGroup");
                    instance.shutdown();
                    instance = new TunnelControllerGroup(ctx, null, null);
                 }
            }
            return instance;
        }
    }

    /**
     * <p>Instantiation only. Caller must call {@link #startup()}.
     * Config file problems will not throw exception until startup().
     *
     * @param context the context the tunnels are created in
     * @param mgr may be null
     * @param args zero or one args, which may be one config file or one config
     * directory. If not absolute will be relative to the context's config dir,
     * if empty or null, the default is {@code i2ptunnel.config} for a
     * config file and {@code i2ptunnel.config.d} for a config directory
     * @throws IllegalArgumentException if too many args
     * @since 0.9.4
     */
    public TunnelControllerGroup(I2PAppContext context, ClientAppManager mgr, String[] args) {
        _state = UNINITIALIZED;
        _context = context;
        _mgr = mgr;
        _log = _context.logManager().getLog(TunnelControllerGroup.class);
        _controllers = new ArrayList<>();
        _controllersLock = new ReentrantReadWriteLock(true);
        if (args == null || args.length <= 0) {
            _configFile = DEFAULT_CONFIG_FILE;
            _configDirectory = CONFIG_DIR;
        } else if (args.length == 1) {
            String[] answer = setupArguments(args);
            _configFile = answer[0];
            _configDirectory = answer[1];
        } else {
            throw new IllegalArgumentException("Usage: TunnelControllerGroup [filename] [configdirectory] ");
        }
        _sessions = new HashMap<>(4);
        synchronized (TunnelControllerGroup.class) {
            if (instance == null) {
                instance = this;
            } else {
                _log.logAlways(Log.WARN, "Second TunnelControllerGroup created -> Two instances now exist");
            }
        }
        _state = INITIALIZED;
    }

    /**
     * <p>Reads argument list and returns two strings that can be used to
     * instantiate _configFile and _configDirectory. After calling this
     * method, the returned Strings must be assigned to _configFile and
     * _configDirectory.
     *
     * @param args must be the args passed to TunnelControllerGroup.
     * @return an array of exactly 2 strings, where [0] is the the value for
     *         _configFile and [1] is the value for _configDirectory
     */
    private String[] setupArguments(String[] args){
        String configFile = DEFAULT_CONFIG_FILE;
        String configDirectory = CONFIG_DIR;
        File check = resolveConfig(args[0]);
        if (check.isFile()) {
            configFile = args[0];
        } else if (check.isDirectory()) {
            configDirectory = args[0];
        }
        return new String[]{configFile, configDirectory};
    }

    /**
     * <p>Resolve a config path to an absolute file under the config dir.
     *
     * @param name the config file or directory path
     * @return the resolved file
     */
    private File resolveConfig(String name) {
        File file = new File(name);
        if (!file.isAbsolute())
            file = new File(_context.getConfigDir(), name);
        return file;
    }

    /**
     * <p>Load the tunnel configs from a file, for running standalone.
     * @param args one arg, the config file, if not absolute will be relative to the context's config dir,
     * if no args, the default is {@code i2ptunnel.config}
     * @throws IllegalArgumentException if unable to load from config from file
     */
    public static void main(String[] args) {
        synchronized (TunnelControllerGroup.class) {
            if (instance != null) return; // already loaded through the web
            instance = new TunnelControllerGroup(I2PAppContext.getGlobalContext(), null, args);
            instance.startup();
        }
    }

    /**
     * <p>Retrieves the application context the group was created with.
     * @return the context this group was built against
     * @since 0.9.49
     */
    public I2PAppContext getContext() {
        return _context;
    }

    /**
     * <p>ClientApp interface.
     * @throws IllegalArgumentException if unable to load config from file
     * @since 0.9.4
     */
    public void startup() {
        File configFile = resolveConfig(_configFile);
        try {
            if (_log.shouldInfo())
                _log.info("Configuring tunnels from " + configFile);
            loadControllers(configFile);
        } catch (IllegalArgumentException iae) {
            if (DEFAULT_CONFIG_FILE.equals(configFile.getName()) && !_context.isRouterContext()) {
                // for i2ptunnel command line
                synchronized (this) {
                    _controllersLoaded = true;
                }
                _log.logAlways(Log.WARN, "Not in router context and no preconfigured tunnels");
            } else {
                throw iae;
            }
        }
        startControllers();
        if (_mgr != null)
            _mgr.register(this);
            // RouterAppManager registers its own shutdown hook
        else
            _context.addShutdownTask(new Shutdown());
    }

    /**
     * <p>ClientApp interface.
     * @return the current client app state
     * @since 0.9.4
     */
    @Override
    public ClientAppState getState() {
        return _state;
    }

    /**
     * <p>The registered name of this tunnel group, for the ClientApp interface.
     * @return the constant {@code "i2ptunnel"} under which this group is
     *         registered with the ClientApp manager, distinct from the display name
     * @since 0.9.4
     */
    @Override
    public String getName() {
        return REGISTERED_NAME;
    }

    /**
     * <p>The display name of this tunnel group, for the ClientApp interface.
     * @return the display name
     * @since 0.9.4
     */
    @Override
    public String getDisplayName() {
        return REGISTERED_NAME;
    }

    /**
     * <p>Change the client app state.
     * @param state the new state
     */
    private void changeState(ClientAppState state) {
        changeState(state, null);
    }

    /**
     * <p>Change the client app state and notify the manager.
     * @param state the new state
     * @param e cause of the change, null if there is none
     */
    private synchronized void changeState(ClientAppState state, Exception e) {
        _state = state;
        if (_mgr != null)
            _mgr.notify(this, state, null, e);
    }

    /** <p>Warning - destroys the singleton. */
    private class Shutdown implements Runnable {
        /** <p>Stops the group's controllers when the router exits. */
        private Shutdown() {}
        @Override
        public void run() {shutdown();}
    }

    /**
     * <p>ClientApp interface.
     * @since 0.9.4
     */
    public void shutdown(String[] args) {
        shutdown(true);
    }

    /**
     * <p>Warning - destroys the singleton!
     * Caller must root a new context before calling instance() or {@link #main} again.
     * Aggressively kill and null everything to reduce memory usage in the JVM
     * after stopping, and to recognize what must be reinitialized on restart (Android).
     *
     * @param waitForDelayed true to wait for shutdown-delayed tunnels, false for immediate
     * @since 0.8.8
     */
    public void shutdown(boolean waitForDelayed) {
        synchronized (this) {
            if (_state != STARTING && _state != RUNNING)
                return;
            changeState(STOPPING);
            if (_mgr != null)
                _mgr.unregister(this);
        }

        if (waitForDelayed) {
            shutdownDelayedServers();
        }

        synchronized (this) {
            unloadControllers();
            synchronized (TunnelControllerGroup.class) {
                if (instance == this)
                    instance = null;
            }
            killServerExecutor();
            killClientExecutor();
            changeState(STOPPED);
        }
    }

    /**
     * <p>Convenience method - calls shutdown(true) to wait for.
     * @since 0.9.68+
     */
    public synchronized void shutdown() {
        shutdown(true);
    }

    /**
     * <p>Begin the delayed-server phase of a graceful shutdown, with nobody waiting on
     * its completion.
     *
     * @return true if at least one server will be stopped on a timer, false if there
     *         was nothing to defer
     * @since 0.9.68+
     */
    public boolean prepareGracefulShutdown() {
        return prepareGracefulShutdown(null);
    }

    /**
     * <p>Begin the delayed-server phase of a graceful shutdown: stop the hosted server
     * tunnels on their configured delays, then run {@code onComplete} once the last of
     * them has stopped.
     * <p>
     * This returns without waiting for the servers to stop. It is called by
     * {@link net.i2p.router.Router#shutdownGracefully}, whose contract is that it
     * does not block, and the caller is the console's restart action running on a
     * web-server request thread: the servers take as long as the longest configured
     * shutdown delay, so waiting for them there hangs the restart request for minutes
     * with nothing rendered, which reads as a restart button that does nothing. The
     * deferral state the console renders its countdown from is published here,
     * synchronously, before returning, so the page shows the countdown as soon as the
     * request returns.
     * <p>
     * The point of the phase is what happens to the router meanwhile: it keeps running
     * normally - accepting transit, rebuilding its own tunnels, testing them - while
     * its servers go away one at a time at drawn times, and only then does it announce
     * that it is leaving. A shutdown that announces first puts every server's offline
     * time inside the router's own downtime, which is the correlation the delay exists
     * to break.
     *
     * @param onComplete run once, on the last timer's thread, when every delayed
     *                   server has stopped; null if nobody is waiting
     * @return true if at least one server will be stopped on a timer, false if there
     *         was nothing to defer and the caller should proceed at once
     * @since 0.9.72+
     */
    public boolean prepareGracefulShutdown(Runnable onComplete) {
        // No wait budget: the graceful path holds the router's shutdown open until
        // every server has stopped, so every draw is one the router will honour.
        return startDelayedShutdowns(getDelayedServers(), onComplete, Long.MAX_VALUE);
    }

    /**
     * <p>Check if delayed server tunnel shutdown is currently in progress.
     * @return true if shutdownDelayedServers() is currently executing
     * @since 0.9.68+
     */
    public static boolean isDelayedShutdownInProgress() {
        return delayedShutdownInProgress;
    }

    /**
     * <p>Get the maximum configured shutdown delay among all server tunnels.
     * @return maximum delay in seconds, or 0 if no servers have delays configured
     * @since 0.9.68+
     */
    public int getMaxShutdownDelay() {
        _controllersLock.readLock().lock();
        try {
            int maxDelay = 0;
            for (TunnelController controller : _controllers) {
                if (!controller.isClient() && controller.getIsRunning()) {
                    int delayMax = controller.getShutdownDelayMax();
                    if (delayMax > maxDelay) {
                        maxDelay = delayMax;
                    }
                }
            }
            return maxDelay;
        } finally {
            _controllersLock.readLock().unlock();
        }
    }

    /**
     * <p>Get the remaining time until the router begins its shutdown, as scheduled by
     * the delayed-server deferral in progress.
     * <p>Counts down the schedule the router drew, not the configured maximum: a server
     * configured 90-600s that drew 342s leaves the console counting 258s of a restart
     * that will never happen.
     *
     * @return remaining delay in seconds, or 0 if shutdown not in progress or delay has passed
     * @since 0.9.68+
     */
    public static int getRemainingShutdownDelay() {
        if (!delayedShutdownInProgress || delayedShutdownStartTime <= 0) {
            return 0;
        }
        long elapsed = (System.currentTimeMillis() - delayedShutdownStartTime) / 1000;
        long scheduled = scheduledStopSecs;
        if (scheduled <= 0) {
            // A render that beat the draws: fall back to the configured maximum rather
            // than tell the operator the restart is already due.
            TunnelControllerGroup tcg = getInstance();
            if (tcg == null) {
                return 0;
            }
            scheduled = tcg.getMaxShutdownDelay();
        }
        return remainingShutdownDelay(scheduled, elapsed);
    }

    /**
     * <p>The arithmetic of the restart countdown: how much of a scheduled stop is left
     * after some time has passed.
     * <p>Kept separate so the rule can be pinned without a running tunnel group: the
     * countdown is what the console's restart button renders, and the defect it used to
     * have was which number went in, not the subtraction.
     *
     * @param scheduledSecs seconds the deferral scheduled until the router leaves
     * @param elapsedSecs seconds since the deferral began
     * @return seconds remaining, never negative
     * @since 0.9.72+
     */
    static int remainingShutdownDelay(long scheduledSecs, long elapsedSecs) {
        return (int) Math.max(0, scheduledSecs - elapsedSecs);
    }

    /**
     * <p>Cancel a delayed server tunnel shutdown and restart any servers that were stopped.
     * This should be called when the user cancels a graceful router shutdown/restart.
     * @since 0.9.68+
     */
    public void cancelDelayedShutdown() {
        if (!delayedShutdownInProgress) {
            return;
        }
        cancelDelayedShutdown = true;
        synchronized (this) {
            for (Thread t : _delayedShutdownThreads) {
                t.interrupt();
            }
        }
    }

    /**
     * <p>Stop the delayed server tunnels and wait for them.
     * <p>This is the form the router's final shutdown path uses, where waiting for the
     * delayed tunnels is the point of the call. The graceful shutdown path does not
     * wait - it defers the whole sequence until the servers have stopped, see
     * {@link #prepareGracefulShutdown(Runnable)}.
     * <p>The wait is bounded by {@link #maxWaitMs(int)}. A timer that outlives the
     * bound is left running here, because this path is already inside a shutdown that
     * has to finish; the graceful path has no such bound, which is where honouring the
     * configured delay actually matters.
     *
     * @since 0.9.68+
     */
    private void shutdownDelayedServers() {
        List<TunnelController> delayedServers = getDelayedServers();
        if (delayedServers.isEmpty()) {
            return;
        }
        final long started = System.currentTimeMillis();
        final CountDownLatch allStopped = new CountDownLatch(delayedServers.size());
        final long waitMs = maxWaitMs(getMaxShutdownDelay());
        if (!startDelayedShutdowns(delayedServers, new Runnable() {
            public void run() {allStopped.countDown();}
        }, waitMs)) {
            return;
        }
        try {
            if (allStopped.await(waitMs, TimeUnit.MILLISECONDS)) {
                if (_log.shouldInfo())
                    _log.info("All delayed servers stopped in " +
                              ((System.currentTimeMillis() - started) / 1000) + 's');
            } else if (_log.shouldWarn()) {
                _log.warn("Ending the shutdown wait while servers are still running");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * <p>How long to wait for the delayed servers to stop before giving up on the
     * wait. The delay is what the user configured for their servers, so the wait
     * covers it in full up to the cap, plus a grace margin for a stop that started at
     * the end of the window; the cap keeps a misconfigured delay from stalling the
     * shutdown sequence that follows. Past the cap the schedule is cut to the wait by
     * {@link #clampedShutdownDelay(int, long)} and the row says so, so the cap bounds
     * the wait without abandoning a server whose timer is still sleeping.
     *
     * @param maxDelaySeconds the longest shutdown delay configured among the
     *                        servers being stopped, in seconds
     * @return the wait in ms, {@code min(maxDelaySeconds + 30, 300) * 1000}, never
     *         negative, and computed in long so an absurd configured delay cannot
     *         overflow into a negative wait
     * @since 0.9.72+
     */
    static long maxWaitMs(int maxDelaySeconds) {
        long withMargin = (long) maxDelaySeconds + 30;
        return Math.max(0, Math.min(withMargin, 300)) * 1000L;
    }

    /**
     * <p>Whether a server tunnel has a shutdown delay to honour, i.e. a range to
     * pick from. A server with no range stops at once, so it is not part of the
     * delayed shutdown and the router does not defer for it.
     *
     * @param delayMin the configured minimum delay, in seconds, negative if unset
     * @param delayMax the configured maximum delay, in seconds
     * @return true if the server stops on a timer of its own during a graceful shutdown
     * @since 0.9.72+
     */
    static boolean isDelayedServer(int delayMin, int delayMax) {
        return delayMax > delayMin && delayMin >= 0;
    }

    /**
     * <p>Collect the running server tunnels that have a shutdown delay.
     *
     * @return the delayed servers, empty if none
     */
    private List<TunnelController> getDelayedServers() {
        _controllersLock.readLock().lock();
        List<TunnelController> delayedServers;
        try {
            delayedServers = new ArrayList<>();
            for (TunnelController controller : _controllers) {
                if (!controller.isClient() && controller.getIsRunning()) {
                    int delayMin = controller.getShutdownDelayMin();
                    int delayMax = controller.getShutdownDelayMax();
                    if (isDelayedServer(delayMin, delayMax)) {
                        delayedServers.add(controller);
                    }
                }
            }
        } finally {
            _controllersLock.readLock().unlock();
        }
        return delayedServers;
    }

    /**
     * <p>Start one timer thread per delayed server, each sleeping the delay it drew
     * and then stopping its tunnel, and run {@code onAllDone} once the last timer
     * finishes - whether it stopped its server or was cancelled.
     * <p>One thread per server rather than a shared pool: a pool has to be waited on
     * with a bound, and a bound shorter than the longest configured delay abandons
     * that server with its tunnel still running, so the site goes offline when the
     * process exits - the very correlation with router downtime the delay exists to
     * remove. A thread per server needs no wait and abandons nothing.
     * <p>synchronized so a cancel racing a repeated graceful shutdown cannot see a
     * half-built thread list.
     *
     * @param delayedServers the running server tunnels to stop, as collected by
     *                       {@link #getDelayedServers()}
     * @param onAllDone run once, on the last timer's thread, when no timer is left;
     *                  null if nobody is waiting on the deferral
     * @param waitBudgetMs how long the caller will actually wait for the timers,
     *                     {@code Long.MAX_VALUE} when it waits for as long as they run
     *                     (the graceful path). A draw longer than this is cut to it: a
     *                     server scheduled past the wait is promised a schedule the
     *                     router then abandons, and its tunnel dies at process exit
     *                     instead of being stopped
     * @return true if at least one timer was started
     * @since 0.9.72+
     */
    private synchronized boolean startDelayedShutdowns(List<TunnelController> delayedServers,
                                                       Runnable onAllDone, long waitBudgetMs) {
        if (delayedServers.isEmpty()) {
            return false;
        }
        // Published before any timer starts, so a render that races the threads still
        // sees the deferral in progress and counts it down.
        delayedShutdownInProgress = true;
        delayedShutdownStartTime = System.currentTimeMillis();
        // An upper bound until the draws are made a few lines below: a render that
        // races the draws must not see a countdown of zero for a deferral it can
        // already tell is in progress.
        scheduledStopSecs = getMaxShutdownDelay();
        cancelDelayedShutdown = false;
        _delayedShutdownThreads.clear();
        _stoppedDelayedServers.clear();
        AtomicInteger pending = new AtomicInteger(delayedServers.size());
        // Draw every delay before any of them is announced: the longest draw is when
        // the router's shutdown actually begins, and that figure belongs on every row,
        // not only on the one that happens to be longest.
        List<TunnelController> servers = new ArrayList<>(delayedServers);
        int[] delays = new int[servers.size()];
        int[] drawn = new int[servers.size()];
        int restartInSecs = 0;
        for (int i = 0; i < servers.size(); i++) {
            drawn[i] = drawnShutdownDelay(servers.get(i).getShutdownDelayMin(),
                                          servers.get(i).getShutdownDelayMax(),
                                          RandomSource.getInstance());
            delays[i] = clampedShutdownDelay(drawn[i], waitBudgetMs);
            if (delays[i] > restartInSecs) {restartInSecs = delays[i];}
        }
        // Now the schedule is known, the countdown runs on it: the configured maximum
        // above is only the top of the range these draws came from.
        scheduledStopSecs = restartInSecs;
        for (int i = 0; i < servers.size(); i++) {
            final TunnelController tc = servers.get(i);
            final int delay = delays[i];
            final String name = tc.getName();
            // The plan is the finding, stated before the wait: which server stops when,
            // and when the router itself starts leaving. A draw longer than the shutdown
            // is prepared to wait used to be visible only as a timeout afterwards, and
            // only if the operator noticed it.
            tc.log(delayedStopConsoleLine(name, delay));
            if (_log.shouldInfo()) {
                _log.info(deferralLine(name, delay, restartInSecs, drawn[i]));
            }
            I2PAppThread timer = new I2PAppThread(new Runnable() {
                public void run() {
                    stopServerAfterDelay(tc, delay, pending, onAllDone);
                }
            }, "TunShutdn " + name, true);
            _delayedShutdownThreads.add(timer);
            timer.start();
        }
        return true;
    }

    /**
     * <p>The per-tunnel line the tunnel manager shows when a server's stop is scheduled.
     * <p>It says when the server stops, not that its shutdown is "delayed": the server
     * is the thing going away first, and it is the router's shutdown that waits for it.
     * The startup line this one sits beside can say "delaying" honestly, because there
     * the router stays up and only the tunnel's start is put off.
     *
     * @param name the server tunnel's name, as the tunnel manager lists it
     * @param delaySeconds seconds from now until this server is stopped
     * @return the line, no trailing ellipsis
     * @since 0.9.72+
     */
    static String delayedStopConsoleLine(String name, int delaySeconds) {
        return "‣ Stopping " + name + " in " + delaySeconds + "s";
    }

    /**
     * <p>The router-level row for one scheduled server stop, carrying both clocks the
     * operator needs: when this server goes away, and when the router begins its
     * shutdown - the longest draw of the set, which is what the restart is waiting on.
     * <p>Without the second figure a restart that defers for minutes reads as a button
     * that did nothing: the log says a server stops in 70s and never says the router is
     * still running for another 272s after that.
     *
     * @param name the server tunnel's name
     * @param delaySeconds seconds until this server is stopped
     * @param restartInSecs seconds until the router begins its shutdown, the longest
     *                      draw among the servers being stopped
     * @return the line, one arrow, the values after it
     * @since 0.9.72+
     */
    static String deferralLine(String name, int delaySeconds, int restartInSecs) {
        return deferralLine(name, delaySeconds, restartInSecs, delaySeconds);
    }

    /**
     * <p>The same row, additionally saying when the schedule was cut to fit the wait the
     * caller can offer. A server configured 90-600s and scheduled at 300s because that
     * is all the shutdown will wait is a different fact from one scheduled at 300s by
     * the draw, and the operator needs to know which of the two the router decided.
     *
     * @param name the server tunnel's name
     * @param delaySeconds seconds until this server is stopped, after any cap
     * @param restartInSecs seconds until the router begins its shutdown, the longest
     *                      scheduled stop among the servers being stopped
     * @param drawnSeconds the delay as drawn from the configured range; above
     *                     {@code delaySeconds} it says the schedule was capped
     * @return the line, one arrow, the values after it
     * @since 0.9.72+
     */
    static String deferralLine(String name, int delaySeconds, int restartInSecs,
                               int drawnSeconds) {
        StringBuilder sb = new StringBuilder(96);
        sb.append("Deferring router shutdown -> Stopping ").append(name).append(" in ")
          .append(delaySeconds).append("s * Restart begins in ").append(restartInSecs)
          .append("s");
        if (drawnSeconds > delaySeconds) {
            // The cap is a second finding, and the row is already at the house width
            // with both clocks on it, so it goes on a continuation line of its own
            // rather than past it.
            sb.append("\n* Capped from ").append(drawnSeconds)
              .append("s by the shutdown wait");
        }
        return sb.toString();
    }

    /**
     * <p>Cut a drawn delay to the window the caller will actually wait for the timers.
     * <p>The bound exists to stop a shutdown that has to finish from waiting on a delay
     * configured in hours; without the clamp, that bound silently abandons the server
     * instead. A timer still sleeping when the process exits takes the site offline at
     * exit rather than through a stop, which is the exact outcome the delay exists to
     * avoid. The graceful path passes no bound and clamps nothing.
     *
     * @param drawnSeconds the delay drawn from the server's configured range, in seconds
     * @param waitBudgetMs how long the caller will wait, ms; {@link Long#MAX_VALUE} for
     *                     an unbounded wait
     * @return the delay to schedule, never above the budget and never negative
     * @since 0.9.72+
     */
    static int clampedShutdownDelay(int drawnSeconds, long waitBudgetMs) {
        if (drawnSeconds <= 0) {
            return 0;
        }
        long capSecs = waitBudgetMs <= 0 ? 0 : waitBudgetMs / 1000L;
        return drawnSeconds <= capSecs ? drawnSeconds : (int) Math.min((long) drawnSeconds, capSecs);
    }

    /**
     * <p>The row for a server that stopped on its scheduled delay, carrying the delay it
     * was given so the row can be matched to the plan written when the deferral began.
     *
     * @param name the server tunnel's name
     * @param delaySeconds the delay it was scheduled on, in seconds
     * @return the line, one arrow, the delay after it
     * @since 0.9.72+
     */
    static String serverStoppedLine(String name, int delaySeconds) {
        return "Stopped server tunnel " + name + " -> Scheduled delay honoured (" +
               delaySeconds + "s)";
    }

    /**
     * <p>The delay one server draws from its configured range.
     * <p>Uniform over {@code [min, max)} so the offline time is not a fixed offset of
     * the restart: a fixed delay would line the server up with the router going down
     * again, which is what the range is there to avoid.
     *
     * @param delayMin the configured minimum, in seconds
     * @param delayMax the configured maximum, in seconds
     * @param random the source to draw from
     * @return the delay in seconds, at least {@code delayMin} and less than
     *         {@code delayMax}, or 0 when the range is not a range at all
     * @since 0.9.72+
     */
    static int drawnShutdownDelay(int delayMin, int delayMax, RandomSource random) {
        if (!isDelayedServer(delayMin, delayMax)) {return 0;}
        return delayMin + random.nextInt(delayMax - delayMin);
    }

    /**
     * <p>Waits out one server's drawn delay, stops it, and runs the completion hook on
     * whichever timer finishes last.
     * <p>A single {@code sleep()} for the whole window, not a one-second loop: the
     * loop could only notice a cancel by polling, and the interrupt the cancel sends
     * does the same job without a wake-up per server per second.
     *
     * @param tc the server tunnel to stop
     * @param delaySeconds how long to wait first, as drawn from the configured range
     * @param pending the timers still running, decremented when this one finishes
     * @param onAllDone run once when the last timer finishes, null if nobody waits
     * @since 0.9.72+
     */
    private void stopServerAfterDelay(TunnelController tc, int delaySeconds,
                                      AtomicInteger pending, Runnable onAllDone) {
        try {
            Thread.sleep(delaySeconds * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!cancelDelayedShutdown) {
            tc.stopTunnel();
            synchronized (_stoppedDelayedServers) {
                _stoppedDelayedServers.add(tc);
            }
            if (_log.shouldInfo())
                _log.info(serverStoppedLine(tc.getName(), delaySeconds));
        }
        if (pending.decrementAndGet() == 0) {
            finishDelayedShutdown(onAllDone);
        }
    }

    /**
     * <p>Clear the deferral state, restarting the stopped servers if the shutdown was
     * cancelled, then hand control back to whoever deferred the shutdown - the router,
     * for whom the point of the deferral was to keep the servers' offline time away
     * from its own.
     *
     * @param onAllDone the hook to run, null if nobody is waiting
     * @since 0.9.72+
     */
    private void finishDelayedShutdown(Runnable onAllDone) {
        synchronized (_stoppedDelayedServers) {
            if (cancelDelayedShutdown) {
                for (TunnelController tc : _stoppedDelayedServers) {
                    tc.startTunnelBackground();
                    if (_log.shouldInfo())
                        _log.info("Restarted " + tc.getName() + " after shutdown cancelled");
                }
            }
            _stoppedDelayedServers.clear();
        }
        synchronized (this) {
            _delayedShutdownThreads.clear();
        }
        delayedShutdownInProgress = false;
        delayedShutdownStartTime = 0;
        scheduledStopSecs = 0;
        cancelDelayedShutdown = false;
        if (onAllDone != null) {
            onAllDone.run();
        }
    }

    /**
     * <p>Detects whether a migration to split configuration files should/will/has
     * happened based on the platform and installation type. Does not tell
     * whether a migration has actually occurred.
     *
     * @return true if a migration is relevant to the platform, false if not
     * @since 0.9.42
     */
    private boolean shouldMigrate() {
        try {
            if (_context.isRouterContext() && !SystemVersion.isAndroid() &&
                !_context.getConfigDir().getCanonicalPath().equals(_context.getBaseDir().getCanonicalPath())) {
                return true;
            }
        } catch (IOException ioe) { /* ignored */ }
        return false;
    }

    /**
     * <p>Load up all of the tunnels configured in the given file.
     * Prior to 0.9.20, also started the tunnels.
     * As of 0.9.20, does not start the tunnels, you must call startup()
     * or {@link #getInstance()} instead of loadControllers().
     * <p>
     * DEPRECATED for use outside this class. Use startup() or getInstance().
     *
     * @param cfgFile the config file or directory to read the tunnel definitions from
     * @throws IllegalArgumentException if unable to load from file
     */
    public synchronized void loadControllers(File cfgFile) {
        if (_controllersLoaded)
            return;

        loadControllers(cfgFile, shouldMigrate());
    }

    /**
     * <p>Load the controllers from the config file.
     *
     * @param cfgFile the i2ptunnel config file to read
     * @param shouldMigrate migrate to, and load from, {@code i2ptunnel.config.d}
     * @throws IllegalArgumentException if unable to load from file
     * @since 0.9.42
     */
    private synchronized void loadControllers(File cfgFile, boolean shouldMigrate) {
        if (_log.shouldInfo())
            _log.info("Getting controllers from config file " + cfgFile);
        File dir = new SecureDirectory(_context.getConfigDir(), CONFIG_DIR);
        List<Properties> props = null;
        if (cfgFile.exists()) {
            try {
                props = loadConfig(cfgFile);
                if (shouldMigrate && !dir.exists()) {
                    boolean ok = migrate(props, cfgFile, dir);
                    if (!ok) {
                        shouldMigrate = false;
                    } else {
                        _log.logAlways(Log.WARN, "Migrated tunnel configurations to " + dir + " from " + cfgFile);
                    }
                } else {
                    _log.logAlways(Log.WARN, "Not migrating tunnel configurations");
                }
            } catch (IOException ioe) {
                if (_log.shouldError())
                    _log.error("Unable to load the controllers from " + cfgFile.getAbsolutePath());
                throw new IllegalArgumentException("Unable to load the controllers from " + cfgFile, ioe);
            }
        } else if (!shouldMigrate) {
                throw new IllegalArgumentException("Unable to load the controllers from " + cfgFile);
        }
        _controllersLock.writeLock().lock();
        try {
            if (shouldMigrate && dir.isDirectory()) {
                List<File> fileList = listFiles();
                for (File f : fileList) {
                    try {
                        props = loadConfig(f);
                        if (!props.isEmpty()) {
                            for (Properties cfg : props) {
                                String type = cfg.getProperty("type");
                                if (type == null)
                                    continue;
                                TunnelController controller = new TunnelController(cfg, "");
                                _controllers.add(controller);
                            }
                            if (_log.shouldInfo()) {
                                _log.info("Loaded application config from " + f.toString());
                            }
                        } else {
                            if (_log.shouldError())
                                _log.error("Error loading the client app properties from " + f);
                        }
                    } catch (IOException ioe) {
                        if (_log.shouldError())
                            _log.error("Error loading the client app properties from " + f + ' '+ ioe);
                    }
                }
            } else if (props != null) {
                // use what we got from i2ptunnel.config
                for (Properties cfg : props) {
                    String type = cfg.getProperty("type");
                    if (type == null)
                        continue;
                    TunnelController controller = new TunnelController(cfg, "");
                    _controllers.add(controller);
                }
            }
        } finally {
            _controllersLock.writeLock().unlock();
        }

        _controllersLoaded = true;
        int i = _controllers.size();
        if (i > 0) {
            if (_log.shouldInfo())
                _log.info(i + " controllers loaded from " + cfgFile);
        } else {
            _log.logAlways(Log.WARN, "No i2ptunnel configurations found in " + cfgFile + " or " + dir);
        }
    }

    /**
     * <p>Copies old tunnel configs into the new format.
     *
     * @param tunnels the tunnel configs to migrate
     * @param from the directory of the old configs
     * @param dir the directory to write the new configs to
     * @return true if any config was migrated
     */
    private boolean migrate(List<Properties> tunnels, File from, File dir) {
        if (!dir.isDirectory() && !dir.mkdirs())
            return false;
        boolean ok = true;
        int i = 0;
        for (Properties props : tunnels) {
            String tname = props.getProperty("name");
            if (tname == null)
                tname = "tunnel";
            else
                tname = sanitize(tname);
            String name = i + "-" + tname + "-i2ptunnel.config";
            if (i < 10)
                name = '0' + name;
            File f = new File(dir, name);
            props.setProperty(TunnelController.PROP_CONFIG_FILE, f.getAbsolutePath());
            try {
                DataHelper.storeProps(props, f);
            } catch (IOException ioe) {
                if (_log.shouldError())
                    _log.error("Error migrating the i2ptunnel configuration to " + f, ioe);
                ok = false;
            }
            i++;
        }
        if (ok && !FileUtil.rename(from, new File(from.getAbsolutePath() + ".bak"))) {
            if (!from.delete() && _log.shouldWarn())
                _log.warn("Error migrating i2ptunnel config: unable to remove " + from);
        }
        return ok;
    }

    /**
     * <p>Start all of the tunnels. Must call {@link #loadControllers(File)} first.
     * @since 0.9.20
     */
    private synchronized void startControllers() {
        changeState(STARTING);
        I2PAppThread startupThread = new I2PAppThread(new StartControllers(), "StartTuns");
        startupThread.start();
        changeState(RUNNING);
    }

    /** <p>Start all configured tunnels. */
    private class StartControllers implements Runnable {
        /** <p>Starts the tunnels the group is configured for. */
        private StartControllers() {}
        @Override
        public void run() {
            // Snapshot the controllers under the list lock, then iterate with no
            // group or list monitor held. Holding TunnelControllerGroup.this
            // across the whole walk serialized every controller monitor and
            // thread-spawn behind the group lock — a latent AB-BA against any
            // controller-side path that reaches a group-synchronized method.
            List<TunnelController> snapshot;
            _controllersLock.readLock().lock();
            try {
                snapshot = new ArrayList<>(_controllers);
            } finally {
                _controllersLock.readLock().unlock();
            }
            if (snapshot.isEmpty()) {
                _log.logAlways(Log.WARN, "No configured tunnels to start");
                return;
            }
    for (TunnelController controller : snapshot) {
                if (!controller.getStartOnLoad())
                    continue;
                if (!controller.isClient()) {
                    int delayMin = controller.getStartupDelayMin();
                    int delayMax = controller.getStartupDelayMax();
                    if (delayMax > delayMin && delayMin >= 0) {
                        int delay = delayMin + RandomSource.getInstance().nextInt(Math.max(1, delayMax - delayMin));
                        String name = controller.getName();
                        String type = controller.getType();
                        String host = controller.getTargetHost();
                        String port = controller.getTargetPort();
                        String typeDesc;
                        if ("httpserver".equals(type)) {
                            typeDesc = "HTTP Server";
                        } else if ("ircserver".equals(type)) {
                            typeDesc = "IRC Server";
                        } else if ("httpbidirserver".equals(type)) {
                            typeDesc = "Bidirectional HTTP Server";
                        } else if ("streamrserver".equals(type)) {
                            typeDesc = "Streamr Server";
                        } else {
                            typeDesc = "Server";
                        }
                        controller.changeState(TunnelController.TunnelState.DELAYED_START_PENDING);
                        controller.setStartupDelayEndTime(delay * 1000L);
                        final String msg = "‣ Delaying startup of " + name + " [" + typeDesc + " on " + host + ":" + port + "] for " + delay + "s...";
                        final TunnelController tc = controller;
                        new I2PAppThread(new Runnable() {
                            public void run() {
                                tc.log(msg);
                                try {
                                    Thread.sleep((long) delay * 1000);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    tc.log("‣ Startup cancelled for " + name);
                                    return;
                                }
                                synchronized(tc) {
                                    if (tc.getState() != TunnelController.TunnelState.DELAYED_START_PENDING) {
                                        return;
                                    }
                                }
                                tc.log("‣ Starting " + name);
                                tc.startTunnelBackground();
                            }
                        }, "Tunnel startup delay for " + name).start();
                        continue;
                    }
                }
                controller.startTunnelBackground();
            }
        }
    }

    /**
     * <p>Stop all tunnels, reload config, and restart those configured to do so.
     * WARNING - Does NOT simply reload the configuration!!! This is probably not what you want.
     * This does not return or clear the controller messages.
     *
     * @throws IllegalArgumentException if unable to reload config file
     */
    public synchronized void reloadControllers() {
        unloadControllers();
        File cfgFile = resolveConfig(_configFile);
        loadControllers(cfgFile);
        startControllers();
    }

    /**
     * <p>
     * Stop and remove reference to all known tunnels (but don't delete any config file or do other silly things).
     */
    public synchronized void unloadControllers() {
        if (!_controllersLoaded)
            return;

        _controllersLock.writeLock().lock();
        try {
            destroyAllControllers();
            _controllers.clear();
        } finally {
            _controllersLock.writeLock().unlock();
        }

        _controllersLoaded = false;
        if (_log.shouldInfo())
            _log.info("All controllers stopped and unloaded");
    }

    /**
     * <p>
     * Add the given tunnel to the set of known controllers (but don't add it to a config file or start
     * it or anything).
     *
     * @param controller the tunnel to add to the known set
     */
    public synchronized void addController(TunnelController controller) {
        _controllersLock.writeLock().lock();
        try {
            _controllers.add(controller);
        } finally {
            _controllersLock.writeLock().unlock();
        }
    }

    /**
     * <p>Stop and remove the given tunnel.
     * Side effect - clears all messages the controller.
     * Does NOT delete the configuration - must call {@link #saveConfig()} or removeConfig() also.
     *
     * @param controller the tunnel to stop and drop, where null yields an empty message list
     * @return list of messages from the controller as it is stopped
     */
    public synchronized List<String> removeController(TunnelController controller) {
        if (controller == null) return new ArrayList<>();
        controller.stopTunnel();
        List<String> msgs = controller.clearMessages();
        _controllersLock.writeLock().lock();
        try {
            _controllers.remove(controller);
        } finally {
            _controllersLock.writeLock().unlock();
        }
        msgs.add("Tunnel " + controller.getName() + " removed");
        return msgs;
    }

    /**
     * <p>Stop all tunnels. May be restarted.
     * Side effect - clears all messages from all controllers.
     *
     * @return list of messages the tunnels generate when stopped
     */
    public synchronized List<String> stopAllControllers() {
        List<String> msgs = new ArrayList<>();
        _controllersLock.readLock().lock();
        try {
            for (TunnelController controller : _controllers) {
                controller.stopTunnel();
                msgs.addAll(controller.clearMessages());
            }
            if (_log.shouldInfo())
                _log.info(_controllers.size() + " controllers stopped");
        } finally {
            _controllersLock.readLock().unlock();
        }
        return msgs;
    }

    /**
     * <p>Stop all tunnels. They may not be restarted, you must reload.
     * Caller must synch. Caller must clear controller list.
     *
     * @since 0.9.17
     */
    private void destroyAllControllers() {
        for (TunnelController controller : _controllers) {
            controller.destroyTunnel();
        }
        if (_log.shouldInfo())
            _log.info(_controllers.size() + " controllers stopped");
    }

    /**
     * <p>Start all tunnels.
     * Side effect - clears all messages from all controllers.
     *
     * @return list of messages the tunnels generate when started
     */
    public synchronized List<String> startAllControllers() {
        List<String> msgs = new ArrayList<>();
        _controllersLock.readLock().lock();
        try {
            for (TunnelController controller : _controllers) {
                controller.startTunnelBackground();
                msgs.addAll(controller.clearMessages());
            }

            if (_log.shouldInfo())
                _log.info(_controllers.size() + " controllers started");
        } finally {
            _controllersLock.readLock().unlock();
        }
        return msgs;
    }

    /**
     * <p>Which tunnels a bulk restart pass covers: every running tunnel.
     *
     * @see #isRestartable(TunnelController, int)
     * @since 0.9.72+
     */
    public static final int RESTART_ALL = 0;
    /**
     * <p>Which tunnels a bulk restart pass covers: the running client tunnels only.
     *
     * @since 0.9.72+
     */
    public static final int RESTART_CLIENTS = 1;
    /**
     * <p>Which tunnels a bulk restart pass covers: the running server tunnels only.
     *
     * @since 0.9.72+
     */
    public static final int RESTART_SERVERS = 2;

    /**
     * <p>Whether a tunnel takes part in a bulk restart pass. Only a running tunnel
     * is restarted - one the operator stopped stays stopped, or the pass would
     * undo a deliberate stop. The client and server scopes do not overlap, so
     * half of a busy router can be restarted without dropping the other half.
     *
     * @param controller the tunnel to consider, null to skip
     * @param scope one of {@link #RESTART_ALL}, {@link #RESTART_CLIENTS} or
     *              {@link #RESTART_SERVERS}
     * @return true if the tunnel is running and in scope for the pass
     * @since 0.9.72+
     */
    public static boolean isRestartable(TunnelController controller, int scope) {
        if (controller == null || !controller.getIsRunning()) {return false;}
        switch (scope) {
            case RESTART_CLIENTS: return controller.isClient();
            case RESTART_SERVERS: return !controller.isClient();
            default: return true;
        }
    }

    /**
     * <p>Restart all tunnels.
     * Side effect - clears all messages from all controllers.
     * <p>
     * The stops happen here, the starts on one background thread after the usual
     * restart delay, so the caller is not held for a serial restart of every
     * tunnel. This method is synchronized on the group, so a stall in it also
     * blocks addController(), saveConfig(), reloadControllers() and
     * unloadControllers() behind it. Each start carries the generation its own
     * stop produced, so a stopAllControllers(), unloadControllers() or a second
     * restart committed while the starts are pending cancels them.
     *
     * @return list of messages the tunnels generate as they stop
     */
    public synchronized List<String> restartAllControllers() {
        List<String> msgs = new ArrayList<>();
        List<TunnelController> controllers;
        long[] generations;
        _controllersLock.readLock().lock();
        try {
            controllers = new ArrayList<>(_controllers);
            int size = controllers.size();
            generations = new long[size];
            for (int i = 0; i < size; i++) {
                TunnelController controller = controllers.get(i);
                controller.stopTunnel();
                generations[i] = controller.getLifecycleGeneration();
            }
            for (TunnelController controller : controllers) {
                msgs.addAll(controller.clearMessages());
            }
            if (_log.shouldInfo())
                _log.info(_controllers.size() + " controllers restarted");
        } finally {
            _controllersLock.readLock().unlock();
        }
        new I2PAppThread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(TunnelController.RESTART_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                int size = controllers.size();
                for (int i = 0; i < size; i++) {
                    controllers.get(i).startTunnelBackground(generations[i]);
                }
            }
        }, "Tunnel restart").start();
        return msgs;
    }

    /**
     * <p>Fetch and clear all outstanding messages from any of the known tunnels.
     *
     * @return list of messages the tunnels have generated
     */
    public List<String> clearAllMessages() {
        List<String> msgs = new ArrayList<>();
        _controllersLock.readLock().lock();
        try {
            for (TunnelController controller : _controllers) {
                msgs.addAll(controller.clearMessages());
            }
        } finally {
            _controllersLock.readLock().unlock();
        }
        return msgs;
    }

    /**
     * <p>Save the configuration of all known tunnels to the given file.
     * Side effect: for split config, sets "confFile" property to absolute path.
     *
     * @param cfgFile the file to write all tunnel configs to
     * @throws IOException if the file cannot be created or written
     * @since 0.9.42
     */
    private synchronized void saveConfig(File cfgFile) throws IOException {
        File parent = cfgFile.getParentFile();
        if (parent != null && !parent.exists())
            parent.mkdirs();
        Properties map = new OrderedProperties();
        _controllersLock.readLock().lock();
        try {
            int i = 0;
            for (TunnelController controller : _controllers) {
                Properties cur = controller.getConfig(PREFIX + i + ".");
                map.putAll(cur);
                i++;
            }
            map.setProperty(TunnelController.PROP_CONFIG_FILE, cfgFile.getAbsolutePath());
        } finally {
            _controllersLock.readLock().unlock();
        }
        DataHelper.storeProps(map, cfgFile);
    }

    /**
     * <p>Save the configuration of all known tunnels to the default config
     * file.
     *
     * @throws IOException if the configuration file cannot be written
     * @deprecated use saveConfig(TunnelController) or removeConfig(TunnelController)
     */
    @Deprecated
    public void saveConfig() throws IOException {
        _controllersLock.readLock().lock();
        if (shouldMigrate()) {
            try {
                for (TunnelController controller : _controllers) {
                    saveConfig(controller);
                }
            } finally {
                _controllersLock.readLock().unlock();
            }
        } else {
            try {
                File cfgFile = resolveConfig(_configFile);
                saveConfig(cfgFile);
            } finally {
                _controllersLock.readLock().unlock();
            }
        }
    }

    /**
     * <p>Save the configuration of this tunnel only, may be new.
     * Side effect: for split config, sets "confFile" property to absolute path.
     *
     * @param tc the controller whose configuration is saved
     * @throws IOException if the config file cannot be written
     * @since 0.9.42
     */
    public synchronized void saveConfig(TunnelController tc) throws IOException {
        if (!shouldMigrate()){
            saveConfig();
            return;
        }
        if (_log.shouldInfo())
            _log.info("Saving tunnel configuration for " + tc);
        Properties inputController = new OrderedProperties();
        inputController.putAll(tc.getConfig(""));
        File cfgFile = assureConfigFile(tc);
        inputController.setProperty(TunnelController.PROP_CONFIG_FILE, cfgFile.getAbsolutePath());
        DataHelper.storeProps(inputController, cfgFile);
        tc.setConfig(inputController, "");
    }

    /**
     * <p>Remove the configuration of this tunnel only.
     *
     * @param tc the controller whose config file is renamed to a .bak and deleted
     * @throws IOException if the config file cannot be renamed
     * @since 0.9.42
     */
    public synchronized void removeConfig(TunnelController tc) throws IOException {
        File cfgFile = assureConfigFile(tc);
        if (!FileUtil.rename(cfgFile, new File(cfgFile.getAbsolutePath() + ".bak")) &&
            !cfgFile.delete() && _log.shouldWarn())
            _log.warn("Could not delete config file " + cfgFile);
        if (!shouldMigrate())
            saveConfig();
    }

    /** <p>From i2psnark Storage.java. */
    private static final char[] ILLEGAL = new char[] {
        '<', '>', ':', '"', '/', '\\', '|', '?', '*',
        0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
        16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31,
        0x7f,
        0x80, 0x81, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
        0x88, 0x89, 0x8a, 0x8b, 0x8c, 0x8d, 0x8e, 0x8f,
        0x90, 0x91, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97,
        0x98, 0x99, 0x9a, 0x9b, 0x9c, 0x9d, 0x9e, 0x9f,
        // unicode newlines
        0x2028, 0x2029
    };

    /**
     * <p>Replace problematic characters in file name.
     *
     * @param rv the proposed file name, replaced characters become '_'
     * @return the name with every illegal character replaced by '_'
     * @since 0.9.42
     */
    private static String sanitize(String rv) {
        for (int i = 0; i < ILLEGAL.length; i++) {
            if (rv.indexOf(ILLEGAL[i]) >= 0)
                rv = rv.replace(ILLEGAL[i], '_');
        }
        return rv;
    }

    /**
     * <p>Return the config File associated with a TunnelController or a default
     * File based on the tunnel name.
     *
     * @param tc the controller whose config file is wanted
     * @return the File ready for use
     * @since 0.9.42
     */
    private synchronized File assureConfigFile(TunnelController tc) {
        File file = tc.getConfigFile();
        if (file != null)
            return file;
        Properties inputController = tc.getConfig("");
        String fileName = inputController.getProperty("name");
        if (fileName == null)
            fileName = "New Tunnel";
        else
            fileName = sanitize(fileName);
        String configFileName = _controllers.size() + "-" + fileName + "-i2ptunnel.config";
        if (_controllers.size() < 10)
            configFileName = '0' + configFileName;
        File folder = resolveConfig(_configDirectory);
        file = new File(folder, configFileName);
        tc.setConfigFile(file);
        return file;
    }

    /**
     * <p>List all the config files in the config directory, or the monolithic
     * config file, if they exist.
     *
     * @return non-null list of files, sorted
     * @since 0.9.42
     */
    private List<File> listFiles() {
        File folder = resolveConfig(_configDirectory);
        if (_log.shouldInfo())
            _log.info("Seeking controller configs in " + folder.toString());
        File[] listOfFiles = folder.listFiles(new FileSuffixFilter(".config"));
        List<File> files = new ArrayList<>();
        if (listOfFiles != null && listOfFiles.length > 0){
            for (File afile : listOfFiles) {
                files.add(afile);
                if (_log.shouldInfo())
                    _log.info("Found controller config " + afile.toString());
            }
            Collections.sort(files);
        } else {
            File cfgFile = resolveConfig(_configFile);
            files.add(cfgFile);
        }
        return files;
    }

    /**
     * <p>Load up the config data from either type of config file automatically.
     * Side effect: for split config, sets "confFile" property to absolute path.
     *
     * @param cfgFile the monolithic or split config file to read
     * @return non-null, properties loaded, one for each tunnel
     * @throws IOException if unable to load from file
     * @since 0.9.42
     */
    private synchronized List<Properties> loadConfig(File cfgFile) throws IOException {
        Properties config = new Properties();
        DataHelper.loadProps(config, cfgFile);
        for (String key : config.stringPropertyNames()) {
            if (key.startsWith(PREFIX)) {
                if (_log.shouldDebug())
                    _log.debug("Found monolithic config file " + cfgFile);
                return splitMonolithicConfig(config);
            } else {
                if (_log.shouldDebug())
                    _log.debug("Found split config file " + cfgFile);
                List<Properties> rv = new ArrayList<>(1);
                config.setProperty(TunnelController.PROP_CONFIG_FILE, cfgFile.getAbsolutePath());
                rv.add(config);
                return rv;
            }
        }
        throw new IOException("No config found in " + cfgFile);
    }

    /**
     * <p>Split up the config data loaded from a single file, this is the old version for the
     * numbered config file, into properties one for each tunnel.
     *
     * @param config the monolithic properties with numbered tunnel key prefixes
     * @return non-null, properties loaded, one for each tunnel
     * @since 0.9.42
     */
    private List<Properties> splitMonolithicConfig(Properties config) {
        List<Properties> rv = new ArrayList<>();
        int i = 0;
        while (true) {
            String prefix = PREFIX + i + ".";
            Properties p = new OrderedProperties();
            for (Map.Entry<Object, Object> e : config.entrySet()) {
                String key = (String) e.getKey();
                if (key.startsWith(prefix)) {
                    key = key.substring(prefix.length());
                    String val = (String) e.getValue();
                    p.setProperty(key, val);
                }
            }
            if (p.isEmpty())
                break;
            rv.add(p);
            i++;
        }
        return rv;
    }

    /**
     * <p>Retrieve a list of tunnels known.
     * <p>
     * Side effect: if the tunnels have not been loaded from config yet, they
     * will be.
     *
     * @return list of TunnelController objects
     * @throws IllegalArgumentException if unable to load config from file
     */
    public List<TunnelController> getControllers() {
        List<TunnelController> rv = new ArrayList<>();
        File cfgFile = resolveConfig(_configFile);
        rv.addAll(getControllers(cfgFile));
        return rv;
     }

    /**
     * <p>Retrieve a list of tunnels known.
     * <p>
     * Side effect: if the tunnels have not been loaded from config yet, they
     * will be.
     *
     * @param cfgFile the config file to load from if not loaded yet
     * @return list of TunnelController objects
     * @throws IllegalArgumentException if unable to load config from file
     * @since 0.9.42
     */
    private List<TunnelController> getControllers(File cfgFile) {
        synchronized (this) {
            if (!_controllersLoaded)
                loadControllers(cfgFile);
        }

        _controllersLock.readLock().lock();
        try {
            return new ArrayList<>(_controllers);
        } finally {
            _controllersLock.readLock().unlock();
        }
    }

    /**
     * <p>Note the fact that the controller is using the session so that
     * it isn't destroyed prematurely.
     *
     * @param controller the controller claiming a reference to the session
     * @param session the session being claimed
     */
    void acquire(TunnelController controller, I2PSession session) {
        synchronized (_sessions) {
            Set<TunnelController> owners = _sessions.get(session);
            if (owners == null) {
                owners = new HashSet<>(2);
                _sessions.put(session, owners);
            }
            owners.add(controller);
        }
        if (_log.shouldInfo())
            _log.info("Controller claimed a client session"
                      + "\n* Session: " + session
                      + "\n* Controller: " + controller);

    }

    /**
     * <p>Note the fact that the controller is no longer using the session, and if
     * no other controllers are using it, destroy the session.
     *
     * @param controller the controller giving up its reference to the session
     * @param session the session being released
     */
    void release(TunnelController controller, I2PSession session) {
        boolean shouldClose = false;
        synchronized (_sessions) {
            Set<TunnelController> owners = _sessions.get(session);
            if (owners != null) {
                owners.remove(controller);
                if (owners.isEmpty()) {
                    if (_log.shouldInfo())
                        _log.info("Controller released a client session -> Last owner gone, destroying it"
                                  + "\n* Session: " + session
                                  + "\n* Controller: " + controller);
                    shouldClose = true;
                    _sessions.remove(session);
                } else {
                    if (_log.shouldInfo())
                        _log.info("Controller released a client session -> Other owners still hold it"
                                  + "\n* Owners: " + owners.size()
                                  + "\n* Session: " + session
                                  + "\n* Controller: " + controller);
                    shouldClose = false;
                }
            } else {
                if (_log.shouldWarn())
                    _log.warn("Controller released a client session -> No owners were recorded, destroying it"
                              + "\n* Session: " + session
                              + "\n* Controller: " + controller);
                shouldClose = true;
            }
        }
        if (shouldClose) {
            try {
                session.destroySession();
                if (_log.shouldInfo())
                    _log.info("Client session destroyed"
                              + "\n* Session: " + session);
            } catch (I2PSessionException ise) {
                if (_log.shouldError())
                    _log.error("Error closing the client session", ise);
            }
        }
    }

    /**
     * <p>The executor pool for client tunnel tasks.
     * <p>Read path is lock-free in steady state ({@link #_executor} is
     * volatile): the common case is a null-and-no-change return with no
     * synchronized acquisition, so per-request callers
     * ({@code I2PTunnelHTTPClientRunner}) are not serialized on the global
     * {@link #_executorLock} and the Tuner load sample is not written inside a
     * monitor. Create/resize races resolve under the lock with a double-check.
     *
     * @return non-null
     * @since 0.9.8 Moved from {@link I2PTunnelClientBase} in 0.9.18
     */
    ThreadPoolExecutor getClientExecutor() {
        ThreadPoolExecutor ex = _executor;
        if (ex == null) {
            synchronized (_executorLock) {
                ex = _executor;
                if (ex == null) {
                    ex = new CustomThreadPoolExecutor();
                    _executor = ex;
                    I2PAppContext ctx = _context;
                    if (ctx != null) {
                        ctx.statManager().createRequiredRateStat("i2ptunnel.clientRunner.activeThreads", "Client runner active threads", "I2PTunnel", RATES);
                    }
                }
            }
        } else if (ex.getMaximumPoolSize() != clientRunnerMax) {
            // Tuner changed the ceiling; resize under the lock (kill/other resizes
            // take the same lock) so the max pool size is updated exactly once.
            synchronized (_executorLock) {
                if (ex.getMaximumPoolSize() != clientRunnerMax && !ex.isShutdown()) {
                    ex.setMaximumPoolSize(clientRunnerMax);
                }
            }
        }
        // Sample the real load for Tuner feedback. This is the *observed* active-thread
        // count, not the configured cap - the old poolSize stat was written by the very
        // resize it fed back into, producing a self-fulfilling ramp to the ceiling.
        // Sampled outside any monitor so the per-request hot path never writes a
        // RateStat under the global lock.
        I2PAppContext ctx = _context;
        if (ctx != null) {
            ctx.statManager().addRateData("i2ptunnel.clientRunner.activeThreads", ex.getActiveCount());
        }
        return ex;
    }

    /**
     * <p>Get (creating and sizing on first use) the private handler pool for a
     * server tunnel. All pools are sized together so their sum never exceeds
     * the Tuner-managed global budget while each pool respects its per-tunnel
     * ceiling. Registration records the tunnel's explicit {@code
     * i2ptunnel.server.threads} cap (or -1 to follow the Tuner-managed
     * default), rebalancing every live pool to make room for the newcomer.
     * <p>Tasks are short-lived (µs-scale), so core threads handle bursts via a
     * bounded queue. Overflow throws {@link java.util.concurrent.RejectedExecutionException}
     * (AbortPolicy) rather than running the handler inline on the accept thread,
     * so the accept loop can never be pinned by a write-blocked handler, and the
     * rejection is per-port: only the saturated tunnel's own connections are
     * dropped.
     *
     * @param server the server tunnel requesting a pool; never null
     * @param threadOverride the per-tunnel thread cap (&gt;=2), or -1 for default
     * @return non-null, the server's private executor
     * @since 0.9.71+
     */
    ThreadPoolExecutor getServerExecutor(I2PTunnelServer server, int threadOverride) {
        int override = normalizeThreadOverride(threadOverride);
        synchronized (_serverExecutorLock) {
            ServerHandler h = _serverHandlers.get(server);
            if (h == null) {
                ensureServerHandlerStats();
                h = new ServerHandler(override);
                _serverHandlers.put(server, h);
            } else {
                h.override = override;
            }
            rebalanceServerExecutors();
            return h.executor;
        }
    }

    /**
     * <p>Recompute and apply a server tunnel's per-tunnel thread cap after a live
     * config change ({@code optionsUpdated}), resizing the private pool when the
     * override differs from what was registered.
     *
     * @param server the running server tunnel; ignored if not registered
     * @param threadOverride the new per-tunnel thread cap (&gt;=2), or -1 for default
     * @since 0.9.71+
     */
    void refreshServerThreadOverride(I2PTunnelServer server, int threadOverride) {
        int override = normalizeThreadOverride(threadOverride);
        synchronized (_serverExecutorLock) {
            ServerHandler h = _serverHandlers.get(server);
            if (h == null || h.override == override) {return;}
            h.override = override;
            rebalanceServerExecutors();
        }
    }

    /**
     * <p>Deregister a stopped server tunnel: shut down its private pool (queued
     * tasks drain, then the worker threads exit) and redistribute its share of
     * the global budget to the remaining tunnels.
     *
     * @param server the stopped server tunnel
     * @since 0.9.71+
     */
    void serverStopped(I2PTunnelServer server) {
        synchronized (_serverExecutorLock) {
            ServerHandler h = _serverHandlers.remove(server);
            if (h != null) {
                ThreadPoolExecutor ex = h.executor;
                if (ex != null) {ex.shutdown();}
                rebalanceServerExecutors();
            }
        }
        runnerStopped(server);
    }

    /**
     * <p>Get (creating and sizing on first use) the private runner pool for a
     * server tunnel's connection handlers (HTTP runner, CompressedRequestor,
     * IRC/DCC). Split from the client runner budget so inbound server load
     * cannot starve client tunnels and vice versa. Each pool is a share of
     * the global clientRunnerMax budget.
     *
     * @param server the server tunnel requesting a pool; never null
     * @param ceiling per-tunnel max-connections ceiling (&gt;0), or &lt;=0 for the default
     * @return non-null, the server's private runner executor
     * @since 0.9.71+
     */
    ThreadPoolExecutor getServerRunnerExecutor(I2PTunnelServer server, int ceiling) {
        // Store 0 for "no explicit per-tunnel cap" rather than resolving it here.
        // Resolving it snapshots the Tuner-managed default as it stands when this
        // tunnel starts: rebalanceRunnerPools() then divides the frozen number
        // forever, so raising the tuner default (or the memory ceiling) leaves the
        // budget unspent and the pool at its startup size. Storing 0 keeps the
        // derivation live at every rebalance.
        return getRunnerExecutor(server, ceiling > 0 ? ceiling : 0);
    }

    /**
     * <p>Get (creating and sizing on first use) the private runner pool for a
     * client tunnel. Ceiling is the tunnel's effective maxConnections so a
     * flood on one dest cannot consume runners other tunnels need.
     *
     * @param tunnel the client tunnel requesting a pool; may be null (falls back to the global executor)
     * @param ceiling per-tunnel max-connections ceiling (&gt;0), or &lt;=0 for the default
     * @return non-null, the tunnel's private runner executor (or the global fallback)
     * @since 0.9.71+
     */
    ThreadPoolExecutor getClientRunnerExecutor(I2PTunnel tunnel, int ceiling) {
        if (tunnel == null) {return getClientExecutor();}
        // Store 0 for "follow the default" rather than resolving it here, for the
        // same reason as getServerRunnerExecutor: resolving freezes the
        // Tuner-managed default as it stands when this tunnel starts.
        return getRunnerExecutor(tunnel, ceiling > 0 ? ceiling : 0);
    }

    /**
     * <p>Sample a runner pool's live active-thread count into the Tuner primary
     * stat {@code i2ptunnel.clientRunner.activeThreads}. Per-tunnel pools never
     * go through {@link #getClientExecutor}, so without this the Tuner only
     * sees the unused shared fallback and cannot grow the budget under load.
     * Safe to call from the accept hot path; no locks.
     *
     * @param ex the pool to sample; ignored if null or shut down
     * @since 0.9.71+
     */
    static void sampleRunnerActiveThreads(ThreadPoolExecutor ex) {
        if (ex == null || ex.isShutdown()) {return;}
        TunnelControllerGroup g = instance;
        I2PAppContext ctx = g != null ? g._context : null;
        if (ctx == null) {return;}
        ctx.statManager().createRequiredRateStat("i2ptunnel.clientRunner.activeThreads",
                "Client runner active threads", "I2PTunnel", RATES);
        ctx.statManager().addRateData("i2ptunnel.clientRunner.activeThreads", ex.getActiveCount());
    }

    /**
     * <p>Deregister a stopped tunnel's runner pool: shut it down (queued burst
     * tasks drain, then workers exit) and redistribute its share of the
     * global budget to the remaining tunnels.
     *
     * @param key the stopped tunnel identity (I2PTunnel or I2PTunnelServer)
     * @since 0.9.71+
     */
    void runnerStopped(Object key) {
        if (key == null) {return;}
        synchronized (_runnerPoolLock) {
            RunnerHandler h = _runnerPools.remove(key);
            if (h == null) {return;}
            ThreadPoolExecutor ex = h.executor;
            if (ex != null) {ex.shutdown();}
            rebalanceRunnerPools();
        }
    }

    /**
     * <p>Shared create-or-get for a per-tunnel runner pool. Must run under
     * {@link #_runnerPoolLock}. Rebalances every live pool so the sum of
     * maxima never exceeds {@link #clientRunnerMax}.
     *
     * @param key tunnel identity; never null
     * @param ceiling this tunnel's per-tunnel max-connections ceiling
     * @return non-null executor
     */
    private ThreadPoolExecutor getRunnerExecutor(Object key, int ceiling) {
        ThreadPoolExecutor ex;
        synchronized (_runnerPoolLock) {
            RunnerHandler h = _runnerPools.get(key);
            if (h == null) {
                h = new RunnerHandler(ceiling);
                _runnerPools.put(key, h);
            } else {
                h.ceiling = ceiling;
            }
            rebalanceRunnerPools();
            ex = h.executor;
        }
        // Sample outside the monitor (same rule as getClientExecutor) so the
        // Tuner primary stat sees real per-tunnel load, not only the shared
        // fallback pool. Creation/resizing is rare; the accept path samples
        // via manageConnection for steady-state feedback.
        sampleRunnerActiveThreads(ex);
        return ex;
    }

    /**
     * <p>Rebalance every live runner pool from the global clientRunnerMax budget
     * and each tunnel's ceiling. Must run under {@link #_runnerPoolLock}.
     * The global budget is a cap on the sum of maxima, so reducing one
     * tunnel's share or removing a tunnel frees budget for the rest.
     * @since 0.9.71+
     */
    private void rebalanceRunnerPools() {
        int n = _runnerPools.size();
        if (n == 0) {return;}
        ensureRunnerPoolStats();
        int budget = clientRunnerMax;
        int[] desired = new int[n];
        int idx = 0;
        for (RunnerHandler h : _runnerPools.values()) {
            // Read now, not the stored number: a tunnel that started while the
            // Tuner default was low must still take the default's current value,
            // otherwise raising the budget leaves it unspent.
            int cap = runnerCeilingFor(h);
            ThreadPoolExecutor ex = h.executor;
            int q = ex != null ? ex.getQueue().size() : 0;
            int a = ex != null ? ex.getActiveCount() : 0;
            // Load-aware: idle tunnels claim half their ceiling so a busy
            // sibling (the shared HTTP proxy under real traffic) can take the
            // rest of the clientRunnerMax budget instead of an equal split
            // starving the proxy into executor-full sheds.
            desired[idx++] = claimRunnerShare(cap, q, a);
        }
        int[] alloc = allocateServerThreads(budget, desired, RUNNER_POOL_FLOOR);
        idx = 0;
        int total = 0;
        for (RunnerHandler h : _runnerPools.values()) {
            int want = alloc[idx++];
            total += want;
            ThreadPoolExecutor ex = h.executor;
            if (ex == null) {
                h.executor = createRunnerExecutor(want, _runnerPoolThreadCount);
            } else if (ex.getMaximumPoolSize() != want) {
                resizeRunnerExecutor(ex, want);
            }
        }
        I2PAppContext ctx = _context;
        if (ctx != null) {
            ctx.statManager().addRateData("i2ptunnel.clientRunner.threads", total);
        }
    }

    /**
     * <p>Register the per-tunnel runner pool rate stats exactly once.
     * @since 0.9.71+
     */
    private void ensureRunnerPoolStats() {
        if (_runnerPoolStatsRegistered) {return;}
        I2PAppContext ctx = _context;
        if (ctx != null) {
            ctx.statManager().createRequiredRateStat("i2ptunnel.clientRunner.threads", "Sum of per-tunnel runner maxima", "I2PTunnel", RATES);
            // Tuner I2PTunnelClientRunnerMaxParam primary signal — must exist
            // even before getClientExecutor() runs (client+server pools only).
            ctx.statManager().createRequiredRateStat("i2ptunnel.clientRunner.activeThreads", "Client runner active threads", "I2PTunnel", RATES);
            _runnerPoolStatsRegistered = true;
        }
    }

    /** <p>Trigger a full runner-pool rebalance after a global budget change. */
    private void rebalanceAllRunnerPools() {
        synchronized (_runnerPoolLock) {
            rebalanceRunnerPools();
        }
    }

    /**
     * <p>Trigger a load-aware runner-pool rebalance from the accept hot path
     * after a RejectedExecutionException: an idle sibling may shrink its
     * claim and free budget for this tunnel before the retry.
     * Safe to call with no router instance (no-op).
     *
     * @since 0.9.71+
     */
    static void rebalanceRunnerPoolsNow() {
        TunnelControllerGroup g = instance;
        if (g == null) {return;}
        long now = g._context != null ? g._context.clock().now() : System.currentTimeMillis();
        if (now - _lastRebalanceAt < REBALANCE_THROTTLE_MS) {return;}
        _lastRebalanceAt = now;
        g.rebalanceAllRunnerPools();
    }

    /**
     * <p>Load-aware runner-pool claim: same semantics as
     * {@link #claimServerHandlerShare} with the runner floor. Idle pools
     * claim half their ceiling; busy pools (queued or active work) claim
     * the full ceiling so the proportional cut prefers them.
     *
     * @param cap       this tunnel's runner ceiling
     * @param queueDepth queued tasks in this tunnel's runner pool
     * @param active    busy runner threads in this tunnel's pool
     * @return claimed threads in [{@code RUNNER_POOL_FLOOR}, {@code cap}]
     * @since 0.9.71+
     */
    static int claimRunnerShare(int cap, int queueDepth, int active) {
        return claimServerHandlerShare(cap, RUNNER_POOL_FLOOR, queueDepth, active);
    }

    /**
     * <p>The runner ceiling for one pool, read now rather than remembered.
     *
     * @param h the pool's state; may be null
     * @return the explicit cap, or the Tuner-managed default as it stands now,
     *         never below the per-tunnel floor
     * @since 0.9.71+
     */
    static int runnerCeilingFor(RunnerHandler h) {
        if (h == null) {return Math.max(RUNNER_POOL_FLOOR, clientDefaultMaxConnections);}
        int cap = h.ceiling > 0 ? h.ceiling : clientDefaultMaxConnections;
        // An elevation is a floor, not a replacement: the pool never shrinks below it
        // on the next rebalance, but a rise in the Tuner default is still adopted.
        if (h.elevatedMax > cap) {cap = h.elevatedMax;}
        return Math.max(RUNNER_POOL_FLOOR, cap);
    }

    /**
     * <p>How many threads a pool pinned at {@code current} with work queued may be
     * elevated to above its ceiling, and how often the elevation is logged.
     *
     * <p>Both are deliberate: a bounded multiple keeps one tunnel from claiming an
     * unbounded share of the memory budget, and a log interval keeps a tracker
     * under sustained load from writing thousands of identical lines — the earlier
     * saturation warning rotated a 100 MB log file every fifteen minutes.
     *
     * @param currentThreads the pool's present maximum
     * @param ceiling the live ceiling for this tunnel
     * @return the elevated maximum, or {@code currentThreads} when no elevation applies
     * @since 0.9.71+
     */
    static int elevatedRunnerMax(int currentThreads, int ceiling) {
        int cap = Math.max(RUNNER_POOL_FLOOR, ceiling);
        if (currentThreads < cap) {return cap;}
        // Already at or above the ceiling with work still queued: override upward.
        return cap + Math.max(cap / 2, 32);
    }

    /** <p>Minimum interval between elevation warnings for one tunnel. */
    private static final long RUNNER_ELEVATION_LOG_INTERVAL_MS = 5 * 60 * 1000L;

    /**
     * <p>Bound on tracked tunnels for {@link #_lastElevationLog}, cleared wholesale
     * when reached. The map is keyed by tunnel instance, which is bounded by the
     * number of tunnels this router runs, so the cap only guards against a leak
     * from tunnels created and destroyed repeatedly.
     */
    private static final int MAX_TRACKED_ELEVATION_TUNNELS = 64;

    /** <p>Last elevation warning per tunnel, for {@link #shouldLogElevation}. */
    private static final Map<Object, Long> _lastElevationLog =
        new ConcurrentHashMap<>(8);

    /** <p>Minimum interval between rebalances triggered from the accept hot path. */
    private static final long REBALANCE_THROTTLE_MS = 5_000L;

    /** <p>Last time a hot-path rebalance was run. */
    private static volatile long _lastRebalanceAt = 0L;

    /**
     * <p>Whether to log an elevation for this tunnel now. Rate-limited per tunnel, so a
     * sustained burst is reported once per interval rather than once per request.
     *
     * @param key the tunnel identity used as the map key
     * @param now current time in ms
     * @return true when the caller should log at WARN
     * @since 0.9.71+
     */
    boolean shouldLogElevation(Object key, long now) {
        Long last = _lastElevationLog.get(key);
        if (last != null && (now - last) < RUNNER_ELEVATION_LOG_INTERVAL_MS) {return false;}
        if (_lastElevationLog.size() >= MAX_TRACKED_ELEVATION_TUNNELS) {
            _lastElevationLog.clear();
        }
        _lastElevationLog.put(key, now);
        return true;
    }

    /**
     * <p>Whether an elevation has gone stale and should be released.
     *
     * <p>Pure, so the decay rule can be pinned without a group or a live pool.
     * The rule: a pool elevated to {@code elevatedMax} gives the shared budget
     * back once it has completed that many tasks since demand last stopped. Work
     * rather than seconds, because the tunnels that get elevated are the ones that
     * accumulate idle observations quickly — a wall-clock interval would be far too
     * generous for a tracker idling between announce batches and far too tight for a
     * browser idling between page loads.
     *
     * @param completed the pool's completed-task count now
     * @param idleSince the completed count when demand last stopped, or 0 if none
     * @param elevatedMax the pool's present floor, or 0 if it was never elevated
     * @return true when the floor should be released
     * @since 0.9.71+
     */
    static boolean shouldReleaseElevation(long completed, long idleSince, int elevatedMax) {
        if (elevatedMax <= 0 || idleSince <= 0L || completed < idleSince) {return false;}
        return completed - idleSince >= elevatedMax;
    }

    /**
     * <p>Whether a pinned pool with this backlog should be elevated past its ceiling.
     *
     * <p>Pure, so the trigger can be pinned without a group or a live pool. It
     * requires the queue to be at least half of {@link #RUNNER_BURST_QUEUE}: a
     * submit that finds every worker busy plus one task in flight looks identical
     * to real backlog at that instant, and elevating on that race produces churn —
     * measured live as 256-&gt;384 three times in twenty minutes on a tracker, with
     * the decay clawing it back each time.
     *
     * @param queueDepth queued tasks in the pool
     * @param currentThreads the pool's present maximum
     * @param ceiling the live ceiling for this tunnel
     * @return true when the backlog justifies elevating past the ceiling
     * @since 0.9.71+
     */
    static boolean shouldElevateRunner(int queueDepth, int currentThreads, int ceiling) {
        if (queueDepth < RUNNER_BURST_QUEUE / 2) {return false;}
        return currentThreads >= Math.max(RUNNER_POOL_FLOOR, ceiling);
    }

    /**
     * <p>Note that a submit found this pool quiet, and drop a stale elevation if the
     * tunnel has done enough work while quiet to say the burst is over.
     *
     * <p>The rule is expressed in work, not seconds: the floor is released once the
     * pool has completed at least {@code elevatedMax} tasks since demand last
     * stopped. A wall-clock interval would be arbitrary for a tracker that idles for
     * a second between announce batches and for a browser that idles for a minute
     * between page loads; counting completed work is self-scaling, because the
     * tunnels that get elevated are the ones that can accumulate idle observations
     * quickly. Any further demand through {@link #growRunnerExecutorForLoad} clears
     * the baseline, so a burst with short lulls keeps its headroom.
     *
     * <p>This is why the method is separate from the grow: the caller's fast path is
     * one atomic queue read, and only a pool that was actually elevated pays for
     * the decay check.
     *
     * @param key the runner-pool key, which is the accepting {@link I2PTunnelServer}
     * @since 0.9.71+
     */
    void noteRunnerIdle(Object key) {
        if (key == null) {return;}
        RunnerHandler h = _runnerPools.get(key);
        if (h == null || h.elevatedMax <= 0) {return;}
        ThreadPoolExecutor ex = h.executor;
        if (ex == null || ex.isShutdown()) {return;}
        // Busier than the reference: demand has restarted, so measure from here.
        long done = ex.getCompletedTaskCount();
        long base = h.idleSinceCompleted;
        if (base <= 0L || done < base) {h.idleSinceCompleted = done; return;}
        // Enough work has gone through while quiet: give the shared budget back.
        if (!shouldReleaseElevation(done, base, h.elevatedMax)) {return;}
        int release = h.elevatedMax;
        synchronized (_runnerPoolLock) {
            h.elevatedMax = 0;
            h.idleSinceCompleted = 0L;
            int cap = runnerCeilingFor(h);
            if (cap < ex.getMaximumPoolSize()) {resizeRunnerExecutor(ex, cap);}
        }
        I2PAppContext ctx = _context;
        Log log = ctx != null ? ctx.logManager().getLog(TunnelControllerGroup.class) : null;
        if (log != null && log.shouldInfo()) {
            log.info("Runner pool elevation released after " + (done - base)
                     + " tasks idle -> Threads " + release + " back to "
                     + runnerCeilingFor(h));
        }
    }

    /**
     * <p>Grow one server tunnel's runner pool to match the load it is actually seeing,
     * elevating past the ceiling and warning when demand warrants.
     *
     * <p>Called immediately before a runner submit rather than from the accept loop:
     * the accept loop owns the server handler pool, and a grow there would rebalance
     * on connections that never reach the runner at all. Growing here means the pool
     * is sized at the moment the work is handed to it, and the ceiling is read live,
     * so it also picks up a raised Tuner default.
     *
     * <p>Grows only — this method never shrinks. Releasing an elevation once the
     * tunnel has gone quiet is {@link #noteRunnerIdle}'s job, and for a different
     * reason: shrinking on a momentary lull would thrash the limit, whereas
     * {@code allowCoreThreadTimeOut(true)} means a generous maximum costs no threads
     * while the pool is idle, its workers being reclaimed either way.
     *
     * @param key the runner-pool key, which is the accepting {@link I2PTunnelServer}
     * @param queueDepth queued tasks in the pool
     * @param active busy runners in the pool
     * @return the pool's maximum after any growth, or 0 when there is no pool yet
     * @since 0.9.71+
     */
    int growRunnerExecutorForLoad(Object key, int queueDepth, int active) {
        if (key == null) {return 0;}
        RunnerHandler h = _runnerPools.get(key);
        if (h == null) {return 0;}
        ThreadPoolExecutor ex = h.executor;
        if (ex == null || ex.isShutdown()) {return 0;}
        int ceiling = runnerCeilingFor(h);
        int current = ex.getMaximumPoolSize();
        int want;
        boolean elevated = false;
        if (queueDepth <= 0 && active < current) {
            // Idle: not this method's business beyond recording that demand stopped,
            // which resets the decay reference so any burst restarts the clock.
            if (h.elevatedMax > 0) {h.idleSinceCompleted = ex.getCompletedTaskCount();}
            return current;
        }
        // Demand is present, so the pool has not gone quiet: forget any idle
        // baseline. The next quiet stretch starts measuring from here.
        h.idleSinceCompleted = 0L;
        if (current < ceiling) {
            // Work is arriving and the pool is below its ceiling: grow to the ceiling.
            want = ceiling;
        } else if (shouldElevateRunner(queueDepth, current, ceiling)) {
            // At the ceiling with a genuinely backed-up queue: a tunnel whose
            // traffic exceeds its configured budget. Elevate rather than reject.
            //
            // The backlog test demands half the burst queue, not any queued task.
            // Measured live on a tracker: every elevation fired with queued 1,
            // because a submit that finds every worker busy plus one task in flight
            // looks identical to one that finds real backlog. Elevating on that
            // race ratcheted 256->384 three times in twenty minutes and forced the
            // decay to claw it back each time. The 64-slot queue exists to absorb
            // exactly this micro-burst, so half of it full is the first honest
            // signal that the burst is not micro.
            want = elevatedRunnerMax(current, ceiling);
            elevated = want > current;
        } else {
            want = current;
        }
        if (want <= current) {return current;}
        synchronized (_runnerPoolLock) {
            resizeRunnerExecutor(ex, want);
            // Remember the elevation as a floor so the next rebalanceRunnerPools()
            // does not compute a share from the un-elevated ceiling and shrink the
            // pool straight back. It is a floor and not the cap, so a later rise in
            // the Tuner default is still adopted.
            if (elevated && want > h.elevatedMax) {h.elevatedMax = want;}
        }
        if (elevated) {
            I2PAppContext ctx = _context;
            Log log = ctx != null ? ctx.logManager().getLog(TunnelControllerGroup.class) : null;
            if (log != null && log.shouldWarn() && shouldLogElevation(key, ctx.clock().now())) {
                log.warn("Runner pool elevated above its ceiling -> Threads " + current + " to " + want
                         + "\n* Ceiling: " + ceiling + " * Queued: " + queueDepth
                         + " * Active: " + active);
            }
        }
        return ex.getMaximumPoolSize();
    }

    /**
     * <p>Per-tunnel runner pool state: the explicit per-tunnel ceiling and the
     * lazily created executor.
     *
     * <p>{@code ceiling} is the tunnel's own configured cap, or {@code 0} when it
     * follows the Tuner-managed default. It is deliberately NOT the resolved number:
     * resolving it at registration freezes the default as it stood then, and
     * {@link #rebalanceRunnerPools} would keep dividing the frozen figure after
     * the default had grown. Callers ask {@link #runnerCeilingFor(RunnerHandler)}
     * for the live value.
     * @since 0.9.71+
     */
    static class RunnerHandler {
        /**
         * <p>This tunnel's explicit runner-thread cap, or 0 to follow the
         * Tuner-managed default at each rebalance.
         */
        volatile int ceiling;
        /**
         * <p>The highest this pool has been elevated to under demand, or 0. Kept
         * separate from {@link #ceiling} so the two compose: an elevation survives
         * the next rebalance, and a later rise in the Tuner default is still
         * picked up. Decays back to 0 once the pool has done enough work while
         * quiet, because the budget is shared and a one-off spike must not
         * reallocate it permanently.
         */
        volatile int elevatedMax;
        /**
         * <p>The pool's completed-task count as last observed while it was busy.
         * Decay measures idle work against this, so the rule is expressed in the
         * pool's own throughput rather than in wall-clock seconds.
         */
        volatile long idleSinceCompleted;
        /**
         * <p>The per-tunnel pool, created on first use; null until then.
         */
        volatile ThreadPoolExecutor executor;
        /**
         * <p>Creates the holder without a pool.
         *
         * @param ceiling the maximum number of worker threads this tunnel's pool may grow to
         */
        RunnerHandler(int ceiling) {this.ceiling = ceiling;}
    }

    /**
     * <p>Create a thread-per-connection runner pool for one tunnel. Core == max
     * so concurrent admits grow workers up to the ceiling before anything
     * queues; a short {@link #RUNNER_BURST_QUEUE} absorbs a micro-burst
     * (browser parallel opens) instead of rejecting to a shed page; overflow
     * still surfaces as {@link java.util.concurrent.RejectedExecutionException}
     * to that tunnel's accept path only. Idle threads are reclaimed after the
     * keepalive window via {@code allowCoreThreadTimeOut}.
     * <p>Core must equal max when a real queue is present: with core 0 the
     * ThreadPoolExecutor offers to the queue before creating any worker, so
     * tasks would sit unrun until the queue filled.
     *
     * @param maxThreads the fixed max worker count for this tunnel's pool
     * @param index an AtomicLong counter used to name worker threads
     * @return a never-null executor
     * @since 0.9.71+
     */
    static ThreadPoolExecutor createRunnerExecutor(int maxThreads, AtomicLong index) {
        int max = Math.max(1, maxThreads);
        ThreadPoolExecutor tpe = new ThreadPoolExecutor(
            max, max,
            HANDLER_KEEPALIVE_MS, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(RUNNER_BURST_QUEUE),
            r -> {
                Thread t = Executors.defaultThreadFactory().newThread(r);
                t.setName("TunClEx" + ThreadNames.seq(index.incrementAndGet()));
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy()
        );
        tpe.allowCoreThreadTimeOut(true);
        return tpe;
    }

    /**
     * <p>Resize a per-tunnel runner pool, keeping core == max so the burst
     * queue is only reached after every worker is busy.
     * @param ex the pool; ignored if null or shut down
     * @param newMax the new max pool size
     * @since 0.9.71+
     */
    private static void resizeRunnerExecutor(ThreadPoolExecutor ex, int newMax) {
        if (ex == null || ex.isShutdown()) {return;}
        int n = Math.max(1, newMax);
        // ThreadPoolExecutor requires core <= max; grow max first, shrink core first.
        if (n > ex.getMaximumPoolSize()) {
            ex.setMaximumPoolSize(n);
            ex.setCorePoolSize(n);
        } else {
            ex.setCorePoolSize(n);
            ex.setMaximumPoolSize(n);
        }
    }

    /**
     * <p>Rebalance every live server-tunnel pool from the global budget, the
     * per-tunnel caps, and the per-tunnel floor. Called on budget/cap changes
     * and on server start/stop; must run under {@link #_serverExecutorLock}.
     * The global budget is a cap on the sum, so reducing one tunnel's share or
     * removing a tunnel frees budget for the rest.
     * <p>Claims are load-aware: a tunnel with queued or active work claims its
     * full ceiling, while an idle tunnel claims only a base share so a busy
     * sibling (e.g. a tracker under announce flood) receives the budget when
     * the sum of ceilings exceeds the global cap. Under a sufficient budget
     * every tunnel still receives its full ceiling.
     * @since 0.9.71+
     */
    private void rebalanceServerExecutors() {
        int n = _serverHandlers.size();
        if (n == 0) {return;}
        // Each pool asks for what its own traffic needs; the global value is only
        // a heap-safety ceiling applied afterwards, not a budget handed out up
        // front. See serverThreadsForDemand for why the shared budget was the
        // thing starving the busiest eepsite.
        int[] demand = new int[n];
        int idx = 0;
        for (ServerHandler h : _serverHandlers.values()) {
            int cap = h.override >= SERVER_HANDLER_FLOOR ? h.override : serverThreadsPerTunnel;
            ThreadPoolExecutor ex = h.executor;
            int q = ex != null ? ex.getQueue().size() : 0;
            int a = ex != null ? ex.getActiveCount() : 0;
            demand[idx++] = serverThreadsForDemand(q, a, cap);
        }
        int[] alloc = scaleDemandsToCeiling(demand, serverHandlerThreads);
        idx = 0;
        int total = 0;
        for (ServerHandler h : _serverHandlers.values()) {
            int want = alloc[idx++];
            total += want;
            ThreadPoolExecutor ex = h.executor;
            if (ex == null) {
                h.executor = createServerExecutor(want, _serverExecutorThreadCount);
            } else if (ex.getMaximumPoolSize() != want) {
                resizeServerExecutor(ex, want);
            }
        }
        I2PAppContext ctx = _context;
        if (ctx != null) {
            ctx.statManager().addRateData("i2ptunnel.serverHandler.threads", total);
        }
    }

    /**
     * <p>Load-aware claim for one server tunnel's share of the global handler
     * budget. Pure decision, no router context.
     * <p>When the sum of per-tunnel ceilings exceeds the budget, proportional
     * cutting of equal full-cap claims starves the busy tunnel just as much as
     * an idle one. Scaling the claim by observed load gives queued/active work
     * the threads it needs while idle tunnels keep only a base share (still at
     * or above the floor once {@link #allocateServerThreads} applies).
     *
     * @param cap       this tunnel's ceiling (per-tunnel override or default)
     * @param floor     shared per-tunnel floor
     * @param queueDepth queued tasks in this tunnel's pool
     * @param active    busy handler threads in this tunnel's pool
     * @return claimed threads in [{@code floor}, {@code cap}]
     * @since 0.9.71+
     */
    static int claimServerHandlerShare(int cap, int floor, int queueDepth, int active) {
        int c = Math.max(floor, cap);
        int f = Math.max(0, floor);
        if (f >= c) {return c;}
        int load = queueDepth + active;
        if (load <= 0) {
            // Idle: base share only (half the ceiling, never below the floor).
            return Math.max(f, c / 2);
        }
        // Busy: full ceiling claim so the proportional cut prefers this tunnel.
        return c;
    }

    /**
     * <p>Grow one server's handler pool to match the load it is actually seeing.
     * <p>Called from the accept loop before the admission gate, because that is
     * the only place queue depth is visible at the moment it matters.
     * {@link #rebalanceServerExecutors} runs on pool registration and on
     * Tuner parameter changes, not on load, so a pool registered while idle
     * would otherwise stay at its idle size forever. The first version of
     * demand sizing had exactly that: pools created at one thread, refusing
     * connections with an almost-empty queue, because nothing ever asked them
     * to grow.
     * <p>Grows only. Shrinking here would thrash the limit on every lull and
     * buy nothing — {@code allowCoreThreadTimeOut(true)} means a generous
     * limit costs no threads while a pool is quiet, since its workers are
     * reclaimed after the keepalive either way.
     *
     * @param server the accepting server tunnel
     * @since 0.9.71+
     */
    void growServerExecutorForLoad(I2PTunnelServer server) {
        if (server == null) {return;}
        ServerHandler h = _serverHandlers.get(server);
        if (h == null) {return;}
        ThreadPoolExecutor ex = h.executor;
        if (ex == null || ex.isShutdown()) {return;}
        int cap = h.override >= SERVER_HANDLER_FLOOR ? h.override : serverThreadsPerTunnel;
        int want = serverThreadsForDemand(ex.getQueue().size(), ex.getActiveCount(), cap);
        if (want > ex.getMaximumPoolSize()) {resizeServerExecutor(ex, want);}
    }

    /** <p>Trigger a full handler-pool rebalance after a global or per-tunnel cap change. */
    private void rebalanceAll() {
        synchronized (_serverExecutorLock) {
            rebalanceServerExecutors();
        }
    }

    /**
     * <p>The per-tunnel thread cap as used by {@link #getServerExecutor} and
     * {@link #rebalanceServerExecutors}; a value outside the valid cap range
     * means "follow the Tuner-managed default".
     *
     * @param v the raw per-tunnel override, or -1 for none
     * @return v if it is a valid cap in [{@value #SERVER_HANDLER_FLOOR}, {@value #SERVER_HANDLER_MAX_THREADS}], else -1
     * @since 0.9.71+
     */
    static int normalizeThreadOverride(int v) {
        return v >= SERVER_HANDLER_FLOOR && v <= SERVER_HANDLER_MAX_THREADS ? v : -1;
    }

    /**
     * <p>Allocate a global server-handler thread budget across the live server
     * tunnels, preserving each tunnel's ceiling ({@code desired}) and a shared
     * floor. Pure decision, no router context: lets the Tuner shrink or grow
     * one budget while the per-tunnel pools inherit exactly their share.
     * <p>When the ceilings sum at or below the budget, every tunnel gets its
     * ceiling. Above the budget, the excess is cut proportionally (rounded
     * down, remainder to the last tunnel) so the grand total equals the budget
     * exactly and no tunnel falls below the floor — a genuine per-tunnel cap
     * rather than a free-for-all for the aggregate. When the budget cannot
     * cover a floor for every tunnel, the budget is split evenly with at least
     * 1 thread per live tunnel.
     *
     * @param budget the global budget; &lt;= 0 yields all zeros
     * @param desired per-tunnel ceilings (any values; clamped internally)
     * @param floor the per-tunnel floor; negative treated as 0
     * @return per-tunnel allocation, same length as {@code desired};
     *         each entry &gt;= the shared floor whenever the budget allows;
     *         the sum equals min({@code budget}, sum of ceilings) except when
     *         the budget is smaller than one thread per tunnel
     * @since 0.9.71+
     */
    static int[] allocateServerThreads(int budget, int[] desired, int floor) {
        int n = desired.length;
        int[] out = new int[n];
        if (n == 0 || budget <= 0) {return out;}
        int f = Math.max(0, floor);
        long sum = 0;
        for (int i = 0; i < n; i++) {
            int d = Math.max(f, Math.min(desired[i], budget));
            out[i] = d;
            sum += d;
        }
        if (sum <= budget) {return out;}
        long overFloor = sum - (long) n * f;
        long target = budget - (long) n * f;
        if (target <= 0 || overFloor <= 0) {
            int each = Math.max(1, budget / n);
            for (int i = 0; i < n; i++) {out[i] = each;}
            return out;
        }
        long left = target;
        for (int i = 0; i < n - 1; i++) {
            int give = (int) ((long) (out[i] - f) * target / overFloor);
            out[i] = f + give;
            left -= give;
        }
        out[n - 1] = f + (int) left;
        return out;
    }

    /**
     * <p>Worker threads one server tunnel needs, from its own demand alone.
     * <p>Each server tunnel is sized independently. There is no global budget
     * to divide, because dividing one is what made the busiest eepsite
     * unusable: every open server tunnel was charged a floor first, so with
     * twenty eepsites the floor consumed the budget and the pool actually
     * serving requests was left with a ceiling of about a dozen threads. It
     * then refused connections outright while nineteen idle eepsites held
     * their reservations. Those idle pools were not consuming threads anyway —
     * {@code allowCoreThreadTimeOut(true)} reclaims them after the keepalive —
     * so the budget bought contention and nothing else.
     * <p>Sizing is the load itself: every queued task needs a thread and every
     * busy thread already has one, so {@code queueDepth + active + headroom}
     * is both the minimum that keeps up and the size at which nothing queues.
     * A dormant tunnel sits at {@link #SERVER_HANDLER_IDLE} and grows on its
     * own demand. The per-tunnel ceiling still applies, so one destination
     * cannot take the whole machine.
     * <p>Pure decision, no router context, so the policy is testable.
     *
     * @param queueDepth tasks waiting for a handler thread
     * @param active     handler threads currently busy
     * @param cap        this tunnel's ceiling (override or Tuner default)
     * @return worker threads for this pool, in [1, cap]
     * @since 0.9.71+
     */
    static int serverThreadsForDemand(int queueDepth, int active, int cap) {
        int ceiling = Math.max(1, cap);
        int load = Math.max(0, queueDepth) + Math.max(0, active);
        if (load <= 0) {return Math.min(SERVER_HANDLER_IDLE, ceiling);}
        int need = load + SERVER_HANDLER_HEADROOM;
        if (need >= ceiling) {return ceiling;}
        return need;
    }

    /**
     * <p>Scale per-pool demands down to a global ceiling, proportionally.
     * <p>A safety valve against exhausting the heap, not a budget the pools
     * compete for: each pool is sized by its own demand first, and only if the
     * total is genuinely unsupportable is every pool trimmed together.
     * Trimming is proportional to demand, so the busiest tunnel keeps the
     * largest share and no pool drops below {@link #SERVER_HANDLER_IDLE}.
     * <p>Pure, so the allocation policy is testable without a group.
     *
     * @param demand  per-pool thread demand, indexed to match the pools
     * @param ceiling total handler threads the JVM can support
     * @return per-pool allocation, each in [1, its own demand]
     * @since 0.9.71+
     */
    static int[] scaleDemandsToCeiling(int[] demand, int ceiling) {
        int n = (demand != null) ? demand.length : 0;
        int[] out = new int[n];
        if (n == 0) {return out;}
        long sum = 0;
        for (int i = 0; i < n; i++) {
            int d = Math.max(SERVER_HANDLER_IDLE, demand[i]);
            out[i] = d;
            sum += d;
        }
        if (ceiling <= 0 || sum <= ceiling) {return out;}
        long left = ceiling;
        for (int i = 0; i < n - 1; i++) {
            long share = (long) out[i] * ceiling / sum;
            int give = (int) Math.max(SERVER_HANDLER_IDLE, Math.min(out[i], share));
            out[i] = give;
            left -= give;
        }
        out[n - 1] = (int) Math.max(SERVER_HANDLER_IDLE, Math.min(out[n - 1], left));
        return out;
    }


    /**
     * <p>Per-tunnel server-handler pool state: the explicit per-tunnel cap
     * (or -1 for the Tuner-managed default) and the lazily created executor.
     * @since 0.9.71+
     */
    static class ServerHandler {
        /**
         * <p>The per-tunnel server-handler cap, or -1 for the Tuner-managed default.
         */
        volatile int override;
        /**
         * <p>The per-tunnel handler pool, created on first use; null until then.
         */
        volatile ThreadPoolExecutor executor;
        /**
         * <p>Creates the holder without a pool.
         *
         * @param override the per-tunnel server-handler cap, or -1 for the Tuner-managed default
         */
        ServerHandler(int override) {this.override = override;}
    }

    /**
     * <p>Create a bounded executor that runs inbound server-tunnel connection
     * handlers.
     * <p>Handlers are dispatched off the accept thread so a single slow
     * connection cannot stall connection admission. Overflow uses
     * {@link java.util.concurrent.ThreadPoolExecutor.AbortPolicy}: when the fixed worker set and its
     * bounded queue are saturated, the submission throws
     * {@link java.util.concurrent.RejectedExecutionException} instead of
     * executing the handler inline on the caller. Inline execution (the former
     * {@code CallerRunsPolicy}) would run a write-blocked handler on the
     * {@code I2PTunnelServer.run()} accept loop, pinning {@code accept()}, which
     * stops draining the streaming SYN queue and makes every fresh connection
     * attempt expire and be RESET under load. The rejection is surfaced to
     * {@code I2PTunnelServer.run()}, which closes the connection but keeps
     * accepting new ones.
     * <p>Exposed package-visible (static) so tests can assert the overflow
     * semantics without a live {@link I2PAppContext}.
     *
     * @param threads the fixed core/max worker count
     * @param index   an {@link AtomicLong} counter used to name worker threads
     * @return a never-null, bounded executor with {@code AbortPolicy}
     * @since 0.9.71+
     */
    static ThreadPoolExecutor createServerExecutor(int threads, AtomicLong index) {
        return createServerExecutor(threads, index, SERVER_KEEPALIVE_MS);
    }

    /**
     * <p>As {@link #createServerExecutor(int, AtomicLong)} but with an explicit
     * worker keepalive.
     * <p>The production keepalive is {@link #SERVER_KEEPALIVE_MS} (30s), which a
     * test cannot wait out: the I2PTunnel suite is run with a 15s per-test
     * timeout, so asserting on core-thread expiry at the real interval always
     * fails on the clock rather than on the behaviour. Injecting a short
     * keepalive lets the test assert the same thing in milliseconds.
     *
     * @param threads the fixed core/max worker count
     * @param index   an {@link AtomicLong} counter used to name worker threads
     * @param keepAliveMs idle time before a core thread may be reclaimed
     * @return a never-null, bounded executor with {@code AbortPolicy}
     * @since 0.9.71+
     */
    static ThreadPoolExecutor createServerExecutor(int threads, AtomicLong index, long keepAliveMs) {
        ThreadPoolExecutor tpe = new ThreadPoolExecutor(
            threads, threads,
            keepAliveMs, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(serverBacklogQueueCapacity),
            r -> {
                Thread t = new Thread(r);
                t.setName("TunSvEx" + ThreadNames.seq(index.incrementAndGet()));
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy()
        );
        // Allow idle core threads to expire after the keepalive (30s in production).
        // Without this, core threads live forever even when idle, because
        // keepAlive only applies to threads above corePoolSize by default.
        // With a bounded queue, idle threads are reclaimed and recreated on
        // demand (~1ms overhead, negligible vs network latency).
        tpe.allowCoreThreadTimeOut(true);
        return tpe;
    }

    /**
     * <p>Resize a server-tunnel handler pool, preserving a fixed core == max pool.
     * Called by {@link #rebalanceServerExecutors}.
     * @param ex the pool; ignored if null or shut down
     * @param newThreads the new fixed size
     * @since 0.9.71+
     */
    private static void resizeServerExecutor(ThreadPoolExecutor ex, int newThreads) {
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
     * <p>Register the server-handler rate stats exactly once, on first pool use.
     * @since 0.9.71+
     */
    private void ensureServerHandlerStats() {
        if (_serverHandlerStatsRegistered) {return;}
        I2PAppContext ctx = _context;
        if (ctx != null) {
            ctx.statManager().createRequiredRateStat("i2ptunnel.serverHandler.queueDepth", "Server handler tasks waiting", "I2PTunnel", RATES);
            ctx.statManager().createRequiredRateStat("i2ptunnel.serverHandler.active", "Server handler active threads", "I2PTunnel", RATES);
            ctx.statManager().createRequiredRateStat("i2ptunnel.serverHandler.threads", "Server handler thread count", "I2PTunnel", RATES);
            ctx.statManager().createRequiredRateStat("i2ptunnel.serverHandler.blockingHandleTime",
                        "Milliseconds a handler thread serves one connection (ms)", "I2PTunnel", RATES);
            ctx.statManager().createRequiredRateStat("i2ptunnel.serverHandler.socketConnectTime", "Socket connect time (ms)", "I2PTunnel", RATES);
            // The three ways the admission gate refuses a connection, counted apart.
            // The row that reports them is rate-limited to one per 30s per tunnel, so
            // a flood logs a floor, and one boolean could not tell a queue that is too
            // small from handlers that are too slow - the two need different knobs.
            ctx.statManager().createRequiredRateStat("i2ptunnel.serverHandler.rejectQueueFull",
                        "Server connections refused at queue capacity (count)", "I2PTunnel", RATES);
            ctx.statManager().createRequiredRateStat("i2ptunnel.serverHandler.rejectQueueDrain",
                        "Server connections refused on a too-slow drain estimate (count)", "I2PTunnel", RATES);
            ctx.statManager().createRequiredRateStat("i2ptunnel.serverHandler.rejectConnectionCap",
                        "Server connections refused at the connection-slot cap (count)", "I2PTunnel", RATES);
            _serverHandlerStatsRegistered = true;
        }
    }

    /**
     * <p>Shutdown the per-tunnel server handler pools. Queued tasks drain and the
     * worker threads exit; the registry is cleared so a group restart starts
     * fresh pools.
     * @since 0.9.71+
     */
    private void killServerExecutor() {
        synchronized (_serverExecutorLock) {
            if (_serverHandlers.isEmpty()) {return;}
            for (ServerHandler h : _serverHandlers.values()) {
                ThreadPoolExecutor ex = h.executor;
                if (ex != null) {ex.shutdown();}
            }
            _serverHandlers.clear();
        }
    }

    /**
     * <p>Shutdown the client executor and all per-tunnel runner pools, waiting
     * for termination of the shared fallback pool.
     */
    private void killClientExecutor() {
        synchronized (_runnerPoolLock) {
            for (RunnerHandler h : _runnerPools.values()) {
                ThreadPoolExecutor ex = h.executor;
                if (ex != null) {ex.shutdown();}
            }
            _runnerPools.clear();
        }
        synchronized (_executorLock) {
            if (_executor != null) {
                _executor.shutdown();
                try {
                    if (!_executor.awaitTermination(60, TimeUnit.SECONDS)) {
                        _executor.shutdownNow();
                        if (!_executor.awaitTermination(60, TimeUnit.SECONDS))
                            _log.error("Client executor did not terminate");
                    }
                } catch (InterruptedException ie) {
                    _executor.shutdownNow();
                    Thread.currentThread().interrupt();
                }
                _executor = null;
            }
        }
    }

    /**
     * <p>Resize the shared (fallback) client executor max pool size. Called by Tuner
     * for the null-tunnel path; per-tunnel pools are resized by {@link #rebalanceAllRunnerPools()}.
     *
     * @param newMax the new maximum pool size, applied only while the shared executor is running
     */
    void resizeClientExecutor(int newMax) {
        synchronized (_executorLock) {
            if (_executor != null && !_executor.isShutdown()) {
                _executor.setMaximumPoolSize(newMax);
                I2PAppContext ctx = _context;
                if (ctx != null)
                    ctx.statManager().addRateData("i2ptunnel.clientRunner.activeThreads", _executor.getActiveCount());
            }
        }
        rebalanceAllRunnerPools();
    }

    /** <p>Thread pool executor for I2P tunnel client handlers. */
    static class CustomThreadPoolExecutor extends ThreadPoolExecutor {
        /** <p>Create with default configuration. */
        public CustomThreadPoolExecutor() {
             super(0, clientRunnerMax, HANDLER_KEEPALIVE_MS, TimeUnit.MILLISECONDS,
                   new SynchronousQueue<>(), new CustomThreadFactory());
        }
    }

    /** <p>Thread factory that sets daemon flag and names threads. */
    private static class CustomThreadFactory implements ThreadFactory {
        /** <p>Names the group's threads after their tunnel. */
        private CustomThreadFactory() {}
        @Override
        public Thread newThread(Runnable r) {
            Thread rv = Executors.defaultThreadFactory().newThread(r);
            rv.setName("TunClEx" + ThreadNames.seq(_executorThreadCount.incrementAndGet()));
            rv.setDaemon(true);
            return rv;
        }
    }
}

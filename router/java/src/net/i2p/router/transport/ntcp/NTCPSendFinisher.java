package net.i2p.router.transport.ntcp;

import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.I2PAppContext;
import net.i2p.router.OutNetMessage;
import net.i2p.router.Tuner;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.ThreadNames;

/**
 * <p>Handles asynchronous post-send processing of OutNetMessage using a
 * dynamically resizable thread pool executor with a bounded queue and backpressure.
 * Provides efficient message serialization and prevents resource exhaustion.
 *
 * @since 0.9.16
 */
class NTCPSendFinisher {
    /** <p>Threads in the finisher pool. */
    private static volatile int _maxThreads = SystemVersion.isSlow() ? 2 : 3;
    /** <p>Events queued for the finishers. */
    private static volatile int _queueCapacity = SystemVersion.isSlow() ? 1000 : 4096;
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>The transport whose sends are finished. */
    private final NTCPTransport _transport;
    /** <p>Logger for the send finisher. */
    private final Log _log;
    /** <p>Sequence number of the finish events. */
    private static final AtomicInteger _count = new AtomicInteger();
    /**
     * <p>Stem of every finisher thread's name. The Tuner attributes CPU time to
     * transport stages by matching live thread names against this stem, and it
     * scales this pool from that figure, so the stem here and the Tuner's stage
     * table are one fact, not two that can drift.
     *
     * @since 0.9.72+
     */
    public static final String THREAD_NAME_PREFIX = "NTCPFin";
    /** <p>Pool running the finish events. */
    private ThreadPoolExecutor _executor;

    /** <p>Time windows of the send rate stats. */
    private static final long[] RATES = {60*1000L, 10*60*1000L, 60*60*1000L};

    /**
     * <p>Create a new send finisher.
     *
     * @param context the I2P app context
     * @param transport the NTCP transport
     */
    public NTCPSendFinisher(I2PAppContext context, NTCPTransport transport) {
        _context = context;
        _log = _context.logManager().getLog(NTCPSendFinisher.class);
        _transport = transport;
        context.statManager().createRequiredRateStat("ntcp.sendFinisher.queueSize",
            "NTCP send finisher pending tasks", "Transport [NTCP]", RATES);
        context.statManager().createRequiredRateStat("ntcp.sendFinisher.threads",
            "NTCP send finisher thread count", "Transport [NTCP]", RATES);
    }

    /**
     * <p>Current max send finisher threads.
     *
     * @return the max thread count
     * @since 0.9.70+
     */
    public static int getMaxThreads() { return _maxThreads; }

    /**
     * <p>Max send finisher threads for new instances.
     *
     * @param threads the new max thread count
     * @since 0.9.70+
     */
    public static void setMaxThreads(int threads) {
        _maxThreads = Math.max(2, Math.min(16, threads));
    }

    /**
     * <p>Current send finisher queue capacity.
     *
     * @return the queue capacity
     * @since 0.9.70+
     */
    public static int getQueueCapacity() { return _queueCapacity; }

    /**
     * <p>Send finisher queue capacity for new instances.
     *
     * @param capacity the new queue capacity
     * @since 0.9.70+
     */
    public static void setQueueCapacity(int capacity) {
        _queueCapacity = Math.max(256, Math.min(16384, capacity));
    }

    /**
     * <p>Starts the thread pool executor for processing send finish tasks.
     */
    public synchronized void start() {
        if (_executor == null || _executor.isShutdown() || _executor.isTerminated()) {
            _executor = new CustomThreadPoolExecutor(_maxThreads);
        }
    }

    /**
     * <p>Stops the thread pool executor, waiting briefly for termination.
     */
    public synchronized void stop() {
        if (_executor != null) {
            _executor.shutdownNow();
            try {
                if (!_executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    _log.warn("NTCP Send Finisher did not terminate promptly");
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                _log.warn("Interrupted while waiting for NTCP Send Finisher shutdown");
            }
            _executor = null;
        }
    }

    /**
     * <p>Adjusts the thread pool size for the running executor.
     * If the pool is not running, this is a no-op (new size takes effect on next start).
     *
     * @param newMax the new max thread count
     * @since 0.9.70+
     */
    public synchronized void adjustThreads(int newMax) {
        ThreadPoolExecutor executor = _executor;
        if (executor != null && !executor.isShutdown() && !executor.isTerminated()) {
            if (newMax > executor.getMaximumPoolSize()) {
                executor.setMaximumPoolSize(newMax);
                executor.setCorePoolSize(newMax);
            } else {
                executor.setCorePoolSize(newMax);
                executor.setMaximumPoolSize(newMax);
            }
            _context.statManager().addRateData("ntcp.sendFinisher.threads", newMax);
        }
    }

    /**
     * <p>Current queue size (pending send-finish tasks).
     *
     * @return current queue depth, or 0 if not running
     * @since 0.9.70+
     */
    public int getQueueSize() {
        ThreadPoolExecutor executor = _executor;
        if (executor == null || executor.isShutdown()) return 0;
        return executor.getQueue().size();
    }

    /**
     * <p>Number of threads currently processing tasks.
     *
     * @return active thread count, or 0 if not running
     * @since 0.9.70+
     */
    public int getActiveCount() {
        ThreadPoolExecutor executor = _executor;
        if (executor == null || executor.isShutdown()) return 0;
        return executor.getActiveCount();
    }

    /**
     * <p>Current pool size (total threads).
     *
     * @return pool size, or 0 if not running
     * @since 0.9.70+
     */
    public int getPoolSize() {
        ThreadPoolExecutor executor = _executor;
        if (executor == null || executor.isShutdown()) return 0;
        return executor.getPoolSize();
    }

    /**
     * <p>Send finisher pool utilization as a ratio (0.0-1.0).
     * Returns NaN if pool not started.
     *
     * @return the utilization ratio
     * @since 0.9.70+
     */
    public double getUtilization() {
        ThreadPoolExecutor executor = _executor;
        if (executor == null || executor.isShutdown()) return Double.NaN;
        int size = executor.getPoolSize();
        return size > 0 ? (double) executor.getActiveCount() / size : Double.NaN;
    }

    /**
     * <p>Adds a message to the finishing queue to call afterSend asynchronously.
     * If the executor is stopped or saturated, falls back to caller running the task.
     *
     * @param msg the message to process after sending
     */
    public void add(OutNetMessage msg) {
        ThreadPoolExecutor executor;
        synchronized(this) {
            executor = _executor;
        }
        if (executor == null || executor.isShutdown() || executor.isTerminated()) {
            // Throttled: one per sent message while the pool is down.
            _log.warnThrottled("ntcp-send-finisher-down",
                               "NTCP Send Finisher not running -> Running the send completion inline");
            _transport.afterSend(msg, true, false, msg.getSendTime());
            return;
        }
        try {
            executor.execute(new RunnableEvent(msg));
            _context.statManager().addRateData("ntcp.sendFinisher.queueSize", executor.getQueue().size());
        } catch (RejectedExecutionException ree) {
            // Pool saturated or shutdown, fallback to caller thread for backpressure
            // Throttled: one per sent message while the pool is saturated.
            _log.warnThrottled("ntcp-send-finisher-saturated",
                               "NTCP Send Finisher saturated -> Running the send completion inline");
            _transport.afterSend(msg, true, false, msg.getSendTime());
        }
    }

    /** <p>Executor growing and shrinking the finisher pool. */
    private static class CustomThreadPoolExecutor extends ThreadPoolExecutor {
        /**
         * <p>Builds the finisher pool.
         *
         * @param num the threads to start with
         */
        public CustomThreadPoolExecutor(int num) {
            super(num, num, 10_000, TimeUnit.MILLISECONDS,
                  new LinkedBlockingQueue<>(_queueCapacity),
                  new CustomThreadFactory(),
                  new ThreadPoolExecutor.CallerRunsPolicy());
        }
    }

    /** <p>Factory naming the finisher pool's threads. */
    private static class CustomThreadFactory implements ThreadFactory {
        /** <p>Names the finisher's threads. */
        private CustomThreadFactory() {}
        public Thread newThread(Runnable r) {
            Thread rv = Executors.defaultThreadFactory().newThread(r);
            rv.setName(THREAD_NAME_PREFIX + ThreadNames.seq(_count.incrementAndGet()));
            rv.setDaemon(true);
            return rv;
        }
    }

    /**
     * <p>Executes the transport's afterSend callback for the message.
     */
    private class RunnableEvent implements Runnable {
        /** <p>The message whose send finished. */
        private final OutNetMessage _msg;

        /**
         * <p>Builds the event for one finished send.
         *
         * @param msg the message whose send finished
         */
        public RunnableEvent(OutNetMessage msg) {
            _msg = msg;
        }

        public void run() {
            Tuner.adjustHandlerPriority();
            try {
                _transport.afterSend(_msg, true, false, _msg.getSendTime());
            } catch (Exception t) {
                _log.log(Log.CRIT, "afterSend failed", t);
            }
        }
    }
}

package net.i2p.router.transport.ntcp;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.router.RouterContext;
import net.i2p.router.Tuner;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.ThreadNames;

/**
 * <p>Pool of running threads which will transform the next I2NP message into
 * something ready to be transferred over an NTCP connection, including encryption of the data read.
 * Provides efficient message serialization and connection lifecycle coordination.
 * Supports dynamic thread count adjustment via {@link #adjustThreads}.
 *
 * @since 0.9.16 (dynamic resizing since 0.9.70+)
 */
public class Writer {
    /** <p>Logger for the NTCP writer. */
    private final Log _log;
    /** <p>Connections waiting for a runner. */
    private final Set<NTCPConnection> _pendingConnections;
    /** <p>Connections being written by a runner. */
    private final Set<NTCPConnection> _liveWrites;
    /** <p>Connections to write after the live ones. */
    private final Set<NTCPConnection> _writeAfterLive;
    /** <p>The running writer threads. */
    private final CopyOnWriteArrayList<Runner> _runners;
    /** <p>Number of writer threads. */
    private static volatile int _threadCount = SystemVersion.isSlow() ? 2 : Math.max(SystemVersion.getCores() / 2, 3);
    /** <p>Fewest writer threads allowed. */
    private static final int MIN_THREADS = 2;
    /** <p>Most writer threads allowed. */
    private static final int MAX_THREADS = 16;
    /** <p>Numbers for the writer threads, harvested back when a runner stops. */
    private static final ThreadNames.Pool _threadNames = new ThreadNames.Pool();
    /**
     * <p>Stem of every writer thread's name. The Tuner attributes CPU time to
     * transport stages by matching live thread names against this stem, and it
     * scales this pool from that figure, so the stem here and the Tuner's stage
     * table are one fact, not two that can drift.
     *
     * @since 0.9.72+
     */
    public static final String THREAD_NAME_PREFIX = "NTCPTX";
    /** <p>Tracks how many runner threads are actively processing (not parked). */
    private final AtomicInteger _activeCount = new AtomicInteger();

    /**
     * <p>Writer thread pool for the given context.
     *
     * @param ctx the router context whose log manager supplies this pool's logger
     */
    public Writer(RouterContext ctx) {
        _log = ctx.logManager().getLog(getClass());
        _pendingConnections = new LinkedHashSet<>(128);
        _runners = new CopyOnWriteArrayList<>();
        _liveWrites = new HashSet<>(16);
        _writeAfterLive = new HashSet<>(16);
    }

    /**
     * <p>Writer thread count.
     *
     * @return the configured number of writer threads, always within
     *         MIN_THREADS to MAX_THREADS
     */
    public static int getThreadCount() { return _threadCount; }

    /**
     * <p>Number of threads currently processing (not parked).
     *
     * @return how many of the pooled writer threads are running rather than
     *         parked waiting for a connection
     */
    public int getActiveCount() { return _activeCount.get(); }

    /**
     * <p>Writer pool utilization as a ratio (0.0-1.0).
     * NaN if no writers are active (pool not started).
     *
     * @return the fraction of the pooled writer threads that are running rather than parked
     */
    public double getUtilization() {
        int size = _runners.size();
        return size > 0 ? (double) _activeCount.get() / size : Double.NaN;
    }

    /**
     * <p>Writer thread count, bounded by MIN_THREADS-MAX_THREADS.
     *
     * @param count the requested thread count, clamped into the MIN_THREADS to
     *              MAX_THREADS range before being stored
     */
    public static void setThreadCount(int count) { _threadCount = Math.max(MIN_THREADS, Math.min(MAX_THREADS, count)); }

    /**
     * <p>Starts the given number of writer threads.
     *
     * @param numWriters how many additional writer threads to spin up; each one
     *                   is added to the pool without stopping or replacing an existing runner
     */
    public synchronized void startWriting(int numWriters) {
        for (int i = 1; i <= numWriters; i++) {
            startRunner();
        }
    }

    /** <p>Starts one more writer thread if needed. */
    private void startRunner() {
        Runner r = new Runner();
        _runners.add(r);
        _threadNames.i2pThread(r, THREAD_NAME_PREFIX).start();
    }

    /**
     * <p>Dynamically adjust thread count to match the target.
     * @since 0.9.70+
     */
    public void adjustThreads() {
        int target = _threadCount;
        int current = _runners.size();
        if (target > current) {
            for (int i = current; i < target; i++) {
                startRunner();
            }
        } else if (target < current) {
            for (int i = current - 1; i >= target; i--) {
                Runner r = _runners.remove(i);
                r.stop();
            }
            synchronized (_pendingConnections) {
                _writeAfterLive.clear();
                _pendingConnections.notifyAll();
            }
        }
    }

    /** <p>Stops all writer threads. */
    public synchronized void stopWriting() {
        while (!_runners.isEmpty()) {
            Runner r = _runners.remove(0);
            r.stop();
        }
        synchronized (_pendingConnections) {
            _writeAfterLive.clear();
            _pendingConnections.notifyAll();
        }
    }

    /**
     * <p>Registers a connection to be written. High-frequency per-buffer path.
     *
     * @param con the connection whose next outbound buffer must be serialized
     *            and sent by this pool
     * @param source a caller-supplied label naming the code that requested the
     *               write, used only for debug logging
     */
    public void wantsWrite(NTCPConnection con, String source) {
        boolean already = false;
        boolean pending = false;
        synchronized (_pendingConnections) {
            if (_liveWrites.contains(con)) {
                _writeAfterLive.add(con);
                already = true;
            } else {
                pending = _pendingConnections.add(con);
                // Single wakeup is sufficient: the awakened runner drains the
                // queue until empty before waiting again, and every runner
                // re-checks the queue on loop re-entry, so a lost notify cannot
                // strand a queued connection.
                _pendingConnections.notify();
            }
        }
        if (_log.shouldDebug())
            _log.debug("Wants write -> " + (already ? "Already live" : "Not live") +
                       (pending ? " * Added to pending" : " * Not added") +
                       " * Source: " + source + " * " + con.shortTag());
    }

    /**
     * <p>Removes a closed connection from the queues.
     *
     * @param con the connection that has closed and must no longer be drained
     *            or written
     */
    public void connectionClosed(NTCPConnection con) {
        synchronized (_pendingConnections) {
            _writeAfterLive.remove(con);
            _pendingConnections.remove(con);
            // necessary?
            _pendingConnections.notifyAll();
        }
    }

    /**
     * <p>Hands back to the pool a connection a runner is giving up before it is
     * done with it, so another runner takes it up.
     * <p>A runner stopped by {@link #adjustThreads()} or {@link #stopWriting()}
     * leaves its loop still holding the connection it was writing. That
     * connection came out of {@link #_pendingConnections} and is in
     * {@link #_liveWrites}, so {@link #wantsWrite} parks any later request in
     * {@link #_writeAfterLive} rather than queueing it - and a shrink clears that
     * set, so the intent to keep writing it is gone as well. Without this the
     * connection is written again only if it happens to ask after the runner is
     * already gone, and {@link #_liveWrites} keeps an entry no runner owns for the
     * life of the connection. One that closed meanwhile is harmless, as
     * {@link NTCPConnection#prepareNextWrite} returns at once.
     *
     * @param con the connection the stopping runner no longer owns
     * @since 0.9.72+
     */
    void handBack(NTCPConnection con) {
        synchronized (_pendingConnections) {
            _liveWrites.remove(con);
            _pendingConnections.add(con);
            // Single wakeup, as in wantsWrite(): the awakened runner drains the
            // queue until it is empty before waiting again.
            _pendingConnections.notify();
        }
    }

    /** <p>Thread writing the assigned connections. */
    private class Runner implements Runnable {

        /** <p>A scratch space to serialize and encrypt messages. */
        private final NTCPConnection.PrepBuffer _prepBuffer;

        /** <p>True to stop the runner after the current pass. */
        private volatile boolean _stop;

        /** <p>Writer runner with its own scratch buffer. */
        public Runner() {
            _prepBuffer = new NTCPConnection.PrepBuffer();
        }

        /** <p>Stops this runner. */
        public void stop() { _stop = true; }

        /** <p>Writer processing loop. */
        public void run() {
            if (_log.shouldInfo()) _log.info("Starting writer");
            NTCPConnection con = null;
            while (!_stop) {
                Tuner.adjustHandlerPriority();
                try {
                    synchronized (_pendingConnections) {
                        boolean keepWriting = (con != null) && _writeAfterLive.remove(con);
                        if (keepWriting) {
                            // keep on writing the same one
                            if (_log.shouldDebug())
                                _log.debug("Keep writing on the same connection: " + con);
                        } else {
                            _liveWrites.remove(con);
                            con = null;
                            if (_pendingConnections.isEmpty()) {
                                if (_log.shouldDebug())
                                    _log.debug("Done writing, but nothing pending -> Waiting");
                                _pendingConnections.wait();
                            } else {
                                Iterator<NTCPConnection> iter = _pendingConnections.iterator();
                                if (iter.hasNext()) {
                                    con = iter.next();
                                    iter.remove();
                                    _liveWrites.add(con);
                                } else {
                                    con = null;
                                }
                                if (_log.shouldDebug())
                                    _log.debug("Switch to writing on: " +
                                               (con != null ? con.shortTag() : "none, the queue emptied first"));
                            }
                        }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                if (!_stop && (con != null)) {
                    _activeCount.incrementAndGet();
                    try {
                        if (_log.shouldDebug())
                            _log.debug("Prepare next write on: " + con.shortTag());
                        _prepBuffer.init();
                        con.prepareNextWrite(_prepBuffer);
                    } catch (RuntimeException re) {
                        _log.log(Log.CRIT, "Error in the ntcp writer on " + con, re);
                    } finally {
                        _activeCount.decrementAndGet();
                    }
                }
            }
            // A stop can land while this runner still owns a connection, so hand
            // it back before the thread ends.
            if (con != null)
                handBack(con);
            if (_log.shouldInfo()) _log.info("Stopping writer");
        }
    }
}

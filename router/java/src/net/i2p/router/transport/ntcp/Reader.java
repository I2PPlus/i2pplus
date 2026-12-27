package net.i2p.router.transport.ntcp;

import java.nio.ByteBuffer;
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
 * <p>Pool of running threads which will process any read bytes on any of the
 * NTCPConnections, including decryption of the data read, connection
 * handshaking, parsing bytes into I2NP messages, etc.
 * Provides efficient buffer management and connection lifecycle coordination.
 * Supports dynamic thread count adjustment via {@link #adjustThreads}.
 *
 * @since 0.9.16 (dynamic resizing since 0.9.70+)
 */
public class Reader {
    /** <p>Logger for the NTCP reader. */
    private final Log _log;
    /** <p>The router context. */
    private final RouterContext _context;

    /** <p>Connections waiting for a runner. */
    private final Set<NTCPConnection> _pendingConnections;
    /** <p>Connections being read by a runner. */
    private final Set<NTCPConnection> _liveReads;
    /** <p>Connections to read after the live ones. */
    private final Set<NTCPConnection> _readAfterLive;
    /** <p>The running reader threads. */
    private final CopyOnWriteArrayList<Runner> _runners;
    /** <p>Number of reader threads. */
    private static volatile int _threadCount = SystemVersion.isSlow() ? 2 : Math.max(SystemVersion.getCores() / 2, 3);
    /** <p>Fewest reader threads allowed. */
    private static final int MIN_THREADS = 2;
    /** <p>Most reader threads allowed. */
    private static final int MAX_THREADS = 16;
    /** <p>Numbers for the reader threads, harvested back when a runner stops. */
    private static final ThreadNames.Pool _threadNames = new ThreadNames.Pool();
    /**
     * <p>Stem of every reader thread's name. The Tuner attributes CPU time to
     * transport stages by matching live thread names against this stem, and it
     * scales this pool from that figure, so the stem here and the Tuner's stage
     * table are one fact, not two that can drift.
     *
     * @since 0.9.72+
     */
    public static final String THREAD_NAME_PREFIX = "NTCPRX";
    /** <p>Tracks how many runner threads are actively processing (not parked). */
    private final AtomicInteger _activeCount = new AtomicInteger();

    /**
     * <p>Reader thread pool for the given context.
     * @param ctx the router context supplying the log and the clock
     */
    public Reader(RouterContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(getClass());
        _pendingConnections = new LinkedHashSet<>(16);
        _runners = new CopyOnWriteArrayList<>();
        _liveReads = new HashSet<>(16);
        _readAfterLive = new HashSet<>(16);
    }

    /**
     * <p>Reader thread count.
     * @return the target number of reader threads, 2 to 16
     */
    public static int getThreadCount() { return _threadCount; }

    /**
     * <p>Number of threads currently processing (not parked).
     * @return the count of runners that are inside the read loop
     */
    public int getActiveCount() { return _activeCount.get(); }

    /**
     * <p>Reader pool utilization as a ratio (0.0-1.0).
     * NaN if no runners are active (pool not started).
     *
     * @return the utilization as a ratio from 0.0 to 1.0, or NaN if no runners are active
     */
    public double getUtilization() {
        int size = _runners.size();
        return size > 0 ? (double) _activeCount.get() / size : Double.NaN;
    }
    /**
     * <p>Reader thread count, bounded by MIN_THREADS-MAX_THREADS.
     * @param count the requested target, clamped into the range 2 to 16
     */
    public static void setThreadCount(int count) { _threadCount = Math.max(MIN_THREADS, Math.min(MAX_THREADS, count)); }

    /**
     * <p>Starts the given number of reader threads.
     * @param numReaders how many runners to add to those already started
     */
    public synchronized void startReading(int numReaders) {
        for (int i = 1; i <= numReaders; i++) {
            startRunner();
        }
    }

    /** <p>Starts one more reader thread if needed. */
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
            // stop excess runners (last N)
            for (int i = current - 1; i >= target; i--) {
                Runner r = _runners.remove(i);
                r.stop();
            }
            synchronized (_pendingConnections) {
                _readAfterLive.clear();
                _pendingConnections.notifyAll();
            }
        }
    }

    /** <p>Stop all reader threads. */
    public synchronized void stopReading() {
        while (!_runners.isEmpty()) {
            Runner r = _runners.remove(0);
            r.stop();
        }
        synchronized (_pendingConnections) {
            _readAfterLive.clear();
            _pendingConnections.notifyAll();
        }
    }

    /**
     * <p>Registers a connection to be read. High-frequency per-buffer path.
     * @param con the connection with data waiting to be read
     */
    public void wantsRead(NTCPConnection con) {
        boolean already = false;
        synchronized (_pendingConnections) {
            if (_liveReads.contains(con)) {
                _readAfterLive.add(con);
                already = true;
            } else {
                _pendingConnections.add(con);
                // Single wakeup is sufficient: the awakened runner drains the
                // queue until empty before waiting again, and every runner
                // re-checks the queue on loop re-entry, so a lost notify cannot
                // strand a queued connection.
                _pendingConnections.notify();
            }
        }
        if (_log.shouldDebug())
            _log.debug("Wants read -> " + (already ? "Already live" : "Not live") + " * " + con.shortTag());
    }

    /**
     * <p>Removes a closed connection from the queues.
     * @param con the connection to drop from the pending and read-after-live queues
     */
    public void connectionClosed(NTCPConnection con) {
        synchronized (_pendingConnections) {
            _readAfterLive.remove(con);
            _pendingConnections.remove(con);
            _pendingConnections.notifyAll();
        }
    }

    /**
     * <p>Hands back to the pool a connection a runner is giving up before it is
     * done with it, so another runner takes it up.
     * <p>A runner stopped by {@link #adjustThreads()} or {@link #stopReading()}
     * leaves its loop still holding the connection it was reading. That connection
     * came out of {@link #_pendingConnections} and is in {@link #_liveReads}, so
     * {@link #wantsRead} parks any later request in {@link #_readAfterLive} rather
     * than queueing it - and a shrink clears that set, so the intent to keep
     * reading it is gone as well. Without this the connection is read again only
     * if it happens to ask after the runner is already gone, and
     * {@link #_liveReads} keeps an entry no runner owns for the life of the
     * connection.
     *
     * @param con the connection the stopping runner no longer owns
     * @since 0.9.72+
     */
    void handBack(NTCPConnection con) {
        synchronized (_pendingConnections) {
            _liveReads.remove(con);
            _pendingConnections.add(con);
            // Single wakeup, as in wantsRead(): the awakened runner drains the
            // queue until it is empty before waiting again.
            _pendingConnections.notify();
        }
    }

    /** <p>Thread reading the assigned connections. */
    private class Runner implements Runnable {
        /** <p>True to stop the runner after the current pass. */
        private volatile boolean _stop;

        /** <p>Builds a reader runner thread. */
        public Runner() {
            // Intentionally empty - default constructor
        }

        /** <p>Asks the runner to stop. */
        public void stop() { _stop = true; }

        public void run() {
            if (_log.shouldInfo()) _log.info("Starting NTCP Reader");
            NTCPConnection con = null;
            while (!_stop) {
                Tuner.adjustHandlerPriority();
                try {
                    synchronized (_pendingConnections) {
                        boolean keepReading = (con != null) && _readAfterLive.remove(con);
                        if (keepReading) { /* ignored */ } // keep on reading the same one
                        else {
                            if (con != null) {
                                _liveReads.remove(con);
                                con = null;
                            }
                            if (_pendingConnections.isEmpty()) {_pendingConnections.wait();}
                            else {
                                int queueSize = _pendingConnections.size();
                                Iterator<NTCPConnection> iter = _pendingConnections.iterator();
                                con = iter.next();
                                iter.remove();
                                _liveReads.add(con);
                                _context.statManager().addRateData("ntcp.readQueueSize", queueSize, queueSize);
                            }
                        }
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                if (!_stop && (con != null) ) {
                    if (_log.shouldDebug())
                        _log.debug("Begin read for " + con.shortTag());
                    _activeCount.incrementAndGet();
                    try {
                        try {
                            processRead(con);
                        } catch (IllegalStateException ise) {
                            // FailedEstablishState.receive() (race - see below)
                            if (_log.shouldWarn())
                                _log.warn("Processing NTCP read failed -> Trying again on next pass" +
                                          " * " + con.shortTag() + Log.errorWords(ise));
                        } catch (IllegalArgumentException iae) {
                            // Probably a race with a cancelled key: the buffer was
                            // drained past the position this read asks for, so the
                            // heap buffer rejects the position. The row names the
                            // connection; the frame it came from is this loop.
                            if (_log.shouldWarn()) {_log.warn("Processing NTCP read failed -> " +
                                          "Trying again on next pass * " + con.shortTag() +
                                          Log.errorWords(iae));}
                        } catch (RuntimeException re) {_log.error("Processing NTCP read failed", re);}
                    } finally {
                        _activeCount.decrementAndGet();
                    }
                    if (_log.shouldDebug()) {_log.debug("End read for " + con.shortTag());}
                }
            }
            // A stop can land while this runner still owns a connection, so hand
            // it back before the thread ends.
            if (con != null)
                handBack(con);
            if (_log.shouldInfo()) {_log.info("Stopping NTCP Reader");}
        }
    }

    /**
     * <p>Process everything read.
     * Return read buffers back to the pool as we process them.
     *
     * @param con the connection whose read buffers are processed, ignored if null
     */
    private void processRead(NTCPConnection con) {
        if (con == null) {
            if (_log.shouldWarn()) _log.warn("No connection to read from -> Skipping the read pass");
            return;
        }
        ByteBuffer buf = null;
        while(true) {
            synchronized(con) {
                if (con.isClosed()) {return;}
                if (con.isEstablished()) {break;}
            }
            if ((buf = con.getNextReadBuf()) == null) {return;}
            EstablishState est = con.getEstablishState();
            if (est == null) {
                if (_log.shouldWarn())
                    _log.warn("EstablishState missing mid-handshake -> Closing connection" +
                              "\n* " + con.shortTag());
                EventPumper.releaseBuf(buf);
                con.close();
                return;
            }

            if (est.isComplete()) {
                synchronized(con) {
                    if (con.isEstablished()) {
                        EventPumper.releaseBuf(buf);
                        break;
                    }
                }
                // Not yet established; release the buffer before retrying so we
                // don't orphan it back to nowhere on the next getNextReadBuf().
                EventPumper.releaseBuf(buf);
                continue;
            }
            try {
                est.receive(buf);
            } catch (NullPointerException npe) {
                // ERROR, and the trace stays with it: an NPE here is a bug, and its
                // frames are what locate the null. EstablishState has no toString(), so
                // the connection tag is what names the peer - the state object printed
                // an identity hash.
                _log.error("Null pointer during the handshake -> Closing connection" +
                           "\n* " + con.shortTag(), npe);
                con.close();
                return;
            } catch (IllegalStateException ise) {
                // Every establish state throws with the words for what went wrong, and
                // the frames below here are all reader harness, so log the words and
                // the state, not the trace. A wrapped cause's words go on their own
                // line, since nothing else prints them.
                if (_log.shouldWarn()) {
                    String reason = ise.getMessage();
                    if (reason == null)
                        reason = "Illegal state during handshake";
                    Throwable cause = ise.getCause();
                    String why = cause != null ? cause.getMessage() : null;
                    _log.warn(reason + " -> Closing connection" +
                              "\n* " + con.shortTag() +
                              (why != null ? " * Error: " + why : ""));
                }
                con.close();
                return;
            } finally {
                // One release on every way out of the receive, including the two
                // returns above and anything that escapes: a buffer not handed
                // back here becomes garbage, and the next reader allocates
                // another 8 KiB in its place.
                EventPumper.releaseBuf(buf);
            }
            if (est.isCorrupt()) {
                String reason = est.getFailReason();
                if (reason == null) { reason = "Unknown failure"; }
                con.closeOnTimeout("EstablishState corrupt: " + reason, null);
                return;
            }
            // EstablishState is responsible for passing "extra" data to the con
        }
        while (!con.isClosed() && (buf = con.getNextReadBuf()) != null) {
            // decrypt the data and push it into an i2np message
            try {
                con.recvEncryptedI2NP(buf);
            } catch (NullPointerException npe) {
                // The trace stays: an NPE in the decrypt path is a bug, and its frames
                // are what locate the null. The message names the activity, not the
                // exception class - the class is printed with the trace anyway.
                _log.error("Decrypting an I2NP message failed -> Closing connection" +
                           "\n* " + con, npe);
                con.close();
                if (buf != null) EventPumper.releaseBuf(buf);
                return;
            } catch (IllegalStateException ise) {
                if (_log.shouldWarn()) {
                    if (notEstablishedFailure(ise)) {
                        // One line and no trace: NTCPConnection throws this from a
                        // single line when the read state is cleared while a read is
                        // already in flight - a race with the close, not a fault - and
                        // the eleven frames under it name nothing but the reader
                        // thread's own stack.
                        _log.warn(notEstablishedRow(con.shortTag()));
                    } else {
                        // Thrown from deeper inside the receive. Its class and its own
                        // words take the place of a trace: the frames under any of them
                        // are the same reader harness, and a stack is not something a
                        // reader can act on at WARN.
                        String why = ise.getMessage();
                        String label = ise.getClass().getSimpleName();
                        _log.warn("Decrypting an I2NP message failed -> Closing connection" +
                                  "\n* " + con.shortTag() + " * Error: " + label +
                                  (why != null ? ": " + why : ""));
                    }
                }
                con.close();
                if (buf != null) EventPumper.releaseBuf(buf);
                return;
            }
            EventPumper.releaseBuf(buf);
        }
    }

    /**
     * <p>Whether an IllegalStateException out of {@link NTCPConnection#recvEncryptedI2NP}
     * is the known race rather than a fault: the connection's read state is cleared
     * while a read of that same connection is already in flight, and the connection
     * throws from that one check.
     *
     * <p>Static and package-visible so the decision can be tested without a socket.
     *
     * @param ise the exception caught around the decrypt call, never null
     * @return true when the connection simply stopped being established
     * @since 0.9.72+
     */
    static boolean notEstablishedFailure(IllegalStateException ise) {
        return NTCPConnection.NOT_ESTABLISHED.equals(ise.getMessage());
    }

    /**
     * <p>The one line for a decrypt that found no read state behind its connection.
     * <p>The connection is named on its own row by {@link NTCPConnection#shortTag()},
     * the one-line form: the full connection report adds four rows of counters, and a
     * row that fires per read cannot spend four rows of log on one read.
     *
     * @param connection the connection as its one-line tag, never null
     * @return the row, event and outcome first, the connection on a continuation line
     * @since 0.9.72+
     */
    static String notEstablishedRow(String connection) {
        return "Decrypting an I2NP message failed -> Not established, closing the connection" +
               "\n* " + connection;
    }
}

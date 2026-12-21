package net.i2p.client.streaming.impl;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import net.i2p.I2PAppContext;
import net.i2p.stat.RateConstants;
import net.i2p.stat.StatManager;
import net.i2p.util.Log;
import net.i2p.util.ThreadNames;

/**
 * <p>Dispatch inbound stream packets to a small pool of single-threaded shard
 * workers, so a slow or hostile connection no longer stalls the session
 * notifier thread for every other connection on the same destination.
 * <p>
 * Ordering: {@link #shardFor} maps a connection's inbound stream id to
 * exactly one worker, and each worker drains its queue FIFO, so all packets
 * of a given connection are handled by one thread in arrival order.  Only
 * packets for different connections run in parallel.
 * <p>
 * Back-pressure: the per-shard queue is bounded.  When it is full the
 * producer ({@code PacketHandler} on the session notifier thread) waits
 * briefly for space instead of dropping or reordering; this reproduces the
 * blocking behaviour of the old fully synchronous path, but only for the
 * saturated connection's shard.
 * <p>
 * Live resize: the router's Tuner can change the worker count at runtime via
 * {@link #resizeAll}, which applies the Tuner's global default to every live
 * manager.  A resize is guarded by the dispatcher's write lock so no dispatch
 * is in flight while the shard array is rebuilt; each old shard is drained to
 * idle before its worker is retired, so every connection stays on exactly one
 * thread with no reordering and no dropped packets.
 * <p>
 * SYN / unknown-stream establishment is intentionally not offloaded; it
 * continues on the notifier thread and the {@link ConnectionHandler}.
 * Shutdown replaces the synchronous path once more: {@link #shutdown}
 * stops the workers and frees any queued-but-unprocessed packets without
 * leaving the notifier thread blocked.
 *
 * @since 0.9.71
 */
class PacketDispatcher {

    /** <p>All live dispatchers, so the Tuner can resize every manager at once. */
    private static final Set<PacketDispatcher> _live = ConcurrentHashMap.newKeySet();

    /**
     * <p>Process one dispatched (connection, packet) pair.  Implemented by
     * {@link PacketHandler#receiveKnownConnection}; the implementation must
     * consume the packet's payload exactly once.
     */
    interface PacketProcessor {
        /**
         * <p>Process the packet.
         * @param con the connection the packet belongs to, may be null in tests
         * @param packet the packet to process
         */
        void process(Connection con, Packet packet);
    }

    /** <p>Queue element: keeps the already-resolved connection with its packet. */
    static final class Entry {
        /** <p>The connection the packet belongs to, resolved before queueing. */
        final Connection con;
        /** <p>The packet to process, payload still held until it is drained. */
        final Packet packet;

        /**
         * <p>Pairs the two so a retired shard can free the payload on its own.
         *
         * @param con the connection the packet belongs to, null if unmatched
         * @param packet the packet to process
         */
        Entry(Connection con, Packet packet) {
            this.con = con;
            this.packet = packet;
        }
    }

    /**
     * <p>Guards the shard array.  Dispatch holds the read lock, one reader in
     * practice — a single notifier thread — so it is uncontended on the hot
     * path. Resize and shutdown hold the write lock, excluding every dispatch
     * while the array is rebuilt, an old worker retired, or the dispatcher
     * stopped.
     */
    private final ReentrantReadWriteLock _lock = new ReentrantReadWriteLock();

    /** <p>Most packets in the dispatcher queue. */
    private final int _queueCapacity;
    /** <p>The processor handling the packets. */
    private final PacketProcessor _processor;
    /** <p>The app context. */
    private final I2PAppContext _context;
    /** <p>The log for the dispatcher. */
    private final Log _log;
    /** <p>The threads processing the packets. */
    private volatile Worker[] _workers;
    /** <p>True while the dispatcher runs. */
    private volatile boolean _running = true;

    /**
     * <p>Create and start the shard workers.  Package-visible for unit tests.
     *
     * @param workerCount number of shards, at least 1 (higher values clamped)
     * @param queueCapacity queue size per shard, at least 1 (higher clamped)
     * @param processor not null
     */
    PacketDispatcher(int workerCount, int queueCapacity, PacketProcessor processor) {
        this(workerCount, queueCapacity, processor, null);
    }

    /**
     * <p>Create and start the shard workers.
     *
     * @param workerCount number of shards, at least 1 (higher values clamped)
     * @param queueCapacity queue size per shard, at least 1 (higher clamped)
     * @param processor not null
     * @param context used to record the receive-backlog / queue-depth rates,
     *                may be null in tests (stats disabled)
     */
    PacketDispatcher(int workerCount, int queueCapacity, PacketProcessor processor, I2PAppContext context) {
        _context = context;
        _log = context != null ? context.logManager().getLog(PacketDispatcher.class) : null;
        _queueCapacity = Math.max(1, queueCapacity);
        _processor = processor;
        _workers = newWorkers(Math.max(1, workerCount));
        if (context != null) {
            registerStats(context.statManager());
        }
        _live.add(this);
    }

    /**
     * <p>Register the two stats this class reports. Out of the constructor so
     * {@link StreamStats} can register the whole streaming family from the router,
     * before any client app starts.
     * <p>The lookup guard is the shape this code has always had. StatManager keeps
     * the first definition of a name either way, so a second dispatcher cannot
     * restate the periods; the guard only says so where it is read.
     *
     * @param sm stat manager to register with, non-null
     * @since 0.9.72+
     */
    static void registerStats(StatManager sm) {
        if (sm.getRate("stream.receiveBacklogged") == null) {
            sm.createRequiredRateStat("stream.receiveBacklogged",
                                      "Producers blocked on a full receive shard queue (count)",
                                      "Stream", new long[] { RateConstants.ONE_MINUTE, RateConstants.ONE_HOUR });
        }
        if (sm.getRate("stream.receiveQueueDepth") == null) {
            sm.createRequiredRateStat("stream.receiveQueueDepth",
                                      "Inbound receive shard queue depth at dispatch (count)",
                                      "Stream", new long[] { RateConstants.ONE_MINUTE, RateConstants.ONE_HOUR });
        }
    }

    /**
     * <p>Route (con, packet) to the shard owning the connection and return
     * promptly. Wait for space only while that shard's queue is full.  Records
     * the target shard's queue depth and any producer-blind back-pressure.
     * <p>The 1ms back-pressure wait runs OUTSIDE the read lock: a saturated
     * shard must not pin the lock, or {@link #shutdown} / {@link #resize(int)},
     * which need the write lock to flip {@code _running} or rebuild the shard
     * array, would deadlock exactly when a worker is stuck behind a full
     * queue. The shard is therefore re-resolved each iteration, so an entry
     * offered across a resize lands on the shard's <em>current</em> worker —
     * a resize drains each old shard to idle before swapping, so ordering is
     * still preserved. A worker retired in the gap between picking it and
     * handing the entry over refuses the handoff rather than keeping it in a
     * queue nothing will drain again, and the shard is resolved once more.
     *
     * @param sendStreamId the connection's inbound stream id (shard key)
     * @param con the resolved connection, passed through to the processor
     * @param packet the packet to process
     * @throws InterruptedException if interrupted while waiting for queue space
     */
    void dispatch(long sendStreamId, Connection con, Packet packet) throws InterruptedException {
        Entry e = new Entry(con, packet);
        while (true) {
            Worker w;
            _lock.readLock().lock();
            try {
                if (!_running) {
                    packet.releasePayload();
                    return;
                }
                w = _workers[shardFor(sendStreamId, _workers.length)];
                if (_context != null) {
                    _context.statManager().addRateData("stream.receiveQueueDepth", w._queue.size());
                }
            } finally {
                _lock.readLock().unlock();
            }
            if (w.offer(e)) {
                return;
            }
            // Refused - the shard was retired between the lookup and the
            // handoff. Wait for any resize / shutdown holding the write lock,
            // then re-resolve: resize() installs the replacement before
            // retiring the old workers, and shutdown() clears _running first,
            // so while _running is true every worker in the array is live.
            _lock.readLock().lock();
            try {
                if (!_running) {
                    packet.releasePayload();
                    return;
                }
            } finally {
                _lock.readLock().unlock();
            }
            if (_context != null) {
                _context.statManager().addRateData("stream.receiveBacklogged", 1);
            }
            Thread.sleep(1);
        }
    }

    /**
     * <p>Rebuild the shard array at a new size.  Takes the write lock, so no
     * dispatch is in flight. Each old shard is drained to idle, queue empty
     * and no entry mid-process, before its worker is retired and the new
     * workers take over.  A no-op when the size is unchanged.
     *
     * @param n the new worker count, at least 1 (lower values clamped)
     */
    void resize(int n) {
        final int target = Math.max(1, n);
        _lock.writeLock().lock();
        try {
            if (target == _workers.length) {return;}
            Worker[] old = _workers;
            try {
                for (Worker w : old) {w.awaitIdle();}
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
            _workers = newWorkers(target);
            for (Worker w : old) {w.retire();}
        } finally {
            _lock.writeLock().unlock();
        }
    }

    /**
     * <p>Resize every live dispatcher to the Tuner's current default, so existing
     * managers (not just ones created afterwards) follow the tunable value.
     *
     * @param n the new worker count, at least 1 (lower values clamped)
     * @since 0.9.71+
     */
    static void resizeAll(int n) {
        for (PacketDispatcher d : _live) {d.resize(n);}
    }

    /**
     * <p>Stop the workers and free queued-but-unprocessed packets.  Idempotent;
     * after shutdown, {@link #dispatch} becomes a no-op.
     */
    void shutdown() {
        _lock.writeLock().lock();
        try {
            _running = false;
            for (Worker w : _workers) {w.retire();}
            _live.remove(this);
        } finally {
            _lock.writeLock().unlock();
        }
    }

    /**
     * <p>Current worker count (shard array length).  Package-visible for tests.
     * @return the current worker count, &gt;= 1
     */
    int getWorkerCount() { return _workers.length; }

    /**
     * <p>Build and start the shard array of the given size.
     *
     * @param n the number of worker shards to create and start
     * @return the started workers, in shard order
     */
    private Worker[] newWorkers(int n) {
        Worker[] w = new Worker[n];
        for (int i = 0; i < n; i++) {
            w[i] = new Worker(i, _queueCapacity, _processor);
        }
        for (Worker worker : w) {worker.start();}
        return w;
    }

    /**
     * <p>Deterministic, in-range shard index for a connection's inbound stream id.
     * <p>
     * The id is masked to 31 bits so the result is always non-negative even if
     * the id space wraps. Inbound stream ids are unique per live connection
     * within a manager, giving a stable and thus order-preserving mapping.
     *
     * @param sendStreamId inbound stream id, &gt; 0 for known connections
     * @param nThreads number of shards, &gt;= 1
     * @return 0..nThreads-1
     * @since 0.9.71
     */
    static int shardFor(long sendStreamId, int nThreads) {
        if (nThreads <= 1) {return 0;}
        return (int) ((sendStreamId & 0x7fffffffL) % nThreads);
    }

    /** <p>One worker drains its own bounded queue; started in the dispatcher ctor. */
    class Worker extends Thread {
        /** <p>The packets waiting for this worker. */
        private final LinkedBlockingQueue<Entry> _queue;
        /** <p>The processor handling the packets. */
        private final PacketProcessor _processor;
        /**
         * <p>Entries this worker has claimed from its queue and not finished
         * processing yet; raised in the claim block under the worker monitor,
         * so it is nonzero for the whole window in which the worker holds an
         * entry. Read by awaitIdle() to prove the shard is idle.
         * <p>One writer: this worker's own thread raises it and the {@code
         * finally} block of {@code run()} lowers it, so the two compound updates
         * cannot race each other or another thread. The monitor on the raise is
         * there to make the claim atomic with the retire check, not to protect
         * the count.
         */
        volatile int _busy;

        /**
         * <p>Set only while the processor callback is executing. Test hook for
         * parking a worker inside process().
         */
        volatile boolean _inProcess;
        /**
         * <p>Set by retire() before it drains, under the same monitor as offer(),
         * so a handoff either lands before the drain (and is freed by it) or is
         * refused - never accepted into a queue nothing will ever drain again.
         */
        private boolean _retired;

        /**
         * <p>A shard's worker, not started here - the dispatcher starts the whole
         * array at once so a resize can swap the shards over as a unit.
         *
         * @param shard shard index, used only to name the thread
         * @param queueCapacity entries this shard holds before producers wait
         * @param processor how to process an entry, from the dispatcher
         */
        Worker(int shard, int queueCapacity, PacketProcessor processor) {
            super("StrmPkt" + ThreadNames.idx(shard));
            setDaemon(true);
            _queue = new LinkedBlockingQueue<Entry>(queueCapacity);
            _processor = processor;
        }

        /**
         * <p>Hand an entry to this worker, refusing it if the worker has been
         * retired, so a handoff racing with a resize or shutdown cannot park
         * the entry in a queue nothing will drain again.
         *
         * @param e the entry to enqueue
         * @return true if the entry was queued and will be processed
         * @since 0.9.72+
         */
        synchronized boolean offer(Entry e) {
            return !_retired && _queue.offer(e);
        }

        /**
         * <p>Wait until this shard has nothing queued and nothing claimed but
         * unprocessed, so retiring it cannot drop an entry that was already
         * accepted, and cannot retire a worker between taking an entry off
         * the queue and processing it.
         *
         * @throws InterruptedException if interrupted while waiting
         */
        void awaitIdle() throws InterruptedException {
            while (!_queue.isEmpty() || _busy > 0) {
                Thread.sleep(1);
            }
        }

        /** <p>Interrupt the worker and free any queued-but-unprocessed entries. */
        synchronized void retire() {
            _retired = true;
            interrupt();
            Entry e;
            while ((e = _queue.poll()) != null) {
                e.packet.releasePayload();
            }
        }

        /**
         * <p>Drain the shard queue: poll one entry without holding the monitor
         * (so producers are never blocked behind the poll wait), then claim
         * it under the worker monitor — the same monitor as offer() and
         * retire() — so the take-then-process handoff cannot race a resize.
         * Keep running until the dispatcher stops and the queue empties.
         */
        @Override
        public void run() {
            while (_running || !_queue.isEmpty()) {
                Entry e;
                try {
                    e = _queue.poll(50, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    break;
                }
                if (e == null)
                    continue;
                // Claim the entry under the monitor. A resize holds the write
                // lock across awaitIdle() and retire(), so an entry taken
                // between them is caught here: this worker is retired, the
                // entry goes back on the queue, and retire()'s drain frees
                // it. Without the claim, awaitIdle() could pass in the window
                // after poll() returned but before _busy was raised, and the
                // entry would be processed by a thread that no longer owns
                // the shard — or lost.
                synchronized (this) {
                    if (_retired) {
                        // The slot this entry vacated is free again and no
                        // producer can refill it while resize holds the write
                        // lock, so the offer cannot fail; release anyway to
                        // stay safe if that ever changes.
                        if (!_queue.offer(e))
                            e.packet.releasePayload();
                        break;
                    }
                    _busy++;
                }
                _inProcess = true;
                try {
                    _processor.process(e.con, e.packet);
                } catch (RuntimeException re) {
                    // A poisoned entry must not kill this thread: if the
                    // worker died the producer would spin forever on this
                    // full shard queue and stall every connection on the
                    // destination. Release the payload and move on.
                    if (_log != null)
                        _log.warnThrottled("dispatcher-packet-processing-failed",
                                           "Failed processing a received packet on " +
                                           (e.con != null ? e.con.shortLabel() : "an unknown connection") +
                                           " -> Dropped: " + re);
                    e.packet.releasePayload();
                } catch (Throwable t) {
                    // An Error (OOM, StackOverflow) also must not strand the
                    // shard: release the payload first, and the finally block
                    // still clears _busy, so a concurrent resize is not
                    // blocked in awaitIdle() by a worker that is no longer
                    // draining. Then rethrow — the thread dies, but nothing
                    // hangs and no payload leaks.
                    e.packet.releasePayload();
                    if (_log != null && _log.shouldError())
                        _log.error("Fatal error processing receive packet -> shard worker stopping", t);
                    throw t;
                } finally {
                    _inProcess = false;
                    _busy--;
                }
            }
        }
    }
}

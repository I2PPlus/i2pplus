package net.i2p.router.tunnel;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.data.Hash;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import net.i2p.util.SimpleTimer2;
import net.i2p.util.ThreadNames;

/**
 * <p>
 * TunnelGatewayPumper runs a pool of threads that process PumpedTunnelGateway instances which need
 * messages pushed through preprocessing and sending.
 * <p>
 * This class is thread-safe and designed to manage concurrent producers (calling wantsPumping)
 * and multiple consumer threads (pumper threads).
 * <p>
 * Shutdown coordination:
 * - The {@link #stopPumping()} method sets a stop flag and enqueues a special poison pill for each thread.
 * - Threads detect the poison pill and exit cleanly.
 * - Threads are interrupted and joined to ensure complete termination.
 * <p>
 * Thread safety notes:
 * - Uses a LinkedBlockingQueue with bounded capacity for backpressure.
 * - The Tuner resizes that queue by replacing the object; pump threads wait on
 *   the queue they read and re-read the field every QUEUE_RECHECK_MS, so a
 *   resize reaches threads that were already waiting.
 * - Uses a concurrent Set to track backlogged gateways for requeueing.
 * - Non-blocking offer() with timeout prevents I2CP reader stalls.
 * - Gateway drops are tracked via {@code tunnel.pumperQueueFull} stat.
 */
class TunnelGatewayPumper implements Runnable {
    /** <p>The router context. */
    private final RouterContext _context;
    /** <p>Logger for the gateway pumper. */
    private final Log _log;

    /** <p>Gateways waiting for a pump thread, a dynamically resizable queue. */
    private volatile BlockingQueue<PumpedTunnelGateway> _wantsPumping;

    /** <p>Gateways already in the wants queue. */
    private final Set<PumpedTunnelGateway> _inQueue;

    /** <p>Gateways whose sends are falling behind, waiting to be requeued. */
    private final Set<PumpedTunnelGateway> _backlogged;

    /** <p>The running pump threads. */
    private final List<Thread> _threads;

    /** <p>Tracks how many pumper threads are actively processing (not parked on take()). */
    private final AtomicInteger _activeCount = new AtomicInteger();

    /** <p>True to stop the pump threads. */
    private volatile boolean _stop;

    /** <p>Capacity of the wants queue. */
    private static volatile int _queueCapacity;
    /** <p>Smallest wants queue capacity the Tuner may ask for. */
    private static final int MIN_QUEUE_CAPACITY = 64;
    /** <p>Largest wants queue capacity the Tuner may ask for. */
    private static final int MAX_QUEUE_CAPACITY = 4096;
    /** <p>Most pump threads allowed. */
    private static volatile int _maxPumpers;

    /** <p>Numbers for the pump threads, harvested back when a pump stops. */
    private static final ThreadNames.Pool _threadNames = new ThreadNames.Pool();

    /** <p>Running instance for dynamic resize from Tuner. */
    private static volatile TunnelGatewayPumper _instance;

    /** <p>Pump threads running now. */
    private volatile int _pumpers;

    /**
     * <p>Wait time to requeue a backlogged gateway to allow task processing to catch up.
     */
    private static volatile long _requeueTime;

    /**
     * <p>Max time to wait for pumper queue space before dropping the request.
     * Prevents blocking the I2CP reader thread indefinitely.
     */
    private static final long OFFER_TIMEOUT_MS = 50;

    /**
     * <p>Max time a pump thread waits for a gateway before going back to the field
     * for the queue to wait on. A resize replaces the queue object, so a thread
     * waiting on the old one is not woken by a gateway offered to the new one,
     * and this is how long that can go on. It is also how often an idle thread
     * wakes up for nothing, which is why it is not smaller.
     */
    private static final long QUEUE_RECHECK_MS = 250;

    static {
        int cores = SystemVersion.getCores();
        long maxMem = SystemVersion.getMaxMemory();

        // Scale pumpers: 25% of cores, min 2, max 6
        int calculatedPumps = Math.max(2, cores / 4);
        if (SystemVersion.isSlow()) {
            _maxPumpers = 2;
        } else {
            _maxPumpers = Math.min(6, calculatedPumps);
        }

        // Scale queue capacity based on memory: much larger defaults for throughput
        if (maxMem < 256 * 1024 * 1024L) {
            _queueCapacity = 256;
        } else if (maxMem < 512 * 1024 * 1024L) {
            _queueCapacity = 512;
        } else {
            _queueCapacity = 1024;
        }

        // Scale requeue time inversely with cores: faster requeue with more cores
        _requeueTime = Math.max(25, 100 - (cores * 5));
    }

    /**
     * <p>The current pumper queue capacity.
     * @return the queue capacity
     * @since 0.9.70+
     */
    public static int getQueueCapacity() { return _queueCapacity; }

    /**
     * <p>The pumper queue capacity. Does not resize existing queue;
     * call {@link #resizeQueue} to apply to running instance.
     * @param capacity the requested queue capacity, clamped to the range 64 to 4096
     * @since 0.9.70+
     */
    public static void setQueueCapacity(int capacity) {
        _queueCapacity = Math.max(MIN_QUEUE_CAPACITY, Math.min(MAX_QUEUE_CAPACITY, capacity));
    }

    /**
     * <p>The current max pumper threads.
     * @return the max pumpers
     * @since 0.9.70+
     */
    public static int getMaxPumpers() { return _maxPumpers; }

    /**
     * <p>The max pumper threads.
     * @param max the requested pump thread count, clamped to the range 2 to 16
     * @since 0.9.70+
     */
    public static void setMaxPumpers(int max) { _maxPumpers = Math.max(2, Math.min(16, max)); }

    /**
     * <p>The number of pumper threads actively processing (not parked on take()).
     * @return the active count
     * @since 0.9.70+
     */
    public int getActiveCount() { return _activeCount.get(); }

    /**
     * <p>The pumper pool utilization as a ratio (0.0-1.0).
     * Returns NaN if no pumpers are running.
     *
     * @return the instance utilization
     * @since 0.9.70+
     */
    public double getInstanceUtilization() {
        int size = _threads.size();
        return size > 0 ? (double) _activeCount.get() / size : Double.NaN;
    }

    /**
     * <p>Resize the running instance's queue.
     * @param newCapacity desired queue depth; outside 64 to 4096 the resize is ignored
     * @since 0.9.70+
     */
    public static void resizeRunningQueue(int newCapacity) {
        TunnelGatewayPumper instance = _instance;
        if (instance != null) instance.resizeQueue(newCapacity);
    }

    /**
     * <p>Adjust the running instance's thread count.
     * @param newCount desired thread count
     * @since 0.9.70+
     */
    public static void adjustRunningThreads(int newCount) {
        TunnelGatewayPumper instance = _instance;
        if (instance != null) instance.adjustThreads(newCount);
    }

    /**
     * <p>How long a message waits in the reschedule queue before it is tried again.
     *
     * @return the delay before a requeued message is tried again, in milliseconds
     * @since 0.9.70+
     */
    public static long getRequeueTime() { return _requeueTime; }

    /**
     * <p>Change the reschedule delay, holding it inside the supported range.
     *
     * @param ms the requested retry delay in milliseconds, clamped to the range 10 to 200
     * @since 0.9.70+
     */
    public static void setRequeueTime(long ms) { _requeueTime = Math.max(10, Math.min(200, ms)); }

    /**
     * <p>The pumper pool utilization as a ratio (0.0-1.0).
     * Returns NaN if not started.
     *
     * @return active pumpers divided by pool size, or NaN if none are running
     * @since 0.9.70+
     */
    public static double getUtilization() {
        TunnelGatewayPumper instance = _instance;
        return instance != null ? instance.getInstanceUtilization() : Double.NaN;
    }

    /**
     * <p>Special poison pill constant used to signal termination.
     */
    private static final int POISON_PTG = -99999;

    /**
     * <p>Creates a new TunnelGatewayPumper and starts configured number of pump threads.
     * @param ctx the router context
     */
    public TunnelGatewayPumper(RouterContext ctx) {
        _context = ctx;
        _log = ctx.logManager().getLog(TunnelGatewayPumper.class);
        _wantsPumping = new LinkedBlockingQueue<>(_queueCapacity);
        _inQueue = ConcurrentHashMap.newKeySet();
        _backlogged = ConcurrentHashMap.newKeySet();
        _threads = new CopyOnWriteArrayList<>();
        _pumpers = ctx.getBooleanProperty("i2p.dummyTunnelManager") ? 1 : _maxPumpers;
        ctx.statManager().createRequiredRateStat("tunnel.pumperQueueFull",
            "Pumper queue overflow drops", "Tunnels", new long[]{60*1000L, 10*60*1000L, 60*60*1000L});
        ctx.statManager().createRequiredRateStat("tunnel.pumperQueueDepth",
            "Pumper queue depth", "Tunnels", new long[]{60*1000L, 10*60*1000L, 60*60*1000L});
        for (int i = 0; i < _pumpers; i++) {
            // Every field a pump thread reads - the wants queue, the waiting and
            // backlogged sets, the thread list - is assigned above, so starting
            // the pumpers from the constructor publishes nothing unset.
            Thread t = _threadNames.i2pThread(this, "TunGWPmp");
            t.setPriority(Thread.MAX_PRIORITY);
            _threads.add(t);
            t.start();
        }
        // Publish after the pumpers run: the static accessors hand out _instance,
        // and a console thread that reached one mid-construction would find a
        // pumper with no pump threads yet and queue work for nobody.
        _instance = this;
    }

    /**
     * <p>Resize the pumper queue by building a new one and moving the gateways
     * waiting in the old one into it. Pump threads do not wait on this field
     * continuously - they wait on the queue they read and come back to the
     * field every QUEUE_RECHECK_MS - so a thread that was already waiting picks
     * the new queue up within that time and keeps pumping.
     *
     * @param newCapacity new queue capacity, ignored outside 64 to 4096
     * @since 0.9.70+
     */
    public void resizeQueue(int newCapacity) {
        if (newCapacity < MIN_QUEUE_CAPACITY || newCapacity > MAX_QUEUE_CAPACITY) return;
        BlockingQueue<PumpedTunnelGateway> oldQueue = _wantsPumping;
        if (oldQueue.remainingCapacity() + oldQueue.size() == newCapacity) return;
        LinkedBlockingQueue<PumpedTunnelGateway> newQueue = new LinkedBlockingQueue<>(newCapacity);
        oldQueue.drainTo(newQueue);
        _wantsPumping = newQueue;
        // A gateway offered to the old queue between the drain and the swap has
        // to be moved too, or it is dropped along with the queue it was in.
        oldQueue.drainTo(newQueue);
    }

    /**
     * <p>Dynamically adjust the number of pumper threads.
     * Adds threads if count increased, signals excess threads to stop if decreased.
     * @param newCount desired thread count
     * @since 0.9.70+
     */
    public void adjustThreads(int newCount) {
        newCount = Math.max(2, Math.min(_maxPumpers, newCount));
        int current = _threads.size();
        if (newCount == current) return;

        while (_threads.size() < newCount) {
            Thread t = _threadNames.i2pThread(this, "TunGWPmp");
            t.setPriority(Thread.MAX_PRIORITY);
            _threads.add(t);
            t.start();
        }

        if (newCount < current) {
            // Signal excess threads to exit via poison pills
            int toStop = current - newCount;
            for (int i = 0; i < toStop; i++) {
                _wantsPumping.offer(new PoisonPTG(_context));
            }
            _pumpers = newCount;
        }
    }

    /**
     * <p>Requests a graceful stop for pump threads.
     * Clears queues and signals all pump threads to terminate.
     * Waits for thread termination before returning.
     */
    public void stopPumping() {
        _stop = true;

        // Enqueue poison pills to unblock and stop each pumping thread
        // (do NOT clear queue - process pending items for throughput)
        for (int i = 0; i < _pumpers; i++) {
            try {
                _wantsPumping.put(new PoisonPTG(_context));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                _log.error("Interrupted while enqueuing poison pill", ie);
            }
        }

        // Interrupt threads to promptly unblock and finish
        for (Thread t : _threads) {
            t.interrupt();
        }

        // Wait for threads to exit cleanly
        for (Thread t : _threads) {
            try {
                t.join();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                _log.error("Interrupted while waiting for pump thread to terminate", ie);
            }
        }

        _threads.clear();
        _inQueue.clear();
        _backlogged.clear();
    }

    /**
     * <p>Requests pumping for a gateway. Uses a short timeout to avoid blocking
     * the I2CP reader thread when the pumper queue is full.
     * @param gw the gateway to pump
     */
    public void wantsPumping(PumpedTunnelGateway gw) {
        if (_stop) {
            return;
        }
        if (!_inQueue.add(gw)) {
            return; // already in queue, skip duplicate offer
        }
        try {
            if (!_wantsPumping.offer(gw, OFFER_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                _inQueue.remove(gw);
                _context.statManager().addRateData("tunnel.pumperQueueFull", 1);
                if (_log.shouldWarn())
                    _log.warn(gw + " -> Pumper queue full after " + OFFER_TIMEOUT_MS + "ms, dropping");
            }
        } catch (InterruptedException ie) {
            _inQueue.remove(gw);
            Thread.currentThread().interrupt();
            // Offer interrupted — gateway lost, but flag is restored for upstream handling
        }
    }

    /**
     * <p>Primary thread run loop. Picks gateways from the queue and pumps messages.
     */
    @Override
    public void run() {
        try {
            run2();
        } catch (Exception e) {
            _log.error("Error in TunnelGatewayPumper run", e);
        }
    }

    /** <p>Pumps gateways from the wants queue. */
    private void run2() {
        PumpedTunnelGateway gw = null;
        List<PendingGatewayMessage> queueBuf = new ArrayList<>(_queueCapacity);
        boolean requeue;
        int pumpCount = 0;

        while (!_stop) {
            try {
                // Wait on the queue this loop read, not on the field: the Tuner
                // resizes by replacing the object, and a thread parked on the
                // old one would never be woken by anything offered to the new
                // one. Timing out and re-reading the field is what makes a
                // resize take effect on threads that were already waiting.
                gw = _wantsPumping.poll(QUEUE_RECHECK_MS, TimeUnit.MILLISECONDS);
                if (gw == null) {
                    continue;
                }
                _inQueue.remove(gw);
                if (gw.getMessagesSent() == POISON_PTG) {
                    break; // poison pill detected, exit thread
                }
                _activeCount.incrementAndGet();
                try {
                    requeue = gw.pump(queueBuf);
                    if (requeue) {
                        handleRequeue(gw);
                    }
                } finally {
                    _activeCount.decrementAndGet();
                }
                // Report queue depth every 100 pumps
                if (++pumpCount % 100 == 0) {
                    _context.statManager().addRateData("tunnel.pumperQueueDepth", _wantsPumping.size());
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt(); // Restore interrupted status
                break;
            } catch (Exception e) {
                if (gw != null) {
                    _log.error("Error processing gateway: " + gw, e);
                } else {
                    _log.error("Error processing gateway -> Gateway is null", e);
                }
            }
        }
        _threads.remove(Thread.currentThread());
    }

    /**
     * <p>Handle re-adding a gateway to the queue after a short delay if pumping was incomplete.
     * Uses a concurrent set to avoid multiple requeues for same gateway.
     * @param gw gateway to requeue
     */
    private void handleRequeue(PumpedTunnelGateway gw) {
        if (_stop) {
            return;
        }
        if (_backlogged.add(gw)) {
            new Requeue(gw).schedule(_requeueTime);
        }
    }

    /**
     * <p>Timer event for requeuing backlogged gateways after delay.
     */
    private class Requeue extends SimpleTimer2.TimedEvent {
        /** <p>The gateway to requeue. */
        private final PumpedTunnelGateway _ptg;

        /**
         * <p>Builds the job requeueing one gateway.
         *
         * @param ptg the gateway to requeue
         */
        public Requeue(PumpedTunnelGateway ptg) {
            super(_context.simpleTimer2());
            _ptg = ptg;
        }

        @Override
        public void timeReached() {
            _backlogged.remove(_ptg);
            if (!_stop) {
                wantsPumping(_ptg);
            }
        }
    }

    /**
     * <p>Special poison pill PumpedTunnelGateway to signal thread shutdown.
     */
    private static class PoisonPTG extends PumpedTunnelGateway {
        /**
         * <p>Builds the gateway that stops a pump thread.
         *
         * @param ctx the router context
         */
        public PoisonPTG(RouterContext ctx) {
            super(ctx, null, null, new NoOpReceiver(), null);
        }

        @Override
        public int getMessagesSent() {
            return POISON_PTG;
        }

        @Override
        public boolean pump(List<PendingGatewayMessage> queueBuf) {
            // Poison pill should not pump any messages
            return false;
        }

        /**
         * <p>No-op receiver for poison pill to avoid null pointer issues.
         */
        private static class NoOpReceiver implements Receiver {
            /** <p>A receiver that discards the message. */
            private NoOpReceiver() {}
            @Override
            public long receiveEncrypted(byte[] encrypted) {
                // No-op for poison pill
                return -1;
            }

            @Override
            public Hash getSendTo() {
                return null; // Return null as this is poison pill
            }
        }
    }
}

package net.i2p.router.networkdb.kademlia;

import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Provides denial-of-service protection for network database lookup operations.
 * <p>
 * Tracks the frequency of recent lookup requests targeting specific reply
 * peer/tunnel pairs to prevent abuse. Implements burst detection
 * over sliding time windows and configurable request limits.
 * <p>
 * Note this is basic DOS protection and does not prevent spoofed
 * reply identifiers or multiple reply tunnels from malicious requestors.
 */
class LookupThrottler {
    /** <p>Concurrent lookups in flight, keyed by peer hash then reply tunnel ID. */
    private final ConcurrentHashMap<Hash, ConcurrentHashMap<TunnelId, AtomicInteger>> counter;
    /** <p>Request timestamps for burst detection, keyed by peer hash then reply tunnel ID. */
    private final Map<Hash, ConcurrentHashMap<TunnelId, Deque<Long>>> burstTimestamps;

    /** <p>Placeholder tunnel ID for lookups with no reply tunnel. */
    private static final TunnelId DUMMY_ID = new TunnelId();
    /** <p>Default max concurrent lookups per peer while floodfill. */
    private static final int DEFAULT_MAX_LOOKUPS = 30;
    /** <p>Default max concurrent lookups per peer when not floodfill. */
    private static final int DEFAULT_MAX_NON_FF_LOOKUPS = 10;
    /** <p>Default interval between cleanups of expired throttle entries, in ms. */
    private static final long DEFAULT_CLEAN_TIME = 3*60*1000L;
    /** <p>Max requests allowed per peer within one burst window before the burst is throttled. */
    private static final int BURST_THRESHOLD = 5;
    /** <p>Length of the burst detection window in ms. */
    private static final long BURST_WINDOW_MS = 1000L;
    /**
     * <p>Hard cap on unique (from, tunnel) pairs tracked to prevent memory leaks.
     * At ~25 peak lookups/sec with a 3-min clean window, ~4,500 keys is sufficient.
     * 10,000 gives ~7 min headroom at peak. The clean runs every 3 min so this
     * cap is only hit during sustained attack.
     */
    private static final int MAX_ENTRIES = 10000;

    /** <p>Max concurrent lookups per peer while floodfill. */
    private final int MAX_LOOKUPS;
    /** <p>Max concurrent lookups per peer when not floodfill. */
    private final int MAX_NON_FF_LOOKUPS;
    /** <p>Milliseconds between cleanups of expired throttle entries. */
    private final long CLEAN_TIME;
    /** <p>Floodfill network database facade for capability checks. */
    private final FloodfillNetworkDatabaseFacade _facade;
    /** <p>Current per-peer concurrent lookup cap, re-read from the facade as floodfill status changes. */
    private volatile int _max;
    /** <p>Periodic cleanup task for stale throttle entries. */
    private final Cleaner _cleaner;

    /**
     * <p>Throttle for the given floodfill facade.
     *
     * @param facade the floodfill facade whose status selects the lookup caps
     */
    LookupThrottler(FloodfillNetworkDatabaseFacade facade) {
        this(facade, DEFAULT_MAX_LOOKUPS, DEFAULT_MAX_NON_FF_LOOKUPS, DEFAULT_CLEAN_TIME);
    }

    /**
     * <p>Throttle with configurable lookup limits.
     *
     * @param facade the floodfill facade whose status selects the lookup caps
     * @param maxlookups the concurrent lookup limit while floodfill
     * @param maxnonfflookups the concurrent lookup limit when not floodfill
     * @param cleanTime milliseconds between throttling table cleanups
     */
    LookupThrottler(FloodfillNetworkDatabaseFacade facade, int maxlookups, int maxnonfflookups, long cleanTime) {
        _facade = facade;
        MAX_LOOKUPS = maxlookups;
        MAX_NON_FF_LOOKUPS = maxnonfflookups;
        CLEAN_TIME = cleanTime;
        this.counter = new ConcurrentHashMap<Hash, ConcurrentHashMap<TunnelId, AtomicInteger>>();
        this.burstTimestamps = new LinkedHashMap<Hash, ConcurrentHashMap<TunnelId, Deque<Long>>>() {
            /**
             * <p>Evict the eldest Hash entry once the map exceeds MAX_ENTRIES.
             *
             * @param eldest the least recently used entry
             * @return true to evict
             */
            @Override
            protected boolean removeEldestEntry(Map.Entry<Hash, ConcurrentHashMap<TunnelId, Deque<Long>>> eldest) {
                // Evict the eldest Hash entry to stay bounded.
                // Cap is on unique Hash keys (not per-tunnel entries).
                // Do NOT clear the global counting throttle here - doing so would
                // reset every peer's burst count and let an attacker bypass the
                // counting throttle the moment the map fills (see ticket MEDIUM-2).
                return size() > MAX_ENTRIES;
            }
        };
        _cleaner = new Cleaner();
        _cleaner.schedule(CLEAN_TIME);
        _max = _facade.floodfillEnabled() ? MAX_LOOKUPS : MAX_NON_FF_LOOKUPS;
    }

    /** <p>Stop the periodic cleaner. Call on facade shutdown. */
    void cancel() {
        _cleaner.cancel();
    }

    /**
     * <p>Read the per-peer lookup cap in force right now, which follows whether
     * this router is acting as a floodfill.
     *
     * @return lookups per peer per {@link #getCleanTimeMs()} window before a lookup is throttled
     * @since 0.9.72+
     */
    int getMaxLookups() { return _max; }

    /**
     * <p>Read how long the per-peer lookup counts are held.
     *
     * @return counting window in ms
     * @since 0.9.72+
     */
    long getCleanTimeMs() { return CLEAN_TIME; }

    /**
     * <p>Read the burst cap.
     *
     * @return lookups per peer inside {@link #getBurstWindowMs()} before the burst is throttled
     * @since 0.9.72+
     */
    static int getBurstThreshold() { return BURST_THRESHOLD; }

    /**
     * <p>Read the burst detection window.
     *
     * @return burst window in ms
     * @since 0.9.72+
     */
    static long getBurstWindowMs() { return BURST_WINDOW_MS; }

    /**
     * <p>Increment and check throttling for the given peer and tunnel.
     *
     * @param key non-null
     * @param id null if for direct lookups
     * @return true if throttled
     */
    boolean shouldThrottle(Hash key, TunnelId id) {
        TunnelId lookupId = (id != null) ? id : DUMMY_ID;
        long now = System.currentTimeMillis();

        // Burst detection
        synchronized (burstTimestamps) {
            ConcurrentHashMap<TunnelId, Deque<Long>> innerBurst = burstTimestamps.get(key);
            if (innerBurst == null) {
                innerBurst = new ConcurrentHashMap<TunnelId, Deque<Long>>();
                burstTimestamps.put(key, innerBurst);
            }
            Deque<Long> deque = innerBurst.get(lookupId);
            if (deque == null) {
                deque = new LinkedList<Long>();
                innerBurst.put(lookupId, deque);
            }
            // Remove timestamps older than BURST_WINDOW_MS
            while (!deque.isEmpty() && (now - deque.peekFirst() > BURST_WINDOW_MS)) {
                deque.pollFirst();
            }
            deque.addLast(now);
            if (deque.size() > BURST_THRESHOLD) {
                return true; // Throttle burst requests
            }
        }

        // Counting throttle
        ConcurrentHashMap<TunnelId, AtomicInteger> innerCount = counter.get(key);
        if (innerCount == null) {
            innerCount = new ConcurrentHashMap<TunnelId, AtomicInteger>();
            ConcurrentHashMap<TunnelId, AtomicInteger> existing = counter.putIfAbsent(key, innerCount);
            if (existing != null) {
                innerCount = existing;
            }
        }
        AtomicInteger ai = innerCount.get(lookupId);
        if (ai == null) {
            ai = new AtomicInteger();
            AtomicInteger existing = innerCount.putIfAbsent(lookupId, ai);
            if (existing != null) {
                ai = existing;
            }
        }
        return ai.incrementAndGet() > _max;
    }

    /** <p>Periodically clears throttle counters to prevent unbounded growth. */
    private class Cleaner extends SimpleTimer2.TimedEvent {
        /** <p>Schedule cleanup on the shared timer. */
        public Cleaner() { super(SimpleTimer2.getInstance()); }
        /**
         * <p>Clear the burst and counting tables, then resample the throttle
         * ceiling in case floodfill status changed.
         */
        @Override
        public void timeReached() {
            int size;
            synchronized (burstTimestamps) {
                size = burstTimestamps.size();
                burstTimestamps.clear();
            }
            counter.clear();
            // Under heavy load, clean more frequently to stay bounded
            if (size > MAX_ENTRIES) {
                reschedule(Math.max(CLEAN_TIME / 6, 1000));
            }
            _max = _facade.floodfillEnabled() ? MAX_LOOKUPS : MAX_NON_FF_LOOKUPS;
        }
    }

}

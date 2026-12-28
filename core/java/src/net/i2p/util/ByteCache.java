package net.i2p.util;

import net.i2p.I2PAppContext;
import net.i2p.data.ByteArray;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <p>Cache the objects frequently used to reduce memory churn. The ByteArray
 * should be held onto as long as the data referenced in it is needed.
 * <p>
 * For small arrays where the management of valid bytes in {@link ByteArray}
 * and prezeroing isn't required, use SimpleByteArray instead.
 * <p>
 * Heap size control - survey of usage:
 * <table class="doc-table">
 * <caption>Byte caches by entry size</caption>
 * <thead>
 * <tr><th scope="col">Size</th><th scope="col">Max objects</th><th scope="col">Max memory</th><th scope="col">Used by</th></tr>
 * </thead>
 * <tbody>
 * <tr><td>1K</td><td>32</td><td>32K</td><td>tunnel TrivialPreprocessor</td></tr>
 * <tr><td>1K</td><td>512</td><td>512K</td><td>tunnel FragmentHandler</td></tr>
 * <tr><td>1K</td><td>512</td><td>512K</td><td>tunnel I2NP TunnelDataMessage</td></tr>
 * <tr><td>1K</td><td>512</td><td>512K</td><td>tunnel FragmentedMessage</td></tr>
 * <tr><td>1572</td><td>64</td><td>100K</td><td>UDP InboundMessageState</td></tr>
 * <tr><td>1730</td><td>128</td><td>216K</td><td>streaming MessageOutputStream</td></tr>
 * <tr><td>4K</td><td>32</td><td>28K</td><td>I2PTunnelRunner</td></tr>
 * <tr><td>8K</td><td>8</td><td>64K</td><td>I2PTunnel HTTPResponseOutputStream</td></tr>
 * <tr><td>16K</td><td>16</td><td>256K</td><td>I2PSnark</td></tr>
 * <tr><td>32K</td><td>4</td><td>128K</td><td>SAM StreamSession</td></tr>
 * <tr><td>32K</td><td>10</td><td>320K</td><td>SAM v2StreamSession</td></tr>
 * <tr><td>32K</td><td>64</td><td>2M</td><td>UDP OMS</td></tr>
 * <tr><td>32K</td><td>128</td><td>4M</td><td>streaming MessageInputStream</td></tr>
 * <tr><td>36K</td><td>64</td><td>2.25M</td><td>streaming PacketQueue</td></tr>
 * <tr><td>40K</td><td>8</td><td>320K</td><td>DataHelper decompress</td></tr>
 * <tr><td>64K</td><td>64</td><td>4M</td><td>UDP MessageReceiver</td></tr>
 * </tbody>
 * </table>
 */
public final class ByteCache extends TryCache<ByteArray> {

    /** <p>The log for the byte cache. */
    private static final Log _log = I2PAppContext.getGlobalContext().logManager().getLog(ByteCache.class);
    /** <p>The caches, by entry size. */
    private static final Map<Integer, ByteCache> _caches = new ConcurrentHashMap<>(16);

    /**
     * <p>Max size in bytes of each cache
     * Set to max memory / 128, with a min of 256KB and a max of 8MB.
     *
     * @since 0.7.14
     */
    private static final int MIN_CACHE = 256 * 1024; // 256KB

    /** <p>Largest entry size that may be cached. */
    private static final int MAX_CACHE_LIMIT = 8 * 1024 * 1024; // 8MB
    /** <p>Largest entry size actually allowed. */
    private static final int MAX_CACHE;
    /** <p>Fewest objects a cache holds. */
    private static final int MIN_CACHE_OBJECTS = 16;

    /** <p>How often do we cleanup all caches. */
    private static final int CLEANUP_FREQUENCY = 33 * 1000;

    /** <p>If the cache size hasn't been exceeded in 90 seconds, cut the cache in half. */
    private static final long EXPIRE_PERIOD = (long) 90 * 1000;

    /** <p>Every cache, swept by the single global cleanup task below. */
    private static final List<ByteCache> _allCaches = new ArrayList<>();

    /** <p>The cleanup task queued when this class loads. */
    private static final SimpleTimer2.TimedEvent _cleanupTask;

    static {
        long maxMemory = SystemVersion.getMaxMemory();
        MAX_CACHE = Math.toIntExact(Math.min(MAX_CACHE_LIMIT, Math.max(MIN_CACHE, maxMemory / 128)));
        // Start single global cleanup timer for all caches
        _cleanupTask = new GlobalCleanup(SimpleTimer2.getInstance(), CLEANUP_FREQUENCY);
    }

    /**
     * <p>Whether the recurring sweep of every cache is queued on a timer pool.
     * A TimedEvent with no pool is never scheduled at all - schedule() warns and
     * returns - so the caches would hold every buffer they ever allocated for the
     * life of the JVM.
     *
     * @return true if the cleanup task has a pool and will run
     * @since 0.9.72+
     */
    static boolean cleanupTaskScheduled() {
        return _cleanupTask.isScheduled();
    }

    /**
     * <p>Global cleanup task that iterates over all caches.
     */
    private static class GlobalCleanup extends SimpleTimer2.TimedEvent {
        /**
         * <p>Queues the first sweep of every cache on the given pool.
         *
         * @param pool the timer pool to run the sweeps on
         * @param delayMs delay to the first sweep, in ms
         */
        private GlobalCleanup(SimpleTimer2 pool, long delayMs) {
            super(pool, delayMs);
        }

        /**
         * <p>Clean all caches of entries past their expiration, then reschedule.
         */
        @Override
        public void timeReached() {
            synchronized (_allCaches) {
                for (ByteCache cache : _allCaches) {
                    cache.cleanup();
                }
            }
            schedule(CLEANUP_FREQUENCY);
        }

        /**
         * <p>String identifying this cleanup task.
         */
        @Override
        public String toString() {
            return "Global ByteCache Cleanup";
        }
    }

    /**
     * <p>Cleanup this specific cache - shrink if underutilized.
     */
    private void cleanup() {
        int origsz = size();
        if (origsz > 1 && wasUnderfilled(EXPIRE_PERIOD)) {
            int toRemove = origsz / 2;
            shrink(origsz - toRemove);
        }
    }

    /**
     * <p>Shared cache for the given entry size and capacity.
     * <p>
     * There is one cache per entry size for the life of the JVM, and several
     * components ask for the same size with different capacities: the streaming
     * managers ask for 128 of 4 KB while every connection handler asks for 32.
     * A request larger than the capacity held grows the cache, a smaller one
     * leaves it alone. Resizing on every request made the last caller win, and
     * the handlers run once per stream, so each new stream cut the shared pool
     * back to 32 and the busiest caller went back to allocating. A caller that
     * asked for less than the pool holds may keep more entries than it asked
     * for: the pool is sized for its largest caller, and every request is still
     * trimmed to stay under {@link #MAX_CACHE} bytes.
     *
     * @param cacheSize the number of entries to hold, trimmed as needed to stay under MAX_CACHE
     * @param size the byte length of every cached entry, raised to at least 1 and used as the cache key
     * @return the shared cache for that entry size, creating it if needed
     */
    @SuppressWarnings("PMD.SingletonClassReturningNewInstance")
    public static ByteCache getInstance(int cacheSize, int size) {
        size = Math.max(1, size);
        cacheSize = Math.max(0, cacheSize);
        long totalBytes = (long) cacheSize * size;

        if (totalBytes > MAX_CACHE) {
            cacheSize = Math.max(MIN_CACHE_OBJECTS, MAX_CACHE / size);
        }

        Integer key = size;
        synchronized (_caches) {
            ByteCache cache = _caches.get(key);
            if (cache == null) {
                cache = new ByteCache(cacheSize, size);
                _caches.put(key, cache);
                if (_log.shouldInfo()) {
                    _log.info("Creating byte cache -> Entry size: " + size
                              + " bytes * Entries: " + cacheSize);
                }
            } else if (cacheSize > cache.getCapacity()) {
                // Grow only, and log only on the change: this is on the per-stream
                // path, and the old unconditional resize plus INFO line ran for every
                // stream that opened.
                int prior = cache.getCapacity();
                cache.resize(cacheSize);
                if (_log.shouldInfo()) {
                    _log.info("Raising byte cache capacity -> Entry size: " + size
                              + " bytes * Entries: " + cacheSize + " (was: " + prior + ')');
                }
            }

            return cache;
        }
    }

    /**
     * <p>Clear everything (memory pressure).
     *
     * @since 0.7.14
     */
    public static void clearAll() {
        for (ByteCache bc : _caches.values()) {
            bc.clear();
        }
        if (_log.shouldWarn()) {
            _log.warn("WARNING: Low memory, clearing byte caches");
        }
    }

    /** <p>The size of the entries in this cache. */
    private final int _entrySize;

    /**
     * <p>Factory for cached byte arrays.
     *
     * @since 0.9.36
     */
    private static class ByteArrayFactory implements TryCache.ObjectFactory<ByteArray> {
        /** <p>The size of the arrays made. */
        private final int sz;

        /**
         * <p>Makes arrays of one size.
         *
         * @param entrySize the size of the arrays
         */
        ByteArrayFactory(int entrySize) {
            sz = entrySize;
        }

        /**
         * <p>Create a new byte array of the configured size, marked empty.
         */
        @Override
        public ByteArray newInstance() {
            byte[] data = new byte[sz];
            ByteArray rv = new ByteArray(data);
            rv.setValid(0);
            return rv;
        }
    }

    /**
     * <p>Caches byte arrays of one size.
     *
     * @param maxCachedEntries the most arrays to cache
     * @param entrySize the size of the arrays
     */
    private ByteCache(int maxCachedEntries, int entrySize) {
        super(new ByteArrayFactory(entrySize), maxCachedEntries);
        _entrySize = entrySize;
        synchronized (_allCaches) {
            _allCaches.add(this);
        }

    }

    /**
     * <p>Resize the cache to a new capacity.
     *
     * @param maxCachedEntries the new maximum number of entries to cache
     */
    public void resize(int maxCachedEntries) {
        super.resize(maxCachedEntries);
    }

    /**
     * <p>Put this structure back onto the available cache for reuse.
     */
    @Override
    public final void release(ByteArray entry) {
        release(entry, true);
    }

    /**
     * <p>The byte length of every entry this cache holds. A caller that keeps a cache
     * reference across a size change can check it still matches what it is about to
     * hand back, rather than have the entry dropped and the reason logged.
     *
     * @return the length in bytes of the arrays this cache pools
     * @since 0.9.72+
     */
    public int getEntrySize() {
        return _entrySize;
    }

    /**
     * <p>Release the entry back to the cache, optionally zeroing its contents first.
     * @param entry the structure being handed back, ignored if null or the wrong size
     * @param shouldZero true to overwrite the entry's bytes with zeroes before pooling it
     */
    public final void release(ByteArray entry, boolean shouldZero) {
        if (entry == null || entry.getData() == null) {
            return;
        }
        if (entry.getData().length != _entrySize) {
            Log log = I2PAppContext.getGlobalContext().logManager().getLog(ByteCache.class);
            if (log.shouldWarn()) {
                log.warn("ByteCache entry size is incorrect -> Not pooling it * Size: " +
                         entry.getData().length + " bytes * Expected: " + _entrySize + " bytes");
            }
            return;
        }
        entry.setValid(0);
        entry.setOffset(0);

        if (shouldZero) {
            Arrays.fill(entry.getData(), (byte) 0x0);
        }
        super.release(entry);
    }
}

package net.i2p.util;

import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.LongAdder;

/**
 * <p>A thread-safe, lock-free-ish object cache that reuses objects to reduce allocation overhead.
 * Designed to avoid object loss due to lock contention.
 *
 * @param <T> type of objects cached
 */
public class TryCache<T> {

    /** <p>True to log duplicate releases. */
    private static final boolean DEBUG_DUP = false;

    /**
     * <p>Factory interface for creating new objects in TryCache.
     *
     * @param <T> the type of objects created by this factory
     * @since 0.9.35
     */
    public interface ObjectFactory<T> {
        /**
         * <p>Create instance.
         *
         * @return a newly created instance of the cached type
         */
        T newInstance();
    }

    /** <p>The factory making missing objects. */
    private final ObjectFactory<T> factory;
    /** <p>Most objects to keep cached. */
    private volatile int capacity;
    /** <p>The objects held in the cache. */
    private final ConcurrentLinkedDeque<T> items = new ConcurrentLinkedDeque<>();
    /** <p>When the cache last ran empty. */
    private volatile long _lastUnderflow = System.currentTimeMillis();
    /**
     * <p>Objects taken from the cache. A {@link LongAdder} because these counters
     * are written from every thread that uses the cache — the UDP packet cache,
     * the NTCP buffer caches and the byte caches are static and shared, and the
     * event pumpers, SSU threads and torrent workers all reach them — where a
     * {@code volatile long} with {@code ++} is a read-modify-write that drops
     * updates. They are read as tallies, never compared against a threshold, so
     * a drift only misreports what the cache did.
     */
    private final LongAdder _acquireCount = new LongAdder();
    /** <p>Times the cache was empty, counted as {@link #_acquireCount} is. */
    private final LongAdder _missCount = new LongAdder();
    /** <p>Objects returned to the cache, counted as {@link #_acquireCount} is. */
    private final LongAdder _releaseCount = new LongAdder();
    /** <p>Objects dropped instead of cached, counted as {@link #_acquireCount} is. */
    private final LongAdder _discardCount = new LongAdder();

    /**
     * <p>Stores the factory and clamps a negative capacity to zero.
     *
     * @param factory the source of instances to create when the cache is empty
     * @param capacity the greatest number of instances to retain; negatives clamp to 0
     */
    public TryCache(ObjectFactory<T> factory, int capacity) {
        this.factory = factory;
        this.capacity = Math.max(0, capacity);
    }

    /**
     * <p>Acquire an object from the cache or create a new one.
     *
     * @return a cached or newly created object
     */
    public T acquire() {
        T item = items.pollLast();
        if (item == null) {
            _lastUnderflow = System.currentTimeMillis();
            _missCount.increment();
            item = factory.newInstance();
        }
        _acquireCount.increment();
        return item;
    }

    /**
     * <p>Try to return the item to the cache.
     * If the cache is full, the item is discarded.
     *
     * @param item the value to hand back to the cache for reuse
     */
    public void release(T item) {
        if (DEBUG_DUP) {
            for (T existing : items) {
                if (existing == item) { // NOPMD - CompareObjectsWithEquals (identity check for duplicate release)
                    net.i2p.I2PAppContext.getGlobalContext().logManager().getLog(TryCache.class).log(Log.CRIT, "Duplicate release of " + item.getClass(), new Exception("Duplicate release"));
                    return;
                }
            }
        }

        // If full, discard the object
        if (items.size() >= capacity) {
            _discardCount.increment();
            return;
        }

        items.add(item);
        _releaseCount.increment();
    }

    /** <p>Clear all cached items. */
    public void clear() {
        items.clear();
    }

    /**
     * <p>Number of items currently held.
     *
     * @return the count of cached items, 0 to capacity
     */
    public int size() {
        return items.size();
    }

    /**
     * <p>Check if the cache has been underfilled longer than the threshold.
     *
     * @param thresholdMillis the threshold in milliseconds
     * @return true if the cache has been underfilled longer than the threshold
     */
    public boolean wasUnderfilled(long thresholdMillis) {
        return (System.currentTimeMillis() - _lastUnderflow) > thresholdMillis;
    }

    /**
     * <p>Shrink the cache to the target size, evicting excess items.
     *
     * @param targetSize the desired maximum number of items
     */
    public void shrink(int targetSize) {
        while (items.size() > targetSize) {
            items.pollLast();
        }
    }

    /**
     * <p>Resize the cache to a new capacity.
     * If shrinking, excess items are evicted. If growing, the cache
     * simply allows more items to accumulate on future releases.
     *
     * @param newCapacity the new maximum number of entries
     * @since 0.9.70+
     */
    public void resize(int newCapacity) {
        newCapacity = Math.max(0, newCapacity);
        int oldCapacity = capacity;
        capacity = newCapacity;
        // If shrinking, evict excess items
        if (newCapacity < oldCapacity) {
            shrink(newCapacity);
        }
    }

    /**
     * <p>When the cache last fell below its target size.
     *
     * @return the time in milliseconds since the epoch
     */
    public long getLastUnderflowTime() {
        return _lastUnderflow;
    }

    /**
     * <p>Return the current cache capacity.
     *
     * @return the maximum number of cached items
     * @since 0.9.70+
     */
    public int getCapacity() {
        return capacity;
    }

    /**
     * <p>Return the number of {@link #acquire()} calls that found an empty cache
     * (misses required allocating a new object).
     *
     * @return the miss count
     * @since 0.9.70+
     */
    public long getMissCount() {
        return _missCount.sum();
    }

    /**
     * <p>Return the number of {@link #release} calls that were discarded because
     * the cache was full.
     *
     * @return the discard count
     * @since 0.9.70+
     */
    public long getDiscardCount() {
        return _discardCount.sum();
    }

    /**
     * <p>Return total acquire() count (hits + misses).
     *
     * @return the acquire count
     * @since 0.9.70+
     */
    public long getAcquireCount() {
        return _acquireCount.sum();
    }

    /**
     * <p>Return total release() count (returned to cache).
     *
     * @return the release count
     * @since 0.9.70+
     */
    public long getReleaseCount() {
        return _releaseCount.sum();
    }
}

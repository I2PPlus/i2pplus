package net.i2p.util;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <p>A LinkedHashMap with a maximum size, for use as
 * an LRU cache. Unsynchronized.
 *
 * @param <K> type of keys in this cache
 * @param <V> type of values in this cache
 * @since 0.9.3
 */
public class LHMCache<K, V> extends LinkedHashMap<K, V> {
    /** <p>Maximum number of entries. */
    private final int _max;

    /**
     * <p>Bounded cache with LRU eviction.
     *
     * @param max maximum entries before oldest are evicted
     */
    public LHMCache(int max) {
        super(max, 0.75f, true);
        _max = max;
    }

    /**
     * <p>Shallow clone.
     */
    @Override
    @SuppressWarnings("unchecked")
    public LHMCache<K, V> clone() {
        return (LHMCache<K, V>) super.clone();
    }

    /**
     * <p>Evict eldest when over capacity.
     */
    @Override
    protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
        return size() > _max;
    }
}

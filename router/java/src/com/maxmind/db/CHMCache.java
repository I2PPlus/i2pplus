package com.maxmind.db;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <p>A simplistic cache using a {@link ConcurrentHashMap}. There's no eviction
 * policy, it just fills up until reaching the specified capacity <small>(or
 * close enough at least, bounds check is not atomic :)</small>
 */
public class CHMCache implements NodeCache {

    /** <p>Entries held when no capacity is given. */
    private static final int DEFAULT_CAPACITY = 4096;

    /** <p>Most entries the cache holds. */
    private final int capacity;
    /** <p>The cached values, by key. */
    private final ConcurrentHashMap<Integer, Object> cache;
    /** <p>True once the capacity has been reached. */
    private boolean cacheFull = false;

    /**
     * <p>Create a cache with default capacity.
     */
    public CHMCache() {
        this(DEFAULT_CAPACITY);
    }

    /**
     * <p>Create a cache with the given capacity.
     * @param capacity the maximum number of entries
     */
    public CHMCache(int capacity) {
        this.capacity = capacity;
        this.cache = new ConcurrentHashMap<>(capacity);
    }

    @Override
    public Object get(int key, Loader loader) throws IOException {
        Integer k = key;
        Object value = cache.get(k);
        if (value == null) {
            value = loader.load(key);
            if (!cacheFull) {
                if (cache.size() < capacity) {
                    cache.put(k, value);
                } else {
                    cacheFull = true;
                }
            }
        }
        return value;
    }

}

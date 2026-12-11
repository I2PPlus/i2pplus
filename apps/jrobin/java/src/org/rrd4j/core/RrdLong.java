package org.rrd4j.core;

import java.io.IOException;

/**
 * <p>RRD primitive type for handling long integer values.
 *
 * <p>This class provides methods to store and retrieve long integer values in RRD files. It
 * includes caching support for performance optimization when the backend allows it.
 *
 * @param <U> The type of RrdUpdater this primitive belongs to
 */
class RrdLong<U extends RrdUpdater<U>> extends RrdPrimitive<U> {
    /** <p>Value read from or written to the file. */
    private long cache;
    /** <p>True while the cache holds the current value. */
    private boolean cached = false;

    /**
     * <p>Create a long primitive, optionally flagged as constant.
     *
     * @param updater the updater that owns this primitive
     * @param isConstant true to mark the value as constant, so the backend may skip storing it
     */
    RrdLong(RrdUpdater<U> updater, boolean isConstant) {
        super(updater, RrdPrimitive.RRD_LONG, isConstant);
    }

    /**
     * <p>Create a long primitive that is not flagged as constant.
     *
     * @param updater the updater that owns this primitive
     */
    RrdLong(RrdUpdater<U> updater) {
        this(updater, false);
    }

    /**
     * <p>Store a long value with optional caching.
     *
     * @param value the long value to set
     * @throws java.io.IOException if an I/O error occurs
     */
    void set(long value) throws IOException {
        if (!isCachingAllowed()) {
            writeLong(value);
        }
        // caching allowed
        else if (!cached || cache != value) {
            // update cache
            writeLong(cache = value);
            cached = true;
        }
    }

    /**
     * <p>Retrieve the stored long value.
     *
     * @return the long value
     * @throws java.io.IOException if an I/O error occurs
     */
    long get() throws IOException {
        if (!isCachingAllowed()) {
            return readLong();
        } else {
            if (!cached) {
                cache = readLong();
                cached = true;
            }
            return cache;
        }
    }
}

package org.rrd4j.core;

import java.io.IOException;

/**
 * <p>RRD integer primitive type.
 *
 * @param <U> the updater type
 */
class RrdInt<U extends RrdUpdater<U>> extends RrdPrimitive<U> {
    /** <p>Value read from or written to the file. */
    private int cache;
    /** <p>True while the cache holds the current value. */
    private boolean cached = false;

    /**
     * <p>Creates a new RRD integer primitive.
     *
     * @param updater called with the new value whenever the primitive changes
     * @param isConstant whether this is a constant value
     */
    RrdInt(RrdUpdater<U> updater, boolean isConstant) {
        super(updater, RrdPrimitive.RRD_INT, isConstant);
    }

    /**
     * <p>Creates a new RRD integer primitive.
     *
     * @param updater called with the new value whenever the primitive changes
     */
    RrdInt(RrdUpdater<U> updater) {
        this(updater, false);
    }

    /**
     * <p>Sets the integer value.
     *
     * @param value the value to set
     * @throws java.io.IOException if an I/O error occurs
     */
    void set(int value) throws IOException {
        if (!isCachingAllowed()) {
            writeInt(value);
        }
        // caching allowed
        else if (!cached || cache != value) {
            // update cache
            writeInt(cache = value);
            cached = true;
        }
    }

    /**
     * <p>Gets the integer value.
     *
     * @return the integer value
     * @throws java.io.IOException if an I/O error occurs
     */
    int get() throws IOException {
        if (!isCachingAllowed()) {
            return readInt();
        } else {
            if (!cached) {
                cache = readInt();
                cached = true;
            }
            return cache;
        }
    }
}

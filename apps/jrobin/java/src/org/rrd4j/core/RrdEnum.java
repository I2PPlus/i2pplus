package org.rrd4j.core;

import java.io.IOException;

/**
 * <p>RRD primitive type for handling enum values.
 *
 * <p>This class provides methods to store and retrieve enum values in RRD files. It handles the
 * conversion between enum constants and their string representations, with caching support for
 * performance optimization.
 *
 * @param <U> The type of RrdUpdater this primitive belongs to
 * @param <E> The enum type being stored
 */
class RrdEnum<U extends RrdUpdater<U>, E extends Enum<E>> extends RrdPrimitive<U> {

/** <p>The last value read, when caching is enabled. */
    private E cache;
    /** <p>The enum type this instance reads and writes. */
    private final Class<E> clazz;

    /**
     * <p>Create an enum-valued primitive.
     *
     * @param updater the source of values
     * @param isConstant true to read a constant rather than a varying value
     * @param clazz the enum type to read and write
     */
    RrdEnum(RrdUpdater<U> updater, boolean isConstant, Class<E> clazz) {
        super(updater, RrdPrimitive.RRD_STRING, isConstant);
        this.clazz = clazz;
    }

    /**
     * <p>Create a varying enum-valued primitive.
     *
     * @param updater the source of values
     * @param clazz the enum type to read and write
     */
    RrdEnum(RrdUpdater<U> updater, Class<E> clazz) {
        this(updater, false, clazz);
    }

    /**
     * <p>Store an enum value with optional caching.
     *
     * @param value the enum value to set
     * @throws java.io.IOException if an I/O error occurs
     */
    void set(E value) throws IOException {
        if (!isCachingAllowed()) {
            writeEnum(value);
        }
        // caching allowed
        else if (cache == null || cache != value) {
            // update cache
            writeEnum((cache = value));
        }
    }

    /**
     * <p>Retrieve the stored enum value.
     *
     * @return the stored enum
     * @throws java.io.IOException if an I/O error occurs
     */
    E get() throws IOException {
        if (!isCachingAllowed()) {
            return readEnum(clazz);
        } else {
            if (cache == null) {
                cache = readEnum(clazz);
            }
            return cache;
        }
    }

    /**
     * <p>Gets the name of the enum value.
     *
     * @return the name of the enum value
     * @throws java.io.IOException if an I/O error occurs
     */
    String name() throws IOException {
        return get().name();
    }
}

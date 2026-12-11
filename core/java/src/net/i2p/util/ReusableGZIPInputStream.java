package net.i2p.util;

import java.io.IOException;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * <p>Provide a cache of reusable GZIP unzipper streams.
 * This provides stream output only, and therefore can handle unlimited size.
 */
public class ReusableGZIPInputStream extends ResettableGZIPInputStream {
    /**
     * <p>False on Apache Harmony 5.0M13 and on Android, where the deflater does not
     * work after reset().
     */
    private static final boolean ENABLE_CACHING = !(SystemVersion.isApache() || SystemVersion.isAndroid());
    /** <p>Streams ready for reuse. */
    private static final LinkedBlockingQueue<ReusableGZIPInputStream> _available;

    static {
        if (ENABLE_CACHING) _available = new LinkedBlockingQueue<>(8);
        else _available = null;
    }

    /**
     * <p>Pull a cached instance.
     * @return a pooled instance if one is free, otherwise a newly constructed one
     */
    public static ReusableGZIPInputStream acquire() {
        ReusableGZIPInputStream rv = null;
        // Apache Harmony 5.0M13 Deflater doesn't work after reset()
        if (ENABLE_CACHING) rv = _available.poll();
        if (rv == null) {
            rv = new ReusableGZIPInputStream();
        }
        return rv;
    }

    /**
     * <p>Release an instance back into the cache (this will reset the
     * state).
     * @param released the instance being handed back; destroyed instead when the
                               pool is full or caching is disabled
     */
    public static void release(ReusableGZIPInputStream released) {
        boolean cached;
        if (ENABLE_CACHING) {
            cached = _available.offer(released);
        } else {
            cached = false;
        }
        if (!cached) {
            try {
                released.destroy();
            } catch (IOException ioe) { /* ignored */ }
        }
    }

    /** <p>Makes a stream with an empty buffer. */
    private ReusableGZIPInputStream() {
        super();
    }

    /**
     * <p>Clear the cache.
     *
     * @since 0.9.21
     */
    public static void clearCache() {
        if (_available != null) _available.clear();
    }

}

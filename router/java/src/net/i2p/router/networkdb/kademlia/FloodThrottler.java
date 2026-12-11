package net.i2p.router.networkdb.kademlia;

import net.i2p.data.Hash;
import net.i2p.util.ObjectCounter;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Provides basic denial-of-service protection for database flood operations.
 * <p>
 * Tracks recent flood frequency for each key to prevent excessive flooding
 * of the same data. Implements simple rate limiting with configurable
 * thresholds and automatic cleanup of expired counters.
 * <p>
 * Offers lightweight DOS protection by rejecting flood operations that
 * exceed maximum frequency limits within a time window. This is a
 * partial solution and should be used in conjunction with other
 * security mechanisms for comprehensive protection.
 *
 * @since 0.7.11
 */
class FloodThrottler {
    /** <p>Lookup floods counted per peer. */
    private final ObjectCounter<Hash> counter;
    /** <p>Timer clearing the counts periodically. */
    private final Cleaner _cleaner;
    /** <p>Most floods from one peer before it is throttled. */
    private static final int MAX_FLOODS = 3;
    /** <p>How often the counts are cleared: 45 sec. */
    private static final long CLEAN_TIME = 45*1000L;

    /** <p>Creates a new FloodThrottler. */
    FloodThrottler() {
        this.counter = new ObjectCounter<>();
        _cleaner = new Cleaner();
        _cleaner.schedule(CLEAN_TIME);
    }

    /**
     * <p>Increments the counter and checks if the hash should be throttled.
     *
     * @param h the hash to check
     * @return true if the hash should be throttled
     */
    boolean shouldThrottle(Hash h) {
        return this.counter.increment(h) > MAX_FLOODS;
    }

    /**
     * <p>Stop the periodic cleaner. Call on facade shutdown.
     *
     * @since 0.9.70+
     */
    void cancel() {
        _cleaner.cancel();
    }

    /** <p>Clears the flood counts on a schedule. */
    private class Cleaner extends SimpleTimer2.TimedEvent {
        /** <p>Starts the cleaning schedule. */
        public Cleaner() { super(SimpleTimer2.getInstance()); }
        public void timeReached() {
            FloodThrottler.this.counter.decay(2);
            schedule(CLEAN_TIME);
        }
    }
}

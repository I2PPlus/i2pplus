package net.i2p.router.networkdb.kademlia;

import java.util.concurrent.Semaphore;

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
    /**
     * <p>Floods the router runs at once, whatever the key. The per-key counter
     * cannot see this: a sender working through a thousand distinct keys stays
     * under the per-key limit the whole time and still gets a thread each.
     */
    static final int MAX_CONCURRENT_FLOODS = 16;
    /** <p>Flood slots in flight, {@link #MAX_CONCURRENT_FLOODS} of them. */
    private final Semaphore _slots = new Semaphore(MAX_CONCURRENT_FLOODS);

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
     * <p>Takes one of the in-flight flood slots. The counter above answers how
     * often one key may be flooded; this answers how many floods run at once,
     * the number a sender cannot inflate by changing the key.
     *
     * @return true if a slot was taken and must be handed back with
     *         {@link #releaseFloodSlot()}, false if every slot is busy
     * @since 0.9.72+
     */
    boolean tryFloodSlot() {
        return _slots.tryAcquire();
    }

    /**
     * <p>Hands back one in-flight flood slot. Call it once for every
     * {@link #tryFloodSlot()} that returned true, or the router loses a slot
     * for the rest of its life.
     *
     * @since 0.9.72+
     */
    void releaseFloodSlot() {
        _slots.release();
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

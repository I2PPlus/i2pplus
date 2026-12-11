package net.i2p.client.streaming.impl;

import java.util.concurrent.atomic.AtomicInteger;
import net.i2p.data.Hash;
import net.i2p.util.ObjectCounter;
import net.i2p.util.RandomSource;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Count how often we have received an incoming connection
 * This offers basic DOS protection but is not a complete solution.
 *
 * @since 0.7.14
 */
class ConnThrottler {
    /** <p>Open connections counted per peer. */
    private final ObjectCounter<Hash> counter;
    /** <p>Most connections allowed from one peer. */
    private volatile int _max;
    /** <p>Most connections allowed from all peers together. */
    private volatile int _totalMax;
    /** <p>Connections open right now. */
    private final AtomicInteger _currentTotal;
    /** <p>Timer decaying the counts periodically. */
    private final Cleaner _cleaner;

    /**
     * <p>Connection throttle for incoming connection rates.
     *
     * @param max per-peer, 0 for unlimited
     * @param totalMax for all peers, 0 for unlimited
     * @param period how often the counters are reset, in ms
     * @param timer the timer pool the periodic counter reset is scheduled on
     */
    ConnThrottler(int max, int totalMax, long period, SimpleTimer2 timer) {
        _max = max;
        _totalMax = totalMax;
        this.counter = new ObjectCounter<>();
        _currentTotal = new AtomicInteger();
        long delay = (period / 2) + RandomSource.getInstance().nextLong(period / 2);
        _cleaner = new Cleaner(timer, period);
        _cleaner.schedule(delay);
    }

    /**
     * <p>Update the connection limits.
     * @param max per-peer, 0 for unlimited
     * @param totalMax for all peers, 0 for unlimited
     * @since 0.9.3
     */
    public void updateLimits(int max, int totalMax) {
        _max = max;
        _totalMax = totalMax;
    }

    /**
     * <p>Checks both individual and total. Increments before checking.
     *
     * @param h the destination hash of the peer asking to connect
     * @return true if the connection must be refused because a per-peer or overall limit
     *         was already exceeded
     */
    boolean shouldThrottle(Hash h) {
        // do this first, so we don't increment total if individual throttled
        if (_max > 0 && this.counter.increment(h) > _max)
            return true;
        if (_totalMax > 0 && _currentTotal.incrementAndGet() > _totalMax)
            return true;
        return false;
    }

    /**
     * <p>Check if throttled without incrementing.
     * @param h the destination hash to test against the per-peer limit
     * @return true if this peer has already opened more connections than its limit allows
     * @since 0.9.70+
     */
    boolean isThrottled(Hash h) {
        if (_max > 0)
            return this.counter.count(h) > _max;
        return false;
    }

    /**
     * <p>Checks if individual count is over the limit by this much. Does not increment.
     * @param h the destination hash to test against the per-peer limit
     * @param over the number of extra connections to allow beyond that limit
     * @return true if this peer's connection count exceeds its limit by more than over
     * @since 0.9.34
     */
    boolean isOverBy(Hash h, int over) {
        if (_max > 0)
            return this.counter.count(h) >  _max + over;
        return false;
    }

    /** <p>Decays the per-peer counts on a schedule. */
    private class Cleaner extends SimpleTimer2.TimedEvent {
        /** <p>How long between decays, in ms. */
        private final long _period;

        /**
         * <p>Starts the decay schedule.
         *
         * @param pool the timer the decays run on
         * @param period how long between decays, in ms
         */
        Cleaner(SimpleTimer2 pool, long period) {
            super(pool);
            _period = period;
        }

        /**
         * <p>Reset the counters when the period expires.
         */
        public void timeReached() {
            if (_totalMax > 0)
                _currentTotal.set(0);
            if (_max > 0)
                ConnThrottler.this.counter.clear();
            schedule(_period);
        }
    }
}

package net.i2p.router.tunnel.pool;

/**
 * <p>A tunnel pool's byte counters, sampled as the router runs, so a recent
 * window of the pool's traffic can be measured.
 * <p>
 * A pool's lifetime counters are a roll-up of everything it has moved since it
 * started, which cannot answer what a destination is moving now without dividing
 * by a window nobody recorded. The samples here make the window real: the oldest
 * and newest of them bound the period, and the difference between the two counters
 * is the bytes moved inside it.
 * <p>
 * The ring holds fifteen samples. Sampled on the router's 50s coalesce interval
 * that covers twelve and a half minutes, one spare ten-minute window. A pool
 * younger than the samples, or one nobody has sampled for a while, gets a shorter
 * window back - the rate is always measured over the span the samples actually
 * cover, never over a period they do not.
 * <p>
 * Written by the coalesce thread and read by whatever renders a page, so both
 * entry points hold the monitor: the ring is three arrays and an index, and a
 * reader that saw half a write would report a rate from a torn pair of samples.
 *
 * @since 0.9.72+
 */
class ByteRateSampler {

    /**
     * <p>Samples the ring holds: fifteen, which at the router's
     * {@code Router.COALESCE_TIME} interval covers twelve and a half minutes, so a
     * ten-minute window always has both of its ends in the ring.
     */
    static final int SAMPLES = 15;

    /** <p>When each sample was taken, on the clock the caller samples with. */
    private final long[] _times = new long[SAMPLES];

    /** <p>The pool's inbound byte counter at each sample. */
    private final long[] _in = new long[SAMPLES];

    /** <p>The pool's outbound byte counter at each sample. */
    private final long[] _out = new long[SAMPLES];

    /** <p>Where the next sample goes. */
    private int _next;
    /** <p>How many slots hold a sample, capped at the ring's size. */
    private int _count;

    /**
     * <p>An empty ring, ready for the first sample of a pool that has just started.
     */
    ByteRateSampler() {
    }

    /**
     * <p>Record where the pool's byte counters stand now. A sample stamped at the
     * same instant as the last one is dropped, so a caller that samples twice on
     * one pass cannot push a zero-length window into the ring.
     * <p>
     * Each counter is kept at the highest value seen. The pool's totals are a
     * roll-up of replaced tunnels plus a sum of the live ones, and a tunnel leaves
     * the live list a moment before it is credited to the roll-up, so a sample
     * landing in that moment reads lower than the one before it without any traffic
     * having gone backwards. Carrying the previous value forward keeps the ring
     * monotonic, which is what the difference between two samples assumes; a pool
     * that really did start over gets a new sampler with the pool.
     *
     * @param now the current time in ms
     * @param bytesIn the pool's lifetime inbound bytes
     * @param bytesOut the pool's lifetime outbound bytes
     */
    synchronized void sample(long now, long bytesIn, long bytesOut) {
        if (_count > 0 && now == _times[previous(_next)]) {
            return;
        }
        int last = previous(_next);
        _times[_next] = now;
        _in[_next] = _count > 0 ? Math.max(bytesIn, _in[last]) : bytesIn;
        _out[_next] = _count > 0 ? Math.max(bytesOut, _out[last]) : bytesOut;
        _next = (_next + 1) % SAMPLES;
        if (_count < SAMPLES) {
            _count++;
        }
    }

    /**
     * <p>What this pool moved per second across the newest stretch of samples that
     * fits inside {@code period}: the newest sample minus the oldest one still
     * inside the window, over the time between them.
     * <p>
     * When the ring holds no sample that far back - a pool that just started, or
     * one sampled only a couple of times - the window is the span the samples do
     * cover, so the figure is an average of something measured rather than of a
     * period nobody watched.
     *
     * @param inbound true for the bytes taken off the pool's tunnels, false for
     *                the bytes put onto them
     * @param period the window to measure over, in ms
     * @return the bytes per second, 0 while fewer than two samples exist or nothing
     *         moved inside the window
     */
    synchronized long bytesPerSecond(boolean inbound, long period) {
        if (_count < 2) {
            return 0;
        }
        int newest = previous(_next);
        int oldest = oldestInWindow(newest, _times[newest] - period);
        long[] values = inbound ? _in : _out;
        long bytes = values[newest] - values[oldest];
        long span = _times[newest] - _times[oldest];
        // Not positive means nothing moved inside the window, or the pool was
        // rebuilt under the sampler and the totals no longer mean what they did.
        if (bytes <= 0 || span <= 0) {
            return 0;
        }
        return bytes * 1000 / span;
    }

    /**
     * <p>The oldest sample no older than the window's start, walking back from the
     * newest while the samples stay inside it.
     *
     * @param newest the index of the newest sample
     * @param cutoff the window's start in ms
     * @return the index of the sample to measure from
     */
    private int oldestInWindow(int newest, long cutoff) {
        int oldest = newest;
        for (int i = 1; i < _count; i++) {
            int prev = previous(oldest);
            if (_times[prev] < cutoff) {
                break;
            }
            oldest = prev;
        }
        return oldest;
    }

    /**
     * <p>The index one slot before an index, wrapping at the ring's end.
     *
     * @param index the slot to step back from
     * @return the slot before it
     */
    private int previous(int index) {
        return (index - 1 + SAMPLES) % SAMPLES;
    }
}

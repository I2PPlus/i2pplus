package net.i2p.router.transport.udp;

import net.i2p.data.DataHelper;
import net.i2p.util.ObjectCounter;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Throttles connection attempts by IP address to prevent abuse.
 * Counts and limits requests from individual IPs within a time window.
 * IPv4 counts on the address itself, IPv6 on the /64 - the block a tenant
 * is handed - so one tenant's traffic cannot spend another's allowance.
 *
 * @since 0.9.3
 */
class IPThrottler {
    /** <p>Recent counts per address, keyed by {@link #throttleKey}. */
    private ObjectCounter<Object> _counter;
    /** <p>Most messages allowed from one IP in a window. */
    private final int _max;
    /** <p>How often the counts are decayed, in ms. */
    private final long _cleanTime;
    /** <p>What the counts are divided by on each decay pass. */
    private static final int DECAY_FACTOR = 2;
    /** <p>The decay timer, cancelled by {@link #shutdown()}. */
    private Cleaner _cleaner;

    /**
     * <p>Create an IP throttler.
     *
     * @param max the maximum count before throttling
     * @param time the cleanup interval in ms
     */
    public IPThrottler(int max, long time) {
        _max = max;
        _cleanTime = time;
        _counter = new ObjectCounter<>();
        _cleaner = new Cleaner();
        _cleaner.schedule(time);
    }

    /**
     * <p>Stops the decay timer and drops the counts. The timer re-arms
     * itself on every pass, so nothing else ends it, and an owner that
     * shuts down while the process keeps running would otherwise hold the
     * timer and its counters for the rest of the process.
     *
     * @since 0.9.72+
     */
    public void shutdown() {
        if (_cleaner != null) {
            _cleaner.cancel();
            _cleaner = null;
        }
        _counter.clear();
    }

    /**
     * <p>Increments before checking.
     *
     * @param ip the IP address bytes, 4 or 16 bytes long, counted unkeyed
     *           when it is neither
     * @return true if the IP should be throttled
     */
    public boolean shouldThrottle(byte[] ip) {
        Object key = throttleKey(ip);
        if (key == null) {return false;}
        return _counter.increment(key) > _max;
    }

    /**
     * <p>Reduces an address to a map key: the address itself for IPv4, the
     * first eight bytes for IPv6. Those eight bytes are the /64 an ISP
     * hands out, so counting on them throttles a tenant rather than one
     * host of many, and they are used whole - folding them into an int with
     * 4-bit shifts aliases unrelated addresses onto one counter.
     *
     * @param ip the raw address bytes, 4 or 16 bytes long
     * @return the key for that address, or null if the length is neither
     */
    static Object throttleKey(byte[] ip) {
        if (ip == null) {return null;}
        if (ip.length == 4) {return toInt(ip);}
        if (ip.length == 16) {
            return Long.valueOf(DataHelper.fromLong8(ip, 0));
        }
        return null;
    }

    /**
     * <p>Reduces an IPv4 address to a map key.
     *
     * @param ip the address bytes, 4 bytes long
     * @return the address as an unsigned big-endian int
     */
    private static Integer toInt(byte[] ip) {
        int rv = 0;
        for (int i = 0; i < 4; i++)
            rv |= (ip[i] & 0xff) << ((3-i)*8);
        return Integer.valueOf(rv);
    }

    /** <p>Decays the per-IP counts on a schedule. */
    private class Cleaner extends SimpleTimer2.TimedEvent {
        /** <p>Starts the cleaning schedule. */
        public Cleaner() { super(SimpleTimer2.getInstance()); }

        /** <p>Halves every counter and re-arms the schedule. */
        public void timeReached() {
            // Halved, not cleared. A clear makes the limit a step
            // function: an address can spend its whole allowance in the
            // last moment of one window and again in the first of the
            // next, and one quiet window wipes out what a flood built
            // up. Halving makes it a sliding window - a burst allowance
            // of max per window, and about half that sustained before an
            // address is held off
            _counter.decay(DECAY_FACTOR);
            schedule(_cleanTime);
        }
    }
}

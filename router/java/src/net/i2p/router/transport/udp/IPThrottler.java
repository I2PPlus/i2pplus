package net.i2p.router.transport.udp;

import net.i2p.util.ObjectCounter;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Throttles connection attempts by IP address to prevent abuse.
 * Counts and limits requests from individual IPs within a time window.
 * Supports both IPv4 (direct IP) and IPv6 (hashed first 8 bytes) addresses.
 *
 * @since 0.9.3
 */
class IPThrottler {
    /** <p>Recent messages counted per IP address. */
    private ObjectCounter<Integer> _counter;
    /** <p>Most messages allowed from one IP in a window. */
    private final int _max;
    /** <p>How often the counts are decayed, in ms. */
    private final long _cleanTime;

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
        new Cleaner().schedule(time);
    }

    /**
     * <p>Increments before checking.
     *
     * @param ip the IP address bytes
     * @return true if the IP should be throttled
     */
    public boolean shouldThrottle(byte[] ip) {
        // for IPv4 we simply use the IP;
        // for IPv6 we use a hash of the first 8 bytes
        Integer key;
        if (ip.length == 4)
            key = toInt(ip);
        else
            key = hashCode(ip);
        return _counter.increment(key) > _max;
    }

    /**
     * <p>Reduces an IP address to a map key.
     *
     * @param ip the address bytes
     * @return the key for that address
     */
    private static Integer toInt(byte[] ip) {
        int rv = 0;
        for (int i = 0; i < 4; i++)
            rv |= (ip[i] & 0xff) << ((3-i)*8);
        return Integer.valueOf(rv);
    }

    /**
     * <p>Hash an IP address for throttling.
     *
     * @param ip the raw address bytes, at least 8 bytes long
     * @return the hash value used as the throttle map key
     */
    private static Integer hashCode(byte[] ip) {
        int rv = 0;
        for (int i = 0; i < 8; i++) {
            rv ^= (ip[i] & 0xff) << (i * 4);
        }
        return Integer.valueOf(rv);
    }

    /** <p>Decays the per-IP counts on a schedule. */
    private class Cleaner extends SimpleTimer2.TimedEvent {
        /** <p>Starts the cleaning schedule. */
        public Cleaner() { super(SimpleTimer2.getInstance()); }
        public void timeReached() {
            _counter.clear();
            schedule(_cleanTime);
        }
    }
}

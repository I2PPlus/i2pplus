package net.i2p.router.transport.udp;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;

import org.junit.Test;

/**
 * <p>Ending a throttler's decay timer. The timer re-arms itself on every pass and
 * nothing else cancels it, so a throttler whose owner shut down kept a live
 * {@code SimpleTimer2} entry - and through it the counter map and the throttler
 * itself - for the rest of the process. A transport restart makes one of those
 * per restart.
 */
public class IPThrottlerShutdownTest {

    /** <p>An address to count. */
    private static final byte[] IP = {10, 0, 0, 1};

    /**
     * <p>Holds the shutdown cases - JUnit builds one instance per test method,
     * and the cases read no state from it.
     */
    public IPThrottlerShutdownTest() {
    }

    /**
     * <p>The decay timer is running while the throttler is in use and gone after
     * {@code shutdown()}, which is what releases the throttler and its counts.
     *
     * @throws Exception if the timer field is not reachable
     */
    @Test
    public void testShutdownEndsTheTimer() throws Exception {
        IPThrottler throttler = new IPThrottler(3, 60_000L);
        assertNotNull(timer(throttler));
        throttler.shutdown();
        assertNull(timer(throttler));
    }

    /**
     * <p>The counts go with the timer: an address that had reached its limit is
     * counted from scratch afterwards, so a throttler handed back to service does
     * not carry the previous owner's tenants.
     */
    @Test
    public void testShutdownDropsTheCounts() {
        IPThrottler throttler = new IPThrottler(2, 60_000L);
        assertFalse(throttler.shouldThrottle(IP));
        assertFalse(throttler.shouldThrottle(IP));
        assertTrue(throttler.shouldThrottle(IP));
        throttler.shutdown();
        assertFalse(throttler.shouldThrottle(IP));
    }

    /**
     * <p>Shutting down twice is harmless - a transport stopped and restarted, or
     * stopped by both its own shutdown and a context shutdown hook, must not fail
     * on the second pass.
     */
    @Test
    public void testShutdownIsIdempotent() {
        IPThrottler throttler = new IPThrottler(2, 60_000L);
        throttler.shutdown();
        throttler.shutdown();
        assertFalse(throttler.shouldThrottle(IP));
    }

    /**
     * <p>The decay timer this throttler armed.
     *
     * @param throttler the throttler to inspect
     * @return the timer, null once it has been cancelled
     * @throws Exception if the field is not reachable
     */
    private static Object timer(IPThrottler throttler) throws Exception {
        Field field = IPThrottler.class.getDeclaredField("_cleaner");
        field.setAccessible(true);
        return field.get(throttler);
    }
}

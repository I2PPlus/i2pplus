package net.i2p.router.transport.udp;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.junit.Test;

/**
 * <p>How the per-IP allowance ages between windows. Clearing the counts at each
 * pass makes the limit a step function: an address can spend its whole allowance
 * in the last moment of one window and again in the first moment of the next, and
 * one quiet window wipes out what a flood built up.
 */
public class IPThrottlerWindowTest {

    /** <p>An address to count. */
    private static final byte[] IP = {10, 0, 0, 1};

    /**
     * <p>Holds the window cases - JUnit builds one instance per test method, and
     * the cases read no state from it.
     */
    public IPThrottlerWindowTest() {
    }

    /**
     * <p>A decay pass halves what an address had built up rather than wiping it, so
     * an address that spent its whole allowance is still held off in the next
     * window, and one that goes quiet falls back to nothing over a few windows.
     *
     * @throws Exception if the decay pass is not reachable
     */
    @Test
    public void testADecayPassHalvesTheCount() throws Exception {
        IPThrottler throttler = new IPThrottler(2, 60_000L);
        assertFalse(throttler.shouldThrottle(IP));
        assertFalse(throttler.shouldThrottle(IP));
        assertTrue(throttler.shouldThrottle(IP));
        decay(throttler);
        // one message still fits, the next does not - the count came down, it did
        // not go to zero
        assertFalse(throttler.shouldThrottle(IP));
        assertTrue(throttler.shouldThrottle(IP));
        decay(throttler);
        decay(throttler);
        assertFalse(throttler.shouldThrottle(IP));
    }

    /**
     * <p>An address that stops sending is forgotten within a few windows, so a
     * throttle does not carry old grudges past the traffic that earned them.
     *
     * @throws Exception if the decay pass is not reachable
     */
    @Test
    public void testAQuietAddressIsForgotten() throws Exception {
        IPThrottler throttler = new IPThrottler(4, 60_000L);
        for (int i = 0; i < 4; i++)
            assertFalse(throttler.shouldThrottle(IP));
        assertTrue(throttler.shouldThrottle(IP));
        for (int i = 0; i < 3; i++)
            decay(throttler);
        assertFalse(throttler.shouldThrottle(IP));
    }

    /**
     * <p>Runs one decay pass without waiting for the schedule.
     *
     * @param throttler the throttler to age
     * @throws Exception if the decay pass is not reachable
     */
    private static void decay(IPThrottler throttler) throws Exception {
        Field field = IPThrottler.class.getDeclaredField("_cleaner");
        field.setAccessible(true);
        Object cleaner = field.get(throttler);
        Method method = cleaner.getClass().getDeclaredMethod("timeReached");
        method.setAccessible(true);
        method.invoke(cleaner);
    }
}

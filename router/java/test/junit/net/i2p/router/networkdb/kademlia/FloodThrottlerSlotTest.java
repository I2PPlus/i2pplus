package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>The cap on how many floods a floodfill runs at once. The per-key throttle
 * counts stores per key over a window, so a sender working through distinct keys
 * never trips it - and each of those stores used to start its own worker thread,
 * one per key, with nothing above it but the arrival rate of store messages.
 *
 * @since 0.9.72+
 */
public class FloodThrottlerSlotTest {

    /** <p>Runs the cases; each one builds its own throttler.</p> */
    public FloodThrottlerSlotTest() {}

    /**
     * <p>A distinct hash to use as a store key.
     *
     * @param n written into the first byte, so different values give different keys
     * @return a 32-byte hash
     */
    private static Hash hash(int n) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) n;
        return Hash.create(data);
    }

    /** <p>The slots run out at the cap, and one released slot lets exactly one more flood in.</p> */
    @Test
    public void testSlotsAreBounded() {
        FloodThrottler ft = new FloodThrottler();
        for (int i = 0; i < FloodThrottler.MAX_CONCURRENT_FLOODS; i++) {
            assertTrue("slot " + i + " should be available", ft.tryFloodSlot());
        }
        assertFalse("one flood past the cap", ft.tryFloodSlot());
        ft.releaseFloodSlot();
        assertTrue(ft.tryFloodSlot());
        assertFalse(ft.tryFloodSlot());
    }

    /**
     * <p>A slot taken is a slot handed back: a long run of floods leaves the cap
     * where it started. A release without an acquire, the shape the render
     * semaphore had, would leave this counter growing without bound.
     */
    @Test
    public void testSlotsDoNotDrift() {
        FloodThrottler ft = new FloodThrottler();
        for (int i = 0; i < 500; i++) {
            assertTrue("flood " + i, ft.tryFloodSlot());
            ft.releaseFloodSlot();
        }
        for (int i = 0; i < FloodThrottler.MAX_CONCURRENT_FLOODS; i++) {
            assertTrue(ft.tryFloodSlot());
        }
        assertFalse(ft.tryFloodSlot());
    }

    /**
     * <p>The case the per-key throttle cannot see: a hundred distinct keys, each
     * under its own allowance. Every one passes the key check, and the slots are
     * what keep the floods down to the cap instead of a hundred worker threads.
     */
    @Test
    public void testDistinctKeysDoNotWidenTheCap() {
        FloodThrottler ft = new FloodThrottler();
        int flooded = 0;
        for (int i = 0; i < 100; i++) {
            Hash key = hash(i);
            if (!ft.shouldThrottle(key) && ft.tryFloodSlot()) {
                flooded++;
            }
        }
        assertEquals(FloodThrottler.MAX_CONCURRENT_FLOODS, flooded);
    }

    /** <p>The per-key allowance is untouched by the slots: three floods per key per window.</p> */
    @Test
    public void testPerKeyLimitUnchanged() {
        FloodThrottler ft = new FloodThrottler();
        Hash key = hash(7);
        assertFalse(ft.shouldThrottle(key));
        assertFalse(ft.shouldThrottle(key));
        assertFalse(ft.shouldThrottle(key));
        assertTrue(ft.shouldThrottle(key));
    }
}

package net.i2p.i2ptunnel;

import static org.junit.Assert.*;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * <p>Tests the per-tunnel concurrent-connection admission gate in
 * I2PTunnelServer: acquireConnectionSlot() / releaseConnectionSlot().
 *
 * @since 0.9.71+
 */
public class ConnectionGateTest {

    /**
     * <p>Null/empty config falls back to the built-in default cap.
     */
    @Test
    public void testResolveDefaultWhenUnset() {
        assertEquals(I2PTunnelClientBase.DEFAULT_MAX_CONNECTIONS,
                     I2PTunnelClientBase.resolveMaxConnections(null));
    }

    /**
     * <p>A valid positive integer config is honored verbatim.
     */
    @Test
    public void testResolveHonorsPositiveConfig() {
        assertEquals(128, I2PTunnelClientBase.resolveMaxConnections("128"));
        assertEquals(1, I2PTunnelClientBase.resolveMaxConnections("1"));
    }

    /**
     * <p>Zero/negative/garbage config is rejected so a typo or an explicit "disable"
     * cannot turn the flood-shedding cap off (an unbounded cap is the bug we are fixing).
     */
    @Test
    public void testResolveRejectsZeroNegativeAndGarbage() {
        assertEquals(I2PTunnelClientBase.DEFAULT_MAX_CONNECTIONS,
                     I2PTunnelClientBase.resolveMaxConnections("0"));
        assertEquals(I2PTunnelClientBase.DEFAULT_MAX_CONNECTIONS,
                     I2PTunnelClientBase.resolveMaxConnections("-5"));
        assertEquals(I2PTunnelClientBase.DEFAULT_MAX_CONNECTIONS,
                     I2PTunnelClientBase.resolveMaxConnections("abc"));
    }

    /**
     * <p>Cap of 0 (unlimited) always admits and never touches the counter.
     */
    @Test
    public void testUnlimitedAlwaysAdmits() {
        AtomicInteger active = new AtomicInteger();
        for (int i = 0; i < 10000; i++) {
            assertTrue("unlimited must admit", I2PTunnelServer.acquireConnectionSlot(0, active));
        }
        assertEquals("unlimited must not count reservations", 0, active.get());
    }

    /**
     * <p>Negative cap behaves like unlimited (defensive clamp on config parse).
     */
    @Test
    public void testNegativeCapUnlimited() {
        AtomicInteger active = new AtomicInteger();
        assertTrue(I2PTunnelServer.acquireConnectionSlot(-5, active));
        assertEquals(0, active.get());
    }

    /**
     * <p>Under the cap every acquire succeeds and the active count tracks reservations.
     */
    @Test
    public void testAcquireUpToCap() {
        AtomicInteger active = new AtomicInteger();
        for (int i = 1; i <= 4; i++) {
            assertTrue("acquire #" + i + " must succeed", I2PTunnelServer.acquireConnectionSlot(4, active));
            assertEquals(i, active.get());
        }
    }

    /**
     * <p>The (cap+1)th acquire is rejected and leaves the count at the cap.
     */
    @Test
    public void testRejectOverCap() {
        AtomicInteger active = new AtomicInteger();
        int cap = 4;
        for (int i = 0; i < cap; i++) {
            assertTrue(I2PTunnelServer.acquireConnectionSlot(cap, active));
        }
        assertFalse("over cap must be rejected", I2PTunnelServer.acquireConnectionSlot(cap, active));
        assertEquals("rejected acquire must not count", cap, active.get());
    }

    /**
     * <p>Releasing a slot makes room for the next acquire.
     */
    @Test
    public void testReleaseFreesSlot() {
        AtomicInteger active = new AtomicInteger();
        int cap = 2;
        assertTrue(I2PTunnelServer.acquireConnectionSlot(cap, active));
        assertTrue(I2PTunnelServer.acquireConnectionSlot(cap, active));
        assertFalse(I2PTunnelServer.acquireConnectionSlot(cap, active));
        I2PTunnelServer.releaseConnectionSlot(active);
        assertTrue("released slot must be reusable", I2PTunnelServer.acquireConnectionSlot(cap, active));
        assertEquals(2, active.get());
    }

    /**
     * <p>The gate tolerates an unbalanced release (e.g. a cap configured on mid-flight
     * while unlimited connections are live): the counter clamps, never goes negative.
     */
    @Test
    public void testReleaseClampsAtZero() {
        AtomicInteger active = new AtomicInteger();
        I2PTunnelServer.releaseConnectionSlot(active);
        I2PTunnelServer.releaseConnectionSlot(active);
        assertEquals("release must clamp at zero", 0, active.get());
        // still admits afterwards
        assertTrue(I2PTunnelServer.acquireConnectionSlot(1, active));
    }

    /**
     * <p>Full cycle: admit, use, release, repeat stays balanced at the cap.
     */
    @Test
    public void testCycleBalanced() {
        AtomicInteger active = new AtomicInteger();
        int cap = 3;
        for (int i = 0; i < 1000; i++) {
            assertTrue(I2PTunnelServer.acquireConnectionSlot(cap, active));
            assertEquals(1, active.get());
            I2PTunnelServer.releaseConnectionSlot(active);
            assertEquals(0, active.get());
        }
    }

    // =====================================================================
    // Queue-depth admission gate (shouldRejectOnQueue)
    // =====================================================================

    /** <p>Disabled gate (capacity or threads &lt;= 0) never rejects. */
    @Test
    public void testQueueGateDisabled() {
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(10000, 0, 0, 8));
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(10000, 2048, 0, 0));
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(10000, -1, -1, -1));
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(10000, 2048, 16, 0, 5000));
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(10000, 0, 16, 8, 5000));
    }

    /** <p>Free handler threads: admit even with a deep backlog (drain starts immediately). */
    @Test
    public void testQueueGateAdmitsWhenPoolHasFreeThreads() {
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(0, 2048, 4, 8));
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(10, 2048, 4, 8));
        // Deep queue but active < threads: free handlers absorb it.
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(200, 2048, 4, 8, 4600));
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(1000, 2048, 7, 8, 4600));
        // Mid-size pool under load with partial occupancy.
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(42, 2048, 5, 9, 4600));
    }

    /** <p>Queue at/over 90% of capacity: reject regardless of free threads (AbortPolicy). */
    @Test
    public void testQueueGateRejectsNearCapacity() {
        assertTrue(I2PTunnelServer.shouldRejectOnQueue(1844, 2048, 4, 8));  // 90%
        assertTrue(I2PTunnelServer.shouldRejectOnQueue(2048, 2048, 4, 8));  // full
        assertTrue(I2PTunnelServer.shouldRejectOnQueue(5000, 2048, 4, 8));  // over
        assertTrue(I2PTunnelServer.shouldRejectOnQueue(1844, 2048, 0, 8, 100)); // free threads, still capacity
    }

    /**
     * <p>Fully busy pool whose backlog drains within the budget: admit (queued
     * requests are served promptly instead of dropped).
     */
    @Test
    public void testQueueGateAdmitsWhenDrainWithinBudget() {
        // active == threads, queue=42, handle=4600ms, threads=9 -> drain ~21.5s < 30s
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(42, 2048, 9, 9, 4600));
        // Fast handlers: deep queue still clears in time.
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(100, 2048, 8, 8, 200));
        // Back-compat overload uses DEFAULT_HANDLE_MS; small backlog on small pool.
        assertFalse(I2PTunnelServer.shouldRejectOnQueue(32, 2048, 8, 8));
    }

    /**
     * <p>Fully busy pool whose estimated drain exceeds the budget: reject
     * (hopeless backlog fails fast rather than pinning sockets for minutes).
     */
    @Test
    public void testQueueGateRejectsWhenDrainExceedsBudget() {
        // queue=100, handle=4600, threads=8 -> drain ~57.5s > 30s
        assertTrue(I2PTunnelServer.shouldRejectOnQueue(100, 2048, 8, 8, 4600));
        // queue=60, handle=4600, threads=9 -> drain ~30.7s > 30s
        assertTrue(I2PTunnelServer.shouldRejectOnQueue(60, 2048, 9, 9, 4600));
        // Absurd handle time with any real backlog on a busy pool.
        assertTrue(I2PTunnelServer.shouldRejectOnQueue(50, 2048, 16, 16, 60_000));
    }

    /** <p>parseServerThreadOverride: null / garbage / below-floor -&gt; -1; valid passthrough. */
    @Test
    public void testParseServerThreadOverride() {
        assertEquals(-1, I2PTunnelServer.parseServerThreadOverride(null));
        assertEquals(-1, I2PTunnelServer.parseServerThreadOverride(""));
        assertEquals(-1, I2PTunnelServer.parseServerThreadOverride("abc"));
        assertEquals(-1, I2PTunnelServer.parseServerThreadOverride("1"));
        assertEquals(-1, I2PTunnelServer.parseServerThreadOverride("0"));
        assertEquals(-1, I2PTunnelServer.parseServerThreadOverride("-5"));
        assertEquals(2, I2PTunnelServer.parseServerThreadOverride("2"));
        assertEquals(64, I2PTunnelServer.parseServerThreadOverride("64"));
        assertEquals(64, I2PTunnelServer.parseServerThreadOverride(" 64 "));
        assertEquals(16384, I2PTunnelServer.parseServerThreadOverride("16384"));
    }

    /**
     * <p>The two refusals name themselves. A queue at capacity and a backlog that
     * would drain too slowly both used to be "true", so the one number could not say
     * whether to size the queue or look at why the handlers are slow.
     */
    @Test
    public void testRejectReasonSeparatesTheTwoRefusals() {
        // Nine tenths of capacity, handlers free - the queue, not the handlers.
        assertEquals(I2PTunnelServer.REJECT_QUEUE_FULL,
                     I2PTunnelServer.rejectReason(90, 100, 1, 8, 1000));
        // Well inside capacity, every thread busy, and the backlog cannot drain.
        assertEquals(I2PTunnelServer.REJECT_QUEUE_DRAIN,
                     I2PTunnelServer.rejectReason(60, 2048, 9, 9, 4600));
        // Same depth, one handler free - admitted, the backlog drains on its own.
        assertEquals(I2PTunnelServer.REJECT_NONE,
                     I2PTunnelServer.rejectReason(60, 2048, 8, 9, 4600));
        // Gate disabled by an unbounded queue or an unknown pool size.
        assertEquals(I2PTunnelServer.REJECT_NONE,
                     I2PTunnelServer.rejectReason(90, 0, 9, 9, 4600));
        assertEquals(I2PTunnelServer.REJECT_NONE,
                     I2PTunnelServer.rejectReason(90, 100, 9, 0, 4600));
    }

    /** <p>The drain estimate the reject row prints, and the fallback handler time. */
    @Test
    public void testQueueDrainEstimate() {
        // 120 tasks, 4 busy workers, 2s each -> 60s across the pool.
        assertEquals(60_000L, I2PTunnelServer.queueDrainMs(120, 4, 2000));
        // No sample: the default handler time is used, not zero.
        assertEquals(120 * I2PTunnelServer.DEFAULT_HANDLE_MS / 4,
                     I2PTunnelServer.queueDrainMs(120, 4, 0));
        assertEquals(0L, I2PTunnelServer.queueDrainMs(120, 0, 2000));
        // The budget is what separates the two outcomes, on both sides.
        assertEquals(I2PTunnelServer.REJECT_NONE,
                     I2PTunnelServer.rejectReason(50, 2048, 8, 8, 2000));
        assertEquals(I2PTunnelServer.REJECT_QUEUE_DRAIN,
                     I2PTunnelServer.rejectReason(130, 2048, 8, 8, 2000));
    }

    /** <p>The boolean the older callers use agrees with the reason, on every path. */
    @Test
    public void testBooleanAgreesWithReason() {
        int[][] cases = {{90, 100, 1, 8}, {60, 2048, 9, 9}, {60, 2048, 8, 9}, {0, 384, 0, 8},
                         {345, 384, 183, 183}, {10, 384, 183, 183}};
        for (int[] c : cases) {
            for (long handle : new long[] {0, 500, 5000}) {
                boolean rej = I2PTunnelServer.shouldRejectOnQueue(c[0], c[1], c[2], c[3], handle);
                assertEquals(rej,
                             I2PTunnelServer.rejectReason(c[0], c[1], c[2], c[3], handle) !=
                             I2PTunnelServer.REJECT_NONE);
            }
        }
    }
}

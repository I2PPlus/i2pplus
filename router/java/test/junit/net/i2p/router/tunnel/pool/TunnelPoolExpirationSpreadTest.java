package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests how a pass that builds several replacements at one instant spreads their
 * expirations. Independent random staggers drawn at the same instant cluster, so a
 * pool's whole set reaches its expiry together and the pool asks for every
 * replacement at once - more than the build path can answer at a 55% success rate.
 * These pin the slot spread, the bounds that keep a lease inside the NetDb's
 * future-lease rejection window, and the cap that stops a short-lifetime pool from
 * being churned harder by the spread than the spread helps it.
 *
 * @since 0.9.72+
 */
public class TunnelPoolExpirationSpreadTest {

    /** <p>The configured lifetime on a live router: 10m of lease plus a 1m grace. */
    private static final long LIFETIME = 11L * 60 * 1000;

    /** <p>The NetDb rejects a lease ending more than this far in the future. */
    private static final long FUTURE_LEASE_BOUNDARY = 15L * 60 * 1000;

    /**
     * <p>Runs the spread; the fixtures are per test.
     */
    public TunnelPoolExpirationSpreadTest() {}

    /**
     * <p>A batch is placed in order across the band, one slot each, so the pool
     * replaces its tunnels one at a time instead of all in one pass.
     */
    @Test
    public void testBatchIsSpreadInOrderAcrossTheBand() {
        int batch = 4;
        long first = TunnelPool.expirationSlotMs(LIFETIME, 0, batch);
        long last = TunnelPool.expirationSlotMs(LIFETIME, batch - 1, batch);
        long slot = (TunnelPool.maxExpirationLeadMs(LIFETIME) +
                     TunnelPool.maxExpirationStagger(LIFETIME)) / batch;
        for (int i = 0; i < batch; i++) {
            assertEquals("slot " + i, first + i * slot, TunnelPool.expirationSlotMs(LIFETIME, i, batch));
        }
        assertTrue("spread must be positive", last > first);
        // The batch covers the whole band: first at the lead, last ending at the
        // far edge once its slot's jitter is added.
        assertEquals(-TunnelPool.maxExpirationLeadMs(LIFETIME), first);
        assertEquals(TunnelPool.maxExpirationStagger(LIFETIME), last + slot);
    }

    /**
     * <p>Nothing a batch produces, jitter included, may put a lease past the
     * NetDb's future-lease rejection boundary - a lease the store drops is a
     * destination nobody can reach.
     */
    @Test
    public void testNeverPastTheFutureLeaseBoundary() {
        for (int batch = 1; batch <= 8; batch++) {
            long slot = (TunnelPool.maxExpirationLeadMs(LIFETIME) +
                         TunnelPool.maxExpirationStagger(LIFETIME)) / batch;
            for (int i = 0; i < batch; i++) {
                long offset = TunnelPool.expirationSlotMs(LIFETIME, i, batch);
                long withJitter = offset + Math.max(0, slot - 1);
                assertTrue("batch " + batch + " slot " + i,
                           LIFETIME + withJitter <= FUTURE_LEASE_BOUNDARY - 15 * 1000);
            }
        }
    }

    /** <p>The lead is a quarter of the lifetime at most, so a short-lifetime pool
     * is not retired meaningfully earlier just to spread it. */
    @Test
    public void testLeadIsCappedAtQuarterLifetime() {
        assertEquals(60 * 1000L, TunnelPool.maxExpirationLeadMs(4 * 60 * 1000));
        assertEquals(TunnelPool.EXPIRATION_LEAD_MS, TunnelPool.maxExpirationLeadMs(20 * 60 * 1000));
    }

    /**
     * <p>A lifetime that already reaches the future-lease boundary gets no extra
     * time; the only room left is to retire the tunnel earlier.
     */
    @Test
    public void testNoHeadroomSpreadsEarlierOnly() {
        long lifetime = 15L * 60 * 1000;
        assertEquals(0, TunnelPool.maxExpirationStagger(lifetime));
        for (int i = 0; i < 4; i++) {
            long offset = TunnelPool.expirationSlotMs(lifetime, i, 4);
            assertTrue("offset " + offset, offset <= 0);
            assertTrue("offset " + offset, offset >= -TunnelPool.maxExpirationLeadMs(lifetime));
        }
    }

    /** <p>A degenerate batch or an out-of-range index is clamped, not a divide by
     * zero and not an offset outside the band. */
    @Test
    public void testDegenerateInputsAreClamped() {
        long solo = TunnelPool.expirationSlotMs(LIFETIME, 0, 1);
        assertEquals(solo, TunnelPool.expirationSlotMs(LIFETIME, 0, 0));
        assertEquals(solo, TunnelPool.expirationSlotMs(LIFETIME, -3, 1));
        assertEquals(TunnelPool.expirationSlotMs(LIFETIME, 3, 4), TunnelPool.expirationSlotMs(LIFETIME, 9, 4));
        for (int batch = 1; batch <= 8; batch++) {
            for (int i = 0; i < batch; i++) {
                long offset = TunnelPool.expirationSlotMs(LIFETIME, i, batch);
                assertTrue("offset " + offset, offset >= -TunnelPool.maxExpirationLeadMs(LIFETIME));
                assertTrue("offset " + offset, offset <= TunnelPool.maxExpirationStagger(LIFETIME));
            }
        }
    }

    /**
     * <p>Spreading must not raise the build rate: the average offset over a batch
     * stays close to the nominal lifetime, so a pool builds no more tunnels per
     * hour than the configured lifetime asks for.
     */
    @Test
    public void testAverageOffsetStaysNearTheNominalLifetime() {
        for (int batch = 1; batch <= 8; batch++) {
            long sum = 0;
            for (int i = 0; i < batch; i++) {
                sum += TunnelPool.expirationSlotMs(LIFETIME, i, batch);
            }
            long slot = (TunnelPool.maxExpirationLeadMs(LIFETIME) +
                         TunnelPool.maxExpirationStagger(LIFETIME)) / batch;
            // The mean of the slot starts plus the mean jitter sits within one slot
            // of the nominal lifetime.
            long mean = sum / batch + slot / 2;
            assertTrue("batch " + batch + " mean " + mean, Math.abs(mean) <= slot);
        }
    }

    /** <p>A lifetime too short to spare a quarter of itself, with no headroom
     * either, gets no spread at all rather than a negative band. */
    @Test
    public void testNoBandNoOffset() {
        // maxExpirationStagger is 0 at or past the boundary, and the lead is a
        // quarter of the lifetime, so the band is only ever the lead.
        assertEquals(0, TunnelPool.expirationSlotMs(0, 0, 4));
    }
}

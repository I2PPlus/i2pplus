package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Whether a dead-lease republish can change anything, and how often it says so.
 *
 * <p>A pool whose advertised leases have all lost their session to the local hop still
 * has to republish - a LeaseSet that stops being flooded stops being findable, and a
 * hosted destination should be reachable again when its session comes back. But with no
 * live lease to swap in, {@link TunnelPool#withholdDeadLease(int)} refuses to empty the
 * set and the same leases go straight back into it, so the publish changes nothing
 * while the row reads as a correction. Measured on a live router: 26 such rows across 6
 * pools in 22 minutes, one per pool per minute, for a condition that was one shortage
 * per pool.
 *
 * <p>The predicate is pure, so no pool is required.
 *
 * @since 0.9.72+
 */
public class TunnelPoolRepublishReplacementTest {

    /** <p>Runs the replacement cases; it holds no state. */
    public TunnelPoolRepublishReplacementTest() {}

    /**
     * <p>No live lease, so the rebuilt set is the set it already has. The publish
     * still happens - that is the lifetime refresh, not a correction - but it must not
     * be reported as one.
     */
    @Test
    public void nothingToSwapIn() {
        assertFalse(TunnelPool.republishHasReplacement(0));
        assertFalse(TunnelPool.republishHasReplacement(-1));
    }

    /**
     * <p>One live tunnel is enough to change the set, because the collection pass
     * withholds the dead lease as soon as any live lease remains. The bar is the same
     * one the withholding uses, and pinning the two together is what stops a future
     * edit raising one and leaving the other to decide a different question.
     */
    @Test
    public void oneLiveLeaseChangesTheSet() {
        assertTrue(TunnelPool.republishHasReplacement(1));
        assertTrue(TunnelPool.republishHasReplacement(8));
        for (int live = -2; live <= 12; live++) {
            assertEquals("live=" + live, TunnelPool.withholdDeadLease(live),
                         TunnelPool.republishHasReplacement(live));
        }
    }

    /**
     * <p>The row is throttled harder than the publish. The publish has to keep its
     * minute cadence or the LeaseSet ages out of the floodfills; the row says the same
     * sentence every minute while the pool waits for a replacement build, and six
     * pools at one row a minute is the 26 rows in 22 minutes this separates.
     */
    @Test
    public void theRowIsThrottledBelowThePublish() {
        long publishGap = TunnelPool.DEAD_LEASE_REPUBLISH_GAP_MS;
        long rowGap = TunnelPool.DEAD_LEASE_NOTHING_LOG_GAP_MS;
        assertTrue("row gap " + rowGap + " must exceed publish gap " + publishGap,
                   rowGap > publishGap);
        // and the publish cadence itself is unchanged by this
        assertEquals(60 * 1000L, publishGap);
    }
}

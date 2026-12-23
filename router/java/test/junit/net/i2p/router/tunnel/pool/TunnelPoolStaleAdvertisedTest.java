package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins the decision to republish a hosted LeaseSet once this pool's churn has
 * taken tunnels out from under it, rather than waiting for the set to expire by
 * date.
 * <p>
 * The case is a hosted destination that goes quiet for its clients. Measured on
 * a live router on 2026-12-23: one pool published at 14:11, 14:20, 14:21 and
 * 14:33 while roughly ten of its tunnels were pruned as non-GOOD or cleaned up
 * as expired zombies in the same window, nothing published for the following 17
 * minutes, and 94 of 101 connects to that destination died with an unanswered
 * SYN. Every lease in the advertised set had been replaced long before the set
 * expired, and nothing in the refresh path looked at that.
 * <p>
 * The threshold is a third of the advertised leases, not all of them: a new
 * LeaseSet has to reach the floodfills and be re-fetched by the peers that will
 * carry a connection before the old one stops working, so a republish triggered
 * when the advertised set is already empty buys nothing.
 *
 * @since 0.9.72+
 */
public class TunnelPoolStaleAdvertisedTest {

    /** <p>JUnit fixture object; every test calls the static decision directly. */
    public TunnelPoolStaleAdvertisedTest() {
    }

    /** <p>The floor the decision is measured against, restated here so a change
     * to it has to be a deliberate edit in two places.</p> */
    private static final long BOUND_MS = TunnelPool.STALE_ADVERTISED_REPUBLISH_MS;

    /** <p>Now, as a round number so the publish ages below read as offsets.</p> */
    private static final long NOW = 10L * 60 * 1000L;

    /**
     * <p>A third of the advertised leases gone is enough: six advertised, four
     * still name a live tunnel, so two have been replaced and the set is on its
     * way to describing nothing.
     *
     * @since 0.9.72+
     */
    @Test
    public void aThirdOfTheAdvertisedLeasesIsEnough() {
        assertTrue(TunnelPool.advertisedSetIsStale(6, 4, 0, NOW, BOUND_MS));
        assertTrue(TunnelPool.advertisedSetIsStale(6, 4, NOW - 5L * 60 * 1000L, NOW, BOUND_MS));
    }

    /**
     * <p>Under a third, the advertised set still describes most of the pool and
     * the throttle stands.
     *
     * @since 0.9.72+
     */
    @Test
    public void aSingleLeaseOfChurnOnSixIsNotEnough() {
        assertFalse(TunnelPool.advertisedSetIsStale(6, 5, 0, NOW, BOUND_MS));
        assertFalse(TunnelPool.advertisedSetIsStale(10, 8, 0, NOW, BOUND_MS));
    }

    /**
     * <p>The threshold is a fraction, so it moves with the size of the advertised
     * set: a full pool of ten republishes at three lost leases, a two-lease pool
     * at one.
     *
     * @since 0.9.72+
     */
    @Test
    public void theThresholdScalesWithTheAdvertisedSet() {
        assertTrue(TunnelPool.advertisedSetIsStale(10, 7, 0, NOW, BOUND_MS));
        assertFalse(TunnelPool.advertisedSetIsStale(10, 8, 0, NOW, BOUND_MS));
        assertTrue(TunnelPool.advertisedSetIsStale(3, 2, 0, NOW, BOUND_MS));
        assertFalse(TunnelPool.advertisedSetIsStale(3, 3, 0, NOW, BOUND_MS));
        assertTrue(TunnelPool.advertisedSetIsStale(2, 1, 0, NOW, BOUND_MS));
    }

    /**
     * <p>The old behaviour - republish only when no advertised lease names a live
     * tunnel any more - is the far end of this range, and it is reached here too.
     * It is not the trigger, and waiting for it is what left the destination
     * unreachable for 17 minutes.
     *
     * @since 0.9.72+
     */
    @Test
    public void theWholeSetGoneIsStillStale() {
        assertTrue(TunnelPool.advertisedSetIsStale(6, 1, 0, NOW, BOUND_MS));
    }

    /**
     * <p>A pool with no live tunnel is not this decision's case: publishing an
     * empty LeaseSet makes the destination unreachable rather than early, and the
     * below-quantity path already owns that pool.
     *
     * @since 0.9.72+
     */
    @Test
    public void aPoolWithNoLiveTunnelIsLeftAlone() {
        assertFalse(TunnelPool.advertisedSetIsStale(6, 0, 0, NOW, BOUND_MS));
        assertFalse(TunnelPool.advertisedSetIsStale(0, 0, 0, NOW, BOUND_MS));
    }

    /**
     * <p>Nothing advertised means nothing to be stale about - the set is missing
     * or expired, and the expiring-set path forces for that on its own.
     *
     * @since 0.9.72+
     */
    @Test
    public void anEmptyAdvertisedSetIsNotStale() {
        assertFalse(TunnelPool.advertisedSetIsStale(0, 4, 0, NOW, BOUND_MS));
        assertFalse(TunnelPool.advertisedSetIsStale(-1, 4, 0, NOW, BOUND_MS));
    }

    /**
     * <p>The floor runs from the last publish, so a pool that churns every couple
     * of minutes cannot republish twice inside a minute. The boundary is
     * inclusive: at exactly the floor the publish is allowed again.
     *
     * @since 0.9.72+
     */
    @Test
    public void theFloorRunsFromTheLastPublish() {
        long last = NOW - 30 * 1000L;
        assertFalse(TunnelPool.advertisedSetIsStale(6, 1, last, NOW, BOUND_MS));
        assertTrue(TunnelPool.advertisedSetIsStale(6, 1, NOW - BOUND_MS, NOW, BOUND_MS));
        assertTrue(TunnelPool.advertisedSetIsStale(6, 1, NOW - BOUND_MS - 1, NOW, BOUND_MS));
    }

    /**
     * <p>A pool that has never published has no floor to wait out - the first
     * LeaseSet is the one that has to reach the floodfills at all.
     *
     * @since 0.9.72+
     */
    @Test
    public void anUnpublishedPoolIsNeverHeldBack() {
        assertTrue(TunnelPool.advertisedSetIsStale(6, 4, 0, NOW, BOUND_MS));
        assertFalse(TunnelPool.advertisedSetIsStale(6, 5, 0, NOW, BOUND_MS));
    }

    /**
     * <p>The floor is a minute: long enough that a pool turning over one tunnel
     * every couple of minutes cannot storm a republish, short enough that the
     * 17-minute gap measured on a live router cannot recur.
     *
     * @since 0.9.72+
     */
    @Test
    public void theFloorIsAMinute() {
        assertEquals(60 * 1000L, TunnelPool.STALE_ADVERTISED_REPUBLISH_MS);
    }

    /**
     * <p>The churn floor is a third of the advertised leases, and it is a
     * fraction rather than a count so it means the same thing for a two-lease
     * pool and a ten-lease one.
     *
     * @since 0.9.72+
     */
    @Test
    public void theChurnFloorIsAThird() {
        assertEquals(0.30D, TunnelPool.ADVERTISED_CHURN_FLOOR, 0.0001D);
    }
}

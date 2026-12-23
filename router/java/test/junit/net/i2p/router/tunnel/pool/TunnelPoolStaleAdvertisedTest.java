package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;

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
 * <p>
 * The counts are taken the way the send path takes them - a lease is matched by
 * its gateway <em>and</em> its tunnel id. Matched by gateway alone, the pool
 * above reported no churn at all: it had rebuilt its tunnels behind the same
 * gateways, so all five advertised leases named gateways it still held and none
 * of them named a tunnel it still held.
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
     * <p>A pool that has never published is left to the below-quantity path:
     * publishing an empty LeaseSet makes the destination unreachable rather than
     * early.
     *
     * @since 0.9.72+
     */
    @Test
    public void aNeverPublishedPoolWithNoLiveTunnelIsLeftAlone() {
        assertFalse(TunnelPool.advertisedSetIsStale(6, 0, 0, NOW, BOUND_MS));
        assertFalse(TunnelPool.advertisedSetIsStale(0, 0, 0, NOW, BOUND_MS));
    }

    /**
     * <p>A pool that published and then lost every tunnel is the worst case, not a
     * special one: the advertised set stays current by date while naming nothing we
     * hold, and nothing else republishes it. Measured on a live router on
     * 2026-12-23, a hosted pool stood at 2 GOOD of 8 with all five advertised leases
     * naming tunnels it no longer held, and the SYNs of connects to it died
     * unanswered after 11 sends.
     *
     * @since 0.9.72+
     */
    @Test
    public void aPoolThatLostEveryTunnelRepublishes() {
        assertTrue(TunnelPool.advertisedSetIsStale(6, 0, NOW - 5L * 60 * 1000L, NOW, BOUND_MS));
        // still bounded by the floor between forced republishes
        assertFalse(TunnelPool.advertisedSetIsStale(6, 0, NOW - 30 * 1000L, NOW, BOUND_MS));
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

    // ---- advertisedCarryCounts ----

    /** <p>Any two gateways; the tests name which leases we still hold. */
    private static final Hash GW_A = hashOf("stale-advertised-gateway-a");

    /** <p>The second gateway. */
    private static final Hash GW_B = hashOf("stale-advertised-gateway-b");

    /** <p>The third gateway, one the pool may have dropped. */
    private static final Hash GW_C = hashOf("stale-advertised-gateway-c");

    /** <p>A Hash from a short label, zero-padded to the 32 bytes a Hash requires. */
    private static Hash hashOf(String label) {
        byte[] data = new byte[32];
        byte[] seed = label.getBytes();
        System.arraycopy(seed, 0, data, 0, Math.min(seed.length, data.length));
        return new Hash(data);
    }

    /** <p>An advertised LeaseSet with one lease per gateway/id pair, all in date. */
    private static LeaseSet advertised(Hash[] gateways, long[] tunnelIds) {
        LeaseSet ls = new LeaseSet();
        for (int i = 0; i < gateways.length; i++) {
            Lease lease = new Lease();
            lease.setGateway(gateways[i]);
            lease.setTunnelId(new TunnelId(tunnelIds[i]));
            lease.setEndDate(NOW + 5L * 60 * 1000L);
            ls.addLease(lease);
        }
        return ls;
    }

    /** <p>The tunnel ids this pool holds under one gateway. */
    private static Map<Hash, Set<TunnelId>> held(Hash gateway, long... tunnelIds) {
        Map<Hash, Set<TunnelId>> rv = new HashMap<>(4);
        rv.put(gateway, ids(tunnelIds));
        return rv;
    }

    /** <p>A set of tunnel ids, for adding a second gateway to a held map. */
    private static Set<TunnelId> ids(long... tunnelIds) {
        Set<TunnelId> rv = new HashSet<>(tunnelIds.length + 1);
        for (long id : tunnelIds) {
            rv.add(new TunnelId(id));
        }
        return rv;
    }

    /**
     * <p>A pool that rebuilds its tunnels keeps its gateways in the rotation, so an
     * advertisement whose every tunnel id has been replaced still names gateways we
     * hold. Matched by gateway alone it looks untouched; matched the way the send
     * path matches it, it carries nothing.
     *
     * @since 0.9.72+
     */
    @Test
    public void replacedTunnelIdsAtOurOwnGatewaysCarryNothing() {
        LeaseSet ls = advertised(new Hash[] {GW_A, GW_A, GW_B, GW_B}, new long[] {1, 2, 3, 4});
        Map<Hash, Set<TunnelId>> live = held(GW_A, 5, 6);
        live.put(GW_B, ids(7));
        int[] counts = TunnelPool.advertisedCarryCounts(ls, live);
        assertEquals(4, counts[0]);
        assertEquals("none of the advertised tunnel ids is one we hold", 0, counts[1]);
        assertEquals("every advertised gateway is still one of ours", 4, counts[2]);
    }

    /**
     * <p>The same tunnel ids under the same gateways carry, whatever else the pool
     * has built since.
     *
     * @since 0.9.72+
     */
    @Test
    public void theSameTunnelIdsStillCarry() {
        LeaseSet ls = advertised(new Hash[] {GW_A, GW_A, GW_B}, new long[] {1, 2, 3});
        Map<Hash, Set<TunnelId>> live = held(GW_A, 1, 2, 9);
        live.put(GW_B, ids(3));
        int[] counts = TunnelPool.advertisedCarryCounts(ls, live);
        assertEquals(3, counts[0]);
        assertEquals(3, counts[1]);
        assertEquals(3, counts[2]);
    }

    /**
     * <p>A lease at a gateway this pool no longer holds is gone, and is not counted
     * as one of ours even though the advertised set still names it.
     *
     * @since 0.9.72+
     */
    @Test
    public void aGatewayWeNoLongerHoldIsNotCountedAsOurs() {
        LeaseSet ls = advertised(new Hash[] {GW_A, GW_B, GW_C}, new long[] {1, 2, 3});
        int[] counts = TunnelPool.advertisedCarryCounts(ls, held(GW_A, 1));
        assertEquals(3, counts[0]);
        assertEquals(1, counts[1]);
        assertEquals(1, counts[2]);
    }

    /**
     * <p>No advertised set counts nothing, so the decision is not forced on a pool
     * that has never published.
     *
     * @since 0.9.72+
     */
    @Test
    public void noAdvertisedSetCountsNothing() {
        int[] counts = TunnelPool.advertisedCarryCounts(null, held(GW_A, 1));
        assertEquals(0, counts[0]);
        assertEquals(0, counts[1]);
        assertEquals(0, counts[2]);
    }
}

package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;

import org.junit.Test;

/**
 * <p>Whether the pool's copy of a LeaseSet is worth publishing over the copy the
 * network already holds.
 *
 * <p>The test used to compare one number each: the earliest lease of the pool copy
 * against the earliest lease of the published copy. That asks whether the first
 * route to go is later, and refuses everything else, so a pool that had just built
 * a long tunnel while still holding the tunnel behind the current shortest lease
 * was refused - 84 refusals in 44 minutes on a live router, every one of them
 * ending in the emergency window where the copy gets signed under pressure. The
 * comparison now walks both sets' lease dates in order, which is the question the
 * publication cycle actually cares about: does the network hold routes for longer.
 *
 * @since 0.9.72+
 */
public class LeaseSetExtensionTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long MINUTE = 60_000L;
    private static final long MARGIN = RepublishLeaseSetJob.REMINT_EXTENSION_MARGIN_MS;

    /** <p>Any gateway; these tests read lease dates, not who owns the route. */
    private static final Hash GATEWAY = hashOf("lease-extension-test");

    /** <p>A Hash from a short label, zero-padded to the 32 bytes a Hash requires. */
    private static Hash hashOf(String label) {
        byte[] data = new byte[32];
        byte[] seed = label.getBytes();
        System.arraycopy(seed, 0, data, 0, Math.min(seed.length, data.length));
        return new Hash(data);
    }

    /**
     * <p>Builds nothing; the rules under test are static and this class holds no
     * state.
     */
    public LeaseSetExtensionTest() {
    }

    /** <p>A LeaseSet holding leases with the given absolute end times. */
    private static LeaseSet setWith(long... endTimes) {
        LeaseSet ls = new LeaseSet();
        for (int i = 0; i < endTimes.length; i++) {
            Lease lease = new Lease();
            lease.setGateway(GATEWAY);
            lease.setTunnelId(new TunnelId(i + 1));
            lease.setEndDate(endTimes[i]);
            ls.addLease(lease);
        }
        return ls;
    }

    private static boolean extendsBy(long[] fresh, long[] stored) {
        return RepublishLeaseSetJob.extendsAdvertisedLifetime(fresh, stored, MARGIN);
    }

    // ---- leaseEndDates ----

    /** <p>A null set or an empty one has no dates. */
    @Test
    public void noSetNoDates() {
        assertArrayEquals(new long[0], RepublishLeaseSetJob.leaseEndDates(null));
        assertArrayEquals(new long[0], RepublishLeaseSetJob.leaseEndDates(setWith()));
    }

    /**
     * <p>The dates come back earliest first, whatever order the set was assembled
     * in: the comparison walks from the first route to go.
     */
    @Test
    public void datesAreSortedEarliestFirst() {
        assertArrayEquals(new long[] {NOW + MINUTE, NOW + 3 * MINUTE, NOW + 10 * MINUTE},
                          RepublishLeaseSetJob.leaseEndDates(setWith(NOW + 10 * MINUTE,
                                                                     NOW + MINUTE,
                                                                     NOW + 3 * MINUTE)));
    }

    // ---- extendsAdvertisedLifetime ----

    /** <p>Nothing to publish, nothing to extend. */
    @Test
    public void anEmptyPoolCopyNeverExtends() {
        assertFalse(extendsBy(new long[0], new long[] {NOW + 3 * MINUTE}));
        assertFalse(extendsBy(null, new long[] {NOW + 3 * MINUTE}));
    }

    /**
     * <p>The case the single-date test refused: the first lease is unchanged, every
     * later route lives longer. The pool built a long tunnel and still holds the
     * short one, and publishing it moves the second and later route losses from
     * 3m out to 10m.
     */
    @Test
    public void aLaterRouteLossIsAnExtension() {
        assertTrue(extendsBy(new long[] {NOW + 3 * MINUTE, NOW + 8 * MINUTE},
                             new long[] {NOW + 3 * MINUTE, NOW + 4 * MINUTE}));
    }

    /** <p>The same set, date for date, is a no-op, not an extension. */
    @Test
    public void identicalDatesDoNotExtend() {
        assertFalse(extendsBy(new long[] {NOW + 3 * MINUTE, NOW + 8 * MINUTE},
                             new long[] {NOW + 3 * MINUTE, NOW + 8 * MINUTE}));
    }

    /**
     * <p>A copy that loses the first route earlier is refused even when its other
     * routes are longer: the first route loss is what a peer holding that lease
     * feels, and this is the anti-clobber rule the single-date test enforced.
     */
    @Test
    public void losingTheFirstRouteEarlierIsRefused() {
        assertFalse(extendsBy(new long[] {NOW + MINUTE, NOW + 10 * MINUTE},
                             new long[] {NOW + 3 * MINUTE, NOW + 4 * MINUTE}));
    }

    /**
     * <p>An improvement smaller than the margin is not worth a publish and a flood:
     * a lease extended by 30s still lapses inside a 3m rebuild window.
     */
    @Test
    public void anImprovementUnderTheMarginIsNotAnExtension() {
        assertFalse(extendsBy(new long[] {NOW + 3 * MINUTE + (MARGIN - 1)},
                             new long[] {NOW + 3 * MINUTE}));
        assertTrue(extendsBy(new long[] {NOW + 3 * MINUTE + MARGIN + 1},
                             new long[] {NOW + 3 * MINUTE}));
    }

    /**
     * <p>A route shortened by less than the margin does not veto the copy either, so
     * the margin cuts noise in both directions rather than only excusing gains.
     */
    @Test
    public void aShorteningUnderTheMarginIsNotARefusal() {
        assertTrue(extendsBy(new long[] {NOW + 3 * MINUTE - (MARGIN - 1), NOW + 9 * MINUTE},
                             new long[] {NOW + 3 * MINUTE, NOW + 4 * MINUTE}));
    }

    /**
     * <p>More routes at the same dates is an extension: the network can reach the
     * destination through any of them, and a peer picks one at random.
     */
    @Test
    public void moreRoutesAtTheSameDatesExtend() {
        assertTrue(extendsBy(new long[] {NOW + 3 * MINUTE, NOW + 4 * MINUTE, NOW + 5 * MINUTE},
                             new long[] {NOW + 3 * MINUTE, NOW + 4 * MINUTE}));
    }

    /** <p>Fewer routes, all at the same dates, is not: the set lost a way in. */
    @Test
    public void fewerRoutesAtTheSameDatesDoNotExtend() {
        assertFalse(extendsBy(new long[] {NOW + 3 * MINUTE, NOW + 4 * MINUTE},
                             new long[] {NOW + 3 * MINUTE, NOW + 4 * MINUTE, NOW + 5 * MINUTE}));
    }

    /**
     * <p>The first difference decides, in order: a longer second route cannot pay for
     * a first route that dies sooner.
     */
    @Test
    public void theFirstDifferenceDecides() {
        assertFalse(extendsBy(new long[] {NOW + MINUTE, NOW + 20 * MINUTE},
                             new long[] {NOW + 5 * MINUTE, NOW + 6 * MINUTE}));
        assertTrue(extendsBy(new long[] {NOW + 5 * MINUTE, NOW + 20 * MINUTE},
                             new long[] {NOW + 5 * MINUTE, NOW + 6 * MINUTE}));
    }

    /**
     * <p>A lease with no end date reads as the worst possible date, so a half-built
     * copy is never credited with an extension it does not have.
     */
    @Test
    public void anUnsetLeaseDateIsTheWorstDate() {
        assertArrayEquals(new long[] {0}, RepublishLeaseSetJob.leaseEndDates(setWith(0)));
        assertFalse(extendsBy(RepublishLeaseSetJob.leaseEndDates(setWith(0, NOW + 9 * MINUTE)),
                              new long[] {NOW + 3 * MINUTE, NOW + 4 * MINUTE}));
    }

    /**
     * <p>A published copy that is missing entirely is extended by anything viable,
     * whether the caller holds an empty set or no set at all - the two read the
     * same way, and the caller's own helper returns an empty array for null.
     */
    @Test
    public void anythingExtendsAnAbsentCopy() {
        assertTrue(extendsBy(new long[] {NOW + MINUTE}, new long[0]));
        assertTrue(extendsBy(new long[] {NOW + MINUTE}, null));
    }

    /** <p>The deferral counter is recorded under the name the NetDb registers. */
    @Test
    public void theDeferralStatIsNamed() {
        assertTrue(RepublishLeaseSetJob.STAT_REMINT_DEFERRED.startsWith("netDb.republishLeaseSet"));
    }
}

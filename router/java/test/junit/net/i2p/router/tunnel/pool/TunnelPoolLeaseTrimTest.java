package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.TreeSet;

import net.i2p.data.Lease;
import net.i2p.data.TunnelId;

import org.junit.Test;

/**
 * A published LeaseSet is not advertised by the shortest lease the pool happens to
 * stuff into it.
 *
 * <p>Measured on a live router: a server pool holding 11 tunnels with 11m, 11m, 9m,
 * 8m, 5m, 4m, 3m, 2m and under of life published 7 leases, so the set's earliest
 * lease ended 142s out. The publication cycle is driven off that date, so the job
 * read the copy as expiring, re-minted every three minutes, and every re-mint
 * re-signed another copy advertising 2-3m while leaseMaxDuration allows 10m. The
 * rows said "Stored expiry 3m * Fresh expiry 3m" - the pool was healthy and the
 * advertised lifetime was a rounding error.
 *
 * <p>Pins {@link TunnelPool#shouldWithholdLease(long, long, long, int, int)} and
 * {@link TunnelPool#withholdShortLivedLeases(TreeSet, long, long, int)}.
 *
 * @since 0.9.72+
 */
public class TunnelPoolLeaseTrimTest {

    /** The shipped advertised-lease floor, so the pins move only if the policy does. */
    private static final long FLOOR = TunnelPool.LEASE_ADVERTISED_MIN_MS;

    /** Wall-clock base for the arithmetic. */
    private static final long NOW = 1_764_000_000_000L;

    /** A minute, for the lifetimes below. */
    private static final long MIN = 60L * 1000;

    /**
     * Builds nothing - the decisions under test are static.
     */
    public TunnelPoolLeaseTrimTest() {
    }

    /** A lease with life to spare is published. */
    @Test
    public void testALongLeaseIsPublished() {
        assertFalse(TunnelPool.shouldWithholdLease(NOW + 10 * MIN, NOW, FLOOR, 7, 4));
    }

    /** A lease ending inside the floor is withheld while the set can spare it. */
    @Test
    public void testAShortLeaseIsWithheldWhenTheSetCanSpareIt() {
        assertTrue(TunnelPool.shouldWithholdLease(NOW + 142 * 1000L, NOW, FLOOR, 7, 4));
        assertTrue("and one ms short of the floor is still withheld",
                   TunnelPool.shouldWithholdLease(NOW + FLOOR - 1, NOW, FLOOR, 7, 4));
    }

    /** Exactly at the floor is published - the floor is a minimum, not a target. */
    @Test
    public void testALeaseAtTheFloorIsPublished() {
        assertFalse(TunnelPool.shouldWithholdLease(NOW + FLOOR, NOW, FLOOR, 7, 4));
    }

    /**
     * The set never goes below the usable minimum, however short the leases are.
     * A thin set still answers a lookup; an empty one answers nothing.
     */
    @Test
    public void testTheMinimumIsNeverTrimmedAway() {
        assertFalse("at the minimum the shortest lease stays",
                    TunnelPool.shouldWithholdLease(NOW + MIN, NOW, FLOOR, 4, 4));
        assertFalse("and below it too",
                    TunnelPool.shouldWithholdLease(NOW + MIN, NOW, FLOOR, 1, 4));
        assertTrue("one above the minimum it goes",
                   TunnelPool.shouldWithholdLease(NOW + MIN, NOW, FLOOR, 5, 4));
    }

    /**
     * The measured shape: 11 tunnels, 7 leases assembled, and the trim leaves the 4
     * long-dated ones - the set then advertises 7m instead of 142s.
     */
    @Test
    public void testTheMeasuredPoolKeepsItsLongLeases() {
        long[] life = {11 * MIN, 11 * MIN, 9 * MIN, 8 * MIN, 5 * MIN, 4 * MIN + 19 * 1000L,
                       3 * MIN + 22 * 1000L, 105 * 1000L, 92 * 1000L, 26 * 1000L, 26 * 1000L};
        TreeSet<Lease> all = new TreeSet<>(new TunnelPool.LeaseComparator());
        for (int i = 0; i < life.length; i++) {
            all.add(lease(i + 1, NOW + life[i]));
        }
        // The mint fills its target of 7 from the freshest tunnels first.
        TreeSet<Lease> assembled = new TreeSet<>(new TunnelPool.LeaseComparator());
        int i = 0;
        for (Lease l : all) {
            if (i++ == 7) {break;}
            assembled.add(l);
        }
        assertEquals(7, assembled.size());
        assertEquals("the set advertised 142s before the trim", NOW + 3 * MIN + 22 * 1000L,
                     assembled.last().getEndTime());
        int withheld = TunnelPool.withholdShortLivedLeases(assembled, NOW, FLOOR,
                                                           TunnelPool.usableLeaseMinimum(7));
        assertEquals("withheld", 3, withheld);
        assertEquals(4, assembled.size());
        assertTrue("the set now advertises at least the floor",
                   assembled.last().getEndTime() >= NOW + FLOOR);
    }

    /** A set already at the minimum is left alone even when every lease is short. */
    @Test
    public void testAThinSetIsLeftAlone() {
        TreeSet<Lease> leases = new TreeSet<>(new TunnelPool.LeaseComparator());
        leases.add(lease(1, NOW + 30 * 1000L));
        leases.add(lease(2, NOW + 40 * 1000L));
        assertEquals(0, TunnelPool.withholdShortLivedLeases(leases, NOW, FLOOR,
                                                            TunnelPool.usableLeaseMinimum(3)));
        assertEquals(2, leases.size());
    }

    /** An empty set is not a trim, and must not throw. */
    @Test
    public void testAnEmptySetIsNotATrim() {
        TreeSet<Lease> leases = new TreeSet<>(new TunnelPool.LeaseComparator());
        assertEquals(0, TunnelPool.withholdShortLivedLeases(leases, NOW, FLOOR, 4));
        assertTrue(leases.isEmpty());
    }

    /**
     * Trimming raises the advertised lifetime monotonically: the shortest lease
     * that survives is never shorter than one that was dropped.
     */
    @Test
    public void testTheTrimOnlyEverRaisesTheAdvertisedLifetime() {
        TreeSet<Lease> leases = new TreeSet<>(new TunnelPool.LeaseComparator());
        for (int i = 1; i <= 9; i++) {
            leases.add(lease(i, NOW + i * MIN));
        }
        long before = leases.last().getEndTime();
        TunnelPool.withholdShortLivedLeases(leases, NOW, FLOOR, TunnelPool.usableLeaseMinimum(9));
        assertTrue("advertised " + (before - NOW) / MIN + "m before, " +
                   (leases.last().getEndTime() - NOW) / MIN + "m after",
                   leases.last().getEndTime() > before);
        assertEquals("stops at the minimum of a 9-lease target", 5, leases.size());
    }

    /**
     * A distinct lease for the set, keyed by its tunnel id so the comparator's
     * tie-break can tell the leases apart.
     *
     * @param id the tunnel id to carry, 1 or more - TunnelId refuses 0
     * @param endTime the date the lease stops routing
     * @return an unsigned lease ending at endTime through tunnel id id
     */
    private static Lease lease(int id, long endTime) {
        Lease lease = new Lease();
        lease.setTunnelId(new TunnelId(id));
        lease.setEndDate(endTime);
        return lease;
    }
}

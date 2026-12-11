package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.TreeSet;

import net.i2p.data.Lease;
import net.i2p.data.TunnelId;

import org.junit.Test;

/**
 * <p>A published LeaseSet is not advertised by the shortest lease the pool happens to
 * stuff into it, and trimming it is not allowed to cost routes.
 *
 * <p>Measured on a live router: a server pool holding 11 tunnels with 11m, 11m, 9m,
 * 8m, 5m, 4m, 3m, 2m and under of life published 7 leases, so the set's earliest
 * lease ended 142s out. The publication cycle is driven off that date, so the job
 * read the copy as expiring, re-minted every three minutes, and every re-mint
 * re-signed another copy advertising 2-3m while leaseMaxDuration allows 10m. The
 * rows said "Stored expiry 3m * Fresh expiry 3m" - the pool was healthy and the
 * advertised lifetime was a rounding error.
 *
 * <p>Trimming to half the target then cost reachability, measured over the next 30
 * minutes: {@code update.skank publishing 2 of 4 leases} thirteen times while that
 * pool held 4/4 inbound tunnels, and the same window logged
 * {@code Connect to [nro2cwb7] failed -> Connection timed out: SYN not
 * acknowledged} with {@code SYN sends: 11}. A peer picks one lease at random, so
 * publishing half the set halves the routes to a healthy destination. The trim may
 * now only drop what the pool holds beyond its target, which is what the second
 * group of pins below holds in place.
 *
 * <p>Pins {@link TunnelPool#shouldWithholdLease(long, long, long, int, int)},
 * {@link TunnelPool#withholdShortLivedLeases(TreeSet, long, long, int)} and
 * {@link TunnelPool#advertisedLeaseMinimum(int)}.
 *
 * @since 0.9.72+
 */
public class TunnelPoolLeaseTrimTest {

    /** <p>The shipped advertised-lease floor, so the pins move only if the policy does. */
    private static final long FLOOR = TunnelPool.LEASE_ADVERTISED_MIN_MS;

    /** <p>Wall-clock base for the arithmetic. */
    private static final long NOW = 1_764_000_000_000L;

    /** <p>A minute, for the lifetimes below. */
    private static final long MIN = 60L * 1000;

    /**
     * <p>Builds nothing - the decisions under test are static.
     */
    public TunnelPoolLeaseTrimTest() {
    }

    /** <p>A lease with life to spare is published. */
    @Test
    public void testALongLeaseIsPublished() {
        assertFalse(TunnelPool.shouldWithholdLease(NOW + 10 * MIN, NOW, FLOOR, 7, 4));
    }

    /** <p>A lease ending inside the floor is withheld while the set can spare it. */
    @Test
    public void testAShortLeaseIsWithheldWhenTheSetCanSpareIt() {
        assertTrue(TunnelPool.shouldWithholdLease(NOW + 142 * 1000L, NOW, FLOOR, 7, 4));
        assertTrue("and one ms short of the floor is still withheld",
                   TunnelPool.shouldWithholdLease(NOW + FLOOR - 1, NOW, FLOOR, 7, 4));
    }

    /** <p>Exactly at the floor is published - the floor is a minimum, not a target. */
    @Test
    public void testALeaseAtTheFloorIsPublished() {
        assertFalse(TunnelPool.shouldWithholdLease(NOW + FLOOR, NOW, FLOOR, 7, 4));
    }

    /**
     * <p>The set never goes below the floor it is given, however short the leases are.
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
     * <p>The trim's floor is the pool's lease target, not half of it: a pool at its
     * target has no spare leases, and dropping one from a set that is already at
     * the target removes a route the network could have used.
     */
    @Test
    public void testTheTrimFloorIsTheLeaseTarget() {
        assertEquals("a 4-lease pool may not be published as 2", 4,
                     TunnelPool.advertisedLeaseMinimum(4));
        assertEquals(8, TunnelPool.advertisedLeaseMinimum(8));
        assertEquals(1, TunnelPool.advertisedLeaseMinimum(1));
        assertEquals(0, TunnelPool.advertisedLeaseMinimum(0));
        assertTrue("and it is never below the usable-set floor it replaced",
                   TunnelPool.advertisedLeaseMinimum(8) >= TunnelPool.usableLeaseMinimum(8));
    }

    /**
     * <p>The measured failure: a pool of 4 inbound tunnels, target 4, every lease
     * short. It publishes all 4 and advertises the short lifetime, rather than
     * publishing 2 of 4 and answering half the connects.
     */
    @Test
    public void testAPoolAtItsTargetKeepsEveryLease() {
        TreeSet<Lease> leases = new TreeSet<>(new TunnelPool.LeaseComparator());
        long[] life = {11 * MIN, 8 * MIN, 4 * MIN, 2 * MIN};
        for (int i = 0; i < life.length; i++) {
            leases.add(lease(i + 1, NOW + life[i]));
        }
        int withheld = TunnelPool.withholdShortLivedLeases(leases, NOW, FLOOR,
                                                           TunnelPool.advertisedLeaseMinimum(4));
        assertEquals("nothing is withheld from a set at its target", 0, withheld);
        assertEquals(4, leases.size());
        assertEquals("the set advertises its worst tunnel, 2m",
                     NOW + 2 * MIN, leases.last().getEndTime());
    }

    /**
     * <p>The measured shape: 11 tunnels and a target of 4, so the pool holds leases
     * beyond what it publishes and the short ones are the extras - the set then
     * advertises the floor instead of 142s, and still carries the full target.
     */
    @Test
    public void testTheMeasuredPoolTrimsOnlyItsExtras() {
        long[] life = {11 * MIN, 11 * MIN, 9 * MIN, 8 * MIN, 5 * MIN, 4 * MIN + 19 * 1000L,
                       3 * MIN + 22 * 1000L, 105 * 1000L, 92 * 1000L, 26 * 1000L, 26 * 1000L};
        TreeSet<Lease> all = new TreeSet<>(new TunnelPool.LeaseComparator());
        for (int i = 0; i < life.length; i++) {
            all.add(lease(i + 1, NOW + life[i]));
        }
        // A mint fills its target from the freshest tunnels first; here the pool
        // assembled 7 for a target of 4, so 3 are spare.
        TreeSet<Lease> assembled = new TreeSet<>(new TunnelPool.LeaseComparator());
        int i = 0;
        for (Lease l : all) {
            if (i++ == 7) {break;}
            assembled.add(l);
        }
        assertEquals(7, assembled.size());
        assertEquals("the set advertised 3m22s before the trim", NOW + 3 * MIN + 22 * 1000L,
                     assembled.last().getEndTime());
        int withheld = TunnelPool.withholdShortLivedLeases(assembled, NOW, FLOOR,
                                                            TunnelPool.advertisedLeaseMinimum(4));
        assertEquals("withheld", 3, withheld);
        assertEquals("still carries the full target", 4, assembled.size());
        assertTrue("the set now advertises at least the floor",
                   assembled.last().getEndTime() >= NOW + FLOOR);
    }

    /** <p>A set already below the target is left alone even when every lease is short. */
    @Test
    public void testAThinSetIsLeftAlone() {
        TreeSet<Lease> leases = new TreeSet<>(new TunnelPool.LeaseComparator());
        leases.add(lease(1, NOW + 30 * 1000L));
        leases.add(lease(2, NOW + 40 * 1000L));
        assertEquals(0, TunnelPool.withholdShortLivedLeases(leases, NOW, FLOOR,
                                                            TunnelPool.advertisedLeaseMinimum(3)));
        assertEquals(2, leases.size());
    }

    /** <p>An empty set is not a trim, and must not throw. */
    @Test
    public void testAnEmptySetIsNotATrim() {
        TreeSet<Lease> leases = new TreeSet<>(new TunnelPool.LeaseComparator());
        assertEquals(0, TunnelPool.withholdShortLivedLeases(leases, NOW, FLOOR, 4));
        assertTrue(leases.isEmpty());
    }

    /**
     * <p>Trimming raises the advertised lifetime monotonically: the shortest lease
     * that survives is never shorter than one that was dropped.
     */
    @Test
    public void testTheTrimOnlyEverRaisesTheAdvertisedLifetime() {
        TreeSet<Lease> leases = new TreeSet<>(new TunnelPool.LeaseComparator());
        for (int i = 1; i <= 9; i++) {
            leases.add(lease(i, NOW + i * MIN));
        }
        long before = leases.last().getEndTime();
        TunnelPool.withholdShortLivedLeases(leases, NOW, FLOOR,
                                            TunnelPool.advertisedLeaseMinimum(5));
        assertTrue("advertised " + (before - NOW) / MIN + "m before, " +
                   (leases.last().getEndTime() - NOW) / MIN + "m after",
                   leases.last().getEndTime() > before);
        assertEquals("stops at the target of a 5-lease pool", 5, leases.size());
    }

    /**
     * <p>A set whose shortest lease still has the rebuild window left heals itself:
     * the pool starts the replacement build inside that window and the publication
     * cycle re-mints inside it. Measured over 5 minutes, 19 of 23 short-lease rows
     * named exactly this state - a shortest lease of 3-5m.
     */
    @Test
    public void testAShortestLeaseWithTheWindowLeftIsNotReported() {
        long window = TunnelPool.PRE_BUILD_WINDOW_MS;
        assertFalse(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + window, NOW, window));
        assertFalse(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + 5 * MIN, NOW, window));
        assertTrue("the window is shorter than the advertised floor it replaced", window < FLOOR);
        assertFalse("and a lease between the two is the ordinary mid-life state",
                    TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + window + MIN,
                                                                     NOW, window));
    }

    /**
     * <p>The measured failure: published sets advertising 134-171s, a lifetime
     * shorter than the pool's own rebuild window, so the route lapses before a
     * replacement exists.
     */
    @Test
    public void testAShortestLeaseInsideTheWindowIsReported() {
        long window = TunnelPool.PRE_BUILD_WINDOW_MS;
        assertTrue(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + 171_000L, NOW, window));
        assertTrue(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + 134_000L, NOW, window));
        assertTrue("and one that has already ended",
                   TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW - MIN, NOW, window));
    }

    /** <p>One ms inside the boundary is already a finding; the boundary itself is not. */
    @Test
    public void testTheWindowBoundaryIsExclusive() {
        long window = TunnelPool.PRE_BUILD_WINDOW_MS;
        assertTrue(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + window - 1,
                                                                    NOW, window));
        assertFalse(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + window, NOW, window));
    }

    /**
     * <p>The window is the one this pool is working to, not the base constant. A pool
     * whose builds are timing out starts replacements further ahead -
     * {@link TunnelPool#computePreBuildWindowMs(double)} scales it up to
     * {@code MAX_PRE_BUILD_WINDOW_MS} - so a lease a struggling pool has been
     * rebuilding against for three minutes is a finding, while the same lease on a
     * pool at the base window is not.
     */
    @Test
    public void testTheWindowInEffectDecidesNotTheBaseConstant() {
        long base = TunnelPool.PRE_BUILD_WINDOW_MS;
        long widened = TunnelPool.MAX_PRE_BUILD_WINDOW_MS;
        assertTrue("the widened window is what a failing pool works to", widened > base);
        // 4m of lease left: outside the 3m base window, inside a 6m one
        assertFalse(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + 4 * MIN, NOW, base));
        assertTrue(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + 4 * MIN, NOW, widened));
        // and the row must name the window it measured against, so the same lease
        // is not reported as a 3m problem by a pool working to 6m
        assertEquals(6L * MIN, TunnelPool.computePreBuildWindowMs(1.0));
        assertEquals(base, TunnelPool.computePreBuildWindowMs(Double.NaN));
    }

    /** <p>No window to lapse inside - a pool that has not started rebuilding says nothing. */
    @Test
    public void testNoWindowReportsNothing() {
        assertFalse(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW - MIN, NOW, 0));
        assertFalse(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW - MIN, NOW, -1));
    }

    /**
     * <p>A distinct lease for the set, keyed by its tunnel id so the comparator's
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

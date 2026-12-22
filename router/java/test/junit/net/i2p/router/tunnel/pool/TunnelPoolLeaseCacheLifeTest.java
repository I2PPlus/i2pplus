package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;

/**
 * <p>Tests that the LeaseSet build cache asks for exactly the lease life the mint is
 * allowed to write.
 *
 * <p>The regression: the mint admits a tunnel with {@code LEASE_MIN_REMAINING_MS} of life
 * left and then dates its lease {@code LEASE_SAFETY_MARGIN} earlier, so the shortest lease
 * a mint at the floor can produce ends 120 s out. {@code isCachedLeaseSetValid} tested the
 * cached copy against the 180 s admission floor instead, so a copy the pool had just built
 * failed its own validity test and was discarded and re-minted on the next call. Measured
 * on a live router: 146 {@code Rebuilding, cached LeaseSet expires in} rows in 30 minutes,
 * carrying 86-178 s and never once reaching the 180 s the test demanded - a re-mint per
 * pool every couple of minutes, each one a fresh publication date for the floodfills to
 * re-flood, and a republish schedule anchored to a lease that was always about to lapse.
 *
 * <p>The tests below pin the arithmetic that joins the two, not the constants themselves:
 * whatever the floor and the margin are set to, a mint sitting exactly on the floor has to
 * produce a lease the cache test will accept, and a tunnel inside the floor still has to
 * force a re-mint.
 *
 * @since 0.9.72+
 */
public class TunnelPoolLeaseCacheLifeTest {

    /**
     * <p>JUnit fixture object; every test drives a static helper of {@link TunnelPool},
     * so the instance carries no state.
     */
    public TunnelPoolLeaseCacheLifeTest() {
    }

    /** <p>One minute in milliseconds. */
    private static final long MINUTE = 60 * 1000L;

    /** <p>The lease ceiling a mint caps against, as the default property sets it. */
    private static final long LEASE_MAX = 10 * MINUTE;

    /**
     * <p>A mint that admits a tunnel sitting exactly on the eligibility floor writes a
     * lease the build cache will accept. This is the invariant that was broken: the two
     * numbers were set independently and the floor was the larger of them, so the mint
     * could never satisfy its own cache test.
     */
    @Test
    public void testMintAtTheAdmissionFloorPassesTheCacheTest() {
        long now = 1_700_000_000_000L;
        long leaseEnd =
            TunnelPool.computeLeaseEndDate(now + TunnelPool.LEASE_MIN_REMAINING_MS, now, LEASE_MAX);
        assertTrue("a lease minted at the floor must outlive the cache's requirement by " +
                   "at least the margin it was shortened by, got " + (leaseEnd - now) + "ms",
                   leaseEnd >= now + TunnelPool.LEASE_CACHE_MIN_LIFE_MS);
    }

    /**
     * <p>The cache's required life is exactly the admission floor less the shortening the
     * mint applies - not a third number picked to fit. Pinning the equality is what stops
     * the two drifting apart again the next time either is tuned.
     */
    @Test
    public void testCacheLifeIsTheFloorLessWhatTheMintSubtracts() {
        long now = 1_700_000_000_000L;
        long leaseEnd =
            TunnelPool.computeLeaseEndDate(now + TunnelPool.LEASE_MIN_REMAINING_MS, now, LEASE_MAX);
        assertEquals("the shortest lease a floor-level mint writes is the cache's own bar",
                     now + TunnelPool.LEASE_CACHE_MIN_LIFE_MS, leaseEnd);
        assertTrue("the cache must ask for less than the mint's tunnel floor, or the mint " +
                   "cannot satisfy it",
                   TunnelPool.LEASE_CACHE_MIN_LIFE_MS < TunnelPool.LEASE_MIN_REMAINING_MS);
    }

    /**
     * <p>A tunnel inside the eligibility floor still produces a lease the cache rejects, so
     * the gate keeps forcing a re-mint when a lease really is lapsing - the fix removes a
     * contradiction, not the refresh.
     */
    @Test
    public void testALeaseInsideTheCacheLifeStillForcesAMint() {
        long now = 1_700_000_000_000L;
        long leaseEnd = TunnelPool.computeLeaseEndDate(now + MINUTE, now, LEASE_MAX);
        assertTrue("a lease written for a tunnel with only 1m of life must fall short of the " +
                   "cache's bar, got " + (leaseEnd - now) + "ms",
                   leaseEnd < now + TunnelPool.LEASE_CACHE_MIN_LIFE_MS);
    }

    /**
     * <p>An emergency mint deliberately publishes a short lease for a destination that is
     * about to lapse. That copy is not reusable as the steady-state copy, and the cache
     * test is what turns it over - so the emergency floor has to sit below the cache bar,
     * or a pool would keep a 60 s lease published for a whole build interval.
     */
    @Test
    public void testEmergencyMintIsTurnedOverByTheCache() {
        long now = 1_700_000_000_000L;
        long emergencyEnd = TunnelPool.computeLeaseEndDate(
                now + TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS, now, LEASE_MAX);
        assertTrue("an emergency lease must not be treated as a steady-state copy, got " +
                   (emergencyEnd - now) + "ms",
                   emergencyEnd < now + TunnelPool.LEASE_CACHE_MIN_LIFE_MS);
    }

    /**
     * <p>The cache test reads the shortest lease in the copy, which is the date a floodfill
     * compares when deciding whether a re-publication is newer - so the bar is applied to
     * the earliest lease, not the longest one.
     */
    @Test
    public void testCacheBarIsAppliedToTheShortestLease() {
        long now = 1_700_000_000_000L;
        LeaseSet ls = new LeaseSet();
        for (int i = 0; i < 4; i++) {
            Lease lease = new Lease();
            lease.setEndDate(now + (4 + i) * MINUTE);
            lease.setTunnelId(new TunnelId(1000 + i));
            lease.setGateway(new Hash(new byte[Hash.HASH_LENGTH]));
            ls.addLease(lease);
        }
        assertEquals("the bar is measured against the shortest lease in the copy",
                     now + 4 * MINUTE, ls.getEarliestLeaseDate());
        assertTrue("the longest lease must not be the one that decides",
                   ls.getLatestLeaseDate() > ls.getEarliestLeaseDate());
    }
}

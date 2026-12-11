package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;
import net.i2p.stat.StatManager;

import org.junit.Test;

/**
 * <p>What a published LeaseSet advertises, and how long a pool stays short.
 *
 * <p>A peer holds one lease out of the set and sends to it, so the set is only as
 * reachable as its shortest lease. Until these counters existed the only record of
 * that number was a log row, and the ring holds half an hour: 111 publishes in 44
 * minutes advertised 136s to 3m against a rebuild window of 3m to 4m, and the
 * window every lease rule is written against could not be checked against the
 * lifetime it was meant to cover.
 *
 * <p>Comparing them is what showed the first version of the lapse test wrong. A
 * healthy pool replaces its oldest tunnel exactly as that tunnel enters the rebuild
 * window, so a healthy pool's advertised life sits just above the window by
 * construction: over 8h45m, 1,972 of 4,991 publishes (39%) failed a test of
 * advertised life 267-290s against a window of 236-254s. The test now also asks
 * whether anything is being built behind the short lease, which is the difference
 * between a pool mid-life and a pool advertising routes that die.
 *
 * @since 0.9.72+
 */
public class TunnelPoolLeaseAdvertisedTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long MINUTE = 60_000L;
    private static final long WINDOW = 3 * MINUTE;

    /** <p>Any gateway; these tests read lease dates, not who owns the route. */
    private static final Hash GATEWAY = hashOf("lease-advertised-test");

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
    public TunnelPoolLeaseAdvertisedTest() {
    }

    /** <p>A set with leases ending at the given times, in absolute ms. */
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

    // ---- advertisedLifetimeMs ----

    /** <p>A set that carries no leases advertises nothing, so nothing is recorded. */
    @Test
    public void noLeasesAdvertiseNothing() {
        assertEquals(-1, TunnelPool.advertisedLifetimeMs(null, NOW));
        assertEquals(-1, TunnelPool.advertisedLifetimeMs(setWith(), NOW));
    }

    /**
     * <p>A lease with no end date reads as no lifetime, not as a set that died in
     * 1970: 0 minus now is a large negative that would drag the average down.
     */
    @Test
    public void anUnsetLeaseDateIsNotALifetime() {
        assertEquals(-1, TunnelPool.advertisedLifetimeMs(setWith(0), NOW));
    }

    /**
     * <p>The advertised lifetime is the earliest lease end, not the average and not
     * the longest: 10m beside 3m advertises 3m.
     */
    @Test
    public void theShortestLeaseSetsTheAdvertisedLifetime() {
        assertEquals(10 * MINUTE,
                     TunnelPool.advertisedLifetimeMs(setWith(NOW + 10 * MINUTE), NOW));
        assertEquals(3 * MINUTE,
                     TunnelPool.advertisedLifetimeMs(setWith(NOW + 10 * MINUTE,
                                                             NOW + 3 * MINUTE,
                                                             NOW + 7 * MINUTE), NOW));
    }

    /** <p>A lease that has already ended reads as a negative, not as zero. */
    @Test
    public void anAlreadyLapsedLeaseIsNegative() {
        assertEquals(-30_000L, TunnelPool.advertisedLifetimeMs(setWith(NOW - 30_000L), NOW));
    }

    // ---- the lapse predicate against a lifetime ----

    /** <p>A lifetime under the window is inside the lead time; one equal to it is not. */
    @Test
    public void aLifetimeInsideTheWindowLapses() {
        assertTrue(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + WINDOW - 1, NOW, WINDOW));
        assertFalse(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + WINDOW, NOW, WINDOW));
    }

    // ---- publishedSetNeedsRebuild ----

    /**
     * <p>Inside the lead time with nothing building is the defect: the advertised
     * route dies and no replacement is on its way.
     */
    @Test
    public void shortAndNothingBuildingNeedsARebuild() {
        assertTrue(TunnelPool.publishedSetNeedsRebuild(true, 0));
    }

    /**
     * <p>Inside the lead time with a replacement building is the ordinary mid-life
     * state a healthy pool sits in by construction, and reporting it is the 39%
     * of publishes this counter used to flag.
     */
    @Test
    public void aBuildInProgressHealsTheShortLease() {
        assertFalse(TunnelPool.publishedSetNeedsRebuild(true, 1));
        assertFalse(TunnelPool.publishedSetNeedsRebuild(true, 4));
    }

    /** <p>A set that outlives the lead time needs nothing, building or not. */
    @Test
    public void aLongLeaseNeedsNoRebuild() {
        assertFalse(TunnelPool.publishedSetNeedsRebuild(false, 0));
        assertFalse(TunnelPool.publishedSetNeedsRebuild(false, 3));
    }

    // ---- leaseRecoveryMs ----

    /** <p>Nothing is owed while the pool was never short. */
    @Test
    public void aPoolThatWasNeverShortOwesNothing() {
        assertEquals(-1, TunnelPool.leaseRecoveryMs(0, 10 * MINUTE, WINDOW, 0, NOW));
        assertEquals(-1, TunnelPool.leaseRecoveryMs(0, MINUTE, WINDOW, 0, NOW));
    }

    /** <p>A publish that is still short, with nothing building, does not end the span. */
    @Test
    public void aStillShortPublishDoesNotEndTheSpan() {
        long since = NOW - 2 * MINUTE;
        assertEquals(-1, TunnelPool.leaseRecoveryMs(since, WINDOW - 1, WINDOW, 0, NOW));
        assertEquals(-1, TunnelPool.leaseRecoveryMs(since, MINUTE, WINDOW, 0, NOW));
    }

    /**
     * <p>The first publish that outlives the window closes the span, and the span is
     * what the recovery stat records: this pool spent two minutes advertising
     * routes it could not replace in time.
     */
    @Test
    public void theFirstLongPublishClosesTheSpan() {
        long since = NOW - 2 * MINUTE;
        assertEquals(2 * MINUTE, TunnelPool.leaseRecoveryMs(since, WINDOW, WINDOW, 0, NOW));
        assertEquals(2 * MINUTE, TunnelPool.leaseRecoveryMs(since, 10 * MINUTE, WINDOW, 0, NOW));
    }

    /**
     * <p>A replacement under way ends the span as surely as a long lease does - the
     * pool has answered the short route, and the clock measures how long it took to
     * start answering, not how long the build took.
     */
    @Test
    public void aBuildUnderWayClosesTheSpan() {
        long since = NOW - 90_000L;
        assertEquals(90_000L, TunnelPool.leaseRecoveryMs(since, MINUTE, WINDOW, 1, NOW));
    }

    /** <p>A publish with no lifetime at all neither starts nor ends a span. */
    @Test
    public void aPublishWithNoLifetimeChangesNothing() {
        long since = NOW - 2 * MINUTE;
        assertEquals(-1, TunnelPool.leaseRecoveryMs(since, -1, WINDOW, 0, NOW));
    }

    /**
     * <p>The window is read as it is measured, not as the base constant: a pool whose
     * builds time out works to 6m, and a 4m publish is long for a pool at the 3m
     * base and short for that pool.
     */
    @Test
    public void theWindowInEffectDecidesBothSides() {
        long since = NOW - MINUTE;
        assertEquals(MINUTE, TunnelPool.leaseRecoveryMs(since, 4 * MINUTE, 3 * MINUTE, 0, NOW));
        assertEquals(-1, TunnelPool.leaseRecoveryMs(since, 4 * MINUTE, 6 * MINUTE, 0, NOW));
    }

    /** <p>A window of zero turns the check off rather than calling everything short. */
    @Test
    public void aWindowOfZeroCallsNothingShort() {
        assertFalse(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + 1, NOW, 0));
        assertFalse(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + 1, NOW, -1));
    }

    // ---- the stat names are the ones the console graph labels ----

    /**
     * <p>The counters exist under the names the pool records them under, and stay
     * short enough to graph: a description is a graph label.
     * <p>The two halves of the lapse test are separate names on purpose - the raw
     * lead-time half and the half that also asks whether anything is building - so
     * their ratio can be read and a change to either is deliberate.
     */
    @Test
    public void theStatNamesAreRecordedAndShort() {
        assertEquals("tunnel.poolLeaseAdvertisedMs", TunnelPool.STAT_LEASESET_ADVERTISED_MS);
        assertEquals("tunnel.poolLeaseLapse", TunnelPool.STAT_LEASESET_LAPSE);
        assertEquals("tunnel.poolLeaseLeadShort", TunnelPool.STAT_LEASESET_LEAD_SHORT);
        assertEquals("tunnel.poolLeaseRecoveryMs", TunnelPool.STAT_LEASESET_RECOVERY_MS);
    }

    /**
     * <p>Both halves are registered. An unregistered name is dropped in silence by
     * {@link net.i2p.stat.StatManager#addRateData(String, long)}, which is how
     * several of the pool's counters recorded nothing for a release while looking
     * like working counters.
     */
    @Test
    public void everyLeaseCounterIsRegistered() {
        StatManager stats = mock(StatManager.class);
        TunnelPool.registerStats(stats);
        verify(stats).createRequiredRateStat(eq(TunnelPool.STAT_LEASESET_LAPSE), anyString(),
                                             anyString(), any(long[].class));
        verify(stats).createRequiredRateStat(eq(TunnelPool.STAT_LEASESET_LEAD_SHORT), anyString(),
                                             anyString(), any(long[].class));
        verify(stats).createRequiredRateStat(eq(TunnelPool.STAT_LEASESET_RECOVERY_MS), anyString(),
                                             anyString(), any(long[].class));
    }
}

package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.data.TunnelId;

import org.junit.Test;

/**
 * What a published LeaseSet advertises, and how long a pool stays short.
 *
 * <p>A peer holds one lease out of the set and sends to it, so the set is only as
 * reachable as its shortest lease. Until these counters existed the only record of
 * that number was a log row, and the ring holds half an hour: 111 publishes in 44
 * minutes advertised 136s to 3m against a rebuild window of 3m to 4m, and the
 * window every lease rule is written against could not be checked against the
 * lifetime it was meant to cover.
 *
 * @since 0.9.72+
 */
public class TunnelPoolLeaseAdvertisedTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long MINUTE = 60_000L;
    private static final long WINDOW = 3 * MINUTE;

    /** Any gateway; these tests read lease dates, not who owns the route. */
    private static final Hash GATEWAY = hashOf("lease-advertised-test");

    /** A Hash from a short label, zero-padded to the 32 bytes a Hash requires. */
    private static Hash hashOf(String label) {
        byte[] data = new byte[32];
        byte[] seed = label.getBytes();
        System.arraycopy(seed, 0, data, 0, Math.min(seed.length, data.length));
        return new Hash(data);
    }

    /**
     * Builds nothing; the rules under test are static and this class holds no
     * state.
     */
    public TunnelPoolLeaseAdvertisedTest() {
    }

    /** A set with leases ending at the given times, in absolute ms. */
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

    /** A set that carries no leases advertises nothing, so nothing is recorded. */
    @Test
    public void noLeasesAdvertiseNothing() {
        assertEquals(-1, TunnelPool.advertisedLifetimeMs(null, NOW));
        assertEquals(-1, TunnelPool.advertisedLifetimeMs(setWith(), NOW));
    }

    /**
     * A lease with no end date reads as no lifetime, not as a set that died in
     * 1970: 0 minus now is a large negative that would drag the average down.
     */
    @Test
    public void anUnsetLeaseDateIsNotALifetime() {
        assertEquals(-1, TunnelPool.advertisedLifetimeMs(setWith(0), NOW));
    }

    /**
     * The advertised lifetime is the earliest lease end, not the average and not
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

    /** A lease that has already ended reads as a negative, not as zero. */
    @Test
    public void anAlreadyLapsedLeaseIsNegative() {
        assertEquals(-30_000L, TunnelPool.advertisedLifetimeMs(setWith(NOW - 30_000L), NOW));
    }

    // ---- the lapse predicate against a lifetime ----

    /** A lifetime under the window is a lapse; one equal to it is not. */
    @Test
    public void aLifetimeInsideTheWindowLapses() {
        assertTrue(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + WINDOW - 1, NOW, WINDOW));
        assertFalse(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + WINDOW, NOW, WINDOW));
    }

    // ---- leaseRecoveryMs ----

    /** Nothing is owed while the pool was never short. */
    @Test
    public void aPoolThatWasNeverShortOwesNothing() {
        assertEquals(-1, TunnelPool.leaseRecoveryMs(0, 10 * MINUTE, WINDOW, NOW));
        assertEquals(-1, TunnelPool.leaseRecoveryMs(0, MINUTE, WINDOW, NOW));
    }

    /** A publish that still lapses does not end the span, however long it is. */
    @Test
    public void aStillShortPublishDoesNotEndTheSpan() {
        long since = NOW - 2 * MINUTE;
        assertEquals(-1, TunnelPool.leaseRecoveryMs(since, WINDOW - 1, WINDOW, NOW));
        assertEquals(-1, TunnelPool.leaseRecoveryMs(since, MINUTE, WINDOW, NOW));
    }

    /**
     * The first publish that outlives the window closes the span, and the span is
     * what the recovery stat records: this pool spent two minutes advertising
     * routes it could not replace in time.
     */
    @Test
    public void theFirstLongPublishClosesTheSpan() {
        long since = NOW - 2 * MINUTE;
        assertEquals(2 * MINUTE, TunnelPool.leaseRecoveryMs(since, WINDOW, WINDOW, NOW));
        assertEquals(2 * MINUTE, TunnelPool.leaseRecoveryMs(since, 10 * MINUTE, WINDOW, NOW));
    }

    /** A publish with no lifetime at all neither starts nor ends a span. */
    @Test
    public void aPublishWithNoLifetimeChangesNothing() {
        long since = NOW - 2 * MINUTE;
        assertEquals(-1, TunnelPool.leaseRecoveryMs(since, -1, WINDOW, NOW));
    }

    /**
     * The window is read as it is measured, not as the base constant: a pool whose
     * builds time out works to 6m, and a 4m publish is long for a pool at the 3m
     * base and short for that pool.
     */
    @Test
    public void theWindowInEffectDecidesBothSides() {
        long since = NOW - MINUTE;
        assertEquals(MINUTE, TunnelPool.leaseRecoveryMs(since, 4 * MINUTE, 3 * MINUTE, NOW));
        assertEquals(-1, TunnelPool.leaseRecoveryMs(since, 4 * MINUTE, 6 * MINUTE, NOW));
    }

    /** A window of zero turns the check off rather than calling everything short. */
    @Test
    public void aWindowOfZeroCallsNothingShort() {
        assertFalse(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + 1, NOW, 0));
        assertFalse(TunnelPool.publishedSetLapsesInsideRebuildWindow(NOW + 1, NOW, -1));
    }

    // ---- the stat names are the ones the console graph labels ----

    /**
     * The three counters exist under the names the pool records them under, and
     * stay short enough to graph: a description is a graph label.
     */
    @Test
    public void theStatNamesAreRecordedAndShort() {
        assertEquals("tunnel.poolLeaseAdvertisedMs", TunnelPool.STAT_LEASESET_ADVERTISED_MS);
        assertEquals("tunnel.poolLeaseLapse", TunnelPool.STAT_LEASESET_LAPSE);
        assertEquals("tunnel.poolLeaseRecoveryMs", TunnelPool.STAT_LEASESET_RECOVERY_MS);
    }
}

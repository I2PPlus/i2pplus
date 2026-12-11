package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import net.i2p.router.TunnelTestStatus;

/**
 * <p>Which bucket a tunnel falls in when a pool asks for replacements that can
 * carry a full lease.
 *
 * <p>The pass used one count for "not fresh" and one row for all of it:
 * "Building 2 replacements for aging leases * Fresh: 1 / 3", 151 times in one
 * ring. In the case that prompted this the pool was 100 seconds old and its
 * tunnels were not aging at all - two of three had failed, and the row sent a
 * reader looking for old tunnels while the pool was full of broken ones.
 *
 * @since 0.9.72+
 */
public class FreshBuildBucketDecisionTest {

    /** <p>Base time for the fixtures, far from 0 so a zero default cannot pass. */
    private static final long NOW = 1_700_000_000_000L;

    /** <p>A tunnel must outlive this to be worth advertising. */
    private static final long FRESH_UNTIL = NOW + 3L * 60 * 1000;

    /**
     * <p>Runs the cases. The classifier is static and takes the tunnel's three
     * facts, so no pool, lock or clock is needed.
     */
    public FreshBuildBucketDecisionTest() {
    }

    /**
     * <p>A tunnel that outlives the viability window and has not failed can carry
     * a full lease.
     */
    @Test
    public void aLongLivePassingTunnelIsFresh() {
        assertEquals(TunnelPool.FreshBuildBucket.FRESH,
                     TunnelPool.freshBuildBucket(false, TunnelTestStatus.GOOD,
                                                 NOW + 10L * 60 * 1000, FRESH_UNTIL));
    }

    /**
     * <p>A tunnel that expires inside the window cannot: a lease signed onto it
     * would be dead before the peer that cached it tried to use it.
     */
    @Test
    public void aTunnelExpiringInsideTheWindowIsAging() {
        assertEquals(TunnelPool.FreshBuildBucket.AGING,
                     TunnelPool.freshBuildBucket(false, TunnelTestStatus.GOOD,
                                                 NOW + 60_000L, FRESH_UNTIL));
    }

    /**
     * <p>The boundary is strict: a tunnel ending exactly at the cutoff has no
     * lease life left past it.
     */
    @Test
    public void aTunnelEndingExactlyAtTheCutoffIsAging() {
        assertEquals(TunnelPool.FreshBuildBucket.AGING,
                     TunnelPool.freshBuildBucket(false, TunnelTestStatus.GOOD,
                                                 FRESH_UNTIL, FRESH_UNTIL));
        assertEquals(TunnelPool.FreshBuildBucket.FRESH,
                     TunnelPool.freshBuildBucket(false, TunnelTestStatus.GOOD,
                                                 FRESH_UNTIL + 1, FRESH_UNTIL));
    }

    /**
     * <p>A tunnel marked failed is a failed tunnel, however long it has left - it
     * is on its way out and that, not age, is why the pool is short.
     */
    @Test
    public void aFailedTunnelIsCountedFailedNotFresh() {
        assertEquals(TunnelPool.FreshBuildBucket.FAILED,
                     TunnelPool.freshBuildBucket(true, TunnelTestStatus.GOOD,
                                                 NOW + 10L * 60 * 1000, FRESH_UNTIL));
    }

    /**
     * <p>A tunnel that failed its last test round counts the same way: the test
     * result is the failure, and the flag is set separately and later.
     */
    @Test
    public void aTestFailedTunnelIsCountedFailed() {
        assertEquals(TunnelPool.FreshBuildBucket.FAILED,
                     TunnelPool.freshBuildBucket(false, TunnelTestStatus.FAILED,
                                                 NOW + 10L * 60 * 1000, FRESH_UNTIL));
    }

    /**
     * <p>A tunnel that is both broken and short-lived is reported as broken. It is
     * leaving either way, and the row has to name the reason the pool is short
     * now - the defect this classifier exists for.
     */
    @Test
    public void aFailedAndShortTunnelIsReportedAsFailedNotAging() {
        assertEquals(TunnelPool.FreshBuildBucket.FAILED,
                     TunnelPool.freshBuildBucket(true, TunnelTestStatus.FAILED,
                                                 NOW + 60_000L, FRESH_UNTIL));
    }

    /**
     * <p>A tunnel that has never been tested, or is being tested now, is not a
     * failed one: it is unproven, and counting it as failed would start a
     * replacement pass for a pool that is simply new.
     */
    @Test
    public void untestedAndTestingTunnelsAreNotFailures() {
        assertEquals(TunnelPool.FreshBuildBucket.FRESH,
                     TunnelPool.freshBuildBucket(false, TunnelTestStatus.UNTESTED,
                                                 NOW + 10L * 60 * 1000, FRESH_UNTIL));
        assertEquals(TunnelPool.FreshBuildBucket.FRESH,
                     TunnelPool.freshBuildBucket(false, TunnelTestStatus.TESTING,
                                                 NOW + 10L * 60 * 1000, FRESH_UNTIL));
    }
}

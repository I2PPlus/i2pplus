package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins the expiry tie-breaker of {@code StoreJob.LeaseComparator}: the lease
 * ending later sorts first, and it still does when the two end times are further
 * apart than an int can hold.
 *
 * <p>The tie-breaker used to be {@code (int) (rhs - lhs)} over epoch-ms values, the
 * same form {@code TunnelPool.TunnelInfoComparator} carried. A difference wider than
 * 24.8 days overflows the cast, flips sign, and the sort then puts the
 * sooner-ending lease first.
 *
 * @since 0.9.72+
 */
public class LeaseEndTieBreakTest {

    /** <p>One day, in ms. */
    private static final long DAY = 24L*60*60*1000;

    /**
     * <p>JUnit builds one instance per test method; the tie-breaker is static, so
     * nothing is held between methods.
     */
    public LeaseEndTieBreakTest() {
    }

    /**
     * <p>Two leases a few minutes apart, the gap a stored LeaseSet actually holds.
     */
    @Test
    public void laterEndSortsFirst() {
        long now = System.currentTimeMillis();
        long soon = now + 10*60*1000L;
        assertTrue("the later-ending lease must sort first",
                   StoreJob.LeaseComparator.compareEndTime(soon, now) < 0);
        assertTrue("the earlier-ending lease must sort last",
                   StoreJob.LeaseComparator.compareEndTime(now, soon) > 0);
    }

    /**
     * <p>Equal end times are a tie, and a tie must compare as zero in both
     * directions.
     */
    @Test
    public void equalEndTimesTie() {
        long now = System.currentTimeMillis();
        assertEquals(0, StoreJob.LeaseComparator.compareEndTime(now, now));
    }

    /**
     * <p>A gap wider than 24.8 days is where the cast difference used to flip sign.
     * Leases this wide apart are reachable: a LeaseSet read from disk can carry a
     * lease whose end time is long past while the store job is still sorting it.
     */
    @Test
    public void gapWiderThanAnIntKeepsItsOrder() {
        long now = System.currentTimeMillis();
        long far = now + 30*DAY;
        assertTrue("a 30-day gap must still sort the later end first",
                   StoreJob.LeaseComparator.compareEndTime(far, now) < 0);
        assertTrue("and the reversed pair must sort the other way",
                   StoreJob.LeaseComparator.compareEndTime(now, far) > 0);
        // the old form, kept honest: the cast of a 30-day difference is positive
        assertTrue("the cast difference really does invert at this width",
                   (int) (now - far) > 0);
    }
}

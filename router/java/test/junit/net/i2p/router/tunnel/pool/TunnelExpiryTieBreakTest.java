package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins the expiry tie-breaker of {@code TunnelPool.TunnelInfoComparator}: the
 * tunnel expiring later sorts first, and it still does when the two expirations are
 * further apart than an int can hold.
 *
 * <p>The tie-breaker used to be {@code (int) (rhs - lhs)} over epoch-ms values. A
 * difference wider than 24.8 days overflows the cast, flips sign, and the comparator
 * then sorts the sooner-expiring tunnel first — the opposite of what its own comment
 * says.
 *
 * @since 0.9.72+
 */
public class TunnelExpiryTieBreakTest {

    /** <p>One day, in ms. */
    private static final long DAY = 24L*60*60*1000;

    /**
     * <p>JUnit builds one instance per test method; the comparator's tie-breaker is
     * static, so nothing is held between methods.
     */
    public TunnelExpiryTieBreakTest() {
    }

    /**
     * <p>Two expirations a few minutes apart, the gap a client pool actually runs
     * with.
     */
    @Test
    public void laterExpirySortsFirst() {
        long now = System.currentTimeMillis();
        long soon = now + 5*60*1000L;
        assertTrue("the later-expiring tunnel must sort first",
                   TunnelPool.TunnelInfoComparator.compareExpiry(soon, now) < 0);
        assertTrue("the earlier-expiring tunnel must sort last",
                   TunnelPool.TunnelInfoComparator.compareExpiry(now, soon) > 0);
    }

    /**
     * <p>Equal expirations are a tie, and a tie must compare as zero in both
     * directions.
     */
    @Test
    public void equalExpirationsTie() {
        long now = System.currentTimeMillis();
        assertEquals(0, TunnelPool.TunnelInfoComparator.compareExpiry(now, now));
    }

    /**
     * <p>A gap wider than 24.8 days is where the cast difference used to flip sign,
     * inverting the order the comparator claims.
     */
    @Test
    public void gapWiderThanAnIntKeepsItsOrder() {
        long now = System.currentTimeMillis();
        long far = now + 30*DAY;
        assertTrue("a 30-day gap must still sort the later expiry first",
                   TunnelPool.TunnelInfoComparator.compareExpiry(far, now) < 0);
        assertTrue("and the reversed pair must sort the other way",
                   TunnelPool.TunnelInfoComparator.compareExpiry(now, far) > 0);
        // the old form, kept honest: the cast of a 30-day difference is positive
        assertTrue("the cast difference really does invert at this width",
                   (int) (now - far) > 0);
    }
}

package net.i2p.router.tunnel.pool;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Tests the pending next-hop lookup stale-window calculation used by
 * {@link net.i2p.router.tunnel.pool.BuildHandler#drainPendingLookups}: the window must fit inside the
 * share of the originator's build request timeout a lookup is allowed to spend,
 * with a fallback when the arguments are degenerate.
 *
 * @since 0.9.71+
 */
public class BuildHandlerPendingLookupTest {

    /**
     * <p>A share of 100% leaves the window as it was before the share existed, so
     * the pins below are about the stale window and not about the share.
     */
    private static final int FULL_SHARE = 100;

    /** <p>The share the router ships with. */
    private static final int SHARE = BuildHandler.DEFAULT_LOOKUP_BUDGET_SHARE_PERCENT;

    @Test
    public void testNormalDefaults() {
        // 15s request timeout, 3s lookup timeout -> 12s stale window
        assertEquals(12000, BuildHandler.pendingLookupMaxAge(15000, 3000, FULL_SHARE));
    }

    @Test
    public void testAdaptiveRequestTimeout() {
        // adaptive timeout range is 10-18s; window tracks it
        assertEquals(7000, BuildHandler.pendingLookupMaxAge(10000, 3000, FULL_SHARE));
        assertEquals(15000, BuildHandler.pendingLookupMaxAge(18000, 3000, FULL_SHARE));
    }

    @Test
    public void testEqualTimeoutsFallsBack() {
        // no margin left; fall back to twice the lookup timeout
        assertEquals(6000, BuildHandler.pendingLookupMaxAge(3000, 3000, FULL_SHARE));
    }

    @Test
    public void testInvertedTimeoutsFallsBack() {
        assertEquals(6000, BuildHandler.pendingLookupMaxAge(2000, 3000, FULL_SHARE));
    }

    @Test
    public void testZeroAndNegativeInputsStayPositive() {
        assertEquals(1, BuildHandler.pendingLookupMaxAge(0, 0, FULL_SHARE));
        assertEquals(1, BuildHandler.pendingLookupMaxAge(-5000, -2000, FULL_SHARE));
        assertEquals(4000, BuildHandler.pendingLookupMaxAge(0, 2000, FULL_SHARE));
    }

    /**
     * <p>At the shipped share a queued lookup is discarded once it can no longer
     * finish inside the budget the join path has already promised to give up at.
     * A queue entry held past that point is drained into a build whose request we
     * have already rejected, which is what {@code tunnel.dropLookupStale} counts.
     */
    @Test
    public void testSharedShareShortensTheWindow() {
        // 15s reply budget, half of it allowed to the lookup, 3s grant -> 4.5s
        assertEquals(4500, BuildHandler.pendingLookupMaxAge(15000, 3000, SHARE));
        // the same arguments at the whole budget keep the longer window
        assertEquals(12000, BuildHandler.pendingLookupMaxAge(15000, 3000, FULL_SHARE));
    }
}

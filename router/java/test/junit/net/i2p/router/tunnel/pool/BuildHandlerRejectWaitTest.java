package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Pins the wait reported on a build rejected by an unresolved next hop
 * ({@link BuildHandler#lookupWaitSegment}).
 *
 * <p>Two of the three reject paths armed a lookup and one did not: the
 * failed-lookup hold rejects a request the moment it arrives, because the hop
 * was searched for a moment ago and nobody answered. The shared log line
 * printed the lookup grant as the wait whenever the start time was unset, so
 * every held reject read "Waited: the whole 8s budget" - a search that never
 * ran, and a row indistinguishable from the ones that really spent a grant.
 * Over 162 minutes the hold fired 2,180 times, so most of those rows were
 * wrong.
 *
 * @since 0.9.72+
 */
public class BuildHandlerRejectWaitTest {

    /**
     * <p>Runs the cases; the wait segment is a static of the arming and firing times it
     * is handed, so the instance carries no state.
     */
    public BuildHandlerRejectWaitTest() {}

    /** <p>Arbitrary wall-clock time the lookup would have been armed at. */
    private static final long START = 1_700_000_000_000L;

    /**
     * <p>The held path: no lookup was ever armed, so the row says nothing about a
     * wait rather than inventing the grant.
     */
    @Test
    public void testNoLookupMeansNoWaitSegment() {
        assertEquals("", BuildHandler.lookupWaitSegment(0, START + 8_000));
        assertEquals("", BuildHandler.lookupWaitSegment(-1, START + 8_000));
    }

    /** <p>A clock that moved backwards cannot report a negative wait. */
    @Test
    public void testBackwardsClockHasNoWaitSegment() {
        assertEquals("", BuildHandler.lookupWaitSegment(START, START - 1));
    }

    /**
     * <p>A lookup that did run reports how long it held the request, with the unit
     * from the house duration formatter rather than a unit written here.
     */
    @Test
    public void testStartedLookupReportsTheTimeItHeld() {
        assertEquals(" * Waited: 8s", BuildHandler.lookupWaitSegment(START, START + 8_000));
        assertEquals(" * Waited: 4.5s", BuildHandler.lookupWaitSegment(START, START + 4_500));
        assertEquals(" * Waited: 120s", BuildHandler.lookupWaitSegment(START, START + 120_000));
        assertEquals(" * Waited: 4m", BuildHandler.lookupWaitSegment(START, START + 240_000));
    }

    /** <p>A lookup that answered immediately still gets its segment. */
    @Test
    public void testZeroWaitStillReports() {
        assertEquals(" * Waited: 0ms", BuildHandler.lookupWaitSegment(START, START));
    }
}

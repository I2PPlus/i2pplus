package net.i2p.router.tunnel.pool;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Tests the deadline a transit build is given for its next-hop lookup.
 * <p>The lookup deadline and the build's patience come from different signals -
 * one is tuned against NetDb search timings, the other against build reply
 * timeouts - and a lookup allowed more time than the reply budget spends NetDb
 * traffic answering a tunnel nobody is building any more. Measured live, the
 * lookup cap was 8,000ms while the reply budget was 5,331ms.
 *
 * @since 0.9.72+
 */
public class NextHopLookupDeadlineTest {

    /**
     * <p>JUnit creates one instance per test method; every value under test is
     * passed in, so the instance holds no state.
     */
    public NextHopLookupDeadlineTest() {
    }

    /** <p>A lookup that fits inside the reply budget keeps its own deadline. */
    @Test
    public void aLookupInsideTheBudgetIsUntouched() {
        assertEquals(4000, BuildHandler.nextHopLookupDeadline(4000, 5331));
        assertEquals(5331, BuildHandler.nextHopLookupDeadline(5331, 5331));
    }

    /**
     * <p>The measured live state: a lookup cap of 8,000ms against a 5,331ms reply
     * budget, so the search outlives the build it serves by half again the budget.
     */
    @Test
    public void aLookupPastTheBudgetIsCutToIt() {
        assertEquals(5331, BuildHandler.nextHopLookupDeadline(8000, 5331));
        assertEquals(1, BuildHandler.nextHopLookupDeadline(12000, 1));
    }

    /**
     * <p>No configured reply budget is not a zero-length one. A non-positive budget
     * leaves the lookup deadline alone rather than cancelling the search.
     */
    @Test
    public void noBudgetLeavesTheDeadlineAlone() {
        assertEquals(8000, BuildHandler.nextHopLookupDeadline(8000, 0));
        assertEquals(8000, BuildHandler.nextHopLookupDeadline(8000, -1));
    }

    /** <p>A zero deadline stays zero - the clamp never invents a budget. */
    @Test
    public void aZeroDeadlineStaysZero() {
        assertEquals(0, BuildHandler.nextHopLookupDeadline(0, 5331));
    }
}

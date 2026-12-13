package net.i2p.router.web;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>How a stale-data-source cause names the listeners it blamed. The graph page
 * reports a cause as a count plus the listeners behind it, and past the named
 * ceiling the rest are counted as "N more" - a tally that named every listener
 * would make the line longer than the diagnosis is worth, and one that named none
 * would leave the operator hunting through the rate tables.
 *
 * @since 0.9.72+
 */
public class GraphCauseNamesTest {

    /** <p>Runs the cases; each builds its own tally. */
    public GraphCauseNamesTest() {}

    /**
     * <p>A fresh tally for one cause.
     *
     * @return the empty tally
     */
    private static GraphGenerator.CauseTally tally() {
        return new GraphGenerator.CauseTally(GraphGenerator.StaleCause.COALESCE_STALLED);
    }

    /** <p>No listener named, no clause at all.</p> */
    @Test
    public void testNoNamesRendersNothing() {
        assertEquals("", tally().names());
    }

    /**
     * <p>Named listeners are joined with commas, and one unnamed listener behind them
     * is counted - the same clause whether the tally holds one name or several, which
     * is what the separator test used to pretend to vary.
     */
    @Test
    public void testNamesAndCountedRest() {
        GraphGenerator.CauseTally one = tally();
        one.record(1000L, false, "stream.alpha");
        one.record(2000L, false, null);
        assertEquals("stream.alpha and 1 more", one.names());

        GraphGenerator.CauseTally two = tally();
        two.record(1000L, false, "stream.alpha");
        two.record(2000L, false, "stream.beta");
        two.record(3000L, false, null);
        two.record(4000L, false, null);
        assertEquals("stream.alpha, stream.beta and 2 more", two.names());
    }

    /**
     * <p>Past the named ceiling, extra listeners join the count instead of the list,
     * so the clause stays bounded however many listeners a cause covers.
     */
    @Test
    public void testNamedCeilingBoundsTheClause() {
        GraphGenerator.CauseTally t = tally();
        for (int i = 0; i < GraphGenerator.MAX_NAMED + 3; i++) {
            t.record(1000L + i, false, "stream." + i);
        }
        StringBuilder expected = new StringBuilder();
        for (int i = 0; i < GraphGenerator.MAX_NAMED; i++) {
            if (i > 0) {expected.append(", ");}
            expected.append("stream.").append(i);
        }
        expected.append(" and 3 more");
        assertEquals(expected.toString(), t.names());
    }
}

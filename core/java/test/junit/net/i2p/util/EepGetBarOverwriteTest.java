package net.i2p.util;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * <p>Which console row an eepget line is printed on once the progress bar has been
 * drawn.
 *
 * <p>Pins {@link EepGet#overwriteBarSequence(boolean, boolean, int)}: the bar
 * rewrites one row over and over, so that row is the bar's until something else
 * claims it. A failed attempt that prints under the bar leaves the dead attempt's
 * bar on screen above every later line, and the next attempt starts its bar one
 * row lower again.
 *
 * @since 0.9.72+
 */
public class EepGetBarOverwriteTest {

    /** <p>The sequence that rewrites the row directly above the cursor. */
    private static final String ONE_ROW = "\033[1A\033[K\r";

    /**
     * <p>Builds nothing; the sequence under test is static and this class holds no
     * state.
     */
    public EepGetBarOverwriteTest() {
    }

    /** <p>With the bar on screen, the next line climbs to the bar's row and clears it. */
    @Test
    public void testFailureLineReplacesTheBar() {
        assertEquals(ONE_ROW, EepGet.overwriteBarSequence(true, false, 1));
    }

    /**
     * <p>With no bar on screen - the first line of the next attempt, or a line printed
     * after a failure took the bar's row - the line goes on a row of its own and
     * nothing above it is touched.
     */
    @Test
    public void testNoBarMeansAFreshRow() {
        assertEquals("", EepGet.overwriteBarSequence(false, false, 1));
    }

    /** <p>A Windows console gets no escapes at all; every line takes a row. */
    @Test
    public void testWindowsConsoleScrolls() {
        assertEquals("", EepGet.overwriteBarSequence(true, true, 1));
        assertEquals("", EepGet.overwriteBarSequence(true, true, 2));
    }

    /**
     * <p>The success line is printed after a blank row, so it climbs two rows to reach
     * the bar and consumes the blank with it.
     */
    @Test
    public void testSuccessLineClimsTwoRows() {
        assertEquals("\033[1A\033[1A\033[K\r", EepGet.overwriteBarSequence(true, false, 2));
    }

    /** <p>A climb of no rows is not a climb; nothing is printed above the cursor. */
    @Test
    public void testZeroRowsIsNoSequence() {
        assertEquals("", EepGet.overwriteBarSequence(true, false, 0));
        assertEquals("", EepGet.overwriteBarSequence(true, false, -1));
    }

    /**
     * <p>The bar's own redraw is unchanged by the flag: once the bar owns the row,
     * every later mark rewrites that same row, so a 150 MB download costs one row
     * for the bar however many marks it prints.
     */
    @Test
    public void testBarKeepsRewritingItsOwnRow() {
        String first = EepGet.overwriteBarSequence(false, false, 1);
        String later = EepGet.overwriteBarSequence(true, false, 1);
        assertEquals("the first mark must not climb onto someone else's row", "", first);
        assertEquals(ONE_ROW, later);
    }
}

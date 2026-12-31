package net.i2p.router;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Pins the two tunnel throttle rows that used to print a raw running double
 * and a raw byte count. Both rows fire per request, so a second rendered line
 * or a sixteen-digit average is paid for on every tunnel request.
 */
public class RouterThrottleRowTest {

    /** Columns an emitted log line may spend. */
    private static final int BUDGET = 100;

    @Test
    public void growthRowRoundsTheAverage() {
        String row = RouterThrottleImpl.underGrowthRow(47.38261859504132, 62);
        assertTrue(row, row.contains("Average: 47.4 tunnels"));
        assertFalse(row, row.contains("47.38261859504132"));
    }

    @Test
    public void growthRowHasNoStrayParen() {
        String row = RouterThrottleImpl.underGrowthRow(47.4, 62);
        assertEquals(row, 0, row.chars().filter(c -> c == ')').count());
    }

    @Test
    public void growthRowFitsOneLine() {
        // A five-digit tunnel count is the widest the stat can carry.
        String row = RouterThrottleImpl.underGrowthRow(99999.99, 99999);
        assertEquals(1, row.split("\n").length);
        assertTrue("row is " + row.length() + " columns: " + row, row.length() <= BUDGET);
    }

    @Test
    public void rejectRowCarriesTheOverageUnit() {
        String row = RouterThrottleImpl.transientRejectRow(45 * 1024L);
        // formatSize stops at `Ki` and the caller supplies the `B`, per its javadoc
        assertTrue(row, row.contains("Overage: 45.0KiB/s"));
    }

    @Test
    public void rejectRowFitsOneLine() {
        // The old row spent two lines on this and left a trailing space on the
        // first; the widest overage the stat can carry is a petabyte a second.
        String row = RouterThrottleImpl.transientRejectRow(Long.MAX_VALUE / 2);
        assertEquals(1, row.split("\n").length);
        assertTrue("row is " + row.length() + " columns: " + row, row.length() <= BUDGET);
    }

    @Test
    public void neitherRowTrailsWhitespace() {
        for (String row : new String[] {RouterThrottleImpl.underGrowthRow(12.0, 3),
                                        RouterThrottleImpl.transientRejectRow(1024L)}) {
            for (String line : row.split("\n")) {
                assertEquals(line, line, line.trim());
            }
        }
    }
}

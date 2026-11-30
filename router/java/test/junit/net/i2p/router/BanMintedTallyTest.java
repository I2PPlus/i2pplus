package net.i2p.router;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Unit tests for {@link Banlist#banMintedTally(Map)}, the one row that reports a
 * burst of bans.
 * <p>
 * A ban is a per-peer event, and a router mints hundreds a minute, so the
 * per-peer records - each naming one router - never add up to a view of what is
 * happening. The tally names the causes and their counts instead.
 */
public class BanMintedTallyTest {

    /**
     * One ban is one peer, singular, and its cause is named with its count.
     */
    @Test
    public void testSingleBanNamesTheCause() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("More than 5 introducers", Long.valueOf(1));
        assertEquals("Bans recorded -> 1 peer\n* More than 5 introducers: 1",
                     Banlist.banMintedTally(counts));
    }

    /**
     * Several causes: the total first, then the causes busiest first, whatever
     * order the caller collected them in.
     */
    @Test
    public void testCausesAreOrderedByShare() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("Invalid publication date", Long.valueOf(7));
        counts.put("More than 5 introducers", Long.valueOf(96));
        counts.put("LU Router", Long.valueOf(22));
        String line = Banlist.banMintedTally(counts);
        assertEquals("Bans recorded -> 125 peers" +
                     "\n* More than 5 introducers: 96" +
                     "\n* LU Router: 22" +
                     "\n* Invalid publication date: 7", line);
    }

    /**
     * The total is the sum of the causes, so a reader can see that the named
     * causes and the collapsed remainder account for every ban.
     */
    @Test
    public void testTotalIsTheSumOfTheCauses() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("a", Long.valueOf(3));
        counts.put("b", Long.valueOf(4));
        counts.put("c", Long.valueOf(5));
        String line = Banlist.banMintedTally(counts);
        assertTrue(line, line.startsWith("Bans recorded -> 12 peers"));
        for (long l : counts.values())
            assertTrue(line, line.contains(": " + l));
    }

    /**
     * A long tail of causes is collapsed into one segment so the row stays
     * readable, and the collapsed count keeps the arithmetic honest.
     */
    @Test
    public void testLongTailIsCollapsed() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        for (int i = 1; i <= 9; i++)
            counts.put("Cause " + i, Long.valueOf(10 - i));
        String line = Banlist.banMintedTally(counts);
        String[] parts = line.split("\n");
        assertEquals(line, 7, parts.length);
        assertTrue(line, line.endsWith("\n* Remaining causes: 10"));
        assertTrue(line, line.contains("Cause 1: 9"));
        assertFalse(line, line.contains("Cause 6:"));
    }

    /**
     * A cause recorded with no wording still shows up rather than vanishing from
     * the arithmetic.
     */
    @Test
    public void testUnnamedCauseStillCounts() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("No cause recorded", Long.valueOf(2));
        assertEquals("Bans recorded -> 2 peers\n* No cause recorded: 2",
                     Banlist.banMintedTally(counts));
    }
}

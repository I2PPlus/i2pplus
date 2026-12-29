package net.i2p.router;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * <p>Unit tests for {@link Banlist#banMintedTally(Map)}, the one row that reports
 * a burst of bans, and for the cause wording it counts and prints.
 * <p>
 * A ban is a per-peer event, and a router mints hundreds a minute, so the
 * per-peer records - each naming one router - never add up to a view of what is
 * happening. The tally names the causes and their counts instead.
 */
public class BanMintedTallyTest {

    /**
     * <p>Runs the cases. The tally builder is static and takes the cause counts
     * directly, so no banlist or router is needed.
     */
    public BanMintedTallyTest() {
    }

    /**
     * <p>One ban is one peer, singular, and its cause is named with its count.
     */
    @Test
    public void testSingleBanNamesTheCause() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("More than 5 introducers", Long.valueOf(1));
        assertEquals("Bans recorded -> 1 peer * More than 5 introducers: 1",
                     Banlist.banMintedTally(counts));
    }

    /**
     * <p>Several causes: the total first, then the causes busiest first on one
     * {@code * }-separated line, whatever order the caller collected them in.
     */
    @Test
    public void testCausesAreOrderedByShare() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("Invalid publication date", Long.valueOf(7));
        counts.put("More than 5 introducers", Long.valueOf(96));
        counts.put("LU Router", Long.valueOf(22));
        String line = Banlist.banMintedTally(counts);
        assertEquals("Bans recorded -> 125 peers * More than 5 introducers: 96" +
                     " * LU Router: 22\n* Invalid publication date: 7", line);
    }

    /**
     * <p>The total is the sum of the causes, so a reader can see that the named
     * the causes named on the line summarise the worst offenders, and the total
     * counts every ban whether its cause is named or not.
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
     * <p>A long tail of causes is left off the line rather than counted on it. The row
     * is a summary of the worst offenders: the total already counts every ban, and a
     * segment tallying causes nobody can act on spent a line of its own - a live router
     * wrote "Remaining causes: 9" under a breakdown that fitted on the line above it.
     */
    @Test
    public void testLongTailIsLeftOffNotCounted() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        for (int i = 1; i <= 9; i++)
            counts.put("Cause " + i, Long.valueOf(10 - i));
        String line = Banlist.banMintedTally(counts);
        assertEquals(line, 1, line.split("\n").length);
        assertTrue(line, line.startsWith("Bans recorded -> 45 peers"));
        assertTrue(line, line.contains("Cause 1: 9"));
        assertFalse(line, line.contains("Cause 4:"));
        assertFalse("no tally of what is not shown: " + line,
                    line.contains("Remaining causes"));
    }

    /**
     * <p>The measured live row - 201 peers, three named causes and nine smaller ones -
     * fits one line once the row stops reserving room for a segment it never writes.
     * It used to break after the third cause and spend a second line counting the rest.
     */
    @Test
    public void testMeasuredLiveTallyFitsOneLine() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("LU Router", Long.valueOf(180));
        counts.put("XG Floodfill", Long.valueOf(7));
        counts.put("Too many introducers", Long.valueOf(5));
        for (int i = 1; i <= 9; i++)
            counts.put("Small cause " + i, Long.valueOf(1));
        String line = Banlist.banMintedTally(counts);
        assertEquals("one line: " + line, 1, line.split("\n").length);
        assertEquals("Bans recorded -> 201 peers * LU Router: 180 * XG Floodfill: 7" +
                     " * Too many introducers: 5", line);
    }

    /**
     * <p>At most three causes are named: the row is one line of breakdown, and the
     * banlist page carries the rest.
     */
    @Test
    public void testAtMostThreeCausesAreNamed() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        for (int i = 1; i <= 6; i++)
            counts.put("Cause " + i, Long.valueOf(10 - i));
        String line = Banlist.banMintedTally(counts);
        assertEquals(line, 1, line.split("\n").length);
        assertEquals(line, 3, line.split("Cause ").length - 1);
        assertTrue(line, line.startsWith("Bans recorded -> 39 peers"));
    }

    /**
     * <p>The breakdown is one line the reader scans once, so it stays inside the
     * house limit for an emitted line however many causes there are - the limit is
     * charged before a cause is named, never spent and then trimmed back.
     */
    @Test
    public void testCauseLineStaysInsideTheLimit() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        for (int i = 1; i <= 9; i++) {
            counts.put("A cause with quite a long name " + i,
                       Long.valueOf(100 - 10 * i));
        }
        String line = Banlist.banMintedTally(counts);
        for (String part : line.split("\n")) {
            assertTrue(part.length() + " " + part, part.length() <= 100);
        }
        // Two of these names do not fit beside the total, and the row stops rather
        // than running past the column to name the third.
        int named = line.split("A cause with quite a long name ").length - 1;
        assertTrue(line, named >= 1 && named <= 3);
    }

    /**
     * <p>A cause recorded with no wording still shows up rather than vanishing
     * from the arithmetic.
     */
    @Test
    public void testUnnamedCauseStillCounts() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("No cause recorded", Long.valueOf(2));
        assertEquals("Bans recorded -> 2 peers * No cause recorded: 2",
                     Banlist.banMintedTally(counts));
    }

    /**
     * <p>The same rule firing on peers of different versions is one cause, not one
     * row per version, and the two version-floor bans - the RouterInfo check and
     * the handshake check - are one finding under one name.
     */
    @Test
    public void testVersionedVariantsAreOneCause() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("Old and slow (0.9.56 / LU)", Long.valueOf(18));
        counts.put("Old and slow (0.9.61 / LU)", Long.valueOf(4));
        counts.put("LU Router (0.9.68)", Long.valueOf(92));
        counts.put("LU Router (0.9.67)", Long.valueOf(9));
        assertEquals("Bans recorded -> 123 peers * LU Router: 123",
                     Banlist.banMintedTally(counts));
    }

    /**
     * <p>The grouping is by the finding, not by the wording: the handshake check
     * names no version at all and still lands beside the RouterInfo check.
     */
    @Test
    public void testVersionFloorCausesGroupWithoutAVersion() {
        assertEquals("LU Router", Banlist.banCauseKey("Old and slow"));
        assertEquals("LU Router", Banlist.banCauseKey("LU Router"));
        assertEquals("LU and older than 0.9.66",
                     Banlist.banCauseKey("LU and older than 0.9.66"));
        String spine = "Old one -> new one";
        assertEquals(spine, Banlist.banCauseKey(spine));
    }

    /**
     * <p>A qualifier with no number in it names a different rule, so it is not
     * folded away with the versions.
     */
    @Test
    public void testNamedQualifierStaysSeparate() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("Excessive lookups", Long.valueOf(6));
        counts.put("Excessive lookups (Floodfill)", Long.valueOf(3));
        assertEquals("Bans recorded -> 9 peers * Excessive lookups: 6" +
                     " * Excessive lookups (Floodfill): 3",
                     Banlist.banMintedTally(counts));
    }

    /**
     * <p>A cause is stored in the words the console shows, and those words are
     * plain: no markup and no leading arrow marker. What the log has to defend
     * against is a cause written across several lines, which would break the
     * line it is printed on, so the whitespace is collapsed.
     */
    @Test
    public void testMultiLineCauseIsCollapsed() {
        String cause = "Excessive clock skew\n   * (120000ms)";
        assertEquals("Excessive clock skew * (120000ms)", Banlist.banCauseWords(cause));
        assertEquals("Old and slow", Banlist.banCauseWords("  Old   and slow  "));
    }

    /**
     * <p>An arrow in the middle of a cause is that cause's own spine and stays. A
     * cause that is nothing but a parenthetical keeps it rather than becoming an
     * empty label, and a cause that is blank says so rather than printing null.
     */
    @Test
    public void testInteriorArrowAndBareQualifierSurvive() {
        String words = "Old one -> new one";
        assertEquals(words, Banlist.banCauseWords(words));
        assertEquals("(0.9.66)", Banlist.banCauseKey("(0.9.66)"));
        assertEquals("No cause recorded", Banlist.banCauseKey(null));
        assertEquals("No cause recorded", Banlist.banCauseWords("   "));
        assertEquals("No cause recorded", Banlist.banCauseWords(null));
    }

    /**
     * <p>A cause whose parenthetical is a timestamp differs every time the rule
     * fires, so it folds to its head too - one rule, one row.
     */
    @Test
    public void testVaryingTimestampQualifierFolds() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("RouterInfo from the future (Wed Jan 01 00:00:00 UTC 2031)",
                   Long.valueOf(2));
        counts.put("RouterInfo from the future (Fri Feb 02 03:04:05 UTC 2031)",
                   Long.valueOf(3));
        assertEquals("Bans recorded -> 5 peers * RouterInfo from the future: 5",
                     Banlist.banMintedTally(counts));
    }

    /**
     * <p>The breakdown shares the total's line while it fits there. The row used to
     * break after the total whatever the breakdown held, so a single cause spent a
     * whole second line under a 25-character head - one of the 21 such rows in a
     * 21-minute window on a live router, and the other 20 left the total alone on the
     * first line with nothing beside it.
     */
    @Test
    public void testOneCauseSharesTheTotalLine() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("Invalid Hash", Long.valueOf(1));
        String line = Banlist.banMintedTally(counts);
        assertEquals("one rendered line: " + line, 1, line.split("\n").length);
        assertEquals("Bans recorded -> 1 peer * Invalid Hash: 1", line);
    }

    /**
     * <p>A breakdown too wide for the total's line still names every cause it can,
     * breaks between causes rather than inside one, and keeps each rendered line
     * inside the house limit.
     */
    @Test
    public void testAWideBreakdownBreaksBetweenCauses() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("More than 5 introducers", Long.valueOf(96));
        counts.put("LU Router", Long.valueOf(22));
        counts.put("Invalid publication date", Long.valueOf(7));
        String line = Banlist.banMintedTally(counts);
        String[] lines = line.split("\n");
        assertTrue("expected a wrap: " + line, lines.length > 1);
        for (String part : lines) {
            assertTrue(part.length() + " " + part, part.length() <= 100);
        }
        // no cause is split across the break, and none is lost
        assertTrue(line, line.contains("More than 5 introducers: 96"));
        assertTrue(line, line.contains("LU Router: 22"));
        assertTrue(line, line.contains("Invalid publication date: 7"));
    }
}

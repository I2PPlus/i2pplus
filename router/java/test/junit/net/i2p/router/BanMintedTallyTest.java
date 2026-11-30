package net.i2p.router;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Unit tests for {@link Banlist#banMintedTally(Map)}, the one row that reports
 * a burst of bans, and for the cause wording it counts and prints.
 * <p>
 * A ban is a per-peer event, and a router mints hundreds a minute, so the
 * per-peer records - each naming one router - never add up to a view of what is
 * happening. The tally names the causes and their counts instead.
 */
public class BanMintedTallyTest {

    /**
     * Runs the cases. The tally builder is static and takes the cause counts
     * directly, so no banlist or router is needed.
     */
    public BanMintedTallyTest() {
    }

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
     * Several causes: the total first, then the causes busiest first on one
     * {@code * }-separated line, whatever order the caller collected them in.
     */
    @Test
    public void testCausesAreOrderedByShare() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("Invalid publication date", Long.valueOf(7));
        counts.put("More than 5 introducers", Long.valueOf(96));
        counts.put("LU Router", Long.valueOf(22));
        String line = Banlist.banMintedTally(counts);
        assertEquals("Bans recorded -> 125 peers" +
                     "\n* More than 5 introducers: 96 * LU Router: 22" +
                     " * Invalid publication date: 7", line);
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
     * A long tail of causes is collapsed into one segment so the row stays two
     * lines, and the collapsed count keeps the arithmetic honest.
     */
    @Test
    public void testLongTailIsCollapsed() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        for (int i = 1; i <= 9; i++)
            counts.put("Cause " + i, Long.valueOf(10 - i));
        String line = Banlist.banMintedTally(counts);
        assertEquals(line, 2, line.split("\n").length);
        assertTrue(line, line.endsWith("Remaining causes: 21"));
        assertTrue(line, line.contains("Cause 1: 9"));
        assertFalse(line, line.contains("Cause 4:"));
    }

    /**
     * At most three causes are named: the row is one line of breakdown, and the
     * banlist page carries the rest.
     */
    @Test
    public void testAtMostThreeCausesAreNamed() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        for (int i = 1; i <= 6; i++)
            counts.put("Cause " + i, Long.valueOf(10 - i));
        String line = Banlist.banMintedTally(counts);
        assertEquals(line, 2, line.split("\n").length);
        assertEquals(line, 3, line.split(" \\* ").length - 1);
        assertTrue(line, line.endsWith("Remaining causes: 15"));
    }

    /**
     * The breakdown is one line the reader scans once, so it stays inside the
     * house limit for an emitted line however many causes there are, and the
     * collapsed remainder is counted against that limit before the last cause
     * is named, not appended past it.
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
        assertTrue(line, line.contains("Remaining causes: "));
    }

    /**
     * A cause recorded with no wording still shows up rather than vanishing
     * from the arithmetic.
     */
    @Test
    public void testUnnamedCauseStillCounts() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("No cause recorded", Long.valueOf(2));
        assertEquals("Bans recorded -> 2 peers\n* No cause recorded: 2",
                     Banlist.banMintedTally(counts));
    }

    /**
     * The same rule firing on peers of different versions is one cause, not one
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
        assertEquals("Bans recorded -> 123 peers\n* LU Router: 123",
                     Banlist.banMintedTally(counts));
    }

    /**
     * The grouping is by the finding, not by the wording: the handshake check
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
     * A qualifier with no number in it names a different rule, so it is not
     * folded away with the versions.
     */
    @Test
    public void testNamedQualifierStaysSeparate() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("Excessive lookups", Long.valueOf(6));
        counts.put("Excessive lookups (Floodfill)", Long.valueOf(3));
        assertEquals("Bans recorded -> 9 peers" +
                     "\n* Excessive lookups: 6" +
                     " * Excessive lookups (Floodfill): 3",
                     Banlist.banMintedTally(counts));
    }

    /**
     * A leading arrow belongs to the console's banlist page, where it sets the
     * reason apart from the subject in a table cell. Here the reason is a value
     * in a line that already carries its own arrow, so the marker is stripped
     * before the cause is named or counted.
     */
    @Test
    public void testLeadingArrowIsStrippedFromTheCause() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("\u279c LU and older than 0.9.66", Long.valueOf(4));
        counts.put("<b>\u279c</b> Excessive clock skew", Long.valueOf(3));
        counts.put("-> They banned us", Long.valueOf(2));
        String line = Banlist.banMintedTally(counts);
        assertEquals("Bans recorded -> 9 peers" +
                     "\n* LU and older than 0.9.66: 4" +
                     " * Excessive clock skew: 3" +
                     " * They banned us: 2", line);
    }

    /**
     * The cause wording for the same words behind one form of the marker.
     *
     * @param marker the arrow, its markup, or both, in front of the words
     */
    private static void assertMarkerStripped(String marker) {
        String words = "LU and older";
        assertEquals(words, Banlist.banCauseWords(marker + " " + words));
    }

    /**
     * Every permutation of the marker: the ASCII spine, the heavy arrows the
     * console renders, the character references they arrive as once escaped,
     * the markup around them, and more than one of them stacked.
     */
    @Test
    public void testEveryArrowPermutationIsStripped() {
        assertMarkerStripped("->");
        assertMarkerStripped("\u279c");
        assertMarkerStripped("\u2192");
        assertMarkerStripped(" &#8594;");
        assertMarkerStripped("&#x2192;");
        assertMarkerStripped("&rarr;");
        assertMarkerStripped("<b>\u279c</b>");
        assertMarkerStripped("&lt;b&gt;\u279c&lt;/b&gt;");
        assertMarkerStripped("-> \u279c ->");
        // markup in the middle of the cause, not just around the marker
        assertEquals("LU and older",
                     Banlist.banCauseWords("\u279c <b>LU</b> and older"));
    }

    /**
     * Stripping is only about the marker at the front: an arrow in the middle of
     * a cause is that cause's own spine and stays, and a cause that is nothing
     * but a parenthetical keeps it rather than becoming an empty label.
     */
    @Test
    public void testInteriorArrowAndBareQualifierSurvive() {
        String words = "Old one -> new one";
        assertEquals(words, Banlist.banCauseWords(words));
        assertEquals("(0.9.66)", Banlist.banCauseKey("(0.9.66)"));
        assertEquals("No cause recorded", Banlist.banCauseKey(null));
        assertEquals("No cause recorded", Banlist.banCauseWords("   "));
    }

    /**
     * A cause whose parenthetical is a timestamp differs every time the rule
     * fires, so it folds to its head too - one rule, one row.
     */
    @Test
    public void testVaryingTimestampQualifierFolds() {
        Map<String, Long> counts = new LinkedHashMap<String, Long>();
        counts.put("RouterInfo from the future (Wed Jan 01 00:00:00 UTC 2031)",
                   Long.valueOf(2));
        counts.put("RouterInfo from the future (Fri Feb 02 03:04:05 UTC 2031)",
                   Long.valueOf(3));
        assertEquals("Bans recorded -> 5 peers\n* RouterInfo from the future: 5",
                     Banlist.banMintedTally(counts));
    }
}

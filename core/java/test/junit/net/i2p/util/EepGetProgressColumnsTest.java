package net.i2p.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The fixed columns of the eepget progress line.
 *
 * <p>Pins {@link EepGet#formatProgressColumns(long, long, double, long, boolean)}
 * and its field formatters: every figure is right-aligned in a column of its own
 * and the unit lives in a column of its own, so the line is always
 * {@link EepGet#PROGRESS_LINE_WIDTH} wide. Before this, the size widened at the
 * KB/MB boundary, the rate changed width at 5.0 and on every new digit, and the
 * percent at 100.0 - three independent jumps, each one sliding the rest of the
 * readout sideways.
 *
 * @since 0.9.72+
 */
public class EepGetProgressColumnsTest {

    private static final long FILE = 364_222_106L;

    /**
     * <p>Builds nothing; the layout under test is static and this class holds no
     * state.
     */
    public EepGetProgressColumnsTest() {
    }

    // ---- whole line ----

    /** <p>The line is the same width at the start, the middle and the end. */
    @Test
    public void testLineWidthIsConstant() {
        String[] lines = {
            EepGet.formatProgressColumns(40_960, FILE, 0, -1, true),
            EepGet.formatProgressColumns(12_404_418, FILE, 2_757_632, 131_000, true),
            EepGet.formatProgressColumns(FILE, FILE, 1_048_576, 0, true),
            EepGet.formatProgressColumns(999, FILE, 1, 1, true),
        };
        for (String line : lines) {
            assertEquals("line width: " + line, EepGet.PROGRESS_LINE_WIDTH, line.length());
        }
    }

    /** <p>A chunked body with no total keeps the same width, dashes in the slots. */
    @Test
    public void testUnknownTotalKeepsTheWidth() {
        String line = EepGet.formatProgressColumns(12_404_418, -1, 2_757_632, -1, true);
        assertEquals(EepGet.PROGRESS_LINE_WIDTH, line.length());
        assertTrue("the unknown total shows as dashes: " + line, line.contains("----"));
    }

    /** <p>The ASCII fallback is the same width as the block-glyph line. */
    @Test
    public void testAsciiFallbackSameWidth() {
        String uni = EepGet.formatProgressColumns(182_111_053L, FILE, 2_757_632, 66_000_000, true);
        String ascii = EepGet.formatProgressColumns(182_111_053L, FILE, 2_757_632, 66_000_000, false);
        assertEquals(EepGet.PROGRESS_LINE_WIDTH, uni.length());
        assertEquals(uni.length(), ascii.length());
        assertTrue("half a bar of # in: " + ascii, ascii.contains("####"));
        assertTrue("the rest is track: " + ascii, ascii.contains("----"));
        // an ASCII console still gets a head cell where the fill is fractional,
        // and no block glyph anywhere on the line
        assertTrue(EepGet.formatProgressBar(0.034, false).contains(">"));
        assertTrue("the lead marker falls back too: " + ascii, ascii.startsWith("* "));
        assertFalse("no block glyphs in: " + ascii, ascii.contains("█"));
        assertFalse("no block glyphs in: " + ascii, ascii.contains("░"));
        assertTrue("the unicode line keeps its marker", uni.startsWith("◼ "));
    }

    /**
     * <p>The columns do not move between two consecutive marks of the same fetch:
     * everything after the bar starts at the same offset.
     */
    @Test
    public void testColumnsDoNotSlideBetweenMarks() {
        String a = EepGet.formatProgressColumns(999_000, FILE, 999, 1, true);
        String b = EepGet.formatProgressColumns(1_049_600, FILE, 1_048_576, 131_000, true);
        assertEquals(a.indexOf('%'), b.indexOf('%'));
        assertEquals(a.indexOf("ETA"), b.indexOf("ETA"));
        assertEquals(a.lastIndexOf('/'), b.lastIndexOf('/'));
    }

    /**
     * <p>The total sits against the slash - one space, then its first digit. It is
     * left-aligned in its field because it never changes during a transfer, and
     * right-aligning it left a two or three space gap where the separator belongs.
     * The measured line read {@code 27.4MB /   185.0MB}.
     */
    @Test
    public void testTheTotalSitsAgainstTheSlash() {
        String line = EepGet.formatProgressColumns(28_731_392L, 194_024_235L,
                                                    31_744, 5_214_000, true);
        assertTrue("no gap after the separator: " + line, line.contains("/ 185.0MB"));
        assertFalse("gap after the separator: " + line, line.contains("/  1"));
        assertEquals("the field width still holds: " + line,
                     EepGet.PROGRESS_LINE_WIDTH, line.length());
    }

    /** <p>A small total keeps the adjacency and the width, and so does no total at all. */
    @Test
    public void testASmallOrUnknownTotalKeepsTheAdjacency() {
        String small = EepGet.formatProgressColumns(40_960, 51_200, 0, -1, true);
        assertTrue("no gap after the separator: " + small, small.contains("/ 50.0KB"));
        assertEquals(EepGet.PROGRESS_LINE_WIDTH, small.length());
        String none = EepGet.formatProgressColumns(40_960, -1, 0, -1, true);
        assertTrue("no gap after the separator: " + none, none.contains("/ ----"));
        assertEquals(EepGet.PROGRESS_LINE_WIDTH, none.length());
    }

    // ---- bar ----

    /** <p>The bar is always the same number of cells, empty or full. */
    @Test
    public void testBarWidthAtTheExtremes() {
        assertEquals(EepGet.PROGRESS_BAR_CELLS, EepGet.formatProgressBar(0, true).length());
        assertEquals(EepGet.PROGRESS_BAR_CELLS, EepGet.formatProgressBar(0.5, true).length());
        assertEquals(EepGet.PROGRESS_BAR_CELLS, EepGet.formatProgressBar(1, true).length());
        assertEquals(EepGet.PROGRESS_BAR_CELLS, EepGet.formatProgressBar(1.4, true).length());
        assertEquals(EepGet.PROGRESS_BAR_CELLS, EepGet.formatProgressBar(-0.2, true).length());
    }

    /** <p>A fraction between cells draws one fractional head, never two. */
    @Test
    public void testBarHasOneHeadCell() {
        String bar = EepGet.formatProgressBar(0.034, true);
        assertEquals(1, countHeadCells(bar));
    }

    /** <p>The bar fills monotonically - more bytes, never fewer filled cells. */
    @Test
    public void testBarFillsMonotonically() {
        int previous = -1;
        for (int i = 0; i <= 100; i++) {
            String bar = EepGet.formatProgressBar(i / 100d, true);
            int filled = 0;
            for (int j = 0; j < bar.length(); j++) {
                char c = bar.charAt(j);
                if (c == '█' || (c >= '▉' && c <= '▏')) {
                    filled++;
                } else {
                    break;
                }
            }
            assertTrue("bar shrank at " + i + "%: " + bar, filled >= previous);
            previous = filled;
        }
        assertEquals(EepGet.PROGRESS_BAR_CELLS, previous);
    }

    /**
     * <p>Counts the fractional head cells in a bar - the block-left glyphs U+2589
     * through U+258F, drawn in descending order, so the range test cannot be
     * written as increasing code points.
     *
     * @param bar the bar to inspect
     * @return how many cells are fractional
     */
    private static int countHeadCells(String bar) {
        int n = 0;
        for (char c : bar.toCharArray()) {
            if (c >= '▉' && c <= '▏') {
                n++;
            }
        }
        return n;
    }

    // ---- percent ----

    /** <p>The percent field is 7 columns from the first mark through 100.0%. */
    @Test
    public void testPercentFieldWidth() {
        assertEquals(7, EepGet.formatProgressPercent(0.1).length());
        assertEquals(7, EepGet.formatProgressPercent(3.4).length());
        assertEquals(7, EepGet.formatProgressPercent(99.9).length());
        assertEquals(7, EepGet.formatProgressPercent(100.0).length());
        assertEquals(7, EepGet.formatProgressPercent(-1).length());
    }

    /** <p>The percent is clamped: a resumed fetch cannot read past the file. */
    @Test
    public void testPercentClampedAtOneHundred() {
        assertTrue(EepGet.formatProgressPercent(104.5).contains("100.0"));
    }

    // ---- size and rate ----

    /** <p>The size field is 9 columns across the KB to MB to GB ladder. */
    @Test
    public void testSizeFieldWidthAcrossUnits() {
        assertEquals(9, EepGet.formatProgressSize(1_024).length());
        assertEquals(9, EepGet.formatProgressSize(999 * 1024).length());
        assertEquals(9, EepGet.formatProgressSize(1024 * 1024).length());
        assertEquals(9, EepGet.formatProgressSize(FILE).length());
        assertEquals(9, EepGet.formatProgressSize(5L * 1024 * 1024 * 1024).length());
        assertEquals(9, EepGet.formatProgressSize(-1).length());
    }

    /**
     * <p>The unit is written tight against the number, with no space between them,
     * and the whole figure is right-aligned in the field - the unit's right edge
     * is what holds across the KB to MB switch, not a space column.
     */
    @Test
    public void testSizeUnitSitsAgainstTheNumberInTheFieldStaysFixed() {
        String kb = EepGet.formatProgressSize(999 * 1024);
        String mb = EepGet.formatProgressSize(1024 * 1024);
        assertEquals(kb.length(), mb.length());
        assertEquals(9, kb.length());
        assertTrue(kb, kb.endsWith("KB"));
        assertTrue(mb, mb.endsWith("MB"));
        // right-aligned: the padding is all in front, none between number and unit
        assertEquals(kb, "  " + kb.trim());
        assertEquals(mb, "    " + mb.trim());
        assertTrue(kb, Character.isDigit(kb.charAt(kb.length() - 3)));
        assertTrue(mb, Character.isDigit(mb.charAt(mb.length() - 3)));
    }

    /** <p>The rate field is 11 columns across the KB/s to MB/s ladder. */
    @Test
    public void testRateFieldWidth() {
        assertEquals(11, EepGet.formatProgressRate(1).length());
        assertEquals(11, EepGet.formatProgressRate(4.9).length());
        assertEquals(11, EepGet.formatProgressRate(5.0).length());
        assertEquals(11, EepGet.formatProgressRate(2_757_632).length());
        assertEquals(11, EepGet.formatProgressRate(-1).length());
    }

    // ---- eta ----

    /** <p>The eta is always 8 columns, including the unknown and the cap. */
    @Test
    public void testEtaFieldWidth() {
        assertEquals(8, EepGet.formatProgressEta(-1).length());
        assertEquals(8, EepGet.formatProgressEta(0).length());
        assertEquals(8, EepGet.formatProgressEta(131_000).length());
        assertEquals(8, EepGet.formatProgressEta(3_600_000).length());
        assertEquals(8, EepGet.formatProgressEta(400L * 3_600_000L).length());
        assertEquals("--:--:--", EepGet.formatProgressEta(-1));
        assertEquals("00:02:11", EepGet.formatProgressEta(131_000));
        assertEquals("99:59:59", EepGet.formatProgressEta(400L * 3_600_000L));
    }

    /** <p>The eta is not formatDuration: it never renders 500ms or 2h. */
    @Test
    public void testEtaIsClockFormNotDuration() {
        assertEquals("00:00:01", EepGet.formatProgressEta(1_500));
        assertEquals("02:00:00", EepGet.formatProgressEta(7_200_000));
        assertEquals("10:00:00", EepGet.formatProgressEta(36_000_000));
    }

    // ---- rate sample units ----

    /**
     * <p>A line's bytes over its elapsed ms is a bytes-per-second rate. Dividing by
     * the ms and calling the result bytes per second reads a 2.6 MB/s transfer as
     * 2.6 KB/s and inflates the eta a thousand-fold.
     */
    @Test
    public void testRateSampleConvertsMsToSeconds() {
        // 40,960 bytes in 15 ms is the 2.6 MB/s a large body moves at
        double fast = EepGet.rateBytesPerSecond(40_960, 15);
        assertEquals(2_730_666.67d, fast, 0.01);
        assertTrue("the readout must say MB/s: " + EepGet.formatProgressRate(fast),
                   EepGet.formatProgressRate(fast).contains("2.6MB/s"));
        // 40,960 bytes in 15 s really is 2.7 KB/s
        double slow = EepGet.rateBytesPerSecond(40_960, 15_000);
        assertEquals(2_730.67d, slow, 0.01);
        assertTrue("the readout must say KB/s: " + EepGet.formatProgressRate(slow),
                   EepGet.formatProgressRate(slow).contains("2.7KB/s"));
        assertEquals(0d, EepGet.rateBytesPerSecond(40_960, 0), 0d);
    }

    /** <p>The eta is the remaining bytes over the converted rate, in seconds. */
    @Test
    public void testEtaIsTheConvertedRateNotBytesPerMs() {
        long remaining = 185L * 1024 * 1024;
        assertEquals("00:01:11", EepGet.formatProgressEta(EepGet.estimateEtaMs(remaining,
                                                  EepGet.rateBytesPerSecond(40_960, 15))));
        assertEquals("19:44:00", EepGet.formatProgressEta(EepGet.estimateEtaMs(remaining,
                                                  EepGet.rateBytesPerSecond(40_960, 15_000))));
    }

    // ---- rate and eta estimate ----

    /** <p>The eta is the remaining bytes over the measured rate. */
    @Test
    public void testEtaFromRemainingAndRate() {
        assertEquals(132, EepGet.estimateEtaMs(FILE, 2_757_632) / 1_000);
        assertEquals(-1, EepGet.estimateEtaMs(-1, 2_757_632));
        assertEquals(-1, EepGet.estimateEtaMs(100, 0));
    }

    /**
     * <p>The first interval starts at the first byte of the attempt, so a retry's
     * connect - and the failover walk before it - is not charged to the rate; a
     * clock that moves backwards cannot pull the anchor before the construction.
     */
    @Test
    public void testFirstIntervalStartsAtTheFirstByte() {
        long built = 1_700_000_000_000L;
        assertEquals(built + 16_000, EepGet.firstProgressIntervalStart(built, built + 16_000));
        assertEquals(built, EepGet.firstProgressIntervalStart(built, built));
        assertEquals("a backwards clock cannot move the anchor earlier",
                     built, EepGet.firstProgressIntervalStart(built, built - 5_000));
        // measured from the re-anchored start, one line is the transfer rate
        assertEquals(40_960d, EepGet.rateBytesPerSecond(40_960, 1_000), 0.01);
    }

    // ---- charset decision ----

    /** <p>A UTF-8 console gets the block glyphs; a legacy one gets ASCII. */
    @Test
    public void testGlyphSetFollowsConsoleCharset() {
        assertTrue(EepGet.unicodeBarWanted("UTF-8"));
        assertTrue(EepGet.unicodeBarWanted("utf8"));
        assertTrue(EepGet.unicodeBarWanted("UTF_8"));
        assertTrue(EepGet.unicodeBarWanted("cp65001"));
        assertFalseBar("windows-1252");
        assertFalseBar("IBM437");
        assertFalseBar("ANSI_X3.4-1968");
        assertFalseBar(null);
    }

    /**
     * <p>Asserts the console cannot render the block glyphs.
     *
     * @param encoding the charset name under test
     */
    private static void assertFalseBar(String encoding) {
        assertFalse("no block glyphs for " + encoding, EepGet.unicodeBarWanted(encoding));
    }
}

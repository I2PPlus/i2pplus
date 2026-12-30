package net.i2p.router.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.crypto.EncType;

/**
 * <p>The row for a post-quantum garlic decrypt that produced no cloves, and the cause
 * words it is built from.
 *
 * <p>The warning a router actually wrote was "PQ decryption failed for MLKEM768_X25519" -
 * no cause, no value, nothing to act on, 17 rows in a 21-minute window on a live router.
 * The debug row beside it carried the tag counts that are the diagnosis, but joined its
 * segments with bare spaces, put a second arrow in the middle of the row, and wrapped the
 * payload size in parentheses.
 *
 * @since 0.9.72+
 */
public class PQGarlicDecryptFailRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>A post-quantum key type as the row prints it. */
    private static final EncType TYPE = EncType.MLKEM768_X25519;

    /** <p>Runs the cases; the row and the cause are statics taking their parts. */
    public PQGarlicDecryptFailRowTest() {
    }

    /**
     * <p>The tag counts decide the words: no tags at all means no one can decrypt it until
     * a session is built, tags in hand means a key or tag mismatch. Those are different
     * findings for an operator, and the old wording - "Decryption failed with available
     * tags" - named the counts without saying what they meant.
     */
    @Test
    public void theCauseFollowsTheTagCounts() {
        assertEquals("No session tags available", GarlicMessageParser.pqDecryptCause(0, 0));
        assertEquals("No PQ session tags available", GarlicMessageParser.pqDecryptCause(3, 0));
        assertEquals("No EC session tags available", GarlicMessageParser.pqDecryptCause(0, 3));
        assertEquals("No tag matched the message", GarlicMessageParser.pqDecryptCause(3, 3));
    }

    /**
     * <p>A key manager with no post-quantum side reports one count, not two, and the
     * cause still separates "nothing to try" from "tried and missed".
     */
    @Test
    public void aClassicOnlyKeyManagerStillSeparatesTheFindings() {
        assertEquals("No session tags available", GarlicMessageParser.pqDecryptCause(0, -1));
        assertEquals("No tag matched the message", GarlicMessageParser.pqDecryptCause(5, -1));
    }

    /**
     * <p>A count the cause has already called zero is not printed again. The live row read
     * "No session tags available * Tags: 0 * Destination: PQ-only" - 20 of them in eleven
     * minutes on a live router on 2026-12-30 - and the only number on the row restated the
     * words beside the arrow.
     */
    @Test
    public void aZeroCountIsNotPrintedBesideTheCauseThatSaysZero() {
        assertEquals("", GarlicMessageParser.pqTagDetail(0, 0));
        assertEquals("", GarlicMessageParser.pqTagDetail(0, -1));
        assertEquals("EC tags: 4", GarlicMessageParser.pqTagDetail(4, 0));
        assertEquals("PQ tags: 4", GarlicMessageParser.pqTagDetail(0, 4));
    }

    /**
     * <p>A count above zero is the half the cause is silent about - the tags that were
     * available and still did not match - so it stays, and both sides are named separately
     * when both have tags.
     */
    @Test
    public void aNonZeroCountStaysBecauseTheCauseDoesNotStateIt() {
        assertEquals("EC tags: 3 * PQ tags: 7", GarlicMessageParser.pqTagDetail(3, 7));
        assertEquals("Tags: 5", GarlicMessageParser.pqTagDetail(5, -1));
    }

    /**
     * <p>The classic-only manager labels its single count "Tags", not "EC tags": there is no
     * post-quantum side to distinguish it from, and a reader shown "EC tags" for a
     * post-quantum failure is invited to conclude the PQ side was tried and had none.
     */
    @Test
    public void aClassicOnlyManagerLabelsItsCountWithoutAPQSplit() {
        String detail = GarlicMessageParser.pqTagDetail(5, -1);
        assertEquals("Tags: 5", detail);
        assertFalse(detail, detail.contains("EC tags"));
        assertFalse(detail, detail.contains("PQ tags"));
    }

    /**
     * <p>The detail and the cause come from the same two numbers, so the pair has to stay
     * consistent: no row may state a count that contradicts the words beside the arrow.
     */
    @Test
    public void theDetailNeverContradictsTheCause() {
        int[][] counts = {{0, 0}, {0, -1}, {4, 0}, {0, 4}, {3, 7}, {5, -1}};
        for (int[] c : counts) {
            String cause = GarlicMessageParser.pqDecryptCause(c[0], c[1]);
            String detail = GarlicMessageParser.pqTagDetail(c[0], c[1]);
            if (cause.equals("No session tags available")) {
                assertEquals("cause says none, detail repeats it: " + detail, "", detail);
            }
            if (cause.equals("No tag matched the message")) {
                assertTrue("cause says tags existed, detail must show them: " + detail,
                           detail.length() > 0);
            }
        }
    }

    /**
     * <p>The warning carries a cause. The row a live router wrote at WARN named the key
     * type and nothing else, so 17 of them in 21 minutes told an operator that something
     * had failed and never what.
     */
    @Test
    public void theWarningCarriesACauseNotJustAFailure() {
        String row = GarlicMessageParser.pqDecryptFailRow(TYPE, "No PQ session tags available",
                                                         1400);
        assertTrue(row, row.startsWith("PQ decryption failed for " + TYPE + " -> "));
        assertTrue("the cause follows the arrow: " + row,
                   row.contains("-> No PQ session tags available"));
        assertTrue("the payload size is a labelled value: " + row,
                   row.contains(" * Data size: 1400 bytes"));
    }

    /**
     * <p>One arrow per row. The debug row used to append a second arrow after its tag
     * counts, so the row had two findings pointing at different places and the first arrow
     * no longer meant anything.
     */
    @Test
    public void aRowCarriesExactlyOneArrow() {
        String row = GarlicMessageParser.pqDecryptFailRow(
                TYPE, "No tag matched the message", 1400,
                "Key manager: MuxedPQSKM", "EC tags: 3", "PQ tags: 0");
        assertEquals("one arrow in the whole row: " + row, 1, row.split(" -> ").length - 1);
    }

    /**
     * <p>Segments are separated by the house marker, never by a bare space, and the size
     * is a segment rather than a parenthetical. The old debug row read "PQ decryption
     * failed for X SKM type: MuxedPQSKM EC tags: 3 PQ tags: 0 -> ... (Data size: 1400)".
     */
    @Test
    public void segmentsUseTheHouseMarkerNotBareSpaces() {
        String row = GarlicMessageParser.pqDecryptFailRow(
                TYPE, "No tag matched the message", 1400,
                "Key manager: MuxedPQSKM", "EC tags: 3", "PQ tags: 0");
        for (String part : new String[] {"Key manager: MuxedPQSKM", "EC tags: 3", "PQ tags: 0",
                                         "Data size: 1400 bytes"}) {
            assertTrue("named as a segment: " + row,
                       row.contains(" * " + part) || row.contains("\n* " + part));
        }
        assertFalse("no parenthetical values: " + row, row.contains("("));
    }

    /**
     * <p>An empty detail is skipped rather than written as an empty segment.
     */
    @Test
    public void emptyDetailsAreSkipped() {
        String row = GarlicMessageParser.pqDecryptFailRow(TYPE, "Incompatible Session Key Manager",
                                                         64, "", null);
        assertFalse("no dangling separator: " + row, row.endsWith("*"));
        assertFalse(row, row.contains(" * *"));
        assertTrue(row, row.contains(" * Data size: 64 bytes"));
    }

    /**
     * <p>No rendered line runs past the log page, and a break falls between segments,
     * never inside a value.
     */
    @Test
    public void everyRenderedLineFitsTheColumn() {
        String[] rows = {GarlicMessageParser.pqDecryptFailRow(TYPE, "No session tags available",
                                                              1400),
                         GarlicMessageParser.pqDecryptFailRow(
                                 TYPE, "No EC session tags available", 999999,
                                 "Key manager: MuxedPQSKM", "EC tags: 12345", "PQ tags: 23456"),
                         GarlicMessageParser.pqDecryptFailRow(
                                 EncType.MLKEM1024_X25519, "No tag matched the message",
                                 1234, "Key manager: SomeVeryLongSessionKeyManagerName",
                                 "Tags: 7", "Our session with it: classic only")};
        for (String row : rows) {
            for (String line : row.split("\n")) {
                assertTrue("line runs " + line.length() + " chars: " + line,
                           line.length() <= MAX_LINE);
            }
        }
    }

    /**
     * <p>The counter a failure feeds is chosen from the same two tag counts as the cause
     * beside it, so the two can never disagree: every pair of counts whose cause says the
     * tags are missing feeds the no-tags counter, and every pair whose cause says nothing
     * matched feeds the no-match counter.
     *
     * <p>Measured on a live router on 2026-12-30: 385,982 of these failures in 159 minutes,
     * all of them "No session tags available", wrote 396 throttled rows and were counted
     * nowhere - the PQ new-session counters held 1,092 for the whole boot.
     */
    @Test
    public void theCounterAgreesWithTheCause() {
        int[][] counts = {{0, 0}, {0, 5}, {5, 0}, {0, -1}, {5, -1}, {3, 7}, {7, 3}};
        for (int[] c : counts) {
            String cause = GarlicMessageParser.pqDecryptCause(c[0], c[1]);
            String stat = GarlicMessageParser.pqDecryptStat(c[0], c[1]);
            boolean tagsMissing = cause.contains("tags available");
            if (tagsMissing) {
                assertEquals(cause + " -> " + stat, "crypto.eciesAEAD.pqGarlicNoTags", stat);
            } else {
                assertEquals(cause + " -> " + stat, "crypto.eciesAEAD.pqGarlicNoMatch", stat);
            }
        }
    }

    /**
     * <p>A key manager with no post-quantum side at all is reported with the classic count
     * alone: no tags is a missing session, tags in hand and no match is a session out of
     * step, and the two are counted apart.
     */
    @Test
    public void aClassicOnlyManagerStillSplitsTheTwoFailures() {
        assertEquals("crypto.eciesAEAD.pqGarlicNoTags", GarlicMessageParser.pqDecryptStat(0, -1));
        assertEquals("crypto.eciesAEAD.pqGarlicNoMatch", GarlicMessageParser.pqDecryptStat(4, -1));
    }
}

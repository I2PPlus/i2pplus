package net.i2p.router;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins how {@link InNetMessagePool} words a dropped message.
 *
 * <p>The reason the validator returns used to be pasted after an arrow, so the
 * entry said the same thing twice - "Dropping DbLookupMessage [XOR MsgID 123]
 * -&gt; Duplicate message" then a continuation line naming the real class and the
 * expiry - and for the future-dated case the reason carried its own
 * {@code * Expires in:} segment beside the pool's, two numbers under one label.
 * The reason is now folded into the subject, the class is named on the first
 * line, and each duration is printed once.
 *
 * @since 0.9.72+
 */
public class InNetMessageDropPhraseTest {

    /** <p>A realistic class name, so the length assertions measure real text. */
    private static final String NAME = "DatabaseLookupMessage";

    /**
     * <p>One instance per test method, as JUnit builds a fresh test object for each
     * one; the phrase builder is pure, so nothing is set up.
     */
    public InNetMessageDropPhraseTest() {}

    /**
     * <p>A duplicate is named in the subject instead of repeated after an arrow -
     * "dropping" and "duplicate message" said the same thing in two places.
     */
    @Test
    public void testDuplicateIsFoldedIntoTheSubject() {
        assertEquals("Dropping duplicate " + NAME + " -> Already seen",
                     InNetMessagePool.dropPhrase(NAME, "Duplicate message"));
    }

    /**
     * <p>An expired message is named the same way, and the phrase carries no
     * duration: the validator's reason holds "Expired 5m ago", and the pool
     * prints that number once, from its own expiry segment.
     */
    @Test
    public void testExpiredIsFoldedAndCarriesNoDuration() {
        String phrase = InNetMessagePool.dropPhrase(NAME, "Expired 5m ago");
        assertEquals("Dropping expired " + NAME + " -> Past expiry", phrase);
        assertFalse("the duration belongs to the expiry segment: " + phrase,
                    phrase.contains("5m"));
    }

    /**
     * <p>The future-dated reason arrives with its own {@code * Expires in:}
     * segment, which is the same number the pool's expiry segment prints, so
     * the phrase keeps the finding and leaves the number to the segment.
     */
    @Test
    public void testFutureExpiryDoesNotPrintTheExpiryTwice() {
        String reason = "Expires too far in the future * Expires in: 5m";
        String phrase = InNetMessagePool.dropPhrase(NAME, reason);
        assertEquals("Dropping " + NAME + " dated far ahead -> Beyond clock skew", phrase);
        String line = phrase + " * XOR MsgID: 1931116182" +
                      InNetMessagePool.expiryClause(System.currentTimeMillis() + 300_000L,
                                                    System.currentTimeMillis());
        assertEquals("one expiry segment in: " + line, 1, count(line, "Expires in:"));
    }

    /**
     * <p>A reason this class does not recognise is still reported in full, after
     * the arrow - condensing must not swallow a new cause.
     */
    @Test
    public void testUnknownReasonKeepsTheArrowForm() {
        assertEquals("Dropping " + NAME + " -> Something new",
                     InNetMessagePool.dropPhrase(NAME, "Something new"));
    }

    /**
     * <p>The defect, stated as the comparison. The pre-fix drop was two entries
     * running to three rendered lines: the validator named the duplicate and its
     * id, the pool named the duplicate again, asserted every drop was a
     * DbLookupMessage, and put the real class on a continuation line.
     */
    @Test
    public void testOldFormSaidItTwiceOverThreeLines() {
        String old = "Duplicate message -> MsgID: 1234567890123 * Duplicates: 42" +
                     "\nDropping DbLookupMessage [XOR MsgID 9876543210] -> Duplicate message" +
                     "\n* DatabaseLookupMessage * Expires in: 4m";
        assertEquals("three rendered lines: " + old, 3, old.split("\n").length);
        assertEquals("the cause named twice: " + old, 2, count(old, "Duplicate message"));
        assertFalse("the first line named a class the message was not: " + old,
                    old.split("\n")[1].contains(NAME));
        String now = InNetMessagePool.dropPhrase(NAME, "Duplicate message") +
                     "\n* XOR MsgID: 9876543210" +
                     InNetMessagePool.expiryClause(1_760_000_240_000L, 1_760_000_000_000L) +
                     InNetMessagePool.duplicateClause(42, 0);
        assertEquals("one entry, two lines: " + now, 2, now.split("\n").length);
        assertEquals("the cause named once: " + now, 1, count(now, "duplicate "));
        assertTrue("the class is named on the first line: " + now,
                   now.split("\n")[0].contains(NAME));
    }

    /**
     * <p>The whole point: the duplicate entry, which used to be two log entries
     * running to three rendered lines, is one entry on one line, and it still
     * names the class, the id and the expiry.
     */
    @Test
    public void testDuplicateEntryFitsOnOneLine() {
        long now = 1_760_000_000_000L;
        String line = InNetMessagePool.dropPhrase(NAME, "Duplicate message") +
                      " * XOR MsgID: 1931116182" +
                      InNetMessagePool.expiryClause(now + 240_000L, now);
        assertEquals("no continuation in: " + line, -1, line.indexOf('\n'));
        assertTrue(line.contains("duplicate " + NAME));
        assertTrue(line.contains("* XOR MsgID: 1931116182"));
        assertTrue(line.contains("* Expires in: 4m"));
        assertTrue("over the house limit: " + line.length(), line.length() <= 100);
    }

    /**
     * <p>The full duplicate row - the phrase, then the XOR id, the expiry and the
     * running count on one continuation line - stays inside the guide's width on
     * every rendered line, measured with the longest class name this path drops in
     * practice. The count qualifies the same finding as the id and the expiry, so
     * it joins their line rather than starting a third.
     */
    @Test
    public void testDuplicateRowFitsTheLogWidth() {
        String line = InNetMessagePool.dropPhrase("DatabaseSearchReplyMessage", "Duplicate message")
                      + "\n* XOR MsgID: 2053387030"
                      + InNetMessagePool.expiryClause(1_760_000_240_000L, 1_760_000_000_000L)
                      + InNetMessagePool.duplicateClause(42, 0.001);
        String[] parts = line.split("\n");
        assertEquals("the count starts no third line: " + line, 2, parts.length);
        for (String part : parts) {
            assertTrue("[" + part.length() + " " + part + "]", part.length() <= 100);
        }
    }

    /**
     * <p>The count and the rate are segments of the line that already carries the
     * id and the expiry, so the clause opens with the separator and never with a
     * line break, and a filter that has never lied is not mentioned at all.
     */
    @Test
    public void testDuplicateClauseStaysOnTheRowItJoins() {
        String both = InNetMessagePool.duplicateClause(42, 0.001);
        assertEquals(" * Duplicates: 42 * False positive rate: 0.001", both);
        assertEquals(" * Duplicates: 0", InNetMessagePool.duplicateClause(0, 0));
        assertEquals(" * Duplicates: 7", InNetMessagePool.duplicateClause(7, -1));
        for (String clause : new String[] {both, InNetMessagePool.duplicateClause(0, 0)}) {
            assertFalse("no line break in: " + clause, clause.indexOf('\n') >= 0);
            assertTrue("opens with the separator: " + clause, clause.startsWith(" * "));
        }
    }

    /**
     * <p>Counts a repeated fragment, so a duplicated segment shows up as a failure
     * rather than as prose a reader has to compare by eye.
     *
     * @param haystack the rendered text
     * @param needle the fragment to count
     * @return how many times the fragment appears
     */
    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
            n++;
        }
        return n;
    }
}

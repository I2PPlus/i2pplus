package net.i2p.data;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * <p>Pins {@link DataHelper#sanitizeLogValue} - the helper that makes text from the
 * network safe to put in a log line. A CR or LF in a tracker's failure reason or
 * an HTTP header value writes a line the router never logged, and an unbounded
 * value makes one log line as long as the remote peer likes, so both have to be
 * handled where the value is built, not at each call site.
 *
 * @since 0.9.72+
 */
public class DataHelperSanitizeLogValueTest {

    /**
     * <p>Test instance; every test runs one value through the helper and reads back
     * what a log line would carry.
     */
    public DataHelperSanitizeLogValueTest() {
    }

    /**
     * <p>A CR or an LF is replaced rather than dropped, so a tracker cannot start a
     * line of its own inside our log.
     */
    @Test
    public void testNewlinesBecomeSpaces() {
        assertEquals("a b c d", DataHelper.sanitizeLogValue("a\nb\rc\nd", 100));
    }

    /**
     * <p>A tab and a NUL are replaced as well - a tab re-flows the console's log
     * table and a NUL truncates the line where it is rendered.
     */
    @Test
    public void testTabsAndNulBecomeSpaces() {
        assertEquals("a b c", DataHelper.sanitizeLogValue("a\tb\0c", 100));
    }

    /**
     * <p>Every C0 control character is replaced, not only the three the older
     * per-module helper named, so a value carrying any of them cannot change how
     * the line renders.
     */
    @Test
    public void testAllControlCharactersBecomeSpaces() {
        String control = "" + (char) 1 + (char) 2 + (char) 7 + (char) 11 +
                         (char) 12 + (char) 27 + (char) 31;
        assertEquals("       ", DataHelper.sanitizeLogValue(control, 100));
    }

    /**
     * <p>Only C0 controls forge a line, so ordinary text above them - including
     * non-ASCII - is passed through untouched.
     */
    @Test
    public void testHighCharactersAreLeftAlone() {
        assertEquals("a\u007fb", DataHelper.sanitizeLogValue("a\u007fb", 100));
        assertEquals("héllo", DataHelper.sanitizeLogValue("héllo", 100));
    }

    /**
     * <p>The value is cut at {@code max} characters, so a length bounded only by a
     * remote peer cannot make one log line as long as it likes.
     */
    @Test
    public void testTruncatedToMax() {
        assertEquals("abcdefghij", DataHelper.sanitizeLogValue("abcdefghijkl", 10));
    }

    /**
     * <p>The cap counts characters, not bytes - it exists to bound the rendered
     * line, and a multi-byte character occupies one character of it.
     */
    @Test
    public void testTruncationCountsCharactersNotBytes() {
        assertEquals("éé", DataHelper.sanitizeLogValue("éééé", 2));
    }

    /**
     * <p>The cap is measured against the characters the caller sees, since a control
     * character is replaced rather than removed and never shifts the cut.
     */
    @Test
    public void testTruncationHappensAfterStripping() {
        assertEquals("a b c", DataHelper.sanitizeLogValue("a\nb\nc", 5));
    }

    /**
     * <p>A missing value gives the empty string, so a caller concatenating it needs
     * no null check of its own.
     */
    @Test
    public void testNullBecomesEmpty() {
        assertEquals("", DataHelper.sanitizeLogValue(null, 100));
    }

    /**
     * <p>A cap of zero or less gives the empty string rather than the whole value,
     * so a mis-set limit cannot reintroduce an unbounded line.
     */
    @Test
    public void testNonPositiveMaxGivesEmpty() {
        assertEquals("", DataHelper.sanitizeLogValue("hello", 0));
        assertEquals("", DataHelper.sanitizeLogValue("hello", -1));
    }

    /**
     * <p>Ordinary text is returned unchanged - the helper neither quotes nor escapes,
     * so the message around it stays the only thing a reader has to parse.
     */
    @Test
    public void testPlainTextIsUnchanged() {
        assertEquals("tracker refused: too many announces",
                     DataHelper.sanitizeLogValue("tracker refused: too many announces", 100));
    }

    /**
     * <p>A reason written to forge a continuation line comes back with no line
     * break in it at all, which is the whole point of the helper.
     */
    @Test
    public void testForgedLineCannotSurvive() {
        String forged = "refused\n* Fake entry: written by the tracker";
        String safe = DataHelper.sanitizeLogValue(forged, 100);
        assertEquals(0, safe.length() - safe.replace("\n", "").length());
        assertEquals(0, safe.length() - safe.replace("\r", "").length());
    }
}

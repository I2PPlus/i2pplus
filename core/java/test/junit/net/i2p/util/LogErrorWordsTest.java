package net.i2p.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>How a failure is reported by a row that does not pass its throwable to the
 * logger.
 *
 * <p>A stack trace exists to locate a bug, but at WARN the frames under a routine
 * failure are the router's own call chain - the same eleven frames of reader
 * harness under every {@code Illegal state decrypting an I2NP message}, naming
 * nothing the sentence above them did not already say. Those rows carry the
 * exception's own words instead, and the one segment builder is what keeps the
 * words, and the case of an exception with no message at all, written the same way
 * everywhere.
 *
 * @since 0.9.72+
 */
public class LogErrorWordsTest {

    /**
     * <p>Runs the cases. The segment builder is static and holds nothing, so no
     * logger is needed.
     */
    public LogErrorWordsTest() {
    }

    /** <p>An exception that says why is quoted in its own words. */
    @Test
    public void theExceptionSaysWhy() {
        assertEquals(" * Error: not established",
                     Log.errorWords(new IllegalStateException("not established")));
    }

    /**
     * <p>An exception with no message is itself the diagnosis, so the class name
     * goes on the row - never the word {@code null}, which reads as a broken row
     * rather than a failure.
     */
    @Test
    public void anExceptionWithNoWordsNamesItsClass() {
        String row = Log.errorWords(new IllegalStateException());
        assertTrue(row, row.contains(IllegalStateException.class.getName()));
        assertFalse(row, row.contains("null"));
        assertTrue(row, row.startsWith(" * Error: "));
    }

    /** <p>An empty message names the class too, so the row is never left blank. */
    @Test
    public void anEmptyMessageNamesItsClass() {
        assertEquals(" * Error: java.lang.IllegalStateException",
                     Log.errorWords(new IllegalStateException("")));
    }

    /**
     * <p>A failure nobody reported still gets a reason: a row that ends in
     * {@code " * Error: "} with nothing after it reads as a formatting mistake.
     */
    @Test
    public void anUnreportedFailureSaysSo() {
        assertEquals(" * Error: Not reported", Log.errorWords(null));
    }

    /** <p>The segment is one line and carries the house separator. */
    @Test
    public void theSegmentIsOneLine() {
        String row = Log.errorWords(new java.io.IOException("disk full"));
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.startsWith(" * Error: "));
        assertEquals(" * Error: disk full", row);
    }

    /**
     * <p>The bare form is for {@link Log#packRow}, which writes the separator itself. A
     * segment that arrives already carrying one is printed twice - {@code *  * Error: x} -
     * and the packer measures it, so the leading separator also steals two characters of the
     * line budget from the words.
     */
    @Test
    public void theBareSegmentCarriesNoSeparator() {
        assertEquals("Error: Not reported", Log.errorSegment(null));
        assertEquals("Error: disk full", Log.errorSegment(new java.io.IOException("disk full")));
        assertEquals("Error: java.io.IOException",
                     Log.errorSegment(new java.io.IOException()));
        assertFalse("no leading separator: " + Log.errorSegment(new java.io.IOException("x")),
                    Log.errorSegment(new java.io.IOException("x")).startsWith(" "));
    }

    /** <p>The two forms differ by the separator and nothing else, in every case. */
    @Test
    public void theTwoFormsAgreeOnTheWords() {
        Throwable[] ts = {null, new java.io.IOException("disk full"),
                          new java.io.IOException()};
        for (Throwable t : ts) {
            assertEquals(" * " + Log.errorSegment(t), Log.errorWords(t));
        }
    }
}

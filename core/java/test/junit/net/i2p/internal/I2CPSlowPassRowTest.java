package net.i2p.internal;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The row for an I2CP dispatch pass that ran long enough to look like a blocked client
 * handler.
 * <p>The reader used to be spliced into the middle of the sentence as
 * {@code ClientMessageEventListener@11c7addc} - a class name with a per-JVM identity hash glued
 * on, which read as part of the name, changed on every restart, and matched nothing else in the
 * log. 3 of these rows on one live router ran to 116 characters, and the outcome - that a client
 * handler is holding up the shared I2CP pool - was what fell off the page.
 *
 * @since 0.9.72+
 */
public class I2CPSlowPassRowTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /** <p>The handler from the live rows - the listener a streaming client registers. */
    private static final String HANDLER = "ClientMessageEventListener";

    /** <p>The identity hash from the live row, now a labelled value rather than a suffix. */
    private static final String READER_ID = "11c7addc";

    /**
     * <p>Runs the cases. The row is a static of {@link QueuedI2CPMessageReader}, so no queue,
     * listener or dispatcher thread is needed.
     */
    public I2CPSlowPassRowTest() {
    }

    /**
     * <p>The duration and what it means are the head line, with the duration carrying its
     * unit - the reader learns the finding before learning which client caused it.
     */
    @Test
    public void theFindingIsTheHeadLine() {
        String row = QueuedI2CPMessageReader.slowPassRow(HANDLER, READER_ID, 5270L);
        String head = row.substring(0, row.indexOf('\n'));
        assertEquals(head, "I2CP dispatch pass took 5270ms -> "
                           + "A client handler is blocking the I2CP pool");
    }

    /**
     * <p>The handler and the reader are labelled segments. The old form wrote
     * {@code Handler@11c7addc}, where the hash read as part of the class name and could not be
     * searched for as a value.
     */
    @Test
    public void theClientAndTheReaderAreLabelledSegments() {
        String row = QueuedI2CPMessageReader.slowPassRow(HANDLER, READER_ID, 5270L);
        assertTrue("the handler is not named: " + row, row.contains("Handler: " + HANDLER));
        assertTrue("the reader is not named: " + row, row.contains("Reader: " + READER_ID));
        assertFalse("an identity hash glued to a name: " + row, row.contains("@"));
    }

    /**
     * <p>The live row - a 26-character handler, an 8-character id and a four-digit duration -
     * fits the page once the identifiers are segments. Every one of the 3 measured rows was
     * over it.
     */
    @Test
    public void theLiveRowFitsThePage() {
        String row = QueuedI2CPMessageReader.slowPassRow(HANDLER, READER_ID, 5270L);
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>A reader with no listener is reported as {@code none}, not as the empty string - a
     * row with a missing value reads as a formatting mistake rather than as a reader whose
     * client has gone away.
     */
    @Test
    public void aListenerlessReaderSaysSo() {
        String row = QueuedI2CPMessageReader.slowPassRow("none", "0", 300L);
        assertTrue(row, row.contains("Handler: none"));
        assertFalse("an empty value: " + row, row.contains(":  "));
    }
}

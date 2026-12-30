package net.i2p.data.i2np;

import java.util.regex.Pattern;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>What the parsers say when a payload cannot hold what its own header declares.
 * <p>The message is the whole finding for the rows that log it. One live router wrote 31
 * "Malformed defragmented message" rows at 162 characters, and the reason on every one of
 * them was this message - {@code [data.len=989maxLen=988 offset=1 cur=16 wanted=1243]} -
 * where two values were pasted into one word, the labels were code identifiers rather than
 * words a reader searches for, and the brackets were the one form the console log viewer
 * parses as a hash.
 *
 * @since 0.9.72+
 */
public class I2NPShortPayloadMessageTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /** <p>A digit written straight after a letter is two values run together. */
    private static final Pattern RUN_TOGETHER = Pattern.compile("\\d[A-Za-z]");

    /**
     * <p>Runs the cases. The messages are statics of {@link I2NPMessageException}, so no
     * message, buffer or router context is needed.
     */
    public I2NPShortPayloadMessageTest() {
    }

    /**
     * <p>Every number carries its own label and its unit, so the reader can tell the
     * declared size from the buffer that was handed over and from the read limit - the
     * three numbers that decide whether the peer lied about the size or the transport
     * truncated the packet.
     */
    @Test
    public void everyNumberCarriesItsLabelAndItsUnit() {
        String msg = I2NPMessageException.shortPayloadMessage(1243, 989, 988);
        assertTrue(msg, msg.contains("Declared: 1243 bytes"));
        assertTrue(msg, msg.contains("Buffer: 989 bytes"));
        assertTrue(msg, msg.contains("Limit: 988 bytes"));
    }

    /**
     * <p>No value is written into the next label. The old message printed
     * {@code data.len=989maxLen=988}, which reads as one number with a word stuck on it.
     */
    @Test
    public void noValueRunsIntoTheNextLabel() {
        String msg = I2NPMessageException.shortPayloadMessage(1243, 989, 988);
        assertFalse("values run together: " + msg, RUN_TOGETHER.matcher(msg).find());
    }

    /**
     * <p>No brackets - the console log viewer parses a bracketed token as a hash, and a
     * size is not one.
     */
    @Test
    public void theMessageCarriesNoBrackets() {
        String msg = I2NPMessageException.shortPayloadMessage(1243, 989, 988);
        assertFalse(msg, msg.contains("[") || msg.contains("]"));
    }

    /**
     * <p>The message rides on a row as an {@code Error:} segment, so it has to fit inside
     * the page with that label on it - the row that carries it is already 63 characters
     * before the reason starts.
     */
    @Test
    public void theMessageFitsThePageAsAnErrorSegment() {
        String msg = I2NPMessageException.shortPayloadMessage(1243, 989, 988);
        String segment = "* Error: " + msg;
        assertTrue("line runs " + segment.length() + " chars: " + segment,
                   segment.length() <= MAX_LINE);
    }

    /**
     * <p>A payload too small for even a header says how many bytes there were, with the
     * unit - the old message ended on a bare number, which reads as nothing.
     */
    @Test
    public void aPayloadTooSmallForAHeaderSaysItsSize() {
        String msg = I2NPMessageException.tinyPayloadMessage(4);
        assertTrue(msg, msg.contains("Size: 4 bytes"));
        assertFalse("ends on a bare number: " + msg, msg.matches("(?s).*\\d$"));
        assertTrue("line runs " + msg.length() + " chars: " + msg, msg.length() <= MAX_LINE);
    }
}

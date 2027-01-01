package net.i2p.i2pcontrol;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.util.Log;

import org.junit.Test;

/**
 * <p>Pins the row I2PControl writes for input it discards.
 *
 * <p>The control socket hands whatever the client wrote to the deserializer and then
 * throws it away, so the value in that row is bounded only by what the client chose to
 * send. An unbounded rendering spent the log page on a request that was never going to
 * be handled, so it is cut to one continuation line and marked.
 *
 * @since 0.9.72+
 */
public class SocketControllerInputRowTest {

    /**
     * <p>Test instance; each test builds its own client input, so the instance carries
     * no state between them.
     */
    public SocketControllerInputRowTest() {
    }

    /**
     * <p>House maximum for one emitted log line. Restated here because the packer's own
     * constant is package-private to core.
     */
    private static final int LINE_LIMIT = 100;

    /** <p>The finding this row opens with, as SocketController writes it.</p> */
    private static final String HEAD = "Unhandled JSON input -> Discarded";

    /** <p>Text of the given length, the shape a client can write.</p> */
    private static String input(int len) {
        StringBuilder buf = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            buf.append((char) ('a' + i % 26));
        }
        return buf.toString();
    }

    /** <p>The budget comes from the packer, not from a hand-counted column.</p> */
    @Test
    public void theBudgetIsThePackerS() {
        assertEquals(Log.segmentBudget("Input: "), SocketController.INPUT_LIMIT);
    }

    /** <p>Input that fits the line is shown in full, with no cut marker on it.</p> */
    @Test
    public void shortInputIsShownInFull() {
        String out = SocketController.boundedInput(input(SocketController.INPUT_LIMIT));
        assertEquals(SocketController.INPUT_LIMIT, out.length());
        assertFalse(out.endsWith("..."));
    }

    /**
     * <p>Input past the budget is cut to the budget itself - the marker is inside it,
     * not extra - so the continuation line it feeds cannot go over the house maximum.
     */
    @Test
    public void longInputIsCutToTheBudget() {
        String out = SocketController.boundedInput(input(8 * SocketController.INPUT_LIMIT));
        assertEquals(SocketController.INPUT_LIMIT, out.length());
        assertTrue(out.endsWith("..."));
    }

    /**
     * <p>Input small enough for the finding's own line is shown there - the row does not
     * break after the head whatever the client wrote.
     */
    @Test
    public void aSmallRequestRidesTheFindingSLine() {
        String row = Log.packRow(HEAD, "Input: " + SocketController.boundedInput(input(40)));
        assertEquals(1, row.split("\n").length);
    }

    /**
     * <p>Input past the budget gets exactly one continuation line, and that line - label
     * and marker included - stays inside the house maximum.
     */
    @Test
    public void aLargeRequestRidesOneMoreLine() {
        String row = Log.packRow(HEAD, "Input: " + SocketController.boundedInput(input(4096)));
        String[] lines = row.split("\n");
        assertEquals(2, lines.length);
        assertTrue(lines[1].length() <= LINE_LIMIT);
    }
}

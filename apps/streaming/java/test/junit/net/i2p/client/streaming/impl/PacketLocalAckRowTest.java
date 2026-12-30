package net.i2p.client.streaming.impl;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The row for a send that timed out while the connection's forward ACK window never moved.
 * <p>The connection used to sit between the event and the outcome:
 * {@code No forward ACK progress on Connection [p2bimz5v] to [smv3cryi] -> Send failed, the
 * packet was never ACKed}. The label is 35 characters, so the row ran to 105 characters on one
 * live router - past the log page - and the outcome, which is the part an operator acts on, was
 * what fell off the end.
 *
 * @since 0.9.72+
 */
public class PacketLocalAckRowTest {

    /** <p>The column an emitted log line may not pass. */
    private static final int MAX_LINE = 100;

    /** <p>A connection label as {@link Connection#shortLabel()} renders it. */
    private static final String LABEL = "Connection [p2bimz5v] to [smv3cryi]";

    /**
     * <p>Runs the cases. The row is a static of {@link PacketLocal}, so no connection, packet
     * or write is needed.
     */
    public PacketLocalAckRowTest() {
    }

    /**
     * <p>The event and its outcome are the head line, and the connection follows as a segment
     * rather than splitting the sentence in two.
     */
    @Test
    public void theOutcomeComesBeforeTheConnection() {
        String row = PacketLocal.ackStarvationRow(LABEL);
        String head = row.substring(0, row.indexOf('\n'));
        assertTrue(head, head.equals("No forward ACK progress -> "
                                     + "Send failed, the packet was never ACKed"));
        assertFalse("no connection in the sentence: " + head, head.contains("p2bimz5v"));
        assertTrue("the connection is still named: " + row, row.contains("* " + LABEL));
    }

    /**
     * <p>The live row - a 35-character label - fits the page once the label is a segment of
     * its own.
     */
    @Test
    public void theLiveRowFitsThePage() {
        String row = PacketLocal.ackStarvationRow(LABEL);
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
    }

    /**
     * <p>A short label stays on the head line - a row that needs two lines when one would do
     * spends a row of the log ring on nothing.
     */
    @Test
    public void aShortLabelStaysOnTheHeadLine() {
        String row = PacketLocal.ackStarvationRow("Connection [x] to [y]");
        assertFalse("wrapped for no reason: " + row, row.contains("\n"));
        assertTrue(row, row.endsWith(" * Connection [x] to [y]"));
    }

    /**
     * <p>The row says the packet was never acknowledged - the old wording was the same, and it
     * is the fact that distinguishes this from a write that failed outright, so it stays on the
     * head line where a reader sees it first.
     */
    @Test
    public void theRowSaysWhatWasNotAcknowledged() {
        String row = PacketLocal.ackStarvationRow(LABEL);
        assertTrue(row, row.contains("the packet was never ACKed"));
        assertFalse("an ellipsis: " + row, row.contains("..."));
    }
}

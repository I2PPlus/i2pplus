package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.i2cp.MessageStatusMessage;

/**
 * <p>The row every {@code messageStatus()} report writes.
 * <p>Hand-joined, the status words and the code sat inside the head's sentence and the message
 * ID and the connection always started a continuation line of their own - even a 21-character
 * soft-failure row cost two lines - and the 161-character best-effort row in a live log put its
 * reason in the middle of nothing. The packer puts the values where they fit and never spends a
 * line a row could have avoided.
 *
 * @since 0.9.72+
 */
public class PacketQueueStatusRowTest {

    /**
     * <p>A fixture group for the message-status rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public PacketQueueStatusRowTest() {}

    /**
     * <p>The connection label as {@link Connection#shortLabel()} writes it.
     */
    private static final String CON = "Connection [by7luzwh] to [qk3jkwuh]";

    /**
     * <p>A short status carries its finding, its meaning and the message ID on one line -
     * the old form spent a second line whatever the values held.
     */
    @Test
    public void aShortStatusFitsOnOneLine() {
        String row = PacketQueue.statusRow("Send accepted",
                                           MessageStatusMessage.STATUS_SEND_ACCEPTED,
                                           7L, null);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.startsWith("Send accepted -> "));
        assertTrue(row, row.contains(" * Status: " + MessageStatusMessage.STATUS_SEND_ACCEPTED));
        assertTrue(row, row.endsWith(" * MsgID: 7"));
    }

    /**
     * <p>A row that cannot fit the connection beside the finding moves it whole onto the
     * next line - it is never cut in the middle of a value, and the finding keeps its own
     * line.
     */
    @Test
    public void theConnectionMovesWholeToTheNextLine() {
        String row = PacketQueue.statusRow("Message status received",
                                           MessageStatusMessage.STATUS_SEND_ACCEPTED,
                                           7L, CON);
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertTrue(row, lines[0].endsWith(" * MsgID: 7"));
        assertEquals(row, "* " + CON, lines[1]);
    }

    /**
     * <p>The live fixture: a 161-character row whose status words are longer than the head's
     * sentence. The status words are a segment of their own, so the finding and the code stay
     * at the head of the row and no line runs past the page.
     */
    @Test
    public void theMeasuredLongRowKeepsItsReason() {
        String row = PacketQueue.statusRow("Hard failure while already connected",
                                           MessageStatusMessage.STATUS_SEND_FAILURE_ROUTER,
                                           11058L, CON);
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
        assertTrue(row, row.startsWith("Hard failure while already connected -> "));
        assertTrue(row, row.contains("The router is not ready or has shut down"));
        assertTrue(row, row.contains("MsgID: 11058"));
    }

    /**
     * <p>A status that arrived for a connection we no longer track names no connection, and
     * the row says so by carrying no empty segment.
     */
    @Test
    public void aStatusWithNoConnectionCarriesNoConnection() {
        String row = PacketQueue.statusRow("Status for a connection we no longer track",
                                           MessageStatusMessage.STATUS_SEND_SUCCESS_LOCAL,
                                           42L, null);
        assertFalse(row, row.contains(" * *"));
        assertFalse(row, row.endsWith("*"));
        assertTrue(row, row.contains("MsgID: 42"));
        for (String line : row.split("\n")) {
            assertTrue(line + " is " + line.length() + " cols", line.length() <= 100);
        }
    }

    /**
     * <p>A report whose head already names the status does not say it twice. The live
     * best-effort row ran its two head halves together as {@code "failedRetransmit
     * scheduled"} and then repeated the same phrase as the first segment; the outcome now
     * sits after the arrow and the status phrase appears once.
     */
    @Test
    public void theOutcomeReplacesTheStatusWords() {
        String row = PacketQueue.statusRow("Best-effort delivery failed",
                                           "Retransmit scheduled",
                                           MessageStatusMessage.STATUS_SEND_BEST_EFFORT_FAILURE,
                                           7L, null);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.startsWith("Best-effort delivery failed -> "));
        assertTrue(row, row.contains("Retransmit scheduled"));
        assertEquals(row, 1, row.split("Best-effort delivery", -1).length - 1);
        assertTrue(row, row.endsWith(" * MsgID: 7"));
    }
}

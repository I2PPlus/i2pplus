package net.i2p.client.streaming.impl;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import org.junit.Test;

/**
 * <p>The continuation line every {@code messageStatus()} row carries.
 *
 * <p>Written with {@code " on "} ahead of the connection pair, the tail read as
 * a broken segment - "MsgID: 11058 on From: [x] * To: [y]" - and pushed the
 * outcome of the row past the end of the line, where a 161-character best-effort
 * status in a live log put the reason in the middle of nothing.
 */
public class PacketQueueStatusTailTest {

    /**
     * <p>A mocked connection labelled the way {@link Connection#shortLabel()}
     * labels one.
     *
     * @param label the label to return, in the {@code From: [x] * To: [y]} form
     * @return a connection whose tail can be built without a session
     */
    private static Connection con(String label) {
        Connection con = mock(Connection.class);
        when(con.shortLabel()).thenReturn(label);
        return con;
    }

    /**
     * <p>The tail opens its own continuation line and carries the message ID and
     * the connection beside it.
     */
    @Test
    public void testTailOpensItsOwnLine() {
        String tail = PacketQueue.statusTail(11058L, con("From: [by7luzwh] * To: [qk3jkwuh]"));
        assertEquals("\n* MsgID: 11058 * From: [by7luzwh] * To: [qk3jkwuh]", tail);
    }

    /**
     * <p>Joined to a subject, the connection must not land on the subject's line:
     * the outcome the row reports stays there instead, and no " on " connector
     * survives the join.
     */
    @Test
    public void testSubjectLineKeepsTheOutcome() {
        String row = "Received Best Effort Failure status (3) -> Left to the retransmit timer" +
                     PacketQueue.statusTail(7L, con("From: [by7luzwh] * To: [qk3jkwuh]"));
        String first = row.substring(0, row.indexOf('\n'));
        assertTrue("the outcome is on the first line", first.endsWith("retransmit timer"));
        assertFalse("no connection on the first line", first.contains("From:"));
        assertFalse("no ' on ' connector", row.contains(" on From:"));
    }
}

package net.i2p.router.tunnel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The row for a RouterInfo store that arrived down a client tunnel.
 *
 * <p>The row a live router wrote spent two lines on it: an 82-character head, then one
 * MsgID on the line below, with the tunnel's own base32 destination - which for a client
 * tunnel is our destination - bracketed beside the nickname, and an arrow pointing at a
 * value. 13 rows in a 21-minute window.
 *
 * @since 0.9.72+
 */
public class DbStoreRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /** <p>Runs the cases; the row is a static taking its parts as arguments. */
    public DbStoreRowTest() {
    }

    /**
     * <p>The measured live row's content fits one line once the tunnel stops paying for a
     * base32 it does not need. The old row broke after its head whatever the segments
     * held, so a 19-character MsgID cost a whole line of its own.
     */
    @Test
    public void theMeasuredRowFitsOneLine() {
        String row = InboundMessageDistributor.dbStoreRow("ZzzOT", "4zPzb9", 1152546329);
        assertEquals("one rendered line: " + row, 1, row.split("\n").length);
        assertEquals("RouterInfo DbStoreMessage down a client tunnel * Tunnel: ZzzOT" +
                     " * Key: [4zPzb9] * MsgID: 1152546329", row);
    }

    /**
     * <p>The tunnel is named by its nickname under its own key. The old row put the
     * tunnel's base32 destination beside the nickname; for a client tunnel that is our own
     * destination, a permanent identifier in a log anyone with console access can read,
     * and the nickname already says which tunnel.
     */
    @Test
    public void theTunnelIsNamedNotIdentifiedByOurOwnDestination() {
        String row = InboundMessageDistributor.dbStoreRow("ZzzOT", "4zPzb9", 7);
        assertTrue("the tunnel carries a key: " + row, row.contains(" * Tunnel: ZzzOT"));
        assertFalse("no bare base32 destination: " + row, row.contains("[by7luzwh]"));
        assertFalse("no unkeyed nickname: " + row, row.contains(" tunnel ZzzOT"));
    }

    /**
     * <p>The stored key keeps the bracketed 6-character base64 form - the only form the
     * console's log linkifier parses for a router info, so an unbracketed or 8-character
     * hash is dead text in the log viewer.
     */
    @Test
    public void theKeyKeepsTheBracketedRouterInfoForm() {
        String row = InboundMessageDistributor.dbStoreRow("ZzzOT", "vzqqT5", 849515324);
        assertTrue("bracketed 6-char hash: " + row, row.contains(" * Key: [vzqqT5]"));
    }

    /**
     * <p>A long tunnel nickname pushes the row over the column, and the break falls
     * between segments - never inside the nickname, the hash or the message ID.
     */
    @Test
    public void aLongNicknameBreaksBetweenSegments() {
        String row = InboundMessageDistributor.dbStoreRow("Meepe I2P Services and Exit",
                                                          "tfpG1X", 1152546329);
        String[] lines = row.split("\n");
        assertTrue("expected a wrap: " + row, lines.length > 1);
        for (String line : lines) {
            assertTrue("line runs " + line.length() + " chars: " + line, line.length() <= MAX_LINE);
        }
        assertTrue("the nickname stays whole: " + row,
                   row.contains("Tunnel: Meepe I2P Services and Exit"));
        assertTrue("the ID stays whole: " + row, row.contains("MsgID: 1152546329"));
    }

    /**
     * <p>No rendered line runs past the log page, whatever the nickname's length.
     */
    @Test
    public void everyRenderedLineFitsTheColumn() {
        String[] rows = {InboundMessageDistributor.dbStoreRow("ZzzOT", "4zPzb9", 1),
                         InboundMessageDistributor.dbStoreRow("Meepe I2P Services and Exit",
                                                              "tfpG1X", 1152546329),
                         InboundMessageDistributor.dbStoreRow("A", "0", Long.MAX_VALUE)};
        for (String row : rows) {
            for (String line : row.split("\n")) {
                assertTrue("line runs " + line.length() + " chars: " + line,
                           line.length() <= MAX_LINE);
            }
        }
    }
}

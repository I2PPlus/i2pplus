package net.i2p.router.transport.udp;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * <p>The rows written when a second session replaces an existing peer. The first
 * form ran "Old = ..." and "old=..." with both peers on one line, against the
 * house rules on separators, key style and line length; the form after it spent
 * three rendered lines to carry what fits on two.
 */
public class UDPTransportLogFormatTest {

    /**
     * <p>Runs the cases. Every row under test is a static of {@link UDPTransport}, so
     * no transport, peer or router context is needed.
     */
    public UDPTransportLogFormatTest() {
    }

    /** <p>An IPv4 address and port, the narrowest address this site can name. */
    private static final String V4 = "192.0.2.1:5150";

    /** <p>An IPv6 address and port, the widest address a peer state can hold. */
    private static final String V6 = "[2001:db8:1:2:3:4:5:6]:5150";

    /**
     * <p>The row for a router-hash collision names the map, the finding and both
     * peers as flat segments, and holds it in two rendered lines even with one
     * peer on each address family.
     */
    @Test
    public void replacementRowNamesBothPeersInsideThePage() {
        String row = UDPTransport.alreadyConnectedLine("PBID", "[abc123]", V4,
                                                       "[def456]", V6);
        assertEquals(row, 2, row.split("\n").length);
        assertInsidePage(row);
        assertTrue(row, row.contains("Old router: [abc123]"));
        assertTrue(row, row.contains("Old address: " + V4));
        assertTrue(row, row.contains("New router: [def456]"));
        assertTrue(row, row.contains("New address: " + V6));
    }

    /** <p>The host-id collision reads the same way, only the tag differs. */
    @Test
    public void hostIdCollisionNamesTheMapThatCollided() {
        String row = UDPTransport.alreadyConnectedLine("PBRH", "[abc123]", V6,
                                                       "[def456]", V6);
        assertTrue("the tag must say which map held the peer: " + row,
                   row.contains("(PBRH)"));
        assertInsidePage(row);
    }

    /**
     * <p>Every rendered line of the row inside the log page.
     *
     * @param row the row to measure
     */
    private static void assertInsidePage(String row) {
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= 100);
        }
    }
}

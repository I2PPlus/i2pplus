package net.i2p.router.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The rows a destroyed SSU2 peer state writes for the packets that still arrive for it.
 * <p>The shortest-header row ran unthrottled at packet rate - a peer that has not noticed the
 * state is gone keeps sending until its own timeout - and all three wrote their values as
 * parentheticals glued onto the sentence, {@code (40 bytes) from 1.2.3.4:5678 (destroyed 5m ago)},
 * where the last of them is a value appended to a value and none of them says what it measures.
 *
 * @since 0.9.72+
 */
public class PeerStateDestroyedRowTest {

    /**
     * <p>A fixture group for the destroyed-peer packet rows; it holds no state.
     *
     * @since 0.9.72+
     */
    public PeerStateDestroyedRowTest() {}

    /**
     * <p>The size and the source each carry a key, and the row fits the log page on one line for
     * an IPv4 source.
     */
    @Test
    public void theShortPacketRowPutsEachValueUnderAKey() {
        String row = PeerStateDestroyed.shortPacketRow(40, "1.2.3.4:5678");
        assertEquals("Packet too short -> Ignored on a destroyed peer" +
                     " * Address: 1.2.3.4:5678 * Size: 40 bytes", row);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.length() <= 100);
    }

    /**
     * <p>No row is built out of parentheticals. The old form read as one value running into the
     * next, and the log page shows brackets only for hashes.
     */
    @Test
    public void noRowIsBuiltOutOfParentheticals() {
        assertFalse(PeerStateDestroyed.shortPacketRow(40, "1.2.3.4:5678").contains("("));
        assertFalse(PeerStateDestroyed.notDataRow(40, "1.2.3.4:5678", "Data").contains("("));
        String row = PeerStateDestroyed.wrongConnIdRow(40, "1.2.3.4:5678", "5m",
                                                       new SSU2Header.Header(SSU2Util.SHORT_HEADER_SIZE));
        assertFalse(row, row.contains("(destroyed"));
    }

    /**
     * <p>The age of the destroyed state is a measurement of its own, under its own key, not a
     * suffix on the address.
     */
    @Test
    public void theConnectionIdRowKeepsAddressAndAgeApart() {
        String row = PeerStateDestroyed.wrongConnIdRow(40, "1.2.3.4:5678", "5m",
                                                       new SSU2Header.Header(SSU2Util.SHORT_HEADER_SIZE));
        String[] lines = row.split("\n");
        assertTrue(row, lines[0].contains("Address: 1.2.3.4:5678"));
        assertTrue(row, lines[1].contains("Size: 40 bytes"));
        assertTrue(row, lines[1].contains("Destroyed: 5m ago"));
        assertTrue(row, row.contains("Packet header: Short header"));
        for (String line : lines) {
            assertTrue(line + " is " + line.length() + " chars", line.length() <= 100);
        }
    }

    /**
     * <p>The not-a-data-packet row names the type it actually saw, which is the whole point of
     * the row, and stays inside the page.
     */
    @Test
    public void theNotDataRowNamesTheTypeItSaw() {
        String row = PeerStateDestroyed.notDataRow(40, "1.2.3.4:5678", "Session established");
        String[] lines = row.split("\n");
        assertEquals(row, 2, lines.length);
        assertTrue(row, lines[0].contains("-> Ignored on a destroyed peer"));
        assertTrue(row, lines[1].contains("Type: Session established"));
        for (String line : lines) {
            assertTrue(line + " is " + line.length() + " chars", line.length() <= 100);
        }
    }
}

package net.i2p.router.networkdb.kademlia;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <p>The row for a RouterInfo a floodfill refused because an address in it is on the
 * blocklist.
 * <p>A live router wrote 27 of these in 24 minutes as {@code Blocklisting new peer
 * [vvnfV7]} - a peer hash and nothing else. It did not name the address that matched,
 * which is the entry in the blocklist file an operator would open, and it did not say
 * what the router did with the store, which is to refuse it and flood nothing. The
 * DEBUG form appended the whole RouterInfo, putting the row's own subject twenty lines
 * above the rest of it.
 *
 * @since 0.9.72+
 */
public class BlocklistedPeerRowTest {

    /** <p>A peer, in the form a row carries a router. */
    private static final String PEER = "[vvnfV7]";

    /** <p>An address in the documentation range, as the blocklist holds it. */
    private static final String ADDRESS = "192.0.2.7";

    /**
     * <p>Runs the cases. The row builder is a static taking the values as arguments, so
     * no floodfill, NetDb or context is needed.
     */
    public BlocklistedPeerRowTest() {
    }

    /**
     * <p>A first RouterInfo: the peer rides the subject and the address that matched rides
     * the finding, so the whole row is one line. There is no old address set to count, so
     * no count segment.
     */
    @Test
    public void aNewPeerNamesTheAddressThatMatched() {
        String row = HandleFloodfillDatabaseStoreMessageJob.blocklistedPeerRow(
                true, PEER, ADDRESS, -1, -1);
        assertEquals("Refusing a new peer's RouterInfo " + PEER + " -> " + ADDRESS +
                     " is blocklisted", row);
    }

    /**
     * <p>A peer that moved: the finding is that the new address is the blocklisted one,
     * and both address sets are counted, in segments rather than the comma-separated
     * {@code 3 new, 4 old} the old row used.
     */
    @Test
    public void aChangedPeerCountsBothAddressSets() {
        String row = HandleFloodfillDatabaseStoreMessageJob.blocklistedPeerRow(
                false, PEER, ADDRESS, 3, 4);
        assertTrue(row, row.startsWith("Refusing a peer that changed address " + PEER +
                                       " -> " + ADDRESS + " is blocklisted"));
        assertTrue(row, row.contains("New addresses: 3"));
        assertTrue(row, row.contains("Previous addresses: 4"));
        assertFalse("no comma-joined counts: " + row, row.contains("3 new"));
    }

    /**
     * <p>When the matching address is not known the row still stands on its own - no
     * empty segment, no dangling separator.
     */
    @Test
    public void anUnknownAddressLeavesNoHole() {
        String row = HandleFloodfillDatabaseStoreMessageJob.blocklistedPeerRow(
                true, PEER, null, -1, -1);
        assertEquals("Refusing a new peer's RouterInfo " + PEER +
                     " -> An address is on the blocklist", row);
        assertFalse("no empty address segment: " + row, row.contains("Address:"));
    }

    /**
     * <p>The measured row - a peer hash and an IPv4 address - is one rendered line. The
     * labelled form spent 91 characters across two lines of the log page, the second one
     * holding the address alone.
     */
    @Test
    public void theMeasuredRowIsOneLine() {
        String row = HandleFloodfillDatabaseStoreMessageJob.blocklistedPeerRow(
                true, PEER, "47.164.9.104", -1, -1);
        assertEquals("Refusing a new peer's RouterInfo " + PEER +
                     " -> 47.164.9.104 is blocklisted", row);
        assertEquals(row, 1, row.split("\n").length);
    }

    /**
     * <p>A full-form IPv6 is 39 characters and does not fit beside the finding inside the
     * page, so the address moves down as a segment of its own and the finding says what
     * the line under it holds. The head never runs past the page carrying the value the
     * row exists to name, and no rendered line passes the log page.
     */
    @Test
    public void aLongAddressMovesDownRatherThanRunOver() {
        String v6 = "2001:0db8:85a3:0000:0000:8a2e:0370:7334";
        String row = HandleFloodfillDatabaseStoreMessageJob.blocklistedPeerRow(
                false, PEER, v6, 12, 14);
        String[] lines = row.split("\n");
        assertEquals("the address moves to its own line: " + row, 2, lines.length);
        assertEquals(lines[0], "Refusing a peer that changed address " + PEER +
                               " -> Address is on the blocklist");
        for (String line : lines) {
            assertTrue(line.length() + " chars: " + line, line.length() <= 100);
        }
        for (int i = 1; i < lines.length; i++) {
            assertTrue("a continuation is a key: value segment: " + lines[i],
                       lines[i].startsWith("* ") && lines[i].contains(": "));
        }
        assertTrue("the address survives the break: " + row, row.contains("Address: " + v6));
        assertTrue("the counts survive the break: " + row, row.contains("Previous addresses: 14"));
    }
}

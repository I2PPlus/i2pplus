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
     * <p>A first RouterInfo: the row says what was refused and why, then names the peer
     * and the address that matched. There is no old address set to count, so no count
     * segment.
     */
    @Test
    public void aNewPeerNamesTheAddressThatMatched() {
        String row = HandleFloodfillDatabaseStoreMessageJob.blocklistedPeerRow(
                true, PEER, ADDRESS, -1, -1);
        assertTrue(row, row.startsWith("Refusing a new peer's RouterInfo -> " +
                                      "Its address is on the blocklist"));
        assertTrue(row, row.contains("Router: " + PEER));
        assertTrue(row, row.contains("Address: " + ADDRESS));
        assertFalse("a first RouterInfo has no previous addresses: " + row,
                    row.contains("Previous addresses:"));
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
        assertTrue(row, row.startsWith("Refusing a peer that changed address -> " +
                                      "Its address is on the blocklist"));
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
        assertFalse("no empty address segment: " + row, row.contains("Address:"));
        assertTrue(row, row.contains("Router: " + PEER));
        assertFalse("no trailing separator: " + row, row.endsWith("*"));
    }

    /**
     * <p>The measured row - a peer hash and an IPv4 address - rides the peer on the
     * finding's line and puts the address on the continuation under it. The old row had
     * the whole line left after the peer hash and used none of it.
     */
    @Test
    public void theValuesShareOneContinuationLine() {
        String row = HandleFloodfillDatabaseStoreMessageJob.blocklistedPeerRow(
                true, PEER, ADDRESS, -1, -1);
        String[] lines = row.split("\n");
        assertEquals("the finding, then the values: " + row, 2, lines.length);
        assertTrue("the peer rides on the finding: " + lines[0],
                   lines[0].contains("Router: " + PEER));
        assertTrue("the address is the segment a reader acts on: " + lines[1],
                   lines[1].contains("Address: " + ADDRESS));
    }

    /**
     * <p>Whatever the address and the counts, no rendered line passes the log page, and
     * the values break between segments, never inside one.
     */
    @Test
    public void everyLineFitsThePage() {
        String row = HandleFloodfillDatabaseStoreMessageJob.blocklistedPeerRow(
                false, PEER, "2001:0db8:85a3:0000:0000:8a2e:0370:7334", 12, 14);
        String[] lines = row.split("\n");
        assertTrue("the values move down: " + row, lines.length > 1);
        for (String line : lines) {
            assertTrue(line.length() + " chars: " + line, line.length() <= 100);
        }
        for (int i = 1; i < lines.length; i++) {
            assertTrue("a continuation is a key: value segment: " + lines[i],
                       lines[i].startsWith("* ") && lines[i].contains(": "));
        }
        assertTrue("the counts survive the break: " + row, row.contains("Previous addresses: 14"));
    }
}

package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>Pins how {@link FloodfillPeerSelector} heads the debug row for one closest-peer
 * search.
 *
 * <p>The old row put both counts inside the sentence - "Searching for N peers close to
 * [hash]" then a label line for the examined count - so the head broke after the hash
 * whatever followed, and the reader spent a line on a bare label. The counts are
 * segments now, so the hash tag the console log viewer resolves stays on the finding's
 * own line and the numbers sit beside it.
 *
 * @since 0.9.72+
 */
public class FloodfillNearestSearchRowTest {

    /**
     * <p>Runs the cases. The row helper is static and takes the key and the two counts
     * directly, so no kademlia table, peer selector or router context is needed.
     */
    public FloodfillNearestSearchRowTest() {
    }

    /** <p>A routing key with predictable bytes. */
    private static final Hash KEY = keyHash();

    /** <p>A routing key with fixed bytes. */
    private static Hash keyHash() {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {data[i] = (byte) (i * 7);}
        return new Hash(data);
    }

    /**
     * <p>The key is named by the eight base32 characters in brackets - the form the
     * console log viewer resolves as a lease set - and it is the only bracketed value.
     */
    @Test
    public void theKeyIsBracketedAndAlone() {
        String row = FloodfillPeerSelector.nearestSearchRow(KEY, 16, 128);
        assertTrue(row, row.contains("close to [" + KEY.toShortBase64() + ']'));
        assertEquals("one opening bracket", 1, row.chars().filter(c -> c == '[').count());
        assertEquals("one closing bracket", 1, row.chars().filter(c -> c == ']').count());
    }

    /**
     * <p>Both counts are named and neither is a bare number: what was asked for, and how
     * many routing-table hashes were looked at.
     */
    @Test
    public void bothCountsAreNamed() {
        String row = FloodfillPeerSelector.nearestSearchRow(KEY, 16, 128);
        assertTrue(row, row.startsWith("Searching for peers close to "));
        assertTrue(row, row.contains(" * Requested: 16"));
        assertTrue(row, row.contains(" * Examined: 128 hashes"));
        assertFalse("no key=value pairs: " + row, row.matches("(?s).*\\w+=\\w.*"));
    }

    /**
     * <p>The head is one line - the counts fit beside the key and do not earn a
     * continuation of their own, which is what the old shape spent a line on.
     */
    @Test
    public void theHeadIsOneLine() {
        String row = FloodfillPeerSelector.nearestSearchRow(KEY, 16, 128);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row, row.length() <= 100);
    }

    /**
     * <p>The head stays inside the page with the widest counts the selector can produce,
     * since the peer sub-lists hang off it as their own label lines.
     */
    @Test
    public void theHeadKeepsThePageAtTheWidestCounts() {
        String row = FloodfillPeerSelector.nearestSearchRow(KEY, 999, 999_999);
        assertEquals(row, 1, row.split("\n").length);
        assertTrue(row + " (" + row.length() + ')', row.length() <= 100);
    }
}

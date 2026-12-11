package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>The words StoreJob writes when a DbStore found no tunnel to go out on.
 *
 * <p>A deferred store is retried a second later, so the row is read many times per
 * minute by someone trying to find out which pool drained. What the row has to
 * carry, then, is the pool, the direction, and whether that pool is empty and
 * rebuilding or empty and not. These cases pin all three, and pin the shape of the
 * entry while they are at it.
 */
public class StoreJobNoTunnelTest {

    /**
     * <p>Test case for the two pure helpers that build a store failure entry. Nothing
     * is held, so each case calls a static helper directly.
     */
    public StoreJobNoTunnelTest() {
    }

    /**
     * <p>A client pool names itself and the direction that came back empty, and its
     * counts say whether it is rebuilding.
     */
    @Test
    public void testClientPoolNamesItselfAndItsCounts() {
        Hash to = hash("peer");
        String cause = StoreJob.noTunnelCause(false, "Client pool ZzzOT", hash("client"), true);
        assertEquals("Client pool ZzzOT has no outbound tunnels", cause);
        String line = StoreJob.noTunnelLine("a LeaseSet", true, to, cause, 0, 0, 2, 4);
        String expected = "DbStore of a LeaseSet deferred -> " +
                          "Client pool ZzzOT has no outbound tunnels" +
                          "\n* Peer: [" + to.toShortBase64() + "]" +
                          " * Tunnels: 0 of 4 * Testing: 0 * Building: 2";
        assertEquals(expected, line);
    }

    /**
     * <p>The inbound direction is reported as inbound, not folded into one wording
     * that leaves the reader to guess which leg was missing.
     */
    @Test
    public void testInboundDirectionIsNamed() {
        assertEquals("Client pool ZzzOT has no inbound tunnels",
                     StoreJob.noTunnelCause(true, "Client pool ZzzOT", hash("client"), true));
    }

    /**
     * <p>A destination with no pool at all is a different finding from a pool with no
     * tunnels in it, and it is named by the destination, because there is no pool
     * to name.
     */
    @Test
    public void testMissingPoolNamesTheDestination() {
        Hash client = hash("client");
        String cause = StoreJob.noTunnelCause(false, null, client, false);
        assertEquals("No outbound pool for [" + client.toShortBase32() + "]", cause);
        // No pool, so there are no counts to print, and the entry says so by not
        // printing a pool that is not there.
        String line = StoreJob.noTunnelLine("a LeaseSet", true, hash("peer"), cause, -1, 0, 0, 0);
        assertFalse(line, line.contains("Tunnels:"));
        assertTrue(line, line.endsWith("]"));
    }

    /**
     * <p>The exploratory pool already carries the direction in its own name, so the
     * direction is not repeated after it, and there is only one such pool.
     */
    @Test
    public void testExploratoryPoolDoesNotRepeatTheDirection() {
        assertEquals("Outbound exploratory pool has no tunnels",
                     StoreJob.noTunnelCause(false, "Outbound exploratory pool", null, true));
        assertEquals("Inbound exploratory pool has no tunnels",
                     StoreJob.noTunnelCause(true, "Inbound exploratory pool", null, true));
    }

    /**
     * <p>A store that is tried again later and a store that is over are different
     * findings, and the entry says which one happened.
     */
    @Test
    public void testDeferredAndFailedAreToldApart() {
        Hash to = hash("peer");
        String cause = StoreJob.noTunnelCause(false, "Client pool ZzzOT", hash("client"), true);
        assertTrue(StoreJob.noTunnelLine("a RouterInfo", true, to, cause, 0, 0, 0, 4)
                   .startsWith("DbStore of a RouterInfo deferred -> "));
        assertTrue(StoreJob.noTunnelLine("a RouterInfo", false, to, cause, 0, 0, 0, 4)
                   .startsWith("DbStore of a RouterInfo failed -> "));
    }

    /**
     * <p>The shape of the entry: the arrow sits between the finding and its cause,
     * the peer is a bracketed six-character router hash, every value carries its
     * key, and no rendered line runs past the house limit.
     */
    @Test
    public void testEntryShape() {
        Hash to = hash("peer");
        Hash client = hash("client");
        String cause = StoreJob.noTunnelCause(false, "Client pool ZzzOT", client, true);
        String line = StoreJob.noTunnelLine("a LeaseSet", true, to, cause, 12, 3, 4, 16);
        String[] lines = line.split("\n");
        assertEquals(2, lines.length);
        for (String s : lines) {
            assertTrue(s + " is " + s.length() + " chars", s.length() <= 100);
            assertFalse(s, s.contains("->->"));
            // one arrow, and it points at words on its own line
            int arrow = s.indexOf(" -> ");
            assertTrue(s, arrow < 0 || arrow < s.length() - 4);
        }
        assertTrue(lines[0], lines[0].contains(" -> Client pool ZzzOT has no outbound tunnels"));
        // the peer hash is the short base64 form, bracketed, so the console links it
        assertTrue(lines[1], lines[1].contains("[" + to.toShortBase64() + "]"));
        assertEquals(6, to.toShortBase64().length());
        // and the counts are named, not bare
        assertTrue(lines[1], lines[1].contains("Tunnels: 12 of 16"));
        assertTrue(lines[1], lines[1].contains("Testing: 3"));
        assertTrue(lines[1], lines[1].contains("Building: 4"));
    }

    /**
     * <p>A hash the netdb does not hold, padded to length so no context is needed to
     * make one.
     *
     * @param tag distinct bytes per caller
     * @return a hash with that tag in it
     */
    private static Hash hash(String tag) {
        byte[] d = new byte[Hash.HASH_LENGTH];
        byte[] t = tag.getBytes();
        System.arraycopy(t, 0, d, 0, Math.min(t.length, d.length));
        Hash h = new Hash();
        h.setData(d);
        return h;
    }
}

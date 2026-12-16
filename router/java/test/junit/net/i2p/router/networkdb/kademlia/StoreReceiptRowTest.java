package net.i2p.router.networkdb.kademlia;

import static net.i2p.router.networkdb.kademlia.HandleFloodfillDatabaseStoreMessageJob.leaseSetStoreRow;
import static net.i2p.router.networkdb.kademlia.HandleFloodfillDatabaseStoreMessageJob.routerInfoStoreRow;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.regex.Pattern;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterInfo;
import org.junit.Test;

/**
 * <p>What the row says when a store message arrives, before it is validated or stored.
 * <p>The RouterInfo row used to open with {@code [MainNetDb]}, which the console linkifier
 * parses as a router hash and renders as a dead link, wrap the publish time onto a
 * continuation line, print that time as a wall-clock value, and append "reply req." or
 * "unsolicited" as a bare suffix. It named the sender's capability string and left out the
 * one thing worth knowing - whether the store was pushed at us by a flood or published to
 * us directly. Measured live on 2026-12-16: 11,919 of these rows in an 8.6-minute ring,
 * 34.2% of the log, the largest family in the file, and the LeaseSet row beside it read
 * "Handling a NetDbStore of a LeaseSet" at full 60-character base32.
 * <p>Both rows now share one shape, and the verb pairs with the facade's refusal row: this
 * one says we are storing it, that one says why we are not.
 *
 * @since 0.9.72+
 */
public class StoreReceiptRowTest {

    /** <p>A wall-clock year, the form the row used to print and must not print again. */
    private static final Pattern YEAR = Pattern.compile("\\b(19|20)\\d{2}\\b");

    /** <p>Builds the rows; they hold no state. */
    public StoreReceiptRowTest() {}

    /**
     * <p>The receipt row and the refusal row are one pair. A reader who sees
     * {@code Storing a RouterInfo [x]} and, a line later, {@code Not storing duplicate
     * RouterInfo [x]} is watching one decision from both ends; "Handling a NetDbStore of"
     * gave them nothing to pair against.
     */
    @Test
    public void theReceiptRowAndTheRefusalRowShareAVerb() {
        long now = 1_700_000_000_000L;
        long published = now - 60 * 1000L;
        String receipt = routerInfoStoreRow("MainNetDb", key(1), key(2), false, published, now);
        assertTrue(receipt, receipt.contains(" -> Storing a RouterInfo ["));
        String refusal = refusal(key(1), key(2), now);
        assertTrue(refusal, refusal.startsWith("Not storing duplicate RouterInfo ["));
        String leaseSet = leaseSetStoreRow("MainNetDb", key(1), key(2), false, published, now);
        assertTrue(leaseSet, leaseSet.contains(" -> Storing a LeaseSet ["));
    }

    /**
     * <p>The edge the store arrived on is the finding: a router or client publishing its
     * own entry asks for an ack, a flood carries no reply token at all, and the old row
     * buried that in a " reply req." suffix printed for one case and never for the other.
     */
    @Test
    public void theRowNamesTheEdgeItArrivedOn() {
        long now = 1_700_000_000_000L;
        long published = now - 10 * 60 * 1000L;
        String direct = routerInfoStoreRow("MainNetDb", key(1), key(2), true, published, now);
        String flooded = routerInfoStoreRow("MainNetDb", key(1), key(2), false, published, now);
        assertTrue(direct, direct.endsWith(" * Client publish"));
        assertTrue(flooded, flooded.endsWith(" * Flooded to us"));
    }

    /**
     * <p>One row, one line, inside the length limit, for both entry types and every way of
     * naming the sender. The old RouterInfo row spent two lines on every store, and at
     * 11,919 stores in 8.6 minutes that was a third of the log on its own.
     */
    @Test
    public void theRowIsOneLineAndFits() {
        long now = 1_700_000_000_000L;
        long published = now - 13 * 60 * 1000L;
        for (boolean direct : new boolean[] {true, false}) {
            for (Hash from : new Hash[] {key(2), key(1), null}) {
                for (String row : new String[] {
                        routerInfoStoreRow("MainNetDb", key(1), from, direct, published, now),
                        leaseSetStoreRow("MainNetDb", key(1), from, direct, published, now)}) {
                    assertFalse(row, row.contains("\n"));
                    assertTrue("[" + row + "]", row.length() <= 100);
                }
            }
        }
    }

    /**
     * <p>The NetDb that received the store leads the row as a word. Brackets are reserved
     * for hashes, so {@code [MainNetDb]} read as a broken link and hid the hash that
     * belongs in that position.
     */
    @Test
    public void theNetDbLeadsTheRowWithoutBrackets() {
        long now = 1_700_000_000_000L;
        String row = routerInfoStoreRow("ClientNetDb", key(1), key(2), false, now - 60 * 1000L,
                                            now);
        assertTrue(row, row.startsWith("ClientNetDb -> Storing a RouterInfo ["));
        assertFalse(row, row.contains("[MainNetDb]"));
        assertFalse(row, row.contains("[ClientNetDb]"));
    }

    /**
     * <p>The publish date is an age. A wall-clock time makes the reader subtract the row's
     * own timestamp to learn whether the entry was published a generation ago or an hour
     * ago, which is the whole question the row is answering.
     */
    @Test
    public void thePublishDateIsAnAgeNotAWallClockTime() {
        long now = 1_700_000_000_000L;
        String row = routerInfoStoreRow("MainNetDb", key(1), key(2), false, now - 13 * 60 * 1000L,
                                            now);
        assertTrue(row, row.contains(" * Published: 13m ago * "));
        assertFalse(row, YEAR.matcher(row).find());
        assertFalse(row, row.contains(String.valueOf(now)));
    }

    /**
     * <p>An entry with no publish date says so. A v1 lease set carries no publish date of
     * its own, and printing 0 as an age would read as an entry from 1970.
     */
    @Test
    public void anUnsetPublishDateIsNamedUnset() {
        long now = 1_700_000_000_000L;
        String row = leaseSetStoreRow("MainNetDb", key(1), key(2), false, 0, now);
        assertTrue(row, row.contains(" * Published: unset * "));
    }

    /**
     * <p>The sender is named when it is known: the router the entry names, in words, since
     * printing one hash twice reads as two routers, and any other router as a six-character
     * bracketed base64 hash, the form the console linkifier parses. A tunnel-delivered or
     * flooded store carries no router at all, and the segment is dropped rather than
     * naming a router no one answers to.
     */
    @Test
    public void theSenderIsNamedInWordsOrAsABracketedRouterHash() {
        long now = 1_700_000_000_000L;
        long published = now - 60 * 1000L;
        Hash router = key(1);
        String self = routerInfoStoreRow("MainNetDb", router, router, false, published, now);
        assertTrue(self, self.contains(" * From that router * "));
        String hash = router.toShortBase64();
        assertEquals(6, hash.length());
        assertFalse(self, self.contains("[" + hash + "] ["));

        String other = routerInfoStoreRow("MainNetDb", router, key(9), false, published, now);
        assertTrue(other, other.contains(" * From [" + key(9).toShortBase64() + "] * "));

        String unknown = routerInfoStoreRow("MainNetDb", router, null, false, published, now);
        assertFalse(unknown, unknown.contains("From "));
        assertTrue(unknown, unknown.contains("] * Published: "));
    }

    /**
     * <p>A destination is named as eight base32 characters and a router as six base64
     * ones, the two forms the console linkifier tells apart. The old LeaseSet row printed
     * the destination at full 60-character base32, which pushed the row past any limit.
     */
    @Test
    public void eachEntryTypeIsNamedInTheFormTheConsoleLinks() {
        long now = 1_700_000_000_000L;
        long published = now - 60 * 1000L;
        String leaseSet = leaseSetStoreRow("MainNetDb", key(1), key(2), false, published, now);
        assertTrue(leaseSet, leaseSet.matches(".* \\[[a-z2-7]{8}] \\* From .*"));
        String routerInfo = routerInfoStoreRow("MainNetDb", key(1), key(2), false, published, now);
        assertTrue(routerInfo, routerInfo.matches(".* \\[[^]]{6}] \\* From .*"));
    }

    /**
     * <p>Both entry types get the same segments in the same order, so one grep and one
     * reading rule covers both. Only the entry type and the hash form differ.
     */
    @Test
    public void bothEntryTypesGetTheSameShape() {
        long now = 1_700_000_000_000L;
        long published = now - 5 * 60 * 1000L;
        String routerInfo = routerInfoStoreRow("MainNetDb", key(1), key(2), false, published, now);
        String leaseSet = leaseSetStoreRow("MainNetDb", key(1), key(2), false, published, now);
        for (String segment : new String[] {"MainNetDb -> Storing a ", " * From [",
                                            " * Published: 5m ago", " * Flooded to us"}) {
            assertTrue(routerInfo, routerInfo.contains(segment));
            assertTrue(leaseSet, leaseSet.contains(segment));
        }
    }

    /**
     * <p>The receipt row and the refusal row name the same sender the same way, so a reader
     * who greps one finding finds the other, and both drop the segment when there is no
     * sender to name. Both go through
     * {@link HandleFloodfillDatabaseStoreMessageJob#senderLabel}.
     */
    @Test
    public void theStoreRowAndTheRefusalRowNameTheSenderAlike() {
        long now = 1_700_000_000_000L;
        for (Hash from : new Hash[] {key(1), key(2), null}) {
            String store = routerInfoStoreRow("MainNetDb", key(1), from, false, now, now);
            String refusal = refusal(key(1), from, now);
            String label = sender(key(1), from);
            if (label == null) {
                assertFalse(store, store.contains("From "));
                assertFalse(refusal, refusal.contains("Sent by"));
            } else {
                assertTrue(store, store.contains(" * From " + label + " * "));
                assertTrue(refusal, refusal.endsWith(" * Sent by " + label));
            }
        }
    }

    /**
     * <p>How the store job names the deliverer, the label it hands to the store call so
     * the refusal row can carry it.
     *
     * @param key the entry the store names
     * @param from the router that sent it, or null
     * @return the label {@link HandleFloodfillDatabaseStoreMessageJob#senderLabel} builds
     */
    private static String sender(Hash key, Hash from) {
        return HandleFloodfillDatabaseStoreMessageJob.senderLabel(key, from);
    }

    /**
     * <p>The refusal row for a router we already hold, with the sender named by the store
     * job - the row the receipt row above pairs with.
     *
     * @param key the router the store names
     * @param from the router that sent it, or null
     * @param now the current time, in ms since the epoch
     * @return the row {@link KademliaNetworkDatabaseFacade#duplicateRouterInfoRow} builds
     */
    private static String refusal(Hash key, Hash from, long now) {
        return KademliaNetworkDatabaseFacade.duplicateRouterInfoRow(key, ri(now), ri(now), now,
                                                                   sender(key, from));
    }

    /** <p>A RouterInfo published at {@code published}. */
    private static RouterInfo ri(long published) {
        RouterInfo ri = new RouterInfo();
        ri.setPublished(published);
        return ri;
    }

    /**
     * <p>A distinct 32-byte hash, filled from {@code b}, so each argument is a different
     * router or destination.
     *
     * @param b the byte every position of the hash is filled with
     * @return a Hash no other call with a different {@code b} returns
     */
    private static Hash key(int b) {
        byte[] bytes = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i + b);
        }
        return new Hash(bytes);
    }
}

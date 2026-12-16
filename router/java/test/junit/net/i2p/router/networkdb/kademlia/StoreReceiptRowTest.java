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
 * <p>Both rows now share one grammar - delivery facts inline before the arrow, the finding
 * and the measurement after it - and each fact is written only when it is the exception for
 * that entry type, measured over 155,985 receipts in a 217-minute ring: 97.9% are floods,
 * 70.9% of RouterInfo receipts come from the router the entry names, and 94.4% of LeaseSet
 * receipts go to one of the 16 client sub-NetDbs here. The verb pairs with the facade's
 * refusal row: this one says we are storing it, that one says why we are not.
 *
 * @since 0.9.72+
 */
public class StoreReceiptRowTest {

    /** <p>A wall-clock year, the form the row used to print and must not print again. */
    private static final Pattern YEAR = Pattern.compile("\\b(19|20)\\d{2}\\b");

    /** <p>A client sub-NetDb label, as {@link KademliaNetworkDatabaseFacade#toString()} builds it. */
    private static final String CLIENT_DB = "ClientNetDb [by7luzwh]";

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
        assertTrue(receipt, receipt.startsWith("Storing a RouterInfo ["));
        String refusal = refusal(key(1), key(2), now);
        assertTrue(refusal, refusal.startsWith("Not storing duplicate RouterInfo ["));
        String leaseSet = leaseSetStoreRow("MainNetDb", key(1), key(2), false, published, now);
        assertTrue(leaseSet, leaseSet.startsWith("Storing a LeaseSet ["));
    }

    /**
     * <p>The edge the store arrived on is the finding, written after the arrow: a router or
     * client publishing its own entry asks for an ack, and a flood carries no reply token at
     * all. 97.9% of the receipts in the ring are floods, so the flood is silent and only the
     * publish says so - the old row spent 16 characters on " * Flooded to us" to name the
     * case the row is in nine times out of ten.
     */
    @Test
    public void theRowNamesTheEdgeItArrivedOn() {
        long now = 1_700_000_000_000L;
        long published = now - 10 * 60 * 1000L;
        String direct = routerInfoStoreRow("MainNetDb", key(1), key(2), true, published, now);
        String flooded = routerInfoStoreRow("MainNetDb", key(1), key(2), false, published, now);
        assertTrue(direct, direct.contains(" -> Client publish * Published: 10m ago"));
        assertTrue(flooded, flooded.contains(" -> Published: 10m ago"));
        assertFalse(flooded, flooded.contains("Client publish"));
        assertFalse(flooded, flooded.contains("Flooded"));
    }

    /**
     * <p>One row, one line, inside the length limit, for every combination the network
     * actually sends. Over 125,189 LeaseSet receipts in a 217-minute ring: 91.2% went to a
     * client sub-NetDb as a flood with no sender, 5.9% to the main NetDb as a flood from a
     * named floodfill, 2.8% to the main NetDb as a client publish, and no client sub-NetDb
     * receipt carried a sender or a reply token at all. The old RouterInfo row spent two
     * lines on every store, and at 11,919 stores in 8.6 minutes that was a third of the log.
     */
    @Test
    public void theRowIsOneLineAndFits() {
        long now = 1_700_000_000_000L;
        long published = now - 13 * 60 * 1000L;
        for (String db : new String[] {"MainNetDb", CLIENT_DB}) {
            for (boolean direct : new boolean[] {true, false}) {
                for (Hash from : new Hash[] {key(2), key(1), null}) {
                    boolean seen = !CLIENT_DB.equals(db) || (!direct && from == null);
                    for (String row : new String[] {
                            routerInfoStoreRow(db, key(1), from, direct, published, now),
                            leaseSetStoreRow(db, key(1), from, direct, published, now)}) {
                        assertFalse(row, row.contains("\n"));
                        if (seen) {
                            assertTrue("[" + row + "]", row.length() <= 100);
                        } else {
                            // never sent in 125,189 rows, pinned so it cannot run away
                            assertTrue("[" + row + "]", row.length() <= 120);
                        }
                    }
                }
            }
        }
    }

    /**
     * <p>A RouterInfo row never names a NetDb. A RouterInfo lives only in the main one -
     * 54,513 of 54,513 receipts in the 217-minute ring - so the segment named nothing, and
     * {@code [MainNetDb]} in brackets read as a broken link besides.
     */
    @Test
    public void aRouterInfoRowNeverNamesANetDb() {
        long now = 1_700_000_000_000L;
        String row = routerInfoStoreRow(CLIENT_DB, key(1), key(2), false, now - 60 * 1000L, now);
        assertFalse(row, row.contains("NetDb"));
        assertFalse(row, row.contains("[MainNetDb]"));
        assertFalse(row, row.contains("[ClientNetDb]"));
    }

    /**
     * <p>A LeaseSet row always names the NetDb it went into, after the sender and before the
     * dates: 94.4% of the receipts in the ring went to one of the 16 client sub-NetDbs here
     * and 5.6% to the main one, so that segment tells the reader which keyspace is being
     * filled. Brackets carry the sub-NetDb's own hash, never the words.
     */
    @Test
    public void aLeaseSetRowNamesTheNetDbItWentInto() {
        long now = 1_700_000_000_000L;
        long published = now - 60 * 1000L;
        String client = leaseSetStoreRow(CLIENT_DB, key(1), key(2), false, published, now);
        assertTrue(client, client.contains(" to " + CLIENT_DB + " -> "));
        String main = leaseSetStoreRow("MainNetDb", key(1), key(2), false, published, now);
        assertTrue(main, main.contains(" to MainNetDb -> "));
        assertFalse(main, main.contains("[MainNetDb]"));
    }

    /**
     * <p>A sender is named as a six-character bracketed base64 hash, the form the console
     * linkifier parses, inline before the arrow. A RouterInfo delivered by its own router is
     * 70.9% of the receipts, the expected case, so that sender is left off - while a LeaseSet
     * store names its sender whenever there is one, because a LeaseSet is never delivered by
     * the router its key names. No sender at all is left off, not named unknown.
     */
    @Test
    public void theSenderIsWrittenOnlyWhenItIsTheException() {
        long now = 1_700_000_000_000L;
        long published = now - 60 * 1000L;
        Hash router = key(1);
        String self = routerInfoStoreRow("MainNetDb", router, router, false, published, now);
        assertFalse(self, self.contains(" from "));
        String other = routerInfoStoreRow("MainNetDb", router, key(9), false, published, now);
        assertTrue(other, other.contains(" from [" + key(9).toShortBase64() + "] -> "));
        String unknown = routerInfoStoreRow("MainNetDb", router, null, false, published, now);
        assertFalse(unknown, unknown.contains(" from "));

        String leaseSet = leaseSetStoreRow("MainNetDb", router, key(9), false, published, now);
        assertTrue(leaseSet, leaseSet.contains(" from [" + key(9).toShortBase64() + ']'));
        assertTrue(leaseSet, leaseSet.contains("] to MainNetDb -> "));
    }

    /**
     * <p>The publish date is an age. A wall-clock time makes the reader subtract the row's
     * own timestamp to learn whether the entry was published a generation ago or an hour
     * ago, which is the whole question the row is answering.
     */
    @Test
    public void thePublishDateIsAnAgeNotAWallClockTime() {
        long now = 1_700_000_000_000L;
        String row = routerInfoStoreRow("MainNetDb", key(1), key(2), false, now - 13 * 60 * 1000L, now);
        assertTrue(row, row.contains(" -> Published: 13m ago"));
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
        assertTrue(row, row.endsWith(" -> Published: unset"));
    }

    /**
     * <p>A destination is named as eight base32 characters and a router as six base64 ones,
     * the two forms the console linkifier tells apart. The old LeaseSet row printed the
     * destination at full 60-character base32, which pushed the row past any limit.
     */
    @Test
    public void eachEntryTypeIsNamedInTheFormTheConsoleLinks() {
        long now = 1_700_000_000_000L;
        long published = now - 60 * 1000L;
        String leaseSet = leaseSetStoreRow(CLIENT_DB, key(1), key(2), false, published, now);
        assertTrue(leaseSet, leaseSet.matches("Storing a LeaseSet \\[[a-z2-7]{8}] from \\[[^]]{6}]" +
                                             " to ClientNetDb \\[by7luzwh] -> Published: .*"));
        String routerInfo = routerInfoStoreRow("MainNetDb", key(1), key(2), false, published, now);
        assertTrue(routerInfo, routerInfo.matches("Storing a RouterInfo \\[[^]]{6}]" +
                                                 " from \\[[^]]{6}] -> .*"));
    }

    /**
     * <p>Both entry types get the same segments in the same order - entry, sender, NetDb,
     * arrow, dates - so one grep and one reading rule covers both. Only the entry type, the
     * hash form and whether the NetDb is named differ, and those follow from where the entry
     * type can live.
     */
    @Test
    public void bothEntryTypesGetTheSameShape() {
        long now = 1_700_000_000_000L;
        long published = now - 5 * 60 * 1000L;
        String routerInfo = routerInfoStoreRow("MainNetDb", key(1), key(2), false, published, now);
        String leaseSet = leaseSetStoreRow("MainNetDb", key(1), key(2), false, published, now);
        for (String segment : new String[] {"Storing a ", " from [", " -> Published: 5m ago"}) {
            assertTrue(routerInfo, routerInfo.contains(segment));
            assertTrue(leaseSet, leaseSet.contains(segment));
        }
        assertTrue(leaseSet, leaseSet.contains(" to MainNetDb -> "));
    }

    /**
     * <p>The receipt row and the refusal row name the same sender in the same words, so a
     * reader who greps one finding finds the other, and both leave it off when there is no
     * sender to name. Both go through
     * {@link HandleFloodfillDatabaseStoreMessageJob#senderLabel}. The one asymmetry is
     * deliberate: a RouterInfo delivered by its own router is 70.9% of receipts and 35.2% of
     * refusals, so the receipt leaves that sender off and the refusal names it - a router
     * re-publishing a generation we already hold is the finding on a refusal.
     */
    @Test
    public void theStoreRowAndTheRefusalRowNameTheSenderAlike() {
        long now = 1_700_000_000_000L;
        for (Hash from : new Hash[] {key(1), key(2), null}) {
            String store = routerInfoStoreRow("MainNetDb", key(1), from, false, now, now);
            String refusal = refusal(key(1), from, now);
            String label = sender(key(1), from);
            if (label == null) {
                assertFalse(store, store.contains(" from "));
                assertFalse(refusal, refusal.contains(" from "));
            } else {
                assertTrue(refusal, refusal.contains(" from " + label + " -> "));
                if (HandleFloodfillDatabaseStoreMessageJob.SELF_SENDER.equals(label)) {
                    assertFalse(store, store.contains(" from "));
                } else {
                    assertTrue(store, store.contains(" from " + label + " -> "));
                }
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

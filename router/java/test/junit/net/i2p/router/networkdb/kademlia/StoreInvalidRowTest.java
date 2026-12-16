package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;

import net.i2p.client.I2PClientFactory;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.router.RouterInfo;

import org.junit.Test;

/**
 * <p>How the floodfill store job labels and collapses a refused store.
 * <p>A refusal row that names only the payload reads as a mystery when the payload
 * is a well-formed LeaseSet: the interesting half is the key it was written under,
 * which is what the sender got wrong. And the condition belongs to the key and
 * payload pair, not to the delivery - every floodfill closest to the key forwards
 * the same broken copy, so one key carried one foreign LeaseSet 8,582 times in 14
 * minutes of a live router on 2026-12-16 while the row printed it 8,582 times.
 *
 * @since 0.9.72+
 */
public class StoreInvalidRowTest {

    /** <p>Holds no state; each case builds its own entries. */
    public StoreInvalidRowTest() {}

    /**
     * <p>A destination to publish a LeaseSet under.
     *
     * @return a fresh destination
     */
    private static Destination dest() {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            I2PClientFactory.createClient().createDestination(out);
            return Destination.create(new ByteArrayInputStream(out.toByteArray()));
        } catch (Exception e) {
            throw new RuntimeException("dest gen failed", e);
        }
    }

    /**
     * <p>A LeaseSet published under its own destination.
     *
     * @param d the destination the lease set is published under
     * @return a LeaseSet whose hash is its destination's hash
     */
    private static LeaseSet leaseSet(Destination d) {
        LeaseSet ls = new LeaseSet();
        ls.setDestination(d);
        return ls;
    }

    /**
     * <p>A hash of known bytes, for a case that only needs two hashes to differ.
     *
     * @param b the byte every position of the hash is filled with
     * @return a 32-byte hash
     */
    private static Hash hash(byte b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        Arrays.fill(data, b);
        return Hash.create(data);
    }

    /**
     * <p>A RouterInfo key is labelled in six-character base64, the form the console
     * linkifier resolves to a router. Eight characters of base32 would be parsed as
     * a lease set and link to the wrong object.
     */
    @Test
    public void routerInfoKeyIsLabelledInBase64() {
        Hash key = hash((byte) 7);
        String label = HandleFloodfillDatabaseStoreMessageJob.storeKeyLabel(key, new RouterInfo());
        assertEquals("wrong form for a router key: " + label,
                     key.toShortBase64(), label);
        assertEquals("a router key label must be six characters", 6, label.length());
    }

    /**
     * <p>A LeaseSet key is labelled in eight-character base32, the form the console
     * linkifier resolves to a lease set.
     */
    @Test
    public void leaseSetKeyIsLabelledInBase32() {
        LeaseSet ls = leaseSet(dest());
        String label = HandleFloodfillDatabaseStoreMessageJob.storeKeyLabel(ls.getHash(), ls);
        assertEquals("wrong form for a lease set key: " + label,
                     ls.getHash().toShortBase32(), label);
        assertEquals("a lease set key label must be eight characters", 8, label.length());
    }

    /** <p>A store that carried no key still gets a label rather than a null row. */
    @Test
    public void missingKeyIsStillLabelled() {
        assertEquals("unknown", HandleFloodfillDatabaseStoreMessageJob.storeKeyLabel(null,
                                                                                    new RouterInfo()));
    }

    /**
     * <p>One key handed two different foreign payloads gets two collapse identities,
     * so collapsing the repeats cannot hide the second finding - the live log held
     * one key carrying three different destinations' LeaseSets.
     */
    @Test
    public void oneKeyWithTwoPayloadsGetsTwoIdentities() {
        Hash key = hash((byte) 3);
        String a = HandleFloodfillDatabaseStoreMessageJob.invalidStoreRowKey(key, leaseSet(dest()));
        String b = HandleFloodfillDatabaseStoreMessageJob.invalidStoreRowKey(key, leaseSet(dest()));
        assertNotEquals("one key's payloads collapsed into one row", a, b);
    }

    /**
     * <p>The same (key, payload) pair gets the same identity every time, which is
     * what makes the repeat suppressor collapse the flood: 8,582 copies of one pair
     * must land on one identity.
     */
    @Test
    public void samePairGetsOneIdentity() {
        Destination d = dest();
        LeaseSet ls = leaseSet(d);
        String first = HandleFloodfillDatabaseStoreMessageJob.invalidStoreRowKey(ls.getHash(), ls);
        String again = HandleFloodfillDatabaseStoreMessageJob.invalidStoreRowKey(ls.getHash(),
                                                                                leaseSet(d));
        assertEquals("the same pair did not collapse", first, again);
        assertTrue("the identity does not name the key: " + first,
                   first.contains(ls.getHash().toShortBase32()));
    }

    /**
     * <p>An entry whose hash cannot be computed, and a store with no key at all,
     * still yield an identity - the row is written for exactly the malformed stores
     * whose entry may be unusable, so a throw here would lose the finding.
     */
    @Test
    public void unusableEntryStillYieldsAnIdentity() {
        String id = HandleFloodfillDatabaseStoreMessageJob.invalidStoreRowKey(hash((byte) 1),
                                                                              new LeaseSet());
        assertFalse("no identity for a keyless entry", id.isEmpty());
        assertTrue("the identity does not name the key: " + id,
                   id.contains(hash((byte) 1).toShortBase32()));
        String keyless = HandleFloodfillDatabaseStoreMessageJob.invalidStoreRowKey(null, null);
        assertTrue("a store with no key has no identity: " + keyless, keyless.contains("none"));
    }
}

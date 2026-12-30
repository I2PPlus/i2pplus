package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import net.i2p.data.Hash;

/**
 * <p>The row for a store that has no verifier but the peer it was stored to.
 *
 * <p>The row used to name nothing at all - "No other peers to verify the store with -&gt;
 * Using the peer we sent to" - so a router that could not verify independently wrote the
 * same sentence over and over: 52 rows in 26 minutes on a live router, eight of them
 * inside five milliseconds, and no reader could tell one store from another, or whether
 * the search had run out of candidates or never had any. The row now names the entry, the
 * peer it falls back to, and how many candidates it refused on the way.
 *
 * <p>The two hash forms are the point of several of these cases: the console linkifier
 * reads six bracketed characters as a router and eight as a lease set, so a RouterInfo
 * rendered in the lease-set form links to an object that does not exist.
 *
 * @since 0.9.72+
 */
public class FloodfillVerifyRowTest {

    /** <p>The longest a rendered log line may run. */
    private static final int MAX_LINE = 100;

    /**
     * <p>Runs the cases. The row is a static that takes its inputs as arguments, so no
     * job, context or network is needed.
     */
    public FloodfillVerifyRowTest() {
    }

    /**
     * <p>A hash built from a known byte pattern, so the same fill always renders the same
     * tag and the cases can compare the row against the tag the entry actually carries.
     *
     * @param fill the byte every element of the data is set to
     * @return a hash with 32 bytes of data, never null
     */
    private static Hash hash(byte fill) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        for (int i = 0; i < data.length; i++) {
            data[i] = fill;
        }
        return new Hash(data);
    }

    /**
     * <p>A lease-set entry is named by the eight-character base32 the log linkifier
     * resolves as a lease set, and the peer it falls back to by the six-character base64
     * it resolves as a router.
     */
    @Test
    public void aLeaseSetEntryIsNamedByItsBase32() {
        Hash key = hash((byte) 3);
        Hash sentTo = hash((byte) 7);
        String row = FloodfillVerifyStoreJob.noVerifierRow(key, false, sentTo, 0);
        assertTrue(row, row.contains("[" + key.toShortBase32() + "]"));
        assertTrue(row, row.contains("[" + sentTo.toShortBase64() + "]"));
        assertEquals("a lease set tag is eight characters", 8, key.toShortBase32().length());
        assertEquals("a router tag is six characters", 6, sentTo.toShortBase64().length());
    }

    /**
     * <p>A RouterInfo entry takes the router form. Rendering it in eight-character base32
     * would link the row to a lease set that does not exist.
     */
    @Test
    public void aRouterInfoEntryIsNamedByItsBase64() {
        Hash key = hash((byte) 11);
        Hash sentTo = hash((byte) 13);
        String row = FloodfillVerifyStoreJob.noVerifierRow(key, true, sentTo, 0);
        assertTrue(row, row.contains("[" + key.toShortBase64() + "]"));
        assertFalse("a RouterInfo must not take the lease-set form: " + row,
                    row.contains(key.toShortBase32()));
    }

    /**
     * <p>The outcome names the peer we already stored to, so the reader can see the same
     * floodfill being asked about the entry twice - the finding the old row hid behind "the
     * peer we sent to" - and it says so in one clause. The row used to write "Asking the
     * peer we stored it to [x] * Stored to: [y]", and then "Verifying the store for [x] ->
     * Asking the peer we stored it to [y]": both spent the word "store" twice on one line
     * about one value.
     */
    @Test
    public void theOutcomeNamesThePeerBeingAskedAgain() {
        Hash sentTo = hash((byte) 17);
        String row = FloodfillVerifyStoreJob.noVerifierRow(hash((byte) 5), false, sentTo, 0);
        assertTrue(row, row.startsWith("Verifying the store for ["));
        assertTrue(row, row.contains("-> No second peer, re-asking [" +
                                     sentTo.toShortBase64() + ']'));
        assertFalse("no second mention of the store: " + row, row.contains("Stored to:"));
        assertEquals("the word store is spent once on the row: " + row,
                     row.indexOf("stor"), row.lastIndexOf("stor"));
    }

    /**
     * <p>The fallback row is throttled per entry, so the key has to identify the entry and
     * nothing else - not the peer it fell back to, not the count of refused candidates -
     * or the repeats it is meant to collapse never match. A RouterInfo and a LeaseSet of
     * the same hash are different conditions.
     */
    @Test
    public void theThrottleKeyIdentifiesTheEntryAlone() {
        Hash key = hash((byte) 41);
        String ls = FloodfillVerifyStoreJob.noVerifierKey(key, false);
        String ri = FloodfillVerifyStoreJob.noVerifierKey(key, true);
        String other = FloodfillVerifyStoreJob.noVerifierKey(hash((byte) 43), false);
        assertEquals(ls, FloodfillVerifyStoreJob.noVerifierKey(key, false));
        assertFalse("a lease set is not a router: " + ls + " / " + ri, ls.equals(ri));
        assertFalse("one entry is not another: " + ls, ls.equals(other));
    }

    /**
     * <p>The refused-candidate count appears only when candidates were refused. A search
     * that found no floodfills at all and one that refused every floodfill it found are
     * different findings, and a zero on the row would blur them.
     */
    @Test
    public void theRefusedCountAppearsOnlyWhenThereWasSomethingToRefuse() {
        Hash key = hash((byte) 19);
        Hash sentTo = hash((byte) 23);
        String empty = FloodfillVerifyStoreJob.noVerifierRow(key, false, sentTo, 0);
        assertFalse("a search with nothing to refuse prints no tally: " + empty,
                    empty.contains("Candidates rejected"));
        String refused = FloodfillVerifyStoreJob.noVerifierRow(key, false, sentTo, 12);
        assertTrue(refused, refused.contains("Candidates rejected: 12"));
    }

    /**
     * <p>With no peer to fall back to the verification ends, and the row says that instead
     * of promising a peer that does not exist - while still saying why: the candidates it
     * refused on the way.
     */
    @Test
    public void noFallbackPeerEndsTheCheck() {
        String row = FloodfillVerifyStoreJob.noVerifierRow(hash((byte) 29), false, null, 4);
        assertTrue(row, row.contains("-> No peer left to ask, ending the check"));
        assertTrue(row, row.contains("Candidates rejected: 4"));
        assertFalse(row, row.contains("Stored to:"));
    }

    /**
     * <p>Every line stays inside the column, even with the longest tally the search can
     * produce - 100 candidates is the loop's own ceiling.
     */
    @Test
    public void everyLineFitsTheColumn() {
        String row = FloodfillVerifyStoreJob.noVerifierRow(hash((byte) 31), true,
                                                           hash((byte) 37), 100);
        for (String line : row.split("\n")) {
            assertTrue("line runs " + line.length() + " chars: " + line,
                       line.length() <= MAX_LINE);
        }
    }
}

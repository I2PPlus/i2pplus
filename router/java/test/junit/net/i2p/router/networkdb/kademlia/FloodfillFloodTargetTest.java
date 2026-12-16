package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>Which floodfill peers an entry is pushed to once it has arrived from one of
 * them.
 * <p>The candidate set is chosen as the floodfills closest to the entry's routing
 * key, which is the same set for every floodfill - so a store that arrives from a
 * peer is pushed straight back over the edge it came in on, and comes back as a
 * refused duplicate. Measured live on 2026-12-16: 103,034 refused LeaseSet stores in
 * an 11.5 minute ring, 83,435 of them for one destination, while this router sent
 * zero floods for that key.
 *
 * @since 0.9.72+
 */
public class FloodfillFloodTargetTest {

    /** <p>Runs the static gate; it holds no state. */
    public FloodfillFloodTargetTest() {}

    /** <p>With nobody to skip, every candidate is a target. */
    @Test
    public void withoutASenderEveryCandidateIsATarget() {
        assertTrue(FloodfillNetworkDatabaseFacade.floodsTo(hash(1), null));
        assertTrue(FloodfillNetworkDatabaseFacade.floodsTo(hash(2), null));
    }

    /**
     * <p>The sender is skipped and the rest of the set is not: the entry still has to
     * spread, it just does not have to go back where it came from.
     */
    @Test
    public void theSenderIsSkippedAndTheRestSpread() {
        Hash sender = hash(1);
        assertFalse(FloodfillNetworkDatabaseFacade.floodsTo(hash(1), sender));
        assertTrue(FloodfillNetworkDatabaseFacade.floodsTo(hash(2), sender));
        assertTrue(FloodfillNetworkDatabaseFacade.floodsTo(hash(3), sender));
    }

    /**
     * <p>The comparison is by hash value, not identity - the sender arrives as a
     * different {@link Hash} instance than the candidate the selector produced.
     */
    @Test
    public void theSkipMatchesOnBytesNotIdentity() {
        byte[] bytes = bytes(7);
        Hash candidate = new Hash(bytes);
        Hash sender = new Hash(bytes.clone());
        assertTrue(candidate.equals(sender));
        assertFalse(FloodfillNetworkDatabaseFacade.floodsTo(candidate, sender));
    }

    /** <p>A peer that is not the sender is never skipped by the sender check. */
    @Test
    public void anUnrelatedPeerIsNeverSkipped() {
        assertTrue(FloodfillNetworkDatabaseFacade.floodsTo(hash(9), hash(10)));
    }

    /** <p>A 32-byte hash filled from {@code b}. */
    private static Hash hash(int b) {
        return new Hash(bytes(b));
    }

    /** <p>32 bytes filled from {@code b}. */
    private static byte[] bytes(int b) {
        byte[] rv = new byte[32];
        for (int i = 0; i < rv.length; i++) {
            rv[i] = (byte) (i + b);
        }
        return rv;
    }
}

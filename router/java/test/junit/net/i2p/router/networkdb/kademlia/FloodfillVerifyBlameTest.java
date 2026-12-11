package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>Which floodfill a failed flood check is allowed to blame.
 * <p>
 * A lease set is published to two floodfills and the flood check deliberately asks
 * a different one of the floodfills nearest the routing key, so on a live router
 * 453 checks an hour answered "no key" from a peer that had never been offered the
 * entry. Every one of those charged that peer a failed db lookup, pushing innocent
 * floodfills down the {@link FloodfillPeerSelector} ordering and, for one that is
 * also a peer of ours, into the BAD classification that removes it from tunnel
 * selection. The store peer is still blamed for the publish, and an unresponsive
 * verify peer is still blamed on the timeout path - only the peer that was never
 * asked for the entry stops paying for it.
 *
 * @since 0.9.72+
 */
public class FloodfillVerifyBlameTest {

    /**
     * <p>A distinct hash per role, so a test cannot pass by comparing two peers that
     * are secretly the same object.
     *
     * @param b the byte every part of the hash is filled with
     * @return a hash of the full length
     */
    private static Hash hash(byte b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        Arrays.fill(data, b);
        return new Hash(data);
    }

    private static final Hash STORE = hash((byte) 1);
    private static final Hash OFFERED = hash((byte) 2);
    private static final Hash OUTSIDER = hash((byte) 3);

    /**
     * <p>A peer we did offer the entry to, and which says it has nothing, has an
     * answer worth recording.
     */
    @Test
    public void offeredPeerIsBlamed() {
        Set<Hash> offered = new HashSet<Hash>();
        offered.add(STORE);
        offered.add(OFFERED);
        assertTrue(FloodfillVerifyStoreJob.blameVerifyPeerForMissing(OFFERED, STORE, offered));
    }

    /**
     * <p>A peer that was never offered the entry is reporting exactly what it should,
     * and is not charged - the case that fired 453 times an hour.
     */
    @Test
    public void outsiderIsNotBlamed() {
        Set<Hash> offered = new HashSet<Hash>();
        offered.add(STORE);
        assertFalse(FloodfillVerifyStoreJob.blameVerifyPeerForMissing(OUTSIDER, STORE, offered));
    }

    /**
     * <p>The peer the store succeeded on is charged through dbStoreFailed() for the
     * publish itself; charging it the lookup as well counts one failure twice.
     */
    @Test
    public void storePeerIsNotChargedTwice() {
        Set<Hash> offered = new HashSet<Hash>();
        offered.add(STORE);
        assertFalse(FloodfillVerifyStoreJob.blameVerifyPeerForMissing(STORE, STORE, offered));
    }

    /**
     * <p>An empty offer list blames nobody - a store that reached no peer cannot
     * conclude anything about a floodfill that has never heard of the key.
     */
    @Test
    public void emptyOfferListBlamesNobody() {
        assertFalse(FloodfillVerifyStoreJob.blameVerifyPeerForMissing(OUTSIDER, STORE,
                                                                      Collections.<Hash>emptySet()));
    }

    /**
     * <p>A missing offer list blames nobody rather than blaming everyone.
     */
    @Test
    public void nullOfferListBlamesNobody() {
        assertFalse(FloodfillVerifyStoreJob.blameVerifyPeerForMissing(OFFERED, STORE, null));
    }

    /**
     * <p>No target means nothing answered, so there is nothing to charge.
     */
    @Test
    public void noTargetBlamesNobody() {
        Set<Hash> offered = new HashSet<Hash>();
        offered.add(OFFERED);
        assertFalse(FloodfillVerifyStoreJob.blameVerifyPeerForMissing(null, STORE, offered));
    }

    /**
     * <p>A job with no store peer at all can still charge a peer it did offer the
     * entry to - the absence of a store peer does not excuse a bad answer.
     */
    @Test
    public void offeredPeerIsBlamedWithoutStorePeer() {
        Set<Hash> offered = new HashSet<Hash>();
        offered.add(OFFERED);
        assertTrue(FloodfillVerifyStoreJob.blameVerifyPeerForMissing(OFFERED, null, offered));
    }
}

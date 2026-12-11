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
 * <p>Whether a failed flood check publishes the entry again.
 * <p>
 * The flood check deliberately asks a floodfill other than the ones the store
 * went to, so "no key" from that peer is the answer to expect rather than a
 * finding. On a live router it was 1,193 of 1,211 flood-check failures, and
 * every one of them started a new store; every store starts a flood check that
 * answers the same way 20 seconds later, so the pair cycled about every 45
 * seconds per entry with no way to stop. An answer is only worth re-publishing
 * over when it came from a peer that was actually offered the entry.
 *
 * @since 0.9.72+
 */
public class FloodfillVerifyResendTest {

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
     * <p>The answer that fired 1,193 times: a peer that was never offered the entry
     * reports no copy, which says nothing about whether the publish worked.
     */
    @Test
    public void outsiderWithNoKeyDoesNotRepublish() {
        Set<Hash> offered = new HashSet<Hash>();
        offered.add(STORE);
        assertFalse(FloodfillVerifyStoreJob.shouldResendAfterFloodCheck(
                FloodfillVerifyStoreJob.FloodCheckResult.MISSING, OUTSIDER, STORE, offered));
    }

    /**
     * <p>With no peer offered to at all, the verify peer is still an outsider, and
     * an empty offer list does not turn it into a finding.
     */
    @Test
    public void outsiderWithNoOfferListDoesNotRepublish() {
        assertFalse(FloodfillVerifyStoreJob.shouldResendAfterFloodCheck(
                FloodfillVerifyStoreJob.FloodCheckResult.MISSING, OUTSIDER, STORE,
                Collections.<Hash>emptySet()));
    }

    /**
     * <p>The store peer says it no longer holds an entry we published through it -
     * the store did not stick, so publish it again.
     */
    @Test
    public void storePeerWithNoKeyRepublishes() {
        Set<Hash> offered = new HashSet<Hash>();
        offered.add(STORE);
        assertTrue(FloodfillVerifyStoreJob.shouldResendAfterFloodCheck(
                FloodfillVerifyStoreJob.FloodCheckResult.MISSING, STORE, STORE, offered));
    }

    /**
     * <p>A peer we did offer the entry to has nothing either, so the publish really
     * did not reach the floodfills it was aimed at.
     */
    @Test
    public void offeredPeerWithNoKeyRepublishes() {
        Set<Hash> offered = new HashSet<Hash>();
        offered.add(STORE);
        offered.add(OFFERED);
        assertTrue(FloodfillVerifyStoreJob.shouldResendAfterFloodCheck(
                FloodfillVerifyStoreJob.FloodCheckResult.MISSING, OFFERED, STORE, offered));
    }

    /**
     * <p>No offer list means we cannot tell an outsider from a peer we asked, so the
     * answer is taken at face value and the entry goes out again.
     */
    @Test
    public void unknownOfferListRepublishes() {
        assertTrue(FloodfillVerifyStoreJob.shouldResendAfterFloodCheck(
                FloodfillVerifyStoreJob.FloodCheckResult.MISSING, OFFERED, STORE, null));
    }

    /**
     * <p>Nothing answered at all - the store is unverified, so try it again rather
     * than treating silence as success.
     */
    @Test
    public void noAnswerRepublishes() {
        Set<Hash> offered = new HashSet<Hash>();
        offered.add(STORE);
        assertTrue(FloodfillVerifyStoreJob.shouldResendAfterFloodCheck(
                FloodfillVerifyStoreJob.FloodCheckResult.MISSING, null, STORE, offered));
    }

    /**
     * <p>An older copy is a finding about the publish no matter which peer reported
     * it: that peer holds the key, so it was offered to somebody, and the entry
     * it has is not the one we published.
     */
    @Test
    public void staleCopyAlwaysRepublishes() {
        Set<Hash> offered = new HashSet<Hash>();
        offered.add(STORE);
        assertTrue(FloodfillVerifyStoreJob.shouldResendAfterFloodCheck(
                FloodfillVerifyStoreJob.FloodCheckResult.STALE, OUTSIDER, STORE, offered));
        assertTrue(FloodfillVerifyStoreJob.shouldResendAfterFloodCheck(
                FloodfillVerifyStoreJob.FloodCheckResult.STALE, STORE, STORE,
                Collections.<Hash>emptySet()));
    }

    /**
     * <p>A fresh copy is not a failure; the predicate keeps the entry as it is.
     */
    @Test
    public void freshCopyDoesNotRepublish() {
        Set<Hash> offered = new HashSet<Hash>();
        offered.add(STORE);
        assertFalse(FloodfillVerifyStoreJob.shouldResendAfterFloodCheck(
                FloodfillVerifyStoreJob.FloodCheckResult.FRESH, OUTSIDER, STORE, offered));
    }

    /**
     * <p>A store with no store peer at all still re-publishes for a peer it did
     * offer the entry to, and still treats an outsider as no evidence.
     */
    @Test
    public void noStorePeerKeepsTheOfferedDistinction() {
        Set<Hash> offered = new HashSet<Hash>();
        offered.add(OFFERED);
        assertTrue(FloodfillVerifyStoreJob.shouldResendAfterFloodCheck(
                FloodfillVerifyStoreJob.FloodCheckResult.MISSING, OFFERED, null, offered));
        assertFalse(FloodfillVerifyStoreJob.shouldResendAfterFloodCheck(
                FloodfillVerifyStoreJob.FloodCheckResult.MISSING, OUTSIDER, null, offered));
    }
}

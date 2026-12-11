package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.router.RouterIdentity;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.networkdb.kademlia.FloodfillVerifyStoreJob.FloodCheckResult;

import org.junit.Test;

/**
 * <p>Which floodfill the flood check is allowed to ask, and what its answer is worth.
 * <p>
 * A lease set is published to two floodfills, and only the second of them can
 * answer a question about our own publish. On a live router, 201 of the 229
 * flood-check answers in 79 minutes came back "no key" from a floodfill that had
 * never been offered the entry while 24 confirmed anything, so the phase-2 lookup
 * cost a tunnel round trip and reported nothing. These pin that the offered peer
 * is preferred, that a single-peer store still falls back to the nearest-to-key
 * query, and that a peer we would no longer store to is not queried at all.
 *
 * @since 0.9.72+
 */
public class FloodfillVerifyCandidateTest {

    /** <p>Lease set entry type - the common subject of a flood check. */
    private static final int LS = DatabaseEntry.KEY_TYPE_LEASESET;

    /** <p>Encrypted LS2 entry type, which needs the higher store gate. */
    private static final int ENCLS2 = DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2;

    /**
     * <p>Declares the no-arg constructor the class would otherwise inherit, so
     * the test class itself is documented.
     *
     * @since 0.9.72+
     */
    public FloodfillVerifyCandidateTest() {
    }

    /**
     * <p>Builds a RouterInfo carrying only what the store gate reads.
     *
     * @param version the value for the <code>router.version</code> option
     * @param sig the signing key type, non-null
     * @param enc the encryption key type, non-null
     * @return the RouterInfo, non-null
     */
    private static RouterInfo router(String version, SigType sig, EncType enc) {
        Properties opts = new Properties();
        opts.setProperty("router.version", version);
        RouterInfo ri = new RouterInfo();
        ri.setOptions(opts);
        RouterIdentity ident = new RouterIdentity();
        ident.setSigningPublicKey(new SigningPublicKey(sig));
        ident.setPublicKey(new PublicKey(enc));
        ri.setIdentity(ident);
        return ri;
    }

    /**
     * <p>A peer we would store to today: current version, non-DSA signing key.
     *
     * @return the RouterInfo, non-null
     */
    private static RouterInfo goodRouter() {
        return router(StoreJob.MIN_STORE_VERSION, SigType.EdDSA_SHA512_Ed25519, EncType.ELGAMAL_2048);
    }

    /**
     * <p>A peer this build would refuse to store to: a version below the store gate.
     *
     * @return the RouterInfo, non-null
     */
    private static RouterInfo oldRouter() {
        return router("0.9.38", SigType.EdDSA_SHA512_Ed25519, EncType.ELGAMAL_2048);
    }

    /**
     * <p>A peer still on DSA signing keys, which this build will not store to.
     *
     * @return the RouterInfo, non-null
     */
    private static RouterInfo dsaRouter() {
        return router(StoreJob.MIN_STORE_VERSION, SigType.DSA_SHA1, EncType.ELGAMAL_2048);
    }

    /**
     * <p>A hash built from a fixed byte so two calls return equal, non-null hashes.
     *
     * @param b the distinguishing byte, unique within a test
     * @return the Hash, non-null
     */
    private static Hash hash(byte b) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = b;
        return new Hash(data);
    }

    /**
     * <p>The second floodfill of a two-peer publish is the candidate; the peer that
     * accepted the store is not, because phase 1 already asked it.
     */
    @Test
    public void testOfferedPeerExcludesTheStorePeer() {
        Hash sentTo = hash((byte) 1);
        Hash other = hash((byte) 2);
        Set<Hash> attempted = new HashSet<Hash>(Arrays.asList(sentTo, other));
        List<Hash> peers = FloodfillVerifyStoreJob.offeredVerifyPeers(attempted, sentTo);
        assertEquals(1, peers.size());
        assertEquals(other, peers.get(0));
    }

    /**
     * <p>A store that reached only one floodfill has no offered peer to ask, which is
     * the case the nearest-to-key query is written for - a direct RouterInfo store
     * really is re-flooded, so an unrelated peer's answer says something there.
     */
    @Test
    public void testSinglePeerStoreHasNoOfferedCandidate() {
        Hash sentTo = hash((byte) 3);
        Set<Hash> attempted = Collections.singleton(sentTo);
        assertTrue(FloodfillVerifyStoreJob.offeredVerifyPeers(attempted, sentTo).isEmpty());
        assertTrue(FloodfillVerifyStoreJob.offeredVerifyPeers(null, sentTo).isEmpty());
        Set<Hash> none = Collections.emptySet();
        assertTrue(FloodfillVerifyStoreJob.offeredVerifyPeers(none, sentTo).isEmpty());
    }

    /**
     * <p>A null hash in the skip set is not a candidate, and a null store peer leaves
     * every offered peer one - the flood-check-only job has no store peer to exclude.
     */
    @Test
    public void testNullsAreHandled() {
        Hash a = hash((byte) 4);
        Set<Hash> attempted = new HashSet<Hash>(Arrays.asList(a, null));
        List<Hash> peers = FloodfillVerifyStoreJob.offeredVerifyPeers(attempted, null);
        assertEquals(1, peers.size());
        assertEquals(a, peers.get(0));
    }

    /**
     * <p>The candidate list is read-only: the job drains it through
     * {@link FloodfillVerifyStoreJob} state, never by editing the store's skip set.
     */
    @Test
    public void testCandidateListIsUnmodifiable() {
        Hash sentTo = hash((byte) 5);
        Hash other = hash((byte) 6);
        Set<Hash> attempted = new HashSet<Hash>(Arrays.asList(sentTo, other));
        List<Hash> peers = FloodfillVerifyStoreJob.offeredVerifyPeers(attempted, sentTo);
        try {
            peers.clear();
            assertTrue("candidate list must not be mutable", false);
        } catch (UnsupportedOperationException ue) {
            assertEquals(other, peers.get(0));
        }
    }

    /**
     * <p>A peer we would no longer store to is not worth a lookup, and handing it to
     * runJob() would end the whole verify: that path gives up when it cannot reach
     * the target.
     */
    @Test
    public void testUnstoreablePeerIsNotQueried() {
        assertFalse(FloodfillVerifyStoreJob.verifyOfferedPeer(null, LS));
        assertFalse(FloodfillVerifyStoreJob.verifyOfferedPeer(oldRouter(), LS));
        assertFalse(FloodfillVerifyStoreJob.verifyOfferedPeer(dsaRouter(), LS));
        assertTrue(FloodfillVerifyStoreJob.verifyOfferedPeer(goodRouter(), LS));
    }

    /**
     * <p>An encrypted lease set is checked against its own store gate, so the flood
     * check cannot ask a peer the store would have refused. Both gates read the
     * same version floor in this build; the point is that the entry type's gate is
     * the one applied, not the lease set's.
     */
    @Test
    public void testEncryptedLeaseSetUsesItsOwnGate() {
        assertTrue(FloodfillVerifyStoreJob.verifyOfferedPeer(goodRouter(), ENCLS2));
        assertFalse(FloodfillVerifyStoreJob.verifyOfferedPeer(oldRouter(), ENCLS2));
        assertFalse(FloodfillVerifyStoreJob.verifyOfferedPeer(dsaRouter(), ENCLS2));
    }

    /**
     * <p>The re-publish decision for a final "no key" answer from
     * <code>target</code>, spelled out once so the assertions stay readable.
     *
     * @param target the peer that answered, non-null
     * @param sentTo the peer the store succeeded on, non-null
     * @param attempted the peers this store offered the entry to, non-null
     * @return true if the entry would be published again
     */
    private static boolean republishOnMissing(Hash target, Hash sentTo, Set<Hash> attempted) {
        return FloodfillVerifyStoreJob.shouldResendAfterFloodCheck(FloodCheckResult.MISSING, target, sentTo,
                                                                  attempted);
    }

    /**
     * <p>A flood check keeps moving to the next candidate until it has given up on as
     * many peers as it would have spent round trips on, so a key whose reply crypto
     * no floodfill can answer cannot walk the candidate list forever.
     */
    @Test
    public void testSetupFailuresAreBoundedLikeSendAttempts() {
        int max = 8;
        for (int i = 0; i < max; i++) {
            assertTrue(FloodfillVerifyStoreJob.shouldTryNextCandidate(i, max));
        }
        assertFalse(FloodfillVerifyStoreJob.shouldTryNextCandidate(max, max));
        assertFalse(FloodfillVerifyStoreJob.shouldTryNextCandidate(max + 1, max));
        assertFalse("no candidate at all", FloodfillVerifyStoreJob.shouldTryNextCandidate(0, 0));
    }

    /**
     * <p>The point of asking an offered peer: its "no key" answer is a finding, so it
     * is charged and the entry is published again. The nearest-to-key selection
     * cannot produce this answer, because its skip set already excludes every peer
     * this store wrote to.
     */
    @Test
    public void testOfferedPeerAnswerIsCharged() {
        Hash sentTo = hash((byte) 7);
        Hash other = hash((byte) 8);
        Set<Hash> attempted = new HashSet<Hash>(Arrays.asList(sentTo, other));
        Hash target = FloodfillVerifyStoreJob.offeredVerifyPeers(attempted, sentTo).get(0);
        assertTrue(FloodfillVerifyStoreJob.blameVerifyPeerForMissing(target, sentTo, attempted));
        assertTrue(republishOnMissing(target, sentTo, attempted));
        // and an outsider picked by the nearest-to-key selection is still not charged
        Hash outsider = hash((byte) 9);
        assertFalse(FloodfillVerifyStoreJob.blameVerifyPeerForMissing(outsider, sentTo, attempted));
        assertFalse(republishOnMissing(outsider, sentTo, attempted));
    }
}

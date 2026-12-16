package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.security.GeneralSecurityException;
import net.i2p.crypto.KeyGenerator;
import net.i2p.data.Certificate;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;
import org.junit.Test;

/**
 * <p>What a refused store is allowed to change about the entry we hold.
 * <p>A store refused as a duplicate returns the held copy, and the flags of the incoming
 * payload were copied onto it before that payload had been validated at all. A payload
 * that belongs under another key carries another destination's delivery: our entry ended
 * up marked as replied-to or published because of a message about somebody else, and the
 * publish path reads those flags when it decides whether to republish.
 *
 * @since 0.9.72+
 */
public class StoreMetadataCopyTest {

    /** <p>Runs the static copy; it holds no state. */
    public StoreMetadataCopyTest() {}

    /**
     * <p>The copy exists so a duplicate store still records how the entry reached us: a
     * client publishing through its gateway marks the entry as published, and a store that
     * answers a lookup we sent marks it as a reply.
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    @Test
    public void theFlagsOfTheSameDestinationAreCopied() throws GeneralSecurityException {
        Destination dest = dest();
        LeaseSet held = leaseSet(dest);
        LeaseSet incoming = leaseSet(dest);
        incoming.setReceivedAsPublished();
        KademliaNetworkDatabaseFacade.copyStoreMetadata(held, incoming);
        assertTrue(held.getReceivedAsPublished());
    }

    /**
     * <p>A payload for another destination copies nothing. This is the defect: the refusal
     * path runs before the payload is validated, so a foreign LeaseSet reaches the copy
     * with its own delivery flags, and they landed on an entry that has nothing to do with
     * that delivery.
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    @Test
    public void aPayloadForAnotherDestinationCopiesNothing() throws GeneralSecurityException {
        LeaseSet held = leaseSet(dest());
        LeaseSet incoming = leaseSet(dest());
        incoming.setReceivedAsPublished();
        incoming.setReceivedAsReply();
        incoming.setReceivedBy(key(3));
        KademliaNetworkDatabaseFacade.copyStoreMetadata(held, incoming);
        assertFalse(held.getReceivedAsPublished());
        assertFalse(held.getReceivedAsReply());
        assertNull(held.getReceivedBy());
    }

    /**
     * <p>Received-by outranks received-as-reply, as it did before the guard: a store that
     * names the client subDB it arrived on tells us more than one that merely answered a
     * lookup.
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    @Test
    public void receivedByOutranksReceivedAsReply() throws GeneralSecurityException {
        Destination dest = dest();
        LeaseSet held = leaseSet(dest);
        LeaseSet incoming = leaseSet(dest);
        Hash by = key(4);
        incoming.setReceivedBy(by);
        incoming.setReceivedAsReply();
        KademliaNetworkDatabaseFacade.copyStoreMetadata(held, incoming);
        assertEquals(by, held.getReceivedBy());
        assertFalse(held.getReceivedAsReply());
    }

    /**
     * <p>An incoming payload with no flags never clears one the held entry already has -
     * the copy only ever adds.
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    @Test
    public void anEmptyIncomingCopyNeverClearsAHeldFlag() throws GeneralSecurityException {
        Destination dest = dest();
        LeaseSet held = leaseSet(dest);
        held.setReceivedAsReply();
        KademliaNetworkDatabaseFacade.copyStoreMetadata(held, leaseSet(dest));
        assertTrue(held.getReceivedAsReply());
    }

    /**
     * <p>A lease set for one destination. Pass the same {@link Destination} twice to get
     * two lease sets for the same destination, and two different ones for two destinations.
     *
     * @param dest the destination the lease set belongs to
     * @return a LeaseSet holding that destination
     */
    private static LeaseSet leaseSet(Destination dest) {
        LeaseSet ls = new LeaseSet();
        ls.setDestination(dest);
        return ls;
    }

    /**
     * <p>A destination with fresh keys, so two calls never return equal destinations.
     *
     * @return a Destination with an ElGamal key, a signing key and an empty certificate
     * @throws GeneralSecurityException if the key factory is unavailable
     */
    private static Destination dest() throws GeneralSecurityException {
        Object[] enc = KeyGenerator.getInstance().generatePKIKeypair();
        Object[] sig = KeyGenerator.getInstance().generateSigningKeypair();
        Destination dest = new Destination();
        dest.setPublicKey((PublicKey) enc[0]);
        dest.setSigningPublicKey((SigningPublicKey) sig[0]);
        dest.setCertificate(new Certificate());
        return dest;
    }

    /**
     * <p>A distinct 32-byte hash, filled from {@code b}.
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

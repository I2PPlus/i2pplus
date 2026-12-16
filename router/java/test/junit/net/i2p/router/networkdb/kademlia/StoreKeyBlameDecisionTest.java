package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import net.i2p.client.I2PClientFactory;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;

import org.junit.Test;

/**
 * <p>Whether a refused LeaseSet store condemns the key it arrived under, or only
 * reports that the sender paired a key and a payload that do not belong together.
 * <p>A refusal normally holds the key rejected for a bounded window and charges a
 * definitive lookup failure to it, which is right for an entry that is expired or
 * badly signed - re-fetching it returns the same bad entry. It is wrong for a key
 * mismatch: the payload is a valid LeaseSet for some other destination, and the
 * entry under this key was never in question. Measured live on 2026-12-16, one
 * key carried another destination's LeaseSet 8,582 times in 14 minutes, and every
 * copy fed that key's negative-cache streak.
 *
 * @since 0.9.72+
 */
public class StoreKeyBlameDecisionTest {

    /** <p>Holds no state; each case builds its own LeaseSets. */
    public StoreKeyBlameDecisionTest() {}

    /** <p>One hour, the unit the clock-skew window is compared in. */
    private static final long HOUR = 60L*60*1000;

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
     * <p>A LeaseSet published under its own destination, unsigned - the cases here
     * stop at the key and the dates, before the signature is reached.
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
     * <p>A payload that belongs to a different destination does not say the key has
     * no entry, so the key keeps its clean lookup record. The reason is taken from
     * the validator itself, so the case fails if the producer and the decision ever
     * stop agreeing on the wording.
     */
    @Test
    public void foreignPayloadAcquitsTheKey() {
        LeaseSet ls = leaseSet(dest());
        Hash otherKey = dest().calculateHash();
        String err = KademliaNetworkDatabaseFacade.validateKeyMatch(otherKey, ls);
        assertNotNull("no reason for a mismatched key", err);
        assertFalse("a key mismatch held the innocent key rejected: " + err,
                    KademliaNetworkDatabaseFacade.implicatesKey(err));
    }

    /**
     * <p>An entry with no published identity cannot be stored under any key, and
     * re-fetching it returns the same unusable bytes, so the key is held rejected
     * exactly as it is for an expired or badly signed entry.
     */
    @Test
    public void unusableEntryCondemnsTheKey() {
        String err = KademliaNetworkDatabaseFacade.validateKeyMatch(dest().calculateHash(),
                                                                    new LeaseSet());
        assertNotNull("no reason for an entry with no destination", err);
        assertTrue("the key was let go after an entry no key can hold: " + err,
                   KademliaNetworkDatabaseFacade.implicatesKey(err));
    }

    /**
     * <p>A date refusal is about this key's entry, so it keeps condemning the key -
     * the exemption is only for the pairing error, and widening it to every reason
     * would put the 1,639-refetch loop back.
     */
    @Test
    public void dateRefusalCondemnsTheKey() {
        long now = 1_700_000_000_000L;
        String err = KademliaNetworkDatabaseFacade.checkFutureExpiration(
                       DatabaseEntry.KEY_TYPE_LEASESET, now + 30 * HOUR, now);
        assertNotNull("no reason for an expiry past the clock-skew limit", err);
        assertTrue("a date refusal let the key be re-probed: " + err,
                   KademliaNetworkDatabaseFacade.implicatesKey(err));
    }

    /** <p>No refusal blames nothing - a null reason is a store that went through. */
    @Test
    public void noRefusalBlamesNothing() {
        assertFalse(KademliaNetworkDatabaseFacade.implicatesKey(null));
    }

    /**
     * <p>The exemption is anchored to the start of the reason. A reason that merely
     * mentions the mismatch further along - a wrapper, or a compound finding that
     * also carries a date problem - still condemns the key, so the exemption cannot
     * be widened into acquitting everything.
     */
    @Test
    public void onlyAReasonThatStartsWithTheMismatchAcquits() {
        String wrapped = "Invalid NetDbStore attempt -> " +
                         KademliaNetworkDatabaseFacade.KEY_MISMATCH_PREFIX + "abcd2345]";
        assertTrue("a wrapped mismatch acquitted the key: " + wrapped,
                   KademliaNetworkDatabaseFacade.implicatesKey(wrapped));
    }
}

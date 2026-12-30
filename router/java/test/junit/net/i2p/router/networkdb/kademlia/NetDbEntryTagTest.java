package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.router.RouterInfo;

import org.junit.Test;

/**
 * <p>Which bracketed form a NetDb row writes an entry's key in.
 * <p>The console log viewer decides what a bracketed tag links to by its shape: six
 * characters of base64 is a router, eight of base32 is a lease set. A RouterInfo key
 * written in the lease-set form therefore links to an entry that does not exist, and the
 * row reads as naming something while pointing nowhere. The flood rows in
 * {@code FloodfillNetworkDatabaseFacade} did exactly that - every entry they named, router
 * infos included, went out in the base32 form, 16 rows in eleven minutes on a live router
 * on 2026-12-30 with no way to tell a router from a destination in any of them.
 * <p>The rule is one choice made in one place, so these cases pin the choice rather than
 * any one row.
 *
 * @since 0.9.72+
 */
public class NetDbEntryTagTest {

    /** <p>Runs the cases; each builds its own key and entry. */
    public NetDbEntryTagTest() {
        super();
    }

    /**
     * <p>A key to render. Fixed bytes, so the expected tags below are fixed too and a
     * change to either form shows up as a failing length rather than a passing one.
     *
     * @return a key with deterministic contents
     */
    private static Hash key() {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i * 7 + 1);
        }
        return Hash.create(bytes);
    }

    /**
     * <p>A RouterInfo key goes out in the six-character base64 form, the only one the
     * linkifier resolves to a router. This is the regression: the flood rows used the
     * lease-set form for every entry.
     */
    @Test
    public void aRouterInfoKeyUsesTheLinkedRouterForm() {
        Hash key = key();
        String tag = KademliaNetworkDatabaseFacade.entryTag(key, true);
        assertEquals(key.toShortBase64(), tag);
        assertEquals("a router tag is 6 characters: " + tag, 6, tag.length());
    }

    /** <p>A LeaseSet key keeps the eight-character base32 form the linkifier reads as a lease set.</p> */
    @Test
    public void aLeaseSetKeyUsesTheLinkedDestinationForm() {
        Hash key = key();
        String tag = KademliaNetworkDatabaseFacade.entryTag(key, false);
        assertEquals(key.toShortBase32(), tag);
        assertEquals("a destination tag is 8 characters: " + tag, 8, tag.length());
    }

    /**
     * <p>The two forms are never interchangeable: they differ in both length and alphabet,
     * which is the only thing the log viewer has to go on. If they ever came out equal the
     * rest of this class would pass while every row linked to the wrong object.
     */
    @Test
    public void theTwoFormsAreNeverTheSameString() {
        Hash key = key();
        String router = KademliaNetworkDatabaseFacade.entryTag(key, true);
        String leaseSet = KademliaNetworkDatabaseFacade.entryTag(key, false);
        assertNotEquals(router, leaseSet);
        assertTrue(router, router.length() < leaseSet.length());
    }

    /**
     * <p>The entry-taking overload chooses from the entry itself, so a caller holding a
     * DatabaseEntry cannot get the form wrong by passing a flag it derived elsewhere.
     */
    @Test
    public void theFormFollowsTheEntryItWasGiven() {
        Hash key = key();
        DatabaseEntry ri = new RouterInfo();
        DatabaseEntry ls = new LeaseSet();
        assertEquals(KademliaNetworkDatabaseFacade.entryTag(key, true),
                     KademliaNetworkDatabaseFacade.entryTag(key, ri));
        assertEquals(KademliaNetworkDatabaseFacade.entryTag(key, false),
                     KademliaNetworkDatabaseFacade.entryTag(key, ls));
    }

    /**
     * <p>An entry that failed to parse is null, and the store rows are written for exactly
     * that case. A null entry has to fall back to the destination form rather than throw,
     * and a null key has to print a word rather than the empty string - an empty bracket
     * pair is dead text in the viewer.
     */
    @Test
    public void missingPartsStillProduceAWord() {
        assertEquals("unknown", KademliaNetworkDatabaseFacade.entryTag(null, false));
        assertEquals("unknown", KademliaNetworkDatabaseFacade.entryTag(null, true));
        assertEquals("unknown", KademliaNetworkDatabaseFacade.entryTag(null, null));
        Hash key = key();
        assertEquals(key.toShortBase32(), KademliaNetworkDatabaseFacade.entryTag(key, null));
    }

    /**
     * <p>The tag carries no brackets of its own: every caller writes them, and a tag that
     * arrived pre-bracketed would render as a nested pair the viewer cannot parse.
     */
    @Test
    public void theTagCarriesNoBrackets() {
        Hash key = key();
        for (boolean ri : new boolean[] {true, false }) {
            String tag = KademliaNetworkDatabaseFacade.entryTag(key, ri);
            assertTrue(tag, !tag.contains("[") && !tag.contains("]"));
        }
    }
}

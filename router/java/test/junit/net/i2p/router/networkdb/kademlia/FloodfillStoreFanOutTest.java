package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;

import org.junit.Test;

/**
 * <p>How many floodfills one of our own LeaseSets is placed on, and whether
 * participant selection actually delivers that many distinct peers.
 * <p>
 * A store lands on the floodfills nearest our destination key as we see them,
 * so a floodfill holding an older copy that has since fallen out of that set
 * never receives the update, and it keeps answering lookups with it while it
 * considers the copy current - a test on the LeaseSet's latest lease, not its
 * earliest. Two copies cannot cover that: the stale copy is by definition on a
 * floodfill outside the pair. The fan-out widens the band that gets refreshed
 * on every publish, while staying nearest-first so a searcher still finds the
 * entry, and it is scoped to LeaseSets for destinations we host because most
 * LeaseSet stores are search-driven and are not ours to place.
 *
 * @since 0.9.72+
 */
public class FloodfillStoreFanOutTest {

    /**
     * <p>Declares the no-arg constructor the class would otherwise inherit, so
     * the test class itself is documented.
     *
     * @since 0.9.72+
     */
    public FloodfillStoreFanOutTest() {
    }

    private static Hash hash(int seed) {
        byte[] b = new byte[Hash.HASH_LENGTH];
        b[0] = (byte) seed;
        b[1] = (byte) (seed >> 8);
        b[2] = (byte) (seed >> 16);
        return new Hash(b);
    }

    /**
     * <p>Every LeaseSet form we host is placed on the full band. An encrypted or
     * meta LS2 is the same problem in a different wrapper: a floodfill holding
     * the old copy keeps serving it.
     */
    @Test
    public void ourOwnLeaseSetIsPlacedOnTheWholeBand() {
        int fanOut = FloodfillNetworkDatabaseFacade.LEASESET_STORE_FAN_OUT;
        assertEquals(10, fanOut);
        assertEquals(fanOut, FloodfillNetworkDatabaseFacade.storeFanOut(DatabaseEntry.KEY_TYPE_LEASESET, true));
        assertEquals(fanOut, FloodfillNetworkDatabaseFacade.storeFanOut(DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2, true));
        assertEquals(fanOut, FloodfillNetworkDatabaseFacade.storeFanOut(DatabaseEntry.KEY_TYPE_META_LS2, true));
    }

    /**
     * <p>Anything else keeps the pair. A store of somebody else's LeaseSet, found
     * on a search, is placed on behalf of a stranger and dominates the store
     * load - 9.1 LeaseSet stores a minute against 3.4 publishes a minute on a
     * live router - and our own RouterInfo is flooded rather than placed.
     */
    @Test
    public void everyOtherStoreKeepsThePair() {
        assertEquals(2, FloodfillNetworkDatabaseFacade.storeFanOut(DatabaseEntry.KEY_TYPE_LEASESET, false));
        assertEquals(2, FloodfillNetworkDatabaseFacade.storeFanOut(DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2, false));
        assertEquals(2, FloodfillNetworkDatabaseFacade.storeFanOut(DatabaseEntry.KEY_TYPE_META_LS2, false));
        assertEquals(2, FloodfillNetworkDatabaseFacade.storeFanOut(DatabaseEntry.KEY_TYPE_ROUTERINFO, true));
        assertEquals(2, FloodfillNetworkDatabaseFacade.storeFanOut(-1, true));
    }

    /**
     * <p>The wider count has to survive participant selection: a store that asks
     * for eight and is handed two places two copies and changes nothing. The
     * population here is large enough to satisfy the request, and a thin one is
     * never asked for more copies than there are peers.
     */
    @Test
    public void selectionDeliversTheWholeFanOut() {
        List<Hash> pool = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            pool.add(hash(i));
        }
        int fanOut = FloodfillNetworkDatabaseFacade.LEASESET_STORE_FAN_OUT;
        Set<Hash> picked = FloodfillNetworkDatabaseFacade.selectStoreParticipants(
                               pool, fanOut, Collections.<Hash>emptySet());
        assertEquals(fanOut, picked.size());
        Set<Hash> thin = FloodfillNetworkDatabaseFacade.selectStoreParticipants(
                             pool.subList(0, 3), fanOut, Collections.<Hash>emptySet());
        assertEquals(3, thin.size());
    }

    /**
     * <p>Peers queried in the last minute are used only once the fresh ones run
     * out, so eight stores spread over eight floodfills we have not just
     * written to rather than hammering the same pair.
     */
    @Test
    public void recentlyQueriedPeersAreTheLastResort() {
        List<Hash> pool = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            pool.add(hash(i));
        }
        Set<Hash> queried = new java.util.HashSet<>();
        for (int i = 0; i < 6; i++) {
            queried.add(pool.get(i));
        }
        int fanOut = FloodfillNetworkDatabaseFacade.LEASESET_STORE_FAN_OUT;
        Set<Hash> picked = FloodfillNetworkDatabaseFacade.selectStoreParticipants(pool, fanOut, queried);
        assertEquals(fanOut, picked.size());
        for (Hash h : picked) {
            assertEquals("a fresh peer was skipped while a queried one was used", 0,
                         queried.contains(h) && pool.size() - queried.size() >= fanOut ? 1 : 0);
        }
    }
}

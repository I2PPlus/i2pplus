package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import net.i2p.data.Hash;
import net.i2p.router.networkdb.kademlia.SearchState;
import org.junit.Test;

/**
 * <p>Choosing the peers closest to the search key.
 *
 * <p>A search keeps the peers it has already asked, and when it needs to name
 * them back it wants the ones nearest the key it is searching for, measured by
 * the XOR metric the rest of Kademlia uses. The selection is a helper that takes
 * the set to choose from, so it can be pinned here without a running search: the
 * distances below are hand-built, one differing byte at a time, so the expected
 * order does not come from the comparator under test.
 *
 * @since 0.9.72+
 */
public class SearchStateClosestTest {

    /**
     * <p>Builds a fixture with no state of its own - every set the test selects
     * from is built inside the method that uses it.
     */
    public SearchStateClosestTest() {
    }

    /**
     * <p>A 32-byte hash whose first bytes are the given values and whose rest are
     * zero, so XOR distance is decided by the bytes written down at the call.
     *
     * @param first the leading bytes, in order
     * @return a 32-byte hash with those leading bytes and zeros after them
     */
    private static Hash hash(int... first) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        Arrays.fill(data, (byte) 0);
        for (int i = 0; i < first.length; i++)
            data[i] = (byte) first[i];
        return Hash.create(data);
    }

    /** <p>Everything is returned when the set is no larger than the maximum.</p> */
    @Test
    public void aSetWithinTheLimitIsReturnedWhole() {
        Hash target = hash(0);
        Set<Hash> peers = new HashSet<>(4);
        peers.add(hash(1));
        peers.add(hash(2));
        peers.add(hash(3));
        assertEquals(peers, SearchState.locked_getClosest(peers, 4, target));
        assertEquals(peers, SearchState.locked_getClosest(peers, 3, target));
    }

    /**
     * <p>The returned set is a copy: clearing it leaves the set that was chosen
     * from intact, because the caller holds a set the search itself is using.
     */
    @Test
    public void theResultIsACopy() {
        Hash target = hash(0);
        Set<Hash> peers = new HashSet<>(2);
        peers.add(hash(1));
        peers.add(hash(2));
        Set<Hash> closest = SearchState.locked_getClosest(peers, 2, target);
        closest.clear();
        assertEquals(2, peers.size());
    }

    /**
     * <p>Only the nearest ones are returned, and they are the nearest by the XOR
     * metric: the target is zero, so distance is the hash's own leading byte, and
     * 0x80 is the furthest of the four even though it is the smallest signed byte.
     */
    @Test
    public void theNearestPeersAreChosen() {
        Hash target = hash(0);
        Hash near = hash(1);
        Hash middle = hash(0x7f);
        Hash far = hash(0x80);
        Hash furthest = hash(0xff);
        Set<Hash> peers = new HashSet<>(4);
        peers.add(furthest);
        peers.add(far);
        peers.add(near);
        peers.add(middle);
        Set<Hash> closest = SearchState.locked_getClosest(peers, 2, target);
        assertEquals(2, closest.size());
        assertTrue(closest.contains(near));
        assertTrue(closest.contains(middle));
        assertFalse(closest.contains(far));
        assertFalse(closest.contains(furthest));
    }

    /**
     * <p>Distance is byte by byte, big-endian, so a peer that differs later is
     * nearer than one that differs in the first byte, and a later byte breaks the
     * tie between two that differ in the same earlier byte.
     */
    @Test
    public void distanceIsMeasuredFromTheFirstDifferingByte() {
        Hash target = hash(0);
        Hash laterByte = hash(0, 0, 0xff);
        Hash firstByteLow = hash(1, 0, 0);
        Hash tieA = hash(2, 1);
        Hash tieB = hash(2, 2);
        Set<Hash> peers = new HashSet<>(4);
        peers.add(tieB);
        peers.add(firstByteLow);
        peers.add(tieA);
        peers.add(laterByte);
        Set<Hash> closest = SearchState.locked_getClosest(peers, 3, target);
        assertTrue(closest.contains(laterByte));
        assertTrue(closest.contains(firstByteLow));
        assertTrue(closest.contains(tieA));
        assertFalse(closest.contains(tieB));
    }

    /**
     * <p>The set given is the set chosen from - the helper does not reach past
     * its arguments for a set of its own, so a caller holding a different set of
     * peers gets peers out of that one.
     */
    @Test
    public void theArgumentIsWhatGetsChosenFrom() {
        Hash target = hash(0);
        Set<Hash> peers = new HashSet<>(3);
        peers.add(hash(1));
        peers.add(hash(2));
        peers.add(hash(3));
        Set<Hash> closest = SearchState.locked_getClosest(peers, 1, target);
        assertEquals(1, closest.size());
        assertTrue(peers.containsAll(closest));
        assertEquals(hash(1), closest.iterator().next());
    }

    /** <p>Asking for none returns none, and asking for all of them returns all.</p> */
    @Test
    public void zeroReturnsNothing() {
        Hash target = hash(0);
        Set<Hash> peers = new HashSet<>(2);
        peers.add(hash(1));
        peers.add(hash(2));
        assertTrue(SearchState.locked_getClosest(peers, 0, target).isEmpty());
        Set<Hash> all = SearchState.locked_getClosest(peers, 9, target);
        assertEquals(2, all.size());
        Iterator<Hash> iter = all.iterator();
        while (iter.hasNext())
            assertTrue(peers.contains(iter.next()));
    }
}

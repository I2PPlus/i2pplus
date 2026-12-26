package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import net.i2p.data.Hash;
import org.junit.Test;

/**
 * <p>A floodfill selection walks the candidates nearest the key and fills its
 * slots from the front of each tier, {@link FloodfillPeerSelector#walkLimit}
 * and {@link FloodfillPeerSelector#fillTiers}.
 * <p>
 * A LeaseSet is held only by the floodfills nearest the destination's own
 * hash, so which peers a lookup asks decides whether the destination resolves.
 * A selection that walked the whole candidate list and shuffled each tier
 * before filling its slots did neither: on a live router one selection walked
 * 1,673 candidates, found 2 of them GOOD, and drew the other 14 slots at
 * random from the 963 OK floodfills. Its LeaseSet lookups then reported live
 * destinations as missing - 29,022 failed against 42,082 matched - while the
 * RouterInfo lookups that any peer can answer kept working, which is why the
 * address book read as though the network had gone down.
 * <p>
 * The bound is also the hot-path fix: six selections a second over 1,673
 * candidates is a classification of ten thousand peers a second, for sixteen
 * of whom get asked.
 *
 * @since 0.9.72+
 */
public class FloodfillSelectionOrderTest {

    /**
     * <p>Test case carrying the selection-order cases. Every case hands lists of
     * hashes to a static helper, so the instance holds no state and needs no
     * router.
     */
    public FloodfillSelectionOrderTest() {
    }

    /**
     * <p>A floodfill hash distinguished only by its first byte, so a case can
     * name the peers by distance and assert on the order they come back in.
     *
     * @param id the first byte of the hash, used to tell the peers apart
     * @return a fresh 32-byte hash, never shared with another caller
     */
    private static Hash peer(char id) {
        byte[] data = new byte[Hash.HASH_LENGTH];
        data[0] = (byte) id;
        data[1] = (byte) 0x5a;
        return Hash.create(data);
    }

    /**
     * <p>A run of {@code n} peers, nearest first, for filling a tier.
     *
     * @param first the first character of the range naming these peers
     * @param n how many peers to build
     * @return the peers, in the order a walk in XOR order would produce
     */
    private static List<Hash> tier(char first, int n) {
        List<Hash> rv = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            rv.add(peer((char) (first + i)));
        }
        return rv;
    }

    /**
     * <p>The walk covers two candidates per slot the search has to fill, so a
     * 16-slot search examines 32 of 1,673 candidates and not the whole list.
     */
    @Test
    public void testTheWalkCoversTwoCandidatesPerSlot() {
        assertEquals(32, FloodfillPeerSelector.walkLimit(16, 1673));
        assertEquals(68, FloodfillPeerSelector.walkLimit(34, 1673));
    }

    /**
     * <p>A search asking very few peers still examines five candidates, so one
     * refused by an age or capability gate does not leave the search with
     * nobody to ask.
     */
    @Test
    public void testTheWalkNeverStopsBeforeFiveCandidates() {
        assertEquals(5, FloodfillPeerSelector.walkLimit(2, 1673));
        assertEquals(5, FloodfillPeerSelector.walkLimit(0, 1673));
    }

    /**
     * <p>The walk cannot run past the candidates there are, so a router that
     * knows three floodfills examines three and not the floor of five.
     */
    @Test
    public void testTheWalkIsCappedByTheCandidates() {
        assertEquals(3, FloodfillPeerSelector.walkLimit(16, 3));
        assertEquals(0, FloodfillPeerSelector.walkLimit(16, 0));
    }

    /**
     * <p>The slots left once the GOOD tier is spent go to the nearest OK peers,
     * in tier order: the first peers of the OK tier, not a sample of it.
     */
    @Test
    public void testLeftoverSlotsGoToTheNearestOkPeers() {
        List<Hash> good = Collections.singletonList(peer('g'));
        List<Hash> ok = tier('o', 20);
        List<Hash> bad = tier('b', 5);
        List<Hash> rv = FloodfillPeerSelector.fillTiers(good, ok, bad, 5);
        assertEquals(Arrays.asList(peer('g'), peer('o'), peer('p'), peer('q'), peer('r')), rv);
    }

    /**
     * <p>The BAD tier is reached only once the OK tier is spent, so a healthy
     * near floodfill is never displaced by an unhealthy far one.
     */
    @Test
    public void testTheBadTierIsUsedOnlyAfterTheOkTierIsSpent() {
        List<Hash> ok = tier('o', 1);
        List<Hash> bad = tier('b', 4);
        List<Hash> rv = FloodfillPeerSelector.fillTiers(Collections.<Hash>emptyList(), ok, bad, 4);
        assertEquals(Arrays.asList(peer('o'), peer('b'), peer('c'), peer('d')), rv);
    }

    /**
     * <p>A GOOD tier that already fills the slots takes nothing from the tiers
     * below it, and the order the walk produced is kept.
     */
    @Test
    public void testAGoodTierThatFillsTheSlotsIsNotDiluted() {
        List<Hash> good = tier('g', 4);
        List<Hash> rv = FloodfillPeerSelector.fillTiers(good, tier('o', 9), tier('b', 9), 4);
        assertEquals(good, rv);
    }

    /**
     * <p>Fewer candidates than slots returns every one of them, still nearest
     * first - a short answer is not a shuffled or truncated one.
     */
    @Test
    public void testFewerPeersThanSlotsReturnsThemAll() {
        List<Hash> good = tier('g', 1);
        List<Hash> ok = tier('o', 2);
        List<Hash> bad = tier('b', 1);
        List<Hash> rv = FloodfillPeerSelector.fillTiers(good, ok, bad, 16);
        assertEquals(4, rv.size());
        assertEquals(Arrays.asList(peer('g'), peer('o'), peer('p'), peer('b')), rv);
    }

    /**
     * <p>The tiers are not modified by filling from them, so the selection's
     * tally and the last-resort rotation tier still see what the walk built.
     */
    @Test
    public void testFillingLeavesTheTiersIntact() {
        List<Hash> ok = tier('o', 3);
        List<Hash> copy = new ArrayList<>(ok);
        List<Hash> none = Collections.emptyList();
        FloodfillPeerSelector.fillTiers(none, ok, none, 16);
        assertEquals(copy, ok);
        assertTrue(FloodfillPeerSelector.fillTiers(none, none, none, 16).isEmpty());
    }
}

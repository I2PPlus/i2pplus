package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>The query cooldown may not thin out the floodfills nearest the key,
 * {@link FloodfillPeerSelector#rotateOut(long, int, int)}.
 * <p>
 * Floodfill selection skips a peer this router queried inside the cooldown
 * window, so concurrent searches do not all beat on the same floodfill. A
 * LeaseSet, though, is held only by the floodfills nearest the destination's
 * own hash, so once the skip reaches those peers a lookup fails for a live
 * destination while the answer sits on the one peer being refused. On a live
 * router the skip held back 211 floodfills a selection and handed back 13 when
 * nothing fresher could fill the slots, and two searches for the same key 8
 * seconds apart queried 24 and 8 peers with nothing in common - the 24-peer
 * search failed, the 8-peer one found the LeaseSet in 418 ms. Whether a
 * destination resolved came down to which floodfills happened to be quiet.
 * <p>
 * The rule keeps the load-spreading where it is worth having: the rotation may
 * thin out the tail of the XOR order, past the point where the search already
 * has one askable peer per slot in hand.
 *
 * @since 0.9.72+
 */
public class FloodfillRotationHeadTest {

    /**
     * <p>Test case carrying the rotation-head cases. Every case hands three
     * numbers to a static helper, so the instance holds no state and needs no
     * router.
     */
    public FloodfillRotationHeadTest() {
    }

    /**
     * <p>A cooling floodfill inside the protected head stays askable: the
     * search has fewer nearer peers that could answer than it has slots, so
     * this peer is the only place the answer can come from.
     */
    @Test
    public void testACoolingPeerInsideTheHeadIsNotRotatedOut() {
        assertFalse(FloodfillPeerSelector.rotateOut(System.currentTimeMillis() + 5000L, 3, 16));
    }

    /**
     * <p>One askable peer short of the head is still short - the boundary is
     * the head size itself, not one less.
     */
    @Test
    public void testTheLastSlotOfTheHeadIsStillProtected() {
        assertFalse(FloodfillPeerSelector.rotateOut(System.currentTimeMillis() + 5000L, 15, 16));
    }

    /**
     * <p>Once every slot has a nearer peer that could answer it, a cooling
     * peer further from the key is rotated out and the load is spread.
     */
    @Test
    public void testACoolingPeerPastTheHeadIsRotatedOut() {
        assertTrue(FloodfillPeerSelector.rotateOut(System.currentTimeMillis() + 5000L, 16, 16));
        assertTrue(FloodfillPeerSelector.rotateOut(System.currentTimeMillis() + 5000L, 211, 16));
    }

    /**
     * <p>A peer with no cooldown running is never rotated out, however deep in
     * the XOR order it sits - the nearest askable peers are always used before
     * the search reaches further out.
     */
    @Test
    public void testAPeerNotCoolingDownIsNeverRotatedOut() {
        assertFalse(FloodfillPeerSelector.rotateOut(0L, 211, 16));
        assertFalse(FloodfillPeerSelector.rotateOut(0L, 0, 16));
    }

    /**
     * <p>Only 0 means "not cooling down". The facade reports 0 once a deadline
     * passes, so a positive value - even one already in the past - is a
     * cooldown still being honoured, and a helper that treated a stale
     * deadline as no cooldown would rotate the peer in on top of the search
     * that is still waiting for its reply.
     */
    @Test
    public void testOnlyZeroMeansNoCooldown() {
        assertTrue(FloodfillPeerSelector.rotateOut(System.currentTimeMillis() - 1L, 211, 16));
    }
}

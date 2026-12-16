package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import net.i2p.data.LeaseSet2;

import org.junit.Test;

/**
 * <p>When a floodfill that pushed us an older LeaseSet gets our newer one back, and
 * when it does not.
 * <p>The store path used to treat every refused store the same: ack the sender, drop
 * the entry, say nothing. A floodfill left holding a stale copy keeps answering later
 * searches with it, and nothing catches it up until the destination publishes again.
 * But 340 of every 341 refusals measured live on 2026-12-16 were <em>equal</em>
 * copies - the same generation arriving over every edge of the closest-to-key set -
 * and answering those would have doubled the fanout of a storm that was already
 * running 300 deliveries a second for one destination.
 * <p>So the send is gated twice: only for a peer that is strictly behind, and only
 * once per generation we have told it about.
 *
 * @since 0.9.72+
 */
public class KademliaStaleStorePushTest {

    /** <p>Runs the static gates; they hold no state. */
    public KademliaStaleStorePushTest() {}

    /** <p>A peer we have never told about the entry is due to be told. */
    @Test
    public void anUntoldPeerIsDue() {
        assertTrue(FloodfillNetworkDatabaseFacade.pushIsDue(null, 1_700_000_000_000L));
    }

    /**
     * <p>The same generation, told already, is not due again. This is the bound that
     * keeps a peer pushing one stale copy hundreds of times a second from being
     * answered hundreds of times.
     */
    @Test
    public void theSameGenerationIsNotToldTwice() {
        long published = 1_700_000_000_000L;
        assertFalse(FloodfillNetworkDatabaseFacade.pushIsDue(Long.valueOf(published), published));
    }

    /**
     * <p>Our copy moving to a new generation reopens the send: the date recorded is
     * the generation we told the peer about, not the time we told it.
     */
    @Test
    public void aNewerGenerationReopensTheSend() {
        long told = 1_700_000_000_000L;
        assertTrue(FloodfillNetworkDatabaseFacade.pushIsDue(Long.valueOf(told), told + 60 * 60 * 1000L));
    }

    /**
     * <p>The fork the job decides on: an equal incoming copy is an echo and gets
     * nothing, an older one is a stale peer and gets our copy. Both are refused stores
     * - the difference is only in which date is newer.
     */
    @Test
    public void anEqualCopyIsAnEchoAndAnOlderOneAStalePeer() {
        long now = 1_700_000_000_000L;
        LeaseSet2 held = ls2(now - 5 * 60 * 1000L);
        assertFalse(KademliaNetworkDatabaseFacade.isNewer(held, ls2(now - 5 * 60 * 1000L)));
        assertTrue(KademliaNetworkDatabaseFacade.isNewer(held, ls2(now - 20 * 60 * 1000L)));
        // A peer ahead of us is never answered either.
        assertFalse(KademliaNetworkDatabaseFacade.isNewer(held, ls2(now - 60 * 1000L)));
    }

    /** <p>The bounds exist and are bounded: a cap of zero would push nothing at all. */
    @Test
    public void theTrackIsBounded() {
        assertTrue(FloodfillNetworkDatabaseFacade.STALE_PUSH_MAX_KEYS > 0);
        assertTrue(FloodfillNetworkDatabaseFacade.STALE_PUSH_MAX_PEERS > 0);
        // Leases run for minutes; a generation older than an hour cannot be worth
        // pushing, and a longer window would only grow the map.
        assertTrue(FloodfillNetworkDatabaseFacade.STALE_PUSH_MS >= 10 * 60 * 1000L);
        assertTrue(FloodfillNetworkDatabaseFacade.STALE_PUSH_MS <= 60 * 60 * 1000L);
    }

    /** <p>A LeaseSet2 published at {@code published}. */
    private static LeaseSet2 ls2(long published) {
        LeaseSet2 ls2 = new LeaseSet2();
        ls2.setPublished(published);
        return ls2;
    }
}

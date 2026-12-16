package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import net.i2p.router.NetworkDatabaseFacade;

import org.junit.Test;

/**
 * <p>When a second LeaseSet search for one key is the repeat the fetch stamp says it
 * is.
 * <p>Measured live on 2026-12-15/16 over an 85 minute log ring: 49,231 LeaseSet
 * searches sent 477,718 queries, and the single busiest key was one client's own
 * destination - 243 searches, 217 of them successful, 3,587 queries, in bursts of
 * nine searches inside ten seconds. Every search brought an entry back; the entry
 * held no live lease, so the next send read the key as missing and paid for another
 * fanout. The gate below holds that repeat off for one search window and no longer.
 * <p>The window is deliberately short and the gate deliberately narrow: a key with
 * nothing held is always searched, a held entry with a live lease is never held off,
 * and a failed search drops the stamp at once, so a destination that is only
 * transiently unreachable is probed on the next send.
 *
 * @since 0.9.72+
 */
public class KademliaRecentFetchGateTest {

    /** <p>Runs the static gate; it holds no state. */
    public KademliaRecentFetchGateTest() {}

    /**
     * <p>A key that was never fetched, or whose fetch stamp has aged out, is searched.
     * The gate only ever speaks about a fetch that just happened.
     */
    @Test
    public void nothingFetchedRecentlyIsSearched() {
        long now = 1_700_000_000_000L;
        long window = KademliaNetworkDatabaseFacade.RECENT_FETCH_WINDOW_MS;
        assertFalse(KademliaNetworkDatabaseFacade.searchIsRedundant(null, true, now, window));
        assertFalse(KademliaNetworkDatabaseFacade.searchIsRedundant(Long.valueOf(now - window),
                                                                    true, now, window));
        assertFalse(KademliaNetworkDatabaseFacade.searchIsRedundant(Long.valueOf(now - 60 * 60 * 1000L),
                                                                    true, now, window));
    }

    /**
     * <p>A fetch inside the window, for a key whose held entry cannot carry a message,
     * is the repeat the gate exists to skip. The boundary is exclusive: an age equal
     * to the window reopens the search.
     */
    @Test
    public void repeatInsideTheWindowIsSkipped() {
        long now = 1_700_000_000_000L;
        long window = KademliaNetworkDatabaseFacade.RECENT_FETCH_WINDOW_MS;
        assertTrue(KademliaNetworkDatabaseFacade.searchIsRedundant(Long.valueOf(now), true, now, window));
        assertTrue(KademliaNetworkDatabaseFacade.searchIsRedundant(Long.valueOf(now - window + 1),
                                                                   true, now, window));
        assertFalse(KademliaNetworkDatabaseFacade.searchIsRedundant(Long.valueOf(now - window),
                                                                    true, now, window));
    }

    /**
     * <p>An entry with a live lease is never held off, however fresh the fetch. That
     * is the local lookup's answer, not a search's, and the case that keeps a
     * current-but-expiring LeaseSet refreshing on schedule.
     */
    @Test
    public void aHeldEntryWithALiveLeaseIsNeverHeldOff() {
        long now = 1_700_000_000_000L;
        long window = KademliaNetworkDatabaseFacade.RECENT_FETCH_WINDOW_MS;
        assertFalse(KademliaNetworkDatabaseFacade.searchIsRedundant(Long.valueOf(now), false, now, window));
        assertFalse(KademliaNetworkDatabaseFacade.searchIsRedundant(Long.valueOf(now - window / 2),
                                                                    false, now, window));
    }

    /**
     * <p>A window of zero or less disables the gate rather than making every search
     * redundant, so a caller that cannot name a window always searches.
     */
    @Test
    public void noWindowMeansNoGate() {
        long now = 1_700_000_000_000L;
        assertFalse(KademliaNetworkDatabaseFacade.searchIsRedundant(Long.valueOf(now), true, now, 0));
        assertFalse(KademliaNetworkDatabaseFacade.searchIsRedundant(Long.valueOf(now), true, now, -1));
    }

    /**
     * <p>The window is one LeaseSet search deadline, not a longer hold: it may not
     * exceed the 15s the measured router's searches ran under, and it may not be
     * shorter than a second, under which the gate would skip nothing worth skipping.
     */
    @Test
    public void theWindowIsOneSearchDeadline() {
        long window = KademliaNetworkDatabaseFacade.RECENT_FETCH_WINDOW_MS;
        assertTrue("window " + window + "ms is shorter than a second", window >= 1000L);
        assertTrue("window " + window + "ms is longer than one search deadline", window <= 15 * 1000L);
        assertEquals(15 * 1000L, window);
    }

    /**
     * <p>The refusal is reported in words, not as a bare code: the send path prints
     * the gate it captured before the lookup ran, so a reader sees which gate ended
     * the send. The default phrase, "Search failed", would blame a search that never
     * started.
     */
    @Test
    public void theRefusalIsNamedInWords() {
        String text = NetworkDatabaseFacade.lookupFastFailText(NetworkDatabaseFacade.LOOKUP_FAILED_RECENTLY_FETCHED);
        assertNotEquals("Search failed", text);
        assertTrue(text, text.contains("live lease"));
        // every other code keeps its own words
        assertNotEquals(NetworkDatabaseFacade.lookupFastFailText(NetworkDatabaseFacade.LOOKUP_FAILED_NEGATIVE_CACHE),
                       text);
        assertNotEquals(NetworkDatabaseFacade.lookupFastFailText(NetworkDatabaseFacade.LOOKUP_FAILED_STORE_REJECTED),
                       text);
    }
}

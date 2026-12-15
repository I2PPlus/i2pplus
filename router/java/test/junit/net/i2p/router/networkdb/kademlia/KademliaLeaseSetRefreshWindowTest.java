package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import org.junit.Test;

/**
 * <p>When a remote LeaseSet gets re-fetched, and which lookups put it in the set
 * that the refresh loop walks.
 * <p>
 * The router does refresh LeaseSets it is using before they expire - a pass every
 * 150s re-fetches every tracked destination, and a proactive branch fires inside a
 * window before the earliest lease dies. Both halves failed on a live router on
 * 2026-12-15. The window was 90s against a 150s pass, so a LeaseSet 120s from
 * expiry was inside the window at one pass and past expiry at the next. And the
 * tracking that feeds the pass sat below the currency check in
 * {@code lookupLeaseSetLocally()}, so the moment every lease in an entry passed its
 * end date the lookup returned null, recorded nothing, the loop dropped the
 * destination after 150s of silence, and nothing refreshed the expired entry again.
 * <p>
 * The consequence was measured: postman's LeaseSet held 3 dead leases for minutes,
 * 524 sends to it failed with status 20, and an IRC session through it died and
 * reconnected every few minutes, each reconnect waiting on a reactive search that
 * reported nothing three times over 79s before one finally landed.
 *
 * @since 0.9.72+
 */
public class KademliaLeaseSetRefreshWindowTest {

    /** <p>Runs the decision helpers; they hold no state. */
    public KademliaLeaseSetRefreshWindowTest() {}

    /**
     * <p>The proactive window must be wider than the spacing of the pass that reads
     * it, or a LeaseSet can cross the whole window between two passes and expire
     * unrefreshed. The measured miss was a LeaseSet 120s from expiry against the
     * 90s window this held.
     */
    @Test
    public void theProactiveWindowIsWiderThanThePassSpacing() {
        assertTrue("window " + KademliaNetworkDatabaseFacade.PROACTIVE_REFRESH_THRESHOLD +
                   " pass " + KademliaNetworkDatabaseFacade.LOCAL_LEASESET_REFRESH_INTERVAL,
                   KademliaNetworkDatabaseFacade.PROACTIVE_REFRESH_THRESHOLD
                   > KademliaNetworkDatabaseFacade.LOCAL_LEASESET_REFRESH_INTERVAL);
        long measured = 120 * 1000L;
        assertTrue("120s to expiry missed the window",
                   KademliaNetworkDatabaseFacade.leaseSetExpiresTooSoon(
                       measured, KademliaNetworkDatabaseFacade.PROACTIVE_REFRESH_THRESHOLD));
    }

    /** <p>Inside the window, refresh; outside it, leave the entry to the next access.</p> */
    @Test
    public void theWindowHasBothEdges() {
        long window = KademliaNetworkDatabaseFacade.PROACTIVE_REFRESH_THRESHOLD;
        assertTrue(KademliaNetworkDatabaseFacade.leaseSetExpiresTooSoon(1, window));
        assertTrue(KademliaNetworkDatabaseFacade.leaseSetExpiresTooSoon(window - 1, window));
        // exactly on the edge is not inside it
        assertFalse(KademliaNetworkDatabaseFacade.leaseSetExpiresTooSoon(window, window));
        assertFalse(KademliaNetworkDatabaseFacade.leaseSetExpiresTooSoon(window + 1, window));
        assertFalse(KademliaNetworkDatabaseFacade.leaseSetExpiresTooSoon(60 * 60 * 1000L, window));
    }

    /**
     * <p>An entry already past its earliest lease is not this branch's case: the
     * pass re-fetches every tracked LeaseSet whatever its date, so the expired one
     * is covered as long as it is still tracked - which is what the tracking fix is
     * for. Returning false here keeps the two branches from both firing.
     */
    @Test
    public void anAlreadyExpiredLeaseSetIsNotTheProactiveBranch() {
        long window = KademliaNetworkDatabaseFacade.PROACTIVE_REFRESH_THRESHOLD;
        assertFalse(KademliaNetworkDatabaseFacade.leaseSetExpiresTooSoon(0, window));
        assertFalse(KademliaNetworkDatabaseFacade.leaseSetExpiresTooSoon(-1, window));
        assertFalse(KademliaNetworkDatabaseFacade.leaseSetExpiresTooSoon(-60_000, window));
    }

    /**
     * <p>A zero or negative window disables the proactive branch rather than making
     * it always true, and the shipped window is a real one: a LeaseSet's leases run
     * tens of minutes, so four minutes is a small fraction of a lease's life and
     * still leaves the propagation time a remote lookup needs.
     */
    @Test
    public void aZeroWindowDisablesTheBranch() {
        assertFalse(KademliaNetworkDatabaseFacade.leaseSetExpiresTooSoon(60_000, 0));
        assertFalse(KademliaNetworkDatabaseFacade.leaseSetExpiresTooSoon(60_000, -1));
        assertEquals(4 * 60 * 1000L, KademliaNetworkDatabaseFacade.PROACTIVE_REFRESH_THRESHOLD);
    }

    /**
     * <p>Only a client sub-NetDb holds LeaseSets the refresh loop owns, and a
     * LeaseSet we publish ourselves is refreshed by the republish job - tracking it
     * here would have the loop search for our own destination.
     */
    @Test
    public void onlyRemoteLookupsOnAClientNetDbAreTracked() {
        assertTrue(KademliaNetworkDatabaseFacade.tracksLeaseSetLookup(true, false));
        assertFalse(KademliaNetworkDatabaseFacade.tracksLeaseSetLookup(true, true));
        assertFalse(KademliaNetworkDatabaseFacade.tracksLeaseSetLookup(false, false));
        assertFalse(KademliaNetworkDatabaseFacade.tracksLeaseSetLookup(false, true));
    }

    /**
     * <p>The ratchet on the placement fix: whether a lookup is tracked may not depend
     * on what the stored entry looks like. A third argument - currency, expiry, or
     * the LeaseSet itself - is the gate that made an expired destination invisible
     * to the refresh loop, and it is what this pins out.
     *
     * @throws NoSuchMethodException if {@code tracksLeaseSetLookup} no longer takes
     *                               exactly two booleans, which is the ratchet
     *                               noticing a currency gate being added back
     * @since 0.9.72+
     */
    @Test
    public void trackingTakesNoNoticeOfTheEntryState() throws NoSuchMethodException {
        Method m = KademliaNetworkDatabaseFacade.class
                       .getDeclaredMethod("tracksLeaseSetLookup", boolean.class, boolean.class);
        assertEquals("parameters: " + m.getParameterCount(), 2, m.getParameterCount());
        assertTrue("must stay reachable for tests",
                   Modifier.isStatic(m.getModifiers()) && !Modifier.isPrivate(m.getModifiers()));
    }
}

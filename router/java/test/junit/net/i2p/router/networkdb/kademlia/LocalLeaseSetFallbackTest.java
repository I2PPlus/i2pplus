package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <p>Pins the client sub-NetDb local-destination LeaseSet fallback contract:
 * a miss for a destination we host must consult the main NetDb (where
 * publish() mirrors the copy) and must never launch a client-facade remote
 * search that can only fail and poison the outbound send cooldown.
 */
public class LocalLeaseSetFallbackTest {

    /**
     * <p>JUnit fixture object; every test calls a static gate directly, so the
     * instance itself carries no state.
     */
    public LocalLeaseSetFallbackTest() {
    }

    /** <p>A client sub-NetDb miss for a destination we host is answered by the
     * main NetDb, where publish() mirrors the copy. */
    @Test
    public void clientDbLocalDestMissFallsBackToMain() {
        assertTrue(KademliaNetworkDatabaseFacade.shouldFallbackLocalLookupToMain(true, true, false));
    }

    /** <p>A client sub-NetDb that holds the LeaseSet itself has no reason to
     * consult the main NetDb. */
    @Test
    public void clientDbLocalDestHitSkipsFallback() {
        assertFalse(KademliaNetworkDatabaseFacade.shouldFallbackLocalLookupToMain(true, true, true));
    }

    /** <p>A remote key stays isolated in the caller's sub-NetDb; consulting the
     * main NetDb for it would leak another client's destination. */
    @Test
    public void clientDbRemoteDestNeverFallsBack() {
        assertFalse(KademliaNetworkDatabaseFacade.shouldFallbackLocalLookupToMain(true, false, false));
    }

    /** <p>The main NetDb is the mirror target, so it has no one to fall back to. */
    @Test
    public void mainDbNeverFallsBack() {
        assertFalse(KademliaNetworkDatabaseFacade.shouldFallbackLocalLookupToMain(false, true, false));
        assertFalse(KademliaNetworkDatabaseFacade.shouldFallbackLocalLookupToMain(false, false, false));
    }

    /** <p>A client facade never searches the network for a key we host - the
     * answer is in the main NetDb, and a failed search poisons the outbound
     * send cooldown. */
    @Test
    public void clientDbLocalDestFailsWithoutRemoteSearch() {
        assertTrue(KademliaNetworkDatabaseFacade.shouldFailLocalWithoutRemoteSearch(true, true));
    }

    /** <p>A remote key on a client facade still gets its search. */
    @Test
    public void clientDbRemoteDestStillSearches() {
        assertFalse(KademliaNetworkDatabaseFacade.shouldFailLocalWithoutRemoteSearch(true, false));
    }

    /**
     * <p>This gate is the client sub-NetDb's alone: only the main NetDb holds a
     * LeaseSet we publish, so a client facade must not search the network for
     * one. The main NetDb has its own hosted gate, which reports
     * {@code LOOKUP_FAILED_HOSTED_NOT_PUBLISHED} - see
     * {@link KademliaNetworkDatabaseFacade#lookupFastFail}.
     */
    @Test
    public void hostedKeyGateBelongsToTheClientFacadeAlone() {
        assertFalse(KademliaNetworkDatabaseFacade.shouldFailLocalWithoutRemoteSearch(false, true));
        assertFalse(KademliaNetworkDatabaseFacade.shouldFailLocalWithoutRemoteSearch(false, false));
    }

    /**
     * <p>The fallback above only helps if the mirror actually happened. A client that
     * asks not to be published ({@code i2cp.dontPublishLeaseSet}, the HTTP proxy)
     * used to return before the mirror, so the main NetDb never held the copy and
     * every lookup of that key on the router that owns it failed: 52 of them for
     * the proxy's own destination in 2m40s, and the reply path to it died - one
     * packet was re-sent 130 times and a fetch through the proxy never got its
     * SYN-ACK back.
     */
    @Test
    public void hiddenLocalLeaseSetStillMirrorsToMain() {
        assertTrue(KademliaNetworkDatabaseFacade.shouldMirrorLocalLeaseSet(true, false));
    }

    /**
     * <p>A published destination is mirrored, as before.
     */
    @Test
    public void publishedLocalLeaseSetMirrorsToMain() {
        assertTrue(KademliaNetworkDatabaseFacade.shouldMirrorLocalLeaseSet(true, true));
    }

    /**
     * <p>Hiding a destination from floodfills does not hide it from this router, so
     * the publication flag must not reach the mirror decision at all.
     */
    @Test
    public void publicationNeverChangesTheMirror() {
        assertTrue(KademliaNetworkDatabaseFacade.shouldMirrorLocalLeaseSet(true, true) ==
                   KademliaNetworkDatabaseFacade.shouldMirrorLocalLeaseSet(true, false));
    }

    /**
     * <p>The main facade is already the mirror target, so it stores once.
     */
    @Test
    public void mainFacadeDoesNotMirrorToItself() {
        assertFalse(KademliaNetworkDatabaseFacade.shouldMirrorLocalLeaseSet(false, true));
        assertFalse(KademliaNetworkDatabaseFacade.shouldMirrorLocalLeaseSet(false, false));
    }
}

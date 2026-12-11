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

    @Test
    public void clientDbLocalDestMissFallsBackToMain() {
        assertTrue(KademliaNetworkDatabaseFacade.shouldFallbackLocalLookupToMain(true, true, false));
    }

    @Test
    public void clientDbLocalDestHitSkipsFallback() {
        assertFalse(KademliaNetworkDatabaseFacade.shouldFallbackLocalLookupToMain(true, true, true));
    }

    @Test
    public void clientDbRemoteDestNeverFallsBack() {
        assertFalse(KademliaNetworkDatabaseFacade.shouldFallbackLocalLookupToMain(true, false, false));
    }

    @Test
    public void mainDbNeverFallsBack() {
        assertFalse(KademliaNetworkDatabaseFacade.shouldFallbackLocalLookupToMain(false, true, false));
        assertFalse(KademliaNetworkDatabaseFacade.shouldFallbackLocalLookupToMain(false, false, false));
    }

    @Test
    public void clientDbLocalDestFailsWithoutRemoteSearch() {
        assertTrue(KademliaNetworkDatabaseFacade.shouldFailLocalWithoutRemoteSearch(true, true));
    }

    @Test
    public void clientDbRemoteDestStillSearches() {
        assertFalse(KademliaNetworkDatabaseFacade.shouldFailLocalWithoutRemoteSearch(true, false));
    }

    @Test
    public void mainDbAlwaysSearchesOnMiss() {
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

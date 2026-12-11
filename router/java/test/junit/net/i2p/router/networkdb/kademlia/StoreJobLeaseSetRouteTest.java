package net.i2p.router.networkdb.kademlia;

import static org.junit.Assert.assertEquals;

import net.i2p.data.DatabaseEntry;

import org.junit.Test;

/**
 * <p>Which tunnels carry a store for a LeaseSet.
 * <p>
 * This is the branch that decides whether widening our own LeaseSet's store
 * fan-out costs anonymity: a LeaseSet for a destination we host has to leave
 * through that destination's own client tunnels, garlic-wrapped as that client,
 * so every floodfill sees the identity the destination always uses. Sent out an
 * exploratory tunnel instead, eight stores on eight floodfills become eight
 * chances to tie that destination to this router's exploratory traffic.
 *
 * @since 0.9.72+
 */
public class StoreJobLeaseSetRouteTest {

    /**
     * <p>Declares the no-arg constructor the class would otherwise inherit, so
     * the test class itself is documented.
     *
     * @since 0.9.72+
     */
    public StoreJobLeaseSetRouteTest() {
    }

    /**
     * <p>A store issued by a client sub-NetDb is a store for a destination this
     * router hosts, and it goes out that destination's tunnels whatever the
     * LeaseSet form - plain, encrypted or meta.
     */
    @Test
    public void ourOwnLeaseSetLeavesThroughItsOwnClientTunnels() {
        assertEquals(StoreJob.StoreRoute.CLIENT,
                     StoreJob.leaseSetStoreRoute(true, true, DatabaseEntry.KEY_TYPE_LEASESET));
        assertEquals(StoreJob.StoreRoute.CLIENT,
                     StoreJob.leaseSetStoreRoute(true, true, DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2));
        assertEquals(StoreJob.StoreRoute.CLIENT,
                     StoreJob.leaseSetStoreRoute(true, true, DatabaseEntry.KEY_TYPE_META_LS2));
    }

    /**
     * <p>A store for our own destination issued from the main NetDb has no client
     * context to wrap it in, so it goes out an exploratory tunnel - the one
     * route that must not be the one our publishes take.
     */
    @Test
    public void aStoreFromTheMainFacadeGoesOutExploratory() {
        assertEquals(StoreJob.StoreRoute.EXPLORATORY,
                     StoreJob.leaseSetStoreRoute(false, true, DatabaseEntry.KEY_TYPE_LEASESET));
        assertEquals(StoreJob.StoreRoute.EXPLORATORY,
                     StoreJob.leaseSetStoreRoute(false, true, DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2));
    }

    /**
     * <p>A stranger's meta LS2 is wrapped and sent exploratory; a stranger's plain
     * or encrypted LeaseSet still goes out client tunnels, because the facade
     * that found it on a search has a client context to place it from.
     */
    @Test
    public void aRemoteLeaseSetKeepsTheUpstreamRoutes() {
        assertEquals(StoreJob.StoreRoute.WRAPPED_EXPLORATORY,
                     StoreJob.leaseSetStoreRoute(false, false, DatabaseEntry.KEY_TYPE_META_LS2));
        assertEquals(StoreJob.StoreRoute.CLIENT,
                     StoreJob.leaseSetStoreRoute(false, false, DatabaseEntry.KEY_TYPE_LEASESET));
        assertEquals(StoreJob.StoreRoute.CLIENT,
                     StoreJob.leaseSetStoreRoute(false, false, DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2));
    }
}

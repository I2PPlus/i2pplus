package net.i2p.router.dummy;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.Job;
import net.i2p.router.NetworkDatabaseFacade;
import net.i2p.router.RouterContext;

/**
 * <p>In-memory network database implementation for testing and development scenarios.
 * Provides basic router info storage and lookup functionality without persistence or network communication.
 */
public class DummyNetworkDatabaseFacade extends NetworkDatabaseFacade {
    /** <p>Routers this dummy database knows. */
    private final Map<Hash, RouterInfo> _routers;
    /** <p>The router context the facade belongs to. */
    private final RouterContext _context;
    /**
     * <p>Create an empty in-memory database; nothing is read from disk.
     *
     * @param ctx the router context, kept for callers that need the log or config
     */
    public DummyNetworkDatabaseFacade(RouterContext ctx) {
        _routers = Collections.synchronizedMap(new HashMap<>());
        _context = ctx;
    }

    /**
     * <p>Restart the network database, retaining the in-memory store.
     */
    @Override
    public void restart() { /* Intentionally empty - dummy implementation */ }
    /** <p>Shut down and release resources. */
    public void shutdown() { /* Intentionally empty - dummy implementation */ }
    /**
     * <p>Start the network database and register the local router info.
     */
    @Override
    public void startup() {
        RouterInfo info = _context.router().getRouterInfo();
        _routers.put(info.getIdentity().getHash(), info);
    }
    public DatabaseEntry lookupLocally(Hash key) { return null; }
    public DatabaseEntry lookupLocallyWithoutValidation(Hash key) { return null; }
    /**
     * <p>Look up a lease set in the network database.
     */
    @Override
    public void lookupLeaseSet(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs) { /* Intentionally empty - dummy implementation */ }
    public void lookupLeaseSet(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs, Hash fromLocalDest) { /* Intentionally empty - dummy implementation */ }
    public LeaseSet lookupLeaseSetLocally(Hash key) { return null; }
    public void lookupLeaseSetRemotely(Hash key, Hash fromLocalDest) { /* Intentionally empty - dummy implementation */ }
    @Override
    public void lookupLeaseSetRemotely(Hash key, Job onFindJob, Job onFailedLookupJob,
                                       long timeoutMs, Hash fromLocalDest) { /* Intentionally empty - dummy implementation */ }

    /**
     * <p>Look up a destination using the client's tunnels.
     */
    @Override
    public void lookupDestination(Hash key, Job onFinishedJob, long timeoutMs, Hash fromLocalDest) { /* Intentionally empty - dummy implementation */ }

    /**
     * <p>Look up a destination in the in-memory store.
     */
    @Override
    public Destination lookupDestinationLocally(Hash key) { return null; }

    /**
     * <p>Look up a router info in the network database.
     */
    @Override
    public void lookupRouterInfo(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs) {
        RouterInfo info = lookupRouterInfoLocally(key);
        if (info == null)
            _context.jobQueue().addJob(onFailedLookupJob);
        else
            _context.jobQueue().addJob(onFindJob);
    }
    /**
     * <p>Look up a router info in the in-memory store.
     */
    @Override
    public RouterInfo lookupRouterInfoLocally(Hash key) { return _routers.get(key); }
    /** <p>Publish a key to the network. */

    public void publish(LeaseSet localLeaseSet) { /* Intentionally empty - dummy implementation */ }
    /** <p>Publish a key to the network. */
    public void publish(RouterInfo localRouterInfo) { /* Intentionally empty - dummy implementation */ }
    /** <p>Store a key locally. */

    public LeaseSet store(Hash key, LeaseSet leaseSet) { return leaseSet; }
    /** <p>Store a key locally. */
    public RouterInfo store(Hash key, RouterInfo routerInfo) {
        return _routers.put(key, routerInfo);
    }
    /** <p>Remove a key from publication. */

    public void unpublish(LeaseSet localLeaseSet) { /* Intentionally empty - dummy implementation */ }
//** <p>Access the stored lease set. */
    public void accessLeaseSet(Hash key) { /* Intentionally empty - dummy implementation */ }
    /** <p>Remove a lease set from tracking. */
    public void removeLeaseSetFromTracking(Hash key) { /* Intentionally empty - dummy implementation */ }
    /** <p>Record a lookup failure. */

    public void fail(Hash dbEntry) {
        _routers.remove(dbEntry);
    }
    public Set<Hash> getAllRouters() { return new HashSet<>(_routers.keySet()); }
    public Set<Hash> findNearestRouters(Hash key, int maxNumRouters, Set<Hash> peersToIgnore) { return getAllRouters(); }
}

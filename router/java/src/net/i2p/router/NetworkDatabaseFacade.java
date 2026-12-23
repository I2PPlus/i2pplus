package net.i2p.router;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.io.IOException;
import java.io.Writer;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import net.i2p.data.BlindData;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.router.RouterInfo;
import net.i2p.router.networkdb.reseed.ReseedChecker;

/**
 * <p>
 * Abstract interface for I2P network database operations. Provides router info and lease set lookup, storage, and search functionality for peer discovery and routing.
 */
public abstract class NetworkDatabaseFacade implements Service {

    /**
     * <p>The abstract facade holds no state of its own; subclasses initialize
     * themselves through their own constructors.
     */
    protected NetworkDatabaseFacade() {}

    /**
     * <p>Return the RouterInfo structures for the routers closest to the given key.
     * At most maxNumRouters will be returned.
     *
     * @param key the hash to measure Kademlia distance from, normally our own router hash
     * @param maxNumRouters The maximum number of routers to return
     * @param peersToIgnore Hash of routers not to include
     * @return set of router hashes closest to the key
     */
    public abstract Set<Hash> findNearestRouters(Hash key, int maxNumRouters, Set<Hash> peersToIgnore);

    /**
     * <p>Lookup a database entry locally.
     *
     * @param key the hash of the RouterInfo or LeaseSet to look up
     * @return RouterInfo, LeaseSet, or null
     * @since 0.8.3
     */
    public abstract DatabaseEntry lookupLocally(Hash key);

    /**
     * <p>Not for use without validation.
     *
     * @param key the hash of the RouterInfo or LeaseSet to look up
     * @return RouterInfo, LeaseSet, or null, NOT validated
     * @since 0.9.38
     */
    public abstract DatabaseEntry lookupLocallyWithoutValidation(Hash key);

    /**
     * <p>Return value of the Kademlia facade's leaseSetLookupFastFail() when the
     * lookup reaches the network: the failure, if any, came from the search
     * itself and took the whole timeout to say so.
     *
     * @since 0.9.72+
     */
    public static final int LOOKUP_SEARCH_STARTED = 0;

    /**
     * <p>Return value when the NetDb was not ready, so the failure callback ran at
     * once and no entry was ever consulted.
     *
     * @since 0.9.72+
     */
    public static final int LOOKUP_FAILED_NOT_INITIALIZED = 1;

    /**
     * <p>Return value when a client sub-NetDb missed a destination this router
     * hosts. Only the main NetDb holds our own LeaseSet, so a remote search
     * could not answer it and was not started.
     *
     * @since 0.9.72+
     */
    public static final int LOOKUP_FAILED_LOCAL_NOT_STORED = 2;

    /**
     * <p>Return value when the key is held in the NetDb negative cache, so the
     * lookup was abandoned without asking any peer.
     *
     * @since 0.9.72+
     */
    public static final int LOOKUP_FAILED_NEGATIVE_CACHE = 3;

    /**
     * <p>Return value when the last LeaseSet fetched under this key failed store
     * validation, so fetching it again would only be refused again. Set by the
     * sender, not by the facade: the rejection is recorded when the entry is
     * stored, and the lookup is skipped before it is asked.
     *
     * @since 0.9.72+
     */
    public static final int LOOKUP_FAILED_STORE_REJECTED = 4;

    /**
     * <p>Return value when a search under this key fetched an entry moments ago and
     * what it brought back has no live lease in it, so asking the network again
     * inside the search's own window would return the same entry. The entry is kept
     * in the store and the next window searches again - a destination that
     * republishes is picked up on the following pass.
     *
     * @since 0.9.72+
     */
    public static final int LOOKUP_FAILED_RECENTLY_FETCHED = 5;

    /**
     * <p>Return value when the main NetDb missed a destination this router hosts.
     * We are the only publisher of that LeaseSet, so the network holds nothing but
     * a copy we published - and the leases in a copy older than our own store name
     * tunnels we no longer have. The lookup is answered by the republish job, not
     * by a search.
     *
     * @since 0.9.72+
     */
    public static final int LOOKUP_FAILED_HOSTED_NOT_PUBLISHED = 6;

    /**
     * <p>Plain words for one of the {@code LOOKUP_*} codes, for the log line that
     * reports a failed LeaseSet lookup. A reader skimming the log has no source
     * open, so the code is never printed on its own.
     *
     * @param code one of the {@code LOOKUP_*} constants
     * @return a phrase naming why the lookup ended, capitalized to follow an
     *         {@code -> } arrow, never null
     * @since 0.9.72+
     */
    public static String lookupFastFailText(int code) {
        switch (code) {
            case LOOKUP_FAILED_NOT_INITIALIZED: return "NetDb not started";
            case LOOKUP_FAILED_LOCAL_NOT_STORED: return "Locally hosted LeaseSet not in this NetDb";
            case LOOKUP_FAILED_NEGATIVE_CACHE: return "Held in the negative cache";
            case LOOKUP_FAILED_STORE_REJECTED: return "Rejected by store validation";
            case LOOKUP_FAILED_RECENTLY_FETCHED: return "Fetched moments ago, holds no live lease";
            case LOOKUP_FAILED_HOSTED_NOT_PUBLISHED: return "Hosted here, nothing published";
            default: return "Search failed";
        }
    }

    /**
     * <p>Lookup a LeaseSet in the network database.
     *
     * @param key the destination hash whose LeaseSet is sought
     * @param onFindJob job to run on success
     * @param onFailedLookupJob job to run on failure
     * @param timeoutMs timeout in milliseconds
     */
    public abstract void lookupLeaseSet(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs);

    /**
     * <p>Lookup using the client's tunnels.
     *
     * @param key the destination hash whose LeaseSet is sought
     * @param onFindJob job to run on success
     * @param onFailedLookupJob job to run on failure
     * @param timeoutMs timeout in milliseconds
     * @param fromLocalDest use these tunnels for the lookup, or null for exploratory
     * @since 0.9.10
     */
    public abstract void lookupLeaseSet(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs, Hash fromLocalDest);

    /**
     * <p>Look up a LeaseSet in the local network database.
     *
     * @param key the destination hash whose LeaseSet is sought
     * @return the LeaseSet, or null if not found
     */
    public abstract LeaseSet lookupLeaseSetLocally(Hash key);
    /**
     * <p>Look up a RouterInfo in the network database.
     *
     * @param key the router hash whose RouterInfo is sought
     * @param onFindJob job to run on success
     * @param onFailedLookupJob job to run on failure
     * @param timeoutMs timeout in milliseconds
     */
    public abstract void lookupRouterInfo(Hash key, Job onFindJob, Job onFailedLookupJob, long timeoutMs);

    /**
     * <p>Request a fresh RouterInfo over the network, ignoring what is held locally.
     * <p>{@link #lookupRouterInfo} and the remote-lookup variants return the local
     * entry as soon as they find one, so a router holding a RouterInfo older than
     * the peer's hourly republish cannot renew it through any of them: the stale
     * entry is the answer, every time. This starts the search unconditionally.
     * The reply path merges a newer RouterInfo into the network database as usual,
     * and a peer that is gone is answered from the negative cache, so refreshing a
     * dead peer repeatedly stays cheap.
     * <p>The base implementation does nothing. Only a facade that can search the
     * network can refresh, and a caller must treat a refresh as a request, not a
     * promise.
     *
     * @param key the router hash to refresh, ignored if null
     * @param timeoutMs how long the search may run, in ms
     * @since 0.9.72+
     */
    public void refreshRouterInfo(Hash key, long timeoutMs) {}

    /**
     * <p>Look up a RouterInfo in the local network database.
     *
     * @param key the router hash whose RouterInfo is sought
     * @return the RouterInfo, or null if not found
     */
    public abstract RouterInfo lookupRouterInfoLocally(Hash key);

    /**
     * <p>Unconditionally lookup using the client's tunnels.
     * No success or failed jobs, no local lookup, no checks.
     * Use this to refresh a leaseset before expiration.
     *
     * @param key the destination hash whose LeaseSet is sought
     * @param fromLocalDest use these tunnels for the lookup, or null for exploratory
     * @since 0.9.25
     */
    public abstract void lookupLeaseSetRemotely(Hash key, Hash fromLocalDest);

    /**
     * <p>Unconditionally lookup using the client's tunnels.
     *
     * @param key the destination hash whose LeaseSet is sought
     * @param onFindJob may be null
     * @param onFailedLookupJob may be null
     * @param timeoutMs timeout in milliseconds
     * @param fromLocalDest use these tunnels for the lookup, or null for exploratory
     * @since 0.9.47
     */
    public abstract void lookupLeaseSetRemotely(Hash key, Job onFindJob, Job onFailedLookupJob,
                                       long timeoutMs, Hash fromLocalDest);

    /**
     * <p>Lookup using the client's tunnels
     * Succeeds even if LS validation fails due to unsupported sig type.
     *
     * @param key the destination hash whose LeaseSet is sought
     * @param onFinishedJob job to run on success
     * @param timeoutMs timeout in milliseconds
     * @param fromLocalDest use these tunnels for the lookup, or null for exploratory
     * @since 0.9.16
     */
    public abstract void lookupDestination(Hash key, Job onFinishedJob, long timeoutMs, Hash fromLocalDest);

    /**
     * <p>Lookup locally in netDB and in badDest cache
     * Succeeds even if LS validation failed due to unsupported sig type.
     *
     * @param key the destination hash to look up
     * @return the Destination, or null if it is not known or is cached as bad
     * @since 0.9.16
     */
    public abstract Destination lookupDestinationLocally(Hash key);

    /**
     * <p>Store a LeaseSet in the network database.
     *
     * @param key the destination hash to file the LeaseSet under
     * @param leaseSet the LeaseSet to store
     * @return the leaseSet if another leaseSet already existed at that key
     *
     * @throws IllegalArgumentException if the data is not valid
     */
    public abstract LeaseSet store(Hash key, LeaseSet leaseSet) throws IllegalArgumentException;

    /**
     * <p>Record access to a LeaseSet for refresh tracking.
     * Only tracks if we have tunnels built AND there's a hostname.
     *
     * @param key the destination hash of the LeaseSet that was used
     * @since 0.9.67
     */
    public abstract void accessLeaseSet(Hash key);

    /**
     * <p>Remove a LeaseSet from refresh tracking.
     * Call this after HostChecker completes to avoid unnecessary refreshes.
     *
     * @param key the destination hash of the LeaseSet to stop tracking
     * @since 0.9.67
     */
    public abstract void removeLeaseSetFromTracking(Hash key);

    /**
     * <p>Store a RouterInfo in the network database.
     *
     * @param key the router hash to file the RouterInfo under
     * @param routerInfo the RouterInfo to store
     * @return the routerInfo if another router already existed at that key
     *
     * @throws IllegalArgumentException if the data is not valid
     */
    public abstract RouterInfo store(Hash key, RouterInfo routerInfo) throws IllegalArgumentException;

    /**
     * <p>Store a DatabaseEntry in the network database.
     *
     * @param key the hash to file the entry under
     * @param entry the entry to store
     * @return the old entry if it already existed at that key
     * @throws IllegalArgumentException if the data is not valid
     * @since 0.9.16
     */
    public DatabaseEntry store(Hash key, DatabaseEntry entry) throws IllegalArgumentException {
        if (!entry.isLeaseSet()) {
            return store(key, (RouterInfo) entry);
        } else {
            return store(key, (LeaseSet) entry);
        }
    }

    /**
     * <p>Publish a RouterInfo to the network database.
     *
     * @param localRouterInfo the RouterInfo to publish
     * @throws IllegalArgumentException if the local router is not valid
     */
    public abstract void publish(RouterInfo localRouterInfo) throws IllegalArgumentException;

    /**
     * <p>Publish a LeaseSet to the network database.
     *
     * @param localLeaseSet the LeaseSet to publish
     */
    public abstract void publish(LeaseSet localLeaseSet);

    /**
     * <p>Unpublish a LeaseSet from the network database.
     *
     * @param localLeaseSet the LeaseSet to unpublish
     */
    public abstract void unpublish(LeaseSet localLeaseSet);

    /**
     * <p>Mark a database entry as failed.
     *
     * @param dbEntry the key of the entry to fail
     */
    public abstract void fail(Hash dbEntry);

    /**
     * <p>The last time we successfully published our RI.
     *
     * @return the timestamp, or 0
     * @since 0.9.9
     */
    public long getLastRouterInfoPublishTime() {return 0;}

    /**
     * <p>All known router hashes.
     *
     * @return set of router hashes
     */
    public abstract Set<Hash> getAllRouters();

    /**
     * <p>Number of known routers.
     *
     * @return the count, 0 in this do-nothing base implementation
     */
    public int getKnownRouters() {return 0;}

    /**
     * <p>Number of known LeaseSets.
     *
     * @return the count, 0 in this do-nothing base implementation
     */
    public int getKnownLeaseSets() {return 0;}

    /**
     * <p>Is the network database initialized?
     *
     * @return true if initialized
     */
    public boolean isInitialized() {return true;}

    /**
     * <p>Rescan the network database.
     */
    public void rescan() {}

    /** <p>Debug only - all user info moved to NetDbRenderer in router console. */
    public void renderStatusHTML(Writer out) throws IOException {}

    /**
     * <p>Debug overview stats: total keys, bucket count, per-bucket capacity
     * and fullest bucket size, as {keys, buckets, capacity, fullest}.
     * Null where the facade has no kademlia buckets.
     *
     * @return the stats, or null
     * @since 0.9.71
     */
    public long[] getDebugStats() {return null;}
    /**
     * <p>All known LeaseSets for display.
     *
     * @return set of LeaseSets, or empty
     */
    public Set<LeaseSet> getLeases() {return Collections.emptySet();}
    /**
     * <p>Public for NetDbRenderer in routerconsole.
     *
     * @return the set of known RouterInfos, empty in the base facade
     */
    public Set<RouterInfo> getRouters() {return Collections.emptySet();}
    /**
     * <p>The known client LeaseSets. Public for NetDbRenderer in routerconsole.
     *
     * @return the client leases
     * @since 0.9.64+
     */
    public Set<LeaseSet> getClientLeases() {return Collections.emptySet();}
    /**
     * <p>The known published LeaseSets. Public for NetDbRenderer in routerconsole.
     *
     * @return the published leases
     * @since 0.9.64+
     */
    public Set<LeaseSet> getPublishedLeases() {return Collections.emptySet();}
    /**
     * <p>The known unpublished LeaseSets. Public for NetDbRenderer in routerconsole.
     *
     * @return the unpublished leases
     * @since 0.9.64+
     */
    public Set<LeaseSet> getUnpublishedLeases() {return Collections.emptySet();}
    /**
     * <p>The known floodfill LeaseSets. Public for NetDbRenderer in routerconsole.
     *
     * @return the floodfill leases
     * @since 0.9.64+
     */
    public Set<LeaseSet> getFloodfillLeases() {return Collections.emptySet();}
    /**
     * <p>The reseed checker; the base facade has none, FNDF overrides this.
     *
     * @return the reseed checker, or null in the base facade
     * @since 0.9
     */
    public ReseedChecker reseedChecker() {return null;}

    /**
     * <p>For convenience, so users don't have to cast to FNDF, and unit tests using
     * Dummy NDF will work.
     *
     * @return false; FNDF overrides to return actual setting
     */
    public boolean floodfillEnabled() {return false;}

    /**
     * <p>Is it permanently negative cached?
     *
     * @param key only for Destinations; for RouterIdentities, see Banlist
     * @return whether negative cached forever
     * @since 0.9.16
     */
    public boolean isNegativeCachedForever(Hash key) {return false;}

    /**
     * <p>Look up the cached BlindData for the given key.
     *
     * @param spk unblinded key
     * @return BlindData or null
     * @since 0.9.40
     */
    public BlindData getBlindData(SigningPublicKey spk) {
        return null;
    }

    /**
     * <p>Cache the given BlindData for later lookup.
     *
     * @param bd new BlindData to put in the cache
     * @since 0.9.40
     */
    public void setBlindData(BlindData bd) {}

    /**
     * <p>The blind data for the given unblinded key, for console ConfigKeyringHelper.
     *
     * @return the blind data
     * @since 0.9.41
     */
    public List<BlindData> getBlindData() {
        return null;
    }

    /**
     * <p>For console ConfigKeyringHelper.
     *
     * @param spk the signing key whose blind data is to be dropped
     * @return true if removed
     * @since 0.9.41
     */
    public boolean removeBlindData(SigningPublicKey spk) {
        return false;
    }

    /**
     * <p>Notify the netDB that the routing key changed at midnight UTC.
     *
     * @since 0.9.50
     */
    public void routingKeyChanged() {}

    /**
     * <p>Trigger a retroactive purge sweep of the NetDb.
     * Bans and removes all routers matching enabled LU/XG/custom-cap bans.
     *
     * @since 0.9.70
     */
    public void purgeMatchingRouters() {}
}

package net.i2p.router.networkdb.kademlia;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import java.util.Set;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.LeaseSet2;
import net.i2p.router.Job;
import net.i2p.router.RouterContext;

/**
 * <p>This class extends StoreJob to fire off a FloodfillVerifyStoreJob after a successful store.
 * <p>
 * Stores through this class always request a reply.
 */
class FloodfillStoreJob extends StoreJob {
    /** <p>Property turning on the check that a stored router info is valid. */
    private static final String PROP_RI_VERIFY = "router.verifyRouterInfoStore";
    /** <p>How long after startup the router info check is skipped - 90 minutes. */
    private static final long RI_VERIFY_STARTUP_TIME = 90 * 60 * 1000L;

    /** <p>The store the entry is saved to. */
    private final FloodfillNetworkDatabaseFacade _facade;

    /**
     * <p>Create a new FloodfillStoreJob to send data to floodfills.
     *
     * @param context the router context supplying the job queue and database
     * @param facade the floodfill facade this job stores through
     * @param key the hash the entry is to be stored under
     * @param data the entry to store, a RouterInfo or LeaseSet
     * @param onSuccess job to queue once a floodfill acknowledges the store
     * @param onFailure job to queue if no floodfill replies before the timeout
     * @param timeoutMs how long to wait for an acknowledgement, in milliseconds
     */
    public FloodfillStoreJob(RouterContext context, FloodfillNetworkDatabaseFacade facade,
                             Hash key, DatabaseEntry data, Job onSuccess, Job onFailure, long timeoutMs) {
        this(context, facade, key, data, onSuccess, onFailure, timeoutMs, null);
    }

    /**
     * <p>Create a new FloodfillStoreJob to send data to floodfills.
     *
     * @param context the router context supplying the job queue and database
     * @param facade the floodfill facade this job stores through
     * @param key the hash the entry is to be stored under
     * @param data the entry to store, a RouterInfo or LeaseSet
     * @param onSuccess job to queue once a floodfill acknowledges the store
     * @param onFailure job to queue if no floodfill replies before the timeout
     * @param timeoutMs how long to wait for an acknowledgement, in milliseconds
     * @param toSkip set of peer hashes to skip (e.g., already have the data), may be null
     */
    public FloodfillStoreJob(RouterContext context, FloodfillNetworkDatabaseFacade facade,
                             Hash key, DatabaseEntry data, Job onSuccess, Job onFailure,
                             long timeoutMs, Set<Hash> toSkip) {
        super(context, facade, key, data, onSuccess, onFailure, timeoutMs, toSkip);
        _facade = facade;
    }

    @Override
    protected int getParallelization() {return 1;}

    @Override
    protected int getRedundancy() {return 1;}

    @Override
    protected void succeed() {
        super.succeed();

        final Hash key = _state.getTarget();
        final boolean shouldLog = _log.shouldInfo();

        if (shouldSkipVerify(key)) {return;}

        DatabaseEntry data = _state.getData();
        if (data == null) {
            if (shouldLog) {
                _log.info("No data available for verify after store of [" + key.toShortBase64() +"]");
            }
            return;
        }

        RouterContext ctx = getContext();

        final int type = data.getType();
        final boolean isRouterInfo = type == DatabaseEntry.KEY_TYPE_ROUTERINFO;

        // Skip verify only for RouterInfos after startup period; LeaseSets always verify
        if (isRouterInfo && !ctx.getBooleanProperty(PROP_RI_VERIFY)
            && ctx.router().getUptime() > RI_VERIFY_STARTUP_TIME) {
            if (_log.shouldInfo()) {
                _log.info("Skipping RouterInfo verify of [" + key.toShortBase64() +
                          "] after startup period");
            }
            _facade.routerInfoPublishSuccessful();
            return;
        }

        long published = getPublishedTimestamp(data);
        Hash sentTo = _state.getSuccessful(); // should always have exactly one
        Hash client = getClientHash(data, key);

        if (sentTo == null || client == null) {
            if (shouldLog) {
                _log.info(noVerifyTargetRow(key.toShortBase64()));
            }
            return;
        }

        Set<Hash> attempted = _state.getAttempted();
        Job verifyJob = new FloodfillVerifyStoreJob(ctx, key, client, published, type, sentTo, attempted, _facade);

        if (shouldLog) {_log.info("Succeeded sending key [" + key.toShortBase32() + "] -> Queueing Verify Store Job");}

        ctx.jobQueue().addJob(verifyJob);
    }

    /**
     * <p>The row for a store that will not be verified because no router acknowledged it, or
     * there is no client hash to verify against.
     * <p>The key used to sit on a continuation line of its own - two lines of the log page for a
     * 15-character segment beside a 63-character finding that had the columns for it.
     *
     * @param key the hash stored, in the bracketed six-character form for a router
     * @return the row, on one line, never null
     * @since 0.9.72+
     */
    static String noVerifyTargetRow(String key) {
        return "Skipping LeaseSet verify -> No successful router or client hash" +
               " * Key: [" + key + "]";
    }

    /**
     * <p>Check if verify should be skipped due to existing verify or shutdown.
     *
     * @param key the key being stored, checked for an in-progress verify, and named in the row
     *            for the reason the verify is skipped
     * @return whether skip verify
     */
    private boolean shouldSkipVerify(Hash key) {
        if (_facade.isVerifyInProgress(key)) {
            if (_log.shouldInfo()) {_log.info("Skipping verify, one already in progress for: [" +
                                                  key.toShortBase64() + "]");}
            return true;
        }

        RouterContext ctx = getContext();
        if (ctx.router().gracefulShutdownInProgress()) {
            if (_log.shouldInfo()) {_log.info("Skipping verify of [" + key.toShortBase64() +
                                                  "] -> Shutdown/Restart in progress");}
            return true;
        }

        return false;
    }

    /**
     * <p>The published timestamp from the data.
     *
     * @param data the entry stored, a LeaseSet2 or a dated entry
     * @return the published timestamp
     */
    private long getPublishedTimestamp(DatabaseEntry data) {
        if (data instanceof LeaseSet2) {return ((LeaseSet2) data).getPublished();}
        else {return data.getDate();}
    }

    /**
     * <p>The client hash from the data, or the key if not available.
     *
     * @param data the entry stored, an encrypted LS2 carries the client's
     *             destination
     * @param key the key hash, returned when the entry has no client
     * @return the client hash
     */
    private Hash getClientHash(DatabaseEntry data, Hash key) {
        if (data.getType() == DatabaseEntry.KEY_TYPE_ENCRYPTED_LS2) {
            LeaseSet ls = (LeaseSet) data;
            return ls.getDestination().calculateHash();
        }
        return key;
    }

    @Override
    public String getName() {return "Verify Floodfill Store";}

}

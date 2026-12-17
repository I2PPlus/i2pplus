package net.i2p.router.networkdb.kademlia;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 */

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.i2p.data.DataHelper;
import net.i2p.data.DatabaseEntry;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.LeaseSet;
import net.i2p.data.router.RouterKeyGenerator;
import net.i2p.router.JobImpl;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelPoolSettings;
import net.i2p.util.Log;
import net.i2p.util.SystemVersion;
import java.io.Serializable;

/**
 * <p>Periodically searches through all leases to find expired ones, failing those
 * keys and firing up a new search for each (in case we want it later, might as
 * well preemptively fetch it).
 * Also refreshes leasesets that are about to expire to ensure continuity of service.
 *
 * @since 0.8.9
 */
class ExpireLeasesJob extends JobImpl {
    /** <p>Logger for this class. */
    private final Log _log;
    /** <p>The facade whose leases expire. */
    private final KademliaNetworkDatabaseFacade _facade;
    /**
     * <p>Pause before the next pass - 30 seconds. Package-visible so a test can pin
     * the refresh window against it - see {@link #REFRESH_THRESHOLD_MS}.
     */
    static final long RERUN_DELAY_MS = 30*1000L;
    /** <p>Most leases a floodfill checks in one pass. */
    private static final int LIMIT_LEASES_FF = 1250;
    /** <p>Most leases a normal router checks in one pass. */
    private static final int LIMIT_LEASES_CLIENT = SystemVersion.isSlow() ? 300 : 750;
    /**
     * <p>Refresh leasesets with less than this much time remaining before expiry.
     * Package-visible so a test can pin it against the pass spacing.
     */
    static final long REFRESH_THRESHOLD_MS = 2 * 60 * 1000L;
    /**
     * <p>After this long past expiry, a leaseset is considered stale and purged
     * immediately by {@link #purgeStaleLeasesets} in a client database.
     * Package-visible so a test can pin it against the refresh window.
     */
    static final long STALE_EXPIRED_MS = 5 * 60 * 1000L;

    /**
     * <p>Opens the job log and remembers the facade whose leasesets are expired.
     *
     * @param ctx the router context supplying the clock, log manager and job queue
     * @param facade the network database whose leasesets this job expires and refreshes
     */
    public ExpireLeasesJob(RouterContext ctx, KademliaNetworkDatabaseFacade facade) {
        super(ctx);
        _log = ctx.logManager().getLog(ExpireLeasesJob.class);
        _facade = facade;
    }

    /**
     * <p>Name of this job.
     *
     * @return the name this job is listed under in the job queue
     */
    public String getName() { return "Expire Leases"; }

    /**
     * <p>Expire outdated lease sets and refresh those about to expire.
     */
    public void runJob() {
        long uptime = getContext().router().getUptime();
        List<Hash> toExpire = selectKeysToExpire();
        if (!toExpire.isEmpty() && uptime >= 90*1000L) {
            for (Hash key : toExpire) {_facade.fail(key);}
            if (_log.shouldInfo()) {_log.info(expiryPassRow(_facade.toString(), toExpire.size()));}
        }
        refreshAboutToExpire();
        if (_facade.isClientDb()) {purgeStaleLeasesets();}
        requeue(RERUN_DELAY_MS);
    }

    /**
     * <p>Aggressively purge leasesets that have been expired for longer than
     * the stale threshold. This ensures expired leasesets don't linger
     * in the netdb for extended periods.
     */
    private void purgeStaleLeasesets() {
        RouterContext ctx = getContext();
        long now = ctx.clock().now();
        Set<Map.Entry<Hash, DatabaseEntry>> entries = _facade.getDataStore().getMapEntries();
        for (Map.Entry<Hash, DatabaseEntry> entry : entries) {
            DatabaseEntry obj = entry.getValue();
            if (obj == null || !obj.isLeaseSet()) {continue;}
            LeaseSet ls = (LeaseSet) obj;
            Hash h = entry.getKey();
            boolean isLocal = ctx.clientManager().isLocal(h);
            // Skip current local LeaseSets - RepublishLeaseSetJob refreshes
            // those.  Stale expired local copies fall through and are purged
            // once they pass the stale threshold, like any other entry.
            if (isLocal && ls.isCurrent(Router.LEASE_FUDGE_FACTOR)) {continue;}
            if (!ls.isCurrent(Router.LEASE_FUDGE_FACTOR)) {
                long expiredAgo = now - ls.getLatestLeaseDate();
                if (expiredAgo > STALE_EXPIRED_MS) {
                    if (_log.shouldInfo()) {_log.info(stalePurgeRow(h.toShortBase32(), expiredAgo));}
                    _facade.fail(h);
                }
            }
        }
    }

    /**
     * <p>Whether this database should search for lease sets that are about to
     * expire. A floodfill is the authority for the entries stored to it, and its
     * own searches mark the other floodfills as recently queried for a minute,
     * which leaves the next store with nobody to flood to - so the main netDb of
     * a floodfill lets its entries expire instead of chasing them, while a
     * client sub-database, which is a copy of somebody else's entry, keeps
     * refreshing for continuity of service.
     *
     * @param isClientDb true for a client sub-database rather than the main netDb
     * @param floodfillEnabled true if this router is acting as a floodfill
     * @return true if the pre-expiry search should run
     * @since 0.9.72+
     */
    static boolean refreshesExpiringLeaseSets(boolean isClientDb, boolean floodfillEnabled) {
        return isClientDb || !floodfillEnabled;
    }

    /**
     * <p>Refresh leasesets that are about to expire to ensure continuity of service.
     * This preemptively fetches new leasesets before the old ones expire,
     * avoiding any gap in service.
     */
    private void refreshAboutToExpire() {
        RouterContext ctx = getContext();
        // A floodfill is the authority for the entries stored to it, and its own
        // pre-expiry searches mark the other floodfills as recently queried for
        // a minute. On a busy floodfill that leaves the next store with no one to
        // flood to, so the entry is acked and then never spreads.
        if (!refreshesExpiringLeaseSets(_facade.isClientDb(), _facade.floodfillEnabled())) {return;}
        long now = ctx.clock().now();
        Set<Map.Entry<Hash, DatabaseEntry>> entries = _facade.getDataStore().getMapEntries();
        int refreshed = 0;
        int leaseSets = 0;
        for (Map.Entry<Hash, DatabaseEntry> entry : entries) {
            DatabaseEntry obj = entry.getValue();
            if (obj == null || !obj.isLeaseSet()) {continue;}
            LeaseSet ls = (LeaseSet) obj;
            Hash h = entry.getKey();
            leaseSets++;
            boolean isLocal = ctx.clientManager().isLocal(h);
            if (isLocal) {continue;}
            long expiry = ls.getLatestLeaseDate();
            if (leaseSetExpiresTooSoon(expiry, now, REFRESH_THRESHOLD_MS)) {
                refreshed++;
                // One row per pass, not per lease set: 42,034 rows over 264 minutes,
                // 5.37 MB, the largest INFO family in the log, and 78% of them said
                // the same thing - the age is bounded by the window below, so the
                // window is the fact and it is printed once. The destination stays
                // at DEBUG for when one client's copy is the problem.
                if (_log.shouldDebug()) {
                    _log.debugThrottled("refresh-ls " + h.toShortBase32(),
                                        "Refreshing a LeaseSet [" + h.toShortBase32() + "] -> Last lease ends in " +
                                        DataHelper.formatDuration(expiry - now));
                }
                // The fresh copy lands in the store of the facade that runs the
                // search. A client sub-NetDB search with no local destination is
                // delegated to the main NetDB, so this used to refresh the main
                // copy and leave the client's own copy to expire: on a live router
                // the IRC client's copy of one destination sat expired with 3 dead
                // leases through 524 failed sends while this pass ran every 30s.
                // Search on this facade, with this client's tunnels.
                Hash fromLocalDest = refreshSearchLocalDest(_facade.isClientDb(), _facade.getDbid());
                _facade.lookupLeaseSetRemotely(h, fromLocalDest);
            }
        }
        if (refreshed > 0 && _log.shouldInfo()) {
            _log.info(refreshPassRow(_facade.toString(), refreshed, leaseSets, REFRESH_THRESHOLD_MS));
        }
    }

    /**
     * <p>The one row a refresh pass writes for the lease sets it re-fetched. The
     * NetDb is named because every client sub-NetDb runs its own pass, and the
     * window is printed rather than a per-entry age: the pass runs every
     * {@link #RERUN_DELAY_MS} and picks up anything inside the window, so the age
     * it used to print sat between 110s and 130s on 78% of 42,034 rows, with none
     * past 130s - the threshold, wearing the costume of a measurement.
     *
     * @param facade the netdb this pass ran for, from {@link
     *               KademliaNetworkDatabaseFacade#toString()}
     * @param refreshed how many lease sets the pass re-fetched, at least one
     * @param leaseSets how many lease sets that netdb holds
     * @param thresholdMs the pre-expiry window the pass acts on
     * @return the row, on one line, no lease set hash
     * @since 0.9.72+
     */
    static String refreshPassRow(String facade, int refreshed, int leaseSets, long thresholdMs) {
        return "Refreshing expiring LeaseSets -> " + facade + " refreshed " + refreshed +
               " of " + leaseSets + " * Window: " + DataHelper.formatDuration(thresholdMs);
    }

    /**
     * <p>The one row an expiry pass writes for the lease sets it dropped. The old
     * row was {@code Leases expired: 3} - a bare count with no actor and no netdb
     * named, so a reader could not tell which of the client sub-NetDbs was
     * shedding entries, and it read as a stat rather than as something the router
     * had just done.
     *
     * @param facade the netdb the entries were dropped from, from {@link
     *               KademliaNetworkDatabaseFacade#toString()}
     * @param expired how many lease sets the pass dropped, at least one
     * @return the row, on one line
     * @since 0.9.72+
     */
    static String expiryPassRow(String facade, int expired) {
        return "Expiring LeaseSets -> Dropping " + expired + " from " + facade;
    }

    /**
     * <p>The row for one stale lease set purged from a client netdb. The age is a
     * duration, not the milliseconds the value is held in - the old row printed
     * {@code 421000ms ago} and read as an unparseable number.
     *
     * @param hash the lease set's destination, 8 base32 characters
     * @param expiredAgoMs how long since its latest lease ended
     * @return the row, on one line
     * @since 0.9.72+
     */
    static String stalePurgeRow(String hash, long expiredAgoMs) {
        return "Purging a stale LeaseSet [" + hash + "] -> Expired " +
               DataHelper.formatDuration(expiredAgoMs) + " ago";
    }

    /**
     * <p>Pure decision: is this LeaseSet inside the window in which it should be
     * re-fetched before any of its leases die?
     *
     * @param latestLeaseDateMs the LeaseSet's latest lease end date, ms since the epoch
     * @param nowMs the current time, ms since the epoch
     * @param thresholdMs how long before that date the re-fetch starts, see
     *                    {@link #REFRESH_THRESHOLD_MS}
     * @return true to start the re-fetch on this pass
     * @since 0.9.72+
     */
    static boolean leaseSetExpiresTooSoon(long latestLeaseDateMs, long nowMs, long thresholdMs) {
        return latestLeaseDateMs > nowMs && latestLeaseDateMs - nowMs < thresholdMs;
    }

    /**
     * <p>Pure decision: whose tunnels carry a pre-expiry refresh search, which also
     * decides whose store the answer is written to. A client sub-NetDB has no
     * exploratory tunnels to search with - a search started there with no local
     * destination is handed to the main NetDB, which stores the answer in its own
     * copy and leaves the client's copy expiring. So a client sub-NetDB must
     * search as its own destination, the one this facade belongs to.
     *
     * @param isClientDb true for a client sub-database rather than the main netDb
     * @param dbid this facade's id, the local destination whose tunnels to use,
     *             null for the main netDb
     * @return the local destination to search with, or null for an exploratory search
     * @since 0.9.72+
     */
    static Hash refreshSearchLocalDest(boolean isClientDb, Hash dbid) {
        return isClientDb ? dbid : null;
    }

    /**
     * <p>Run through the entire data store, finding all expired leaseSets (ones that
     * don't have any leases that haven't yet passed, even with the LEASE_FUDGE_FACTOR).
     *
     * @return the keys of the leaseSets to expire, empty if none
     */
    private List<Hash> selectKeysToExpire() {
        RouterContext ctx = getContext();
        boolean isClient = _facade.isClientDb();
        boolean isFFDB = _facade.floodfillEnabled() && !isClient;
        Set<Map.Entry<Hash, DatabaseEntry>> entries =  _facade.getDataStore().getMapEntries();
        List<LeaseSet> current = new ArrayList<>(isFFDB ? 512 : (isClient ? entries.size() : 128)); // clientdb only has leasesets
        List<Hash> toExpire = new ArrayList<>(Math.min(entries.size(), 128));
        int sz = 0;
        for (Map.Entry<Hash, DatabaseEntry> entry : entries) {
            DatabaseEntry obj = entry.getValue();
            if (obj != null && obj.isLeaseSet()) {
                LeaseSet ls = (LeaseSet) obj;
                Hash h = entry.getKey();
                boolean isLocal = ctx.clientManager().isLocal(h);
                // Skip current local LeaseSets - they're managed by
                // RepublishLeaseSetJob, which refreshes the copies it owns.
                // An EXPIRED local copy (e.g. a dead republish job, close-on-idle
                // client that left a stale LS in its per-client netdb, or a
                // dontPublishLeaseSet service with no inbound pool) must still
                // fall through to the expiry purge below, otherwise the stale
                // LeaseSet lingers in the netdb listing forever.
                if (isLocal && ls.isCurrent(Router.LEASE_FUDGE_FACTOR)) {
                    continue;
                }
                if (!ls.isCurrent(Router.LEASE_FUDGE_FACTOR)) {
                    toExpire.add(h);
                } else {
                    sz++;
                    current.add(ls);
                }
            }
        }
        int limit = isFFDB ? LIMIT_LEASES_FF : LIMIT_LEASES_CLIENT;
        if (sz > limit) {
            // aggressive drop strategy
            int trimmed = 0;
            if (isFFDB) {
                RouterKeyGenerator gen = ctx.routerKeyGenerator();
                byte[] ourRKey = ctx.routerHash().getData();
                for (LeaseSet ls : current) {
                    Hash h = ls.getHash();
                    // don't drop very close to us
                    byte[] rkey = gen.getRoutingKey(h).getData();
                    int distance = (((rkey[0] ^ ourRKey[0]) & 0xff) << 8) |
                                    ((rkey[1] ^ ourRKey[1]) & 0xff);
                    // they have to be within 1/256 of the keyspace
                    if (distance >= 256) {
                        toExpire.add(h);
                        trimmed++;
                        if (--sz <= limit) {break;}
                    }
                }
            } else {
                Collections.sort(current, new LeaseSetComparator());
                for (LeaseSet ls : current) {
                    toExpire.add(ls.getHash());
                    trimmed++;
                    if (--sz <= limit) {break;}
                }
            }
            // One row for the trim, not one per lease set: 7,766 rows over 264
            // minutes named one destination each and said nothing about the pass
            // that decided to shed them, and the floodfill branch below wrote no
            // row at all while dropping the same kind of entry.
            if (trimmed > 0 && _log.shouldInfo()) {
                _log.info(aggressiveExpiryRow(_facade.toString(), trimmed));
            }
        }
        return toExpire;
    }

    /**
     * <p>The one row a trim writes when a netdb is holding more lease sets than its
     * limit. The count of what was shed is the measurement; the limit itself is a
     * constant of the build and is not printed.
     *
     * @param facade the netdb trimmed, from {@link
     *               KademliaNetworkDatabaseFacade#toString()}
     * @param trimmed how many lease sets the trim dropped, at least one
     * @return the row, on one line
     * @since 0.9.72+
     */
    static String aggressiveExpiryRow(String facade, int trimmed) {
        return "Expiring LeaseSets over the limit -> Dropping " + trimmed + " from " + facade;
    }

    /**
     * <p>Oldest first.
     * @since 0.9.65
     */
    private static class LeaseSetComparator implements Comparator<LeaseSet>, Serializable {
        /**
         * <p>Orders lease sets by latest lease date, oldest first.
         */
        private LeaseSetComparator() {}

        /**
         * <p>Compare lease sets by latest lease date, oldest first.
         */
        @Override
        public int compare(LeaseSet l, LeaseSet r) {
            long dl = l.getLatestLeaseDate();
            long dr = r.getLatestLeaseDate();
            if (dl < dr) return -1;
            if (dl > dr) return 1;
            return 0;
        }
    }

    /**
     * <p>Tunnel nickname for the given destination, if it has inbound tunnels.
     *
     * @param d the destination to name the tunnel pool for, or null for the empty name
     * @return the tunnel name
     */
    public String getTunnelName(Destination d) {
        if (d != null) {
            TunnelPoolSettings in = getContext().tunnelManager().getInboundSettings(d.calculateHash());
            String name = (in != null ? in.getDestinationNickname() : null);
            if (name == null) {
                TunnelPoolSettings out = getContext().tunnelManager().getOutboundSettings(d.calculateHash());
                name = (out != null ? out.getDestinationNickname() : null);
            }
            if (name != null) {return name;}
            else {return "";}
        }
        return "";
    }

}

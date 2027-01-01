package net.i2p.router.networkdb.kademlia;

import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import net.i2p.data.DataHelper;
import net.i2p.data.Destination;
import net.i2p.data.Hash;
import net.i2p.data.TunnelId;
import net.i2p.data.Lease;
import net.i2p.data.LeaseSet;
import net.i2p.router.Job;
import net.i2p.router.JobImpl;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.TunnelPoolSettings;

import net.i2p.router.tunnel.pool.TunnelPool;
import net.i2p.util.Log;
import net.i2p.util.SimpleTimer2;

/**
 * <p>Periodically republishes a local LeaseSet to the network database.
 * <p>
 * Handles the lifecycle of lease set publication including:
 * <ul>
 * <li>Initial publication after sufficient uptime (deferred until target tunnels built)</li>
 * <li>Periodic republishing before lease expiration (default 5 min)</li>
 * <li>On-success global fail count reset</li>
 * <li>Retry with exponential backoff on failure</li>
 * <li>Floodfill verification of every publication, and again after repeated failures</li>
 * <li>Cleanup when the client is no longer local</li>
 * </ul>
 * <p>
 * Thread-safe via concurrent maps across instances.
 */
public class RepublishLeaseSetJob extends JobImpl {
    /** <p>Class logger. */
    private final Log _log;
    /** <p>Config property for LeaseSet publish timeout. */
    private static final String PROP_TIMEOUT = "router.leaseSetPublishTimeout";
    /** <p>Config property for publish retry base delay. */
    private static final String PROP_RETRY_DELAY = "router.leaseSetPublishRetryDelay";
    /** <p>Config property for max publish retry delay. */
    private static final String PROP_MAX_RETRY_DELAY = "router.leaseSetPublishMaxRetryDelay";
    /** <p>Default timeout for LeaseSet publication to floodfills. */
    public static final long REPUBLISH_LEASESET_TIMEOUT_DEFAULT = 60L * 1000;
    /** <p>Default base delay before retrying a failed publish. */
    public static final int RETRY_DELAY_DEFAULT = (int) (10L * 1000);
    /** <p>Maximum backoff delay for publish retries. */
    public static final int RETRY_MAX_DELAY_DEFAULT = (int) (120L * 1000);
    /**
     * <p>How long after a store ack to ask the floodfill whether our copy is the one
     * it holds.
     * <p>A store ack is one floodfill accepting the bytes, not the copy a peer
     * gets when it asks. The check waits long enough for propagation to finish
     * and for its own 10s lookup to complete, and still lands well inside the
     * 5-minute republish interval, so a publish that did not take is caught in
     * the same interval that made it.
     *
     * @since 0.9.72+
     */
    static final long PUBLISH_VERIFY_DELAY_MS = 30L * 1000;
    /**
     * <p>Window before lease expiry to trigger a re-mint instead of flooding the
     * dying copy.  Must stay below (lease cap - republish interval) — here
     * 240s &lt; 600s - 300s — so a freshly re-minted copy (capped at ~600s) still
     * presents above this window at the next interval check and gets flooded
     * directly; with an equal boundary the check lands at the knife edge and
     * re-mints forever, starving the floodfill.
     */
    private static final long EXPIRY_WINDOW = 4L * 60 * 1000;
    /** <p>Minimum reschedule interval — prevents sub-minute flood treadmills. */
    private static final long MIN_RESCHEDULE = 60L * 1000;

    /**
     * <p>How long before a LeaseSet expires we start insisting the pool holds
     * genuinely fresh tunnels, rather than minting whatever is on hand.
     * <p>The mint used to be purely reactive: expiry came into range, we asked
     * the pool for a copy and signed whatever it held.  Since a LeaseSet's date
     * is the <em>earliest</em> lease end, one near-floor lease caps the whole
     * copy, which is how published sets ended up at 76-120s.  Starting the
     * supply check this far ahead leaves time to wait for a build.
     * <p>Three minutes is chosen against {@code EXPIRY_WINDOW} (4m) so the check
     * engages one interval before the renew path does, and against
     * {@link #EMERGENCY_REMINT_WINDOW} (2m) so there is a full minute of
     * pre-flight before the mint is allowed to become thin.
     *
     * @since 0.9.71+
     */
    private static final long LEASE_SUPPLY_WINDOW = 3L * 60 * 1000;

    /** <p>Consecutive supply checks a destination may defer before minting anyway. */
    private static final int MAX_SUPPLY_DEFERRALS = 4;

    /**
     * <p>The lease-eligibility floor, mirrored from
     * {@code TunnelPool.LEASE_MIN_REMAINING_MS} less the 60s safety margin
     * {@code TunnelPool.computeLeaseEndDate} subtracts. A tunnel with less than
     * the pool's three minutes of remaining life is refused for publication, and
     * one sitting exactly on that floor yields a lease two minutes long — so a
     * LeaseSet minted on the normal path cannot present below this value.
     * <p>An emergency mint, which widens the pool's floor to
     * {@code TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS}, can present below it,
     * and does so deliberately.
     * <p>This is the correct yardstick for the anomaly check. An earlier
     * version compared against the ~600s design target, which is unreachable in
     * practice: a LeaseSet's expiry is the <em>minimum</em> across its leases, so
     * holding 600s requires every lease to be simultaneously fresh, and the
     * target sat far above the floor. That combination made the check true for
     * essentially every LeaseSet on every pass — 129 warnings in twelve minutes
     * — which is log volume, not a fault signal.
     *
     * @since 0.9.71+
     */
    static final long LEASE_ELIGIBILITY_FLOOR_MS = 2L * 60 * 1000;

    /** <p>Minimum gap between short-expiry warnings for one destination. */
    private static final long SHORT_EXPIRY_LOG_INTERVAL = 5L * 60 * 1000;

    /**
     * <p>Last short-expiry warning per destination, for rate limiting. Nothing drops
     * an entry when a destination stops being published for, so
     * {@link #cleanupStaleEntries()} prunes it along with the other per-destination
     * timestamps.
     */
    private static final ConcurrentHashMap<Hash, Long> _lastShortExpiryLog = new ConcurrentHashMap<>();

    /** <p>Consecutive supply-check deferrals per destination, bounded so a pool that
     * never reaches the freshness threshold cannot defer its LeaseSet forever. */
    private static final ConcurrentHashMap<Hash, Integer> _supplyDeferrals = new ConcurrentHashMap<>();

    /**
     * <p>Whether a LeaseSet expiry is short enough to indicate the inbound pool
     * could not supply a viable lease.
     * <p>The threshold is the pool's eligibility floor, not the design target:
     * presenting <em>at or below</em> the floor means no lease in the copy had
     * the minimum remaining life the pool requires to publish, which is the
     * actual fault this signal exists to name. Anything above the floor is
     * ordinary decay and must stay silent, or the signal costs log volume while
     * pointing at nothing.
     *
     * @param effectiveExpiry ms until the copy currently in effect expires
     * @return true if the pool could barely qualify any lease in the copy
     * @since 0.9.71+
     */
    static boolean effectiveExpiryAnomalouslyShort(long effectiveExpiry) {
        return effectiveExpiry > 0 && effectiveExpiry < LEASE_ELIGIBILITY_FLOOR_MS;
    }
    /**
     * <p>Emergency re-mint window: when the stored copy is within this much of
     * expiring, re-mint whatever the pool holds down to a single viable lease,
     * skipping the normal required-count gate.  A thin-but-alive public
     * LeaseSet beats letting the copy lapse while the deferral waits for
     * capacity, and every lease the pool hands back is newer than the dying
     * copy's (the 10-minute lease cap guarantees a later earliest-lease-date),
     * so the floodfill accepts and re-floods the rescue copy.  Matches the
     * pool's own lease-eligibility floor (LEASE_MIN_REMAINING_MS = 2 min): a
     * lease the pool refuses to publish cannot outlive floodfill propagation,
     * so once we are inside that floor there is no further capacity to wait
     * for.
     */
    private static final long EMERGENCY_REMINT_WINDOW = 2L * MIN_RESCHEDULE;
    /**
     * <p>Retry interval after a missing local LeaseSet — long enough for the
     * pool to build and test a replacement tunnel before we ask again.
     */
    private static final long MISSING_LEASESET_RETRY = 30L * 1000;
    /**
     * <p>Retry interval after a missing local LeaseSet when the pool already holds
     * leases it could sign — that case needs a re-sign, not a build, so waiting
     * for one buys nothing while the destination stays unreachable.
     *
     * @since 0.9.72+
     */
    private static final long MISSING_LEASESET_RETRY_SIGNABLE = 10L * 1000;
    /**
     * <p>A lease is viable for a re-mint while it has at least this much time
     * remaining: the re-sign request, floodfill propagation, and connection
     * establishment all need the lease alive, and a tunnel closer to expiry
     * than this is already inside the pool's proactive replacement window, so
     * counting it would overstate the pool's health.  A healthy pool therefore
     * reads close to its target count, and re-mints proceed without
     * requesting extra builds.
     *
     * @param ctx the router context
     * @return the lease viability window in ms
     */
    private static long getLeaseViabilityWindow(RouterContext ctx) {
        return TunnelPool.getLeaseViabilityWindow(ctx);
    }
    /** <p>Consecutive fresh-build deferrals before falling back to a thin re-mint. */
    private static final int MAX_REMINT_DEFERS = 3;
    /** <p>Staleness threshold for cleaning up tracking maps. */
    private static final long CACHE_CLEANUP_THRESHOLD = 15L * 60 * 1000;
    /**
     * <p>When the stale entry cleanup last ran, to guard against
     * redundant sweeps.
     */
    private static volatile long _lastCleanupTime;
    /** <p>Tracks destinations currently being retried to prevent duplicate retries. */
    private static final ConcurrentHashMap<Hash, Boolean> _retryInProgress = new ConcurrentHashMap<>();
    /**
     * <p>Last publish attempt per destination. Doubles as the throttle for publish
     * log messages and as the liveness set the stale-entry cleanups key off, so
     * it is written regardless of log level.
     */
    private static final ConcurrentHashMap<Hash, Long> _lastPublishLogTime = new ConcurrentHashMap<>();
    /** <p>Minimum interval between repeated publish log messages for one destination. */
    private static final long PUBLISH_LOG_THROTTLE = 10L * 1000;
    /** <p>Last log timestamp per destination to throttle verification log messages. */
    private static final ConcurrentHashMap<Hash, Long> _lastVerifyLogTime = new ConcurrentHashMap<>();
    /**
     * <p>Last routine-confirmation row per destination, to throttle it. Written
     * regardless of log level, like {@link #_lastPublishLogTime}, so the throttle
     * does not depend on the level the router happens to run at.
     *
     * @since 0.9.72+
     */
    private static final ConcurrentHashMap<Hash, Long> _lastVerifiedLogTime = new ConcurrentHashMap<>();
    /**
     * <p>Minimum interval between routine-confirmation rows for one destination.
     * Longer than {@link #PUBLISH_LOG_THROTTLE}: every publish is checked now, so
     * the confirmation is the routine answer, and the row is there to prove the
     * check ran, not to repeat it.
     *
     * @since 0.9.72+
     */
    static final long VERIFIED_LOG_THROTTLE = 5L * 60 * 1000;
    /**
     * <p>Count of routine publication checks that found the floodfill not holding
     * our copy.
     *
     * @since 0.9.72+
     */
    static final String STAT_PUBLISH_UNCONFIRMED = "netDb.leaseSetPublishUnconfirmed";
    /**
     * <p>Count of routine publication checks that found the floodfill holding our
     * copy. The pair of {@link #STAT_PUBLISH_UNCONFIRMED}: a zero unconfirmed
     * count alone cannot tell a checked-and-clean publication from one that was
     * never checked.
     *
     * @since 0.9.72+
     */
    static final String STAT_PUBLISH_VERIFIED = "netDb.leaseSetPublishVerified";
    /**
     * <p>Count of re-mint cycles refused because the pool's copy could not improve
     * the published one - too few viable leases, or no lease date moved. The
     * denominator the extension rules need: without it, a change to the gate can
     * be judged only from log rows, and the ring holds half an hour.
     *
     * @since 0.9.72+
     */
    static final String STAT_REMINT_DEFERRED = "netDb.republishLeaseSetDeferred";
    /** <p>Last log timestamp per destination to throttle no-requeue log messages. */
    private static final ConcurrentHashMap<Hash, Long> _lastNotRequeueLogTime = new ConcurrentHashMap<>();
    /** <p>Last log timestamp per destination to throttle missing-LeaseSet log messages. */
    private static final ConcurrentHashMap<Hash, Long> _lastMissingLogTime = new ConcurrentHashMap<>();
    /**
     * <p>Persistent per-destination store failure count, never reset,
     * surviving job instances, used to decide when to do the
     * expensive floodfill verification.
     */
    private static final ConcurrentHashMap<Hash, AtomicInteger> _globalFailCount = new ConcurrentHashMap<>();
    /** <p>Consecutive re-mint deferral count per destination, to bound fresh-build waiting. */
    private static final ConcurrentHashMap<Hash, AtomicInteger> _remintDefers = new ConcurrentHashMap<>();
    /** <p>When this destination last ran a re-mint that could not improve anything. @since 0.9.71+. */
    private static final ConcurrentHashMap<Hash, Long> _lastIneffectiveRemint = new ConcurrentHashMap<>();
    /** <p>Max verifications per destination before falling back to direct retry. */
    private static final int MAX_FLOODFILL_VERIFICATIONS = 3;
    /**
     * <p>When the first publish was deferred, per destination, cleared
     * on success or on the first publish timeout.
     */
    private static final ConcurrentHashMap<Hash, Long> _firstDeferredAt = new ConcurrentHashMap<>();
    /** <p>Max time to defer first publish while waiting for target tunnels. */
    private static final long FIRST_PUBLISH_TIMEOUT = 60L * 1000;
    /** <p>Destinations that have published successfully at least once — never defer these again. */
    private static final Set<Hash> _publishedOnce = ConcurrentHashMap.newKeySet();
    /** <p>Destination hash. */
    private final Hash _dest;
    /** <p>Kademlia network database facade instance. */
    private final KademliaNetworkDatabaseFacade _facade;
    /** <p>Last published time. */
    private volatile long _lastPublished;
    /** <p>Per-instance retry counter for exponential backoff. */
    private final AtomicInteger failCount = new AtomicInteger(0);
    /** <p>Whether this job instance is promoted to high priority. */
    private boolean highPriority;
    /** <p>Whether a floodfill verification lookup is in progress. */
    private final AtomicBoolean _lookupInProgress = new AtomicBoolean(false);
    /** <p>Registered flag. */
    private boolean _registered = false;

    /**
     * <p>Creates a new job to republish a LeaseSet for the given destination.
     *
     * @param ctx the router context
     * @param facade the network database facade
     * @param destHash the destination hash to republish
     */
    public RepublishLeaseSetJob(RouterContext ctx, KademliaNetworkDatabaseFacade facade, Hash destHash) {
        super(ctx);
        _log = ctx.logManager().getLog(RepublishLeaseSetJob.class);
        _facade = facade;
        _dest = destHash;
    }

    /**
     * <p>Attempt to register this job with the facade.
     * @return true if registered, false if a job was already active
     */
    public boolean registerSelf() {
        _registered = _facade.registerPublishingJob(this);
        return _registered;
    }

    /**
     * <p>Republish the LeaseSet if this job is still registered, then reschedule.
     * An unregistered job has been superseded and does nothing.
     */
    @Override
    public void runJob() {
        cleanupStaleEntries();
        if (!_registered) {
            if (_log.shouldWarn()) {
                _log.warn("Job not registered for [" + shortHash() + "] - skipping execution");
            }
            return;
        }

        long uptime = getContext().router().getUptime();
        try {
            // A local client that does not publish to the network
            // (i2cp.dontPublishLeaseSet, e.g. HTTP proxy) still needs its local
            // LeaseSet kept fresh.  Only treat "should not publish" as a stop
            // signal when the client is truly gone: its I2CP session may be
            // temporarily closed by close-on-idle while the tunnel pools still
            // exist, so keep the re-mint cycle alive while the pools remain.
            if (!getContext().clientManager().shouldPublishLeaseSet(_dest) &&
                !getContext().clientManager().isLocal(_dest)) {
                if (isTrackedLocal()) {
                    handleLocalLeaseSet();
                } else {
                    handleShouldNotPublish();
                }
                return;
            }
            if (uptime < 5L * 1000) {
                long delay = Math.max(1000, 5L * 1000 - uptime);
                scheduleRepublish(delay);
                return;
            }
            if (getContext().clientManager().isLocal(_dest)) {
                handleLocalLeaseSet();
            } else {
                handleNotLocal();
            }
        } catch (RuntimeException re) {
            if (_log.shouldError()) {_log.error("Uncaught error republishing the LeaseSet", re);}
            _facade.stopPublishing(_dest);
            throw re;
        } finally {
            _facade.removePublishingJob(_dest, this);
            clearRetryInProgress();
        }
    }

    /** <p>Handles the client asking to stop publishing this lease set. */
    private void handleShouldNotPublish() {
        LeaseSet ls = _facade.lookupLeaseSetLocally(_dest);
        if (ls != null && _log.shouldDebug()) {
            _log.debug("Cleaning up local LeaseSet [" + shortHash() + "] on service stop");
        }
        // Drop the store entry unconditionally.  lookupLeaseSetLocally() hides
        // an expired copy (returns null), but the raw store still holds it —
        // without this the expired LeaseSet lingers in the netdb indefinitely.
        _facade.fail(_dest);
        _facade.stopPublishing(_dest);
    }

    /** <p>Handles a local lease set that needs publication. */
    private void handleLocalLeaseSet() {
        LeaseSet ls = _facade.lookupLeaseSetLocally(_dest);
        if (ls != null) {
            String tunnelName = getTunnelName(ls.getDestination());
            String name = !tunnelName.isEmpty() ? " for '" + tunnelName + "'" : " for key";
            long now = getContext().clock().now();

            if (!ls.isCurrent(Router.LEASE_FUDGE_FACTOR)) {
                handleExpiredLeaseSet(ls, name);
            } else {
                long timeUntilExpiry = ls.getEarliestLeaseDate() - now;
                handleValidLeaseSet(ls, name, now, timeUntilExpiry);
            }
        } else {
            handleMissingLeaseSet();
        }
    }

    /**
     * <p>Handle expired lease set: request a fresh one and check back soon.
     *
     * @param ls the expired lease set, named in the log by its hash
     * @param name the log suffix naming the destination, " for 'nickname'" or " for key"
     */
    private void handleExpiredLeaseSet(LeaseSet ls, String name) {
        if (_log.shouldWarn()) {
            _log.warn("LeaseSet EXPIRED -> Triggering immediate rebuild" + name +
                      " [" + shortHash() + "]");
        }
        // Send the pool's current leases so the client re-signs fresh tunnels,
        // not the expired stored copy (which would fail expiry validation).
        // When the pool has no usable leases (e.g. rebuilding after a build
        // failure), skip the request — re-signing the expired copy would just
        // produce another invalid LS — and retry after the 30s pool rebuild
        // window.
        LeaseSet fresh = getFreshPoolLeaseSet(name,
                                              ls.getEarliestLeaseDate() - getContext().clock().now());
        if (fresh != null) {
            getContext().clientManager().requestLeaseSet(_dest, fresh);
        }
        TunnelPool pool = getContext().tunnelManager().getInboundPool(_dest);
        if (pool != null) {
            pool.requestFreshTunnelBuild();
        }
        scheduleRepublish(30L * 1000);
    }

    /** <p>Handles a missing lease set by asking the client to create one. */
    private void handleMissingLeaseSet() {
        long now = getContext().clock().now();
        Long lastLog = _lastMissingLogTime.get(_dest);
        TunnelPool pool = getContext().tunnelManager().getInboundPool(_dest);
        int building = pool != null ? pool.getInProgressCount() : 0;
        int testing = pool != null ? pool.getTestingTunnelCount() : 0;
        int viable = countFreshLeases(pool != null ? pool.getInboundTunnelsAsLeaseSet() : null, now);
        if (_log.shouldInfo() && (lastLog == null || now - lastLog > 10L * 1000)) {
            _log.info("Client [" + shortHash() +
                      "] is LOCAL, but no valid LeaseSet found -> Requesting rebuild" +
                      "\n* Viable leases: " + viable +
                      " * Building: " + building + " * Testing: " + testing);
            _lastMissingLogTime.put(_dest, now);
        }
        clearRetryInProgress();
        // A LOCAL client with no stored LeaseSet is usually a pool still
        // building its first tunnels or a store race.  While that is the case the
        // pool requests a re-sign itself on every completed build, so our request
        // would be redundant and a quiet pool is the only one that needs the
        // nudge.  It is not the only state that can leave the LeaseSet missing,
        // though: a pool holding leases it has simply never signed has nothing to
        // wait for, and on a live router that state lasted minutes - the HTTP
        // Proxy pool failed six inbound builds in a row while 38 sends to its own
        // destination timed out and 44 LeaseSet copies went unacknowledged.  So
        // the hold-off only applies while there is a build in flight that could
        // produce something to sign.
        if (missingLeaseSetNeedsNudge(building, testing, viable)) {
            getContext().clientManager().requestLeaseSet(_dest, null);
        } else if (_log.shouldDebug()) {
            _log.debug("Skipping LeaseSet request for busy pool [" + shortHash() + "] (" +
                       building + " building, " + testing + " testing)");
        }
        scheduleRepublish(missingLeaseSetRetryMs(viable));
    }

    /**
     * <p>Pure decision: whether a local destination whose LeaseSet is missing gets
     * this job's re-sign request, or waits for the pool's own build-complete hook.
     * <p>A pool with nothing signable yet must not be nudged - it re-signs on the
     * build that gives it something, and a request now is dropped. A pool that
     * already holds viable leases is a different case: no build in flight owes it
     * anything, and holding off leaves the destination unreachable for as long as
     * the builds take.
     *
     * @param building tunnels being built, 0 when there is no pool
     * @param testing tunnels being tested, 0 when there is no pool
     * @param viable leases the pool could sign right now
     * @return true when the re-sign request should be sent
     * @since 0.9.72+
     */
    static boolean missingLeaseSetNeedsNudge(int building, int testing, int viable) {
        return viable > 0 || (building == 0 && testing == 0);
    }

    /**
     * <p>Pure decision: how long to wait before the next pass after a missing local
     * LeaseSet.
     * <p>The 30 s interval is sized for a pool that has to build and test a
     * replacement tunnel before it can answer. A pool that already holds viable
     * leases needs a re-sign, not a build, so it is asked again much sooner.
     *
     * @param viable leases the pool could sign right now
     * @return the retry interval in ms
     * @since 0.9.72+
     */
    static long missingLeaseSetRetryMs(int viable) {
        return viable > 0 ? MISSING_LEASESET_RETRY_SIGNABLE : MISSING_LEASESET_RETRY;
    }

    /**
     * <p>Pure decision: does the copy the floodfill handed back prove the publish
     * landed? It does when that copy is at least as fresh as the one we sent.
     * <p>The check used to ask for strictly newer, via the same anti-clobber rule
     * the floodfill applies to incoming stores. A successful store leaves the
     * floodfill holding exactly the bytes we sent, so the success case failed its
     * own test: of the 6 verifications run in a measured 100-minute window, 4
     * reported "not confirmed" for a copy that matched, and the destination
     * republished on a false alarm. A copy of a different LeaseSet type is not a
     * confirmation either: the floodfill holds something else, not what we sent.
     *
     * @param stored the copy the floodfill returned, null when it holds none
     * @param published the copy we published
     * @return true when the floodfill holds a copy of the same type at least as
     *         new as ours
     * @since 0.9.72+
     */
    static boolean publishConfirmed(LeaseSet stored, LeaseSet published) {
        return stored != null &&
               stored.getType() == published.getType() &&
               !KademliaNetworkDatabaseFacade.isNewer(published, stored);
    }

    /**
     * <p>Pure decision: a publication check came back - does this destination
     * publish again?
     * <p>The two paths differ by what they already know. After a store ack, only
     * a check that ran and found no copy of ours disproves it: a check that could
     * not run - the lookup timed out, the floodfills did not answer - disproves
     * nothing, and republishing on that would re-flood the same LeaseSet every
     * interval for as long as the lookup keeps failing. On the failure path the
     * publish already failed and the check is only a diagnostic, so that path
     * republishes whatever the check answered.
     *
     * @param lookupRan true when the floodfill answered the verification lookup
     * @param confirmed true when the copy it holds is at least as new as the one
     *                  we published, see {@link #publishConfirmed}
     * @param storeAcked true when a floodfill already acknowledged this publish
     * @return true when the destination must publish again
     * @since 0.9.72+
     */
    static boolean republishAfterVerification(boolean lookupRan, boolean confirmed, boolean storeAcked) {
        return storeAcked ? lookupRan && !confirmed : true;
    }

    /**
     * <p>How fresh a LeaseSet looks from {@code now}, for the verification row.
     *
     * @param ls the LeaseSet to describe, possibly null
     * @param now current time in ms
     * @return prose naming the earliest lease's remaining lifetime, or "missing"
     * @since 0.9.72+
     */
    static String expiryWords(LeaseSet ls, long now) {
        if (ls == null) {
            return "missing";
        }
        long until = ls.getEarliestLeaseDate() - now;
        return until >= 0 ? "expires in " + DataHelper.formatDuration(until)
                          : "expired " + DataHelper.formatDuration(-until) + " ago";
    }

    /**
     * <p>Handles a client that is no longer local, cleaning up and
     * stopping publication.
     */
    private void handleNotLocal() {
        if (_log.shouldInfo()) {
            _log.info("Client [" + shortHash() +
                      "] is no longer LOCAL -> Not republishing LeaseSet");
        }
        LeaseSet ls = _facade.lookupLeaseSetLocally(_dest);
        if (ls == null) {
            // lookupLeaseSetLocally() hides an expired copy, but the raw store
            // may still hold it — drop it so it can't linger stale.  No-op if
            // no entry exists.
            _facade.fail(_dest);
            _facade.stopPublishing(_dest);
        } else if (!ls.isCurrent(Router.LEASE_FUDGE_FACTOR)) {
            _facade.fail(_dest);
            _facade.stopPublishing(_dest);
        } else {
            // LeaseSet still current: keep the chain alive until expiry so the
            // stale copy is dropped instead of lingering forever.
            long untilExpiry = ls.getEarliestLeaseDate() - getContext().clock().now() + 1000;
            scheduleRepublish(Math.max(MIN_RESCHEDULE, untilExpiry));
        }
    }

    /**
     * <p>Determine if client is still a configured local tunnel even when its I2CP session is
     * closed (close-on-idle), that is, a pool still exists.
     *
     * @return true if the destination is local, or has inbound or outbound tunnel settings
     */
    private boolean isTrackedLocal() {
        return getContext().clientManager().isLocal(_dest) ||
               getContext().tunnelManager().getInboundSettings(_dest) != null ||
               getContext().tunnelManager().getOutboundSettings(_dest) != null;
    }

    /**
     * <p>Handle valid lease set: publish it. The startup gate defers the first publication until
     * the target tunnel count is met, or FIRST_PUBLISH_TIMEOUT elapses. After the first
     * successful publish, subsequent renewals proceed immediately.
     *
     * @param ls the unexpired lease set to publish
     * @param name the log suffix naming the destination, " for 'nickname'" or " for key"
     * @param now the current time in milliseconds
     * @param timeUntilExpiry milliseconds until the earliest lease of ls expires
     */
    private void handleValidLeaseSet(LeaseSet ls, String name, long now, long timeUntilExpiry) {
        Long lastPubLog = _lastPublishLogTime.get(_dest);
        boolean expiring = timeUntilExpiry <= EXPIRY_WINDOW;
        if (expiring) {
            if (_log.shouldInfo()) {
                _log.info("LeaseSet expiring soon -> Requesting an immediate renew" + name
                          + "\n* LeaseSet: [" + shortHash() + "]"
                          + " * Expires in " + DataHelper.formatDuration(timeUntilExpiry));
            }
            lastPubLog = null;
        }
        if (recordPublishAttempt(_lastPublishLogTime, _dest, lastPubLog, now) &&
            _log.shouldInfo()) {
            _log.info("Republish cycle for LeaseSet" + name + " [" + shortHash() +
                       "] -> Stored copy expires in " + DataHelper.formatDuration(timeUntilExpiry));
        }

        int leaseCount = ls.getLeaseCount();
        TunnelPoolSettings settings = getContext().tunnelManager().getInboundSettings(_dest);
        int targetLeases = settings != null ? settings.getQuantity() : 1;

        // Active local client with publication disabled (i2cp.dontPublishLeaseSet,
        // e.g. HTTP proxy): keep the local copy fresh but never floodfill.
        // publish() stores the re-minted LeaseSet locally; this just keeps the
        // republish cycle alive so it re-mints before the lease expires.
        if (!getContext().clientManager().shouldPublishLeaseSet(_dest)) {
            if (_log.shouldInfo()) {
                _log.info("Local-only LeaseSet maintenance" + name + " [" + shortHash() +
                           "] (not published to network)");
            }
            _lastPublished = now;
            refloatLeaseSet(ls, name, now, timeUntilExpiry);
            return;
        }

        // Published LeaseSet too close to expiry to floodfill: don't flood a
        // copy that would expire before propagation completes.  Re-mint from
        // the tunnel pool's current tunnels and request a fresh re-signed
        // LeaseSet; the client's Reply re-floods the new LS with full expiry.
        // This check runs before the startup deferral gate so an expiring LS
        // always re-mints immediately — never waits behind the gate.
        if (expiring) {
            if (_log.shouldInfo()) {
                _log.info("Published LeaseSet expiring -> Re-minting instead of re-flooding" + name
                          + "\n* LeaseSet: [" + shortHash() + "]"
                          + " * Expires in " + DataHelper.formatDuration(timeUntilExpiry));
            }
            // Count the cycle. republishLeaseSetCount is only reached by a real
            // store, so a destination parked in this branch stops showing up in
            // the stats at the moment it stops publishing: here 3.6 publishes a
            // minute against 5 re-mints a minute that recorded nothing at all.
            getContext().statManager().addRateData("netDb.republishLeaseSetRemint", 1);
            refloatLeaseSet(ls, name, now, timeUntilExpiry);
            return;
        }

        // Startup gate: defer first publication until target tunnel count met
        // (or FIRST_PUBLISH_TIMEOUT elapses).  After a successful publish the
        // destination is marked _publishedOnce and never deferred again.
        if (maybeDeferFirstPublish(leaseCount, targetLeases))
            return;

        getContext().statManager().addRateData("netDb.republishLeaseSetCount", 1);
        _facade.sendStore(_dest, ls, new OnRepublishSuccess(ls),
                          new OnRepublishFailure(ls), getPublishTimeout(), null);
        _lastPublished = now;

        scheduleRepublish(computeNextRepublish(timeUntilExpiry));
    }

    /**
     * <p>Whether publication was deferred while waiting for target tunnels. At startup the first
     * publication is deferred until the target tunnel count is met; it falls through after
     * FIRST_PUBLISH_TIMEOUT so pools at partial capacity (e.g. 70% build success) do not block
     * indefinitely. One-time only: once a destination publishes, _publishedOnce prevents
     * re-deferral on subsequent cycles (no 15s treadmill).
     *
     * @param leaseCount the leases the published lease set currently carries
     * @param targetLeases the inbound tunnel count the destination's pool is configured for
     * @return true if publication was deferred
     */
    private boolean maybeDeferFirstPublish(int leaseCount, int targetLeases) {
        if (_publishedOnce.contains(_dest))
            return false;
        Long deferred = _firstDeferredAt.get(_dest);
        if (deferred == null && leaseCount < targetLeases) {
            deferred = getContext().clock().now();
            Long existing = _firstDeferredAt.putIfAbsent(_dest, deferred);
            if (existing != null)
                deferred = existing;
        }
        if (deferred != null) {
            long elapsed = getContext().clock().now() - deferred;
            if (elapsed < FIRST_PUBLISH_TIMEOUT && leaseCount < targetLeases) {
                if (_log.shouldInfo()) {
                    _log.info("Deferring LeaseSet publish for [" + shortHash() +
                              "] -> " + leaseCount + " of " + targetLeases + " tunnels up" +
                              " * Elapsed: " + DataHelper.formatDuration(elapsed));
                }
                scheduleRepublish(MIN_RESCHEDULE);
                return true;
            }
            _firstDeferredAt.remove(_dest);
        }
        return false;
    }

    /**
     * <p>Human-readable name for the job queue.
     * @return "Republish Local LeaseSet" with optional high-priority marker
     */
    public String getName() {return "Republish Local LeaseSet" + (highPriority ? " [High priority]" : "");}

    /**
     * <p>The time allowed for one publish.
     *
     * @return the timeout, in milliseconds
     */
    private long getPublishTimeout() {
        return getContext().getProperty(PROP_TIMEOUT, REPUBLISH_LEASESET_TIMEOUT_DEFAULT);
    }

    /**
     * <p>The delay before a retry.
     *
     * @return the delay, in milliseconds
     */
    private int getRetryDelay() {
        return getContext().getProperty(PROP_RETRY_DELAY, RETRY_DELAY_DEFAULT);
    }

    /**
     * <p>The largest retry delay allowed.
     *
     * @return the delay, in milliseconds
     */
    private int getMaxRetryDelay() {
        return getContext().getProperty(PROP_MAX_RETRY_DELAY, RETRY_MAX_DELAY_DEFAULT);
    }

    /**
     * <p>The interval between republishes.
     *
     * @return the interval, in milliseconds
     */
    private long getRepublishInterval() {
        return getContext().getProperty("i2p.netdb.republishInterval", 5L * 60 * 1000);
    }

    /**
     * <p>Next republish delay: the configured interval floored at MIN_RESCHEDULE,
     * but capped so the next check fires before the current LeaseSet hits the
     * EXPIRY_WINDOW re-mint threshold.  A fresh 10-minute lease with a 5-min
     * interval schedules at the interval; a shorter/thinner lease schedules
     * sooner, so a re-mint that only slightly extends expiry is re-flooded
     * again before the copy dies instead of rotting for a full interval.
     * With the lease cap at 600s the alternation is: re-mint lands ~594s,
     * the next check at the interval sees it above EXPIRY_WINDOW and floods
     * directly, then the 60s re-check crosses the window and re-mints again —
     * every cycle both refreshes and floodfills.
     *
     * @param timeUntilExpiry ms until the current LeaseSet expires
     * @return delay in ms
     */
    private long computeNextRepublish(long timeUntilExpiry) {
        long interval = getRepublishInterval();
        long expiryAnchored = timeUntilExpiry - EXPIRY_WINDOW;
        if (expiryAnchored > interval)
            expiryAnchored = interval;
        return Math.max(MIN_RESCHEDULE, expiryAnchored);
    }

    /**
     * <p>The inbound pool's current tunnels as a re-mintable LeaseSet, widening the
     * pool's lease-eligibility floor when the stored copy is lapsing and the pool
     * holds nothing at the normal floor.
     * <p>The pool's floor is a propagation rule: a lease has to outlive the trip to
     * the floodfills. A mint that is keeping a lapsing copy alive is not chasing
     * propagation, and holding to the floor there publishes nothing while the
     * destination goes unreachable. Measured on a live router: pools holding 4 or 5
     * tunnels published "Have 1 of 3" because 2 tunnels were refused as
     * "Expiring", and the hosted copy then lapsed — 679 lookups in 20 minutes
     * answered "Locally hosted LeaseSet not in this NetDb", and the sends that
     * depend on it died 24s later with nothing stored.
     *
     * @param name the log suffix naming the destination, " for 'nickname'" or " for key"
     * @param timeUntilExpiry ms until the stored copy expires, negative once it
     *                        has expired
     * @return current-pool LeaseSet, or null
     * @since 0.9.72+
     */
    private LeaseSet getFreshPoolLeaseSet(String name, long timeUntilExpiry) {
        TunnelPool pool = getContext().tunnelManager().getInboundPool(_dest);
        if (pool == null) {return null;}
        LeaseSet ls = pool.getInboundTunnelsAsLeaseSet();
        long now = getContext().clock().now();
        if (!useEmergencyLeaseFloor(timeUntilExpiry, EMERGENCY_REMINT_WINDOW,
                                    countFreshLeases(ls, now))) {
            return ls;
        }
        LeaseSet thin = pool.getInboundTunnelsAsLeaseSet(TunnelPool.EMERGENCY_LEASE_MIN_REMAINING_MS);
        if (thin == null || thin.getLeaseCount() <= 0) {return ls;}
        if (_log.shouldInfo()) {
            String stored = timeUntilExpiry >= 0
                            ? "expires in " + DataHelper.formatDuration(timeUntilExpiry)
                            : "expired " + DataHelper.formatDuration(-timeUntilExpiry) + " ago";
            _log.info("Widening the mint floor" + name + " [" + shortHash() +
                      "] -> The pool holds nothing at the normal floor" +
                      "\n* Stored copy: " + stored + " * Leases: " + thin.getLeaseCount());
        }
        return thin;
    }

    /**
     * <p>Pure decision: whether a mint may advertise tunnels below the pool's normal
     * lease-eligibility floor.
     * <p>Two conditions, both required. The copy has to be inside the emergency
     * window, because outside it the normal mint has time to wait for a tunnel that
     * clears the floor and a short lease only shortens the published set. And the
     * pool has to have nothing at that floor already — a copy with a viable lease
     * is served by the normal path, and widening the floor would only swap a
     * longer lease for a shorter one.
     *
     * @param timeUntilExpiry ms until the stored copy expires, negative once expired
     * @param emergencyWindow the window inside which a thin copy beats a lapsed one
     * @param viableAtNormalFloor leases the pool's normal-floor copy offers, 0 when
     *                            it offers none
     * @return true to re-read the pool's tunnels at the emergency floor
     * @since 0.9.72+
     */
    static boolean useEmergencyLeaseFloor(long timeUntilExpiry, long emergencyWindow,
                                          int viableAtNormalFloor) {
        return viableAtNormalFloor == 0 && timeUntilExpiry <= emergencyWindow;
    }

    /**
     * <p>Whether a re-mint may proceed now using the pool's current LeaseSet.
     * <p>
     * Two independent gates, either of which is enough:
     * <ul>
     * <li><b>Emergency backstop</b>: the stored copy is inside
     * {@link #EMERGENCY_REMINT_WINDOW} and the pool holds at least one
     * viable lease.  Waiting costs nothing — every viable lease ends
     * after the dying copy's, so the rescue copy strictly extends it —
     * but deferring risks a fully-lapsed stored copy and the visible
     * outage that follows while handleExpiredLeaseSet rebuilds.</li>
     * <li><b>Normal gate</b>: outside the emergency window the re-mint
     * proceeds only when the pool copy extends the stored copy and
     * carries at least {@code required} viable leases, so the re-signed
     * LeaseSet is not unnecessarily thin.</li>
     * <li><b>Wrong stored copy</b>: the stored copy advertises a lease that
     * cannot deliver — for a tunnel the pool no longer holds, or one it still
     * holds with no transport session to its local hop.  That copy is wrong, not
     * thin, and the extension test cannot see it — an undeliverable lease with a
     * long date still out-dates a live one with a short date, so the normal gate
     * refuses the swap and the dead copy stays published.  Measured on a live
     * router, 5 of 46 published leases named no live tunnel, and one destination
     * 2 of 2: it resolved, connected, and never answered.</li>
     * </ul>
     * A pool copy with no viable leases (all near-dead) never re-mints —
     * re-signing it would not push expiry forward, so it pads nothing but
     * latency; the expiry path's pool rebuild is the backstop for a fully
     * lapsed copy.
     *
     * @param freshCount number of pool leases with a viability window remaining
     * @param required minimum viable leases for a normal (non-emergency) re-mint
     * @param extendsExpiry true if the pool copy extends the published copy's
     *                      lease dates, per {@link #extendsAdvertisedLifetime(long[], long[], long)}
     * @param timeUntilExpiry ms until the stored copy expires
     * @param emergencyRemintWindow the emergency threshold in ms
     * @return true if the re-mint should be requested now
     * @since 0.9.71+
     */
    static boolean shouldRemint(int freshCount, int required, boolean extendsExpiry,
                                long timeUntilExpiry, long emergencyRemintWindow) {
        if (freshCount <= 0) { return false; }
        if (timeUntilExpiry <= emergencyRemintWindow) { return true; }
        return extendsExpiry && freshCount >= required;
    }

    /**
     * <p>Whether to re-mint, including the wrong-stored-copy gate.
     *
     * @param freshCount number of pool leases with a viability window remaining
     * @param required minimum viable leases for a normal (non-emergency) re-mint
     * @param extendsExpiry true if the pool copy extends the published copy's
     *                      lease dates, per {@link #extendsAdvertisedLifetime(long[], long[], long)}
     * @param timeUntilExpiry ms until the stored copy expires
     * @param emergencyRemintWindow the emergency threshold in ms
     * @param undeliverableStoredCopy true when the stored copy advertises a lease
     *                                that cannot deliver an inbound connect, whether
     *                                its tunnel is gone from the pool or held with no
     *                                session to its local hop
     * @return true if the re-mint should be requested now
     * @since 0.9.72+
     */
    static boolean shouldRemint(int freshCount, int required, boolean extendsExpiry,
                                long timeUntilExpiry, long emergencyRemintWindow,
                                boolean undeliverableStoredCopy) {
        if (freshCount <= 0) { return false; }
        if (timeUntilExpiry <= emergencyRemintWindow) { return true; }
        // A stored copy naming a tunnel the pool no longer holds, or one whose
        // local session has died, is wrong rather than thin. The extension test
        // compares dates, and an undeliverable lease with a long date out-dates a
        // live one with a short date, so the normal gate would keep publishing it.
        if (undeliverableStoredCopy) { return true; }
        return extendsExpiry && freshCount >= required;
    }

    /**
     * <p>Why a re-mint was refused outside the emergency window, in words a reader
     * of the log can act on.
     * <p>The row used to end "requesting build", which promised something the call
     * beside it does not do: {@code TunnelPool.requestFreshTunnelBuild()} returns
     * without building whenever the pool already holds enough fresh tunnels, so
     * the row named a build that never started — a live router logged "4/4 viable
     * leases, requesting build" pass after pass while the pool skipped every
     * request, and the line read as a build problem when the copy simply could not
     * be improved.
     *
     * @param freshCount leases in the pool's copy with a viability window remaining
     * @param required minimum viable leases a normal re-mint must carry
     * @return the reason, capitalized, never null
     * @since 0.9.72+
     */
    static String remintDeferralReason(int freshCount, int required) {
        if (freshCount <= 0) {
            return "No lease in the pool's copy has enough life to publish";
        }
        if (freshCount < required) {
            return "The pool holds fewer viable leases than the copy needs";
        }
        return "The pool's copy does not extend the stored copy";
    }

    /**
     * <p>Whether the deferral-bounded fallback may replace the LeaseSet already
     * published.
     * <p>The fallback exists so a pool below its target cannot let the published
     * copy lapse, and it assumed any viable copy is worth signing. That holds
     * only if the candidate lives at least as long as what is stored: a pool of
     * aging tunnels can hold every lease the target asks for and still offer a
     * set whose earliest lease dies before the stored copy's, so signing it
     * shortens the life of the published LeaseSet. One live router lost a
     * destination for two minutes that way - a fallback reporting 8 of 8 viable
     * leases replaced a copy with roughly 4 minutes left with one that died in
     * roughly 2, after which 117 sends failed against a key with nothing stored
     * while the expiry path stayed silent, the copy having been replaced rather
     * than expired.
     * <p>Refusing cannot itself cause a lapse. Every deferred cycle is
     * rescheduled from the stored copy's own expiry, so the cycle reaches the
     * emergency window, where {@link #shouldRemint} publishes any viable copy
     * whether or not it extends the expiry.
     *
     * @param freshTimeUntilExpiry milliseconds of life left on the pool's candidate copy
     * @param storedTimeUntilExpiry milliseconds of life left on the copy already published
     * @return true when signing the candidate cannot shorten the published LeaseSet
     * @since 0.9.72+
     */
    static boolean fallbackCopyOutlivesStored(long freshTimeUntilExpiry, long storedTimeUntilExpiry) {
        return freshTimeUntilExpiry >= storedTimeUntilExpiry;
    }

    /**
     * <p>How much later the first differing lease date must be before a re-mint
     * counts as extending the published copy.
     * <p>A mint is a NetDB publish plus a flood to the closest floodfills, so a
     * date moved by seconds buys nothing and is paid for in flood traffic. A
     * minute is the resolution the decision is made at: the pool's rebuild window
     * is 3 to 6 minutes, and a lease extended by less than a minute still lapses
     * inside it.
     *
     * @since 0.9.72+
     */
    static final long REMINT_EXTENSION_MARGIN_MS = 60 * 1000L;

    /**
     * <p>The lease end dates of a LeaseSet, sorted earliest first.
     * <p>A missing lease reads as 0, the worst possible date, so a malformed copy
     * can never be credited with an extension it does not have.
     *
     * @param ls the set to read, null for none
     * @return the end dates in ms, empty for a null set or one with no leases
     * @since 0.9.72+
     */
    static long[] leaseEndDates(LeaseSet ls) {
        if (ls == null) {return new long[0];}
        int count = ls.getLeaseCount();
        long[] ends = new long[count];
        for (int i = 0; i < count; i++) {
            Lease lease = ls.getLease(i);
            ends[i] = lease != null ? lease.getEndTime() : 0;
        }
        Arrays.sort(ends);
        return ends;
    }

    /**
     * <p>Whether the pool's copy advertises a longer lifetime than the published copy.
     * <p>Compares the two sets' lease end dates as sorted vectors, earliest first,
     * instead of only the earliest date of each. The single-date test asks whether
     * the first route to go is later than the first route in the published copy,
     * and refuses everything else: a pool that has just built a long tunnel while
     * still holding the tunnel behind the current shortest lease produces a copy
     * whose first date is unchanged, so the mint is refused and the published copy
     * keeps its other leases, all of which die next. Measured on a live router, 84
     * re-mints in 44 minutes were refused that way while the pool held a freshly
     * built tunnel that would have moved the second and later route-loss times from
     * 3 minutes out to 10; each refusal ended in the emergency window, where the
     * copy is signed under pressure instead.
     * <p>Walking from the earliest date keeps the anti-clobber property the single
     * test had: a copy that loses a route now in exchange for a longer one later is
     * refused, because the first route loss is what a peer holding that lease feels.
     * <p>For an unencrypted LeaseSet the floodfill also refuses a copy whose
     * earliest date has not advanced ({@link KademliaNetworkDatabaseFacade#isNewer}),
     * so an extension that leaves it unchanged is re-flooded only for a LeaseSet2,
     * which is dated by publication time. {@link net.i2p.router.tunnel.pool.TunnelPool}
     * rotates the oldest lease out of every minted set, which advances the earliest
     * date whenever the pool can supply a replacement.
     *
     * @param freshEnds the pool copy's lease end dates, in ms
     * @param storedEnds the published copy's lease end dates, in ms
     * @param marginMs how much later the first differing date must be
     * @return true if publishing the pool's copy extends the advertised lifetime
     * @since 0.9.72+
     */
    static boolean extendsAdvertisedLifetime(long[] freshEnds, long[] storedEnds, long marginMs) {
        if (freshEnds == null || freshEnds.length == 0) {return false;}
        int stored = storedEnds != null ? storedEnds.length : 0;
        int shared = Math.min(freshEnds.length, stored);
        for (int i = 0; i < shared; i++) {
            long delta = freshEnds[i] - storedEnds[i];
            if (delta > marginMs) {return true;}
            if (delta < -marginMs) {return false;}
            // inside the margin: this route is unchanged, ask about the next one
        }
        // every shared route is unchanged, so the only difference is that the pool
        // copy carries more leases than the published one - more routes is an
        // extension even when every shared date is the same
        return freshEnds.length > stored;
    }

    /**
     * <p>How long to hold off a further re-mint after one that changed nothing.
     * <p>A re-mint inside the emergency window is permitted even when it does not
     * extend the stored copy, because a thin copy the pool can still serve beats
     * letting the LeaseSet die. That exemption is what makes the loop possible:
     * if the fresh copy expires no later than the stored one, publishing it does
     * not move {@code timeUntilExpiry}, so the next cycle is still inside the
     * emergency window and re-arms immediately. Measured in production that was
     * roughly one re-mint per second per pool, all of it re-advertising the same
     * two aging leases.
     * <p>The hold-off is deliberately not a fixed interval. It is half the time
     * the stored copy has left, so however close to expiry the copy is, a
     * further attempt is always scheduled before it can lapse. A fixed floor
     * would have to be small enough for a nearly-dead copy and would then be
     * needlessly slow for a healthy one: these LeaseSets are designed to last
     * around ten minutes but were observed at sixty seconds, so no single
     * constant is right for both. Five minutes, the obvious choice, would let a
     * sixty-second copy lapse unrepublished for four minutes, which is the exact
     * outage the emergency path exists to prevent.
     * <p>Always strictly less than {@code timeUntilExpiry} for any positive
     * value, which is the invariant that matters: holding off can never be the
     * reason a LeaseSet lapses unrepublished.
     *
     * @param timeUntilExpiry ms until the stored copy expires
     * @return minimum ms to wait before another re-mint attempt
     * @since 0.9.71+
     */
    static long ineffectiveRemintDelay(long timeUntilExpiry) {
        // Below the reschedule floor there is no interval that both keeps up
        // with the loop and leaves room to retry, so a copy about to lapse is
        // re-offered quickly instead of being abandoned. The emergency path
        // would otherwise let it die unrepublished, which is the outage this
        // whole mechanism exists to prevent.
        if (timeUntilExpiry <= 0) {return MIN_RESCHEDULE;}
        if (timeUntilExpiry <= MIN_RESCHEDULE) {
            // Quarter, not the reschedule floor: the floor can equal or exceed a
            // nearly-expired copy, and a hold-off that long is indistinguishable
            // from abandoning it.
            // No lower floor: a quarter of the remaining life is the only value
            // guaranteed to leave room, and a copy this close to expiry wants no
            // hold-off at all. The job schedule still floors at MIN_RESCHEDULE,
            // so this cannot turn into a spin.
            return Math.min(MIN_RESCHEDULE, timeUntilExpiry / 4);
        }
        return Math.max(MIN_RESCHEDULE, timeUntilExpiry / 2);
    }

    /**
     * <p>Whether two lease sets advertise exactly the same tunnels.
     * <p>Compares tunnel ids as a set, so a re-mint that merely reorders the
     * same leases is recognised as a no-op. This is the loop's true cause: inside
     * the emergency window the viability gate is skipped, so a pool that cannot
     * replace its aging tunnels re-mints the identical set, the stored expiry
     * does not move, the next pass is still inside the emergency window, and the
     * cycle repeats. Measured in production that was ~170 re-mints per burst,
     * six milliseconds apart.
     *
     * @param stored the currently published lease set, may be null
     * @param fresh  the candidate from the pool, may be null
     * @return true if both carry the same non-empty set of tunnel ids
     * @since 0.9.71+
     */
    static boolean sameLeaseTunnels(LeaseSet stored, LeaseSet fresh) {
        if (stored == null || fresh == null) {return false;}
        int count = stored.getLeaseCount();
        if (count == 0 || count != fresh.getLeaseCount()) {return false;}
        Set<TunnelId> ids = new HashSet<>(count);
        for (int i = 0; i < count; i++) {
            Lease lease = stored.getLease(i);
            if (lease == null) {return false;}
            ids.add(lease.getTunnelId());
        }
        if (ids.size() != count) {return false;}
        for (int i = 0; i < count; i++) {
            Lease lease = fresh.getLease(i);
            if (lease == null || !ids.contains(lease.getTunnelId())) {return false;}
        }
        return true;
    }

    /**
     * <p>Whether re-minting this cycle would change nothing the network sees, which
     * is what bounds the hold-off backoff. A cycle is a no-op when the pool's
     * copy names the same tunnels, does not extend the advertised lifetime, and
     * the stored copy is not wrong.
     * <p>The last clause is the one that used to be read too narrowly: the
     * stored copy was only called wrong when it named a tunnel the pool had
     * dropped. A lease whose tunnel is still held but has no transport session
     * to its local hop is equally wrong — the pool's health walk already excludes
     * it and its drop path retires it on a shorter bar than a spare tunnel, so
     * the pool is asking for the copy to be corrected while the dates say it is
     * fine. Measured over 15 minutes on a live router, that pair of rows landed
     * next to each other for the same destination: the pool republishing because
     * a lease had no session, and the job holding the re-mint off as ineffective
     * with the expiry 148s away.
     *
     * @param unchanged true when the pool's copy names the same tunnels as the
     *                  stored copy, per {@link #sameLeaseTunnels}
     * @param extendsExpiry true when the pool's copy extends the advertised
     *                      lifetime, per {@link #extendsAdvertisedLifetime}
     * @param undeliverableStoredLeases leases of the stored copy that cannot
     *                                  deliver an inbound connect right now
     * @return true when the re-mint is a no-op and should be held off
     * @since 0.9.72+
     */
    static boolean remintIsIneffective(boolean unchanged, boolean extendsExpiry,
                                       int undeliverableStoredLeases) {
        return unchanged && !extendsExpiry && undeliverableStoredLeases == 0;
    }

    /**
     * <p>Re-publish the lease set before it expires from the network DB.
     *
     * @param storedLeaseSet the LeaseSet currently published, for no-op detection
     * @param name the log suffix naming the destination, " for 'nickname'" or " for key"
     * @param now the current time in milliseconds
     * @param timeUntilExpiry milliseconds until the earliest lease of the stored set expires
     */
    private void refloatLeaseSet(LeaseSet storedLeaseSet, String name, long now, long timeUntilExpiry) {
        // The lease set as the subject of the rows below, rather than the " for 'x'"
        // suffix spliced into the middle of each sentence - at the nickname cap that
        // suffix pushed the sentence past the log page before any measurement was added.
        String identity = leaseSetIdentity(storedLeaseSet != null ?
                                           getTunnelName(storedLeaseSet.getDestination()) : "",
                                           shortHash());
        LeaseSet fresh = getFreshPoolLeaseSet(name, timeUntilExpiry);
        long freshTimeUntilExpiry = fresh != null ? fresh.getEarliestLeaseDate() - now : 0;
        // When the whole fresh set lives, i.e. its longest lease. The set's first
        // route loss is freshTimeUntilExpiry; this is the last one, and a mint that
        // moves only this date is still an extension - see
        // extendsAdvertisedLifetime().
        long freshLastLease = fresh != null ? fresh.getLatestLeaseDate() - now : 0;
        TunnelPool pool = getContext().tunnelManager().getInboundPool(_dest);
        // The stored copy is a snapshot of the pool at mint time; every tunnel the
        // pool has since replaced leaves a lease pointing at a gateway with
        // nothing behind it, and every tunnel whose local session has died leaves
        // a lease that cannot answer an inbound connect at all.
        int undeliverableLeases = pool != null ? pool.countUndeliverableLeases(storedLeaseSet, now) : 0;
        // Debug, once a minute per destination: this runs at the top of every
        // republish pass - 952 rows in 92 minutes - and the pass reports what it
        // decided on its own rows below: waiting on fresh tunnels, holding off
        // an ineffective re-mint, or minting a new copy.
        if (_log.shouldDebug()) {
            _log.debugThrottled("leaseset-compare-" + shortHash(),
                                "Comparing the stored and pool LeaseSets" + name + " [" + shortHash() +
                                "] -> Stored first lease: " + DataHelper.formatDuration(timeUntilExpiry) +
                                "\n* Fresh first lease: " + DataHelper.formatDuration(freshTimeUntilExpiry) +
                                " * Fresh last lease: " +
                                DataHelper.formatDuration(Math.max(freshLastLease, 0)) +
                                "\n* Fresh leases: " + (fresh != null ? fresh.getLeaseCount() : 0) +
                                " * Undeliverable stored leases: " + undeliverableLeases);
        }
        int freshCount = countFreshLeases(fresh, now);
        int target = getTargetLeaseCount();
        boolean requested = false;

        // Gate on the minimum viable set: two for server pools with target
        // > 2, one otherwise.  Re-minting with fewer viable leases would
        // serve an unnecessarily thin copy — the leases would expire before
        // the successor propagates — except inside the emergency window,
        // where thin still beats lapsed.
        int required = Math.min(2, Math.max(1, target - 1));
        // The whole lease-date vector, not the earliest date of each copy: a pool
        // that has built a long tunnel while still holding the shortest one extends
        // the published lifetime without moving the first date, and the single-date
        // test refused that 84 times in 44 minutes. See extendsAdvertisedLifetime().
        boolean extendsExpiry = extendsAdvertisedLifetime(leaseEndDates(fresh),
                                                         leaseEndDates(storedLeaseSet),
                                                         REMINT_EXTENSION_MARGIN_MS);
        boolean emergency = timeUntilExpiry <= EMERGENCY_REMINT_WINDOW;
        boolean unchanged = sameLeaseTunnels(storedLeaseSet, fresh);
        // A stored copy advertising a tunnel we no longer hold, or one whose local
        // session has died, is never a no-op - the first because
        // sameLeaseTunnels() compares ids only and a reused id behind a different
        // gateway is a different path, the second because the pool is holding a
        // slot for a tunnel that cannot answer an inbound connect.
        boolean ineffective = remintIsIneffective(unchanged, extendsExpiry, undeliverableLeases);
        // Supply pre-flight: inside the pre-flight window, do not sign a copy
        // built from near-floor leases if the pool is not stocked with fresh
        // ones and we still have time to wait.  Skipped inside the emergency
        // window, where a thin copy beats a lapsed one -- the pre-flight must
        // never become the reason a LeaseSet dies.
        boolean inSupplyWindow = timeUntilExpiry <= LEASE_SUPPLY_WINDOW;
        boolean supplyExhausted = _supplyDeferrals.getOrDefault(_dest, 0) >= MAX_SUPPLY_DEFERRALS;
        // Inside the supply window, make the pool's build and prune targets
        // answer to lease-material count rather than tunnel count. This is the
        // coupling the pool otherwise lacks: it can sit at full active size
        // while holding nothing advertiseable, because churn only prunes once
        // the pool is over target and skips anything recently active.
        if (inSupplyWindow && pool != null) {
            if (!emergency && !supplyExhausted && countFreshLeases(fresh, now) < required) {
                pool.requestLeaseSurge(required);
            } else {
                // Mint is under way, satisfied, or we are inside the emergency
                // window where any pool will do: stop asking for a surge so the
                // pool returns to plain active-count upkeep.
                pool.clearLeaseSurge();
            }
        }
        if (inSupplyWindow && !emergency && !supplyExhausted && pool != null
                && !poolHasAnyViableLease(fresh, now)) {
            Integer seen = _supplyDeferrals.merge(_dest, 1, Integer::sum);
            pool.requestFreshTunnelBuild();
            if (_log.shouldInfo()) {
                _log.info(supplyWaitRow(identity, DataHelper.formatDuration(timeUntilExpiry),
                                        seen, MAX_SUPPLY_DEFERRALS));
            }
            scheduleRepublish(MISSING_LEASESET_RETRY);
            return;
        }
        if (!inSupplyWindow || emergency) {
            _supplyDeferrals.remove(_dest);
        }
        long sinceLastIneffective = now - _lastIneffectiveRemint.getOrDefault(_dest, 0L);
        long backoff = ineffectiveRemintDelay(timeUntilExpiry);
        if (ineffective && sinceLastIneffective < backoff) {
            // Re-publishing the identical lease set does not move the expiry, so
            // it cannot bring the next emergency pass any closer. Hold off instead
            // of spinning, while still asking the pool for replacements so the
            // re-mint becomes meaningful once capacity arrives.
            if (_log.shouldInfo()) {
                _log.info(heldRemintRow(identity, freshCount,
                                        DataHelper.formatDuration(timeUntilExpiry),
                                        DataHelper.formatDuration(backoff - sinceLastIneffective)));
            }
            if (pool != null) {pool.requestFreshTunnelBuild();}
            scheduleRepublish(computeNextRepublish(timeUntilExpiry));
            return;
        }
        if (ineffective) {
            _lastIneffectiveRemint.put(_dest, now);
        } else {
            _lastIneffectiveRemint.remove(_dest);
        }
        if (fresh != null && shouldRemint(freshCount, required, extendsExpiry,
                                          timeUntilExpiry, EMERGENCY_REMINT_WINDOW,
                                          undeliverableLeases > 0)) {
            // A re-mint that cannot improve anything is not an emergency worth
            // repeating at WARN; it is the steady state of a pool waiting on
            // builds, and saying so 170 times a burst buries the real alarms.
            if (_log.shouldWarn() && emergency && !ineffective) {
                _log.warn(emergencyRemintRow(identity,
                                             DataHelper.formatDuration(timeUntilExpiry),
                                             freshCount, target));
            } else if (_log.shouldInfo()) {
                _log.info(extendRemintRow(identity,
                                          DataHelper.formatDuration(freshTimeUntilExpiry),
                                          DataHelper.formatDuration(Math.max(freshLastLease, 0)),
                                          freshCount, target, undeliverableLeases));
            }
            getContext().clientManager().requestLeaseSet(_dest, fresh);
            _remintDefers.remove(_dest);
            requested = true;
        } else if (pool != null) {
            // Thin extension or none: bound the wait with a per-destination
            // deferral counter.  Each deferred cycle requests fresh builds so
            // the next re-mint can carry capacity; after MAX_REMINT_DEFERS
            // consecutive tries, fall back to re-minting whatever the pool
            // holds whenever at least one viable lease remains — a thin
            // copy beats letting the LeaseSet die while waiting for full
            // capacity.  Rotation guarantees each re-minted set differs from
            // the stored copy, so the floodfill accepts and re-floods it even
            // when the latest lease date barely moves.
            //
            // What the fallback may not do is sign a copy that dies before the
            // one it replaces. A pool of aging tunnels can hold every lease the
            // target asks for and still offer a shorter-lived set than the one
            // already published, and swapping the longer copy for the shorter
            // one is how a live router lost one destination's LeaseSet for two
            // minutes: 117 sends failed against a key with nothing stored, and
            // the expiry path never reported the loss because the copy had been
            // replaced, not expired. Refusing keeps the longer copy in force
            // until the emergency window makes a thin re-mint the better option
            // anyway — a window the deferral always reaches, because each
            // deferred cycle is rescheduled from the stored copy's own expiry.
            getContext().statManager().addRateData(STAT_REMINT_DEFERRED, 1);
            AtomicInteger defers = _remintDefers.computeIfAbsent(_dest, k -> new AtomicInteger(0));
            if (freshCount > 0 && defers.getAndIncrement() >= MAX_REMINT_DEFERS) {
                if (fallbackCopyOutlivesStored(freshTimeUntilExpiry, timeUntilExpiry)) {
                    if (_log.shouldWarn()) {
                        _log.warn("Re-mint" + name + " [" + shortHash() + "] deferred " + MAX_REMINT_DEFERS +
                                  " times -> Publishing the pool's copy" +
                                  "\n* Viable leases: " + freshCount + " of " + target +
                                  " * Copy lives: " + DataHelper.formatDuration(freshTimeUntilExpiry));
                    }
                    getContext().clientManager().requestLeaseSet(_dest, fresh);
                    // Reset so the next cycle requests fresh builds again instead
                    // of re-minting thin copies forever
                    _remintDefers.remove(_dest);
                    requested = true;
                } else {
                    // Deliberately not reset: the next cycle publishes as soon as
                    // the pool holds a copy worth signing.
                    if (_log.shouldInfo()) {
                        _log.info("Re-mint" + name + " [" + shortHash() + "] deferred " + MAX_REMINT_DEFERS +
                                  " times -> Keeping the published copy" +
                                  "\n* The pool's copy dies " +
                                  DataHelper.formatDuration(timeUntilExpiry - freshTimeUntilExpiry) +
                                  " sooner * Viable leases: " + freshCount + " of " + target);
                    }
                    pool.requestFreshTunnelBuild();
                }
            } else {
                if (_log.shouldInfo()) {
                    _log.info("Deferring re-mint" + name + " [" + shortHash() +
                              "] -> " + remintDeferralReason(freshCount, required) +
                              "\n* Viable leases: " + freshCount + " of " + target +
                              " * Asking the pool for replacements");
                }
                pool.requestFreshTunnelBuild();
            }
        } else {
            // No pool and no extension possible: keep the republish cycle
            // alive so the LeaseSet is never abandoned while the network
            // recovers; the expiry path triggers the rebuild once the copy
            // finally dies.
            if (_log.shouldInfo()) {
                _log.info("No inbound pool" + name + " [" + shortHash() +
                          "], keeping cycle alive until expiry");
            }
        }
        // A re-mint that does not extend the copy must not shorten the interval
        // either, or the next pass re-enters the emergency window immediately.
        long effectiveExpiry = (requested && freshTimeUntilExpiry > timeUntilExpiry)
                             ? freshTimeUntilExpiry : timeUntilExpiry;
          if (effectiveExpiryAnomalouslyShort(effectiveExpiry)) {
              Long lastWarn = _lastShortExpiryLog.get(_dest);
              if (lastWarn == null || (now - lastWarn > SHORT_EXPIRY_LOG_INTERVAL)) {
                  _lastShortExpiryLog.put(_dest, now);
                  if (_log.shouldWarn())
                      _log.warn("LeaseSet" + name + " [" + shortHash() +
                                "] expiring in only " + (effectiveExpiry / 1000) +
                                "s, under the " + (LEASE_ELIGIBILITY_FLOOR_MS / 1000) +
                                "s mint floor\n* No lease in the copy had enough life for a normal mint");
              }
          }
        scheduleRepublish(computeNextRepublish(effectiveExpiry));
    }

    /**
     * <p>Whether the pool can sign anything at all right now.
     * <p>Deliberately a starvation test, not a sufficiency test. Being below the
     * target lease count is an ordinary, already-handled condition: {@link
     * #shouldRemint} defers on it and falls back to a thin copy after a bounded
     * number of attempts. Re-deciding it here with a second threshold and a
     * second counter meant the two mechanisms shadowed each other, and a pool
     * that was merely one lease short could defer indefinitely.
     * <p>So the question here is strictly "is there anything publishable at
     * all", read from the pool's own LeaseSet -- the same input the surrounding
     * decision already uses -- rather than from raw tunnel state.
     *
     * @param fresh the pool's current LeaseSet, may be null
     * @param now current time in ms
     * @return true when the pool has at least one lease still viable for a re-mint
     * @since 0.9.71+
     */
    private boolean poolHasAnyViableLease(LeaseSet fresh, long now) {
        return countFreshLeases(fresh, now) > 0;
    }

    /**
     * <p>Count the leases still viable for a re-mint - those with at least the
     * viability window remaining, so a re-signed copy is not full of near-dead
     * leases that expire before they propagate.
     *
     * @param ls the LeaseSet to inspect, may be null
     * @param now current time in ms
     * @return the number of leases with at least a viability window remaining
     */
    private int countFreshLeases(LeaseSet ls, long now) {
        if (ls == null) {
            return 0;
        }
        long window = getLeaseViabilityWindow(getContext());
        int count = 0;
        for (int i = 0; i < ls.getLeaseCount(); i++) {
            if (ls.getLease(i).getEndTime() - now >= window) {
                count++;
            }
        }
        return count;
    }

    /**
     * <p>The number of inbound leases a re-mint should carry to be useful:
     * the inbound tunnel quantity for a server pool, 1 otherwise.
     *
     * @return the target lease count
     */
    private int getTargetLeaseCount() {
        TunnelPoolSettings settings = getContext().tunnelManager().getInboundSettings(_dest);
        return settings != null ? settings.getQuantity() : 1;
    }

    /**
     * <p>Schedules the next republish job.
     *
     * @param delayMs the delay before the next job
     * @return the new job
     */
    private RepublishLeaseSetJob registerSuccessor(long delayMs) {
        RepublishLeaseSetJob job = new RepublishLeaseSetJob(getContext(), _facade, _dest);
        if (!job.registerSelf()) {
            if (_log.shouldDebug()) {
                _log.debug("Skipping successor for [" + shortHash() + "] -> Registration failed");
            }
            return null;
        }
        job.getTiming().setStartAfter(getContext().clock().now() + delayMs);
        return job;
    }

    /**
     * <p>Schedule republish: queue the next republish cycle, unregistering the current job first so
     * hasActiveRepublishJob() doesn't block the successor.
     *
     * @param delayMs how long from now the successor job should start, in milliseconds
     */
    private void scheduleRepublish(long delayMs) {
        _facade.removePublishingJob(_dest, this);
        if (_facade.hasActiveRepublishJob(_dest)) {
            if (_log.shouldDebug()) {
                _log.debug("Skipping republish for [" + shortHash() +
                           "] -> Job already active (scheduled externally)");
            }
            return;
        }
        RepublishLeaseSetJob next = registerSuccessor(delayMs);
        if (next != null)
            getContext().jobQueue().addJob(next);
    }

    /**
     * <p>Requeues the republish after a failed publish, with exponential
     * backoff, an aggressive first retry, and every fourth attempt
     * promoted to high priority.
     */
    void requeueRepublish() {
        if (_retryInProgress.putIfAbsent(_dest, Boolean.TRUE) != null) {
            if (_log.shouldDebug()) {
                _log.debug("Retry already in progress for " + shortHash() + "] -> Skipping");
            }
            return;
        }
        cleanupStaleEntries();
        if (_facade.hasActiveRepublishJob(_dest)) {
            if (_log.shouldDebug()) {
                _log.debug("Skipping retry for [" + shortHash() + "] -> Job already active");
            }
            clearRetryInProgress();
            return;
        }
        int count = failCount.incrementAndGet();
        LeaseSet ls = getContext().clientManager().isLocal(_dest) ? _facade.lookupLeaseSetLocally(_dest) : null;
        String b32 = shortHash();
        String tunnelName = ls != null ? getTunnelName(ls.getDestination()) : "";
        String name = !tunnelName.isEmpty() ? "'" + tunnelName + "'" + " [" + b32 + "]" : "[" + b32 + "]";
        String countStr = count > 1 ? " (Attempt: " + count + ")" : "";
        if (_log.shouldInfo() && count > 3) {
            _log.info("Failed to publish LeaseSet for " + name + " -> Retrying" + countStr);
        }
        getContext().statManager().addRateData("netDb.republishLeaseSetFail", 1);

        long baseDelay = count <= 1 ? 5_000L : (long) getRetryDelay();
        long retryDelay = Math.min(baseDelay * (1 << Math.min(Math.max(0, count - 1), 4)), getMaxRetryDelay());
        boolean isHighPriority = count % 4 == 0;
        RepublishLeaseSetJob retryJob = registerSuccessor(retryDelay);
        if (retryJob == null) {
            clearRetryInProgress();
            return;
        }
        if (isHighPriority) {
            retryJob.highPriority = true;
            getContext().jobQueue().addJobToTop(retryJob);
        } else {
            getContext().jobQueue().addJob(retryJob);
        }
    }

    /** <p>Clear retry in progress. */
    private void clearRetryInProgress() {
        _retryInProgress.remove(_dest);
    }

    /**
     * <p>The short hash of the local destination for logs.
     *
     * @return the first eight base32 characters
     */
    private String shortHash() {
        return _dest.toShortBase32();
    }

    /**
     * <p>The lease set as a row subject - its nickname when the operator named one, and
     * always eight characters of its base32 hash, the form the console log viewer
     * resolves.
     * <p>The nickname is the long half of every row this job writes: at the 32-character
     * cap the identity is 45 columns, and the heads below are worded so that identity
     * still fits the page with the finding beside it.
     *
     * @param nickname the tunnel nickname the operator gave the destination, empty when
     *                 there is none
     * @param shortHash eight base32 characters of the destination hash
     * @return the subject, never null
     * @since 0.9.72+
     */
    static String leaseSetIdentity(String nickname, String shortHash) {
        return nickname == null || nickname.isEmpty() ? "[" + shortHash + "]"
                                                     : '\'' + nickname + "' [" + shortHash + ']';
    }

    /**
     * <p>The row for a mint deferred because the pool holds no viable lease to publish.
     *
     * @param identity the lease set, as {@link #leaseSetIdentity(String, String)}
     * @param expiry how long until the published copy expires, already formatted
     * @param attempt this deferral's number in the run
     * @param limit the deferrals allowed before the job stops asking
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String supplyWaitRow(String identity, String expiry, int attempt, int limit) {
        return Log.packRow("LeaseSet " + identity + " -> The pool is not stocked for a mint",
                           "Expires in: " + expiry,
                           "Attempt: " + attempt + " of " + limit);
    }

    /**
     * <p>The row for a re-mint held off because re-publishing the identical lease set
     * cannot move the expiry, so the next emergency pass is no closer.
     *
     * @param identity the lease set, as {@link #leaseSetIdentity(String, String)}
     * @param leases viable leases the held-off re-mint would have published, unchanged
     * @param expiry how long until the published copy expires, already formatted
     * @param retryIn how long before the next attempt, already formatted
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String heldRemintRow(String identity, int leases, String expiry, String retryIn) {
        return Log.packRow("LeaseSet " + identity + " -> Ineffective re-mint held off",
                           "Leases: " + leases,
                           "Expires in: " + expiry,
                           "Next attempt: " + retryIn);
    }

    /**
     * <p>The row for a re-mint inside the emergency window, where a thin copy still
     * beats a lapsed one.
     *
     * @param identity the lease set, as {@link #leaseSetIdentity(String, String)}
     * @param expiry how long until the published copy expires, already formatted
     * @param leases viable leases the re-mint publishes
     * @param target the lease count the pool aims for
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String emergencyRemintRow(String identity, String expiry, int leases, int target) {
        return Log.packRow("LeaseSet " + identity + " -> Re-minting inside the emergency window",
                           "Expires in: " + expiry,
                           "Viable leases: " + leases + " of " + target);
    }

    /**
     * <p>The row for a re-mint that extends the advertised lifetime.
     *
     * @param identity the lease set, as {@link #leaseSetIdentity(String, String)}
     * @param firstLease how long the earliest-expiring new lease holds, already formatted
     * @param lastLease how long the latest-expiring new lease holds, already formatted
     * @param leases viable leases the re-mint publishes
     * @param target the lease count the pool aims for
     * @param deadLeases stored leases that cannot deliver a connect and are being
     *                   replaced; nothing is printed for zero
     * @return the row, every line inside the log page, never null
     * @since 0.9.72+
     */
    static String extendRemintRow(String identity, String firstLease, String lastLease,
                                  int leases, int target, int deadLeases) {
        return Log.packRow("LeaseSet " + identity + " -> Re-minting to extend the lifetime",
                           "First lease: " + firstLease,
                           "Last lease: " + lastLease,
                           "Viable leases: " + leases + " of " + target,
                           deadLeases > 0 ? "Replacing " + deadLeases + " dead leases" : "");
    }

    /** <p>Cleanup stale entries. */
    private static void cleanupStaleEntries() {
        long now = System.currentTimeMillis();
        if (now - _lastCleanupTime <= CACHE_CLEANUP_THRESHOLD)
            return;
        _lastCleanupTime = now;
        cleanupMap(_lastPublishLogTime, now);
        cleanupMap(_lastVerifyLogTime, now);
        cleanupMap(_lastVerifiedLogTime, now);
        cleanupMap(_lastNotRequeueLogTime, now);
        cleanupMap(_lastMissingLogTime, now);
        cleanupMap(_lastShortExpiryLog, now);
        cleanupGlobalFailCount(now);
        cleanupRemintDefers();
        cleanupPublishedOnce();
    }

    /** <p>Drop _publishedOnce entries for destinations no longer being tracked. */
    private static void cleanupPublishedOnce() {
        _publishedOnce.retainAll(_lastPublishLogTime.keySet());
    }

    /**
     * <p>Record that we tried to publish for this destination, and report whether
     * the event is worth logging.
     * <p>
     * The timestamp is written unconditionally. Several cleanups key off
     * {@link #_lastPublishLogTime} - cleanupPublishedOnce(),
     * cleanupGlobalFailCount() and cleanupRemintDefers() - so writing it only
     * inside a shouldInfo() guard left those maps permanently empty at the
     * default log level, wiping the failure counters every cleanup cycle and
     * leaving the escalation path unable to fire. State must never depend on
     * the log level.
     *
     * @param times the per-destination last-log timestamps
     * @param dest the destination being published
     * @param previous the timestamp already recorded for it, or null
     * @param now current time in ms
     * @return true if enough time has passed that the event should be logged
     * @since 0.9.72+
     */
    static boolean recordPublishAttempt(ConcurrentHashMap<Hash, Long> times, Hash dest,
                                        Long previous, long now) {
        times.put(dest, now);
        return previous == null || now - previous > PUBLISH_LOG_THROTTLE;
    }

    /**
     * <p>Pure decision: is this lease set's routine publication confirmation due a
     * row of its own?
     * <p>Every publication is checked after its store ack, and the answer is the
     * confirmation, so the row is the only sign the check ran at all: at DEBUG it
     * is invisible at the default level, and the unconfirmed counter staying at
     * zero cannot tell "checked and clean" from "never checked". Measured on a
     * live router on 2026-12-06: 20 routine checks confirmed in a 100s window with
     * the level turned up, and nothing at INFO across the rest of the run.
     * <p>Throttled per destination rather than per check, because a churning
     * destination republishes every couple of minutes and one row each time is
     * the noise this bound exists to avoid.
     *
     * @param lastLoggedMs when the row last ran for this destination, null if never
     * @param nowMs the current clock reading
     * @param throttleMs the minimum interval, {@link #VERIFIED_LOG_THROTTLE}
     * @return true to write the row
     * @since 0.9.72+
     */
    static boolean publicationVerifiedLogDue(Long lastLoggedMs, long nowMs, long throttleMs) {
        return lastLoggedMs == null || nowMs - lastLoggedMs >= throttleMs;
    }

    /**
     * <p>Cleanup map: drop the entries whose timestamp is older than the cleanup threshold.
     *
     * @param map the destination to timestamp map to prune in place
     * @param now the current time in milliseconds, compared against each entry's timestamp
     */
    private static void cleanupMap(ConcurrentHashMap<Hash, Long> map, long now) {
        Iterator<Map.Entry<Hash, Long>> iter = map.entrySet().iterator();
        while (iter.hasNext()) {
            Map.Entry<Hash, Long> entry = iter.next();
            if (now - entry.getValue() > CACHE_CLEANUP_THRESHOLD) {
                iter.remove();
            }
        }
    }

    /**
     * <p>Cleanup global fail count: reset the counters of destinations no longer being tracked,
     * assuming their publication has finished.
     *
     * @param now the current time in milliseconds, unused because the counters carry no
     *            timestamps
     */
    private static void cleanupGlobalFailCount(long now) {
        // Global fail count has no timestamp per entry; just clear entries
        // for destinations no longer being tracked in the publish log.
        // If _lastPublishLogTime is empty for a given hash and the global
        // fail counter exists, assume publication succeeded and reset.
        Iterator<Map.Entry<Hash, AtomicInteger>> iter = _globalFailCount.entrySet().iterator();
        while (iter.hasNext()) {
            Map.Entry<Hash, AtomicInteger> entry = iter.next();
            if (!_retryInProgress.containsKey(entry.getKey()) &&
                !_lastPublishLogTime.containsKey(entry.getKey())) {
                iter.remove();
            }
        }
    }

    /**
     * <p>Reset re-mint deferral counters for destinations no longer tracked.
     */
    private static void cleanupRemintDefers() {
        _remintDefers.keySet().removeIf(h -> !_lastPublishLogTime.containsKey(h));
    }

    /**
     * <p>Timestamp of the last successful publication.
     * @return timestamp in ms, or 0 if never published
     */
    public long lastPublished() {return _lastPublished;}

    /**
     * <p>The destination hash this job publishes for.
     * @return the hash of the destination whose LeaseSet this job publishes
     */
    Hash getDestHash() {return _dest;}

    /**
     * <p>The row for a publish whose floodfill verifications have run out - the store keeps
     * timing out and asking the floodfills again is no longer worth the round trip.
     * <p>The tunnel and the lease set are segments, not the middle of the sentence. A tunnel
     * nickname runs to 24 characters and the bracketed lease-set hash to 11 more, and one
     * live router wrote 25 of these rows at 101 characters - past the log page - because both
     * were spliced between the finding and what the router did about it.
     *
     * @param tunnel the tunnel the lease set belongs to, empty when it has no nickname
     * @param leaseSetHash the lease set as eight base32 characters, the bracketed form the
     *                     console log viewer links
     * @return the row, every emitted line inside the log page
     * @since 0.9.72+
     */
    static String verificationExhaustedRow(String tunnel, String leaseSetHash) {
        return Log.packRow("Floodfill verification maxed out -> Retrying the publish directly",
                           "LeaseSet: [" + leaseSetHash + ']',
                           tunnel != null && !tunnel.isEmpty() ? "Tunnel: '" + tunnel + '\''
                                                               : "Tunnel: not named");
    }

    /**
     * <p>Handles a publish timeout, retrying with floodfill verification
     * on recurring failures, or cancelling when a newer lease set
     * appeared locally.
     */
    private class OnRepublishFailure extends JobImpl {
        /** <p>LeaseSet that failed to publish. */
        private final LeaseSet _ls;

        /**
         * <p>Handles a failed republish.
         *
         * @param ls the lease set that failed
         */
        public OnRepublishFailure(LeaseSet ls) {
            super(RepublishLeaseSetJob.this.getContext());
            _ls = ls;
        }

        public String getName() {return "Timeout LeaseSet Publication";}

        public void runJob() {
            LeaseSet ls = _facade.lookupLeaseSetLocally(_ls.getHash());
            String tunnelName = ls != null ? getTunnelName(_ls.getDestination()) : "";
            String name = !tunnelName.isEmpty() ? " for '" + tunnelName + "'" : "";

            if (ls == null || KademliaNetworkDatabaseFacade.isNewer(ls, _ls)) {
                clearRetryInProgress();
                long now = getContext().clock().now();
                Long lastNotRequeueLog = _lastNotRequeueLogTime.get(_ls.getHash());
                if (_log.shouldInfo() && (lastNotRequeueLog == null || (now - lastNotRequeueLog > 10L * 1000))) {
                    _log.info("Not requeueing LeaseSet" + name + " [" +
                              _ls.getHash().toShortBase32() +
                              "] -> Newer LeaseSet exists locally");
                    _lastNotRequeueLogTime.put(_ls.getHash(), now);
                }
                cleanupStaleEntries();
                return;
            }

            // Use the persistent global fail counter, NOT the per-instance failCount
            // (which is reset to 0 every runJob()).  Verification only kicks in after
            // multiple real failures, not on the first store timeout.
            int globalCount = _globalFailCount
                .computeIfAbsent(_ls.getHash(), k -> new AtomicInteger(0))
                .incrementAndGet();

            if (globalCount > 2 && globalCount % 3 == 0 && _lookupInProgress.compareAndSet(false, true)) {
                long now = getContext().clock().now();
                Long lastVerifyLog = _lastVerifyLogTime.get(_ls.getHash());
                if (globalCount / 3 > MAX_FLOODFILL_VERIFICATIONS) {
                    if (_log.shouldWarn()) {
                        _log.warn(verificationExhaustedRow(tunnelName,
                                                          _ls.getHash().toShortBase32()));
                    }
                    _lookupInProgress.set(false);
                    requeueRepublish();
                    return;
                }
                if (_log.shouldInfo() && (lastVerifyLog == null || (now - lastVerifyLog > 10L * 1000))) {
                    _log.info("Verifying LeaseSet publication" + name + " [" +
                              _ls.getHash().toShortBase32() + "] via floodfill");
                    _lastVerifyLogTime.put(_ls.getHash(), now);
                }
                cleanupStaleEntries();
                verifyAndRetry(ls, false);
            } else {
                requeueRepublish();
            }
        }

    }

    /**
     * <p>Ask the floodfill whether the publication landed, and republish if it did
     * not. Shared by the two paths that care: the failure path, which is
     * diagnosing a publish that already failed, and the check every publish gets
     * after its store ack.
     *
     * @param ls the lease set to confirm on the floodfill
     * @param routine true when this check follows a store ack and is only
     *                confirming it, false when it follows a publish that failed
     */
    private void verifyAndRetry(final LeaseSet ls, final boolean routine) {
        String tunnelName = getTunnelName(ls.getDestination());
        String name = !tunnelName.isEmpty() ? " for '" + tunnelName + "'" : " for key";

        Job onFound = new JobImpl(getContext()) {
            public String getName() {return "Verify LeaseSet Published";}
            public void runJob() {
                _lookupInProgress.set(false);
                // The failure path owns the retry slot and releases it here; a
                // routine check never took it, so it must not clear another
                // instance's in-flight retry.
                if (!routine) {
                    clearRetryInProgress();
                }
                LeaseSet local = _facade.lookupLeaseSetLocally(ls.getHash());
                boolean confirmed = publishConfirmed(local, ls);
                boolean again = republishAfterVerification(true, confirmed, routine);
                if (confirmed) {
                    // Every publish is checked now, so a confirmed copy is the
                    // routine answer: counted on every check, and one throttled
                    // INFO row per destination says the check ran without
                    // repeating it on every publish. On the failure path the
                    // answer is the finding, so INFO as before.
                    if (routine) {
                        getContext().statManager().addRateData(STAT_PUBLISH_VERIFIED, 1);
                        long now = getContext().clock().now();
                        Long lastVerified = _lastVerifiedLogTime.get(ls.getHash());
                        if (publicationVerifiedLogDue(lastVerified, now, VERIFIED_LOG_THROTTLE)) {
                            _lastVerifiedLogTime.put(ls.getHash(), now);
                            if (_log.shouldInfo()) {
                                _log.info(verifiedLine(name));
                            }
                        }
                    } else if (_log.shouldInfo()) {
                        _log.info(verifiedLine(name));
                    }
                } else if (routine) {
                    // The store ack did not take: the floodfill answered and does
                    // not hold our copy. Counted as well as logged, so the
                    // failure shows without turning the log level up.
                    getContext().statManager().addRateData(STAT_PUBLISH_UNCONFIRMED, 1);
                    if (_log.shouldWarn()) {
                        _log.warn(unverifiedLine(name, local, ls));
                    }
                } else if (_log.shouldInfo()) {
                    _log.info(unverifiedLine(name, local, ls));
                }
                if (again) {
                    if (routine) {
                        // A routine check never took the retry slot, so it clears
                        // it only to release it for its own republish.
                        clearRetryInProgress();
                    }
                    requeueRepublish();
                }
            }
        };

        Job onFailed = new JobImpl(getContext()) {
            public String getName() {return "Verify LeaseSet Failed";}
            public void runJob() {
                _lookupInProgress.set(false);
                boolean again = republishAfterVerification(false, false, routine);
                if (routine) {
                    // A check that could not run does not disprove the store ack
                    // we are holding, so the copy stands.
                    if (_log.shouldDebug()) {
                        _log.debug("LeaseSet publication check could not run" + name + " [" + shortHash() +
                                   "] -> Keeping the published copy");
                    }
                } else {
                    clearRetryInProgress();
                    if (_log.shouldInfo()) {
                        _log.info("LeaseSet verification lookup failed" + name + " [" + shortHash() +
                                  "] -> Republishing");
                    }
                }
                if (again) {
                    requeueRepublish();
                }
            }
        };

        // Verify remote publish; _dest selects tunnels (null would be dropped on client sub-DBs)
        _facade.lookupLeaseSetRemotely(ls.getHash(), onFound, onFailed, 10L * 1000, _dest);
    }

    /**
     * <p>The row for a publication the floodfill does hold.
     *
     * @param name the log suffix naming the destination, " for 'nickname'" or
     *             " for key"
     * @return the log row, one line
     * @since 0.9.72+
     */
    private String verifiedLine(String name) {
        return "LeaseSet publication verified" + name + " [" + shortHash() +
               "] -> The floodfill copy is as fresh as ours";
    }

    /**
     * <p>The row for a publication the floodfill does not hold.
     *
     * @param name the log suffix naming the destination, " for 'nickname'" or
     *             " for key"
     * @param stored the copy the floodfill answered with, null when it has none
     * @param published the copy we published
     * @return the log row, with both copies on a continuation line
     * @since 0.9.72+
     */
    private String unverifiedLine(String name, LeaseSet stored, LeaseSet published) {
        long now = getContext().clock().now();
        return "LeaseSet publication not verified" + name + " [" + shortHash() +
               "] -> Republishing" +
               "\n* Floodfill copy: " + expiryWords(stored, now) +
               " * Ours: " + expiryWords(published, now);
    }

    /**
     * <p>Fired on a successful store: resets the global fail counter, clears the
     * first-publish gate, releases the retry slot, and schedules the check that
     * the floodfill really holds what it acknowledged.
     */
    private class OnRepublishSuccess extends JobImpl {
        /** <p>The LeaseSet this store acknowledged, to check against the floodfill. */
        private final LeaseSet _ls;

        /**
         * <p>Handles a successful republish.
         *
         * @param ls the LeaseSet that was stored
         */
        public OnRepublishSuccess(LeaseSet ls) {
            super(RepublishLeaseSetJob.this.getContext());
            _ls = ls;
        }

        public String getName() {return "LeaseSet Publish Succeeded";}

        public void runJob() {
            cleanupStaleEntries();
            _firstDeferredAt.remove(_dest);
            _publishedOnce.add(_dest);
            _globalFailCount.remove(_dest);
            _remintDefers.remove(_dest);
            // A published copy is not a retry in flight any more. Without this the
            // flag set by requeueRepublish() outlived the retry that followed it,
            // and every later failure for this destination was skipped as
            // "Retry already in progress" - only the periodic interval still ran.
            clearRetryInProgress();
            if (recordPublishAttempt(_lastPublishLogTime, _dest, _lastPublishLogTime.get(_dest),
                                     getContext().clock().now()) && _log.shouldInfo()) {
                _log.info("LeaseSet publication confirmed for [" + shortHash() + "]");
            }
            // A store ack is one floodfill taking the bytes. Measured on a live
            // router, a hosted destination that every peer asked for and nobody
            // reached had been "confirmed" on schedule the whole time: 679
            // lookups in 20 minutes answered that the locally hosted LeaseSet was
            // not in this NetDb. Checking only after two store failures meant the
            // network found out before we did, so every publish is checked.
            new VerifyPublication(_ls, getContext().simpleTimer2());
        }
    }

    /**
     * <p>Waits out floodfill propagation after a store ack, then asks the floodfill
     * whether it still holds that copy. A timer event, so the wait costs no
     * thread; the check itself only queues lookup jobs.
     */
    private class VerifyPublication extends SimpleTimer2.TimedEvent {
        /** <p>The LeaseSet whose publication is being confirmed. */
        private final LeaseSet _ls;

        /**
         * <p>Confirms one publication once propagation has had its time.
         *
         * @param ls the LeaseSet that was stored
         * @param pool the timer to wait on
         */
        VerifyPublication(LeaseSet ls, SimpleTimer2 pool) {
            super(pool, PUBLISH_VERIFY_DELAY_MS);
            _ls = ls;
        }

        public void timeReached() {
            if (!_lookupInProgress.compareAndSet(false, true)) {
                if (_log.shouldDebug()) {
                    _log.debug("Skipping the LeaseSet publication check for [" + shortHash() +
                               "] -> A lookup is already running");
                }
                return;
            }
            verifyAndRetry(_ls, true);
        }
    }

    /**
     * <p>Look up the tunnel nickname for a destination.
     *
     * @param d the destination whose tunnel nickname is wanted
     * @return tunnel nickname if configured, or the short base32 hash as fallback
     */
    public String getTunnelName(Destination d) {
        TunnelPoolSettings in = getContext().tunnelManager().getInboundSettings(d.calculateHash());
        String name = (in != null ? in.getDestinationNickname() : null);
        if (name == null) {
            TunnelPoolSettings out = getContext().tunnelManager().getOutboundSettings(d.calculateHash());
            name = (out != null ? out.getDestinationNickname() : null);
        }
        return name != null ? name : "[" + d.calculateHash().toShortBase32() + "]";
    }
}
